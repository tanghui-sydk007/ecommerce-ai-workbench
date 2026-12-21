"""本机协作演示。仅由启动工具在一次性 Docker 服务上启用。"""

from contextlib import closing
from http.client import HTTPConnection
import json
from pathlib import Path
import secrets
from uuid import uuid4

import smoke

USERS = {"EASTOP": "海岬家居 · 林夏", "EASTCS": "海岬家居 · 陈默",
         "WESTOP": "青屿家居 · 林夏", "WESTCS": "青屿家居 · 陈默"}


def settings() -> dict[str, str]:
    return {
        "SPRING_PROFILES_ACTIVE": "demo",
        "SPRING_FLYWAY_LOCATIONS": "classpath:db/migration,classpath:demo",
        "SPRING_FLYWAY_PLACEHOLDERS_EAST": str(uuid4()),
        "SPRING_FLYWAY_PLACEHOLDERS_WEST": str(uuid4()),
        "SPRING_JACKSON_DESERIALIZATION_FAIL_ON_UNKNOWN_PROPERTIES": "true",
        **{"WORKBENCH_DEMO_" + name: secrets.token_urlsafe(24) for name in USERS},
    }


def instructions(runtime: dict[str, str]) -> None:
    print(f"本机协作演示 http://{smoke.HOST}:{runtime['SERVER_PORT']}/?demo=1#/inbox")
    print("每个角色使用单独的浏览器标签页。以下临时口令只用于本次合成演示，请勿分享或保存日志。")
    for key, label in USERS.items():
        print(label, runtime["WORKBENCH_DEMO_" + key])
    print("按 Ctrl+C 停止应用并清理本次临时服务和数据。", flush=True)


def request(port, token, path="desk", body=None, expected=200):
    method = "POST" if body is not None else "GET"
    headers = {"Authorization": "Bearer " + token, "Content-Type": "application/json"}
    with closing(HTTPConnection(smoke.HOST, port, timeout=12)) as connection:
        connection.request(method, "/api/demo/" + path, None if body is None else json.dumps(body), headers)
        with connection.getresponse() as response:
            if response.status != expected:
                raise RuntimeError(f"{method} {path} 预期 HTTP {expected}，实际 HTTP {response.status}")
            if expected == 200:
                return json.loads(response.read())
            if response.read():
                raise RuntimeError("拒绝访问时不应返回业务内容")


def verify_imports(port, op, cs, west):
    path = "tasks/US-103/imports"
    request(port, west, path, expected=403)
    request(port, op, "tasks/CS-204/imports", expected=403)
    upload = dict(requestId=str(uuid4()), version=0, fileName="sample.csv", format="CSV", retryOf=None,
                  content="record,sku,variant,lot,attribute,value,unit,level,qualifiers\n"
                          "sheet,CABLE-01,B,B1,厚度,3.5,cm,商品,原件\n"
                          "vendor,CABLE-01,B,B1,厚度,36,mm,商品,已审核")
    request(port, cs, path, upload, 403)
    request(port, op, path, upload | {"approved": True}, 400)
    state = request(port, op, path, upload)
    if (state["version"] != 1 or len(state["candidates"]) != 2 or
            state["candidates"][0]["normalizedValue"] != "35" or
            not state["candidates"][1]["warning"] or
            state != request(port, op, path, upload) or state != request(port, cs, path)):
        raise RuntimeError("资料导入、重试或换人读取异常")
    request(port, op, path, upload | {"fileName": "changed.csv"}, 409)
    request(port, op, path, upload | {"requestId": str(uuid4())}, 409)
    if request(port, west, "tasks/US-203/imports")["batches"]:
        raise RuntimeError("商家间资料未隔离")
    return upload


PRODUCT = "tasks/US-103/"
BEGIN = "2026-12-20T09:00:00+08:00"
BEFORE = "2026-12-20T09:05:30+08:00"
SWITCH = "2026-12-20T09:06:00+08:00"


def approval(ledger, row, version, mapping, since=BEGIN):
    return dict(requestId=str(uuid4()), version=version, importVersion=ledger["version"], rowId=row["id"],
                mapping=mapping, lot=row["lot"], action="APPROVE", part="FULL", purposes=["CONTENT", "ANSWER"],
                until=None, reason="核对说明书与实物标签", predecessorId=None) | {"from": since}


def window(row, version, mapping, since=BEGIN):
    return dict(requestId=str(uuid4()), version=version, mapping=mapping, lots=[row["lot"]],
                until=None, evidenceId=row["id"], reason="已核实该站点实际供应批次") | {"from": since}


