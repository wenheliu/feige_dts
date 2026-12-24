package com.feige.dts.admin.service.impl;

import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.feige.dts.admin.dto.CheckConfig;
import com.feige.dts.admin.dto.CheckTableConfig;
import com.feige.dts.admin.dto.DatacheckRepairReq;
import com.feige.dts.admin.dto.DatacheckTaskSaveReq;
import com.feige.dts.admin.dto.TableCheckResult;
import com.feige.dts.admin.entity.DatacheckDiffRow;
import com.feige.dts.admin.entity.DatacheckRepair;
import com.feige.dts.admin.entity.DatacheckRun;
import com.feige.dts.admin.entity.DatacheckTableResult;
import com.feige.dts.admin.entity.DatacheckTask;
import com.feige.dts.admin.entity.JobDatasource;
import com.feige.dts.admin.mapper.DatacheckDiffRowMapper;
import com.feige.dts.admin.mapper.DatacheckRepairMapper;
import com.feige.dts.admin.mapper.DatacheckRunMapper;
import com.feige.dts.admin.mapper.DatacheckTableResultMapper;
import com.feige.dts.admin.mapper.DatacheckTaskMapper;
import com.feige.dts.admin.service.DataCheckService;
import com.feige.dts.admin.service.JobDatasourceService;
import com.feige.dts.admin.tool.datacheck.CheckCancelledException;
import com.feige.dts.admin.tool.datacheck.DataCheckEngine;
import com.feige.dts.admin.tool.datacheck.RepairEngine;
import com.feige.dts.admin.tool.datacheck.TableChecker;
import com.feige.dts.admin.tool.ddl.JdbcSession;
import com.feige.dts.admin.tool.ddl.MysqlTargetExecutor;
import com.feige.dts.admin.tool.ddl.OracleMetaFetcher;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import javax.servlet.http.HttpServletResponse;
import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 一致性校验服务实现。
 * 执行采用异步线程 + 内存 RunHandle 注册表，取消为协作式中断。
 *
 * @Version 2.1.2
 */
@Slf4j
@Service
public class DataCheckServiceImpl implements DataCheckService {

    @Autowired
    private DatacheckTaskMapper taskMapper;

    @Autowired
    private DatacheckRunMapper runMapper;

    @Autowired
    private DatacheckTableResultMapper tableResultMapper;

    @Autowired
    private DatacheckDiffRowMapper diffRowMapper;

    @Autowired
    private DatacheckRepairMapper repairMapper;

    @Autowired
    private JobDatasourceService jobDatasourceService;

    @Autowired
    private com.feige.dts.admin.service.MigrateService migrateService;

    /**
     * 运行中的取消句柄
     */
    private final ConcurrentHashMap<Long, DataCheckEngine.RunHandle> runningHandles = new ConcurrentHashMap<>();

    /**
     * 运行中的修复批次取消句柄（batchId -> handle）
     */
    private final ConcurrentHashMap<Long, DataCheckEngine.RunHandle> runningRepairHandles = new ConcurrentHashMap<>();

