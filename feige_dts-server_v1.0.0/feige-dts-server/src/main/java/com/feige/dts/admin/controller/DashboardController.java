package com.feige.dts.admin.controller;

import com.baomidou.mybatisplus.extension.api.R;
import com.feige.dts.admin.dto.DashboardReq;
import com.feige.dts.admin.dto.DashboardVO;
import com.feige.dts.admin.service.DashboardService;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 仪表盘控制器
 *
 * @Version 2.1.2
 */
@RestController
@RequestMapping("/api")
@Api(tags = "仪表盘接口")
public class DashboardController extends BaseController {

    @Autowired
    private DashboardService dashboardService;

    @PostMapping("/dashboard")
    @ApiOperation("仪表盘统计")
    public R<DashboardVO> dashboard(@RequestBody DashboardReq req) {
        return success(dashboardService.dashboard(req));
    }
}
