package com.feige.dts.admin.tool.ddl;

import com.feige.dts.admin.dto.ColumnMeta;
import com.feige.dts.admin.dto.ConvertOptions;
import com.feige.dts.admin.dto.TableMeta;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 按规则把 Oracle 表元数据拼装成 MySQL DDL。
 *
 * @ClassName OracleToMysqlDdlBuilder
 * @Version 2.1.2
 */
public final class OracleToMysqlDdlBuilder {

    private static final int MAX_IDENTIFIER_LEN = 64;

    private OracleToMysqlDdlBuilder() {
    }

    /**
     * 生成建表语句，同时把产生的告警写入 meta.getWarnings()
     */
    public static void build(TableMeta meta, ConvertOptions opt, String database) {
        String tableName = resolveName(meta.getName(), opt.isLowerCaseTableName());
        if (tableName.length() > MAX_IDENTIFIER_LEN) {
            String old = tableName;
            tableName = tableName.substring(0, MAX_IDENTIFIER_LEN);
            meta.getWarnings().add("表名 " + old + " 超过 MySQL 64 字符上限，已截断为 " + tableName);
        }

        List<String> colDefs = new ArrayList<>();
        List<String> pkCols = new ArrayList<>();

        for (ColumnMeta col : sortedColumns(meta)) {
            String colName = resolveName(col.getName(), opt.isLowerCaseColumnName());
            if (colName.length() > MAX_IDENTIFIER_LEN) {
                String old = colName;
                colName = colName.substring(0, MAX_IDENTIFIER_LEN);
                meta.getWarnings().add("表 " + tableName + " 的字段 " + old + " 超过 64 字符上限，已截断");
            }
            if (StringUtils.isNotBlank(col.getWarning())) {
                meta.getWarnings().add("表 " + tableName + "." + colName + "：" + col.getWarning());
            }
            StringBuilder sb = new StringBuilder();
            sb.append(quote(colName)).append(' ').append(col.getDstType());
            if (col.isPrimaryKey()) {
                sb.append(" NOT NULL");
                if (col.isAutoIncrement()) {
                    sb.append(" AUTO_INCREMENT");
                }
            } else if (col.isNullable()) {
                // 可空列：源端有可转换的默认值则保留，否则回落 DEFAULT NULL
                String def = defaultClause(col);
                if (StringUtils.isNotBlank(def)) {
                    sb.append(def);
                } else {
                    // text/blob 列不允许 DEFAULT 值（老版本 MySQL 连 DEFAULT NULL 都报 1101）
                    String dt = col.getDstType() == null ? StringUtils.EMPTY : col.getDstType().toLowerCase(Locale.ROOT);
                    if (!dt.contains("text") && !dt.contains("blob")) {
                        sb.append(" DEFAULT NULL");
                    }
                }
            } else {
                sb.append(" NOT NULL");
                String def = defaultClause(col);
                if (StringUtils.isNotBlank(def)) {
                    sb.append(def);
                }
            }
            if (StringUtils.isNotBlank(col.getComment())) {
                sb.append(" COMMENT '").append(escapeQuote(col.getComment())).append("'");
            }
            colDefs.add(sb.toString());
            if (col.isPrimaryKey()) {
                pkCols.add(quote(colName));
            }
        }

        if (pkCols.isEmpty()) {
            meta.getWarnings().add("表 " + tableName + " 无主键，生成的建表语句不含 PRIMARY KEY");
        } else {
            colDefs.add("PRIMARY KEY (" + String.join(",", pkCols) + ")");
        }

        StringBuilder ddl = new StringBuilder();
        ddl.append("CREATE TABLE ");
        if (!"DROP_CREATE".equalsIgnoreCase(opt.getConflictStrategy())) {
            ddl.append("IF NOT EXISTS ");
        }
        ddl.append(qualifiedName(database, tableName)).append(" (\n");
        ddl.append("  ").append(String.join(",\n  ", colDefs)).append("\n");
        ddl.append(") ENGINE=").append(nullToDefault(opt.getEngine(), "InnoDB"));
        ddl.append(" DEFAULT CHARSET=").append(nullToDefault(opt.getCharset(), "utf8mb4"));
        ddl.append(" COLLATE=").append(nullToDefault(opt.getCollate(), "utf8mb4_bin"));
        if (StringUtils.isNotBlank(meta.getComment())) {
            ddl.append(" COMMENT='").append(escapeQuote(meta.getComment())).append("'");
        }
        meta.setDstDdl(ddl.toString());
    }

