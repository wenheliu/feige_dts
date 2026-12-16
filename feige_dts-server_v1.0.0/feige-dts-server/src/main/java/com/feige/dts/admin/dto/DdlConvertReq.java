package com.feige.dts.admin.dto;

import lombok.Data;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

/**
 * DDL 转换 / 预检 请求体
 *
 * @ClassName DdlConvertReq
 * @Version 2.1.2
 */
@Data
public class DdlConvertReq implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * 源端数据源 id（Oracle）
     */
    private Long srcDsId;

    /**
     * 源端 schema（Oracle owner）
     */
    private String srcSchema;

    /**
     * 表名列表，allTables=true 时忽略
     */
    private List<String> tables = new ArrayList<>();

    /**
     * 目标端数据源 id（MySQL）
     */
    private Long tgtDsId;

    /**
     * 目标端库名
     */
    private String tgtDatabase;

    private ConvertOptions options = new ConvertOptions();
}
