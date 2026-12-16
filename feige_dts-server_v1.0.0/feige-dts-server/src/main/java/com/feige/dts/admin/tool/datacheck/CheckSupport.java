package com.feige.dts.admin.tool.datacheck;

import java.sql.Clob;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 校验/修复共用 SQL 工具（从 TableChecker 抽取，参数化 oracleSide）。
 * <p>
 * 源端支持 Oracle 与 MySQL，目标端固定 MySQL。
 * 主键 keyset 滚动分页 + IN 批量查整行 + 行 MD5 归一化比对。
 *
 * @Version 2.1.2
 */
public final class CheckSupport {

    private CheckSupport() {
    }

    // ============================================
    // 表引用
    // ============================================

    public static String oracleRef(String schema, String table) {
        return schema + ".\"" + table.replace("\"", "\"\"") + "\"";
    }

    public static String mysqlRef(String schema, String table) {
        return "`" + schema + "`.`" + table.replace("`", "``") + "`";
    }

    /** 源端表引用 */
    public static String srcRef(boolean oracleSide, String schema, String table) {
        return oracleSide ? oracleRef(schema, table) : mysqlRef(schema, table);
    }

    /** ColumnMapping 列表 → srcUpper→tgtUpper 映射（空白值剔除） */
    public static Map<String, String> toColMap(java.util.List<com.feige.dts.admin.dto.ColumnMapping> columns) {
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
        return m;
    }

    /** 目标端表引用（固定 MySQL） */
    public static String tgtRef(String tgtDatabase, String table) {
        return "`" + tgtDatabase + "`.`" + table.replace("`", "``") + "`";
    }

    // ============================================
    // 主键
    // ============================================

    public static String pkColName(String col, boolean oracleSide) {
        return oracleSide ? col.toUpperCase() : "`" + col + "`";
    }

