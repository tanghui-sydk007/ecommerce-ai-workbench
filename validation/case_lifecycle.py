"""#15 日店单独入口、拟答、微秒级发送与结束轮次。只使用一次性合成库。"""

import argparse
from pathlib import Path
import sys
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
import cases as desk
from case_followups import mail, prepare
from cases import CS, J1, J2, OP, ROOT, SHOP, button, change, click, demo, dev, expect, provision, query, services, smoke, toolchain


def capture(page, name):
    assert not page.locator("input[type=password]").count()
    page.screenshot(path=desk.OUT / f"{name}.png", animations="disabled")


def drafts(page, port, user, baseline):
    greeting, closing = "ご連絡ありがとうございます。", "よろしくお願いいたします。"
    box = page.locator(".case-reply textarea")
    body = box.input_value()
    assert "範囲外" in body
    for reverse in (False, True):
        actions = ["添加问候", "添加落款"]
        for title in actions[::-1] if reverse else actions:
            button(page, title).click()
            button(page, title).click()
        expected = greeting + body + closing
        if baseline:
            expected = greeting + body if reverse else body + closing
        expect(box).to_have_value(expected)
        if not reverse:
            page.locator(".case-reply").scroll_into_view_if_needed()
            capture(page, "compose")
        saved = click(page, "保存拟答")
        assert saved["draft"] == expected
        expect(page.locator(".case-status")).to_contain_text("已保存")
        page.reload()
        expect(box).to_have_value(expected)
        button(page, "恢复正文").click()
        expect(box).to_have_value(body)
        if not reverse:
            discard = click(page, "放弃拟答")
            expect(page.locator(".case-status")).to_contain_text("已放弃")
            assert query(port, user, J1) == query(port, user, J1, discard)
    page.reload()
    expect(box).to_have_value(expected)
    click(page, "采纳拟答")
    expect(page.locator(".case-status")).to_contain_text("已采纳")
    adopted = query(port, user, J1)
    assert adopted["history"][-1]["draft"] == expected
    for _ in range(2):
        current = query(port, user, J1)
        query(port, user, J1, change(current["version"], current["assignment"], "DISCARD"), 200 if baseline else 409)
    result = query(port, user, J1)
    assert len(result["history"]) == (6 if baseline else 4)
    if not baseline:
        assert result == adopted
    page.reload()
    expect(page.locator(".case-status")).to_contain_text("已放弃" if baseline else "已采纳")
    print("问候与落款", expected.startswith(greeting), expected.endswith(closing),
          "草稿历史", [a["kind"] for a in result["history"]], flush=True)


def rounds(page, port, user, project, merchant, baseline):
    status = page.locator(".case-status")
    click(page, "核对发送凭据")
    expect(status).to_contain_text("发送记录/1")
    for us in (0, 1, 500, 600, 999, 1000):
        mail(project, merchant, "later" + str(us), 1, 300, "もう一度ご確認ください。", micros=us)
        page.reload()
        expect(status).to_contain_text("发送记录/1" if us == 0 or baseline and us < 1000 else "发送未核实")
        if us == 600:
            desk.screenshot(page, "micros")
    # Advance one second and supply two observations after that question, in reverse time order.
    mail(project, merchant, "last", 1, 300, "もう一度ご確認ください。", micros=1000200)
    provision(project, merchant, CS, f"""
        INSERT INTO case_activity(merchant_id,store_id,object_id,revision,actor_id,request_id,digest,kind,source_ref,observed_at)
            SELECT merchant_id,store_id,object_id,revision+seq,'{CS}',gen_random_uuid(),'fixture-'||ref,'RECEIPT',ref,
                   timestamptz '2026-12-12 14:00:01+09'+us * interval '1 microsecond'
            FROM case_contact CROSS JOIN (VALUES (1,'较新发送',800),(2,'迟补旧证',220))
                AS proofs(seq,ref,us) WHERE store_id='{SHOP}' AND object_id='{J1}';
        UPDATE case_contact SET revision=revision+2 WHERE store_id='{SHOP}' AND object_id='{J1}';
    """)
    page.reload()
    expect(status).to_contain_text("迟补旧证" if baseline else "较新发送")
    expect(page.locator(".case-detail")).to_contain_text("迟补旧证")
    print("同秒 200 µs 收信，800、220 µs 凭据", status.inner_text(), flush=True)
    click(page, "核对沟通结束记录")
    expect(status).to_contain_text("沟通已结束")
    mail(project, merchant, "reopen", 1, 360, "引き続き同じトレーの件です。", micros=1)
    page.reload()
    expect(status).to_contain_text("沟通中")
    expect(status).to_contain_text("发送未核实")
    end = button(page, "核对沟通结束记录")
    expect(end).to_have_count(1 if baseline else 0)
    if not baseline:
        expect(page.locator(".case-reply")).to_contain_text("暂缺本轮结束凭据")
    page.locator(".case-reply").scroll_into_view_if_needed()
    capture(page, "reopen")
    row = query(port, user, J1)
    assert not row["item"]["ended"] and sum(e["kind"] == "END" for e in row["history"]) == 1
    query(port, user, J1, change(row["version"], row["assignment"], "END"), 409)
    assert row == query(port, user, J1)
    print("结束后 1 µs 重开，旧结束按钮", end.count(), "重复凭据 409，历史未变", flush=True)
    return row


