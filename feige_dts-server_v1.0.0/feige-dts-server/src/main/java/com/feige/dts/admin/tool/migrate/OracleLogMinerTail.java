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
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Oracle LogMiner 增量尾随引擎（正向：Oracle → MySQL），轮询模式（非 CONTINUOUS_MINE，全版本通吃）。
 * <p>
 * 只捕获 DML（INSERT/UPDATE/DELETE），DDL 只告警不应用不终止。
 * 列集启动时从源库快照固定（源端中途加列免疫）。INSERT/UPDATE 不解析 SET 值（LOB 场景
 * sql_redo 不可靠）——按 ROWID 回读源表当前全行 → MySQL upsert，通吃 LOB、天然幂等。
 * UPDATE 主键变更按旧主键先删目标旧行；DELETE 解析 sql_redo WHERE 主键删目标行，失败即终止。
 * 全库判定：任务表集合 == 源 schema 全部表 → schema-only 过滤（无 table_name IN）。
 * 断档（归档被删）→ 明确报错终止。回读语义：最终一致（延迟期间中间态被跳过）。
 *
 * @Version 2.1.2
 */
public class OracleLogMinerTail {

    private static final Logger logger = LoggerFactory.getLogger(OracleLogMinerTail.class);

    /** 轮询间隔（毫秒） */
    private static final long POLL_INTERVAL_MS = 5000L;
    /** 回读 LOB 预取（与全量 TableMigrator 一致） */
    private static final int LOB_PREFETCH_BYTES = 32 * 1024;

    /** 增量回调（service 层实现落库，节流） */
    public interface TailSink {
        void onWatermark(long scn);

        void onCounts(long ins, long upd, long dels);

        /**
         * 表级统计（每轮挖掘后回调，仅计数有变化的表）：该表累计应用行数
         */
        void onTableStat(String table, long ins, long upd, long dels);

        void onLog(String msg);
    }

    /** 尾随终态（只有取消/异常才返回；正常常驻不返回） */
    public static class TailResult {
        public String status;
        public long lastScn;
        public long ins;
        public long upd;
        public long dels;
        public long skipped;
        public String errorMsg;
        /** 应用失败时定位到的失败表（无表级定位时为 null） */
        public String failedTable;
    }

    /** 表级运行时上下文（启动时快照固定，运行期不变） */
    private class TableCtx {
        final TableMapping m;
        final String[] srcCols;
        final String[] tgtCols;
        final String[] pkCols;
        final int[] pkIdx;
        final String readBackByPkSql;
        final String upsertSql;
        final String deleteSql;
        int[] colTypes;
        PreparedStatement readByPkPs;
        PreparedStatement upPs;
        PreparedStatement delPs;
        /** 本表累计应用行数 [ins, upd, del]（表级进度用） */
        final long[] rowCounts = new long[3];

        TableCtx(TableMapping m, String[] srcCols, String[] tgtCols, String[] pkCols) {
            this.m = m;
            this.srcCols = srcCols;
            this.tgtCols = tgtCols;
            this.pkCols = pkCols;
            this.pkIdx = new int[pkCols.length];
            for (int k = 0; k < pkCols.length; k++) {
                int at = -1;
                for (int i = 0; i < srcCols.length; i++) {
                    if (srcCols[i].equalsIgnoreCase(pkCols[k])) {
                        at = i;
                        break;
                    }
                }
                if (at < 0) {
                    throw new IllegalArgumentException("表 " + m.getSrcTable() + " 主键列 "
                            + pkCols[k] + " 不在同步列集内（增量要求主键列必须同步）");
                }
                this.pkIdx[k] = at;
            }
            StringBuilder pkSb = new StringBuilder("SELECT ");
            for (int i = 0; i < srcCols.length; i++) {
                pkSb.append(i == 0 ? "" : ", ").append(TableMigrator.oracleIdent(srcCols[i]));
            }
            pkSb.append(" FROM ").append(TableMigrator.oracleIdent(srcSchema)).append(".")
                    .append(TableMigrator.oracleIdent(m.getSrcTable())).append(" WHERE ");
            for (int i = 0; i < pkCols.length; i++) {
                if (i > 0) {
                    pkSb.append(" AND ");
                }
                pkSb.append(TableMigrator.oracleIdent(pkCols[i])).append(" = ?");
            }
            this.readBackByPkSql = pkSb.toString();
            StringBuilder sb = new StringBuilder("INSERT INTO ").append(TableMigrator.mysqlIdent(tgtSchema))
                    .append(".").append(TableMigrator.mysqlIdent(m.getTgtTable())).append(" (");
            for (int i = 0; i < tgtCols.length; i++) {
                sb.append(i == 0 ? "" : ", ").append(TableMigrator.mysqlIdent(tgtCols[i]));
            }
            sb.append(") VALUES (");
            for (int i = 0; i < tgtCols.length; i++) {
                sb.append(i == 0 ? "?" : ", ?");
            }
            sb.append(") ON DUPLICATE KEY UPDATE ");
            for (int i = 0; i < tgtCols.length; i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                sb.append(TableMigrator.mysqlIdent(tgtCols[i])).append("=VALUES(")
                        .append(TableMigrator.mysqlIdent(tgtCols[i])).append(")");
            }
            this.upsertSql = sb.toString();
            sb = new StringBuilder("DELETE FROM ").append(TableMigrator.mysqlIdent(tgtSchema))
                    .append(".").append(TableMigrator.mysqlIdent(m.getTgtTable())).append(" WHERE ");
            for (int i = 0; i < pkCols.length; i++) {
                if (i > 0) {
                    sb.append(" AND ");
                }
                sb.append(TableMigrator.mysqlIdent(tgtCols[pkIdx[i]])).append(" = ?");
            }
            this.deleteSql = sb.toString();
        }
    }

