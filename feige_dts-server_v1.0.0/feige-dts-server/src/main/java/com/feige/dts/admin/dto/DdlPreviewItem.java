package com.feige.dts.admin.dto;

import lombok.Data;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

/**
 * 单表预览结果
 *
 * @ClassName DdlPreviewItem
 * @Version 2.1.2
 */
@Data
public class DdlPreviewItem implements Serializable {

    private static final long serialVersionUID = 1L;

    private String tableName;

    private String tableComment;

    /**
     * Oracle 原始 DDL（可能为空）
     */
    private String srcDdl;

    /**
     * MySQL DDL
     */
    private String dstDdl;

    private boolean hasPrimaryKey;

    private List<String> primaryKeys = new ArrayList<>();

    /**
     * 补自增主键版 MySQL DDL（仅无主键表生成）
     */
    private String dstDdlWithPk;

    /**
     * 工具自动补充的自增主键列名（如 id / pk_id），仅无主键表有值
     */
    private String autoPkColumn;

    /**
     * 状态：PASS / WARN / BLOCK
     */
    private String status = "PASS";

    private List<String> warnings = new ArrayList<>();

    /**
     * 错误/阻断原因
     */
    private String errorMsg;

    private boolean aiUsed = false;
}
