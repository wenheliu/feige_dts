package com.feige.dts.admin.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.io.Serializable;
import java.util.Date;

/**
 * 数据迁移任务(migrate_task)
 *
 * @Version 2.1.2
 */
@Data
@TableName("feige_migrate_task")
public class MigrateTask implements Serializable {

    private static final long serialVersionUID = 1L;

    public static final String MODE_FULL = "FULL";
    public static final String MODE_INCREMENTAL = "INCREMENTAL";
    public static final String MODE_FULL_PLUS_INCR = "FULL_PLUS_INCR";

    public static final String READ_SNAPSHOT = "SNAPSHOT";
    public static final String READ_NORMAL = "NORMAL";

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    @TableField("task_name")
    private String taskName;

    /**
     * 源数据源 id（正向=Oracle，反向=MySQL）
     */
    @TableField("src_ds_id")
    private Long srcDsId;

    /**
     * 源 schema（Oracle）或 database（MySQL）
     */
    @TableField("src_schema")
    private String srcSchema;

    @TableField("tgt_ds_id")
    private Long tgtDsId;

    /**
     * 目标 database（MySQL）或 schema（Oracle）
     */
    @TableField("tgt_schema")
    private String tgtSchema;

    /**
     * 表映射 JSON 数组：[{"srcTable":"","tgtTable":"","pkColumns":""}]
     */
    @TableField("table_mapping")
    private String tableMapping;

    /**
     * FULL 全量 / INCREMENTAL 增量 / FULL_PLUS_INCR 全量+增量
     */
    @TableField("sync_mode")
    private String syncMode;

    /**
     * SNAPSHOT 一致性快照读 / NORMAL 普通读
     */
    @TableField("read_mode")
    private String readMode;

    /**
     * 配置 JSON：concurrency/batchSize/fetchSize/truncate
     */
    @TableField("migrate_config")
    private String migrateConfig;

    /**
     * 增量水位：Oracle SCN（正向，二期增量衔接）；终止后保留展示（已应用到该 SCN）
     */
    @TableField("last_scn")
    private Long lastScn;

    /**
     * 任务已终止（1=终态，不允许再启动；终止时 run 状态 STOPPED，last_scn 保留展示）
     */
    @TableField("`terminated`")
    private Integer terminated;

    /**
     * 增量水位：MySQL binlog 文件（反向，二期）
     */
    @TableField("last_binlog_file")
    private String lastBinlogFile;

    /**
     * 增量水位：binlog 位点（反向，二期）
     */
    @TableField("last_binlog_pos")
    private Long lastBinlogPos;

    @TableField("create_time")
    private Date createTime;

    @TableField("update_time")
    private Date updateTime;
}
