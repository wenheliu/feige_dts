package com.feige.dts.admin.dto;

import lombok.Data;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

/**
 * 单表对比结果（引擎内存产物，用于落库 + 生成报告）。
 *
 * @Version 2.1.2
 */
@Data
public class TableCheckResult implements Serializable {

    private static final long serialVersionUID = 1L;

    public static final String MODE_FULL = "full";
    public static final String MODE_SAMPLE = "sample";
    public static final String MODE_COUNT_ONLY = "count_only";

    public static final String STATUS_MATCH = "MATCH";
    public static final String STATUS_DIFF = "DIFF";
    public static final String STATUS_NO_PK = "NO_PK";
    public static final String STATUS_ERROR = "ERROR";
    public static final String STATUS_SKIP = "SKIP";

    /**
     * 差异行数超过 diffRowLimit，已中止该表对比（差异主键已落 datacheck_diff_row）
     */
    public static final String STATUS_DIFF_OVERFLOW = "DIFF_OVERFLOW";

    private String srcTable;
    private String tgtTable;

    /**
     * full / sample / count_only
     */
    private String checkMode;

    private List<String> pkColumns;

    private long srcRows;
    private long tgtRows;
    private Boolean rowCountMatch;

    private int sampledRows;
    private int matchedRows;
    private int diffRows;
    private int missingRows;

    /**
     * 目标端增多行数（目标有、源端无，反向扫描产出）
     */
    private int extraRows;

    /**
     * 边校验边修（全量+自动修复）补充行数
     */
    private int repairedInsert;

    /**
     * 边校验边修（全量+自动修复）修正行数
     */
    private int repairedUpdate;

    /**
     * inline 修复中途失败（后续批已停用，需修复闭环兜底重扫）
     */
    private boolean inlineRepairFailed;

    /**
     * 全量模式行内容比对完整执行且 inline 修复全程有效（true = inline 已处理完增改）
     */
    private boolean inlineScanDone;

    /**
     * EXTRA 反向扫描是否完整执行（false = 未扫描或中途失败，修复闭环需兜底）
     */
    private boolean extraScanDone;

    /**
     * 修复闭环：对齐删除目标端增多行数（修复成功后回写）
     */
    private int repairedDelete;

    /**
     * 差异主键明细（阈值内全部收集，落库 datacheck_diff_row）
     */
    private List<DiffPk> diffPkList = new ArrayList<>();

    /**
     * MATCH / DIFF / NO_PK / ERROR / SKIP / DIFF_OVERFLOW
     */
    private String status;

    private String error;

    private List<DiffItem> diffs = new ArrayList<>();

    /**
     * 差异主键明细项（相对源端：目标端缺少 / 差异 / 增多）
     */
    @Data
    public static class DiffPk implements Serializable {

        private static final long serialVersionUID = 1L;

        /**
         * TGT_MISSING 目标端缺少 / TGT_DIFF 内容差异 / TGT_EXTRA 目标端增多
         */
        public static final String TYPE_TGT_MISSING = "TGT_MISSING";
        public static final String TYPE_TGT_DIFF = "TGT_DIFF";
        public static final String TYPE_TGT_EXTRA = "TGT_EXTRA";

        private List<Object> pkValues;

        private String diffType;
    }

    @Data
    public static class DiffItem implements Serializable {

        private static final long serialVersionUID = 1L;

        /**
         * missing 缺失行 / value_diff 列值差异 / hash_diff 行hash不一致 / row_count_diff 行数不一致 / extra 目标端多余
         */
        private String type;

        private String pk;

        private String column;

        private String srcValue;

        private String tgtValue;

        private String detail;

        public static DiffItem missing(String pk) {
            DiffItem d = new DiffItem();
            d.type = "missing";
            d.pk = pk;
            d.detail = "目标端缺失该行";
            return d;
        }

        public static DiffItem valueDiff(String pk, String column, String srcValue, String tgtValue) {
            DiffItem d = new DiffItem();
            d.type = "value_diff";
            d.pk = pk;
            d.column = column;
            d.srcValue = srcValue;
            d.tgtValue = tgtValue;
            return d;
        }

        public static DiffItem hashDiff(String pk) {
            DiffItem d = new DiffItem();
            d.type = "hash_diff";
            d.pk = pk;
            d.detail = "行数据不一致（未逐列对比）";
            return d;
        }

        public static DiffItem rowCountDiff(String detail) {
            DiffItem d = new DiffItem();
            d.type = "row_count_diff";
            d.detail = detail;
            return d;
        }

        public static DiffItem extra(String pk, String detail) {
            DiffItem d = new DiffItem();
            d.type = "extra";
            d.pk = pk;
            d.detail = detail;
            return d;
        }
    }
}
