"""#100 美店工单的换人、切单及 W05。同一成品重启，所有授权只在一次性合成库修改。"""
import argparse
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import sys
from uuid import UUID, uuid4

sys.path.insert(0, str(Path(__file__).resolve().parent))
from us_cases import (CASES, CS, ROOT, TARGET, button, click, command, demo, dev, display, evidence, expect, login,
                      provision, read, select, services, smoke, sync_playwright, toolchain, ui)
from us_cases_basis import Trial
from us_cases_review import OP, permission


def capture(page, name):
    original = page.viewport_size
    ui.capture(page, name)
    page.set_viewport_size(dict(width=860, height=930))
    ui.capture(page, name + "-tablet")
    page.set_viewport_size(original)


def shipment_first(t, project, browser, old):
    page = login(browser, t.port, t.cs, "cases/us?panel=contacts&from=inbox")
    select(page, "U2")
    before = t.rows()
    if old:
        t.act("U2", "SPLIT", 409)
        assert t.rows() == before
        print("未关联时直接转查错发 HTTP 409", flush=True)
    else:
        t.act("U1", "SPLIT", 409)
        t.act("U2", "VERIFY", 409)
        page.get_by_text("查看本单发货补证", exact=True).click()
        click(page, "转查本单错发")
        t.act("U2", "LINK", 409)
        t.act("U2", "CLOSE", 409)
        click(page, "核实本单错发")
        t.act("U2", "CLOSE", 409)
        click(page, "核对本单沟通结束凭据")
        click(page, "确认本单已解决并结案")
        page.reload()
        expect(page.locator(".case-detail")).to_contain_text("第 1 次结案")
        after = t.rows()
        shipment = after["U2"]
        assert shipment["closed"] and shipment["verified"] and shipment["shipping"]
        assert shipment["picture"] is None and shipment["excluded"] is None
        assert after["U1"] == before["U1"]
        print("未关联时直接核实错发、核对沟通、独立结案。", flush=True)
    counts = provision(project, t.tenant, CS, "SELECT 'targets=' || count(*) FROM case_correction;")
    assert "targets=0" in counts.stdout
    capture(page, "direct")
    page.close()
    return [], t.rows()


