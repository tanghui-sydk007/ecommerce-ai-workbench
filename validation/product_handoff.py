"""同人重新认领后的新旧手改。跨窗口使用真实指派，只在时序组暂缓请求或真实响应。"""
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parent))
from product_assignment import read
from product_return import SAVED, assignment, change, start
from product_scope import hold
from product_session import (CONTENT, COPIES, DRAFTS, button, demo, expect, inspect, login, main,
                             prepare, select, shop, title, ui)
from products import post


def exercise(browser, port, settings, project):
    op, cs = (settings["WORKBENCH_DEMO_" + user] for user in ("EASTOP", "EASTCS"))
    start(browser, port, op).close()
    owner = login(browser, port, op, "goods/US-103")
    peer = login(browser, port, cs, "goods/US-103")

    def stored():
        # Independent read, including the business version, not just the displayed title.
        result = {}
        for mapping in SAVED:
            state = read(port, cs, mapping)
            result[mapping] = (state["version"], state["draftVersion"], state["draft"])
        return result

    def cycle(target=None):
        actor, revision = assignment(port, op)
        assert actor == "op"
        change(owner, "转交")
        assert assignment(port, op) == ("cs", revision + 1)
        if target:
            editor = login(browser, port, cs, CONTENT)
            select(editor, target)
            title(editor).fill(f"Peer {target} {revision}")
            saved = post(editor, "保存并校验", "copies")
            assert saved["mapping"] == target
            editor.close()
        change(peer, "退回")
        change(owner, "认领")
        assert assignment(port, op) == ("op", revision + 3)
        return revision + 3

    def check(page, label, target, expected, saved):
        expect(shop(page)).to_be_enabled()
        ui.ready(page)
        selected = shop(page).input_value()
        values = {}
        for m in sorted(SAVED, key=lambda item: item != target):
            if m != target:
                select(page, m)
            values[m] = title(page).input_value()
            ui.capture(page, label + "-" + m)
        page.close()
        assert stored() == saved
        good = selected == target and values == expected
        print(label, "选店", selected, "美日手改",
              [values[m] != saved[m][2]["title"] for m in SAVED], "通过", good, flush=True)
        return good

    def mixed(target, panel, refresh):
        other = next(m for m in SAVED if m != target)
        page = login(browser, port, op, CONTENT)
        select(page, other)
        title(page).fill(DRAFTS[other])
        before = stored()
        revision = cycle(target)
        saved = stored()
        assert saved[other] == before[other] and saved[target][1] == before[target][1] + 1
        if refresh:
            button(page, "刷新").click()
            ui.ready(page)
        select(page, target)
        expect(title(page)).to_have_value(saved[target][2]["title"])
        fresh = f"New {target} {revision}"
        title(page).fill(fresh)
        inspect(page, target, panel)
        button(page, "返回文案与交付").click()
        label = f"{panel}-{target}-" + ("refresh" if refresh else "direct")
        return check(page, label, target, {other: saved[other][2]["title"], target: fresh}, saved)

    def timing(mode):
        page = prepare(browser, port, op, "L-JP")
        initial = stored()
        inspect(page, "L-JP", "list")
        if mode.startswith("order"):
            page.locator('[data-shop="L-US"]').get_by_role("link", name="查旧单").click()
            expect(page.get_by_label("查询情形")).to_have_value("OWNED")
            button(page, "09:06:00").click()
            path, capture = hold(page, demo.PRODUCT + "resolve")
            with page.expect_request(path):
                button(page, "查询依据").click()
            release = capture()
            cycle()
            if mode == "order-pending":
                page.go_back()
                page.wait_for_function("location.hash.includes('panel=content')")
                expect(page.get_by_label("查询情形")).to_have_count(0)
                release()
            else:
                release()
                ui.ready(page)
                page.go_back()
        else:
            # The desk has already replied. Delay sending a real copy read until after handoff.
            path, capture = hold(page, COPIES + ("?mapping=L-JP" if mode == "exact" else ""))
            with page.expect_request(path):
                button(page, "返回文案与交付").click()
            if mode != "steady":
                cycle()
            capture()()
        expected = DRAFTS if mode == "steady" else {m: row[2]["title"] for m, row in initial.items()}
        return check(page, mode, "L-JP", expected, initial)

    def save(mode):
        page = prepare(browser, port, op, "L-JP")
        attempted = "Window edit " + mode
        title(page).fill(attempted)
        before = stored()
        if mode == "stale":
            cycle()
        writes = []
        page.on("request", lambda r: writes.append(r.post_data_json) if r.method == "POST"
                and r.url.endswith(COPIES) else None)
        expected = 200 if mode == "allowed" else 409
        with page.expect_response("**/api/demo/" + COPIES) as response:
            if mode == "during":
                path = "**/api/demo/" + COPIES
                pending = []
                page.route(path, lambda route: pending.append(route), times=1)
                with page.expect_request(path):
                    button(page, "保存并校验").click()
                cycle()
                pending.pop().continue_()
            else:
                button(page, "保存并校验").click()
        status = response.value.status
        ui.ready(page)
        expect(shop(page)).to_be_enabled()
        after = stored()
        assert len(writes) == 1 and writes[0]["mapping"] == "L-JP" and after["L-US"] == before["L-US"]
        assert after["L-JP"][1] == before["L-JP"][1] + (status == 200)
        if status == 200:
            assert after["L-JP"][2]["title"] == attempted
        else:
            assert after == before
        print("save", mode, "HTTP", status, "日店版本", before["L-JP"][1], after["L-JP"][1], flush=True)
        wanted = {m: row[2]["title"] for m, row in after.items()}
        if mode == "allowed":
            wanted["L-US"] = DRAFTS["L-US"]
        return check(page, "save-" + mode, "L-JP", wanted, after) and status == expected

    checks = [mixed(m, panel, refresh) for m in SAVED for panel in ("list", "display")
              for refresh in (False, True)]
    checks += [timing(mode) for mode in ("order-pending", "order-done", "directory", "exact", "steady")]
    checks += [save(mode) for mode in ("stale", "allowed", "during")]
    print("跨窗口指派、手稿及落店通过", sum(checks), "/", len(checks), flush=True)
    assert all(checks)


if __name__ == "__main__":
    main(exercise)
