"""#14 一次性合成资料。浏览器操作、独立会话回读、重启、撤权和可选容量对照。"""

import argparse
from hashlib import sha256
import json
from pathlib import Path
import sys
import tempfile
from time import perf_counter
from uuid import UUID, uuid4
from zipfile import ZipFile

sys.path.insert(0, str(Path(__file__).resolve().parent))
import collaboration as ui
from collaboration import ROOT, button, demo, dev, expect, login, services, smoke, sync_playwright, toolchain

PATH = demo.PRODUCT + "display"
READ = PATH + "?mapping=L-JP"


def samples():
    with ZipFile(ROOT / "AI运营工作台-验收样例.zip") as package:
        rows = json.loads(package.read("inputs/additional-cases.json"))["cases"]
    data = next(row for row in rows if row["id"] == "F12")["fixture"]
    place = data["target"]

    def at(time):
        return data["day"] + "T" + time + ":00+09:00"

    position = dict(kind="IMAGE", slot=place["field"], region="40,80,310,90")
    target = dict(location=position, locale=place["locale"], revision=place["version"], expected="35 mm",
                  basis=place["expected_source"], goal="BOTH", operation="change-1", changedAt=at(data["submitted"]))
    scope = dict(sourceRevision="1", mapping=place["map"], market=place["market"], locale=place["locale"],
                 sku="CABLE-01", variant=place["edition"], location=position, observedRevision=place["version"])
    receipt = dict(**scope, kind="ACCEPTED", method="FILE", source="日店受理记录", event="accept",
                   reference="合成归档/日店受理", operation="change-1", observedAt=at("10:00"), receivedAt=at("10:01"))

    def observation(row):
        return dict(**scope, kind="OBSERVATION", method="MANUAL", source="获准日店人工核对", event=row["id"],
                    reference="合成归档/" + row["id"], observedAt=at(row["at"]), receivedAt=at(row["received"]),
                    value=str(row["mm"]) + " mm", coverage="CLEAR")

    good, old, back, again = map(observation, data["observations"])
    return target, [receipt, old, good, back, again,
                    good | dict(event="DD", mapping="L-US", market="US"),
                    good | dict(event="EE", variant="A"), good | dict(event="FF", observedAt=None),
                    good | dict(event="GG", observedRevision=None, location=position | {"slot": "image-3"})]


def command(version, action, **data):
    return dict(version=version, mapping="L-JP", action=action, requestId=str(uuid4()), **data)


def baseline(browser, port, token):
    page = login(browser, port, token, "goods/US-103?panel=content")
    page.get_by_label("文案店铺").select_option("L-JP")
    expect(page.get_by_label("文案店铺")).to_have_value("L-JP")
    ui.ready(page)
    expect(button(page, "页面与素材核验")).to_have_count(0)
    ui.capture(page, "before")
    page.close()
    assert demo.request(port, token, demo.PRODUCT + "copies?mapping=L-JP")["mapping"] == "L-JP"
    target, rows = samples()
    goal = command(0, "CREATE", target=target)
    demo.request(port, token, PATH, goal, 403)
    for version, evidence in enumerate(rows, 1):
        demo.request(port, token, PATH, command(version, "RECORD", targetId=goal["requestId"], evidence=evidence), 403)
    demo.request(port, token, READ, expected=403)
    print("原成品无核验入口，文案可读，11 次核验请求返回 403，耗时和错误率无可比值。", flush=True)


def enter(page):
    started = perf_counter()
    page.get_by_label("文案店铺").select_option("L-JP")
    expect(page.get_by_label("文案店铺")).to_have_value("L-JP")
    button(page, "页面与素材核验").click()
    expect(page.locator('.shops [aria-pressed=true]')).to_contain_text("L-JP")
    return round((perf_counter() - started) * 1000)


def save(page, label, source_file=None):
    page.get_by_role("checkbox", name="已核对来源、适用范围和位置").check()
    with page.expect_response("**/api/demo/" + PATH) as reply:
        button(page, label).click()
    assert reply.value.ok, (label, reply.value.status)
    if source_file is not None:
        assert reply.value.request.post_data_json["evidence"] == source_file
    ui.ready(page)
    expect(page.locator("form.capture")).to_have_count(0)
    return reply.value.json()


