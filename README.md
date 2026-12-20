# AI 运营工作台

跨境电商团队核对商品规格、内容与客服答复的个人项目。目前有[产品需求](./AI运营工作台-PRD.md)、[交互原型](./prototype/index.html)和[合成验收材料](./AI运营工作台-验收样例.zip)，还没有上线服务。原型下载后用浏览器打开，交互状态保存在当前浏览器中。

## 从本机或 Codex Cloud 开始

在仓库根目录运行下面的命令。建议使用 Python 3.12，只用标准库。无需密钥、Docker、数据库或第三方服务。Linux 使用 `python3`，Windows 用 `python` 替换命令中的 `python3`。

```sh
python3 -I -B -X utf8 validation/check.py
```

这条命令检查核心文件、样例包完整性、模型题目和两种商品的局部规则回放。它不会发送网络请求。检查通过仅说明这些验证可以运行。68 个公开样例仍是待逐项实现的验收材料，不能按已通过计算。

## 把任务交给云电脑

在网页或桌面版 Codex 新开任务，选择 **Work in → Cloud**。若有 **Default environment** 可直接选用，也可以选已获授权的环境。第一次发送下面这段即可。

> 请在云端打开 tanghui-sydk007/ecommerce-ai-workbench 的 main 分支，先读 AGENTS.md 和 README.md，核对提交号，运行默认离线检查。回报实际分支、提交号、检查结果和缺失项。不要调用付费接口、改动文件或推送。

看见云端提交号与 GitHub 对应版本一致，且离线检查通过，就完成了项目接入。若仓库不可见，先核对登录账号、GitHub 连接和环境允许的仓库。参见 [Codex Cloud 环境说明](https://learn.chatgpt.com/docs/environments/cloud-environments)。

继续同一云任务可以保留该任务中的文件。换到本机或另一云任务前，把需要交接的修改提交并推送到获准的分支，记下分支与提交号。接手方先检查现有改动，再获取对应版本。不要在两端同时编辑同一分支的同一文件。未推送的本机改动、浏览器状态、后台进程和本机密钥不会跟随 Git 同步。

## 需要新模型响应时才配置

默认检查不调用模型。若确实需要一次真实模型连通测试，在支持 **HTTP secrets** 的云环境中配置 `DEEPSEEK_API_KEY`，值填项目专用 Key，允许域名只填 `api.deepseek.com`。同时确认环境网络策略允许该域名。不要在聊天、仓库、安装脚本或命令行里填写真实值。[网络密钥与环境变量的区别](https://learn.chatgpt.com/docs/environments/cloud-environments#configure-environment-variables-and-network-secrets)

以下命令显式发出一次可能计费的合成请求。只在需要且已授权时运行。单个工作区内有回执就停止。新云任务可能没有旧回执，切换环境后先确认是否已跑过。

```sh
python3 -I -B -X utf8 validation/check.py --deepseek-pilot
```

本机也能从进程环境读取同名变量。Windows 原有加密保存方式仍由 [deepseek.ps1](./validation/deepseek.ps1) 单独管理。两种来源互不复制，云端无需读取 Windows 文件。回执不提交 Git。

## 下一项业务验证

先做规格变更核对。模型找原文和字段，程序复核单位及区间，审核员确认后让运营与客服分别回读。首轮出现过四类重复错误，先用以下情况检验修复。

| 情况 | 应有结果 |
| --- | --- |
| 14 mm 对比最低 15 mm | 不符合，不能因模型字段标为符合而放行 |
| 杆径 30 mm，规格严格小于 30 mm | 不符合，同时测试包含端点的反例 |
| 现款定稿上限 29 mm，待核图写 33 mm | 只提示对应位置，保留正确的旧款内容 |
| 人工稿 4.5 kg，核准值 4500 g | 同一适用范围内保留人工稿 |

另测版本不明时追问，缺少依据时转人工。与共享表和既有工具对照，按 [PRD 第 9 章](./AI运营工作台-PRD.md#value) 决定扩展范围。
