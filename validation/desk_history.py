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


def check_restored_page(browser, origin, scope, *, cached, full=False, navigation=True):
    with desktop(browser, origin) as (page, session):
        if not navigation:
            page.add_init_script("Object.defineProperty(window, 'navigation', { value: undefined })")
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


# 首次启动前填满存储。保留少量余量、完全没有余量和只有一项旧偏好分别核验。
STARTUP_CASES = (
    ({}, 15, "guest"),
    ({}, 13, "us"),
    ({"actor": "op"}, 0, "cs"),
    ({"market": "jp"}, 0, "us"),
    ({"actor": "op"}, 0, None),
    ({"market": "jp"}, 0, None),
    ({}, 0, None),
    ({"actor": "op", "market": "jp"}, 0, None),
    ({"actor": "op", "market": "all"}, 0, "guest"),
)


def check_startup(browser, origin, legacy, room, choice):
    with desktop(browser, origin) as (page, session):
        page.goto(origin + "/assets/")
        page.evaluate("""([legacy, room]) => {
            for (const [key, value] of Object.entries(legacy)) sessionStorage.setItem('demo.' + key, value)
            sessionStorage.setItem('keep', 'untouched')
            if (room) sessionStorage.setItem('pad', 'x'.repeat(room - 3))
        }""", [legacy, room])
        fill_session_storage(page)
        page.evaluate("sessionStorage.removeItem('pad')")
        page.add_init_script("addEventListener('pageshow', e => { window.restored = e.persisted })")
        page.goto(origin + "/#/inbox")
        identity = page.get_by_label("切换演示身份")
        market = page.get_by_label("店铺范围")
        expect(identity).to_have_value("op")
        expect(market).to_have_value(legacy.get("market", "all"))
        if choice:
            (market if choice == "us" else identity).select_option(choice)
        actor = choice if choice in ("guest", "cs") else "op"
        shop = "us" if choice in ("us", "cs") else legacy.get("market", "all")

        def check_scope():
            expect(identity).to_have_value(actor)
            if actor == "guest":
                expect(page.locator("article, .task, .counter, .results a")).to_have_count(0)
            else:
                expect(market).to_have_value(shop)
                expect(page.locator(".task")).to_have_count({"us": 3, "jp": 2, "all": 5}[shop])
                if shop == "us":
                    expect(page.locator('a[href*="JP-"]')).to_have_count(0)
                if shop == "jp":
                    expect(page.locator('a[href*="US-"], a[href*="CS-"]')).to_have_count(0)
            assert page.evaluate("sessionStorage.getItem('keep')") == "untouched"

        check_scope()
        page.reload()
        check_scope()
        if not choice:
            open_detail(page, "JP-024")
        link = page.url
        page.goto(origin + "/index.html#/inbox")
        check_scope()
        page.go_back(wait_until="commit")
        expect(page).to_have_url(link)
        assert page.evaluate("window.restored"), "未命中首次打开的缓存页"
        check_scope()
        if not choice:
            expect(page.locator("article .breadcrumb")).to_contain_text("问题处理 · JP-024")
            check_titles(page, session, "问题处理 · AI 运营工作台")
        else:
            check_titles(page, session, "我的待办 · AI 运营工作台")


def check_local_reload(browser, origin, choice):
    # 没有任何可用槽位时，本页选择只随当前历史项刷新，不冒充已保存偏好。
    with desktop(browser, origin) as (page, session):
        page.goto(origin + "/assets/")
        fill_session_storage(page)
        page.add_init_script("addEventListener('pageshow', e => { window.restored = e.persisted })")
        page.goto(origin + "/#/inbox")
        field = page.get_by_label("店铺范围" if choice == "us" else "切换演示身份")
        field.select_option(choice)
        page.reload()
        expect(field).to_have_value(choice)
        page.locator('nav a[href="#/goods"]').click()
        expect(page).to_have_url(origin + "/#/goods")
        page.reload()
        expect(field).to_have_value(choice)
        expect(page.locator(".task")).to_have_count(2 if choice == "us" else 0)
        page.goto(origin + "/assets/")
        page.go_back(wait_until="commit")
        assert page.evaluate("window.restored")
        expect(field).to_have_value(choice)
        expect(page.locator('a[href*="JP-"]')).to_have_count(0)
        check_titles(page, session, "商品与内容 · AI 运营工作台")


def check_lost_scope(browser, origin):
    with desktop(browser, origin) as (page, session):
        page.add_init_script("addEventListener('pageshow', e => { window.restored = e.persisted })")
        page.goto(origin + "/#/inbox")
        open_detail(page, "JP-024")
        page.goto(origin + "/assets/")
        page.evaluate("sessionStorage.clear()")
        page.go_back(wait_until="commit")
        assert page.evaluate("window.restored")
        expect(page.get_by_label("切换演示身份")).to_have_value("guest")
        check_denied(page, session, "guest")


def fail_selection(page, field, value):
    # 定长替换不会增加配额，只给本页这次写入注入异常。
    page.evaluate("""() => {
        const write = Storage.prototype.setItem
        window.resumeWrites = () => { Storage.prototype.setItem = write }
        Storage.prototype.setItem = () => {
            window.failedWrite = true
            throw new DOMException('full', 'QuotaExceededError')
        }
    }""")
    field.select_option(value)
    page.evaluate("window.resumeWrites()")
    assert page.evaluate("window.failedWrite")


def check_lost_after_failure(browser, origin, legacy):
    with desktop(browser, origin) as (page, session):
        page.add_init_script("addEventListener('pageshow', e => { window.restored = e.persisted })")
        if legacy:
            page.goto(origin + "/assets/")
            page.evaluate("sessionStorage.setItem('demo.actor', 'op')")
            fill_session_storage(page)
        page.goto(origin + "/#/inbox")
        if not legacy:
            page.get_by_label("店铺范围").select_option("jp")
        actor = page.get_by_label("切换演示身份")
        fail_selection(page, actor, "guest")
        expect(actor).to_have_value("guest")
        page.goto(origin + "/assets/")
        page.evaluate("key => sessionStorage.removeItem(key)", "demo.actor" if legacy else "demo.scope")
        page.go_back(wait_until="commit")
        assert page.evaluate("window.restored")
        expect(actor).to_have_value("guest")
        page.reload()
        expect(actor).to_have_value("guest")
        expect(page.locator("article, .task, .counter, .results a")).to_have_count(0)
        check_titles(page, session, "我的待办 · AI 运营工作台")


