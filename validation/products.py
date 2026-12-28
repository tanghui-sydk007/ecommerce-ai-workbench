"""商品专项。用临时服务、成品 JAR 和真实浏览器检查合成资料。"""

import argparse
from pathlib import Path
import sys
import tempfile
from time import perf_counter
from uuid import uuid4

sys.path.insert(0, str(Path(__file__).resolve().parent))
import collaboration as ui
from collaboration import ROOT, button, demo, dev, expect, login, services, smoke, sync_playwright, toolchain

HEADER = "record,sku,variant,lot,attribute,value,unit,level,qualifiers"
ROWS = [
    "guide,CABLE-01,B,LOT-1,厚度,3.5,cm,商品,上限",
    "manual,CABLE-01,B,LOT-1,厚度,35,mm,商品,上限",
    "supplier,CABLE-01,B,LOT-1,厚度,36,mm,商品,上限",
    "guide,CABLE-01,B,LOT-1,厚度,3.5,cm,商品,上限",
    "next,CABLE-01,B,LOT-2,厚度,15.5–32,mm,商品,含两端",
    "color,,,LOT-1,颜色,黑色,,商品,颜色",
    "pack,REFILL-01,盒装,旧包装,数量,4,枚,每盒,单盒",
    "bad,CABLE-01,B,LOT-2,厚度,,mm,商品,上限",
]
IMPORTS = "tasks/US-103/imports"
COPIES = demo.PRODUCT + "copies"
JP_DRAFT = ("デスク用ケーブルホルダー B型\nカラーはブラックです。\n天板厚15〜35 mmに対応。\n"
            "天板の縁、裏面の構造、取り付けスペースもご確認ください。")


def submit(page, title):
    before = perf_counter()
    with page.expect_response("**/api/demo/" + IMPORTS) as result:
        button(page, title).click()
    assert result.value.ok, result.value.status
    expect(page.locator(".reading pre")).to_be_visible()
    print(f"{title}至行明细 {(perf_counter()-before)*1000:.0f}ms", flush=True)
    return result.value.json()


def upload(page, rows):
    content = "\n".join([HEADER, *rows])
    page.get_by_label("选择文件").set_input_files(
        dict(name="guides.csv", mimeType="text/csv", buffer=content.encode("utf-8-sig")))
    expect(page.get_by_label("资料内容")).to_have_value(content)
    return submit(page, "确认导入")


def check_imports(browser, port, users):
    page = login(browser, port, users["EASTOP"], "goods/US-103")
    page.get_by_text("商品资料核对", exact=True).click()
    state = upload(page, ROWS)
    for title in ("全部 8", "有效 5", "待匹配 1", "重复 1", "失败 1"):
        expect(button(page, title)).to_be_visible()
    expect(page.locator(".reading")).to_contain_text("冲突待核")
    ui.capture(page, "01-conflict")
    assert len(state["candidates"]) == 5
    for candidate in state["candidates"]:
        line = candidate["line"]
        button(page, "当前候选 5").click()
        page.locator(f'.lines [data-line="{line}"]').click()
        button(page, "定位原行").click()
        assert page.locator(".reading pre").text_content() == ROWS[line-2] == candidate["raw"]
        expect(page.locator(".proof")).to_contain_text(f"来源 v1 · 依据修订 {candidate['evidenceRevision']}")
    button(page, "导入资料").click()
    repeated = upload(page, ROWS)
    assert repeated["candidates"] == state["candidates"]
    expect(button(page, "重复 8")).to_be_visible()
    page.locator('.lines [data-line="9"]').click()
    button(page, "查看重复来源").click()
    button(page, "补交此行").click()
    page.get_by_label("原始值").fill("32")
    corrected = submit(page, "确认补交")
    assert len(corrected["candidates"]) == 6
    expect(page.locator(".proof")).to_contain_text("来源 v2")
    ui.capture(page, "02-repaired")
    button(page, "查看上一修订").click()
    assert page.locator(".reading pre").text_content() == ROWS[-1]
    page.close()
    assert demo.request(port, users["EASTCS"], IMPORTS) == corrected
    demo.request(port, users["WESTOP"], IMPORTS, expected=403)
    print("8 行合成资料，重复生效 0，5 个候选原文及修订错位 0，补交与同事回读通过。", flush=True)


