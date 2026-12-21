package com.feige.dts.admin.tool.datacheck;

import com.google.common.collect.Lists;
import com.feige.dts.admin.dto.CheckConfig;
import com.feige.dts.admin.dto.TableCheckResult;
import com.feige.dts.admin.entity.JobDatasource;
import com.feige.dts.admin.tool.ddl.JdbcSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;

/**
 * 一致性校验引擎（data_check 脚本 compare_all_tables / generate_report 的 Java 翻译）。
 * <p>
 * 主流程：两端表清单 → 表个数对比 → 模式分配(exclude > full > sample) → 表级并发对比
 * （连接租借复用）→ 汇总 → 生成与脚本格式一致的 txt 报告。
 * 协作式取消：RunHandle.cancelled 置位后，各检查点抛 CheckCancelledException。
 *
 * @Version 2.1.2
 */
public class DataCheckEngine {

    private static final Logger logger = LoggerFactory.getLogger(DataCheckEngine.class);

    private final JobDatasource srcDs;
    private final JobDatasource tgtDs;
    private final boolean srcIsOracle;
    private final String srcSchema;
    private final String tgtSchema;
    private final CheckConfig cfg;
    private final java.util.List<com.feige.dts.admin.dto.CheckTableConfig> tableConfigs;
    private final RunHandle handle;
    private final CheckResultSink sink;

    /**
     * 取消句柄
     */
    public static class RunHandle {
        private volatile boolean cancelled = false;

        public void cancel() {
            cancelled = true;
        }

        public boolean isCancelled() {
            return cancelled;
        }
    }

    /**
     * 结果回调：实时落库 + 进度更新
     */
    public interface CheckResultSink {
        void onTableResult(TableCheckResult result);

        void onProgress(int done, int total);

        /**
         * 表级计划确定（模式分配完成后触发，用于预插"待对比"记录）
         */
        default void onTablesPlanned(List<PlannedTable> tables) {
        }

        /**
         * 单表开始对比
         */
        default void onTableStart(String srcTable, String tgtTable) {
        }

        /**
         * 单表内容对比进度
         *
         * @param totalRows 计划对比行数（sample=采样行数，full=源行数，未统计时 0）
         * @param comparedRows 已完成对比行数
         */
        default void onTableProgress(String srcTable, long totalRows, long comparedRows) {
        }

        /**
         * 单表行数对比完成（内容对比前触发，行数结果尽早落库）
         */
        default void onTableRowCount(String srcTable, long srcRows, long tgtRows) {
        }
    }

    /**
     * 计划对比表（onTablesPlanned 回调载荷）
     */
    public static class PlannedTable {
        public final String srcTable;
        public final String tgtTable;
        public final String mode;

        public PlannedTable(String srcTable, String tgtTable, String mode) {
            this.srcTable = srcTable;
            this.tgtTable = tgtTable;
            this.mode = mode;
        }
    }

    /**
     * 引擎执行结果
     */
    public static class RunOutcome {
        public String status = "SUCCESS";
        public String error;
        public List<TableCheckResult> results = new ArrayList<>();
        public int totalTables;
        public int srcTableCount;
        public int tgtTableCount;
        public List<String> onlyInSrc = new ArrayList<>();
        public List<String> onlyInTgt = new ArrayList<>();
        public String reportPath;

        /** 表级任务异常（取消不计入失败；DIFF 不计入失败） */
        public List<String> errors = new ArrayList<>();

        /** 收敛引擎终态：取消优先，表 ERROR 才是 FAILED，DIFF 不影响终态。 */
        public void finalizeStatus(boolean cancelled) {
            if (cancelled) {
                status = "CANCELED";
                return;
            }
            if (!errors.isEmpty()) {
                status = "FAILED";
                error = String.join("; ", errors);
                return;
            }
            for (TableCheckResult result : results) {
                if (TableCheckResult.STATUS_ERROR.equals(result.getStatus())) {
                    status = "FAILED";
                    error = result.getError();
                    return;
                }
            }
            status = "SUCCESS";
        }
    }

