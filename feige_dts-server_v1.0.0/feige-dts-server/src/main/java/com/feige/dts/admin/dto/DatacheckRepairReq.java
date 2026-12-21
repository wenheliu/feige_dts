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

    /** 用户当前查看的校验执行记录，不允许推断为最近一次执行。 */
    private Long runId;

    /** 手动修复默认保留目标端增多行，不继承自动修复设置。 */
    private Boolean deleteExtra;

    /** 用户对本次删除操作的单独确认。 */
    private Boolean confirmDeleteExtra;
}
