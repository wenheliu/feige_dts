package com.feige.dts.admin.dto;

import lombok.Data;

import java.io.Serializable;
import java.util.List;

/**
 * 一致性校验任务保存请求
 *
 * @Version 2.1.2
 */
@Data
public class DatacheckTaskSaveReq implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * 任务 id（更新时必填）
     */
    private Long id;

    private String taskName;

    /**
     * 源数据源 id（Oracle 或 MySQL）
     */
    private Long srcDsId;

    /**
     * 源 schema / database
     */
    private String srcSchema;

    /**
     * 目标数据源 id（MySQL）
     */
    private Long tgtDsId;

    /**
     * 目标 database
     */
    private String tgtSchema;

    /**
     * 校验配置
     */
    private CheckConfig checkConfig;

    /**
     * 表级配置（仅存有覆盖值的表；null 字段=继承全局）
     */
    private List<CheckTableConfig> tableConfigs;
}
