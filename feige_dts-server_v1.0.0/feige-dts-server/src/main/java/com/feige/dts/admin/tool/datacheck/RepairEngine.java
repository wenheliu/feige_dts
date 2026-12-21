package com.feige.dts.admin.tool.datacheck;

import com.feige.dts.admin.dto.CheckConfig;
import com.feige.dts.admin.entity.JobDatasource;
import com.feige.dts.admin.tool.ddl.JdbcSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 差异修复引擎：对单表按主键 keyset 全量扫描比对，目标缺失/内容差异的行
 * 以源端最新值为准 UPSERT 到目标端（MySQL INSERT ... ON DUPLICATE KEY UPDATE）；
 * 可选「以源为准对齐删除」目标端增多行。
 * 幂等：可重复执行；每批提交；内存只驻留当前批；支持协作式取消；无主键表跳过。
 *
 * @Version 2.1.2
 */
public class RepairEngine {

    private static final Logger logger = LoggerFactory.getLogger(RepairEngine.class);

    private final JobDatasource srcDs;
    private final JobDatasource tgtDs;
    private final boolean srcIsOracle;
    private final String srcSchema;
    private final String tgtDatabase;
    private final CheckConfig cfg;
    private final Runnable cancelHook;
    private final RepairProgressListener progressListener;

    /** 修复进度回调（每批一次，Service 用于刷新 datacheck_repair 记录） */
    public interface RepairProgressListener {
        void onProgress(long totalRows, long checkedRows, long insertRows, long updateRows, long deleteRows);
    }

    /** 单表修复结果 */
    public static class RepairStat {
        public String status = "SUCCESS";
        public String error;
        public long totalRows;
        public long checkedRows;
        public long insertRows;
        public long updateRows;
        public long deleteRows;
    }

    /** 列映射：源列大写 → 目标列大写（空/缺省 = 同名隐式映射） */
    private final Map<String, String> colMap;

    public RepairEngine(JobDatasource srcDs, JobDatasource tgtDs,
                        boolean srcIsOracle, String srcSchema, String tgtDatabase,
                        CheckConfig cfg, Runnable cancelHook, RepairProgressListener progressListener) {
        this(srcDs, tgtDs, srcIsOracle, srcSchema, tgtDatabase, cfg, cancelHook, progressListener, null);
    }

    public RepairEngine(JobDatasource srcDs, JobDatasource tgtDs,
                        boolean srcIsOracle, String srcSchema, String tgtDatabase,
                        CheckConfig cfg, Runnable cancelHook, RepairProgressListener progressListener,
                        Map<String, String> colMap) {
        this.srcDs = srcDs;
        this.tgtDs = tgtDs;
        this.srcIsOracle = srcIsOracle;
        this.srcSchema = srcSchema;
        this.tgtDatabase = tgtDatabase;
        this.cfg = cfg;
        this.cancelHook = cancelHook;
        this.progressListener = progressListener;
        this.colMap = colMap != null ? colMap : java.util.Collections.emptyMap();
    }

    /** 源列名 → 目标端列名（映射优先，未映射同名） */
    private String mapCol(String srcCol) {
        String t = colMap.get(srcCol.toUpperCase());
        return t != null ? t : srcCol.toUpperCase();
    }

    /**
     * 修复单表：目标缺失 → INSERT；内容差异 → UPSERT；（可选）目标增多 → DELETE。
     */
    public RepairStat repairTable(String srcTable, String tgtTable) {
        RepairStat stat = new RepairStat();
        try {
            checkCancelled();
        } catch (CheckCancelledException e) {
            stat.status = "CANCELED";
            stat.error = e.getMessage();
            return stat;
        }
        try (JdbcSession srcSession = JdbcSession.open(srcDs);
             JdbcSession tgtSession = JdbcSession.open(tgtDs)) {
            Connection tgtConn = tgtSession.get();
            tgtConn.setAutoCommit(false);
            try {
                return repairInTransaction(srcSession.get(), tgtConn, srcTable, tgtTable, stat);
            } catch (Exception failure) {
                // 在归还连接前回滚当前批次；已成功提交的批次保留。
                tgtConn.rollback();
                throw failure;
            }
        } catch (CheckCancelledException e) {
            stat.status = "CANCELED";
            stat.error = e.getMessage();
        } catch (Exception e) {
            logger.error("[Repair] 修复失败", e);
            stat.status = "FAILED";
            stat.error = e.getMessage();
        }
        return stat;
    }

