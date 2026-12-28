"""离线试用成本对照。需要 Python Playwright 和 Chromium，无需工作台服务。"""
import argparse
from pathlib import Path

from playwright.sync_api import sync_playwright

PAGE = Path(__file__).resolve().parents[1] / "review" / "trial-cost.html"


def check(page):
    def fill(**fields):
        for key, value in fields.items():
            page.locator("#" + key).fill(str(value))

    def read(selector, expected):
        actual = page.locator(selector).inner_text()
        assert expected in actual, (selector, expected, actual)

    def fits():
        assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")

    source = PAGE.read_text(encoding="utf-8")
    page.set_content(source)
    fits()
    for scene, prices in (("product", ["2.52", "2.41", "2.05"]),
                          ("service", ["8.00", "6.00", "5.00"])):
        page.locator("#" + scene).click()
        for code, price in zip("ABC", prices):
            read("#plan" + code + " .price", "¥" + price)
        page.locator("#planA").click()
        fits()

    # Four complaints, each with an independent promise and closure check.
    # No verified successes yet does not mean the unanswered cases failed.
    fill(total=8, hourly=72)
    for code, passed, first, second, minutes, wait, calls, pending, price in (
        ("A", 0, 1, 1, 10, 50, 0, 6, "已投入 ¥12.00"),
        ("B", 5, 1, 0, 15, 40, 7, 2, "¥5.00 /项"),
        ("C", 8, 0, 0, 20, 30, 0, 0, "¥3.00 /项"),
    ):
        page.locator("#plan" + code).click()
        fill(passed=passed, first=first, second=second, minutes=minutes, wait=wait,
             subscription=0, calls=calls, redo=0, upkeep=0)
        read("#plan" + code, f"待核 {pending}")
        read("#plan" + code + " .price", price)
        if not passed:
            read("#detail", "待核 6")
            assert "失败" not in page.locator("#planA").inner_text()
            assert "/项" not in page.locator("#detail").inner_text()
            fill(passed=1)
            read("#planA", "待核 5")
            read("#planA .price", "¥12.00 /项")

    page.locator("#product").click()
    # A new position has no evidence. Expanding the scope cannot create a pass.
    fill(total=25)
    read("#planA", "通过 21")
    read("#planA", "待核 2")
    read("#planA .price", "¥2.52")
    read("#planB", "待核 3")
    read("#planC", "待核 2")
    fill(passed=22)
    read("#planA", "通过 22")
    read("#planA", "待核 1")
    read("#planA .price", "¥2.41")
    fill(total=3, passed=2, first=0, second=0, hourly=60, minutes=30,
         wait=40, subscription=10, calls=20, redo=15, upkeep=25)
    read("#planA", "通过 2")
    read("#planA", "待核 1")
    read("#planA .price", "¥50.00")
    read("#detail", "¥100.00")
    fill(wait=600)
    read("#planA .price", "¥50.00")
    fill(passed=0, first=2)
    read("#planA", "已投入 ¥100.00")
    read("#planA", "待核 1")
    fill(first=3)
    read("#planA", "失败成本")
    read("#planA", "¥100.00")
    assert "/项" not in page.locator("#planA").inner_text()
    fill(second=2)
    read("#planA", "超出")
    assert "¥" not in page.locator("#planA").inner_text()
    fill(second=0, first=0)
    for key, bad in (("minutes", "-1"), ("passed", "0.5"), ("calls", "1.234"),
                     ("calls", "1e2"), ("calls", ""), ("total", "0"), ("wait", "9999999999")):
        field = page.locator("#" + key)
        old = field.input_value()
        field.fill(bad)
        assert field.get_attribute("aria-invalid") == "true", (key, bad)
        assert "¥" not in page.locator("#planA").inner_text()
        field.fill(old)
    fill(total=2, passed=2, hourly="0.30", minutes=1, subscription=0, calls=0, redo=0, upkeep=0)
    read("#detail", "¥0.01")
    read("#planA .price", "¥0.01")
    fill(hourly=0)
    read("#planA .price", "¥0.00")
    page.locator("#service").click()
    read("#planA .price", "¥12.00")
    read("#planC .price", "¥3.00")
    page.locator("#product").click()
    read("#planA .price", "¥0.00")
    page.once("dialog", lambda d: d.dismiss())
    page.locator("#clear").click()
    read("#planA .price", "¥0.00")
    page.once("dialog", lambda d: d.accept())
    page.locator("#clear").click()
    assert not page.locator("#total").input_value()
    assert "¥" not in page.locator("#comparison").inner_text()
    page.locator("#sample").click()
    read("#planA .price", "¥2.52")
    page.locator("#planB").focus()
    page.keyboard.press("Enter")
    assert page.locator("#planB").get_attribute("aria-pressed") == "true"
    fill(minutes=99)
    page.goto("about:blank")
    page.set_content(source)
    read("#planB .price", "¥2.41")
    fits()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium", help="系统 Chromium 可执行文件")
    args = parser.parse_args()
    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=args.chromium)
        for width in (1280, 390):
            page = browser.new_page(viewport={"width": width, "height": 920}, offline=True)
            errors = []
            page.on("pageerror", lambda error: errors.append(str(error)))
            page.on("request", lambda req: errors.append(req.url))
            check(page)
            assert not errors, errors
            page.close()
            print(f"{width}px 离线核对通过")
        browser.close()


if __name__ == "__main__":
    main()
