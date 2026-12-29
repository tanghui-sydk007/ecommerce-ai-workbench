# 外部接入契约校验与开源 Odoo 沙箱

本目录落实 [外部接入契约与沙箱](../../docs/外部接入契约与沙箱.md) 的离线校验与隔离上游沙箱编排（对应 Issue #41 第一步）。日常 `tools/dev.py dev`、`build`、`verify` 与默认 CI **不依赖、不启动**此沙箱。

## 校验标准只读接入信封

仅使用 Python 3.12 标准库，无需数据库或联网：

```sh
python3 -I -B -X utf8 ops/sandbox/contract.py ops/sandbox/seed/sample_envelopes.json
python3 -I -B -X utf8 -m unittest discover -s ops/sandbox
```

现行允许的 `dataClass` 已通过 `V21__sandbox_data_class.sql` 对齐 `Revisions.DataClass`（`DEMO`、`TEST`、`LIVE`、`SANDBOX`）；如需严格屏蔽 `SANDBOX` 可传 `--disallow-sandbox`。

## 通过只读 JSON-RPC 拉取 Odoo 沙箱信封

`ops/sandbox/odoo_sync.py` 仅使用 Python 3.12 标准库，白名单限制 `common.authenticate` 与 `object.execute_kw(..., "search_read")`（仅读 `product.product`、`stock.lot`、`sale.order.line`、`account.move`），默认仅允许回环地址并自动脱敏输出 `SANDBOX` 契约信封：

```sh
ODOO_API_KEY=<本地只读口令> python3 -I -B -X utf8 ops/sandbox/odoo_sync.py \
  --url http://127.0.0.1:18069 --db odoo_sandbox --user readonly_sync \
  --connection-id conn-odoo-sandbox-01
```

如需将拉取并校验通过的 `SANDBOX` 信封直接推送至运行中的工作台 `/api/v1/connectors/ingest`（令牌仅从 `WORKBENCH_API_TOKEN` 环境变量读取，默认仅允许回环地址）：

```sh
ODOO_API_KEY=<本地只读口令> WORKBENCH_API_TOKEN=<正式会话Bearer令牌> \
  python3 -I -B -X utf8 ops/sandbox/odoo_sync.py \
  --url http://127.0.0.1:18069 --db odoo_sandbox --user readonly_sync \
  --connection-id conn-odoo-sandbox-01 \
  --push-url http://127.0.0.1:18080 --store-id <店铺UUID> --object-id <对象UUID>
```

`--limit` 限制每个模型的读取条数，默认各 200 条。CLI 先对四类信封统一校验，再按原顺序串行推送，每批最多 500 条。800 条有效信封分为 500 和 300 两批。没有有效信封时仍提交一次空批，供工作台检查权限。可加 `--output <文件>` 保存本次通过本地校验的信封，便于按顺序核对。

在同一次推送中，CLI 按发送顺序核对每条新增、去重和冲突回执的 `envelopeId`。它必须是 UUID，比较时忽略大小写。同一商家、店铺、连接和来源系统内，同一事件的同一版本只能对应一个记录 ID，不同事件或版本不能共用 ID。`DEDUPLICATED` 和 `CONFLICTED` 可以重复引用对应的记录，`ACCEPTED` 只能表示首次新增。ID 缺失、格式错误或对应关系矛盾时，CLI 将当前整批列为未知，停止推送并退出 2。

标准错误中的 `synced` 和分类计数来自本地校验。启用 `--push-url` 后，请按退出码读取推送结果。

- `0` 表示校验和推送通过。标准输出汇总工作台的 `accepted`、`deduplicated`、`conflicted`、`rejected` 和按输入顺序排列的 `results`。去重本身不算失败。
- `1` 表示有本地跳过、拒绝或冲突，或工作台返回逐项拒绝或冲突。其余有效信封仍会推送，标准输出保留各批的完整回执。
- `2` 表示参数、读取或推送出错。推送中断或回执缺失、计数不符时立即停止。标准错误列出已确认、结果未知和未发送的条数。若已有完整回执，标准输出中的 `complete` 为 `false`，`confirmed` 保留已确认批次的计数和结果，`unknown` 和 `notSent` 分别记录当前批和后续批的条数。首批就中断时没有标准输出。

中断的批次可能已部分写入，CLI 不自动重试。请先按连接、来源事件和版本核对工作台记录，勿直接整批重发。

## 启动独立 Odoo Community 沙箱（可选）

所有端口仅绑定本机回环地址（默认 Odoo `127.0.0.1:18069`、PostgreSQL `127.0.0.1:15433`），使用独立容器网络与数据卷，不触碰根目录 `compose.yaml`。

```sh
ODOO_DB_PASSWORD=<本地临时口令> docker compose -f ops/sandbox/compose.odoo.yaml up -d
```

停止并回收沙箱容器与卷（无需重新传入 `ODOO_DB_PASSWORD`）：

```sh
docker compose -p workbench-odoo-sandbox down -v
```
