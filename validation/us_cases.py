"""美店换批后的两单投诉。只用临时库和合成演示，页面实见仅由商品核验入口提供。"""

import argparse
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import sys
import tempfile
from uuid import uuid4

sys.path.insert(0, str(Path(__file__).resolve().parent))
import collaboration as ui
import display
from cases import CS, provision
from collaboration import ROOT, button, demo, dev, expect, login, services, smoke, sync_playwright, toolchain

CASES = "cases/us"
POSITION = dict(kind="IMAGE", slot="image-2", region="40,80,310,90")
TARGET = dict(location=POSITION, locale="en-US", revision="B2", expected="32 mm",
              basis="合成新批说明书 B2 第 2 页", goal="BOTH", operation="update-us-b2",
              changedAt="2026-12-24T08:00:00-08:00")


def supply_fixture(port, op):
    """Use the real approval and supply APIs even in a cases-only replay."""
    ledger = demo.request(port, op, demo.PRODUCT + "imports", dict(
        requestId=str(uuid4()), version=0, fileName="cases.csv", format="CSV", retryOf=None,
        content="record,sku,variant,lot,attribute,value,unit,level,qualifiers\n"
                "manual,CABLE-01,B,LOT-2,厚度,15–32,mm,商品,含两端"))
    row = ledger["candidates"][0]
    demo.request(port, op, demo.PRODUCT + "decisions", demo.approval(ledger, row, 0, "L-US", demo.SWITCH))
    demo.request(port, op, demo.PRODUCT + "supply", demo.window(row, 0, "L-US", demo.SWITCH))


def evidence(event, minute, value=None):
    at = f"2026-12-24T09:{minute:02}:00-08:00"
    data = dict(sourceRevision="1", mapping="L-US", market="US", locale="en-US", sku="CABLE-01", variant="B",
                location=POSITION, observedRevision="B2", event=event, reference="合成原件/" + event,
                observedAt=at, receivedAt=at, method="FILE")
    if value is None:
        return data | dict(kind="ACCEPTED", source="合成受理回执", operation=TARGET["operation"])
    return data | dict(kind="OBSERVATION", source="美店图二核对", coverage="CLEAR", value=value)


def read(port, cs):
    return {r["item"]["order"]: r for r in demo.request(port, cs, CASES)["rows"]}


def command(row, action):
    data = dict(requestId=str(uuid4()), action=action, version=row["version"], assignment=row["assignment"],
                cycle=len(row["history"]), pageVersion=(row.get("picture") or {}).get("version", 0))
    if action in ("LINK", "REVIEW") and row.get("supplyKey"):
        data["supplyKey"] = row["supplyKey"]
    return data


def select(page, order):
    page.locator(".us-cases aside").get_by_role("link", name="US-" + order).click()
    expect(page.locator(".us-cases .case-detail h2")).to_contain_text(order + "-1")
    ui.ready(page)


def click(page, name):
    with page.expect_response(lambda r: r.request.method == "GET" and r.url.endswith("/" + CASES)):
        button(page, name).click()
    ui.ready(page)


