# 飞鸽数据迁移平台（Feige DTS）

轻量级异构数据库迁移与一致性校验平台，支持 Oracle / MySQL 之间：

- **DDL 转换**：表结构跨库转换（规则引擎 + 大模型辅助）
- **数据迁移**：全量数据搬迁，表级进度跟踪
- **一致性校验**：行数 + 内容对比、差异明细、差异修复
- **数据源管理**：多数据源集中管理、连通性测试

## 版本

v1.0.2

## 模块

```
feige-dts
└── feige-dts-server   # 后端服务（Spring Boot 2.1）+ 内置前端静态资源
```

前端工程见 `feige_dts-ui_v1.0.0`。

## 快速开始

1. 执行 `sql/schema.sql` 初始化数据库（11 张 `feige_` 前缀表）
2. 配置数据库连接（环境变量 `DB_HOST/DB_PORT/DB_DATABASE/DB_USERNAME/DB_PASSWORD`）
3. `mvn clean package -DskipTests` 构建
4. 启动：`java -cp conf;lib/* com.feige.dts.admin.FeigeDtsApplication`

## 技术栈

Spring Boot 2.1 / MyBatis-Plus / Spring Security + JWT / Swagger

## License

Apache License 2.0
