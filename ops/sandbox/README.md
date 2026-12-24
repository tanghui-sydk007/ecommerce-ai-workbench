# 外部接入契约校验与开源 Odoo 沙箱

本目录落实 [外部接入契约与沙箱](../../docs/外部接入契约与沙箱.md) 的离线校验与隔离上游沙箱编排（对应 Issue #41 第一步）。日常 `tools/dev.py dev`、`build`、`verify` 与默认 CI **不依赖、不启动**此沙箱。

## 校验标准只读接入信封

仅使用 Python 3.12 标准库，无需数据库或联网：

```sh
python3 -I -B -X utf8 ops/sandbox/contract.py ops/sandbox/seed/sample_envelopes.json
python3 -I -B -X utf8 -m unittest discover -s ops/sandbox
```

现行默认允许的 `dataClass` 对齐 `Revisions.DataClass`（`DEMO`、`TEST`、`LIVE`）。待 Phase 2 后端迁移新增 `SANDBOX` 分级后，可加 `--allow-sandbox` 校验 `SANDBOX` 信封。

## 启动独立 Odoo Community 沙箱（可选）

所有端口仅绑定本机回环地址（默认 Odoo `127.0.0.1:18069`、PostgreSQL `127.0.0.1:15433`），使用独立容器网络与数据卷，不触碰根目录 `compose.yaml`。

```sh
ODOO_DB_PASSWORD=<本地临时口令> docker compose -f ops/sandbox/compose.odoo.yaml up -d
```

停止并回收沙箱容器与卷（无需重新传入 `ODOO_DB_PASSWORD`）：

```sh
docker compose -p workbench-odoo-sandbox down -v
```
