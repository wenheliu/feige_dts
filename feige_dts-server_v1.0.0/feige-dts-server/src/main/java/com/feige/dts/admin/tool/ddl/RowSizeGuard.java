package com.feige.dts.admin.tool.ddl;

import com.feige.dts.admin.dto.ColumnMeta;
import com.feige.dts.admin.dto.TableMeta;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * MySQL 行大小预算守卫。
 * <p>
 * MySQL 每行所有列的定义字节总和上限 65,535（varchar(n) utf8mb4 按 4n+2 计）。
 * 几十个 VARCHAR2(2000) 这类表，单列都合法、合计必超限，建表报 1118 Row size too large。
 * 本守卫在类型映射后按表核算：超限时从最长的 varchar 列开始逐个降级为
 * text（溢出页存储，行内仅占 ~12 字节指针），刚够即停，
 * 最大限度保留 varchar 特性（DEFAULT 值、前缀索引、内存临时表友好）。
 * 不超限的表一个列都不动：单列 varchar(2000) 保留 varchar(2000)。
 *
 * @ClassName RowSizeGuard
 * @Version 2.1.2
 */
public final class RowSizeGuard {

    private static final int MAX_ROW_BYTES = 65535;

    /**
     * text/blob 行内只占指针+长度，按 12 字节保守计
     */
    private static final int LOB_PTR_BYTES = 12;

    private static final Pattern PAREN_LEN = Pattern.compile("\\((\\d+)");

    private RowSizeGuard() {
    }

    /**
     * 就地核算并按需降级，告警写入 meta.getWarnings()
     */
    public static void enforce(TableMeta meta, String charset) {
        List<ColumnMeta> cols = meta.getColumns();
        if (cols == null || cols.isEmpty()) {
            return;
        }
        int w = bytesPerChar(charset);
        long total = 0;
        for (ColumnMeta col : cols) {
            total += rowBytes(col, w);
        }
        if (total <= MAX_ROW_BYTES) {
            return;
        }

        // 降级候选：varchar（含 nvarchar）→ text，varbinary → blob，按声明长度降序逐个处理
        List<ColumnMeta> candidates = new ArrayList<>();
        for (ColumnMeta col : cols) {
            String t = dstType(col);
            if (t.startsWith("varchar") || t.startsWith("nvarchar")
                    || t.startsWith("varbinary")) {
                candidates.add(col);
            }
        }
        candidates.sort(Comparator.comparingLong(RowSizeGuard::declaredLen).reversed());

        long before = total;
        List<String> downgraded = new ArrayList<>();
        for (ColumnMeta col : candidates) {
            if (total <= MAX_ROW_BYTES) {
                break;
            }
            total -= rowBytes(col, w) - LOB_PTR_BYTES;
            col.setDstType(dstType(col).startsWith("varbinary") ? "blob" : "text");
            downgraded.add(col.getName());
        }

        StringBuilder msg = new StringBuilder();
        msg.append("全表列字节预算 ").append(before)
                .append(" 超过 MySQL 每行 65,535 上限（建表将报 1118 Row size too large），")
                .append("已将最长的 ").append(downgraded.size()).append(" 个 varchar 列降级为 text：");
        int show = Math.min(downgraded.size(), 10);
        for (int i = 0; i < show; i++) {
            msg.append(downgraded.get(i));
            if (i < show - 1) {
                msg.append("、");
            }
        }
        if (downgraded.size() > show) {
            msg.append(" 等 ").append(downgraded.size()).append(" 列");
        }
        meta.getWarnings().add(msg.toString());

        if (total > MAX_ROW_BYTES) {
            meta.getWarnings().add("全列降级为 text/blob 后行预算仍为 " + total
                    + "，可能仍超限，请人工检查列数与 binary/char 列");
        }
    }

    /**
     * 该列计入行大小预算的字节数；无法识别的类型按 8 字节保守计
     */
    private static long rowBytes(ColumnMeta col, int w) {
        String t = dstType(col);
        int len = declaredLen(col);
        if (t.startsWith("varchar") || t.startsWith("nvarchar")) {
            return (long) len * w + 2;
        }
        if (t.startsWith("char")) {
            return (long) len * w;
        }
        if (t.startsWith("varbinary")) {
            return len + 2L;
        }
        if (t.startsWith("binary")) {
            return len;
        }
        if (t.contains("text") || t.contains("blob")) {
            return LOB_PTR_BYTES;
        }
        return 8;
    }

    private static int declaredLen(ColumnMeta col) {
        Matcher m = PAREN_LEN.matcher(dstType(col));
        return m.find() ? Integer.parseInt(m.group(1)) : 0;
    }

    private static String dstType(ColumnMeta col) {
        return col.getDstType() == null ? StringUtils.EMPTY : col.getDstType().toLowerCase(Locale.ROOT);
    }

    /**
     * 字符集每字符最大字节数：utf8mb4=4、utf8=3、gbk/big5=2、其余按 4 保守计
     */
    private static int bytesPerChar(String charset) {
        if (StringUtils.isBlank(charset)) {
            return 4;
        }
        String c = charset.trim().toLowerCase(Locale.ROOT);
        if (c.contains("mb4")) {
            return 4;
        }
        if (c.startsWith("utf8")) {
            return 3;
        }
        if (c.contains("gbk") || c.contains("big5")) {
            return 2;
        }
        return 4;
    }
}
