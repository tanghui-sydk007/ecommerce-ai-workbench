"""#8 在一次性 Docker 项目中实操交接和固定响应。独立于默认离线检查。"""

import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from http.client import HTTPConnection
import json
from pathlib import Path
import re
import sys
import tempfile
from threading import Barrier
import time
from uuid import UUID, uuid4

try:
    from playwright.sync_api import sync_playwright, expect
except ImportError:
    sys.exit("该专项检查需要 Python Playwright 和 Chromium。安装说明见 README。")

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "tools"))
import demo
import dev
import services
import smoke
import toolchain

# 编号和期望值仅在测试中使用。每条记录由不同角色发起，接手后复用同一套操作。
ITEMS = (
    ('US-103', 'goods', 'EASTOP', 'EASTCS', '提取规格', '15–32 mm', '待核供货切换日期，切换前先查批次。'),
    ('CS-204', 'cases', 'EASTCS', 'EASTOP', '拟写答复', 'batch label', '请在收到包裹后提供批次标签照片，暂不能确认安装。'),
)
SUBJECTS = {'EASTOP': UUID(int=1), 'EASTCS': UUID(int=2)}


def button(page, title):
    return page.get_by_role('button', name=title, exact=True)


def ready(page):
    expect(button(page, '刷新')).to_be_enabled()


def capture(page, label):
    if page.locator("input[type=password]").count():
        raise RuntimeError('登录界面禁止截图')
    if page.locator("article").count():
        page.locator("article").evaluate("node => node.scrollTop = 0")
    page.screenshot(path=OUT / f"{label}.png", animations="disabled")


def login(browser, port, token, target="inbox"):
    page = browser.new_page(viewport={"width": 1360, "height": 1120}, locale="zh-CN", timezone_id="Asia/Shanghai")
    origin = f"http://127.0.0.1:{port}"
    page.route("**/*", lambda route: route.continue_() if route.request.url.startswith(origin + "/") else route.abort())
    page.set_default_timeout(15000)
    page.goto(f"{origin}/?demo=1#/{target}")
    page.locator("input[type=password]").fill(token)
    button(page, "进入工作台").click()
    ready(page)
    return page


def open_task(page, code, area):
    row = page.locator(f'.items a[href^="#/{area}/{code}?"]')
    expect(row).to_have_count(1)
    with page.expect_response("**/api/demo/desk") as reply:
        row.click()
    assert reply.value.ok
    ready(page)
    expect(page.locator("article .breadcrumb")).to_contain_text(code)


def save(page, draft, version):
    page.get_by_label("内部草稿", exact=True).fill(draft)
    button(page, "保存草稿").click()
    expect(page.locator("article")).to_contain_text(f"已保存 · v{version}")


def generate(browser, port, user, item):
    code, area, role, peer, action, text, draft = item
    page = login(browser, port, user[role])
    expect(page.locator('.task')).to_have_count(2)
    start = time.perf_counter()
    open_task(page, code, area)
    opened = time.perf_counter()
    button(page, "核对原文").click()
    original = page.get_by_role('dialog')
    expect(original).to_contain_text("15–32 mm" if area == 'goods' else "35 mm thick desk")
    expect(original).to_contain_text("15–35 mm")
    before = time.perf_counter()
    capture(page, code + '-1-source')
    after = time.perf_counter()
    page.keyboard.press("Escape")
    button(page, action).click()
    expect(page.locator(".candidate")).to_contain_text(text)
    elapsed = time.perf_counter() - start - (after - before)
    print(f"{code} 待办到原记录={(opened-start)*1000:.0f}ms 待办到候选={elapsed*1000:.0f}ms", flush=True)
    capture(page, code + '-2-candidate')
    button(page, "带入草稿").click()
    button(page, "确认采纳").click()
    expect(page.locator('article')).to_contain_text('已保存 · v1 · 已采纳')
    button(page, "转交").click()
    button(page, "确认转交").click()
    expect(page.locator(".read-only")).to_contain_text(text)
    page.close()


