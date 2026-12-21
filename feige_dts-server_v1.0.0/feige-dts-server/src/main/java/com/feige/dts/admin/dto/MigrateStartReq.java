package com.feige.dts.admin.dto;

import lombok.Data;

import java.io.Serializable;

/**
 * 启动迁移请求体（可选）。
 * syncMode=INCREMENTAL（仅增量）时可携带 startScn 指定增量起点；
 * 不携带或 null 时走凭证链（最近成功全量的 start_scn / 增量链的 end_scn）。
 *
 * @Version 2.1.2
 */
@Data
public class MigrateStartReq implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * 手动指定的增量起始 SCN（仅增量模式生效）。
     * 适用场景：外部工具已迁全量、增量链断档重设位点、指定点重放验证。
     * 注意：晚于数据实际一致点的 SCN 会永久丢失区间 DML，由操作者自行把握。
     */
    private Long startScn;

    /** 用户是否已明确确认全量覆盖已有目标数据。 */
    private Boolean allowNonEmptyTargets;
}
