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
    CI --> RV["6. 全新上下文独立审查\n(Poteto 单/双审 PASS)"]
    RV --> M1["7. 锁 SHA Squash 合入 develop\n并自动删除任务分支"]
    M1 --> REL["8. 里程碑收口发布 PR\n(develop -> main + 双端全绿)"]
    REL --> TAG["9. 经授权打语义化标签\nvX.Y.Z"]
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
| **发布与跨平台门禁** | `main` 推送、`develop -> main` PR、手动触发、或改了 `tools/**` / `mvnw.cmd` / `pom.xml` / `package*.json` / `ci.yml` | 以上全部 + **`build on windows-latest`** | 在发布主线和触碰构建/启动脚本时强制验证 Windows 合包 |

### 关键工程规范（由 `tools/test_ci_workflows.py` 自动守护）
1. **供应链锁定**：工作流内所有 `uses:` Action 必须锁定 40 位完整 Commit SHA（禁止 `@v4` / `@main` 漂移标签）。
2. **禁止凭据滞留**：每个 `actions/checkout` 必须声明 `persist-credentials: false`。
3. **防脚本注入**：严禁在 `run:` Shell 正文中直接拼接 `${{ github.event.* }}` 或 `${{ inputs.* }}`，所有动态值统一先通过 `env:` 传入。
4. **严格结果真值表**：`Workbench CI result` 显式核对 `scope / run_windows / offline / linux / windows` 合法组合，防止任何跳过/取消的 job 误报绿灯。

---

<a id="cd"></a>

## 3　受控 CD 自动交付（`.github/workflows/release.yml`）

- **触发条件**：仅允许两类受控入口：
  1. 经阶段验收与人工授权后推送语义化版本标签 `vX.Y.Z`（如 `v0.2.0`）；
  2. 手动 `workflow_dispatch`（`publish` 默认为 `false`，先走 dry-run 演练，确认无误再显式开启发布）。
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

## 5　DevSecOps 与 Poteto AI 审查协作

1. **自动化依赖治理（`.github/dependabot.yml`）**：每周一为 `maven`、`npm`、`github-actions`、`docker` 四个生态自动发起依赖与安全更新 PR（其中 `maven` 与 `npm` 的 minor/patch 按组聚合，`github-actions` 与 `docker` 限制并行 PR 上限），目标分支统一指向 `develop`，必须通过 CI 与审查才能进入主线。
2. **关键路径代码所有权（`.github/CODEOWNERS`）**：对 `.github/`、`AGENTS.md`、`SECURITY.md`、`Dockerfile`、`compose*.yaml`、`ops/`、`tools/`、`security/` 与 `db/migration/` 显式绑定责任人。
3. **安全漏洞披露规范（`SECURITY.md`）**：明确私密报告通道（GitHub Security Advisories），禁止公开 Issue 泄露可利用细节与凭据。
4. **Poteto 独立多角色审查**：在 CI 绿灯之后，由统筹按最高风险分级派发全新上下文、只读的独立审查者（高风险双审并行）核查业务结果、跨租户/权限边界与隐蔽漏洞，修完补回归测试并由全新复审者放行，再锁精确 SHA 合并。

---

<a id="rollback"></a>

## 6　事故回滚 Runbook

1. **运行态快速止损（秒级）**：在部署编排（`compose.prod.yaml` 或 K8s）中将 `WORKBENCH_IMAGE` 切回上一已验证版本的不可变 `@sha256:...` 摘要并重启应用实例（数据库迁移遵循向前兼容原则，不在紧急止损时手工删表）。
2. **代码主线回退（规范审计）**：严禁对 `main` 或 `develop` 执行 `git push --force`。在 GitHub 发起标准 **Revert PR**，走完 `Workbench CI` 与复核后合入，再按需发布修复版本 `vX.Y.(Z+1)`。
3. **复盘与固化**：将故障最小脱敏输入补成“旧版必败、修复版通过”的自动化回归测试，防止同类回归再次出现。

---

### 本标准文档当前未测边界（如实记录）
- 本机离线环境无法拉取外网基础镜像与依赖，尚未在本机实际执行 `docker build .` 完整构像；
- 尚未向远端推送真实 `vX.Y.Z` 标签或触发真实 GHCR 推送与生产环境部署；
- 真实线上部署前的外部 OIDC IdP、TLS 反向代理与监控告警需按目标云厂商环境另行验收。