def add_goal(page, target):
    button(page, "新增核验位置").click()
    page.get_by_label("核验目标").select_option(target["goal"])
    page.get_by_label("位置类型").select_option(target["location"]["kind"])
    for label, value in [("目标修订", target["revision"]), ("应显示的值", target["expected"]),
                         ("核对依据", target["basis"]), ("变更操作号", target.get("operation")),
                         ("变更时间", target.get("changedAt")), ("位置标识", target["location"]["slot"]),
                         ("字幕起止" if target["location"]["kind"] == "SUBTITLE" else "原图区域",
                          target["location"].get("region"))]:
        if value:
            page.get_by_label(label).fill(value)
    return save(page, "保存核验位置")


def record(page, row, rejected=False):
    button(page, "登记证据").click()
    if row["method"] in ("FILE", "TRANSCRIPT"):
        page.get_by_label("导入来源文件").set_input_files(
            dict(name="receipt.json", mimeType="application/json", buffer=json.dumps(row).encode()))
        expect(page.locator("form.capture")).to_contain_text(row["reference"])
    else:
        for label, field in [("证据来源", "source"), ("来源事件号", "event"), ("来源修订", "sourceRevision"),
                             ("原件位置", "reference"), ("实见修订", "observedRevision"), ("观察时间", "observedAt"),
                             ("收件时间", "receivedAt"), ("所见值", "value"), ("实见店铺映射", "mapping"),
                             ("实见市场", "market"), ("实见款式", "variant")]:
            if row.get(field):
                page.get_by_label(label).fill(row[field])
    if rejected:
        page.get_by_role("checkbox", name="已核对来源、适用范围和位置").check()
        expect(page.locator("form.capture [role=alert]")).to_contain_text("不符")
        expect(button(page, "保存证据")).to_be_disabled()
        button(page, "取消").click()
        return None
    saved = save(page, "保存证据", row if row["method"] in ("FILE", "TRANSCRIPT") else None)
    history = saved["items"][-1]["history"]
    if saved["duplicate"]:
        # A retry after closing has no new step. The latest step can itself be CLOSE.
        assert any(proof and proof["method"] == row["method"] and proof["event"] == row["event"]
                   for proof in (step["evidence"] for step in history))
    else:
        last = history[-1]["evidence"]
        assert last["method"] == row["method"] and last["event"] == row["event"]
    return saved


def complete_position(page):
    # The explanatory copy also mentions completion. Wait for this action and its actual verdict.
    state = page.locator(".reading .pill:not(.pending)")
    expect(state).to_have_text("可完成核验")
    with page.expect_response("**/api/demo/" + PATH) as saved:
        button(page, "完成位置核验").click()
    assert saved.value.ok and saved.value.request.post_data_json["action"] == "CLOSE"
    expect(state).to_have_text("已完成")
    ui.ready(page)