    private final JobDatasource src;
    private final JobDatasource tgt;
    private final String srcSchema;
    private final String tgtSchema;
    private final MigrateConfig cfg;
    private final MigrateEngine.RunHandle handle;
    private final TailSink sink;

    /** 源表名（原形态）-> 表上下文（大小写不敏感：以数据字典存储形态为权威，兼容引号建的混合大小写表名） */
    private final Map<String, TableCtx> byTable = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    /** 全库模式（schema-only 过滤） */
    private boolean schemaOnly;
    /** 跨轮复用回读/写连接 */
    private Connection readConn;
    private Connection writeConn;
    /** 计数：ins / upd / dels / skipped */
    private final long[] counters = new long[4];
    /** 应用失败时定位的失败表（行级异常包装时记录，终态透出） */
    private volatile String failedTable;
    /** 表映射（与全量同一份） */
    private final List<TableMapping> mappings;

    public OracleLogMinerTail(JobDatasource src, JobDatasource tgt, String srcSchema, String tgtSchema,
                              List<TableMapping> mappings, MigrateConfig cfg,
                              MigrateEngine.RunHandle handle, TailSink sink) {
        this.src = MigrateEngine.withRewriteBatch(src);
        this.tgt = MigrateEngine.withRewriteBatch(tgt);
        this.srcSchema = srcSchema;
        this.tgtSchema = tgtSchema;
        this.cfg = cfg;
        this.handle = handle;
        this.sink = sink;
        this.mappings = mappings == null ? new ArrayList<>() : mappings;
    }

    // ==================== 主入口 ====================

    /** 阻塞式尾随：从 startScn 起持续挖掘应用，直到取消（CANCELED）或异常（FAILED） */
    public TailResult tail(long startScn) {
        TailResult r = new TailResult();
        r.status = "FAILED";
        r.lastScn = startScn;
        try {
            prepare();
            try (JdbcSession rs = JdbcSession.open(src);
                 JdbcSession ws = JdbcSession.open(tgt)) {
                readConn = rs.get();
                writeConn = ws.get();
                writeConn.setAutoCommit(false);
                long lastScn = startScn;
                logger.info("[Migrate][Incr] 增量尾随启动：SCN {}，模式 {}，共 {} 表",
                        startScn, schemaOnly ? "全库(schema-only)" : "指定表(IN)", byTable.size());
                while (true) {
                    checkCancelled();
                    long cur = currentScn(src);
                    if (cur > lastScn) {
                        long roundMax = mineOnce(lastScn, cur);
                        // 水位只随"已应用的行"推进（= 本轮窗口内匹配行最大 SCN）。
                        // 无匹配行不动水位：窗口内可能有未提交事务（COMMITTED_DATA_ONLY 不可见），
                        // 推到 cur 会把它永久关在窗口外；不动则提交后下一轮仍在窗口内，不丢不重。
                        if (roundMax > 0) {
                            lastScn = roundMax;
                            r.lastScn = lastScn;
                            sink.onWatermark(lastScn);
                            sink.onCounts(counters[0], counters[1], counters[2]);
                        }
                    }
                    sleep();
                }
            }
        } catch (MigrateEngine.MigrateCancelledException e) {
            r.status = "CANCELED";
            r.errorMsg = "已取消（已应用到 SCN " + r.lastScn + "）";
        } catch (Exception e) {
            r.status = "FAILED";
            r.errorMsg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            logger.error("[Migrate][Incr] 增量尾随异常终止: {}", r.errorMsg, e);
        } finally {
            closeStatements();
            r.ins = counters[0];
            r.upd = counters[1];
            r.dels = counters[2];
            r.skipped = counters[3];
            r.failedTable = failedTable;
        }
        return r;
    }

