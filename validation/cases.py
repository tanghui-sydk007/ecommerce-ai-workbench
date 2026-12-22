"""#15 日店合成来信、证据和接手。只在一次性演示库运行。"""

import argparse
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import sys
import tempfile
from time import perf_counter
from uuid import UUID, uuid4

sys.path.insert(0, str(Path(__file__).resolve().parent))
from collaboration import ROOT, button, demo, dev, expect, login, services, smoke, sync_playwright, toolchain


def baseline(port, cs):
    # 同一合成源的工单、来源重放和原链接。仅在 #31 的构建上运行。
    assert demo.request(port, cs)["actor"] == "cs"
    for path, body in [
        ("cases", None), ("cases/sync", {}), ("cases/sync", {}),
        ("cases/00000000-0000-0000-0000-000000000101", None),
    ]:
        try:
            demo.request(port, cs, path, body)
        except RuntimeError as e:
            if "实际 HTTP 403" not in str(e):
                raise
            print(e, flush=True)
        else:
            raise AssertionError("基线已有实现，请比较业务结果")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--baseline", action="store_true")
    parser.add_argument("--chromium")
    parser.add_argument("--load", action="store_true", help="另测 200 个问题与 1000 个合成内容版本下的读取")
    args = parser.parse_args()
    env = toolchain.environment()
    jar = ROOT / dev.JAR
    dev.check_jar(jar)
    toolchain.check(env, docker=True, runtime_only=True)
    settings = demo.settings()
    users = {key: settings["WORKBENCH_DEMO_" + key] for key in demo.USERS}
    with services.local_project(env, temporary=True) as (project, db):
        assert project.temporary
        runtime = env | db | settings
        with smoke.running(jar, toolchain.java(env), runtime) as port:
            if args.baseline:
                baseline(port, users["EASTCS"])
                return
            check(port, users, project, settings, args.chromium)
        tenant = settings["SPRING_FLYWAY_PLACEHOLDERS_EAST"]
        with sync_playwright() as pw, pw.chromium.launch(executable_path=args.chromium, headless=True) as browser:
            with smoke.running(jar, toolchain.java(env), runtime) as port:
                restart(port, users)
                transfer = measurements(browser, port, users, project, tenant)
            with smoke.running(jar, toolchain.java(env), runtime) as port:
                page = follow_up(browser, port, users["EASTCS"], transfer)
                if args.load:
                    measure(port, users["EASTOP"], project, tenant)
                change_request(page, port, users["EASTCS"], project, tenant)
            with smoke.running(jar, toolchain.java(env), runtime) as port:
                check_superseded(query(port, users["EASTCS"], J1))
                print("转题后重启，旧稿正文仍不可见，历史操作和发送凭据保留。", flush=True)


J1, J2 = str(UUID(int=0x101)), str(UUID(int=0x102))
OP, CS, SHOP = UUID(int=1), UUID(int=2), UUID(int=9)


def query(port, user, target="", body=None, expected=200, file=False):
    return demo.request(port, user, "cases" + ("/" + target if target else ""), body, expected, attachment=file)


def provision(project, merchant, actor, statement):
    assert project.temporary
    sql = f"""BEGIN;
    SET LOCAL workbench.merchant = '{UUID(merchant)}';
    SET LOCAL workbench.subject = '{actor}';
    {statement}
    COMMIT;"""
    return project.compose('exec', '-T', 'postgres', 'psql', '-X', '-v', 'ON_ERROR_STOP=1',
                           '-U', 'workbench_migrator', '-d', 'workbench', '-c', sql, capture=True)


def grant(project, merchant, actor, target):
    # The replacement can read the ticket. Attachment grants never travel with it.
    provision(project, merchant, actor, f"""
        INSERT INTO object_access (merchant_id,subject_id,store_id,workspace,object_id,field_name,operation)
        SELECT '{merchant}','{actor}','{SHOP}','CASE','{target}',field,op FROM (VALUES
        ('SUMMARY','READ'),('SUMMARY','EDIT'),('SUMMARY','MODEL_INPUT'),
        ('ORIGINAL','READ'),('ORIGINAL','MODEL_INPUT')) AS required(field,op) ON CONFLICT DO NOTHING;
    """)


def revoke(project, merchant, actor, partial=False):
    condition = "AND field_name='ORIGINAL' AND operation='READ'" if partial else ""
    provision(project, merchant, actor, f"""
        DELETE FROM object_access WHERE store_id='{SHOP}' AND workspace='CASE' {condition};
    """)


def approve(port, op, part="FULL"):
    ledger = demo.request(port, op, demo.PRODUCT + "imports", dict(
        requestId=str(uuid4()), version=0, fileName="jp.csv", format="CSV", retryOf=None,
        content="record,sku,variant,lot,attribute,value,unit,level,qualifiers\n"
                "jp,CABLE-01,B,LOT-1,厚度,15–35,mm,商品,含两端"))
    demo.request(port, op, demo.PRODUCT + "decisions",
                 demo.approval(ledger, ledger["candidates"][0], 0, "L-JP", "2026-01-01T00:00:00+09:00")
                 | {"part": part})


