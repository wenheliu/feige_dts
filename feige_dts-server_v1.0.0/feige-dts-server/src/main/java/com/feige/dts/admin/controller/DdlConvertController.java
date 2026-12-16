package com.feige.dts.admin.controller;

import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.extension.api.R;
import com.feige.dts.admin.dto.DdlConvertReq;
import com.feige.dts.admin.dto.DdlExecuteReq;
import com.feige.dts.admin.dto.DdlPreviewItem;
import com.feige.dts.admin.dto.ExecTableResult;
import com.feige.dts.admin.dto.PreviewResult;
import com.feige.dts.admin.dto.PrecheckResult;
import com.feige.dts.admin.service.DdlConvertService;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * DDL 转换控制器
 *
 * @ClassName DdlConvertController
 * @Version 2.1.2
 */
@Slf4j
@RestController
@RequestMapping("/api/ddl")
@Api(tags = "DDL 转换控制器")
public class DdlConvertController extends BaseController {

    @Autowired
    private DdlConvertService ddlConvertService;

    @GetMapping("/schemas")
    @ApiOperation("获取源端 Oracle schema 列表")
    public R<List<String>> schemas(@RequestParam Long srcDsId) {
        try {
            return success(ddlConvertService.getSchemas(srcDsId));
        } catch (Exception e) {
            log.error("[DdlConvert] 获取 schema 失败", e);
            return failed(e.getMessage());
        }
    }

    @GetMapping("/tables")
    @ApiOperation("获取指定 schema 下的表")
    public R<List<String>> tables(@RequestParam Long srcDsId, @RequestParam String schema) {
        try {
            return success(ddlConvertService.getTables(srcDsId, schema));
        } catch (Exception e) {
            log.error("[DdlConvert] 获取表失败", e);
            return failed(e.getMessage());
        }
    }

    @GetMapping("/databases")
    @ApiOperation("获取目标端 MySQL 库列表")
    public R<List<String>> databases(@RequestParam Long tgtDsId) {
        try {
            return success(ddlConvertService.getDatabases(tgtDsId));
        } catch (Exception e) {
            log.error("[DdlConvert] 获取目标库失败", e);
            return failed(e.getMessage());
        }
    }

    @PostMapping("/precheck")
    @ApiOperation("迁移前置检查")
    public R<PrecheckResult> precheck(@RequestBody DdlConvertReq req) {
        try {
            return success(ddlConvertService.precheck(req));
        } catch (Exception e) {
            log.error("[DdlConvert] 预检失败", e);
            return failed(e.getMessage());
        }
    }

    @PostMapping("/preview")
    @ApiOperation("生成 DDL 预览，返回首页")
    public R<PreviewResult> preview(@RequestBody DdlConvertReq req) {
        try {
            return success(ddlConvertService.preview(req));
        } catch (Exception e) {
            log.error("[DdlConvert] 生成预览失败", e);
            return failed(e.getMessage());
        }
    }

    @GetMapping("/previewPage")
    @ApiOperation("按页取预览结果")
    public R<List<DdlPreviewItem>> previewPage(@RequestParam String taskId,
                                               @RequestParam(defaultValue = "1") int page,
                                               @RequestParam(defaultValue = "50") int size) {
        try {
            return success(ddlConvertService.previewPage(taskId, page, size));
        } catch (Exception e) {
            log.error("[DdlConvert] 取预览分页失败", e);
            return failed(e.getMessage());
        }
    }

    @PostMapping("/execute")
    @ApiOperation("在目标端执行建表")
    public R<List<ExecTableResult>> execute(@RequestBody DdlExecuteReq req) {
        try {
            return success(ddlConvertService.execute(req));
        } catch (Exception e) {
            log.error("[DdlConvert] 执行建表失败", e);
            return failed(e.getMessage());
        }
    }

    @GetMapping("/download")
    @ApiOperation("下载转换结果 SQL 文件：type=normal 有主键表正常版 / autopk 无主键表自增主键版")
    public void download(@RequestParam String taskId,
                         @RequestParam(defaultValue = "normal") String type,
                         HttpServletResponse response) throws IOException {
        try {
            boolean autoPk = "autopk".equalsIgnoreCase(type);
            String sql = ddlConvertService.buildSqlText(taskId, autoPk ? "autopk" : "normal");
            String fileName = "ddl-" + (autoPk ? "autopk-" : "normal-")
                    + taskId.replaceAll("[^a-zA-Z0-9]", "") + ".sql";
            response.setContentType("application/octet-stream;charset=UTF-8");
            response.setHeader("Content-Disposition", "attachment; filename=\"" + fileName + "\"");
            response.getOutputStream().write(sql.getBytes(StandardCharsets.UTF_8));
            response.getOutputStream().flush();
        } catch (Exception e) {
            log.error("[DdlConvert] 下载失败", e);
            // HTTP 层保持 200，错误以 JSON 业务码返回；前端 blob 分支按 content-type 解析提示
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"code\":500,\"msg\":" + JSON.toJSONString(e.getMessage()) + "}");
            response.getWriter().flush();
        }
    }
}
