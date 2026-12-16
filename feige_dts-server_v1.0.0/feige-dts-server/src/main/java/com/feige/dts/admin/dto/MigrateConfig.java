package com.feige.dts.admin.dto;

import lombok.Data;

import java.io.Serializable;

/**
 * 迁移执行配置（migrate_task.migrate_config JSON）
 *
 * @Version 2.1.2
 */
@Data
public class MigrateConfig implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * 表级并发数（同时迁移的表数）
     */
    private Integer concurrency = 3;

    /**
     * 表内分片并行数：正向（Oracle 源）且单列数值主键的大表（>= 10 万行）按主键范围分片并行读写；
     * 反向（MySQL 源）为保快照一致性不分片，保持表内串行。1 = 不分片
     */
    private Integer tableShards = 4;

    /**
     * 写入批次大小（每 N 行 executeBatch + commit）
     */
    private Integer batchSize = 1000;

    /**
     * 读端 fetchSize（流式游标预取行数）
     */
    private Integer fetchSize = 2000;

    /**
     * 全量迁移前是否 TRUNCATE 目标表（覆盖写，可重跑）
     */
    private Boolean truncate = false;

    /**
     * 仅增量手动起点 SCN（可空，随任务保存）：syncMode=INCREMENTAL 启动时优先于凭证链
     * （场景：外部工具已迁全量、增量链断档重设位点、指定点重放）。
     * 空 = 走凭证链（成功全量 run 起点或增量链续传）；启动 body 的 startScn 最优先。
     */
    private Long incrStartScn;

    /**
     * 闪回读锚点 SCN（retry 专用，运行时注入，不落 migrate_config JSON）：
     * 非 null 且正向 SNAPSHOT 模式时，全量读统一 AS OF SCN <该值>，
     * 使重跑表与原全量成功表保持同一快照点（严格一致性）。
     * 依赖源库 UNDO 保留期，过旧报 ORA-01555 由该表失败显式暴露。
     */
    private Long asOfScn;
}