def handoff(browser, port, user, item):
    code, area, role, peer, action, text, draft = item
    page = login(browser, port, user[peer])
    open_task(page, code, area)
    expect(page.get_by_label('内部草稿', exact=True)).to_have_value(re.compile(re.escape(text)))
    page.locator(".collaboration details").first.locator("summary").click()
    expect(page.locator(".collaboration")).to_contain_text("交接未完事项")
    capture(page, code + '-3-transfer')
    button(page, "退回").click()
    button(page, "确认退回").click()
    expect(button(page, "认领")).to_be_enabled()
    page.close()
    page = login(browser, port, user[role])
    open_task(page, code, area)
    button(page, "认领").click()
    expect(button(page, action)).to_be_enabled()
    page.get_by_label("本次运行").select_option("TIMEOUT")
    button(page, action).click()
    expect(page.locator("article")).to_contain_text("待对账")
    expect(button(page, action)).to_be_disabled()
    save(page, draft, 2)
    capture(page, code + '-4-timeout')
    page.close()
    print(f"{code} 转交、退回、认领、超时后保存人工稿通过", flush=True)


def check_restart(browser, port, user, item):
    code, area, role, peer, action, text, draft = item
    page = login(browser, port, user[role], f"{area}/{code}")
    expect(page.get_by_label("内部草稿", exact=True)).to_have_value(draft)
    expect(page.locator("article")).to_contain_text("待对账")
    demo.request(port, user[role], f"tasks/{code}/start", dict(
        requestId=str(uuid4()), evidenceRevision=2, version=2, mode="NORMAL"), 409)
    button(page, "模拟迟到结果").click()
    expect(page.locator('.candidate')).to_contain_text(text)
    expect(page.locator('article')).to_contain_text("迟到结果，仅供对比")
    expect(button(page, "带入草稿")).to_have_count(0)
    expect(page.get_by_label("内部草稿", exact=True)).to_have_value(draft)
    capture(page, code + '-5-late')
    page.close()
    print(f"{code} 重启后保留人工稿 v2，拒绝重发，迟到仅对比", flush=True)


def revoke(project, merchant, role, area, partial=False):
    assert project.temporary
    subject = SUBJECTS[role]
    workspace = {"goods": "PRODUCT", "cases": "CASE"}[area]
    condition = "AND field_name='ORIGINAL' AND operation='READ'" if partial else ""
    sql = f"""BEGIN;
        SET LOCAL workbench.merchant = '{UUID(merchant)}';
        SET LOCAL workbench.subject = '{subject}';
        DELETE FROM object_access WHERE merchant_id = '{UUID(merchant)}' AND subject_id = '{subject}'
        AND store_id = '{UUID(int=3)}' AND workspace = '{workspace}' AND object_id = '{UUID(int=4)}' {condition};
        COMMIT;"""
    result = project.compose('exec', '-T', 'postgres', 'psql', '-X', '-v', 'ON_ERROR_STOP=1',
                             '-U', 'workbench_migrator', '-d', 'workbench', '-c', sql, capture=True)
    assert ('DELETE 1' if partial else 'DELETE 6') in result.stdout.splitlines()


