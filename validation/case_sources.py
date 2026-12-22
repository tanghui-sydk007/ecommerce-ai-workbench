"""#15 多行来信和停止索标签的成品回读。只在一次性合成库中运行。"""

import argparse
from pathlib import Path
import sys
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
import cases as desk
from case_followups import mail
from cases import CS, J1, J2, OP, ROOT, button, change, click, demo, dev, expect, query, services, smoke, toolchain


def lines(browser, port, project, tenant, cs, op, baseline):
    for actor, ticket in ((cs, J1), (op, J2)):
        query(port, actor, "sync", {})
        row = query(port, actor, ticket)
        result = query(port, actor, ticket, change(row["version"], row["assignment"], "END"))
        assert result["item"]["ended"] and result == query(port, actor, ticket)
    desk.approve(port, op)
    # JapanInbox is immutable. Exercise actual delta/full sync in CaseDeskIT and seed its read side here.
    mail(project, tenant, "C5", 1, 90, "同じトレーについてです。", line="J1-2")
    first, second = query(port, cs, J1), query(port, op, J2)
    counts = query(port, cs)["queue"]["counts"]
    links = {(row["item"]["order"], m["line"]) for row in (first, second) for m in row["mail"]}
    assert (counts["messages"], len(links), counts["orders"]) == (5, 3, 2)
    assert all(row["item"]["ended"] and not row["conflict"] for row in (first, second))
    assert not first["line"] and not first["label"] and not first["advice"]["citations"]
    assert not first["intake"]["measurement"] and not first["advice"]["publicText"]
    page = desk.login(browser, port, cs)
    desk.open_inbox(page)
    desk.open_row(page, "JP-J1")
    page.reload()
    expect(page.locator(".case-status")).to_contain_text("沟通已结束")
    rows = page.locator(".case-mail")
    expect(rows).to_have_count(4)
    expect(rows.last).to_contain_text("C5")
    if baseline:
        expect(rows.last).not_to_contain_text("J1-2")
    else:
        expect(rows.last).to_contain_text("J1-2")
        expect(rows.first).to_contain_text("J1-1")
        expect(page.locator(".case-next")).to_contain_text("逐行")
    desk.screenshot(page, "lines")
    page.close()
    print("多行详情回读 5 信 3 行 2 单 2 已结束，显示逐信行号", not baseline, flush=True)
    return first


def no_installation(browser, port, project, tenant, cs, op, baseline):
    mail(project, tenant, "again", 1, 390, "もう一度ご確認ください。", ticket=J2, original="C4", actor=OP)
    page = desk.login(browser, port, op)
    desk.open_inbox(page)
    desk.open_row(page, "JP-J2")
    draft = click(page, "保存拟答")
    assert "ラベル" in draft["draft"] and query(port, op, J2)["history"][-1]["draft"] == draft["draft"]
    text = "取り付けはもう不要です。領収書を再発行してください。"
    mail(project, tenant, "stop", 1, 400, text, ticket=J2, original="C4", actor=OP)
    page.reload()
    expect(page.locator(".case-detail")).to_contain_text(text)
    desk.screenshot(page, "stop")
    current = query(port, op, J2)
    old = change(current["version"], current["assignment"], "ADOPT", draft=draft["draft"], basis=draft["basis"])
    assert current["history"][-1]["stale"] == (not baseline)
    if baseline:
        expect(page.locator(".case-detail dl").first).to_contain_text("实物款式待核")
        click(page, "采纳拟答")
        assert query(port, op, J2)["history"][-1]["kind"] == "ADOPT"
    else:
        assert not current["history"][-1]["draft"] and not current["advice"]["publicText"]
        expect(page.locator(".case-detail dl").first).not_to_contain_text("厚度待核")
        expect(page.locator(".case-detail dl").first).not_to_contain_text("实物款式待核")
        expect(button(page, "采纳拟答")).to_have_count(0)
        expect(button(page, "核对本单补充标签")).to_have_count(0)
        query(port, op, J2, old, 409)
        assert query(port, op, J2) == current
    release = click(page, "退回待认领")
    after = query(port, op, J2)
    query(port, op, J2 + "/assign/RELEASE", release)
    assert after == query(port, op, J2)
    step = str(after["assignment"])
    pending = after["missingAtHandoff"][step]
    assert ("标签" in pending) == baseline and ("当前诉求" in pending) != baseline
    page.close()
    desk.grant(project, tenant, CS, J2)
    peer = desk.login(browser, port, cs)
    desk.open_inbox(peer)
    desk.open_row(peer, "JP-J2")
    claim = click(peer, "认领原工单")
    peer.reload()
    expect(peer.locator(".case-detail")).to_contain_text("当时进度 " + pending)
    claimed = query(port, cs, J2)
    query(port, cs, J2 + "/assign/CLAIM", claim)
    assert claimed == query(port, cs, J2)
    assert claimed["item"]["mine"] and claimed["history"] == after["history"]
    assert claimed["missingAtHandoff"][step] == pending and not claimed["attachment"]
    query(port, cs, J2 + "/attachment", expected=403)
    print("索标签稿", [h["kind"] for h in claimed["history"]], "交接", pending, "接手后附件 403", flush=True)
    peer.close()
    return claimed


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--chromium")
    parser.add_argument("--baseline", action="store_true", help="仅供旧版复现")
    args = parser.parse_args()
    env = toolchain.environment()
    jar = ROOT / dev.JAR
    dev.check_jar(jar)
    toolchain.check(env, docker=True, runtime_only=True)
    settings = demo.settings()
    target = ROOT / ".local/validation"
    target.mkdir(parents=True, exist_ok=True)
    desk.OUT = Path(tempfile.mkdtemp(prefix="sources-", dir=target))
    print("合成截图", desk.OUT.relative_to(ROOT), flush=True)
    cs, op = settings["WORKBENCH_DEMO_EASTCS"], settings["WORKBENCH_DEMO_EASTOP"]
    tenant = settings["SPRING_FLYWAY_PLACEHOLDERS_EAST"]
    with services.local_project(env, temporary=True) as (project, db):
        runtime = env | db | settings
        with smoke.running(jar, toolchain.java(env), runtime) as port, desk.sync_playwright() as pw:
            with pw.chromium.launch(executable_path=args.chromium, headless=True) as browser:
                first = lines(browser, port, project, tenant, cs, op, args.baseline)
                second = no_installation(browser, port, project, tenant, cs, op, args.baseline)
        with smoke.running(jar, toolchain.java(env), runtime) as port:
            assert first == query(port, cs, J1) and second == query(port, cs, J2)
            print("两单换人后重启回读一致", flush=True)


if __name__ == "__main__":
    if not __debug__:
        sys.exit("请勿禁用断言")
    main()