def check_retry(browser, origin, saved, local, cached, navigation):
    with desktop(browser, origin) as (page, session):
        if not navigation:
            page.add_init_script("Object.defineProperty(window, 'navigation', {value: undefined})")
        page.add_init_script("addEventListener('pageshow', e => { window.restored = e.persisted })")
        page.goto(origin + "/#/inbox")
        market = page.get_by_label("店铺范围")
        market.select_option(saved)
        actor = page.get_by_label("切换演示身份")
        fail_selection(page, actor if local == "cs" else market, local)
        expect(actor).to_have_value("cs" if local == "cs" else "op")
        expect(market).to_have_value("us" if local == "cs" else local)
        page.goto(origin + "/index.html#/inbox")

        def check_pending():
            expect(page.get_by_text("重新选择", exact=False)).to_be_visible()
            expect(page.locator("article, .task, .counter, .results a")).to_have_count(0)
            check_titles(page, session, "我的待办 · AI 运营工作台")

        check_pending()
        page.go_back(wait_until="commit" if cached else "load")
        assert page.evaluate("window.restored") is cached
        check_pending()
        page.go_forward(wait_until="commit" if cached else "load")
        check_pending()
        page.reload()
        check_pending()
        actor.select_option("op")
        market.select_option(saved)
        page.reload()
        expect(market).to_have_value(saved)
        page.go_back(wait_until="commit" if cached else "load")
        assert page.evaluate("window.restored") is cached
        expect(market).to_have_value(saved)
        expect(page.locator(".task")).to_have_count(2 if saved == "jp" else 3)
        expect(page.locator(".breadcrumb")).to_contain_text("JP-024" if saved == "jp" else "US-103")
        expect(page.locator('a[href*="JP-"]' if saved == "us" else 'a[href*="US-"]')).to_have_count(0)
        check_titles(page, session, "我的待办 · AI 运营工作台")
        page.reload()
        expect(market).to_have_value(saved)
        expect(page.locator(".task")).to_have_count(2 if saved == "jp" else 3)


def check_recreated(browser, origin, cached, saved, tight=False):
    # New document removes the preference and explicitly saves the original shop.
    with desktop(browser, origin) as (page, session):
        page.add_init_script("addEventListener('pageshow', e => { window.restored = e.persisted })")
        if tight:
            page.goto(origin + "/assets/")
            # Leave exactly enough space for the key and two code units.
            page.evaluate("sessionStorage.setItem('pad', 'x'.repeat(9))")
            fill_session_storage(page)
            page.evaluate("sessionStorage.removeItem('pad')")
        page.goto(origin + "/#/inbox")
        market = page.get_by_label("店铺范围")
        market.select_option(saved)
        fail_selection(page, market, "all")
        expect(page.locator(".task")).to_have_count(5)
        page.goto(origin + "/index.html#/inbox")
        expect(page.get_by_text("重新选择", exact=False)).to_be_visible()
        expect(page.locator("article, .task, .counter, .results a")).to_have_count(0)
        page.get_by_label("切换演示身份").select_option("op")
        page.evaluate("sessionStorage.removeItem('demo.scope')")
        market.select_option(saved)
        assert page.evaluate("!!sessionStorage.getItem('demo.scope')?.trim()"), "选择仅停留在本页"
        page.reload()
        expect(market).to_have_value(saved)
        page.go_back(wait_until="commit" if cached else "load")
        assert page.evaluate("window.restored") is cached
        for reload in (False, True):
            if reload:
                page.reload()
            expect(market).to_have_value(saved)
            expect(page.locator(".task")).to_have_count(2 if saved == "jp" else 3)
            expect(page.locator('a[href*="JP-"]' if saved == "us" else 'a[href*="US-"]')).to_have_count(0)
            check_titles(page, session, "我的待办 · AI 运营工作台")


def check_no_slot(browser, origin, cached, change, navigation="both", free=False):
    with desktop(browser, origin) as (page, session):
        if navigation == "none":
            page.add_init_script("Object.defineProperty(window, 'navigation', { value: undefined })")
        elif navigation == "first":
            page.add_init_script("""if (location.pathname === '/index.html')
                Object.defineProperty(window, 'navigation', { value: undefined })""")
        page.goto(origin + "/assets/")
        fill_session_storage(page)
        page.add_init_script("addEventListener('pageshow', e => { window.restored = e.persisted })")
        page.goto(origin + "/#/inbox")
        actor = page.get_by_label("切换演示身份")
        # No slot and no tab log: even a fresh document cannot tell
        # whether an earlier selection failed. Require an explicit start.
        if navigation == "none":
            expect(page.get_by_text("重新选择", exact=False)).to_be_visible()
            actor.select_option("op")
        open_detail(page, "JP-024")
        link = page.url
        page.goto(origin + "/index.html#/inbox")
        if navigation != "both":
            expect(page.get_by_text("重新选择", exact=False)).to_be_visible()
            actor.select_option("op")
        expect(actor).to_have_value("op")
        if change:
            actor.select_option("guest")
            expect(page.locator("article, .task")).to_have_count(0)
            if free:
                page.evaluate("sessionStorage.clear()")
        page.go_back(wait_until="commit" if cached else "load")
        expect(page).to_have_url(link)
        assert page.evaluate("window.restored") is cached
        for reload in (False, True):
            if reload:
                page.reload()
            if change:
                expect(actor).to_have_value("guest")
                check_denied(page, session, "guest")
                expect(page.get_by_text("重新选择", exact=False)).to_be_visible()
            else:
                expect(page.locator("article .breadcrumb")).to_contain_text("问题处理 · JP-024")
                check_titles(page, session, "问题处理 · AI 运营工作台")
        page.go_forward(wait_until="commit" if cached else "load")
        expect(actor).to_have_value("guest" if change else "op")
        expect(page.locator(".task")).to_have_count(0 if change else 5)
        if navigation == "none":
            page.goto(origin + "/#/cases/JP-024")
            check_hidden(page, session, prompt=True)