def check_limit(port, users):
    # A separate shop. Run after the short scenario so cold startup is measured separately.
    token, path = users["WESTOP"], "tasks/US-203/imports"
    rows = [f"row-{i},CABLE-01,B,LOT-1,thickness,3.5,cm,product,上限" for i in range(200)]
    for version, outcome in enumerate(("VALID", "DUPLICATE")):
        body = dict(version=version, requestId=str(uuid4()), fileName="references.csv", format="CSV",
                    retryOf=None, content="\n".join([HEADER, *rows]))
        start = perf_counter()
        result = demo.request(port, token, path, body)
        elapsed = perf_counter() - start
        current = result["batches"][0]["rows"]
        assert len(result["candidates"]) == len(rows)
        assert [r["raw"] for r in current] == rows
        assert all(r["outcome"] == outcome for r in current)
        print(f"200 条 {outcome}，本机 HTTP 请求及读取 {elapsed*1000:.0f}ms。", flush=True)


def check_merchants(port, users):
    # Same SKU, mapping and lot in two merchants. Only their task and approved limits differ.
    west = "tasks/US-203/"
    op, cs = users["WESTOP"], users["WESTCS"]
    path = west + "imports"
    before = demo.request(port, op, path)
    guide = "other,CABLE-01,B,LOT-1,厚度,18–55,mm,商品,含两端"
    rows = [guide, guide, "unknown,,,LOT-1,颜色,黑色,,商品,颜色", "bad,CABLE-01,B,LOT-1,厚度,,mm,商品,上限"]
    upload = dict(requestId=str(uuid4()), version=before["version"], fileName="other.csv",
                  format="CSV", retryOf=None, content="\n".join([HEADER, *rows]))
    state = demo.request(port, op, path, upload)
    assert [r["outcome"] for r in state["batches"][0]["rows"]] == ["VALID", "DUPLICATE", "UNMATCHED", "FAILED"]
    assert len(state["candidates"]) == len(before["candidates"]) + 1
    retry = upload | dict(requestId=str(uuid4()), version=state["version"], content=HEADER + "\n" + guide)
    again = demo.request(port, op, path, retry)
    assert again["candidates"] == state["candidates"] and again["batches"][0]["rows"][0]["outcome"] == "DUPLICATE"
    row, = (r for r in again["candidates"] if r["raw"] == guide)
    demo.request(port, op, west + "transfer", dict(requestId=str(uuid4()), revision=1, reason="HANDOFF"))
    demo.request(port, cs, west + "decisions", demo.approval(again, row, 0, "L-US"))
    demo.request(port, cs, west + "supply", demo.window(row, 0, "L-US"))
    question = dict(mapping="L-US", use="CURRENT", at=demo.BEFORE, locale="zh-CN", text="40 mm")
    for task, reader, other, conclusion, value in (
            (demo.PRODUCT, users["EASTOP"], op, "OUTSIDE", "[15,35]"),
            (west, op, users["EASTOP"], "FIT", "[18,55]")):
        demo.request(port, other, task + "questions", question, expected=403)
        answer = demo.request(port, reader, task + "questions", question)
        assert answer["reply"]["conclusion"] == conclusion and answer["basis"]["lots"] == ["LOT-1"]
        assert [d["value"] for d in answer["basis"]["decisions"]] == [value]
        assert value in str(answer["reply"]["excerpts"])
    print("四行导入各归一类，重传新增 0。两商家同款同批试问 40 mm，错答 0/2，越权读取 0/2。", flush=True)


def post(page, title, endpoint):
    path = "/api/demo/" + demo.PRODUCT + endpoint
    with page.expect_response(lambda r: r.request.method == "POST" and r.url.endswith(path)) as reply:
        button(page, title).click()
    assert reply.value.ok, (endpoint, reply.value.status)
    return reply.value.json()