    private RepairStat repairInTransaction(Connection srcConn, Connection tgtConn, String srcTable,
                                           String tgtTable, RepairStat stat) throws SQLException {
            // 1. 源端主键
            List<String> pkColumns = CheckSupport.getPk(srcConn, srcIsOracle, srcSchema, srcTable);
            if (pkColumns == null) {
                stat.status = "SKIP_NOPK";
                stat.error = "源表无主键，无法行级定位，需人工处理";
                return stat;
            }

            String srcRef = CheckSupport.srcRef(srcIsOracle, srcSchema, srcTable);
            String tgtRef = CheckSupport.tgtRef(tgtDatabase, tgtTable);
            // 源表总行数（进度条分母）
            try {
                stat.totalRows = CheckSupport.countRows(srcConn, srcRef);
            } catch (Exception e) {
                logger.warn("[Repair] 源表行数统计失败 {}: {}", srcTable, e.getMessage());
            }

            // 2. 目标端 UPSERT 计划（列映射/交集，忽略大小写；缺列或主键列缺失则报错）
            List<String> tgtPkColumns = null;
            if (!colMap.isEmpty()) {
                tgtPkColumns = new ArrayList<>(pkColumns.size());
                for (String pk : pkColumns) {
                    tgtPkColumns.add(mapCol(pk));
                }
            }
            CheckSupport.UpsertPlan plan;
            try {
                plan = CheckSupport.buildUpsertPlan(srcConn, tgtConn, srcIsOracle,
                        srcSchema, srcTable, tgtDatabase, tgtTable, pkColumns, tgtPkColumns, colMap);
            } catch (SQLException e) {
                stat.status = "FAILED";
                stat.error = e.getMessage();
                return stat;
            }
            int batch = Math.max(1, cfg.getRepairBatchSize());

            // 3. keyset 扫源端主键 → 批量比对 → UPSERT 差异行
            List<Object> cursor = null;
            int stall = 0;
            while (true) {
                checkCancelled();
                List<List<Object>> pkBatch =
                        CheckSupport.fetchNextPkBatch(srcConn, srcRef, pkColumns, cursor, batch, srcIsOracle);
                if (pkBatch.isEmpty()) {
                    break;
                }
                List<Object> newCursor = pkBatch.get(pkBatch.size() - 1);
                if (cursor != null && CheckSupport.pkKeyOf(newCursor).equals(CheckSupport.pkKeyOf(cursor))) {
                    if (++stall >= 2) {
                        throw new SQLException("主键游标停滞（主键值格式化后不再前进），已中止修复");
                    }
                } else {
                    stall = 0;
                }
                cursor = newCursor;

                Map<String, Map<String, Object>> srcRows =
                        CheckSupport.fetchRowsByPkMapped(srcConn, srcRef, pkColumns, tgtPkColumns,
                                pkBatch, srcIsOracle, true, batch, colMap);
                Map<String, Map<String, Object>> tgtRows =
                        CheckSupport.fetchRowsByPkMapped(tgtConn, tgtRef, pkColumns, tgtPkColumns,
                                pkBatch, false, false, batch, colMap);
                List<Map<String, Object>> toUpsert = new ArrayList<>();
                try {
                    for (List<Object> pkVals : pkBatch) {
                        String key = CheckSupport.pkKeyOf(pkVals);
                        Map<String, Object> srcRow = srcRows.get(key);
                        if (srcRow == null) {
                            continue;
                        }
                        Map<String, Object> tgtRow = tgtRows.get(key);
                        if (tgtRow == null
                                || !CheckSupport.rowHash(srcRow, pkColumns)
                                        .equals(CheckSupport.rowHash(tgtRow, pkColumns))) {
                            toUpsert.add(srcRow);
                        }
                    }
                } finally {
                    srcRows.clear();
                    tgtRows.clear();
                }

                checkCancelled();
                int[] counts = toUpsert.isEmpty() ? new int[2]
                        : CheckSupport.execUpsert(tgtConn, plan.upsertSql, toUpsert, plan.writeCols, plan.sourceCols);
                checkCancelled();
                tgtConn.commit();
                stat.checkedRows += pkBatch.size();
                stat.insertRows += counts[0];
                stat.updateRows += counts[1];
                notifyProgress(stat);
            }

            // 4. 可选：以源为准对齐删除目标端增多行
            if (cfg.isRepairDeleteExtra()) {
                checkCancelled();
                long deleted = deleteExtraRows(srcConn, tgtConn, srcRef, tgtRef, pkColumns,
                        tgtPkColumns, batch);
                checkCancelled();
                tgtConn.commit();
                stat.deleteRows += deleted;
                notifyProgress(stat);
            }
            return stat;
    }

