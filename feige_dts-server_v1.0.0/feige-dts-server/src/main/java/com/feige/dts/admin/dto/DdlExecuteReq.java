package com.feige.dts.admin.dto;

import lombok.Data;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

/**
 * DDL 执行请求体。携带预览阶段可能已被用户编辑过的 DDL。
 *
 * @ClassName DdlExecuteReq
 * @Version 2.1.2
 */
@Data
public class DdlExecuteReq implements Serializable {

    private static final long serialVersionUID = 1L;

    private Long tgtDsId;

    private String tgtDatabase;

    /**
     * 预览任务 id。携带时以服务端缓存的完整预览结果为准，
     * 请求体中的 items 只作为"用户编辑过"的覆盖项，
     * 这样前端翻页时就不需要把全部 DDL 回传。
     */
    private String taskId;

    private ConvertOptions options = new ConvertOptions();

    private List<Item> items = new ArrayList<>();

    /**
     * 勾选"使用自动自增主键建表"的无主键表名。
     * 这些表将用预览阶段生成的补主键版 DDL 在目标端建表，未勾选的仍跳过。
     */
    private List<String> useAutoPkTables = new ArrayList<>();

    /**
     * 无主键表中用户在界面修改过的补主键版 DDL（tableName -> ddl）。
     * 勾选自动主键时优先使用这里的内容，未修改过的表用服务端缓存的自动生成版。
     */
    private List<Item> autoPkItems = new ArrayList<>();

    @Data
    public static class Item implements Serializable {
        private static final long serialVersionUID = 1L;

        private String tableName;

        private String ddl;
    }
}