    public DataCheckEngine(JobDatasource srcDs, JobDatasource tgtDs,
                           boolean srcIsOracle, String srcSchema, String tgtSchema,
                           CheckConfig cfg, java.util.List<com.feige.dts.admin.dto.CheckTableConfig> tableConfigs,
                           RunHandle handle, CheckResultSink sink) {
        this.srcDs = srcDs;
        this.tgtDs = tgtDs;
        this.srcIsOracle = srcIsOracle;
        this.srcSchema = srcSchema;
        this.tgtSchema = tgtSchema;
        this.cfg = cfg;
        this.tableConfigs = tableConfigs;
        this.handle = handle;
        this.sink = sink;
    }

    /** 表级配置中该表的字段映射（无配置返回 null = 同名映射） */
    private java.util.List<com.feige.dts.admin.dto.ColumnMapping> columnsOf(String srcTable) {
        if (tableConfigs == null || srcTable == null) {
            return null;
        }
        for (com.feige.dts.admin.dto.CheckTableConfig tc : tableConfigs) {
            if (tc != null && tc.getSrcTable() != null && tc.getSrcTable().equalsIgnoreCase(srcTable)) {
                return tc.getColumns();
            }
        }
        return null;
    }

    /**
     * 同步执行（由 service 的异步线程调用）。
     */
    public RunOutcome execute() {
        RunOutcome outcome = new RunOutcome();
        ExecutorService executor = null;
        try {
            checkCancelled();
            // 1. 两端表清单
            Set<String> excludeUpper = upper(cfg.getExcludeTables());
            List<String> srcTables = listSrcTables(excludeUpper);
            checkCancelled();
            List<String> tgtTables = listTgtTables(excludeUpper);
            checkCancelled();
            outcome.srcTableCount = srcTables.size();
            outcome.tgtTableCount = tgtTables.size();

            // 2. 表个数对比（大写匹配，保留原表名查询）
            java.util.Map<String, String> srcNameMap = new java.util.LinkedHashMap<>();
            for (String t : srcTables) {
                srcNameMap.put(t.toUpperCase(Locale.ROOT), t);
            }
            java.util.Map<String, String> tgtNameMap = new java.util.LinkedHashMap<>();
            for (String t : tgtTables) {
                tgtNameMap.put(t.toUpperCase(Locale.ROOT), t);
            }
            Set<String> srcSet = srcNameMap.keySet();
            Set<String> tgtSet = tgtNameMap.keySet();

            // 2.1 显式表映射（table_config：srcTable -> 自定义 tgtTable，忽略大小写）
            java.util.Map<String, String> explicitTgt = new java.util.HashMap<>();
            if (tableConfigs != null) {
                for (com.feige.dts.admin.dto.CheckTableConfig tc : tableConfigs) {
                    if (tc == null || tc.getSrcTable() == null || tc.getTgtTable() == null
                            || tc.getTgtTable().trim().isEmpty()) {
                        continue;
                    }
                    explicitTgt.put(tc.getSrcTable().trim().toUpperCase(Locale.ROOT),
                            tc.getTgtTable().trim().toUpperCase(Locale.ROOT));
                }
            }
            // 2.2 有效表对：源端大写表名 -> 目标端大写表名（显式映射优先，未映射走同名匹配）
            java.util.Map<String, String> pairTgtUpper = new java.util.LinkedHashMap<>();
            for (String srcUp : srcSet) {
                String mapped = explicitTgt.get(srcUp);
                if (mapped != null) {
                    if (tgtSet.contains(mapped)) {
                        pairTgtUpper.put(srcUp, mapped);
                    } else {
                        outcome.onlyInSrc.add(srcNameMap.get(srcUp));
                        logger.warn("[DataCheck] 表映射的目标端表不存在: {} -> {}（按源端独有处理）",
                                srcNameMap.get(srcUp), mapped);
                    }
                } else if (tgtSet.contains(srcUp)) {
                    pairTgtUpper.put(srcUp, srcUp);
                } else {
                    outcome.onlyInSrc.add(srcNameMap.get(srcUp));
                }
            }
            // 2.3 目标端独有：目标有、未被任何源表映射使用、源端也无同名
            Set<String> usedTgtUpper = new HashSet<>(pairTgtUpper.values());
            for (String tgtUp : tgtSet) {
                if (!srcSet.contains(tgtUp) && !usedTgtUpper.contains(tgtUp)) {
                    outcome.onlyInTgt.add(tgtNameMap.get(tgtUp));
                }
            }
            List<String> commonUpper = new ArrayList<>(pairTgtUpper.keySet());
            Collections.sort(commonUpper);
            // 源端大写 -> 目标端实际表名（表名映射结果，供 TableChecker 使用）
            java.util.Map<String, String> pairTgtName = new java.util.LinkedHashMap<>();
            for (java.util.Map.Entry<String, String> e : pairTgtUpper.entrySet()) {
                pairTgtName.put(e.getKey(), tgtNameMap.get(e.getValue()));
            }

            // 3. 模式分配：exclude > full > sample（排除表优先级最高，任何模式下都剔除）
            java.util.Map<String, String> modeMap = new java.util.LinkedHashMap<>();
            if (cfg.isCheckRowContent()) {
                Set<String> fullSet = new HashSet<>();
                if (cfg.isFullTablesAll()) {
                    fullSet.addAll(commonUpper);
                    fullSet.removeAll(excludeUpper);
                } else {
                    fullSet.addAll(upper(cfg.getFullTables()));
                    fullSet.retainAll(commonUpper);
                    fullSet.removeAll(excludeUpper);
                }
                Set<String> sampleSet = new HashSet<>();
                if (cfg.isSampleTablesAll()) {
                    sampleSet.addAll(commonUpper);
                } else {
                    sampleSet.addAll(upper(cfg.getSampleTables()));
                    sampleSet.retainAll(commonUpper);
                }
                sampleSet.removeAll(excludeUpper);
                sampleSet.removeAll(fullSet);
                for (String t : commonUpper) {
                    if (fullSet.contains(t)) {
                        modeMap.put(t, TableCheckResult.MODE_FULL);
                    } else if (sampleSet.contains(t)) {
                        modeMap.put(t, TableCheckResult.MODE_SAMPLE);
                    }
                }
            } else {
                for (String t : commonUpper) {
                    if (!excludeUpper.contains(t)) {
                        modeMap.put(t, TableCheckResult.MODE_COUNT_ONLY);
                    }
                }
            }

            outcome.totalTables = modeMap.size();
            if (modeMap.isEmpty()) {
                return outcome;
            }

            // 3.5 表级计划回调：预插"待对比"记录（页面立即可见全部表与模式）
            try {
                List<PlannedTable> planned = new ArrayList<>(modeMap.size());
                for (java.util.Map.Entry<String, String> e : modeMap.entrySet()) {
                    planned.add(new PlannedTable(srcNameMap.get(e.getKey()),
                            pairTgtName.get(e.getKey()), e.getValue()));
                }
                sink.onTablesPlanned(planned);
            } catch (Exception ex) {
                logger.warn("[DataCheck] 表级计划回调失败（不影响对比执行）: {}", ex.getMessage());
            }

            // 4. 表级并发对比（连接租借复用）
            int concurrency = Math.max(1, cfg.getConcurrency());
            executor = Executors.newFixedThreadPool(concurrency);
            Semaphore permits = new Semaphore(concurrency);
            ConcurrentLinkedQueue<ConnLease> pool = new ConcurrentLinkedQueue<>();

            List<Future<TableCheckResult>> futures = new ArrayList<>();
            for (java.util.Map.Entry<String, String> e : modeMap.entrySet()) {
                if (handle.isCancelled()) {
                    break;
                }
                final String tableUpper = e.getKey();
                final String mode = e.getValue();
                futures.add(executor.submit(() -> {
                    boolean acquired = false;
                    final String srcName = srcNameMap.get(tableUpper);
                    final String tgtName = pairTgtName.get(tableUpper);
                    ConnLease lease = null;
                    try {
                        permits.acquire();
                        acquired = true;
                        if (handle.isCancelled()) {
                            throw new CheckCancelledException();
                        }
                        try {
                            sink.onTableStart(srcName, tgtName);
                        } catch (Exception ex) {
                            logger.warn("[DataCheck] onTableStart 回调失败 {}: {}", srcName, ex.getMessage());
                        }
                        lease = pool.poll();
                        if (lease == null) {
                            lease = openLease();
                        }
                        TableChecker checker = new TableChecker(srcIsOracle, srcSchema, tgtSchema,
                                CheckConfig.effective(cfg, tableConfigs, srcName),
                                () -> {
                                    if (handle.isCancelled()) {
                                        throw new CheckCancelledException();
                                    }
                                },
                                new TableProgressListener() {
                                    @Override
                                    public void onProgress(long totalRows, long comparedRows) {
                                        try {
                                            sink.onTableProgress(srcName, totalRows, comparedRows);
                                        } catch (Exception ex) {
                                            logger.warn("[DataCheck] onTableProgress 回调失败 {}: {}", srcName, ex.getMessage());
                                        }
                                    }

                                    @Override
                                    public void onRowCount(long srcRows, long tgtRows) {
                                        try {
                                            sink.onTableRowCount(srcName, srcRows, tgtRows);
                                        } catch (Exception ex) {
                                            logger.warn("[DataCheck] onTableRowCount 回调失败 {}: {}", srcName, ex.getMessage());
                                        }
                                    }
                                }, srcDs, tgtDs, columnsOf(srcName));
                        TableCheckResult result = checker.check(lease.src.get(), lease.tgt.get(),
                                srcName, tgtName, mode);
                        // 取消在最后一批查询后到达时，不再把结果写入 sink。
                        if (handle.isCancelled()) {
                            throw new CheckCancelledException();
                        }
                        if (lease.healthy()) {
                            pool.offer(lease);
                            lease = null;
                        }
                        synchronized (outcome) {
                            outcome.results.add(result);
                        }
                        try {
                            sink.onTableResult(result);
                        } catch (Exception callbackError) {
                            result.setStatus(TableCheckResult.STATUS_ERROR);
                            result.setError(srcName + " 保存结果失败：" + callbackError.getMessage());
                            logger.warn("[DataCheck] onTableResult 回调失败 {}: {}", srcName, callbackError.getMessage());
                        }
                        try {
                            sink.onProgress(outcome.results.size(), outcome.totalTables);
                        } catch (Exception callbackError) {
                            logger.warn("[DataCheck] onProgress 回调失败 {}: {}", srcName, callbackError.getMessage());
                        }
                        return result;
                    } catch (CheckCancelledException cancelled) {
                        throw cancelled;
                    } catch (Throwable t) {
                        if (handle.isCancelled()) {
                            throw new CheckCancelledException();
                        }
                        String message = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
                        TableCheckResult failed = new TableCheckResult();
                        failed.setSrcTable(srcName);
                        failed.setTgtTable(tgtName);
                        failed.setCheckMode(mode);
                        failed.setStatus(TableCheckResult.STATUS_ERROR);
                        failed.setError(message);
                        synchronized (outcome) {
                            outcome.results.add(failed);
                            outcome.errors.add(srcName + " -> " + tgtName + ": " + message);
                        }
                        try {
                            sink.onTableResult(failed);
                            sink.onProgress(outcome.results.size(), outcome.totalTables);
                        } catch (Exception callbackError) {
                            logger.warn("[DataCheck] 表异常结果回调失败 {}: {}", srcName, callbackError.getMessage());
                        }
                        logger.error("[DataCheck] 表对比任务异常 {} -> {}: {}", srcName, tgtName, message, t);
                        return failed;
                    } finally {
                        if (lease != null) {
                            lease.close();
                        }
                        if (acquired) {
                            permits.release();
                        }
                    }
                }));
            }

            // 5. 等待全部完成
            boolean interrupted = false;
            for (Future<TableCheckResult> f : futures) {
                while (true) {
                    try {
                        f.get();
                        break;
                    } catch (ExecutionException futureError) {
                        Throwable cause = futureError.getCause();
                        if (cause instanceof CheckCancelledException) {
                            handle.cancel();
                        } else {
                            synchronized (outcome) {
                                outcome.errors.add("表任务: " + cause);
                            }
                            logger.error("[DataCheck] 表对比异常", cause);
                        }
                        break;
                    } catch (InterruptedException ex) {
                        interrupted = true;
                        handle.cancel();
                    }
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
            // 取消优先；非取消的表级异常必须让本次执行失败。DIFF/DIFF_OVERFLOW 不属于引擎失败。
            outcome.finalizeStatus(handle.isCancelled());
            drainPool(pool);
            return outcome;
        } catch (CheckCancelledException cancelled) {
            outcome.status = "CANCELED";
            outcome.error = cancelled.getMessage();
            return outcome;
        } catch (Exception e) {
            outcome.status = "FAILED";
            outcome.error = e.getMessage();
            logger.error("[DataCheck] 引擎执行失败", e);
            return outcome;
        } finally {
            if (executor != null) {
                executor.shutdown();
                try {
                    if (!executor.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS)) {
                        executor.shutdownNow();
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    executor.shutdownNow();
                }
            }
        }
    }

    private void checkCancelled() {
        if (handle != null && handle.isCancelled()) {
            throw new CheckCancelledException();
        }
    }

    private ConnLease openLease() throws SQLException {
        JdbcSession src = null;
        try {
            src = JdbcSession.open(srcDs);
            JdbcSession tgt = JdbcSession.open(tgtDs);
            return new ConnLease(src, tgt);
        } catch (SQLException e) {
            if (src != null) {
                src.close();
            }
            throw e;
        }
    }

    private void drainPool(ConcurrentLinkedQueue<ConnLease> pool) {
        ConnLease lease;
        while ((lease = pool.poll()) != null) {
            lease.close();
        }
    }

    private static class ConnLease {
        final JdbcSession src;
        final JdbcSession tgt;

        ConnLease(JdbcSession src, JdbcSession tgt) {
            this.src = src;
            this.tgt = tgt;
        }

        boolean healthy() {
            try {
                return src.get().isValid(5) && tgt.get().isValid(5);
            } catch (Exception e) {
                return false;
            }
        }

        void close() {
            try {
                src.close();
            } catch (Exception ignore) {
            }
            try {
                tgt.close();
            } catch (Exception ignore) {
            }
        }
    }

    // ============================================
    // 表清单
    // ============================================

    private List<String> listSrcTables(Set<String> excludeUpper) throws SQLException {
        String sql = srcIsOracle
                ? "SELECT t.TABLE_NAME FROM ALL_TABLES t WHERE t.OWNER = ? ORDER BY t.TABLE_NAME"
                : "SELECT t.TABLE_NAME FROM information_schema.tables t"
                        + " WHERE t.table_schema = ? AND t.table_type = 'BASE TABLE' ORDER BY t.TABLE_NAME";
        return listTables(srcDs, sql, srcSchema, excludeUpper);
    }

    private List<String> listTgtTables(Set<String> excludeUpper) throws SQLException {
        String sql = "SELECT t.TABLE_NAME FROM information_schema.tables t"
                + " WHERE t.table_schema = ? AND t.table_type = 'BASE TABLE' ORDER BY t.TABLE_NAME";
        return listTables(tgtDs, sql, tgtSchema, excludeUpper);
    }

    private List<String> listTables(JobDatasource ds, String sql, String schema,
                                    Set<String> excludeUpper) throws SQLException {
        List<String> res = Lists.newArrayList();
        try (JdbcSession session = JdbcSession.open(ds);
             PreparedStatement ps = session.get().prepareStatement(sql)) {
            ps.setString(1, schema);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String name = rs.getString(1);
                    if (!excludeUpper.contains(name.toUpperCase(Locale.ROOT))) {
                        res.add(name);
                    }
                }
            }
        }
        return res;
    }

