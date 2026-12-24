package com.feige.dts.admin.tool.datacheck;

import com.feige.dts.admin.dto.CheckConfig;
import com.feige.dts.admin.dto.TableCheckResult;
import com.feige.dts.admin.entity.JobDatasource;
import com.feige.dts.admin.tool.ddl.JdbcSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Clob;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 单表对比器（data_check 脚本 compare_table 的 Java 翻译）。
 * <p>
 * 流程：源端主键 → 行数对比 → 全量/抽样主键值 → 两端按主键 IN 分批查整行
 * → 逐行 MD5（排除主键列）→ 不一致逐列对比。
 * 源端支持 Oracle 与 MySQL，目标端固定 MySQL。
 *
 * @Version 2.1.2
 */
public class TableChecker {

    private static final Logger logger = LoggerFactory.getLogger(TableChecker.class);

    private final boolean srcIsOracle;
    private final String srcSchema;
    private final String tgtDatabase;
    private final CheckConfig cfg;
    private final Runnable cancelHook;
    private final TableProgressListener progressListener;
    /** 源/目标数据源（表内分片并行时为每个分片独立建连用；null = 不支持分片，回退串行） */
    private final JobDatasource srcDs;
    private final JobDatasource tgtDs;
    /** 列映射：源列大写 → 目标列大写（空 = 同名隐式映射，全列对比） */
    private final Map<String, String> colMap;
    /** 目标端主键列名（映射后，与源主键位置对应；doCheck 主键解析后生成） */
    private List<String> tgtPkColumns = java.util.Collections.emptyList();

    /**
     * inline 修复（边校验边修）：仅当开启自动修复且本次为全量模式时启用。
     * 比对批内发现 missing/diff 行，直接以源端行 UPSERT 目标端，省去修复阶段二次全表扫描。
     */
    private CheckSupport.UpsertPlan inlinePlan;
    private volatile boolean inlineRepair;
    /** 本次是否具备 inline 修复条件（全量 + 自动修复 + 有主键） */
    private boolean inlineRepairExpected;

    /** 表内分片写目标端互斥锁：读/比对并行，仅写入串行，避免多连接并发写同一目标表 */
    private final java.util.concurrent.locks.ReentrantLock writeLock =
            new java.util.concurrent.locks.ReentrantLock();

    /** 差异明细收集计数（跨分片共享；超过 diffSampleLimit 后仅计数不收集明细） */
    private final AtomicInteger diffSampleCounter = new AtomicInteger();

    /** 表内分片下限行数：小于该行数的表不值得分片，走串行 */
    private static final long SHARD_MIN_ROWS = 100_000L;

    public TableChecker(boolean srcIsOracle, String srcSchema, String tgtDatabase,
                        CheckConfig cfg, Runnable cancelHook, TableProgressListener progressListener,
                        JobDatasource srcDs, JobDatasource tgtDs) {
        this(srcIsOracle, srcSchema, tgtDatabase, cfg, cancelHook, progressListener, srcDs, tgtDs, null);
    }

    public TableChecker(boolean srcIsOracle, String srcSchema, String tgtDatabase,
                        CheckConfig cfg, Runnable cancelHook, TableProgressListener progressListener,
                        JobDatasource srcDs, JobDatasource tgtDs,
                        java.util.List<com.feige.dts.admin.dto.ColumnMapping> columns) {
        this.srcIsOracle = srcIsOracle;
        this.srcSchema = srcSchema;
        this.tgtDatabase = tgtDatabase;
        this.cfg = cfg;
        this.cancelHook = cancelHook;
        this.progressListener = progressListener;
        this.srcDs = srcDs;
        this.tgtDs = tgtDs;
        Map<String, String> m = new LinkedHashMap<>();
        if (columns != null) {
            for (com.feige.dts.admin.dto.ColumnMapping c : columns) {
                if (c == null || c.getSrcColumn() == null || c.getTgtColumn() == null) {
                    continue;
                }
                String s = c.getSrcColumn().trim().toUpperCase();
                String t = c.getTgtColumn().trim().toUpperCase();
                if (!s.isEmpty() && !t.isEmpty()) {
                    m.put(s, t);
                }
            }
        }
        this.colMap = m;
    }

    /**
     * 对比单张表。mode: full / sample / count_only。
     */
    public TableCheckResult check(Connection srcConn, Connection tgtConn,
                                  String srcTable, String tgtTable, String mode) {
        TableCheckResult r = new TableCheckResult();
        r.setSrcTable(srcTable);
        r.setTgtTable(tgtTable);
        r.setCheckMode(mode);
        try {
            doCheck(srcConn, tgtConn, srcTable, tgtTable, mode, r);
            // inline 修复：具备条件但中途失败（计划构建失败/写入失败）→ 标记失败，修复闭环需兜底重扫
            r.setInlineRepairFailed(inlineRepairExpected && !inlineRepair);
        } catch (CheckCancelledException e) {
            throw e;
        } catch (DiffOverflowException e) {
            // 差异行数超阈值：中止该表，已发现的差异主键正常保留落库
            r.setStatus(TableCheckResult.STATUS_DIFF_OVERFLOW);
            r.setError(e.getMessage());
            logger.warn("[DataCheck] {} 差异过多中止对比: {}", srcTable, e.getMessage());
        } catch (Exception e) {
            r.setStatus(TableCheckResult.STATUS_ERROR);
            r.setError(e.getMessage());
            logger.warn("[DataCheck] {} 对比异常: {}", srcTable, e.getMessage());
        }
        return r;
    }

    /** 新建差异主键明细项（pkValues 原值列表 + 差异类型） */
    private TableCheckResult.DiffPk newPkDiff(List<Object> pkVals, String type) {
        TableCheckResult.DiffPk d = new TableCheckResult.DiffPk();
        d.setPkValues(pkVals);
        d.setDiffType(type);
        return d;
    }

    /**
     * 单表差异行数阈值检查（missing+diff+extra 合计）。
     * 超过 diffRowLimit（0=不限制）抛 DiffOverflowException 中止该表对比。
     */
    private void checkDiffLimit(TableCheckResult r) {
        int limit = cfg != null ? cfg.getDiffRowLimit() : 1000;
        if (limit > 0 && r.getMissingRows() + r.getDiffRows() + r.getExtraRows() > limit) {
            throw new DiffOverflowException("差异行数超过 " + limit + "，已中止该表对比");
        }
    }

