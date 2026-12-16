package com.feige.dts.admin.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.api.R;
import com.alibaba.fastjson.JSON;
import com.feige.dts.admin.dto.CheckConfig;
import com.feige.dts.admin.dto.DatacheckRepairReq;
import com.feige.dts.admin.dto.DatacheckTaskSaveReq;
import com.feige.dts.admin.entity.DatacheckDiffRow;
import com.feige.dts.admin.entity.DatacheckRepair;
import com.feige.dts.admin.entity.DatacheckRun;
import com.feige.dts.admin.entity.DatacheckTableResult;
import com.feige.dts.admin.entity.DatacheckTask;
import com.feige.dts.admin.service.DataCheckService;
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

import javax.servlet.http.HttpServletResponse;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 一致性校验控制器
 *
 * @Version 2.1.2
 */
@Slf4j
@RestController
@RequestMapping("/api/datacheck")
@Api(tags = "一致性校验控制器")
public class DataCheckController extends BaseController {

    @Autowired
    private DataCheckService dataCheckService;

    // ============================================
    // 任务
    // ============================================

    @PostMapping("/task")
    @ApiOperation("创建校验任务")
    public R<Boolean> createTask(@RequestBody DatacheckTaskSaveReq req) {
        try {
            dataCheckService.createTask(req);
            return success(true);
        } catch (Exception e) {
            log.error("[DataCheck] 创建任务失败", e);
            return failed(e.getMessage());
        }
    }

    @PutMapping("/task")
    @ApiOperation("更新校验任务")
    public R<Boolean> updateTask(@RequestBody DatacheckTaskSaveReq req) {
        try {
            return success(dataCheckService.updateTask(req));
        } catch (Exception e) {
            log.error("[DataCheck] 更新任务失败", e);
            return failed(e.getMessage());
        }
    }

    @DeleteMapping("/task/{id}")
    @ApiOperation("删除校验任务（连带执行历史）")
    public R<Boolean> deleteTask(@PathVariable Long id) {
        try {
            return success(dataCheckService.deleteTask(id));
        } catch (Exception e) {
            log.error("[DataCheck] 删除任务失败", e);
            return failed(e.getMessage());
        }
    }

    @GetMapping("/task/page")
    @ApiOperation("任务分页")
    public R<Map<String, Object>> taskPage(@RequestParam(defaultValue = "1") int pageNum,
                                           @RequestParam(defaultValue = "10") int pageSize,
                                           @RequestParam(required = false) String searchName) {
        try {
            IPage<DatacheckTask> page = dataCheckService.taskPage(pageNum, pageSize, searchName);
            Map<String, Object> res = new HashMap<>(4);
            res.put("records", page.getRecords());
            res.put("total", page.getTotal());
            return success(res);
        } catch (Exception e) {
            log.error("[DataCheck] 任务分页失败", e);
            return failed(e.getMessage());
        }
    }

    @GetMapping("/task/{id}")
    @ApiOperation("任务详情（含配置）")
    public R<DatacheckTask> taskDetail(@PathVariable Long id) {
        try {
            return success(dataCheckService.getTaskDetail(id));
        } catch (Exception e) {
            log.error("[DataCheck] 任务详情失败", e);
            return failed(e.getMessage());
        }
    }

    // ============================================
    // 联动查询
    // ============================================

    @GetMapping("/schemas")
    @ApiOperation("源端 schema/database 列表（Oracle→schemas / MySQL→databases）")
    public R<List<String>> schemas(@RequestParam Long srcDsId) {
        try {
            return success(dataCheckService.srcSchemas(srcDsId));
        } catch (Exception e) {
            log.error("[DataCheck] 获取 schema 失败", e);
            return failed(e.getMessage());
        }
    }