def check_same_url(browser, origin, role):
    with desktop(browser, origin) as (page, session):
        page.goto(origin + "/assets/")
        fill_session_storage(page)
        page.goto(origin + "/#/inbox")
        page.evaluate("history.pushState(null, '', location.href)")
        actor = page.get_by_label("切换演示身份")
        actor.select_option(role)
        page.evaluate("addEventListener('popstate', () => { window.popped = true }, {once: true})")
        page.go_back()
        page.wait_for_function("window.popped")
        expect(actor).to_have_value(role)
        page.reload()
        expect(actor).to_have_value(role)
        expect(page.locator(".task")).to_have_count(0 if role == "guest" else 3)
        expect(page.locator('a[href*="JP-"]')).to_have_count(0)
        check_titles(page, session, "我的待办 · AI 运营工作台")


def check_missing_reload(browser, origin, choice):
    with desktop(browser, origin) as (page, session):
        page.goto(origin + "/#/inbox")
        actor = page.get_by_label("切换演示身份")
        if choice == "us":
            page.get_by_label("店铺范围").select_option(choice)
        else:
            actor.select_option(choice)
        expect(page.locator('a[href*="JP-"]')).to_have_count(0)
        page.evaluate("sessionStorage.clear()")
        for _ in range(2):
            page.reload()
            expect(actor).to_have_value("guest")
            expect(page.locator("article, .task, .counter, .results a")).to_have_count(0)
            expect(page.get_by_text("重新选择", exact=False)).to_be_visible()
        actor.select_option("op")
        expect(page.get_by_text("重新选择", exact=False)).to_have_count(0)
        page.reload()
        expect(page.locator(".task")).to_have_count(5)
        open_detail(page, "JP-024")
        check_titles(page, session, "问题处理 · AI 运营工作台")


def check_failed_identity(browser, origin, cached):
    # A readable but stale preference must not revive a different identity.
    with desktop(browser, origin) as (page, session):
        page.add_init_script("addEventListener('pageshow', e => { window.restored = e.persisted })")
        page.goto(origin + "/#/inbox")
        page.get_by_label("店铺范围").select_option("jp")
        actor = page.get_by_label("切换演示身份")
        fail_selection(page, actor, "guest")
        page.goto(origin + "/index.html#/inbox")
        expect(actor).to_have_value("guest")
        expect(page.get_by_text("重新选择", exact=False)).to_be_visible()
        expect(page.locator("article, .task, .counter, .results a")).to_have_count(0)
        actor.select_option("cs")
        page.go_back(wait_until="commit" if cached else "load")
        assert page.evaluate("window.restored") is cached
        expect(actor).to_have_value("cs")
        expect(page.get_by_label("店铺范围")).to_have_value("us")
        expect(page.locator(".task")).to_have_count(3)
        expect(page.locator('a[href*="JP-"]')).to_have_count(0)
        check_titles(page, session, "我的待办 · AI 运营工作台")


def check_read_access(browser, origin, role, failure):
    with desktop(browser, origin) as (page, session):
        page.add_init_script("""
            const read = Storage.prototype.getItem
            Storage.prototype.getItem = function (key) {
                if (window.blockReads && this === sessionStorage) {
                    window.blocked = true
                    throw new DOMException('unavailable', 'SecurityError')
                }
                return read.call(this, key)
            }
            window.blockReads = %s
        """ % ("true" if failure == "startup" else "false"))
        page.goto(origin + ("/#/goods" if role == "cs" else "/#/inbox"))
        actor = page.get_by_label("切换演示身份")
        market = page.get_by_label("店铺范围")
        if failure == "startup":
            expect(page.get_by_text("重新选择", exact=False)).to_be_visible()
        elif failure == "later":
            page.evaluate("window.blockReads = true")
        actor.select_option(role)
        if role == "qa":
            market.select_option("us")
        expect(page.locator(".counter")).to_have_text("3")
        if failure:
            assert page.evaluate("window.blocked")
        if role == "cs":
            # The first route change occurs just as storage becomes readable.
            page.evaluate("window.blockReads = false")
            page.locator('nav a[href="#/inbox"]').click()
            expect(page).to_have_url(origin + "/#/inbox")
            expect(page.locator(".task")).to_have_count(3)
        page.get_by_role("link", name="我负责 1").click()
        expect(page).to_have_url(origin + "/#/inbox?mine=1")
        expect(page.locator(".task")).to_have_count(1)
        expect(actor).to_have_value(role)
        expect(market).to_have_value("us")
        expect(page.locator(".breadcrumb")).to_contain_text("US-109" if role == "qa" else "CS-204")
        page.evaluate("window.blockReads = false")
        page.get_by_role("link", name="全部 3").click()
        expect(page.locator(".task")).to_have_count(3)
        expect(page.locator('a[href*="JP-"]')).to_have_count(0)
        check_titles(page, session, "我的待办 · AI 运营工作台")


def check_missing_between_pages(browser, origin, cached, key, remove, navigation=True):
    with desktop(browser, origin) as (page, session):
        if not navigation:
            page.add_init_script("Object.defineProperty(window, 'navigation', { value: undefined })")
        page.goto(origin + "/assets/")
        page.evaluate("key => sessionStorage.setItem(key, key === 'demo.market' ? 'us' : 'op:us    ')", key)
        page.add_init_script("addEventListener('pageshow', e => { window.restored = e.persisted })")
        page.goto(origin + "/#/inbox?mine=1")
        expect(page.get_by_label("店铺范围")).to_have_value("us")
        if remove:
            page.evaluate("key => sessionStorage.removeItem(key)", key)
        page.goto(origin + "/index.html#/inbox?mine=1")
        for back in (False, True):
            if back:
                page.go_back(wait_until="commit" if cached else "load")
                assert page.evaluate("window.restored") is cached
            if remove:
                expect(page.get_by_text("重新选择", exact=False)).to_be_visible()
                expect(page.locator("article, .task, .counter, .results a")).to_have_count(0)
            else:
                expect(page.get_by_label("店铺范围")).to_have_value("us")
                expect(page.locator(".task")).to_have_count(1)
                expect(page.locator(".breadcrumb")).to_contain_text("US-103")
            expect(page.locator('a[href*="JP-"]')).to_have_count(0)
            check_titles(page, session, "我的待办 · AI 运营工作台")