    private void doCheck(Connection srcConn, Connection tgtConn,
                         String srcTable, String tgtTable, String mode, TableCheckResult r) throws SQLException {
        boolean doContent = cfg.isCheckRowContent() && !TableCheckResult.MODE_COUNT_ONLY.equals(mode);
        boolean noPk = false;
        // 差异样本收集上限：超过后仅计数不收集明细，防止大差异表内存暴涨

        // 1. 源端主键
        if (doContent) {
            List<String> pk = srcIsOracle ? getOraclePk(srcConn, srcSchema, srcTable)
                    : getMysqlPk(srcConn, srcSchema, srcTable);
            if (pk == null) {
                // 无主键：仍做行数对比，跳过行内容对比
                doContent = false;
                noPk = true;
            } else {
                r.setPkColumns(pk);
                tgtPkColumns = mapPkToTgt(pk);
            }
        }

        // 1.5 inline 修复计划：全量 + 自动修复 → 比对时直接 UPSERT 差异行
        inlineRepair = false;
        inlinePlan = null;
        inlineRepairExpected = cfg.isAutoRepair() && TableCheckResult.MODE_FULL.equals(mode) && r.getPkColumns() != null;
        if (inlineRepairExpected) {
            try {
                inlinePlan = CheckSupport.buildUpsertPlan(srcConn, tgtConn, srcIsOracle,
                        srcSchema, srcTable, tgtDatabase, tgtTable, r.getPkColumns(), tgtPkColumns, colMap);
                inlineRepair = true;
                logger.info("[DataCheck] {} 启用边校验边修（全量 + 自动修复）", srcTable);
            } catch (Exception e) {
                logger.warn("[DataCheck] {} inline 修复计划构建失败（仅校验不修复）: {}", srcTable, e.getMessage());
            }
        }

        // 2. 行数对比
        if (cfg.isCheckRowCount()) {
            r.setSrcRows(countRows(srcConn, srcRef(srcTable)));
            r.setTgtRows(countRows(tgtConn, tgtRef(tgtTable)));
            r.setRowCountMatch(r.getSrcRows() == r.getTgtRows());
            // 行数结果尽早回调落库（RUNNING 期间页面即可见，不必等表跑完）
            if (progressListener != null) {
                progressListener.onRowCount(r.getSrcRows(), r.getTgtRows());
            }
        }

        // 2.5 一端行数为 0：无需内容对比，直接给行数差异结论
        if (cfg.isCheckRowCount() && (r.getSrcRows() == 0 || r.getTgtRows() == 0)) {
            if (r.getSrcRows() == r.getTgtRows()) {
                // 两端均为空表，视为一致
                r.setStatus(TableCheckResult.STATUS_MATCH);
            } else {
                long delta = r.getSrcRows() - r.getTgtRows();
                r.setStatus(TableCheckResult.STATUS_DIFF);
                r.getDiffs().add(TableCheckResult.DiffItem.rowCountDiff(delta > 0
                        ? "源端 " + r.getSrcRows() + " 行、目标端为空表 → 目标端缺失 " + delta + " 行"
                        : "目标端 " + r.getTgtRows() + " 行、源端为空表 → 目标端多出 " + (-delta) + " 行（源端缺失）"));
                // 目标端非空、源端为空：全量模式补一次 EXTRA 扫描，展示（并可按开关删除）多余行
                if (delta < 0 && TableCheckResult.MODE_FULL.equals(mode) && cfg.isDetectExtra()
                        && r.getPkColumns() != null) {
                    checkExtraStreaming(srcConn, tgtConn, srcTable, tgtTable, r.getPkColumns(), r);
                }
                if (TableCheckResult.MODE_FULL.equals(mode)) {
                    // 源端为空（目标端多余）：无需 inline 增改，视为 inline 扫描完成；
                    // 目标端为空（源端有数据）：本次提前返回未做 inline 增补，需修复闭环兜底
                    r.setInlineScanDone(delta < 0 && (!inlineRepairExpected || inlineRepair));
                }
            }
            return;
        }

        // 3. 不做行内容对比：按行数给结论
        if (!doContent) {
            if (!cfg.isCheckRowCount()) {
                r.setStatus(TableCheckResult.STATUS_SKIP);
            } else if (Boolean.TRUE.equals(r.getRowCountMatch())) {
                r.setStatus(noPk ? TableCheckResult.STATUS_NO_PK : TableCheckResult.STATUS_MATCH);
            } else {
                r.setStatus(TableCheckResult.STATUS_DIFF);
                r.getDiffs().add(TableCheckResult.DiffItem.rowCountDiff(
                        "源行数=" + r.getSrcRows() + ", 目标行数=" + r.getTgtRows()));
            }
            return;
        }

        List<String> pkColumns = r.getPkColumns();

        // 4-6. 内容对比：统一批处理骨架（每批 ≤ batchSize 行，比对完即释放，内存与表大小无关）
        boolean resolved = false;
        if (TableCheckResult.MODE_FULL.equals(mode)) {
            // 表内分片并行：单列数值主键大表；不满足条件回退串行
            if (!checkFullSharded(srcConn, srcTable, tgtTable, pkColumns, r)) {
                checkFullStreaming(srcConn, tgtConn, srcTable, tgtTable, pkColumns, r);
            }
            // inline 增改扫描完成（未启用 inline 也视为完成，短路还需有计数等条件）
            r.setInlineScanDone(!inlineRepairExpected || inlineRepair);
        } else {
            resolved = checkSampled(srcConn, tgtConn, srcTable, tgtTable, pkColumns, r);
        }
        if (resolved) {
            return;
        }

        // 6.5 EXTRA 检测：目标端行数偏多时反向扫描目标主键，定位目标端增多行（目标有、源端无）
        // 抽样模式不做 EXTRA 扫描（只对比部分主键，反向全表扫描等于放弃抽样语义）。
        // 开启删除多余行时必须扫描，避免因行数对比未开启或条件不满足导致漏删。
        boolean needExtra = TableCheckResult.MODE_FULL.equals(mode)
                && cfg.isDetectExtra()
                && (cfg.isRepairDeleteExtra()
                || (cfg.isCheckRowCount() && (r.getMissingRows() > 0 || r.getTgtRows() > r.getSrcRows())));
        if (needExtra) {
            checkExtraStreaming(srcConn, tgtConn, srcTable, tgtTable, pkColumns, r);
        }

        // 7. 结论：内容无差异 还需行数一致（若启用），防止“目标端多出行”误判为一致
        boolean rowOk = !cfg.isCheckRowCount() || Boolean.TRUE.equals(r.getRowCountMatch());
        if (r.getDiffRows() == 0 && r.getMissingRows() == 0 && r.getExtraRows() == 0) {
            if (rowOk) {
                r.setStatus(TableCheckResult.STATUS_MATCH);
            } else {
                // 源端行全部在目标端存在且一致，但行数不等 → 目标端多出（源端缺失）行
                r.setStatus(TableCheckResult.STATUS_DIFF);
                r.getDiffs().add(TableCheckResult.DiffItem.rowCountDiff(
                        "行内容比对无差异，但行数不等：源 " + r.getSrcRows() + " 行、目标 " + r.getTgtRows()
                                + " 行 → 目标端多出 " + (r.getTgtRows() - r.getSrcRows()) + " 行（源端缺失）"));
            }
        } else {
            r.setStatus(TableCheckResult.STATUS_DIFF);
        }
    }