    /** 源端不存在的行分批 DELETE。返回删除行数。
     */
    private long deleteExtraRows(Connection srcConn, Connection tgtConn,
                                 String srcRef, String tgtRef,
                                 List<String> pkColumns, List<String> tgtPkColumns,
                                 int batch) throws SQLException {
        List<String> scanPk = tgtPkColumns != null && !tgtPkColumns.isEmpty() ? tgtPkColumns : pkColumns;
        long deleted = 0;
        List<Object> cursor = null;
        int stall = 0;
        while (true) {
            checkCancelled();
            List<List<Object>> pkBatch =
                    CheckSupport.fetchNextPkBatch(tgtConn, tgtRef, scanPk, cursor, batch, false);
            if (pkBatch.isEmpty()) {
                break;
            }
            List<Object> newCursor = pkBatch.get(pkBatch.size() - 1);
            if (cursor != null && CheckSupport.pkKeyOf(newCursor).equals(CheckSupport.pkKeyOf(cursor))) {
                if (++stall >= 2) {
                    throw new SQLException("目标端主键游标停滞，已中止对齐删除");
                }
            } else {
                stall = 0;
            }
            cursor = newCursor;

            Map<String, Map<String, Object>> srcRows =
                    CheckSupport.fetchRowsByPkMapped(srcConn, srcRef, pkColumns, tgtPkColumns,
                            pkBatch, srcIsOracle, true, batch, colMap);
            List<List<Object>> toDelete = new ArrayList<>();
            try {
                for (List<Object> pkVals : pkBatch) {
                    if (!srcRows.containsKey(CheckSupport.pkKeyOf(pkVals))) {
                        toDelete.add(pkVals);
                    }
                }
            } finally {
                srcRows.clear();
            }
            if (!toDelete.isEmpty()) {
                String where = CheckSupport.buildInWhere(scanPk, toDelete, false);
                try (PreparedStatement ps = tgtConn.prepareStatement(
                        "DELETE FROM " + tgtRef + " WHERE " + where)) {
                    checkCancelled();
                    deleted += ps.executeUpdate();
                }
            }
        }
        return deleted;
    }

    private void notifyProgress(RepairStat stat) {
        if (progressListener != null) {
            try {
                progressListener.onProgress(stat.totalRows, stat.checkedRows, stat.insertRows, stat.updateRows, stat.deleteRows);
            } catch (Exception e) {
                logger.warn("[Repair] 进度回调失败: {}", e.getMessage());
            }
        }
    }

    private void checkCancelled() {
        if (cancelHook != null) {
            cancelHook.run();
        }
    }
}
