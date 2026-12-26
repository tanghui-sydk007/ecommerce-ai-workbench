"""#15 合成工单的独立改口、转题、退回及重启回读。只在一次性演示库运行。"""

import argparse
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import sys
import tempfile
from threading import Barrier
from time import monotonic, sleep

sys.path.insert(0, str(Path(__file__).resolve().parent))
import cases as desk
from cases import CS, J1, ROOT, SHOP, button, change, click, demo, dev, expect, provision, query, services, smoke, toolchain


def mail(project, merchant, message, revision, minute, excerpt, *, ticket=J1, original="C1", actor=CS, micros=0, line=None):
    # The demo inbox is read-only. Seed only the next synthetic source event, never the derived answer.
    assert project.temporary
    text = excerpt.replace("'", "''")
    link = "line_ref" if line is None else "'" + line.replace("'", "''") + "'"
    provision(project, merchant, actor, f"""
        INSERT INTO case_message_owner(merchant_id,store_id,object_id,source,external_message)
            SELECT merchant_id,store_id,object_id,source,'{message}' FROM case_contact
            WHERE store_id='{SHOP}' AND object_id='{ticket}' ON CONFLICT DO NOTHING;
        INSERT INTO case_message(merchant_id,store_id,object_id,source,external_message,source_rev,
                                 excerpt,line_ref,digest,received_at)
            SELECT merchant_id,store_id,object_id,source,'{message}',{revision},'{text}',{link},
                   'synthetic-{message}-{revision}',timestamptz '2026-12-12 09:00:00+09' + {minute} * interval '1 minute'
                       + {micros} * interval '1 microsecond'
            FROM case_message WHERE store_id='{SHOP}' AND object_id='{ticket}' AND external_message='{original}' AND source_rev=1;
        UPDATE case_contact SET messages=messages+{int(revision == 1)},revision=revision+1
            WHERE store_id='{SHOP}' AND object_id='{ticket}';
    """)


def prepare(port, project, settings, mm=40):
    merchant = settings["SPRING_FLYWAY_PLACEHOLDERS_EAST"]
    user = settings["WORKBENCH_DEMO_EASTCS"]
    query(port, user, "sync", {})
    desk.approve(port, settings["WORKBENCH_DEMO_EASTOP"])
    mail(project, merchant, "C1", 2, 1, f"トレー取付。天板は{mm} mmです。")
    first = query(port, user, J1)
    assert first["label"]["edition"] == "B" and first["intake"]["measurement"] == f"{mm} mm"
    assert "範囲外" in first["advice"]["publicText"] and not first["history"]
    return merchant, user


def scenario(browser, port, project, settings, sample, baseline):
    name, messages, kind, *measurement = sample
    merchant, user = prepare(port, project, settings, *measurement)
    page = desk.login(browser, port, user)
    desk.open_inbox(page)
    desk.open_row(page, "JP-J1")
    draft = click(page, "保存拟答")
    expect(page.locator(".case-status")).to_contain_text("已保存")
    saved = query(port, user, J1)
    assert [a["draft"] for a in saved["history"]] == [draft["draft"]]
    for i, (message, revision, text) in enumerate(messages):
        mail(project, merchant, message, revision, 90 + i, text)
        if i == 0 and len(messages) > 1:
            paused = query(port, user, J1)
            assert paused["advice"]["publicText"] is None and paused["history"][0]["stale"]
    page.reload()
    expect(page.locator(".case-detail")).to_contain_text(messages[-1][-1])
    desk.screenshot(page, name)
    actual = query(port, user, J1)
    old = change(actual["version"], actual["assignment"], "ADOPT", draft=draft["draft"], basis=draft["basis"])
    if baseline:
        expect(button(page, "采纳拟答")).to_be_enabled()
        if actual["history"][0]["stale"]:
            query(port, user, J1, old, 409)
            assert actual["intake"]["measurement"] is None and "厚度" in actual["intake"]["missing"]
        else:
            assert actual["intake"]["measurement"] == saved["intake"]["measurement"]
            assert actual["advice"]["basis"] == draft["basis"]
        click(page, "采纳拟答")
        expect(page.locator(".case-status")).to_contain_text("已采纳")
        assert query(port, user, J1)["history"][-1]["kind"] == "ADOPT"
    else:
        assert actual["intake"]["measurement"] is None and actual["intake"]["needsReview"]
        assert actual["advice"]["publicText"] is None and actual["advice"]["basis"] is None
        assert actual["history"][0]["stale"] and actual["history"][0]["draft"] is None
        expect(button(page, "采纳拟答")).to_have_count(0)
        expect(page.locator(".case-reply")).to_contain_text("待核实后再拟答")
        query(port, user, J1, old, 409)
        assert actual == query(port, user, J1)
    release = click(page, "退回待认领")
    expect(button(page, "认领原工单")).to_be_visible()
    after = query(port, user, J1)
    step = str(after["assignment"])
    pending = after["missingAtHandoff"][step]
    expect(page.locator(".case-detail")).to_contain_text("当时进度 " + pending)
    query(port, user, J1 + "/assign/RELEASE", release)
    assert query(port, user, J1) == after
    if not baseline:
        assert pending == actual["intake"]["missing"] == actual["advice"]["next"]
        assert kind in pending and (kind == "厚度及单位" or "厚度" not in pending)
        assert [event["kind"] for event in after["history"]] == ["DRAFT"]
    print(name, "measurement", actual["intake"]["measurement"], "draft-stale", actual["history"][0]["stale"],
          "actions", [h["kind"] for h in after["history"]], "handoff", pending, flush=True)
    page.close()
    return after