    // ============================================
    // 全量：滚动窗口流式对比（内存仅驻留当前批）
    // ============================================

    private void checkFullStreaming(Connection srcConn, Connection tgtConn,
                                    String srcTable, String tgtTable,
                                    List<String> pkColumns, TableCheckResult r) throws SQLException {
        int batch = Math.max(1, cfg.getBatchSize());
        List<Object> cursor = null;   // 上一批最后一个主键值（复合主键为多值）
        int stall = 0;
        long progressMark = 50000;
        // 总行数已知（启用行数对比时已统计）则先报计划总量
        if (progressListener != null && r.getSrcRows() > 0) {
            progressListener.onProgress(r.getSrcRows(), 0);
        }
        while (true) {
            checkCancelled();
            List<List<Object>> pkBatch =
                    fetchNextPkBatch(srcConn, srcRef(srcTable), pkColumns, cursor, batch);
            if (pkBatch.isEmpty()) {
                break;
            }
            List<Object> newCursor = pkBatch.get(pkBatch.size() - 1);
            if (cursor != null && pkKeyOf(newCursor).equals(pkKeyOf(cursor))) {
                // 保险丝：游标未推进（疑似主键值格式化精度损失）→ 中止本表，防死循环
                if (++stall >= 2) {
                    throw new SQLException("主键游标停滞（主键值格式化后不再前进），已中止本表对比，请反馈表结构与主键类型");
                }
            } else {
                stall = 0;
            }
            cursor = newCursor;

            // 实际参与内容比对的行数（与采样模式同语义：真实比对多少记多少）
            r.setSampledRows(r.getSampledRows() + pkBatch.size());
            mergeBatch(r, compareBatch(srcConn, tgtConn, srcTable, tgtTable, pkColumns, pkBatch));
            checkDiffLimit(r);
            if (progressListener != null) {
                progressListener.onProgress(r.getSrcRows(), r.getSampledRows());
            }

            if (r.getSampledRows() >= progressMark) {
                logger.info("[DataCheck] {} 全量对比进度: 已比对 {} 行", srcTable, r.getSampledRows());
                progressMark += 50000;
            }
        }
    }

    // ============================================
    // 全量：表内分片并行（模式参考迁移 TableMigrator.migrateSharded）
    // ============================================

