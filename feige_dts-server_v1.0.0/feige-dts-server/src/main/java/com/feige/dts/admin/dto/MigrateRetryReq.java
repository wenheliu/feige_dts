package com.feige.dts.admin.dto;

import lombok.Data;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

/**
 * 重跑指定表请求体。生成新的执行记录（run），只迁移选中的表。
 *
 * @Version 2.1.2
 */
@Data
public class MigrateRetryReq implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * 要重跑的源表名列表（任务表映射中的 srcTable，大小写不敏感）。
     * truncate 按任务配置执行，且只作用于本次重跑的表。
     */
    private List<String> tables = new ArrayList<>();

    /** 重跑前是否已明确确认覆盖选中目标表已有数据。 */
    private Boolean allowNonEmptyTargets;
}