def private(port, user, target):
    for suffix in ("", "/attachment", "/export", "/intake"):
        query(port, user, target + suffix, expected=403)
    query(port, user, target, change(1, 1, "RECEIPT"), 403)


def change(version, assignment, kind, **fields):
    return dict(requestId=str(uuid4()), version=version, assignment=assignment, kind=kind, **fields)


def access(port, cs, op, west):
    for user, own, other, tag in [(cs, J1, J2, "att1"), (op, J2, J1, "att2")]:
        private(port, user, other)
        private(port, west, own)
        row = query(port, user, own)
        assert row["attachment"] == tag + ".txt"
        assert row["item"]["ticket"] in query(port, user, own + "/attachment", file=True)
        exported = query(port, user, own + "/export", file=True)
        assert row["item"]["ticket"] in exported and "att" not in exported
        intake = query(port, user, own + "/intake")
        assert intake["measurement"] == "40 mm" and "att" not in str(intake)
        assert other not in str(row) and ("att2" if own == J1 else "att1") not in str(row)
        assert [m["rule"]["version"] if m["rule"] else None for m in row["policies"]] == ["v1", "v2", None]
        assert [m["event"] for m in row["policies"]] == ["ORDER", "APPLICATION", "UNKNOWN"]
    assert query(port, west)["queue"]["counts"] is None
    print("两份本单附件可读，交叉及异商家访问均拒绝。按下单、申请及事件未知检查，错用政策 0。", flush=True)


def open_inbox(page):
    page.get_by_role("link", name="日店客服待办").click()
    expect(page.locator(".case-desk h1")).to_have_text("日店客服待办")


def open_row(page, ticket):
    page.locator(".case-layout aside a").filter(has_text=ticket).click()
    expect(page.locator(".case-detail h2")).to_contain_text(ticket)


def click(page, title):
    with page.expect_response(lambda r: "/api/demo/cases/" in r.url and r.request.method == "POST") as result:
        button(page, title).click()
    assert result.value.ok, (title, result.value.status)
    sent = result.value.request.post_data_json
    expect(page.locator(".case-detail h2")).to_be_visible()
    expect(button(page, "刷新")).to_be_enabled()
    return sent


def screenshot(page, name):
    assert not page.locator("input[type=password]").count()
    page.locator(".case-desk").evaluate("node => node.scrollTop = 0")
    page.screenshot(path=OUT / f"{name}.png", animations="disabled")


def observations(page):
    # Vary only the synthetic snapshot in the detail response. Keep all other evidence identical.
    path = "**/api/demo/cases/" + J1
    detail = page.locator(".case-detail")
    expect(detail).to_contain_text("历史快照")
    expect(detail).to_contain_text("当前展示待核")
    expect(detail).to_contain_text("图片 45 mm，正文 35 mm")
    expect(detail).to_contain_text("正文与图片相矛盾")

    def same(route):
        response = route.fetch()
        data = response.json()
        data["advice"]["page"]["image"] = "35 mm"
        route.fulfill(response=response, json=data)

    page.route(path, same)
    try:
        page.reload()
        expect(detail).to_contain_text("图片 35 mm，正文 35 mm")
        expect(detail).not_to_contain_text("矛盾")
        expect(detail).to_contain_text("缺购买时页面")
        screenshot(page, "same")
    finally:
        page.unroute(path, same)
    page.reload()
    expect(detail).to_contain_text("图片 45 mm，正文 35 mm")
    expect(detail).to_contain_text("正文与图片相矛盾")
    print("同视口回读图文。45/35 提示差异，35/35 不推断矛盾，均保留购买页缺证。", flush=True)


