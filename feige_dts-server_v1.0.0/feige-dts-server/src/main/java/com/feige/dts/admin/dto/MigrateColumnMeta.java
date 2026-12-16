package com.feige.dts.admin.dto;

import lombok.Data;

import java.io.Serializable;

/**
 * 字段元数据（迁移-字段映射向导下拉数据源）
 *
 * @Version 2.1.2
 */
@Data
public class MigrateColumnMeta implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * 字段名
     */
    private String name;

    /**
     * 数据类型（如 VARCHAR2 / NUMBER / int / datetime）
     */
    private String type;
}
