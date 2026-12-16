package com.feige.dts.admin.dto;

import lombok.Data;

import java.io.Serializable;

/**
 * 字段元数据（与具体数据库无关的中间模型）
 *
 * @ClassName ColumnMeta
 * @Version 2.1.2
 */
@Data
public class ColumnMeta implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * 字段名（原样，保留 Oracle 的大小写）
     */
    private String name;

    /**
     * Oracle 原始类型，如 VARCHAR2 / NUMBER / DATE
     */
    private String srcType;

    /**
     * 字符长度（VARCHAR2/CHAR），字节长度（RAW）
     */
    private Integer length;

    /**
     * 数字总精度（NUMBER(p,s) 的 p）
     */
    private Integer precision;

    /**
     * 数字小数位（NUMBER(p,s) 的 s）
     */
    private Integer scale;

    /**
     * 是否可为空，Oracle NULLABLE='Y' 表示可空
     */
    private boolean nullable = true;

    /**
     * 默认值表达式
     */
    private String defaultValue;

    /**
     * 字段注释
     */
    private String comment;

    /**
     * 字段序号
     */
    private Integer position;

    /**
     * 是否主键列
     */
    private boolean primaryKey = false;

    /**
     * 是否自增列（工具自动补充的主键列用，仅目标端 MySQL 输出 AUTO_INCREMENT）
     */
    private boolean autoIncrement = false;

    /**
     * 转换后的 MySQL 类型（含长度/精度），如 varchar(64)、decimal(18,2)
     */
    private String dstType;

    /**
     * 该字段是否需要由 AI 介入（规则未覆盖）
     */
    private boolean needAi = false;

    /**
     * 转换告警，如"精度可能丢失"
     */
    private String warning;

    /**
     * 裸 NUMBER（未声明精度）列的 100 行采样结论：
     * TRUE=采样到小数；FALSE=采样全为整数；null=未采样（如空表/类型不适用）
     */
    private Boolean fractionSampled;
}
