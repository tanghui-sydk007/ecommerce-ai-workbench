# AI 运营工作台

面向跨境电商团队。商品规格变了，运营要找齐该改的文案，客服要按客户实际拿到的那一批答复。

<a id="now"></a>

## 现在做到哪一步

先查[项目总览](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/issues/2)、[在审 PR](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/pulls)和[分工](#coordination)。日常开发从最新 `origin/develop` 开始，阶段交付看 `origin/main`。续做沿用原 PR，核对实际目标分支和候选提交。

| 要做什么 | 从哪里开始 |
| --- | --- |
| 开发和预览 | [日常开发与预览](#run) · [本机协作演示](#demo)（独立 PostgreSQL 和 Redis） · [代码与业务资料](#按问题查资料) |
| 接手和验收 | [核对版本、运行离线检查并选择补测](#handoff)。[团队手册](./docs/团队协作与Git工作流.md#pr)说明如何在原 PR 交验。 |
| 核对版本 | [变更记录](./CHANGELOG.md)区分已集成和已进主线的改动。正式产物查 [GitHub Releases](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/releases)。 |
| 部署和回退 | [容器部署模板](./ops/delivery/README.md) · [协作预览换版与回退检查](./ops/delivery/preview/README.md) · [发布前检查](./docs/CICD与容器交付标准.md#cd)。发布、镜像推送与部署分别核实授权和实际结果。 |
| 验证外部接入 | [Odoo 沙箱与离线契约检查](./ops/sandbox/README.md)。日常开发和集成验收无需启动沙箱。本地 HTTP 冒烟和沙箱回放只验证对应链路。 |

本地合成验收只覆盖对应版本。真实模型质量与计费、生产身份源、真实外部系统同步、云端部署、渠道回执和[商家收益](./AI运营工作台-PRD.md#value)需要各自的证据。

## 体验工作台

**[日常预览](#run)用 `dev` 同时启动前后端。** 桌面首页「我的待办」展示只读样例，「服务状态」读取实际运行情况。切换右上角的身份只改变当前标签页可见的样例，不会登录或获得后端权限。

从「我负责」打开 US-103，对照两版说明书。按 Ctrl K 搜索 CS-204，查看缺少的批次证明，再返回筛选列表。手机先选事项，再从详情返回。查看[布局比选和操作截图](./docs/工作台入口.md)。

在[本机协作演示](#demo)中，从 US-103 走完[资料导入、审定、英日出稿、试问和本地交付](./docs/商品与内容.md)。美国站换批后，检查哪一句需要改，再给客服一份旧批实物证明，核对为什么答复不同。[共用骨架](./docs/共用骨架验收.md)的交接、草稿和固定响应仍可单独试用。

只看工作台布局时可用[纯静态演示](#static-preview)。查看早期设计时，打开[AI 能力中心](./prototype/capabilities/index.html)或[商品业务原型](./prototype/index.html)。两份原型都使用合成资料，操作只保存在当前浏览器，与正式工程不共享数据。

### 继续打磨 AI 能力中心

检出仓库后，用浏览器打开 `prototype/capabilities/index.html`。复制原型时保留整个 `prototype/` 目录，两个页面共用[厚度换算和范围判断](./prototype/thickness.js)。也可以在仓库根目录运行以下命令，Windows 可将 `python3` 换为 `python`。用运行命令的电脑上的浏览器打开 [AI 能力中心预览](http://127.0.0.1:3000/capabilities/)。服务只提供原型目录，无需数据库、模型密钥或安装前端依赖。

```sh
python3 -m http.server 3000 --bind 127.0.0.1 --directory prototype
```

右上角「体验流程」可以直接进入各个场景。[查看目录截图](./prototype/screenshots/capabilities.png)。页面使用[样式](./prototype/capabilities/center.css)和[交互逻辑](./prototype/capabilities/center.js)，修改后刷新即可。工具、技能、资源和提示词共用目录。服务同步、模型策略、灰度和审批均为模拟。

- **从客服待办开始**。选择「完成客服查证」，打开「安装条件查证」并核对。美国站 CS-204 缺少批次证据，应提示补证。编辑草稿并带回待办，刷新后应能找到它。到「运行监控」检查引用的版本和采用情况。
- **从版本发布开始**。选择「比较版本」并运行评测。初始库存查询 v1 无法满足库存简报的版本要求，候选 v2 的两条样例应通过。灰度给客服后，商品核对助手仍应使用 v1。撤销依赖授权后，相关旧试跑不能用于全量发布。
- **核对安装条件**。安装查证的九条评测从待办文本开始。已证实 B1 时，35.1 mm 超限，3.5 cm 仅厚度符合，缺单位时追问。准备好前端依赖后，在仓库根目录运行 `node --test prototype/fit.test.cjs`，复查两个页面和同类技能的独立授权。
- **典型示例（合成数据，原型对照）**。对照商品核对和客服查证两个助手，检查能否复用同一套商品规格和资料授权。比较缺证、撤权、恢复后的实际结果，保留手工处理入口。真实模型质量和真实渠道写入尚未验证。

回看取舍时可打开[工作台布局比选](./prototype/capabilities/alternatives/workbench.html)和[能力中心入口比选](./prototype/capabilities/alternatives/center.html)。这两份早期方案只作对照，继续迭代使用上面的整合版。

<a id="coordination"></a>

### 多个对话如何一起做一件事

想法还不完整时，在项目对话里说「客服总要反复问客户批次。看看别人怎么做，帮我找出遗漏，先给建议。」[Poteto 工作流](./.agents/skills/workbench-poteto/SKILL.md)会转到[产品与需求分析](./.agents/skills/product-discovery/SKILL.md)。也可以直接用 `$product-discovery`。只要分析时，建议留在原对话。

按[分工规则](./AGENTS.md#对话与子智能体)选接手人。以美国站换批为例，按需要选择一种说法。

| 交办方式 | 可以这样说 |
| --- | --- |
| 用户直派 | 在核心开发对话里说「查一下美国站换批为什么改了日文稿。只定位，先别修。」 |
| 统筹按方向接续 | 「请统筹找原来的核心开发查换批问题，让产品设计核对页面提示。先给结论。」 |
| 统筹亲办 | 「请统筹亲自对照两版规格，列出受影响的文案，先别改稿。」 |

按需找其他方向。AI 评测可用合成响应区分漏改和误改，另列[真实模型评测](./AI运营工作台-PRD.md#acceptance)，付费前核对授权。工程维护可定位 CI 首个失败。独立验收按[风险分级](./AGENTS.md#code-review-rules)在隔离副本复验。

**避免重复开发。** 先查[在审 PR](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/pulls) 的关联 Issue、分支、文件和已有负责人。续做和返修沿用原 PR。换人或续办见[交接规则](./AGENTS.md#handover)和[示例](./docs/团队协作与Git工作流.md#roles)。

### 试用时怎样对照成本

下载[试用成本对照页](./review/trial-cost.html)，用浏览器打开。按[产品需求第 9 章](./AI运营工作台-PRD.md#value)分别试一批商品变更和一组相似投诉。先看合成示例，再清空当前场景，给三种方法填写同一范围内的汇总数字。页面无需登录或联网，切换场景保留本次输入，刷新或关闭后不保存。不要填写订单号、客户资料或原始回执。

每个核验点只记一次。只填有依据的通过与错误数，余项自动待核。先核查错误和未核项，再看单项成本。外部等待不折算为人工，额外返工不重复计费。零通过时不算单价，若尚有待核项先列已投入金额，全部核完仍无通过才列失败成本。示例不能证明实际商家节约了费用。

安装 Python Playwright 和 Chromium 后可在仓库根目录运行 `python3 -I -B -X utf8 validation/trial_cost.py`。使用系统浏览器时追加 `--chromium /usr/bin/chromium`。脚本直接加载单页原文，在断网环境复测桌面和手机宽度。

<a id="demo"></a>

### 本机协作演示

备好[工程环境](#run)，在仓库根目录运行 `python -I -B -X utf8 tools/dev.py demo`。已有最新合包可加 `--skip-build`。分别在两个独立标签页打开[协作工作台](http://127.0.0.1:18080/?demo=1#/inbox)，使用终端里海岬家居的两份临时口令。改过端口时以终端地址为准。

1. 林夏从「我负责」打开 US-103，核对 B2 说明书，点「提取规格」，检查 15–32 mm 和换批缺口。将候选带入草稿，核对后确认采纳，转交给陈默。
2. 陈默刷新待办，查看交接原因、期限、依据和已保存的草稿。退回后同事可以重新认领。打开 CS-204，点「拟写答复」，确认先追问包装批次。
3. 将本次运行改成「模拟超时」再拟答，手工保存内部稿。点「模拟迟到结果」，比较两版。也可以选「关闭模型」，直接手工处理。不会发送、发布或审批。
4. 退出后用青屿家居口令复查。商家之间不共享记录。协作模式下口令暂存在标签页，退出即清除。停止启动脚本会清理本次服务和数据。请勿保存终端日志或输入真实资料。

默认 `dev`、`run` 和普通 JAR 关闭协作接口。仅本机 `demo` 在回环地址启用[临时账号](./backend/src/main/java/io/github/aiops/workbench/demo/DemoAccounts.java)和[独立授权迁移](./backend/src/main/resources/demo/V1000__local_accounts.sql)。口令对应服务端确定的商家和用户。链接、预览身份和请求参数不能授予权限。`demo` 不接受外部库。

另开一次空白演示，按[换批操作步骤](./docs/商品与内容.md#review)从 US-103 进入「商品资料核对」。先登记旧批供货并交付两份稿，再切换美店供货。按[专项脚本](./validation/products.py)复跑时，用最新合包执行 `python3 -I -B -X utf8 validation/products.py --bulk`。浏览器准备方法同下方共用骨架验收。

换批后从「多语言稿件」打开[换批清单](./docs/商品与内容.md#cutover)，核对两站稿件中要改、保留和缺证的位置。在「页面与素材核验」登记一次实见，复制售后链接，由有权同事打开同一记录。用最新合包执行 `python3 -I -B -X utf8 validation/cutover.py`，复查旧单、日文手稿、页面回退和撤权。

复跑 [R1A 逐项验收](./docs/商品路径验收.md)时，运行 `python3 -I -B -X utf8 validation/r1a.py`。它会在临时目录独立构建和验证，使用同一成品重启、换人和撤权，在 `.local/validation/r1a-*/results.json` 留下逐项结果。已有系统 Chromium 可加 `--chromium /usr/bin/chromium`。下方离线检查只核对样例与检查入口，不计入实测通过数。

[待办](./backend/src/main/java/io/github/aiops/workbench/assignment/Assignments.java)按原对象保留唯一位置和交接历史。认领与变更按当前授权、预期修订和请求号核对。失去办理权后，同事可重新认领。[共用执行器](./backend/src/main/java/io/github/aiops/workbench/generation/Generations.java)只在当前处理人发起时运行两种[固定响应](./backend/src/main/java/io/github/aiops/workbench/generation/FixedCapability.java)。Redis 负责限流，PostgreSQL 保存任务、尝试、预算和人工版本。每个商家每天按 UTC 分配 100 个模拟单位。结果未知先保留额度，核对回执前不能重发。候选和手工稿分开保存，迟到结果仅供对比。

执行 `python -I -B -X utf8 tools/dev.py verify` 检查成品默认拒绝访问和隔离演示下的两条交接路径。外部测试库跳过演示专用迁移和演示 HTTP 场景。对照 `57fb098` 尚无可比的交接或生成耗时。查找 `Assignment list + detail P95`、`Generation P95` 查看服务实测，固定响应无法评估真实模型质量、耗时或费用。

<a id="us-cases"></a>

### 美店换批后的两单投诉

进入[本机协作演示](#demo)，在「我的待办」从已授权店铺选择美国站。首页样例身份不授予协作权限。运营从 US-103 导入换批样例，按[供货切换步骤](./docs/商品与内容.md#review)审定厚度、登记美店供货。换批清单可直达图二核验。客服从「我的待办」或「问题处理」进入「美店投诉工单」，同步两次应只有两单。全程使用合成资料，不发送消息。

美店现售上限取本站当前有效的单批供货和获准用于文案的完整厚度区间。供货缺失、混供、审批不完整或实物标签与现售不符时，暂缓关联错图。实物以本单证据判断。未知实物仅作疑似共因，不能据此结案。供货变更后需复核原关联，原结案历史保留。

1. 打开 US-U1、US-U2，分别关联图二核验。两单指向同一目标，只有 U1 的实物标签已核。各自核对沟通结束凭据，两单都应保持未结案。
2. 在 U2 查看本单发货补证。拣货复核单对应 U2-1，订购 B 而实发 A。解除这一单的错图关联，单独核实错发，再确认本单结案。也可先办 U2，直接在「查看本单发货补证」中转查本单错发，无需先关联改图。核实错发和核对沟通缺一不可，不承诺补发。
3. 运营从 US-103 选择「核对美店图二」，或从「多语言稿件 → 换批清单 → 核对图二」进入[页面与素材核验](#display)。沿用 L-US、CABLE-01、B、en-US 的图二原图区域 `image-2`、`40,80,310,90`。位置尚未登记时选「按供货登记图二」，核对目标、上限和依据后明确保存。本例切为 LOT-2 后上限为 32 mm。按观察时间先后登记清晰实见 `35 mm`、`32 mm`，采用不同事件号，时间取 2026-12-24 且带时区。
4. 客服刷新 U1，分别从「查看图二核验位置」「查看本次实见」进入商品侧，再返回原工单，核对实见时间、实际登记人、原件位置及记录版本。只有 32 mm 相符后才可人工结案。回到首页刷新，沟通结束、已结案均为 2/2。购买时页面仍待查。运营再登记较新的 35 mm，重复投递并补一条同值反证，U1 只重开一次，沟通保持结束，U2 保持结案。全部实见只在商品侧登记。

从仓库根运行 `python3 -I -B -X utf8 tools/dev.py build` 后，用 `python3 -I -B -X utf8 validation/journey_bridge.py --chromium /usr/bin/chromium` [实走完整链路](./validation/journey_bridge.py)。使用本机临时库，包含空供货、切换边界、日店、旧单、错发、刷新、重开、混供和再次切批。可用 `--out .local/validation/journey` 留合成截图，或用 `--before 仅消解冲突的合包路径` 复现原问题。

在最新合包上运行 [美店专项](./validation/us_cases.py) `python3 -I -B -X utf8 validation/us_cases.py --chromium /usr/bin/chromium`，覆盖并发关联、错单拒绝、回执与实见、迟到、重放、重启和单票撤权。可加 `--out .local/validation/us-cases` 留本机截图，加 `--before 原版成品路径` 只看旧版入口。

在空白演示复查权限和结案，用 [美店复核脚本](./validation/us_cases_review.py) 运行 `python3 -I -B -X utf8 validation/us_cases_review.py --chromium /usr/bin/chromium --out .local/validation/us-cases-review`。只在临时库调整合成授权和证明项。另加 `--old 返修前成品路径` 时按旧版反例断言，截图另选输出目录。用 [锁等待复核](./validation/us_cases_wait.py) 运行 `python3 -I -B -X utf8 validation/us_cases_wait.py`，在请求确实等待时撤回编辑权，认领和结案都应回滚，恢复后原请求可重试。加 `--old 返修前成品路径` 可复现旧版等待结案时撤权仍落库。

- 失去商品任务或资料读权，工单仍保留结案时点，隐藏依赖商品实见的理由。错发单的本单证明仍可读。失去工单编辑权只读，恢复原文读权后须在空缺的工单上「认领本单」才能继续。
- 原经办人失去原文编辑权时，同事有该工单的摘要和原文读写权即可认领。接手后原经办人恢复权限不会取回工单。切换工单时先清空旧内容。
- 同刻同值可以说明页面现状，不能消除修订冲突。核实错发和排除错发分开判断。重试前先回读，沿用原请求和参数。原请求按当前权限回读处理结果，新请求须用当前版本，已重开的单不会被旧请求再次关闭。
- 每轮结案固定当时采信的商品实见版本。补到同刻相反的清晰实见时，即使已登记下一修订，也只重开被推翻的那轮。单纯换版、较早观察或局部图不触发重开。登记时失去办理资格，登记和依赖复核一起回滚。

[反证复查](./validation/us_cases_basis.py)调换新修订与反证的登记顺序，另测等锁撤权、重试和重启。[工单复查](./validation/us_cases_routes.py)用两个视口核对切单、换人、登记人及请求重放，附加 `--direct` 单测先办错发。以下命令均从仓库根目录运行，先用 `tools/dev.py build` 准备成品。

```sh
python3 -I -B -X utf8 validation/us_cases_basis.py
python3 -I -B -X utf8 validation/us_cases_routes.py --chromium /usr/bin/chromium --out .local/validation/us-routes
python3 -I -B -X utf8 validation/us_cases_routes.py --chromium /usr/bin/chromium --out .local/validation/us-routes --direct
```

这两个脚本加 `--old 旧版成品路径` 按修复前已有认领功能的版本断言反例，另选截图目录。反证复查也可用 `--only revision --upgrade-from 旧版成品路径` 在空白临时库先建 V23 默认结构，迁移到当前版再运行演示。

[带单升级](./validation/us_cases_upgrade.py)用 V23 成品在空白临时库办结两单，再用待验成品接手同一库。仅此脚本在隔离环境保留跨版合成数据，勿复用日常演示卷。它检查新修订和反证的两种登记顺序、原经办人失去原文编辑权后的接手，以及新建库同刻两来源交换登记顺序后的更正。甲单只重开一次，乙单仍单独结案，两单沟通已结束。

[双窗口复查](./validation/us_cases_windows.py)先保留乙单未关联时的发货补证，再从另一窗口关联图二。旧窗口转查错发应返回 409 并回读当前关联。确认最新记录后可主动拆分、核实，重复请求不增加办理次数。脚本还核对两单来源冲突隔离、同版竞写、接手与错发核实人、图二与其他位置的提示及重启结果。

```sh
python3 -I -B -X utf8 validation/us_cases_upgrade.py --legacy /path/to/v23.jar
python3 -I -B -X utf8 validation/us_cases_windows.py --chromium /usr/bin/chromium --out .local/validation/us-windows
```

这两条命令可追加 `--old /path/to/v24.jar` 复现旧行为，截图另选目录。另用 `--legacy /path/to/v24.jar --only revision` 对照已保存实见版本的旧单。带单升级脚本用 `--legacy /path/to/v23.jar --via /path/to/v24.jar` 可单测连续升级。V24 关联图二前保留的转查请求在升级后仍须拒绝，已提交的关联用原键重放应成功。V23、V24 分别指已具备美店逐单结案、已增加原文编辑资格和实见版本字段的历史成品。升级对照显式让 V24 补跑低于演示迁移编号的脚本，当前版由演示配置处理。V25 仅为能与原结案快照唯一核对的已审实见补版本，不从当前页面倒推。

### 日店客服问题与交接（#15）

按[本机协作演示](#demo)启动。海岬家居的陈默、林夏在两个标签页分别从「我的待办」或「问题处理」打开「日店客服待办」，各点一次「同步获准来信」。林夏在这里兼办第二单。刷新后核对四信两单，只有本人的获权工单和附件可打开。再同步不增加计数。日店使用单独的 [cases 模块](./backend/src/main/java/io/github/aiops/workbench/cases)与[问题详情](./frontend/src/features/cases)，共享原有身份、待办和已审商品依据。

- 第一单先确认实物 B 款。使用 [US-103 的核对流程](./docs/商品与内容.md#review)导入理线架 B 款 LOT-1 的厚度 15–35 mm，给日本站 L-JP 审批「对外答复」用途，刷新后查看已核答复。未批准时继续待核。
- 第二单先索取实物标签。用「核对本单补充标签」回读合成来源，核对两单已核 B。对外拟答允许改写问候与落款。分别查看采纳、原工单发送凭据和沟通结束记录。第二单没有发送凭据。
- 「同步原工单改期」只在有较新的同票凭据时显示。改期原因和期限一起回读，旧凭据不会撤销新提醒。人员变动后从原待办认领，回读当时的缺项、原因和证据。授权调整只在专项测试的一次性数据库中执行。没有获权人时，岗位维护者仅见配置提示。
- 客户、订单、订单行或市场与原票冲突时，先核对来源。暂停引用政策、采纳拟答与登记新凭据，其他获准工单仍可同步。日期更正未经核实时，暂停引用依赖该时点的政策。实物标签与原凭据不符时，详情、统计和交接均待核。
- 同市场的不同店铺不能借用对方的刊登依据。只审上限时，低于上限仍须补核完整范围和边界。买家撤回测量或安装咨询，暂停旧稿并保留具体交接缺项。沟通结束后收到新来信，历史凭据仍可查，另核本轮发送。
- 「历史快照」只反映标注时点的图文。当前展示、购买时页面和责任要分别核实。已审的安装条件可用于拟答，退回时仍保留页面和责任待查。政策缺少覆盖版本时保留已知事件和时间。
- 只有日店工单权限时，也可从「我的待办」或「问题处理」认领。工单行和逐封来信分开核对，分批补齐后才引用该行的证据。改问另一张桌子时须重新核实厚度和单位。
- 同一客户同一订单可在同一工单中咨询多行商品。没有统一行号时按原消息保留各行，详情逐行显示，暂停套用单行标签和读数。迟到的旧信按来信时间核对沟通状态。
- 问候与落款可以组合。保存后可放弃，采纳后保留采纳结果。来信、发送和沟通结束按来源时间核对到微秒。重开后若暂无本轮结束凭据，页面保留历史并提示缺项。

<a id="cases-check"></a>

### 复跑日店专项（#15）

在仓库根目录使用下方共用骨架相同的 Docker、Playwright 与 Chromium 环境。先构建当前工作区合包，再跑[浏览器与接口回放](./validation/cases.py)。已有系统 Chromium 时在末行追加 `--chromium /usr/bin/chromium`。去掉 `--load` 可跳过负载测量。

```sh
python3 -I -B -X utf8 validation/check.py
python3 -I -B -X utf8 tools/dev.py verify
python3 -I -B -X utf8 tools/dev.py build
python3 -I -B -X utf8 validation/cases.py --load
```

[日店专项记录](./docs/日店客服验收.md)列出基线、反例、界面截图和未测项。`verify` 覆盖逐信补行、混批冲突、并发详情、标签与市场核对、共享待办期限、跨期取证及未来凭证。浏览器脚本实操两单四信，核对图文观测、日文撤回、未测、转题、更正和旧稿失效，补证重启后回读交接缺项。这里只使用合成来信、只读来源与本地固定响应。共因改图、结案与重开仍需另行核验。

[凭据、交接和来信复验](./docs/日店客服验收.md#凭据交接和来信复验)还可核对首同步及补到的实物标签、初始期限、缺少附件或政策起点等情况。审批前退回的工单保留当时待审事项。若买家说明数字来自图片，或已解决安装问题并提出其他诉求，工作台暂停旧稿，转人工核实。

[量值来源与当前诉求复验](./docs/日店客服验收.md#量值来源与当前诉求复验)分开核对两类交接。读数来自目录或估算、实物尚未测量时，交接保留厚度和单位缺项。买家已转题时，交接保留当前诉求待核。补发安装照片不会恢复安装拟答。构建后运行以下命令，第二条单独观察同键并发、持锁超时和回读后重试。

```sh
python3 -I -B -X utf8 validation/case_followups.py --chromium /usr/bin/chromium
python3 -I -B -X utf8 validation/case_followups.py --replay
```

[补证、来源与页面时点复验](./docs/日店客服验收.md#补证来源与页面时点复验)包括标签错单后补证、已补行的重放、量错尺寸、改问其他事项、缺少覆盖版本和待核事项交接。只复跑本轮来信时，在浏览器命令末尾加 `--sample width guess resolved exclusive`。另运行以下命令核对客服证据。在包含 #33 的组合版本末尾追加 `--display`，同时核对获准的较新图文观测。

```sh
python3 -I -B -X utf8 validation/case_evidence.py --chromium /usr/bin/chromium
```

[工单归属、发送轮次与同步复验](./docs/日店客服验收.md#工单归属发送轮次与同步复验)列出十组反例、正常对照与同视口截图。以下第二条是上方完整来信脚本的子集，已跑完整脚本可跳过。

```sh
python3 -I -B -X utf8 validation/case_rounds.py --chromium /usr/bin/chromium
python3 -I -B -X utf8 validation/case_followups.py --chromium /usr/bin/chromium --sample dimension approx negated quoted manual withdrawn
```

[补行、入口与拟答复验](./docs/日店客服验收.md#补行入口与拟答复验)包含全量和增量重放、复合争议、异常票隔离、微秒先后、日店单独授权、草稿操作与重启。第二条只复跑本轮新增的三组来信，已跑完整脚本可跳过。

```sh
python3 -I -B -X utf8 validation/case_lifecycle.py --chromium /usr/bin/chromium
python3 -I -B -X utf8 validation/case_followups.py --chromium /usr/bin/chromium --sample another meaning denial
```

[同单多行与来信复验](./docs/日店客服验收.md#同单多行与来信复验)覆盖五信三行的全量与增量同步、图片数值后声明未测、停止安装咨询后撤下索标签稿。以下命令在构建后的合包核对刷新、交接与重启。第二条已包含在完整来信回放中。

```sh
python3 -I -B -X utf8 validation/case_sources.py --chromium /usr/bin/chromium
python3 -I -B -X utf8 validation/case_followups.py --chromium /usr/bin/chromium --sample indirect
```

<a id="collaboration"></a>

### 复跑共用骨架验收（#8）

查看[两条路径的连续截图、计时和边界](./docs/共用骨架验收.md)。以下专项需要 Docker、Python Playwright 和 Chromium。已安装浏览器时，可跳过第二行并在最后一行加 `--chromium /usr/bin/chromium`，按本机实际路径调整。使用同一个 Python 虚拟环境运行所有命令。

```sh
python -m pip install playwright
python -m playwright install chromium
python -I -B -X utf8 tools/dev.py build
python -I -B -X utf8 validation/collaboration.py
```

[专项脚本](./validation/collaboration.py)使用 `build` 生成的 JAR，自动创建临时数据库和两家商户，在两次 Java 进程间核对交接、草稿和待核费用。在该临时项目里撤权、停止 Redis，结束后回收容器和卷。每轮截图另存到 `.local/validation/collaboration-*/`。默认离线检查与 CI 无需安装浏览器。

<a id="display"></a>

### 页面与素材核验（#14）

在[本机协作演示](#demo)用运营账号打开 US-103 → 多语言稿件 → 日本站 → 页面与素材核验。先按获准范围登记位置和应显示的片段。每个店铺分别列出相符、不符、待核和未提供。未登记的范围不计为已检查。这里只生成本地核验记录。

1. 选择「改版与受理均须核实」，目标修订填 `V2`，应显示 `35 mm`，依据 `B1#2`，操作号 `change-1`，变更时间 `2026-12-12T10:00:00+09:00`。选「图片区域」，标识 `image-2`，填 `40,80,310,90`（原图左、上、宽、高，像素）。字幕用起止毫秒，结束点不含。页面字段和问答用稳定标识。
2. 点「登记证据」。可将下面的合成回执保存为 UTF-8 JSON 后导入。每次核对一份、至多 16 KB。核对原件后保存，检查「渠道已接收」与「未核实」同时出现。
3. 在同一位置分别录入有来源的人工观察。保留原始时区、来源事件号和修订。9 时的旧图只补历史，11 时能认出 V2 且完整看到 `35 mm` 才可完成。明确点击完成后，12 时再看到 `45 mm` 会重开该位置。重复收件保留首次记录。同一请求号只能重放原参数，回放后页面会重新读取当前结论。同刻矛盾或同一来源事件修订出现异文时待人复核。
4. 只关心页面时选「只查现状」。即使缺少提交凭证，也可凭可复核的授权观察完成，提交结果仍未知。切换店铺或账号重新读取，检查授权与核验历史。每条历史保留原始操作、记录人和入库时间，结论按当前规则复算到该条。

```json
{
  "kind": "ACCEPTED", "method": "FILE", "operation": "change-1",
  "source": "合成日店受理记录", "event": "accept", "sourceRevision": "1", "reference": "合成归档/日店受理",
  "mapping": "L-JP", "market": "JP", "locale": "ja-JP", "sku": "CABLE-01", "variant": "B",
  "location": {"kind": "IMAGE", "slot": "image-2", "region": "40,80,310,90"},
  "observedRevision": "V2", "observedAt": "2026-12-12T10:00:00+09:00", "receivedAt": "2026-12-12T10:01:00+09:00"
}
```

页面观察文件将 `kind` 改为 `OBSERVATION`，另给唯一事件号、实际原件、观察与收件时间、`value` 和 `coverage`（`CLEAR`、`PARTIAL`、`UNREADABLE` 或 `FAILED`）。已有转写用 `method=TRANSCRIPT`，只比对文字。所见值与应显示片段按原文比较。原件位置仅作回查索引，应用不抓取链接，不运行图像识别或调用渠道。

- 按时区换算后，观察时间不得晚于收件时间，两者均不得晚于本条记录的数据库入库时间。时间倒置或在未来的记录只留线索，重新读取或换版后也不参与判定。观察为 11 时、收件误填为 10 时，核对原件后可只更正收件时间再导入。
- 复跑时请确保数据库时钟准确，样例使用 2026 年 12 月 12 日的日店记录。先导入两项时间均为 2099 年的 `35 mm`，应无法完成。再导入 2026 年的 `45 mm`，应显示不符。
- 无识别依据时可省略 `observedRevision` 和 `operation`。判断同一来源、事件号和来源修订的原件时，这两项的缺省、`null` 和空串等价。完成后只把这两项改为空串再导入，版本和历史应不变。再把所见值改为 `45 mm`，应提示冲突并重开一次。每次导入使用新请求号。

从仓库根目录运行下面的检查。最后两步为浏览器专项，需要 Docker、Python Playwright 与 Chromium。独立 `verify` 会清理临时目录，`build` 将供浏览器操作的成品保留在本机。已有同一版本的成品时也可用 `--jar` 指定文件。

```sh
python3 -I -B -X utf8 validation/check.py
python3 -I -B -X utf8 tools/dev.py verify
python3 -I -B -X utf8 tools/dev.py build
python3 -I -B -X utf8 validation/display.py --load
```

[浏览器专项](./validation/display.py)可加 `--chromium` 指向已安装的浏览器。普通 `--jar 路径` 核对当前源码。用 `--baseline --jar 路径` 对照 [#31 指定版本的成品](./ops/delivery/preview/README.md#增量编译与成品复用)。截图仅存于 `.local/validation/display-*`。可选[读取负载](./validation/display_load.py)使用另一个临时商家，1,000 个位置各一份观察，预热 3 轮，连续 30 轮取第 29 个有序值，分别测浏览器定位和重新读取整页。200 个问题的联合负载与问题重开交由阶段验收。

[服务规则](./backend/src/main/java/io/github/aiops/workbench/content/DisplayReview.java)按观察时刻选择同一位置的可信证据，收件时间用于解释迟到。[集成测试](./backend/src/test/java/io/github/aiops/workbench/DisplayDeskIT.java)将原题与补充对照分开。F12 未明示此前结案，F34 缺可识别修订的证据，见[原题前提](./docs/核心业务模型.md#review)。本地通过不能证明真实页面已改。

<a id="access"></a>

### 商家与店铺隔离（#4）

[共用授权](./backend/src/main/java/io/github/aiops/workbench/security/AccessControl.java)只接受 Spring Security 已认证的 `Identity`。身份提供方须先验证商家成员关系。业务事务内用 `require` 检查单个对象，用 `visible` 限定待办、搜索和计数，按返回的商家、店铺、工作区和对象组合键取数。服务端按用途指定字段和动作，管理角色没有隐含业务权限。授权结果不能跨请求复用。

[V2](./backend/src/main/resources/db/migration/V2__object_access.sql) 在授权表强制执行 PostgreSQL 行级安全，运行账号只有查询权。商家和用户设置只在当前事务有效。撤销指定用户的店铺授权后，下次读取重新检查。默认应用拒绝未开放的路径。[AccessControlIT](./backend/src/test/java/io/github/aiops/workbench/AccessControlIT.java) 使用独立的测试会话。

运行 `python3 -I -B -X utf8 tools/dev.py verify`，查找 `Access MockMvc P95`。每商家日店 1,000 条商品和 200 条问题授权，甲另有一条美店授权。两个会话复用同一数据库连接，预热 10 轮后交替测甲读摘要、乙读无权原文各 30 次。取成功读取耗时排序第 29 项，含 MockMvc 与数据库往返，不含网络和真实登录。基线 `bb70129` 没有业务读取，三项指标均无可比值。实测见关联 PR。

<a id="revisions"></a>

### 来源、对象修订和操作记录（#5）

在业务事务内调用 [Revisions](./backend/src/main/java/io/github/aiops/workbench/evidence/Revisions.java)。`register` 登记来源版本，`cite` 引用具体页、行或消息，`withdraw` 撤回来源。商品和问题分别维护自己的业务决定。来源登记和撤回需要原文编辑权，引用需要目标摘要编辑权和来源原文读取权。

[V3](./backend/src/main/resources/db/migration/V3__evidence.sql) 按商家、店铺、工作区和对象隔离修订号。请求键按操作者和操作限定，重试先重新查权。同键同参只回读原修订号，换参数或用旧版发起新修改会冲突。审计仅追加标识、时间、原因、位置和参数摘要，不保存客户原文或凭据。`history` 按当前权限回读，已撤回的依据保留历史标记。`forModel` 另查双方的模型输入权限，只接受当前修订且来源仍有效的引用。

执行 `python3 -I -B -X utf8 tools/dev.py verify`。[RevisionsIT](./backend/src/test/java/io/github/aiops/workbench/RevisionsIT.java) 用 PostgreSQL 验证跨工作区引用、并发修改、撤权、撤回和重建应用上下文后换人回读。查找 `Revision history P95`，预热 10 次后测 30 次双修订历史查询。计时含服务和数据库，不含浏览器、网络登录及模型。基线 `33dd26e` 尚无该服务。

### 第一个业务版本的演示路径

用一款理线架、英日两份稿件和一笔有旧批证明的订单。导入有冲突的资料。先用固定样例模拟 AI 提取和生成，走完审核、出稿、试问和本地导出。然后让美国站切换供货，检查以下结果。

1. 即使新规格已获批，**切换前**仍按旧批上限 35 mm 回答。已核准的旧稿可导出。
2. **切换后**，美国站只供上限 32 mm 的新批。客服指出 35 mm 超限，运营无法再把旧稿当现版下载。改稿并重新核准后能下载新版。
3. **日本站和旧批订单**不随美国站切换。日文人工稿原样保留。证实买到 B 款旧批时仍按 35 mm 判断，仅确认厚度。缺少批次证明且答案会变时先追问。
4. **换人接手后**，另一位有权限的同事在新会话中能从共享记录查到依据、审核人、被拦原因和导出版本。

这段演示只覆盖 [R1A](./AI运营工作台-PRD.md#acceptance) 的一部分。完整范围与实测结果见[商品路径验收](./docs/商品路径验收.md)。真实模型质量另评。这个版本不连接真实店铺，不发消息，不改订单。

<a id="run"></a>

## 启动工程

### 日常预览

准备 Python 3.12、JDK 21、Node.js 24.15 及以上的 24.x、npm、Docker 和 Compose 2.17 以上。Linux 还需 `unzip`。启动 Docker 后，在仓库根目录运行下方命令（Windows 可将 `python3` 换成 `python`）。

```sh
python3 -I -B -X utf8 tools/dev.py dev
```

`dev` 启动 PostgreSQL、Redis、Java 和 Vite。等 Vite 就绪，在同一台电脑打开终端显示的「开发页面」。[工作台首页](http://127.0.0.1:5173/)默认使用端口 5173，改过端口时以终端地址为准。

在「我的待办」点击侧栏的[服务状态](http://127.0.0.1:5173/#/health)，也可从「管理设置 → 检查服务状态」进入。点击「重新检查」，看到「服务已就绪」就表示 Java 存活、应用就绪（含 PostgreSQL）和 Redis 缓存三项检查都通过。Vite 会把页面的 `/actuator` 和 `/api` 请求转发到 Java。

首次启动会下载依赖和镜像。再次启动会复用清单未变的前端依赖，增量编译 Java。改 Vue 可热更新，改 Java 后重启 `dev`。按 Ctrl+C 退出前后端，数据库和缓存可继续使用。

### 其他工程命令

| 在根目录运行 | 用途 |
| --- | --- |
| `python tools/dev.py setup` | 可选。检查工具链、安装依赖、编译后端，不启动服务。没有 Docker 时加 `--no-docker`。 |
| `python tools/dev.py build` | 在当前目录干净安装、检查、测试并打包成 `backend/target/workbench.jar`。无需 Docker。会重建依赖和产物，先退出当前目录的开发进程。 |
| `python tools/dev.py run` | 完整构建后启动[同源应用](http://127.0.0.1:18080)。已有最新 JAR 时加 `--skip-build`。 |
| `python tools/dev.py demo` | 构建并启动[本机协作演示](#demo)。需要 Docker。每次使用临时服务，支持 `--skip-build`。 |
| `python tools/dev.py foundation` | 在一次性 Docker 服务上启动仅回环的正式底座管理台（`http://127.0.0.1:18080/#/settings`，开启 `workbench.auth.mode=dual` 并输出一次性随机坐标与口令），支持 `--skip-build`，不接受 `--external`。 |
| `python tools/dev.py verify` | 在临时目录独立构建。用全新的 PostgreSQL、Redis 做集成测试，先验默认 JAR 全线 403 fail-closed，再验正式底座 `/api/v1/**` 全链路冒烟与协作演示。可和 `dev` 同时运行，结束时回收临时项目、卷和目录。不会更新开发目录的 JAR。 |
| `python tools/dev.py stop` | 停止本工作区的开发数据库和缓存，保留数据库卷。 |

<details>
<summary>多工作区、端口和本机配置</summary>

- 开发服务仅绑定本机回环地址。第二份工作区并行开发时，为 `WORKBENCH_WEB_PORT`、`SERVER_PORT`、`WORKBENCH_PG_PORT`、`WORKBENCH_REDIS_PORT` 分别指定其他空闲端口。默认值依次为 5173、18080、15432、16379。自动验证会申请独立端口。
- 默认使用 `JAVA_HOME` 或系统路径。机器默认 Java 版本不合适时，将 JDK 21 目录的绝对路径写入 `.local/dev/java-home`。若需沿用本机 Maven 的镜像和缓存，可把现有全局 `settings.xml` 的绝对路径写入 `.local/dev/maven-settings`。两处都只写路径，不复制配置内容。
- 首次启动会在 `.local/dev/` 生成本地应用和迁移账号的不同密码。它们与数据库卷配套，不提交，不要在保留卷时单独删除。也可在初次建库前通过 `WORKBENCH_DB_PASSWORD` 和 `WORKBENCH_MIGRATION_PASSWORD` 提供。
- 新工作区的开发项目名取决于实际目录。旧版已有 `ai-ops-workbench` 数据卷时，仅在原目录的 `.local/dev/legacy-project` 写入该目录的绝对路径，沿用旧卷和原密码。不要将这份本机配置提交或复制给其他工作区。

</details>

<details>
<summary>云端或没有 Docker 的环境</summary>

没有数据库时运行 `build`，集成验收保持未测。已有专用测试库和 Redis 时，给 `dev`、`run` 或 `verify` 加 `--external` 跳过 Compose。外部数据由提供方维护。请勿指向生产环境。

- 通过环境传入 `SPRING_DATASOURCE_URL`、`SPRING_DATASOURCE_USERNAME`、`SPRING_DATASOURCE_PASSWORD`、`SPRING_DATA_REDIS_HOST`、`SPRING_DATA_REDIS_PORT`。Redis 认证可提供 `SPRING_DATA_REDIS_USERNAME`、`SPRING_DATA_REDIS_PASSWORD`。
- `dev` 和 `run` 连接预建库时默认关闭迁移。仅在同时提供独立的 `SPRING_FLYWAY_USER` 和 `SPRING_FLYWAY_PASSWORD` 时执行迁移。应用账号应无超级权限、绕过行级安全策略和建表权限。
- `verify --external` 会迁移测试库，必须提供两组不同的账号和口令。两个服务都须位于 `127.0.0.1` 并指定端口。示例 JDBC 地址为 `jdbc:postgresql://127.0.0.1:25432/workbench_test`，不接受附加参数、默认开发库名或系统库名。请确保服务只供测试使用。

</details>

<a id="static-preview"></a>

### 纯静态演示

只看布局和合成样例时，可以直接使用已构建的 `frontend/dist`。若尚未构建，先在 `frontend` 目录依次运行 `npm ci` 和 `npm run build`。在仓库根目录运行以下命令，再打开[静态首页](http://127.0.0.1:4173/)。

```sh
python3 -m http.server 4173 --bind 127.0.0.1 --directory frontend/dist
```

页面向当前地址请求 `/actuator/health/` 下的 `liveness`、`readiness` 和 `cache`。这个文件服务器不转发请求，即使 Java 在另一端口运行，三项也会返回 HTTP 404，页面显示「无法确认服务状态」。要检查服务，请切换到[日常预览](#run)的开发页面。

## 按问题查资料

| 想知道什么 | 查这里 |
| --- | --- |
| 为什么做、哪些功能要做 | [产品需求](./AI运营工作台-PRD.md#decision) · [商品与内容](./AI运营工作台-PRD.md#goods) |
| 为什么同款商品会有不同答复 | [换批时序图](./docs/核心业务模型.md#timeline) · [业务规则与反例](./docs/核心业务模型.md#review) |
| 怎样复查商品与客服交接 | [分店审定与供货](./docs/商品与内容.md#review) · [英日稿件](./docs/商品与内容.md#copies) · [员工试问](./docs/商品与内容.md#questions) · [页面核验](#display) · [日店交接](#cases-check) · [共享纠正](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/issues/16) · [美店投诉](#us-cases) |
| 怎样复查权限和修订 | [服务端权限](#access) · [来源与修订](#revisions) · [待办交接与固定响应](#demo) · [模块边界](./docs/技术架构与选型.md#modules) |
| 身份、授权、AI 运行时和沙箱怎么定 | [顶层蓝图与公共底座](./docs/顶层蓝图与公共底座.md) · [外部接入契约与沙箱](./docs/外部接入契约与沙箱.md) |
| 数据怎么存、模块怎么协作 | [数据关系与约束](./docs/数据模型.md#facts) · [技术架构](./docs/技术架构与选型.md#architecture) · [Redis 的职责](./docs/技术架构与选型.md#redis) |
| 改了规则要重查什么 | [按风险选样例](./docs/核心业务模型.md#iteration) · [验收包](./AI运营工作台-验收样例.zip) · [AI 评测记录](./docs/技术架构与选型.md#ai) |
| AI 怎样接手、团队如何管 Git 与 PR | [仓库工作约定](./AGENTS.md) · [团队协作与 Git 工作流](./docs/团队协作与Git工作流.md) · [CI/CD 与容器交付标准](./docs/CICD与容器交付标准.md) |
| 从哪里改代码 | [后端](./backend/src/main/) · [前端](./frontend/src/) · [启动脚本](./tools/dev.py) · [持续集成](./.github/workflows/ci.yml) |

<a id="handoff"></a>

## 在本机或云端接手

先按[仓库约定](./AGENTS.md#接手与收尾)确认授权、暂停项和停止点。在仓库根目录核对本地分支、提交和未提交改动。与[目标分支或原 PR](#now)比对，保留在做的工作。禁止执行代码时只查文件、Git 和已有记录。

```sh
git status --short --branch
git rev-parse HEAD
```

获准执行时，交付前跑默认离线检查。建议使用 Python 3.12。Linux 可将 `python` 换成 `python3`。

```sh
python -I -B -X utf8 validation/check.py
```

这一步用标准库核对核心文件、验收包、模型题和局部回放，无需联网、密钥或数据库。R1A 和 R1B 只核对检查入口。要判定场景通过，需另行实测。

- 按[改动范围](./AGENTS.md#哪些检查要重复做)决定补测。构建、集成和无 Docker 环境的命令见[工程入口](#run)。
- 验证启动工具和技能入口时，运行 `python -I -B -X utf8 -m unittest discover -s tools`。技能加载另查[团队手册](./docs/团队协作与Git工作流.md#skills)。
- 阶段验收按 [PRD 第 8 章](./AI运营工作台-PRD.md#acceptance)选必需项和前置回归。复跑见[共用骨架](#collaboration)、[R1A 商品路径](./docs/商品路径验收.md)和 [R1B 问题处理](./docs/R1B阶段验收.md)。历史记录只适用于当时的版本。
- 要交付 PR 时，按[交付检查](./.agents/skills/workbench-ship/SKILL.md)记录实际版本、结果和未测项。

### 在 GitHub 查看验收结果

在[拉取请求](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/pulls)的 **Checks** 里看最新提交的 **Workbench CI result**。失败时打开对应任务的日志。获准推送修复时沿用原分支，GitHub 会取消该 PR 过时的运行。

[工作流](./.github/workflows/ci.yml)每次检查离线样例。[检查选择器](./tools/ci_scope.py)根据文件差异决定 Linux 验收、Windows 构建和试用成本页的浏览器回归。具体条件见 [CI/CD 与容器交付标准](./docs/CICD与容器交付标准.md)。对照[运行记录](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/actions)核实实际检查版本和作业结果。

### Codex Cloud 接手

仅阅读资料无需安装。未提交的修改、浏览器状态和本机回执不会随 Git 同步。获准准备环境时，按[云端接手](./.agents/skills/workbench-cloud/SKILL.md#准备工程)区分首次安装、完整验收和已有环境复测。

在[私人环境设置会话](https://learn.chatgpt.com/docs/environments/cloud-environments)中可以直接发送下面这段话。

> 请将 AI 运营工作台设为仅自己可用，只包含 tanghui-sydk007/ecommerce-ai-workbench。按仓库的云端接手技能准备依赖，安装脚本用 `python3 -I -B -X utf8 ops/codex/setup.py`，启动说明按 README 的工程入口填写。做一次完整验收，检查快照不含凭据、个人配置或数据库卷，给出待发布的配置和实测结果。不要修改业务代码。

仓库提供[准备脚本](./ops/codex/setup.py)和技能。账号内保存和发布的状态以环境设置页为准。发布后在新任务中选择该环境，再核对技能和构建结果。

<details>
<summary>已获准调用真实模型时再展开</summary>

先核对预算和已有回执。需要一次可能计费的合成试调时，通过环境密钥设置 `DEEPSEEK_API_KEY`。在[云环境](https://learn.chatgpt.com/docs/environments/cloud-environments)支持 HTTP secrets 时将允许域名限定为 `api.deepseek.com`。不要把密钥写入仓库、聊天或命令行。

```sh
python -I -B -X utf8 validation/check.py --deepseek-pilot
```

同一工作区已有回执时会停止。新云任务可能没有旧回执，不能据此自动重试。本机原有凭据由 [deepseek.ps1](./validation/deepseek.ps1) 单独管理，无需复制到云端。

</details>
