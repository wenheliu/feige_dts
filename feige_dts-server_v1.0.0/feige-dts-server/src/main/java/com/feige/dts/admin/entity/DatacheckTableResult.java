package com.feige.dts.admin.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.io.Serializable;

/**
 * 一致性校验表级对比结果(datacheck_table_result)
 *
 * @Version 2.1.2
 */
@Data
@TableName("feige_datacheck_table_result")
public class DatacheckTableResult implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * 内容对比结果：MATCH 一致 / DIFF 差异 / NO_PK 无主键未对比内容 / ERROR 错误 / SKIP 跳过
     */
    public static final String STATUS_MATCH = "MATCH";
    public static final String STATUS_DIFF = "DIFF";
    public static final String STATUS_NO_PK = "NO_PK";
    public static final String STATUS_ERROR = "ERROR";
    public static final String STATUS_SKIP = "SKIP";

    /**
     * 表级状态：PENDING 待对比 / RUNNING 对比中 / DONE 完成
     */
    public static final String TABLE_STATUS_PENDING = "PENDING";
    public static final String TABLE_STATUS_RUNNING = "RUNNING";
    public static final String TABLE_STATUS_DONE = "DONE";

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    @TableField("run_id")
    private Long runId;

    /**
     * 源表名
     */
    @TableField("src_table")
    private String srcTable;

    /**
     * 目标表名
     */
    @TableField("tgt_table")
    private String tgtTable;

    /**
     * full 全量 / sample 抽样 / count_only 仅行数
     */
    @TableField("check_mode")
    private String checkMode;

    /**
     * PENDING 待对比 / RUNNING 对比中 / DONE 完成
     */
    @TableField("status")
    private String status;

    /**
     * 主键列（逗号分隔）
     */
    @TableField("pk_columns")
    private String pkColumns;

    /**
     * 源行数
     */
    @TableField("src_rows")
    private Long srcRows;

    /**
     * 目标行数
     */
    @TableField("tgt_rows")
    private Long tgtRows;

    /**
     * 行数是否一致
     */
    @TableField("row_count_match")
    private Boolean rowCountMatch;

    /**
     * 采样/对比行数
     */
    @TableField("sampled_rows")
    private Integer sampledRows;

    /**
     * 已完成对比行数（对比中动态刷新）
     */
    @TableField("compared_rows")
    private Integer comparedRows;

    /**
     * 一致行数
     */
    @TableField("matched_rows")
    private Integer matchedRows;

    /**
     * 差异行数
     */
    @TableField("diff_rows")
    private Integer diffRows;

    /**
     * 目标缺失行数
     */
    @TableField("missing_rows")
    private Integer missingRows;

    /**
     * 目标端增多行数（目标有源无，反向扫描产出）
     */
    @TableField("extra_rows")
    private Integer extraRows;

    /**
     * 边校验边修（全量+自动修复）补充行数
     */
    @TableField("repaired_insert")
    private Integer repairedInsert;

    /**
     * 边校验边修（全量+自动修复）修正行数
     */
    @TableField("repaired_update")
    private Integer repairedUpdate;

    /**
     * 修复闭环：对齐删除目标端增多行数
     */
    @TableField("repaired_delete")
    private Integer repairedDelete;

    /**
     * 内容对比结果
     */
    @TableField("content_status")
    private String contentStatus;

    @TableField("error_msg")
    private String errorMsg;

    /**
     * 差异摘要 JSON（前 50 条，界面弹窗展示）
     */
    @TableField("diff_sample")
    private String diffSample;
}
