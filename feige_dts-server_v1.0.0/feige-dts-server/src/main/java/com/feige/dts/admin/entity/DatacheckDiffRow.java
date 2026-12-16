package com.feige.dts.admin.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.io.Serializable;
import java.util.Date;

/**
 * 校验差异主键明细(datacheck_diff_row)。
 * 相对源端：目标端缺少 / 内容差异 / 目标端增多，每条差异一行。
 *
 * @Version 2.1.2
 */
@Data
@TableName("feige_datacheck_diff_row")
public class DatacheckDiffRow implements Serializable {

    private static final long serialVersionUID = 1L;

    public static final String TYPE_TGT_MISSING = "TGT_MISSING";
    public static final String TYPE_TGT_DIFF = "TGT_DIFF";
    public static final String TYPE_TGT_EXTRA = "TGT_EXTRA";

    public static final String REPAIR_PENDING = "PENDING";
    public static final String REPAIR_FIXED = "FIXED";
    public static final String REPAIR_SKIPPED = "SKIPPED";

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    @TableField("run_id")
    private Long runId;

    @TableField("task_id")
    private Long taskId;

    @TableField("src_table")
    private String srcTable;

    @TableField("tgt_table")
    private String tgtTable;

    /**
     * 主键列名，逗号分隔
     */
    @TableField("pk_columns")
    private String pkColumns;

    /**
     * 主键值 JSON 数组（复合主键为多元素，如 ["1","A"]）
     */
    @TableField("pk_value")
    private String pkValue;

    /**
     * TGT_MISSING / TGT_DIFF / TGT_EXTRA
     */
    @TableField("diff_type")
    private String diffType;

    /**
     * PENDING / FIXED / SKIPPED
     */
    @TableField("repair_status")
    private String repairStatus;

    @TableField("create_time")
    private Date createTime;
}
