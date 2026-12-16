package com.feige.dts.admin.tool.migrate;

import com.feige.dts.admin.dto.ColumnMapping;
import com.feige.dts.admin.dto.MigrateConfig;
import com.feige.dts.admin.dto.TableMapping;
import com.feige.dts.admin.entity.JobDatasource;
import com.feige.dts.admin.tool.ddl.JdbcSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import oracle.jdbc.OracleTypes;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 单表全量迁移器（双向）。
 * <p>
 * 读端：SELECT * 流式游标（Oracle fetchSize 预取 / MySQL fetchSize=Integer.MIN_VALUE），
 * 列名与类型取自 ResultSetMetaData，不依赖主键与分页 SQL。
 * 写端：批量 INSERT（MySQL 连接自动追加 rewriteBatchedStatements=true），
 * 每 batchSize 行 executeBatch + commit。
 * 进度：COUNT 分母 + 批间累加 done_rows（节流回调）；协作式取消（RunHandle）。
 *
 * @Version 2.1.2
 */
public class TableMigrator {

    private static final Logger logger = LoggerFactory.getLogger(TableMigrator.class);

    /**
     * 进度节流步长：每 N 行回调一次
     */
    private static final int PROGRESS_STEP = 5000;

    private final JobDatasource src;
    private final JobDatasource tgt;
    private final boolean srcIsOracle;
    private final String srcSchema;
    private final String tgtSchema;
    private final MigrateConfig cfg;
    private final MigrateEngine.RunHandle handle;
    private final MigrateEngine.ProgressSink sink;

    public TableMigrator(JobDatasource src, JobDatasource tgt,
                         String srcSchema, String tgtSchema,
                         MigrateConfig cfg, MigrateEngine.RunHandle handle, MigrateEngine.ProgressSink sink) {
        this.src = src;
        this.tgt = tgt;
        this.srcIsOracle = MigrateEngine.isOracle(src);
        this.srcSchema = srcSchema;
        this.tgtSchema = tgtSchema;
        this.cfg = cfg;
        this.handle = handle;
        this.sink = sink;
    }

    /**
     * 迁移一张表。readConn 由 run 级复用（反向快照读共用同一连接保证同一快照）。
     * 正向（Oracle 源）且配置 tableShards>1 时优先按主键分片并行；其余走表内串行。
     * 失败/取消不抛出（由调用方计数），取消向上传播 MigrateCancelledException。
     */
    public void migrateOne(TableMapping m, Connection readConn, Long scn) {
        if (tableShards(m) > 1 && srcIsOracle) {
            String pk = singlePk(m);
            if (pk != null) {
                migrateSharded(m, pk, readConn, scn);
                return;
            }
        }
        migrateSerial(m, readConn, scn);
    }

