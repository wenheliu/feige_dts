package com.feige.dts.admin.dto;

import lombok.Data;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

/**
 * 迁移前置检查汇总结果
 *
 * @ClassName PrecheckResult
 * @Version 2.1.2
 */
@Data
public class PrecheckResult implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * 是否存在阻断级问题
     */
    private boolean passed = true;

    private int total;

    private int passCount;

    private int warnCount;

    private int blockCount;

    /**
     * 全局级问题（不归属某张表，如目标库不存在）
     */
    private List<String> globalIssues = new ArrayList<>();

    private List<PrecheckItem> items = new ArrayList<>();
}