    /**
     * 执行调度池（不同任务可并行执行）
     */
    private final ExecutorService runExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "data-check-runner");
        t.setDaemon(true);
        return t;
    });

    /**
     * 修复调度池
     */
    private final ExecutorService repairExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "data-repair-runner");
        t.setDaemon(true);
        return t;
    });

    /**
     * 服务重启：孤儿 RUNNING 置 FAILED
     */
    @PostConstruct
    public void cleanupOrphanRuns() {
        try {
            UpdateWrapper<DatacheckRun> uw = new UpdateWrapper<>();
            uw.eq("status", DatacheckRun.STATUS_RUNNING)
                    .set("status", DatacheckRun.STATUS_FAILED)
                    .set("error_msg", "服务重启，校验中断")
                    .set("end_time", new Date());
            runMapper.update(null, uw);
        } catch (Exception e) {
            log.warn("[DataCheck] 清理孤儿执行记录失败: {}", e.getMessage());
        }
        // 表级记录同步收敛，避免残留"待对比/对比中"假状态
        try {
            UpdateWrapper<DatacheckTableResult> tw = new UpdateWrapper<>();
            tw.in("status", DatacheckTableResult.TABLE_STATUS_PENDING, DatacheckTableResult.TABLE_STATUS_RUNNING)
                    .set("status", DatacheckTableResult.TABLE_STATUS_DONE)
                    .set("content_status", DatacheckTableResult.STATUS_ERROR)
                    .set("error_msg", "服务重启，校验中断");
            tableResultMapper.update(null, tw);
        } catch (Exception e) {
            log.warn("[DataCheck] 清理孤儿表级记录失败: {}", e.getMessage());
        }
        // 修复记录同步收敛
        try {
            UpdateWrapper<DatacheckRepair> rw = new UpdateWrapper<>();
            rw.in("status", DatacheckRepair.STATUS_PENDING, DatacheckRepair.STATUS_RUNNING)
                    .set("status", DatacheckRepair.STATUS_FAILED)
                    .set("error_msg", "服务重启，修复中断")
                    .set("end_time", new Date());
            repairMapper.update(null, rw);
        } catch (Exception e) {
            log.warn("[DataCheck] 清理孤儿修复记录失败: {}", e.getMessage());
        }
    }

    @PreDestroy
    public void shutdown() {
        runningHandles.values().forEach(DataCheckEngine.RunHandle::cancel);
        runningRepairHandles.values().forEach(DataCheckEngine.RunHandle::cancel);
        repairExecutor.shutdown();
        runExecutor.shutdownNow();
    }

    // ============================================
    // 任务 CRUD
    // ============================================

    @Override
    public Long createTask(DatacheckTaskSaveReq req) {
        validateTaskReq(req);
        DatacheckTask t = new DatacheckTask();
        copyTask(req, t);
        t.setCreateTime(new Date());
        t.setUpdateTime(new Date());
        taskMapper.insert(t);
        return t.getId();
    }

    @Override
    public boolean updateTask(DatacheckTaskSaveReq req) {
        if (req == null || req.getId() == null) {
            throw new IllegalArgumentException("任务 id 不能为空");
        }
        DatacheckTask exists = taskMapper.selectById(req.getId());
        if (exists == null) {
            throw new IllegalArgumentException("任务不存在，id=" + req.getId());
        }
        ensureNotRunning(exists.getId());
        validateTaskReq(req);
        DatacheckTask t = new DatacheckTask();
        copyTask(req, t);
        t.setId(req.getId());
        t.setUpdateTime(new Date());
        return taskMapper.updateById(t) > 0;
    }

    @Override
    public boolean deleteTask(Long id) {
        DatacheckTask exists = taskMapper.selectById(id);
        if (exists == null) {
            throw new IllegalArgumentException("任务不存在，id=" + id);
        }
        ensureNotRunning(id);
        // 删除执行历史与表级结果
        LambdaQueryWrapper<DatacheckRun> runQuery = new LambdaQueryWrapper<>();
        runQuery.eq(DatacheckRun::getTaskId, id).select(DatacheckRun::getId);
        List<DatacheckRun> runs = runMapper.selectList(runQuery);
        for (DatacheckRun run : runs) {
            LambdaQueryWrapper<DatacheckTableResult> trQuery = new LambdaQueryWrapper<>();
            trQuery.eq(DatacheckTableResult::getRunId, run.getId());
            tableResultMapper.delete(trQuery);
        }
        LambdaQueryWrapper<DatacheckRun> runDel = new LambdaQueryWrapper<>();
        runDel.eq(DatacheckRun::getTaskId, id);
        runMapper.delete(runDel);
        return taskMapper.deleteById(id) > 0;
    }

    @Override
    public IPage<DatacheckTask> taskPage(int pageNum, int pageSize, String searchName) {
        Page<DatacheckTask> page = new Page<>(pageNum, pageSize);
        LambdaQueryWrapper<DatacheckTask> qw = new LambdaQueryWrapper<>();
        if (StringUtils.isNotBlank(searchName)) {
            qw.like(DatacheckTask::getTaskName, searchName.trim());
        }
        qw.orderByDesc(DatacheckTask::getId);
        return taskMapper.selectPage(page, qw);
    }

    @Override
    public DatacheckTask getTaskDetail(Long id) {
        DatacheckTask task = taskMapper.selectById(id);
        if (task == null) {
            throw new IllegalArgumentException("任务不存在，id=" + id);
        }
        return task;
    }

    // ============================================
    // 联动查询
    // ============================================

    @Override
    public List<String> srcSchemas(Long srcDsId) {
        JobDatasource ds = requireDatasource(srcDsId, null);
        if (isOracle(ds)) {
            return new OracleMetaFetcher(ds).getSchemas();
        }
        if (isMysql(ds)) {
            return new MysqlTargetExecutor(ds).getDatabases();
        }
        throw new IllegalArgumentException("源数据源仅支持 Oracle / MySQL，实际为 " + ds.getDatasource());
    }

    @Override
    public List<String> tgtDatabases(Long tgtDsId) {
        JobDatasource ds = requireDatasource(tgtDsId, "mysql");
        return new MysqlTargetExecutor(ds).getDatabases();
    }

    @Override
    public List<String> srcTables(Long srcDsId, String schema) {
        if (StringUtils.isBlank(schema)) {
            throw new IllegalArgumentException("schema 不能为空");
        }
        JobDatasource ds = requireDatasource(srcDsId, null);
        if (isOracle(ds)) {
            return new OracleMetaFetcher(ds).getTables(schema);
        }
        if (isMysql(ds)) {
            MysqlTargetExecutor exec = new MysqlTargetExecutor(ds);
            // 复用 information_schema 查询目标 schema 的表清单
            return exec.listTables(schema);
        }
        throw new IllegalArgumentException("源数据源仅支持 Oracle / MySQL，实际为 " + ds.getDatasource());
    }

    @Override
    public List<String> tgtTables(Long tgtDsId, String database) {
        if (StringUtils.isBlank(database)) {
            throw new IllegalArgumentException("database 不能为空");
        }
        JobDatasource ds = requireDatasource(tgtDsId, "mysql");
        return new MysqlTargetExecutor(ds).listTables(database);
    }

    @Override
    public List<com.feige.dts.admin.dto.MigrateColumnMeta> columns(Long datasourceId, String schema, String table) {
        return migrateService.columns(datasourceId, schema, table);
    }

    // ============================================
    // 执行
    // ============================================

    @Override
    public Long startRun(Long taskId, CheckConfig override) {
        DatacheckTask task = taskMapper.selectById(taskId);
        if (task == null) {
            throw new IllegalArgumentException("任务不存在，id=" + taskId);
        }
        ensureNotRunning(taskId);

        CheckConfig cfg = override != null ? override : parseConfig(task.getCheckConfig());
        JobDatasource src = requireDatasource(task.getSrcDsId(), null);
        if (!isOracle(src) && !isMysql(src)) {
            throw new IllegalArgumentException("源数据源仅支持 Oracle / MySQL，实际为 " + src.getDatasource());
        }
        JobDatasource tgt = requireDatasource(task.getTgtDsId(), "mysql");

        DatacheckRun run = new DatacheckRun();
        run.setTaskId(taskId);
        run.setStatus(DatacheckRun.STATUS_RUNNING);
        run.setTotalTables(0);
        run.setDoneTables(0);
        run.setStartTime(new Date());
        runMapper.insert(run);

        final boolean srcIsOracle = isOracle(src);
        final DatacheckTask taskRef = task;
        final CheckConfig cfgRef = cfg;
        final JobDatasource srcRef = src;
        final JobDatasource tgtRef = tgt;
        runExecutor.submit(() -> doRun(run.getId(), taskRef, cfgRef, srcRef, tgtRef, srcIsOracle));
        return run.getId();
    }

    private void doRun(Long runId, DatacheckTask task, CheckConfig cfg,
                       JobDatasource src, JobDatasource tgt, boolean srcIsOracle) {
        DataCheckEngine.RunHandle handle = new DataCheckEngine.RunHandle();
        runningHandles.put(runId, handle);
        Date startTime = new Date();
        try {
            AtomicInteger progressTick = new AtomicInteger();
            // 表级进度落库节流：srcTable -> 上次落库时间戳（每表 ≥1 秒写一次）
            final ConcurrentHashMap<String, Long> lastProgressWrite = new ConcurrentHashMap<>();
            // 校验阶段只读，所有表成功完成后才允许进入自动修复，避免后续表失败时已部分写入。
            // v1.0.2：恢复边校验边修（inline），原始 cfg 直接传入引擎。
            DataCheckEngine engine = new DataCheckEngine(src, tgt, srcIsOracle,
                    task.getSrcSchema(), task.getTgtSchema(), cfg, parseTableConfigs(task.getTableConfig()),
                    handle,
                    new DataCheckEngine.CheckResultSink() {
                        @Override
                        public void onTablesPlanned(List<DataCheckEngine.PlannedTable> tables) {
                            // 预插全部表"待对比"记录，页面立即可见表级清单与模式
                            for (DataCheckEngine.PlannedTable t : tables) {
                                try {
                                    DatacheckTableResult e = new DatacheckTableResult();
                                    e.setRunId(runId);
                                    e.setSrcTable(t.srcTable);
                                    e.setTgtTable(t.tgtTable);
                                    e.setCheckMode(t.mode);
                                    e.setStatus(DatacheckTableResult.TABLE_STATUS_PENDING);
                                    e.setComparedRows(0);
                                    tableResultMapper.insert(e);
                                } catch (Exception ex) {
                                    log.warn("[DataCheck] 预插待对比记录失败 {}: {}", t.srcTable, ex.getMessage());
                                }
                            }
                        }

                        @Override
                        public void onTableStart(String srcTable, String tgtTable) {
                            try {
                                UpdateWrapper<DatacheckTableResult> uw = new UpdateWrapper<>();
                                uw.eq("run_id", runId).eq("src_table", srcTable)
                                        .set("status", DatacheckTableResult.TABLE_STATUS_RUNNING);
                                tableResultMapper.update(null, uw);
                            } catch (Exception e) {
                                log.warn("[DataCheck] 表状态更新失败 {}: {}", srcTable, e.getMessage());
                            }
                        }

                        @Override
                        public void onTableRowCount(String srcTable, long srcRows, long tgtRows) {
                            try {
                                UpdateWrapper<DatacheckTableResult> uw = new UpdateWrapper<>();
                                uw.eq("run_id", runId).eq("src_table", srcTable)
                                        .set("src_rows", srcRows)
                                        .set("tgt_rows", tgtRows)
                                        .set("row_count_match", srcRows == tgtRows);
                                tableResultMapper.update(null, uw);
                            } catch (Exception e) {
                                log.warn("[DataCheck] 表行数落库失败 {}: {}", srcTable, e.getMessage());
                            }
                        }

                        @Override
                        public void onTableProgress(String srcTable, long totalRows, long comparedRows) {
                            long now = System.currentTimeMillis();
                            Long last = lastProgressWrite.get(srcTable);
                            if (last != null && now - last < 1000) {
                                return;
                            }
                            lastProgressWrite.put(srcTable, now);
                            try {
                                UpdateWrapper<DatacheckTableResult> uw = new UpdateWrapper<>();
                                uw.eq("run_id", runId).eq("src_table", srcTable)
                                        .set("status", DatacheckTableResult.TABLE_STATUS_RUNNING)
                                        .set("sampled_rows", (int) Math.min(Math.max(totalRows, 0), Integer.MAX_VALUE))
                                        .set("compared_rows", (int) Math.min(Math.max(comparedRows, 0), Integer.MAX_VALUE));
                                tableResultMapper.update(null, uw);
                            } catch (Exception e) {
                                log.warn("[DataCheck] 表进度落库失败 {}: {}", srcTable, e.getMessage());
                            }
                        }

                        @Override
                        public void onTableResult(TableCheckResult result) {
                            try {
                                DatacheckTableResult e = toEntity(runId, result, cfg);
                                e.setStatus(DatacheckTableResult.TABLE_STATUS_DONE);
                                UpdateWrapper<DatacheckTableResult> uw = new UpdateWrapper<>();
                                uw.eq("run_id", runId).eq("src_table", result.getSrcTable())
                                        .set("status", e.getStatus())
                                        .set("tgt_table", e.getTgtTable())
                                        .set("check_mode", e.getCheckMode())
                                        .set("pk_columns", e.getPkColumns())
                                        .set("src_rows", e.getSrcRows())
                                        .set("tgt_rows", e.getTgtRows())
                                        .set("row_count_match", e.getRowCountMatch())
                                        .set("sampled_rows", e.getSampledRows())
                                        .set("compared_rows", e.getSampledRows())
                                        .set("matched_rows", e.getMatchedRows())
                                        .set("diff_rows", e.getDiffRows())
                                        .set("missing_rows", e.getMissingRows())
                                        .set("extra_rows", e.getExtraRows())
                                        .set("repaired_insert", e.getRepairedInsert())
                                        .set("repaired_update", e.getRepairedUpdate())
                                        .set("repaired_delete", e.getRepairedDelete())
                                        .set("content_status", e.getContentStatus())
                                        .set("error_msg", e.getErrorMsg())
                                        .set("diff_sample", e.getDiffSample());
                                int rows = tableResultMapper.update(null, uw);
                                if (rows == 0) {
                                    // 预插记录缺失兜底（不影响结果完整性）
                                    tableResultMapper.insert(e);
                                }
                                // 差异主键明细落库（阈值内全部，供展示/审计/修复核对）
                                if (result.getDiffPkList() != null && !result.getDiffPkList().isEmpty()) {
                                    saveDiffPkRows(runId, task.getId(), result);
                                }
                            } catch (Exception e) {
                                result.setStatus(TableCheckResult.STATUS_ERROR);
                                result.setError("校验结果保存失败：" + result.getSrcTable() + " " + e.getMessage());
                                log.error("[DataCheck] 表结果落库失败 {}", result.getSrcTable(), e);
                            }
                        }

                        @Override
                        public void onProgress(int done, int total) {
                            // 每 3 张表或全部完成时刷新进度
                            if (done == total || progressTick.incrementAndGet() % 3 == 0) {
                                try {
                                    UpdateWrapper<DatacheckRun> uw = new UpdateWrapper<>();
                                    uw.eq("id", runId)
                                            .set("done_tables", done)
                                            .set("total_tables", total);
                                    runMapper.update(null, uw);
                                } catch (Exception e) {
                                    log.warn("[DataCheck] 进度更新失败: {}", e.getMessage());
                                }
                            }
                        }
                    });
            DataCheckEngine.RunOutcome outcome = engine.execute();

            // 汇总统计
            int match = 0;
            int diff = 0;
            int noPk = 0;
            int error = 0;
            int skip = 0;
            int rowDiff = 0;
            int overflow = 0;
            int contentChecked = 0;
            for (TableCheckResult r : outcome.results) {
                boolean emptyBoth = r.getSrcRows() == 0 && r.getTgtRows() == 0;
                if (TableCheckResult.STATUS_MATCH.equals(r.getStatus())) {
                    match++;
                }
                if (TableCheckResult.STATUS_DIFF.equals(r.getStatus())) {
                    diff++;
                }
                if (TableCheckResult.STATUS_NO_PK.equals(r.getStatus())) {
                    noPk++;
                }
                if (TableCheckResult.STATUS_ERROR.equals(r.getStatus())) {
                    error++;
                }
                if (TableCheckResult.STATUS_SKIP.equals(r.getStatus())) {
                    skip++;
                }
                if (TableCheckResult.STATUS_DIFF_OVERFLOW.equals(r.getStatus())) {
                    overflow++;
                }
                if (Boolean.FALSE.equals(r.getRowCountMatch()) && !emptyBoth) {
                    rowDiff++;
                }
                boolean contentMode = !TableCheckResult.MODE_COUNT_ONLY.equals(r.getCheckMode())
                        && !TableCheckResult.STATUS_NO_PK.equals(r.getStatus())
                        && !TableCheckResult.STATUS_ERROR.equals(r.getStatus())
                        && !TableCheckResult.STATUS_SKIP.equals(r.getStatus())
                        && !TableCheckResult.STATUS_DIFF_OVERFLOW.equals(r.getStatus());
                if (contentMode) {
                    contentChecked++;
                }
            }
            double matchRate = outcome.totalTables > 0
                    ? Math.round(match * 1000.0 / outcome.totalTables) / 10.0 : 0.0;

            if (handle.isCancelled()) {
                outcome.status = DatacheckRun.STATUS_CANCELED;
            } else if (!DatacheckRun.STATUS_CANCELED.equals(outcome.status)
                    && (error > 0 || outcome.results.size() != outcome.totalTables
                    || !DatacheckRun.STATUS_SUCCESS.equals(outcome.status))) {
                outcome.status = DatacheckRun.STATUS_FAILED;
                if (StringUtils.isBlank(outcome.error)) {
                    outcome.error = "校验未完整执行，错误表数：" + error + "，完成：" + outcome.results.size() + "/" + outcome.totalTables;
                }
            }
            // 报告
            String srcDesc = describe(src, task.getSrcSchema());
            String tgtDesc = describe(tgt, task.getTgtSchema());
            String reportPath = DataCheckEngine.writeReport(outcome, cfg, srcDesc, tgtDesc,
                    startTime, reportDir());

            DatacheckRun update = new DatacheckRun();
            update.setId(runId);
            update.setStatus(outcome.status);
            update.setErrorMsg(truncate(outcome.error, 1000));
            update.setTotalTables(outcome.totalTables);
            update.setDoneTables(outcome.results.size());
            update.setContentChecked(contentChecked);
            update.setMatchCount(match);
            update.setDiffCount(diff);
            update.setNoPkCount(noPk);
            update.setErrorCount(error + skip);
            update.setOverflowCount(overflow);
            update.setRowCountDiffCount(rowDiff);
            update.setMatchRate(matchRate);
            update.setSrcTableCount(outcome.srcTableCount);
            update.setTgtTableCount(outcome.tgtTableCount);
            update.setOnlyInSrc(joinNames(outcome.onlyInSrc));
            update.setOnlyInTgt(joinNames(outcome.onlyInTgt));
            update.setReportPath(reportPath);
            update.setEndTime(new Date());
            runMapper.updateById(update);
            // 兜底：把无终态的表级记录（异常中断/取消的表）收敛为终态
            finalizePendingTables(runId, "CANCELED".equals(outcome.status) ? "执行取消，未对比完成" : "执行结束，未对比完成");
            log.info("[DataCheck] run={} 完成 status={} 总表={} 一致={} 差异={} 无主键={}",
                    runId, update.getStatus(), outcome.totalTables, match, diff, noPk);
            // 自动修复闭环：autoRepair 开启且未取消时，对差异表行级修复 + 复检
            // v1.0.2：放宽为“非取消即进入闭环”，让 FAILED 运行中已成功表的差异也能被兜底处理
            if (cfg.isAutoRepair() && !handle.isCancelled()) {
                try {
                    runAutoRepairLoop(runId, task, cfg, src, tgt, srcIsOracle, outcome, handle);
                } catch (Exception e) {
                    log.warn("[DataCheck] run={} 自动修复闭环异常: {}", runId, e.getMessage());
                }
            }
        } catch (Throwable e) {
            log.error("[DataCheck] run={} 执行失败", runId, e);
            DatacheckRun update = new DatacheckRun();
            update.setId(runId);
            update.setStatus(DatacheckRun.STATUS_FAILED);
            update.setErrorMsg(truncate(e.getMessage(), 1000));
            update.setEndTime(new Date());
            runMapper.updateById(update);
            finalizePendingTables(runId, "执行异常中断，未对比完成");
        } finally {
            runningHandles.remove(runId);
        }
    }

    /**
     * run 结束兜底：把仍处于 PENDING/RUNNING 的表级记录收敛为终态，避免页面残留"对比中"假状态
     */
    private void finalizePendingTables(Long runId, String msg) {
        try {
            UpdateWrapper<DatacheckTableResult> uw = new UpdateWrapper<>();
            uw.eq("run_id", runId)
                    .in("status", DatacheckTableResult.TABLE_STATUS_PENDING, DatacheckTableResult.TABLE_STATUS_RUNNING)
                    .set("status", DatacheckTableResult.TABLE_STATUS_DONE)
                    .set("content_status", DatacheckTableResult.STATUS_ERROR)
                    .set("error_msg", msg);
            tableResultMapper.update(null, uw);
        } catch (Exception e) {
            log.warn("[DataCheck] 兜底终态刷新失败 run={}: {}", runId, e.getMessage());
        }
    }

    @Override
    public IPage<DatacheckRun> runPage(Long taskId, int pageNum, int pageSize) {
        Page<DatacheckRun> page = new Page<>(pageNum, pageSize);
        LambdaQueryWrapper<DatacheckRun> qw = new LambdaQueryWrapper<>();
        if (taskId != null) {
            qw.eq(DatacheckRun::getTaskId, taskId);
        }
        qw.orderByDesc(DatacheckRun::getId);
        return runMapper.selectPage(page, qw);
    }

    @Override
    public DatacheckRun runProgress(Long runId) {
        DatacheckRun run = runMapper.selectById(runId);
        if (run == null) {
            throw new IllegalArgumentException("执行记录不存在，id=" + runId);
        }
        return run;
    }

    @Override
    public boolean cancelRun(Long runId) {
        DataCheckEngine.RunHandle handle = runningHandles.get(runId);
        if (handle == null) {
            throw new IllegalArgumentException("该执行不在运行中，无法取消");
        }
        handle.cancel();
        return true;
    }

    @Override
    public IPage<DatacheckTableResult> tableResults(Long runId, int pageNum, int pageSize, String status) {
        Page<DatacheckTableResult> page = new Page<>(pageNum, pageSize);
        LambdaQueryWrapper<DatacheckTableResult> qw = new LambdaQueryWrapper<>();
        qw.eq(DatacheckTableResult::getRunId, runId);
        if (StringUtils.isNotBlank(status)) {
            qw.eq(DatacheckTableResult::getContentStatus, status);
        }
        qw.orderByAsc(DatacheckTableResult::getSrcTable);
        return tableResultMapper.selectPage(page, qw);
    }

    @Override
    public void downloadReport(Long runId, HttpServletResponse response) throws Exception {
        DatacheckRun run = runMapper.selectById(runId);
        if (run == null) {
            throw new IllegalArgumentException("执行记录不存在，id=" + runId);
        }
        if (StringUtils.isBlank(run.getReportPath()) || !new File(run.getReportPath()).exists()) {
            throw new IllegalArgumentException("报告文件不存在");
        }
        File file = new File(run.getReportPath());
        String fileName = "data_check_run_" + runId + ".txt";
        response.setContentType("application/octet-stream;charset=UTF-8");
        response.setHeader("Content-Disposition", "attachment; filename=\""
                + URLEncoder.encode(fileName, "UTF-8") + "\"");
        try (FileInputStream in = new FileInputStream(file); OutputStream out = response.getOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
        }
    }

    // ============================================
    // 差异明细落库
    // ============================================

    @Override
    public Map<String, Object> diffRows(Long runId, int pageNum, int pageSize, String srcTable, String diffType) {
        Page<DatacheckDiffRow> page = new Page<>(pageNum, pageSize);
        LambdaQueryWrapper<DatacheckDiffRow> qw = new LambdaQueryWrapper<>();
        qw.eq(DatacheckDiffRow::getRunId, runId);
        if (StringUtils.isNotBlank(srcTable)) {
            qw.eq(DatacheckDiffRow::getSrcTable, srcTable);
        }
        if (StringUtils.isNotBlank(diffType)) {
            qw.eq(DatacheckDiffRow::getDiffType, diffType);
        }
        qw.orderByAsc(DatacheckDiffRow::getId);
        IPage<DatacheckDiffRow> p = diffRowMapper.selectPage(page, qw);
        Map<String, Object> res = new HashMap<>(4);
        res.put("records", p.getRecords());
        res.put("total", p.getTotal());
        return res;
    }

    private void saveDiffPkRows(Long runId, Long taskId, TableCheckResult result) {
        String pkColStr = result.getPkColumns() == null ? null : String.join(",", result.getPkColumns());
        Date now = new Date();
        for (TableCheckResult.DiffPk d : result.getDiffPkList()) {
            try {
                DatacheckDiffRow row = new DatacheckDiffRow();
                row.setRunId(runId);
                row.setTaskId(taskId);
                row.setSrcTable(result.getSrcTable());
                row.setTgtTable(result.getTgtTable());
                row.setPkColumns(pkColStr);
                row.setPkValue(JSON.toJSONString(d.getPkValues()));
                row.setDiffType(d.getDiffType());
                row.setRepairStatus(DatacheckDiffRow.REPAIR_PENDING);
                row.setCreateTime(now);
                diffRowMapper.insert(row);
            } catch (Exception e) {
                throw new IllegalStateException("差异明细落库失败：" + result.getSrcTable() + " " + d.getDiffType(), e);
            }
        }
    }

    // ============================================
    // 差异修复：手动入口 + 自动闭环
    // ============================================

    @Override
    public Long startRepair(Long taskId, DatacheckRepairReq req) {
        DatacheckTask task = taskMapper.selectById(taskId);
        if (task == null) {
            throw new IllegalArgumentException("任务不存在，id=" + taskId);
        }
        ensureNotRunning(taskId);
        // 修复批次互斥
        LambdaQueryWrapper<DatacheckRepair> rq = new LambdaQueryWrapper<>();
        rq.eq(DatacheckRepair::getTaskId, taskId).eq(DatacheckRepair::getStatus, DatacheckRepair.STATUS_RUNNING);
        Integer running = repairMapper.selectCount(rq);
        if (running != null && running > 0) {
            throw new IllegalArgumentException("该任务有正在执行的修复，请等待完成或取消后再操作");
        }
        CheckConfig cfg = parseConfig(task.getCheckConfig());
        if (!cfg.isCheckRowContent()) {
            throw new IllegalArgumentException("修复必须开启行内容对比");
        }
        if (req == null || req.getRunId() == null || req.getTables() == null || req.getTables().isEmpty()) {
            throw new IllegalArgumentException("请从原校验执行记录中选择要修复的表");
        }
        cfg.setRepairDeleteExtra(manualDeleteEnabled(req));
        final Long runId = req.getRunId();
        DatacheckRun run = runMapper.selectById(runId);
        if (run == null || !taskId.equals(run.getTaskId()) || !DatacheckRun.STATUS_SUCCESS.equals(run.getStatus())
                || run.getStartTime() == null || runningHandles.containsKey(runId)) {
            throw new IllegalArgumentException("请选择本任务已成功结束的校验记录");
        }
        JobDatasource src = requireDatasource(task.getSrcDsId(), null);
        JobDatasource tgt = requireDatasource(task.getTgtDsId(), "mysql");
        boolean srcIsOracle = isOracle(src);
        if (!isOracle(src) && !isMysql(src)) {
            throw new IllegalArgumentException("源数据源仅支持 Oracle / MySQL");
        }
        for (Date changed : new Date[]{task.getUpdateTime(), src.getUpdateDate(), tgt.getUpdateDate()}) {
            if (changed != null && changed.after(run.getStartTime())) {
                throw new IllegalArgumentException("任务或数据源已变更，请重新校验后再修复");
            }
        }
        LambdaQueryWrapper<DatacheckTableResult> tq = new LambdaQueryWrapper<>();
        tq.eq(DatacheckTableResult::getRunId, runId).in(DatacheckTableResult::getSrcTable, req.getTables());
        List<TableCheckResult> candidates = repairCandidates(req.getTables(), tableResultMapper.selectList(tq),
                parseTableConfigs(task.getTableConfig()));
        DataCheckEngine.RunHandle handle = new DataCheckEngine.RunHandle();
        long batchId = registerRepair(handle);
        try {
            repairExecutor.execute(() -> {
                try {
                    repairBatch(batchId, runId, task, cfg, src, tgt, srcIsOracle, candidates, 1,
                            DatacheckRepair.TRIGGER_MANUAL, handle);
                } finally {
                    runningRepairHandles.remove(batchId, handle);
                }
            });
        } catch (RuntimeException ex) {
            runningRepairHandles.remove(batchId, handle);
            throw ex;
        }
        return batchId;
    }

    static boolean manualDeleteEnabled(DatacheckRepairReq req) {
        if (!Boolean.TRUE.equals(req.getDeleteExtra())) {
            return false;
        }
        if (!Boolean.TRUE.equals(req.getConfirmDeleteExtra())) {
            throw new IllegalArgumentException("删除目标端多余数据需要单独确认");
        }
        return true;
    }

    static List<TableCheckResult> repairCandidates(List<String> tables, List<DatacheckTableResult> results,
                                                    List<CheckTableConfig> configs) {
        Map<String, DatacheckTableResult> bySource = new HashMap<>();
        for (DatacheckTableResult result : results) {
            if (bySource.put(result.getSrcTable(), result) != null) {
                throw new IllegalArgumentException("校验结果存在重复映射，请重新校验");
            }
        }
        List<TableCheckResult> candidates = new ArrayList<>();
        for (String table : tables) {
            DatacheckTableResult row = bySource.remove(table);
            if (StringUtils.isBlank(table) || row == null || StringUtils.isBlank(row.getTgtTable())
                    || !DatacheckTableResult.TABLE_STATUS_DONE.equals(row.getStatus())
                    || !(TableCheckResult.STATUS_DIFF.equals(row.getContentStatus())
                    || TableCheckResult.STATUS_DIFF_OVERFLOW.equals(row.getContentStatus())
                    || (TableCheckResult.STATUS_MATCH.equals(row.getContentStatus()) && Boolean.FALSE.equals(row.getRowCountMatch())))) {
                throw new IllegalArgumentException("原校验记录中没有可修复的唯一映射，请重新校验：" + table);
            }
            String expected = table;
            if (configs != null) {
                for (CheckTableConfig tc : configs) {
                    if (table.equalsIgnoreCase(tc.getSrcTable()) && StringUtils.isNotBlank(tc.getTgtTable())) {
                        expected = tc.getTgtTable().trim();
                    }
                }
            }
            if (!expected.equalsIgnoreCase(row.getTgtTable())) {
                throw new IllegalArgumentException("目标表映射与校验记录不符，请重新校验：" + table);
            }
            TableCheckResult candidate = new TableCheckResult();
            candidate.setSrcTable(row.getSrcTable());
            candidate.setTgtTable(row.getTgtTable());
            candidate.setCheckMode(row.getCheckMode());
            candidate.setSrcRows(row.getSrcRows() == null ? 0 : row.getSrcRows());
            candidate.setTgtRows(row.getTgtRows() == null ? 0 : row.getTgtRows());
            candidate.setRepairedInsert(row.getRepairedInsert() == null ? 0 : row.getRepairedInsert());
            candidate.setRepairedUpdate(row.getRepairedUpdate() == null ? 0 : row.getRepairedUpdate());
            candidate.setRepairedDelete(row.getRepairedDelete() == null ? 0 : row.getRepairedDelete());
            candidates.add(candidate);
        }
        return candidates;
    }

    private final java.util.concurrent.atomic.AtomicLong lastBatchId = new java.util.concurrent.atomic.AtomicLong();

    private long registerRepair(DataCheckEngine.RunHandle handle) {
        long batchId = lastBatchId.updateAndGet(last -> Math.max(System.currentTimeMillis(), last + 1));
        runningRepairHandles.put(batchId, handle);
        return batchId;
    }

    @Override
    public Map<String, Object> repairProgress(Long batchId) {
        LambdaQueryWrapper<DatacheckRepair> qw = new LambdaQueryWrapper<>();
        qw.eq(DatacheckRepair::getBatchId, batchId).orderByAsc(DatacheckRepair::getId);
        List<DatacheckRepair> rows = repairMapper.selectList(qw);
        int running = 0;
        int success = 0;
        int failed = 0;
        long insertRows = 0;
        long updateRows = 0;
        long deleteRows = 0;
        for (DatacheckRepair r : rows) {
            if (DatacheckRepair.STATUS_RUNNING.equals(r.getStatus()) || DatacheckRepair.STATUS_PENDING.equals(r.getStatus())) {
                running++;
            } else if (DatacheckRepair.STATUS_SUCCESS.equals(r.getStatus())) {
                success++;
            } else if (DatacheckRepair.STATUS_FAILED.equals(r.getStatus())) {
                failed++;
            }
            insertRows += r.getInsertRows() == null ? 0 : r.getInsertRows();
            updateRows += r.getUpdateRows() == null ? 0 : r.getUpdateRows();
            deleteRows += r.getDeleteRows() == null ? 0 : r.getDeleteRows();
        }
        Map<String, Object> res = new HashMap<>(8);
        res.put("batchId", batchId);
        res.put("active", runningRepairHandles.containsKey(batchId));
        res.put("records", rows);
        res.put("total", rows.size());
        res.put("running", running);
        res.put("success", success);
        res.put("failed", failed);
        res.put("insertRows", insertRows);
        res.put("updateRows", updateRows);
        res.put("deleteRows", deleteRows);
        return res;
    }

    @Override
    public boolean cancelRepair(Long batchId) {
        DataCheckEngine.RunHandle handle = runningRepairHandles.get(batchId);
        if (handle == null) {
            throw new IllegalArgumentException("修复批次不存在或已结束，batchId=" + batchId);
        }
        handle.cancel();
        return true;
    }

    @Override
    public IPage<DatacheckRepair> repairPage(Long taskId, Long runId, int pageNum, int pageSize) {
        Page<DatacheckRepair> page = new Page<>(pageNum, pageSize);
        LambdaQueryWrapper<DatacheckRepair> qw = new LambdaQueryWrapper<>();
        if (taskId != null) {
            qw.eq(DatacheckRepair::getTaskId, taskId);
        }
        if (runId != null) {
            qw.eq(DatacheckRepair::getRunId, runId);
        }
        qw.orderByDesc(DatacheckRepair::getId);
        return repairMapper.selectPage(page, qw);
    }

    /**
     * 自动修复闭环：修复候选表 → 逐表复检 → 仍 DIFF 的进入下一轮（≤ repairMaxRounds）。
     * 无主键/差异超阈值表记录跳过并告警。
     */
    private void runAutoRepairLoop(Long runId, DatacheckTask task, CheckConfig cfg,
                                   JobDatasource src, JobDatasource tgt, boolean srcIsOracle,
                                   DataCheckEngine.RunOutcome outcome, DataCheckEngine.RunHandle handle) {
        List<TableCheckResult> pending = new ArrayList<>();
        for (TableCheckResult r : outcome.results) {
            if (isRepairCandidate(r)) {
                pending.add(r);
            }
        }
        long batchId = registerRepair(handle);
        try {
            recordSkips(batchId, runId, task.getId(), outcome.results, 1);
            log.info("[Repair] run={} 自动修复启动，候选 {} 张表，batch={}", runId, pending.size(), batchId);
            int maxRounds = Math.max(1, cfg.getRepairMaxRounds());
            for (int round = 1; round <= maxRounds && !pending.isEmpty() && !handle.isCancelled(); round++) {
                pending = repairBatch(batchId, runId, task, cfg, src, tgt, srcIsOracle,
                        pending, round, DatacheckRepair.TRIGGER_AUTO, handle);
            }
            if (!pending.isEmpty() && !handle.isCancelled()) {
                log.warn("[Repair] run={} 修复轮次耗尽仍有 {} 张表不一致，需人工介入", runId, pending.size());
            }
        } finally {
            runningRepairHandles.remove(batchId, handle);
        }
    }

    /** 修复候选：DIFF（含行数不一致），排除差异超阈值与无主键（这两类只记录跳过） */
    private boolean isRepairCandidate(TableCheckResult r) {
        if (TableCheckResult.STATUS_DIFF_OVERFLOW.equals(r.getStatus())
                || TableCheckResult.STATUS_NO_PK.equals(r.getStatus())
                || TableCheckResult.STATUS_ERROR.equals(r.getStatus())
                || TableCheckResult.STATUS_SKIP.equals(r.getStatus())) {
            return false;
        }
        return TableCheckResult.STATUS_DIFF.equals(r.getStatus()) || Boolean.FALSE.equals(r.getRowCountMatch());
    }

    /** 无主键 / 差异超阈值表 → 跳过修复记录（告警人工处理） */
    private void recordSkips(long batchId, Long runId, Long taskId, List<TableCheckResult> results, int round) {
        for (TableCheckResult r : results) {
            String skipStatus = null;
            String msg = null;
            if (TableCheckResult.STATUS_DIFF_OVERFLOW.equals(r.getStatus())) {
                skipStatus = DatacheckRepair.STATUS_SKIP_OVERFLOW;
                msg = "差异行数超过阈值，已跳过自动修复，需人工处理";
            } else if (TableCheckResult.STATUS_NO_PK.equals(r.getStatus())
                    && Boolean.FALSE.equals(r.getRowCountMatch())) {
                skipStatus = DatacheckRepair.STATUS_SKIP_NOPK;
                msg = "源表无主键，无法行级修复，需人工处理";
            }
            if (skipStatus == null) {
                continue;
            }
            try {
                DatacheckRepair rec = new DatacheckRepair();
                rec.setBatchId(batchId);
                rec.setTaskId(taskId);
                rec.setRunId(runId);
                rec.setSrcTable(r.getSrcTable());
                rec.setTgtTable(r.getTgtTable());
                rec.setTriggerType(DatacheckRepair.TRIGGER_AUTO);
                rec.setStatus(skipStatus);
                rec.setRoundNo(round);
                rec.setErrorMsg(msg);
                rec.setStartTime(new Date());
                rec.setEndTime(new Date());
                repairMapper.insert(rec);
            } catch (Exception e) {
                log.warn("[Repair] 跳过记录落库失败 {}: {}", r.getSrcTable(), e.getMessage());
            }
        }
    }

    /**
     * 修复一批表（并发），逐表修复 + 复检。返回复检仍 DIFF 的表（供下一轮）。
     */
    private List<TableCheckResult> repairBatch(long batchId, Long runId, DatacheckTask task,
                                               CheckConfig cfg, JobDatasource src, JobDatasource tgt,
                                               boolean srcIsOracle, List<TableCheckResult> candidates,
                                               int round, String triggerType, DataCheckEngine.RunHandle handle) {
        ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, cfg.getRepairConcurrency()));
        List<Future<TableCheckResult>> futures = new ArrayList<>();
        try {
            for (TableCheckResult c : candidates) {
                futures.add(pool.submit(() -> repairOne(batchId, task.getId(), runId, task, cfg,
                        src, tgt, srcIsOracle, c, round, triggerType, handle)));
            }
        } finally {
            pool.shutdown();
        }
        List<TableCheckResult> stillDiff = new ArrayList<>();
        boolean interrupted = false;
        for (Future<TableCheckResult> future : futures) {
            while (true) {
                try {
                    TableCheckResult re = future.get();
                    if (re != null && isRepairCandidate(re)) {
                        stillDiff.add(re);
                    }
                    break;
                } catch (InterruptedException ex) {
                    handle.cancel();
                    interrupted = true;
                } catch (java.util.concurrent.ExecutionException ex) {
                    log.error("[Repair] batch={} 单表修复任务异常", batchId, ex.getCause());
                    break;
                }
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        return stillDiff;
    }

    /**
     * 单表：修复 → 回写明细状态 → 复检 → 更新表级结果与修复记录。返回复检结果（无复检返回 null）。
     */
    private TableCheckResult repairOne(long batchId, Long taskId, Long runId, DatacheckTask task,
                                       CheckConfig cfg, JobDatasource src, JobDatasource tgt,
                                       boolean srcIsOracle, TableCheckResult candidate,
                                       int round, String triggerType, DataCheckEngine.RunHandle handle) {
        DatacheckRepair rec = new DatacheckRepair();
        rec.setBatchId(batchId);
        rec.setTaskId(taskId);
        rec.setRunId(runId);
        rec.setSrcTable(candidate.getSrcTable());
        rec.setTgtTable(candidate.getTgtTable());
        rec.setTriggerType(triggerType);
        rec.setRoundNo(round);
        rec.setStatus(DatacheckRepair.STATUS_RUNNING);
        rec.setStartTime(new Date());
        if (repairMapper.insert(rec) != 1 || rec.getId() == null) {
            throw new IllegalStateException("无法创建修复记录，已阻止写入");
        }
        try {
            if (handle.isCancelled()) {
                throw new CheckCancelledException();
            }
            if (runId == null || StringUtils.isBlank(candidate.getTgtTable())) {
                throw new IllegalArgumentException("缺少校验记录或目标表映射，已阻止修复");
            }
            // v1.0.2：inline 短路。自动闭环候选来自本次校验内存结果，
            // 全量 + inline 扫描完成且未失败 +（未开删除 或 EXTRA 扫描完成）→ 校验阶段已边查边修完毕，
            // 直接用 inline 计数生成修复记录，不再 RepairEngine 重扫；原始差异字段与明细保持“发现时”状态。
            if (inlineShortCircuit(cfg, triggerType, candidate)) {
                rec.setStatus(DatacheckRepair.STATUS_SUCCESS);
                rec.setTotalRows(candidate.getSrcRows());
                rec.setCheckedRows(candidate.getSampledRows() > 0
                        ? (long) candidate.getSampledRows() : candidate.getSrcRows());
                rec.setInsertRows((long) candidate.getRepairedInsert());
                rec.setUpdateRows((long) candidate.getRepairedUpdate());
                rec.setDeleteRows((long) candidate.getRepairedDelete());
                rec.setErrorMsg("校验阶段已边查边修，保留原始差异明细");
                rec.setEndTime(new Date());
                repairMapper.updateById(rec);
                log.info("[Repair] {} 校验阶段已边查边修 补={} 改={} 删={}，跳过重扫",
                        candidate.getSrcTable(), candidate.getRepairedInsert(),
                        candidate.getRepairedUpdate(), candidate.getRepairedDelete());
                return null;
            }
            RepairEngine engine = new RepairEngine(src, tgt, srcIsOracle,
                    task.getSrcSchema(), task.getTgtSchema(), cfg,
                    () -> {
                        if (handle.isCancelled()) {
                            throw new CheckCancelledException();
                        }
                    },
                    (total, checked, ins, upd, del) ->
                            updateRepairProgress(rec.getId(), total, checked, ins, upd, del),
                    colMapOf(task, candidate.getSrcTable()));
            RepairEngine.RepairStat stat = engine.repairTable(candidate.getSrcTable(), candidate.getTgtTable());
            String repairStatus = stat.status;
            rec.setStatus(stat.status);
            rec.setErrorMsg(stat.error);
            rec.setTotalRows(stat.totalRows);
            rec.setCheckedRows(stat.checkedRows);
            rec.setInsertRows(stat.insertRows);
            rec.setUpdateRows(stat.updateRows);
            rec.setDeleteRows(stat.deleteRows);
            if (DatacheckRepair.STATUS_SUCCESS.equals(repairStatus)) {
                UpdateWrapper<DatacheckTableResult> counts = new UpdateWrapper<>();
                counts.eq("run_id", runId).eq("src_table", candidate.getSrcTable())
                        .eq("tgt_table", candidate.getTgtTable())
                        .setSql("repaired_insert = COALESCE(repaired_insert,0) + " + stat.insertRows
                                + ", repaired_update = COALESCE(repaired_update,0) + " + stat.updateRows
                                + ", repaired_delete = COALESCE(repaired_delete,0) + " + stat.deleteRows);
                tableResultMapper.update(null, counts);
                if (handle.isCancelled()) {
                    throw new CheckCancelledException();
                }
                TableCheckResult re = recheckTable(task, cfg, src, tgt, srcIsOracle,
                        candidate.getSrcTable(), candidate.getTgtTable(), handle);
                if (handle.isCancelled()) {
                    throw new CheckCancelledException();
                }
                boolean matched = TableCheckResult.STATUS_MATCH.equals(re.getStatus());
                if (!matched && !TableCheckResult.STATUS_DIFF.equals(re.getStatus())) {
                    throw new IllegalStateException("复检未完成：" + re.getStatus() + " " + re.getError());
                }
                rec.setRecheckStatus(matched ? DatacheckRepair.RECHECK_MATCH : DatacheckRepair.RECHECK_DIFF);
                rec.setRecheckDiff(re.getDiffRows() + re.getMissingRows() + re.getExtraRows());
                updateTableResultRecheck(runId, re);
                markDiffRowsFixed(taskId, runId, re, cfg.isRepairDeleteExtra());
                rec.setEndTime(new Date());
                repairMapper.updateById(rec);
                log.info("[Repair] {} 修复完成 补={} 改={} 删={} 复检={}",
                        candidate.getSrcTable(), rec.getInsertRows(), rec.getUpdateRows(), rec.getDeleteRows(),
                        rec.getRecheckStatus());
                return re;
            } else if (DatacheckRepair.STATUS_SKIP_NOPK.equals(repairStatus)
                    || DatacheckRepair.STATUS_FAILED.equals(repairStatus)) {
                log.warn("[Repair] {} 修复未成功: {} {}", candidate.getSrcTable(), repairStatus, rec.getErrorMsg());
            }
            rec.setEndTime(new Date());
            repairMapper.updateById(rec);
            return null;
        } catch (CheckCancelledException e) {
            rec.setStatus(DatacheckRepair.STATUS_CANCELED);
            rec.setEndTime(new Date());
            repairMapper.updateById(rec);
            return null;
        } catch (Exception e) {
            log.warn("[Repair] {} 修复异常: {}", candidate.getSrcTable(), e.getMessage());
            rec.setStatus(DatacheckRepair.STATUS_FAILED);
            rec.setErrorMsg(truncate(e.getMessage(), 1000));
            rec.setEndTime(new Date());
            repairMapper.updateById(rec);
            return null;
        }
    }

    private void updateRepairProgress(Long recId, long totalRows, long checkedRows, long insertRows,
                                      long updateRows, long deleteRows) {
        try {
            UpdateWrapper<DatacheckRepair> uw = new UpdateWrapper<>();
            uw.eq("id", recId)
                    .set("total_rows", totalRows)
                    .set("checked_rows", checkedRows)
                    .set("insert_rows", insertRows)
                    .set("update_rows", updateRows)
                    .set("delete_rows", deleteRows);
            repairMapper.update(null, uw);
        } catch (Exception e) {
            log.warn("[Repair] 修复进度落库失败: {}", e.getMessage());
        }
    }

    /**
     * inline 短路判定（v1.0.2）：仅自动闭环、全量、inline 扫描完整且未失败、
     * 未开启删除或 EXTRA 扫描完成、且 inline 实际写过数据时，才用 inline 计数生成修复记录。
     */
    static boolean inlineShortCircuit(CheckConfig cfg, String triggerType, TableCheckResult candidate) {
        return DatacheckRepair.TRIGGER_AUTO.equals(triggerType)
                && cfg != null && cfg.isAutoRepair()
                && TableCheckResult.MODE_FULL.equals(candidate.getCheckMode())
                && candidate.isInlineScanDone()
                && !candidate.isInlineRepairFailed()
                && (!cfg.isRepairDeleteExtra() || candidate.isExtraScanDone())
                && (candidate.getRepairedInsert() + candidate.getRepairedUpdate()
                + candidate.getRepairedDelete()) > 0;
    }

    /** 仅在全量复检确认该类差异已消失时回写，保留未解决项。 */
    void markDiffRowsFixed(Long taskId, Long runId, TableCheckResult re, boolean deleteExtra) {
        if (runId == null || (!TableCheckResult.STATUS_MATCH.equals(re.getStatus())
                && !TableCheckResult.STATUS_DIFF.equals(re.getStatus()))) {
            throw new IllegalArgumentException("缺少有效的复检结果");
        }
        if (re.getMissingRows() == 0) {
            updateDiffStatus(taskId, runId, re, DatacheckDiffRow.TYPE_TGT_MISSING, DatacheckDiffRow.REPAIR_FIXED);
        }
        if (re.getDiffRows() == 0) {
            updateDiffStatus(taskId, runId, re, DatacheckDiffRow.TYPE_TGT_DIFF, DatacheckDiffRow.REPAIR_FIXED);
        }
        if (!deleteExtra || (re.getExtraRows() == 0 && re.getTgtRows() <= re.getSrcRows())) {
            updateDiffStatus(taskId, runId, re, DatacheckDiffRow.TYPE_TGT_EXTRA,
                    deleteExtra ? DatacheckDiffRow.REPAIR_FIXED : DatacheckDiffRow.REPAIR_SKIPPED);
        }
    }

    private void updateDiffStatus(Long taskId, Long runId, TableCheckResult re, String type, String status) {
        UpdateWrapper<DatacheckDiffRow> uw = new UpdateWrapper<>();
        uw.eq("task_id", taskId).eq("run_id", runId).eq("src_table", re.getSrcTable())
                .eq("tgt_table", re.getTgtTable()).eq("diff_type", type).set("repair_status", status);
        if (DatacheckDiffRow.TYPE_TGT_EXTRA.equals(type) && DatacheckDiffRow.REPAIR_FIXED.equals(status)) {
            uw.in("repair_status", DatacheckDiffRow.REPAIR_PENDING, DatacheckDiffRow.REPAIR_SKIPPED);
        } else {
            uw.eq("repair_status", DatacheckDiffRow.REPAIR_PENDING);
        }
        diffRowMapper.update(null, uw);
    }

    /** 复检单表：强制 full + 行数 + 内容对比 */
    private TableCheckResult recheckTable(DatacheckTask task, CheckConfig cfg, JobDatasource src,
                                          JobDatasource tgt, boolean srcIsOracle,
                                          String srcTable, String tgtTable,
                                          DataCheckEngine.RunHandle handle) {
        try (JdbcSession s = JdbcSession.open(src); JdbcSession t = JdbcSession.open(tgt)) {
            CheckConfig rc = JSON.parseObject(JSON.toJSONString(cfg), CheckConfig.class);
            if (rc == null) {
                rc = new CheckConfig();
            }
            rc.setCheckRowContent(true);
            rc.setCheckRowCount(true);
            rc.setDetectExtra(true);
            // 复检只校验不修复，否则会边检边修导致闭环判断永远为 MATCH
            rc.setAutoRepair(false);
            TableChecker checker = new TableChecker(srcIsOracle, task.getSrcSchema(), task.getTgtSchema(),
                    CheckConfig.effective(rc, parseTableConfigs(task.getTableConfig()), srcTable),
                    () -> {
                        if (handle.isCancelled()) {
                            throw new CheckCancelledException();
                        }
                    }, null, src, tgt, columnsOf(task, srcTable));
            return checker.check(s.get(), t.get(), srcTable, tgtTable, TableCheckResult.MODE_FULL);
        } catch (CheckCancelledException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("复检异常：" + srcTable + " " + e.getMessage(), e);
        }
    }

    /** 复检结果回写表级对比记录 */
    private void updateTableResultRecheck(Long runId, TableCheckResult re) {
        UpdateWrapper<DatacheckTableResult> uw = new UpdateWrapper<>();
        uw.eq("run_id", runId).eq("src_table", re.getSrcTable()).eq("tgt_table", re.getTgtTable())
                .set("src_rows", re.getSrcRows()).set("tgt_rows", re.getTgtRows())
                .set("sampled_rows", re.getSampledRows())
                .set("compared_rows", re.getSampledRows())
                .set("matched_rows", re.getMatchedRows())
                .set("diff_rows", re.getDiffRows())
                .set("missing_rows", re.getMissingRows())
                .set("extra_rows", re.getExtraRows())
                .set("row_count_match", re.getRowCountMatch())
                .set("content_status", re.getStatus())
                .set("error_msg", truncate(re.getError(), 1000));
        if (tableResultMapper.update(null, uw) != 1) {
            throw new IllegalStateException("复检结果未匹配唯一校验记录：" + re.getSrcTable());
        }
    }

    // ============================================
    // 内部工具
    // ============================================

    private DatacheckTableResult toEntity(Long runId, TableCheckResult r, CheckConfig cfg) {
        DatacheckTableResult e = new DatacheckTableResult();
        e.setRunId(runId);
        e.setSrcTable(r.getSrcTable());
        e.setTgtTable(r.getTgtTable());
        e.setCheckMode(r.getCheckMode());
        e.setPkColumns(r.getPkColumns() != null ? String.join(",", r.getPkColumns()) : null);
        e.setSrcRows(r.getSrcRows());
        e.setTgtRows(r.getTgtRows());
        e.setRowCountMatch(r.getRowCountMatch());
        e.setSampledRows(r.getSampledRows());
        e.setMatchedRows(r.getMatchedRows());
        e.setDiffRows(r.getDiffRows());
        e.setMissingRows(r.getMissingRows());
        e.setExtraRows(r.getExtraRows());
        e.setRepairedInsert(r.getRepairedInsert());
        e.setRepairedUpdate(r.getRepairedUpdate());
        e.setRepairedDelete(r.getRepairedDelete());
        e.setContentStatus(r.getStatus());
        e.setErrorMsg(truncate(r.getError(), 1000));
        if (!r.getDiffs().isEmpty()) {
            int limit = cfg != null && cfg.getDiffSampleLimit() > 0 ? cfg.getDiffSampleLimit() : 100;
            List<TableCheckResult.DiffItem> sample = r.getDiffs().size() > limit
                    ? r.getDiffs().subList(0, limit) : r.getDiffs();
            String json = JSON.toJSONString(sample);
            // 防止超长差异样本撑爆 text 列（64KB），超长时折半截取
            while (json.length() > 60000 && sample.size() > 1) {
                sample = sample.subList(0, Math.max(1, sample.size() / 2));
                json = JSON.toJSONString(sample);
            }
            e.setDiffSample(json);
        }
        return e;
    }

    private void validateTaskReq(DatacheckTaskSaveReq req) {
        if (req == null || StringUtils.isBlank(req.getTaskName())) {
            throw new IllegalArgumentException("任务名不能为空");
        }
        if (req.getSrcDsId() == null || req.getTgtDsId() == null) {
            throw new IllegalArgumentException("源/目标数据源不能为空");
        }
        if (StringUtils.isBlank(req.getSrcSchema()) || StringUtils.isBlank(req.getTgtSchema())) {
            throw new IllegalArgumentException("源 schema 与目标 database 不能为空");
        }
        JobDatasource src = requireDatasource(req.getSrcDsId(), null);
        if (!isOracle(src) && !isMysql(src)) {
            throw new IllegalArgumentException("源数据源仅支持 Oracle / MySQL，实际为 " + src.getDatasource());
        }
        requireDatasource(req.getTgtDsId(), "mysql");
        CheckConfig cc = req.getCheckConfig();
        if (cc != null && cc.isAutoRepair() && !cc.isCheckRowContent()) {
            throw new IllegalArgumentException("启用自动修复必须开启行内容对比");
        }
    }

    /** 空配置允许同名比较，配置损坏或重复则禁止猜测映射。 */
    static List<CheckTableConfig> parseTableConfigs(String json) {
        if (StringUtils.isBlank(json)) {
            return null;
        }
        List<CheckTableConfig> configs = JSON.parseArray(json, CheckTableConfig.class);
        if (configs == null) {
            throw new IllegalArgumentException("无效的表映射配置");
        }
        java.util.Set<String> names = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (CheckTableConfig tc : configs) {
            if (tc == null || StringUtils.isBlank(tc.getSrcTable()) || !names.add(tc.getSrcTable().trim())) {
                throw new IllegalArgumentException("表映射存在空表名或重复源表，请检查任务配置");
            }
            tc.setSrcTable(tc.getSrcTable().trim());
        }
        return configs;
    }

    /** 任务表级配置中该表的列映射（无配置返回 null = 同名映射） */
    private java.util.Map<String, String> colMapOf(DatacheckTask task, String srcTable) {
        java.util.List<CheckTableConfig> tcs = parseTableConfigs(task.getTableConfig());
        if (tcs == null || srcTable == null) {
            return null;
        }
        for (CheckTableConfig tc : tcs) {
            if (tc != null && tc.getSrcTable() != null && tc.getSrcTable().equalsIgnoreCase(srcTable)
                    && tc.getColumns() != null && !tc.getColumns().isEmpty()) {
                java.util.Map<String, String> m =
                        com.feige.dts.admin.tool.datacheck.CheckSupport.toColMap(tc.getColumns());
                return m.isEmpty() ? null : m;
            }
        }
        return null;
    }

    /** 任务表级配置中该表的字段映射（无配置返回 null = 同名映射） */
    private java.util.List<com.feige.dts.admin.dto.ColumnMapping> columnsOf(DatacheckTask task, String srcTable) {
        java.util.List<CheckTableConfig> tcs = parseTableConfigs(task.getTableConfig());
        if (tcs == null || srcTable == null) {
            return null;
        }
        for (CheckTableConfig tc : tcs) {
            if (tc != null && tc.getSrcTable() != null && tc.getSrcTable().equalsIgnoreCase(srcTable)) {
                return tc.getColumns();
            }
        }
        return null;
    }

    private void copyTask(DatacheckTaskSaveReq req, DatacheckTask t) {
        t.setTaskName(req.getTaskName().trim());
        t.setSrcDsId(req.getSrcDsId());
        t.setSrcSchema(req.getSrcSchema().trim());
        t.setTgtDsId(req.getTgtDsId());
        t.setTgtSchema(req.getTgtSchema().trim());
        CheckConfig cfg = req.getCheckConfig() != null ? req.getCheckConfig() : new CheckConfig();
        t.setCheckConfig(JSON.toJSONString(cfg));
        // 表级配置：仅存有覆盖值的表（前端已清洗），空数组也落库便于回显
        t.setTableConfig(JSON.toJSONString(req.getTableConfigs() != null
                ? req.getTableConfigs() : java.util.Collections.emptyList()));
    }

    private void ensureNotRunning(Long taskId) {
        LambdaQueryWrapper<DatacheckRun> qw = new LambdaQueryWrapper<>();
        qw.eq(DatacheckRun::getTaskId, taskId).eq(DatacheckRun::getStatus, DatacheckRun.STATUS_RUNNING);
        Integer running = runMapper.selectCount(qw);
        if (running != null && running > 0) {
            throw new IllegalArgumentException("该任务有正在执行的校验，请等待完成或取消后再操作");
        }
    }

    private CheckConfig parseConfig(String json) {
        if (StringUtils.isBlank(json)) {
            return new CheckConfig();
        }
        try {
            CheckConfig cfg = JSON.parseObject(json, CheckConfig.class);
            return cfg != null ? cfg : new CheckConfig();
        } catch (Exception e) {
            return new CheckConfig();
        }
    }

    private JobDatasource requireDatasource(Long id, String expectType) {
        if (id == null) {
            throw new IllegalArgumentException("数据源 id 不能为空");
        }
        JobDatasource ds = jobDatasourceService.getById(id);
        if (ds == null) {
            throw new IllegalArgumentException("数据源不存在，id=" + id);
        }
        if (expectType != null && !expectType.equalsIgnoreCase(ds.getDatasource())) {
            throw new IllegalArgumentException("数据源类型应为 " + expectType + "，实际为 " + ds.getDatasource());
        }
        return ds;
    }

    private boolean isOracle(JobDatasource ds) {
        return "oracle".equalsIgnoreCase(ds.getDatasource());
    }

    private boolean isMysql(JobDatasource ds) {
        return "mysql".equalsIgnoreCase(ds.getDatasource());
    }

    /**
     * 数据源描述（报告头）：类型 + host:port/db
     */
    private String describe(JobDatasource ds, String schema) {
        String type = isOracle(ds) ? "Oracle" : "MySQL";
        String jdbc = ds.getJdbcUrl() == null ? "" : ds.getJdbcUrl();
        String endpoint = parseEndpoint(jdbc);
        return type + " " + endpoint + " / " + schema;
    }

    private String parseEndpoint(String jdbcUrl) {
        if (StringUtils.isBlank(jdbcUrl)) {
            return "";
        }
        // jdbc:oracle:thin:@//host:port/sid | jdbc:mysql://host:port/db?...
        Matcher m = Pattern.compile("//([^/?]+)(?:/([^?]+))?").matcher(jdbcUrl);
        if (m.find()) {
            String hostPort = m.group(1);
            String sid = m.group(2);
            return sid != null ? hostPort + "/" + sid : hostPort;
        }
        // jdbc:oracle:thin:@host:port:sid
        Matcher m2 = Pattern.compile("@([^:]+):(\\d+):(.+)$").matcher(jdbcUrl);
        if (m2.find()) {
            return m2.group(1) + ":" + m2.group(2) + "/" + m2.group(3);
        }
        return jdbcUrl;
    }

    private String joinNames(List<String> names) {
        if (names == null || names.isEmpty()) {
            return null;
        }
        String joined = String.join(",", names);
        return joined.length() > 60000 ? joined.substring(0, 60000) : joined;
    }

    private String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() > max ? s.substring(0, max) : s;
    }

    private String reportDir() {
        String dataPath = System.getProperty("data.path", System.getProperty("user.dir"));
        return dataPath + File.separator + "datacheck" + File.separator + "reports";
    }
}