    public static String joinPkColumns(List<String> cols, boolean oracleSide) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(pkColName(cols.get(i), oracleSide));
        }
        return sb.toString();
    }

    /** 读取表主键列（Oracle / MySQL），无主键返回 null */
    public static List<String> getPk(Connection conn, boolean oracleSide, String schema, String table)
            throws SQLException {
        if (oracleSide) {
            String sql = "SELECT cc.column_name FROM all_constraints c"
                    + " JOIN all_cons_columns cc ON c.constraint_name = cc.constraint_name AND c.owner = cc.owner"
                    + " WHERE c.owner = ? AND c.table_name = ? AND c.constraint_type = 'P'"
                    + " ORDER BY cc.position";
            return queryPk(conn, sql, schema.toUpperCase(), table);
        }
        String sql = "SELECT column_name FROM information_schema.key_column_usage"
                + " WHERE table_schema = ? AND table_name = ? AND constraint_name = 'PRIMARY'"
                + " ORDER BY ordinal_position";
        return queryPk(conn, sql, schema, table);
    }

    private static List<String> queryPk(Connection conn, String sql, String a, String b) throws SQLException {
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
    // keyset 滚动分页
    // ============================================

    /**
     * keyset 取下一批主键：WHERE pk > 游标 ORDER BY pk LIMIT limit。
     * 复合主键 OR 展开（Oracle 不支持行值比较）；Oracle 11g 用 ROWNUM 包裹。
     */
    public static List<List<Object>> fetchNextPkBatch(Connection conn, String tableRef,
                                                      List<String> pkColumns,
                                                      List<Object> cursor, int limit,
                                                      boolean oracleSide) throws SQLException {
        String pkCol = joinPkColumns(pkColumns, oracleSide);
        StringBuilder where = new StringBuilder();
        if (cursor != null) {
            if (pkColumns.size() == 1) {
                where.append(pkColName(pkColumns.get(0), oracleSide)).append(" > ")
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
                            where.append(pkColName(pkColumns.get(j), oracleSide)).append(" > ")
                                    .append(toSqlLiteral(cursor.get(j)));
                        } else {
                            where.append(pkColName(pkColumns.get(j), oracleSide)).append(" = ")
                                    .append(toSqlLiteral(cursor.get(j)));
                        }
                    }
                    where.append(")");
                }
            }
        }
        String sql = oracleSide
                ? "SELECT " + pkCol + " FROM (SELECT " + pkCol + " FROM " + tableRef
                        + (where.length() > 0 ? " WHERE " + where : "")
                        + " ORDER BY " + pkCol + ") WHERE ROWNUM <= " + limit
                : "SELECT " + pkCol + " FROM " + tableRef
                        + (where.length() > 0 ? " WHERE " + where : "")
                        + " ORDER BY " + pkCol + " LIMIT " + limit;
        return readPkList(conn, sql, pkColumns.size());
    }

    public static List<List<Object>> readPkList(Connection conn, String sql, int pkSize) throws SQLException {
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

    // ============================================
    // IN 分批查整行
    // ============================================

    /**
     * 按主键批量查整行（同名映射，兼容旧调用）。key = pkKeyOf(pkVals)，value = 列名(大写) → 值。
     */
    public static Map<String, Map<String, Object>> fetchRowsByPk(Connection conn, String tableRef,
                                                                 List<String> pkColumns,
                                                                 List<List<Object>> pkValues,
                                                                 boolean oracleSide,
                                                                 int batchSize) throws SQLException {
        return fetchRowsByPkMapped(conn, tableRef, pkColumns, null, pkValues, oracleSide, oracleSide, batchSize, null);
    }

    /**
     * 按主键批量查整行（支持列映射）。key = pkKeyOf(pkVals)（主键值归一，与模式无关）。
     * colMap：源列大写 → 目标列大写；空 = SELECT * 同名。
     * tgtPkColumns：目标端主键列名（映射后，空 = 用 pkColumns）。
     * oracleSide：当前查询的库是否为 Oracle（仅决定列名引号风格，不影响源/目标列选择）。
     * srcSide：true = 查源端（用源列名）；false = 查目标端（用目标列名）。
     * 行 key 统一归一为源列名（大写）——目标端列经 tgtToSrc 反查。
     */
    public static Map<String, Map<String, Object>> fetchRowsByPkMapped(Connection conn, String tableRef,
                                                                       List<String> pkColumns,
                                                                       List<String> tgtPkColumns,
                                                                       List<List<Object>> pkValues,
                                                                       boolean oracleSide,
                                                                       boolean srcSide,
                                                                       int batchSize,
                                                                       Map<String, String> colMap) throws SQLException {
        boolean mapped = colMap != null && !colMap.isEmpty();
        Map<String, String> tgtToSrc = null;
        String selectList = "*";
        List<String> wherePk;
        if (srcSide) {
            // 查源端：用源列名（Oracle/MySQL 引号风格由 oracleSide 决定）
            wherePk = pkColumns;
            if (mapped) {
                selectList = joinColNames(colMap.keySet(), oracleSide);
            }
        } else {
            // 查目标端：用目标列名（目标固定 MySQL）
            wherePk = tgtPkColumns != null && !tgtPkColumns.isEmpty() ? tgtPkColumns : pkColumns;
            if (mapped) {
                tgtToSrc = new java.util.HashMap<>();
                for (Map.Entry<String, String> e : colMap.entrySet()) {
                    tgtToSrc.put(e.getValue(), e.getKey());
                }
                selectList = joinColNames(colMap.values(), oracleSide);
            }
        }
        Map<String, Map<String, Object>> res = new LinkedHashMap<>();
        for (int start = 0; start < pkValues.size(); start += Math.max(1, batchSize)) {
            List<List<Object>> part = pkValues.subList(start, Math.min(start + Math.max(1, batchSize), pkValues.size()));
            String where = buildInWhere(wherePk, part, oracleSide);
            String sql = "SELECT " + selectList + " FROM " + tableRef + " WHERE " + where;
            try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
                int colCount = rs.getMetaData().getColumnCount();
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= colCount; i++) {
                        String label = rs.getMetaData().getColumnLabel(i).toUpperCase();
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
    private static String joinColNames(java.util.Collection<String> cols, boolean oracleSide) {
        StringBuilder sb = new StringBuilder();
        for (String c : cols) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(oracleSide ? c.toUpperCase() : "`" + c.replace("`", "``") + "`");
        }
        return sb.toString();
    }

    public static String buildInWhere(List<String> pkColumns, List<List<Object>> batch, boolean oracleSide) {
        if (pkColumns.size() == 1) {
            String col = pkColName(pkColumns.get(0), oracleSide);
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
            colList.append(pkColName(pkColumns.get(i), oracleSide));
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
    // 行 hash 与主键 key
    // ============================================

    /** 整行（排除主键列，列名大写归一 + 值归一化）MD5 */
    public static String rowHash(Map<String, Object> row, List<String> pkColumns) {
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

    /** 主键值 → key 字符串（归一化后 "||" 拼接） */
    public static String pkKeyOf(List<Object> vals) {
        StringBuilder sb = new StringBuilder();
        for (Object v : vals) {
            if (sb.length() > 0) {
                sb.append("||");
            }
            sb.append(ValueNormalizer.encode(v));
        }
        return sb.toString();
    }

    // ============================================
    // SQL 字面量 / 行数
    // ============================================

    public static String toSqlLiteral(Object v) {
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

    public static String microSuffix(Timestamp ts) {
        if (ts.getNanos() > 0) {
            return String.format(".%06d", ts.getNanos() / 1000);
        }
        return "";
    }

    public static long countRows(Connection conn, String tableRef) throws SQLException {
        String sql = "SELECT COUNT(*) C FROM " + tableRef;
        try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getLong(1);
        }
    }

    // ============================================
    // UPSERT（目标端固定 MySQL）
    // ============================================

    /**
     * UPSERT 计划：写列 + 对应源列（按位置一一对应，同名映射时与 writeCols 相同）
     * + 非主键更新列 + 预构建 SQL
     */
    public static class UpsertPlan {
        public final List<String> writeCols;
        /** 与 writeCols 位置对应的源端列名（大写，取值用） */
        public final List<String> sourceCols;
        public final List<String> updateCols;
        public final String upsertSql;

        public UpsertPlan(List<String> writeCols, List<String> sourceCols,
                          List<String> updateCols, String upsertSql) {
            this.writeCols = writeCols;
            this.sourceCols = sourceCols;
            this.updateCols = updateCols;
            this.upsertSql = upsertSql;
        }
    }

    /**
     * 构建目标端 UPSERT 计划（同名映射版，兼容旧调用）。
     */
    public static UpsertPlan buildUpsertPlan(Connection srcConn, Connection tgtConn, boolean srcIsOracle,
                                             String srcSchema, String srcTable,
                                             String tgtDatabase, String tgtTable,
                                             List<String> pkColumns) throws SQLException {
        return buildUpsertPlan(srcConn, tgtConn, srcIsOracle, srcSchema, srcTable,
                tgtDatabase, tgtTable, pkColumns, null, null);
    }

    /**
     * 构建目标端 UPSERT 计划（支持列映射版本）。
     * colMap：源列大写 → 目标列大写；空 = 同名交集（旧行为）。
     * tgtPkColumns：映射后的目标端主键列名（空 = 用 pkColumns 同名）。
     * 有映射时 writeCols = 目标表中存在的映射目标列，sourceCols 与之按位置对应。
     */
    public static UpsertPlan buildUpsertPlan(Connection srcConn, Connection tgtConn, boolean srcIsOracle,
                                             String srcSchema, String srcTable,
                                             String tgtDatabase, String tgtTable,
                                             List<String> pkColumns,
                                             List<String> tgtPkColumns,
                                             Map<String, String> colMap) throws SQLException {
        boolean mapped = colMap != null && !colMap.isEmpty();
        Set<String> srcCols = new HashSet<>();
        try (PreparedStatement ps = srcConn.prepareStatement(
                "SELECT * FROM " + srcRef(srcIsOracle, srcSchema, srcTable) + " WHERE 1=0");
             ResultSet rs = ps.executeQuery()) {
            for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) {
                srcCols.add(rs.getMetaData().getColumnLabel(i).toUpperCase());
            }
        }
        List<String> tgtCols = new ArrayList<>();
        String sql = "SELECT column_name FROM information_schema.columns"
                + " WHERE LOWER(table_schema) = LOWER(?) AND LOWER(table_name) = LOWER(?)"
                + " ORDER BY ordinal_position";
        try (PreparedStatement ps = tgtConn.prepareStatement(sql)) {
            ps.setString(1, tgtDatabase);
            ps.setString(2, tgtTable);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    tgtCols.add(rs.getString(1));
                }
            }
        }
        if (tgtCols.isEmpty()) {
            throw new SQLException("目标表 " + tgtTable + " 不存在或无列");
        }
        List<String> writeCols = new ArrayList<>();
        List<String> sourceCols = new ArrayList<>();
        if (mapped) {
            Map<String, String> tgtToSrc = new java.util.HashMap<>();
            for (Map.Entry<String, String> e : colMap.entrySet()) {
                tgtToSrc.put(e.getValue(), e.getKey());
            }
            for (String c : tgtCols) {
                String srcCol = tgtToSrc.get(c.toUpperCase());
                if (srcCol != null) {
                    writeCols.add(c);
                    sourceCols.add(srcCol);
                }
            }
        } else {
            for (String c : tgtCols) {
                if (srcCols.contains(c.toUpperCase())) {
                    writeCols.add(c);
                    sourceCols.add(c.toUpperCase());
                }
            }
        }
        List<String> tgtPk = tgtPkColumns != null && !tgtPkColumns.isEmpty() ? tgtPkColumns : pkColumns;
        for (String pk : tgtPk) {
            boolean found = false;
            for (String c : writeCols) {
                if (c.equalsIgnoreCase(pk)) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                throw new SQLException("目标表缺少主键列 " + pk + "，无法修复");
            }
        }
        List<String> updateCols = new ArrayList<>();
        for (String c : writeCols) {
            boolean isPk = false;
            for (String pk : tgtPk) {
                if (pk.equalsIgnoreCase(c)) {
                    isPk = true;
                    break;
                }
            }
            if (!isPk) {
                updateCols.add(c);
            }
        }
        if (updateCols.isEmpty()) {
            throw new SQLException("目标表与源表可比列仅剩主键，无法修复");
        }
        return new UpsertPlan(writeCols, sourceCols, updateCols,
                buildUpsertSql(writeCols, updateCols, tgtDatabase, tgtTable));
    }

    /** INSERT ... ON DUPLICATE KEY UPDATE */
    public static String buildUpsertSql(List<String> writeCols, List<String> updateCols,
                                        String tgtDatabase, String table) {
        StringBuilder sb = new StringBuilder("INSERT INTO ")
                .append(tgtRef(tgtDatabase, table)).append(" (");
        for (int i = 0; i < writeCols.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append("`").append(writeCols.get(i).replace("`", "``")).append("`");
        }
        sb.append(") VALUES (");
        for (int i = 0; i < writeCols.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append("?");
        }
        sb.append(") ON DUPLICATE KEY UPDATE ");
        for (int i = 0; i < updateCols.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            String c = updateCols.get(i).replace("`", "``");
            sb.append("`").append(c).append("` = VALUES(`").append(c).append("`)");
        }
        return sb.toString();
    }

    /**
     * 批量 UPSERT（同名取值，兼容旧调用）。
     */
    public static int[] execUpsert(Connection tgtConn, String upsertSql,
                                   List<Map<String, Object>> rows, List<String> writeCols) throws SQLException {
        return execUpsert(tgtConn, upsertSql, rows, writeCols, null);
    }

    /**
     * 批量 UPSERT。返回 [insert 行数, update 行数]（MySQL 语义：新插入 1，更新 2，无变化 0）。
     * sourceCols：与 writeCols 位置对应的源端列名（大写，取值用）；空 = 同名（writeCols）。
     * 不管理事务，由调用方决定提交方式（autocommit 或显式 commit）。
     */
    public static int[] execUpsert(Connection tgtConn, String upsertSql,
                                   List<Map<String, Object>> rows, List<String> writeCols,
                                   List<String> sourceCols) throws SQLException {
        List<String> readCols = sourceCols != null && sourceCols.size() == writeCols.size()
                ? sourceCols : writeCols;
        int inserts = 0;
        int updates = 0;
        try (PreparedStatement ps = tgtConn.prepareStatement(upsertSql)) {
            int done = 0;
            for (Map<String, Object> row : rows) {
                for (int i = 0; i < writeCols.size(); i++) {
                    Object v = row.get(readCols.get(i).toUpperCase());
                    ps.setObject(i + 1, bindSafe(v));
                }
                ps.addBatch();
                if (++done % 500 == 0) {
                    int[] ret = ps.executeBatch();
                    for (int r : ret) {
                        if (r == 1) {
                            inserts++;
                        } else if (r >= 2) {
                            updates++;
                        }
                    }
                }
            }
            int[] ret = ps.executeBatch();
            for (int r : ret) {
                if (r == 1) {
                    inserts++;
                } else if (r >= 2) {
                    updates++;
                }
            }
        }
        return new int[]{inserts, updates};
    }

    /** CLOB → 字符串（MySQL JDBC 无法直接 setObject(Clob)），其余原样 */
    private static Object bindSafe(Object v) {
        if (v instanceof Clob) {
            try {
                return ((Clob) v).getSubString(1, (int) ((Clob) v).length());
            } catch (SQLException e) {
                return ValueNormalizer.normalize(v);
            }
        }
        return v;
    }
}