def revoke_remaining(project, merchant, role):
    """只撤本次演示中该用户的样例残余权限、商品资料、文案复核和独立工单授权。"""
    assert project.temporary
    subject = SUBJECTS[role]
    owner = f"merchant_id = '{UUID(merchant)}' AND subject_id = '{subject}'"
    # V1000–V1003、V1017、V1026 的 (店铺, 工作区, 对象)，UUID 尾段按十六进制读取。
    objects = [(3, 'PRODUCT' if role == 'EASTOP' else 'CASE', 4),
               (3, 'PRODUCT', 5), (3, 'PRODUCT', 6), (9, 'PRODUCT', 7),
               (3, 'PRODUCT', 8), (3, 'PRODUCT', 0x10),
               (9, 'CASE', 0x101), (9, 'CASE', 0x102)]
    if role == 'EASTCS':
        objects.extend([(3, 'CASE', 0x201), (3, 'CASE', 0x202)])
    targets = ', '.join(f"('{UUID(int=store)}', '{area}', '{UUID(int=obj)}')" for store, area, obj in objects)
    sql = f"""BEGIN;
        SET LOCAL workbench.merchant = '{UUID(merchant)}';
        SET LOCAL workbench.subject = '{subject}';
        DELETE FROM copy_review_grant WHERE {owner}
        AND store_id = '{UUID(int=3)}' AND workspace = 'PRODUCT' AND object_id = '{UUID(int=5)}'
        AND mapping IN ('L-US', 'L-JP');
        DELETE FROM object_access WHERE {owner} AND (store_id, workspace, object_id) IN ({targets});
        DO $$ BEGIN
            IF EXISTS (SELECT 1 FROM object_access WHERE {owner})
               OR EXISTS (SELECT 1 FROM copy_review_grant WHERE {owner}) THEN
                RAISE EXCEPTION 'Unexpected remaining demo grants';
            END IF;
        END $$;
        COMMIT;"""
    project.compose('exec', '-T', 'postgres', 'psql', '-X', '-v', 'ON_ERROR_STOP=1',
                    '-U', 'workbench_migrator', '-d', 'workbench', '-c', sql, capture=True)


def take_over(browser, port, user, item, project, merchant):
    code, area, role, peer, action, text, draft = item
    revoke(project, merchant, role, area, partial=True)
    remaining = demo.request(port, user[role])["tasks"]
    assert len(remaining) == 1 and remaining[0]["id"] != code
    if area == "goods":
        assert len(remaining[0]["sources"]) == 1
        assert remaining[0]["sources"][0]["title"].startswith("客户来信")
    page = login(browser, port, user[role], f"{area}/{code}")
    expect(page.locator('article')).to_have_count(0)
    expect(page.locator('main')).to_contain_text('无法打开')
    expect(page.locator('main')).not_to_contain_text(code)
    capture(page, code + '-6-denied')
    page.close()
    demo.request(port, user[role], f"tasks/{code}/save",
                 dict(requestId=str(uuid4()), version=2, draft='拒绝写入'), 403)
    page = login(browser, port, user[peer])
    open_task(page, code, area)
    button(page, "认领").click()
    expect(page.get_by_label('内部草稿', exact=True)).to_have_value(draft)
    page.get_by_label('本次运行').select_option("DISABLED")
    button(page, action).click()
    expect(page.locator('article')).to_contain_text("模型已关闭")
    save(page, draft + "（已交接）", 3)
    capture(page, code + '-7-disabled')
    print(f"{code} 旧链接失效，另一位同事接手，停用后手工保存 v3", flush=True)
    return page


def offline(page, item):
    code, area, role, peer, action, text, draft = item
    page.get_by_label('本次运行').select_option("NORMAL")
    button(page, action).click()
    expect(page.locator("article")).to_contain_text("调用暂停", timeout=20000)
    expect(page.locator('article')).to_contain_text('调用 0 次')
    page.reload()
    ready(page)
    expect(page.get_by_label('内部草稿', exact=True)).to_have_value(draft + "（已交接）")
    capture(page, code + '-8-paused')
    print(f"{code} Redis 断开后暂停，调用 0 次，恢复 v3", flush=True)


