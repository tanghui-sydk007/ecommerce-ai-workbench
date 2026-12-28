"""R1A 浏览器复查。两个独立商家各自初始化，口令只驻留本轮演示。"""

import argparse
from contextlib import closing
from http.client import HTTPConnection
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


def prepare(port, users, region, code):
    """Use the demo service for all business writes. Give the auditor the task before decisions."""
    editor, auditor = (users[region + suffix] for suffix in ("OP", "CS"))
    prefix = f"tasks/{code}/"
    version = 0

    def upload(name, content, fmt):
        nonlocal version
        result = demo.request(port, editor, prefix + "imports", dict(requestId=str(uuid4()), version=version,
                              fileName=name, format=fmt, content=content, retryOf=None))
        version = result["version"]
        return result

    with ZipFile(ROOT / "AI运营工作台-验收样例.zip") as z:
        for name in ("A1.txt", "B1.txt", "supplier.csv"):
            upload(name, z.read("inputs/guides/" + name).decode(), "CSV" if name.endswith(".csv") else "TEXT")
    ledger = upload("stock.csv", "record,mapping,lot,attribute,value\nstock,L-US,LOT-1,note,首批供货", "CSV")
    rows = {r["recordKey"]: r for r in ledger["candidates"]}
    assert rows["B1#2"]["conflict"] and rows["S1"]["conflict"]
    demo.request(port, editor, prefix + "transfer", dict(requestId=str(uuid4()), revision=1, reason="HANDOFF"))
    since = "2026-12-01T00:00:00+08:00"
    a = demo.approval(ledger, rows["A1#2"], 0, "H-A", since)
    demo.request(port, auditor, prefix + "decisions", a | {"purposes": ["INTERNAL"]})
    demo.request(port, auditor, prefix + "supply", demo.window(rows["stock"], 0, "L-US", since))
    for index, action in enumerate(("RETURN", "APPROVE")):
        b = demo.approval(ledger, rows["B1#2"], index, "L-US", since)
        demo.request(port, auditor, prefix + "decisions", b | dict(action=action, lot="LOT-1",
                     reason="上限不一致，先核说明" if not index else "已核 B1 第二行，供应表使用了旧款上限"))
    copies = prefix + "copies"
    state = demo.request(port, auditor, copies + "?mapping=L-US")
    assert not state["draft"]
    for operation in ("GENERATE", "SAVE"):
        body = dict(requestId=str(uuid4()), version=state["version"], mapping="L-US", operation=operation)
        if operation == "SAVE":
            candidate = state["runs"][0]
            body.update(draft=candidate["draft"], runId=candidate["id"], assignmentRevision=state["assignmentRevision"])
        state = demo.request(port, auditor, copies, body)
    assert not state["confirmed"] and not state["exportReady"]
    assert "15–35 mm" in state["draft"]["spec"]
    return state


def review_after_restart(browser, port, users, saved):
    start = perf_counter()
    peer = users["EASTOP"]
    state = demo.request(port, peer, demo.PRODUCT + "copies?mapping=L-US")
    review = demo.request(port, peer, demo.PRODUCT + "review?mapping=L-US")
    history = demo.request(port, peer, demo.PRODUCT + "review?mapping=H-A")
    elapsed = round((perf_counter() - start) * 1000)
    # The handoff leaves the author and the independent reviewer different edit grants.
    assert set(saved["editableShops"]) == {"L-US", "L-JP"}
    assert demo.request(port, users["EASTCS"], demo.PRODUCT + "copies?mapping=L-US") == saved
    assert state == saved | {"editableShops": []}
    assert review["reviews"]["version"] == 2
    approved = [d for d in review["reviews"]["decisions"] if d["action"] == "APPROVE"]
    assert len(approved) == 1 and approved[0]["value"] == "[15,35]"
    original = next(r for r in review["imports"]["candidates"] if r["id"] == approved[0]["rowId"])
    assert original["recordKey"] == "B1#2" and original["line"] == 2
    assert original["evidenceRevision"] == approved[0]["evidenceRevision"]
    assert state["report"]["lines"][2]["refs"][0]["decisionId"] == approved[0]["id"]
    assert history["reviews"]["decisions"][0]["value"] == "[15,45]"
    page = login(browser, port, peer)
    ui.open_task(page, "US-103", "goods")
    page.get_by_text("多语言稿件", exact=True).click()
    expect(page.get_by_label("参数", exact=True)).to_have_value(saved["draft"]["spec"])
    page.reload()
    expect(page.get_by_label("参数", exact=True)).to_have_value(saved["draft"]["spec"])
    expect(button(page, "保存并校验")).to_have_count(0)
    button(page, "复核此版").click()
    button(page, "确认此版").click()
    expect(page.locator(".assessment")).to_contain_text("已确认")
    expect(button(page, "生成本地文件")).to_have_count(0)
    ui.capture(page, "peer-review")
    page.close()
    confirmed = demo.request(port, users["EASTCS"], demo.PRODUCT + "copies?mapping=L-US")
    assert confirmed["confirmed"] and confirmed["exportReady"] and confirmed["draft"] == saved["draft"]
    print(f"重启后另一会话顺序读取稿件、美店审核、历史款 {elapsed}ms，审核 1 次，修订 2，接手遗漏 0。", flush=True)
    return elapsed


