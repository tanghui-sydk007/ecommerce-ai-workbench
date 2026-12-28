"""同一商品事项的手稿与店铺切换。仅使用一次性协作演示和合成实见。"""
import argparse
from contextlib import contextmanager
from pathlib import Path
import sys
import tempfile
from uuid import UUID

sys.path.insert(0, str(Path(__file__).resolve().parent))
import collaboration as ui
import display
from collaboration import ROOT, button, demo, dev, expect, login, services, smoke, sync_playwright, toolchain

COPIES = demo.PRODUCT + "copies"
CONTENT = "goods/US-103?panel=content"
DRAFTS = {"L-US": "US hand edit", "L-JP": "日文手改・未保存"}


def without_shop(project, tenant, mapping, operation="READ"):
    """Temporarily remove one listing grant from the disposable V1002 fixture."""
    shop, item = {"L-US": (3, 6), "L-JP": (9, 7)}[mapping]
    return without_grant(project, tenant, 1, shop, item, "SUMMARY", operation)


@contextmanager
def without_grant(project, tenant, actor, shop, item, field, operation):
    assert project.temporary
    assert (field, operation) in {("ORIGINAL", "READ"), ("SUMMARY", "READ"), ("SUMMARY", "EDIT")}
    identity = f"'{UUID(tenant)}','{UUID(int=actor)}','{UUID(int=shop)}','PRODUCT','{UUID(int=item)}','{field}','{operation}'"
    fields = "(merchant_id,subject_id,store_id,workspace,object_id,field_name,operation)"

    def execute(statement):
        sql = f"""BEGIN;
            SET LOCAL workbench.merchant = '{UUID(tenant)}';
            SET LOCAL workbench.subject = '{UUID(int=actor)}';
            {statement};
            COMMIT;"""
        return project.compose("exec", "-T", "postgres", "psql", "-X", "-v", "ON_ERROR_STOP=1",
                               "-U", "workbench_migrator", "-d", "workbench", "-c", sql, capture=True).stdout

    assert "DELETE 1" in execute(f"DELETE FROM object_access WHERE {fields} = ({identity})")
    try:
        yield
    finally:
        assert "INSERT 0 1" in execute(f"INSERT INTO object_access {fields} VALUES ({identity})")


def shop(page):
    return page.get_by_label("文案店铺")


def title(page):
    return page.get_by_label("标题", exact=True)


def select(page, mapping):
    shop(page).select_option(mapping)
    expect(shop(page)).to_have_value(mapping)
    ui.ready(page)


def prepare(browser, port, op, start):
    page = login(browser, port, op, CONTENT)
    for mapping, text in DRAFTS.items():
        select(page, mapping)
        title(page).fill(text)
    select(page, start)
    expect(title(page)).to_have_value(DRAFTS[start])
    return page


def inspect(page, start, panel):
    button(page, "换批清单" if panel == "list" else "页面与素材核验").click()
    if panel == "list":
        expect(page.locator(f'[data-shop="{start}"]')).to_be_visible()
    else:
        expect(page.locator('.shops [aria-pressed=true]')).to_contain_text(start)
    ui.ready(page)


def citation(browser, port, op, path):
    page = prepare(browser, port, op, "L-JP")
    inspect(page, "L-JP", "display")
    if path == "direct":
        button(page, "返回文案与交付").click()
    else:
        page.get_by_role("link", name="查看售后引用").click()
        expect(page.get_by_test_id("observed-value")).to_have_text("35 mm")
        expect(page.locator(".citation")).not_to_contain_text(DRAFTS["L-JP"])
        if path == "back":
            page.go_back()
        else:
            page.get_by_role("link", name="返回商品事项").click()
            page.get_by_text("多语言稿件", exact=True).click()
    expect(shop(page)).to_be_visible()
    current = shop(page).input_value()
    ui.capture(page, "reference-" + path)
    retained = []
    for mapping in DRAFTS:
        select(page, mapping)
        retained.append(title(page).input_value() == DRAFTS[mapping])
    page.close()
    print("售后引用", path, "返回", current, "美日手稿", retained, flush=True)
    return current == "L-JP" and all(retained)