def initial(browser, port, cs, op, west):
    first = login(browser, port, cs)
    second = login(browser, port, op, "cases")
    for page, ticket in ((first, "JP-J1"), (second, "JP-J2")):
        open_inbox(page)
        button(page, "同步获准来信").click()
        open_row(page, ticket)
    waiting = query(port, cs, J1)["advice"]
    assert not waiting["publicText"] and "审核" in waiting["next"]
    first.get_by_label("交接原因").select_option("MISSING_PROOF")
    click(first, "退回待认领")
    expect(first.locator(".case-detail")).to_contain_text("当时进度 " + waiting["next"])
    click(first, "认领原工单")
    expect(first.locator(".case-detail")).to_contain_text("首次分派")
    approve(port, op)
    assert query(port, cs, J1)["missingAtHandoff"]["2"] == waiting["next"]
    print("对外依据待审时退回，重新认领并审批后，交接记录仍保留当时的待审核事项。", flush=True)
    with ThreadPoolExecutor(max_workers=4) as pool:
        result = list(pool.map(lambda u: query(port, u, "sync", {})["queue"]["counts"], (cs, op, op, cs)))
    assert all(c == dict(messages=4, orders=2, verifiedB=1, pending=1, unlinked=0,
                         buyers=2, unknownBuyer=0) for c in result)
    print("四次并发同步，四信两单两人，1 已核 B、1 待核，重复计数 0。", flush=True)
    access(port, cs, op, west)
    button(first, "刷新").click()
    expect(first.locator(".case-detail")).to_contain_text("[15,35] mm")
    assert "範囲外" in first.locator(".case-reply textarea").input_value()
    screenshot(first, "evidence")
    observations(first)
    for title, marker in (("att1.txt", "JP-J1"), ("导出本单来信", "C3")):
        with first.expect_download() as download:
            button(first, title).click()
        text = download.value.path().read_text(encoding="utf-8")
        assert marker in text and "JP-J2" not in text and "att2" not in text
    button(first, "添加问候").click()
    click(first, "保存拟答")
    expect(first.locator(".case-status")).to_contain_text("已保存")
    adopted = click(first, "采纳拟答")
    assert len(query(port, cs, J1, adopted)["history"]) == 2
    query(port, cs, J1, adopted | {"kind": "DRAFT"}, 409)
    expect(first.locator(".case-status")).to_contain_text("已采纳")
    expect(first.locator(".case-status")).to_contain_text("发送未核实")
    click(first, "同步原工单改期")
    expect(first.locator(".case-next")).to_contain_text("已撤销")
    expect(button(first, "同步原工单改期")).to_have_count(0)
    first.reload()
    expect(first.locator(".case-status")).to_contain_text("已采纳")
    d = query(port, cs, J1)
    assert d["item"]["due"] == query(port, cs)["queue"]["items"][0]["due"] != d["originalDue"]
    assert d["history"][1]["draft"].startswith("ご連絡") and not d["item"]["ended"]
    assert not any(e["kind"] == "RECEIPT" for e in d["history"])
    query(port, cs, J1, change(d["version"], d["assignment"], "ADOPT", draft=d["advice"]["publicText"] + "明日返金します",
                              basis=d["advice"]["basis"]), 400)
    query(port, op, J2, change(1, 1, "RECEIPT", sourceRef="JP-J1/发送记录/1"), 400)
    query(port, op, J2, change(1, 1, "RECEIPT"), 409)
    pending = second.locator(".case-reply textarea").input_value()
    assert "ラベル" in pending and "40 mm" not in pending and "厚さ" not in pending
    click(second, "保存拟答")
    expect(second.locator(".case-status")).to_contain_text("已保存")
    screenshot(second, "pending")
    second.locator(".case-reply").scroll_into_view_if_needed()
    second.screenshot(path=OUT / "draft.png", animations="disabled")
    return first, second


def identity_check(page, port, user, project, tenant, actor, target, baseline=False):
    # Simulate a mismatch in the disposable ticket identity, then restore exactly the same fixture.
    original = query(port, user, target)
    mismatch = f"UPDATE case_contact SET buyer_key=reverse(buyer_key) WHERE store_id='{SHOP}' AND object_id='{target}';"
    provision(project, tenant, actor, mismatch)
    try:
        with page.expect_response(lambda r: r.url.endswith("/api/demo/cases/sync")) as response:
            button(page, "同步获准来信").click()
        assert response.value.status == 409
        expect(page.locator(".notice")).to_contain_text("来源冲突")
        expect(page.locator(".case-detail h2")).to_contain_text(original["item"]["ticket"])
        pending = query(port, user, target)
        if baseline:
            assert pending == original
            expect(button(page, "核对沟通结束记录")).to_be_enabled()
        else:
            # Chromium may discard a zero-length response. Replay through the HTTP client,
            # which checks both the status and the absence of any rejection body.
            query(port, user, "sync", {}, 409)
            assert pending["conflict"] and not pending["policies"] and not pending["advice"]["publicText"]
            assert all(pending[k] == original[k] for k in ("version", "mail", "assignment", "deadlineRef"))
            expect(page.locator(".case-next")).to_contain_text("工单归属有冲突")
            for title in ("核对发送凭据", "核对沟通结束记录", "同步原工单改期", "采纳拟答"):
                expect(button(page, title)).to_have_count(0)
            for kind in ("RECEIPT", "END", "DEADLINE"):
                query(port, user, target, change(original["version"], original["assignment"], kind), 409)
            assert query(port, user, target) == pending
        screenshot(page, "identity")
    finally:
        provision(project, tenant, actor, mismatch)
    query(port, user, "sync", {})
    assert query(port, user, target) == original
    print("冲突工单返回 409，界面提示来源冲突，回读原记录未改，来源恢复后重放一致。", flush=True)