    private static Set<String> upper(List<String> tables) {
        Set<String> res = new HashSet<>();
        if (tables != null) {
            for (String t : tables) {
                res.add(t.toUpperCase(Locale.ROOT));
            }
        }
        return res;
    }

    // ============================================
    // 报告生成（与脚本 txt 格式一致）
    // ============================================

    public static String buildReport(RunOutcome outcome, CheckConfig cfg,
                                     String srcDesc, String tgtDesc, Date startTime) {
        List<TableCheckResult> results = new ArrayList<>(outcome.results);
        results.sort((a, b) -> a.getSrcTable().compareToIgnoreCase(b.getSrcTable()));

        int total = outcome.totalTables;
        int matchCount = 0;
        int diffCount = 0;
        int noPkCount = 0;
        int errorCount = 0;
        int skipCount = 0;
        int rowCountDiff = 0;
        int contentChecked = 0;
        for (TableCheckResult r : results) {
            boolean emptyBoth = r.getSrcRows() == 0 && r.getTgtRows() == 0;
            if (TableCheckResult.STATUS_MATCH.equals(r.getStatus())) {
                matchCount++;
            }
            if (TableCheckResult.STATUS_DIFF.equals(r.getStatus())) {
                diffCount++;
            }
            if (TableCheckResult.STATUS_NO_PK.equals(r.getStatus())) {
                noPkCount++;
            }
            if (TableCheckResult.STATUS_ERROR.equals(r.getStatus())) {
                errorCount++;
            }
            if (TableCheckResult.STATUS_SKIP.equals(r.getStatus())) {
                skipCount++;
            }
            if (Boolean.FALSE.equals(r.getRowCountMatch()) && !emptyBoth) {
                rowCountDiff++;
            }
            if (!TableCheckResult.MODE_COUNT_ONLY.equals(r.getCheckMode())
                    && !TableCheckResult.STATUS_NO_PK.equals(r.getStatus())
                    && !TableCheckResult.STATUS_ERROR.equals(r.getStatus())
                    && !TableCheckResult.STATUS_SKIP.equals(r.getStatus())) {
                contentChecked++;
            }
        }
        String matchRate = total > 0
                ? String.format(java.util.Locale.ROOT, "%.1f", matchCount * 100.0 / total)
                : "N/A";

        StringBuilder f = new StringBuilder();
        String eq80 = repeat('=', 80);
        f.append(eq80).append('\n');
        f.append("                    数据一致性对比报告\n");
        f.append(eq80).append('\n');
        f.append("对比时间: ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(startTime)).append('\n');
        f.append("源端: ").append(srcDesc).append('\n');
        f.append("目标端: ").append(tgtDesc).append('\n');
        f.append("并发数: ").append(cfg.getConcurrency()).append('\n');
        f.append("检查开关: 表个数=").append(cfg.isCheckTableCount()).append("  ")
                .append("行数=").append(cfg.isCheckRowCount()).append("  ")
                .append("行内容=").append(cfg.isCheckRowContent()).append('\n');
        if (cfg.isCheckRowContent()) {
            f.append("全量表: ").append(cfg.isFullTablesAll() ? "ALL" : cfg.getFullTables()).append("  ")
                    .append("抽样表: ").append(cfg.isSampleTablesAll() ? "ALL" : cfg.getSampleTables()).append("  ")
                    .append("排除表: ").append(cfg.getExcludeTables()).append('\n');
            f.append("每表抽样: ").append(cfg.getSampleRows()).append(" 行  随机抽样: ")
                    .append(cfg.isRandomSample()).append('\n');
        }
        f.append(eq80).append("\n\n");

        // 表个数对比
        f.append("【表个数对比】\n");
        f.append("  源端表数:    ").append(outcome.srcTableCount).append('\n');
        f.append("  目标端表数:  ").append(outcome.tgtTableCount).append('\n');
        if (!outcome.onlyInSrc.isEmpty()) {
            f.append("  ⚠️ 仅源端存在的表(").append(outcome.onlyInSrc.size()).append("):\n");
            for (String t : outcome.onlyInSrc) {
                f.append("      ").append(t).append('\n');
            }
        }
        if (!outcome.onlyInTgt.isEmpty()) {
            f.append("  ⚠️ 仅目标端存在的表(").append(outcome.onlyInTgt.size()).append("):\n");
            for (String t : outcome.onlyInTgt) {
                f.append("      ").append(t).append('\n');
            }
        }
        if (outcome.onlyInSrc.isEmpty() && outcome.onlyInTgt.isEmpty()) {
            f.append("  ✅ 两端表个数一致\n");
        }
        f.append('\n').append(eq80).append("\n\n");

        // 表总行数对比
        f.append("【表总行数对比】\n");
        f.append(pad("表名", 40)).append(' ').append(pad("模式", 6, true)).append(' ')
                .append(pad("源行数", 12, true)).append(' ').append(pad("目标行数", 12, true)).append(' ')
                .append(pad("差异", 12, true)).append(' ').append(pad("状态", 12, true)).append('\n');
        f.append(repeat('-', 100)).append('\n');
        for (TableCheckResult r : results) {
            long diff = r.getSrcRows() - r.getTgtRows();
            String modeStr = modeName(r.getCheckMode());
            String statusStr;
            boolean emptyBoth = r.getSrcRows() == 0 && r.getTgtRows() == 0;
            if (emptyBoth) {
                statusStr = "✅ 一致";
            } else if (Boolean.TRUE.equals(r.getRowCountMatch())) {
                statusStr = "✅ 一致";
            } else if (Boolean.FALSE.equals(r.getRowCountMatch())) {
                statusStr = "❌ 不一致";
            } else if (TableCheckResult.STATUS_ERROR.equals(r.getStatus())) {
                statusStr = "⚠️ 错误";
            } else {
                statusStr = "⚠️ 未对比";
            }
            f.append(pad(r.getSrcTable(), 40)).append(' ').append(pad(modeStr, 6, true)).append(' ')
                    .append(pad(String.valueOf(r.getSrcRows()), 12, true)).append(' ')
                    .append(pad(String.valueOf(r.getTgtRows()), 12, true)).append(' ')
                    .append(pad(String.valueOf(diff), 12, true)).append(' ')
                    .append(pad(statusStr, 12, true)).append('\n');
        }
        f.append('\n').append(eq80).append("\n\n");

        // 汇总
        f.append("【数据对比汇总】\n");
        f.append("  总表数:       ").append(total).append('\n');
        f.append("  内容一致:     ").append(matchCount).append(" ✅\n");
        f.append("  有差异:       ").append(diffCount).append(" ❌\n");
        f.append("  无主键仅行数: ").append(noPkCount).append(" ⚠️（不计入一致性）\n");
        f.append("  错误:         ").append(errorCount).append(" ⚠️\n");
        f.append("  跳过:         ").append(skipCount).append(" ⏭️\n");
        f.append("  行数不一致:   ").append(rowCountDiff).append(" ❌\n");
        f.append("  参与内容对比: ").append(contentChecked).append('\n');
        f.append("  一致率:       ").append(matchRate).append("%\n");
        f.append('\n').append(eq80).append("\n\n");

        // 明细
        f.append("【数据对比明细】\n");
        f.append(pad("表名", 36)).append(' ').append(pad("模式", 6, true)).append(' ')
                .append(pad("主键", 20)).append(' ').append(pad("源行数", 8, true)).append(' ')
                .append(pad("目标行数", 10, true)).append(' ').append(pad("行数差", 8, true)).append(' ')
                .append(pad("对比", 6, true)).append(' ').append(pad("一致", 6, true)).append(' ')
                .append(pad("行内容差", 8, true)).append(' ').append(pad("缺失", 6, true)).append(' ')
                .append(pad("状态", 14, true)).append('\n');
        f.append(repeat('-', 140)).append('\n');
        for (TableCheckResult r : results) {
            String pkStr = r.getPkColumns() != null ? String.join(",", r.getPkColumns()) : "N/A";
            boolean emptyBoth = r.getSrcRows() == 0 && r.getTgtRows() == 0;
            String statusStr = emptyBoth ? "✅ 一致" : statusName(r.getStatus(), r.getCheckMode());
            long rowDiff = r.getSrcRows() - r.getTgtRows();
            f.append(pad(r.getSrcTable(), 36)).append(' ').append(pad(modeName(r.getCheckMode()), 6, true)).append(' ')
                    .append(pad(pkStr, 20)).append(' ')
                    .append(pad(String.valueOf(r.getSrcRows()), 8, true)).append(' ')
                    .append(pad(String.valueOf(r.getTgtRows()), 10, true)).append(' ')
                    .append(pad(String.valueOf(rowDiff), 8, true)).append(' ')
                    .append(pad(String.valueOf(r.getSampledRows()), 6, true)).append(' ')
                    .append(pad(String.valueOf(r.getMatchedRows()), 6, true)).append(' ')
                    .append(pad(String.valueOf(r.getDiffRows()), 8, true)).append(' ')
                    .append(pad(String.valueOf(r.getMissingRows()), 6, true)).append(' ')
                    .append(pad(statusStr, 14, true)).append('\n');
        }
        f.append('\n').append(eq80).append("\n\n");

        // 差异详情
        List<TableCheckResult> diffTables = new ArrayList<>();
        for (TableCheckResult r : results) {
            if (TableCheckResult.STATUS_DIFF.equals(r.getStatus()) && !r.getDiffs().isEmpty()) {
                diffTables.add(r);
            }
        }
        if (!diffTables.isEmpty()) {
            f.append("【差异详情】\n");
            f.append(eq80).append("\n\n");
            for (TableCheckResult r : diffTables) {
                f.append("表: ").append(r.getSrcTable()).append("  (模式: ").append(modeName(r.getCheckMode()))
                        .append(", 主键: ").append(r.getPkColumns() != null ? String.join(",", r.getPkColumns()) : "N/A")
                        .append(")\n");
                f.append("总行数: ").append(r.getSrcRows()).append("  对比: ").append(r.getSampledRows()).append("  ")
                        .append("一致: ").append(r.getMatchedRows()).append("  差异: ").append(r.getDiffRows())
                        .append("  缺失: ").append(r.getMissingRows()).append('\n');
                f.append(repeat('-', 60)).append('\n');
                for (TableCheckResult.DiffItem d : r.getDiffs()) {
                    if ("missing".equals(d.getType())) {
                        f.append("  主键=").append(pad(d.getPk(), 30)).append("  目标端缺失该行\n");
                    } else if ("value_diff".equals(d.getType())) {
                        f.append("  主键=").append(pad(d.getPk(), 30)).append("  列=").append(pad(d.getColumn(), 20)).append("  ")
                                .append("源=").append(pad(d.getSrcValue(), 30)).append("  目标=").append(d.getTgtValue()).append('\n');
                    } else if ("hash_diff".equals(d.getType())) {
                        f.append("  主键=").append(pad(d.getPk(), 30)).append("  ").append(d.getDetail()).append('\n');
                    } else if ("row_count_diff".equals(d.getType())) {
                        f.append("  ").append(d.getDetail()).append('\n');
                    }
                }
                f.append('\n');
            }
        } else {
            f.append("【差异详情】无差异\n");
        }

        // 错误详情
        List<TableCheckResult> errorTables = new ArrayList<>();
        for (TableCheckResult r : results) {
            if (TableCheckResult.STATUS_ERROR.equals(r.getStatus())) {
                errorTables.add(r);
            }
        }
        if (!errorTables.isEmpty()) {
            f.append('\n').append(eq80).append('\n');
            f.append("【错误详情】\n");
            f.append(eq80).append("\n\n");
            for (TableCheckResult r : errorTables) {
                f.append("表: ").append(r.getSrcTable()).append('\n')
                        .append("  错误: ").append(r.getError()).append('\n');
            }
        }
        return f.toString();
    }

    public static String writeReport(RunOutcome outcome, CheckConfig cfg, String srcDesc, String tgtDesc,
                                     Date startTime, String reportDir) {
        String content = buildReport(outcome, cfg, srcDesc, tgtDesc, startTime);
        try {
            File dir = new File(reportDir);
            if (!dir.exists() && !dir.mkdirs()) {
                logger.warn("[DataCheck] 报告目录创建失败: {}", reportDir);
            }
            String fileName = "data_check_" + new SimpleDateFormat("yyyyMMdd_HHmmss").format(new Date()) + ".txt";
            File file = new File(dir, fileName);
            try (Writer w = new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8)) {
                w.write(content);
            }
            return file.getAbsolutePath();
        } catch (Exception e) {
            logger.error("[DataCheck] 报告写入失败", e);
            return null;
        }
    }