    /**
     * 表内串行迁移（原路径：单读连接流式 + 单写连接批量）。
     */
    private void migrateSerial(TableMapping m, Connection readConn, Long scn) {
        String srcTable = m.getSrcTable();
        long begin = System.currentTimeMillis();
        long doneRows = 0;
        long lastNotified = 0;
        checkCancelled();
        // 字段映射（空 = 全列同名隐式映射，SELECT * 按元数据列名）
        List<ColumnMapping> colMap = m.getColumns();
        boolean mapped = colMap != null && !colMap.isEmpty();
        String[] mappedSrc = null;
        String[] mappedTgt = null;
        if (mapped) {
            mappedSrc = new String[colMap.size()];
            mappedTgt = new String[colMap.size()];
            for (int i = 0; i < colMap.size(); i++) {
                mappedSrc[i] = colMap.get(i).getSrcColumn();
                mappedTgt[i] = colMap.get(i).getTgtColumn();
            }
        }
        try {
            long total = countTable(readConn, srcTable, scn);
            sink.onProgress(srcTable, total, 0);

            try (JdbcSession ws = openTgtSession()) {
                Connection wc = ws.get();
                if (Boolean.TRUE.equals(cfg.getTruncate())) {
                    exec(wc, truncateSql(srcIsOracle, tgtSchema, m.getTgtTable()));
                }

                // Statement 一并 try-with-resources：反向快照多表共用读连接，
                // 不关会在共享连接上逐表泄漏 Statement（直到 run 结束随连接关闭才释放）
                try (Statement st = readConn.createStatement(
                        ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
                    if (srcIsOracle) {
                        st.setFetchSize(fetchSize());
                        enableLobPrefetch(st);
                    } else {
                        // MySQL 流式读要求 fetchSize=Integer.MIN_VALUE
                        st.setFetchSize(Integer.MIN_VALUE);
                    }
                    try (ResultSet rs = st.executeQuery(mapped
                            ? selectSql(srcTable, scn, mappedSrc) : selectSql(srcTable, scn))) {
                        ResultSetMetaData md = rs.getMetaData();
                        int colCount = md.getColumnCount();
                        String[] colNames = new String[colCount];
                        int[] colTypes = new int[colCount];
                        for (int i = 0; i < colCount; i++) {
                            colNames[i] = md.getColumnLabel(i + 1);
                            colTypes[i] = md.getColumnType(i + 1);
                        }

                        wc.setAutoCommit(false);
                        // 映射模式：INSERT 用映射的目标列（与 SELECT 列按位置一一对应）
                        String insert = insertSql(mapped ? mappedTgt : colNames, m.getTgtTable());
                        try (PreparedStatement ps = wc.prepareStatement(insert)) {
                            long batchRows = 0;
                            while (rs.next()) {
                                checkCancelled();
                                for (int i = 0; i < colCount; i++) {
                                    ps.setObject(i + 1, readValue(rs, i + 1, colTypes[i]));
                                }
                                ps.addBatch();
                                batchRows++;
                                if (batchRows >= batchSize(m)) {
                                    ps.executeBatch();
                                    wc.commit();
                                    doneRows += batchRows;
                                    batchRows = 0;
                                    if (doneRows - lastNotified >= PROGRESS_STEP) {
                                        sink.onProgress(srcTable, total, doneRows);
                                        lastNotified = doneRows;
                                    }
                                }
                            }
                            if (batchRows > 0) {
                                ps.executeBatch();
                                wc.commit();
                                doneRows += batchRows;
                            }
                        } finally {
                            // 先回滚未提交批次再恢复自动提交：
                            // setAutoCommit(true) 会隐式提交未 commit 的半批数据（重跑会主键冲突/重复）
                            try {
                                wc.rollback();
                            } catch (Exception ignore) {
                                // 连接已异常时忽略，由连接关闭兜底
                            }
                            try {
                                wc.setAutoCommit(true);
                            } catch (Exception ignore) {
                            }
                        }
                    }
                }
            }
            long cost = System.currentTimeMillis() - begin;
            logger.info("[Migrate] {} -> {} 完成：{} 行，{} ms", srcTable, m.getTgtTable(), doneRows, cost);
            sink.onTableDone(srcTable, true, doneRows, null, cost);
        } catch (MigrateEngine.MigrateCancelledException e) {
            long cost = System.currentTimeMillis() - begin;
            sink.onTableDone(srcTable, false, doneRows,
                    "已取消（已迁移 " + doneRows + " 行）", cost);
            throw e;
        } catch (Exception e) {
            long cost = System.currentTimeMillis() - begin;
            String err = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            logger.error("[Migrate] 表 {} 迁移失败: {}", srcTable, err);
            sink.onTableDone(srcTable, false, doneRows, err, cost);
        } catch (Throwable t) {
            // Error 级兜底（如 OutOfMemoryError）：catch(Exception) 接不住，
            // 不收敛表状态会永久残留 RUNNING（run 已结束但表显示迁移中）
            long cost = System.currentTimeMillis() - begin;
            String msg = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
            String err = "致命错误 " + t.getClass().getSimpleName() + ": " + msg
                    + (t instanceof OutOfMemoryError ? "（JVM 内存不足）" : "");
            logger.error("[Migrate] 表 {} 迁移致命错误: {}", srcTable, err);
            try {
                sink.onTableDone(srcTable, false, doneRows, err, cost);
            } catch (Throwable ignore) {
                // OOM 后尽力收敛终态，失败也不再向上抛
            }
        }
    }

    // ==================== 主键分片并行（正向大表提速） ====================

    /**
     * 分片下限行数：小于该行数的表不值得分片，走串行
     */
    private static final long SHARD_MIN_ROWS = 100_000L;

    /**
     * 正向（Oracle 源）按主键范围分片并行：
     * 每片独立读连接（AS OF SCN 与连接无关，各片同一时刻）+ 独立写连接；
     * 任一片失败/取消则中止其余片（aborted 标志），整表记一次终态。
     */
    private void migrateSharded(TableMapping m, String pk, Connection readConn, Long scn) {
        String srcTable = m.getSrcTable();
        long begin = System.currentTimeMillis();
        checkCancelled();
        try {
            // 主键范围 + 行数：空表 / 非数值主键 / 小表退回串行
            java.math.BigDecimal[] range = pkRange(readConn, m, pk, scn);
            long total = countTable(readConn, srcTable, scn);
            if (range == null || total < SHARD_MIN_ROWS) {
                try (JdbcSession s = JdbcSession.open(src)) {
                    migrateSerial(m, s.get(), scn);
                }
                return;
            }
            sink.onProgress(srcTable, total, 0);

            // truncate 用独立短连接，不占分片写连接
            if (Boolean.TRUE.equals(cfg.getTruncate())) {
                try (JdbcSession ws = openTgtSession()) {
                    exec(ws.get(), truncateSql(srcIsOracle, tgtSchema, m.getTgtTable()));
                }
            }
            checkCancelled();

            // 分片边界：片 i 范围 [min + i*step, min + (i+1)*step)，末片无上界（含 max）
            int shards = tableShards(m);
            logger.info("[Migrate] {} -> {} 分片开始：{} 片（{}），{} 行",
                    srcTable, m.getTgtTable(), shards,
                    m.getTableShards() != null ? "表级配置" : "全局配置", total);
            java.math.BigDecimal min = range[0];
            java.math.BigDecimal step = range[1].subtract(min).add(java.math.BigDecimal.ONE)
                    .divide(java.math.BigDecimal.valueOf(shards), 0, java.math.RoundingMode.CEILING);

            // 列映射准备（与串行路径一致）
            List<ColumnMapping> colMap = m.getColumns();
            boolean mapped = colMap != null && !colMap.isEmpty();
            String[] mappedSrc = null;
            String[] mappedTgt = null;
            if (mapped) {
                mappedSrc = new String[colMap.size()];
                mappedTgt = new String[colMap.size()];
                for (int i = 0; i < colMap.size(); i++) {
                    mappedSrc[i] = colMap.get(i).getSrcColumn();
                    mappedTgt[i] = colMap.get(i).getTgtColumn();
                }
            }

            java.util.concurrent.atomic.AtomicLong done = new java.util.concurrent.atomic.AtomicLong();
            java.util.concurrent.atomic.AtomicLong notified = new java.util.concurrent.atomic.AtomicLong(-PROGRESS_STEP);
            java.util.concurrent.atomic.AtomicBoolean aborted = new java.util.concurrent.atomic.AtomicBoolean();
            java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean();
            java.util.concurrent.atomic.AtomicReference<String> error = new java.util.concurrent.atomic.AtomicReference<>();
            java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(shards);
            ExecutorService pool = Executors.newFixedThreadPool(shards, r -> {
                Thread t = new Thread(r, "migrate-shard-" + srcTable);
                t.setDaemon(true);
                return t;
            });
            for (int i = 0; i < shards; i++) {
                final java.math.BigDecimal lo = min.add(step.multiply(java.math.BigDecimal.valueOf(i)));
                final java.math.BigDecimal hi = i == shards - 1 ? null : lo.add(step);
                final String[] ms = mappedSrc;
                final String[] mt = mappedTgt;
                final int idx = i;
                final boolean hasHi = hi != null;
                pool.submit(() -> {
                    try (JdbcSession rs = JdbcSession.open(src); JdbcSession ws = openTgtSession()) {
                        shardCopy(rs.get(), ws.get(), m, pk, lo, hasHi ? hi : null, scn, ms, mt,
                                done, notified, total, aborted);
                    } catch (MigrateEngine.MigrateCancelledException ce) {
                        cancelled.set(true);
                    } catch (Throwable e) {
                        // Throwable 而非 Exception：OOM 等 Error 若逃逸，latch 照常 countDown，
                        // done 缺失该片行数却仍报成功（假成功丢数据），必须在这里拦下
                        String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                        error.compareAndSet(null, "分片 " + (idx + 1) + "/" + shards + " 失败: " + msg
                                + (e instanceof OutOfMemoryError ? "（JVM 内存不足）" : ""));
                        aborted.set(true);
                    } finally {
                        latch.countDown();
                    }
                });
            }
            latch.await();
            pool.shutdown();

            long cost = System.currentTimeMillis() - begin;
            if (cancelled.get() || handle != null && handle.isCancelled()) {
                sink.onTableDone(srcTable, false, done.get(), "已取消（已迁移 " + done.get() + " 行）", cost);
                throw new MigrateEngine.MigrateCancelledException();
            }
            String err = error.get();
            long doneRows = done.get();
            if (err == null && doneRows != total) {
                // 行数校验兜底：分片完成数与源表 COUNT 不一致（如静默异常丢片）——绝不报成功
                err = "迁移行数与源表不一致（已迁移 " + doneRows + " / 源 " + total + " 行），已按失败处理，可重跑";
                logger.error("[Migrate] 表 {} 分片行数校验失败: {}", srcTable, err);
            }
            if (err != null) {
                logger.error("[Migrate] 表 {} 分片并行失败: {}", srcTable, err);
                sink.onTableDone(srcTable, false, doneRows, err, cost);
            } else {
                logger.info("[Migrate] {} -> {} 分片并行（{} 片）完成：{} 行，{} ms",
                        srcTable, m.getTgtTable(), shards, doneRows, cost);
                sink.onTableDone(srcTable, true, doneRows, null, cost);
            }
        } catch (MigrateEngine.MigrateCancelledException e) {
            throw e;
        } catch (Exception e) {
            long cost = System.currentTimeMillis() - begin;
            String err = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            logger.error("[Migrate] 表 {} 分片迁移失败: {}", srcTable, err);
            sink.onTableDone(srcTable, false, 0, err, cost);
        }
    }

    /**
     * 单列主键名（多列复合主键返回 null，不支持分片）
     */
    private String singlePk(TableMapping m) {
        String pk = m.getPkColumns();
        if (pk == null) {
            return null;
        }
        pk = pk.trim();
        return pk.isEmpty() || pk.contains(",") ? null : pk;
    }

    /**
     * 数值主键范围 [min, max]；空表 / 非数值主键返回 null（退回串行）
     */
    private java.math.BigDecimal[] pkRange(Connection conn, TableMapping m, String pk, Long scn) {
        String sql = "SELECT MIN(" + oracleIdent(pk) + "), MAX(" + oracleIdent(pk) + ") FROM "
                + oracleIdent(srcSchema) + "." + oracleIdent(m.getSrcTable())
                + (scn != null ? " AS OF SCN " + scn : "");
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            if (rs.next()) {
                java.math.BigDecimal min = rs.getBigDecimal(1);
                java.math.BigDecimal max = rs.getBigDecimal(2);
                if (min == null || max == null) {
                    return null;
                }
                return new java.math.BigDecimal[]{min, max};
            }
            return null;
        } catch (SQLException e) {
            return null;
        }
    }

