package com.feige.dts.admin.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.api.R;
import com.feige.dts.admin.dto.MigrateColumnMeta;
import com.feige.dts.admin.dto.MigrateRetryReq;
import com.feige.dts.admin.dto.MigrateStartReq;
import com.feige.dts.admin.dto.MigrateTaskSaveReq;
import com.feige.dts.admin.dto.TableMapping;
import com.feige.dts.admin.entity.MigrateRun;
import com.feige.dts.admin.entity.MigrateTableResult;
import com.feige.dts.admin.entity.MigrateTask;
import com.feige.dts.admin.service.MigrateService;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 数据迁移控制器（一期：全量，双向 Oracle↔MySQL）
 *
 * @Version 2.1.2
 */
@Slf4j
@RestController
@RequestMapping("/api/migrate")
@Api(tags = "数据迁移控制器")
public class MigrateController extends BaseController {

    @Autowired
    private MigrateService migrateService;

    // ============================================
    // 任务
    // ============================================

    @PostMapping("/task")
    @ApiOperation("创建迁移任务")
    public R<Boolean> createTask(@RequestBody MigrateTaskSaveReq req) {
        try {
            return success(migrateService.createTask(req));
        } catch (Exception e) {
            log.error("[Migrate] 创建任务失败", e);
            return failed(e.getMessage());
        }
    }

    @PutMapping("/task")
    @ApiOperation("更新迁移任务")
    public R<Boolean> updateTask(@RequestBody MigrateTaskSaveReq req) {
        try {
            return success(migrateService.updateTask(req));
        } catch (Exception e) {
            log.error("[Migrate] 更新任务失败", e);
            return failed(e.getMessage());
        }
    }

    @DeleteMapping("/task/{id}")
    @ApiOperation("删除迁移任务（连带执行历史）")
    public R<Boolean> deleteTask(@PathVariable Long id) {
        try {
            return success(migrateService.deleteTask(id));
        } catch (Exception e) {
            log.error("[Migrate] 删除任务失败", e);
            return failed(e.getMessage());
        }
    }

    @PostMapping("/task/{id}/copy")
    @ApiOperation("一键复制任务（配置原样，重置执行状态，仅可改任务名）")
    public R<Long> copyTask(@PathVariable Long id, @RequestParam(required = false) String taskName) {
        try {
            return success(migrateService.copyTask(id, taskName));
        } catch (Exception e) {
            log.error("[Migrate] 复制任务失败", e);
            return failed(e.getMessage());
        }
    }

    @GetMapping("/task/page")
    @ApiOperation("任务分页")
    public R<Map<String, Object>> taskPage(@RequestParam(defaultValue = "1") int pageNum,
                                           @RequestParam(defaultValue = "10") int pageSize,
                                           @RequestParam(required = false) String searchName) {
        try {
            IPage<MigrateTask> page = migrateService.taskPage(pageNum, pageSize, searchName);
            Map<String, Object> res = new HashMap<>(4);
            res.put("records", page.getRecords());
            res.put("total", page.getTotal());
            return success(res);
        } catch (Exception e) {
            log.error("[Migrate] 任务分页失败", e);
            return failed(e.getMessage());
        }
    }

    @GetMapping("/task/{id}")
    @ApiOperation("任务详情（表映射为 JSON 字符串，前端解析）")
    public R<MigrateTask> taskDetail(@PathVariable Long id) {
        try {
            return success(migrateService.getTaskDetail(id));
        } catch (Exception e) {
            log.error("[Migrate] 任务详情失败", e);
            return failed(e.getMessage());
        }
    }

    // ============================================
    // 联动查询
    // ============================================

    @GetMapping("/schemas")
    @ApiOperation("schema（Oracle）/ database（MySQL）列表，按数据源类型自动区分")
    public R<List<String>> schemas(@RequestParam Long datasourceId) {
        try {
            return success(migrateService.schemas(datasourceId));
        } catch (Exception e) {
            log.error("[Migrate] 获取 schema 失败", e);
            return failed(e.getMessage());
        }
    }

    @GetMapping("/tables")
    @ApiOperation("源端表清单（自动识别主键），供表映射向导")
    public R<List<TableMapping>> tables(@RequestParam Long datasourceId, @RequestParam String schema) {
        try {
            return success(migrateService.srcTables(datasourceId, schema));
        } catch (Exception e) {
            log.error("[Migrate] 获取表清单失败", e);
            return failed(e.getMessage());
        }
    }

    @GetMapping("/columns")
    @ApiOperation("指定表字段清单，供字段映射向导（源/目标端通用）")
    public R<List<MigrateColumnMeta>> columns(@RequestParam Long datasourceId,
                                       @RequestParam String schema,
                                       @RequestParam String table) {
        try {
            return success(migrateService.columns(datasourceId, schema, table));
        } catch (Exception e) {
            log.error("[Migrate] 获取字段清单失败", e);
            return failed(e.getMessage());
        }
    }

