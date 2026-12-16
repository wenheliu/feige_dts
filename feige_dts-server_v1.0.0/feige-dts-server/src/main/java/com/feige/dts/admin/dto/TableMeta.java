package com.feige.dts.admin.dto;

import lombok.Data;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

/**
 * 表元数据（与具体数据库无关的中间模型）
 *
 * @ClassName TableMeta
 * @Version 2.1.2
 */
@Data
public class TableMeta implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * 表名
     */
    private String name;

    /**
     * 表注释
     */
    private String comment;

    /**
     * 所属 schema（Oracle owner）
     */
    private String schema;

    /**
     * 字段列表
     */
    private List<ColumnMeta> columns = new ArrayList<>();

    /**
     * 主键列名（按复合主键顺序）
     */
    private List<String> primaryKeys = new ArrayList<>();

    /**
     * 对象类型（TABLE / VIEW / SYNONYM ...），用于预检
     */
    private String objectType;

    /**
     * Oracle 原始 DDL（可选，作为 AI 上下文补充）
     */
    private String srcDdl;

    /**
     * 转换后的 MySQL DDL
     */
    private String dstDdl;

    /**
     * 补自增主键版 MySQL DDL（仅无主键表生成）
     */
    private String dstDdlWithPk;

    /**
     * 工具自动补充的自增主键列名（如 id / pk_id / pk_id_2），仅无主键表有值
     */
    private String autoPkColumn;

    /**
     * 是否使用了 AI 结果
     */
    private boolean aiUsed = false;

    /**
     * 告警信息
     */
    private List<String> warnings = new ArrayList<>();

    public boolean hasPrimaryKey() {
        return primaryKeys != null && !primaryKeys.isEmpty();
    }
}
