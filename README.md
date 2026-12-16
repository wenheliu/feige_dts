# 飞鸽数据迁移平台（Feige DTS）

#### 轻量级异构数据库迁移与一致性校验平台

[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE) [![version](https://img.shields.io/badge/version-v1.0.0-brightgreen.svg)](https://github.com/) [![Java](https://img.shields.io/badge/Java-8-orange.svg)](https://www.oracle.com/java/) [![Spring Boot](https://img.shields.io/badge/Spring%20Boot-2.1-brightgreen.svg)](https://spring.io/projects/spring-boot) [![Vue](https://img.shields.io/badge/Vue-2.6-41b883.svg)](https://v2.vuejs.org/) [![Element UI](https://img.shields.io/badge/Element%20UI-2.13-409EFF.svg)](https://element.eleme.io/)

支持 Oracle / MySQL 之间的表结构转换、全量数据搬迁与一致性校验，提供 Web 管理界面、任务进度跟踪与差异明细。

> 本项目把「DDL 转换 → 数据迁移 → 一致性校验」串成一条完整链路，规则引擎保证可用底线，大模型仅作为 DDL 转换的补充能力，关闭后功能不受影响。

## 功能清单

| 模块 | 说明 | 状态 |
| --- | --- | --- |
| 数据源管理 | 多数据源集中配置、连通性测试、密码加密存储 | √ |
| DDL 转换 | Oracle ⇄ MySQL 表结构转换，规则引擎 + 可选大模型辅助 | √ |
| 数据迁移 | 全量搬迁、表级进度跟踪、批次与并发控制 | √ |
| 一致性校验 | 行数对比、内容对比、差异明细、差异修复 | √ |
| 仪表盘 | 数据源 / 任务统计与趋势图 | √ |
| 用户与权限 | 登录认证、角色权限、用户管理 | √ |
| 定时调度 | 任务定时触发与执行日志 | √ |
| 邮件通知 | 任务结果邮件告警（可选） | √ |

## 快速开始

### 环境要求

- JDK 8+、Maven 3.6+、MySQL 5.7+
- Node.js（建议 14–16；Node 17+ 构建时需 `NODE_OPTIONS=--openssl-legacy-provider`）

### 1. 初始化数据库

```bash
mysql -u<user> -p -e "CREATE DATABASE feige_dts DEFAULT CHARACTER SET utf8mb4"
mysql -u<user> -p feige_dts < feige_dts-server_v1.0.0/sql/schema.sql
```

### 2. 构建前端

```bash
cd feige_dts-ui_v1.0.0
npm install
npm run build:prod
# 将 dist/ 内容复制到后端 feige-dts-server/src/main/resources/static/
```

### 3. 构建后端

```bash
cd feige_dts-server_v1.0.0
mvn clean package -DskipTests
```

### 4. 配置并启动

复制配置模板并填写真实值（**模板中的占位符请勿直接用于生产**）：

```bash
cp .env.example .env
cp deploy/templates/conf/application.yml.example /path/to/feige-dts-server/conf/application.yml
```

数据库连接、大模型密钥等全部通过环境变量注入，详见 [部署说明](docs/deployment.md) 与 [配置模板说明](deploy/templates/README.md)。

```bash
java -cp "conf:lib/*" com.feige.dts.admin.FeigeDtsApplication
```

默认端口 `9005`，浏览器访问 `http://localhost:9005/index.html`。

## 目录结构

```
feige-dts
├── README.md                 项目说明
├── LICENSE                   Apache License 2.0
├── CONTRIBUTING.md            贡献指南
├── .env.example               环境变量样例
├── docs/deployment.md         部署与运维说明
├── feige_dts-server_v1.0.0/   后端工程（Spring Boot + 内置前端静态资源）
│   ├── pom.xml
│   ├── sql/schema.sql
│   └── feige-dts-server/
├── feige_dts-ui_v1.0.0/      前端工程（Vue 2 + Element UI）
├── deploy/templates/          脱敏后的配置与启停脚本模板
└── feige-icon/                飞鸽图标素材
```

## 技术栈

### 后端

- [Spring Boot 2.1](https://spring.io/projects/spring-boot) / [MyBatis-Plus](https://github.com/baomidou/mybatis-plus)
- [Spring Security](https://spring.io/projects/spring-security) + JWT
- [HikariCP](https://github.com/brettwooldridge/HikariCP) / [Hutool](https://github.com/dromara/hutool)
- [Swagger](https://swagger.io/) / [Quartz](https://www.quartz-scheduler.org/)

### 前端

- [Vue 2](https://v2.vuejs.org/) / [Vue Router](https://v3.router.vuejs.org/) / [Vuex](https://v3.vuex.vuejs.org/)
- [Element UI](https://element.eleme.io/) / [ECharts](https://echarts.apache.org/) / [Axios](https://axios-http.com/)
- [vue-cli](https://cli.vuejs.org/) / [SVG Sprite Loader](https://github.com/JetBrains/svg-sprite-loader)

## 安全说明

- 仓库中**不含任何真实密钥、内网地址、账号口令或运行日志**；所有敏感项均为占位符或环境变量引用。
- 数据源密码使用 AES 加密存储，密钥通过 `FEIGE_AES_KEY` 注入，部署前务必替换为自己的 16 位密钥。
- 大模型能力默认可关闭（`llm.enabled=false`），关闭后 DDL 转换完全走规则引擎。
- 使用前请修改默认口令并限制服务端口的访问范围。

## 第三方 JDBC 驱动

`feige_dts-server_v1.0.0/feige-dts-server/src/main/lib/` 下的 Oracle / SQL Server 驱动以 Maven `system` 作用域参与构建，无法从中央仓库获取，故随源码提供；其许可归各厂商所有，请遵循对应的再分发条款。其余依赖均由 Maven / npm 管理，不包含在仓库中。

## 贡献代码

欢迎提交 Issue 与 Pull Request，详见 [CONTRIBUTING.md](CONTRIBUTING.md)。

## 致谢

感谢 Spring Boot、Vue.js、Element UI、MyBatis-Plus、ECharts 等开源项目及其社区。

## License

[Apache License 2.0](LICENSE)