def denial(browser, port, user, project, merchant, baseline):
    query(port, user, "sync", {})
    page = desk.login(browser, port, user)
    desk.open_inbox(page)
    desk.open_row(page, "JP-J2")
    saved = click(page, "保存拟答")
    assert "ラベル" in saved["draft"]
    mail(project, merchant, "deny", 1, 140, "取り付けの質問ではありません。領収書を再発行してください。",
         ticket=J2, original="C4", actor=OP)
    page.reload()
    expect(page.locator(".case-detail")).to_contain_text("領収書")
    current = query(port, user, J2)
    assert current["history"][0]["stale"] != baseline
    expect(button(page, "采纳拟答")).to_have_count(1 if baseline else 0)
    query(port, user, J2, change(current["version"], current["assignment"], "ADOPT",
                                draft=saved["draft"], basis=saved["basis"]), 200 if baseline else 409)
    if not baseline:
        assert current == query(port, user, J2)
    desk.screenshot(page, "no-label")
    page.close()
    return query(port, user, J2)


def inbox(browser, port, user, project, merchant, baseline):
    # Keep only the synthetic replacement's J2 grants. The original owner has lost original access.
    assert project.temporary
    provision(project, merchant, CS, f"DELETE FROM object_access WHERE merchant_id='{merchant}' AND subject_id='{CS}';")
    desk.grant(project, merchant, CS, J2)
    desk.revoke(project, merchant, OP, partial=True)
    assert not demo.request(port, user)["tasks"] and query(port, user, J2)["item"]["canClaim"]
    desk.private(port, user, J1)
    for route in ("inbox", "cases"):
        page = desk.login(browser, port, user, route)
        link = page.get_by_role("link", name="日店客服待办")
        expect(link).to_have_count(0 if baseline else 1)
        expect(page.get_by_text("当前身份没有业务权限")).to_have_count(1 if baseline else 0)
        capture(page, route)
        print(route, "共享任务 0，工单可认领，入口", link.count(), flush=True)
        if not baseline:
            desk.open_inbox(page)
            desk.open_row(page, "JP-J2")
            expect(page.locator(".case-desk")).not_to_contain_text("JP-J1")
            expect(button(page, "认领原工单")).to_be_visible()
        if route == "inbox":
            page.close()
    if baseline:
        page.get_by_role("link", name="管理设置", exact=True).click()
        page.get_by_role("link", name="客服岗位与待办").click()
        desk.open_row(page, "JP-J2")
    cmd = click(page, "认领原工单")
    claimed = query(port, user, J2)
    assert claimed["item"]["mine"] and not claimed["canDownload"] and not claimed["attachment"]
    query(port, user, J2 + "/assign/CLAIM", cmd)
    query(port, user, J2 + "/attachment", expected=403)
    assert query(port, user, J2) == claimed
    page.close()
    desk.revoke(project, merchant, CS)
    desk.private(port, user, J2)
    for route in ("inbox", "cases"):
        page = desk.login(browser, port, user, route)
        expect(page.get_by_role("link", name="日店客服待办")).to_have_count(0)
        expect(page.get_by_text("当前身份没有业务权限")).to_be_visible()
        page.close()
    print("认领重放一次，附件隔离，撤权后入口 0，原文 403", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--chromium")
    parser.add_argument("--baseline", action="store_true")
    args = parser.parse_args()
    env = toolchain.environment()
    jar = ROOT / dev.JAR
    dev.check_jar(jar)
    toolchain.check(env, docker=True, runtime_only=True)
    target = ROOT / ".local/validation"
    target.mkdir(parents=True, exist_ok=True)
    desk.OUT = Path(tempfile.mkdtemp(prefix="lifecycle-", dir=target))
    print("合成截图", desk.OUT.relative_to(ROOT), flush=True)
    settings = demo.settings()
    op = settings["WORKBENCH_DEMO_EASTOP"]
    with services.local_project(env, temporary=True) as (project, db):
        runtime = env | db | settings
        with desk.sync_playwright() as pw, pw.chromium.launch(executable_path=args.chromium, headless=True) as browser:
            with smoke.running(jar, toolchain.java(env), runtime) as port:
                merchant, user = prepare(port, project, settings)
                page = desk.login(browser, port, user)
                desk.open_inbox(page)
                desk.open_row(page, "JP-J1")
                drafts(page, port, user, args.baseline)
                one = rounds(page, port, user, project, merchant, args.baseline)
                page.close()
                two = denial(browser, port, op, project, merchant, args.baseline)
            with smoke.running(jar, toolchain.java(env), runtime) as port:
                assert query(port, user, J1) == one and query(port, op, J2) == two
                page = desk.login(browser, port, user)
                desk.open_inbox(page)
                desk.open_row(page, "JP-J1")
                expect(page.locator(".case-status")).to_contain_text("发送未核实")
                expect(page.locator(".case-status")).to_contain_text("已放弃" if args.baseline else "已采纳")
                expect(button(page, "核对沟通结束记录")).to_have_count(1 if args.baseline else 0)
                for ref in ("发送记录/1", "较新发送", "迟补旧证", "处理结果/答疑结束"):
                    expect(page.locator(".case-detail")).to_contain_text(ref)
                page.close()
                print("两单重启回读一致", flush=True)
                inbox(browser, port, user, project, merchant, args.baseline)


if __name__ == "__main__":
    if not __debug__:
        sys.exit("请勿禁用断言")
    main()