def switch_away(page):
    # Playwright normally keeps background tabs focused. Let Chromium dispatch real blur/focus.
    with page.expect_popup() as opened:
        page.evaluate("void window.open('about:blank', '_blank')")
    other = opened.value
    for tab in (page, other):
        tab.context.new_cdp_session(tab).send("Emulation.setFocusEmulationEnabled", {"enabled": False})
    page.bring_to_front()
    page.wait_for_function("document.hasFocus()")
    ui.ready(page)
    other.bring_to_front()
    page.wait_for_function("!document.hasFocus()")
    return other


def changed(browser, port, op, project, tenant, start, panel, refresh):
    remaining = next(m for m in DRAFTS if m != start)
    page = prepare(browser, port, op, start)
    inspect(page, start, panel if panel != "focus" else "list")
    if panel == "focus":
        page.locator(f'[data-shop="{start}"]').get_by_role("link", name="查旧单").click()
        expect(page.get_by_label("店铺映射")).to_have_value(start)
        expect(page.get_by_label("查询情形")).to_have_value("OWNED")
        other = switch_away(page)
    elif refresh and panel == "display":
        page.locator(".shops button").filter(has_text=remaining).click()
        expect(page.locator(".shops [aria-pressed=true]")).to_contain_text(remaining)

    steps = []
    page.on("response", lambda r: steps.append((r.url.split("/")[-1], r.status))
            if "/api/demo/" in r.url else None)
    signed_out = page.locator("input[type=password]")
    label = f'{panel}-{start}-{"refresh" if refresh else "direct"}'
    with without_shop(project, tenant, start):
        demo.request(port, op, COPIES + "?mapping=" + start, expected=403)
        if panel == "focus":
            with page.expect_response("**/api/demo/desk"), page.expect_response(
                    lambda r: "/api/demo/" + demo.PRODUCT + "review" in r.url):
                page.bring_to_front()
            page.wait_for_function("document.hasFocus()")
            other.close()
            expect(page.locator(f'[aria-label="店铺映射"] option[value="{start}"]')).to_have_count(0)
            expect(page.get_by_label("店铺映射").or_(signed_out)).to_be_visible()
            if not signed_out.count():
                expect(page.get_by_label("店铺映射")).to_have_value(remaining)
                expect(page.get_by_label("查询情形")).to_have_value("OWNED")
                expect(page.get_by_label("实物证明", exact=True)).to_have_value("")
                ui.capture(page, "review-" + start)
                page.go_back()
        else:
            if refresh:
                button(page, "重新核对" if panel == "list" else "重新读取").click()
                expect(page.locator(".shops")).to_be_visible()
                expect(page.locator(".shops")).not_to_contain_text(start)
            button(page, "返回文案与交付").click()
        expect(shop(page).or_(signed_out)).to_be_visible()
        logged_in = not signed_out.count()
        kept = False
        if logged_in:
            expect(shop(page)).to_have_value(remaining)
            expect(shop(page).locator("option")).to_have_count(1)
            kept = title(page).input_value() == DRAFTS[remaining]
            ui.capture(page, label)
        print(label, "仍登录", logged_in, "保稿", kept, steps, flush=True)

    if logged_in:
        button(page, "刷新").click()
        expect(shop(page).locator("option")).to_have_count(2)
        select(page, start)
        expect(title(page)).to_have_value("")
        select(page, remaining)
        expect(title(page)).to_have_value(DRAFTS[remaining])
    page.close()
    return logged_in and kept and all(status == 200 for _, status in steps)