def lookup(page, when, expected):
    button(page, when).click()
    start = perf_counter()
    result = post(page, "查询依据", "resolve")
    expect(page.locator(".lookup-result")).to_contain_text(expected)
    print(f"{result['mapping']} {when} {result['use']} → {expected}，"
          f"点击至显示 {(perf_counter()-start)*1000:.0f}ms", flush=True)
    assert not result["pending"] and [d["value"] for d in result["decisions"]] == [expected]


def file_path(state):
    return f"{COPIES}/{state['mapping']}/files/{state['deliveries'][0]['id']}"


def deliver(page, port, token):
    button(page, "复核此版").click()
    confirmed = post(page, "确认此版", "copies")
    assert confirmed["confirmed"]
    state = post(page, "生成本地文件", "copies")
    delivery = state["deliveries"][0]
    assert delivery["available"] and state["draftVersion"] == delivery["draftVersion"]
    with page.expect_download() as waiting:
        button(page, "下载文件").first.click()
    download = waiting.value
    assert download.suggested_filename == delivery["name"]
    target = ui.OUT / download.suggested_filename
    download.save_as(target)
    body = target.read_text(encoding="utf-8")
    assert body == demo.request(port, token, file_path(state), attachment=True)
    assert body.startswith("仅供人工转录") and state["mapping"] in body and "LOT-" not in body
    assert all(line in body for line in state["draft"].values())
    return state, body


def prepare_copies(browser, port, cs, ledger, rows):
    for mapping, index, key in (("L-US", 2, "color1"), ("L-US", 3, "color2"), ("L-JP", 1, "color1")):
        demo.request(port, cs, demo.PRODUCT + "decisions", demo.approval(ledger, rows[key], index, mapping))
    page = login(browser, port, cs, "goods/US-103")
    page.get_by_text("多语言稿件", exact=True).click()
    run = post(page, "生成候选", "copies")["runs"][0]
    assert run["status"] == "READY"
    button(page, "采用全部候选").click()
    param = page.get_by_label("参数", exact=True)
    param.fill("Guaranteed to fit every desk.")
    rejected = post(page, "保存并校验", "copies")
    assert rejected["report"]["blocked"]
    expect(button(page, "复核此版")).to_be_disabled()
    param.fill(run["draft"]["spec"])
    good = post(page, "保存并校验", "copies")
    assert not good["report"]["blocked"]
    en, en_file = deliver(page, port, cs)
    assert "15–35 mm" in en_file and "Black finish." in en_file
    page.get_by_label("文案店铺").select_option("L-JP")
    assert post(page, "模拟超时", "copies")["runs"][0]["status"] == "TIMEOUT"
    button(page, "粘贴人工稿").click()
    page.get_by_label("人工稿正文").fill(JP_DRAFT)
    button(page, "填入编辑区").click()
    manual = post(page, "保存并校验", "copies")
    late = post(page, "模拟迟到", "copies")
    assert late["runs"][0]["status"] == "LATE" and late["draft"] == manual["draft"]
    jp, jp_file = deliver(page, port, cs)
    assert JP_DRAFT in jp_file
    ui.ready(page)
    ui.capture(page, "06-japanese")
    page.close()
    return en, jp, jp_file


def check_impact(browser, port, users, originals):
    en, jp, jp_file = originals
    cs, peer = users["EASTCS"], users["EASTOP"]
    start = perf_counter()
    us, japan = (demo.request(port, peer, COPIES + "?mapping=" + key) for key in ("L-US", "L-JP"))
    elapsed = (perf_counter() - start) * 1000
    blocked = [(s["mapping"], line["field"]) for s in (us, japan)
               for line in s["report"]["lines"] if line["status"] == "BLOCK"]
    assert blocked == [("L-US", "spec")] and us["draft"] == en["draft"] and not us["confirmed"]
    assert us["deliveries"][0]["affectedFields"] == ["spec"]
    assert japan["confirmed"] and japan["draft"] == jp["draft"]
    demo.request(port, cs, file_path(en), expected=409)
    assert demo.request(port, peer, file_path(japan), attachment=True) == jp_file
    print(f"换批后同事顺序读取两站 {elapsed:.0f}ms，8 处漏改 0/1、误拦 0/7，日文人工稿保留 4/4。", flush=True)
    page = login(browser, port, cs, "goods/US-103?panel=content")
    expect(page.locator(".assessment [data-field=spec]")).to_have_attribute("data-status", "BLOCK")
    expect(page.locator(".assessment [data-field=feature]")).to_have_attribute("data-status", "PASS")
    expect(button(page, "下载文件")).to_have_count(0)
    ui.capture(page, "07-impact")
    page.get_by_label("参数", exact=True).fill("For desks 15–32 mm thick.")
    saved = post(page, "保存并校验", "copies")
    assert not saved["confirmed"] and not saved["report"]["blocked"]
    new, body = deliver(page, port, cs)
    assert "15–32 mm" in body and "15–35 mm" not in body and "Black finish." in body
    assert [record["available"] for record in new["deliveries"]] == [True, False]
    demo.request(port, cs, file_path(en), expected=409)
    ui.ready(page)
    ui.capture(page, "08-reconfirmed")
    page.close()
    return (new, body), (jp, jp_file)