def race(port, accounts, code, caller):
    """第二商家使用相同的内部对象号。让两个独立 HTTP 连接争抢同一版本。"""
    def task(result):
        return next(t for t in result["tasks"] if t["id"] == code)

    users = [accounts["WESTOP"], accounts["WESTCS"]]
    base = f"tasks/{code}/"
    record = task(demo.request(port, accounts[caller]))
    assert record["revision"] == 1 and not record["generation"]["runs"]
    release = dict(revision=1, reason="HANDOFF", requestId=str(uuid4()))
    for _ in range(2):
        assert task(demo.request(port, accounts[caller], base + "release", release))["revision"] == 2
    claims = [dict(revision=2, reason="REASSIGNED", requestId=str(uuid4())) for _ in users]
    barrier = Barrier(2)

    def claim(i):
        with closing(HTTPConnection(smoke.HOST, port, timeout=15)) as client:
            client.connect()
            barrier.wait(10)
            client.request("POST", "/api/demo/" + base + "claim", json.dumps(claims[i]),
                           {"Authorization": "Bearer " + users[i], "Content-Type": "application/json"})
            with client.getresponse() as response:
                return response.status

    with ThreadPoolExecutor(max_workers=2) as pool:
        statuses = list(pool.map(claim, range(2)))
    assert sorted(statuses) == [200, 409], statuses
    winner = statuses.index(200)
    actor = users[winner]
    after = task(demo.request(port, actor, base + "claim", claims[winner]))
    assert after["revision"] == 3 and after["owner"] == ("op", "cs")[winner]
    assert len(after["history"]) == 3
    demo.request(port, actor, base + "claim", claims[winner] | {"reason": "ABSENCE"}, 409)
    start = dict(mode="NORMAL", evidenceRevision=2, version=0, requestId=str(uuid4()))
    demo.request(port, actor, base + "start", start | {"evidenceRevision": 1}, 403)
    demo.request(port, actor, base + "start", start | {"tool": "refund"}, 400)
    demo.request(port, users[1 - winner], base + "start", start, 403)
    for _ in range(2):
        runs = task(demo.request(port, actor, base + "start", start))["generation"]["runs"]
        assert len(runs) == 1 and runs[0]["calls"] == runs[0]["cost"] == 1 and runs[0]["status"] == "READY"
    demo.request(port, accounts["EASTOP"], base + "start", start, 403)
    print(code, "并发认领 200/409，旧依据、越权工具、非负责人和跨商家写入均被拒绝。重放后仍仅调用一次。")


def navigation(browser, port, user):
    page = login(browser, port, user["EASTOP"])
    for area, title, count in (("settings", "管理设置", 0), ("goods", "商品与内容", 1),
                               ("cases", "问题处理", 1), ("inbox", "我的待办", 2)):
        with page.expect_response("**/api/demo/desk"):
            page.locator(f'nav a[href="#/{area}"]').click()
        ready(page)
        expect(page.locator("h1")).to_have_text(title)
        expect(page.locator(".task")).to_have_count(count)
    page.keyboard.press("Control+k")
    page.locator("dialog[open] input").fill("CS-204")
    expect(page.locator(".results a")).to_have_count(1)
    page.locator(".results a").click()
    expect(page.locator("article .breadcrumb")).to_contain_text("CS-204")
    ready(page)
    button(page, "退出").click()
    expect(page.locator("article, .task")).to_have_count(0)
    page.close()
    print("四个入口、搜索回原记录、退出检查通过。")


def first_session(browser, port, user):
    navigation(browser, port, user)
    for step in (generate, handoff):
        for item in ITEMS:
            def other():
                return next(t for t in demo.request(port, user[item[2]])["tasks"] if t["id"] != item[0])
            before = other()
            step(browser, port, user, item)
            assert before == other(), "处理当前对象不应改变另一工作区的记录"
    before = demo.request(port, user["EASTOP"])
    race(port, user, "US-203", "WESTOP")
    race(port, user, "CS-304", "WESTCS")
    assert before == demo.request(port, user["EASTOP"]), "操作第二商家不应影响第一商家"


def reload_without_tasks(page, item, port, user):
    code, _, _, peer, *_ = item
    with page.expect_response("**/api/demo/desk") as reply:
        page.reload()
    assert reply.value.ok
    ready(page)
    desk = reply.value.json()
    assert desk['actor'] == {'EASTOP': 'op', 'EASTCS': 'cs'}[peer]
    assert desk['tasks'] == [] and desk['productMappings'] == []
    assert desk.get('usSupply') is None and desk.get('imageTarget') is None
    expect(page.locator('main')).not_to_contain_text(code)
    expect(page.locator('.task, article')).to_have_count(0)
    # 两个工单接口的无权响应不同。日店返回空队列且不计数，美店拒绝读取。
    japan = demo.request(port, user[peer], 'cases')['queue']
    assert desk['hasCaseInbox'] is (japan['counts'] is not None)
    if not desk['hasCaseInbox']:
        assert japan['items'] == [] and not japan['canSync']
    demo.request(port, user[peer], 'cases/us', expected=200 if desk['hasUsCases'] else 403)
    return desk


