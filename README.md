# AI 运营工作台

跨境电商团队用同一份商品资料核对文案和客户问题。**美国站的理线架换批后，夹持上限从 35 mm 降到 32 mm。买家问，35 mm 的桌板还能装吗？**

运营要找出美店哪些英文句子和图片该改，保留日店仍然适用的文案。客服要先查这笔订单的实物批次。新批超限，旧批只确认厚度符合，缺少批次证明就先追问。

[看客服如何查证](./docs/screenshots/inquiry.png) · [只读预览](#run) · [动手换批和交接](#demo) · [查看早期原型](#prototype)

![美店规格变更待办 US-103。两版说明书的上限分别是 35 和 32 mm，供货切换时间还待核实。](./docs/screenshots/us-103-preview.png)

这是**切换前**的合成样例。新说明书获批后，现售答复仍要看供货何时切换。工作台在协作演示中用固定响应模拟 AI 提取和拟答，由人核对、采纳和交接。演示不会发布商品、发送消息或修改真实订单。

<a id="now"></a>

## 现在做到哪一步

GitHub 默认分支 [main](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/tree/main) 用于阶段交付，日常开发用 [develop](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/tree/develop)。进度见[项目总览](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/issues/2)，版本差异见[变更记录](./CHANGELOG.md)，正式产物见 [Releases](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/releases)。

[商品路径](./docs/商品路径验收.md)和[问题处理](./docs/R1B阶段验收.md)记录了当时版本的本地合成验收。真实模型质量与计费、生产身份源、外部系统同步、云端部署、渠道结果和[商家收益](./AI运营工作台-PRD.md#value)各需单独验证。

## 体验工作台

| 想做什么 | 选哪个入口 | 能看到什么 |
| --- | --- | --- |
| 免安装看操作 | [运营、客服与手机截图](./docs/工作台入口.md#在-vue-工作台复查) | 查原文、找来信、返回列表 |
| 查样例和服务状态 | [日常预览 `dev`](#run) | 只读待办和本机服务检查 |
| 换人接手或改稿 | [协作演示 `demo`](#demo) | 用临时口令登录，两个标签页共享本轮数据 |
| 没有 Docker | [纯静态演示](#static-preview) | 只看布局和样例，无法确认服务状态 |
| 比较早期设计 | [浏览器原型](#prototype) | 模拟审批与工具调用，不与工程共享数据 |

<a id="run"></a>

## 启动工程

**用 ZIP 体验**时，先在 GitHub 文件列表上方[选择分支](#now)，想试开发版就选 `develop`。再点「Code → Download ZIP」，解压后进入包含 `tools/` 的根目录。

**首次接手开发**时，安装 Git 后直接克隆开发分支。

```sh
git clone --branch develop https://github.com/tanghui-sydk007/ecommerce-ai-workbench.git
cd ecommerce-ai-workbench
```

以下命令从仓库根目录运行。Linux 可将 `python` 换成 `python3`。

运行 `dev` 或 `demo` 前，准备 Python 3.12、JDK 21、Node.js 24.15 及以上的 24.x、npm、Docker 和 Compose 2.17 以上。Linux 还需 `unzip`。启动 Docker。多份工程并行时先[分配独立端口](./docs/本机运行与验证.md#ports)。

### 日常预览

```sh
python -I -B -X utf8 tools/dev.py dev
```

首次启动会下载依赖和镜像。等 Vite 就绪，在本机打开终端显示的「开发页面」，默认是 [5173 端口](http://127.0.0.1:5173/)。

1. 从「我的待办 → 我负责」打开「美国站 B 款夹持上限变更」（US-103），点「对照原文」，查看两版说明书。
2. 关闭原文，按 Ctrl K 搜索 CS-204，查看还缺哪项证明。点「返回我的待办」回到原筛选列表。切换样例身份只影响当前标签页，不授予后端权限。
3. 从侧栏打开[服务状态](http://127.0.0.1:5173/#/health)，点击「重新检查」。显示「服务已就绪」说明 Java 存活、应用就绪（含 PostgreSQL）和 Redis 缓存三项都通过。

按 Ctrl+C 退出前后端。用 `python tools/dev.py stop` 停止开发数据库和缓存，保留数据库卷。

<a id="demo"></a>

### 本机协作演示

先按[工程要求](#run)准备环境并启动 Docker。`dev` 与 `demo` 默认共用 18080 端口。若已启动 `dev`，先退出它。

```sh
python -I -B -X utf8 tools/dev.py demo
```

在两个独立的浏览器标签页中打开终端打印的「本机协作演示」地址，默认是 [18080 端口的协作工作台](http://127.0.0.1:18080/?demo=1#/inbox)。分别使用海岬家居的两份临时口令。只用合成资料，不保存口令或终端日志。停止脚本会清除本次临时服务和数据。

- **试一次交接。** 林夏打开「美国站 B 款夹持上限变更」（US-103），提取规格、确认草稿并转交陈默。陈默刷新待办，检查原文和草稿，再从 CS-204 拟写追问。[查看两人的操作截图](./docs/共用骨架验收.md#按同一顺序复查两条记录)。
- <a id="第一个业务版本的演示路径"></a>**重现首页的换批。** 停止脚本并重新运行 `demo`，从空白演示开始。按[审定与供货步骤](./docs/商品与内容.md#review)导入换批样例，先交付英日两份稿，再切换美店供货。检查[换批清单](./docs/商品与内容.md#cutover)，用[员工试问](./docs/商品与内容.md#questions)比较现售、旧批和缺证三种答复。

<a id="static-preview"></a>

### 纯静态演示

**4173 静态页不能协作。** 即使已启动 `demo`，右上角「进入协作演示」仍会向 4173 请求数据。要试交接，请[启动 `demo`](#demo)，再另开浏览器标签页，访问终端打印的协作地址（默认端口 18080）。

只需[上述版本](#run)的 Node.js、npm 和 Python。已有最新 `frontend/dist` 时可跳过前四行。

```sh
cd frontend
npm ci
npm run build
cd ..
python -m http.server 4173 --bind 127.0.0.1 --directory frontend/dist
```

打开[静态首页](http://127.0.0.1:4173/)，按[日常预览](#run)的前两步查看原文、搜索来信。静态服务不转发后端请求，服务检查返回 404 属于预期。要检查服务，请用 [`dev`](#run)。

<a id="prototype"></a>
<a id="继续打磨-ai-能力中心"></a>

### 早期原型

保留解压后的整个 `prototype/` 目录，再用浏览器打开 `index.html` 或 `capabilities/index.html`。GitHub 上的 HTML 链接显示源文件。[查看原型操作与启动方法](./docs/工作台入口.md#prototype)。

### 试用时怎样对照成本

打开[试用成本对照页源码](./review/trial-cost.html)，点击「Download raw file」下载后用浏览器打开。先看合成示例，再按[对照方法](./docs/工作台入口.md#cost)输入汇总数字。刷新后清空，不填写客户资料或原始回执。

## 按问题查资料

- 先看[工作台布局](./docs/工作台入口.md)、[产品需求](./AI运营工作台-PRD.md#decision)与[商品范围](./AI运营工作台-PRD.md#goods)。对照[换批时序](./docs/核心业务模型.md#timeline)、[业务反例](./docs/核心业务模型.md#review)和[两站稿件](./docs/商品与内容.md#copies)。
- 查[模块边界](./docs/技术架构与选型.md#modules)、[运行架构](./docs/技术架构与选型.md#architecture)、[Redis 职责](./docs/技术架构与选型.md#redis)、[数据关系](./docs/数据模型.md#facts)与[公共底座](./docs/顶层蓝图与公共底座.md)。
- [外部接入契约](./docs/外部接入契约与沙箱.md)与 [Odoo 沙箱](./ops/sandbox/README.md)单独验证。日常开发和集成验收无需启动沙箱。
- 部署前核对[容器模板](./ops/delivery/README.md)、[预览换版与回退](./ops/delivery/preview/README.md)及[发布检查](./docs/CICD与容器交付标准.md#cd)。发布、推镜像和部署分别确认授权与结果。

<a id="handoff"></a>

## 在本机或云端接手

<a id="coordination"></a>

### 多个对话如何一起做一件事

按[仓库约定](./AGENTS.md#接手与收尾)确认授权、暂停项和停止点。先查[在审 PR](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/pulls)、[分工](./AGENTS.md#对话与子智能体)与[团队手册](./docs/团队协作与Git工作流.md)中的[交接示例](./docs/团队协作与Git工作流.md#roles)。续做沿用原 PR，保留本地改动。禁止执行代码时只查文件、Git 和已有记录。

ZIP 不含提交历史。核对版本时，在 [Git 克隆目录](#run)运行 `git status --short --branch` 和 `git rev-parse HEAD`，对照待验分支和完整提交号，确认本地改动。

需要补全需求时看[产品与需求分析](./.agents/skills/product-discovery/SKILL.md)。按[工作流程](./.agents/skills/workbench-poteto/SKILL.md)选择任务入口。代码见[前端](./frontend/src/)、[后端](./backend/src/main/)和[启动脚本](./tools/dev.py)。

<a id="其他工程命令"></a>

### 开发与验收

获准执行时，交付前在根目录运行默认离线检查。无需联网、密钥或数据库。

```sh
python -I -B -X utf8 validation/check.py
```

它核对核心文件、[验收包](./AI运营工作台-验收样例.zip)、模型题、局部回放和阶段检查入口。阶段通过须按 [PRD 第 8 章](./AI运营工作台-PRD.md#acceptance)另行实测。

- 按[改动范围](./AGENTS.md#哪些检查要重复做)和[业务风险](./docs/核心业务模型.md#iteration)补测。查[构建、集成与无 Docker 配置](./docs/本机运行与验证.md)及 [AI 评测记录](./docs/技术架构与选型.md#ai)。跑浏览器专项前先[准备 Playwright 和 Chromium](./docs/本机运行与验证.md#browser)。
- 启动工具和技能入口测试需要 Git。先用 `git --version` 确认可用，再运行 `python -I -B -X utf8 -m unittest discover -s tools`。技能加载见[团队手册](./docs/团队协作与Git工作流.md#skills)。

<a id="us-cases"></a><a id="美店换批后的两单投诉"></a>

**美店换批** · [两单投诉分别结案与重开](./docs/业务专项复查.md#us-cases) · [共享纠正](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/issues/16)

<a id="cases-check"></a><a id="日店客服问题与交接15"></a><a id="复跑日店专项15"></a><a id="display"></a><a id="页面与素材核验14"></a>

**日店核验** · [客服交接](./docs/业务专项复查.md#jp) · [日店复跑](./docs/业务专项复查.md#cases-check) · [页面与素材](./docs/业务专项复查.md#display)

<a id="collaboration"></a><a id="复跑共用骨架验收8"></a><a id="access"></a><a id="商家与店铺隔离4"></a><a id="revisions"></a><a id="来源对象修订和操作记录5"></a>

**共用能力** · [交接和固定响应](./docs/本机运行与验证.md#browser) · [权限隔离](./docs/业务专项复查.md#access) · [来源与修订](./docs/业务专项复查.md#revisions)

### 在 GitHub 查看验收结果

在原 PR 的 **Checks** 查看最新提交的 **Workbench CI result**。对照[工作流](./.github/workflows/ci.yml)、[检查选择器](./tools/ci_scope.py)与[运行记录](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/actions)核实实际作业。按[交付检查](./.agents/skills/workbench-ship/SKILL.md)和[交验步骤](./docs/团队协作与Git工作流.md#pr)记录版本、结果和未测范围。

### Codex Cloud 接手

按[云端接手](./.agents/skills/workbench-cloud/SKILL.md#准备工程)核对环境和快照。查看[环境准备与模型试调边界](./docs/本机运行与验证.md#cloud)。本机改动、浏览器状态和私人回执不会随 Git 同步。
