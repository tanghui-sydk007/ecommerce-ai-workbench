"""Require real offline trial checks on both viewports and a known wrong price."""
from pathlib import Path
import sys
import tempfile
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[1]
INPUTS = ("review/trial-cost.html", "validation/trial_cost.py")
WRONG_PRICE = """<!doctype html><meta charset="utf-8">
<button id="product">商品</button><div id="planA"><span class="price">¥3.48 /项</span></div>"""


def require_inputs(root):
    for name in INPUTS:
        path = root / name
        if not path.is_file() or not path.stat().st_size:
            raise ValueError(f"Missing or empty trial input {name}")


def verify(suite):
    """Observe the actual check(page) calls. Console messages are not evidence."""
    checked = set()
    original = suite.check
    with tempfile.TemporaryDirectory() as folder:
        control = Path(folder, "wrong-price.html")
        control.write_text(WRONG_PRICE, encoding="utf-8")

        def observed(page):
            width = page.viewport_size["width"]
            if page.evaluate("navigator.onLine"):
                raise RuntimeError("Trial page is online")
            original(page)
            # A no-op or an unrelated assertion must not pass the negative control.
            page.goto("about:blank")
            with patch.object(suite, "PAGE", control):
                try:
                    original(page)
                except AssertionError as error:
                    if error.args != (("#planA .price", "¥2.52", "¥3.48 /项"),):
                        raise
                else:
                    raise RuntimeError("Trial check accepted an incorrect price")
            checked.add(width)

        with patch.object(suite, "check", observed):
            suite.main()
    if checked != {1280, 390}:
        raise RuntimeError(f"Missing trial checks, observed widths {sorted(checked)}")


if __name__ == "__main__":
    require_inputs(ROOT)
    sys.path.insert(0, str(ROOT / "validation"))
    try:
        import trial_cost
        verify(trial_cost)
    except SystemExit as error:
        raise RuntimeError("Trial script exited before verification completed") from error
