package com.feige.dts.admin.service.impl;

import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.feige.dts.admin.dto.CheckConfig;
import com.feige.dts.admin.dto.DatacheckRepairReq;
import com.feige.dts.admin.dto.TableCheckResult;
import com.feige.dts.admin.entity.DatacheckDiffRow;
import com.feige.dts.admin.entity.DatacheckRepair;
import com.feige.dts.admin.entity.DatacheckRun;
import com.feige.dts.admin.entity.DatacheckTableResult;
import com.feige.dts.admin.entity.DatacheckTask;
import com.feige.dts.admin.entity.JobDatasource;
import com.feige.dts.admin.mapper.DatacheckDiffRowMapper;
import com.feige.dts.admin.mapper.DatacheckRepairMapper;
import com.feige.dts.admin.mapper.DatacheckRunMapper;
import com.feige.dts.admin.mapper.DatacheckTableResultMapper;
import com.feige.dts.admin.mapper.DatacheckTaskMapper;
import com.feige.dts.admin.service.JobDatasourceService;
import com.feige.dts.admin.tool.datacheck.DataCheckEngine;
import org.junit.After;
import org.junit.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class DataCheckSafetyTest {
    private final DataCheckServiceImpl service = new DataCheckServiceImpl();
    private final DatacheckRepairMapper repairs = mock(DatacheckRepairMapper.class);
    private final DatacheckTask task = new DatacheckTask();
    private final String mapping = "[{\"srcTable\":\"SOURCE\",\"tgtTable\":\"DEST\"}]";

    @org.junit.BeforeClass public static void initMapperMetadata() {
        org.apache.ibatis.builder.MapperBuilderAssistant assistant = new org.apache.ibatis.builder.MapperBuilderAssistant(
                new com.baomidou.mybatisplus.core.MybatisConfiguration(), "offline");
        assistant.setCurrentNamespace(DatacheckRepairMapper.class.getName());
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(assistant, DatacheckRepair.class);
    }

    @After public void close() { service.shutdown(); }

    private DatacheckTableResult row() {
        DatacheckTableResult row = new DatacheckTableResult();
        row.setRunId(987L);
        row.setStatus(DatacheckTableResult.TABLE_STATUS_DONE);
        row.setContentStatus(TableCheckResult.STATUS_DIFF);
        row.setSrcTable("SOURCE");
        row.setTgtTable("Dest");
        return row;
    }

    @Test public void deleteNeedsBothFlags() {
        DatacheckRepairReq req = new DatacheckRepairReq();
        assertFalse(DataCheckServiceImpl.manualDeleteEnabled(req));
        req.setDeleteExtra(false);
        assertFalse(DataCheckServiceImpl.manualDeleteEnabled(req));
        req.setDeleteExtra(true);
        try {
            DataCheckServiceImpl.manualDeleteEnabled(req);
            fail("未二次确认");
        } catch (IllegalArgumentException expected) { assertTrue(expected.getMessage().contains("确认")); }
        req.setConfirmDeleteExtra(true);
        assertTrue(DataCheckServiceImpl.manualDeleteEnabled(req));
    }

    @Test public void targetComesFromOriginalRunNotRequestOrSameName() {
        List<String> names = Collections.singletonList("SOURCE");
        DatacheckTableResult row = row();
        assertEquals("Dest", DataCheckServiceImpl.repairCandidates(names, Collections.singletonList(row),
                DataCheckServiceImpl.parseTableConfigs(mapping)).get(0).getTgtTable());
        for (String bad : Arrays.asList(null, "", "SOURCE", "OTHER")) {
            row.setTgtTable(bad);
            try {
                DataCheckServiceImpl.repairCandidates(names, Collections.singletonList(row),
                        DataCheckServiceImpl.parseTableConfigs(mapping));
                fail("接受了无效目标：" + bad);
            } catch (IllegalArgumentException expected) { assertTrue(expected.getMessage().contains("校验")); }
        }
    }

    @Test(expected = IllegalArgumentException.class) public void duplicateResultsAreRejected() {
        DataCheckServiceImpl.repairCandidates(Collections.singletonList("SOURCE"), Arrays.asList(row(), row()), null);
    }

    @Test(expected = IllegalArgumentException.class) public void conflictingMappingsAreRejected() {
        DataCheckServiceImpl.parseTableConfigs("[{\"srcTable\":\"A\"},{\"srcTable\":\"a\"}]");
    }

    @Test public void diffUpdatesAreBoundToRunAndRecheck() {
        DatacheckDiffRowMapper mapper = mock(DatacheckDiffRowMapper.class);
        ReflectionTestUtils.setField(service, "diffRowMapper", mapper);
        List<Collection<Object>> updates = new ArrayList<>();
        when(mapper.update(isNull(), any())).thenAnswer(call -> {
            UpdateWrapper<?> w = call.getArgument(1);
            String sql = w.getSqlSegment();
            assertTrue(sql.contains("task_id") && sql.contains("run_id") && sql.contains("tgt_table"));
            updates.add(w.getParamNameValuePairs().values());
            return 1;
        });
        TableCheckResult re = new TableCheckResult();
        re.setSrcTable("SOURCE");
        re.setTgtTable("Dest");
        re.setStatus(TableCheckResult.STATUS_DIFF);
        re.setMissingRows(1);
        re.setExtraRows(1);
        service.markDiffRowsFixed(12L, 987L, re, false);
        assertEquals(2, updates.size());
        assertTrue(updates.get(1).containsAll(Arrays.asList(12L, 987L, "SOURCE", "Dest", "TGT_EXTRA", "SKIPPED")));
        updates.clear();
        service.markDiffRowsFixed(12L, 987L, re, true);
        assertEquals(1, updates.size());
        assertTrue(updates.get(0).contains("TGT_DIFF"));
        updates.clear();
        re.setExtraRows(0);
        re.setMissingRows(0);
        re.setStatus(TableCheckResult.STATUS_MATCH);
        service.markDiffRowsFixed(12L, 987L, re, true);
        assertEquals(3, updates.size());
        assertTrue(updates.get(2).containsAll(Arrays.asList("TGT_EXTRA", "FIXED", "SKIPPED")));
    }

    private void prepare() {
        task.setId(12L);
        task.setSrcDsId(1L);
        task.setTgtDsId(2L);
        task.setTableConfig(mapping);
        task.setCheckConfig("{\"checkRowContent\":true,\"repairDeleteExtra\":true}");
        DatacheckTaskMapper tasks = mock(DatacheckTaskMapper.class);
        when(tasks.selectById(12L)).thenReturn(task);
        DatacheckRunMapper runs = mock(DatacheckRunMapper.class);
        DatacheckRun run = new DatacheckRun();
        run.setId(987L);
        run.setTaskId(12L);
        run.setStatus(DatacheckRun.STATUS_SUCCESS);
        run.setStartTime(new Date(1000));
        when(runs.selectById(987L)).thenReturn(run);
        DatacheckTableResultMapper results = mock(DatacheckTableResultMapper.class);
        when(results.selectList(any())).thenReturn(Collections.singletonList(row()));
        JobDatasourceService ds = mock(JobDatasourceService.class);
        JobDatasource db = new JobDatasource();
        db.setDatasource("mysql");
        when(ds.getById(any())).thenReturn(db);
        ReflectionTestUtils.setField(service, "taskMapper", tasks);
        ReflectionTestUtils.setField(service, "runMapper", runs);
        ReflectionTestUtils.setField(service, "tableResultMapper", results);
        ReflectionTestUtils.setField(service, "jobDatasourceService", ds);
        ReflectionTestUtils.setField(service, "repairMapper", repairs);
    }

    private DatacheckRepairReq request() {
        DatacheckRepairReq req = new DatacheckRepairReq();
        req.setRunId(987L);
        req.setTables(Collections.singletonList("SOURCE"));
        return req;
    }

    @Test public void rejectStaleOrUnknownRunBeforeWrites() {
        prepare();
        for (Long id : Arrays.asList(null, 988L, 987L)) {
            DatacheckRepairReq req = request();
            req.setRunId(id);
            task.setUpdateTime(new Date(2000));
            try {
                service.startRepair(12L, req);
                fail("接受了失效批次");
            } catch (IllegalArgumentException expected) { assertTrue(expected.getMessage().contains("校验")); }
        }
        verify(repairs, never()).insert(any());
    }

    @Test public void manualBatchCanBeCanceledBeforeFirstWrite() throws Exception {
        prepare();
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        List<DatacheckRepair> saved = new ArrayList<>();
        when(repairs.insert(any())).thenAnswer(call -> {
            DatacheckRepair rec = call.getArgument(0);
            rec.setId(33L);
            if (!release.await(5, TimeUnit.SECONDS)) { throw new AssertionError("未取消"); }
            return 1;
        });
        when(repairs.updateById(any())).thenAnswer(call -> {
            saved.add(call.getArgument(0));
            finished.countDown();
            return 1;
        });
        long batch = service.startRepair(12L, request());
        try {
            assertEquals(true, service.repairProgress(batch).get("active"));
            assertTrue(service.cancelRepair(batch));
        } finally { release.countDown(); }
        assertTrue(finished.await(5, TimeUnit.SECONDS));
        assertEquals(DatacheckRepair.STATUS_CANCELED, saved.get(0).getStatus());
        assertEquals(Long.valueOf(987), saved.get(0).getRunId());
        assertEquals("Dest", saved.get(0).getTgtTable());
    }

    @Test public void repairCandidatesCopyInlineCountsAndMode() {
        DatacheckTableResult row = row();
        row.setCheckMode(TableCheckResult.MODE_FULL);
        row.setSrcRows(100L);
        row.setTgtRows(90L);
        row.setRepairedInsert(2);
        row.setRepairedUpdate(3);
        row.setRepairedDelete(4);
        TableCheckResult candidate = DataCheckServiceImpl.repairCandidates(
                Collections.singletonList("SOURCE"), Collections.singletonList(row),
                DataCheckServiceImpl.parseTableConfigs(mapping)).get(0);
        assertEquals(TableCheckResult.MODE_FULL, candidate.getCheckMode());
        assertEquals(2, candidate.getRepairedInsert());
        assertEquals(3, candidate.getRepairedUpdate());
        assertEquals(4, candidate.getRepairedDelete());
        assertEquals(100L, candidate.getSrcRows());
    }

    @Test public void inlineShortCircuitRequiresCompleteScanAndDeleteCompletion() {
        CheckConfig cfg = new CheckConfig();
        cfg.setAutoRepair(true);
        cfg.setRepairDeleteExtra(false);
        TableCheckResult c = new TableCheckResult();
        c.setCheckMode(TableCheckResult.MODE_FULL);
        c.setInlineScanDone(true);
        c.setRepairedUpdate(3);
        assertTrue(DataCheckServiceImpl.inlineShortCircuit(cfg, DatacheckRepair.TRIGGER_AUTO, c));
        // 未开启删除时 EXTRA 是否扫描完成不影响短路
        c.setExtraScanDone(false);
        assertTrue(DataCheckServiceImpl.inlineShortCircuit(cfg, DatacheckRepair.TRIGGER_AUTO, c));
        // 无 inline 计数（如 inline 计划未建立）不得短路
        c.setRepairedUpdate(0);
        assertFalse(DataCheckServiceImpl.inlineShortCircuit(cfg, DatacheckRepair.TRIGGER_AUTO, c));
        c.setRepairedUpdate(3);
        // 手动触发、抽样模式、未开自动修复均不短路
        assertFalse(DataCheckServiceImpl.inlineShortCircuit(cfg, DatacheckRepair.TRIGGER_MANUAL, c));
        cfg.setAutoRepair(false);
        assertFalse(DataCheckServiceImpl.inlineShortCircuit(cfg, DatacheckRepair.TRIGGER_AUTO, c));
        cfg.setAutoRepair(true);
        c.setCheckMode(TableCheckResult.MODE_SAMPLE);
        assertFalse(DataCheckServiceImpl.inlineShortCircuit(cfg, DatacheckRepair.TRIGGER_AUTO, c));
        c.setCheckMode(TableCheckResult.MODE_FULL);
        // inline 扫描未完成或中途失败不短路
        c.setInlineScanDone(false);
        assertFalse(DataCheckServiceImpl.inlineShortCircuit(cfg, DatacheckRepair.TRIGGER_AUTO, c));
        c.setInlineScanDone(true);
        c.setInlineRepairFailed(true);
        assertFalse(DataCheckServiceImpl.inlineShortCircuit(cfg, DatacheckRepair.TRIGGER_AUTO, c));
        c.setInlineRepairFailed(false);
        // 开启删除：必须 EXTRA 扫描完成，且 inline 删除计数可支撑短路
        cfg.setRepairDeleteExtra(true);
        c.setRepairedUpdate(0);
        c.setRepairedDelete(5);
        assertFalse(DataCheckServiceImpl.inlineShortCircuit(cfg, DatacheckRepair.TRIGGER_AUTO, c));
        c.setExtraScanDone(true);
        assertTrue(DataCheckServiceImpl.inlineShortCircuit(cfg, DatacheckRepair.TRIGGER_AUTO, c));
    }

    @Test public void autoInlineRepairRecordsCountsWithoutRescan() {
        prepare();
        CheckConfig cfg = new CheckConfig();
        cfg.setAutoRepair(true);
        cfg.setRepairDeleteExtra(false);
        DataCheckEngine.RunOutcome outcome = new DataCheckEngine.RunOutcome();
        TableCheckResult candidate = new TableCheckResult();
        candidate.setStatus(TableCheckResult.STATUS_DIFF);
        candidate.setCheckMode(TableCheckResult.MODE_FULL);
        candidate.setSrcTable("SOURCE");
        candidate.setTgtTable("Dest");
        candidate.setSrcRows(120L);
        candidate.setSampledRows(120);
        candidate.setRepairedInsert(2);
        candidate.setRepairedUpdate(3);
        candidate.setInlineScanDone(true);
        outcome.results.add(candidate);
        DatacheckTableResultMapper results = mock(DatacheckTableResultMapper.class);
        ReflectionTestUtils.setField(service, "tableResultMapper", results);
        when(repairs.insert(any())).thenAnswer(call -> {
            DatacheckRepair rec = call.getArgument(0);
            rec.setId(44L);
            return 1;
        });
        ReflectionTestUtils.invokeMethod(service, "runAutoRepairLoop", 987L, task, cfg,
                null, null, false, outcome, new DataCheckEngine.RunHandle());
        org.mockito.ArgumentCaptor<DatacheckRepair> capture = org.mockito.ArgumentCaptor.forClass(DatacheckRepair.class);
        verify(repairs).updateById(capture.capture());
        DatacheckRepair rec = capture.getValue();
        assertEquals(DatacheckRepair.STATUS_SUCCESS, rec.getStatus());
        assertEquals(Long.valueOf(2), rec.getInsertRows());
        assertEquals(Long.valueOf(3), rec.getUpdateRows());
        assertEquals(Long.valueOf(0), rec.getDeleteRows());
        assertEquals(Long.valueOf(120), rec.getCheckedRows());
        // inline 短路：不回写表级差异字段、不触发复检
        verify(results, never()).update(any(), any());
    }

    @Test public void autoBatchUsesCorrectTaskAndRunAndUnregisters() {
        prepare();
        DataCheckEngine.RunOutcome outcome = new DataCheckEngine.RunOutcome();
        TableCheckResult candidate = new TableCheckResult();
        candidate.setStatus(TableCheckResult.STATUS_DIFF);
        candidate.setSrcTable("SOURCE");
        candidate.setTgtTable("Dest");
        outcome.results.add(candidate);
        when(repairs.insert(any())).thenAnswer(call -> {
            DatacheckRepair rec = call.getArgument(0);
            rec.setId(22L);
            service.cancelRepair(rec.getBatchId());
            return 1;
        });
        ReflectionTestUtils.invokeMethod(service, "runAutoRepairLoop", 987L, task, new CheckConfig(),
                null, null, false, outcome, new DataCheckEngine.RunHandle());
        org.mockito.ArgumentCaptor<DatacheckRepair> capture = org.mockito.ArgumentCaptor.forClass(DatacheckRepair.class);
        verify(repairs).updateById(capture.capture());
        DatacheckRepair rec = capture.getValue();
        assertEquals(Long.valueOf(12), rec.getTaskId());
        assertEquals(Long.valueOf(987), rec.getRunId());
        assertEquals(DatacheckRepair.STATUS_CANCELED, rec.getStatus());
        assertEquals(false, service.repairProgress(rec.getBatchId()).get("active"));
    }
}
