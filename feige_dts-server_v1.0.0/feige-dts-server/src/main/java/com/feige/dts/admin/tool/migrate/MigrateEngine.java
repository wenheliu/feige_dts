package com.feige.dts.admin.tool.migrate;

import com.feige.dts.admin.dto.MigrateConfig;
import com.feige.dts.admin.dto.TableMapping;
import com.feige.dts.admin.entity.JobDatasource;
import com.feige.dts.admin.tool.ddl.JdbcSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 数据迁移引擎（run 级，一期：全量，双向）。
 * <p>
 * 方向由源数据源类型决定：源=Oracle 为正向（Oracle→MySQL），源=MySQL 为反向（MySQL→Oracle）。
 * 一致性快照：
 *   正向 —— run 启动取一次 CURRENT_SCN，全部 SELECT 统一 AS OF SCN（表间天然同一时刻，可并发）；
 *   反向 —— 单读连接 START TRANSACTION WITH CONSISTENT SNAPSHOT（严格同一快照，表串行）。
 * 水位记录（为二期增量衔接）：正向记 last_scn，反向记 binlog(file,pos)。
 * 预检：目标表不存在直接判失败（可先用 DDL 转换模块建表）。
 *
 * @Version 2.1.2
 */
public class MigrateEngine {

    private static final Logger logger = LoggerFactory.getLogger(MigrateEngine.class);

    public static class MigrateCancelledException extends RuntimeException {
    }

    /**
     * 取消句柄
     */
    public static class RunHandle {
        private volatile boolean cancelled = false;
        private volatile boolean terminated = false;

        public void cancel() {
            cancelled = true;
        }

        /** 终止：语义 = 取消当前执行 + 任务禁止再启动（终态 STOPPED） */
        public void terminate() {
            terminated = true;
            cancelled = true;
        }

        public boolean isCancelled() {
            return cancelled;
        }

        public boolean isTerminated() {
            return terminated;
        }
    }

    /**
     * 进度回调（service 层实现落库；回调异常不影响迁移）
     */
    public interface ProgressSink {
        void onProgress(String srcTable, long totalRows, long doneRows);

        void onTableDone(String srcTable, boolean success, long doneRows, String error, long costMs);

        /**
         * 快照 SCN 确定（run 启动、表迁移开始前，正向 SNAPSHOT 模式）：
         * 调用方应立即落 run.start_scn —— 二期增量起点的 run 级凭证
         */
        default void onSnapshotScn(Long scn) {
        }
    }

    /**
     * run 级汇总
     */
    public static class RunSummary {
        public int total;
        public int success;
        public int failed;
        public long totalRows;
        public String status = "RUNNING";
        public String errorMsg;
        public Long scn;
        public String binlogFile;
        public Long binlogPos;
    }

    public static boolean isOracle(JobDatasource ds) {
        return "oracle".equalsIgnoreCase(ds.getDatasource());
    }

    /**
     * MySQL JDBC URL 性能调优参数（幂等追加）：
     * rewriteBatchedStatements=true（批量写合并提交，性能关键）；
     * useSSL=false（禁用连接加密，大表迁移省 10~20% 加解密开销，内网可关）。
     * 非 MySQL URL 原样返回。
     */
    public static JobDatasource withRewriteBatch(JobDatasource ds) {
        String url = ds.getJdbcUrl();
        if (url == null || !url.toLowerCase().startsWith("jdbc:mysql")) {
            return ds;
        }
        String lower = url.toLowerCase();
        StringBuilder extra = new StringBuilder();
        if (!lower.contains("rewritebatchedstatements")) {
            extra.append("rewriteBatchedStatements=true");
        }
        if (!lower.contains("usessl")) {
            if (extra.length() > 0) {
                extra.append('&');
            }
            extra.append("useSSL=false");
        }
        if (extra.length() == 0) {
            return ds;
        }
        // 全字段拷贝后仅改 URL：只拷连接四件套会丢 datasource 等字段，
        // 后续拿 copy 判数据源类型（isOracle）将静默判错
        JobDatasource copy = new JobDatasource();
        org.springframework.beans.BeanUtils.copyProperties(ds, copy);
        copy.setJdbcUrl(url + (url.contains("?") ? "&" : "?") + extra);
        return copy;
    }

