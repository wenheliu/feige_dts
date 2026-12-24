package com.feige.dts.admin.tool.datacheck;

import com.feige.dts.admin.dto.CheckConfig;
import com.feige.dts.admin.dto.ColumnMapping;
import com.feige.dts.admin.dto.TableCheckResult;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * 引擎离线回归测试：仅覆盖纯内存状态/映射/取消路径，不建立真实数据库连接。
 */
public class DataCheckEngineOfflineTest {

    @Test
    public void runOutcomeFinalizesErrorAndCancellation() {
        DataCheckEngine.RunOutcome outcome = new DataCheckEngine.RunOutcome();
        TableCheckResult error = new TableCheckResult();
        error.setStatus(TableCheckResult.STATUS_ERROR);
        error.setError("worker boom");
        outcome.results.add(error);
        outcome.finalizeStatus(false);
        assertEquals("FAILED", outcome.status);
        outcome.finalizeStatus(true);
        assertEquals("CANCELED", outcome.status);
    }

    @Test
    public void reportCountsErrorButNotDiffAsFailure() {
        DataCheckEngine.RunOutcome outcome = new DataCheckEngine.RunOutcome();
        outcome.totalTables = 2;
        TableCheckResult diff = new TableCheckResult();
        diff.setSrcTable("SRC_A");
        diff.setStatus(TableCheckResult.STATUS_DIFF);
        TableCheckResult error = new TableCheckResult();
        error.setSrcTable("SRC_B");
        error.setStatus(TableCheckResult.STATUS_ERROR);
        error.setError("worker boom");
        outcome.results.add(diff);
        outcome.results.add(error);

        String report = DataCheckEngine.buildReport(outcome, new CheckConfig(), "src", "tgt", new java.util.Date(0));
        assertTrue(report.contains("有差异:       1"));
        assertTrue(report.contains("错误:         1"));
    }

    @Test
    public void columnMappingUsesTargetColumnAndActualTableName() {
        ColumnMapping mapping = new ColumnMapping();
        mapping.setSrcColumn(" source_id ");
        mapping.setTgtColumn(" target_id ");
        Map<String, String> map = CheckSupport.toColMap(Collections.singletonList(mapping));
        assertEquals("TARGET_ID", map.get("SOURCE_ID"));
        assertEquals("`TARGET_ID` IN (1, 2)",
                CheckSupport.buildInWhere(Collections.singletonList("TARGET_ID"),
                        Arrays.<java.util.List<Object>>asList(Arrays.<Object>asList(1), Arrays.<Object>asList(2)), false));
    }

    @Test
    public void repairCancellationStopsBeforeOpeningDatabase() {
        RepairEngine engine = new RepairEngine(null, null, false, "src", "tgt", new CheckConfig(),
                () -> { throw new CheckCancelledException(); }, null);
        RepairEngine.RepairStat stat = engine.repairTable("SRC_A", "TGT_A");
        assertEquals("CANCELED", stat.status);
    }

    @Test
    public void extraDiffItemCarriesTypePkAndDetail() {
        TableCheckResult.DiffItem item = TableCheckResult.DiffItem.extra("1001", "目标端多余，源端不存在");
        assertEquals("extra", item.getType());
        assertEquals("1001", item.getPk());
        assertEquals("目标端多余，源端不存在", item.getDetail());
    }

    @Test
    public void inlineRepairFlagsDefaultOffAndAreIndependent() {
        TableCheckResult r = new TableCheckResult();
        assertEquals(false, r.isInlineRepairFailed());
        assertEquals(false, r.isExtraScanDone());
        assertEquals(false, r.isInlineScanDone());
        r.setExtraScanDone(true);
        assertEquals(true, r.isExtraScanDone());
        assertEquals(false, r.isInlineRepairFailed());
        r.setRepairedDelete(7);
        assertEquals(7, r.getRepairedDelete());
    }

    @Test
    public void canceledHandleIsObservableWithoutDatabase() {
        DataCheckEngine.RunHandle handle = new DataCheckEngine.RunHandle();
        assertTrue(!handle.isCancelled());
        handle.cancel();
        assertTrue(handle.isCancelled());
    }
}
