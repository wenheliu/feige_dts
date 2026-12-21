package com.feige.dts.admin.service;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.feige.dts.admin.dto.MigrateColumnMeta;
import com.feige.dts.admin.dto.MigrateTaskSaveReq;
import com.feige.dts.admin.dto.TableMapping;
import com.feige.dts.admin.entity.MigrateRun;
import com.feige.dts.admin.entity.MigrateTableResult;
import com.feige.dts.admin.entity.MigrateTask;

import java.util.List;
import java.util.Map;

/**
 * 数据迁移服务（一期：全量，双向）
 *
 * @Version 2.1.2
 */
public interface MigrateService {

    Boolean createTask(MigrateTaskSaveReq req);

    Boolean updateTask(MigrateTaskSaveReq req);

    Boolean deleteTask(Long id);

    /**
     * 一键复制任务：配置原样复制，执行状态/增量水位重置，仅任务名可改（空则默认“原名_副本”）。
     */
    Long copyTask(Long id, String taskName);

    IPage<MigrateTask> taskPage(int pageNum, int pageSize, String searchName);

    MigrateTask getTaskDetail(Long id);

    /**
     * 按数据源类型返回 schema（Oracle）或 database（MySQL）列表
     */
    List<String> schemas(Long datasourceId);

    /**
     * 源端表清单 + 主键自动识别（供表映射向导）
     */
    List<TableMapping> srcTables(Long datasourceId, String schema);

    /**
     * 指定表字段清单（供字段映射向导，源/目标端通用）
     */
    List<MigrateColumnMeta> columns(Long datasourceId, String schema, String table);

    /**
     * 启动迁移（返回 runId）。
     * syncMode 分派：FULL → 全量；FULL_PLUS_INCR → 全量+增量自动链；
     * INCREMENTAL → 仅增量（startScn 非空时手动指定起点，空则走凭证链，无凭证则拒绝）。
     */
    Long startRun(Long taskId, Long startScn);

    /**
     * 启动迁移并显式声明是否已确认覆盖已有目标数据。
     * 全量模式始终执行服务端目标表预检；allowNonEmptyTargets 仅可由用户确认后传 true。
     */
    Long startRun(Long taskId, Long startScn, boolean allowNonEmptyTargets);

    /**
     * 续传增量（从断点 SCN 继续，不重新全量）。
     * 用于 FULL_PLUS_INCR 任务暂停增量后的恢复：只跑增量阶段。
     */
    Long resumeIncr(Long taskId);

    /**
     * 重跑指定表：生成新 run（mode=retry），只迁移选中的表。
     * truncate 按任务配置执行，只作用于本次选中的表。
     */
    Long retryTables(Long taskId, List<String> tables);

    /** 重跑指定表并显式声明是否确认覆盖已有目标数据。 */
    Long retryTables(Long taskId, List<String> tables, boolean allowNonEmptyTargets);

    Boolean cancelRun(Long runId);

    /** 终止增量执行：run → STOPPED（终态），任务禁止再启动；last_scn 保留展示 */
    Boolean terminateRun(Long runId);

    IPage<MigrateRun> runPage(Long taskId, int pageNum, int pageSize);

    MigrateRun runProgress(Long runId);

    IPage<MigrateTableResult> tableResults(Long runId, int pageNum, int pageSize, String status);

    /**
     * 全量启动前检查：返回目标端各映射表是否为空（供前端二次确认）。
     * 每项 {table=表名, rows=0(空)/1(非空)}；目标表不存在等单表异常按 rows=0 返回。
     */
    List<Map<String, Object>> targetRowCounts(Long taskId);

    /** 按源表集合检查目标表数据（重跑只检查选中映射）。 */
    List<Map<String, Object>> targetRowCounts(Long taskId, List<String> sourceTables);
}