def check_new_preference(browser, origin, cached):
    # A tab may learn about a legacy single-shop preference after its first visit.
    with desktop(browser, origin) as (page, session):
        page.add_init_script("addEventListener('pageshow', e => { window.restored = e.persisted })")
        page.goto(origin + "/#/inbox?mine=1")
        expect(page.locator(".task")).to_have_count(2)
        page.evaluate("sessionStorage.setItem('demo.market', 'us')")
        page.goto(origin + "/index.html#/inbox")
        expect(page.get_by_label("店铺范围")).to_have_value("us")
        page.evaluate("sessionStorage.removeItem('demo.market')")
        page.go_back(wait_until="commit" if cached else "load")
        assert page.evaluate("window.restored") is cached
        expect(page.get_by_text("重新选择", exact=False)).to_be_visible()
        expect(page.locator("article, .task, .counter, .results a")).to_have_count(0)
        check_titles(page, session, "我的待办 · AI 运营工作台")


def visit_bridge(page, origin):
    # A different origin splits the same-tab navigation log. Serve it locally.
    bridge = origin.replace("127.0.0.1", "localhost") + "/bridge"
    page.route(bridge, lambda r: r.fulfill(content_type="text/html", body="<title>Bridge</title>"))
    page.goto(bridge)
    assert page.evaluate("location.origin") != origin
    return bridge


def check_hidden(page, session, *, prompt):
    check_denied(page, session, "guest")
    expect(page.locator(".task, .counter, .sources, .results a")).to_have_count(0)
    if prompt:
        expect(page.get_by_text("重新选择", exact=False)).to_be_visible()


def check_fresh_detail(page, session, origin, prompt=True):
    # A new document has no previous history.state for this URL.
    page.goto(origin + "/index.html#/cases/JP-024")
    check_hidden(page, session, prompt=prompt)
    page.reload()
    check_hidden(page, session, prompt=prompt)
    page.get_by_label("切换演示身份").select_option("op")
    page.get_by_label("店铺范围").select_option("jp")
    page.reload()
    expect(page.locator(".task")).to_have_count(2)
    expect(page.get_by_text("重新选择", exact=False)).to_have_count(0)
    open_detail(page, "JP-024")
    check_titles(page, session, "问题处理 · AI 运营工作台")


def check_guest_return(browser, origin, cached, refresh):
    with desktop(browser, origin) as (page, session):
        page.add_init_script("addEventListener('pageshow', e => { window.restored = e.persisted })")
        page.goto(origin + "/#/inbox")
        page.get_by_label("店铺范围").select_option("jp")
        open_detail(page, "JP-024")
        link = page.url
        bridge = visit_bridge(page, origin)
        page.goto(origin + "/index.html#/inbox")
        if refresh:
            page.reload()
        page.get_by_label("切换演示身份").select_option("guest")
        expect(page.locator(".task, article")).to_have_count(0)
        page.go_back(wait_until="commit" if cached else "load")
        expect(page).to_have_url(bridge)
        page.go_back(wait_until="commit" if cached else "load")
        expect(page).to_have_url(link)
        assert page.evaluate("window.restored") is cached
        # Check after the browser can deliver storage events queued before reload.
        page.evaluate("new Promise(done => requestAnimationFrame(() => requestAnimationFrame(done)))")
        check_hidden(page, session, prompt=cached)
        page.keyboard.press("Control+k")
        page.locator("dialog[open] input").fill("JP-024")
        expect(page.locator(".results a")).to_have_count(0)
        page.keyboard.press("Escape")
        check_fresh_detail(page, session, origin, prompt=cached)


def check_agent_transfer(browser, origin, crossing, failure):
    with desktop(browser, origin) as (page, session):
        if not crossing:
            page.add_init_script("Object.defineProperty(window, 'navigation', {value: undefined})")
        if failure:
            page.add_init_script("""if (location.pathname === '/') {
                const read = Storage.prototype.getItem
                window.blockReads = true
                Storage.prototype.getItem = function (key) {
                    if (window.blockReads && this === sessionStorage) {
                        throw new DOMException('unavailable', 'SecurityError')
                    }
                    return read.call(this, key)
                }
            }""")
        page.goto(origin + "/#/inbox")
        if failure:
            expect(page.get_by_text("重新选择", exact=False)).to_be_visible()
        actor = page.get_by_label("切换演示身份")
        actor.select_option("cs")
        expect(page.locator(".task")).to_have_count(3)
        page.evaluate("window.blockReads = false")
        if crossing:
            visit_bridge(page, origin)
        page.goto(origin + "/index.html#/inbox")
        for reload in (False, True):
            if reload:
                page.reload()
            if failure:
                expect(page.get_by_text("重新选择", exact=False)).to_be_visible()
                expect(page.locator("article, .task, .counter, .results a")).to_have_count(0)
            else:
                expect(actor).to_have_value("cs")
                expect(page.locator(".task")).to_have_count(3)
            expect(page.locator('a[href*="JP-"]')).to_have_count(0)
        if failure:
            actor.select_option("cs")
        page.get_by_role("link", name="我负责 1").click()
        page.reload()
        expect(actor).to_have_value("cs")
        expect(page.locator(".task")).to_have_count(1)
        expect(page.locator(".breadcrumb")).to_contain_text("CS-204")