    /**
     * 分片 SELECT：WHERE pk >= ? [AND pk < ?]（PreparedStatement 绑定数值边界）
     */
    private String shardSelectSql(String table, String pk, boolean hasHi,
                                  String[] mappedSrc, Long scn) {
        StringBuilder sb = new StringBuilder("SELECT ");
        if (mappedSrc != null) {
            for (int i = 0; i < mappedSrc.length; i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                sb.append(oracleIdent(mappedSrc[i]));
            }
        } else {
            sb.append('*');
        }
        sb.append(" FROM ").append(oracleIdent(srcSchema)).append('.').append(oracleIdent(table));
        if (scn != null) {
            sb.append(" AS OF SCN ").append(scn);
        }
        sb.append(" WHERE ").append(oracleIdent(pk)).append(" >= ?");
        if (hasHi) {
            sb.append(" AND ").append(oracleIdent(pk)).append(" < ?");
        }
        return sb.toString();
    }

    /**
     * 复制一个分片：流式读 + 批量写；done 原子累加、节流回调。
     */
    private void shardCopy(Connection rc, Connection wc, TableMapping m, String pk,
                           java.math.BigDecimal lo, java.math.BigDecimal hi, Long scn,
                           String[] mappedSrc, String[] mappedTgt,
                           java.util.concurrent.atomic.AtomicLong done,
                           java.util.concurrent.atomic.AtomicLong notified, long total,
                           java.util.concurrent.atomic.AtomicBoolean aborted) throws SQLException {
        boolean mapped = mappedSrc != null;
        String select = shardSelectSql(m.getSrcTable(), pk, hi != null, mapped ? mappedSrc : null, scn);
        try (PreparedStatement sel = rc.prepareStatement(select,
                ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
            sel.setBigDecimal(1, lo);
            if (hi != null) {
                sel.setBigDecimal(2, hi);
            }
            // 分片并行读 fetchSize 上限 300：行预取往返非瓶颈（约 4000 次/片、占比 <2%），
            // 再大收益递减；LOB 预取缓冲放大（每 LOB 列 +32KB/行）由部署堆预算兜底
            sel.setFetchSize(Math.min(fetchSize(), 300));
            enableLobPrefetch(sel);
            try (ResultSet rs = sel.executeQuery()) {
                ResultSetMetaData md = rs.getMetaData();
                int colCount = md.getColumnCount();
                String[] colNames = new String[colCount];
                int[] colTypes = new int[colCount];
                for (int i = 0; i < colCount; i++) {
                    colNames[i] = md.getColumnLabel(i + 1);
                    colTypes[i] = md.getColumnType(i + 1);
                }
                wc.setAutoCommit(false);
                String insert = insertSql(mapped ? mappedTgt : colNames, m.getTgtTable());
                try (PreparedStatement ps = wc.prepareStatement(insert)) {
                    long batchRows = 0;
                    while (rs.next()) {
                        if (aborted.get()) {
                            // 其它片已失败，该片剩余数据丢弃（整表将记失败）
                            return;
                        }
                        checkCancelled();
                        for (int i = 0; i < colCount; i++) {
                            ps.setObject(i + 1, readValue(rs, i + 1, colTypes[i]));
                        }
                        ps.addBatch();
                        batchRows++;
                        if (batchRows >= batchSize(m)) {
                            ps.executeBatch();
                            wc.commit();
                            done.addAndGet(batchRows);
                            maybeNotify(m.getSrcTable(), total, done, notified);
                            batchRows = 0;
                        }
                    }
                    if (batchRows > 0) {
                        ps.executeBatch();
                        wc.commit();
                        done.addAndGet(batchRows);
                        maybeNotify(m.getSrcTable(), total, done, notified);
                    }
                } finally {
                    // 先回滚未提交批次再恢复自动提交（setAutoCommit(true) 会隐式提交半批数据）
                    try {
                        wc.rollback();
                    } catch (Exception ignore) {
                    }
                    try {
                        wc.setAutoCommit(true);
                    } catch (Exception ignore) {
                    }
                }
            }
        }
    }

    /**
     * 并发安全进度节流：全局每累计 PROGRESS_STEP 行回调一次
     */
    private void maybeNotify(String table, long total,
                             java.util.concurrent.atomic.AtomicLong done,
                             java.util.concurrent.atomic.AtomicLong notified) {
        long now = done.get();
        long last = notified.get();
        if (now - last >= PROGRESS_STEP && notified.compareAndSet(last, now)) {
            sink.onProgress(table, total, now);
        }
    }

    // ==================== 类型适配 ====================

    /**
     * CLOB/NCLOB → 字符串，BLOB → 字节，其余 getObject。
     */
    private Object readValue(ResultSet rs, int idx, int type) throws SQLException {
        switch (type) {
            case Types.CLOB:
            case Types.NCLOB:
                return rs.getString(idx);
            case Types.BLOB:
                return rs.getBytes(idx);
            case Types.DATE:
            case Types.TIMESTAMP:
            case OracleTypes.TIMESTAMPNS:
            case OracleTypes.TIMESTAMPTZ:
            case OracleTypes.TIMESTAMPLTZ:
                return rs.getTimestamp(idx);
            case Types.TIME:
                return rs.getTime(idx);
            default:
                return rs.getObject(idx);
        }
    }

    // ==================== SQL 构建 ====================

    private String selectSql(String table, Long scn) {
        if (srcIsOracle) {
            String t = oracleIdent(srcSchema) + "." + oracleIdent(table);
            return scn != null ? "SELECT * FROM " + t + " AS OF SCN " + scn : "SELECT * FROM " + t;
        }
        return "SELECT * FROM " + mysqlIdent(srcSchema) + "." + mysqlIdent(table);
    }

    /**
     * 字段映射版：SELECT 指定源列（与 INSERT 目标列按位置一一对应）。
     */
    private String selectSql(String table, Long scn, String[] cols) {
        StringBuilder sb = new StringBuilder("SELECT ");
        for (int i = 0; i < cols.length; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(srcIsOracle ? oracleIdent(cols[i]) : mysqlIdent(cols[i]));
        }
        sb.append(" FROM ").append(srcIsOracle
                ? oracleIdent(srcSchema) + "." + oracleIdent(table)
                : mysqlIdent(srcSchema) + "." + mysqlIdent(table));
        if (srcIsOracle && scn != null) {
            sb.append(" AS OF SCN ").append(scn);
        }
        return sb.toString();
    }

    private String countSql(String table, Long scn) {
        if (srcIsOracle) {
            String t = oracleIdent(srcSchema) + "." + oracleIdent(table);
            return scn != null ? "SELECT COUNT(*) FROM " + t + " AS OF SCN " + scn : "SELECT COUNT(*) FROM " + t;
        }
        return "SELECT COUNT(*) FROM " + mysqlIdent(srcSchema) + "." + mysqlIdent(table);
    }

    private String insertSql(String[] cols, String table) {
        StringBuilder sb = new StringBuilder();
        if (srcIsOracle) {
            // 正向：目标 MySQL，反引号 + 保存的原名（通常小写）
            sb.append("INSERT INTO ").append(mysqlIdent(tgtSchema)).append(".")
                    .append(mysqlIdent(table)).append(" (");
            for (String c : cols) {
                sb.append(mysqlIdent(c)).append(", ");
            }
        } else {
            // 反向：目标 Oracle，标识符大写不加引号（匹配默认建表）
            sb.append("INSERT INTO ").append(tgtSchema.toUpperCase()).append(".")
                    .append(table.toUpperCase()).append(" (");
            for (String c : cols) {
                sb.append(c.toUpperCase()).append(", ");
            }
        }
        sb.setLength(sb.length() - 2);
        sb.append(") VALUES (");
        for (int i = 0; i < cols.length; i++) {
            sb.append("?, ");
        }
        sb.setLength(sb.length() - 2);
        return sb.append(")").toString();
    }

    private static String truncateSql(boolean srcIsOracle, String tgtSchema, String table) {
        if (srcIsOracle) {
            // 正向：目标 MySQL，反引号 + 保存的原名（通常小写）
            return "TRUNCATE TABLE " + mysqlIdent(tgtSchema) + "." + mysqlIdent(table);
        }
        // 反向：目标 Oracle，大写不加引号
        return "TRUNCATE TABLE " + tgtSchema.toUpperCase() + "." + table.toUpperCase();
    }

    static String oracleIdent(String name) {
        // 保留原名：Oracle 带引号标识符区分大小写，全大写表名与混合大小写表名（如 xx_copy1）均精确命中
        return "\"" + name + "\"";
    }

    static String mysqlIdent(String name) {
        return "`" + name + "`";
    }

    // ==================== 辅助 ====================

    private long countTable(Connection conn, String table, Long scn) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(countSql(table, scn))) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private void exec(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute(sql);
        }
    }

    private JdbcSession openTgtSession() throws SQLException {
        if (srcIsOracle) {
            // 正向：目标 MySQL，批量写需 rewriteBatchedStatements
            return JdbcSession.open(MigrateEngine.withRewriteBatch(tgt));
        }
        return JdbcSession.open(tgt);
    }

    /**
     * 写入批次大小（下限 100）：表级 TableMapping.batchSize 优先，未配置用全局
     */
    private int batchSize(TableMapping m) {
        Integer v = (m != null) ? m.getBatchSize() : null;
        if (v == null) {
            v = cfg.getBatchSize();
        }
        return Math.max(100, v == null ? 1000 : v);
    }

    /**
     * 表内分片数（1~32，超出截断）：表级 TableMapping.tableShards 优先，未配置用全局
     */
    private int tableShards(TableMapping m) {
        Integer v = (m != null) ? m.getTableShards() : null;
        if (v == null) {
            v = cfg.getTableShards();
        }
        int n = v == null ? 4 : v;
        return Math.max(1, Math.min(32, n));
    }

    private int fetchSize() {
        return Math.max(100, cfg.getFetchSize() == null ? 2000 : cfg.getFetchSize());
    }

    /**
     * LOB 预取大小（字节）：Oracle 源端 SELECT 随行内联取回 <=32KB 的 LOB 内容，
     * 消掉 LOB 列逐行二次往返（行数 x LOB 列数次的额外网络往返，CLOB 表的主要瓶颈）。
     * 仅对 LOB 列生效，无 LOB 列的语句无副作用；超过 32KB 的 LOB 自动退回定位器模式。
     */
    private static final int LOB_PREFETCH_BYTES = 32 * 1024;

    /**
     * Oracle 源读语句开启 LOB 预取（fetchSize 由调用方按原逻辑设置；
     * 预取带来的行预取缓冲放大由部署堆预算兜底）。
     * ojdbc 不在编译 classpath，反射调用 OracleStatement.setLobPrefetchSize（ojdbc6 11.2+ 支持），
     * 非 Oracle 驱动 / 方法不存在时静默跳过，保持原行为。
     */
    private void enableLobPrefetch(Statement st) {
        try {
            st.getClass().getMethod("setLobPrefetchSize", int.class).invoke(st, LOB_PREFETCH_BYTES);
        } catch (Throwable ignore) {
            // 反射不可用（非 Oracle 驱动 / 旧版驱动）：保持默认行为（定位器模式逐行取）
        }
    }

    private void checkCancelled() {
        if (handle != null && handle.isCancelled()) {
            throw new MigrateEngine.MigrateCancelledException();
        }
    }
}
