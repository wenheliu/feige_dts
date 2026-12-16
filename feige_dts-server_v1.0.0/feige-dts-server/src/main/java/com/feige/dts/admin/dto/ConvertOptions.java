package com.feige.dts.admin.dto;

import lombok.Data;

import java.io.Serializable;

/**
 * DDL 转换选项
 *
 * @ClassName ConvertOptions
 * @Version 2.1.2
 */
@Data
public class ConvertOptions implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * 字符集
     */
    private String charset = "utf8mb4";

    /**
     * 排序规则
     */
    private String collate = "utf8mb4_bin";

    /**
     * 存储引擎
     */
    private String engine = "InnoDB";

    /**
     * 表名转小写
     */
    private boolean lowerCaseTableName = true;

    /**
     * 字段名转小写
     */
    private boolean lowerCaseColumnName = true;

    /**
     * 表冲突策略：IF_NOT_EXISTS / DROP_CREATE（SKIP 为历史取值，等同 IF_NOT_EXISTS）
     */
    private String conflictStrategy = "IF_NOT_EXISTS";

    /**
     * 是否启用 AI
     */
    private boolean aiEnabled = true;

    /**
     * AI 全量转换模式：所有表都交给大模型转换，规则引擎结果仅作 AI 失败时的回落
     */
    private boolean aiForAll = true;

    /**
     * 用户自定义 AI 提示词，非空时追加在内置提示词之后
     */
    private String aiPrompt;

    /**
     * AI 每次请求携带的表数量（1~20，null 时使用默认值 5）
     */
    private Integer aiBatchSize;

    /**
     * AI 并行请求数（1~64，null 时使用默认值 4）
     */
    private Integer aiConcurrency;

    /**
     * 整个 schema 同步（true 时忽略 tables 参数）
     */
    private boolean allTables = false;

    /**
     * 表名过滤前缀，多个用逗号分隔
     */
    private String tablePrefix;

    /**
     * 需要排除的表名，多个用逗号分隔
     */
    private String excludeTables;
}