    private static String modeName(String mode) {
        if (TableCheckResult.MODE_FULL.equals(mode)) {
            return "全量";
        }
        if (TableCheckResult.MODE_SAMPLE.equals(mode)) {
            return "抽样";
        }
        if (TableCheckResult.MODE_COUNT_ONLY.equals(mode)) {
            return "行数";
        }
        return "";
    }

    private static String statusName(String status, String mode) {
        boolean sampled = TableCheckResult.MODE_SAMPLE.equals(mode);
        switch (status == null ? "" : status) {
            case TableCheckResult.STATUS_MATCH:
                return sampled ? "✅ 抽样一致" : "✅ 全量一致";
            case TableCheckResult.STATUS_DIFF:
                return "❌ 差异";
            case TableCheckResult.STATUS_NO_PK:
                return "⚠️ 无主键仅行数";
            case TableCheckResult.STATUS_ERROR:
                return "⚠️ 错误";
            case TableCheckResult.STATUS_SKIP:
                return "⏭️ 跳过";
            default:
                return status;
        }
    }

    /**
     * 按显示宽度对齐（中文占 2 位）
     */
    private static String pad(String s, int width) {
        return pad(s, width, false);
    }

    private static String pad(String s, int width, boolean right) {
        if (s == null) {
            s = "";
        }
        int disp = 0;
        for (int i = 0; i < s.length(); i++) {
            disp += s.charAt(i) > 127 ? 2 : 1;
        }
        int padLen = Math.max(0, width - disp);
        return right ? repeat(' ', padLen) + s : s + repeat(' ', padLen);
    }

    private static String repeat(char c, int n) {
        StringBuilder sb = new StringBuilder(n);
        for (int i = 0; i < n; i++) {
            sb.append(c);
        }
        return sb.toString();
    }
}