    /**
     * 依据元数据还原一份可读的 Oracle 建表语句，用于预览时左右对照。
     * 不调用 DBMS_METADATA：那需要额外权限，且整库场景下逐表调用太慢。
     */
    public static void buildSrc(TableMeta meta) {
        StringBuilder sb = new StringBuilder();
        sb.append("CREATE TABLE ");
        if (StringUtils.isNotBlank(meta.getSchema())) {
            sb.append(meta.getSchema()).append(".");
        }
        sb.append(meta.getName()).append(" (\n");

        List<String> cols = new ArrayList<>();
        for (ColumnMeta col : sortedColumns(meta)) {
            StringBuilder cs = new StringBuilder("  ").append(col.getName()).append(" ").append(col.getSrcType());
            String type = col.getSrcType() == null ? StringUtils.EMPTY : col.getSrcType().toUpperCase(Locale.ROOT);
            if ("NUMBER".equals(type)) {
                if (col.getPrecision() > 0) {
                    cs.append("(").append(col.getPrecision());
                    if (col.getScale() > 0) {
                        cs.append(",").append(col.getScale());
                    }
                    cs.append(")");
                }
            } else if (isLengthType(type) && col.getLength() > 0) {
                cs.append("(").append(col.getLength()).append(")");
            }
            if (!col.isNullable()) {
                cs.append(" NOT NULL");
            }
            cols.add(cs.toString());
        }
        if (!meta.getPrimaryKeys().isEmpty()) {
            cols.add("  PRIMARY KEY (" + String.join(",", meta.getPrimaryKeys()) + ")");
        }
        sb.append(String.join(",\n", cols)).append("\n)");
        if (StringUtils.isNotBlank(meta.getComment())) {
            sb.append(" COMMENT '").append(escapeQuote(meta.getComment())).append("'");
        }
        meta.setSrcDdl(sb.toString());
    }

    private static boolean isLengthType(String upperType) {
        return "VARCHAR2".equals(upperType) || "NVARCHAR2".equals(upperType)
                || "CHAR".equals(upperType) || "NCHAR".equals(upperType) || "RAW".equals(upperType);
    }

    /**
     * 生成对应的删除语句，作为执行失败时的回滚预案
     */
    public static String buildDrop(TableMeta meta, ConvertOptions opt, String database) {
        String tableName = resolveName(meta.getName(), opt.isLowerCaseTableName());
        if (tableName.length() > MAX_IDENTIFIER_LEN) {
            tableName = tableName.substring(0, MAX_IDENTIFIER_LEN);
        }
        return "DROP TABLE IF EXISTS " + qualifiedName(database, tableName) + ";";
    }

    private static List<ColumnMeta> sortedColumns(TableMeta meta) {
        List<ColumnMeta> cols = new ArrayList<>(meta.getColumns());
        cols.sort((a, b) -> {
            int pa = a.getPosition() == null ? 0 : a.getPosition();
            int pb = b.getPosition() == null ? 0 : b.getPosition();
            return Integer.compare(pa, pb);
        });
        return cols;
    }

    private static String defaultClause(ColumnMeta col) {
        String v = col.getDefaultValue();
        if (v == null) {
            return StringUtils.EMPTY;
        }
        v = v.trim();
        if (v.isEmpty() || "NULL".equalsIgnoreCase(v)) {
            return StringUtils.EMPTY;
        }
        // TEXT/BLOB 系列不允许默认值
        String type = col.getDstType() == null ? StringUtils.EMPTY : col.getDstType().toLowerCase(Locale.ROOT);
        if (type.contains("text") || type.contains("blob")) {
            return StringUtils.EMPTY;
        }
        if (v.matches("-?\\d+") || v.matches("-?\\d+\\.\\d+")) {
            return " DEFAULT " + v;
        }
        if (v.length() >= 2 && v.startsWith("'") && v.endsWith("'")) {
            String inner = v.substring(1, v.length() - 1).replace("'", "''");
            return " DEFAULT '" + inner + "'";
        }
        String upper = v.toUpperCase(Locale.ROOT);
        if (upper.contains("SYSDATE") || upper.contains("CURRENT_TIMESTAMP")) {
            // MySQL 仅允许时间类型列使用 CURRENT_TIMESTAMP 默认值
            if (type.contains("datetime") || type.contains("timestamp")) {
                // MySQL 8 严格规则：列声明了 fsp 时，默认值里的 CURRENT_TIMESTAMP 必须带相同 fsp，否则 1067
                int fsp = fspOf(col.getDstType());
                return fsp > 0 ? " DEFAULT CURRENT_TIMESTAMP(" + fsp + ")" : " DEFAULT CURRENT_TIMESTAMP";
            }
            col.setWarning("默认值 " + v + " 需要时间类型列，与目标类型 " + col.getDstType() + " 不匹配，已丢弃");
            return StringUtils.EMPTY;
        }
        // 函数、伪列、复杂表达式一律丢弃，避免生成非法 DDL
        col.setWarning("默认值 " + v + " 为函数/表达式，MySQL 无法对应，已丢弃");
        return StringUtils.EMPTY;
    }

    /**
     * 从目标类型（如 datetime(6)）解析小数秒精度，无精度或解析失败返回 0
     */
    private static int fspOf(String dstType) {
        if (dstType == null) {
            return 0;
        }
        int i = dstType.indexOf('(');
        if (i < 0) {
            return 0;
        }
        int j = dstType.indexOf(')', i);
        if (j < 0) {
            return 0;
        }
        try {
            return Integer.parseInt(dstType.substring(i + 1, j).trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String resolveName(String name, boolean lowerCase) {
        if (name == null) {
            return StringUtils.EMPTY;
        }
        return lowerCase ? name.toLowerCase(Locale.ROOT) : name;
    }

    private static String qualifiedName(String database, String table) {
        if (StringUtils.isBlank(database)) {
            return quote(table);
        }
        return quote(database) + "." + quote(table);
    }

    private static String quote(String identifier) {
        return "`" + identifier.replace("`", "``") + "`";
    }

    private static String escapeQuote(String text) {
        return text == null ? StringUtils.EMPTY : text.replace("'", "''");
    }

    private static String nullToDefault(String v, String def) {
        return StringUtils.isBlank(v) ? def : v;
    }
}