def check_case_links(page, has_us):
    expect(page.locator('h1')).not_to_contain_text('没有业务权限')
    expect(page.locator('.queue')).to_contain_text('当前范围没有共享事项')
    expect(page.locator('.imports-link')).to_have_count(2 if has_us else 1)
    for shop, title, allowed in [('japan', '日店客服待办', True), ('us', '美店投诉工单', has_us)]:
        link = page.get_by_role('link', name=title, exact=True)
        if allowed:
            expect(link).to_be_visible()
            expect(link).to_have_attribute('href', re.compile(rf'^#/cases/{shop}\?'))
        else:
            expect(link).to_have_count(0)


def after_restart(browser, port, user, project, merchant):
    for item in ITEMS:
        check_restart(browser, port, user, item)
    pages = [take_over(browser, port, user, item, project, merchant) for item in ITEMS]
    project.compose("stop", "redis")
    for page, item in zip(pages, ITEMS):
        offline(page, item)
        task, = demo.request(port, user[item[3]])["tasks"]
        assert task["id"] == item[0] and task["generation"]["version"] == 3
        runs = task["generation"]["runs"]
        assert [run["status"] for run in runs] == ["PAUSED", "DISABLED", "LATE", "READY"]
        assert [run["cost"] for run in runs] == [0, 0, 1, 1]
        assert [run["calls"] for run in runs] == [0, 0, 1, 1]
    for item in ITEMS:
        revoke(project, merchant, item[3], item[1])
    for page, item in zip(pages, ITEMS):
        desk = reload_without_tasks(page, item, port, user)
        assert desk['hasCaseInbox'] is True and desk['hasUsCases'] is (item[3] == 'EASTCS')
        check_case_links(page, desk['hasUsCases'])
        capture(page, item[0] + '-9-cases')
    print("撤销交接样例后，两人均保留日店工单，仅客服保留美店工单。")
    for role in SUBJECTS:
        revoke_remaining(project, merchant, role)
    for page, item in zip(pages, ITEMS):
        desk = reload_without_tasks(page, item, port, user)
        assert desk['hasCaseInbox'] is False and desk['hasUsCases'] is False
        assert desk.get('usTotals') is None
        expect(page.locator('h1')).to_contain_text('没有业务权限')
        expect(page.locator('.task, article, .counter')).to_have_count(0)
        expect(page.locator('.queue, .imports-link, .us-totals')).to_have_count(0)
    capture(pages[0], "no-access")
    print("两名用户都无权时，不显示业务内容和计数。")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--chromium", help="本机 Chromium 路径，默认使用 Playwright 安装的浏览器")
    args = parser.parse_args()
    if not __debug__:
        sys.exit("请勿禁用 Python 断言。")
    env = toolchain.environment()
    jar = ROOT / dev.JAR
    dev.check_jar(jar)
    toolchain.check(env, docker=True, runtime_only=True)
    expect.set_options(timeout=16000)
    settings = demo.settings()
    user = {key: settings["WORKBENCH_DEMO_" + key] for key in demo.USERS}
    merchant = settings["SPRING_FLYWAY_PLACEHOLDERS_EAST"]
    with services.local_project(env, temporary=True) as (project, db), sync_playwright() as pw:
        assert project.temporary
        runtime = env | db | settings
        browser = pw.chromium.launch(executable_path=args.chromium, headless=True)
        try:
            print("Chromium", browser.version, flush=True)
            with smoke.running(jar, toolchain.java(env), runtime) as port:
                first_session(browser, port, user)
            with smoke.running(jar, toolchain.java(env), runtime) as port:
                after_restart(browser, port, user, project, merchant)
        finally:
            browser.close()


if __name__ == "__main__":
    target = ROOT / ".local/validation"
    target.mkdir(parents=True, exist_ok=True)
    OUT = Path(tempfile.mkdtemp(prefix="collaboration-", dir=target))
    main()
    print("共用骨架隔离验收通过，合成场景截图位于", OUT.relative_to(ROOT))
