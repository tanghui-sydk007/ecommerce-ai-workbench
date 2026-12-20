---
name: workbench-cloud
description: 在 AI 运营工作台的 Codex Cloud 新任务、环境模板准备、云端构建受阻或完整集成验收时使用。检查项目工具链、安装缺失依赖、验证 PostgreSQL 和 Redis，并区分普通任务与已发布环境。
---

# 云端接手

从仓库根目录执行[接手检查](../../../README.md#handoff)。确认实际检出的提交，接续 PR 时以该分支为准。保留既有改动，禁止重置工作区。仅请求检查状态时只报告已有证据。

## 准备工程

使用 Linux x86_64、Python 3.12、Node.js 24.15 以上的 24.x、npm、Git、unzip 和 Docker Compose 2.17 以上。首次安装需要能访问依赖源。无需模型账号、店铺授权或生产数据库。

| 本次目标 | 在根目录执行 |
| --- | --- |
| 准备开发或填写安装脚本 | `python3 -I -B -X utf8 ops/codex/setup.py` |
| 首次完整验收 | `python3 -I -B -X utf8 ops/codex/setup.py --verify` |
| 已配置的工作区复测集成 | `python3 -I -B -X utf8 tools/dev.py verify` |
| 无 Docker，仅需编译 | `python3 -I -B -X utf8 ops/codex/setup.py --no-docker` 后运行 `python3 -I -B -X utf8 tools/dev.py build`，标明集成未测 |

[准备脚本](../../../ops/codex/setup.py)复用[项目启动工具](../../../tools/dev.py)。如需开发预览，按[工程入口](../../../README.md#run)启动 `dev`，检查页面和服务状态。查看静态原型只用 README 的预览命令。不要把依赖安装放在每次服务启动前。

安装失败时定位到下载、证书、代理、编译或容器步骤。保留 TLS 校验，禁止把代理口令、密钥、私人设置及数据卷带进模板。不要用跳过失败步骤的方式报告验收通过。

## 用户要求保存为模板时

在环境设置会话中核对草稿，选择此仓库和仅自己可用的范围。把上表的安装命令写入安装脚本，启动说明引用[工程入口](../../../README.md#run)。先验收，再检查工作区和快照中会保留的文件。保留用户原有访问范围，不添加凭据。让所有者审阅并完成发布。

普通任务中只报告已就绪的工具和实测范围。只有看到发布成功，并在选择该模板的新任务中核对仓库版本、项目技能和构建结果后，才报告模板复用通过。
