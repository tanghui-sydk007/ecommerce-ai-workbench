# Changelog

All notable changes to **AI 运营工作台 (ecommerce-ai-workbench)** are documented in this file.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and release tags follow [Semantic Versioning](https://semver.org/).

> 注：正式 `v0.1.0` Git Tag 与 GHCR 镜像推送需经阶段验收与人工显式授权后执行；以下条目记录截至 `release/v0.1` 的已合入主线与演练基线。

## [Unreleased]

### Added
- **Milestone 07 · 企业级 DevSecOps、覆盖率门禁与 GitFlow 发布演练** ([#75](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/issues/75), [#76](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/issues/76), [#77](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/issues/77)):
  - 新增 `.github/workflows/security.yml`（`Workbench Security DevSecOps`）：Gitleaks 密钥泄露扫描、Trivy 依赖 CVE 扫描（先以 Maven 构建解析完整 Spring Boot BOM 与传递依赖，启用 `scanners: vuln` 与 `limit-severities-for-sarif: true`，并强制零可修复 `CRITICAL` 漏洞）、Dockerfile IaC 审计、CycloneDX 1.6 SBOM 产物生成（实测解析 146 个组件，99 Maven + 45 npm 零空版本），以及覆盖 `java-kotlin` 与 `javascript-typescript` 的 CodeQL `security-extended` 静态安全分析。
  - 新增后端 JaCoCo（`0.8.16`）双层覆盖率门禁（单元测试 `LINE/INSTRUCTION >= 25%`，集成测试 `>= 60%`；Linux 集成实测行覆盖率 `85.99%`）与前端 Vitest v8（`@vitest/coverage-v8@^5.1.2`）75% 覆盖率门禁（实测行覆盖率 `86.03%`）。
  - 新增 `tools/coverage_summary.py` 与 `tools/dev.py verify --report-dir`，在 CI 中自动输出 Markdown 覆盖率汇总并上传 `coverage-reports` 产物。
  - 新增 `.github/workflows/pr-lint.yml`：零 `checkout`、零写权限校验 PR 标题符合 Conventional Commits 规范。
  - 在 GitHub 仓库启用 `Protect main and develop` Branch Ruleset（禁强推、禁删分支、强制 PR、强制 `Workbench CI result` 严格状态检查与评论解决）、`staging` / `production` Environments（生产环境绑定人工审批），以及 Secret Scanning、Push Protection 与 Dependabot 安全更新。
  - 新增本 `CHANGELOG.md` 并发起标准 GitFlow `release/v0.1 -> main` 发布 PR（合入 `main` 后将通过受保护 PR 同步回 `develop` 并在 `main` 执行 `release.yml` `publish=false` 容器构建干跑）。
- **Milestone 06 · 团队级 CI/CD、容器交付与工程安全标准** ([#62](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/issues/62), [#63](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/issues/63), [#64](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/issues/64)):
  - 新增三阶段生产 `Dockerfile`、`.dockerignore` 与加固编排 `compose.prod.yaml`（非 root `10001:10001`、只读根文件系统、`cap_drop: [ALL]`、独立 `--profile migrate` 迁移服务、`internal: true` 内部网络隔离）、非 Web 迁移模式修复及 `ops/delivery/test_delivery.py` 契约测试。
  - 升级 `.github/workflows/ci.yml` 三档智能分流与五维结果真值表，新增受控发版流水线 `.github/workflows/release.yml`、`.github/dependabot.yml`、`.github/CODEOWNERS`、`SECURITY.md` 与 `tools/test_ci_workflows.py`。
  - 新增工程交付手册 [docs/CICD与容器交付标准.md](./docs/CICD与容器交付标准.md)。
- **Milestone 05 · 公共底座 API 与工作台全链路打通** ([#54](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/issues/54), [#55](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/issues/55), [#56](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/issues/56)):
  - 打通 `/api/v1/ai/**` 与 `/api/v1/connectors/**` HTTP API、`AiRuntimePanel` / `ConnectorPanel` 前端面板、内存共享 `sessionStore`、Odoo `--push-url` 安全推送、Vite `/api` 代理、`tools/dev.py foundation` 与成品 JAR 全链路 HTTP 冒烟。
- **Milestone 04 · 公共底座与开源沙箱契约** ([#39](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/issues/39), [#40](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/issues/40), [#41](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/issues/41)):
  - 落地 `V18`–`V21` 迁移、正式双轨认证与多店字段级 RBAC（`FieldSetPruner`）、AI 运行时能力目录/路由/预算/审计底座，以及外部接入 SPI 与零依赖只读 Odoo 沙箱适配器 `ops/sandbox/odoo_sync.py`。
- **Milestone 01 & 02 · 共用骨架与 R1A 商品与内容路径**:
  - 完成四入口工作台、PostgreSQL RLS 多租户隔离、待办交接、固定响应与预算限流、商品资料审定、英日稿件逐句核对/交付、员工试问及 `#14` 页面与素材核验（R1A 本地软件验收 46/46 通过）。
