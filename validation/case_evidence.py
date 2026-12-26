"""#15 在临时库核对政策时钟、历史页面与退回快照。--display 仅在含 #33 的组合运行。"""

import argparse
from pathlib import Path
import sys
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
import cases as desk
from cases import CS, J1, ROOT, SHOP, click, demo, dev, expect, provision, query, services, smoke, toolchain


def record_display(port, user):
    from display import PATH, command, samples

    target, (receipt, _, sample, *_) = samples()
    goal = demo.request(port, user, PATH, command(0, "CREATE", target=target))
    observation = sample | dict(observedAt="2026-12-14T18:10:00+09:00", receivedAt="2026-12-14T18:11:00+09:00")
    assert (observation["mapping"], observation["variant"], observation["location"]["slot"],
            observation["value"]) == ("L-JP", "B", "image-2", "35 mm")
    for evidence in (receipt, observation):
        write = command(goal["version"], "RECORD", targetId=goal["items"][0]["id"], evidence=evidence)
        goal = demo.request(port, user, PATH, write)
    return goal["items"][0]["finding"]


def check_accessible_display(port, user, finding):
    from display import READ

    latest = demo.request(port, user, READ)["items"][0]["finding"]
    assert latest == finding and latest["display"] == "MATCH" and latest["value"] == "35 mm", latest
    assert latest["asOf"] == "2026-12-14T18:10:00+09:00"
    print("获准日店 image-2", latest["asOf"], latest["value"], latest["display"], flush=True)


def prepare(port, project, settings, use_display):
    op, user = settings["WORKBENCH_DEMO_EASTOP"], settings["WORKBENCH_DEMO_EASTCS"]
    query(port, user, "sync", {})
    desk.approve(port, op)
    initial = query(port, user, J1)
    assert initial["policies"][0]["rule"]["version"] == "v1"
    assert initial["advice"]["page"]["image"] == "45 mm"
    current = record_display(port, op) if use_display else None
    if use_display:
        check_accessible_display(port, user, current)
    # Change the synthetic order time only. No date is disputed in this scenario.
    assert project.temporary
    provision(project, settings["SPRING_FLYWAY_PLACEHOLDERS_EAST"], CS, f"""
        UPDATE case_order_ref SET ordered_at=timestamptz '2026-10-12 10:00:00+09'
        WHERE store_id='{SHOP}' AND object_id='{J1}';
    """)
    return current


def inspect(browser, port, user, baseline):
    page = desk.login(browser, port, user)
    desk.open_inbox(page)
    desk.open_row(page, "JP-J1")
    detail = page.locator(".case-detail")
    expect(detail).to_contain_text("图片 45 mm，正文 35 mm")
    expect(detail).to_contain_text("缺购买时页面")
    actual = query(port, user, J1)
    order, application, unknown = actual["policies"]
    assert order["rule"] is None and not order["timeDisputed"]
    assert application["rule"]["version"] == "v2" and unknown["event"] == "UNKNOWN"
    assert "範囲外" in actual["advice"]["publicText"]
    if baseline:
        assert order["event"] == "UNKNOWN" and order["at"] is None
        expect(detail).to_contain_text("当前展示")
    else:
        assert order["event"] == "ORDER" and order["at"] == "2026-10-12T10:00:00+09:00"
        expect(detail).to_contain_text("历史快照")
        expect(detail).to_contain_text("当前展示待核")
        expect(detail.locator(".case-policy")).to_contain_text("下单 10/12 10:00")
        expect(detail.locator(".case-policy")).to_contain_text("无覆盖版本")
    desk.screenshot(page, "snapshot")
    page.get_by_label("交接原因").select_option("MISSING_PROOF")
    request = click(page, "退回待认领")
    saved = query(port, user, J1)
    pending = saved["missingAtHandoff"][str(saved["assignment"])]
    expect(detail).to_contain_text("当时进度 " + pending)
    assert pending == ("核对原工单结果" if baseline else actual["advice"]["next"])
    assert baseline or "购买时页面与责任" in pending
    query(port, user, J1 + "/assign/RELEASE", request)
    assert query(port, user, J1) == saved
    print("政策", order["event"], order["at"], "退回", pending, flush=True)
    page.close()
    return saved


def main():
    options = argparse.ArgumentParser(description=__doc__)
    options.add_argument("--chromium")
    options.add_argument("--baseline", action="store_true", help="仅在 fe237877 旧合包复现")
    options.add_argument("--display", action="store_true", help="在组合版本走 #33 获准观测的写入和回读")
    args = options.parse_args()
    env = toolchain.environment()
    jar = ROOT / dev.JAR
    dev.check_jar(jar)
    toolchain.check(env, docker=True, runtime_only=True)
    target = ROOT / ".local/validation"
    target.mkdir(parents=True, exist_ok=True)
    desk.OUT = Path(tempfile.mkdtemp(prefix="case-evidence-", dir=target))
    print("合成截图", desk.OUT.relative_to(ROOT), flush=True)
    settings = demo.settings()
    user = settings["WORKBENCH_DEMO_EASTCS"]
    with services.local_project(env, temporary=True) as (project, db), desk.sync_playwright() as pw:
        runtime = env | db | settings
        with pw.chromium.launch(executable_path=args.chromium, headless=True) as browser:
            with smoke.running(jar, toolchain.java(env), runtime) as port:
                current = prepare(port, project, settings, args.display)
            with smoke.running(jar, toolchain.java(env), runtime) as port:
                if args.display:
                    check_accessible_display(port, user, current)
                saved = inspect(browser, port, user, args.baseline)
            with smoke.running(jar, toolchain.java(env), runtime) as port:
                assert query(port, user, J1) == saved
                print("退回后重启回读一致", flush=True)


if __name__ == "__main__":
    if not __debug__:
        sys.exit("请勿禁用断言")
    main()
