# AI 运营工作台｜团队级 CI/CD、容器交付与工程安全标准

**工程标准 · 2026-12-25**　本手册对照真实互联网与企业研发团队的工程规范，把本仓库的 **CI（持续集成）**、**CD（持续交付）**、**容器加固**、**DevSecOps 治理** 与 **Poteto 独立 AI 审查工作流** 串成一张完整落地图。任何安全边界以 [AGENTS.md](../AGENTS.md) 与 [SECURITY.md](../SECURITY.md) 为准。

[全景流程图](#overview) · [CI 门禁与成本治理](#ci) · [受控 CD 与不可变发版](#cd) · [容器交付与 12-Factor 加固](#container) · [DevSecOps 安全治理](#devsecops) · [事故回滚 Runbook](#rollback)

---

<a id="overview"></a>

## 1　真实研发团队的一条代码如何上线（全景图）

```mermaid
flowchart LR
    I["1. Issue 立项\n(边界/对照/风险档)"] --> B["2. 短期分支开发\n(feat/* off develop)"]
    B --> L["3. 本地离线自测\n(check.py + unit tests)"]
    L --> PR["4. 开 PR 至 develop\n(含基准与候选完整 SHA)"]
    PR --> CI["5. Workbench CI\n(Linux 隔离全量 verify +\n按需 Windows build)"]
    CI --> RV["6. 按风险完成审查和独立验收"]
    RV --> M1["7. 锁定候选合入 develop，核对对应 push CI"]
    M1 --> REL["8. 阶段 PR 至 main，核对实际组合与 main 的 push CI"]
    REL --> TAG["9. 同时获准推标签与发布产物后推送 vX.Y.Z"]
    TAG --> CD["10. Workbench Release CD\n(JAR + SHA256SUMS +\n不可变 OCI 镜像推 GHCR)"]
```

- **为什么分成 `CI` 和 `CD` 两道闸门？**
  - **CI（Continuous Integration）** 负责在合并前证明“代码没坏、没破架构、没退化安全边界”。
  - **CD（Continuous Delivery）** 负责在里程碑验收并通过人工授权打标签（`vX.Y.Z`）后，把**同一个已验证提交**打包成不可变交付物（JAR + 校验和 + OCI 容器镜像），但**绝不在未获批时静默部署到生产**。

---

<a id="ci"></a>

## 2　CI 门禁与成本治理（`.github/workflows/ci.yml`）

真实团队里，CI 不仅要“测得严”，还要“跑得省、不阻塞研发节奏”。本仓库的 `Workbench CI` 按改动范围自动分流为三档：

| 改动类型 | 触发范围 | 执行任务 | 目的 |
| --- | --- | --- | --- |
| **纯文档改动**（仅根目录或 `docs/**/*.md`） | `scope=docs` | `Offline checks` + `Workbench CI result` | 秒级反馈，不浪费构建与容器分钟数 |
| **日常业务 PR（合入 `develop`）** | `scope=full`, `run_windows=false` | `Offline checks` + `verify on ubuntu-latest` + `Workbench CI result` | 跑全套 ESLint / `vue-tsc` / Vitest / Spring Modulith / 真 PostgreSQL+Redis 集成测试 / 成品 JAR 3 段黑盒冒烟（默认 403 + 正式 `/api/v1/**` + 协作演示）+ Python 契约测试，同时省去 2x 计费的 Windows Runner |
| **发布与跨平台门禁** | `main` 推送、合入 `main` 的发布 PR（如 `release/* -> main` / `develop -> main`）、手动触发、或改了 `tools/**` / `mvnw.cmd` / `pom.xml` / `package*.json` / `ci.yml` | 以上全部 + **`build on windows-latest`** | 在发布主线和触碰构建/启动脚本时强制验证 Windows 合包 |

### 关键工程规范（由 `tools/test_ci_workflows.py` 自动守护）
1. **供应链锁定**：工作流内所有 `uses:` Action 必须锁定 40 位完整 Commit SHA（支持子路径如 `github/codeql-action/init@<40-sha>`，禁止 `@v4` / `@main` 漂移标签）。
2. **禁止凭据滞留与提权触发**：每个 `actions/checkout` 必须声明 `persist-credentials: false`，全仓工作流禁止使用 `pull_request_target`。
3. **防脚本注入**：严禁在 `run:` Shell 正文中直接拼接 `${{ github.event.* }}` 或 `${{ inputs.* }}`，所有动态值统一先通过 `env:` 传入。
4. **严格结果真值表**：`Workbench CI result` 显式核对 `scope / run_windows / offline / linux / windows` 合法组合，防止任何跳过/取消的 job 误报绿灯。
5. **覆盖率与标题规范门禁**：
   - 后端 `backend/pom.xml` 接入 JaCoCo（`0.8.16`），单测与集成测试均写入同一 `jacoco.exec`，在 `verify` 阶段执行双层防退化门禁（`-Pweb` 单测 `LINE/INSTRUCTION >= 25%`，`-Pweb,integration` 集成构建 `>= 60%`）；
   - 前端 `frontend/vite.config.ts` 接入 `@vitest/coverage-v8`（`lines/statements/branches/functions >= 75%`），由 `npm run check` 自动校验；
   - `verify-linux` 通过 `tools/dev.py verify --report-dir .local/ci-coverage` 与 `tools/coverage_summary.py` 输出 Markdown 摘要至 `GITHUB_STEP_SUMMARY` 并上传 `coverage-reports` 产物；
   - `.github/workflows/pr-lint.yml` 以零 `checkout`、零写权限自动校验 PR 标题符合 Conventional Commits 规范。

---

<a id="cd"></a>

## 3　受控 CD 自动交付（`.github/workflows/release.yml`）

- **触发条件**：仅允许两类受控入口：
  1. 推送 `vX.Y.Z` 后，[发布流程](../.github/workflows/release.yml)直接将 `SHOULD_PUBLISH` 设为 `true`。这条路径不读取手动入口的 `publish` 开关。需事先核实阶段验收、目标提交、标签推送与产物发布的授权。
  2. 手动 `workflow_dispatch` 的 `publish` 默认为 `false`，仅演练时必须保持该值。`publish=true` 只允许从 `main` 发起，必须完成阶段验收并明确获准发布 GitHub Release 和 GHCR 镜像。`gh release create --target` 在缺少远端标签时会自动创建标签，因此没有建标签授权时必须停止。

正式操作前核对获准的版本、提交完整 SHA、当前远端引用和发布记录。已有标签须解析到目标提交，指向不符或无法确认就停止。核实没有同版本的 Release、镜像或正在运行的发布，不能把查询失败视为不存在。标签推送与手动发布二选一。流程先推镜像，再创建 Release。若只完成部分步骤，先核对镜像摘要、标签与 Release，再决定如何恢复，不盲目重跑。以上是人工前置检查，工作流没有自动核实所有条件。发布成功后回读标签、实际产物及摘要，部署另行授权。

- **交付产物**：
  1. 同源可执行包 `workbench-vX.Y.Z.jar`；
  2. `SHA256SUMS.txt` 与 `release-manifest.json`（记录版本、完整 Commit SHA 与构建时间）；
  3. 多阶段不可变 OCI 容器镜像推送至 `ghcr.io/<owner>/<repo>:vX.Y.Z` 与 `:sha-<12位SHA>`，并在 Job Summary 输出不可变 `@sha256:...` 摘要。
- **权限最小化**：工作流顶层仅声明 `contents: read`，仅在打包发布 job 内部最小范围授予 `contents: write` 与 `packages: write`。

---

<a id="container"></a>

## 4　容器交付与 12-Factor 加固（`Dockerfile`、`compose.prod.yaml`）

对照真实团队的生产容器安全清单，相关契约由 `ops/delivery/test_delivery.py` 自动校验：

| 加固维度 | 本仓库落地方式 | 解决的真实风险 |
| --- | --- | --- |
| **多阶段构建** | `frontend-build`（Node 24.15）→ `backend-build`（JDK 21）→ `runtime`（JRE 21 Alpine） | 生产镜像不含源码、npm/Maven 缓存与编译器，缩小体积与攻击面 |
| **严格排除构建上下文** | `.dockerignore` 排除 `.git`、`.local`、`local-only`、`review/`、`dist-release/`、嵌套 `**/*.env*`、私钥文件、`validation/` 与 `AI运营工作台-验收样例.zip` | 绝不把本地密钥或评分答案包误打进镜像 |
| **非 root + 只读根文件系统** | `app` 以 `USER 10001:10001` 运行、`/app/workbench.jar` 为 `root:root` `0444`；`redis` 以 `USER 999:1000` 匹配 `/data` `tmpfs`；均启用 `read_only: true`、`cap_drop: [ALL]`、`no-new-privileges:true` | 即使应用出现漏洞也无法提权或篡改容器内 JAR/系统文件，且 `redis` 在 `cap_drop: [ALL]` 下稳定运行 |
| **网络零直曝** | `compose.prod.yaml` 将 `postgres` 与 `redis` 隔离在 `internal: true` 内部网络，宿主机仅绑定 `127.0.0.1:18080` | 数据库与缓存不暴露公网端口；由前置 Nginx/Caddy/云 LB 统一做 TLS |
| **外部化密钥与最小数据库角色** | `${WORKBENCH_DB_PASSWORD:?}`、`${WORKBENCH_MIGRATION_PASSWORD:?}`、`${WORKBENCH_REDIS_PASSWORD:?}` 无默认弱口令；常驻 `app` 固定 `SPRING_FLYWAY_ENABLED=false` 且**不注入**迁移密码，迁移统一走独立 `--profile migrate` 一次性任务 | 符合 12-Factor；常驻进程绝不持有高权迁移凭据，避免多副本并发竞争迁移 |
| **健康探针分离** | `HEALTHCHECK` 探 `/actuator/health/liveness`，反向代理/K8s 就绪探 `/actuator/health/readiness` | 区分“进程僵死重启”与“依赖抖动摘流” |

---

<a id="devsecops"></a>

## 5　DevSecOps、仓库保护与 Poteto AI 审查协作

1. **独立安全扫描流水线（`.github/workflows/security.yml`）**：每次 `push`（`main` / `develop`）、`pull_request` 及每周定时自动运行：
   - **Gitleaks**：全历史 / PR 密钥泄露扫描（只读权限，关闭 PR 评论噪声）；
   - **Trivy**：先以 JDK 21 + Maven 解析完整 Spring Boot BOM 与传递依赖，执行 `scanners: vuln` 依赖 CVE 扫描（`limit-severities-for-sarif: true` 上传 `trivy-fs` SARIF，并对可修复 `CRITICAL` 漏洞执行阻断门禁）、Dockerfile IaC 审计（`trivy-config` SARIF）及 CycloneDX 1.6 SBOM 产物上传（`sbom-cyclonedx`）；
   - **CodeQL SAST**：覆盖 `java-kotlin`（显式 Maven 编译提取）与 `javascript-typescript`，启用 `security-extended` 规则集。
2. **GitHub 仓库级硬保护（已启用）**：
   - [Protect main and develop](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/rules/30490321) 同时保护两条长期分支。禁止强推和删除，变更须走 PR，解决全部评审讨论，并在最新基准通过 `Workbench CI result` 和 `Validate PR title (Conventional Commits)`。独立验证要求见[团队手册](./团队协作与Git工作流.md#pr)。
   - **Deployment Environments**：已建 `staging`（仅限 `develop` 与 `release/*`）与 `production`（仅限 `main` 与 `v*.*.*` 标签，并绑定人工审核人）；
   - **平台原生安全**：已开启 Secret Scanning、Push Protection、Dependabot Vulnerability Alerts 与 Automated Security Updates。
3. **自动化依赖治理（`.github/dependabot.yml`）**：每周一为 `maven`、`npm`、`github-actions`、`docker` 四个生态自动发起依赖与安全更新 PR，目标分支统一指向 `develop`。
4. **关键路径代码所有权与披露规范（`.github/CODEOWNERS`、`SECURITY.md`）**：对 `.github/`、`AGENTS.md`、`SECURITY.md`、`Dockerfile`、`compose*.yaml`、`ops/`、`tools/`、`security/` 与 `db/migration/` 显式绑定责任人，并规定私密安全披露通道。
5. **Poteto 独立多角色审查**：在 CI 绿灯之后，由统筹按最高风险分级派发全新上下文、只读的独立审查者（高风险双审并行）核查业务结果、跨租户/权限边界与隐蔽漏洞，修完补回归测试并由全新复审者放行，再锁精确 SHA 合并。

---

<a id="rollback"></a>

## 6　事故回滚 Runbook

1. **先控制影响**。暂停后续发布。记录受影响版本、上一已验证镜像摘要、数据库迁移状态和故障输入。先在隔离副本上核对旧版对当前数据的兼容性。仅在已获部署授权、兼容性明确且能恢复时切回已验证镜像摘要，复核健康探针与受影响路径。不兼容时保留现场，准备向前修复，禁止手工删表。
2. **代码主线回退（规范审计）**：严禁对 `main` 或 `develop` 执行 `git push --force`。在 GitHub 发起标准 **Revert PR**，走完 `Workbench CI` 与复核后合入，再按需发布修复版本 `vX.Y.(Z+1)`。
3. **演练和复盘**。对无数据变更的单提交，在临时副本用 `git revert --no-commit` 加上待回退的提交号，确认暂存树等于预期恢复树。合并提交要核对父提交和保留的主线，存在后续依赖时另做影响分析。演练不改真实分支。记录恢复前后证据，再补最小反例和正常对照。代码回退不自动恢复数据或外部副作用。

---

### 发布记录与未测边界
- [`v0.1.0`](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/releases/tag/v0.1.0) 对应 `7cbbfee2`。[标签触发的流水线](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/actions/runs/51770777680) 记录了镜像构建和发布步骤成功，Release 列出 JAR、校验和与发布清单。
- 发布记录仅证明对应交付步骤，不能证明生产部署成功。新版本发布前仍须核对授权和产物，不得覆盖旧版本。
- 真实云主机上的 `compose.prod.yaml` 运行与反向代理 TLS 验收仍待独立核实。
- 真实线上部署前的外部 OIDC IdP、真实付费大模型评测与监控告警需按目标云环境另行验收。
