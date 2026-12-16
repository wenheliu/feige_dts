package com.feige.dts.admin.tool.ddl;

import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.feige.dts.admin.dto.ColumnMeta;
import com.feige.dts.admin.dto.TableMeta;
import com.feige.dts.admin.entity.JobDatasource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.*;

/**
 * Oracle 元数据抓取器。
 * <p>
 * 全部基于 all_* 系列数据字典视图 + OWNER 过滤（不同于项目原有的 user_*、dba_* 混用写法，
 * 那两种要么只能看当前用户、要么需要 DBA 权限，无法按任意 schema 取数）。
 * 所有查询均为批量，避免逐表往返。
 *
 * @ClassName OracleMetaFetcher
 * @Version 2.1.2
 */
public class OracleMetaFetcher {

    private static final Logger logger = LoggerFactory.getLogger(OracleMetaFetcher.class);

    /**
     * Oracle IN 列表上限 1000，取 200 留足余量
     */
    private static final int IN_CHUNK = 200;

    private final JobDatasource datasource;

    public OracleMetaFetcher(JobDatasource datasource) {
        this.datasource = datasource;
    }

    /**
     * 列出当前账号可见、且确实拥有表的 schema
     */
    public List<String> getSchemas() {
        String sql = "SELECT DISTINCT t.OWNER FROM ALL_TABLES t ORDER BY t.OWNER";
        List<String> res = Lists.newArrayList();
        try (JdbcSession session = JdbcSession.open(datasource)) {
            try (PreparedStatement ps = session.get().prepareStatement(sql);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    res.add(rs.getString(1));
                }
            }
        } catch (SQLException e) {
            logger.error("[OracleMetaFetcher getSchemas] {}", e.getMessage());
        }
        return res;
    }

    /**
     * 列出指定 schema 下的普通表（排除视图/同义词等）
     */
    public List<String> getTables(String schema) {
        String sql = "SELECT t.TABLE_NAME FROM ALL_TABLES t WHERE t.OWNER = ? ORDER BY t.TABLE_NAME";
        List<String> res = Lists.newArrayList();
        try (JdbcSession session = JdbcSession.open(datasource)) {
            try (PreparedStatement ps = session.get().prepareStatement(sql)) {
                ps.setString(1, schema);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        res.add(rs.getString(1));
                    }
                }
            }
        } catch (SQLException e) {
            logger.error("[OracleMetaFetcher getTables] {}", e.getMessage());
        }
        return res;
    }

    /**
     * 批量抓取表元数据。tables 为空表示整个 schema。
     */
    public List<TableMeta> fetch(String schema, List<String> tables) {
        List<String> targetTables = (tables == null || tables.isEmpty()) ? getTables(schema) : tables;
        if (targetTables.isEmpty()) {
            return Lists.newArrayList();
        }
        Map<String, TableMeta> metaMap = new LinkedHashMap<>();
        for (String t : targetTables) {
            TableMeta meta = new TableMeta();
            meta.setName(t);
            meta.setSchema(schema);
            metaMap.put(t, meta);
        }
        try (JdbcSession session = JdbcSession.open(datasource)) {
            Connection conn = session.get();
            fillColumns(conn, schema, targetTables, metaMap);
            fillComments(conn, schema, targetTables, metaMap);
            fillPrimaryKeys(conn, schema, targetTables, metaMap);
            fillDefaults(conn, schema, targetTables, metaMap);
            fillFractionSamples(conn, schema, metaMap);
        } catch (SQLException e) {
            logger.error("[OracleMetaFetcher fetch] {}", e.getMessage());
        }
        return Lists.newArrayList(metaMap.values());
    }

    /**
     * 找出指定范围内缺少主键的表。
     * 一条 SQL 完成，不逐表判断。
     */
    public Set<String> findNoPkTables(String schema, List<String> tables) {
        List<String> targetTables = (tables == null || tables.isEmpty()) ? getTables(schema) : tables;
        Set<String> res = new HashSet<>();
        if (targetTables.isEmpty()) {
            return res;
        }
        String sql = "SELECT t.TABLE_NAME FROM ALL_TABLES t WHERE t.OWNER = ? " +
                " AND NOT EXISTS (SELECT 1 FROM ALL_CONSTRAINTS c WHERE c.OWNER = t.OWNER" +
                " AND c.TABLE_NAME = t.TABLE_NAME AND c.CONSTRAINT_TYPE = 'P' AND c.STATUS = 'ENABLED')";
        try (JdbcSession session = JdbcSession.open(datasource)) {
            for (List<String> chunk : chunks(targetTables)) {
                StringBuilder sb = new StringBuilder(sql);
                sb.append(" AND t.TABLE_NAME IN (").append(placeholders(chunk.size())).append(")");
                try (PreparedStatement ps = session.get().prepareStatement(sb.toString())) {
                    ps.setString(1, schema);
                    for (int i = 0; i < chunk.size(); i++) {
                        ps.setString(i + 2, chunk.get(i));
                    }
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            res.add(rs.getString(1));
                        }
                    }
                }
            }
        } catch (SQLException e) {
            logger.error("[OracleMetaFetcher findNoPkTables] {}", e.getMessage());
        }
        return res;
    }

    private void fillColumns(Connection conn, String schema, List<String> tables, Map<String, TableMeta> metaMap)
            throws SQLException {
        String sql = "SELECT c.TABLE_NAME, c.COLUMN_NAME, c.DATA_TYPE, c.DATA_LENGTH, c.CHAR_LENGTH," +
                " c.CHAR_USED, c.DATA_PRECISION, c.DATA_SCALE, c.NULLABLE, c.COLUMN_ID" +
                " FROM ALL_TAB_COLUMNS c WHERE c.OWNER = ?";
        for (List<String> chunk : chunks(tables)) {
            StringBuilder sb = new StringBuilder(sql);
            sb.append(" AND c.TABLE_NAME IN (").append(placeholders(chunk.size())).append(")");
            sb.append(" ORDER BY c.TABLE_NAME, c.COLUMN_ID");
            try (PreparedStatement ps = conn.prepareStatement(sb.toString())) {
                ps.setString(1, schema);
                for (int i = 0; i < chunk.size(); i++) {
                    ps.setString(i + 2, chunk.get(i));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        TableMeta meta = metaMap.get(rs.getString("TABLE_NAME"));
                        if (meta == null) {
                            continue;
                        }
                        ColumnMeta col = new ColumnMeta();
                        col.setName(rs.getString("COLUMN_NAME"));
                        col.setSrcType(rs.getString("DATA_TYPE"));
                        // VARCHAR2(n CHAR) 时 DATA_LENGTH 是字节数，应取 CHAR_LENGTH
                        String charUsed = rs.getString("CHAR_USED");
                        int charLen = getInt(rs, "CHAR_LENGTH");
                        col.setLength("C".equals(charUsed) && charLen > 0 ? charLen : getInt(rs, "DATA_LENGTH"));
                        col.setPrecision(getInt(rs, "DATA_PRECISION"));
                        col.setScale(getInt(rs, "DATA_SCALE"));
                        col.setNullable("Y".equals(rs.getString("NULLABLE")));
                        col.setPosition(getInt(rs, "COLUMN_ID"));
                        meta.getColumns().add(col);
                    }
                }
            }
        }
    }

    private void fillComments(Connection conn, String schema, List<String> tables, Map<String, TableMeta> metaMap)
            throws SQLException {
        String sql = "SELECT c.TABLE_NAME, cc.COLUMN_NAME, cc.COMMENTS FROM ALL_COL_COMMENTS cc" +
                " JOIN ALL_TAB_COMMENTS c ON c.OWNER = cc.OWNER AND c.TABLE_NAME = cc.TABLE_NAME" +
                " WHERE cc.OWNER = ?";
        for (List<String> chunk : chunks(tables)) {
            StringBuilder sb = new StringBuilder(sql);
            sb.append(" AND cc.TABLE_NAME IN (").append(placeholders(chunk.size())).append(")");
            try (PreparedStatement ps = conn.prepareStatement(sb.toString())) {
                ps.setString(1, schema);
                for (int i = 0; i < chunk.size(); i++) {
                    ps.setString(i + 2, chunk.get(i));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        TableMeta meta = metaMap.get(rs.getString("TABLE_NAME"));
                        if (meta == null) {
                            continue;
                        }
                        String colName = rs.getString("COLUMN_NAME");
                        String comment = rs.getString("COMMENTS");
                        for (ColumnMeta col : meta.getColumns()) {
                            if (col.getName().equals(colName)) {
                                col.setComment(comment);
                                break;
                            }
                        }
                    }
                }
            }
        }
        // 表注释
        String tabSql = "SELECT TABLE_NAME, COMMENTS FROM ALL_TAB_COMMENTS WHERE OWNER = ? AND COMMENTS IS NOT NULL";
        try (PreparedStatement ps = conn.prepareStatement(tabSql)) {
            ps.setString(1, schema);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    TableMeta meta = metaMap.get(rs.getString("TABLE_NAME"));
                    if (meta != null) {
                        meta.setComment(rs.getString("COMMENTS"));
                    }
                }
            }
        }
    }

    private void fillPrimaryKeys(Connection conn, String schema, List<String> tables, Map<String, TableMeta> metaMap)
            throws SQLException {
        String sql = "SELECT cc.TABLE_NAME, cc.COLUMN_NAME, cc.POSITION" +
                " FROM ALL_CONS_COLUMNS cc" +
                " JOIN ALL_CONSTRAINTS c ON c.OWNER = cc.OWNER AND c.CONSTRAINT_NAME = cc.CONSTRAINT_NAME" +
                " WHERE cc.OWNER = ? AND c.CONSTRAINT_TYPE = 'P' AND c.STATUS = 'ENABLED'";
        Map<String, Map<Integer, String>> pkMap = Maps.newHashMap();
        for (List<String> chunk : chunks(tables)) {
            StringBuilder sb = new StringBuilder(sql);
            sb.append(" AND cc.TABLE_NAME IN (").append(placeholders(chunk.size())).append(")");
            try (PreparedStatement ps = conn.prepareStatement(sb.toString())) {
                ps.setString(1, schema);
                for (int i = 0; i < chunk.size(); i++) {
                    ps.setString(i + 2, chunk.get(i));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String table = rs.getString("TABLE_NAME");
                        Map<Integer, String> posMap = pkMap.computeIfAbsent(table, k -> new TreeMap<>());
                        posMap.put(getInt(rs, "POSITION"), rs.getString("COLUMN_NAME"));
                    }
                }
            }
        }
        pkMap.forEach((table, posMap) -> {
            TableMeta meta = metaMap.get(table);
            if (meta == null) {
                return;
            }
            meta.setPrimaryKeys(Lists.newArrayList(posMap.values()));
            for (ColumnMeta col : meta.getColumns()) {
                if (meta.getPrimaryKeys().contains(col.getName())) {
                    col.setPrimaryKey(true);
                    // 主键列在 Oracle 中允许为空，但迁到 MySQL 必须非空
                    col.setNullable(false);
                }
            }
        });
    }

    /**
     * DATA_DEFAULT 是 LONG 类型，必须单独查询且最先读取，否则 Oracle JDBC 会报错。
     * 失败时静默降级为无默认值，不影响主流程。
     */
    private void fillDefaults(Connection conn, String schema, List<String> tables, Map<String, TableMeta> metaMap) {
        String sql = "SELECT DATA_DEFAULT, TABLE_NAME, COLUMN_NAME FROM ALL_TAB_COLUMNS" +
                " WHERE OWNER = ? AND DATA_DEFAULT IS NOT NULL";
        try {
            for (List<String> chunk : chunks(tables)) {
                StringBuilder sb = new StringBuilder(sql);
                sb.append(" AND TABLE_NAME IN (").append(placeholders(chunk.size())).append(")");
                try (PreparedStatement ps = conn.prepareStatement(sb.toString())) {
                    ps.setString(1, schema);
                    for (int i = 0; i < chunk.size(); i++) {
                        ps.setString(i + 2, chunk.get(i));
                    }
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            String def = rs.getString(1);
                            TableMeta meta = metaMap.get(rs.getString(2));
                            if (meta == null) {
                                continue;
                            }
                            String colName = rs.getString(3);
                            for (ColumnMeta col : meta.getColumns()) {
                                if (col.getName().equals(colName)) {
                                    col.setDefaultValue(def);
                                    break;
                                }
                            }
                        }
                    }
                }
            }
        } catch (SQLException e) {
            logger.warn("[OracleMetaFetcher fillDefaults] 读取默认值失败，已跳过: {}", e.getMessage());
        }
    }

    /**
     * 裸 NUMBER（未声明精度）列的 100 行数据采样：
     * 采样内全为整数 → fractionSampled=FALSE（TypeMapper 转 bigint）；
     * 含小数 → TRUE（转 decimal(38,10)）；空表/查询失败保持 null（未采样，按 bigint 兜底+告警）。
     * 一表一条 SQL 覆盖该表全部裸 NUMBER 列；NULL 值行按整数对待；
     * 标识符经白名单校验后拼接，单表失败不影响其余表。
     */
    private void fillFractionSamples(Connection conn, String schema, Map<String, TableMeta> metaMap) {
        for (Map.Entry<String, TableMeta> entry : metaMap.entrySet()) {
            TableMeta meta = entry.getValue();
            if (!isPlainIdentifier(schema) || !isPlainIdentifier(meta.getName())) {
                continue;
            }
            List<ColumnMeta> bare = new ArrayList<>();
            for (ColumnMeta col : meta.getColumns()) {
                String t = col.getSrcType() == null ? "" : col.getSrcType().trim().toUpperCase(Locale.ROOT);
                int p = col.getPrecision() == null ? 0 : col.getPrecision();
                int s = col.getScale() == null ? 0 : col.getScale();
                if ("NUMBER".equals(t) && p <= 0 && s <= 0 && isPlainIdentifier(col.getName())) {
                    bare.add(col);
                }
            }
            if (bare.isEmpty()) {
                continue;
            }
            StringBuilder selects = new StringBuilder();
            StringBuilder sums = new StringBuilder();
            for (ColumnMeta col : bare) {
                if (selects.length() > 0) {
                    selects.append(", ");
                    sums.append(", ");
                }
                String q = "\"" + col.getName() + "\"";
                selects.append(q);
                sums.append("SUM(CASE WHEN ").append(q).append(" <> TRUNC(").append(q).append(") THEN 1 ELSE 0 END)");
            }
            String sql = "SELECT " + sums + " FROM (SELECT " + selects
                    + " FROM \"" + schema + "\".\"" + meta.getName() + "\" WHERE ROWNUM <= 100)";
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery(sql)) {
                if (rs.next()) {
                    for (int i = 0; i < bare.size(); i++) {
                        Object v = rs.getObject(i + 1);
                        if (v == null) {
                            // 空表：SUM 返回 NULL，保持未采样
                            continue;
                        }
                        bare.get(i).setFractionSampled(((Number) v).longValue() > 0);
                    }
                }
            } catch (SQLException e) {
                logger.warn("[OracleMetaFetcher fillFractionSamples] 表 {} 采样失败，按未采样处理: {}",
                        meta.getName(), e.getMessage());
            }
        }
    }

    /**
     * Oracle 普通标识符白名单（字母开头，字母/数字/_ $ # 组成）。
     * 采样 SQL 的表名/列名来自数据字典，仍需校验后拼接，防引号/分号等注入面。
     */
    private boolean isPlainIdentifier(String name) {
        return name != null && !name.isEmpty() && name.length() <= 128
                && name.matches("^[A-Za-z][A-Za-z0-9_$#]*$");
    }

    private int getInt(ResultSet rs, String column) {
        try {
            int v = rs.getInt(column);
            return rs.wasNull() ? 0 : v;
        } catch (SQLException e) {
            return 0;
        }
    }

    private List<List<String>> chunks(List<String> list) {
        List<List<String>> res = Lists.newArrayList();
        for (int i = 0; i < list.size(); i += IN_CHUNK) {
            res.add(list.subList(i, Math.min(i + IN_CHUNK, list.size())));
        }
        return res;
    }

    private String placeholders(int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            if (i > 0) {
                sb.append(",");
            }
            sb.append("?");
        }
        return sb.toString();
    }
}
