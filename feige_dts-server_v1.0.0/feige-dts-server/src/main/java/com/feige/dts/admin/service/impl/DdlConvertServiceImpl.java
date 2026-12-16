package com.feige.dts.admin.service.impl;

import com.alibaba.fastjson.JSON;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.feige.dts.admin.dto.ColumnMeta;
import com.feige.dts.admin.dto.ConvertOptions;
import com.feige.dts.admin.dto.DdlConvertReq;
import com.feige.dts.admin.dto.DdlExecuteReq;
import com.feige.dts.admin.dto.DdlPreviewItem;
import com.feige.dts.admin.dto.ExecTableResult;
import com.feige.dts.admin.dto.PrecheckItem;
import com.feige.dts.admin.dto.PrecheckResult;
import com.feige.dts.admin.dto.PreviewResult;
import com.feige.dts.admin.dto.TableMeta;
import com.feige.dts.admin.entity.DdlConvertLog;
import com.feige.dts.admin.entity.JobDatasource;
import com.feige.dts.admin.mapper.DdlConvertLogMapper;
import com.feige.dts.admin.service.DdlConvertService;
import com.feige.dts.admin.service.JobDatasourceService;
import com.feige.dts.admin.tool.ddl.AutoPkFiller;
import com.feige.dts.admin.tool.ddl.MigrationPrechecker;
import com.feige.dts.admin.tool.ddl.MysqlTargetExecutor;
import com.feige.dts.admin.tool.ddl.OracleMetaFetcher;
import com.feige.dts.admin.tool.ddl.OracleToMysqlDdlBuilder;
import com.feige.dts.admin.tool.ddl.RowSizeGuard;
import com.feige.dts.admin.tool.ddl.TypeMapper;
import com.feige.dts.admin.tool.ddl.ai.DdlAiEnhancer;
import com.feige.dts.admin.util.JdbcConstants;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * DDL 转换服务实现
 *
 * @ClassName DdlConvertServiceImpl
 * @Version 2.1.2
 */
@Service
public class DdlConvertServiceImpl implements DdlConvertService {

    private static final Logger logger = LoggerFactory.getLogger(DdlConvertServiceImpl.class);

    private static final int PAGE_SIZE = 50;

    /**
     * 元数据短缓存：预检与预览是两个独立请求，避免整 schema 场景下重复抓取
     */
    private final Cache<String, List<TableMeta>> metaCache = CacheBuilder.newBuilder()
            .maximumSize(50)
            .expireAfterWrite(10, TimeUnit.MINUTES)
            .build();

    /**
     * 预览结果缓存，供翻页与下载取用
     */
    private final Cache<String, CachedPreview> previewCache = CacheBuilder.newBuilder()
            .maximumSize(20)
            .expireAfterWrite(30, TimeUnit.MINUTES)
            .build();

    /**
     * 预览缓存条目：结果列表 + 下载 SQL 文件头所需的上下文
     */
    private static class CachedPreview {
        private final List<DdlPreviewItem> items;
        private final String srcSchema;
        private final String tgtDatabase;
        private final String generatedAt;

        private CachedPreview(List<DdlPreviewItem> items, String srcSchema,
                              String tgtDatabase, String generatedAt) {
            this.items = items;
            this.srcSchema = srcSchema;
            this.tgtDatabase = tgtDatabase;
            this.generatedAt = generatedAt;
        }
    }

    /**
     * 执行计划：可执行表 + 跳过表（无主键 / 预检阻断，不自动建表）
     */
    private static class ExecPlan {
        private final List<TableMeta> toExec = Lists.newArrayList();
        private final List<ExecTableResult> skipped = Lists.newArrayList();
    }

    @Autowired
    private JobDatasourceService jobDatasourceService;

    @Autowired
    private DdlAiEnhancer aiEnhancer;

    @Autowired
    private DdlConvertLogMapper ddlConvertLogMapper;

    @Override
    public List<String> getSchemas(Long srcDsId) {
        JobDatasource ds = requireDatasource(srcDsId, JdbcConstants.ORACLE);
        return new OracleMetaFetcher(ds).getSchemas();
    }

    @Override
    public List<String> getTables(Long srcDsId, String schema) {
        requireSchema(schema);
        JobDatasource ds = requireDatasource(srcDsId, JdbcConstants.ORACLE);
        return new OracleMetaFetcher(ds).getTables(schema);
    }