    /**
     * 表内分片并行（全量模式）。
     * 生效条件（缺一返回 false 回退串行）：shards>1、源/目标数据源可建连、单列主键、
     * 主键可数值化、行数 ≥ 10 万。片 i 主键范围 [min+i*step, min+(i+1)*step)，末片含 max。
     * 任一片差异超阈值 / 失败 / 取消 → aborted → 其余片尽快退出，整表收敛一次终态。
     */
    private boolean checkFullSharded(Connection srcConn, String srcTable, String tgtTable,
                                     List<String> pkColumns, TableCheckResult r) throws SQLException {
        int shards = Math.max(1, Math.min(16, cfg.getCheckShards()));
        if (shards <= 1 || srcDs == null || tgtDs == null || pkColumns.size() != 1) {
            return false;
        }
        long total = cfg.isCheckRowCount() && r.getSrcRows() > 0
                ? r.getSrcRows() : countRows(srcConn, srcRef(srcTable));
        if (total < SHARD_MIN_ROWS) {
            return false;
        }
        // 单列数值主键范围（非数值主键回退串行）
        String pkCol = pkColName(pkColumns.get(0));
        BigDecimal min;
        BigDecimal max;
        try (PreparedStatement ps = srcConn.prepareStatement(
                "SELECT MIN(" + pkCol + "), MAX(" + pkCol + ") FROM " + srcRef(srcTable));
             ResultSet rs = ps.executeQuery()) {
            if (!rs.next() || rs.getObject(1) == null || rs.getObject(2) == null) {
                return false;
            }
            min = toBigDecimal(rs.getObject(1));
            max = toBigDecimal(rs.getObject(2));
        }
        if (min == null || max == null) {
            logger.info("[DataCheck] {} 主键非数值型，表内分片不生效，回退串行", srcTable);
            return false;
        }

        BigDecimal step = max.subtract(min).add(BigDecimal.ONE)
                .divide(BigDecimal.valueOf(shards), 0, java.math.RoundingMode.CEILING);
        final int batch = Math.max(1, cfg.getBatchSize());
        final int diffLimit = cfg.getDiffRowLimit();
        final long totalF = total;
        AtomicInteger done = new AtomicInteger();
        AtomicLong notified = new AtomicLong(-20000);
        AtomicInteger totalDiff = new AtomicInteger();
        AtomicBoolean aborted = new AtomicBoolean();
        AtomicBoolean overflow = new AtomicBoolean();
        AtomicBoolean cancelled = new AtomicBoolean();
        AtomicReference<Throwable> firstError = new AtomicReference<>();
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(shards);
        ExecutorService pool = Executors.newFixedThreadPool(shards, run -> {
            Thread t = new Thread(run, "check-shard-" + srcTable);
            t.setDaemon(true);
            return t;
        });
        logger.info("[DataCheck] {} 表内分片开始：{} 片（{}），{} 行",
                srcTable, shards, cfg.getCheckShards() == shards ? "全局配置" : "表级配置", total);
        try {
            for (int i = 0; i < shards; i++) {
                final BigDecimal lo = min.add(step.multiply(BigDecimal.valueOf(i))).subtract(BigDecimal.ONE);
                final BigDecimal hi = i == shards - 1 ? max
                        : min.add(step.multiply(BigDecimal.valueOf(i + 1))).subtract(BigDecimal.ONE);
                pool.submit(() -> {
                    try (JdbcSession ss = JdbcSession.open(srcDs);
                         JdbcSession ts = JdbcSession.open(tgtDs)) {
                        Connection sc = ss.get();
                        Connection tc = ts.get();
                        List<Object> cursor = Collections.singletonList(lo);
                        int stall = 0;
                        while (!aborted.get()) {
                            checkCancelled();
                            List<List<Object>> pkBatch =
                                    fetchNextPkBatch(sc, srcRef(srcTable), pkColumns, cursor, batch);
                            if (pkBatch.isEmpty()) {
                                return;
                            }
                            List<Object> newCursor = pkBatch.get(pkBatch.size() - 1);
                            if (pkKeyOf(newCursor).equals(pkKeyOf(cursor))) {
                                // 保险丝：游标未推进 → 中止本片，防死循环
                                if (++stall >= 2) {
                                    throw new SQLException("主键游标停滞（主键值格式化后不再前进），已中止本片对比");
                                }
                            } else {
                                stall = 0;
                            }
                            // 片尾截断：超出本片上界的主键属于下一片
                            int take = 0;
                            boolean end = false;
                            for (List<Object> v : pkBatch) {
                                BigDecimal pv = toBigDecimal(v.get(0));
                                if (pv == null || pv.compareTo(hi) > 0) {
                                    end = true;
                                    break;
                                }
                                take++;
                            }
                            List<List<Object>> inRange = take >= pkBatch.size()
                                    ? pkBatch : new ArrayList<>(pkBatch.subList(0, take));
                            if (!inRange.isEmpty()) {
                                BatchStat bs = compareBatch(sc, tc, srcTable, tgtTable, pkColumns, inRange);
                                mergeBatch(r, bs);
                                int d = totalDiff.addAndGet(bs.missing + bs.diff);
                                int now = done.addAndGet(inRange.size());
                                if (diffLimit > 0 && d > diffLimit) {
                                    overflow.set(true);
                                    aborted.set(true);
                                }
                                long last = notified.get();
                                if (progressListener != null && now - last >= 20000
                                        && notified.compareAndSet(last, now)) {
                                    progressListener.onProgress(totalF, now);
                                }
                                if (now / 50000 > (now - inRange.size()) / 50000) {
                                    logger.info("[DataCheck] {} 分片对比进度: 已比对 {}/{} 行", srcTable, now, totalF);
                                }
                            }
                            if (end) {
                                return;
                            }
                            cursor = newCursor;
                        }
                    } catch (CheckCancelledException e) {
                        cancelled.set(true);
                        aborted.set(true);
                    } catch (Throwable e) {
                        firstError.compareAndSet(null, e);
                        aborted.set(true);
                    } finally {
                        latch.countDown();
                    }
                });
            }
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            aborted.set(true);
        } finally {
            pool.shutdownNow();
        }
        if (cancelled.get()) {
            throw new CheckCancelledException();
        }
        if (overflow.get()) {
            throw new DiffOverflowException("差异行数超过 " + diffLimit + "，已中止该表对比");
        }
        Throwable err = firstError.get();
        if (err != null) {
            throw new SQLException("分片对比失败: "
                    + (err.getMessage() == null ? err.getClass().getSimpleName() : err.getMessage()), err);
        }
        r.setSampledRows(done.get());
        return true;
    }

