package com.feige.dts.admin.dto;

import lombok.Data;

import java.io.Serializable;
import java.util.List;

/**
 * 迁移任务保存请求
 *
 * @Version 2.1.2
 */
@Data
public class MigrateTaskSaveReq implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * 更新时必填
     */
    private Long id;

    private String taskName;

    private Long srcDsId;

    /**
     * 源 schema（Oracle）或 database（MySQL）
     */
    private String srcSchema;

    private Long tgtDsId;

    /**
     * 目标 database（MySQL）或 schema（Oracle）
     */
    private String tgtSchema;

    /**
     * 表映射
     */
    private List<TableMapping> tableMappings;

    /**
     * FULL / INCREMENTAL / FULL_PLUS_INCR（一期仅开放 FULL）
     */
    private String syncMode;

    /**
     * SNAPSHOT / NORMAL
     */
    private String readMode;

    private MigrateConfig migrateConfig;
}