def check_missing_confirmation(browser, origin, cached, lost):
    with desktop(browser, origin) as (page, session):
        page.add_init_script("""Object.defineProperty(window, 'navigation', {value: undefined})
            addEventListener('pageshow', e => { window.restored = e.persisted })""")
        page.goto(origin + "/#/inbox")
        page.get_by_label("店铺范围").select_option("jp")
        if lost:
            page.evaluate("sessionStorage.removeItem('demo.scope')")
        else:
            fail_selection(page, page.get_by_label("切换演示身份"), "cs")
            expect(page.locator(".task")).to_have_count(3)
        page.goto(origin + "/index.html#/inbox")
        expect(page.get_by_text("重新选择", exact=False)).to_be_visible()
        expect(page.locator("article, .task, .counter, .results a")).to_have_count(0)
        page.go_back(wait_until="commit" if cached else "load")
        assert page.evaluate("window.restored") is cached
        expect(page.get_by_text("重新选择", exact=False)).to_be_visible()
        expect(page.locator("article, .task, .counter, .results a")).to_have_count(0)
        check_fresh_detail(page, session, origin)


def check_compact_selection(browser, origin, cached, action, key="demo.scope"):
    with desktop(browser, origin) as (page, session):
        if action in ("failed", "full", "saved"):
            page.add_init_script("Object.defineProperty(window, 'navigation', {value: undefined})")
        page.add_init_script("addEventListener('pageshow', e => { window.restored = e.persisted })")
        page.goto(origin + "/assets/")
        # Leave room for the two-unit record or only an old preference.
        if key == "demo.scope":
            page.evaluate("sessionStorage.setItem('pad', 'x'.repeat(9))")
        else:
            page.evaluate("k => sessionStorage.setItem(k, k === 'demo.actor' ? 'op' : 'us')", key)
        fill_session_storage(page)
        page.evaluate("sessionStorage.removeItem('pad')")
        page.goto(origin + "/#/inbox")
        page.get_by_label("店铺范围").select_option("jp")
        assert page.evaluate("""key => {
            const value = sessionStorage.getItem(key)
            return value?.length === 2 && value.charCodeAt(0) === 0xe002
        }""", key)
        free_space = "Object.keys(sessionStorage).filter(k => k.length === 1).forEach(k => sessionStorage.removeItem(k))"
        if action not in ("full", "saved"):
            page.evaluate(free_space)
        open_detail(page, "JP-024")
        if action == "legacy":
            page.goto(origin + "/assets/")
            page.evaluate("sessionStorage.setItem('demo.actor', 'guest'); sessionStorage.setItem('demo.market', 'all')")
        else:
            page.goto(origin + "/index.html#/inbox")
            expect(page.get_by_label("店铺范围")).to_have_value("jp")
            if action in ("failed", "full"):
                fail_selection(page, page.get_by_label("切换演示身份"), "guest")
            elif action == "saved":
                page.get_by_label("切换演示身份").select_option("guest")
        page.go_back(wait_until="commit" if cached else "load")
        assert page.evaluate("window.restored") is cached
        if action:
            failed = action != "saved"
            check_hidden(page, session, prompt=failed)
            if action in ("full", "saved"):
                page.goto(origin + "/index.html#/cases/JP-024")
                check_hidden(page, session, prompt=failed)
                if not failed:
                    expect(page.get_by_text("重新选择", exact=False)).to_have_count(0)
                page.evaluate(free_space)
            check_fresh_detail(page, session, origin, prompt=failed)
        else:
            page.reload()
            expect(page.locator(".task")).to_have_count(2)
            expect(page.locator(".breadcrumb")).to_contain_text("JP-024")
            check_titles(page, session, "问题处理 · AI 运营工作台")


def check_cross_page(browser, origin, cached, kind, action, direct=False):
    with desktop(browser, origin) as (page, session):
        page.add_init_script("addEventListener('pageshow', e => { window.restored = e.persisted })")
        crossing = kind in ("foreign", "full", "reserved", "legacy-full", "blocked")
        if kind == "blocked":
            page.add_init_script("""Object.defineProperty(window, 'localStorage', {
                get() { throw new DOMException('blocked', 'SecurityError') }
            })""")
        if kind in ("no-api", "no-room"):
            page.add_init_script("Object.defineProperty(window, 'navigation', {value: undefined})")
        if kind in ("full", "legacy-full", "no-room"):
            page.goto(origin + "/assets/")
            if kind != "full":
                page.evaluate("sessionStorage.setItem('demo.market', 'jp')")
            if kind != "legacy-full":
                fill_session_storage(page)
        page.goto(origin + "/#/inbox?mine=1")
        actor = page.get_by_label("切换演示身份")
        market = page.get_by_label("店铺范围")
        if kind in ("reserved", "legacy-full"):
            fill_session_storage(page)
        elif kind not in ("full", "no-room"):
            market.select_option("jp")
        open_detail(page, "JP-024")
        link = page.url
        if crossing:
            bridge = visit_bridge(page, origin)
        if kind == "legacy":
            # The develop preview persists these two fields without touching demo.scope.
            page.goto(origin + "/assets/")
            if action:
                page.evaluate("""([role, shop]) => {
                    sessionStorage.setItem('demo.actor', role)
                    sessionStorage.setItem('demo.market', shop)
                }""", ["guest", "all"] if action == "guest" else ["op", "us"])
        else:
            page.goto(origin + "/index.html#/inbox")
            if action == "failed":
                expect(market).to_have_value("jp")
                fail_selection(page, actor, "guest")
            elif action == "guest":
                actor.select_option("guest")
            elif action == "us":
                if actor.input_value() == "guest":
                    actor.select_option("op")
                market.select_option("us")
            if action:
                expect(page.locator('a[href*="JP-"]')).to_have_count(0)
        if direct:
            page.evaluate("history.go(-2)")
            page.wait_for_url(link, wait_until="commit" if cached else "load")
        else:
            if crossing:
                page.go_back(wait_until="commit" if cached else "load")
                expect(page).to_have_url(bridge)
            page.go_back(wait_until="commit" if cached else "load")
        expect(page).to_have_url(link)
        expect(page.locator("main")).to_be_visible()
        assert page.evaluate("window.restored") is cached
        for reload in (False, True):
            if reload:
                page.reload()
            # A frozen copy behind a different origin cannot prove that
            # nothing changed. Only explicit selection may clear the prompt.
            if cached and crossing:
                check_hidden(page, session, prompt=True)
            elif action is None:
                expect(market).to_have_value("jp")
                expect(page.locator(".breadcrumb")).to_contain_text("问题处理 · JP-024")
                expect(page.locator(".task")).to_have_count(1)
                check_titles(page, session, "问题处理 · AI 运营工作台")
            elif kind == "full" or action == "failed":
                check_denied(page, session, "guest")
                expect(page.get_by_text("重新选择", exact=False)).to_be_visible()
                expect(page.locator(".task, .counter, .results a")).to_have_count(0)
            elif action == "us" and actor.input_value() == "op":
                expect(market).to_have_value("us")
                check_denied(page, session, "op")
            else:
                check_denied(page, session, "guest")
                expect(page.locator(".task, .counter, .results a")).to_have_count(0)
        if action or (cached and crossing):
            if kind == "no-room":
                page.evaluate("sessionStorage.clear()")
            if actor.input_value() == "guest":
                actor.select_option("op")
            market.select_option("jp")
            page.reload()
            expect(market).to_have_value("jp")
            open_detail(page, "JP-024")
            check_titles(page, session, "问题处理 · AI 运营工作台")


