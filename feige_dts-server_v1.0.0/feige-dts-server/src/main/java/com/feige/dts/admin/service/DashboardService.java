package com.feige.dts.admin.service;

import com.feige.dts.admin.dto.DashboardReq;
import com.feige.dts.admin.dto.DashboardVO;

/**
 * 仪表盘统计服务
 *
 * @Version 2.1.2
 */
public interface DashboardService {

    /**
     * 聚合统计：计数卡片 + 校验/迁移成功失败曲线
     */
    DashboardVO dashboard(DashboardReq req);
}
