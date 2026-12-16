package com.feige.dts.admin.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.io.Serializable;
import java.util.Date;

/**
 * 一致性校验任务(datacheck_task)
 *
 * @Version 2.1.2
 */
@Data
@TableName("feige_datacheck_task")
public class DatacheckTask implements Serializable {

    private static final long serialVersionUID = 1L;

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    /**
     * 任务名
     */
    @TableField("task_name")
    private String taskName;

    /**
     * 源数据源 id（Oracle 或 MySQL）
     */
    @TableField("src_ds_id")
    private Long srcDsId;

    /**
     * 源 schema / database
     */
    @TableField("src_schema")
    private String srcSchema;

    /**
     * 目标数据源 id（MySQL）
     */
    @TableField("tgt_ds_id")
    private Long tgtDsId;

    /**
     * 目标 database
     */
    @TableField("tgt_schema")
    private String tgtSchema;

    /**
     * 校验配置 JSON（对应脚本 config.yaml 的 COMPARE/OUTPUT 部分）
     */
    @TableField("check_config")
    private String checkConfig;

    /**
     * 表级配置 JSON：[{"srcTable":"","tgtTable":"","batchSize":null,"checkShards":null}]
     * 仅存有覆盖值的表，null 字段=继承全局
     */
    @TableField("table_config")
    private String tableConfig;

    @TableField("create_user")
    private String createUser;

    @TableField("create_time")
    private Date createTime;

    @TableField("update_time")
    private Date updateTime;
}
