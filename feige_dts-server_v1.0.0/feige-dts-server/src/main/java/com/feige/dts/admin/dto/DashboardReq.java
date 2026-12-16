package com.feige.dts.admin.dto;

import lombok.Data;

import java.io.Serializable;

/**
 * 仪表盘统计请求
 *
 * @Version 2.1.2
 */
@Data
public class DashboardReq implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * 起始日期 yyyy-MM-dd
     */
    private String startDate;

    /**
     * 结束日期 yyyy-MM-dd
     */
    private String endDate;
}