    @Override
    public List<String> getDatabases(Long tgtDsId) {
        JobDatasource ds = requireDatasource(tgtDsId, JdbcConstants.MYSQL);
        return new MysqlTargetExecutor(ds).getDatabases();
    }

    @Override
    public PrecheckResult precheck(DdlConvertReq req) {
        ConvertOptions opt = options(req);
        JobDatasource src = requireDatasource(req.getSrcDsId(), JdbcConstants.ORACLE);
        requireSchema(req.getSrcSchema());

        List<TableMeta> metas = loadMetas(src, req);
        mapTypes(metas, opt);

        MysqlTargetExecutor executor = null;
        if (req.getTgtDsId() != null && StringUtils.isNotBlank(req.getTgtDatabase())) {
            JobDatasource tgt = requireDatasource(req.getTgtDsId(), JdbcConstants.MYSQL);
            executor = new MysqlTargetExecutor(tgt);
        }
        return new MigrationPrechecker().check(metas, executor, req.getTgtDatabase(), opt);
    }

    @Override
    public PreviewResult preview(DdlConvertReq req) {
        ConvertOptions opt = options(req);
        JobDatasource src = requireDatasource(req.getSrcDsId(), JdbcConstants.ORACLE);
        requireSchema(req.getSrcSchema());

        List<TableMeta> metas = loadMetas(src, req);
        mapTypes(metas, opt);

        // 1. 规则引擎先产出全部 DDL，保证 AI 不可用时也有结果
        for (TableMeta meta : metas) {
            OracleToMysqlDdlBuilder.buildSrc(meta);
            OracleToMysqlDdlBuilder.build(meta, opt, req.getTgtDatabase());
        }
        // 2. AI 转换：全量模式（aiForAll）下转换全部表，补充模式只处理规则覆盖不到的表
        int aiConverted = aiEnhancer.enhance(metas, opt, req.getTgtDatabase());
        logger.info("[DdlConvert] 预览完成，共 {} 张表，其中 AI 转换 {} 张", metas.size(), aiConverted);

        // 3. 无主键表生成"补自增主键版"DDL（独立副本构建，不影响原样转换结果）
        for (TableMeta meta : metas) {
            AutoPkFiller.fill(meta, opt, req.getTgtDatabase());
        }

        // 4. 复用预检逻辑计算状态（不查目标端，避免二次连接）
        PrecheckResult precheckResult = new MigrationPrechecker().check(metas, null, null, opt);
        Map<String, String> levelMap = Maps.newHashMap();
        for (PrecheckItem item : precheckResult.getItems()) {
            levelMap.put(item.getTableName(), item.getLevel());
        }

        List<DdlPreviewItem> res = new ArrayList<>(metas.size());
        for (TableMeta meta : metas) {
            DdlPreviewItem item = new DdlPreviewItem();
            item.setTableName(meta.getName());
            item.setTableComment(meta.getComment());
            item.setSrcDdl(meta.getSrcDdl());
            item.setDstDdl(meta.getDstDdl());
            item.setHasPrimaryKey(meta.hasPrimaryKey());
            item.setPrimaryKeys(meta.getPrimaryKeys());
            item.setDstDdlWithPk(meta.getDstDdlWithPk());
            item.setAutoPkColumn(meta.getAutoPkColumn());
            item.setWarnings(meta.getWarnings());
            item.setAiUsed(meta.isAiUsed());
            item.setStatus(levelMap.getOrDefault(meta.getName(), PrecheckItem.LEVEL_PASS));
            res.add(item);
        }

        String taskId = UUID.randomUUID().toString().replace("-", StringUtils.EMPTY);
        previewCache.put(taskId, new CachedPreview(res, req.getSrcSchema(), req.getTgtDatabase(),
                LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))));

        // 记录一次 DDL 转换（供仪表盘统计转换次数）
        DdlConvertLog convertLog = new DdlConvertLog();
        convertLog.setTaskId(taskId);
        convertLog.setSrcDsId(req.getSrcDsId());
        convertLog.setSrcSchema(req.getSrcSchema());
        convertLog.setTgtDsId(req.getTgtDsId());
        convertLog.setTgtDatabase(req.getTgtDatabase());
        convertLog.setTableCount(res.size());
        convertLog.setCreateTime(new Date());
        ddlConvertLogMapper.insert(convertLog);

        List<String> noPkTables = res.stream()
                .filter(p -> !p.isHasPrimaryKey())
                .map(DdlPreviewItem::getTableName)
                .collect(Collectors.toList());

        PreviewResult result = new PreviewResult();
        result.setTaskId(taskId);
        result.setTotal(res.size());
        result.setAiConverted(aiConverted);
        result.setNoPkTableCount(noPkTables.size());
        result.setNoPkTables(noPkTables);
        result.setPage(1);
        result.setSize(PAGE_SIZE);
        result.setItems(pageOf(res, 1, PAGE_SIZE));
        return result;
    }

    @Override
    public List<DdlPreviewItem> previewPage(String taskId, int page, int size) {
        if (StringUtils.isBlank(taskId)) {
            return Lists.newArrayList();
        }
        CachedPreview entry = previewCache.getIfPresent(taskId);
        if (entry == null) {
            return Lists.newArrayList();
        }
        return pageOf(entry.items, page <= 0 ? 1 : page, size <= 0 ? PAGE_SIZE : size);
    }

    private List<DdlPreviewItem> pageOf(List<DdlPreviewItem> all, int page, int size) {
        int from = (page - 1) * size;
        if (from >= all.size()) {
            return Lists.newArrayList();
        }
        int to = Math.min(from + size, all.size());
        return new ArrayList<>(all.subList(from, to));
    }

    @Override
    public List<ExecTableResult> execute(DdlExecuteReq req) {
        ConvertOptions opt = req.getOptions() == null ? new ConvertOptions() : req.getOptions();
        if (StringUtils.isBlank(req.getTgtDatabase())) {
            throw new IllegalArgumentException("目标库不能为空");
        }
        JobDatasource tgt = requireDatasource(req.getTgtDsId(), JdbcConstants.MYSQL);

        ExecPlan plan = buildExecPlan(req);
        if (plan.toExec.isEmpty() && plan.skipped.isEmpty()) {
            throw new IllegalArgumentException("没有可执行的建表语句");
        }
        List<ExecTableResult> results = Lists.newArrayList();
        if (!plan.toExec.isEmpty()) {
            results.addAll(new MysqlTargetExecutor(tgt).execute(req.getTgtDatabase(), plan.toExec, opt));
        }
        // 无主键 / 预检阻断的表不自动建表，在结果里如实体现为跳过
        results.addAll(plan.skipped);
        return results;
    }

    /**
     * 以服务端缓存的完整预览结果为准组装执行计划，请求体只提供用户编辑过的覆盖项，
     * 避免前端翻页时需要回传全部 DDL。
     * 无主键 / 预检阻断的表不自动建表，进入 skipped 由执行结果如实体现。
     */
    private ExecPlan buildExecPlan(DdlExecuteReq req) {
        ExecPlan plan = new ExecPlan();
        if (StringUtils.isNotBlank(req.getTaskId())) {
            CachedPreview entry = previewCache.getIfPresent(req.getTaskId());
            if (entry != null && !entry.items.isEmpty()) {
                Map<String, String> overrides = Maps.newHashMap();
                if (req.getItems() != null) {
                    for (DdlExecuteReq.Item item : req.getItems()) {
                        if (item != null && StringUtils.isNotBlank(item.getTableName())
                                && StringUtils.isNotBlank(item.getDdl())) {
                            overrides.put(item.getTableName(), item.getDdl());
                        }
                    }
                }
                Set<String> useAutoPk = req.getUseAutoPkTables() == null
                        ? new java.util.HashSet<String>() : new java.util.HashSet<>(req.getUseAutoPkTables());
                // 界面修改过的补主键版 DDL：勾选自动主键时优先使用
                Map<String, String> autoPkOverrides = Maps.newHashMap();
                if (req.getAutoPkItems() != null) {
                    for (DdlExecuteReq.Item item : req.getAutoPkItems()) {
                        if (item != null && StringUtils.isNotBlank(item.getTableName())
                                && StringUtils.isNotBlank(item.getDdl())) {
                            autoPkOverrides.put(item.getTableName(), item.getDdl());
                        }
                    }
                }
                for (DdlPreviewItem p : entry.items) {
                    if (PrecheckItem.LEVEL_BLOCK.equals(p.getStatus())) {
                        plan.skipped.add(ExecTableResult.skip(p.getTableName(),
                                "预检阻断，未自动建表，请检查该表字段读取"));
                        continue;
                    }
                    if (!p.isHasPrimaryKey()) {
                        TableMeta meta = new TableMeta();
                        meta.setName(p.getTableName());
                        if (useAutoPk.contains(p.getTableName())) {
                            // 勾选自动主键：界面修改过的补主键版优先，其次自动生成版，均无则回退正常版
                            String autoPkOverride = autoPkOverrides.get(p.getTableName());
                            String ddl = StringUtils.isNotBlank(autoPkOverride) ? autoPkOverride : p.getDstDdlWithPk();
                            if (StringUtils.isBlank(ddl)) {
                                String override = overrides.get(p.getTableName());
                                ddl = StringUtils.isNotBlank(override) ? override : p.getDstDdl();
                            }
                            meta.setDstDdl(ddl);
                        } else {
                            // 未勾选自动主键：直接用正常转换版建表（界面修改过的优先），不再跳过
                            String override = overrides.get(p.getTableName());
                            meta.setDstDdl(StringUtils.isNotBlank(override) ? override : p.getDstDdl());
                        }
                        plan.toExec.add(meta);
                        continue;
                    }
                    TableMeta meta = new TableMeta();
                    meta.setName(p.getTableName());
                    String override = overrides.get(p.getTableName());
                    meta.setDstDdl(StringUtils.isNotBlank(override) ? override : p.getDstDdl());
                    plan.toExec.add(meta);
                }
                return plan;
            }
        }
        // 无 taskId 或缓存已过期时，直接用请求体
        if (req.getItems() != null) {
            for (DdlExecuteReq.Item item : req.getItems()) {
                if (item == null || StringUtils.isBlank(item.getDdl())) {
                    continue;
                }
                TableMeta meta = new TableMeta();
                meta.setName(item.getTableName());
                meta.setDstDdl(item.getDdl());
                plan.toExec.add(meta);
            }
        }
        return plan;
    }

    @Override
    public String buildSqlText(String taskId, String type) {
        if (StringUtils.isBlank(taskId)) {
            throw new IllegalArgumentException("taskId 不能为空");
        }
        boolean autoPk = "autopk".equalsIgnoreCase(type);
        CachedPreview entry = previewCache.getIfPresent(taskId);
        if (entry == null || entry.items.isEmpty()) {
            throw new IllegalArgumentException("预览结果已过期或不存在，请重新生成 DDL");
        }
        List<DdlPreviewItem> selected = entry.items.stream()
                .filter(p -> autoPk != p.isHasPrimaryKey())
                .collect(Collectors.toList());
        int otherCount = entry.items.size() - selected.size();
        int noPkCount = 0;
        for (DdlPreviewItem item : entry.items) {
            if (!item.isHasPrimaryKey()) {
                noPkCount++;
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append("-- ==============================================================\n");
        sb.append("-- Feige DTS DDL 转换导出\n");
        sb.append(autoPk
                ? "-- 文件类型    : 无主键表·自动自增主键版（可直接执行建表）\n"
                : "-- 文件类型    : 有主键表·正常转换版\n");
        sb.append("-- 源端 Schema : ").append(StringUtils.defaultString(entry.srcSchema)).append('\n');
        sb.append("-- 目标库      : ").append(StringUtils.defaultString(entry.tgtDatabase)).append('\n');
        sb.append("-- 生成时间    : ").append(StringUtils.defaultString(entry.generatedAt)).append('\n');
        sb.append("-- 共 ").append(entry.items.size()).append(" 张表，其中 ").append(noPkCount).append(" 张无主键\n");
        if (autoPk) {
            sb.append("-- 本文件为其中 ").append(selected.size()).append(" 张无主键表的补自增主键版（可直接执行建表）\n");
        }
        if (otherCount > 0) {
            sb.append("-- 其余 ").append(otherCount).append(" 张")
                    .append(autoPk ? "有主键表见正常转换版文件" : "无主键表见自动自增主键版文件").append('\n');
        }
        sb.append("-- ==============================================================\n\n");
        if (selected.isEmpty()) {
            sb.append(autoPk ? "-- （没有无主键表，无需本文件）\n" : "-- （没有有主键表）\n");
            return sb.toString();
        }
        for (DdlPreviewItem item : selected) {
            sb.append("-- --------------------------------------------------------------\n");
            if (item.isHasPrimaryKey()) {
                sb.append("-- 表 ").append(item.getTableName());
                if (!item.getPrimaryKeys().isEmpty()) {
                    sb.append("（主键: ").append(String.join(",", item.getPrimaryKeys())).append("）");
                }
                sb.append('\n');
            } else {
                sb.append("-- [无主键] 表 ").append(item.getTableName())
                        .append("（已自动补充自增主键 ").append(StringUtils.defaultString(item.getAutoPkColumn())).append("）\n");
            }
            for (String w : item.getWarnings()) {
                sb.append("-- 注意: ").append(w).append('\n');
            }
            sb.append("-- --------------------------------------------------------------\n");
            String ddl = StringUtils.trimToEmpty(autoPk ? item.getDstDdlWithPk() : item.getDstDdl());
            if (ddl.isEmpty()) {
                sb.append("-- （该表未生成 DDL）\n\n");
            } else {
                sb.append(ddl);
                if (!ddl.endsWith(";")) {
                    sb.append(';');
                }
                sb.append("\n\n");
            }
        }
        return sb.toString();
    }

    private List<TableMeta> loadMetas(JobDatasource src, DdlConvertReq req) {
        ConvertOptions opt = options(req);
        OracleMetaFetcher fetcher = new OracleMetaFetcher(src);
        List<String> tables = resolveTables(fetcher, req.getTables(), req.getSrcSchema(), opt);
        if (tables.isEmpty()) {
            return Lists.newArrayList();
        }
        String key = req.getSrcDsId() + "|" + req.getSrcSchema() + "|" + tables.hashCode();
        try {
            List<TableMeta> cached = metaCache.get(key,
                    () -> new OracleMetaFetcher(src).fetch(req.getSrcSchema(), tables));
            return snapshot(cached);
        } catch (ExecutionException e) {
            logger.warn("[DdlConvert] 元数据缓存读取失败，直接抓取: {}", e.getMessage());
            return new OracleMetaFetcher(src).fetch(req.getSrcSchema(), tables);
        }
    }

    private void mapTypes(List<TableMeta> metas, ConvertOptions opt) {
        for (TableMeta meta : metas) {
            for (ColumnMeta col : meta.getColumns()) {
                TypeMapper.map(col);
            }
            // 全表 varchar/char 字节预算超 65535 时按需降级最长列为 text，防建表 1118
            RowSizeGuard.enforce(meta, opt.getCharset());
        }
    }

    private List<String> resolveTables(OracleMetaFetcher fetcher, List<String> tables,
                                       String schema, ConvertOptions opt) {
        List<String> all;
        if (opt.isAllTables()) {
            // 整库模式：先取全量表，再套用前缀/排除过滤
            all = new ArrayList<>(fetcher.getTables(schema));
        } else {
            // 指定表模式：未选表就是没有表，绝不退化成整库
            all = tables == null ? new ArrayList<String>() : new ArrayList<>(tables);
        }
        if (StringUtils.isNotBlank(opt.getTablePrefix())) {
            List<String> prefixes = Arrays.stream(opt.getTablePrefix().split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .map(s -> s.toUpperCase(Locale.ROOT))
                    .collect(Collectors.toList());
            all = all.stream()
                    .filter(t -> prefixes.stream().anyMatch(p -> t.toUpperCase(Locale.ROOT).startsWith(p)))
                    .collect(Collectors.toList());
        }
        if (StringUtils.isNotBlank(opt.getExcludeTables())) {
            Set<String> excludes = Arrays.stream(opt.getExcludeTables().split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .map(s -> s.toUpperCase(Locale.ROOT))
                    .collect(Collectors.toSet());
            all = all.stream()
                    .filter(t -> !excludes.contains(t.toUpperCase(Locale.ROOT)))
                    .collect(Collectors.toList());
        }
        return all;
    }

    private List<TableMeta> snapshot(List<TableMeta> src) {
        if (src == null || src.isEmpty()) {
            return Lists.newArrayList();
        }
        return JSON.parseArray(JSON.toJSONString(src), TableMeta.class);
    }

    private ConvertOptions options(DdlConvertReq req) {
        return req.getOptions() == null ? new ConvertOptions() : req.getOptions();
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

    private void requireSchema(String schema) {
        if (StringUtils.isBlank(schema)) {
            throw new IllegalArgumentException("源端 schema 不能为空");
        }
    }
}