def exercise(browser, port, cs, op, west, before):
    page = login(browser, port, cs, "cases")
    expect(page.get_by_text("日店客服待办", exact=True)).to_be_visible()
    link = page.get_by_role("link", name="美店投诉工单")
    expect(link).to_have_count(0 if before else 1)
    label = "before" if before else "after"
    ui.capture(page, label)
    page.set_viewport_size(dict(width=860, height=930))
    ui.capture(page, label + "-tablet")
    if before:
        print("对照版没有美店投诉入口。", flush=True)
        return
    page.set_viewport_size(dict(width=1360, height=1120))
    link.click()
    click(page, "同步美店来信")
    click(page, "同步美店来信")
    rows = read(port, cs)
    assert set(rows) == {"U1", "U2"} and all(r["item"]["messages"] == 1 for r in rows.values())
    paths = {k: CASES + "/" + r["item"]["id"] for k, r in rows.items()}
    for other in (op, west):
        assert not demo.request(port, other)["hasUsCases"]
        demo.request(port, other, CASES, expected=403)
        demo.request(port, other, CASES + "/sync", {}, 403)
        demo.request(port, other, paths["U1"], command(rows["U1"], "LINK"), 403)
    select(page, "U1")
    expect(button(page, "关联图二核验")).to_be_enabled()
    # Race two sessions handling different cases. The open form is then a stale third submitter.
    with ThreadPoolExecutor(max_workers=2) as pool:
        jobs = [pool.submit(demo.request, port, cs, paths[k], command(rows[k], "LINK")) for k in rows]
        assert all(job.result()["saved"] for job in jobs)
    click(page, "关联图二核验")
    linked = read(port, cs)
    assert linked["U1"]["picture"]["id"] == linked["U2"]["picture"]["id"]
    assert linked["U1"]["picture"]["linked"] == 2
    demo.request(port, cs, paths["U1"], command(linked["U1"], "SPLIT"), 409)
    for k in ("U1", "U2"):
        if k == "U2":
            select(page, k)
        click(page, "核对本单沟通结束凭据")
        r = read(port, cs)[k]
        assert r["item"]["ended"] and not r["closed"] and not r["canClose"]
        demo.request(port, cs, paths[k], command(r, "CLOSE"), 409)
    ui.capture(page, "before-split")
    page.get_by_text("查看本单发货补证", exact=True).click()
    click(page, "解除本单错图关联，转查错发")
    split = read(port, cs)
    assert split["U1"]["picture"]["linked"] == 1 and split["U2"]["picture"] is None
    assert not split["U2"]["canClose"] and "U2-1" in split["U2"]["excluded"]
    demo.request(port, cs, paths["U2"], command(split["U2"], "CLOSE"), 409)
    click(page, "核实本单错发")
    click(page, "确认本单已解决并结案")
    expect(page.locator(".case-detail")).to_contain_text("第 1 次结案")
    ui.capture(page, "shipment-closed")
    print("两信两单，跨商家和商品角色拒绝。并发关联一个目标，结束沟通未结案，错发拆分单独核实。", flush=True)

    product = login(browser, port, op, "goods/US-103?panel=content")
    expect(product.get_by_label("文案店铺")).to_have_value("L-US")
    button(product, "页面与素材核验").click()
    display.add_goal(product, TARGET)
    display.record(product, evidence("accepted", 1))
    assert not read(port, cs)["U1"]["canClose"]
    display.record(product, evidence("old", 5, "35 mm"))
    assert read(port, cs)["U1"]["picture"]["state"] == "MISMATCH"
    display.record(product, evidence("correct", 15, "32 mm"))
    display.complete_position(product)
    page.reload()
    select(page, "U1")
    good = read(port, cs)["U1"]
    assert good["canClose"] and not good["closed"]
    assert good["picture"]["version"] == 4 and good["picture"]["reference"] == "合成原件/correct"
    stale = command(good, "CLOSE")
    demo.request(port, cs, paths["U1"], stale | dict(pageVersion=3), 409)
    with page.expect_request(lambda req: req.method == "POST" and req.url.endswith(paths["U1"])) as sent:
        click(page, "确认本单已解决并结案")
    demo.request(port, cs, paths["U1"], sent.value.post_data_json)
    expect(page.locator(".case-detail")).to_contain_text("第 1 次结案")
    ui.capture(page, "both-closed")
    display.record(product, evidence("delayed", 8, "35 mm") | dict(receivedAt="2026-12-24T09:16:00-08:00"))
    display.record(product, evidence("partial", 17, "35 mm") | dict(coverage="PARTIAL"))
    delayed = read(port, cs)["U1"]
    assert delayed["closed"] and delayed["picture"]["version"] == 4
    back = evidence("back", 20, "35 mm")
    display.record(product, back)
    assert display.record(product, back)["duplicate"]
    final = display.record(product, evidence("back-again", 25, "35 mm"))
    assert final["items"][0]["finding"]["reopened"] == 1
    demo.request(port, cs, paths["U1"], stale, 409)
    page.reload()
    expect(page.locator(".case-detail")).to_contain_text("已重开")
    expect(page.locator(".case-detail")).to_contain_text("沟通已结束")
    expect(button(page, "确认本单已解决并结案")).to_have_count(0)
    ui.capture(page, "rollback")
    page.set_viewport_size(dict(width=860, height=930))
    ui.capture(page, "rollback-tablet")
    rows = read(port, cs)
    assert rows["U1"]["reopened"] == 1 and not rows["U1"]["closed"] and rows["U1"]["item"]["ended"]
    assert rows["U2"]["reopened"] == 0 and rows["U2"]["verified"] and rows["U2"]["closed"]
    assert len(rows["U1"]["history"]) == len(rows["U2"]["history"]) == 1
    print("受理、旧值、迟到和局部均未误关或误开。商品实见 32 后人工结案，35 重投及第二次反证只重开甲一次。", flush=True)
    return rows


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--chromium")
    parser.add_argument("--before", type=Path, help="在指定对照版成品上只核对入口")
    parser.add_argument("--out", type=Path)
    args = parser.parse_args()
    jar = args.before or ROOT / dev.JAR
    dev.check_jar(jar)
    env = toolchain.environment()
    toolchain.check(env, docker=True, runtime_only=True)
    settings = demo.settings()
    cs, op, west = [settings["WORKBENCH_DEMO_" + role] for role in ("EASTCS", "EASTOP", "WESTCS")]
    with services.local_project(env, temporary=True) as (project, db), tempfile.TemporaryDirectory() as tmp:
        assert project.temporary
        ui.OUT = args.out or Path(tmp)
        ui.OUT.mkdir(parents=True, exist_ok=True)
        runtime = env | db | settings
        with sync_playwright() as pw, pw.chromium.launch(executable_path=args.chromium, headless=True) as browser:
            with smoke.running(jar, toolchain.java(env), runtime) as port:
                if not args.before:
                    supply_fixture(port, op)
                rows = exercise(browser, port, cs, op, west, args.before)
                if args.before:
                    return
        tenant = settings["SPRING_FLYWAY_PLACEHOLDERS_EAST"]
        with smoke.running(jar, toolchain.java(env), runtime) as port:
            assert read(port, cs) == rows
            saved = demo.request(port, op, display.PATH + "?mapping=L-US")
            assert len(saved["items"]) == 1 and saved["items"][0]["finding"]["reopened"] == 1
            counts = provision(project, tenant, CS, """
                SELECT (SELECT count(*) FROM case_correction) AS targets,
                       (SELECT count(*) FROM case_correction_evidence) AS copies,
                       (SELECT count(*) FROM case_reopening) AS reopens;
            """)
            assert "1 | 0 | 1" in " ".join(counts.stdout.split())
            # Losing product access removes the live reading, never the split order or its own proof.
            provision(project, tenant, CS, """
                DELETE FROM object_access WHERE workspace='PRODUCT'
                    AND object_id='00000000-0000-0000-0000-000000000005'
                    AND field_name='ORIGINAL' AND operation='READ';
            """)
            hidden = read(port, cs)
            assert hidden["U1"]["picture"]["value"] is None and hidden["U1"]["picture"]["reference"] is None
            assert hidden["U2"] == rows["U2"]
            # Original access to one case can disappear without taking the other case with it.
            original = rows["U1"]["item"]["id"]
            provision(project, tenant, CS, f"""
                DELETE FROM object_access WHERE workspace='CASE' AND object_id='{original}'
                    AND field_name='ORIGINAL' AND operation='READ';
            """)
            assert list(read(port, cs)) == ["U2"]
            demo.request(port, cs, CASES + "/" + original, command(rows["U1"], "CLOSE"), 403)
            print("重启回读一致。共享目标 1，售后实见副本 0，重开 1。单票撤权后仅乙可见。", flush=True)


if __name__ == "__main__":
    main()