def check_reviews(browser, port, users):
    op, cs = users["EASTOP"], users["EASTCS"]
    page = login(browser, port, op, "goods/US-103?panel=imports")
    button(page, "导入资料").click()
    button(page, "填入换批样例").click()
    materials = page.get_by_label("资料内容")
    materials.fill(materials.input_value() + "\nguideA,CABLE-01,A,,厚度,15–45,mm,商品,含两端")
    ledger = submit(page, "确认导入")
    rows = {r["recordKey"]: r for r in ledger["candidates"]}
    assert rows["guide1"]["conflict"]
    old = demo.approval(ledger, rows["guide1"], 0, "L-US")
    demo.request(port, op, demo.PRODUCT + "decisions", old, 403)
    page.close()
    demo.request(port, op, demo.PRODUCT + "transfer", dict(requestId=str(uuid4()), revision=1, reason="HANDOFF"))
    historical = demo.approval(ledger, rows["guideA"], 0, "H-A")
    demo.request(port, cs, demo.PRODUCT + "decisions", historical | {"purposes": ["INTERNAL"]})
    # Seed the two shops through the same authenticated write paths used by the UI.
    for mapping, since in (("L-US", demo.BEGIN), ("L-JP", "2026-12-20T10:00:00+09:00")):
        decision = demo.approval(ledger, rows["guide1"], 0, mapping, since)
        state = demo.request(port, cs, demo.PRODUCT + "decisions", decision)
        assert state == demo.request(port, cs, demo.PRODUCT + "decisions", decision)
        assert state["reviews"]["decisions"][0]["from"] == since
        baseline = demo.window(rows["guide1"], 0, mapping, since)
        state = demo.request(port, cs, demo.PRODUCT + "supply", baseline)
        assert state["supply"]["windows"][0]["from"] == since
    page = login(browser, port, cs, "goods/US-103?panel=review")
    page.get_by_label("候选行", exact=True).select_option(rows["guide2"]["id"])
    reason = "已核实新批说明书，供货另记"
    page.get_by_label("决定理由").fill(reason)
    reviewed = post(page, "确认决定", "decisions")
    expect(page.get_by_text("已记录决定 2", exact=False)).to_be_visible()
    assert reviewed["reviews"]["decisions"][0]["from"] == "2026-12-20T09:05:00+08:00"
    assert reviewed["supply"]["windows"][0]["lots"] == ["LOT-1"]
    originals = prepare_copies(browser, port, cs, ledger, rows)
    button(page, "供货范围").click()
    page.get_by_role("checkbox", name="LOT-2", exact=True).check()
    page.get_by_label("供货依据", exact=True).select_option(rows["guide2"]["id"])
    page.get_by_label("供货理由").fill("已核对新批开始供货时刻")
    state = post(page, "确认供货", "supply")
    expect(page.get_by_text("已记录供货版本 2", exact=False)).to_be_visible()
    assert state["supply"]["windows"][0]["until"] == state["supply"]["windows"][1]["from"] == demo.SWITCH
    button(page, "依据试查").click()
    lookup(page, "09:05:30", "[15,35]")
    lookup(page, "09:06:00", "[15,32]")
    ui.capture(page, "03-cutover")
    proof = next(p for p in state["proofs"] if p["mapping"] == "L-US" and p["lot"] == "LOT-1")
    page.get_by_label("查询情形").select_option("OWNED")
    page.get_by_label("实物证明", exact=True).select_option(proof["id"])
    lookup(page, "09:06:00", "[15,35]")
    page.get_by_label("实物证明", exact=True).select_option("")
    missing = post(page, "查询依据", "resolve")
    assert missing["pending"] and not missing["decisions"]
    expect(page.locator(".lookup-result")).to_contain_text("批次证明")
    ui.capture(page, "04-proof")
    page.get_by_label("店铺映射").select_option("L-JP")
    expect(page.get_by_label("店铺映射")).to_have_value("L-JP")
    expect(page.get_by_label("查询情形")).to_have_value("OWNED")
    expect(page.get_by_label("实物证明", exact=True)).to_have_value("")
    page.get_by_label("查询情形").select_option("CURRENT")
    lookup(page, "09:06:00", "[15,35]")
    page.close()
    page = login(browser, port, op, "goods/US-103?panel=review")
    button(page, "变更记录").click()
    for text in (reason, "陈默", "已核对新批开始供货时刻"):
        expect(page.locator(".review-history")).to_contain_text(text)
    old = page.locator(".review-history .entry").filter(has_text="决定 1 ·").filter(has_text="LOT-1")
    button(old, "查看文案引用").click()
    expect(old).to_contain_text(originals[0]["deliveries"][0]["name"])
    ui.capture(page, "05-history")
    page.close()
    print("换人审定、原偏移回读、混合站点查询通过，跨批误用 0，重复裁决 0。", flush=True)
    return ledger, rows, proof, originals


