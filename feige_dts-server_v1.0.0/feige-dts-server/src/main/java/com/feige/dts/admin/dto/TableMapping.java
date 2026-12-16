package com.feige.dts.admin.dto;

import lombok.Data;

import java.io.Serializable;
import java.util.List;

/**
 * 表映射项（migrate_task.table_mapping JSON 数组的元素）
 *
 * @Version 2.1.2
 */
@Data
public class TableMapping implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * 源表名
     */
    private String srcTable;

    /**
     * 目标表名
     */
    private String tgtTable;

    /**
     * 主键列（逗号分隔，识别自源端，展示用）
     */
    private String pkColumns;

    /**
     * 表级分片数覆盖（1~32；null = 用全局 migrateConfig.tableShards）
     */
    private Integer tableShards;

    /**
     * 表级写入批次覆盖（每 N 行 executeBatch+commit；null = 用全局 migrateConfig.batchSize）
     */
    private Integer batchSize;

    /**
     * 字段映射（空/null = 全列同名隐式映射，兼容未配置字段映射的表）
     */
    private List<ColumnMapping> columns;
}
