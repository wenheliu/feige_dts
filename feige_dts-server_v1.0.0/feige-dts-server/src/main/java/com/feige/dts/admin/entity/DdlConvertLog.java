package com.feige.dts.admin.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.io.Serializable;
import java.util.Date;

/**
 * DDL 转换记录(ddl_convert_log)
 *
 * @Version 2.1.2
 */
@Data
@TableName("feige_ddl_convert_log")
public class DdlConvertLog implements Serializable {

    private static final long serialVersionUID = 1L;

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    @TableField("task_id")
    private String taskId;

    @TableField("src_ds_id")
    private Long srcDsId;

    @TableField("src_schema")
    private String srcSchema;

    @TableField("tgt_ds_id")
    private Long tgtDsId;

    @TableField("tgt_database")
    private String tgtDatabase;

    @TableField("table_count")
    private Integer tableCount;

    @TableField("create_time")
    private Date createTime;
}
