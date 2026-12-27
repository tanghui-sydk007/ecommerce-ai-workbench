"""#100 美店工单的换人、切单及 W05。同一成品重启，所有授权只在一次性合成库修改。"""
import argparse
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import sys
from uuid import UUID, uuid4

sys.path.insert(0, str(Path(__file__).resolve().parent))
from us_cases import (CASES, CS, ROOT, TARGET, button, click, command, demo, dev, display, evidence, expect, login,
                      read, select, services, smoke, sync_playwright, toolchain, ui)
from us_cases_basis import Trial
from us_cases_review import OP, permission


def exercise(t, project, browser, old):
    page = login(browser, t.port, t.cs, "cases/us?panel=contacts&from=inbox")
    select(page, "U2")
    slip = page.get_by_text("查看本单发货补证", exact=True)
    assert slip.count() == (0 if old else 1)
    if not old:
        slip.click()
        expect(page.locator(".case-detail")).to_contain_text("U2-1 应发 B，实发 A")
    ui.capture(page, "first-shipment")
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
    ui.capture(page, "denied")
    grant(CS, "ORIGINAL", "READ", True)
    t.act("U1", "CLAIM")
    requests = []
    for action in ("LINK", "SPLIT", "VERIFY"):
        body = t.act("U2", action)
        demo.request(t.port, t.cs, t.paths["U2"], body)
        requests.append(body)
    t.act("U2", "END")
    after_end = t.rows()["U2"]
    for req in requests:
        demo.request(t.port, t.cs, t.paths["U2"], req, 409 if old else 200)
        demo.request(t.port, t.cs, t.paths["U2"], req | dict(requestId=str(uuid4())), 409)
        if not old:
            for changed in (dict(version=after_end["version"]), dict(cycle=1), dict(pageVersion=11), dict(action="END")):
                demo.request(t.port, t.cs, t.paths["U2"], req | changed, 409)
    assert t.rows()["U2"] == after_end
    print("沟通推进后 LINK / SPLIT / VERIFY 原请求重放", 409 if old else 200, "新键旧版 409", flush=True)
    t.act("U2", "CLOSE")
    t.act("U1", "LINK")
    t.act("U1", "END")
    t.write(t.product("CREATE", target=TARGET))
    t.write(t.record(evidence("observed", 14, "32 mm")))
    original = t.rows()["U1"]["picture"]
    assert original["owner"] == t.ledger["staff"][str(OP)]
    demo.request(t.port, t.op, demo.PRODUCT + "transfer", dict(requestId=str(uuid4()), revision=1, reason="HANDOFF"))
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
    ui.capture(page, "verifier")
    peer = t.peer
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
    ui.capture(other, "claim")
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
    print("仅移除原文编辑权后同事认领", 409 if old else 200, "双会话同键只推进一版", flush=True)
    page.close()
    other.close()
    return requests, t.rows()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--old", type=Path)
    parser.add_argument("--out", type=Path, required=True)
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
        with sync_playwright() as pw, pw.chromium.launch(executable_path="/usr/bin/chromium", headless=True) as browser:
            with smoke.running(jar, toolchain.java(env), runtime) as port:
                t = Trial(port, settings)
                t.peer = t.op
                requests, rows = exercise(t, project, browser, bool(args.old))
        with smoke.running(jar, toolchain.java(env), runtime) as port:
            for req in requests:
                demo.request(port, t.cs, t.paths["U2"], req, 409 if args.old else 200)
            assert read(port, t.cs) == rows
            print("重启同键不新增，归属及两单历史不变。", flush=True)


if __name__ == "__main__":
    main()