    /**
     * 每轮挖掘后：回调计数有变化的表（表级进度节流落库由 service 层实现）
     */
    private void reportTableStats() {
        for (Map.Entry<String, TableCtx> e : byTable.entrySet()) {
            long[] rc = e.getValue().rowCounts;
            if (rc[0] + rc[1] + rc[2] > 0) {
                sink.onTableStat(e.getKey(), rc[0], rc[1], rc[2]);
            }
        }
    }

    // ==================== 启动准备 ====================

    /**
     * 启动校验 + 快照固定：补充日志开关 / 主键 / 列集 / 目标表列存在 / 全库判定。
     */
    private void prepare() throws SQLException {
        try (JdbcSession s = JdbcSession.open(src)) {
            Connection c = s.get();
            // 1. 补充日志必须开启（否则 redo 无主键定位，DELETE 解析必失败）
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT SUPPLEMENTAL_LOG_DATA_MIN FROM V$DATABASE")) {
                if (!rs.next() || !"YES".equalsIgnoreCase(rs.getString(1))) {
                    throw new SQLException("源库未开启补充日志（SUPPLEMENTAL LOG DATA），"
                            + "请 DBA 执行 ALTER DATABASE ADD SUPPLEMENTAL LOG DATA 后再启动增量");
                }
            }
            String schema = srcSchema.toUpperCase();
            // 2. 全库判定：任务表集合 == 源 schema 全部表
            Set<String> allTables = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT TABLE_NAME FROM ALL_TABLES WHERE OWNER = ? AND NESTED = 'NO'")) {
                ps.setString(1, schema);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        allTables.add(rs.getString(1));
                    }
                }
            }
            // 3. 主键列集（源库为准补齐；仍无主键 → 拒绝）
            Map<String, String> pkByTable = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT cc.TABLE_NAME, LISTAGG(cc.COLUMN_NAME, ',') WITHIN GROUP (ORDER BY cc.POSITION)"
                            + " FROM ALL_CONSTRAINTS cn JOIN ALL_CONS_COLUMNS cc"
                            + " ON cc.OWNER = cn.OWNER AND cc.CONSTRAINT_NAME = cn.CONSTRAINT_NAME"
                            + " WHERE cn.OWNER = ? AND cn.CONSTRAINT_TYPE = 'P' GROUP BY cc.TABLE_NAME")) {
                ps.setString(1, schema);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        pkByTable.put(rs.getString(1), rs.getString(2));
                    }
                }
            }
            // 4. 列集快照（ALL_TAB_COLUMNS）+ 构建表上下文
            List<String> noPk = new ArrayList<>();
            for (TableMapping m : mappings) {
                String[] srcCols;
                String[] tgtCols;
                List<com.feige.dts.admin.dto.ColumnMapping> cm = m.getColumns();
                if (cm != null && !cm.isEmpty()) {
                    srcCols = new String[cm.size()];
                    tgtCols = new String[cm.size()];
                    for (int i = 0; i < cm.size(); i++) {
                        srcCols[i] = cm.get(i).getSrcColumn();
                        tgtCols[i] = cm.get(i).getTgtColumn();
                    }
                } else {
                    List<String> cols = new ArrayList<>();
                    try (PreparedStatement ps = c.prepareStatement(
                            "SELECT COLUMN_NAME FROM ALL_TAB_COLUMNS WHERE OWNER = ? AND TABLE_NAME = ?"
                                    + " ORDER BY COLUMN_ID")) {
                        ps.setString(1, schema);
                        ps.setString(2, m.getSrcTable());
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) {
                                cols.add(rs.getString(1));
                            }
                        }
                    }
                    if (cols.isEmpty()) {
                        throw new SQLException("源表不存在: " + m.getSrcTable());
                    }
                    srcCols = cols.toArray(new String[0]);
                    tgtCols = cols.toArray(new String[0]);
                }
                String pk = m.getPkColumns();
                if (pk == null || pk.trim().isEmpty()) {
                    pk = pkByTable.get(m.getSrcTable());
                }
                if (pk == null || pk.trim().isEmpty()) {
                    noPk.add(m.getSrcTable());
                    continue;
                }
                String[] pkCols = pk.trim().split("\\s*,\\s*");
                byTable.put(m.getSrcTable(), new TableCtx(m, srcCols, tgtCols, pkCols));
            }
            if (!noPk.isEmpty()) {
                throw new SQLException("以下表无主键，不支持增量同步（请先补主键或移出任务）: "
                        + String.join(", ", noPk));
            }
            // 5. 目标表存在 + 目标列齐全（提前 fail-fast，比运行时报错友好）
            Set<String> existing = MigrateEngine.existingTables(tgt, tgtSchema, tgtTableNames());
            Set<String> tgtColNames = new HashSet<>();
            try (JdbcSession ps2 = JdbcSession.open(tgt);
                 PreparedStatement ps = ps2.get().prepareStatement(
                         "SELECT TABLE_NAME, COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = ?")) {
                ps.setString(1, tgtSchema);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        tgtColNames.add((rs.getString(1) + "." + rs.getString(2)).toUpperCase());
                    }
                }
            }
            for (TableCtx tc : byTable.values()) {
                if (!containsIgnoreCase(existing, tc.m.getTgtTable())) {
                    throw new SQLException("目标表不存在: " + tgtSchema + "." + tc.m.getTgtTable());
                }
                for (String col : tc.tgtCols) {
                    if (!tgtColNames.contains((tc.m.getTgtTable() + "." + col).toUpperCase())) {
                        throw new SQLException("目标表缺少列: " + tc.m.getTgtTable() + "." + col);
                    }
                }
            }
            // 6. 全库判定结果
            schemaOnly = allTables.size() == byTable.size()
                    && allTables.containsAll(byTable.keySet());
            if (!schemaOnly && byTable.size() > 1000) {
                throw new SQLException("指定表超过 1000（IN 列表上限），请拆分任务");
            }
        }
    }

    private boolean containsIgnoreCase(Set<String> set, String v) {
        for (String s : set) {
            if (s.equalsIgnoreCase(v)) {
                return true;
            }
        }
        return false;
    }

    private List<String> tgtTableNames() {
        List<String> names = new ArrayList<>();
        for (TableCtx tc : byTable.values()) {
            names.add(tc.m.getTgtTable());
        }
        return names;
    }

    // ==================== 挖掘 ====================

    /**
     * 一轮挖掘：找日志 → ADD_LOGFILE → START_LOGMNR → 流式读并逐条应用 → END_LOGMNR
     *
     * @return 本轮读到的最大行 SCN（无匹配行返回 -1）
     */
    private long mineOnce(long lastScn, long cur) throws SQLException {
        try (JdbcSession ms = JdbcSession.open(src)) {
            Connection c = ms.get();
            List<String> logs = findLogs(c, lastScn, cur);
            if (logs.isEmpty()) {
                throw new SQLException("归档日志断档：区间 [" + lastScn + ", " + cur
                        + "] 无日志覆盖。请扩大归档保留策略，或重新执行全量同步");
            }
            for (int i = 0; i < logs.size(); i++) {
                exec(c, "BEGIN DBMS_LOGMNR.ADD_LOGFILE(LOGFILENAME => '"
                        + logs.get(i).replace("'", "''") + "', OPTIONS => "
                        + (i == 0 ? "DBMS_LOGMNR.NEW" : "DBMS_LOGMNR.ADDFILE") + "); END;");
            }
            // 窗口 (lastScn, upper]，左开：START_LOGMNR 为闭区间（>=），下界 +1 排除已消费的水位行。
            // 上界 = min(在途最老事务起始 SCN - 1, 当前 SCN)。行 SCN 在 DML 时刻即分配、提交更晚，
            // 与提交顺序天然乱序：若不加此上界，别的表已提交行会把水位推过仍在途事务的行 SCN，
            // 待其提交后行 SCN 已低于水位而被永久跳过（丢数）。行 SCN <= upper 的事务必已提交/回滚：
            // 若还在途会出现在 V$TRANSACTION 且起始 SCN 更小，与"最老"矛盾，故窗口内无穿越风险。
            long upper = inflightFloor(c, cur);
            if (lastScn + 1 > upper) {
                // 在途长事务把上界压到水位之下：本轮窗口为空，跳过等待其提交/回滚（不丢，仅延迟）。
                return -1;
            }
            exec(c, "DECLARE opts BINARY_INTEGER := DBMS_LOGMNR.DICT_FROM_ONLINE_CATALOG"
                    + " + DBMS_LOGMNR.COMMITTED_DATA_ONLY + DBMS_LOGMNR.SKIP_CORRUPTION;"
                    + " BEGIN DBMS_LOGMNR.START_LOGMNR(startScn => " + (lastScn + 1)
                    + ", endScn => " + upper + ", options => opts); END;");
            try {
                long rm = drainChanges(c);
                reportTableStats();
                return rm;
            } finally {
                try {
                    exec(c, "BEGIN DBMS_LOGMNR.END_LOGMNR; END;");
                } catch (Exception e) {
                    logger.warn("[Migrate][Incr] END_LOGMNR 失败（忽略）: {}", e.getMessage());
                }
            }
        }
    }

    /**
     * 安全窗口上界：在途最老事务起始 SCN 之前（无在途事务时取 cur）。
     * V$TRANSACTION 查不到即抛异常 fail-fast，符合"拒绝丢数据"语义。
     */
    private long inflightFloor(Connection c, long cur) throws SQLException {
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT MIN(start_scn) FROM v$transaction")) {
            if (rs.next()) {
                long minTx = rs.getLong(1);
                if (!rs.wasNull()) {
                    return Math.min(cur, minTx - 1);
                }
            }
            return cur;
        }
    }

    /**
     * 找覆盖 [lastScn, cur] 的日志文件（归档优先，缺的部分用 online redo 组补）。
     */
    private List<String> findLogs(Connection c, long lastScn, long cur) throws SQLException {
        TreeMap<Long, String> bySeq = new TreeMap<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT SEQUENCE#, NAME, FIRST_CHANGE#, NEXT_CHANGE# FROM V$ARCHIVED_LOG"
                        + " WHERE ARCHIVED = 'YES' AND DELETED = 'NO' AND STATUS = 'A'"
                        + " AND FIRST_CHANGE# <= ? AND NEXT_CHANGE# > ? ORDER BY SEQUENCE#")) {
            ps.setLong(1, cur);
            ps.setLong(2, lastScn);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    bySeq.putIfAbsent(rs.getLong(1), rs.getString(2));
                }
            }
        }
        // online redo 补充（归档链未覆盖到 cur 的部分，CURRENT 组必在其中）
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT l.SEQUENCE#, f.MEMBER, l.FIRST_CHANGE#, l.STATUS FROM V$LOG l"
                             + " JOIN V$LOGFILE f ON f.GROUP# = l.GROUP# ORDER BY l.SEQUENCE#")) {
            while (rs.next()) {
                long seq = rs.getLong(1);
                if (!bySeq.containsKey(seq)) {
                    bySeq.putIfAbsent(seq, rs.getString(2));
                }
            }
        } catch (SQLException e) {
            logger.warn("[Migrate][Incr] 查询 online redo 失败（仅用归档日志）: {}", e.getMessage());
        }
        // 覆盖缺口由 START_LOGMNR 的 ORA-01291 兜底报错
        return new ArrayList<>(bySeq.values());
    }

    /**
     * 流式读 V$LOGMNR_CONTENTS 并逐条应用（边读边应用：大事务不积压内存）
     */
    private long drainChanges(Connection c) throws SQLException {
        StringBuilder sql = new StringBuilder(
                "SELECT SCN, OPERATION, TABLE_NAME, ROW_ID, SQL_REDO FROM V$LOGMNR_CONTENTS"
                        + " WHERE SEG_OWNER = ?");
        if (!schemaOnly) {
            sql.append(" AND TABLE_NAME IN (");
            int i = 0;
            for (String t : byTable.keySet()) {
                sql.append(i++ == 0 ? "" : ", ").append('\'').append(t.replace("'", "''")).append('\'');
            }
            sql.append(")");
        }
        sql.append(" AND OPERATION IN ('INSERT','UPDATE','DELETE','DDL')");
        long roundMax = -1;
        int batch = batchSize();
        int pend = 0;
        try (PreparedStatement ps = c.prepareStatement(sql.toString(),
                ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
            ps.setString(1, srcSchema.toUpperCase());
            ps.setFetchSize(1000);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    checkCancelled();
                    long scn = rs.getLong(1);
                    String op = rs.getString(2);
                    String table = rs.getString(3);
                    String rowId = rs.getString(4);
                    String sqlRedo = rs.getString(5);
                    if ("DDL".equals(op)) {
                        sink.onLog("[DDL告警] 源库结构变更（增量不应用 DDL，请评估是否需停任务改两端后重做全量）: "
                                + sqlRedo);
                        continue;
                    }
                    TableCtx tc = byTable.get(table);
                    if (tc == null) {
                        continue;
                    }
                    try {
                        if ("DELETE".equals(op)) {
                            String[] pk = parseWherePk(sqlRedo, tc);
                            if (pk == null) {
                                throw new SQLException("DELETE 主键解析失败（拒绝丢数据，终止）表 " + table + ": "
                                        + sqlRedo);
                            }
                            deleteByPk(tc, pk);
                            counters[2]++;
                            tc.rowCounts[2]++;
                        } else {
                            boolean isUpdate = "UPDATE".equals(op);
                            String[] oldPk = isUpdate ? parseWherePk(sqlRedo, tc) : null;
                            // LogMiner 的 ROW_ID 可能是"格式合法但语义非法"的值（ORA-01410），
                            // 一律改用主键定位回读，彻底摆脱对 ROWID 的依赖。
                            applyByPk(tc, sqlRedo, isUpdate, oldPk, table, rowId);
                        }
                    } catch (MigrateEngine.MigrateCancelledException ce) {
                        throw ce;
                    } catch (SQLException | RuntimeException ex) {
                        // 记录失败表（表级进度定位用），保持原"拒绝丢数据即终止"语义
                        failedTable = table;
                        throw ex;
                    }
                    roundMax = Math.max(roundMax, scn);
                    if (++pend >= batch) {
                        flushBatch();
                        pend = 0;
                    }
                }
            }
        }
        if (pend > 0) {
            flushBatch();
        }
        return roundMax;
    }

    // ==================== 应用批次 ====================

    private void flushBatch() throws SQLException {
        for (TableCtx tc : byTable.values()) {
            if (tc.upPs != null) {
                tc.upPs.executeBatch();
            }
            if (tc.delPs != null) {
                tc.delPs.executeBatch();
            }
        }
        writeConn.commit();
    }

    /** 主键回读（不依赖 ROWID）；首次使用时从结果集元数据初始化 colTypes。 */
    private PreparedStatement readByPkPs(TableCtx tc) throws SQLException {
        if (tc.readByPkPs == null) {
            tc.readByPkPs = readConn.prepareStatement(tc.readBackByPkSql);
            enableLobPrefetch(tc.readByPkPs);
            ResultSetMetaData md = tc.readByPkPs.getMetaData();
            tc.colTypes = new int[md.getColumnCount()];
            for (int i = 0; i < tc.colTypes.length; i++) {
                tc.colTypes[i] = md.getColumnType(i + 1);
            }
        }
        return tc.readByPkPs;
    }

    /** 主键回读并 upsert，读到行返回 true，读不到返回 false */
    private boolean readBackAndUpsertByPk(TableCtx tc, String[] pkVals, boolean isUpdate, String[] oldPk)
            throws SQLException {
        PreparedStatement read = readByPkPs(tc);
        for (int i = 0; i < pkVals.length; i++) {
            read.setString(i + 1, pkVals[i]);
        }
        try (ResultSet rr = read.executeQuery()) {
            if (!rr.next()) {
                return false;
            }
            upsert(rr, tc, isUpdate, oldPk);
            return true;
        }
    }

    /**
     * 主键定位回读（不依赖 ROWID），按源库操作幂等回放，不跳过：
     * - 回读读到行 → upsert 整行（幂等）；
     * - 回读读不到 → 按主键删除目标库该行（幂等），保证最终一致。
     * 主键解析失败抛异常终止（拒绝丢数据）。
     */
    private void applyByPk(TableCtx tc, String sqlRedo, boolean isUpdate, String[] oldPk,
                           String table, String rowId) throws SQLException {
        if (isUpdate) {
            if (oldPk != null && readBackAndUpsertByPk(tc, oldPk, true, oldPk)) {
                return;
            }
            String[] newPk = parseSetPk(sqlRedo, tc);
            if (newPk != null && readBackAndUpsertByPk(tc, newPk, true, oldPk)) {
                return;
            }
            if (oldPk == null && newPk == null) {
                throw new SQLException("UPDATE 主键解析失败（拒绝丢数据，终止）表 " + table
                        + "，ROW_ID=[" + rowId + "]，SQL_REDO=" + sqlRedo);
            }
            // 旧、新主键都回读不到：该行已在（可能的）主键变更后被删除，删除目标库旧主键残留行
            if (oldPk != null) {
                deleteByPk(tc, oldPk);
                counters[2]++;
                tc.rowCounts[2]++;
            }
        } else {
            String[] pkVals = parseInsertPk(sqlRedo, tc);
            if (pkVals == null) {
                throw new SQLException("INSERT 主键解析失败（拒绝丢数据，终止）表 " + table
                        + "，ROW_ID=[" + rowId + "]，SQL_REDO=" + sqlRedo);
            }
            if (!readBackAndUpsertByPk(tc, pkVals, false, null)) {
                // INSERT 后行又被删除：删除目标库该主键残留行
                deleteByPk(tc, pkVals);
                counters[2]++;
                tc.rowCounts[2]++;
            }
        }
    }

    /** 回读行 → 主键变更先删旧行 → upsert → 计数 */
    private void upsert(ResultSet rr, TableCtx tc, boolean isUpdate, String[] oldPk) throws SQLException {
        if (isUpdate && oldPk != null && pkChanged(rr, tc, oldPk)) {
            // 主键变更：删旧行（属 UPDATE 副作用，不计 deleted，与增/改批处理统一走 addBatch）
            deleteByPk(tc, oldPk);
        }
        PreparedStatement up = upPs(tc);
        for (int i = 0; i < tc.srcCols.length; i++) {
            up.setObject(i + 1, readValue(rr, i + 1, tc.colTypes[i]));
        }
        up.addBatch();
        if (isUpdate) {
            counters[1]++;
            tc.rowCounts[1]++;
        } else {
            counters[0]++;
            tc.rowCounts[0]++;
        }
    }

    private PreparedStatement upPs(TableCtx tc) throws SQLException {
        if (tc.upPs == null) {
            tc.upPs = writeConn.prepareStatement(tc.upsertSql);
        }
        return tc.upPs;
    }

    private PreparedStatement delPs(TableCtx tc) throws SQLException {
        if (tc.delPs == null) {
            tc.delPs = writeConn.prepareStatement(tc.deleteSql);
        }
        return tc.delPs;
    }

    /** 按主键删目标行（幂等；统一走 addBatch，由调用方决定是否计 deleted） */
    private void deleteByPk(TableCtx tc, String[] pk) throws SQLException {
        PreparedStatement del = delPs(tc);
        for (int i = 0; i < pk.length; i++) {
            del.setString(i + 1, pk[i]);
        }
        del.addBatch();
    }

    /**
     * 回读值类型物化（CLOB→String / BLOB→bytes），与全量 readValue 一致
     */
    private static Object readValue(ResultSet rs, int idx, int type) throws SQLException {
        switch (type) {
            case Types.CLOB:
            case Types.NCLOB:
                return rs.getString(idx);
            case Types.BLOB:
                return rs.getBytes(idx);
            default:
                return rs.getObject(idx);
        }
    }

    /**
     * 主键变更检测：回读行的主键值（字符串化）任一 != 旧主键值 → 视为变更。
     * 宁多删多插（幂等方向安全），不漏删（漏删残留脏行）。
     */
    private static boolean pkChanged(ResultSet rr, TableCtx tc, String[] oldPk) throws SQLException {
        for (int k = 0; k < tc.pkIdx.length; k++) {
            Object v = readValue(rr, tc.pkIdx[k] + 1, tc.colTypes[tc.pkIdx[k]]);
            String now = v == null ? null : String.valueOf(v).trim();
            if (!String.valueOf(oldPk[k]).trim().equals(now)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 解析 LogMiner SQL 的 WHERE 主键值（值原文；''→' 反转义；TO_DATE 取第一个引号段）。
     * 解析失败返回 null（调用方决定 fail-fast 或降级）。
     */
    static String[] parseWherePk(String sql, TableCtx tc) {
        if (sql == null) {
            return null;
        }
        String[] vals = new String[tc.pkCols.length];
        for (int k = 0; k < tc.pkCols.length; k++) {
            Matcher m = Pattern.compile("\"" + Pattern.quote(tc.pkCols[k].toUpperCase())
                    + "\"\\s*=\\s*('(?:[^']|'')*'|TO_DATE\\('(?:[^']|'')*'(?:\\s*,\\s*'[^']*')*\\)|[-+0-9.eE]+|NULL)",
                    Pattern.CASE_INSENSITIVE).matcher(sql);
            if (!m.find()) {
                return null;
            }
            String v = m.group(1);
            if (v.equalsIgnoreCase("NULL")) {
                return null;
            }
            if (v.startsWith("'")) {
                v = v.substring(1, v.length() - 1).replace("''", "'");
            } else if (v.toUpperCase().startsWith("TO_DATE")) {
                int q1 = v.indexOf('\'');
                int q2 = v.indexOf('\'', q1 + 1);
                if (q1 < 0 || q2 < 0) {
                    return null;
                }
                v = v.substring(q1 + 1, q2);
            }
            vals[k] = v;
        }
        return vals;
    }

    /** 值原文归一化：''→' 反转义、TO_DATE 取首个引号段、去单引号；NULL 返回 null */
    private static String normalizeLiteral(String v) {
        if (v == null) {
            return null;
        }
        v = v.trim();
        if (v.equalsIgnoreCase("NULL")) {
            return null;
        }
        if (v.startsWith("'")) {
            return v.substring(1, v.length() - 1).replace("''", "'");
        }
        if (v.toUpperCase().startsWith("TO_DATE")) {
            int q1 = v.indexOf('\'');
            int q2 = v.indexOf('\'', q1 + 1);
            if (q1 < 0 || q2 < 0) {
                return null;
            }
            return v.substring(q1 + 1, q2);
        }
        return v;
    }

    /**
     * 解析 INSERT sql_redo 的 VALUES 里的主键值（按列名位置对应）。
     * 主键列必为标量（非 LOB），sql_redo 中值可靠。列值个数不匹配（截断）或主键缺失返回 null。
     */
    static String[] parseInsertPk(String sql, TableCtx tc) {
        if (sql == null) {
            return null;
        }
        int c1 = sql.indexOf('(');
        int c2 = sql.indexOf(')');
        if (c1 < 0 || c2 < 0 || c2 < c1) {
            return null;
        }
        String[] cols = splitTopLevel(sql.substring(c1 + 1, c2));
        Matcher vm = Pattern.compile("\\bvalues\\s*\\(", Pattern.CASE_INSENSITIVE).matcher(sql);
        if (!vm.find()) {
            return null;
        }
        int vstart = vm.end();
        int vend = findMatchingParen(sql, vstart - 1);
        if (vend < 0) {
            return null;
        }
        String[] vals = splitTopLevel(sql.substring(vstart, vend));
        if (cols.length != vals.length) {
            return null;
        }
        String[] pkVals = new String[tc.pkCols.length];
        for (int k = 0; k < tc.pkCols.length; k++) {
            int idx = -1;
            for (int i = 0; i < cols.length; i++) {
                if (cols[i].trim().replace("\"", "").equalsIgnoreCase(tc.pkCols[k])) {
                    idx = i;
                    break;
                }
            }
            if (idx < 0 || idx >= vals.length) {
                return null;
            }
            pkVals[k] = normalizeLiteral(vals[idx]);
            if (pkVals[k] == null) {
                return null;
            }
        }
        return pkVals;
    }

    /** 解析 UPDATE sql_redo 的 SET 子句里主键新值（仅主键变更时命中），否则返回 null */
    static String[] parseSetPk(String sql, TableCtx tc) {
        if (sql == null) {
            return null;
        }
        String setPart = sql;
        int wi = sql.toLowerCase().indexOf(" where ");
        if (wi >= 0) {
            setPart = sql.substring(0, wi);
        }
        int si = setPart.toLowerCase().indexOf(" set ");
        if (si >= 0) {
            setPart = setPart.substring(si);
        }
        return parseWherePk(setPart, tc);
    }

    /** 按顶层逗号切分（忽略引号内与括号内逗号） */
    private static String[] splitTopLevel(String s) {
        List<String> out = new ArrayList<>();
        int depth = 0;
        char inQuote = 0;
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (inQuote != 0) {
                cur.append(ch);
                if (ch == inQuote) {
                    if (i + 1 < s.length() && s.charAt(i + 1) == inQuote) {
                        cur.append(s.charAt(++i));
                    } else {
                        inQuote = 0;
                    }
                }
            } else if (ch == '\'' || ch == '"') {
                inQuote = ch;
                cur.append(ch);
            } else if (ch == '(') {
                depth++;
                cur.append(ch);
            } else if (ch == ')') {
                depth--;
                cur.append(ch);
            } else if (ch == ',' && depth == 0) {
                out.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(ch);
            }
        }
        if (cur.length() > 0) {
            out.add(cur.toString());
        }
        return out.toArray(new String[0]);
    }

    /** 返回与 openIdx 处 '(' 匹配的 ')' 下标，找不到返回 -1 */
    private static int findMatchingParen(String s, int openIdx) {
        int depth = 0;
        char inQuote = 0;
        for (int i = openIdx; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (inQuote != 0) {
                if (ch == inQuote) {
                    if (i + 1 < s.length() && s.charAt(i + 1) == inQuote) {
                        i++;
                    } else {
                        inQuote = 0;
                    }
                }
            } else if (ch == '\'' || ch == '"') {
                inQuote = ch;
            } else if (ch == '(') {
                depth++;
            } else if (ch == ')') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    // ==================== 辅助 ====================

    private static void exec(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    private static long currentScn(JobDatasource ds) throws SQLException {
        try (JdbcSession s = JdbcSession.open(ds);
             Statement st = s.get().createStatement();
             ResultSet rs = st.executeQuery("SELECT CURRENT_SCN FROM V$DATABASE")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private int batchSize() {
        return Math.max(100, cfg.getBatchSize() == null ? 1000 : cfg.getBatchSize());
    }

    private void enableLobPrefetch(Statement st) {
        try {
            st.getClass().getMethod("setLobPrefetchSize", int.class).invoke(st, LOB_PREFETCH_BYTES);
        } catch (Exception ignore) {
            // 非 Oracle 驱动时静默跳过
        }
    }

    private void sleep() {
        try {
            Thread.sleep(POLL_INTERVAL_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new MigrateEngine.MigrateCancelledException();
        }
    }

    private void checkCancelled() {
        if (handle != null && handle.isCancelled()) {
            throw new MigrateEngine.MigrateCancelledException();
        }
    }

    private void closeStatements() {
        for (TableCtx tc : byTable.values()) {
            closeQuietly(tc.readByPkPs);
            closeQuietly(tc.upPs);
            closeQuietly(tc.delPs);
        }
    }

    private static void closeQuietly(AutoCloseable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Exception ignore) {
            }
        }
    }
}
