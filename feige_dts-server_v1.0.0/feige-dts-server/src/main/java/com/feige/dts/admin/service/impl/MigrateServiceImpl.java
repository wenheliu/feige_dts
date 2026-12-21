package com.feige.dts.admin.service.impl;

import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.feige.dts.admin.dto.MigrateConfig;
import com.feige.dts.admin.dto.MigrateTaskSaveReq;
import com.feige.dts.admin.dto.MigrateColumnMeta;
import com.feige.dts.admin.dto.TableMapping;
import com.feige.dts.admin.entity.JobDatasource;
import com.feige.dts.admin.entity.MigrateRun;
import com.feige.dts.admin.entity.MigrateTableResult;
import com.feige.dts.admin.entity.MigrateTask;
import com.feige.dts.admin.mapper.JobDatasourceMapper;
import com.feige.dts.admin.mapper.MigrateRunMapper;
import com.feige.dts.admin.mapper.MigrateTableResultMapper;
import com.feige.dts.admin.mapper.MigrateTaskMapper;
import com.feige.dts.admin.service.MigrateService;
import com.feige.dts.admin.tool.ddl.JdbcSession;
import com.feige.dts.admin.tool.migrate.MigrateEngine;
import com.feige.dts.admin.tool.migrate.OracleLogMinerTail;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 数据迁移服务实现（一期：全量，双向）。
 * <p>
 * 调度模型与一致性校验一致：run 级线程池（不同任务可并行），同任务互斥；
 * 表级进度经 ProgressSink 回调落库（节流），水位回写任务（为二期增量衔接）。
 *
 * @Version 2.1.2
 */
@Service
public class MigrateServiceImpl implements MigrateService {

    private static final Logger logger = LoggerFactory.getLogger(MigrateServiceImpl.class);

    /**
     * Oracle 排除账号（schema 列表过滤系统账号）
     */
    private static final List<String> ORACLE_EXCLUDED_USERS = Arrays.asList(
            "SYS", "SYSTEM", "OUTLN", "XDB", "CTXSYS", "MDSYS", "OLAPSYS", "DBSNMP",
            "APPQOSSYS", "WMSYS", "EXFSYS", "ORDSYS", "ORDDATA", "LBACSYS", "DVSYS",
            "AUDSYS", "OJVMSYS", "GSMADMIN_INTERNAL", "XS$NULL", "ANONYMOUS",
            "FLOWS_FILES", "APEX_PUBLIC_USER");

    @Autowired
    private MigrateTaskMapper taskMapper;

    @Autowired
    private MigrateRunMapper runMapper;

    @Autowired
    private MigrateTableResultMapper tableResultMapper;

    @Autowired
    private JobDatasourceMapper jobDatasourceMapper;

    /**
     * 启动时清理孤儿 RUNNING run：服务崩溃/重启后 DB 中残留的 RUNNING 记录
     * 内存句柄已丢失（无法取消），统一置为 FAILED，避免任务被永久拦截。
     */
    @PostConstruct
    public void cleanupOrphanRuns() {
        try {
            UpdateWrapper<MigrateRun> uw = new UpdateWrapper<>();
            uw.eq("status", MigrateRun.STATUS_RUNNING);
            uw.set("status", MigrateRun.STATUS_FAILED);
            uw.set("error_msg", "服务重启，执行中断");
            uw.set("end_time", new Date());
            int n = runMapper.update(null, uw);
            if (n > 0) {
                logger.warn("[Migrate] 清理孤儿 RUNNING run 记录 {} 条", n);
            }
            // 表级 PENDING/RUNNING 残留一并置 FAILED（服务重启后不可能有真正排队中/运行中的表）：
            // 只清 RUNNING 会让没轮到的表永远残留"待迁移"
            UpdateWrapper<MigrateTableResult> tw = new UpdateWrapper<>();
            tw.in("status", Arrays.asList(
                    MigrateTableResult.STATUS_PENDING, MigrateTableResult.STATUS_RUNNING));
            tw.set("status", MigrateTableResult.STATUS_FAILED);
            tw.set("error_msg", "服务重启，执行中断");
            int tn = tableResultMapper.update(null, tw);
            if (tn > 0) {
                logger.warn("[Migrate] 清理孤儿 PENDING/RUNNING 表记录 {} 条", tn);
            }
        } catch (Exception e) {
            logger.warn("[Migrate] 清理孤儿记录失败: {}", e.getMessage());
        }
    }

