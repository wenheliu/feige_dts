package com.feige.dts.admin.dto;

import lombok.Data;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 一致性校验配置（对应 data_check 脚本 config.yaml 的 COMPARE / OUTPUT 部分）。
 * 以 JSON 存于 datacheck_task.check_config。
 *
 * @Version 2.1.2
 */
@Data
public class CheckConfig implements Serializable {

    private static final long serialVersionUID = 1L;

    // ========== 三大检查开关 ==========

    /**
     * 表个数对比开关
     */
    private boolean checkTableCount = true;

    /**
     * 表行数对比开关
     */
    private boolean checkRowCount = true;

    /**
     * 表行内容对比开关
     */
    private boolean checkRowContent = true;

    // ========== 行内容对比 - 表选择 ==========

    /**
     * 全量 check 的表列表（与 sampleTables 重叠时按全量处理；排除表优先级最高）
     */
    private List<String> fullTables = new ArrayList<>();

    /**
     * 全量 check 全部表（对应脚本 "ALL"）
     */
    private boolean fullTablesAll = false;

    /**
     * 抽样 check 的表列表
     */
    private List<String> sampleTables = new ArrayList<>();

    /**
     * 抽样 check 全部表（默认 true，对应脚本 "ALL"）
     */
    private boolean sampleTablesAll = true;

    /**
     * 排除的表（对全量和抽样都生效）
     */
    private List<String> excludeTables = new ArrayList<>();

    // ========== 抽样参数 ==========

    /**
     * 每表抽样行数
     */
    private int sampleRows = 1000;

    /**
     * 抽样是否随机（false=取前N行）
     */
    private boolean randomSample = true;

    // ========== 通用参数 ==========

    /**
     * 分批查询大小（Oracle IN 列表上限 1000）
     */
    private int batchSize = 500;

    /**
     * 并发数（同时对比多少张表）
     */
    private int concurrency = 6;

    /**
     * hash 不一致时是否逐列对比
     */
    private boolean detailDiff = true;

    // ========== 输出 ==========

    /**
     * 报告是否输出差异行完整数据
     */
    private boolean showFullDiff = true;

    /**
     * 差异明细入库条数上限（每表，diff_sample 摘要）。超过后仅计数不收集明细。
     */
    private int diffSampleLimit = 100;

    // ========== 差异记录与自动修复 ==========

    /**
     * 单表差异行数阈值（missing+diff+extra 合计，0=不限制）。
     * 达到后中止该表对比，状态 DIFF_OVERFLOW。
     */
    private int diffRowLimit = 1000;

    /**
     * 检测目标端增多行（tgtRows > srcRows 时反向扫描目标主键）
     */
    private boolean detectExtra = true;

    /**
     * 校验后自动修复差异表（必须开启行内容对比）
     */
    private boolean autoRepair = false;

    /**
     * 修复+复检最大轮数（防数据持续变动导致死循环）
     */
    private int repairMaxRounds = 1;

    /**
     * 以源为准删除目标端增多行（默认关闭，风险操作）
     */
    private boolean repairDeleteExtra = false;

    /**
     * 修复批大小（每批 UPSERT 行数）
     */
    private int repairBatchSize = 500;

    /**
     * 修复并发（同时修复多少张表）
     */
    private int repairConcurrency = 2;

    // ========== 表内并发（全量对比分片） ==========

    /**
     * 表内并发（单表分片数，全量模式生效）。
     * 1=串行；仅单列数值主键且行数 ≥ 10 万的大表实际生效，其余自动回退串行。
     * 表级 tableOverrides.checkShards 优先于本值。
     */
    private int checkShards = 1;

    /**
     * 表级覆盖配置：key=源表名（查找忽略大小写），value 中 null/缺省字段继承全局。
     */
    private Map<String, TableOverride> tableOverrides = new HashMap<>();

    /**
     * 单表覆盖项：null = 继承全局对应配置
     */
    @Data
    public static class TableOverride implements Serializable {
        private static final long serialVersionUID = 1L;
        /**
         * 比对批大小（null=继承全局 batchSize）
         */
        private Integer batchSize;
        /**
         * 表内并发（null=继承全局 checkShards）
         */
        private Integer checkShards;
    }

    /**
     * 计算某张表的生效配置：深拷贝 base，应用表级覆盖（忽略大小写匹配表名）。
     * 优先级：新表级配置 tableConfigs → 兼容旧 tableOverrides → 全局 → 范围截断
     * （分批 10~1000、表内并发 1~16）。
     */
    public static CheckConfig effective(CheckConfig base, java.util.List<CheckTableConfig> tableConfigs,
                                        String srcTable) {
        CheckConfig c = com.alibaba.fastjson.JSON.parseObject(
                com.alibaba.fastjson.JSON.toJSONString(base), CheckConfig.class);
        if (srcTable == null || srcTable.isEmpty()) {
            return c;
        }
        // 1. 新表级配置（datacheck_task.table_config）
        CheckTableConfig tc = null;
        if (tableConfigs != null) {
            for (CheckTableConfig e : tableConfigs) {
                if (e != null && e.getSrcTable() != null && e.getSrcTable().equalsIgnoreCase(srcTable)) {
                    tc = e;
                    break;
                }
            }
        }
        // 2. 兼容旧 tableOverrides（check_config 内嵌 Map）
        TableOverride ov = null;
        if (c.tableOverrides != null) {
            for (Map.Entry<String, TableOverride> e : c.tableOverrides.entrySet()) {
                if (e.getKey() != null && e.getKey().equalsIgnoreCase(srcTable) && e.getValue() != null) {
                    ov = e.getValue();
                    break;
                }
            }
        }
        if (tc != null && tc.getBatchSize() != null && tc.getBatchSize() > 0) {
            c.setBatchSize(tc.getBatchSize());
        } else if (ov != null && ov.getBatchSize() != null && ov.getBatchSize() > 0) {
            c.setBatchSize(ov.getBatchSize());
        }
        if (tc != null && tc.getCheckShards() != null && tc.getCheckShards() > 0) {
            c.setCheckShards(tc.getCheckShards());
        } else if (ov != null && ov.getCheckShards() != null && ov.getCheckShards() > 0) {
            c.setCheckShards(ov.getCheckShards());
        }
        // 3. 范围截断（对齐迁移 TableMigrator 的兜底口径）
        c.setBatchSize(Math.max(10, Math.min(1000, c.getBatchSize())));
        c.setCheckShards(Math.max(1, Math.min(16, c.getCheckShards())));
        return c;
    }
}