def replay(port, project, settings):
    """Observe the existing query timeout separately. Do not change it or retry blindly."""
    merchant, user = prepare(port, project, settings)
    initial = query(port, user, J1)
    draft = query(port, user, J1, change(initial["version"], initial["assignment"], "DRAFT",
                                         draft=initial["advice"]["publicText"], basis=initial["advice"]["basis"]))
    adopt = change(draft["version"], draft["assignment"], "ADOPT",
                   draft=draft["history"][0]["draft"], basis=draft["advice"]["basis"])
    gate = Barrier(4, timeout=10)

    def send():
        gate.wait()
        try:
            query(port, user, J1, adopt)
            return 200
        except RuntimeError as error:
            if "实际 HTTP " not in str(error):
                raise
            return int(str(error).rsplit(" ", 1)[1])

    with ThreadPoolExecutor(max_workers=5) as pool:
        normal = list(pool.map(lambda _: send(), range(4)))
        saved = query(port, user, J1)
        assert normal == [200] * 4
        assert [e["kind"] for e in saved["history"]] == ["DRAFT", "ADOPT"]
        assert saved["version"] == draft["version"] + 1
        print("普通四路同键", normal, "采纳一条", flush=True)
        holder = pool.submit(provision, project, merchant, CS, f"""
            SELECT revision FROM assignment WHERE store_id='{SHOP}' AND workspace='CASE'
                AND object_id='{J1}' FOR UPDATE;
            SELECT pg_sleep(6);
        """)
        # Wait for the separate transaction to acquire this ticket's assignment lock.
        start = monotonic()
        while True:
            probe = provision(project, merchant, CS, """
                SELECT 'lock-held' FROM pg_stat_activity WHERE datname=current_database()
                    AND usename=current_user AND wait_event='PgSleep' AND pid<>pg_backend_pid();
            """)
            if "lock-held" in probe.stdout:
                break
            assert not holder.done() and monotonic() - start < 4
            sleep(0.05)
        start = monotonic()
        blocked = list(pool.map(lambda _: send(), range(4)))
        elapsed = monotonic() - start
        holder.result(timeout=10)
    assert query(port, user, J1) == saved
    assert query(port, user, J1, adopt) == saved
    assert query(port, user, J1) == saved
    logs = project.compose("logs", "--no-color", "postgres", capture=True).stdout
    cancellations = logs.count("canceling statement due to user request")
    waiting = logs.lower().count("select revision from assignment")
    print("数据库取消语句", cancellations, "其中待办修订查询记录", waiting, flush=True)
    print("持锁六秒", blocked, f"等待 {elapsed:.2f} s，先回读再同键重试，采纳仍为一条", flush=True)


