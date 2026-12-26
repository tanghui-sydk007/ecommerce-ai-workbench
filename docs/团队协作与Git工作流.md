# AI 运营工作台｜团队协作与 Git 工作流手册

**协作手册 · 2026-12-26**　[仓库约定](../AGENTS.md)定义项目边界，[Poteto 工作流](../.agents/skills/workbench-poteto/SKILL.md)帮助选择工作方式，[交付检查](../.agents/skills/workbench-ship/SKILL.md)和 [CI/CD 标准](./CICD与容器交付标准.md)说明对应步骤。以用户本轮授权和停止点为准。

> 接手时，先核对需求、已有分工、目标分支和实际提交。已有成果可复用时直接核对。仅允许整理资料时，保留运行与验收为未测，不因资源充足自动开启任务。

[多角色模拟团队](#roles) · [按任务选择流程](#poteto) · [Git 分支与提交规范](#git) · [PR 交验与合入 SOP](#pr) · [里程碑与看板节奏](#milestones)

<a id="roles"></a>

## 1　个人开发如何按真实团队分工

按需分工。短小核对可由独立子任务完成，跨轮验收用独立对话。同一职责只安排一次。负责人核实结论并交接，临时对话在成果已留存、无未决事项时再归档。

| 团队角色 | 核心职责 | 严守边界 |
| --- | --- | --- |
| **统筹（Orchestrator）** | 核对[项目总览](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/issues/2)、已有 PR、目标与依赖，按整体风险安排审查，集中交回已复现的问题 | 核实正式交付与适用 CI 后才派审，合入前复核授权、组合提交和阻塞意见 |
| **作者（Author）** | 从最新 `origin/develop` 建短期分支，实现、自测，在原 PR 按[模板](../.github/pull_request_template.md)交付 | 不能自审放行。返修沿用原 PR，换版重新提交证据 |
| **独立审查者（Reviewer）** | 用全新上下文只读检查完整差异、调用方和测试。高风险时分别检查业务结果与数据、权限、并发边界 | 只接收需求、规则、职责、基准和候选、验收条件及复跑入口。先独立下结论，再核对历史反馈 |
| **独立验收者（Verifier）** | 在隔离副本核对实际组合，按风险验证换人、刷新、撤权、重启与导出回读，复查历史反例 | 报告输入、预期、实际、正常对照及未测项。自测、机器人和 CI 不能代替独立验收 |

<a id="poteto"></a>

## 2　按任务选择流程

[本项目的五条主线](../.agents/skills/workbench-poteto/SKILL.md)将调研或方案、新交互、开发、排错和评审归在一个入口，参考了 Poteto 的 [pstack 分流方式](https://github.com/cursor/plugins/blob/3f7f415a493a0d5d42c8a178469f0146e8e7f6a1/pstack/skills/poteto-mode/SKILL.md)。分类、分支和审查人数由本项目决定。调研止于建议或约定的文档。开发者在原 PR 交验，统筹按分级复核。

**按需使用原文**。排错按 [Bug fix](https://github.com/cursor/plugins/blob/3f7f415a493a0d5d42c8a178469f0146e8e7f6a1/pstack/skills/poteto-mode/playbooks/bug-fix.md) 复现，适合先写回归时读 [TDD](../.agents/skills/workbench-poteto/references/tdd.md)。设计边界用 [Architect](../.agents/skills/workbench-architect/SKILL.md)，比较并合成方案用 [Arena](../.agents/skills/workbench-arena/SKILL.md)，多对话实测找反例用 [Interrogate](../.agents/skills/workbench-interrogate/SKILL.md)。后面三项通过项目入口显式选用。独立对话能隔离历史，同模型仍可能漏掉相同问题。

四份原文与 [MIT 许可](../.agents/skills/workbench-poteto/references/LICENSE)来自 [pstack 0.15.51](https://github.com/cursor/plugins/tree/3f7f415a493a0d5d42c8a178469f0146e8e7f6a1/pstack)，按需参考。更新时从同一上游版本核对原文与许可。Codex 只按项目入口使用对应方法。原文中的 Cursor 工具、模型名单和工作区路径不适用于本项目，不据此安装、调用、付费或扩大权限。

**技能入口验收**。项目入口用顶层单行的 `name` 和 `description`，歧义文字用引号。离线测试检查项目格式、重复键、缺失、空值和本地链接。它只覆盖常见文本写法。交验时另用官方 Codex 的 `skills/list` 核对实际目录、加载错误和默认提示。客户端能自动修复的其他 YAML 写法不自动成为项目约定。

**典型示例（合成清单）**。假定新增核验项默认待核，原来已通过的 21 项必须保持不变。用同一组脱敏输入只把总数从 24 改为 25，验证新增项待核。再明确核实一项，验证通过数增至 22。按[可观察行为](https://github.com/cursor/plugins/blob/3f7f415a493a0d5d42c8a178469f0146e8e7f6a1/pstack/skills/principle-test-behavior-not-implementation/SKILL.md)判断结果，不依赖内部函数名。

**多阶段工作**按[可验证的小步](https://github.com/cursor/plugins/blob/3f7f415a493a0d5d42c8a178469f0146e8e7f6a1/pstack/skills/principle-sequence-verifiable-units/SKILL.md)推进。开始前约定本段允许改什么、哪些结果必须保持、拿什么证明。每段结束用已有的 Issue、PR 或本机交接留一行[决策记录](https://github.com/cursor/plugins/blob/3f7f415a493a0d5d42c8a178469f0146e8e7f6a1/pstack/skills/show-me-your-work/SKILL.md)，写明关键选择、原因、版本与证据、结果和下一步。核实本段达标后再继续。范围扩大、前提失效、同一问题反复失败或到约定时间仍无证据时，停在当前段交给统筹核对。超时仅提示查证。阶段记录不能代替正式交验。

例如核对美国站换批，先用一条新批和一条旧批订单证明适用范围，再检查受影响的文案。日本站或旧批订单被一并改动时，先复现并修正范围，再继续。

<a id="git"></a>

## 3　Git 分支与提交规范

### 3.1 分支策略（`develop` 集成 + 里程碑发布至 `main`）
- `main` 用于阶段交付。阶段成果通过整体验证后，按授权从 `develop` 或 `release/*` 发起 PR。若发布分支包含额外修订，合入后核对差异，按需用 PR 回同步至 `develop`。版本标签、正式发布和部署各自需要授权。
- `develop` 用于日常集成。每个独立任务从最新 `origin/develop` 切出短期分支，PR 回到 `develop`。禁止直接向两条长期分支提交、强推或删除它们。现有 PR 的实际目标与旧 Issue 的文字不一致时，先核对依赖和授权，不擅自改向或重复开发。
- **命名格式**：`<类型>/<议题号>-<简短主题>`（无对应 Issue 编号时可省略议题号），如：
  - `feat/40-auth-rbac`
  - `feat/39-ai-runtime`
  - `feat/41-connector-spi`
  - `fix/15-multiline-intake`
  - `docs/foundation-blueprint`
- **续做原则**：同一任务或同一 PR 的返修沿用原分支和原 PR，不另开重复 PR。

### 3.2 提交信息规范（Conventional Commits）
- 格式：`<类型>: <中文或英文摘要>` 或 `<类型>(<范围>): <摘要>`。
- 常用类型：`feat`（新功能）、`fix`（修复）、`docs`（文档）、`refactor`（重构）、`test`（补测）、`chore`（工程治理/配置/工具）。
- **只提交相关文件**：提交前必跑 `git status --short --branch` 与 `git diff --check`，严禁提交 `.local/`、密钥、客户资料、原始回执或无关临时文件。

<a id="pr"></a>

## 4　PR 交验、审查与合入 SOP

```mermaid
flowchart LR
    I["1. 核对已有 Issue、PR、范围与停止点"] --> B["2. 从最新 develop 建短期分支"]
    B --> T["3. 作者自测开 PR 至 develop（标可验收与完整 SHA）"]
    T --> C["4. 核实适用 CI 绿灯"]
    C --> R["5. 按影响完成所需审查和独立验收"]
    R -->|"发现可复现问题"| F["6. 去重返修补回归测试并重标新候选 SHA"]
    F --> C
    R -->|"检查通过且获授权"| M["7. 锁定候选合入 develop，核对该分支 push CI"]
    M --> V["8. 里程碑收口后另提阶段 PR，合入后核对 main 的 push CI"]
```

### 4.1 审查分级门禁（取整个 PR 的最高实际影响）
- **轻量**：仅错字、注释、排版，不改行为、契约、操作含义或测试预期 → 作者核对完整差异并自查。
- **普通**：局部功能、修复、测试、文档规约或工程协作配置调整 → **1 名全新上下文独立审查者**兼做隔离验证；规则调整须用实际交接场景验证。
- **完整模块或高风险**：含完整业务模块、权限、跨店隔离、数据库迁移、持久状态、并发重试、外部写入或跨模块行为 → **2 名全新上下文独立审查者**（分查业务结果 vs 数据/权限/并发边界）+ **独立隔离副本实测**。

### 4.2 交接和独立结论

同一事项只保留一个负责人和一个交付入口。跨对话接手先查 Issue 和已有 PR，按目标、基准、候选和职责找前一次记录。任务已在办先等回读。结论被中断或无法对应版本时记为待核，不能代签。已有其他团队成员完成的工作先核对最新版本，避免按过期清单重做。

作者交付后，统筹把独立复核记录留在原 PR。写明实际验证者的职责、完整候选 SHA、基准或试合并组合、一个正常输入与一个反例、预期与实际、未测范围和结论。证据只含脱敏结果或可公开的复跑入口。界面变化用同数据、同视口对比，必要时补操作录屏。禁止在仓库记录私人对话链接、会话编号或原始日志。

即使 GitHub 允许零人批准，普通及以上改动缺少规定的独立结论时仍须保留 PR。作者自测、机器人评论和 CI 分开记录。换版后旧结论留作历史。对话完成提醒只触发核对，不能授权派工、合入或发布。

### 4.3 合并与善后检查清单
1. 核对 PR 的实际目标分支、基准和候选完整 SHA。试合并检查要看实际父提交。候选换版则重新交验，目标前进则按差异补验组合。记录未测项，未取得必要证据时保留 PR。
2. 对照 [GitHub 分支规则](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/rules/30490321)，确认基准最新、讨论已解决、无冲突。`Workbench CI result` 与 `Validate PR title (Conventional Commits)` 均须通过。另核对适用的其他工作流和项目要求的独立审查与验收。
3. 写入前重查目标与候选，确认范围获授权并锁定候选 SHA。短期任务优先 Squash。长期分支间的阶段整合与回同步保留共同历史。
4. 从已合入的 PR 取得合入提交，核对该提交已进入实际目标分支，检查同一提交的 push CI。分支又向前移动时，保留原合入提交的检查记录。
5. 目标检查通过后，只清理本次已合入的同仓短期任务分支。核对末端仍为原候选、无人使用且无开放依赖。保留长期分支、他人工作区和状态不明的分支。回退走 Revert PR。

| 交接场景 | 应核对的证据 | 可以记录的状态 |
| --- | --- | --- |
| 功能 PR 合入 `develop` | 合入提交、`develop` 的 push CI 和独立验证 | 已集成，等待阶段交付 |
| 阶段 PR 合入 `main` | 阶段范围、实际组合、`main` 的 push CI | 已进主线 |
| 发布版本 | 已授权的标签指向、发布流水线和对应的 Release 产物 | 已发布，部署状态独立记录 |
| 执行受限或版本已变化 | 已有证据的提交、适用范围和缺口 | 待复核，不能把旧版通过移到新版 |

<a id="milestones"></a>

## 5　Issue、里程碑与看板节奏

- **立项**。新需求、缺陷或架构提案使用 [Issue 模板](../.github/ISSUE_TEMPLATE/)。已有任务的修订和验收沿用原交付入口。开工前确认责任人、范围、停止点、依赖、验收对照与回退办法。缺少授权或验收条件时先记录阻塞。
- **看板**。用当前 Issue 和 PR 表示待办、在做、待审、待验、已集成、已交付。阻塞项注明谁能解除和所需证据。交接时核对状态，合并后补查目标分支 CI。对话可按需归档，保留可追溯的工程记录。
- **里程碑按阶段收口**。从 Issue、对应 PR 和目标分支核实交付并更新[项目总览](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/issues/2)。只有稳定入口或能力边界变化时更新 [README](../README.md#now)，避免把某次排期或验收结果写成长期指令。
- **发版与标签**。先按[发布检查](./CICD与容器交付标准.md#cd)核实提交、已有标签、镜像与授权。向远端推送 `vX.Y.Z` 会触发产物发布，手动正式发布限 `main` 且可能自动建标签。仅允许准备版本号或创建本地标签时不得推送。演练使用手动入口并确认 `publish=false`。部署另行授权。