    @GetMapping("/databases")
    @ApiOperation("目标端 database 列表")
    public R<List<String>> databases(@RequestParam Long tgtDsId) {
        try {
            return success(dataCheckService.tgtDatabases(tgtDsId));
        } catch (Exception e) {
            log.error("[DataCheck] 获取目标库失败", e);
            return failed(e.getMessage());
        }
    }

    @GetMapping("/tables")
    @ApiOperation("源端 schema 下的表清单")
    public R<List<String>> tables(@RequestParam Long srcDsId, @RequestParam String schema) {
        try {
            return success(dataCheckService.srcTables(srcDsId, schema));
        } catch (Exception e) {
            log.error("[DataCheck] 获取表清单失败", e);
            return failed(e.getMessage());
        }
    }

    @GetMapping("/tgt-tables")
    @ApiOperation("目标端 database 下的表清单（表映射同名预填用）")
    public R<List<String>> tgtTables(@RequestParam Long tgtDsId, @RequestParam String database) {
        try {
            return success(dataCheckService.tgtTables(tgtDsId, database));
        } catch (Exception e) {
            log.error("[DataCheck] 获取目标端表清单失败", e);
            return failed(e.getMessage());
        }
    }

    @GetMapping("/columns")
    @ApiOperation("指定表字段清单（字段映射向导用，源/目标端通用）")
    public R<List<com.feige.dts.admin.dto.MigrateColumnMeta>> columns(@RequestParam Long datasourceId,
                                                                       @RequestParam String schema,
                                                                       @RequestParam String table) {
        try {
            return success(dataCheckService.columns(datasourceId, schema, table));
        } catch (Exception e) {
            log.error("[DataCheck] 获取字段清单失败", e);
            return failed(e.getMessage());
        }
    }

    // ============================================
    // 执行
    // ============================================

    @PostMapping("/run/{taskId}")
    @ApiOperation("启动执行（body 可携带本次覆盖配置，空则用任务配置）")
    public R<Long> startRun(@PathVariable Long taskId, @RequestBody(required = false) String body) {
        try {
            CheckConfig override = null;
            if (body != null && !body.trim().isEmpty() && !"{}".equals(body.trim())) {
                override = JSON.parseObject(body, CheckConfig.class);
            }
            return success(dataCheckService.startRun(taskId, override));
        } catch (Exception e) {
            log.error("[DataCheck] 启动执行失败", e);
            return failed(e.getMessage());
        }
    }

    @GetMapping("/run/page")
    @ApiOperation("执行历史分页（taskId 可空）")
    public R<Map<String, Object>> runPage(@RequestParam(required = false) Long taskId,
                                          @RequestParam(defaultValue = "1") int pageNum,
                                          @RequestParam(defaultValue = "10") int pageSize) {
        try {
            IPage<DatacheckRun> page = dataCheckService.runPage(taskId, pageNum, pageSize);
            Map<String, Object> res = new HashMap<>(4);
            res.put("records", page.getRecords());
            res.put("total", page.getTotal());
            return success(res);
        } catch (Exception e) {
            log.error("[DataCheck] 执行历史分页失败", e);
            return failed(e.getMessage());
        }
    }

    @GetMapping("/run/{runId}")
    @ApiOperation("执行进度 + 汇总（轮询）")
    public R<DatacheckRun> runProgress(@PathVariable Long runId) {
        try {
            return success(dataCheckService.runProgress(runId));
        } catch (Exception e) {
            log.error("[DataCheck] 查询进度失败", e);
            return failed(e.getMessage());
        }
    }

    @PostMapping("/run/{runId}/cancel")
    @ApiOperation("取消执行")
    public R<Boolean> cancelRun(@PathVariable Long runId) {
        try {
            return success(dataCheckService.cancelRun(runId));
        } catch (Exception e) {
            log.error("[DataCheck] 取消执行失败", e);
            return failed(e.getMessage());
        }
    }

