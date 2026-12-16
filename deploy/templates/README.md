# 部署模板

本目录是**脱敏后的部署骨架**，不含任何真实密钥、内网地址或账号口令。实际运行目录 `deploy/feige-dts-server/`（含依赖 jar、外置配置、日志、静态副本）已被 `.gitignore` 排除，不会进入仓库。

## 文件清单

| 文件 | 用途 |
| --- | --- |
| `conf/application.yml.example` | 外置主配置模板，复制为 `conf/application.yml` 后按需调整 |
| `bin/start-server.sh` | Linux 启动脚本（支持环境变量覆盖，最多等待 60 秒） |
| `bin/stop-server.sh` | Linux 停止脚本（先 SIGTERM，超时后 SIGKILL） |
| `start-server.ps1` | Windows 启动脚本（需设置 `JAVA_HOME` 与环境变量） |
| `stop-server.ps1` | Windows 停止脚本（按 9005 端口找进程） |

## 使用步骤

1. 把后端构建产物 jar 与全部依赖放入部署目录的 `lib/`，把 `conf/`、`bin/`、两个 ps1 脚本放到对应位置。
2. 复制 `conf/application.yml.example` 为 `conf/application.yml`。
3. 按仓库根目录 `.env.example` 设置环境变量，或直接编辑 `application.yml` 中的占位符。
4. 执行启动脚本；日志输出在 `logs/console.out`、`logs/console.err`。

## 约定

- `conf` 优先于 jar 内 classpath，因此外置配置会覆盖打包时的默认值。
- 前端产物由 `npm run build:prod` 生成，既可打进 jar 的 `static`，也可放在外置 `data/static`；两者保持一致即可。
- 端口默认 `9005`，可在启动脚本中修改 `SERVER_PORT` / `-Dserver.port`。

配置说明与故障排查见 [docs/deployment.md](../../docs/deployment.md)。