def time_and_replay(page, port, peer, goal, current):
    future = goal["location"] | dict(slot="image-future")
    add_goal(page, goal | dict(location=future))
    sample = current | dict(method="FILE", location=future, event="future")
    del sample["observedRevision"]
    clue = record(page, sample | dict(observedAt="2099-12-12T11:00:00+09:00", receivedAt="2099-12-12T11:01:00+09:00"))
    expect(page.get_by_test_id("display")).to_have_text("未核实")
    expect(button(page, "完成位置核验")).to_be_disabled()
    expect(page.locator(".timeline")).to_contain_text("晚于入库")
    expect(page.locator(".timeline details").first).to_contain_text("按当前规则复算至此")
    assert demo.request(port, peer, READ) == clue
    wrong = record(page, sample | dict(event="actual", value="45 mm"))
    expect(page.get_by_test_id("display")).to_have_text("不符")
    found = wrong["items"][-1]["finding"]
    assert found["asOf"] == current["observedAt"] and not found["closed"] and found["reopened"] == 0
    assert demo.request(port, peer, READ) == wrong
    ui.capture(page, "future")

    location = goal["location"] | dict(slot="image-replay")
    add_goal(page, goal | dict(location=location))
    proof = sample | dict(event="replay", location=location)
    record(page, proof)
    complete_position(page)
    closed = demo.request(port, peer, READ)
    empty = proof | dict(observedRevision="", operation="")
    retry = record(page, empty)
    assert retry == closed | {"duplicate": True}
    expect(page.locator(".display")).to_contain_text("相同证据已登记")
    expect(page.locator(".reading .pill:not(.pending)")).to_have_text("已完成")
    assert demo.request(port, peer, READ) == closed
    ui.capture(page, "empty-retry")
    conflict = record(page, empty | dict(value="45 mm"))
    expect(page.get_by_test_id("display")).to_have_text("冲突待核")
    expect(page.locator(".reading")).to_contain_text("重开 1 次")
    assert conflict["version"] == closed["version"] + 1 and demo.request(port, peer, READ) == conflict
    print("2099 仅留线索，2026 实见不符。缺省改空串版本不变，保持完成。原件异文重开 1 次。", flush=True)

    location = goal["location"] | dict(slot="image-order")
    add_goal(page, goal | dict(location=location))
    original = sample | dict(event="order", location=location)
    invalid = record(page, original | dict(receivedAt="2026-12-12T10:00:00+09:00"))
    expect(page.locator(".timeline")).to_contain_text("观察时间晚于收件")
    expect(button(page, "完成位置核验")).to_be_disabled()
    corrected = record(page, original)
    assert not corrected["duplicate"] and corrected["version"] == invalid["version"] + 1
    expect(page.get_by_test_id("display")).to_have_text("相符")
    expect(button(page, "完成位置核验")).to_be_enabled()
    assert demo.request(port, peer, READ) == corrected
    ui.capture(page, "corrected-arrival")
    print("11 时观察、10 时收件仅留线索。仅更正收件为 11 时 01 分后可核验。", flush=True)


def other_media(page, port, peer):
    # Same field value on separate surfaces. A transcript or a neighbouring range is insufficient.
    target, rows = samples()
    base = dict(locale=target["locale"], expected=target["expected"], basis=target["basis"],
                revision="check", goal="CURRENT")
    for kind, slot, region in [("FIELD", "spec", None), ("QA", "question-2", None),
                               ("SUBTITLE", "clip-1", "1500,3700")]:
        location = dict(kind=kind, slot=slot, region=region)
        add_goal(page, base | dict(location=location))
        row = rows[-1] | dict(event=slot, location=location, method="FILE", reference="合成资料/" + slot)
        if region:
            record(page, row | dict(location=location | dict(region="3700,4800")), rejected=True)
            record(page, row | dict(event="text", method="TRANSCRIPT"))
            expect(page.get_by_test_id("display")).to_have_text("无法核实")
            expect(button(page, "完成位置核验")).to_be_disabled()
            record(page, row | dict(event="partial", coverage="PARTIAL"))
            expect(page.get_by_test_id("display")).to_have_text("无法核实")
        result = record(page, row)
        expect(page.get_by_test_id("display")).to_have_text("相符")
        assert demo.request(port, peer, READ) == result
    page.locator(".content-desk").evaluate("node => node.scrollTop = 0")
    ui.capture(page, "subtitle")
    print("字段、问答、字幕原件均可定位回读。相邻时段拒绝，转写和部分覆盖未放行。", flush=True)


