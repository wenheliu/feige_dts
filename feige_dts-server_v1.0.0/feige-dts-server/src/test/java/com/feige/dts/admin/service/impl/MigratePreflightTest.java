package com.feige.dts.admin.service.impl;

import com.feige.dts.admin.dto.TableMapping;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;

/** 迁移预检纯内存测试，不建立真实数据库连接。 */
public class MigratePreflightTest {

    private static TableMapping mapping(String src, String tgt) {
        TableMapping m = new TableMapping();
        m.setSrcTable(src);
        m.setTgtTable(tgt);
        return m;
    }

    private static Map<String, Object> result(String src, String tgt, Object rows) {
        Map<String, Object> m = new HashMap<>();
        m.put("srcTable", src);
        m.put("table", tgt);
        m.put("rows", rows);
        return m;
    }

    @Test(expected = IllegalArgumentException.class)
    public void emptyResultBlocksLaunch() {
        MigrateServiceImpl.validatePreflightResults(Collections.emptyList(),
                Collections.singletonList(mapping("SRC", "TGT")), false);
    }

    @Test(expected = IllegalArgumentException.class)
    public void invalidRowsBlocksLaunch() {
        MigrateServiceImpl.validatePreflightResults(
                Collections.singletonList(result("SRC", "TGT", "unknown")),
                Collections.singletonList(mapping("SRC", "TGT")), false);
    }

    @Test(expected = IllegalArgumentException.class)
    public void selectedSourceMissingBlocksLaunch() {
        MigrateServiceImpl.validatePreflightResults(
                Collections.singletonList(result("OTHER", "TGT", 0)),
                Collections.singletonList(mapping("SRC", "TGT")), false);
    }

    @Test(expected = IllegalArgumentException.class)
    public void nonEmptyRequiresExplicitConfirmation() {
        MigrateServiceImpl.validatePreflightResults(
                Collections.singletonList(result("SRC", "TGT", 1)),
                Collections.singletonList(mapping("SRC", "TGT")), false);
    }

    @Test
    public void explicitConfirmationAllowsNonEmptyTarget() {
        assertEquals(Collections.singletonList("TGT"),
                MigrateServiceImpl.validatePreflightResults(
                        Collections.singletonList(result("SRC", "TGT", 1)),
                        Collections.singletonList(mapping("SRC", "TGT")), true));
    }

    @Test
    public void aliasesAreCheckedBySourceAndTarget() {
        assertEquals(Collections.emptyList(),
                MigrateServiceImpl.validatePreflightResults(
                        Arrays.asList(result("SRC_A", "TGT_A", 0), result("SRC_B", "TGT_B", 0)),
                        Arrays.asList(mapping("SRC_A", "TGT_A"), mapping("SRC_B", "TGT_B")), false));
    }
}