    @GetMapping("/task/{taskId}/target-rowcounts")
    @ApiOperation("全量启动前检查目标端各映射表行数（供二次确认提示）")
    public R<List<Map<String, Object>>> targetRowCounts(@PathVariable Long taskId) {
        try {
            return success(migrateService.targetRowCounts(taskId));
        } catch (Exception e) {
            log.error("[Migrate] 查询目标表行数失败", e);
            return failed(e.getMessage());
        }
    }

    @PostMapping("/task/{taskId}/target-rowcounts")
    @ApiOperation("按源表集合检查目标端映射表行数")
    public R<List<Map<String, Object>>> targetRowCounts(@PathVariable Long taskId,
                                                         @RequestBody List<String> sourceTables) {
        try {
            return success(migrateService.targetRowCounts(taskId, sourceTables));
        } catch (Exception e) {
            log.error("[Migrate] 查询选中目标表行数失败", e);
            return failed(e.getMessage());
        }
    }

    // ============================================
    // 执行
    // ============================================

    @PostMapping("/run/{taskId}")
    @ApiOperation("启动迁移（body 可选：INCREMENTAL 模式携带 {\"startScn\":...} 手动指定增量起点）")
    public R<Long> startRun(@PathVariable Long taskId, @RequestBody(required = false) MigrateStartReq req) {
        try {
            return success(migrateService.startRun(taskId,
                    req == null ? null : req.getStartScn(),
                    req != null && Boolean.TRUE.equals(req.getAllowNonEmptyTargets())));
        } catch (Exception e) {
            log.error("[Migrate] 启动执行失败", e);
            return failed(e.getMessage());
        }
    }

    @PostMapping("/run/{taskId}/resume-incr")
    @ApiOperation("续传增量（从断点 SCN 继续，不重新全量）")
    public R<Long> resumeIncr(@PathVariable Long taskId) {
        try {
            return success(migrateService.resumeIncr(taskId));
        } catch (Exception e) {
            log.error("[Migrate] 续传增量失败", e);
            return failed(e.getMessage());
        }
    }

    @PostMapping("/run/{taskId}/retry")
    @ApiOperation("重跑指定表（生成新 run，只跑选中表，truncate 只作用于选中表）")
    public R<Long> retryRun(@PathVariable Long taskId, @RequestBody MigrateRetryReq req) {
        try {
            return success(migrateService.retryTables(taskId, req.getTables(),
                    Boolean.TRUE.equals(req.getAllowNonEmptyTargets())));
        } catch (Exception e) {
            log.error("[Migrate] 重跑失败", e);
            return failed(e.getMessage());
        }
    }

    @GetMapping("/run/page")
    @ApiOperation("执行历史分页（taskId 可空）")
    public R<Map<String, Object>> runPage(@RequestParam(required = false) Long taskId,
                                          @RequestParam(defaultValue = "1") int pageNum,
                                          @RequestParam(defaultValue = "10") int pageSize) {
        try {
            IPage<MigrateRun> page = migrateService.runPage(taskId, pageNum, pageSize);
            Map<String, Object> res = new HashMap<>(4);
            res.put("records", page.getRecords());
            res.put("total", page.getTotal());
            return success(res);
        } catch (Exception e) {
            log.error("[Migrate] 执行历史分页失败", e);
            return failed(e.getMessage());
        }
    }

    @GetMapping("/run/{runId}")
    @ApiOperation("执行进度 + 汇总（轮询）")
    public R<MigrateRun> runProgress(@PathVariable Long runId) {
        try {
            return success(migrateService.runProgress(runId));
        } catch (Exception e) {
            log.error("[Migrate] 查询进度失败", e);
            return failed(e.getMessage());
        }
    }

    @PostMapping("/run/{runId}/cancel")
    @ApiOperation("取消执行（增量 run 为暂停，可断点续传）")
    public R<Boolean> cancelRun(@PathVariable Long runId) {
        try {
            return success(migrateService.cancelRun(runId));
        } catch (Exception e) {
            log.error("[Migrate] 取消执行失败", e);
            return failed(e.getMessage());
        }
    }

    @PostMapping("/run/{runId}/terminate")
    @ApiOperation("终止增量执行（终态 STOPPED，任务禁止再启动；SCN 保留展示）")
    public R<Boolean> terminateRun(@PathVariable Long runId) {
        try {
            return success(migrateService.terminateRun(runId));
        } catch (Exception e) {
            log.error("[Migrate] 终止执行失败", e);
            return failed(e.getMessage());
        }
    }

    @GetMapping("/run/{runId}/tables")
    @ApiOperation("表级进度明细（轮询，含每表进度条数据）")
    public R<Map<String, Object>> tableResults(@PathVariable Long runId,
                                               @RequestParam(defaultValue = "1") int pageNum,
                                               @RequestParam(defaultValue = "20") int pageSize,
                                               @RequestParam(required = false) String status) {
        try {
            IPage<MigrateTableResult> page = migrateService.tableResults(runId, pageNum, pageSize, status);
            Map<String, Object> res = new HashMap<>(4);
            res.put("records", page.getRecords());
            res.put("total", page.getTotal());
            return success(res);
        } catch (Exception e) {
            log.error("[Migrate] 表级进度失败", e);
            return failed(e.getMessage());
        }
    }
}
