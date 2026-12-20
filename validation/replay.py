"""PRD 9.1 的局部对照。只读合成题面，结果与答案分离。不代表已使用商用工具或真实权限。"""
import csv
import json
import re
import tempfile
import zipfile
from datetime import datetime
from hashlib import sha256
from pathlib import Path

ARCHIVE = Path(__file__).resolve().parents[1] / "跨境电商AI应用平台-验收样例.zip"
# 仅承认验收包的那份预先核准的合成决定。真实业务要由来源系统授权。
DECISION = "07f1e66e5cdebd1ed99af11268c6f604b77702b81425090b1bd9ec696f9376ed"
TARGET = ("sku", "shop", "edition", "field", "mapping", "market", "locale", "position")
CONTENT = {"description", "manual_translation", "image_transcript", "historical_faq"}


def read_rounds():
    with zipfile.ZipFile(ARCHIVE) as pack:
        for entry in pack.read("SHA256SUMS.txt").decode().splitlines():
            digest, name = entry.split()
            if sha256(pack.read(name)).hexdigest() != digest:
                raise ValueError("样例包校验失败")
        return json.loads(pack.read("review/business-samples.json"))["rounds"]


def limits(text):
    hit = re.search(r"(\d+)\s*(?:–|〜|至|-)\s*(\d+)\s*mm", text)
    if not hit:
        raise ValueError("缺少明确的毫米区间")
    return f"{int(hit[1])}-{int(hit[2])}"


def sheet(path, name, new=()):
    file = path / (name + ".csv")
    rows = []
    if file.exists():
        with file.open(encoding="utf8", newline="") as stream:
            rows = list(csv.DictReader(stream))
    if new:
        rows.extend(new)
        with file.open("w", encoding="utf8", newline="") as stream:
            columns = sorted({key for row in rows for key in row})
            writer = csv.DictWriter(stream, fieldnames=columns)
            writer.writeheader()
            writer.writerows(rows)
    return rows


def conflicts(materials):
    result = {}
    for row in materials:
        if row["kind"] in {"guide", "supplier"}:
            result.setdefault((row["sku"], row["edition"]), set()).add(limits(row["text"]))
    return {key: sorted(v) for key, v in result.items() if len(v) > 1}


def positions(materials, content):
    decision = next(r for r in content if r["kind"] == "trusted_decision")
    if sha256(json.dumps(decision, sort_keys=True, ensure_ascii=False).encode()).hexdigest() != DECISION:
        raise ValueError("决定未获合成环境确认，等待核准")
    # 题面已由人工核准两款各自使用指南，不从卖家自由文本推断权限。
    approved = {(m["sku"], m["edition"]): m for m in materials if m["kind"] == "guide"
                and m["sku"] == decision["sku"] and m["edition"] in decision["applies_to"]}
    records = []
    for item in content:
        if item["kind"] not in CONTENT or item["shop"] not in decision["shops"]:
            continue
        ref = approved[(item["sku"], item["edition"])]
        records.append({**{k: item.get(k, "") for k in TARGET}, "field": item["id"],
                        "fact": ref["id"], "expected": limits(ref["text"]), "seen": limits(item["text"])})
    return records


def contacts(messages, receipts):
    # 只在本地合成材料中核对工单归属，只返回汇总。
    orders = {}
    for m in messages:
        key = (m["shop"], m["order"], m["line"])
        orders.setdefault(key, {"edition": None, "ticket": m["ticket"], "owner": m["assigned"]})
        if m.get("edition"):
            orders[key]["edition"] = m["edition"]
    for r in receipts:
        if r["kind"] == "confirmed_label":
            orders[(r["shop"], r["order"], r["line"])]["edition"] = r["edition"]
    closed = set()
    for key, info in orders.items():
        for r in receipts:
            if (r["kind"] == "ticket_receipt" and (r["shop"], r["order"]) == key[:2]
                    and r["ticket"] == info["ticket"] and r["handler"] == info["owner"]
                    and r["result"] == "conversation_finished" and r.get("delivery")):
                closed.add(key)
    return len(messages), len(orders), sum(not v["edition"] for v in orders.values()), len(closed)


def packaging(rows):
    quantities = {}
    for r in rows:
        if r.get("kind") == "approved":
            num = re.search(r"每盒([一二三四五六七八九])枚", r["text"])
            if not num:
                raise ValueError("需要补充每盒枚数")
            quantities[(r["sku"], r["edition"])] = "一二三四五六七八九".index(num[1]) + 1
    answers = []
    for r in rows:
        if r.get("kind") == "approved":
            continue
        if not r.get("edition"):
            answers.append("追问版本")
        elif not r.get("boxes"):
            answers.append("追问单盒或套装")
        else:
            answers.append(quantities[(r["sku"], r["edition"])] * r["boxes"])
    return answers


def target(row):
    return tuple(row.get(k) for k in TARGET)


def observation(action, evidence, expected):
    if (evidence.get("kind") != "confirmed_snapshot" or target(evidence) != target(action)
            or evidence.get("observation_for") != action["action_id"]):
        return None
    instant = datetime.fromisoformat(evidence["at"])
    if instant <= datetime.fromisoformat(action["at"]):
        return None
    return {"time": instant.timestamp(), "matches": limits(evidence["text"]) == expected}


