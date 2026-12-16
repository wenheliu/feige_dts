# 贡献指南

欢迎参与飞鸽数据迁移平台的建设。

## 参与方式

- 提交 Issue 反馈问题或提出需求
- 提交 Pull Request 修复 Bug、补充功能、完善文档与测试用例
- 完善 [部署说明](docs/deployment.md) 与配置模板

## 开发约定

- 后端代码保持 Java 8 兼容，包路径统一在 `com.feige.dts.admin` 下
- 前端遵循现有 ESLint 配置，组件与视图放在 `feige_dts-ui_v1.0.0/src`
- 新增配置项必须支持环境变量覆盖，且不得把真实凭据写入仓库
- 提交前执行 `mvn clean package -DskipTests` 与 `npm run build:prod` 确认可构建

## 提交信息

建议使用简洁的祈使句描述变更，例如 `fix: 修复 DDL 转换字段类型映射`、`docs: 补充部署说明`。

## 安全

如发现密钥泄露或安全漏洞，请勿在公开 Issue 中附带真实凭据，先与维护者私下沟通。
