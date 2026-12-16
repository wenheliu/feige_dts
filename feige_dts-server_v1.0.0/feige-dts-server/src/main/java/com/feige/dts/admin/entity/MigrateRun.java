package com.feige.dts.admin.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.io.Serializable;
import java.util.Date;

/**
 * 数据迁移执行记录(migrate_run)
 *
 * @Version 2.1.2
 */
@Data
@TableName("feige_migrate_run")
public class MigrateRun implements Serializable {

    private static final long serialVersionUID = 1L;

    public static final String STATUS_RUNNING = "RUNNING";
    public static final String STATUS_SUCCESS = "SUCCESS";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_CANCELED = "CANCELED";
    /** 增量 run 暂停（断点续传：从 task.last_scn 继续） */
    public static final String STATUS_PAUSED = "PAUSED";
    /** 任务终止（终态，任务不允许再启动；SCN 保留展示） */
    public static final String STATUS_STOPPED = "STOPPED";

    /** 全量 */
    public static final String MODE_FULL = "full";
    /** 重跑指定表 */
    public static final String MODE_RETRY = "retry";
    /** 增量尾随（LogMiner） */
    public static final String MODE_INCR = "incr";

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    @TableField("task_id")
    private Long taskId;

    /**
     * 本轮类型：full 全量 / incr 增量（二期）
     */
    @TableField("mode")
    private String mode;

    @TableField("status")
    private String status;

    @TableField("total_tables")
    private Integer totalTables;

    @TableField("done_tables")
    private Integer doneTables;

    @TableField("success_tables")
    private Integer successTables;

    @TableField("failed_tables")
    private Integer failedTables;

    /**
     * 总迁移行数
     */
    @TableField("total_rows")
    private Long totalRows;

    @TableField("inserted_rows")
    private Long insertedRows;

    @TableField("updated_rows")
    private Long updatedRows;

    @TableField("deleted_rows")
    private Long deletedRows;

    /**
     * 本轮起点：SCN（正向）或 binlog pos（反向），二期增量衔接
     */
    @TableField("start_scn")
    private Long startScn;

    /**
     * 本轮终点：SCN 或 binlog pos
     */
    @TableField("end_scn")
    private Long endScn;

    @TableField("error_msg")
    private String errorMsg;

    @TableField("start_time")
    private Date startTime;

    @TableField("end_time")
    private Date endTime;
}
