package com.feige.dts.admin.tool.datacheck;

/**
 * 单表内容对比进度回调（TableChecker 批循环埋点，落库节流由服务层负责）。
 *
 * @Version 2.1.2
 */
public interface TableProgressListener {

    /**
     * @param totalRows 计划对比行数（sample=采样行数，full=源行数，未统计时 0）
     * @param comparedRows 已完成对比行数
     */
    void onProgress(long totalRows, long comparedRows);

    /**
     * 行数对比完成即回调（内容对比前触发，尽早让页面看到两端行数与一致性）。
     *
     * @param srcRows 源端行数
     * @param tgtRows 目标端行数
     */
    default void onRowCount(long srcRows, long tgtRows) {
    }
}
