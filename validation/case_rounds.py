"""#15 第二轮凭据和上限审核。只在一次性演示库注入合成前史。"""

import argparse
from pathlib import Path
import sys
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
import cases as desk
from case_followups import mail
from cases import CS, J1, ROOT, SHOP, button, change, click, demo, dev, expect, provision, query, services, smoke, toolchain


def scenario(browser, port, project, settings, baseline):
    assert project.temporary
    merchant = settings["SPRING_FLYWAY_PLACEHOLDERS_EAST"]
    user = settings["WORKBENCH_DEMO_EASTCS"]
    query(port, user, "sync", {})
    desk.approve(port, settings["WORKBENCH_DEMO_EASTOP"], "MAX")
    mail(project, merchant, "C1", 2, 1, "トレー取付。天板は30 mmです。")
    initial = query(port, user, J1)
    assert initial["label"]["edition"] == "B" and initial["advice"]["citations"][0]["value"] == "35"
    page = desk.login(browser, port, user)
    desk.open_inbox(page)
    desk.open_row(page, "JP-J1")
    desk.identity_check(page, port, user, project, merchant, CS, J1, baseline)
    page.close()
    # The read-only adapter supplies the 14:00 receipt. Seed only the earlier round.
    provision(project, merchant, CS, f"""
        INSERT INTO case_activity(merchant_id,store_id,object_id,revision,actor_id,request_id,digest,kind,source_ref,observed_at)
            SELECT merchant_id,store_id,object_id,revision+seq,'{CS}',gen_random_uuid(),'synthetic-'||kind,
                   kind,ref,timestamptz '2026-12-12 10:00:00+09'+minutes * interval '1 minute'
            FROM case_contact CROSS JOIN (VALUES (1,'RECEIPT','首轮发送',10),(2,'END','首轮结束',15))
                AS earlier(seq,kind,ref,minutes) WHERE store_id='{SHOP}' AND object_id='{J1}';
        UPDATE case_contact SET revision=revision+2 WHERE store_id='{SHOP}' AND object_id='{J1}';
    """)
    assert query(port, user, J1)["item"]["ended"]
    mail(project, merchant, "again", 1, 90, "もう一度ご確認ください。")
    state = query(port, user, J1)
    assert not state["item"]["ended"] and state["receiptAvailable"]
    page = desk.login(browser, port, user)
    desk.open_inbox(page)
    desk.open_row(page, "JP-J1")
    status = page.locator(".case-status")
    check = button(page, "核对发送凭据")
    expect(check).to_have_count(0 if baseline else 1)
    expect(status).to_contain_text("首轮发送" if baseline else "发送未核实")
    expect(page.locator(".case-detail")).to_contain_text("首轮发送")
    print("核证按钮", check.count(), "状态", status.inner_text(), "内部建议", repr(state["advice"]["next"]), flush=True)
    desk.screenshot(page, "round")
    page.locator(".case-reply").scroll_into_view_if_needed()
    page.screenshot(path=desk.OUT / "proof.png", animations="disabled")
    if baseline:
        assert not state["advice"]["next"]
        cmd = change(state["version"], state["assignment"], "RECEIPT")
        query(port, user, J1, cmd)
        page.reload()
    else:
        expect(page.locator(".case-next")).to_contain_text("完整范围")
        expect(page.locator(".case-detail dl")).to_contain_text("厚度上限 35 mm")
        cmd = click(page, "核对发送凭据")
    expect(status).to_contain_text("发送记录/1")
    expect(check).to_have_count(0)
    checked = query(port, user, J1)
    assert checked == query(port, user, J1, cmd)
    assert [e["kind"] for e in checked["history"]] == ["RECEIPT", "END", "RECEIPT"]
    assert not checked["item"]["ended"]
    page.get_by_label("交接原因").select_option("MISSING_PROOF")
    click(page, "退回待认领")
    expect(button(page, "认领原工单")).to_be_visible()
    result = query(port, user, J1)
    missing = result["missingAtHandoff"][str(result["assignment"])]
    expect(page.locator(".case-detail")).to_contain_text("当时进度 " + missing)
    if baseline:
        assert missing == "核对原工单结果"
    else:
        assert all(word in missing for word in ("上限", "完整范围", "边界"))
        assert missing == state["advice"]["next"]
    print("两次发送凭据，仍在沟通，退回", missing, flush=True)
    page.close()
    return result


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
    desk.OUT = Path(tempfile.mkdtemp(prefix="rounds-", dir=target))
    print("合成截图", desk.OUT.relative_to(ROOT), flush=True)
    settings = demo.settings()
    with services.local_project(env, temporary=True) as (project, db):
        runtime = env | db | settings
        with smoke.running(jar, toolchain.java(env), runtime) as port:
            with desk.sync_playwright() as pw, pw.chromium.launch(executable_path=args.chromium, headless=True) as browser:
                result = scenario(browser, port, project, settings, args.baseline)
        with smoke.running(jar, toolchain.java(env), runtime) as port:
            assert result == query(port, settings["WORKBENCH_DEMO_EASTCS"], J1)
            print("发送、结束与交接重启回读一致", flush=True)


if __name__ == "__main__":
    if not __debug__:
        sys.exit("请勿禁用断言")
    main()