    /**
     * 正向快照读：取 CURRENT_SCN。权限不足时给出授权提示。
     */
    public static Long currentScn(JobDatasource src) {
        try (JdbcSession session = JdbcSession.open(src);
             Statement st = session.get().createStatement();
             ResultSet rs = st.executeQuery("SELECT CURRENT_SCN FROM V$DATABASE")) {
            rs.next();
            long scn = rs.getLong(1);
            logger.info("[Migrate] 一致性快照读 SCN={}", scn);
            return scn;
        } catch (Exception e) {
            throw new IllegalArgumentException("查询 Oracle CURRENT_SCN 失败（一致性快照读需要授权）："
                    + "GRANT SELECT ON V_$DATABASE TO 迁移账号"
                    + "（或 GRANT SELECT ANY DICTIONARY）。原因：" + e.getMessage());
        }
    }

    /**
     * 反向快照读：REPEATABLE READ + 一致性快照。
     */
    public static void setupMysqlSnapshot(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("SET SESSION TRANSACTION ISOLATION LEVEL REPEATABLE READ");
            st.execute("START TRANSACTION WITH CONSISTENT SNAPSHOT");
        }
    }

    /**
     * 反向快照读：记录 binlog 位点（二期增量水位）。无 REPLICATION 权限时跳过（warn）。
     */
    public static String[] showMasterStatus(Connection conn) {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SHOW MASTER STATUS")) {
            if (rs.next()) {
                return new String[]{rs.getString(1), rs.getString(2)};
            }
            return null;
        } catch (Exception e) {
            logger.warn("[Migrate] 记录 binlog 位点失败（不影响全量；二期增量需授权 REPLICATION CLIENT）：{}", e.getMessage());
            return null;
        }
    }

    /**
     * 批量查目标端已存在的表。
     */
    public static Set<String> existingTables(JobDatasource ds, String schema, List<String> tables) throws SQLException {
        Set<String> res = new HashSet<>();
        if (tables == null || tables.isEmpty()) {
            return res;
        }
        boolean oracle = isOracle(ds);
        try (JdbcSession session = JdbcSession.open(ds)) {
            // IN 分片（Oracle 限 1000）
            for (int from = 0; from < tables.size(); from += 500) {
                List<String> part = tables.subList(from, Math.min(from + 500, tables.size()));
                StringBuilder sql = new StringBuilder(oracle
                        ? "SELECT TABLE_NAME FROM ALL_TABLES WHERE OWNER = ? AND TABLE_NAME IN ("
                        : "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA = ? AND TABLE_NAME IN (");
                for (int i = 0; i < part.size(); i++) {
                    sql.append(i == 0 ? "?" : ", ?");
                }
                sql.append(")");
                try (PreparedStatement ps = session.get().prepareStatement(sql.toString())) {
                    ps.setString(1, schema);
                    for (int i = 0; i < part.size(); i++) {
                        ps.setString(2 + i, oracle ? part.get(i).toUpperCase() : part.get(i));
                    }
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            res.add(oracle ? rs.getString(1).toUpperCase() : rs.getString(1));
                        }
                    }
                }
            }
        }
        return res;
    }

    // ==================== run 执行 ====================

    private final JobDatasource src;
    private final JobDatasource tgt;
    private final boolean srcIsOracle;
    private final String srcSchema;
    private final String tgtSchema;
    private final MigrateConfig cfg;
    private final String readMode;
    private final RunHandle handle;
    private final ProgressSink serviceSink;

    public MigrateEngine(JobDatasource src, JobDatasource tgt, String srcSchema, String tgtSchema,
                         MigrateConfig cfg, String readMode, RunHandle handle, ProgressSink serviceSink) {
        // MySQL URL 统一调优（rewriteBatchedStatements + useSSL=false），引擎内全部连接生效
        this.src = withRewriteBatch(src);
        this.tgt = withRewriteBatch(tgt);
        this.srcIsOracle = isOracle(src);
        this.srcSchema = srcSchema;
        this.tgtSchema = tgtSchema;
        this.cfg = cfg;
        this.readMode = readMode == null ? "SNAPSHOT" : readMode;
        this.handle = handle;
        this.serviceSink = serviceSink;
    }

    public RunSummary migrateFull(List<TableMapping> mappings) {
        RunSummary s = new RunSummary();
        s.total = mappings.size();
        AtomicInteger successCount = new AtomicInteger();
        AtomicInteger failedCount = new AtomicInteger();
        java.util.concurrent.atomic.AtomicLong rowsCount = new java.util.concurrent.atomic.AtomicLong();
        // 未完成表登记：收到终态回调即移除；run 结束时残留的（取消/异常未开始）在出口补记失败终态
        final java.util.concurrent.ConcurrentHashMap<String, TableMapping> unfinished = new java.util.concurrent.ConcurrentHashMap<>();
        for (TableMapping m : mappings) {
            if (m.getSrcTable() != null) {
                unfinished.put(m.getSrcTable(), m);
            }
        }
        // 计数包装：表完成时先计数再转发 service 落库
        ProgressSink sink = new ProgressSink() {
            @Override
            public void onSnapshotScn(Long scn) {
                serviceSink.onSnapshotScn(scn);
            }

            @Override
            public void onProgress(String srcTable, long totalRows, long doneRows) {
                serviceSink.onProgress(srcTable, totalRows, doneRows);
            }

            @Override
            public void onTableDone(String srcTable, boolean success, long doneRows, String error, long costMs) {
                if (srcTable != null) {
                    unfinished.remove(srcTable);
                }
                if (success) {
                    successCount.incrementAndGet();
                } else {
                    failedCount.incrementAndGet();
                }
                rowsCount.addAndGet(doneRows);
                serviceSink.onTableDone(srcTable, success, doneRows, error, costMs);
            }
        };
        try {
            // 1. 目标表存在性预检：缺失表直接判失败，不进线程池
            List<String> names = new ArrayList<>(mappings.size());
            for (TableMapping m : mappings) {
                names.add(m.getTgtTable());
            }
            // 预检匹配大小写不敏感：归一化大写比较（Oracle 默认大写存储 / MySQL 默认小写存储，双向兼容）
            Set<String> existing = new HashSet<>();
            for (String e : existingTables(tgt, tgtSchema, names)) {
                existing.add(e.toUpperCase());
            }
            List<TableMapping> todo = new ArrayList<>(mappings.size());
            for (TableMapping m : mappings) {
                boolean hit = m.getTgtTable() != null && existing.contains(m.getTgtTable().toUpperCase());
                if (hit) {
                    todo.add(m);
                } else {
                    String err = "目标表不存在：" + tgtSchema + "." + m.getTgtTable() + "（可先用 DDL 转换模块建表）";
                    logger.warn("[Migrate] {}", err);
                    sink.onTableDone(m.getSrcTable(), false, 0, err, 0);
                }
            }
            checkCancelled();

            // 2. 快照准备 + 读连接策略
            Long scn = null;
            Connection sharedRead = null;
            JdbcSession sharedSession = null;
            boolean snapshot = "SNAPSHOT".equals(readMode);
            if (snapshot && srcIsOracle) {
                // 闪回 retry：锚定原 full run 的快照 SCN（AS OF SCN），重跑表与其余成功表同一快照点
                scn = cfg.getAsOfScn() != null ? cfg.getAsOfScn() : currentScn(src);
                s.scn = scn;
                // 立即回调：调用方落 run.start_scn（增量起点凭证，先落库再迁数据）
                sink.onSnapshotScn(scn);
            } else if (snapshot) {
                // 反向快照：整个 run 共用一个读连接（严格同一快照视图，表串行）
                sharedSession = JdbcSession.open(src);
                sharedRead = sharedSession.get();
                setupMysqlSnapshot(sharedRead);
                String[] pos = showMasterStatus(sharedRead);
                if (pos != null) {
                    s.binlogFile = pos[0];
                    try {
                        s.binlogPos = Long.parseLong(pos[1]);
                    } catch (NumberFormatException ignore) {
                        // 位点非数字（GTID 模式），跳过
                    }
                }
            }
            checkCancelled();

            // 3. 表级迁移：反向快照串行，其余并发
            try {
                if (sharedRead != null) {
                    for (TableMapping m : todo) {
                        checkCancelled();
                        new TableMigrator(src, tgt, srcSchema, tgtSchema, cfg, handle, sink)
                                .migrateOne(m, sharedRead, scn);
                    }
                } else {
                    int concurrency = Math.max(1, cfg.getConcurrency() == null ? 3 : cfg.getConcurrency());
                    ExecutorService pool = Executors.newFixedThreadPool(concurrency);
                    List<Future<?>> futures = new ArrayList<>(todo.size());
                    final Long scnRef = scn;
                    for (TableMapping m : todo) {
                        futures.add(pool.submit(() -> {
                            // 正向：每表独立读连接（AS OF SCN 与连接无关，多连接同一时刻）
                            // 反向 NORMAL：每表独立读连接（普通读）
                            try (JdbcSession rs = JdbcSession.open(src)) {
                                new TableMigrator(src, tgt, srcSchema, tgtSchema, cfg, handle, sink)
                                        .migrateOne(m, rs.get(), scnRef);
                            } catch (SQLException e) {
                                // 打开连接失败必须在此收敛表终态并计入失败：
                                // 上抛只会被 f.get() 记日志，漏计数会导致 run 假成功 + 表记录残留 RUNNING
                                String err = "打开源连接失败: " + e.getMessage();
                                logger.error("[Migrate] 表 {} 打开源连接失败: {}", m.getSrcTable(), e.getMessage());
                                sink.onTableDone(m.getSrcTable(), false, 0, err, 0);
                            }
                        }));
                    }
                    for (Future<?> f : futures) {
                        try {
                            f.get();
                        } catch (Exception e) {
                            Throwable c = e.getCause();
                            while (c != null && !(c instanceof MigrateCancelledException) && c.getCause() != null) {
                                c = c.getCause();
                            }
                            if (c instanceof MigrateCancelledException) {
                                s.status = "CANCELED";
                            } else if (c != null) {
                                logger.error("[Migrate] 表迁移失败: {}", c.getMessage());
                            }
                        }
                    }
                    pool.shutdown();
                }
            } finally {
                if (sharedSession != null) {
                    sharedSession.close();
                }
            }

            // 4. 汇总
            s.success = successCount.get();
            s.failed = failedCount.get();
            s.totalRows = rowsCount.get();
            if ("CANCELED".equals(s.status)) {
                s.errorMsg = "已取消（成功 " + s.success + " / 共 " + s.total + " 表）";
            } else if (s.failed > 0) {
                s.status = "FAILED";
                s.errorMsg = s.success + " 张成功，" + s.failed + " 张失败（详见表级明细）";
            } else {
                s.status = "SUCCESS";
            }
        } catch (MigrateCancelledException e) {
            s.status = "CANCELED";
            s.errorMsg = "已取消";
        } catch (Exception e) {
            s.status = "FAILED";
            s.errorMsg = e.getMessage();
        }
        // 兜底收敛：取消/异常发生时未开始的表不会再有任何回调，
        // 不补记会残留 PENDING（run 已终态但表永远停在待迁移）且 run 计数不齐
        if (!unfinished.isEmpty()) {
            String err = "CANCELED".equals(s.status)
                    ? "已取消（未开始）" : "未执行（run 异常终止: " + s.errorMsg + "）";
            for (TableMapping m : unfinished.values()) {
                logger.warn("[Migrate] 表 {} 未收敛终态，补记失败: {}", m.getSrcTable(), err);
                sink.onTableDone(m.getSrcTable(), false, 0, err, 0);
            }
        }
        return s;
    }

    private void checkCancelled() {
        if (handle != null && handle.isCancelled()) {
            throw new MigrateCancelledException();
        }
    }
}
