package com.feige.dts.admin.dto;

import lombok.Data;

import java.io.Serializable;
import java.util.List;

/**
 * 校验表级配置（迁移 TableMapping 同款模式）：
 * 存于 datacheck_task.table_config（JSON 数组），仅存有覆盖值的表，
 * 可空字段 = 继承全局 CheckConfig 对应配置，运行时按源表名忽略大小写匹配。
 *
 * @Version 2.1.2
 */
@Data
public class CheckTableConfig implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * 源表名（匹配键，忽略大小写）
     */
    private String srcTable;

    /**
     * 目标表名（同名对应，仅展示用）
     */
    private String tgtTable;

    /**
     * 比对分批大小（null=继承全局 batchSize）
     */
    private Integer batchSize;

    /**
     * 表内分片并发（null=继承全局 checkShards）
     */
    private Integer checkShards;

    /**
     * 字段映射（null/空 = 同名隐式映射全列对比；tgtColumn 空白的行保存后 = 该源列不参与对比）
     */
    private List<ColumnMapping> columns;
}
