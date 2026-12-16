package com.feige.dts.admin.core.conf;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 应用级配置（精简版：仅保留 DDL 转换 / 数据源管理所需的配置项）
 *
 * @Version 2.1.2
 */
@Component
public class JobAdminConfig implements InitializingBean {

    private static JobAdminConfig adminConfig = null;

    public static JobAdminConfig getAdminConfig() {
        return adminConfig;
    }

    @Override
    public void afterPropertiesSet() {
        adminConfig = this;
    }

    // conf
    @Value("${feige.job.i18n}")
    private String i18n;

    @Value("${datasource.aes.key}")
    private String dataSourceAESKey;

    public String getI18n() {
        return i18n;
    }

    public String getDataSourceAESKey() {
        return dataSourceAESKey;
    }
}
