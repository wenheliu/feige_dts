package com.feige.dts.admin.service.impl;

import com.feige.dts.admin.dto.ChartData;
import com.feige.dts.admin.dto.DashboardReq;
import com.feige.dts.admin.dto.DashboardVO;
import com.feige.dts.admin.mapper.DatacheckRunMapper;
import com.feige.dts.admin.mapper.DatacheckTaskMapper;
import com.feige.dts.admin.mapper.DdlConvertLogMapper;
import com.feige.dts.admin.mapper.JobDatasourceMapper;
import com.feige.dts.admin.mapper.MigrateRunMapper;
import com.feige.dts.admin.mapper.MigrateTaskMapper;
import com.feige.dts.admin.service.DashboardService;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 仪表盘统计服务实现
 *
 * @Version 2.1.2
 */
@Service
public class DashboardServiceImpl implements DashboardService {

    @Autowired
    private JobDatasourceMapper jobDatasourceMapper;

    @Autowired
    private DatacheckTaskMapper datacheckTaskMapper;

    @Autowired
    private MigrateTaskMapper migrateTaskMapper;

    @Autowired
    private DdlConvertLogMapper ddlConvertLogMapper;

    @Autowired
    private DatacheckRunMapper datacheckRunMapper;

    @Autowired
    private MigrateRunMapper migrateRunMapper;

    @Override
    public DashboardVO dashboard(DashboardReq req) {
        DashboardVO vo = new DashboardVO();

        // 计数（数据源走逻辑删除，仅统计启用状态 status=1）
        Integer dsCount = jobDatasourceMapper.selectCount(null);
        Integer dcTaskCount = datacheckTaskMapper.selectCount(null);
        Integer mgTaskCount = migrateTaskMapper.selectCount(null);
        Integer ddlCount = ddlConvertLogMapper.selectCount(null);
        vo.setDatasourceCount(dsCount == null ? 0L : dsCount.longValue());
        vo.setDatacheckTaskCount(dcTaskCount == null ? 0L : dcTaskCount.longValue());
        vo.setMigrateTaskCount(mgTaskCount == null ? 0L : mgTaskCount.longValue());
        vo.setDdlConvertCount(ddlCount == null ? 0L : ddlCount.longValue());

        // 曲线时间范围（默认最近 7 天）
        LocalDate end = parseDate(req == null ? null : req.getEndDate());
        if (end == null) {
            end = LocalDate.now();
        }
        LocalDate start = parseDate(req == null ? null : req.getStartDate());
        if (start == null) {
            start = end.minusDays(6);
        }
        if (start.isAfter(end)) {
            LocalDate tmp = start;
            start = end;
            end = tmp;
        }

        Date startDate = Date.from(start.atStartOfDay(ZoneId.systemDefault()).toInstant());
        Date endDate = Date.from(end.plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant());

        vo.setDatacheckChart(buildChart(datacheckRunMapper.countByDayAndStatus(startDate, endDate), start, end));
        vo.setMigrateChart(buildChart(migrateRunMapper.countByDayAndStatus(startDate, endDate), start, end));
        return vo;
    }

    private ChartData buildChart(List<Map<String, Object>> rows, LocalDate start, LocalDate end) {
        Map<String, Long> suc = new HashMap<>();
        Map<String, Long> fail = new HashMap<>();
        if (rows != null) {
            for (Map<String, Object> row : rows) {
                String day = String.valueOf(row.get("day"));
                String status = String.valueOf(row.get("status"));
                long cnt = row.get("cnt") == null ? 0L : ((Number) row.get("cnt")).longValue();
                if ("SUCCESS".equals(status)) {
                    suc.put(day, cnt);
                } else if ("FAILED".equals(status)) {
                    fail.put(day, cnt);
                }
            }
        }

        ChartData data = new ChartData();
        for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
            String day = d.toString();
            data.getDayList().add(day);
            data.getSuccessData().add(suc.getOrDefault(day, 0L));
            data.getFailData().add(fail.getOrDefault(day, 0L));
        }
        return data;
    }

    private LocalDate parseDate(String s) {
        if (StringUtils.isBlank(s)) {
            return null;
        }
        return LocalDate.parse(s.trim());
    }
}
