"""构建 frontend/dist 后，用 Chromium 核对切换演示身份前后的标签与历史标题。"""
import argparse
from functools import partial
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from threading import Thread

from playwright.sync_api import expect, sync_playwright

DIST = Path(__file__).resolve().parents[1] / "frontend" / "dist"


def check_titles(page, session, expected):
    # 同文档后退时 document.title 可能与 Chromium 展示的标题不同。
    expect(page).to_have_title(expected)
    tab = session.send("Target.getTargetInfo")["targetInfo"]["title"]
    history = session.send("Page.getNavigationHistory")
    titles = [entry["title"] for entry in history["entries"]]
    active = titles[history["currentIndex"]]
    assert tab == active == expected, (tab, active, expected)
    assert all("JP-024" not in title for title in titles), titles


def check(browser, origin, actor):
    with browser.new_context(viewport={"width": 1440, "height": 960}) as context:
        page = context.new_page()
        session = context.new_cdp_session(page)
        page.route("**/*", lambda r: r.continue_() if r.request.url.startswith(origin + "/") else r.abort())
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
            message = "当前身份没有业务权限" if actor == "guest" else "当前范围无法打开这条记录"
            expect(page.get_by_text(message)).to_be_visible()
            expect(page.locator("article")).to_have_count(0)
            check_titles(page, session, "AI 运营工作台")

        page.go_forward()
        expect(page).to_have_url(origin + ("/#/goods?mine=1" if actor == "op" else "/#/goods"))
        check_titles(page, session, "商品与内容 · AI 运营工作台")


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
            with pw.chromium.launch(executable_path=args.chromium) as browser:
                for role in ("guest", "cs", "op"):
                    check(browser, f"http://127.0.0.1:{server.server_port}", role)
                    print(role, "前进后退与标题核验通过")
        finally:
            server.shutdown()
