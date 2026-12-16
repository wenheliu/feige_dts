package com.feige.dts.admin.service;

import com.feige.dts.admin.dto.DdlConvertReq;
import com.feige.dts.admin.dto.DdlExecuteReq;
import com.feige.dts.admin.dto.DdlPreviewItem;
import com.feige.dts.admin.dto.ExecTableResult;
import com.feige.dts.admin.dto.PreviewResult;
import com.feige.dts.admin.dto.PrecheckResult;

import java.util.List;

/**
 * DDL 转换服务
 *
 * @ClassName DdlConvertService
 * @Version 2.1.2
 */
public interface DdlConvertService {

    List<String> getSchemas(Long srcDsId);

    List<String> getTables(Long srcDsId, String schema);

    List<String> getDatabases(Long tgtDsId);

    /**
     * 迁移前置检查
     */
    PrecheckResult precheck(DdlConvertReq req);

    /**
     * 生成预览 DDL，返回首页与任务 id
     */
    PreviewResult preview(DdlConvertReq req);

    /**
     * 按页取预览结果
     */
    List<DdlPreviewItem> previewPage(String taskId, int page, int size);

    /**
     * 在目标端执行建表
     */
    List<ExecTableResult> execute(DdlExecuteReq req);

    /**
     * 把预览结果拼成可下载的 SQL 文本。
     *
     * @param type normal=有主键表正常转换版；autopk=无主键表自动自增主键版
     */
    String buildSqlText(String taskId, String type);
}
