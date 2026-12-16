# 部署与运维说明

## 1. 准备数据库

创建 `feige_dts` 库并执行 [`feige_dts-server_v1.0.0/sql/schema.sql`](../feige_dts-server_v1.0.0/sql/schema.sql) 初始化表结构。首次登录后请立即修改默认口令。

## 2. 环境变量

所有敏感项通过环境变量注入，样例见 [`.env.example`](../.env.example)。

| 变量 | 默认值 | 说明 |
| --- | --- | --- |
| `DB_HOST` / `DB_PORT` | `127.0.0.1` / `3306` | 元数据库地址 |
| `DB_DATABASE` | `feige_dts` | 元数据库名 |
| `DB_USERNAME` / `DB_PASSWORD` | 占位符 | 元数据库账号 |
| `FEIGE_AES_KEY` | `changeme12345678` | 数据源密码 AES 密钥，**必须 16 位**，部署前务必替换；更换后已加密的旧密码需重新录入 |
| `LLM_ENABLED` | `true` | 置 `false` 时 DDL 转换完全走规则引擎 |
| `LLM_BASE_URL` | `https://your-gateway.com/v1` | OpenAI 兼容网关地址，自动拼接 `/chat/completions` |
| `LLM_API_KEY` | `your-api-key` | 网关令牌 |
| `LLM_MODEL` | `glm-5.2` | 按网关实际支持的模型填写 |
| `MAIL_USERNAME` / `MAIL_PASSWORD` | 占位符 | 邮件告警账号（可选） |

## 3. 构建

```bash
cd feige_dts-ui_v1.0.0
npm install && npm run build:prod
# Node 17+ 需先设置 NODE_OPTIONS=--openssl-legacy-provider

cd ../feige_dts-server_v1.0.0
mvn clean package -DskipTests
```

前端 `dist/` 需复制到 `feige-dts-server/src/main/resources/static/` 后再打 jar，这样静态资源随 jar 一起分发；外置 `data/static` 可作为兜底同步一份。

## 4. 启动

部署骨架见 [`deploy/templates/README.md`](../deploy/templates/README.md)。

```bash
# Linux
./bin/start-server.sh
./bin/stop-server.sh

# Windows
./start-server.ps1
./stop-server.ps1
```

启动类：`com.feige.dts.admin.FeigeDtsApplication`；classpath 为 `conf:lib/*`（Windows 用 `;` 分隔）。

## 5. 健康检查

| 检查项 | 期望结果 |
| --- | --- |
| `http://localhost:9005/index.html` | 页面标题「飞鸽数据迁移平台」 |
| `http://localhost:9005/favicon.png` | 200 |
| `http://localhost:9005/doc.html` | Swagger 接口文档 |
| `logs/console.out` | 出现 `Started FeigeDtsApplication` |

## 6. 常见问题

- **界面仍是旧版**：`index.html` 引用的 app chunk hash 未更新，检查前端产物是否同步到 jar 内 `static` 与外置 `data/static`，并清理旧 hash 文件。
- **数据源密码解密失败**：`FEIGE_AES_KEY` 与加密时使用的密钥不一致。
- **DDL 转换结果不稳定**：确认 `llm.temperature` 为 0，或关闭大模型只走规则引擎；调用失败会自动回落规则结果。
- **端口占用**：启动脚本会检查 9005 并直接退出，先执行停止脚本或调整端口。

## 7. 安全建议

- 不要把真实配置文件、`.env`、日志或依赖 jar 提交到版本库。
- 限制 9005 端口与元数据库的访问来源，仅在内网开放。
- 定期轮换网关令牌与数据库口令。
