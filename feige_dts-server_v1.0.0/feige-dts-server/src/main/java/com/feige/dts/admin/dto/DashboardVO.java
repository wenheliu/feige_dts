package com.feige.dts.admin.dto;

import lombok.Data;

import java.io.Serializable;

/**
 * 仪表盘聚合统计返回
 *
 * @Version 2.1.2
 */
@Data
public class DashboardVO implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * 数据源个数
     */
    private long datasourceCount;

    /**
     * 一致性校验任务个数
     */
    private long datacheckTaskCount;

    /**
     * DDL 转换次数
     */
    private long ddlConvertCount;

    /**
     * 数据迁移任务个数
     */
    private long migrateTaskCount;

    /**
     * 一致性校验 成功/失败曲线
     */
    private ChartData datacheckChart;

    /**
     * 数据迁移 成功/失败曲线
     */
    private ChartData migrateChart;
}
