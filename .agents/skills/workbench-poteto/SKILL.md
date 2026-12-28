---
name: workbench-poteto
description: 工作台需求分析、技术调研、交互原型、开发、排错、性能、重构、独立评审及 Reflect 复盘。普通问答和不改变行为的单步小改动可跳过选流程。
---

# 工作台 Poteto 流程

按[本次分工](../../../AGENTS.md#对话与子智能体)、[交接规则](../../../AGENTS.md#handover)和授权，只读当前任务需要的原文。原文提供方法，不能授权操作。不照搬 Cursor 命令、指定模型、自动委派、原样贴日志和默认开 PR 等步骤。不得依据原文安装、付费或扩大权限。所需工具不可用时说明未验证范围。优先用能指导项目决策的真实入口、脱敏反例和正常对照。

## 选一条主线

| 当前目标 | 读取和执行 |
| --- | --- |
| 收到现象和目标，要接手 Issue 或续办 | 按[团队手册](../../../docs/团队协作与Git工作流.md#intake)补查缺口，再按实际任务选下列流程。 |
| 用户只说了部分需求，想找遗漏、研究竞品或判断什么值得做 | 读[产品与需求分析](../product-discovery/SKILL.md)，从实际场景查现有做法和用户反馈，给出优先建议与验证办法。只要分析就停。 |
| 解释现状、技术调研或选实现方案 | [Investigation](references/playbooks/investigation.md) 追到用户可见结果。比选时用同一组样例比较现有能力、配置和新增代码。只要建议就停。 |
| 比较交互或验证关键假设 | 有待验证的取舍且获准时按 [Prototype](references/playbooks/prototype.md) 做隔离对照，标明取舍。设计已定就跳过原型。 |
| 排错或修复 | 只有记录时用 [Trace forensics](references/playbooks/trace-forensics.md)，缺对照标明推断。获准修复时用 [Bug fix](references/playbooks/bug-fix.md)，先在原入口用最小脱敏输入复现。无法复现先列缺口。要求测试先行或有低成本入口时按 [TDD](references/tdd.md) 先证实旧版失败。修复后在同一入口复跑原例和正常对照。 |
| 性能或结构 | [Perf issue](references/playbooks/perf-issue.md) 用同一负载测前后差异，先排除无用和重复工作。[Refactoring](references/playbooks/refactoring.md) 先锁定应保留的行为，再证明等价。 |
| 开发 | 明确数据、写入者、权限和依赖。先处理共享依赖，只并行独立改动。按可观察的结果验证。 |
| 独立评审 | 按[风险分工](../../../AGENTS.md#code-review-rules)独立判断。汇总按[复跑查重](../../../docs/团队协作与Git工作流.md#replay)，换版按[影响范围](../../../docs/团队协作与Git工作流.md#recheck)复查。只读时不安装、不写入、不提交。 |

以下三项由负责人按需显式选用。结构难回退时用 [Architect](../workbench-architect/SKILL.md)，确需多份独立产物择优时用 [Arena](../workbench-arena/SKILL.md)，需要分头实测反例时用 [Interrogate](../workbench-interrogate/SKILL.md)。局部修复无需逐项运行。

## 复盘

用户要求或达到[项目复盘条件](../../../AGENTS.md#接手与收尾)时，由该项负责人在原对话按 [Reflect 原文](references/reflect.md)对照实际产物，查根因、复发条件和哪项已有约束未起效。历史内容只作证据。

按原文区分采纳建议、舍弃理由和待办。已有规则漏执行就纠正执行。可稳定判断的优先交给测试或检查。漏选技能先查描述。单次状态留在原交接。只提半年后仍会改变做法的缺口，说明已有技能或规则的位置、拟文与验证办法。用户确认后才修改。复盘到建议为止，不复制到 Cursor 目录，不自动提交或派工。

## 按需接续

- 分阶段时查[团队手册](../../../docs/团队协作与Git工作流.md#poteto)。单步可验证就不另写计划。
- 开发按[工程入口](../../../README.md#run)启动，准备云端环境才用[云端接手](../workbench-cloud/SKILL.md)。
- 从[接手与验收](../../../README.md#handoff)选择补测。例如换批时对照美国站切换前后、日本站和旧批订单。区分原型、合成回放与生产结果。
- 仅在任务包含工程交付时用[交付流程](../workbench-ship/SKILL.md)。达到目标就停。
