"""商品专项。用临时服务、成品 JAR 和真实浏览器检查合成资料。"""

import argparse
from pathlib import Path
import sys
import tempfile
from time import perf_counter
from uuid import uuid4

sys.path.insert(0, str(Path(__file__).resolve().parent))
import collaboration as ui
from collaboration import ROOT, button, demo, dev, expect, login, services, smoke, sync_playwright, toolchain

HEADER = "record,sku,variant,lot,attribute,value,unit,level,qualifiers"
ROWS = [
    "guide,CABLE-01,B,LOT-1,厚度,3.5,cm,商品,上限",
    "manual,CABLE-01,B,LOT-1,厚度,35,mm,商品,上限",
    "supplier,CABLE-01,B,LOT-1,厚度,36,mm,商品,上限",
    "guide,CABLE-01,B,LOT-1,厚度,3.5,cm,商品,上限",
    "next,CABLE-01,B,LOT-2,厚度,15.5–32,mm,商品,含两端",
    "color,,,LOT-1,颜色,黑色,,商品,颜色",
    "pack,REFILL-01,盒装,旧包装,数量,4,枚,每盒,单盒",
    "bad,CABLE-01,B,LOT-2,厚度,,mm,商品,上限",
]
IMPORTS = "tasks/US-103/imports"


def submit(page, title):
    before = perf_counter()
    with page.expect_response("**/api/demo/" + IMPORTS) as result:
        button(page, title).click()
    assert result.value.ok, result.value.status
    expect(page.locator(".reading pre")).to_be_visible()
    print(f"{title}至行明细 {(perf_counter()-before)*1000:.0f}ms", flush=True)
    return result.value.json()


def upload(page, rows):
    content = "\n".join([HEADER, *rows])
    page.get_by_label("选择文件").set_input_files(
        dict(name="guides.csv", mimeType="text/csv", buffer=content.encode("utf-8-sig")))
    expect(page.get_by_label("资料内容")).to_have_value(content)
    return submit(page, "确认导入")


def check_imports(browser, port, users):
    page = login(browser, port, users["EASTOP"], "goods/US-103")
    page.get_by_text("商品资料核对", exact=True).click()
    state = upload(page, ROWS)
    for title in ("全部 8", "有效 5", "待匹配 1", "重复 1", "失败 1"):
        expect(button(page, title)).to_be_visible()
    expect(page.locator(".reading")).to_contain_text("冲突待核")
    ui.capture(page, "01-conflict")
    assert len(state["candidates"]) == 5
    for candidate in state["candidates"]:
        line = candidate["line"]
        button(page, "当前候选 5").click()
        page.locator(f'.lines [data-line="{line}"]').click()
        button(page, "定位原行").click()
        assert page.locator(".reading pre").text_content() == ROWS[line-2] == candidate["raw"]
        expect(page.locator(".proof")).to_contain_text(f"来源 v1 · 依据修订 {candidate['evidenceRevision']}")
    button(page, "导入资料").click()
    repeated = upload(page, ROWS)
    assert repeated["candidates"] == state["candidates"]
    expect(button(page, "重复 8")).to_be_visible()
    page.locator('.lines [data-line="9"]').click()
    button(page, "查看重复来源").click()
    button(page, "补交此行").click()
    page.get_by_label("原始值").fill("32")
    corrected = submit(page, "确认补交")
    assert len(corrected["candidates"]) == 6
    expect(page.locator(".proof")).to_contain_text("来源 v2")
    ui.capture(page, "02-repaired")
    button(page, "查看上一修订").click()
    assert page.locator(".reading pre").text_content() == ROWS[-1]
    page.close()
    assert demo.request(port, users["EASTCS"], IMPORTS) == corrected
    demo.request(port, users["WESTOP"], IMPORTS, expected=403)
    print("8 行合成资料，重复生效 0，5 个候选原文及修订错位 0，补交与同事回读通过。", flush=True)


def check_limit(port, users):
    # A separate shop. Run after the short scenario so cold startup is measured separately.
    token, path = users["WESTOP"], "tasks/US-203/imports"
    rows = [f"row-{i},CABLE-01,B,LOT-1,thickness,3.5,cm,product,上限" for i in range(200)]
    for version, outcome in enumerate(("VALID", "DUPLICATE")):
        body = dict(version=version, requestId=str(uuid4()), fileName="references.csv", format="CSV",
                    retryOf=None, content="\n".join([HEADER, *rows]))
        start = perf_counter()
        result = demo.request(port, token, path, body)
        elapsed = perf_counter() - start
        current = result["batches"][0]["rows"]
        assert len(result["candidates"]) == len(rows)
        assert [r["raw"] for r in current] == rows
        assert all(r["outcome"] == outcome for r in current)
        print(f"200 条 {outcome}，本机 HTTP 请求及读取 {elapsed*1000:.0f}ms。", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--chromium", help="本机 Chromium 可执行文件")
    parser.add_argument("--bulk", action="store_true", help="在第二商家复查单批上限和整批重传")
    args = parser.parse_args()
    if not __debug__:
        sys.exit("请勿禁用 Python 断言。")
    env = toolchain.environment()
    jar = ROOT / dev.JAR
    dev.check_jar(jar)
    toolchain.check(env, docker=True, runtime_only=True)
    settings = demo.settings()
    users = {key: settings["WORKBENCH_DEMO_" + key] for key in demo.USERS}
    target = ROOT / ".local/validation"
    target.mkdir(parents=True, exist_ok=True)
    ui.OUT = Path(tempfile.mkdtemp(prefix="products-", dir=target))
    with services.local_project(env, temporary=True) as (project, db), sync_playwright() as pw:
        assert project.temporary
        with smoke.running(jar, toolchain.java(env), env | db | settings) as port:
            browser = pw.chromium.launch(executable_path=args.chromium, headless=True)
            try:
                print("Chromium", browser.version, flush=True)
                check_imports(browser, port, users)
                if args.bulk:
                    check_limit(port, users)
                ui.revoke(project, settings["SPRING_FLYWAY_PLACEHOLDERS_EAST"], "EASTOP", "goods", partial=True)
                demo.request(port, users["EASTOP"], IMPORTS, expected=403)
            finally:
                browser.close()
    print("商品专项通过，截图位于", ui.OUT.relative_to(ROOT))


if __name__ == "__main__":
    main()