    @GetMapping("/run/{runId}/tables")
    @ApiOperation("表级对比明细分页（status 可空过滤）")
    public R<Map<String, Object>> tableResults(@PathVariable Long runId,
                                               @RequestParam(defaultValue = "1") int pageNum,
                                               @RequestParam(defaultValue = "10") int pageSize,
                                               @RequestParam(required = false) String status) {
        try {
            IPage<DatacheckTableResult> page = dataCheckService.tableResults(runId, pageNum, pageSize, status);
            Map<String, Object> res = new HashMap<>(4);
            res.put("records", page.getRecords());
            res.put("total", page.getTotal());
            return success(res);
        } catch (Exception e) {
            log.error("[DataCheck] 表级明细分页失败", e);
            return failed(e.getMessage());
        }
    }

    @GetMapping("/run/{runId}/diffs")
    @ApiOperation("差异主键明细分页（srcTable / diffType 可空过滤）")
    public R<Map<String, Object>> diffRows(@PathVariable Long runId,
                                           @RequestParam(defaultValue = "1") int pageNum,
                                           @RequestParam(defaultValue = "20") int pageSize,
                                           @RequestParam(required = false) String srcTable,
                                           @RequestParam(required = false) String diffType) {
        try {
            return success(dataCheckService.diffRows(runId, pageNum, pageSize, srcTable, diffType));
        } catch (Exception e) {
            log.error("[DataCheck] 差异明细查询失败", e);
            return failed(e.getMessage());
        }
    }

    @GetMapping("/run/{runId}/report")
    @ApiOperation("下载 txt 报告")
    public void downloadReport(@PathVariable Long runId, HttpServletResponse response) throws Exception {
        try {
            dataCheckService.downloadReport(runId, response);
        } catch (Exception e) {
            log.error("[DataCheck] 报告下载失败", e);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"code\":500,\"msg\":\"" + e.getMessage().replace("\"", "'") + "\"}");
            response.getWriter().flush();
        }
    }

    // ============================================
    // 差异修复
    // ============================================

    @PostMapping("/task/{taskId}/repair")
    @ApiOperation("手动修复指定表（返回修复批次 id）")
    public R<Long> startRepair(@PathVariable Long taskId, @RequestBody DatacheckRepairReq req) {
        try {
            return success(dataCheckService.startRepair(taskId, req));
        } catch (Exception e) {
            log.error("[DataCheck] 启动修复失败", e);
            return failed(e.getMessage());
        }
    }

    @GetMapping("/repair/progress/{batchId}")
    @ApiOperation("修复批次进度（轮询）")
    public R<Map<String, Object>> repairProgress(@PathVariable Long batchId) {
        try {
            return success(dataCheckService.repairProgress(batchId));
        } catch (Exception e) {
            log.error("[DataCheck] 修复进度查询失败", e);
            return failed(e.getMessage());
        }
    }

    @PostMapping("/repair/{batchId}/cancel")
    @ApiOperation("取消修复批次")
    public R<Boolean> cancelRepair(@PathVariable Long batchId) {
        try {
            return success(dataCheckService.cancelRepair(batchId));
        } catch (Exception e) {
            log.error("[DataCheck] 取消修复失败", e);
            return failed(e.getMessage());
        }
    }

    @GetMapping("/repair/page")
    @ApiOperation("修复记录分页（taskId / runId 可空）")
    public R<Map<String, Object>> repairPage(@RequestParam(required = false) Long taskId,
                                             @RequestParam(required = false) Long runId,
                                             @RequestParam(defaultValue = "1") int pageNum,
                                             @RequestParam(defaultValue = "10") int pageSize) {
        try {
            IPage<DatacheckRepair> page = dataCheckService.repairPage(taskId, runId, pageNum, pageSize);
            Map<String, Object> res = new HashMap<>(4);
            res.put("records", page.getRecords());
            res.put("total", page.getTotal());
            return success(res);
        } catch (Exception e) {
            log.error("[DataCheck] 修复记录分页失败", e);
            return failed(e.getMessage());
        }
    }
}
