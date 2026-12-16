package com.feige.dts.admin.dto;

import lombok.Data;

import java.io.Serializable;
import java.util.List;

/**
 * 手动修复请求。
 *
 * @Version 2.1.2
 */
@Data
public class DatacheckRepairReq implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * 要修复的源表名列表
     */
    private List<String> tables;

    /**
     * 本次覆盖：以源为准删除目标端增多行（空 = 沿用任务配置）
     */
    private Boolean deleteExtra;
}