def exercise(t, project, browser, old):
    page = login(browser, t.port, t.cs, "cases/us?panel=contacts&from=inbox")
    select(page, "U2")
    slip = page.get_by_text("查看本单发货补证", exact=True)
    assert slip.count() == (0 if old else 1)
    if not old:
        slip.click()
        expect(page.locator(".case-detail")).to_contain_text("U2-1 应发 B，实发 A")
    capture(page, "first-shipment")
    print("未关联前发货补证入口", slip.count(), flush=True)
    one = t.rows()["U1"]
    obj = UUID(one["item"]["id"])

    def grant(who, field, op, enabled):
        permission(project, t.tenant, who, "CASE", obj, field, op, enabled)

    grant(CS, "ORIGINAL", "READ", False)
    # The unauthorized original must not enter the DOM even for one render while the route refreshes.
    page.evaluate("""excerpt => {
      window.staleCase = false
      new MutationObserver(() => {
        if (document.querySelector('.case-detail')?.textContent.includes(excerpt)) window.staleCase = true
      }).observe(document.body, {subtree:true, childList:true, characterData:true})
    }""", one["excerpt"])
    with page.expect_response(lambda r: r.request.method == "GET" and r.url.endswith("/" + CASES)):
        page.locator(".us-cases aside").get_by_role("link", name="US-U1").click()
    expect(page.get_by_text("该工单当前不可用", exact=True)).to_be_visible()
    stale = page.evaluate("window.staleCase")
    print("切到已撤权工单时渲染过缓存原文", stale, flush=True)
    assert stale == old
    assert one["excerpt"] not in page.locator("body").inner_text()
    capture(page, "denied")
    grant(CS, "ORIGINAL", "READ", True)
    accepted_claim = t.act("U1", "CLAIM")
    requests = []
    for action in ("LINK", "SPLIT", "VERIFY"):
        body = t.act("U2", action)
        demo.request(t.port, t.cs, t.paths["U2"], body)
        requests.append(body)
    accepted_end = t.act("U2", "END")
    after_end = t.rows()["U2"]
    for req in requests:
        demo.request(t.port, t.cs, t.paths["U2"], req, 409 if old else 200)
        demo.request(t.port, t.cs, t.paths["U2"], req | dict(requestId=str(uuid4())), 409)
        if not old:
            for changed in (dict(version=after_end["version"]), dict(cycle=1), dict(pageVersion=11),
                            dict(assignment=9), dict(action="END")):
                demo.request(t.port, t.cs, t.paths["U2"], req | changed, 409)
    if not old:
        # Same actor, key and action but a different ticket is not a replay.
        demo.request(t.port, t.cs, t.paths["U1"], requests[0] | dict(assignment=t.rows()["U1"]["assignment"]), 409)
        assert t.rows()["U1"]["picture"] is None
        obj2 = UUID(after_end["item"]["id"])
        permission(project, t.tenant, CS, "CASE", obj2, "ORIGINAL", "EDIT", False)
        for req in requests:
            demo.request(t.port, t.cs, t.paths["U2"], req, 403)
        permission(project, t.tenant, CS, "CASE", obj2, "ORIGINAL", "EDIT", True)
    assert t.rows()["U2"] == after_end
    print("沟通推进后 LINK / SPLIT / VERIFY 原请求重放", 409 if old else 200, "新键旧版 409", flush=True)
    t.act("U2", "CLOSE")
    t.act("U1", "LINK")
    t.act("U1", "END")
    if not old:
        advanced = t.rows()
        demo.request(t.port, t.cs, t.paths["U1"], accepted_claim)
        demo.request(t.port, t.cs, t.paths["U2"], accepted_end)
        assert t.rows() == advanced
    t.write(t.product("CREATE", target=TARGET))
    t.write(t.record(evidence("observed", 14, "32 mm")))
    product = login(browser, t.port, t.op, "goods/US-103?panel=content")
    button(product, "页面与素材核验").click()
    expect(button(product, "完成位置核验")).to_be_visible()
    capture(product, "product")
    product.close()
    original = t.rows()["U1"]["picture"]
    assert original["owner"] == t.ledger["staff"][str(OP)]
    demo.request(t.port, t.op, demo.PRODUCT + "transfer", dict(requestId=str(uuid4()), revision=1, reason="HANDOFF"))
    peer = t.op
    t.op = t.cs
    observation = t.write(t.record(evidence("new-editor", 16, "32 mm")))
    step = observation["history"][-1]
    by = t.ledger["staff"][step["actor"]]
    assert step["actor"] == str(CS)
    # Neither a receipt nor a later handoff may substitute its actor for the observation.
    t.write(t.record(evidence("receipt", 17)))
    row = t.rows()["U1"]
    print("商品实见登记人与工单显示相同", by == row["picture"]["owner"], flush=True)
    assert (by == row["picture"]["owner"]) != old
    page.reload()
    expect(page.locator(".case-detail")).to_contain_text("合成原件/new-editor")
    if not old:
        expect(page.locator(".case-detail")).to_contain_text("实见登记人 " + by)
    capture(page, "verifier")
    for field in ("SUMMARY", "ORIGINAL"):
        for op in ("READ", "EDIT"):
            grant(OP, field, op, True)
    grant(CS, "ORIGINAL", "EDIT", False)
    before = read(t.port, peer)
    assert list(before) == ["U1"]
    target = before["U1"]
    assert target["item"]["canClaim"] != old
    claim = command(target, "CLAIM")
    other = login(browser, t.port, peer, "cases/us/" + str(obj) + "?panel=contacts&from=inbox")
    expect(other.locator(".case-detail")).to_contain_text("US-U1")
    capture(other, "claim")
    assert button(other, "认领本单").count() == (0 if old else 1)
    assert not t.rows()["U1"]["editable"]
    demo.request(t.port, t.cs, t.paths["U1"], command(row, "CLOSE"), 403)
    if old:
        demo.request(t.port, peer, t.paths["U1"], claim, 409)
        grant(CS, "SUMMARY", "EDIT", False)
        assert read(t.port, peer)["U1"]["item"]["canClaim"]
    with ThreadPoolExecutor(max_workers=2) as pool:
        retries = [pool.submit(demo.request, t.port, peer, t.paths["U1"], claim) for _ in range(2)]
        assert all(r.result()["saved"] for r in retries)
    if old:
        grant(CS, "SUMMARY", "EDIT", True)
    grant(CS, "ORIGINAL", "EDIT", True)
    taken = read(t.port, peer)["U1"]
    assert taken["item"]["mine"] and taken["assignment"] == row["assignment"] + 1
    assert taken["result"] == row["result"] and not t.rows()["U1"]["item"]["canClaim"]
    assert t.rows()["U2"]["closed"]
    demo.request(t.port, t.cs, t.paths["U1"], command(t.rows()["U1"], "CLAIM"), 409)
    if not old:
        assert taken["canClose"]
        demo.request(t.port, peer, t.paths["U1"], command(taken, "CLOSE"))
        closed = read(t.port, peer)["U1"]
        assert closed["closed"] and "实见登记人 " + by in closed["history"][0]["reason"]
        assert t.rows()["U1"]["history"] == closed["history"]
    print("仅移除原文编辑权后同事认领", 409 if old else 200, "双会话同键只推进一版", flush=True)
    page.close()
    other.close()
    return requests, t.rows()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--old", type=Path)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--chromium")
    parser.add_argument("--direct", action="store_true", help="先办错发，核对没有任何共享改图事项")
    args = parser.parse_args()
    if not __debug__:
        parser.error("请勿禁用断言")
    jar = args.old or ROOT / dev.JAR
    dev.check_jar(jar)
    env = toolchain.environment()
    toolchain.check(env, docker=True, runtime_only=True)
    settings = demo.settings()
    ui.OUT = args.out
    ui.OUT.mkdir(parents=True, exist_ok=True)
    expect.set_options(timeout=18000)
    with services.local_project(env, temporary=True) as (project, db):
        assert project.temporary
        runtime = env | db | settings
        with sync_playwright() as pw, pw.chromium.launch(executable_path=args.chromium, headless=True) as browser:
            with smoke.running(jar, toolchain.java(env), runtime) as port:
                t = Trial(port, settings)
                scenario = shipment_first if args.direct else exercise
                requests, rows = scenario(t, project, browser, bool(args.old))
        with smoke.running(jar, toolchain.java(env), runtime) as port:
            for req in requests:
                demo.request(port, t.cs, t.paths["U2"], req, 409 if args.old else 200)
            assert read(port, t.cs) == rows
            print("重启回读一致，归属及两单历史不变。", flush=True)


if __name__ == "__main__":
    main()