def revoked_shop(browser, project, port, users, merchant, saved):
    owner, peer = users["WESTCS"], users["WESTOP"]
    prefix = "tasks/US-203/"
    copies = prefix + "copies"
    state = saved
    for op in ("CONFIRM", "EXPORT"):
        state = demo.request(port, owner, copies, dict(requestId=str(uuid4()), mapping="L-US",
                             operation=op, version=state["version"]))
    file = state["deliveries"][0]
    path = copies + "/L-US/files/" + file["id"]
    page = login(browser, port, owner, "goods/US-203?panel=content")
    target = page.get_by_label("参数", exact=True)
    expect(target).to_have_value(saved["draft"]["spec"])
    with page.expect_download() as response:
        button(page, "下载文件").first.click()
    local = ui.OUT / file["name"]
    response.value.save_as(local)
    assert local.read_text(encoding="utf-8") == demo.request(port, owner, path, attachment=True)
    ui.ready(page)
    ui.capture(page, "before-revocation")
    url = "/api/demo/" + copies + "?mapping=L-US"
    headers = {"Authorization": "Bearer " + owner}
    with closing(HTTPConnection(smoke.HOST, port, timeout=15)) as client:
        client.request("GET", url, headers=headers)
        before = client.getresponse()
        assert before.status == 200 and "no-store" in before.getheader("Cache-Control", "")
        assert json.loads(before.read())["mapping"] == "L-US"
    # Remove only this subject's US listing grants on this disposable database.
    assert project.temporary
    subject = UUID(int=2)
    sql = f"""BEGIN;
        SET LOCAL workbench.merchant = '{UUID(merchant)}';
        SET LOCAL workbench.subject = '{subject}';
        DELETE FROM object_access WHERE merchant_id = '{UUID(merchant)}' AND subject_id = '{subject}'
          AND workspace = 'PRODUCT' AND store_id = '{UUID(int=3)}' AND object_id = '{UUID(int=6)}';
        COMMIT;"""
    result = project.compose("exec", "-T", "postgres", "psql", "-X", "-v", "ON_ERROR_STOP=1",
                             "-U", "workbench_migrator", "-d", "workbench", "-c", sql, capture=True)
    assert "DELETE 5" in result.stdout
    demo.request(port, owner, prefix + "review?mapping=L-US", expected=403)
    with closing(HTTPConnection(smoke.HOST, port, timeout=15)) as client:
        client.request("GET", url, headers=headers | {"If-None-Match": "*"})
        cached = client.getresponse()
        assert cached.status == 403 and cached.read() == b""
    with page.expect_response("**" + url) as rechecked, page.expect_response("**/api/demo/" + path) as denied:
        button(page, "下载文件").first.click()
    assert denied.value.status == 403 and rechecked.value.status == 403
    demo.request(port, owner, path, expected=403)
    expect(target).to_have_count(0)
    expect(button(page, "下载文件")).to_have_count(0)
    expect(page.locator("input[type=password]")).to_have_count(0)
    # The US denial clears the old view. The same session can still open Japan.
    button(page, "刷新").click()
    expect(page.get_by_label("文案店铺")).to_have_value("L-JP")
    expect(page.locator('option[value="L-US"]')).to_have_count(0)
    page.close()
    assert demo.request(port, peer, path, attachment=True) == local.read_text(encoding="utf-8")
    page = login(browser, port, owner, "goods/US-203?panel=content")
    expect(page.get_by_label("文案店铺")).to_have_value("L-JP")
    expect(page.locator('option[value="L-US"]')).to_have_count(0)
    expect(button(page, "下载文件")).to_have_count(0)
    ui.capture(page, "after-revocation")
    page.close()
    print("撤销美店授权后，详情、缓存再验证、旧页下载 3/3 拒绝且无业务正文。日店和另一人仍能访问。", flush=True)


def run(jar, chromium, output, observed):
    env = toolchain.environment()
    dev.check_jar(jar)
    expect.set_options(timeout=16000)
    settings = demo.settings()
    users = {key: settings["WORKBENCH_DEMO_" + key] for key in demo.USERS}
    ui.OUT = output
    print("证据目录", ui.OUT.relative_to(ROOT), flush=True)
    with services.local_project(env, temporary=True) as (project, db), sync_playwright() as pw:
        assert project.temporary
        runtime = env | db | settings
        with smoke.running(jar, toolchain.java(env), runtime) as port:
            east = prepare(port, users, "EAST", "US-103")
            west = prepare(port, users, "WEST", "US-203")
            demo.request(port, users["WESTOP"], demo.PRODUCT + "copies", expected=403)
        with smoke.running(jar, toolchain.java(env), runtime) as port:
            browser = pw.chromium.launch(executable_path=chromium, headless=True)
            try:
                observed["r1a_browser.review_after_restart"] = "失败"
                elapsed = review_after_restart(browser, port, users, east)
                observed["r1a_browser.review_after_restart"] = "通过"
                observed["r1a_browser.revoked_shop"] = "失败"
                revoked_shop(browser, project, port, users, settings["SPRING_FLYWAY_PLACEHOLDERS_WEST"], west)
                observed["r1a_browser.revoked_shop"] = "通过"
            finally:
                browser.close()
    print(f"R1A 浏览器专项通过，重启回读 {elapsed}ms。")
    return elapsed


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--chromium")
    args = parser.parse_args()
    if not __debug__:
        sys.exit("请勿禁用 Python 断言。")
    toolchain.check(toolchain.environment(), docker=True, runtime_only=True)
    target = ROOT / ".local/validation"
    target.mkdir(parents=True, exist_ok=True)
    run(ROOT / dev.JAR, args.chromium, Path(tempfile.mkdtemp(prefix="r1a-", dir=target)), {})
