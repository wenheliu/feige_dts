package com.feige.dts.admin.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.io.Serializable;

/**
 * 数据迁移表级进度(migrate_table_result)
 *
 * @Version 2.1.2
 */
@Data
@TableName("feige_migrate_table_result")
public class MigrateTableResult implements Serializable {

    private static final long serialVersionUID = 1L;

    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_RUNNING = "RUNNING";
    public static final String STATUS_SUCCESS = "SUCCESS";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_CANCELED = "CANCELED";

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    @TableField("run_id")
    private Long runId;

    /**
     * 源表
     */
    @TableField("src_table")
    private String srcTable;

    /**
     * 目标表
     */
    @TableField("tgt_table")
    private String tgtTable;

    /**
     * 主键列（逗号分隔，展示用）
     */
    @TableField("pk_columns")
    private String pkColumns;

    /**
     * PENDING/RUNNING/SUCCESS/FAILED/CANCELED
     */
    @TableField("status")
    private String status;

    /**
     * 源表总行数（进度分母）
     */
    @TableField("total_rows")
    private Long totalRows;

    /**
     * 已迁移行数
     */
    @TableField("done_rows")
    private Long doneRows;

    @TableField("error_msg")
    private String errorMsg;

    /**
     * 增量模式：该表增量起始 SCN（全量记录为空）
     */
    @TableField("start_scn")
    private Long startScn;

    /**
     * 单表耗时 ms
     */
    @TableField("cost_ms")
    private Long costMs;
}
