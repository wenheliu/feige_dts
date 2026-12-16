package com.feige.dts.admin.dto;

import lombok.Data;

import java.io.Serializable;

/**
 * 字段映射项（TableMapping.columns 数组的元素）
 *
 * @Version 2.1.2
 */
@Data
public class ColumnMapping implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * 源字段名（源端真实名称）
     */
    private String srcColumn;

    /**
     * 目标字段名（目标端真实名称）
     */
    private String tgtColumn;
}
