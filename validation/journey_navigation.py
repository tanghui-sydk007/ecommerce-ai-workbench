"""合成协作演示。九条原导航路径、两个店的未保存编辑和首页筛选。"""
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parent))
from journey_bridge import button, checklist, expect, go, home, link, ready, ui
from product_assignment import read
from product_return import SAVED, start
from product_session import DRAFTS, main, select, shop, title


def check_copy(page, mapping):
    expect(shop(page)).to_have_value(mapping)
    expect(title(page)).to_have_value(DRAFTS[mapping])
    ready(page)


def check_review(page, mapping, action):
    expect(page.get_by_label("店铺映射")).to_have_value(mapping)
    if action == "查旧单":
        expect(page.get_by_label("查询情形")).to_have_value("OWNED")
    else:
        expect(button(page, "变更记录")).to_have_attribute("aria-pressed", "true")
    ready(page)


def visit(page, scope, mapping, action):
    home(page, scope)
    if scope == "jp":
        expect(page.locator(".items a.task")).to_have_count(0)
        expect(link(page, "美店投诉工单")).to_have_count(0)
        go(page, "日店商品文案")
        source = "L-JP"
    else:
        ui.open_task(page, "US-103", "goods")
        go(page, "多语言稿件")
        source = "L-US"
    expect(shop(page)).to_have_value(source)
    for store, text in DRAFTS.items():
        select(page, store)
        expect(title(page)).to_have_value(SAVED[store])
        title(page).fill(text)
    select(page, source)
    checklist(page)
    row = page.locator(f'[data-shop="{mapping}"]')
    if action == "核对本站稿":
        button(row, action).click()
        source = mapping
        check_copy(page, mapping)
        go(page, "审定与供货")
    else:
        link(row, action).click()
        ready(page)

    blocked = page.get_by_role("heading", name="当前范围无法打开这条记录")
    expect(page.get_by_label("店铺映射").or_(blocked)).to_be_visible()
    if blocked.is_visible():
        ui.capture(page, f"blocked-{scope}-{mapping}-{action}")
        return False
    check_review(page, mapping, action)
    if scope == "jp" and mapping == "L-US":
        # Both browser history and the in-app return should resume the same editor.
        page.go_back()
        check_copy(page, source)
        page.go_forward()
        check_review(page, mapping, action)
        go(page, "返回原事项")
        check_copy(page, source)
        for store in DRAFTS:
            select(page, store)
            check_copy(page, store)
        ui.capture(page, f"return-{action}")
        go(page, "返回原事项")
        expect(page.get_by_label("店铺范围")).to_have_value("jp")
        page.reload()
        ready(page)
        expect(link(page, "日店商品文案")).to_be_visible()
        expect(page.locator(".items a.task")).to_have_count(0)
        expect(link(page, "美店投诉工单")).to_have_count(0)
    else:
        go(page, "返回原事项")
        if scope == "us":
            expect(page.locator("article .breadcrumb")).to_contain_text("US-103")
    expect(page.get_by_label("店铺范围")).to_have_value(scope)
    return True


def exercise(browser, port, settings, project):
    op = settings["WORKBENCH_DEMO_EASTOP"]
    page = start(browser, port, op)
    before = {m: read(port, op, m) for m in SAVED}
    methods = []
    page.on("request", lambda r: methods.append(r.method) if "/api/demo/" in r.url else None)
    results = []
    for scope, mapping in (("jp", "L-JP"), ("jp", "L-US"), ("us", "L-US")):
        for action in ("核对本站稿", "审定与供货", "查旧单"):
            passed = visit(page, scope, mapping, action)
            step = "核对本站稿→审定与供货" if action == "核对本站稿" else action
            print(scope, mapping, step, "通过" if passed else "受阻", flush=True)
            results.append(passed)
    assert set(methods) == {"GET"}
    for m in SAVED:
        after = read(port, op, m)
        assert all(before[m][k] == after[k] for k in ("draft", "version", "draftVersion"))
    print("两店保存稿和版本未变。导航通过", sum(results), "/", len(results), flush=True)
    assert all(results)


if __name__ == "__main__":
    main(exercise)