def ask(page, text, conclusion, expected):
    page.get_by_label("试问内容", exact=True).fill(text)
    # Observe the first visible feedback and the final answer separately, including the round trip for the latter.
    page.evaluate("""() => {
        const form = document.querySelector('.answer-desk form')
        form.addEventListener('submit', () => {
            const start = performance.now()
            const tick = () => {
                const feedback = document.querySelector('.answer-desk .feedback')
                if (feedback?.offsetHeight && /正在核对|已完成|员工回放/.test(feedback.innerText))
                    window.firstFeedback = performance.now() - start
                else requestAnimationFrame(tick)
            }
            window.firstFeedback = null
            requestAnimationFrame(tick)
        }, {once:true})
    }""")
    start = perf_counter()
    answer = post(page, "预览拟答", "questions")
    public = page.locator(".answer-public")
    expect(public).to_contain_text(expected)
    elapsed = (perf_counter() - start) * 1000
    page.wait_for_function("window.firstFeedback != null")
    first = page.evaluate("window.firstFeedback")
    assert answer["reply"]["conclusion"] == conclusion
    assert bool(answer["reply"]["followUp"]) == (conclusion == "ASK")
    assert all(word not in public.inner_text() for word in ("LOT-", "内部", "修订", "保证", "退款", "一定能"))
    basis = answer["basis"]
    for lot in basis["lots"]:
        expect(page.locator(".answer-basis")).to_contain_text(lot)
    print(f"{basis['mapping']} {basis['use']} {text} → {conclusion}，提交至反馈 {first:.0f}ms，"
          f"点击至拟答 {elapsed:.0f}ms", flush=True)
    return answer