def jump(page, session, offset):
    # URL and DOM title can both be unchanged. Confirm a real history traversal.
    before = session.send("Page.getNavigationHistory")["currentIndex"]
    page.evaluate("""offset => {
        window.traversed = false
        addEventListener('popstate', () => requestAnimationFrame(() => {
            requestAnimationFrame(() => { window.traversed = true })
        }), {once: true})
        history.go(offset)
    }""", offset)
    page.wait_for_function("window.traversed")
    assert session.send("Page.getNavigationHistory")["currentIndex"] == before + offset


def check_identical_entries(browser, origin, direction, access):
    with desktop(browser, origin) as (page, session):
        page.goto(origin + "/#/inbox?mine=1")
        for _ in range(2):
            open_detail(page, "JP-024")
            detail = page.url
            page.locator(".breadcrumb a").click()
            expect(page).to_have_url(origin + "/#/inbox?mine=1")
        if direction == 1:
            jump(page, session, -4)
        market = page.get_by_label("店铺范围")
        if access != "unchanged":
            market.select_option("us")
        if access == "restored":
            # Populate both entries with the generic title before restoring access.
            for _ in range(2):
                jump(page, session, direction)
                check_denied(page, session, "op")
                jump(page, session, direction)
            direction *= -1
            market.select_option("all")
        for step in (direction, direction * 2, -direction * 2):
            jump(page, session, step)
            expect(page).to_have_url(detail)
            if access == "denied":
                check_denied(page, session, "op")
            else:
                expect(page.locator(".breadcrumb")).to_contain_text("问题处理 · JP-024")
                check_titles(page, session, "问题处理 · AI 运营工作台")


CROSS_PAGE_CASES = (
    ("legacy", "guest"), ("legacy", "us"), ("legacy", None),
    ("no-room", "failed"), ("reserved", "guest"), ("legacy-full", "guest"), ("blocked", "guest"),
    ("no-api", "failed"), ("no-api", "guest"), ("no-api", None), ("notify", "failed"),
    ("full", "guest"), ("full", "us"),
    ("foreign", "guest"), ("foreign", "us"), ("foreign", None),
    ("full", "guest", True), ("full", "us", True), ("foreign", "guest", True), ("foreign", None, True),
)


def check_saved_us(page, session, actor):
    expect(page.get_by_label("切换演示身份")).to_have_value(actor)
    expect(page.get_by_label("店铺范围")).to_have_value("us")
    expect(page.locator(".task")).to_have_count(3)
    expect(page.locator('a[href*="JP-"], p[role=status]')).to_have_count(0)
    check_titles(page, session, "我的待办 · AI 运营工作台")


def round_trip_us(page, session, cached, actor):
    check_saved_us(page, session, actor)
    page.reload()
    check_saved_us(page, session, actor)
    for move in (page.go_back, page.go_forward):
        move(wait_until="commit" if cached else "load")
        assert page.evaluate("window.restored") is cached
        check_saved_us(page, session, actor)
    page.reload()
    check_saved_us(page, session, actor)


def check_legacy_save(browser, origin, cached, setup, navigation=True):
    with desktop(browser, origin) as (page, session):
        if not navigation:
            page.add_init_script("Object.defineProperty(window, 'navigation', {value: undefined})")
        page.add_init_script("addEventListener('pageshow', e => { window.restored = e.persisted })")
        page.goto(origin + "/assets/")
        if setup != "market":
            page.evaluate("sessionStorage.setItem('demo.actor', 'op')")
        if setup != "actor":
            page.evaluate("sessionStorage.setItem('demo.market', 'jp')")
        if setup != "room":
            fill_session_storage(page)
        page.goto(origin + "/#/inbox")
        actor = page.get_by_label("切换演示身份")
        market = page.get_by_label("店铺范围")
        expect(market).to_have_value("all" if setup == "actor" else "jp")
        if setup == "retry":
            fail_selection(page, market, "us")
            page.reload()
            expect(page.get_by_text("重新选择", exact=False)).to_be_visible()
            actor.select_option("op")
        market.select_option("us")
        check_saved_us(page, session, "op")
        page.reload()
        check_saved_us(page, session, "op")
        page.goto(origin + "/index.html#/inbox")
        round_trip_us(page, session, cached, "op")


