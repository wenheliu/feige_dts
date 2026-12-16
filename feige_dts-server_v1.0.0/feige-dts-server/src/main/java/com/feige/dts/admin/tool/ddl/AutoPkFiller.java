package com.feige.dts.admin.tool.ddl;

import com.feige.dts.admin.dto.ColumnMeta;
import com.feige.dts.admin.dto.ConvertOptions;
import com.feige.dts.admin.dto.TableMeta;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 为无主键表生成"补自增主键版"DDL。
 * <p>
 * 规则：主键列名优先用 id；id 已存在（忽略大小写）则用 pk_id；
 * pk_id 也存在则 pk_id_2、pk_id_3 ... 依次递增。
 * 补主键版走独立副本构建，不污染原元数据，原样转换结果保持不变。
 *
 * @ClassName AutoPkFiller
 * @Version 2.1.2
 */
public final class AutoPkFiller {

    private static final String ID = "id";
    private static final String PK_ID = "pk_id";

    private AutoPkFiller() {
    }

    /**
     * 为无主键表生成补自增主键版 DDL 并写回 meta.dstDdlWithPk / meta.autoPkColumn。
     * 有主键的表直接跳过。
     */
    public static void fill(TableMeta meta, ConvertOptions opt, String database) {
        if (meta == null || meta.hasPrimaryKey()) {
            return;
        }
        String pkName = pickPkName(meta.getColumns());
        TableMeta copy = copyOf(meta, pkName);
        OracleToMysqlDdlBuilder.build(copy, opt, database);
        meta.setDstDdlWithPk(copy.getDstDdl());
        meta.setAutoPkColumn(pkName);
    }

    /**
     * 主键列名决策：id -> pk_id -> pk_id_2 -> pk_id_3 ...（存在性判断忽略大小写）
     */
    static String pickPkName(List<ColumnMeta> columns) {
        Set<String> lower = new HashSet<>();
        if (columns != null) {
            for (ColumnMeta col : columns) {
                if (col != null && StringUtils.isNotBlank(col.getName())) {
                    lower.add(col.getName().toLowerCase(Locale.ROOT));
                }
            }
        }
        if (!lower.contains(ID)) {
            return ID;
        }
        if (!lower.contains(PK_ID)) {
            return PK_ID;
        }
        for (int i = 2; ; i++) {
            String candidate = PK_ID + "_" + i;
            if (!lower.contains(candidate)) {
                return candidate;
            }
        }
    }

    /**
     * 复制一份元数据并注入自增主键列。副本的 warnings 与原表隔离，
     * 列对象只读共享（build 不改写列）。
     */
    private static TableMeta copyOf(TableMeta meta, String pkName) {
        TableMeta copy = new TableMeta();
        copy.setName(meta.getName());
        copy.setComment(meta.getComment());
        copy.setSchema(meta.getSchema());
        copy.setObjectType(meta.getObjectType());
        copy.setSrcDdl(meta.getSrcDdl());
        List<ColumnMeta> cols = new ArrayList<>();
        ColumnMeta pk = new ColumnMeta();
        pk.setName(pkName);
        pk.setDstType("bigint");
        pk.setNullable(false);
        pk.setPrimaryKey(true);
        pk.setAutoIncrement(true);
        pk.setPosition(0);
        pk.setComment("自增主键(工具自动生成)");
        cols.add(pk);
        if (meta.getColumns() != null) {
            cols.addAll(meta.getColumns());
        }
        copy.setColumns(cols);
        List<String> pks = new ArrayList<>();
        pks.add(pkName);
        copy.setPrimaryKeys(pks);
        return copy;
    }
}