    /**
     * 执行调度池（不同任务可并行执行）
     */
    private final ExecutorService runExecutor = Executors.newCachedThreadPool(new ThreadFactory() {
        private final AtomicInteger seq = new AtomicInteger();

        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "migrate-run-" + seq.incrementAndGet());
            t.setDaemon(true);
            return t;
        }
    });

    /**
     * 运行中的取消句柄
     */
    private final ConcurrentHashMap<Long, MigrateEngine.RunHandle> runningHandles = new ConcurrentHashMap<>();

    // ============================================
    // 任务 CRUD
    // ============================================

    @Override
    public Boolean createTask(MigrateTaskSaveReq req) {
        validateTaskReq(req);
        MigrateTask t = new MigrateTask();
        copyTask(req, t);
        taskMapper.insert(t);
        return true;
    }

    @Override
    public Long copyTask(Long id, String taskName) {
        MigrateTask src = requireTask(id);
        MigrateTask t = new MigrateTask();
        String srcName = src.getTaskName() == null ? "task" : src.getTaskName().trim();
        t.setTaskName(taskName == null || taskName.trim().isEmpty() ? srcName + "_副本" : taskName.trim());
        t.setSrcDsId(src.getSrcDsId());
        t.setSrcSchema(src.getSrcSchema());
        t.setTgtDsId(src.getTgtDsId());
        t.setTgtSchema(src.getTgtSchema());
        t.setTableMapping(src.getTableMapping());
        t.setSyncMode(src.getSyncMode());
        t.setReadMode(src.getReadMode());
        t.setMigrateConfig(src.getMigrateConfig());
        // 重置为新任务：清空增量水位与终止状态，可重新启动
        t.setLastScn(null);
        t.setLastBinlogFile(null);
        t.setLastBinlogPos(null);
        t.setTerminated(0);
        t.setCreateTime(null);
        t.setUpdateTime(null);
        taskMapper.insert(t);
        return t.getId();
    }

    @Override
    public Boolean updateTask(MigrateTaskSaveReq req) {
        if (req.getId() == null) {
            throw new IllegalArgumentException("更新任务时 id 必填");
        }
        MigrateTask exists = taskMapper.selectById(req.getId());
        if (exists == null) {
            throw new IllegalArgumentException("任务不存在，id=" + req.getId());
        }
        ensureNotRunning(req.getId());
        validateTaskReq(req);
        MigrateTask t = new MigrateTask();
        copyTask(req, t);
        t.setId(req.getId());
        // 保留水位（二期增量衔接），更新不清空
        taskMapper.updateById(t);
        return true;
    }

    @Override
    public Boolean deleteTask(Long id) {
        MigrateTask exists = taskMapper.selectById(id);
        if (exists == null) {
            return true;
        }
        ensureNotRunning(id);
        // 删除执行历史与表级结果
        LambdaQueryWrapper<MigrateRun> runQuery = new LambdaQueryWrapper<>();
        runQuery.eq(MigrateRun::getTaskId, id).select(MigrateRun::getId);
        for (MigrateRun run : runMapper.selectList(runQuery)) {
            LambdaQueryWrapper<MigrateTableResult> trQuery = new LambdaQueryWrapper<>();
            trQuery.eq(MigrateTableResult::getRunId, run.getId());
            tableResultMapper.delete(trQuery);
        }
        LambdaQueryWrapper<MigrateRun> delRun = new LambdaQueryWrapper<>();
        delRun.eq(MigrateRun::getTaskId, id);
        runMapper.delete(delRun);
        taskMapper.deleteById(id);
        return true;
    }

    @Override
    public IPage<MigrateTask> taskPage(int pageNum, int pageSize, String searchName) {
        Page<MigrateTask> page = new Page<>(pageNum, pageSize);
        QueryWrapper<MigrateTask> qw = new QueryWrapper<>();
        if (searchName != null && !searchName.trim().isEmpty()) {
            qw.like("task_name", searchName.trim());
        }
        qw.orderByDesc("id");
        return taskMapper.selectPage(page, qw);
    }

    @Override
    public MigrateTask getTaskDetail(Long id) {
        MigrateTask task = taskMapper.selectById(id);
        if (task == null) {
            throw new IllegalArgumentException("任务不存在，id=" + id);
        }
        return task;
    }

    // ============================================
    // 联动查询（向导）
    // ============================================

    @Override
    public List<String> schemas(Long datasourceId) {
        JobDatasource ds = requireDatasource(datasourceId);
        List<String> res = new ArrayList<>();
        if (MigrateEngine.isOracle(ds)) {
            String sql = "SELECT USERNAME FROM ALL_USERS ORDER BY USERNAME";
            try (JdbcSession session = JdbcSession.open(ds);
                 PreparedStatement ps = session.get().prepareStatement(sql);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String name = rs.getString(1);
                    if (!ORACLE_EXCLUDED_USERS.contains(name) && !name.startsWith("APEX_")) {
                        res.add(name);
                    }
                }
            } catch (Exception e) {
                throw new IllegalArgumentException("查询 Oracle schema 失败: " + e.getMessage());
            }
        } else {
            String sql = "SELECT SCHEMA_NAME FROM information_schema.SCHEMATA"
                    + " WHERE SCHEMA_NAME NOT IN ('mysql','information_schema','performance_schema','sys')"
                    + " ORDER BY SCHEMA_NAME";
            try (JdbcSession session = JdbcSession.open(ds);
                 PreparedStatement ps = session.get().prepareStatement(sql);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    res.add(rs.getString(1));
                }
            } catch (Exception e) {
                throw new IllegalArgumentException("查询 MySQL database 失败: " + e.getMessage());
            }
        }
        return res;
    }

    @Override
    public List<TableMapping> srcTables(Long datasourceId, String schema) {
        JobDatasource ds = requireDatasource(datasourceId);
        if (schema == null || schema.trim().isEmpty()) {
            throw new IllegalArgumentException("schema 不能为空");
        }
        // 大 schema（千表级）下相关子查询执行计划差（实测 26s），改为两条批量 SQL + 内存聚合（<2s）
        Map<String, TableMapping> mapping = new LinkedHashMap<>();
        if (MigrateEngine.isOracle(ds)) {
            String tablesSql = "SELECT TABLE_NAME FROM ALL_TABLES WHERE OWNER = ? AND NESTED = 'NO' ORDER BY TABLE_NAME";
            String pkSql = "SELECT cc.TABLE_NAME, cc.COLUMN_NAME FROM ALL_CONS_COLUMNS cc"
                    + " JOIN ALL_CONSTRAINTS c ON cc.OWNER = c.OWNER AND cc.CONSTRAINT_NAME = c.CONSTRAINT_NAME"
                    + " WHERE c.OWNER = ? AND c.CONSTRAINT_TYPE = 'P'"
                    + " ORDER BY cc.TABLE_NAME, cc.POSITION";
            try (JdbcSession session = JdbcSession.open(ds)) {
                try (PreparedStatement ps = session.get().prepareStatement(tablesSql)) {
                    ps.setString(1, schema.toUpperCase());
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            TableMapping m = new TableMapping();
                            m.setSrcTable(rs.getString(1));
                            m.setTgtTable(rs.getString(1));
                            mapping.put(rs.getString(1), m);
                        }
                    }
                }
                try (PreparedStatement ps = session.get().prepareStatement(pkSql)) {
                    ps.setString(1, schema.toUpperCase());
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            TableMapping m = mapping.get(rs.getString(1));
                            if (m == null) {
                                continue;
                            }
                            String col = rs.getString(2);
                            m.setPkColumns(m.getPkColumns() == null ? col : m.getPkColumns() + "," + col);
                        }
                    }
                }
            } catch (Exception e) {
                throw new IllegalArgumentException("查询 Oracle 表清单失败: " + e.getMessage());
            }
        } else {
            String tablesSql = "SELECT TABLE_NAME FROM information_schema.TABLES"
                    + " WHERE TABLE_SCHEMA = ? AND TABLE_TYPE = 'BASE TABLE' ORDER BY TABLE_NAME";
            String pkSql = "SELECT TABLE_NAME, GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX) PK"
                    + " FROM information_schema.STATISTICS"
                    + " WHERE TABLE_SCHEMA = ? AND INDEX_NAME = 'PRIMARY' GROUP BY TABLE_NAME";
            try (JdbcSession session = JdbcSession.open(ds)) {
                try (PreparedStatement ps = session.get().prepareStatement(tablesSql)) {
                    ps.setString(1, schema);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            TableMapping m = new TableMapping();
                            m.setSrcTable(rs.getString(1));
                            m.setTgtTable(rs.getString(1));
                            mapping.put(rs.getString(1), m);
                        }
                    }
                }
                try (PreparedStatement ps = session.get().prepareStatement(pkSql)) {
                    ps.setString(1, schema);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            TableMapping m = mapping.get(rs.getString(1));
                            if (m != null) {
                                m.setPkColumns(rs.getString(2));
                            }
                        }
                    }
                }
            } catch (Exception e) {
                throw new IllegalArgumentException("查询 MySQL 表清单失败: " + e.getMessage());
            }
        }
        return new ArrayList<>(mapping.values());
    }

    // ============================================
    // 执行
    // ============================================

    @Override
    public List<MigrateColumnMeta> columns(Long datasourceId, String schema, String table) {
        JobDatasource ds = requireDatasource(datasourceId);
        if (schema == null || schema.trim().isEmpty() || table == null || table.trim().isEmpty()) {
            throw new IllegalArgumentException("schema 与 table 不能为空");
        }
        List<MigrateColumnMeta> res = new ArrayList<>();
        if (MigrateEngine.isOracle(ds)) {
            String sql = "SELECT COLUMN_NAME, DATA_TYPE FROM ALL_TAB_COLUMNS"
                    + " WHERE OWNER = ? AND TABLE_NAME = ? ORDER BY COLUMN_ID";
            try (JdbcSession session = JdbcSession.open(ds);
                 PreparedStatement ps = session.get().prepareStatement(sql)) {
                ps.setString(1, schema.toUpperCase());
                ps.setString(2, table.trim());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        MigrateColumnMeta c = new MigrateColumnMeta();
                        c.setName(rs.getString(1));
                        c.setType(rs.getString(2));
                        res.add(c);
                    }
                }
            } catch (Exception e) {
                throw new IllegalArgumentException("查询 Oracle 字段清单失败: " + e.getMessage());
            }
        } else {
            String sql = "SELECT COLUMN_NAME, DATA_TYPE FROM information_schema.COLUMNS"
                    + " WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? ORDER BY ORDINAL_POSITION";
            try (JdbcSession session = JdbcSession.open(ds);
                 PreparedStatement ps = session.get().prepareStatement(sql)) {
                ps.setString(1, schema);
                ps.setString(2, table.trim());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        MigrateColumnMeta c = new MigrateColumnMeta();
                        c.setName(rs.getString(1));
                        c.setType(rs.getString(2));
                        res.add(c);
                    }
                }
            } catch (Exception e) {
                throw new IllegalArgumentException("查询 MySQL 字段清单失败: " + e.getMessage());
            }
        }
        return res;
    }

    @Override
    public List<Map<String, Object>> targetRowCounts(Long taskId) {
        return targetRowCounts(taskId, null);
    }

    @Override
    public List<Map<String, Object>> targetRowCounts(Long taskId, List<String> sourceTables) {
        MigrateTask task = requireTask(taskId);
        List<TableMapping> allMappings = parseMappings(task.getTableMapping());
        if (allMappings.isEmpty()) {
            throw new IllegalArgumentException("任务未配置表映射");
        }
        List<TableMapping> mappings = allMappings;
        if (sourceTables != null) {
            if (sourceTables.isEmpty()) {
                throw new IllegalArgumentException("预检源表集合不能为空");
            }
            java.util.Set<String> selected = new java.util.HashSet<>();
            for (String source : sourceTables) {
                if (source == null || source.trim().isEmpty()) {
                    throw new IllegalArgumentException("预检源表名不能为空");
                }
                selected.add(source.trim().toUpperCase());
            }
            mappings = new ArrayList<>();
            for (TableMapping mapping : allMappings) {
                if (mapping.getSrcTable() != null
                        && selected.contains(mapping.getSrcTable().trim().toUpperCase())) {
                    mappings.add(mapping);
                }
            }
            if (mappings.size() != selected.size()) {
                throw new IllegalArgumentException("存在未找到的预检源表");
            }
        }
        return probeTargets(task, mappings);
    }

    private List<Map<String, Object>> probeTargets(MigrateTask task, List<TableMapping> mappings) {
        JobDatasource tgt = requireDatasource(task.getTgtDsId());
        boolean tgtOracle = MigrateEngine.isOracle(tgt);
        String tgtSchema = task.getTgtSchema();
        if (tgtSchema == null || tgtSchema.trim().isEmpty()) {
            throw new IllegalArgumentException("任务未配置目标 schema");
        }
        List<Map<String, Object>> res = new ArrayList<>();
        try (JdbcSession session = JdbcSession.open(tgt)) {
            for (TableMapping m : mappings) {
                String t = m.getTgtTable();
                if (t == null || t.trim().isEmpty()) {
                    throw new IllegalArgumentException("目标表名不能为空：" + m.getSrcTable());
                }
                String sql = tgtOracle
                        ? "SELECT 1 FROM " + tgtSchema.trim().toUpperCase() + "." + t.trim().toUpperCase() + " WHERE ROWNUM = 1"
                        : "SELECT 1 FROM `" + tgtSchema.trim() + "`.`" + t.trim() + "` LIMIT 1";
                long rows = 0;
                try (Statement st = session.get().createStatement(); ResultSet rs = st.executeQuery(sql)) {
                    if (rs.next()) {
                        rows = 1;
                    }
                } catch (Exception e) {
                    // 缺表、权限、连接和其它未知情况都必须阻止启动，不能按空表处理。
                    throw new IllegalArgumentException("检查目标表是否为空失败（无法确认行数）："
                            + tgtSchema.trim() + "." + t.trim() + "，原因：" + e.getMessage(), e);
                }
                Map<String, Object> item = new HashMap<>(4);
                item.put("srcTable", m.getSrcTable());
                item.put("table", t.trim());
                item.put("rows", rows);
                res.add(item);
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("查询目标表行数失败: " + e.getMessage(), e);
        }
        return res;
    }

    /** 使用本次执行的任务快照和映射复查，查不到目标表时不得提交执行。 */
    private void ensureTargetPreflight(MigrateTask task, List<TableMapping> mappings,
                                       boolean allowNonEmptyTargets) {
        validatePreflightResults(probeTargets(task, mappings), mappings, allowNonEmptyTargets);
    }

    /** 纯内存预检结果校验，供离线回归测试复用。 */
    static List<String> validatePreflightResults(List<Map<String, Object>> counts,
                                                  List<TableMapping> mappings,
                                                  boolean allowNonEmptyTargets) {
        if (counts == null || counts.isEmpty()) {
            throw new IllegalArgumentException("目标表行数检查无结果，拒绝启动");
        }
        List<String> nonEmpty = new ArrayList<>();
        Map<String, Boolean> checked = new HashMap<>();
        Map<String, Boolean> returnedSources = new HashMap<>();
        for (Map<String, Object> item : counts) {
            String source = item.get("srcTable") == null ? "" : String.valueOf(item.get("srcTable"));
            String table = item.get("table") == null ? "" : String.valueOf(item.get("table"));
            if (source.trim().isEmpty()) {
                throw new IllegalArgumentException("目标表行数检查缺少源表映射，拒绝启动");
            }
            Object rows = item.get("rows");
            if (table.trim().isEmpty() || !(rows instanceof Number)) {
                throw new IllegalArgumentException("目标表行数检查返回无效结果，拒绝启动");
            }
            long n = ((Number) rows).longValue();
            if (n < 0) {
                throw new IllegalArgumentException("目标表行数检查返回非法值，拒绝启动：" + table);
            }
            checked.put(table.trim().toUpperCase(), Boolean.TRUE);
            returnedSources.put(source.trim().toUpperCase(), Boolean.TRUE);
            if (n > 0) {
                nonEmpty.add(table.trim());
            }
        }
        for (TableMapping mapping : mappings) {
            if (mapping.getSrcTable() == null || mapping.getSrcTable().trim().isEmpty()
                    || !returnedSources.containsKey(mapping.getSrcTable().trim().toUpperCase())) {
                throw new IllegalArgumentException("目标表行数未检查到选中源表，拒绝启动："
                        + mapping.getSrcTable());
            }
            if (mapping.getTgtTable() == null || mapping.getTgtTable().trim().isEmpty()
                    || !checked.containsKey(mapping.getTgtTable().trim().toUpperCase())) {
                throw new IllegalArgumentException("目标表行数未检查到，拒绝启动：" + mapping.getTgtTable());
            }
        }
        if (!nonEmpty.isEmpty() && !allowNonEmptyTargets) {
            throw new IllegalArgumentException("目标表已有数据，需显式确认覆盖后再启动："
                    + String.join(", ", nonEmpty));
        }
        return nonEmpty;
    }

    @Override
    public Long startRun(Long taskId, Long startScn) {
        return startRun(taskId, startScn, false);
    }

    @Override
    public Long startRun(Long taskId, Long startScn, boolean allowNonEmptyTargets) {
        MigrateTask task = requireTask(taskId);
        ensureNotTerminated(task);
        if (MigrateTask.MODE_FULL_PLUS_INCR.equals(task.getSyncMode())) {
            return startFullPlusIncr(task, allowNonEmptyTargets);
        }
        if (MigrateTask.MODE_INCREMENTAL.equals(task.getSyncMode())) {
            return startIncrOnly(task, startScn);
        }
        List<TableMapping> mappings = prepareForRun(task);
        ensureTargetPreflight(task, mappings, allowNonEmptyTargets);
        return createAndLaunchRun(task, mappings, "full", null);
    }

    @Override
    public Long resumeIncr(Long taskId) {
        MigrateTask task = requireTask(taskId);
        ensureNotTerminated(task);
        ensureNotRunning(task.getId());
        JobDatasource src = requireDatasource(task.getSrcDsId());
        if (!MigrateEngine.isOracle(src)) {
            throw new IllegalArgumentException("仅增量（LogMiner）当前仅支持 Oracle → MySQL 方向");
        }
        List<TableMapping> mappings = prepareForRun(task);
        long scn = resolveIncrStartScn(task, src, null);
        // 优先复用最近一条「已暂停」的增量执行记录（在原 run 上恢复，不新增历史记录）
        MigrateRun paused = latestPausedIncrRun(task.getId());
        if (paused != null) {
            return resumePausedRun(task, mappings, src, paused, scn);
        }
        // 无可复用的 PAUSED 增量记录 → 回退为新建一条增量执行
        return launchIncrRun(task, mappings, scn);
    }

    /**
     * 全量+增量启动入口：每次独立执行——总是先全量，全量成功后自动链增量
     * （起点 = 本次全量 run 的快照 SCN，见 doRun）。不依赖历史凭证链，
     * 避免"已有凭证跳过全量直接续传"导致与用户预期不符。
     */
    private Long startFullPlusIncr(MigrateTask task) {
        return startFullPlusIncr(task, false);
    }

    private Long startFullPlusIncr(MigrateTask task, boolean allowNonEmptyTargets) {
        ensureNotRunning(task.getId());
        JobDatasource src = requireDatasource(task.getSrcDsId());
        if (!MigrateEngine.isOracle(src)) {
            throw new IllegalArgumentException("全量+增量（LogMiner）当前仅支持 Oracle → MySQL 方向");
        }
        if (!"SNAPSHOT".equals(task.getReadMode())) {
            throw new IllegalArgumentException("全量+增量必须一致性快照读（readMode=SNAPSHOT）");
        }
        List<TableMapping> mappings = prepareForRun(task);
        ensureTargetPreflight(task, mappings, allowNonEmptyTargets);
        return createAndLaunchRun(task, mappings, "full", null);
    }

    /**
     * 仅增量启动入口（syncMode=INCREMENTAL）：
     * - 手动 startScn 非空 → 校验后用它（场景：外部工具已迁全量、增量链断档重设位点、指定点重放）；
     * - 否则走凭证链（incrStartScn）；
     * - 都无 → 拒绝启动（无凭证无手动值的增量必然漏数据，宁拒勿猜）。
     * readMode 不要求 SNAPSHOT（不跑全量，无快照一致性要求）。
     */
    private Long startIncrOnly(MigrateTask task, Long startScn) {
        ensureNotRunning(task.getId());
        JobDatasource src = requireDatasource(task.getSrcDsId());
        if (!MigrateEngine.isOracle(src)) {
            throw new IllegalArgumentException("仅增量（LogMiner）当前仅支持 Oracle → MySQL 方向");
        }
        List<TableMapping> mappings = prepareForRun(task);
        long scn = resolveIncrStartScn(task, src, startScn);
        return launchIncrRun(task, mappings, scn);
    }

    /**
     * 计算并校验增量起点 SCN。优先级：手动 startScn > 断点水位 task.last_scn > 配置起始SCN > 凭证链。
     */
    private long resolveIncrStartScn(MigrateTask task, JobDatasource src, Long startScn) {
        boolean manual = startScn != null;
        boolean resumed = false;
        if (!manual) {
            // 断点续传：上次增量暂停/中断留下的水位（task.last_scn）——
            // 优先于配置与凭证链（不传 startScn 的启动 = 从断点继续）
            Long last = task.getLastScn();
            if (last != null && last > 0) {
                startScn = last;
                resumed = true;
            }
        }
        if (!manual && !resumed) {
            // 任务配置保存的起始 SCN（前端"起始SCN"输入框）：优先于凭证链
            Long cfgScn = parseConfig(task.getMigrateConfig()).getIncrStartScn();
            if (cfgScn != null && cfgScn > 0) {
                startScn = cfgScn;
                manual = true;
            }
        }
        if (!manual && !resumed) {
            startScn = incrStartScn(task);
            if (startScn == null) {
                throw new IllegalArgumentException("无有效增量起点（任务没有成功全量凭证），"
                        + "请在任务里填写起始SCN，或先执行一次成功全量");
            }
        }
        if (resumed) {
            logger.info("[Migrate] 任务[{}]增量断点续传：从水位 SCN={} 继续（task.last_scn）",
                    task.getId(), startScn);
        }
        if (startScn <= 0) {
            throw new IllegalArgumentException("起始 SCN 必须为正数: " + startScn);
        }
        // 起点不得晚于源库当前 SCN（未来位点无意义）
        long currentScn;
        try (JdbcSession session = JdbcSession.open(src);
             PreparedStatement ps = session.get().prepareStatement("SELECT CURRENT_SCN FROM V$DATABASE");
             ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                throw new IllegalArgumentException("查询源库当前 SCN 失败: 无返回行");
            }
            currentScn = rs.getLong(1);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("查询源库当前 SCN 失败: " + e.getMessage());
        }
        if (startScn > currentScn) {
            throw new IllegalArgumentException("起始 SCN " + startScn + " 大于源库当前 SCN "
                    + currentScn + "，不允许使用未来位点");
        }
        if (manual) {
            logger.warn("[Migrate] 任务[{}]手动指定增量起点 SCN={}（早于数据实际一致点会重放 DML、"
                    + "晚于则永久丢失区间 DML，由操作者把握）", task.getId(), startScn);
        }
        return startScn;
    }

    /**
     * 查找任务最近一条「已暂停」的增量执行记录（用于在原 run 上恢复，不新增历史）。
     */
    private MigrateRun latestPausedIncrRun(Long taskId) {
        return runMapper.selectOne(new LambdaQueryWrapper<MigrateRun>()
                .eq(MigrateRun::getTaskId, taskId)
                .eq(MigrateRun::getMode, MigrateRun.MODE_INCR)
                .eq(MigrateRun::getStatus, MigrateRun.STATUS_PAUSED)
                .orderByDesc(MigrateRun::getId)
                .last("limit 1"));
    }

    /**
     * 在原 PAUSED 增量 run 上恢复：run 与表级进度回到 RUNNING，复用同一 runId 继续尾随。
     */
    private Long resumePausedRun(MigrateTask task, List<TableMapping> mappings,
                                 JobDatasource src, MigrateRun paused, long startScn) {
        Long runId = paused.getId();
        // run 回到 RUNNING，清空上次暂停的结束时间/错误信息，end_scn 回到断点
        UpdateWrapper<MigrateRun> ruw = new UpdateWrapper<>();
        ruw.eq("id", runId);
        ruw.set("status", MigrateRun.STATUS_RUNNING);
        ruw.set("end_scn", startScn);
        ruw.set("end_time", null);
        ruw.set("error_msg", null);
        runMapper.update(null, ruw);
        // 表级进度回到 RUNNING（暂停时被收敛为 PAUSED）
        UpdateWrapper<MigrateTableResult> tuw = new UpdateWrapper<>();
        tuw.eq("run_id", runId).eq("status", MigrateRun.STATUS_PAUSED);
        tuw.set("status", MigrateTableResult.STATUS_RUNNING);
        tableResultMapper.update(null, tuw);
        // 复用原 runId 重新起增量线程
        final MigrateConfig cfg = parseConfig(task.getMigrateConfig());
        final JobDatasource tgtRef = requireDatasource(task.getTgtDsId());
        final List<TableMapping> mappingsRef = mappings;
        MigrateEngine.RunHandle handle = new MigrateEngine.RunHandle();
        runningHandles.put(runId, handle);
        runExecutor.submit(() -> doIncrRun(runId, task, cfg, src, tgtRef, mappingsRef, handle, startScn));
        logger.info("[Migrate] 任务[{}]恢复增量 run={}（复用原记录），断点 SCN={}，共 {} 表",
                task.getId(), runId, startScn, mappings.size());
        return runId;
    }

    @Override
    public Long retryTables(Long taskId, List<String> tables) {
        return retryTables(taskId, tables, false);
    }

    @Override
    public Long retryTables(Long taskId, List<String> tables, boolean allowNonEmptyTargets) {
        if (tables == null || tables.isEmpty()) {
            throw new IllegalArgumentException("请指定要重跑的表");
        }
        MigrateTask task = requireTask(taskId);
        List<TableMapping> all = prepareForRun(task);
        // 源表名 -> 映射（大写归一匹配：Oracle 默认大写存储，MySQL 表名大小写不敏感）
        java.util.Map<String, TableMapping> byName = new java.util.LinkedHashMap<>();
        for (TableMapping m : all) {
            if (m.getSrcTable() != null) {
                byName.put(m.getSrcTable().toUpperCase(), m);
            }
        }
        List<TableMapping> selected = new ArrayList<>();
        List<String> notFound = new ArrayList<>();
        java.util.Set<String> seen = new java.util.LinkedHashSet<>();
        for (String t : tables) {
            if (t == null || t.trim().isEmpty()) {
                continue;
            }
            String key = t.trim().toUpperCase();
            if (!seen.add(key)) {
                continue;
            }
            TableMapping m = byName.get(key);
            if (m == null) {
                notFound.add(t);
            } else {
                selected.add(m);
            }
        }
        if (!notFound.isEmpty()) {
            throw new IllegalArgumentException("以下表不在任务映射中：" + String.join(", ", notFound));
        }
        if (selected.isEmpty()) {
            throw new IllegalArgumentException("请指定要重跑的表");
        }
        ensureTargetPreflight(task, selected, allowNonEmptyTargets);
        // 一致性快照任务（正向）：锚定最近 full run 的 start_scn 闪回读，
        // 重跑表与其余成功表保持同一快照点；旧 run 无 start_scn 或非 SNAPSHOT 则读当前态
        Long asOfScn = null;
        if ("SNAPSHOT".equals(task.getReadMode())
                && MigrateEngine.isOracle(requireDatasource(task.getSrcDsId()))) {
            MigrateRun lastFull = runMapper.selectOne(new LambdaQueryWrapper<MigrateRun>()
                    .eq(MigrateRun::getTaskId, taskId)
                    .eq(MigrateRun::getMode, MigrateRun.MODE_FULL)
                    .isNotNull(MigrateRun::getStartScn)
                    .orderByDesc(MigrateRun::getId)
                    .last("LIMIT 1"));
            if (lastFull != null) {
                asOfScn = lastFull.getStartScn();
            }
        }
        Long runId = createAndLaunchRun(task, selected, "retry", asOfScn);
        logger.info("[Migrate] 任务[{}]重跑 {} 张表 run={}{}: {}", taskId, selected.size(), runId,
                asOfScn != null ? "（闪回读 AS OF SCN " + asOfScn + "）" : "", tables);
        return runId;
    }

    private MigrateTask requireTask(Long taskId) {
        MigrateTask task = taskMapper.selectById(taskId);
        if (task == null) {
            throw new IllegalArgumentException("任务不存在，id=" + taskId);
        }
        return task;
    }

    /**
     * 启动前校验：任务互斥、仅全量、映射非空、源/目标方向。
     */
    private List<TableMapping> prepareForRun(MigrateTask task) {
        ensureNotRunning(task.getId());
        String mode = task.getSyncMode();
        if (!MigrateTask.MODE_FULL.equals(mode) && !MigrateTask.MODE_FULL_PLUS_INCR.equals(mode)
                && !MigrateTask.MODE_INCREMENTAL.equals(mode)) {
            throw new IllegalArgumentException("非法同步方式：" + mode + "（支持 FULL / INCREMENTAL / FULL_PLUS_INCR）");
        }
        List<TableMapping> mappings = parseMappings(task.getTableMapping());
        if (mappings.isEmpty()) {
            throw new IllegalArgumentException("任务未配置表映射");
        }
        JobDatasource src = requireDatasource(task.getSrcDsId());
        JobDatasource tgt = requireDatasource(task.getTgtDsId());
        boolean srcOracle = MigrateEngine.isOracle(src);
        boolean tgtOracle = MigrateEngine.isOracle(tgt);
        if (srcOracle == tgtOracle) {
            throw new IllegalArgumentException("源/目标数据源必须一端为 Oracle、一端为 MySQL（当前源="
                    + src.getDatasource() + "，目标=" + tgt.getDatasource() + "）");
        }
        return mappings;
    }

    /**
     * 建新 run（含表级 PENDING 记录）并提交执行。
     * full = 任务全部表；retry = 指定重跑的表。
     */
    private Long createAndLaunchRun(MigrateTask task, List<TableMapping> mappings, String mode, Long asOfScn) {
        boolean retry = "retry".equals(mode);
        MigrateRun run = new MigrateRun();
        run.setTaskId(task.getId());
        run.setMode(mode);
        run.setStatus(MigrateRun.STATUS_RUNNING);
        run.setTotalTables(mappings.size());
        run.setDoneTables(0);
        run.setSuccessTables(0);
        run.setFailedTables(0);
        run.setTotalRows(0L);
        run.setInsertedRows(0L);
        run.setUpdatedRows(0L);
        run.setDeletedRows(0L);
        run.setStartTime(new Date());
        runMapper.insert(run);

        // 表级初始记录（PENDING）
        for (TableMapping m : mappings) {
            MigrateTableResult tr = new MigrateTableResult();
            tr.setRunId(run.getId());
            tr.setSrcTable(m.getSrcTable());
            tr.setTgtTable(m.getTgtTable());
            tr.setPkColumns(m.getPkColumns());
            tr.setStatus(MigrateTableResult.STATUS_PENDING);
            tr.setTotalRows(0L);
            tr.setDoneRows(0L);
            tableResultMapper.insert(tr);
        }

        final MigrateTask taskRef = task;
        final MigrateConfig cfg = parseConfig(task.getMigrateConfig());
        // retry 闪回锚点：engine 全量读统一 AS OF SCN（重跑表与原全量同一快照点）
        cfg.setAsOfScn(asOfScn);
        final JobDatasource srcRef = requireDatasource(task.getSrcDsId());
        final JobDatasource tgtRef = requireDatasource(task.getTgtDsId());
        // doRun 用调用方给定的 mappings（retry 时只跑选中表），不从任务重新解析
        final List<TableMapping> mappingsRef = mappings;
        // 句柄在 submit 前同步注册：若注册延迟到线程内，启动瞬间取消会查不到句柄，
        // 而此时 run 已置 RUNNING，用户既取消不了也无法重跑，只能干等
        MigrateEngine.RunHandle handle = new MigrateEngine.RunHandle();
        runningHandles.put(run.getId(), handle);
        runExecutor.submit(() -> doRun(run.getId(), taskRef, cfg, srcRef, tgtRef, mappingsRef, handle));
        logger.info("[Migrate] 任务[{}]启动{} run={}，共 {} 表，方向：{}",
                task.getId(), retry ? "重跑" : "全量迁移", run.getId(), mappings.size(),
                MigrateEngine.isOracle(srcRef) ? "Oracle→MySQL" : "MySQL→Oracle");
        return run.getId();
    }

    private void doRun(Long runId, MigrateTask task, MigrateConfig cfg,
                       JobDatasource src, JobDatasource tgt, List<TableMapping> mappings,
                       MigrateEngine.RunHandle handle) {
        try {
            MigrateEngine.ProgressSink sink = new MigrateEngine.ProgressSink() {
                @Override
                public void onSnapshotScn(Long scn) {
                    // 快照 SCN 立即落 run.start_scn（先落库再迁数据：run 级凭证，防 run 中途失败丢起点）
                    if (scn != null) {
                        MigrateRun u = new MigrateRun();
                        u.setId(runId);
                        u.setStartScn(scn);
                        runMapper.updateById(u);
                    }
                }

                @Override
                public void onProgress(String srcTable, long totalRows, long doneRows) {
                    safeUpdateProgress(runId, srcTable, totalRows, doneRows);
                }

                @Override
                public void onTableDone(String srcTable, boolean success, long doneRows, String error, long costMs) {
                    safeFinishTable(runId, srcTable, success, doneRows, error, costMs);
                }
            };
            MigrateEngine engine = new MigrateEngine(src, tgt,
                    task.getSrcSchema(), task.getTgtSchema(), cfg, task.getReadMode(), handle, sink);
            MigrateEngine.RunSummary summary = engine.migrateFull(mappings);

            // run 终态
            MigrateRun update = new MigrateRun();
            update.setId(runId);
            update.setStatus(summary.status);
            update.setErrorMsg(truncate(summary.errorMsg, 1000));
            update.setEndTime(new Date());
            runMapper.updateById(update);

            // 水位回写：仅 SUCCESS 才回写（失败/取消 run 不污染增量起点；
            // 增量起点 = task.last_scn（增量过程持续更新），无则回退最近 SUCCESS 全量 run 的 start_scn）
            boolean success = MigrateRun.STATUS_SUCCESS.equals(summary.status);
            if (success) {
                MigrateTask tu = new MigrateTask();
                tu.setId(task.getId());
                if (summary.scn != null) {
                    tu.setLastScn(summary.scn);
                }
                if (summary.binlogFile != null) {
                    tu.setLastBinlogFile(summary.binlogFile);
                    tu.setLastBinlogPos(summary.binlogPos);
                }
                if (summary.scn != null || summary.binlogFile != null) {
                    taskMapper.updateById(tu);
                }
            }
            logger.info("[Migrate] run={} 结束：status={}，成功 {}/{} 表，共 {} 行",
                    runId, summary.status, summary.success, summary.total, summary.totalRows);

            // 全量+增量：本次 run（full 或 retry）成功且未取消 → 若全量数据已集齐，
            // 自动链一个覆盖「任务全部表」的增量（起点 = 全量基线快照 SCN）。
            // retry 补齐失败表后同样触发，避免只把重跑的表链进增量。
            if (success && !handle.isCancelled() && MigrateEngine.isOracle(src)
                    && MigrateTask.MODE_FULL_PLUS_INCR.equals(task.getSyncMode())) {
                maybeChainFullIncr(task);
            }
        } catch (Exception e) {
            logger.error("[Migrate] run={} 执行异常", runId, e);
            MigrateRun update = new MigrateRun();
            update.setId(runId);
            update.setStatus(MigrateRun.STATUS_FAILED);
            update.setErrorMsg(truncate(e.getMessage(), 1000));
            update.setEndTime(new Date());
            runMapper.updateById(update);
        } finally {
            runningHandles.remove(runId);
            // 兜底收敛：safeFinishTable 落库失败（如 admin 库连接异常）时异常被吞，
            // 失败表 status 会残留 RUNNING（run 已终态但表级进度仍显示"迁移中"）
            convergeUnfinishedTables(runId);
        }
    }

    // ============================================
    // 增量（LogMiner，正向 Oracle → MySQL）
    // ============================================

    /**
     * 增量起点（只认 run 级凭证，不信任 task.last_scn——旧版本会把失败 run 的快照
     * SCN 回写进任务水位形成脏数据，无成功全量的任务据此直接起增量会漏数据）：
     * 1. 基线：最近一次"数据集齐"的全量 run（SUCCESS，或 FAILED 但失败表被其后 SUCCESS
     *    retry 补齐——闪回重跑保证同一快照点，旧 retry 读当前态也兼容：从基线 SCN 起
     *    重放区间 DML，回读式按主键收敛）；
     *    CANCELED 不作基线（用户主动中断，表间数据新旧混杂）往前找更早 full run；无 → null。
     * 2. 续传：晚于该基线的最近一条增量 run（增量链成立）→ 取其 end_scn（已应用水位）。
     */
    private Long incrStartScn(MigrateTask task) {
        MigrateRun baseFull = fullBaseline(task);
        if (baseFull == null) {
            return null;
        }
        MigrateRun lastIncr = runMapper.selectOne(new LambdaQueryWrapper<MigrateRun>()
                .eq(MigrateRun::getTaskId, task.getId())
                .eq(MigrateRun::getMode, MigrateRun.MODE_INCR)
                .gt(MigrateRun::getId, baseFull.getId())
                .orderByDesc(MigrateRun::getId)
                .last("LIMIT 1"));
        if (lastIncr != null) {
            Long scn = lastIncr.getEndScn() != null ? lastIncr.getEndScn() : lastIncr.getStartScn();
            if (scn != null && scn > 0) {
                return scn;
            }
        }
        return baseFull.getStartScn();
    }

    /**
     * 全量基线：从最近往前找第一条"数据集齐"的 full run（start_scn 非空）。
     */
    private MigrateRun fullBaseline(MigrateTask task) {
        List<MigrateRun> fulls = runMapper.selectList(new LambdaQueryWrapper<MigrateRun>()
                .eq(MigrateRun::getTaskId, task.getId())
                .eq(MigrateRun::getMode, MigrateRun.MODE_FULL)
                .isNotNull(MigrateRun::getStartScn)
                .orderByDesc(MigrateRun::getId));
        for (MigrateRun f : fulls) {
            if (MigrateRun.STATUS_SUCCESS.equals(f.getStatus())) {
                return f;
            }
            if (MigrateRun.STATUS_FAILED.equals(f.getStatus()) && failedTablesCoveredByRetry(task.getId(), f)) {
                return f;
            }
            // CANCELED / FAILED 未补齐 → 往前找更早的 full run
        }
        return null;
    }

    /**
     * full run f 的失败表是否均被其后 SUCCESS 的 retry run 补齐（数据集齐）。
     */
    private boolean failedTablesCoveredByRetry(Long taskId, MigrateRun f) {
        List<MigrateTableResult> failed = tableResultMapper.selectList(new LambdaQueryWrapper<MigrateTableResult>()
                .eq(MigrateTableResult::getRunId, f.getId())
                .eq(MigrateTableResult::getStatus, MigrateTableResult.STATUS_FAILED));
        if (failed.isEmpty()) {
            // 无表级失败却 FAILED（异常中断等）：保守不作基线
            return false;
        }
        List<MigrateRun> retries = runMapper.selectList(new LambdaQueryWrapper<MigrateRun>()
                .eq(MigrateRun::getTaskId, taskId)
                .eq(MigrateRun::getMode, "retry")
                .eq(MigrateRun::getStatus, MigrateRun.STATUS_SUCCESS)
                .gt(MigrateRun::getId, f.getId())
                .select(MigrateRun::getId));
        if (retries.isEmpty()) {
            return false;
        }
        java.util.Set<Long> retryIds = new java.util.HashSet<>();
        for (MigrateRun r : retries) {
            retryIds.add(r.getId());
        }
        java.util.Set<String> covered = new java.util.HashSet<>();
        for (MigrateTableResult tr : tableResultMapper.selectList(new LambdaQueryWrapper<MigrateTableResult>()
                .in(MigrateTableResult::getRunId, retryIds)
                .eq(MigrateTableResult::getStatus, MigrateTableResult.STATUS_SUCCESS))) {
            if (tr.getSrcTable() != null) {
                covered.add(tr.getSrcTable().toUpperCase());
            }
        }
        for (MigrateTableResult t : failed) {
            if (t.getSrcTable() == null || !covered.contains(t.getSrcTable().toUpperCase())) {
                return false;
            }
        }
        return true;
    }

    /**
     * 全量数据已集齐时，自动链一个覆盖「任务全部表」的增量（起点=全量基线快照 SCN）。
     * 幂等：已有活跃（RUNNING）或可续传（PAUSED）的增量 run 时不再重复链。
     * full 全部成功、retry 补齐失败表后都会走到这里，因此增量始终覆盖任务全表。
     */
    private void maybeChainFullIncr(MigrateTask task) {
        // 1. 数据集齐：最近一条 SUCCESS 的 full run，或 FAILED 但失败表已被 retry 补齐
        MigrateRun baseline = fullBaseline(task);
        if (baseline == null || baseline.getStartScn() == null) {
            logger.info("[Migrate] 任务[{}]全量数据未集齐或基线 SCN 缺失，暂不链增量", task.getId());
            return;
        }
        // 2. 幂等：已有活跃/暂停的增量 run，避免重复链
        if (hasActiveOrPausedIncrRun(task.getId())) {
            logger.info("[Migrate] 任务[{}]已存在活跃/暂停的增量 run，跳过自动链增量", task.getId());
            return;
        }
        // 3. 链「任务全部表」的增量，起点 = 全量基线快照 SCN
        List<TableMapping> all = parseMappings(task.getTableMapping());
        if (all.isEmpty()) {
            logger.warn("[Migrate] 任务[{}]未配置表映射，未自动链增量", task.getId());
            return;
        }
        logger.info("[Migrate] 任务[{}]全量数据已集齐，自动链全表增量（起点 SCN={}，共 {} 表）",
                task.getId(), baseline.getStartScn(), all.size());
        launchIncrRun(task, all, baseline.getStartScn());
    }

    /**
     * 是否已存在活跃（RUNNING）或可续传（PAUSED）的增量 run。
     */
    private boolean hasActiveOrPausedIncrRun(Long taskId) {
        Integer cnt = runMapper.selectCount(new LambdaQueryWrapper<MigrateRun>()
                .eq(MigrateRun::getTaskId, taskId)
                .eq(MigrateRun::getMode, MigrateRun.MODE_INCR)
                .in(MigrateRun::getStatus, MigrateRun.STATUS_RUNNING, MigrateRun.STATUS_PAUSED));
        return cnt != null && cnt > 0;
    }

    /**
     * 建增量 run 并启动尾随。增量为全表流式（计数落 run 级）；
     * 同时为每表建表级记录（状态=增量同步中 + 起始SCN），支撑表级进度明细。
     */
    private Long launchIncrRun(MigrateTask task, List<TableMapping> mappings, long startScn) {
        MigrateRun run = new MigrateRun();
        run.setTaskId(task.getId());
        run.setMode(MigrateRun.MODE_INCR);
        run.setStatus(MigrateRun.STATUS_RUNNING);
        run.setStartScn(startScn);
        run.setEndScn(startScn);
        run.setTotalTables(mappings.size());
        run.setDoneTables(0);
        run.setSuccessTables(0);
        run.setFailedTables(0);
        run.setTotalRows(0L);
        run.setInsertedRows(0L);
        run.setUpdatedRows(0L);
        run.setDeletedRows(0L);
        run.setStartTime(new Date());
        runMapper.insert(run);

        // 表级记录（增量同步中 + 起始SCN）
        for (TableMapping m : mappings) {
            MigrateTableResult tr = new MigrateTableResult();
            tr.setRunId(run.getId());
            tr.setSrcTable(m.getSrcTable());
            tr.setTgtTable(m.getTgtTable());
            tr.setPkColumns(m.getPkColumns());
            tr.setStatus(MigrateTableResult.STATUS_RUNNING);
            tr.setStartScn(startScn);
            tr.setTotalRows(0L);
            tr.setDoneRows(0L);
            tableResultMapper.insert(tr);
        }

        final MigrateConfig cfg = parseConfig(task.getMigrateConfig());
        final JobDatasource srcRef = requireDatasource(task.getSrcDsId());
        final JobDatasource tgtRef = requireDatasource(task.getTgtDsId());
        final List<TableMapping> mappingsRef = mappings;
        MigrateEngine.RunHandle handle = new MigrateEngine.RunHandle();
        runningHandles.put(run.getId(), handle);
        runExecutor.submit(() -> doIncrRun(run.getId(), task, cfg, srcRef, tgtRef, mappingsRef, handle, startScn));
        logger.info("[Migrate] 任务[{}]启动增量 run={}，起点 SCN={}，共 {} 表",
                task.getId(), run.getId(), startScn, mappings.size());
        return run.getId();
    }

    /**
     * 增量尾随执行：常驻直到取消（CANCELED）或异常（FAILED）。水位节流回写 task.last_scn。
     */
    private void doIncrRun(Long runId, MigrateTask task, MigrateConfig cfg,
                           JobDatasource src, JobDatasource tgt, List<TableMapping> mappings,
                           MigrateEngine.RunHandle handle, long startScn) {
        OracleLogMinerTail.TailSink sink = new OracleLogMinerTail.TailSink() {
            @Override
            public void onWatermark(long scn) {
                MigrateRun u = new MigrateRun();
                u.setId(runId);
                u.setEndScn(scn);
                runMapper.updateById(u);
                MigrateTask tu = new MigrateTask();
                tu.setId(task.getId());
                tu.setLastScn(scn);
                taskMapper.updateById(tu);
            }

            @Override
            public void onCounts(long ins, long upd, long dels) {
                MigrateRun u = new MigrateRun();
                u.setId(runId);
                u.setInsertedRows(ins);
                u.setUpdatedRows(upd);
                u.setDeletedRows(dels);
                runMapper.updateById(u);
            }

            @Override
            public void onTableStat(String table, long ins, long upd, long dels) {
                try {
                    UpdateWrapper<MigrateTableResult> uw = new UpdateWrapper<>();
                    uw.eq("run_id", runId).eq("src_table", table);
                    uw.set("done_rows", ins + upd + dels);
                    uw.set("status", MigrateTableResult.STATUS_RUNNING);
                    tableResultMapper.update(null, uw);
                } catch (Exception e) {
                    logger.warn("[Migrate] 表级进度落库失败 run={} table={}: {}", runId, table, e.getMessage());
                }
            }

            @Override
            public void onLog(String msg) {
                logger.warn("[Migrate][Incr] run={} {}", runId, msg);
            }
        };
        OracleLogMinerTail tail = new OracleLogMinerTail(src, tgt,
                task.getSrcSchema(), task.getTgtSchema(), mappings, cfg, handle, sink);
        OracleLogMinerTail.TailResult r = tail.tail(startScn);
        // 终态收敛 + 最后水位强制落库：暂停（PAUSED，断点续传）/ 终止（STOPPED，任务禁再启动）/ 失败
        String finalStatus;
        if (handle.isTerminated()) {
            finalStatus = MigrateRun.STATUS_STOPPED;
        } else if ("CANCELED".equals(r.status)) {
            finalStatus = MigrateRun.STATUS_PAUSED;
        } else {
            finalStatus = MigrateRun.STATUS_FAILED;
        }
        MigrateRun u = new MigrateRun();
        u.setId(runId);
        u.setStatus(finalStatus);
        u.setErrorMsg(truncate(r.errorMsg, 1000));
        u.setEndTime(new Date());
        u.setEndScn(r.lastScn);
        u.setInsertedRows(r.ins);
        u.setUpdatedRows(r.upd);
        u.setDeletedRows(r.dels);
        runMapper.updateById(u);
        MigrateTask tu = new MigrateTask();
        tu.setId(task.getId());
        tu.setLastScn(r.lastScn);
        taskMapper.updateById(tu);
        // 表级终态收敛：失败表 FAILED + 错误；其余增量同步中的表 → PAUSED
        UpdateWrapper<MigrateTableResult> tuw = new UpdateWrapper<>();
        tuw.eq("run_id", runId).eq("status", MigrateTableResult.STATUS_RUNNING);
        tuw.set("status", MigrateRun.STATUS_PAUSED);
        tableResultMapper.update(null, tuw);
        if (MigrateRun.STATUS_FAILED.equals(finalStatus) && r.failedTable != null) {
            UpdateWrapper<MigrateTableResult> fuw = new UpdateWrapper<>();
            fuw.eq("run_id", runId).eq("src_table", r.failedTable);
            fuw.set("status", MigrateTableResult.STATUS_FAILED);
            fuw.set("error_msg", truncate(r.errorMsg, 1000));
            tableResultMapper.update(null, fuw);
        }
        runningHandles.remove(runId);
        logger.info("[Migrate] 增量 run={} 结束：status={}，SCN {}，ins={} upd={} del={} skip={}",
                runId, finalStatus, r.lastScn, r.ins, r.upd, r.dels, r.skipped);
    }

    @Override
    public Boolean cancelRun(Long runId) {
        MigrateEngine.RunHandle handle = runningHandles.get(runId);
        if (handle == null) {
            throw new IllegalArgumentException("该执行不在运行中，无法取消");
        }
        MigrateRun run = runMapper.selectById(runId);
        boolean incr = run != null && MigrateRun.MODE_INCR.equals(run.getMode());
        handle.cancel();
        logger.info("[Migrate] run={} 发起{}（终态由执行线程收敛为 {}）",
                runId, incr ? "暂停" : "取消", incr ? "PAUSED" : "CANCELED");
        return true;
    }

    @Override
    public Boolean terminateRun(Long runId) {
        MigrateRun run = runMapper.selectById(runId);
        if (run == null) {
            throw new IllegalArgumentException("执行记录不存在，id=" + runId);
        }
        if (!MigrateRun.MODE_INCR.equals(run.getMode())) {
            throw new IllegalArgumentException("仅增量执行支持终止（全量执行请用取消）");
        }
        if (!MigrateRun.STATUS_RUNNING.equals(run.getStatus())
                && !MigrateRun.STATUS_PAUSED.equals(run.getStatus())) {
            throw new IllegalArgumentException("仅执行中/已暂停的增量可终止，当前状态：" + run.getStatus());
        }
        if (MigrateRun.STATUS_RUNNING.equals(run.getStatus())) {
            MigrateEngine.RunHandle handle = runningHandles.get(runId);
            if (handle == null) {
                throw new IllegalArgumentException("该执行不在运行中，无法终止");
            }
            handle.terminate();
        } else {
            // PAUSED（执行线程已结束）：直接置终态；SCN 保留展示
            MigrateRun u = new MigrateRun();
            u.setId(runId);
            u.setStatus(MigrateRun.STATUS_STOPPED);
            u.setEndTime(new Date());
            runMapper.updateById(u);
        }
        // 任务置终止标记（禁止再启动）；last_scn 不清（终止后仍展示已应用到的 SCN）
        MigrateTask tu = new MigrateTask();
        tu.setId(run.getTaskId());
        tu.setTerminated(1);
        taskMapper.updateById(tu);
        logger.info("[Migrate] run={} 已终止（任务[{}]禁止再启动，水位 SCN 保留展示）", runId, run.getTaskId());
        return true;
    }

    @Override
    public IPage<MigrateRun> runPage(Long taskId, int pageNum, int pageSize) {
        Page<MigrateRun> page = new Page<>(pageNum, pageSize);
        LambdaQueryWrapper<MigrateRun> qw = new LambdaQueryWrapper<>();
        if (taskId != null) {
            qw.eq(MigrateRun::getTaskId, taskId);
        }
        qw.orderByDesc(MigrateRun::getId);
        return runMapper.selectPage(page, qw);
    }

    @Override
    public MigrateRun runProgress(Long runId) {
        MigrateRun run = runMapper.selectById(runId);
        if (run == null) {
            throw new IllegalArgumentException("执行记录不存在，id=" + runId);
        }
        return run;
    }

    @Override
    public IPage<MigrateTableResult> tableResults(Long runId, int pageNum, int pageSize, String status) {
        Page<MigrateTableResult> page = new Page<>(pageNum, pageSize);
        LambdaQueryWrapper<MigrateTableResult> qw = new LambdaQueryWrapper<>();
        qw.eq(MigrateTableResult::getRunId, runId);
        if (status != null && !status.trim().isEmpty()) {
            qw.eq(MigrateTableResult::getStatus, status.trim());
        }
        // 活跃优先：正在跑的表排在最前（RUNNING→FAILED→PENDING→其余），同级按 id，保证迁移中第一页即当前进度
        qw.last("ORDER BY CASE status WHEN 'RUNNING' THEN 0 WHEN 'FAILED' THEN 1 WHEN 'PENDING' THEN 2 ELSE 3 END, id");
        return tableResultMapper.selectPage(page, qw);
    }

    // ============================================
    // 内部
    // ============================================

    private void safeUpdateProgress(Long runId, String srcTable, long totalRows, long doneRows) {
        try {
            UpdateWrapper<MigrateTableResult> uw = new UpdateWrapper<>();
            uw.eq("run_id", runId).eq("src_table", srcTable);
            uw.set("total_rows", totalRows);
            uw.set("done_rows", doneRows);
            uw.set("status", MigrateTableResult.STATUS_RUNNING);
            tableResultMapper.update(null, uw);
        } catch (Exception e) {
            logger.warn("[Migrate] 进度落库失败 run={} table={}: {}", runId, srcTable, e.getMessage());
        }
    }

    private void safeFinishTable(Long runId, String srcTable, boolean success,
                                 long doneRows, String error, long costMs) {
        try {
            UpdateWrapper<MigrateTableResult> uw = new UpdateWrapper<>();
            uw.eq("run_id", runId).eq("src_table", srcTable);
            uw.set("status", success ? MigrateTableResult.STATUS_SUCCESS : MigrateTableResult.STATUS_FAILED);
            uw.set("done_rows", doneRows);
            uw.set("cost_ms", costMs);
            if (error != null) {
                uw.set("error_msg", truncate(error, 2000));
            }
            tableResultMapper.update(null, uw);

            // run 汇总原子自增
            UpdateWrapper<MigrateRun> ru = new UpdateWrapper<>();
            ru.eq("id", runId);
            ru.setSql("done_tables = done_tables + 1");
            ru.setSql(success
                    ? "success_tables = success_tables + 1"
                    : "failed_tables = failed_tables + 1");
            ru.setSql("total_rows = total_rows + " + Math.max(0, doneRows));
            runMapper.update(null, ru);
        } catch (Exception e) {
            logger.warn("[Migrate] 表级结果落库失败 run={} table={}: {}", runId, srcTable, e.getMessage());
        }
    }

    /**
     * run 结束兜底收敛：safeFinishTable 更新表状态失败时异常被吞，失败表会残留
     * RUNNING（run 已终态但表级进度仍显示"迁移中"）。run 终态确定后，统一把本 run
     * 下仍处于 PENDING/RUNNING 的表置为 FAILED，保证表级进度与 run 状态一致。
     */
    private void convergeUnfinishedTables(Long runId) {
        try {
            UpdateWrapper<MigrateTableResult> uw = new UpdateWrapper<>();
            uw.eq("run_id", runId)
              .in("status", Arrays.asList(
                      MigrateTableResult.STATUS_PENDING, MigrateTableResult.STATUS_RUNNING));
            uw.set("status", MigrateTableResult.STATUS_FAILED);
            uw.set("error_msg", "执行中断，未收敛终态");
            int n = tableResultMapper.update(null, uw);
            if (n > 0) {
                logger.warn("[Migrate] run={} 结束，收敛残留 PENDING/RUNNING 表记录 {} 条", runId, n);
            }
        } catch (Exception e) {
            logger.warn("[Migrate] run={} 收敛表状态失败: {}", runId, e.getMessage());
        }
    }

    private void ensureNotRunning(Long taskId) {
        LambdaQueryWrapper<MigrateRun> qw = new LambdaQueryWrapper<>();
        qw.eq(MigrateRun::getTaskId, taskId).eq(MigrateRun::getStatus, MigrateRun.STATUS_RUNNING);
        Integer running = runMapper.selectCount(qw);
        if (running != null && running > 0) {
            throw new IllegalArgumentException("该任务有正在执行的迁移，请等待完成或取消后再操作");
        }
    }

    private void ensureNotTerminated(MigrateTask task) {
        if (task.getTerminated() != null && task.getTerminated() == 1) {
            throw new IllegalArgumentException("该任务已终止（不允许再启动）；增量已应用到的 SCN："
                    + (task.getLastScn() == null ? "-" : task.getLastScn()));
        }
    }

    private void validateTaskReq(MigrateTaskSaveReq req) {
        if (req.getTaskName() == null || req.getTaskName().trim().isEmpty()) {
            throw new IllegalArgumentException("任务名不能为空");
        }
        if (req.getSrcDsId() == null || req.getTgtDsId() == null) {
            throw new IllegalArgumentException("源/目标数据源必选");
        }
        if (req.getSrcSchema() == null || req.getSrcSchema().trim().isEmpty()
                || req.getTgtSchema() == null || req.getTgtSchema().trim().isEmpty()) {
            throw new IllegalArgumentException("源 schema/database 与目标 schema/database 必选");
        }
        JobDatasource src = requireDatasource(req.getSrcDsId());
        JobDatasource tgt = requireDatasource(req.getTgtDsId());
        if (MigrateEngine.isOracle(src) == MigrateEngine.isOracle(tgt)) {
            throw new IllegalArgumentException("源/目标数据源必须一端为 Oracle、一端为 MySQL");
        }
        if (req.getTableMappings() == null || req.getTableMappings().isEmpty()) {
            throw new IllegalArgumentException("至少配置一张表的映射");
        }
        for (TableMapping m : req.getTableMappings()) {
            if (m.getSrcTable() == null || m.getSrcTable().trim().isEmpty()
                    || m.getTgtTable() == null || m.getTgtTable().trim().isEmpty()) {
                throw new IllegalArgumentException("表映射的源表/目标表不能为空");
            }
        }
        String mode = req.getSyncMode();
        if (mode != null && !MigrateTask.MODE_FULL.equals(mode)
                && !MigrateTask.MODE_INCREMENTAL.equals(mode) && !MigrateTask.MODE_FULL_PLUS_INCR.equals(mode)) {
            throw new IllegalArgumentException("syncMode 非法: " + mode);
        }
        String readMode = req.getReadMode();
        if (readMode != null && !MigrateTask.READ_SNAPSHOT.equals(readMode)
                && !MigrateTask.READ_NORMAL.equals(readMode)) {
            throw new IllegalArgumentException("readMode 非法: " + readMode);
        }
        // 全量+增量强制快照读（一期保存时校验，二期联动生效）
        if (MigrateTask.MODE_FULL_PLUS_INCR.equals(mode)
                && readMode != null && !MigrateTask.READ_SNAPSHOT.equals(readMode)) {
            throw new IllegalArgumentException("全量+增量模式必须使用一致性快照读（SNAPSHOT）");
        }
    }

    private void copyTask(MigrateTaskSaveReq req, MigrateTask t) {
        t.setTaskName(req.getTaskName().trim());
        t.setSrcDsId(req.getSrcDsId());
        t.setSrcSchema(req.getSrcSchema().trim());
        t.setTgtDsId(req.getTgtDsId());
        t.setTgtSchema(req.getTgtSchema().trim());
        t.setTableMapping(JSON.toJSONString(req.getTableMappings()));
        t.setSyncMode(req.getSyncMode() == null ? MigrateTask.MODE_FULL : req.getSyncMode());
        t.setReadMode(req.getReadMode() == null ? MigrateTask.READ_SNAPSHOT : req.getReadMode());
        MigrateConfig cfg = req.getMigrateConfig() != null ? req.getMigrateConfig() : new MigrateConfig();
        t.setMigrateConfig(JSON.toJSONString(cfg));
    }

    private List<TableMapping> parseMappings(String json) {
        List<TableMapping> mappings = json == null ? null
                : JSON.parseArray(json, TableMapping.class);
        return mappings == null ? new ArrayList<>() : mappings;
    }

    private MigrateConfig parseConfig(String json) {
        MigrateConfig cfg = json == null ? null
                : JSON.parseObject(json, MigrateConfig.class);
        return cfg == null ? new MigrateConfig() : cfg;
    }

    private JobDatasource requireDatasource(Long id) {
        JobDatasource ds = jobDatasourceMapper.selectById(id);
        if (ds == null) {
            throw new IllegalArgumentException("数据源不存在，id=" + id);
        }
        return ds;
    }

    private String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() > max ? s.substring(0, max) : s;
    }
}
