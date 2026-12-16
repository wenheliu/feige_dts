package com.feige.dts.admin.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.io.Serializable;
import java.util.Date;

/**
 * 一致性校验执行历史(datacheck_run)
 *
 * @Version 2.1.2
 */
@Data
@TableName("feige_datacheck_run")
public class DatacheckRun implements Serializable {

    private static final long serialVersionUID = 1L;

    public static final String STATUS_RUNNING = "RUNNING";
    public static final String STATUS_SUCCESS = "SUCCESS";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_CANCELED = "CANCELED";

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    @TableField("task_id")
    private Long taskId;

    /**
     * RUNNING / SUCCESS / FAILED / CANCELED
     */
    @TableField("status")
    private String status;

    /**
     * 对比表总数
     */
    @TableField("total_tables")
    private Integer totalTables;

    /**
     * 已完成表数（进度）
     */
    @TableField("done_tables")
    private Integer doneTables;

    /**
     * 参与内容对比表数
     */
    @TableField("content_checked")
    private Integer contentChecked;

    /**
     * 内容一致表数
     */
    @TableField("match_count")
    private Integer matchCount;

    /**
     * 内容差异表数
     */
    @TableField("diff_count")
    private Integer diffCount;

    /**
     * 无主键仅行数对比表数（不计入一致性）
     */
    @TableField("no_pk_count")
    private Integer noPkCount;

    /**
     * 错误表数
     */
    @TableField("error_count")
    private Integer errorCount;

    /**
     * 差异行数超阈值中止对比的表数
     */
    @TableField("overflow_count")
    private Integer overflowCount;

    /**
     * 行数不一致表数
     */
    @TableField("row_count_diff_count")
    private Integer rowCountDiffCount;

    /**
     * 一致率 %（内容一致 / 参与内容对比表数）
     */
    @TableField("match_rate")
    private Double matchRate;

    /**
     * 源端表数
     */
    @TableField("src_table_count")
    private Integer srcTableCount;

    /**
     * 目标端表数
     */
    @TableField("tgt_table_count")
    private Integer tgtTableCount;

    /**
     * 仅源端存在的表（逗号分隔）
     */
    @TableField("only_in_src")
    private String onlyInSrc;

    /**
     * 仅目标端存在的表（逗号分隔）
     */
    @TableField("only_in_tgt")
    private String onlyInTgt;

    /**
     * 报告文件路径
     */
    @TableField("report_path")
    private String reportPath;

    @TableField("error_msg")
    private String errorMsg;

    @TableField("start_time")
    private Date startTime;

    @TableField("end_time")
    private Date endTime;
}
