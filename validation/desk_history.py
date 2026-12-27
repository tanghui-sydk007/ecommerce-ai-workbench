"""构建 frontend/dist 后，用 Chromium 核对缓存恢复与连续进退时的可见内容、标签和历史标题。"""
import argparse
from contextlib import contextmanager
from functools import partial
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from threading import Thread

from playwright.sync_api import expect, sync_playwright

DIST = Path(__file__).resolve().parents[1] / "frontend" / "dist"


@contextmanager
def desktop(browser, origin):
    with browser.new_context(viewport={"width": 1440, "height": 960}) as context:
        page = context.new_page()
        session = context.new_cdp_session(page)
        page.route("**/*", lambda r: r.continue_() if r.request.url.startswith(origin + "/") else r.abort())
        yield page, session


def check_titles(page, session, expected):
    # 同文档后退时 document.title 可能与 Chromium 展示的标题不同。
    expect(page).to_have_title(expected)
    tab = session.send("Target.getTargetInfo")["targetInfo"]["title"]
    history = session.send("Page.getNavigationHistory")
    titles = [entry["title"] for entry in history["entries"]]
    active = titles[history["currentIndex"]]
    assert tab == active == expected, (tab, active, expected)
    assert all("JP-024" not in title and "JP-117" not in title for title in titles), titles


def check_denied(page, session, actor):
    message = "当前身份没有业务权限" if actor in ("guest", "admin") else "当前范围无法打开这条记录"
    expect(page.get_by_text(message)).to_be_visible()
    expect(page.locator('article, a[href*="JP-"]')).to_have_count(0)
    expect(page.locator("body")).not_to_contain_text("45 mm")
    check_titles(page, session, "AI 运营工作台")


def check(browser, origin, actor):
    with desktop(browser, origin) as (page, session):
        page.goto(origin + "/#/inbox")
        page.locator('nav a[href="#/goods"]').click()
        page.get_by_role("link", name="我负责 1").click()
        expect(page).to_have_url(origin + "/#/goods?mine=1")
        expect(page.locator(".task")).to_have_count(1)
        page.keyboard.press("Control+k")
        page.locator("dialog[open] input").fill("JP-024")
        page.locator(".results a").click()
        detail = page.locator("article .breadcrumb")
        expect(detail).to_contain_text("问题处理 · JP-024")
        detail.get_by_role("link", name="返回商品与内容").click()
        expect(page).to_have_url(origin + "/#/goods?mine=1")
        expect(detail).to_contain_text("US-103")
        if actor != "op":
            page.get_by_label("切换演示身份").select_option(actor)
            expect(page).to_have_url(origin + "/#/goods")
            expect(page.get_by_label("切换演示身份")).to_have_value(actor)

        page.go_back()
        expect(page).to_have_url(origin + "/#/cases/JP-024?from=goods&mine=1")
        if actor == "op":
            expect(detail).to_contain_text("问题处理 · JP-024")
            check_titles(page, session, "问题处理 · AI 运营工作台")
        else:
            check_denied(page, session, actor)

        page.go_forward()
        expect(page).to_have_url(origin + ("/#/goods?mine=1" if actor == "op" else "/#/goods"))
        check_titles(page, session, "商品与内容 · AI 运营工作台")


def open_detail(page, code):
    page.get_by_role("button", name="搜索工作台").click()
    page.locator("dialog[open] input").fill(code)
    page.locator(".results a").click()
    expect(page.locator("article .breadcrumb")).to_contain_text("问题处理 · " + code)


def check_restored_page(browser, origin, scope, *, cached, full=False):
    with desktop(browser, origin) as (page, session):
        page.add_init_script("""addEventListener('pageshow', e => {
            window.restored = e.persisted
            window.cachedDetail = !!document.querySelector('article')
        })""")
        page.goto(origin + "/#/inbox")
        open_detail(page, "JP-024")
        link = page.url
        page.goto(origin + "/index.html#/inbox")
        expect(page.locator(".task")).to_have_count(5)
        if full:
            fill_session_storage(page)
        actor = scope if scope in ("guest", "cs") else "op"
        if actor != "op":
            page.get_by_label("切换演示身份").select_option(actor)
        elif scope == "us":
            page.get_by_label("店铺范围").select_option("us")
        check_titles(page, session, "我的待办 · AI 运营工作台")

        page.go_back(wait_until="commit" if cached else "load")
        expect(page).to_have_url(link)
        assert page.evaluate("window.restored") is cached, "实际缓存路径与测试设定不符"
        expect(page.locator("dialog input")).to_have_value("")
        expect(page.get_by_label("切换演示身份")).to_have_value(actor)
        if scope == "all":
            expect(page.locator("article .breadcrumb")).to_contain_text("问题处理 · JP-024")
            check_titles(page, session, "问题处理 · AI 运营工作台")
        else:
            assert not page.evaluate("window.cachedDetail"), "页面恢复时仍有旧详情"
            if scope in ("us", "cs"):
                expect(page.get_by_label("店铺范围")).to_have_value("us")
            check_denied(page, session, actor)

        page.go_forward(wait_until="commit" if cached else "load")
        expect(page).to_have_url(origin + "/index.html#/inbox")
        expect(page.get_by_label("切换演示身份")).to_have_value(actor)
        expect(page.locator(".task")).to_have_count({"guest": 0, "cs": 3, "us": 3, "all": 5}[scope])
        check_titles(page, session, "我的待办 · AI 运营工作台")


