package com.feige.dts.admin.tool.ddl;

import com.feige.dts.admin.dto.ColumnMeta;
import org.apache.commons.lang3.StringUtils;

import java.util.Locale;

/**
 * Oracle → MySQL 8 类型映射规则表。
 * <p>
 * 规则覆盖率是这个功能可用性的关键：规则能覆盖的类型直接映射，
 * 覆盖不到的打上 needAi 标记交给 AI 决策，AI 不可用时再回落到安全类型。
 *
 * @ClassName TypeMapper
 * @Version 2.1.2
 */
public final class TypeMapper {

    /**
     * utf8mb4 下 VARCHAR 单列最大字符数（16383 * 4 = 65532，未超 65535 行大小上限）
     */
    private static final int MAX_VARCHAR_CHARS = 16383;

    /**
     * 规则未覆盖类型时的兜底类型
     */
    private static final String FALLBACK_TYPE = "longtext";

    private TypeMapper() {
    }

    /**
     * 就地为字段填充 dstType / needAi / warning
     */
    public static void map(ColumnMeta col) {
        String raw = col.getSrcType() == null ? StringUtils.EMPTY : col.getSrcType().trim().toUpperCase(Locale.ROOT);
        String base = baseType(raw);

        if (raw.contains("WITH LOCAL TIME ZONE")) {
            col.setDstType("datetime(" + Math.min(precisionOf(raw), 6) + ")");
            return;
        }
        if (raw.contains("WITH TIME ZONE")) {
            int tzp = precisionOf(raw);
            col.setDstType(tzp > 0 ? "datetime(" + Math.min(tzp, 6) + ")" : "datetime");
            col.setWarning("TIMESTAMP WITH TIME ZONE 的时区信息在 MySQL 中无对应类型，已转 DATETIME，按 JVM 时区取本地时间");
            return;
        }
        if (base.startsWith("INTERVAL")) {
            if (raw.contains("DAY")) {
                col.setDstType("time");
            } else {
                col.setDstType("varchar(64)");
                col.setWarning("INTERVAL 类型 MySQL 无对应，已转 varchar(64)");
            }
            return;
        }

        switch (base) {
            case "VARCHAR2":
            case "NVARCHAR2":
                // base 已是大写；MySQL 无独立 NVARCHAR 类型，NVARCHAR2 也统一按 varchar 处理（长度均按字符计）
                col.setDstType(varcharType(col));
                return;
            case "CHAR":
            case "NCHAR":
                int charLen = col.getLength() > 0 ? col.getLength() : 1;
                col.setDstType(charLen <= 255 ? "char(" + charLen + ")" : "varchar(" + charLen + ")");
                return;
            case "NUMBER":
                col.setDstType(numberType(col));
                return;
            case "FLOAT":
                col.setDstType("double");
                col.setWarning("Oracle FLOAT 为二进制精度，已按 double 处理，如需精确小数请手工调整为 decimal");
                return;
            case "BINARY_FLOAT":
                col.setDstType("float");
                return;
            case "BINARY_DOUBLE":
                col.setDstType("double");
                return;
            case "DATE":
                // Oracle DATE 含时分秒，转 MySQL DATE 会丢时间
                col.setDstType("datetime");
                return;
            case "TIMESTAMP":
                int p = precisionOf(raw);
                col.setDstType(p > 0 ? "datetime(" + Math.min(p, 6) + ")" : "datetime");
                return;
            case "CLOB":
            case "NCLOB":
            case "LONG":
            case "XMLTYPE":
                col.setDstType("longtext");
                return;
            case "BLOB":
            case "LONG RAW":
                col.setDstType("longblob");
                return;
            case "RAW":
                int rawLen = col.getLength() > 0 ? col.getLength() : 2000;
                col.setDstType(rawLen <= 65535 ? "varbinary(" + rawLen + ")" : "blob");
                return;
            case "ROWID":
                col.setDstType("varchar(18)");
                return;
            case "UROWID":
                col.setDstType("varchar(64)");
                return;
            default:
                // 规则未覆盖（自定义对象类型 / VARRAY / 嵌套表 / 空间类型等）
                col.setNeedAi(true);
                col.setDstType(FALLBACK_TYPE);
                col.setWarning("类型 " + raw + " 未内置映射规则，已兜底为 " + FALLBACK_TYPE + "，建议启用 AI 或手工确认");
                return;
        }
    }

    private static String varcharType(ColumnMeta col) {
        int len = col.getLength() > 0 ? col.getLength() : 255;
        if (len > MAX_VARCHAR_CHARS) {
            col.setWarning("长度 " + len + " 超过 utf8mb4 下单列 VARCHAR 上限 " + MAX_VARCHAR_CHARS + "，已转 mediumtext");
            return "mediumtext";
        }
        return "varchar(" + len + ")";
    }

    private static String numberType(ColumnMeta col) {
        int p = col.getPrecision();
        int s = col.getScale();
        if (p <= 0) {
            if (s > 0) {
                return "decimal(38," + s + ")";
            }
            // 裸 NUMBER（未声明精度）：按 100 行采样结论判定整数/小数
            if (Boolean.TRUE.equals(col.getFractionSampled())) {
                col.setWarning("NUMBER 未声明精度，采样 100 行发现小数，已按 decimal(38,10) 处理");
                return "decimal(38,10)";
            }
            if (Boolean.FALSE.equals(col.getFractionSampled())) {
                col.setWarning("NUMBER 未声明精度，采样 100 行均为整数，已按 bigint 处理；若尾部存在未采样到的小数将被舍入");
            } else {
                col.setWarning("NUMBER 未声明精度且未能采样（表无数据或读取失败），已按 bigint 处理，如该列含小数请手工调整");
            }
            return "bigint";
        }
        if (s <= 0) {
            // 负 scale（如 NUMBER(9,-2)）实际范围上限为 10^(p+|s|)，分档须用有效位数
            int effP = s < 0 ? (int) Math.min((long) p - s, 65L) : p;
            if (effP <= 2) {
                return "tinyint";
            }
            if (effP <= 4) {
                return "smallint";
            }
            if (effP <= 9) {
                return "int";
            }
            if (effP <= 18) {
                return "bigint";
            }
            if (effP <= 65) {
                return "decimal(" + effP + ",0)";
            }
            col.setWarning("精度 " + p + " 超过 MySQL decimal 上限 65，已裁剪为 decimal(65,0)");
            return "decimal(65,0)";
        }
        if (p > 65 || s > 30) {
            col.setWarning("精度 (" + p + "," + s + ") 超过 MySQL decimal(65,30) 上限，已裁剪");
        }
        return "decimal(" + Math.min(p, 65) + "," + Math.min(s, 30) + ")";
    }

    private static String baseType(String raw) {
        int paren = raw.indexOf('(');
        String base = paren > 0 ? raw.substring(0, paren).trim() : raw;
        return base.trim().toUpperCase(Locale.ROOT);
    }

    private static int precisionOf(String raw) {
        int i = raw.indexOf('(');
        if (i < 0) {
            return 0;
        }
        int j = raw.indexOf(')', i);
        if (j < 0) {
            return 0;
        }
        try {
            return Integer.parseInt(raw.substring(i + 1, j).trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