def check_initial_read(browser, origin, cached, navigation, failed):
    with desktop(browser, origin) as (page, session):
        if not navigation:
            page.add_init_script("Object.defineProperty(window, 'navigation', {value: undefined})")
        page.add_init_script("addEventListener('pageshow', e => { window.restored = e.persisted })")
        if failed:
            # Fail once on the original entry. Reads on back/forward remain real.
            page.add_init_script("""if (location.pathname === '/' &&
                performance.getEntriesByType('navigation')[0].type === 'navigate') {
                const read = Storage.prototype.getItem
                Storage.prototype.getItem = function (key) {
                    if (this === sessionStorage && key.startsWith('demo.')) {
                        Storage.prototype.getItem = read
                        throw new DOMException('unavailable', 'SecurityError')
                    }
                    return read.call(this, key)
                }
            }""")
        page.goto(origin + "/#/inbox")
        if failed:
            expect(page.get_by_text("重新选择", exact=False)).to_be_visible()
            expect(page.locator("article, .task, .counter")).to_have_count(0)
        else:
            expect(page.locator(".task")).to_have_count(5)
        page.goto(origin + "/index.html#/inbox")
        page.get_by_label("切换演示身份").select_option("cs")
        round_trip_us(page, session, cached, "cs")


def check_forced_replay(browser, origin, cached, after_save):
    # Deliberate storage substitution. Never count this as a natural traversal.
    with desktop(browser, origin) as (page, session):
        page.add_init_script("Object.defineProperty(window, 'navigation', {value: undefined})")
        page.add_init_script("addEventListener('pageshow', e => { window.restored = e.persisted })")
        page.goto(origin + "/#/inbox")
        page.get_by_label("店铺范围").select_option("jp")
        older = page.evaluate("Object.entries(sessionStorage)")
        actor = page.get_by_label("切换演示身份")
        actor.select_option("cs")
        check_saved_us(page, session, "cs")
        if not after_save:
            page.evaluate("sessionStorage.clear()")
            page.reload()
            expect(page.get_by_text("重新选择", exact=False)).to_be_visible()
        page.goto(origin + "/assets/")
        page.evaluate("""older => {
            sessionStorage.clear()
            for (const [key, value] of older) sessionStorage.setItem(key, value)
        }""", older)
        page.go_back(wait_until="commit" if cached else "load")
        assert page.evaluate("window.restored") is cached
        for reload in (False, True):
            if reload:
                page.reload()
            expect(page.get_by_text("重新选择", exact=False)).to_be_visible()
            expect(page.locator("article, .task, .counter, .results a")).to_have_count(0)
        actor.select_option("cs")
        page.reload()
        check_saved_us(page, session, "cs")


def check_legacy_guest(browser, origin, legacy, cached, route):
    # Use a real develop build at the alternate entry, sharing the tab's
    # origin. All preference changes below go through the two pages' controls.
    with desktop(browser, origin) as (page, session):
        page.route(origin + "/index.html", lambda r: r.fulfill(path=legacy / "index.html"))
        for asset in (legacy / "assets").iterdir():
            page.route(origin + "/assets/" + asset.name, lambda r, _request, file=asset: r.fulfill(path=file))
        page.add_init_script("addEventListener('pageshow', e => { window.restored = e.persisted })")
        older = origin + "/index.html#/inbox"
        current = origin + "/#/inbox"
        actor = page.get_by_label("切换演示身份")
        market = page.get_by_label("店铺范围")
        wait = "commit" if cached else "load"

        page.goto(older)
        actor.select_option("guest")
        expect(page.locator(".task, article")).to_have_count(0)
        page.goto(current)
        actor.select_option("op")
        market.select_option("jp")
        page.reload()
        expect(page.locator(".task")).to_have_count(2)

        if route == "forward":
            page.go_back(wait_until=wait)
            expect(page).to_have_url(older)
        else:
            page.goto(older)
        if route != "unchanged":
            actor.select_option("qa")
            actor.select_option("guest")
            expect(page.locator(".task, article")).to_have_count(0)
        if route == "detail":
            page.goto(origin + "/#/cases/JP-024")
        else:
            move = page.go_forward if route == "forward" else page.go_back
            move(wait_until=wait)
            expect(page).to_have_url(current)
            assert page.evaluate("window.restored") is cached

        def search(code, count):
            page.keyboard.press("Control+k")
            page.locator("dialog[open] input").fill(code)
            expect(page.locator(".results a")).to_have_count(count)
            page.keyboard.press("Escape")

        if route != "unchanged":
            for reload in (False, True):
                if reload:
                    page.reload()
                expect(actor).to_have_value("guest")
                expect(page.get_by_text("重新选择", exact=False)).to_be_visible()
                expect(page.locator(".task, article, .counter, .sources")).to_have_count(0)
                expect(page.locator("body")).not_to_contain_text("45 mm")
                title = "AI 运营工作台" if route == "detail" else "我的待办 · AI 运营工作台"
                check_titles(page, session, title)
                search("JP-024", 0)
            actor.select_option("op")
            market.select_option("jp")
        expect(market).to_have_value("jp")
        expect(page.locator(".task")).to_have_count(2)
        search("JP-024", 1)
        if route == "detail":
            page.locator('nav a[href="#/inbox"]').click()
            expect(page).to_have_url(current)
        market.select_option("us")
        page.reload()
        check_saved_us(page, session, "op")
        search("JP-024", 0)
        search("CS-204", 1)


def check_legacy_entries(browser, origin, legacy, cached):
    if legacy:
        for route in ("forward", "back", "detail", "unchanged"):
            check_legacy_guest(browser, origin, legacy, cached, route)
            print(cached, route, "旧页访客与未改选、切店搜索对照通过")


