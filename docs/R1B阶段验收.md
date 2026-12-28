# R1B 完整作品阶段验收与自研价值核验（#17）

**[#17](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/issues/17) 覆盖 [PRD 第 8 章](../AI运营工作台-PRD.md#acceptance) R1B 全量 62 项合成软件验收（R1A 46 项回归 + R1B 新增 16 项：`F08`–`F18`、`F32`–`F36`）。** 本文严格按 PRD 8.3 将 **软件行为、AI 质量、渠道结果、商家价值** 四类证据分开报告，不以合成回放替代真实模型、真实渠道或真实商家效果。

---

## 1. 四类证据总览（PRD 8.3 严格分列）

| 证据类别 | 本轮结论 | 实测范围与局限 |
| --- | --- | --- |
| **1. 软件行为（合成资料）** | **通过（62/62）** | R1A 46 项回归（`R1a*IT` + `r1a_browser`）+ R1B 新增 16 项（[`R1bAcceptanceIT.java`](../backend/src/test/java/io/github/aiops/workbench/R1bAcceptanceIT.java)）+ PRD 5.4 隔离合包与 Chrome/Playwright E2E（[`validation/case_corrections.py`](../validation/case_corrections.py)）+ 1,000 内容 / 200 问题规模压测与冷交接（[`validation/r1b.py`](../validation/r1b.py)）。 |
| **2. AI 质量（真实模型）** | **未测** | 尚未在获权与预算下执行 30 题留出集真实付费模型评估（已就绪离线脱敏题库校验 [`validation/sample.py`](../validation/sample.py)，不拿固定响应或合成规则替代真实模型打分）。 |
| **3. 渠道结果（真实线上站点）** | **未测** | 本轮全量采用本地合成来源快照、本地演示回执与人工检查证据格式，未向 Amazon / Rakuten 等真实外部站点执行写入或拉取真实回执。 |
| **4. 商家价值与真实返工** | **仅合成三方案对照；真实商家效果未测** | 已按 PRD 第 9 章完成同输入、同角色的三方案逻辑与成本边界对照（见第 4 节），尚未在真实跨境商家团队的真实工单与刊登改动中跑完两周期试用。 |

---

## 2. 复跑入口

这份报告记录 #17 当时的结果。复跑新版本时先按[工程要求](../README.md#run)和[浏览器说明](./本机运行与验证.md#browser)准备环境。在仓库根目录选用下列命令。已安装 Playwright 自带的 Chromium 时，可省略 `--chromium` 及其路径。

**离线核对。** 以下命令检查样例、映射、局部回放和工具。通过不代表跑完 62 项软件验收。

```sh
python3 -I -B -X utf8 validation/check.py
python3 -I -B -X utf8 -m unittest discover -s tools
```

**完整复跑。** [阶段脚本](../validation/r1b.py)先在隔离目录调用 `verify`，再运行 R1A 浏览器回归、共享纠正与重开、冷交接及读取基准。结果写入 `.local/validation/r1b-*/results.json`，不入库。

```sh
python3 -I -B -X utf8 validation/r1b.py --chromium /usr/bin/google-chrome
```

**单独定位问题。** 已跑过同版本的完整验收时，无需依次重复以下步骤。

- `python3 -I -B -X utf8 tools/dev.py verify` 用于构建、集成测试与成品检查。它不单独完成阶段浏览器回归和基准。
- 只查共享纠正或基准时，先用 `python3 -I -B -X utf8 tools/dev.py build` 在本地生成 JAR。已有同版本合包可复用。按需选一条命令。

```sh
python3 -I -B -X utf8 validation/case_corrections.py --chromium /usr/bin/google-chrome
python3 -I -B -X utf8 validation/r1b.py --benchmark-only --chromium /usr/bin/google-chrome
```

---

## 3. 冷交接与 1,000 内容 / 200 问题规模性能基准

### 3.1 冷交接实测（关掉对话与重启合包）

- **操作路径**：第一轮由 `EASTCS` 同步日店来信并派发 `L-JP / image-2 / img2-35mm` 共享纠正，为 `JP-J1` 绑定必需证明项 `img-v2`；随后**完全停止并重启 Java 合包进程**（清空全部内存会话与对话上下文），由第二位获权同事 `EASTOP` 登录并直接从 PostgreSQL 读取持久化记录。
- **结果**：**通过（补问次数 = 0，遗漏项 = 0）**。`EASTOP` 直接回读全部 200 笔获权问题、共享纠正目标（`linkedCaseCount = 1`）及 `JP-J1` 持久化的 `img-v2` 证明项；在 [`validation/case_corrections.py`](../validation/case_corrections.py) 中亦独立验证：`EASTOP` 虽无 `CASE_1` 的 `ORIGINAL READ` 权限（看板中 `CASE_1` 严格不可见），但其登记 12:00 `45 mm` 回退反证仍通过最小权限 `SECURITY DEFINER` 函数准确重开 `CASE_1` 仅 1 次，且不泄露 `CASE_1` 任何标识，同时已拆分为错发的 `CASE_2` 保持关闭（`reopen_count = 0`）。

### 3.2 规模读取与受理延迟基准（首次 R1B 基线）

- **数据规模**：临时一次性 PostgreSQL 18.7 + Redis 7 中铺设 **200 个问题**（2 笔真实合成来信 + 198 笔批量负载问题）、**1,000 个内容草稿版本**（`copy_action`，作为同库背景内容负载）及 **1,000 个展示核验位置**（`display_record` on `L-JP`，作为 1,000 槽位读取测量入口）。
- **测量口径**：每个读取入口预热 **3 轮** 后连续实测 **30 轮**，P95 取排序后第 29 项（参考 [#2](https://github.com/tanghui-sydk007/ecommerce-ai-workbench/issues/2) / PRD 6.5 建议目标：读取 P95 ≤ 2,000 ms）。本轮为 **首次 R1B 200 问题 + 1,000 内容完整基线**（此前尚无 200 问题共享纠正看板可比基线）。

| 测量项 | 轮次 | P50 (ms) | **P95 (ms)** | Max (ms) | > 2,000 ms 次数 | 对照 #2 目标 |
| --- | --- | --- | --- | --- | --- | --- |
| 200 问题列表 HTTP (`GET /api/demo/cases`) | 30 | 147.7 | **253.7** | 329.8 | 0 / 30 | 达标（≤ 2,000 ms） |
| 200 问题单单详情 HTTP (`GET /api/demo/cases/{id}`) | 30 | 86.1 | **145.2** | 151.7 | 0 / 30 | 达标（≤ 2,000 ms） |
| 200 问题共享纠正看板 HTTP (`GET /api/demo/cases/corrections`) | 30 | 627.0 | **752.9** | 832.4 | 0 / 30 | 达标（≤ 2,000 ms） |
| 1,000 展示位置回读 HTTP (`GET /api/demo/tasks/US-203/display?mapping=L-JP`) | 30 | 174.4 | **231.5** | 272.8 | 0 / 30 | 达标（≤ 2,000 ms） |
| 共享纠正幂等受理 HTTP (`POST /api/demo/cases/corrections/dispatch`) | 30 | 21.9 | **40.9** | 55.2 | 0 / 30 | 达标（慢任务受理远低于 2s） |
| Chrome 200 问题页首次反馈（DOM 可交互） | 30 | 322.4 | **464.4** | 529.3 | 0 / 30 | 达标 |
| Chrome 200 问题页完整回读（详情 + 200 笔纠正看板渲染完毕） | 30 | 1,294.5 | **1,615.4** | 1,709.1 | 0 / 30 | 达标（≤ 2,000 ms） |

> **观察与优化留痕**：在 200 问题规模下，`GET /api/demo/cases/corrections`（P95 752.9 ms）存在逐案查库开销，但整体远低于 2 秒阈值，Chrome 完整回读 P95 为 1,615.4 ms（0/30 次超 2 秒）；后续若扩展至 1,000+ 活跃问题，优先将 `loadCaseClosureView` 改为按批次 `IN` 聚合查询。

---

## 4. 三方案公平对照与自研取舍结论（PRD 第 9 章）

按 [PRD 第 9 章](../AI运营工作台-PRD.md#value) 与 [`validation/replay.py`](../validation/replay.py) 在**同一套合成输入（理线架 B1/B2/A1 与日店两单四信）及跨岗位角色**下对照：

| 维度 | A 现成软件（ERP + 客服工单 + 翻译工具） | B Skill + 共享表（已做强：3 张结构化表 + 单位换算脚本 + 定时提醒） | C 本工作台（最小定制：字段级权限 + 修订引用 + 观察时序核验 + 单次重开） |
| --- | --- | --- | --- |
| **漏改 / 误伤（合成 8 处）** | 依赖人工跨系统翻找；易误改历史 A 款或遗漏日店图二 | 逻辑重算正确（`replay.py` 漏改 0、误伤 0），前提是所有成员严格遵守表结构不手工覆盖 | 程序强约束（漏改 0、误伤 0、日文手工稿保留 4/4） |
| **跨岗位权限与字段撤权** | 只能按系统/店铺粗粒度控权，难做到「保留汇总但撤除客户原文与导出」 | 共享表通常按整表/视图赋权，撤权后历史副本与公式引用易残留 | 数据库 `FORCE RLS` + 列级授权 + 锁后复核（撤权后 `ORIGINAL` 与计数立时归零，0 越权） |
| **迟到旧图 / 并发派单 / 双反证单次重开** | 无原生物理防重开与观察时间线，易重复开单或被迟到截图覆盖 | 需额外写外部锁、幂等键与状态机脚本，维护复杂度上升 | 数据库部分唯一索引 `case_correction_active_once` + `case_reopening` 主键物理保证单次重开（并发重复 0、错关 0、漏重开 0） |
| **冷交接（关对话换人）** | 分散在聊天记录与多个工具，需补问前任 | 可读共享表，但缺「交接瞬间缺项快照」与不可篡改审计流 | 全程持久化于 PostgreSQL（`case_closure_basis`、`assignment_event`），冷重启后补问次数 0 |
| **核实一项成果的成本结构（未实测真实商家工时）** | 仅已有订阅费，但跨系统查证与返工人工工时高 | 零自研代码部署成本；但脚本维护、权限同步与误改补救随店铺/人员增加而上升 | 需承担约 **1 台低配容器（2核 2G/4G 或 Serverless）** 与持续代码维护成本；**当前真实模型调用费用未测**（离线预估首轮 61 次合成预留 ≈ ¥0.66） |

### 自研边界与「何时应缩小自研范围」

1. **应直接用方案 B（Skill + 共享表）的场景**：单店铺、单语言、低频规格变更（每月 < 5 次）且团队 ≤ 2 人无严格客户原文权限隔离需求时，共享表 + 换算脚本成本远低于维护独立工作台——**不建议为此类团队部署本系统**。
2. **仅保留本工作台核心差异的场景**：已有成熟 ERP、翻译与客服系统，只缺「跨站点版本差异追踪、字段级权限隔离、观察时序核验与受影响案件选择性单次重开」时，本工作台应保持**最小定制**定位（绝不自建 ERP 订单/发运/客服发送引擎）。
3. **进入 R1C / R2 或真实上线前的硬前提**：必须先用真实商家 1 次近期商品改动 + 1 次相似投诉完成「案例追问单」，并在获权预算下跑完 30 题真实模型留出集评估，确认节约的返工与错赔损失覆盖运维成本。

---

## 5. R1B 全量 62 项软件验收清单

- **R1A 回归（46 项：`E01`–`E32`、`F01`–`F07`、`F25`–`F31`）**：完整逐项映射与历史证据见 [商品路径验收（R1A）](./商品路径验收.md)，并已纳入 `validation/r1b.py` 与 `validation/check.py` 持续回归检查。
- **R1B 新增（16 项：`F08`–`F18`、`F32`–`F36`）**：全部在真实 PostgreSQL 18.7 上经 [`R1bAcceptanceIT.java`](../backend/src/test/java/io/github/aiops/workbench/R1bAcceptanceIT.java)（及 `F12`/`F32` 叠加 [`validation/case_corrections.py`](../validation/case_corrections.py) Chrome/Playwright E2E）实测通过：

| 编号 | 需求 | 状态 | 自动化检查入口 | 实测要点 |
| --- | --- | --- | --- | --- |
| F08 | G08、G09 | 通过 | `R1bAcceptanceIT.f08...` | 日店旧图 45 mm 判 `MISMATCH`、美店 35 mm 判 `MATCH`、历史 A 款 45 mm 独立 `MATCH`、模糊 B 图判 `UNCLEAR`，并单独标出未提供素材的授权店 `L-OTHER`（无权限同事不可见）。 |
| F09 | I01、I02、I04、I05 | 通过 | `R1bAcceptanceIT.f09...` | 4 条来信归并 2 笔订单（不按消息计数），第二单补实物标签后 `pending` 从 1 降为 0、`verifiedB` 增至 2。 |
| F10 | I02、I03、W06 | 通过 | `R1bAcceptanceIT.f10...` | 区分实物 B 款与当前页面 45 mm 错图且提示购买时页面待查；本人下载附件/导出/提取正常对照通过，跨客户与仅具摘要原文权无附件权者下载附件与导出均被 403 拒绝。 |
| F11 | I03、I05、I06、G09、W08 | 通过 | `R1bAcceptanceIT.f11...` | 客户沟通结束且仅有上传 `ACCEPTED` 回执、无前台展示观察时，尝试 `RESOLVED` 结案被拒（`409 Conflict`）。 |
| F12 | G09、I06、W05 | 通过 | `R1bAcceptanceIT.f12...` + `case_corrections.py` | 10 时提交→11 时 35 mm 核实结案→11:05 迟到 9 时旧图仅补历史不重开→12 时 45 mm 反证与同键重放仅重开 1 次。 |
| F13 | G09、I06、W08 | 通过 | `R1bAcceptanceIT.f13...` | 错误变体 A 在边界拒绝、无观察时间截图仅作审计线索保持 `UNVERIFIED`，直到正确变体且晚于变更的观察才判 `MATCH`。 |
| F14 | G03、I02、I04 | 通过 | `R1bAcceptanceIT.f14...` | 由独立审核角色 `auditor` 审定 B1→B2 更正，回读持久化决策证实仅覆盖新批 `LOT-2` 时 `LOT-1` 仍保留 `15–35`，显式追溯更正旧批 `LOT-1` 链接 `predecessorId`，缺适用范围被拒。 |
| F15 | I01、I04、I06 | 通过 | `R1bAcceptanceIT.f15...` | 缺分母报 `UNKNOWN`；100 笔可比较订单与 2 笔去重订单（4 条消息）算得 `2.00%`；分母为 `0` 报 `UNKNOWN` 不除零。 |
| F16 | W01、W02、W06 | 通过 | `R1bAcceptanceIT.f16...` | 撤除原负责人日店权限后其读取立时 403，另一获权同事从待办认领接手并回读原工单。 |
| F17 | I04、I05、I06 | 通过 | `R1bAcceptanceIT.f17...` | 两笔相似投诉拆分：第 2 单核实错发并排除错图关联后独立结案，第 1 单共享改图纠正保持活跃不受破坏。 |
| F18 | W02、W08、I06 | 通过 | `R1bAcceptanceIT.f18...` | 时区不明的外部通知被拒绝同步；补入 `Asia/Tokyo` 后入库，逾期无平台结论时保持未结案绝不自动关闭。 |
| F32 | I01、I04、I05、W05 | 通过 | `R1bAcceptanceIT.f32...` + `case_corrections.py` | 两名客服并发派发同一日店图二纠正收敛为唯一进行中记录（`duplicate=0`），重复同步首信幂等，且第二单证实为错发后解除关联独立结案而不影响第一单共享纠正。 |
| F33 | I03、I05、I06、G09、W08 | 通过 | `R1bAcceptanceIT.f33...` | 仅核实当前页面相符无提交凭据时，仅需 `DISPLAY_CURRENT` 的案件可结案，同时要求 `SUBMISSION` 的案件被拦截（409）。 |
| F34 | G09、I06、W05、W08 | 通过 | `R1bAcceptanceIT.f34...` | 同一位置两次改版间旧观察因 `target_revision` 升级仅补历史、重放幂等；同刻相反观察判 `CONFLICT`（`latestValue=null`）。 |
| F35 | I01、I03、I05、W01、W02、W06 | 通过 | `R1bAcceptanceIT.f35...` | 撤除唯一处理人权限后核实中间「无人可接」隔离状态，再授权替代同事认领接手；同一客户两笔不同订单按 2 笔订单、1 名已核客户准确统计。 |
| F36 | I02、I06、W02 | 通过 | `R1bAcceptanceIT.f36...` | 12 月 1 日下单、12 月 12 日申请对照 12 月 10 日分界规则：`ORDER` 命中 `v1`、`APPLICATION` 命中 `v2`、`UNKNOWN` 不猜测；原截止改期保留原始期限凭据。 |
