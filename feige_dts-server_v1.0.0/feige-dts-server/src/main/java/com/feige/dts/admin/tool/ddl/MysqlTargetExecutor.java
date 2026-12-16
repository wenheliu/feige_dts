package com.feige.dts.admin.tool.ddl;

import com.google.common.collect.Lists;
import com.feige.dts.admin.dto.ConvertOptions;
import com.feige.dts.admin.dto.ExecTableResult;
import com.feige.dts.admin.dto.TableMeta;
import com.feige.dts.admin.entity.JobDatasource;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 目标端 MySQL 执行器。
 * 逐表执行、独立捕获异常，单表失败不影响其余表。
 *
 * @ClassName MysqlTargetExecutor
 * @Version 2.1.2
 */
public class MysqlTargetExecutor {

    private static final Logger logger = LoggerFactory.getLogger(MysqlTargetExecutor.class);

    private static final Set<String> SYSTEM_DBS = new HashSet<>(Arrays.asList(
            "information_schema", "mysql", "performance_schema", "sys"));

    private final JobDatasource datasource;

    public MysqlTargetExecutor(JobDatasource datasource) {
        this.datasource = datasource;
    }

    /**
     * 列出目标端非系统库
     */
    public List<String> getDatabases() {
        List<String> res = Lists.newArrayList();
        String sql = "SELECT SCHEMA_NAME FROM information_schema.SCHEMATA ORDER BY SCHEMA_NAME";
        try (JdbcSession session = JdbcSession.open(datasource)) {
            try (Statement st = session.get().createStatement();
                 ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) {
                    String name = rs.getString(1);
                    if (!SYSTEM_DBS.contains(name.toLowerCase(Locale.ROOT))) {
                        res.add(name);
                    }
                }
            }
        } catch (SQLException e) {
            logger.error("[MysqlTargetExecutor getDatabases] {}", e.getMessage());
        }
        return res;
    }

    /**
     * 列出指定库下的普通表（一致性校验 MySQL 源表清单用）
     */
    public List<String> listTables(String database) {
        List<String> res = Lists.newArrayList();
        String sql = "SELECT TABLE_NAME FROM information_schema.tables"
                + " WHERE table_schema = ? AND table_type = 'BASE TABLE' ORDER BY TABLE_NAME";
        try (JdbcSession session = JdbcSession.open(datasource);
             PreparedStatement ps = session.get().prepareStatement(sql)) {
            ps.setString(1, database);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    res.add(rs.getString(1));
                }
            }
        } catch (SQLException e) {
            logger.error("[MysqlTargetExecutor listTables] {}", e.getMessage());
        }
        return res;
    }

    /**
     * 批量建表。返回每张表的执行结果。
     */
    public List<ExecTableResult> execute(String database, List<TableMeta> metas, ConvertOptions opt) {
        List<ExecTableResult> results = Lists.newArrayList();
        try (JdbcSession session = JdbcSession.open(datasource)) {
            Connection conn = session.get();
            for (TableMeta meta : metas) {
                results.add(execOne(conn, database, meta, opt));
            }
        } catch (SQLException e) {
            // 走到这里说明连接阶段就失败了，此时 results 必为空
            logger.error("[MysqlTargetExecutor execute] 目标端连接失败: {}", e.getMessage());
            for (TableMeta meta : metas) {
                results.add(ExecTableResult.fail(meta.getName(), "目标端连接失败：" + e.getMessage()));
            }
        }
        return results;
    }

    private ExecTableResult execOne(Connection conn, String database, TableMeta meta, ConvertOptions opt) {
        String tableName = meta.getName();
        long start = System.currentTimeMillis();
        try {
            if (StringUtils.isBlank(meta.getDstDdl())) {
                return ExecTableResult.fail(tableName, "该表未生成 DDL");
            }
            String name = resolveName(meta.getName(), opt.isLowerCaseTableName());
            boolean existed = exists(conn, database, name);
            String strategy = opt.getConflictStrategy();
            if (existed && ("IF_NOT_EXISTS".equalsIgnoreCase(strategy) || "SKIP".equalsIgnoreCase(strategy))) {
                // IF NOT EXISTS 语句本身不会报错，这里提前识别，便于结果里如实体现为跳过
                // SKIP 为历史取值，行为与 IF_NOT_EXISTS 完全一致，合并处理保持老任务配置不变
                return ExecTableResult.skip(tableName, "目标库已存在同名表，已跳过");
            }
            if ("DROP_CREATE".equalsIgnoreCase(opt.getConflictStrategy())) {
                exec(conn, OracleToMysqlDdlBuilder.buildDrop(meta, opt, database));
            }
            exec(conn, meta.getDstDdl());
            return ExecTableResult.ok(tableName, System.currentTimeMillis() - start);
        } catch (SQLException e) {
            logger.error("[MysqlTargetExecutor execOne] {} -> {}", tableName, e.getMessage());
            return ExecTableResult.fail(tableName, e.getMessage());
        }
    }

    /**
     * 批量判断目标库中已存在的表，供预检使用
     */
    public Set<String> findExistingTables(String database, List<String> tableNames) {
        Set<String> res = new HashSet<>();
        if (tableNames == null || tableNames.isEmpty()) {
            return res;
        }
        String sql = "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA = ?";
        try (JdbcSession session = JdbcSession.open(datasource)) {
            for (List<String> chunk : chunks(tableNames)) {
                StringBuilder sb = new StringBuilder(sql);
                sb.append(" AND TABLE_NAME IN (").append(placeholders(chunk.size())).append(")");
                try (PreparedStatement ps = session.get().prepareStatement(sb.toString())) {
                    ps.setString(1, database);
                    for (int i = 0; i < chunk.size(); i++) {
                        ps.setString(i + 2, chunk.get(i));
                    }
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            res.add(rs.getString(1));
                        }
                    }
                }
            }
        } catch (SQLException e) {
            logger.error("[MysqlTargetExecutor findExistingTables] {}", e.getMessage());
        }
        return res;
    }

    public boolean databaseExists(String database) {
        String sql = "SELECT COUNT(1) FROM information_schema.SCHEMATA WHERE SCHEMA_NAME = ?";
        try (JdbcSession session = JdbcSession.open(datasource);
             PreparedStatement ps = session.get().prepareStatement(sql)) {
            ps.setString(1, database);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) > 0;
            }
        } catch (SQLException e) {
            logger.error("[MysqlTargetExecutor databaseExists] {}", e.getMessage());
        }
        return false;
    }

    private List<List<String>> chunks(List<String> list) {
        List<List<String>> res = Lists.newArrayList();
        for (int i = 0; i < list.size(); i += 200) {
            res.add(list.subList(i, Math.min(i + 200, list.size())));
        }
        return res;
    }

    private String placeholders(int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            if (i > 0) {
                sb.append(",");
            }
            sb.append("?");
        }
        return sb.toString();
    }

    private void exec(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate(sql);
        }
    }

    private boolean exists(Connection conn, String database, String table) throws SQLException {
        String sql = "SELECT COUNT(1) FROM information_schema.TABLES WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, database);
            ps.setString(2, table);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) > 0;
            }
        }
    }

    private String resolveName(String name, boolean lowerCase) {
        if (name == null) {
            return StringUtils.EMPTY;
        }
        return lowerCase ? name.toLowerCase(Locale.ROOT) : name;
    }
}