def table_step(folder, action, evidence, expected):
    # B 保留逐行观察记录，每次从磁盘重新读取，再按观察时间选最新记录。
    fields = ("id", *TARGET, "kind", "at", "arrived", "observation_for", "text")
    sheet(folder, "observations", [{k: evidence[k] for k in fields}])
    events = [observation(action, row, expected) for row in sheet(folder, "observations")]
    valid = sorted((r for r in events if r), key=lambda r: r["time"], reverse=True)
    return {r["matches"] for r in valid if r["time"] == valid[0]["time"]}


def projection_step(folder, action, evidence, expected):
    # C 保存当前核实状态，允许晚到记录补入历史，不覆盖较新的观察。
    path = folder / "current.json"
    state = json.loads(path.read_text("utf8")) if path.exists() else {"time": 0, "values": []}
    hit = observation(action, evidence, expected)
    if hit and hit["time"] >= state["time"]:
        if hit["time"] > state["time"]:
            state = {"time": hit["time"], "values": []}
        state["values"] = sorted(set(state["values"]) | {hit["matches"]})
    path.write_text(json.dumps(state), encoding="utf8")
    return set(json.loads(path.read_text("utf8"))["values"])


def replay(rounds, update, folder):
    # 同一套资料提取和引用规则。只对照“全表重算”和“增量保存”两种渠道核验实现。
    phases = iter(rounds)
    materials = next(phases)["inputs"]
    conflict = conflicts(materials)
    sheet(folder, "references", positions(materials, next(phases)["inputs"]))
    links = sheet(folder, "references")
    fix = [r["field"] for r in links if r["expected"] != r["seen"]]
    keep = [r["field"] for r in links if r["expected"] == r["seen"]]
    messages = next(phases)["inputs"]
    before = contacts(messages, [])
    receipts = next(phases)["inputs"]
    after = contacts(messages, receipts)
    action = next(r for r in receipts if r["kind"] == "channel_accepted")
    matches = [r for r in links if target(r) == target(action) and r["field"] in fix]
    if len(matches) != 1:
        raise ValueError("未找到唯一对应的待改位置")
    steps, reopened = ["待核验"], 0
    once_verified = False
    for item in next(phases)["inputs"]:
        values = update(folder, action, item, matches[0]["expected"])
        if values == {True}:
            status, once_verified = "相符", True
        elif values == {False}:
            status = "重开" if once_verified else "待改"
        else:
            status = "证据冲突" if values else "待核验"
        reopened += int(status == "重开" and steps[-1] != "重开")
        steps.append(status)
    return {"冲突": conflict, "改": fix, "保留": keep, "来信/订单/未知版本/沟通完成": (before, after),
            "核验": steps, "重开次数": reopened, "包装": packaging(next(phases)["inputs"])}


def exercise(rounds, update):
    with tempfile.TemporaryDirectory(prefix="duzhou-synthetic-") as work:
        return replay(rounds, update, Path(work))


def verify():
    from copy import deepcopy
    rounds = read_rounds()
    wanted = {"冲突": {("CABLE-01", "B"): ["15-35", "15-45"]}, "改": ["JP-image2"],
              "保留": ["US-description", "JP-desc", "A-faq"],
              "来信/订单/未知版本/沟通完成": ((4, 2, 1, 0), (4, 2, 0, 2)),
              "核验": ["待核验", "相符", "相符", "重开"], "重开次数": 1,
              "包装": [8, 4, "追问版本", "追问单盒或套装"]}
    for label, method in [("B 共享表重算", table_step), ("C 增量保存", projection_step)]:
        output = exercise(rounds, method)
        print(label, output)
        if output != wanted:
            raise AssertionError("与合成资料的预期不符")
        # 反例单独重置。每种方法都要识别误关、串站、重复通知和包装变化。
        for field, wrong in [("market", "US"), ("locale", "en-US"), ("position", "image-1"),
                             ("observation_for", "unrelated"), ("edition", "A")]:
            other = deepcopy(rounds)
            other[4]["inputs"][0][field] = wrong
            if exercise(other, method)["核验"] != ["待核验", "待核验", "待核验", "待改"]:
                raise AssertionError(field)
        extra = deepcopy(rounds)
        extra[4]["inputs"].append(extra[4]["inputs"][-1])
        extra[3]["inputs"][2]["ticket"] = extra[3]["inputs"][1]["ticket"]
        extra[5]["inputs"][1]["text"] = "新包装每盒三枚"
        result = exercise(extra, method)
        if (result["重开次数"] != 1 or result["核验"][-1] != "重开"
                or result["来信/订单/未知版本/沟通完成"][-1][-1] != 1 or result["包装"][1] != 6):
            raise AssertionError("重复反证、错绑回执或数量换算异常")
    print("局部逻辑对照通过。未测真实换人、实际共享表权限、模型、人工成本或商家效果。")


if __name__ == "__main__":
    verify()