def handoffs(browser, port, cs, op, project, tenant, first, second):
    identity_check(second, port, op, project, tenant, OP, J2)
    grant(project, tenant, CS, J2)
    revoke(project, tenant, OP, partial=True)
    private(port, op, J2)
    assert query(port, op)["queue"]["counts"] is None
    button(second, "刷新").click()
    expect(second.locator(".case-desk")).to_contain_text("核对岗位授权")
    expect(second.locator(".case-detail, .case-counts, .case-mail")).to_have_count(0)
    second.reload()
    expect(second.locator(".case-desk")).not_to_contain_text("JP-J2")
    replacement = login(browser, port, cs)
    open_inbox(replacement)
    open_row(replacement, "JP-J2")
    expect(replacement.locator(".case-detail")).to_contain_text("仅追问")
    start = perf_counter()
    claimed = click(replacement, "认领原工单")
    expect(replacement.locator(".case-detail")).to_contain_text("接替原负责人")
    print(f"从点击认领到新经办人回读原记录 {(perf_counter()-start)*1000:.0f} ms。", flush=True)
    query(port, cs, J2 + "/assign/CLAIM", claimed)
    query(port, cs, J2 + "/assign/CLAIM", claimed | {"reason": "ABSENCE"}, 409)
    reopened = query(port, cs, J2)
    assert len(reopened["handoffs"]) == 2
    assert reopened["item"]["mine"] and not reopened["attachment"]
    assert "ラベル" in reopened["history"][0]["draft"]
    query(port, cs, J2 + "/attachment", expected=403)
    screenshot(replacement, "handoff")
    click(replacement, "核对本单补充标签")
    expect(replacement.locator(".case-detail")).to_contain_text("实物标签/J2-1")
    result = query(port, cs, J2)
    assert result["missingAtHandoff"]["2"] == "补实物款式与批次标签"
    assert result["advice"]["citations"] and "範囲外" in result["advice"]["publicText"]
    assert result["history"][0]["stale"] and result["history"][0]["draft"] is None
    assert query(port, cs)["queue"]["counts"]["verifiedB"] == 2
    assert all("か。" not in query(port, cs, target)["advice"]["publicText"] for target in (J1, J2))
    click(replacement, "采纳拟答")
    click(replacement, "核对沟通结束记录")
    expect(replacement.locator(".case-status")).to_contain_text("沟通已结束")
    expect(replacement.locator(".case-status")).to_contain_text("发送未核实")
    assert not query(port, cs, J1)["item"]["ended"]
    print("补证后已核 B 两单。仅第二单补证前追问标签，多余追问 0。第二单沟通结束，发送仍未核实。", flush=True)

    provision(project, tenant, CS, f"""
        DELETE FROM object_access WHERE store_id='{SHOP}' AND workspace='CASE' AND object_id='{J2}'
            AND field_name='ORIGINAL' AND operation='READ';
    """)
    private(port, cs, J2)
    limited = query(port, cs)["queue"]
    assert limited["counts"]["orders"] == 1 and limited["counts"]["messages"] == 3
    assert [item["id"] for item in limited["items"]] == [J1]
    revoke(project, tenant, CS)
    revoke(project, tenant, OP)
    for user in (cs, op):
        private(port, user, J1)
        private(port, user, J2)
        q = query(port, user)
        assert q["queue"] == dict(items=[], counts=None, canSync=False) and not q["staff"]
    for page in (first, second, replacement):
        button(page, "刷新").click()
        expect(page.locator(".case-desk")).to_contain_text("岗位")
        assert "JP-J" not in page.locator("body").inner_text()
    expect(second.locator(".case-desk")).to_contain_text("补充客服岗位配置")
    query(port, cs, J2 + "/assign/CLAIM", claimed, 403)
    assert query(port, op)["needsStaff"] and not query(port, cs)["needsStaff"]
    screenshot(second, "unassigned")
    grant(project, tenant, OP, J1)
    grant(project, tenant, OP, J2)
    assert not query(port, op)["needsStaff"]
    restored = login(browser, port, op)
    open_inbox(restored)
    open_row(restored, "JP-J1")
    click(restored, "认领原工单")
    expect(restored.locator(".case-status")).to_contain_text("已采纳")
    expect(restored.locator(".case-next")).to_contain_text("已撤销")
    click(restored, "核对发送凭据")
    expect(restored.locator(".case-status")).to_contain_text("发送记录/1")
    expect(restored.locator(".case-status")).to_contain_text("沟通中")
    click(restored, "核对沟通结束记录")
    expect(restored.locator(".case-status")).to_contain_text("沟通已结束")
    screenshot(restored, "result")
    grant(project, tenant, CS, J1)
    button(restored, "刷新").click()
    button(restored, "转交获权同事").wait_for()
    click(restored, "转交获权同事")
    assert query(port, cs, J1)["item"]["mine"]
    delegated = login(browser, port, cs)
    open_inbox(delegated)
    open_row(delegated, "JP-J1")
    delegated.get_by_label("交接原因").select_option("ABSENCE")
    click(delegated, "退回待认领")
    released = query(port, op, J1)
    assert released["item"]["canClaim"] and released["handoffs"][-1]["reason"] == "ABSENCE"
    claim = dict(requestKey=str(uuid4()), expectedRevision=released["assignment"], reason="REASSIGNED")

    def compete(user):
        try:
            query(port, user, J1 + "/assign/CLAIM", claim)
            return True
        except RuntimeError as error:
            if "实际 HTTP 409" not in str(error):
                raise
            return False

    with ThreadPoolExecutor(max_workers=2) as pool:
        assert sum(pool.map(compete, [cs, op])) == 1
    winner = query(port, cs, J1)
    assert winner["assignment"] == released["assignment"] + 1
    if winner["item"]["mine"]:
        query(port, cs, J1 + "/assign/TRANSFER",
              dict(requestKey=str(uuid4()), expectedRevision=winner["assignment"], reason="HANDOFF"))
    revoke(project, tenant, CS)
    print("显式转交、退回及两会话并发认领，只有一次认领生效。", flush=True)
    print("撤权与无人接手均回读零详情、原文、附件及统计。补权复用同一任务，改期、采纳和历史保留。", flush=True)