def check_questions(browser, port, users, ledger, rows, proof):
    page = login(browser, port, users["EASTOP"], "goods/US-103")
    page.get_by_text("员工试问", exact=True).click()
    present = ask(page, "35 mm", "OUTSIDE", "[15,32]")
    assert present["basis"]["lots"] == ["LOT-2"]
    page.get_by_label("指定回放时间").check()

    def current(mapping, at, lot, conclusion, expected):
        # datetime-local omits zero seconds. Verify the full offset timestamp on the response.
        page.get_by_label("回放时间", exact=True).fill(at.removesuffix("+08:00").removesuffix(":00"))
        basis = ask(page, "35 mm", conclusion, expected)["basis"]
        assert basis["mapping"] == mapping and basis["use"] == "CURRENT"
        assert basis["at"] == at and basis["lots"] == [lot]

    current("L-US", demo.BEFORE, "LOT-1", "FIT", "[15,35]")
    current("L-US", demo.SWITCH, "LOT-2", "OUTSIDE", "[15,32]")
    ui.capture(page, "09-current")
    page.get_by_label("查询情形").select_option("OWNED")
    page.get_by_label("实物证明", exact=True).select_option(proof["id"])
    previous = ask(page, "35 mm", "FIT", "安装空间")
    assert previous["basis"]["lots"] == ["LOT-1"] and "[15,35]" in str(previous["reply"]["excerpts"])
    ui.capture(page, "10-owned")
    page.get_by_label("实物证明", exact=True).select_option("")
    expect(page.locator(".answer-public")).to_have_count(0)
    missing = ask(page, "35 mm", "ASK", "批次号")
    assert not missing["basis"]["decisions"]
    ui.capture(page, "11-ask")
    page.get_by_label("店铺映射").select_option("L-JP")
    current("L-JP", demo.SWITCH, "LOT-1", "FIT", "[15,35]")
    page.get_by_label("指定回放时间").uncheck()
    ask(page, "35.1 mm", "OUTSIDE", "35.1 mm")
    ask(page, "4 cm", "OUTSIDE", "40 mm")
    ask(page, "35", "ASK", "单位")
    ask(page, "3 cm or 4 cm", "ASK", "一个确定")
    page.get_by_label("拟答语言").select_option("ja-JP")
    japanese = ask(page, "天板の厚みは3.5cmです。使えますか？", "FIT", "取り付けスペース")
    assert "35 mm" in japanese["reply"]["text"] and "[15,35]" in str(japanese["reply"]["excerpts"])
    assert [d["rowId"] for d in japanese["basis"]["decisions"]] == [rows["guide1"]["id"]]
    page.locator(".answer-basis a").click()
    expect(page.get_by_label("店铺映射")).to_have_value("L-JP")
    expect(page.locator(".review-history")).to_contain_text("LOT-1")
    page.close()

    cs = users["EASTCS"]
    for i, key in enumerate(("box1", "box2")):
        demo.request(port, cs, demo.PRODUCT + "decisions", demo.approval(ledger, rows[key], i, "L-BOX"))
    supply = demo.PRODUCT + "supply"
    demo.request(port, cs, supply, demo.window(rows["box1"], 0, "L-BOX"))
    page = login(browser, port, users["EASTOP"], "goods/US-103?panel=advice")
    page.get_by_label("店铺映射").select_option("L-BOX")
    ask(page, "2 盒", "QUANTITY", "每盒 4 枚，2 盒共 8 枚")
    ui.capture(page, "12-quantity")
    mixed = demo.window(rows["box2"], 1, "L-BOX", demo.SWITCH)
    demo.request(port, cs, supply, mixed | {"lots": ["旧包装", "新包装"]})
    result = ask(page, "2 盒", "ASK", "包装版本")
    assert len(result["batches"]) == 2 and not result["reply"]["excerpts"]
    ui.capture(page, "13-mixed")
    page.get_by_label("查询情形").select_option("OWNED")
    evidence = page.get_by_label("实物证明", exact=True)
    for lot, expected in (("旧包装", "每盒 4 枚，2 盒共 8 枚"), ("新包装", "每盒 2 枚，2 盒共 4 枚")):
        evidence.select_option(label="实物标签 · " + lot)
        proven = ask(page, "2 盒", "QUANTITY", expected)
        assert proven["basis"]["lots"] == [lot] and proven["basis"]["proofId"] == evidence.input_value()
    evidence.select_option("")
    missing = ask(page, "2 盒", "ASK", "包装版本")
    assert not missing["basis"]["decisions"] and not missing["reply"]["excerpts"]
    page.close()
    print("16 次公开预览，结论不符 0/16，应追问未追问 0/5。已核对美日同刻、旧批实物和两种包装。", flush=True)


