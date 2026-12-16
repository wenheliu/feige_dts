package com.feige.dts.admin.tool.datacheck;

import java.math.BigDecimal;
import java.sql.Clob;
import java.sql.Timestamp;
import java.text.Normalizer;
import java.text.SimpleDateFormat;

/**
 * 值规范化（data_check 脚本 normalize 的 Java 版）。
 * <p>
 * 两端（Oracle/MySQL）类型差异统一：
 * - null 与空白串 → null
 * - 布尔 → 1/0
 * - 数值统一 BigDecimal.stripTrailingZeros().toPlainString()（比脚本的 int→float 更严谨，
 *   Oracle NUMBER 与 MySQL INT/DECIMAL 规范化后字符串一致）
 * - 时间戳含微秒时带微秒（yyyy-MM-dd HH:mm:ss.SSSSSS），否则到秒
 * - CLOB/BLOB → utf-8 解码（失败回退 latin-1）
 * - 字符串 NFC 规范化 + 去不可见字符（Cc/Cf/Cs/Co/Cn）+ trim
 *
 * @Version 2.1.2
 */
public final class ValueNormalizer {

    private ValueNormalizer() {
    }

    /**
     * 规范化为对比用字符串，空白返回 null。
     */
    public static String normalize(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof Boolean) {
            return ((Boolean) v) ? "1" : "0";
        }
        if (v instanceof BigDecimal) {
            return normalizeDecimal((BigDecimal) v);
        }
        if (v instanceof Double || v instanceof Float) {
            return normalizeDecimal(BigDecimal.valueOf(((Number) v).doubleValue()));
        }
        if (v instanceof Number) {
            // Integer/Long/Short/Byte：整数字面量即可
            return v.toString();
        }
        if (v instanceof Timestamp) {
            return formatTimestamp((Timestamp) v);
        }
        if (v instanceof java.sql.Date) {
            // Oracle DATE 经 JDBC 映射可能到 Timestamp，Date 类型按 00:00:00 补齐
            return new SimpleDateFormat("yyyy-MM-dd").format((java.util.Date) v) + " 00:00:00";
        }
        if (v instanceof byte[]) {
            return decodeBytes((byte[]) v);
        }
        if (v instanceof Clob) {
            try {
                Clob clob = (Clob) v;
                String s = clob.getSubString(1, (int) clob.length());
                return cleanString(s);
            } catch (Exception e) {
                return null;
            }
        }
        // 其他（含 String / Timestamp 之外的时间类型等）走字符串清理
        return cleanString(v.toString());
    }

    /** 归一化后 null 的哨兵（避免 String.valueOf(null) 变成 "null" 与真实字符串 "null" 碰撞） */
    private static final String NULL_SENTINEL = "\u0001";

    /**
     * 归一化后用于拼接 hash/key 的安全编码。
     * null/空串/空白 → 哨兵；非 null → "长度:值"（长度前缀保证值内含 ||、= 等分隔符也不会歧义）。
     */
    public static String encode(Object v) {
        String n = normalize(v);
        return n == null ? NULL_SENTINEL : (n.length() + ":" + n);
    }

    /**
     * 行 hash：排除主键列，列名大写排序，COL=VAL 以 || 连接后 MD5。
     */
    public static String md5(String raw) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            byte[] digest = md.digest(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(32);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String normalizeDecimal(BigDecimal d) {
        BigDecimal stripped = d.stripTrailingZeros();
        if (stripped.compareTo(BigDecimal.ZERO) == 0) {
            return "0";
        }
        return stripped.toPlainString();
    }

    private static String formatTimestamp(Timestamp ts) {
        String base = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(ts);
        int micros = ts.getNanos() / 1000;
        if (ts.getNanos() > 0) {
            return base + String.format(".%06d", micros);
        }
        return base;
    }

    private static String decodeBytes(byte[] bytes) {
        String decoded;
        try {
            decoded = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            decoded = new String(bytes, java.nio.charset.StandardCharsets.ISO_8859_1);
        }
        return cleanString(decoded);
    }

    /**
     * NFC 规范化 + 去不可见字符（Cc/Cf/Cs/Co/Cn）+ trim，空白返回 null。
     */
    public static String cleanString(String s) {
        if (s == null) {
            return null;
        }
        String nfc = Normalizer.normalize(s, Normalizer.Form.NFC);
        StringBuilder sb = new StringBuilder(nfc.length());
        for (int i = 0; i < nfc.length(); i++) {
            char c = nfc.charAt(i);
            if (isInvisible(c)) {
                continue;
            }
            sb.append(c);
        }
        String cleaned = sb.toString().trim();
        return cleaned.isEmpty() ? null : cleaned;
    }

    private static boolean isInvisible(char c) {
        if (Character.isISOControl(c)) {
            return true;
        }
        int type = Character.getType(c);
        // FORMAT(-) / SURROGATE / PRIVATE_USE / UNASSIGNED
        return type == Character.FORMAT
                || type == Character.SURROGATE
                || type == Character.PRIVATE_USE
                || type == Character.UNASSIGNED;
    }
}