def check(port, users, project, settings, chromium):
    cs, op = users["EASTCS"], users["EASTOP"]
    tenant = settings["SPRING_FLYWAY_PLACEHOLDERS_EAST"]
    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=chromium, headless=True)
        try:
            print("Chromium", browser.version, flush=True)
            first, second = initial(browser, port, cs, op, users["WESTOP"])
            handoffs(browser, port, cs, op, project, tenant, first, second)
        finally:
            browser.close()


def restart(port, users):
    op = users["EASTOP"]
    details = [query(port, op, key) for key in (J1, J2)]
    assert all(d["item"]["ended"] for d in details)
    assert details[0]["correctionReason"] and not details[0]["correctionAvailable"]
    assert [[e["kind"] for e in d["history"]].count("RECEIPT") for d in details] == [1, 0]
    assert details[0]["item"]["mine"] and details[0]["assignment"] in (7, 8)
    assert "审核" in details[0]["missingAtHandoff"]["2"]
    assert details[0]["item"]["due"] != details[0]["originalDue"]
    print("重启后两单结果与独立发送状态、期限、经办人回读一致。", flush=True)


def measurements(browser, port, users, project, tenant):
    op, cs = users["EASTOP"], users["EASTCS"]
    revisions = {"C1": 1, "C3": 1}

    def revision(excerpt, message="C1"):
        # The demo feed is read-only. Append a synthetic source revision in the disposable DB.
        revisions[message] += 1
        number = revisions[message]
        provision(project, tenant, OP, f"""
            INSERT INTO case_message(merchant_id,store_id,object_id,source,external_message,source_rev,
                                     excerpt,line_ref,digest,received_at)
                SELECT merchant_id,store_id,object_id,source,external_message,{number},'{excerpt}',line_ref,
                       'synthetic-{message}-{number}',
                       timestamptz '2026-12-13 10:00:00+09' + {sum(revisions.values())} * interval '1 minute'
                FROM case_message WHERE store_id='{SHOP}' AND object_id='{J1}'
                    AND external_message='{message}' AND source_rev=1;
            UPDATE case_contact SET revision=revision+1 WHERE store_id='{SHOP}' AND object_id='{J1}';
        """)
        return query(port, op, J1)

    def reject_old(current, old):
        query(port, op, J1, change(current["version"], current["assignment"], "ADOPT",
                                   draft=old["publicText"], basis=old["basis"]), 409)

    original = query(port, op, J1)["advice"]
    assert "40 mm" in original["publicText"] and "範囲外" in original["publicText"]
    for excerpt in ("先ほどお伝えした天板の厚さは正しくありません。正しい厚さはまだ分かりません。",
                    "先ほどの回答は誤りです。天板の厚さは不明です。",
                    "先ほどの数字を撤回します。まだ天板の厚さは測っていません。"):
        lost = revision(excerpt, "C3")
        assert lost["intake"]["measurement"] is None and not lost["advice"]["publicText"]
        reject_old(lost, original)
    ordinary = revision("もう一度ご確認ください。", "C3")
    assert ordinary["advice"] == original
    withdrawn = revision("先ほどお伝えした天板の厚さは間違いです。正しい厚さはまだ分かりません。", "C3")
    assert withdrawn["intake"]["measurement"] is None and not withdrawn["advice"]["publicText"]
    assert not withdrawn["item"]["ended"] and any(e["kind"] == "END" for e in withdrawn["history"])
    reject_old(withdrawn, original)
    page = login(browser, port, op)
    open_inbox(page)
    open_row(page, "JP-J1")
    expect(page.locator(".case-status")).to_contain_text("沟通中")
    expect(page.locator(".case-next")).to_contain_text("转人工")
    expect(button(page, "采纳拟答")).to_have_count(0)
    for excerpt in ("先ほどの数字は誤記です。天板の厚さは未計測です。", "天板の厚さはまだ測定していません。",
                    "先ほどの40mmは画像の数値です。自分の天板はこれから測ります。"):
        lost = revision(excerpt, "C3")
        reject_old(lost, original)
        assert lost["intake"]["measurement"] is None and not lost["advice"]["publicText"]
        page.reload()
        expect(page.locator(".case-detail")).to_contain_text(excerpt)
        expect(page.locator(".case-next")).to_contain_text("转人工")
        expect(button(page, "采纳拟答")).to_have_count(0)
        expect(page.locator(".case-reply")).not_to_contain_text("範囲外")
    for excerpt in ("画像には40mmと書いてあります。", "返品したいわけではありません。取り付けの質問です。"):
        kept = revision(excerpt, "C3")
        assert kept["advice"] == original and kept["intake"]["intent"] == "安装适配"
        page.reload()
        expect(page.locator(".case-detail")).to_contain_text(excerpt)
        expect(button(page, "采纳拟答")).to_be_enabled()
    print("图中读数撤回后旧稿被拒。仅比较图片或明确否认退货时保留安装答复。", flush=True)
    revision("もう一度ご確認ください。", "C3")
    other = revision("トレー取付。天板は3.4cmです。")
    assert other["intake"]["measurement"] == "34 mm"
    lost = revision("その数値は隣の机のものです。対象の机はまだ測っていません。", "C3")
    reject_old(lost, other["advice"])
    assert lost["intake"]["measurement"] is None and not lost["advice"]["publicText"]
    page.reload()
    expect(page.locator(".case-next")).to_contain_text("转人工")
    expect(button(page, "采纳拟答")).to_have_count(0)
    confirmed = revision("訂正します。天板は32mmです。", "C3")
    assert confirmed["intake"]["measurement"] == "32 mm" and "32 mm" in confirmed["advice"]["publicText"]
    changed = revision("取り付けの件は解決しました。今は返品の申請方法だけを知りたいです。", "C3")
    reject_old(changed, confirmed["advice"])
    assert not changed["advice"]["publicText"] and "标签" not in changed["intake"]["missing"]
    page.reload()
    expect(page.locator(".case-next")).to_contain_text("转人工")
    expect(button(page, "采纳拟答")).to_have_count(0)
    print("误记、未测、另一张桌子和转题均拒绝旧稿，32 mm 明确更正可用。", flush=True)
    revision("トレー取付。天板は40mmです。")
    retracted = revision("私の机の厚さは40mmです。\n追記：先ほどお伝えした天板の厚さは間違いです。正しい厚さはまだ分かりません。", "C3")
    assert retracted["intake"]["measurement"] is None and not retracted["advice"]["publicText"]
    reject_old(retracted, original)
    follow = revision("前の40mmというのは間違いでした。実測は30mmです。", "C3")
    assert follow["advice"]["publicText"] is None and "转人工" in follow["advice"]["next"]
    reject_old(follow, original)
    explicit = revision("天板は40mmではありません。実測は30mmです。", "C3")
    assert explicit["intake"]["measurement"] == "30 mm"
    assert "30 mm" in explicit["advice"]["publicText"] and "範囲外" not in explicit["advice"]["publicText"]
    reject_old(explicit, original)
    revision("もう一度ご確認ください。", "C3")
    prior = revision("トレー取付。天板は40mmではなく、32mmです。")["advice"]
    assert "32 mm" in prior["publicText"]
    conflict = revision("天板は40mmです。", "C3")
    assert not conflict["advice"]["publicText"] and conflict["intake"]["needsReview"]
    reject_old(conflict, prior)
    revision("もう一度ご確認ください。", "C3")
    inside = revision("トレー取付。天板は35mmです。")["advice"]
    assert "35 mm" in inside["publicText"] and "範囲外" not in inside["publicText"]
    for correction in ("訂正します。天板は40ミリです。", "訂正します。画像は35mmですが、私の机の厚さは40mmです。"):
        outside = revision(correction, "C3")
        assert outside["intake"]["measurement"] == "40 mm" and "範囲外" in outside["advice"]["publicText"]
        reject_old(outside, inside)
    button(page, "刷新").click()
    # The original, approved 40 mm draft in initial() includes the operator's greeting.
    expect(page.locator(".case-reply textarea")).to_have_value("ご連絡ありがとうございます。" + outside["advice"]["publicText"])
    revision("もう一度ご確認ください。", "C3")
    wrapped = revision("トレー取付。天板は35mm\nではありません。")
    assert not wrapped["advice"]["publicText"] and wrapped["intake"]["needsReview"]
    reject_old(wrapped, inside)
    print("撤回、反向冲突、换行否定均拒绝旧稿。两种明确更正均回读 40 mm 超限。", flush=True)
    corrected = revision("トレー取付の件です。天板は40mmではありません。実測は30mmです。")
    text = corrected["advice"]["publicText"]
    assert corrected["intake"]["measurement"] == "30 mm" and "30 mm" in text and "範囲外" not in text
    unitless = revision("天板は40です。", "C3")
    assert unitless["intake"]["measurement"] is None and not unitless["advice"]["publicText"]
    reject_old(unitless, corrected["advice"])
    corrected = revision("もう一度ご確認ください。", "C3")
    assert corrected["advice"]["publicText"] == text
    print("三种撤回和缺单位来信均拒绝采纳旧稿（409），普通追问保留有效实测。", flush=True)
    for basis, status in [(original["basis"], 409), (corrected["advice"]["basis"], 400)]:
        query(port, op, J1, change(corrected["version"], corrected["assignment"], "ADOPT",
                                   draft=original["publicText"], basis=basis), status)
    button(page, "刷新").click()
    expect(page.locator(".case-reply textarea")).to_have_value(text)
    click(page, "采纳拟答")
    assert query(port, op, J1)["history"][-1]["draft"] == text
    unclear = revision("トレー取付。天板は40mmではありません。")
    assert unclear["advice"]["publicText"] is None and unclear["intake"]["measurement"] is None
    reject_old(unclear, original)
    button(page, "刷新").click()
    expect(page.locator(".case-next")).to_contain_text("转人工")
    expect(button(page, "采纳拟答")).to_have_count(0)
    print("实测 40 mm 超限。另封信明确更正和原信修订均为 30 mm，旧稿被拒。仍有歧义时转人工。", flush=True)

    grant(project, tenant, CS, J1)
    missing = revision("トレー取付の件です。天板の厚さは不明です。")
    assert missing["label"]["edition"] == "B" and missing["intake"]["missing"] == "核对桌板厚度及单位"
    button(page, "刷新").click()
    expect(page.locator(".case-next")).to_contain_text("核对桌板厚度及单位")
    click(page, "转交获权同事")
    taken = query(port, cs, J1)
    transfer = str(taken["assignment"])
    assert taken["item"]["mine"] and taken["missingAtHandoff"][transfer] == missing["intake"]["missing"]
    revision("トレー取付の件です。天板は30mmです。")
    return transfer