def cleared(browser, port, op, colleague, action):
    page = prepare(browser, port, op, "L-JP")
    if action == "leave":
        page.locator('nav a[href="#/goods"]').click()
        expect(page.locator(".items")).to_be_visible()
        page.go_back()
    else:
        if action == "401":
            # Omit authorization on one loopback request. The server supplies the actual denial.
            desk = f"http://127.0.0.1:{port}/api/demo/desk"
            page.route(desk, lambda route: route.continue_(headers={"Accept": "application/json"}), times=1)
            with page.expect_response(desk) as denied:
                button(page, "刷新").click()
            assert denied.value.status == 401
        else:
            button(page, "退出").click()
        login_field = page.locator("input[type=password]")
        expect(login_field).to_be_visible()
        expect(title(page)).to_have_count(0)
        login_field.fill(op if action == "401" else colleague)
        button(page, "进入工作台").click()
    for mapping in DRAFTS:
        select(page, mapping)
        expect(title(page)).to_have_value("")
    page.close()
    print("清稿对照", action, "两店均无前次手改。", flush=True)


def check_edits(page, label, revoked=None):
    ui.ready(page)
    expect(shop(page).locator("option")).to_have_count(2)
    selected = shop(page).input_value()
    values = {}
    for mapping in ("L-JP", "L-US"):
        select(page, mapping)
        values[mapping] = title(page).input_value()
        ui.capture(page, label + "-" + mapping)
    page.close()
    print(label, "返回", selected, "美日手改", [values[m] == DRAFTS[m] for m in DRAFTS], flush=True)
    expected = {m: "" if m == revoked else draft for m, draft in DRAFTS.items()}
    return values == expected and selected == ("L-US" if revoked == "L-JP" else "L-JP")


def search(browser, port, op, mode):
    page = prepare(browser, port, op, "L-JP")
    path = "**/api/demo/" + demo.PRODUCT + "cutover"
    held = []
    failures = []
    response = None
    if mode == "ready":
        inspect(page, "L-JP", "list")
    else:
        page.route(path, lambda route: held.append(route), times=1)
        page.on("requestfailed", lambda r: failures.append(r.failure) if r.url.endswith("/cutover") else None)
        with page.expect_request(path):
            button(page, "换批清单").click()
        expect(page.locator(".cutover [role=status]")).to_be_visible()
        assert len(held) == 1
        if mode == "delay":
            response = held[0].fetch()
            assert response.ok
    with page.expect_response("**/api/demo/desk") as fresh:
        page.keyboard.press("Control+k")
    assert fresh.value.status == 200
    if response:
        page.wait_for_timeout(420)  # Deliver the real response late, after the shortcut.
        held[0].fulfill(response=response)
    elif held:
        held[0].continue_()
    expect(page.locator("dialog[open]")).to_be_visible()
    page.keyboard.press("Escape")
    expect(page.locator("dialog[open]")).to_have_count(0)
    expect(shop(page)).to_be_visible()
    print("清单", mode, "搜索回读", fresh.value.status, "中断", failures, flush=True)
    return check_edits(page, "search-" + mode)


def recheck_reference(browser, port, op, project, tenant, order):
    page = prepare(browser, port, op, "L-JP")
    inspect(page, "L-JP", "display")
    page.get_by_role("link", name="查看售后引用").click()
    expect(page.get_by_test_id("observed-value")).to_have_text("35 mm")
    ui.ready(page)
    reads = []
    page.on("response", lambda r: reads.append(("observation" if "/observations/" in r.url
                                               else r.url.split("?")[0].split("/")[-1], r.status))
            if "/api/demo/" in r.url else None)

    def unavailable():
        expect(page.locator(".citation [role=alert]")).to_contain_text("引用不可用")
        expect(page.get_by_test_id("observed-value")).to_have_count(0)
        ui.ready(page)
        assert ("observation", 403) in reads
        print("引用", order, "返回前", reads, flush=True)

    revoked = None
    if order == "wrong-ref":
        # A missing reference also returns 403, even with both shops still authorized.
        wrong = page.url.split("&observation=")[0] + "&observation=" + str(UUID(int=0))
        page.evaluate("url => location.replace(url)", wrong)
        unavailable()
    elif order in ("manual", "other-shop"):
        revoked = "L-US" if order == "other-shop" else "L-JP"
        with without_shop(project, tenant, revoked):
            with page.expect_response(lambda r: "/display/observations/" in r.url) as reply:
                button(page, "重新核对").click()
            if revoked == "L-JP":
                unavailable()
            else:
                assert reply.value.status == 200
                expect(page.get_by_test_id("observed-value")).to_have_text("35 mm")
                ui.ready(page)
                print("引用", order, "返回前", reads, flush=True)
    else:
        revoked = "L-JP"
        other = switch_away(page)
        with without_shop(project, tenant, revoked):
            with page.expect_response("**/api/demo/desk"):
                page.bring_to_front()
            page.wait_for_function("document.hasFocus()")
            other.close()
            unavailable()
            if order == "return-first":
                page.go_back()
                expect(shop(page)).to_have_value("L-US")
                expect(shop(page).locator("option")).to_have_count(1)
                expect(title(page)).to_have_value(DRAFTS["L-US"])
                ui.ready(page)
    if order == "return-first":
        button(page, "刷新").click()
    else:
        page.go_back()
    return check_edits(page, "citation-" + order, revoked)


