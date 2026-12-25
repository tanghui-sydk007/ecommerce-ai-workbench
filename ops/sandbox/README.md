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

## 启动独立 Odoo Community 沙箱（可选）

所有端口仅绑定本机回环地址（默认 Odoo `127.0.0.1:18069`、PostgreSQL `127.0.0.1:15433`），使用独立容器网络与数据卷，不触碰根目录 `compose.yaml`。

```sh
ODOO_DB_PASSWORD=<本地临时口令> docker compose -f ops/sandbox/compose.odoo.yaml up -d
```

停止并回收沙箱容器与卷（无需重新传入 `ODOO_DB_PASSWORD`）：

```sh
docker compose -p workbench-odoo-sandbox down -v
```