def check_scope_history(browser, origin, cached):
    for setup in ("both", "retry", "market", "actor", "room"):
        check_legacy_save(browser, origin, cached, setup)
        print(cached, setup, "旧偏好下改选后的刷新和进退通过")
    check_legacy_save(browser, origin, cached, "both", navigation=False)
    print(cached, "无导航接口、双旧偏好下保存美店通过")
    for navigation, failed in ((False, True), (True, True), (False, False)):
        check_initial_read(browser, origin, cached, navigation, failed)
        print(cached, navigation, failed, "新页明确保存后双向同步通过")
    for after_save in (False, True):
        check_forced_replay(browser, origin, cached, after_save)
        print(cached, after_save, "强制回填早期完整记录的模拟核验通过")
    for refresh in (True, False):
        check_guest_return(browser, origin, cached, refresh)
        print(cached, refresh, "跨来源改选后返回与新文档核验通过")
    for lost in (True, False):
        check_missing_confirmation(browser, origin, cached, lost)
        print(cached, lost, "无导航接口时丢失保存值或返回旧的临时选择核验通过")
    for action in ("legacy", "failed", "full", None):
        check_compact_selection(browser, origin, cached, action)
        print(cached, action, "紧凑记录切换和正常对照核验通过")
    for key in ("demo.actor", "demo.market"):
        for action in ("full", "saved"):
            check_compact_selection(browser, origin, cached, action, key)
            print(cached, key, action, "旧键紧凑选择在满额下的跨页核验通过")
    for case in CROSS_PAGE_CASES:
        check_cross_page(browser, origin, cached, *case)
        print(cached, case, "跨页恢复、刷新与正常访问核验通过")
    for navigation, free in (("none", False), ("none", True), ("first", False)):
        check_no_slot(browser, origin, cached, True, navigation, free)
        print(cached, navigation, free, "无存储余量且跨页通知不完整，身份变更后返回核验通过")
    check_new_preference(browser, origin, cached)
    print(cached, "另一页首次读到的单店偏好丢失后返回核验通过")
    check_missing_between_pages(browser, origin, cached, "demo.market", True, navigation=False)
    print(cached, "无导航接口时旧单店偏好丢失核验通过")
    for scope in ("guest", "all"):
        check_restored_page(browser, origin, scope, cached=cached, navigation=False)
        print(cached, scope, "缺少 Navigation API，存储正常时跨页核验通过")
    for key in ("demo.market", "demo.scope"):
        for remove in (True, False):
            check_missing_between_pages(browser, origin, cached, key, remove)
            print(cached, key, remove, "跨页前单店偏好保留与丢失核验通过")
    for navigation in (False, True):
        for saved, local in (("jp", "cs"), ("jp", "us"), ("us", "jp")):
            check_retry(browser, origin, saved, local, cached, navigation)
            print(cached, navigation, saved, local, "改选未保存时持续重选及明确确认后同步通过")
    check_failed_identity(browser, origin, cached)
    print(cached, "身份保存失败后跨页提示与重新确认核验通过")
    for saved in ("us", "jp"):
        check_recreated(browser, origin, cached, saved)
        print(saved, cached, "删除后重新保存原店核验通过")
    check_recreated(browser, origin, cached, "us", tight=True)
    print(cached, "仅能保存短记录时删后重存核验通过")
    for change in (True, False):
        check_no_slot(browser, origin, cached, change)
        print(change, cached, "无保存空间时跨文档返回核验通过")


def check_search_after_filter(browser, origin):
    with desktop(browser, origin) as (page, session):
        page.goto(origin + "/#/goods")
        expect(page.locator(".task")).to_have_count(2)
        # Invoke the shortcut on the first render of the filtered queue,
        # before a delayed hashchange could close the newly opened search.
        page.evaluate("""() => {
            window.addEventListener('hashchange', () => { window.changed = true }, { once: true })
            const watch = new MutationObserver(() => {
                if (document.querySelectorAll('.task').length !== 1) return
                watch.disconnect()
                window.dispatchEvent(new KeyboardEvent('keydown', {key: 'k', ctrlKey: true}))
            })
            watch.observe(document.body, {childList: true, subtree: true})
        }""")
        page.get_by_role("link", name="我负责 1").click()
        page.wait_for_function("window.changed")
        page.locator("dialog[open] input").fill("JP-024")
        page.locator(".results a").click()
        expect(page.locator(".breadcrumb")).to_contain_text("问题处理 · JP-024")
        check_titles(page, session, "问题处理 · AI 运营工作台")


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
    parser.add_argument("--legacy-dist", type=Path, help="同源对照用的旧版 frontend/dist")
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
                check_legacy_entries(browser, origin, args.legacy_dist, cached=False)
                check_scope_history(browser, origin, cached=False)
                for scope in scopes:
                    check_restored_page(browser, origin, scope, cached=False)
                    print(scope, "跨文档重新加载核验通过")
            # Playwright 默认禁用了前进后退缓存，恢复用例必须实际命中缓存。
            with pw.chromium.launch(executable_path=args.chromium,
                                    ignore_default_args=["--disable-back-forward-cache"]) as browser:
                check_legacy_entries(browser, origin, args.legacy_dist, cached=True)
                check_scope_history(browser, origin, cached=True)
                for crossing in (True, False):
                    for failure in (True, False):
                        check_agent_transfer(browser, origin, crossing, failure)
                        print(crossing, failure, "客服选择跨页及确认核验通过")
                for role in ("qa", "cs"):
                    for failure in ("startup", "later", None):
                        check_read_access(browser, origin, role, failure)
                        print(role, failure, "读取异常与正常筛选核验通过")
                for direction in (-1, 1):
                    for access in ("denied", "restored", "unchanged"):
                        check_identical_entries(browser, origin, direction, access)
                        print(direction, access, "同址跨条目标题核验通过")
                check_search_after_filter(browser, origin)
                print("筛选首帧打开搜索核验通过")
                for role in ("guest", "cs"):
                    check_same_url(browser, origin, role)
                    print(role, "同址后退再刷新核验通过")
                for choice in ("guest", "cs", "us"):
                    check_missing_reload(browser, origin, choice)
                    print(choice, "偏好丢失重载与重新选择核验通过")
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
                for legacy, room, choice in STARTUP_CASES:
                    check_startup(browser, origin, legacy, room, choice)
                    print(legacy, room, choice, "首次存储不足时刷新与恢复核验通过")
                for choice in ("guest", "us"):
                    check_local_reload(browser, origin, choice)
                    print(choice, "零余量时本页刷新及恢复核验通过")
                check_lost_scope(browser, origin)
                print("丢失已有记录时拒绝恢复核验通过")
                for legacy in (False, True):
                    check_lost_after_failure(browser, origin, legacy)
                    print("旧偏好" if legacy else "已存范围", "写入失败再丢失记录，后退及刷新核验通过")
                for forward in (False, True):
                    check_consecutive(browser, origin, forward)
                    print("连续前进" if forward else "连续后退", "受限与恢复可见的标题核验通过")
        finally:
            server.shutdown()