def exercise(browser, port, users):
    owner, peer = users["EASTOP"], users["EASTCS"]
    page = login(browser, port, owner, "goods/US-103?panel=content")
    elapsed = enter(page)
    print(f"从文案切换日店并定位核验入口 {elapsed}ms。", flush=True)
    target, rows = samples()
    receipt, old, good, back, again, other, variant, missing, current = rows
    added = add_goal(page, target)
    original = added["items"][0]["id"]
    expect(page.get_by_test_id("display")).to_have_text("未核实")
    checked = 0
    for row in (receipt, old, other, variant, missing, good, back, again):
        if row in (other, variant):
            before = demo.request(port, peer, READ)
            record(page, row, rejected=True)
            demo.request(port, owner, PATH, command(before["version"], "RECORD", targetId=original, evidence=row), 400)
            assert demo.request(port, peer, READ) == before
            print(row["event"], "错店或错款，界面阻止，HTTP 400，原件未写入。", flush=True)
            continue
        state = record(page, row)
        found = state["items"][0]["finding"]
        read = demo.request(port, peer, READ)
        assert read == state | {"duplicate": False}
        expect(page.get_by_test_id("receipt")).to_have_text("渠道已接收")
        expected = "相符" if row is good else "不符" if row is back or row is again else "未核实"
        expect(page.get_by_test_id("display")).to_have_text(expected)
        assert found["reopened"] == int(row is back or row is again)
        assert state["items"][0]["id"] == original
        assert state["duplicate"] == (row is again)
        checked += 1
        print(row["event"], expected, "版本", state["version"], "重开", found["reopened"], flush=True)
        if row is receipt or row is old or row is good or row is back or row is again:
            page.locator(".content-desk").evaluate("node => node.scrollTop = 0")
            ui.capture(page, "step-" + str(checked))
        if row is good:
            complete_position(page)
            assert demo.request(port, peer, READ)["items"][0]["finding"]["closed"]
        elif row is again:
            assert state["version"] == 7
            assert state["items"][0]["history"][-1]["evidence"]["receivedAt"] == back["receivedAt"]
            expect(page.locator(".display")).to_contain_text("相同证据已登记")
        elif row is not back:
            expect(button(page, "完成位置核验")).to_be_disabled()

    independent = dict(target, goal="CURRENT", revision="check", location=current["location"])
    del independent["operation"], independent["changedAt"]
    add_goal(page, independent)
    result = record(page, current)
    assert result["items"][-1]["finding"]["eligible"]
    expect(page.get_by_test_id("receipt")).to_have_text("结果未知")
    expect(page.get_by_test_id("display")).to_have_text("相符")
    complete_position(page)
    page.set_viewport_size({"width": 390, "height": 844})
    page.locator(".reading").scroll_into_view_if_needed()
    assert page.locator(".content-desk").evaluate("e => e.scrollWidth <= e.clientWidth")
    ui.capture(page, "current-only")
    page.set_viewport_size({"width": 1360, "height": 1120})
    time_and_replay(page, port, peer, independent, current)
    other_media(page, port, peer)
    page.close()
    result = demo.request(port, peer, READ)
    assert result["items"][1]["finding"]["closed"]
    assert result["items"][0]["finding"]["reopened"] == 1
    demo.request(port, users["WESTOP"], READ, expected=403)
    assert not demo.request(port, owner, PATH + "?mapping=L-US")["items"]
    assert not demo.request(port, owner, PATH + "?mapping=H-A")["items"]
    print("漏检 0/1，错站、错款、缺时间误用 0/3，旧证据误用 0/1，重复重开 0/1，现状独立完成。", flush=True)
    return result


def revoke_japan(project, tenant):
    assert project.temporary
    sql = f"""BEGIN;
        SET LOCAL workbench.merchant = '{UUID(tenant)}';
        SET LOCAL workbench.subject = '{UUID(int=1)}';
        DELETE FROM object_access WHERE merchant_id = '{UUID(tenant)}' AND subject_id = '{UUID(int=1)}'
          AND workspace = 'PRODUCT' AND store_id = '{UUID(int=9)}' AND object_id = '{UUID(int=7)}';
        COMMIT;"""
    result = project.compose("exec", "-T", "postgres", "psql", "-X", "-v", "ON_ERROR_STOP=1",
                             "-U", "workbench_migrator", "-d", "workbench", "-c", sql, capture=True)
    assert "DELETE 5" in result.stdout


