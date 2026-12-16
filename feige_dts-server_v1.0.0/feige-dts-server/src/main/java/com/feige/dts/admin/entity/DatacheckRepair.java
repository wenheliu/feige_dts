package com.feige.dts.admin.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.io.Serializable;
import java.util.Date;

/**
 * 校验差异修复记录(datacheck_repair)。
 * 对差异表按主键行级 UPSERT 修复 + 复检结论。
 *
 * @Version 2.1.2
 */
@Data
@TableName("feige_datacheck_repair")
public class DatacheckRepair implements Serializable {

    private static final long serialVersionUID = 1L;

    public static final String TRIGGER_AUTO = "AUTO";
    public static final String TRIGGER_MANUAL = "MANUAL";

    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_RUNNING = "RUNNING";
    public static final String STATUS_SUCCESS = "SUCCESS";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_CANCELED = "CANCELED";
    public static final String STATUS_SKIP_NOPK = "SKIP_NOPK";
    public static final String STATUS_SKIP_OVERFLOW = "SKIP_OVERFLOW";

    public static final String RECHECK_MATCH = "MATCH";
    public static final String RECHECK_DIFF = "DIFF";

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    /**
     * 修复批次（一次修复多表聚合展示）
     */
    @TableField("batch_id")
    private Long batchId;

    @TableField("task_id")
    private Long taskId;

    /**
     * 触发它的校验 run（自动闭环）
     */
    @TableField("run_id")
    private Long runId;

    @TableField("src_table")
    private String srcTable;

    @TableField("tgt_table")
    private String tgtTable;

    /**
     * AUTO 自动闭环 / MANUAL 手动
     */
    @TableField("trigger_type")
    private String triggerType;

    /**
     * PENDING/RUNNING/SUCCESS/FAILED/CANCELED/SKIP_NOPK/SKIP_OVERFLOW
     */
    @TableField("status")
    private String status;

    /**
     * 已扫描对比行数
     */
    @TableField("checked_rows")
    private Long checkedRows;

    /**
     * 源表总行数（进度条分母）
     */
    @TableField("total_rows")
    private Long totalRows;

    /**
     * 补充行数（目标缺失）
     */
    @TableField("insert_rows")
    private Long insertRows;

    /**
     * 修正行数（内容差异）
     */
    @TableField("update_rows")
    private Long updateRows;

    /**
     * 删除行数（目标增多，需开启对齐删除）
     */
    @TableField("delete_rows")
    private Long deleteRows;

    /**
     * 第几轮修复
     */
    @TableField("round_no")
    private Integer roundNo;

    /**
     * 复检结果 MATCH / DIFF
     */
    @TableField("recheck_status")
    private String recheckStatus;

    /**
     * 复检剩余差异数
     */
    @TableField("recheck_diff")
    private Integer recheckDiff;

    @TableField("error_msg")
    private String errorMsg;

    @TableField("start_time")
    private Date startTime;

    @TableField("end_time")
    private Date endTime;
}
