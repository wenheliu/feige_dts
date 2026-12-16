package com.feige.dts.admin.tool.ddl;

import com.feige.dts.admin.entity.JobDatasource;
import com.feige.dts.admin.util.AESUtil;
import com.zaxxer.hikari.HikariDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * 一次性 JDBC 会话。
 * <p>
 * 区别于 BaseQueryTool：BaseQueryTool 会把连接缓存进 LocalCacheUtil 且连接池只有 1 个连接，
 * 不适合执行批量 DDL / 批量元数据查询，这里每次独立建池、用完即关。
 *
 * @ClassName JdbcSession
 * @Version 2.1.2
 */
public class JdbcSession implements AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(JdbcSession.class);

    private final HikariDataSource pool;
    private final Connection connection;

    private JdbcSession(HikariDataSource pool, Connection connection) {
        this.pool = pool;
        this.connection = connection;
    }

    public static JdbcSession open(JobDatasource ds) throws SQLException {
        HikariDataSource pool = new HikariDataSource();
        pool.setJdbcUrl(ds.getJdbcUrl());
        pool.setUsername(resolve(ds.getJdbcUsername()));
        pool.setPassword(resolve(ds.getJdbcPassword()));
        pool.setDriverClassName(ds.getJdbcDriverClass());
        pool.setMaximumPoolSize(2);
        pool.setMinimumIdle(0);
        pool.setConnectionTimeout(20000);
        return new JdbcSession(pool, pool.getConnection());
    }

    public Connection get() {
        return connection;
    }

    /**
     * 兼容明文 / 密文两种情况：
     * 经 MyBatis TypeHandler 读出的已是明文，再 decrypt 会失败返回 null，此时直接沿用原值。
     */
    private static String resolve(String value) {
        if (value == null) {
            return null;
        }
        String plain = AESUtil.decrypt(value);
        return plain != null ? plain : value;
    }

    @Override
    public void close() {
        try {
            if (connection != null && !connection.isClosed()) {
                connection.close();
            }
        } catch (SQLException e) {
            logger.warn("[JdbcSession] close connection error: {}", e.getMessage());
        }
        if (pool != null && !pool.isClosed()) {
            pool.close();
        }
    }
}