def exercise(browser, port, op, colleague, project, tenant, interruptions):
    goal, records = display.samples()
    create = display.command(0, "CREATE", target=goal)
    demo.request(port, op, display.PATH, create)
    saved = demo.request(port, op, display.PATH,
                         display.command(1, "RECORD", targetId=create["requestId"], evidence=records[2]))
    assert saved["items"][0]["observationRef"]
    original = {m: demo.request(port, op, COPIES + "?mapping=" + m) for m in DRAFTS}
    if interruptions:
        results = [search(browser, port, op, mode) for mode in ("hold", "hold-again", "delay", "ready")]
        for order in ("restore-first", "return-first", "manual", "other-shop", "wrong-ref"):
            results.append(recheck_reference(browser, port, op, project, tenant, order))
    else:
        results = round_trips(browser, port, op, colleague, project, tenant)
    for mapping, state in original.items():
        assert demo.request(port, op, COPIES + "?mapping=" + mapping) == state
    assert demo.request(port, op, display.READ) == saved
    print("服务端两店稿件、版本和实见未变。通过", sum(results), "/", len(results), flush=True)
    assert all(results)


def round_trips(browser, port, op, colleague, project, tenant):
    results = [citation(browser, port, op, path) for path in ("direct", "back", "task")]
    for start in DRAFTS:
        for panel in ("list", "display", "focus"):
            for refresh in ([False] if panel == "focus" else [True, False]):
                results.append(changed(browser, port, op, project, tenant, start, panel, refresh))
    for action in ("leave", "switch", "401"):
        cleared(browser, port, op, colleague, action)
    return results


def main(scenario=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, default=ROOT / dev.JAR)
    parser.add_argument("--chromium")
    if scenario is None:
        parser.add_argument("--interruptions", action="store_true", help="验证加载中搜索、引用失效及撤权与返回的先后顺序")
    args = parser.parse_args()
    if not __debug__:
        sys.exit("请勿禁用 Python 断言。")
    env = toolchain.environment()
    jar = args.jar.resolve()
    dev.check_jar(jar)
    toolchain.check(env, docker=True, runtime_only=True)
    settings = demo.settings()
    target = ROOT / ".local/validation"
    target.mkdir(parents=True, exist_ok=True)
    ui.OUT = Path(tempfile.mkdtemp(prefix="product-session-", dir=target))
    with services.local_project(env, temporary=True) as (project, db), sync_playwright() as pw:
        assert project.temporary
        browser = pw.chromium.launch(executable_path=args.chromium, headless=True)
        try:
            print("Chromium", browser.version, ui.OUT.relative_to(ROOT), flush=True)
            with smoke.running(jar, toolchain.java(env), env | db | settings) as port:
                if scenario:
                    scenario(browser, port, settings, project)
                else:
                    exercise(browser, port, settings["WORKBENCH_DEMO_EASTOP"], settings["WORKBENCH_DEMO_EASTCS"], project,
                             settings["SPRING_FLYWAY_PLACEHOLDERS_EAST"], args.interruptions)
        finally:
            browser.close()


if __name__ == "__main__":
    main()