def verify_reviews(port, op, cs, west):
    request(port, west, PRODUCT + "review", expected=403)
    request(port, op, PRODUCT + "review?mapping=other", expected=403)
    ledger = request(port, op, PRODUCT + "imports", dict(
        requestId=str(uuid4()), version=1, fileName="supply.csv", format="CSV", retryOf=None,
        content="record,sku,variant,lot,attribute,value,unit,level,qualifiers\n"
                "old,CABLE-01,B,LOT-1,厚度,15–35,mm,商品,含两端\n"
                "new,CABLE-01,B,LOT-2,厚度,15–32,mm,商品,含两端"))
    rows = {r["recordKey"]: r for r in ledger["candidates"]}
    for i, (name, since) in enumerate((("old", BEGIN), ("new", SWITCH))):
        row = rows[name]
        decision = approval(ledger, row, i, "L-US", since if not i else "2026-12-20T09:05:00+08:00")
        request(port, cs, PRODUCT + "decisions", decision, 403)
        saved = request(port, op, PRODUCT + "decisions", decision)
        if saved != request(port, op, PRODUCT + "decisions", decision):
            raise RuntimeError("重复裁决改变了结果")
        supply = request(port, op, PRODUCT + "supply", window(row, i, "L-US", since))
        if supply["supply"]["history"][0]["from"] != since:
            raise RuntimeError("供货时间偏移丢失")
    check = dict(mapping="L-US", attribute="thickness", purpose="ANSWER", use="CURRENT", proofId=None)
    for at, value in ((BEFORE, "[15,35]"), (SWITCH, "[15,32]")):
        answer = request(port, cs, PRODUCT + "resolve", check | {"at": at})
        if answer["pending"] or [item["value"] for item in answer["decisions"]] != [value]:
            raise RuntimeError("换批临界时刻依据错误")
    request(port, cs, PRODUCT + "resolve", check | {"use": "OWNED", "at": SWITCH, "orderedAt": BEFORE}, 400)
    print("已验证材料授权、裁决重放、供货时区和切换边界。", flush=True)


def verify(jar: Path, java: str, env: dict[str, str]) -> None:
    runtime = env | settings()
    with smoke.running(jar, java, runtime) as port:
        request(port, "invalid", "desk?actor=op", expected=401)
        op, cs = runtime["WORKBENCH_DEMO_EASTOP"], runtime["WORKBENCH_DEMO_EASTCS"]
        desk = request(port, op, "desk?actor=cs")
        if desk["actor"] != "op" or [t["id"] for t in desk["tasks"]] != ["US-103", "CS-204"]:
            raise RuntimeError("协作演示的账号或事项不符")
        upload = verify_imports(port, op, cs, runtime["WORKBENCH_DEMO_WESTOP"])
        verify_reviews(port, op, cs, runtime["WORKBENCH_DEMO_WESTOP"])
        for task, current, peer in zip(desk["tasks"], (op, cs), (cs, op)):
            path = "tasks/" + task["id"] + "/"
            start = dict(requestId=str(uuid4()), evidenceRevision=task["evidenceRevision"], version=0, mode="NORMAL")
            request(port, peer, path + "start", start, 403)
            request(port, current, path + "start", start | {"template": "unauthorized"}, 400)
            request(port, current, path + "start", start)
            request(port, current, path + "start", start)
            change = dict(requestId=str(uuid4()), revision=task["revision"], reason="HANDOFF")
            request(port, current, path + "transfer", change)
            request(port, current, path + "start", start, 403)
            actual = next(t for t in request(port, peer)["tasks"] if t["id"] == task["id"])
            runs = actual["generation"]["runs"]
            if (actual["revision"] != 2 or actual["owner"] == task["owner"]
                    or len(runs) != 1 or runs[0]["status"] != "READY" or runs[0]["calls"] != 1):
                raise RuntimeError("转交后未能读到唯一有效的候选")
        request(port, op, "tasks/US-103/imports", upload, 403)
        other = request(port, runtime["WORKBENCH_DEMO_WESTOP"])
        if [t["id"] for t in other["tasks"]] != ["US-203", "CS-304"] or any(
                t["revision"] != 1 or t["generation"]["runs"] for t in other["tasks"]):
            raise RuntimeError("商家隔离检查失败")
    print("协作演示通过，已检查两种用途的身份、转交、授权、去重和商家隔离。", flush=True)
