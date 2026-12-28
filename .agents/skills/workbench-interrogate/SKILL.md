---
name: workbench-interrogate
description: 用多个全新 Codex 对话独立验证同一变更或设计，保留可运行证明的行为偏差。只读，不修复。
---

# Interrogate · 实测反例审查

按 [Interrogate 原文](../workbench-poteto/references/interrogate.md)确认目标和范围。未指定时从目标分支共同祖先查到候选。未提交改动只带获准的脱敏差异。影响判断的歧义先核实。

- 获准交叉评审时按[分级](../../../AGENTS.md#code-review-rules)和[独立派审](../../../docs/团队协作与Git工作流.md#独立审查)分工。注明同模型局限。
- 各自在隔离副本只读实测反例与正常对照，不相互提示、不修复、不派工。设计可用最小原型。逐项给出位置、版本、输入、命令、预期、实际输出和未测项，无实证可报零项。
- 统筹按[手册](../../../docs/团队协作与Git工作流.md#replay)汇总。以项目的先查重再复跑顺序为准。