def check_restart(browser, port, peer, copies, obsolete, guide):
    page = login(browser, port, peer, "goods/US-103?panel=content")
    expect(page.get_by_label("文案店铺")).to_have_value("L-US")
    page.reload()
    ui.ready(page)
    for saved, body in copies:
        mapping = saved["mapping"]
        if mapping == "L-JP":
            page.get_by_label("文案店铺").select_option(mapping)
        expect(page.get_by_label("参数", exact=True)).to_have_value(saved["draft"]["spec"])
        expect(button(page, "下载文件")).to_have_count(1)
        restored = demo.request(port, peer, COPIES + "?mapping=" + mapping)
        assert restored["confirmed"] and file_path(restored) == file_path(saved)
        for key in ("draftVersion", "draft", "savedReport", "report"):
            assert restored[key] == saved[key], (mapping, key)
        assert demo.request(port, peer, file_path(restored), attachment=True) == body
    demo.request(port, peer, obsolete, expected=409)
    page.close()

    page = login(browser, port, peer, "goods/US-103?panel=advice")
    page.get_by_label("店铺映射").select_option("H-A")
    page.get_by_label("试问内容", exact=True).fill("40 mm")
    history = post(page, "预览拟答", "questions")
    assert history.get("reply") is None and history["internalReply"]["conclusion"] == "FIT"
    assert history["basis"]["purpose"] == "INTERNAL" and history["basis"]["use"] == "HISTORY"
    assert [d["rowId"] for d in history["basis"]["decisions"]] == [guide["id"]]
    expect(page.locator(".answer-basis")).to_contain_text("[15,45]")
    expect(page.locator(".answer-public")).to_have_count(0)
    ui.capture(page, "14-internal")
    page.close()
    print("Java 重启后换人刷新，英日稿件、依据及文件一致，旧美店链接仍失效，历史 A 款仅内部可见。", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--chromium", help="本机 Chromium 可执行文件")
    parser.add_argument("--bulk", action="store_true", help="在第二商家复查单批上限和整批重传")
    args = parser.parse_args()
    if not __debug__:
        sys.exit("请勿禁用 Python 断言。")
    env = toolchain.environment()
    jar = ROOT / dev.JAR
    dev.check_jar(jar)
    # Keep the same readiness allowance as the collaboration and restart suites.
    expect.set_options(timeout=16000)
    toolchain.check(env, docker=True, runtime_only=True)
    settings = demo.settings()
    users = {key: settings["WORKBENCH_DEMO_" + key] for key in demo.USERS}
    target = ROOT / ".local/validation"
    target.mkdir(parents=True, exist_ok=True)
    ui.OUT = Path(tempfile.mkdtemp(prefix="products-", dir=target))
    with services.local_project(env, temporary=True) as (project, db), sync_playwright() as pw:
        assert project.temporary
        runtime = env | db | settings
        browser = pw.chromium.launch(executable_path=args.chromium, headless=True)
        try:
            print("Chromium", browser.version, flush=True)
            with smoke.running(jar, toolchain.java(env), runtime) as port:
                check_imports(browser, port, users)
                if args.bulk:
                    check_limit(port, users)
                ledger, rows, proof, originals = check_reviews(browser, port, users)
                check_merchants(port, users)
                copies = check_impact(browser, port, users, originals)
                check_questions(browser, port, users, ledger, rows, proof)
            with smoke.running(jar, toolchain.java(env), runtime) as port:
                check_restart(browser, port, users["EASTOP"], copies, file_path(originals[0]), rows["guideA"])
                current, body = copies[0]
                path = file_path(current)
                ui.revoke(project, settings["SPRING_FLYWAY_PLACEHOLDERS_EAST"], "EASTOP", "goods", partial=True)
                demo.request(port, users["EASTOP"], IMPORTS, expected=403)
                demo.request(port, users["EASTOP"], path, expected=403)
                demo.request(port, users["EASTOP"], demo.PRODUCT + "questions", expected=403)
                assert body == demo.request(port, users["EASTCS"], path, attachment=True)
        finally:
            browser.close()
    print("商品专项通过，截图位于", ui.OUT.relative_to(ROOT))


if __name__ == "__main__":
    main()
