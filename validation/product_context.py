"""同一指派下并发导入与手改、旧单查询条件。两个浏览器窗口共用一次性合成库。"""
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parent))
from product_return import assignment, change, read, start
from product_session import (COPIES, DRAFTS, button, demo, expect, inspect, login, main, select,
                             shop, switch_away, title, ui)
from products import HEADER, IMPORTS


def imports(browser, port, op, project):
    page = start(browser, port, op)
    importer = login(browser, port, op, "goods/US-103?panel=imports")
    owner = assignment(port, op)

    def saved():
        states = [read(port, op, mapping) for mapping in DRAFTS]
        return {s["mapping"]: (s["draftVersion"], s["draft"], s["version"]) for s in states}

    before = saved()
    events = []
    importer.on("response", lambda r: events.append("imported") if r.url.endswith("/imports") else None)
    page.on("request", lambda r: events.append("read") if "/copies" in r.url else None)
    page.on("response", lambda r: events.append(r.status) if "/copies" in r.url else None)
    results = []
    # Only count the switch / refresh if its request actually overlaps the real import.
    for action in ("switch", "refresh", "after"):
        for mapping, draft in DRAFTS.items():
            select(page, mapping)
            title(page).fill(draft)
        events.clear()
        if action != "after":
            button(importer, "导入资料").click()
            rows = [f"{action}-{i},CABLE-01,B,B{i},厚度,35,mm,商品,上限" for i in range(200)]
            importer.get_by_label("选择文件").set_input_files(dict(
                name="import.csv", mimeType="text/csv", buffer="\n".join([HEADER, *rows]).encode()))
            path = "**/api/demo/" + IMPORTS
            with importer.expect_response(path) as submitted:
                with importer.expect_request(path):
                    button(importer, "确认导入").click()
                if action == "switch":
                    shop(page).select_option("L-US")
                else:
                    button(page, "刷新").click()
            assert submitted.value.ok and len(submitted.value.json()["batches"][0]["rows"]) == 200
            assert events.index("read") < events.index("imported"), "未覆盖并发窗口"
        else:
            button(page, "刷新").click()
        ui.ready(page)
        selected = shop(page).input_value() if shop(page).count() else None
        sequence = events.copy()
        if not selected:
            button(page, "刷新").click()
            ui.ready(page)
        retained = []
        for mapping, text in DRAFTS.items():
            select(page, mapping)
            retained.append(title(page).input_value() == text)
            ui.capture(page, action + "-" + mapping)
        print(action, sequence, "落店", selected, "保稿 US/JP", retained, flush=True)
        assert assignment(port, op) == owner and saved() == before
        expected = "L-US" if action == "switch" else "L-JP"
        results.append(all(retained) and selected == expected and 200 in sequence and
                       all(code == 200 for code in sequence if isinstance(code, int)))
    page.close()
    importer.close()
    log = project.compose("logs", "postgres", capture=True).stdout
    print("数据库并发更新冲突", log.count("could not serialize access due to concurrent update"), flush=True)
    return results


def queries(browser, port, op, cs):
    results = []
    page = login(browser, port, op, "goods/US-103?panel=review&mapping=L-US")
    button(page, "依据试查").click()
    mapping = page.get_by_label("店铺映射")
    use = page.get_by_label("查询情形")
    proof = page.get_by_label("实物证明", exact=True)

    def query(label, target, mode, expected, lot=None):
        button(page, "09:06:00").click()
        with page.expect_response("**/api/demo/" + demo.PRODUCT + "resolve") as response:
            button(page, "查询依据").click()
        assert response.value.ok
        request = response.value.request.post_data_json
        reply = response.value.json()
        assert request["at"] == demo.SWITCH and request["attribute"] == "thickness" and request["purpose"] == "ANSWER"
        assert all(request[k] == reply[k] for k in ("mapping", "use", "proofId"))
        values = [d["value"] for d in reply["decisions"]]
        expect(page.locator(".lookup-result")).to_contain_text("待核" if reply["pending"] else values[0])
        ui.capture(page, label)
        print(label, request["mapping"], request["use"], reply["lots"], values or "待核", flush=True)
        results.append((request["mapping"], request["use"]) == (target, mode)
                       and bool(request["proofId"]) == bool(lot) and (not lot or lot in reply["lots"])
                       and values == ([expected] if expected else []) and bool(reply["pending"]) == (not expected))

    query("current", "L-US", "CURRENT", "[15,32]")
    for action in ("normal", "focus", "refresh", "missing"):
        use.select_option("OWNED")
        if action == "missing":
            proof.select_option("")
        else:
            proof.select_option(label="实物标签 · LOT-1")
        if action == "focus":
            other = switch_away(page)
            with page.expect_response("**/api/demo/desk"):
                page.bring_to_front()
            other.close()
        elif action != "normal":
            button(page, "刷新").click()
        ui.ready(page)
        expect(mapping).to_have_value("L-US")
        missing = action == "missing"
        query("old-" + action, "L-US", "OWNED", None if missing else "[15,35]", None if missing else "LOT-1")
    page.close()

    operator = login(browser, port, op, "goods/US-103")
    peer = login(browser, port, cs, "goods/US-103")
    for origin, target in (("L-US", "L-JP"), ("L-JP", "L-US")):
        page = login(browser, port, op, "goods/US-103?panel=content")
        select(page, origin)
        inspect(page, origin, "list")
        page.locator(f'[data-shop="{origin}"]').get_by_role("link", name="查旧单").click()
        mapping = page.get_by_label("店铺映射")
        expect(mapping).to_have_value(origin)
        mapping.select_option(target)
        expect(mapping).to_have_value(target)
        for handoff in (False, True):
            if handoff:
                owner, revision = assignment(port, op)
                change(operator, "转交")
                change(peer, "退回")
                change(operator, "认领")
                assert assignment(port, op) == (owner, revision + 3)
            button(page, "刷新").click()
            ui.ready(page)
            for shop_id in DRAFTS:
                expect(mapping.locator(f'option[value="{shop_id}"]')).to_have_count(1)
            page.get_by_label("实物证明", exact=True).select_option(label="实物标签 · LOT-2")
            query(("reclaimed-" if handoff else "steady-") + target, target, "OWNED",
                  "[15,32]" if target == "L-US" else None, "LOT-2")
        page.close()
    operator.close()
    peer.close()
    return results


def exercise(browser, port, settings, project):
    op, cs, west = (settings["WORKBENCH_DEMO_" + user] for user in ("EASTOP", "EASTCS", "WESTOP"))
    demo.verify_imports(port, op, cs, west)
    demo.verify_reviews(port, op, cs, west)
    drafts = imports(browser, port, op, project)
    lookup = queries(browser, port, op, cs)
    print("依据", lookup, "手稿", drafts, flush=True)
    assert all(lookup + drafts)


if __name__ == "__main__":
    main(exercise)