def follow_up(browser, port, cs, transfer):
    current = query(port, cs, J1)
    assert current["intake"]["measurement"] == "30 mm" and not current["intake"]["missing"]
    assert current["missingAtHandoff"][transfer] == "核对桌板厚度及单位"
    page = login(browser, port, cs)
    open_inbox(page)
    open_row(page, "JP-J1")
    expect(page.locator(".case-detail")).to_contain_text("桌板 30 mm")
    expect(page.locator(".case-detail")).to_contain_text("当时进度 核对桌板厚度及单位")
    print("已核 B 款、厚度未知时转交，补证重启后当前为 30 mm，历史仍保留厚度及单位缺项。", flush=True)
    return page


def check_superseded(current):
    assert current["intake"]["measurement"] is None and current["intake"]["intent"] != "安装适配"
    assert current["advice"]["publicText"] is None and "人工" in current["advice"]["next"]
    drafts = [entry for entry in current["history"] if entry["kind"] in ("DRAFT", "ADOPT")]
    assert {entry["kind"] for entry in drafts} == {"DRAFT", "ADOPT"}
    assert all(entry["stale"] and entry["draft"] is None for entry in drafts)
    assert any(entry["kind"] == "RECEIPT" for entry in current["history"])


def change_request(page, port, cs, project, tenant):
    def append(number, text):
        provision(project, tenant, CS, f"""
            INSERT INTO case_message_owner(merchant_id,store_id,object_id,source,external_message)
                SELECT merchant_id,store_id,object_id,source,'follow-{number}' FROM case_contact
                WHERE store_id='{SHOP}' AND object_id='{J1}';
            INSERT INTO case_message(merchant_id,store_id,object_id,source,external_message,source_rev,
                                     excerpt,line_ref,digest,received_at)
                SELECT merchant_id,store_id,object_id,source,'follow-{number}',1,'{text}',line_ref,'follow-{number}',
                       timestamptz '2026-12-14 10:00:00+09' + {number} * interval '1 minute'
                FROM case_message WHERE store_id='{SHOP}' AND object_id='{J1}'
                    AND external_message='C1' AND source_rev=1;
            UPDATE case_contact SET messages=messages+1,revision=revision+1 WHERE store_id='{SHOP}' AND object_id='{J1}';
        """)
        page.reload()
        expect(page.locator(".case-detail")).to_contain_text(text)

    append(1, "訂正します。天板は40mmです。")
    assert "範囲外" in page.locator(".case-reply textarea").input_value()
    draft = click(page, "保存拟答")
    expect(page.locator(".case-status")).to_contain_text("已保存")
    append(2, "取り付けできました。返品を希望します。")
    expect(page.locator(".case-next")).to_contain_text("转人工")
    expect(page.locator(".case-reply")).to_contain_text("待核实后再拟答")
    expect(button(page, "采纳拟答")).to_have_count(0)
    current = query(port, cs, J1)
    check_superseded(current)
    query(port, cs, J1, change(current["version"], current["assignment"], "ADOPT",
                               draft=draft["draft"], basis=draft["basis"]), 409)
    assert current == query(port, cs, J1)
    print("追加安装已解决及新诉求后，旧稿按当前修订重提返回 409。", flush=True)


