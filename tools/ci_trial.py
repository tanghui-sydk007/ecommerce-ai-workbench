"""Require real offline trial checks on both viewports and a known wrong price."""
from pathlib import Path
import sys
import tempfile
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[1]
INPUTS = ("review/trial-cost.html", "validation/trial_cost.py")
WRONG_PRICE = """<!doctype html><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<button id="product">商品</button><div id="planA"><span class="price">¥3.48 /项</span></div>"""


def require_inputs(root):
    for name in INPUTS:
        path = root / name
        if not path.is_file() or not path.stat().st_size:
            raise ValueError(f"Missing or empty trial input {name}")


def _rejects_wrong_price(check, page):
    try:
        check(page)
    except AssertionError as error:
        if error.args != (("#planA .price", "¥2.52", "¥3.48 /项"),):
            raise
        return True
    return False


def verify(suite=None):
    """Count a width only after both offline price checks have completed."""
    from playwright.sync_api import BrowserContext, Page

    checked = set()
    # A full retry clears an unfinished width, never a contract violation.
    pending = set()
    active = None
    width = None
    violation = None
    resize = Page.set_viewport_size
    set_offline = BrowserContext.set_offline

    def require(actual_width, online=False):
        nonlocal violation
        if actual_width != width:
            violation = f"Trial viewport changed from {width} to {actual_width}"
        elif online:
            violation = "Trial page is online"
        else:
            return
        raise RuntimeError(violation)

    # Saved methods consult the current check at call time.
    def guard_resize(page, viewport_size):
        if page is active:
            require(viewport_size["width"])
        return resize(page, viewport_size)

    def guard_offline(context, offline):
        if active is not None and context is active.context:
            require(width, not offline)
        return set_offline(context, offline)

    def check_state(*, allow_closed=False):
        if violation:  # A caught setter error still invalidates the run.
            raise RuntimeError(violation)
        if not (allow_closed and active.is_closed()):
            require(active.viewport_size["width"], active.evaluate("navigator.onLine"))

    def observed(page):
        nonlocal active, width, violation
        width = page.viewport_size["width"]
        pending.add(width)
        active = page
        try:
            check_state()
            result = original(page)
            check_state()
            page.goto("about:blank")
            check_state()
            with patch.object(suite, "PAGE", control):
                if not _rejects_wrong_price(original, page):
                    violation = "Trial check accepted an incorrect price"
                    raise RuntimeError(violation)
            # The suite may close the page while re-raising the expected assertion.
            check_state(allow_closed=True)
            checked.add(width)
            pending.remove(width)
            return result
        except AssertionError:
            violation = "Trial price assertion failed"
            raise
        finally:
            active = None

    # Install once before trial_cost or its helpers can save the class methods.
    with (
        patch.object(Page, "set_viewport_size", guard_resize),
        patch.object(BrowserContext, "set_offline", guard_offline),
        patch.object(sys, "path", sys.path.copy()),
        tempfile.TemporaryDirectory() as folder,
    ):
        if suite is None:
            sys.path.insert(0, str(ROOT / "validation"))
            try:
                import trial_cost as suite
            except SystemExit as error:
                raise RuntimeError("Trial script exited before verification completed") from error
        original = suite.check
        control = Path(folder, "wrong-price.html")
        control.write_text(WRONG_PRICE, encoding="utf-8")
        with patch.object(suite, "check", observed):
            try:
                status = suite.main()
            except SystemExit as exit_signal:
                status = exit_signal.code
    # Match the exit semantics of sys.exit(main()) without skipping the checks.
    if status is not None and not (isinstance(status, int) and status == 0):
        raise RuntimeError(f"Trial script failed with status {status!r}")
    if violation or pending:
        reason = violation or f"unfinished widths {sorted(pending)}"
        raise RuntimeError(f"Trial script did not complete all checks: {reason}")
    if not {1280, 390}.issubset(checked):
        raise RuntimeError(f"Missing trial checks, observed widths {sorted(checked)}")


if __name__ == "__main__":
    require_inputs(ROOT)
    verify()
