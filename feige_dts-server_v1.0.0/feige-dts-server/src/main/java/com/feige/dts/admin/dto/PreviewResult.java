package com.feige.dts.admin.dto;

import lombok.Data;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

/**
 * 预览结果。整库场景下表数量可能很大，服务端分页返回，避免一次性传输全部 DDL。
 *
 * @ClassName PreviewResult
 * @Version 2.1.2
 */
@Data
public class PreviewResult implements Serializable {

    private static final long serialVersionUID = 1L;

    private String taskId;

    private int total;

    private int page = 1;

    private int size = 50;

    /**
     * 由 AI 转换的表数量
     */
    private int aiConverted;

    /**
     * 无主键表数量
     */
    private int noPkTableCount;

    /**
     * 全部无主键表名（供执行建表时勾选"使用自动自增主键"）
     */
    private List<String> noPkTables = new ArrayList<>();

    private List<DdlPreviewItem> items = new ArrayList<>();
}
