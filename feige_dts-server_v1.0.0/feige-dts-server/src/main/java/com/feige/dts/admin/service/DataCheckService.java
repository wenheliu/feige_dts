package com.feige.dts.admin.service;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.feige.dts.admin.dto.CheckConfig;
import com.feige.dts.admin.dto.DatacheckRepairReq;
import com.feige.dts.admin.dto.DatacheckTaskSaveReq;
import com.feige.dts.admin.entity.DatacheckRepair;
import com.feige.dts.admin.entity.DatacheckRun;
import com.feige.dts.admin.entity.DatacheckTableResult;
import com.feige.dts.admin.entity.DatacheckTask;

import javax.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.Map;

/**
 * 一致性校验服务
 *
 * @Version 2.1.2
 */
public interface DataCheckService {

    /**
     * 创建校验任务
     */
    Long createTask(DatacheckTaskSaveReq req);

    /**
     * 更新校验任务（RUNNING 中禁止）
     */
    boolean updateTask(DatacheckTaskSaveReq req);

    /**
     * 删除任务（RUNNING 中禁止，连带删除执行历史与结果）
     */
    boolean deleteTask(Long id);

    /**
     * 任务分页
     */
    IPage<DatacheckTask> taskPage(int pageNum, int pageSize, String searchName);

    /**
     * 任务详情
     */
    DatacheckTask getTaskDetail(Long id);

    /**
     * 源端 schema 列表（Oracle→schemas / MySQL→databases）
     */
    List<String> srcSchemas(Long srcDsId);

    /**
     * 目标端 database 列表
     */
    List<String> tgtDatabases(Long tgtDsId);

    /**
     * 源端 schema 下的表清单（表选择器用）
     */
    List<String> srcTables(Long srcDsId, String schema);

    /**
     * 目标端 database 下的表清单（表映射同名预填用）
     */
    List<String> tgtTables(Long tgtDsId, String database);

    /**
     * 指定表字段清单（字段映射向导用，源/目标端通用，转调迁移服务）
     */
    java.util.List<com.feige.dts.admin.dto.MigrateColumnMeta> columns(Long datasourceId, String schema, String table);

    /**
     * 启动执行（返回 runId）。override 非空时覆盖任务配置仅本次生效。
     */
    Long startRun(Long taskId, CheckConfig override);

    /**
     * 执行历史分页（taskId 可空）
     */
    IPage<DatacheckRun> runPage(Long taskId, int pageNum, int pageSize);

    /**
     * 执行进度 + 汇总（轮询）
     */
    DatacheckRun runProgress(Long runId);

    /**
     * 取消执行
     */
    boolean cancelRun(Long runId);

    /**
     * 表级对比明细分页（status 可空过滤）
     */
    IPage<DatacheckTableResult> tableResults(Long runId, int pageNum, int pageSize, String status);

    /**
     * 差异主键明细分页（srcTable / diffType 可空过滤）
     */
    Map<String, Object> diffRows(Long runId, int pageNum, int pageSize, String srcTable, String diffType);

    /**
     * 下载 txt 报告
     */
    void downloadReport(Long runId, HttpServletResponse response) throws Exception;

    // ============================================
    // 差异修复
    // ============================================

    /**
     * 手动修复指定表（异步，返回修复批次 id）
     */
    Long startRepair(Long taskId, DatacheckRepairReq req);

    /**
     * 修复批次进度（轮询）
     */
    Map<String, Object> repairProgress(Long batchId);

    /**
     * 取消修复批次
     */
    boolean cancelRepair(Long batchId);

    /**
     * 修复记录分页（taskId / runId 可空过滤）
     */
    IPage<DatacheckRepair> repairPage(Long taskId, Long runId, int pageNum, int pageSize);
}