def main():
    options = argparse.ArgumentParser(description=__doc__)
    options.add_argument("--chromium")
    options.add_argument("--replay", action="store_true", help="单独观察四路同键采纳与超时后的回读及重放")
    samples = [
        ("indirect", [("follow", 1, "45mmは画像の数値で、天板はまだ測っていません。")], "厚度及单位"),
        ("another", [("follow", 1, "別の机にも取り付けられますか？")], "厚度及单位"),
        ("meaning", [("follow", 1, "先ほどの数字は横幅のことです。")], "厚度及单位"),
        ("denial", [("follow", 1, "取り付けの質問ではありません。領収書を再発行してください。")], "当前诉求"),
        ("catalog", [("C3", 2, "先ほどの数字はカタログから引用しました。手元の板はまだ測っていません。")], "厚度及单位"),
        ("estimate", [("C3", 2, "天板はまだ測っておりません。先ほどの数値は推測です。")], "厚度及单位"),
        ("receipt", [("next", 1, "設置は終わりました。今は領収書の再発行だけお願いします。")], "当前诉求"),
        ("photo", [("other", 1, "返品を希望します。"), ("extra", 1, "先日取り付けたときの写真を添付します。")], "当前诉求"),
        ("width", [("follow", 1, "先ほどお伝えしたのは横幅です。厚みを測ったことはありません。")], "厚度及单位"),
        ("guess", [("follow", 1, "先ほどの数字は推測で、実測値ではありません。")], "厚度及单位"),
        ("resolved", [("follow", 1, "取り付けはもう大丈夫です。欠品しているネジを送ってください。")], "当前诉求"),
        ("exclusive", [("follow", 1, "今は、領収書の再発行だけお願いします。")], "当前诉求"),
        ("dimension", [("follow", 1, "先ほどの数字は、横幅です。")], "厚度及单位"),
        ("approx", [("follow", 1, "先ほどの数字は、推測です。")], "厚度及单位"),
        ("negated", [("follow", 1, "先ほどの数値は厚さではなく、天板の横幅です。")], "厚度及单位"),
        ("quoted", [("follow", 1, "先ほどの数字は、カタログから引用しました。")], "厚度及单位"),
        ("manual", [("follow", 1, "38mmと書いたのは説明書の値です。実物はまだ測っていません。")], "厚度及单位", 38),
        ("withdrawn", [("follow", 1, "取り付けの質問は取り下げます。領収書を再発行してください。")], "当前诉求"),
    ]
    options.add_argument("--sample", nargs="+", choices=[sample[0] for sample in samples],
                         help="仅复跑选中的独立场景")
    options.add_argument("--baseline", action="store_true", help="在旧合包复现所选场景的错误采纳")
    args = options.parse_args()
    env = toolchain.environment()
    jar = ROOT / dev.JAR
    dev.check_jar(jar)
    toolchain.check(env, docker=True, runtime_only=True)
    target = ROOT / ".local/validation"
    target.mkdir(parents=True, exist_ok=True)
    desk.OUT = Path(tempfile.mkdtemp(prefix="followups-", dir=target))
    if args.replay:
        settings = demo.settings()
        with services.local_project(env, temporary=True) as (project, db):
            with smoke.running(jar, toolchain.java(env), env | db | settings) as port:
                replay(port, project, settings)
        return
    print("合成截图", desk.OUT.relative_to(ROOT), flush=True)
    with desk.sync_playwright() as pw, pw.chromium.launch(executable_path=args.chromium, headless=True) as browser:
        for sample in samples:
            if args.sample and sample[0] not in args.sample:
                continue
            settings = demo.settings()
            with services.local_project(env, temporary=True) as (project, db):
                runtime = env | db | settings
                with smoke.running(jar, toolchain.java(env), runtime) as port:
                    result = scenario(browser, port, project, settings, sample, args.baseline)
                with smoke.running(jar, toolchain.java(env), runtime) as port:
                    assert result == query(port, settings["WORKBENCH_DEMO_EASTCS"], J1)
                    print(sample[0], "重启回读一致", flush=True)


if __name__ == "__main__":
    if not __debug__:
        sys.exit("请勿禁用断言")
    main()
