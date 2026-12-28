# Changelog

All notable changes to **AI 运营工作台 (ecommerce-ai-workbench)** are documented in this file.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and release tags follow [Semantic Versioning](https://semver.org/).

[团队手册](./docs/团队协作与Git工作流.md#status)列出各状态所需的证据。阶段验收通过并明确获准后，才能推送正式标签、发布 GitHub Release 和 GHCR 镜像。部署另行授权。

## [Unreleased]

### 已集成到 `develop`，尚未进入 `main`

- [#105](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/pull/105) 美店错图工单取得结案锁后重新核对供货凭据。等待期间若已换批，不能再按旧凭据结案。
- [#89](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/pull/89) 新增[试用成本对照页](./review/trial-cost.html)，分别比较商品变更与相似投诉的核实成本，区分待核和失败。
- [#72](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/pull/72) 更新 Vite、vue-tsc 和 eslint-plugin-vue。[#71](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/pull/71) 将 Maven Wrapper 升至 3.4.0，Maven 升至 3.10.3。

### 已进入 `main`，尚未发布

- [#104](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/pull/104) 将两站换批稿件、页面实见关联到[美店投诉工单](./README.md#us-cases)。运营按供货核对改稿范围，客服按本单凭据分别结案并保留更正记录。同批纳入跨模块详情归属与切店筛选修复、[协作预览换版检查](./ops/delivery/preview/README.md)和产品需求分析入口。
- [团队协作](./AGENTS.md#code-review-rules)按风险安排独立验收。[CI](./docs/CICD与容器交付标准.md#ci) 按实际差异选择跨平台检查和试用回归。
- [#84](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/pull/84) 已将 `release/v0.2` 的 R1B 合入主线。`v0.2.0` 是当时拟用的版本号，尚未打标签。
- **Milestone 03 · R1B 问题处理与核验** ([#15](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/issues/15), [#16](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/issues/16), [#17](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/issues/17)):
  - **日店客服问题台与摘要隔离（#15 / PR #34）**：新增 `V22__cases.sql`、`CaseDesk` / `CaseStore` / `CaseAdvice` / `CaseIntake` / `Policy`、`JapanInbox` 与前端 `CaseDesk.vue`；支持跨订单来信去重、待核实物标签补充、`SUMMARY` 与 `ORIGINAL`/`ATTACHMENT` 字段级权限隔离、按时间点（`ORDER` / `APPLICATION` / `UNKNOWN`）匹配规则版本、截止改期保留原始凭据与撤权接手交接。
  - **共享整改项、分别结案门槛与双反证单次重开（#16 / PR #82）**：新增 `V23__case_corrections_and_closure.sql`（`FORCE RLS`、`RESTRICTIVE FOR INSERT`、`case_correction_active_once` 部分唯一索引、`case_reopening` 单次重开主键、`target_revision` 修订代际与最小权限 `SECURITY DEFINER` 函数 `reopen_invalidated_case_closures`）、`CorrectionDesk`（4 级无死锁锁序 DAG、锁后二次鉴权、并发派单收敛、迟到旧图仅补历史与双反证单次重开）、前端 `CorrectionPanel.vue`（作用域化 `AbortController`、无分母与去重订单反馈率）及隔离合包 + Chrome/Playwright E2E 脚本 `validation/case_corrections.py`。
  - **R1B 62 项软件验收、1,000 内容 / 200 问题基准与验收报告（#17 / PR #83）**：新增 `R1bAcceptanceIT.java`（在真实 PostgreSQL 18.7 上完整覆盖 `F08`–`F18`、`F32`–`F36` 共 16 项 R1B 新增场景）、`validation/r1b.py`（62 项 R1A+R1B 映射、重启冷交接、3 预热 + 30 轮规模读取与 Chrome 渲染基准及 PRD 8.3 四类证据拆分输出）、`tools/test_r1b_acceptance.py` 与阶段验收报告 [docs/R1B阶段验收.md](./docs/R1B阶段验收.md)。

## [0.1.0] - 2026-12-25

已发布 [v0.1.0](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/releases/tag/v0.1.0)，对应 `7cbbfee2`。见[发布记录与未测边界](./docs/CICD与容器交付标准.md#发布记录与未测边界)。

### Added
- **Milestone 07 · 企业级 DevSecOps、覆盖率门禁与 GitFlow 发布演练** ([#75](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/issues/75), [#76](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/issues/76), [#77](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/issues/77)):
  - 新增 `.github/workflows/security.yml`（`Workbench Security DevSecOps`）：Gitleaks 密钥泄露扫描、Trivy 依赖 CVE 扫描（先以 Maven 构建解析完整 Spring Boot BOM 与传递依赖，启用 `scanners: vuln` 与 `limit-severities-for-sarif: true`，并强制零可修复 `CRITICAL` 漏洞）、Dockerfile IaC 审计、CycloneDX 1.6 SBOM 产物生成（实测解析 146 个组件，99 Maven + 45 npm 零空版本），以及覆盖 `java-kotlin` 与 `javascript-typescript` 的 CodeQL `security-extended` 静态安全分析。
  - 新增后端 JaCoCo（`0.8.16`）双层覆盖率门禁（单元测试 `LINE/INSTRUCTION >= 25%`，集成测试 `>= 60%`；Linux 集成实测行覆盖率 `85.99%`）与前端 Vitest v8（`@vitest/coverage-v8@^5.1.2`）75% 覆盖率门禁（实测行覆盖率 `86.03%`）。
  - 新增 `tools/coverage_summary.py` 与 `tools/dev.py verify --report-dir`，在 CI 中自动输出 Markdown 覆盖率汇总并上传 `coverage-reports` 产物。
  - 新增 `.github/workflows/pr-lint.yml`：零 `checkout`、零写权限校验 PR 标题符合 Conventional Commits 规范。
  - 在 GitHub 仓库启用 `Protect main and develop` Branch Ruleset（禁强推、禁删分支、强制 PR、强制 `Workbench CI result` 严格状态检查与评论解决）、`staging` / `production` Environments（生产环境绑定人工审批），以及 Secret Scanning、Push Protection 与 Dependabot 安全更新。
  - 新增 `CHANGELOG.md`，通过 [#80](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/pull/80) 将 `release/v0.1` 合入 `main`。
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