    /** 主键值数值化（非数值返回 null） */
    private BigDecimal toBigDecimal(Object v) {
        if (v == null) {
            return null;
        }
        try {
            if (v instanceof BigDecimal) {
                return (BigDecimal) v;
            }
            if (v instanceof Number) {
                return new BigDecimal(v.toString());
            }
            String s = ValueNormalizer.normalize(v);
            return s == null ? null : new BigDecimal(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * keyset 滚动取下一批主键：WHERE pk > 游标 ORDER BY pk LIMIT batch。
     * 支持任意可排序主键类型（数值/字符串/时间）；复合主键 OR 展开（Oracle 不支持行值比较）。
     */
    private List<List<Object>> fetchNextPkBatch(Connection conn, String tableRef,
                                                 List<String> pkColumns,
                                                 List<Object> cursor, int limit) throws SQLException {
        String pkCol = joinPkColumns(pkColumns, srcIsOracle);
        StringBuilder where = new StringBuilder();
        if (cursor != null) {
            if (pkColumns.size() == 1) {
                where.append(pkColName(pkColumns.get(0))).append(" > ")
                        .append(toSqlLiteral(cursor.get(0)));
            } else {
                // (a>x) OR (a=x AND b>y) OR (a=x AND b=y AND c>z)
                for (int i = 0; i < pkColumns.size(); i++) {
                    if (i > 0) {
                        where.append(" OR ");
                    }
                    where.append("(");
                    for (int j = 0; j <= i; j++) {
                        if (j > 0) {
                            where.append(" AND ");
                        }
                        if (j == i) {
                            where.append(pkColName(pkColumns.get(j))).append(" > ")
                                    .append(toSqlLiteral(cursor.get(j)));
                        } else {
                            where.append(pkColName(pkColumns.get(j))).append(" = ")
                                    .append(toSqlLiteral(cursor.get(j)));
                        }
                    }
                    where.append(")");
                }
            }
        }
        // Oracle 11g 无 FETCH FIRST，用 ROWNUM 包裹（须在 ORDER BY 外层）
        String sql = srcIsOracle
                ? "SELECT " + pkCol + " FROM (SELECT " + pkCol + " FROM " + tableRef
                        + (where.length() > 0 ? " WHERE " + where : "")
                        + " ORDER BY " + pkCol + ") WHERE ROWNUM <= " + limit
                : "SELECT " + pkCol + " FROM " + tableRef
                        + (where.length() > 0 ? " WHERE " + where : "")
                        + " ORDER BY " + pkCol + " LIMIT " + limit;
        return readPkList(conn, sql, pkColumns.size());
    }

    // ============================================
    // 抽样：哈希取模采样 + 批处理比对
    // ============================================

    /** @return true=已定案（空采样场景，doCheck 不再走统一结论判定） */
    private boolean checkSampled(Connection srcConn, Connection tgtConn,
                               String srcTable, String tgtTable,
                               List<String> pkColumns, TableCheckResult r) throws SQLException {
        checkCancelled();
        List<List<Object>> pkValues =
                fetchSampledPkValues(srcConn, srcRef(srcTable), pkColumns, srcTable, r);
        r.setSampledRows(pkValues.size());
        if (progressListener != null && !pkValues.isEmpty()) {
            progressListener.onProgress(pkValues.size(), 0);
        }

        if (pkValues.isEmpty()) {
            // 源端为空表（或采样无结果）：确认目标端也为空才视为一致
            long tgtCnt = cfg.isCheckRowCount() ? r.getTgtRows() : countRows(tgtConn, tgtRef(tgtTable));
            if (tgtCnt == 0) {
                r.setStatus(TableCheckResult.STATUS_MATCH);
                r.setRowCountMatch(true);
            } else {
                r.setStatus(TableCheckResult.STATUS_DIFF);
                r.setRowCountMatch(false);
                r.setTgtRows(tgtCnt);
                r.getDiffs().add(TableCheckResult.DiffItem.rowCountDiff(
                        "目标端 " + tgtCnt + " 行、源端为空表 → 目标端多出 " + tgtCnt + " 行（源端缺失）"));
            }
            return true;
        }

        int batch = Math.max(1, cfg.getBatchSize());
        for (int start = 0; start < pkValues.size(); start += batch) {
            checkCancelled();
            mergeBatch(r, compareBatch(srcConn, tgtConn, srcTable, tgtTable, pkColumns,
                    pkValues.subList(start, Math.min(start + batch, pkValues.size()))));
            checkDiffLimit(r);
            if (progressListener != null) {
                progressListener.onProgress(pkValues.size(), Math.min(start + batch, pkValues.size()));
            }
        }
        return false;
    }

    /**
     * 抽样主键获取。
     * 非随机：前 N 行（保持原逻辑）。
     * 随机：哈希取模采样（MySQL CRC32 / Oracle ORA_HASH），按 MOD(hash, M)=0 抽样，
     * M = ceil(总行数/抽样数)——替代 ORDER BY RAND() 的全表 filesort，任意主键类型通用。
     */
    private List<List<Object>> fetchSampledPkValues(Connection conn, String tableRef,
                                                     List<String> pkColumns,
                                                     String srcTable, TableCheckResult r) throws SQLException {
        int n = Math.max(1, cfg.getSampleRows());
        if (!cfg.isRandomSample()) {
            // 前 N 行（保持原逻辑）
            String pkCol = joinPkColumns(pkColumns, srcIsOracle);
            String sql = srcIsOracle
                    ? "SELECT " + pkCol + " FROM " + tableRef + " WHERE ROWNUM <= " + n
                    : "SELECT " + pkCol + " FROM " + tableRef + " LIMIT " + n;
            return readPkList(conn, sql, pkColumns.size());
        }
        // 总行数（已对比过则复用结果）
        long total = cfg.isCheckRowCount() ? r.getSrcRows() : countRows(conn, tableRef);
        if (total <= 0) {
            return new ArrayList<>();
        }
        int m = (int) Math.max(1, (total + n - 1) / n);
        String hashExpr = hashExpr(pkColumns);
        String pkCol = joinPkColumns(pkColumns, srcIsOracle);
        String sql = srcIsOracle
                ? "SELECT " + pkCol + " FROM " + tableRef
                        + " WHERE MOD(" + hashExpr + ", " + m + ") = 0 AND ROWNUM <= " + n
                : "SELECT " + pkCol + " FROM " + tableRef
                        + " WHERE MOD(" + hashExpr + ", " + m + ") = 0 ORDER BY " + pkCol + " LIMIT " + n;
        List<List<Object>> res = readPkList(conn, sql, pkColumns.size());
        if (res.isEmpty()) {
            // 极端：哈希取模无命中（理论上仅 M 极小时），退化为前 N 行
            logger.info("[DataCheck] {} 哈希采样无命中，退化为前 {} 行采样", srcTable, n);
            String fallback = srcIsOracle
                    ? "SELECT " + pkCol + " FROM " + tableRef + " WHERE ROWNUM <= " + n
                    : "SELECT " + pkCol + " FROM " + tableRef + " LIMIT " + n;
            res = readPkList(conn, fallback, pkColumns.size());
        }
        return res;
    }

    /** 主键哈希表达式：单列直接哈希，复合列拼接后哈希 */
    private String hashExpr(List<String> pkColumns) {
        if (pkColumns.size() == 1) {
            String col = pkColName(pkColumns.get(0));
            return srcIsOracle ? "ORA_HASH(" + col + ")" : "CRC32(" + col + ")";
        }
        StringBuilder joined = new StringBuilder();
        for (int i = 0; i < pkColumns.size(); i++) {
            if (i > 0) {
                joined.append(srcIsOracle ? " || '|' || " : ", ");
            }
            joined.append(pkColName(pkColumns.get(i)));
        }
        return srcIsOracle
                ? "ORA_HASH(" + joined + ")"
                : "CRC32(CONCAT_WS('|', " + joined + "))";
    }

    // ============================================
    // 批处理比对：一批主键 → 两端 IN 查整行 → 批内比对 → 释放
    // ============================================

    /**
     * 批比对结果增量：调用方负责聚合到 TableCheckResult 与阈值检查。
     */
    private static class BatchStat {
        int matched;
        int diff;
        int missing;
        int repairedInsert;
        int repairedUpdate;
        int repairedDelete;
        final List<TableCheckResult.DiffPk> diffPks = new ArrayList<>();
        final List<TableCheckResult.DiffItem> diffs = new ArrayList<>();
    }

    /** 明细收集是否未满（跨分片共享计数）：超过 diffSampleLimit 后不再收集明细（计数器仍全量累加） */
    private boolean sampleNotFull() {
        int limit = cfg != null && cfg.getDiffSampleLimit() > 0 ? cfg.getDiffSampleLimit() : 100;
        return diffSampleCounter.get() < limit;
    }

    private BatchStat compareBatch(Connection srcConn, Connection tgtConn,
                                   String srcTable, String tgtTable,
                                   List<String> pkColumns, List<List<Object>> pkBatch) throws SQLException {
        BatchStat bs = new BatchStat();
        Map<String, Map<String, Object>> srcRows =
                fetchRowsByPk(srcConn, srcRef(srcTable), pkColumns, pkBatch, srcIsOracle, true);
        Map<String, Map<String, Object>> tgtRows =
                fetchRowsByPk(tgtConn, tgtRef(tgtTable), pkColumns, pkBatch, false, false);
        List<Map<String, Object>> toUpsert = inlineRepair ? new ArrayList<>() : null;
        try {
            for (List<Object> pkVals : pkBatch) {
                String pkKey = pkKeyOf(pkVals);
                Map<String, Object> tgtRow = tgtRows.get(pkKey);
                if (tgtRow == null) {
                    bs.missing++;
                    bs.diffPks.add(newPkDiff(pkVals, TableCheckResult.DiffPk.TYPE_TGT_MISSING));
                    if (inlineRepair) {
                        Map<String, Object> srcRow = srcRows.get(pkKey);
                        if (srcRow != null) {
                            toUpsert.add(srcRow);
                        }
                    }
                    if (sampleNotFull()) {
                        bs.diffs.add(TableCheckResult.DiffItem.missing(pkDisplay(pkVals)));
                        diffSampleCounter.incrementAndGet();
                    }
                    continue;
                }
                Map<String, Object> srcRow = srcRows.get(pkKey);
                if (srcRow == null) {
                    // 理论不可达：源端刚取出的主键
                    continue;
                }
                String srcHash = rowHash(srcRow, pkColumns);
                String tgtHash = rowHash(tgtRow, pkColumns);
                if (srcHash.equals(tgtHash)) {
                    bs.matched++;
                    continue;
                }
                bs.diff++;
                bs.diffPks.add(newPkDiff(pkVals, TableCheckResult.DiffPk.TYPE_TGT_DIFF));
                if (inlineRepair) {
                    toUpsert.add(srcRow);
                }
                if (cfg.isDetailDiff()) {
                    compareColumns(bs, pkDisplay(pkVals), srcRow, tgtRow);
                } else if (sampleNotFull()) {
                    bs.diffs.add(TableCheckResult.DiffItem.hashDiff(pkDisplay(pkVals)));
                    diffSampleCounter.incrementAndGet();
                }
            }
            // 批末 inline 修复（autocommit 逐批落库；失败则停用后续批修复，不影响校验）
            if (inlineRepair && !toUpsert.isEmpty()) {
                try {
                    // 取消后不得再开始一批 inline 写入；后续闭环会兜底复检。
                    checkCancelled();
                    writeLock.lock();
                    int[] counts;
                    try {
                        counts = CheckSupport.execUpsert(tgtConn, inlinePlan.upsertSql, toUpsert,
                                inlinePlan.writeCols, inlinePlan.sourceCols);
                    } finally {
                        writeLock.unlock();
                    }
                    // 先回填已实际写入的计数，再检查取消，避免数据已改但“已修复”未记上
                    bs.repairedInsert = counts[0];
                    bs.repairedUpdate = counts[1];
                    checkCancelled();
                } catch (SQLException e) {
                    logger.warn("[DataCheck] {} inline 修复失败（后续批停用，由修复闭环兜底）: {}", srcTable, e.getMessage());
                    inlineRepair = false;
                }
            }
        } finally {
            // 比对完成立即释放本批行数据（内存只驻留当前批）
            srcRows.clear();
            tgtRows.clear();
        }
        return bs;
    }

    /** 批增量聚合到表级结果（并行分片时多线程调用，以 r 为锁） */
    private void mergeBatch(TableCheckResult r, BatchStat bs) {
        if (bs == null) {
            return;
        }
        synchronized (r) {
            r.setMatchedRows(r.getMatchedRows() + bs.matched);
            r.setDiffRows(r.getDiffRows() + bs.diff);
            r.setMissingRows(r.getMissingRows() + bs.missing);
            r.setRepairedInsert(r.getRepairedInsert() + bs.repairedInsert);
            r.setRepairedUpdate(r.getRepairedUpdate() + bs.repairedUpdate);
            r.setRepairedDelete(r.getRepairedDelete() + bs.repairedDelete);
            if (!bs.diffPks.isEmpty()) {
                r.getDiffPkList().addAll(bs.diffPks);
            }
            if (!bs.diffs.isEmpty()) {
                r.getDiffs().addAll(bs.diffs);
            }
        }
    }

    /** 读主键列表的公共实现 */
    private List<List<Object>> readPkList(Connection conn, String sql, int pkSize) throws SQLException {
        List<List<Object>> res = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                List<Object> vals = new ArrayList<>(pkSize);
                for (int i = 1; i <= pkSize; i++) {
                    vals.add(rs.getObject(i));
                }
                res.add(vals);
            }
        }
        return res;
    }

    /** 主键列名（Oracle 大写、MySQL 反引号） */
    private String pkColName(String col) {
        return srcIsOracle ? col.toUpperCase() : "`" + col + "`";
    }

    // ============================================
    // 主键查询
    // ============================================

    private List<String> getOraclePk(Connection conn, String schema, String table) throws SQLException {
        String sql = "SELECT cc.column_name FROM all_constraints c"
                + " JOIN all_cons_columns cc ON c.constraint_name = cc.constraint_name AND c.owner = cc.owner"
                + " WHERE c.owner = ? AND c.table_name = ? AND c.constraint_type = 'P'"
                + " ORDER BY cc.position";
        return queryPk(conn, sql, schema.toUpperCase(), table);
    }

    private List<String> getMysqlPk(Connection conn, String database, String table) throws SQLException {
        String sql = "SELECT column_name FROM information_schema.key_column_usage"
                + " WHERE table_schema = ? AND table_name = ? AND constraint_name = 'PRIMARY'"
                + " ORDER BY ordinal_position";
        return queryPk(conn, sql, database, table);
    }

    private List<String> queryPk(Connection conn, String sql, String a, String b) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, a);
            ps.setString(2, b);
            try (ResultSet rs = ps.executeQuery()) {
                List<String> res = new ArrayList<>();
                while (rs.next()) {
                    res.add(rs.getString(1));
                }
                return res.isEmpty() ? null : res;
            }
        }
    }

    // ============================================
    // 行数
    // ============================================

    private long countRows(Connection conn, String tableRef) throws SQLException {
        checkCancelled();
        String sql = "SELECT COUNT(*) C FROM " + tableRef;
        try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getLong(1);
        }
    }

    // ============================================
    // IN 分批查整行
    // ============================================

    private Map<String, Map<String, Object>> fetchRowsByPk(Connection conn, String tableRef,
                                                           List<String> pkColumns,
                                                           List<List<Object>> pkValues,
                                                           boolean oracleSide,
                                                           boolean srcSide) throws SQLException {
        boolean mapped = !colMap.isEmpty();
        List<String> wherePk = srcSide ? pkColumns
                : (tgtPkColumns.isEmpty() ? pkColumns : tgtPkColumns);
        String selectList = "*";
        Map<String, String> tgtToSrc = null;
        if (mapped) {
            if (srcSide) {
                // 有映射：只取映射列（对比范围=映射列）；源端用源列名
                selectList = joinSelectCols(colMap.keySet(), oracleSide);
            } else {
                tgtToSrc = new java.util.HashMap<>();
                for (Map.Entry<String, String> e : colMap.entrySet()) {
                    tgtToSrc.put(e.getValue(), e.getKey());
                }
                selectList = joinSelectCols(colMap.values(), oracleSide);
            }
        }
        Map<String, Map<String, Object>> res = new LinkedHashMap<>();
        int batch = Math.max(1, cfg.getBatchSize());
        for (int start = 0; start < pkValues.size(); start += batch) {
            checkCancelled();
            List<List<Object>> part = pkValues.subList(start, Math.min(start + batch, pkValues.size()));
            String where = buildInWhere(wherePk, part, oracleSide);
            String sql = "SELECT " + selectList + " FROM " + tableRef + " WHERE " + where;
            try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
                int colCount = rs.getMetaData().getColumnCount();
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= colCount; i++) {
                        String label = rs.getMetaData().getColumnLabel(i).toUpperCase();
                        // 目标端行 key 统一归一为源列名（逻辑列名），hash/逐列 diff 自动对齐
                        String key = (!srcSide && tgtToSrc != null)
                                ? tgtToSrc.getOrDefault(label, label) : label;
                        row.put(key, rs.getObject(i));
                    }
                    List<Object> vals = new ArrayList<>(pkColumns.size());
                    for (String pk : pkColumns) {
                        vals.add(row.get(pk.toUpperCase()));
                    }
                    res.put(pkKeyOf(vals), row);
                }
            }
        }
        return res;
    }

    /** SELECT 列清单拼接（Oracle 大写裸列名 / MySQL 反引号） */
    private String joinSelectCols(java.util.Collection<String> cols, boolean oracleSide) {
        StringBuilder sb = new StringBuilder();
        for (String c : cols) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(oracleSide ? c.toUpperCase() : "`" + c.replace("`", "``") + "`");
        }
        return sb.toString();
    }

    /** 源主键 → 目标端主键列名（映射优先，未映射同名） */
    private List<String> mapPkToTgt(List<String> pk) {
        if (colMap.isEmpty()) {
            return pk;
        }
        List<String> res = new ArrayList<>(pk.size());
        for (String p : pk) {
            String t = colMap.get(p.toUpperCase());
            res.add(t != null ? t : p.toUpperCase());
        }
        return res;
    }

    private String buildInWhere(List<String> pkColumns, List<List<Object>> batch, boolean oracleSide) {
        if (pkColumns.size() == 1) {
            String col = oracleSide ? pkColumns.get(0).toUpperCase() : "`" + pkColumns.get(0) + "`";
            StringBuilder sb = new StringBuilder(col).append(" IN (");
            for (int i = 0; i < batch.size(); i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                sb.append(toSqlLiteral(batch.get(i).get(0)));
            }
            return sb.append(")").toString();
        }
        StringBuilder colList = new StringBuilder();
        for (int i = 0; i < pkColumns.size(); i++) {
            if (i > 0) {
                colList.append(", ");
            }
            colList.append(oracleSide ? pkColumns.get(i).toUpperCase() : "`" + pkColumns.get(i) + "`");
        }
        StringBuilder sb = new StringBuilder();
        for (List<Object> vals : batch) {
            if (sb.length() > 0) {
                sb.append(" OR ");
            }
            sb.append("(").append(colList).append(") = (");
            for (int i = 0; i < vals.size(); i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                sb.append(toSqlLiteral(vals.get(i)));
            }
            sb.append(")");
        }
        return sb.toString();
    }

    // ============================================
    // 行 hash 与逐列对比
    // ============================================

    private String rowHash(Map<String, Object> row, List<String> pkColumns) {
        TreeMap<String, String> sorted = new TreeMap<>();
        for (Map.Entry<String, Object> e : row.entrySet()) {
            boolean isPk = false;
            for (String pk : pkColumns) {
                if (pk.toUpperCase().equals(e.getKey().toUpperCase())) {
                    isPk = true;
                    break;
                }
            }
            if (!isPk) {
                sorted.put(e.getKey().toUpperCase(),
                        ValueNormalizer.encode(e.getValue()));
            }
        }
        StringBuilder raw = new StringBuilder();
        for (Map.Entry<String, String> e : sorted.entrySet()) {
            if (raw.length() > 0) {
                raw.append("||");
            }
            raw.append(e.getKey()).append("=").append(e.getValue());
        }
        return ValueNormalizer.md5(raw.toString());
    }

    private void compareColumns(BatchStat bs, String pkText,
                                 Map<String, Object> srcRow, Map<String, Object> tgtRow) {
        TreeMap<String, Object> all = new TreeMap<>(srcRow);
        for (String k : tgtRow.keySet()) {
            if (!srcRow.containsKey(k)) {
                all.put(k, tgtRow.get(k));
            }
        }
        for (Map.Entry<String, Object> e : all.entrySet()) {
            String col = e.getKey();
            String srcNorm = ValueNormalizer.normalize(srcRow.get(col));
            String tgtNorm = ValueNormalizer.normalize(tgtRow.get(col));
            boolean same = (srcNorm == null) == (tgtNorm == null)
                    && (srcNorm == null || srcNorm.equals(tgtNorm));
            if (!same && sampleNotFull()) {
                bs.diffs.add(TableCheckResult.DiffItem.valueDiff(pkText, col,
                        display(srcRow.get(col)), display(tgtRow.get(col))));
                diffSampleCounter.incrementAndGet();
            }
        }
    }

    // ============================================
    // 工具
    // ============================================

    private String srcRef(String table) {
        return srcIsOracle
                ? srcSchema + ".\"" + table.replace("\"", "\"\"") + "\""
                : "`" + srcSchema + "`.`" + table.replace("`", "``") + "`";
    }

    private String tgtRef(String table) {
        return "`" + tgtDatabase + "`.`" + table.replace("`", "``") + "`";
    }

    private String joinPkColumns(List<String> cols, boolean oracleSide) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(oracleSide ? cols.get(i).toUpperCase() : "`" + cols.get(i) + "`");
        }
        return sb.toString();
    }

    private String pkKeyOf(List<Object> vals) {
        StringBuilder sb = new StringBuilder();
        for (Object v : vals) {
            if (sb.length() > 0) {
                sb.append("||");
            }
            sb.append(ValueNormalizer.encode(v));
        }
        return sb.toString();
    }

    /**
     * 主键可读展示：单列返回原值，复合主键返回 (值1,值2)（无空格），空值 (空)。
     */
    private String pkDisplay(List<Object> pkVals) {
        if (pkVals == null || pkVals.isEmpty()) {
            return "(空)";
        }
        if (pkVals.size() == 1) {
            return display(pkVals.get(0));
        }
        StringBuilder sb = new StringBuilder("(");
        for (int i = 0; i < pkVals.size(); i++) {
            if (i > 0) {
                sb.append(",");
            }
            sb.append(display(pkVals.get(i)));
        }
        sb.append(")");
        return sb.toString();
    }

    /**
     * 主键值转 SQL 字面量（数值直接拼，字符串/时间带引号）。
     */
    private String toSqlLiteral(Object v) {
        if (v == null) {
            return "NULL";
        }
        if (v instanceof java.math.BigDecimal) {
            return ((java.math.BigDecimal) v).toPlainString();
        }
        if (v instanceof Number) {
            return v.toString();
        }
        if (v instanceof Boolean) {
            return ((Boolean) v) ? "1" : "0";
        }
        if (v instanceof Timestamp) {
            return "'" + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format((Timestamp) v)
                    + microSuffix((Timestamp) v) + "'";
        }
        if (v instanceof byte[] || v instanceof Clob) {
            String decoded = ValueNormalizer.normalize(v);
            return "'" + (decoded == null ? "" : decoded.replace("'", "''")) + "'";
        }
        return "'" + v.toString().replace("'", "''") + "'";
    }

    private String microSuffix(Timestamp ts) {
        if (ts.getNanos() > 0) {
            return String.format(".%06d", ts.getNanos() / 1000);
        }
        return "";
    }

    private String display(Object v) {
        if (v == null) {
            return "(空)";
        }
        if (v instanceof Timestamp) {
            return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format((Timestamp) v) + microSuffix((Timestamp) v);
        }
        if (v instanceof Clob) {
            String s = ValueNormalizer.normalize(v);
            return s == null ? "(空)" : s;
        }
        if (v instanceof byte[]) {
            String s = ValueNormalizer.normalize(v);
            return s == null ? "(空)" : s;
        }
        return v.toString();
    }

    private void checkCancelled() {
        if (cancelHook != null) {
            cancelHook.run();
        }
    }

    // ============================================
    // EXTRA 检测：反向 keyset 扫描目标端主键，定位目标端增多行
    // ============================================

    /**
     * 反向扫描目标端（固定 MySQL）主键，逐批 IN 查源端，源端不存在的即为目标端增多行。
     * keyset 逐批推进 + 差异阈值检查，内存只驻留当前批。
     * 开启 inline 修复且 repairDeleteExtra=true 时，批内直接 DELETE 多余行并累计 repairedDelete；
     * 未开启删除时只检测并记录明细，不执行任何删除。
     */
    private void checkExtraStreaming(Connection srcConn, Connection tgtConn,
                                     String srcTable, String tgtTable,
                                     List<String> pkColumns, TableCheckResult r) throws SQLException {
        int batch = Math.max(1, cfg.getBatchSize());
        List<Object> cursor = null;
        int stall = 0;
        String tgtPkRef = tgtRef(tgtTable);
        String srcRef = srcRef(srcTable);
        List<String> scanPk = tgtPkColumns.isEmpty() ? pkColumns : tgtPkColumns;
        while (true) {
            checkCancelled();
            List<List<Object>> pkBatch =
                    CheckSupport.fetchNextPkBatch(tgtConn, tgtPkRef,
                            scanPk, cursor, batch, false);
            if (pkBatch.isEmpty()) {
                break;
            }
            List<Object> newCursor = pkBatch.get(pkBatch.size() - 1);
            if (cursor != null && pkKeyOf(newCursor).equals(pkKeyOf(cursor))) {
                // 保险丝：游标未推进 → 中止 EXTRA 检测，防死循环
                if (++stall >= 2) {
                    throw new SQLException("目标端主键游标停滞，已中止 EXTRA 检测，请反馈表结构与主键类型");
                }
            } else {
                stall = 0;
            }
            cursor = newCursor;

            Map<String, Map<String, Object>> srcRows =
                    fetchRowsByPk(srcConn, srcRef, pkColumns, pkBatch, srcIsOracle, true);
            List<List<Object>> toDelete = new ArrayList<>();
            try {
                for (List<Object> pkVals : pkBatch) {
                    if (!srcRows.containsKey(pkKeyOf(pkVals))) {
                        r.setExtraRows(r.getExtraRows() + 1);
                        r.getDiffPkList().add(newPkDiff(pkVals, TableCheckResult.DiffPk.TYPE_TGT_EXTRA));
                        if (sampleNotFull()) {
                            r.getDiffs().add(TableCheckResult.DiffItem.extra(pkDisplay(pkVals),
                                    "目标端多余，源端不存在"));
                            diffSampleCounter.incrementAndGet();
                        }
                        toDelete.add(pkVals);
                        checkDiffLimit(r);
                    }
                }
            } finally {
                srcRows.clear();
            }
            // inline 删除：仅当开启自动修复且显式开启删除多余行时执行
            if (inlineRepair && cfg.isRepairDeleteExtra() && !toDelete.isEmpty()) {
                try {
                    checkCancelled();
                    String where = CheckSupport.buildInWhere(scanPk, toDelete, false);
                    writeLock.lock();
                    int deleted;
                    try (PreparedStatement ps = tgtConn.prepareStatement(
                            "DELETE FROM " + tgtPkRef + " WHERE " + where)) {
                        deleted = ps.executeUpdate();
                    } finally {
                        writeLock.unlock();
                    }
                    // 先回填计数，再检查取消
                    r.setRepairedDelete(r.getRepairedDelete() + deleted);
                    checkCancelled();
                } catch (SQLException e) {
                    logger.warn("[DataCheck] {} inline 删除失败（后续批停用删除，由修复闭环兜底）: {}",
                            srcTable, e.getMessage());
                    inlineRepair = false;
                }
            }
            // EXTRA 阶段阈值检查按分片阈值外的累计口径保持一致（missing+diff+extra）
        }
        r.setExtraScanDone(true);
    }
}