def fill_session_storage(page):
    # Only the isolated test tab. Leave too little space even for a one-character addition.
    assert page.evaluate("""() => {
        for (let size = 2 ** 22; size >= 1; size /= 2) {
            try {
                const key = String.fromCharCode(65 + Math.log2(size))
                sessionStorage.setItem(key, 'x'.repeat(size - 1))
            } catch (error) {
                if (error.name !== 'QuotaExceededError') throw error
            }
        }
        try { sessionStorage.setItem('probe', 'x') }
        catch (error) { return error.name === 'QuotaExceededError' }
        return false
    }"""), "未触发真实会话存储配额限制"


def check_full_storage(browser, origin, role):
    with desktop(browser, origin) as (page, session):
        page.add_init_script("addEventListener('pageshow', e => { window.restored = e.persisted })")
        page.goto(origin + "/#/inbox")
        identity = page.get_by_label("切换演示身份")
        identity.select_option("qa")
        identity.select_option("op")
        open_detail(page, "JP-024")
        link = page.url
        page.locator(".breadcrumb a").click()
        expect(page.locator(".breadcrumb")).to_contain_text("US-103")
        fill_session_storage(page)
        if role != "op":
            identity.select_option(role)
            expect(page.get_by_text("当前身份没有业务权限")).to_be_visible()
        page.goto(origin + "/index.html#/inbox")
        page.go_back(wait_until="commit")
        assert page.evaluate("window.restored"), "未恢复切换身份的缓存页"
        expect(identity).to_have_value(role)
        if role != "op":
            expect(page.locator("article, .task, .counter, .results a")).to_have_count(0)
        page.go_back(wait_until="commit")
        expect(page).to_have_url(link)
        if role == "op":
            expect(page.locator("article .breadcrumb")).to_contain_text("问题处理 · JP-024")
            check_titles(page, session, "问题处理 · AI 运营工作台")
        else:
            check_denied(page, session, role)


def check_consecutive(browser, origin, forward):
    with desktop(browser, origin) as (page, session):
        inbox = origin + "/#/inbox"
        page.goto(inbox)
        codes = ["JP-024", "JP-117"]
        for code in codes:
            open_detail(page, code)
            check_titles(page, session, "问题处理 · AI 运营工作台")
        if forward:
            page.go_back()
            page.go_back()
            step, undo = page.go_forward, page.go_back
        else:
            page.locator(".breadcrumb a").click()
            codes.reverse()
            step, undo = page.go_back, page.go_forward
        expect(page).to_have_url(inbox)
        for market in ("us", "all"):
            expect(page.locator(".breadcrumb")).to_contain_text("US-103")
            page.get_by_label("店铺范围").select_option(market)
            expect(page.locator(".task")).to_have_count(3 if market == "us" else 5)
            for move, code in ((step, codes[0]), (step, codes[1]), (undo, codes[0])):
                move()
                expect(page).to_have_url(origin + "/#/cases/" + code + "?from=inbox")
                if market == "us":
                    check_denied(page, session, "op")
                else:
                    expect(page.locator("article .breadcrumb")).to_contain_text("问题处理 · " + code)
                    check_titles(page, session, "问题处理 · AI 运营工作台")
            undo()
            expect(page).to_have_url(inbox)
            check_titles(page, session, "我的待办 · AI 运营工作台")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--chromium")
    args = parser.parse_args()
    if not __debug__ or not (DIST / "index.html").is_file():
        parser.error("请先构建前端并启用 Python 断言。")
    handler = partial(SimpleHTTPRequestHandler, directory=DIST)
    with ThreadingHTTPServer(("127.0.0.1", 0), handler) as server, sync_playwright() as pw:
        Thread(target=server.serve_forever, daemon=True).start()
        try:
            origin = f"http://127.0.0.1:{server.server_port}"
            scopes = ("guest", "cs", "us", "all")
            # 未命中缓存时，浏览器仍可能单独恢复旧的表单值。
            with pw.chromium.launch(executable_path=args.chromium, args=["--disable-back-forward-cache"]) as browser:
                for scope in scopes:
                    check_restored_page(browser, origin, scope, cached=False)
                    print(scope, "跨文档重新加载核验通过")
            # Playwright 默认禁用了前进后退缓存，恢复用例必须实际命中缓存。
            with pw.chromium.launch(executable_path=args.chromium,
                                    ignore_default_args=["--disable-back-forward-cache"]) as browser:
                for role in ("guest", "admin", "cs", "op"):
                    check(browser, origin, role)
                    print(role, "前进后退与标题核验通过")
                for scope in scopes:
                    check_restored_page(browser, origin, scope, cached=True)
                    print(scope, "跨文档缓存恢复核验通过")
                for role in ("guest", "admin", "op"):
                    check_full_storage(browser, origin, role)
                    print(role, "写满后切换并恢复原页核验通过")
                for scope in scopes:
                    check_restored_page(browser, origin, scope, cached=True, full=True)
                    print(scope, "写满后跨文档恢复核验通过")
                for forward in (False, True):
                    check_consecutive(browser, origin, forward)
                    print("连续前进" if forward else "连续后退", "受限与恢复可见的标题核验通过")
        finally:
            server.shutdown()
