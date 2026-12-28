"""合成数据专项。商品导入期间，首页和美店工单能读到一致的当前供货。"""
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parent))
import us_cases as us
from product_session import button, demo, login, main
from products import HEADER, IMPORTS


def exercise(browser, port, settings, project):
    op, cs = (settings["WORKBENCH_DEMO_" + role] for role in ("EASTOP", "EASTCS"))
    us.supply_fixture(port, op)
    demo.request(port, cs, us.CASES + "/sync", {})
    supply = demo.request(port, op)["usSupply"]
    cases = us.read(port, cs)
    assert supply["lot"] == "LOT-2" and supply["expected"] == "32 mm"
    assert set(cases) == {"U1", "U2"} and all(r["supply"] == supply for r in cases.values())

    page = login(browser, port, op, "goods/US-103?panel=imports")
    button(page, "导入资料").click()
    rows = [f"new-{i},CABLE-01,B,B{i},厚度,35,mm,商品,上限" for i in range(200)]
    page.get_by_label("选择文件").set_input_files(dict(
        name="supply.csv", mimeType="text/csv", buffer="\n".join([HEADER, *rows]).encode()))
    path = "**/api/demo/" + IMPORTS
    with ThreadPoolExecutor(max_workers=2) as pool:
        with page.expect_response(path) as submitted:
            with page.expect_request(path):
                button(page, "确认导入").click()
            home = pool.submit(demo.request, port, op)
            inbox = pool.submit(us.read, port, cs)
        assert submitted.value.ok and len(submitted.value.json()["batches"][0]["rows"]) == len(rows)
        for name, future in (("首页", home), ("工单", inbox)):
            print(name, future.exception() or "读取成功", flush=True)
        assert home.result()["usSupply"] == supply
        assert inbox.result() == cases
    assert demo.request(port, op)["usSupply"] == supply and us.read(port, cs) == cases
    print("导入前后两单与实际供货未变。")


if __name__ == "__main__":
    main(exercise)