def restart(browser, project, port, users, tenant, saved):
    owner, peer = users["EASTOP"], users["EASTCS"]
    start = perf_counter()
    assert demo.request(port, peer, READ) == saved
    print(f"重启后另一会话 HTTP 回读 {round((perf_counter()-start)*1000)}ms，时间线与决定一致。", flush=True)
    page = login(browser, port, peer, "goods/US-103?panel=content")
    enter(page)
    page.locator(".shops button").filter(has_text="L-US").click()
    expect(page.locator('.shops [aria-pressed=true]')).to_contain_text("L-US")
    assert "mapping=L-US" in page.locator(".content-desk header a").last.get_attribute("href")
    page.locator(".shops button").filter(has_text="L-JP").click()
    expect(page.locator('.shops [aria-pressed=true]')).to_contain_text("L-JP")
    assert "mapping=L-JP" in page.locator(".content-desk header a").last.get_attribute("href")
    page.get_by_label("核验位置", exact=True).select_option(saved["items"][0]["id"])
    expect(page.get_by_test_id("display")).to_have_text("不符")
    expect(page.locator(".reading")).to_contain_text("重开 1 次")
    expect(button(page, "登记证据")).to_have_count(0)
    ui.capture(page, "peer")
    page.close()
    page = login(browser, port, owner, "goods/US-103?panel=content")
    enter(page)
    second = login(browser, port, owner, "goods/US-103?panel=content")
    enter(second)
    second.locator(".shops button").filter(has_text="L-US").click()
    expect(second.locator('.shops [aria-pressed=true]')).to_contain_text("L-US")
    revoke_japan(project, tenant)
    demo.request(port, owner, READ, expected=403)
    demo.request(port, owner, PATH, command(0, "CREATE", target=samples()[0]), 403)
    button(second, "重新读取").click()
    expect(second.locator(".shops")).to_be_visible()
    expect(second.locator(".shops")).not_to_contain_text("L-JP")
    with second.expect_response("**/api/demo/" + demo.PRODUCT + "copies") as fresh:
        button(second, "返回文案与交付").click()
    assert fresh.value.ok
    expect(second.get_by_label("文案店铺")).to_have_value("L-US")
    expect(second.locator("option[value='L-JP']")).to_have_count(0)
    second.close()
    with page.expect_response("**/api/demo/" + READ) as denied:
        button(page, "重新读取").click()
    assert denied.value.status == 403
    expect(page.locator(".display [role=alert]")).to_be_visible()
    expect(page.locator(".timeline")).to_have_count(0)
    button(page, "返回文案与交付").click()
    expect(page.get_by_label("文案店铺")).to_have_value("L-US")
    expect(page.locator("option[value='L-JP']")).to_have_count(0)
    page.close()
    assert demo.request(port, peer, READ) == saved
    print("撤权后读写均拒绝，页面清空，另一位授权同事可回读。", flush=True)


def run(args):
    env = toolchain.environment()
    toolchain.check(env, docker=True, runtime_only=True)
    jar = args.jar.resolve()
    dev.check_jar(jar, display_baseline=args.baseline)
    expect.set_options(timeout=20000)
    settings = demo.settings()
    users = {key: settings["WORKBENCH_DEMO_" + key] for key in demo.USERS}
    folder = ROOT / ".local/validation"
    folder.mkdir(parents=True, exist_ok=True)
    ui.OUT = Path(tempfile.mkdtemp(prefix="display-", dir=folder))
    print("证据目录", ui.OUT.relative_to(ROOT), "JAR", sha256(jar.read_bytes()).hexdigest(), flush=True)
    with services.local_project(env, temporary=True) as (project, db), sync_playwright() as pw:
        runtime = env | db | settings
        browser = pw.chromium.launch(executable_path=args.chromium, headless=True)
        try:
            with smoke.running(jar, toolchain.java(env), runtime, display_baseline=args.baseline) as port:
                if args.baseline:
                    return baseline(browser, port, users["EASTOP"])
                saved = exercise(browser, port, users)
            with smoke.running(jar, toolchain.java(env), runtime) as port:
                restart(browser, project, port, users, settings["SPRING_FLYWAY_PLACEHOLDERS_EAST"], saved)
                if args.load:
                    from display_load import measure
                    measure(browser, port, project, users, settings["SPRING_FLYWAY_PLACEHOLDERS_WEST"])
        finally:
            browser.close()


if __name__ == "__main__":
    if not __debug__:
        sys.exit("请勿禁用 Python 断言。")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, default=ROOT / dev.JAR)
    parser.add_argument("--chromium")
    parser.add_argument("--baseline", action="store_true")
    parser.add_argument("--load", action="store_true")
    run(parser.parse_args())