def measure(port, op, project, tenant):
    # Populate only the disposable database. 198 extra inbox rows plus the original two.
    result = provision(project, tenant, OP, f"""
        CREATE TEMP TABLE extra ON COMMIT DROP AS
            SELECT gen_random_uuid() AS id, i::text AS ref FROM generate_series(1,198) i;
        INSERT INTO object_access(merchant_id,subject_id,store_id,workspace,object_id,field_name,operation)
            SELECT '{tenant}','{OP}','{SHOP}','CASE',id,f,op FROM extra CROSS JOIN
            (VALUES ('SUMMARY','READ'),('SUMMARY','EDIT'),('ORIGINAL','READ')) grants(f,op);
        INSERT INTO assignment(merchant_id,store_id,workspace,object_id,due_at,requires_original)
            SELECT '{tenant}','{SHOP}','CASE',id,now(),true FROM extra;
        INSERT INTO assignment_event(merchant_id,store_id,workspace,object_id,revision,actor_id,operation,reason,request_key)
            SELECT '{tenant}','{SHOP}','CASE',id,1,'{OP}','INITIALIZE','MISSING_PROOF',gen_random_uuid() FROM extra;
        INSERT INTO case_contact(merchant_id,store_id,object_id,source,ticket_key,order_key,messages,revision)
            SELECT '{tenant}','{SHOP}',id,'负载',ref,ref,1,1 FROM extra;
        INSERT INTO case_order_ref(merchant_id,store_id,object_id,ticket,order_ref,market,source_zone,due_at,
                                    deadline_ref,deadline_observed_at)
            SELECT '{tenant}','{SHOP}',id,'load-'||ref,ref,'JP','Asia/Tokyo',now(),ref,now() FROM extra;
        INSERT INTO case_message_owner(merchant_id,store_id,object_id,source,external_message)
            SELECT '{tenant}','{SHOP}',id,'负载',ref FROM extra;
        INSERT INTO case_message(merchant_id,store_id,object_id,source,external_message,source_rev,excerpt,
                digest,received_at)
            SELECT '{tenant}','{SHOP}',id,'负载',ref,1,'合成摘要',ref,now() FROM extra;
        INSERT INTO copy_action(merchant_id,store_id,workspace,object_id,mapping,version,id,actor_id,request_id,
                parameter_digest,operation,draft_version,draft,report,created_at)
            SELECT '{tenant}','{UUID(int=3)}','PRODUCT','{UUID(int=5)}','L-JP',i,gen_random_uuid(),'{OP}',
                gen_random_uuid(),sha256(convert_to(i::text,'UTF8')),'SAVE',i,
                jsonb_build_object('title','合成版本'||i,'feature','合成','spec','测试','condition','合成'),
                jsonb_build_object('blocked',true,'lines','[]'::jsonb,'ruleVersion','load'),now()
                FROM generate_series(1,1000) i;
    """)
    assert "INSERT 0 1000" in result.stdout
    for path in ("", J1):
        for _ in range(3):
            body = query(port, op, path)
        assert body["item"]["id"] == J1 if path else len(body["queue"]["items"]) == 200
        elapsed = []
        for _ in range(30):
            start = perf_counter()
            query(port, op, path)
            elapsed.append((perf_counter() - start) * 1000)
        print(f"200 问题、1000 内容版本，{'详情' if path else '列表'} HTTP 30 次，"
              f"P95 {sorted(elapsed)[28]:.1f} ms，最慢 {max(elapsed):.1f} ms。", flush=True)


if __name__ == "__main__":
    if not __debug__:
        sys.exit("请勿禁用断言")
    target = ROOT / ".local/validation"
    target.mkdir(parents=True, exist_ok=True)
    OUT = Path(tempfile.mkdtemp(prefix="cases-", dir=target))
    main()
    print("本次合成截图目录", OUT.relative_to(ROOT))
