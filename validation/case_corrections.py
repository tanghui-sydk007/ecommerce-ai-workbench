"""#16 PRD 5.4 共享纠正、分别结案与双反证单次重开（隔离运行态 + 真实浏览器验收）。"""

import argparse
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import socket
import sys
from time import perf_counter
from uuid import uuid4

sys.path.insert(0, str(Path(__file__).resolve().parent))
from collaboration import ROOT, demo, dev, expect, login, services, smoke, sync_playwright, toolchain

CASE_1 = "00000000-0000-0000-0000-000000000101"
CASE_2 = "00000000-0000-0000-0000-000000000102"


def free_port() -> int:
    with socket.socket() as s:
        s.bind((dev.HOST, 0))
        return s.getsockname()[1]


def start_app(jar, runtime, port):
    return dev.child([toolchain.java(runtime), "-jar", str(jar)], runtime, ROOT)


def run(jar: Path, chromium: str | None, env: dict) -> None:
    """Execute full PRD 5.4 isolated runtime + Chrome/Playwright E2E acceptance."""
    dev.check_jar(jar, cwd=ROOT)
    settings = demo.settings()
    op_token = settings["WORKBENCH_DEMO_EASTOP"]
    cs_token = settings["WORKBENCH_DEMO_EASTCS"]
    west_token = settings["WORKBENCH_DEMO_WESTOP"]

    with services.local_project(env, temporary=True) as (project, db):
        assert project.temporary
        port = free_port()
        runtime = env | db | settings | {"SERVER_ADDRESS": dev.HOST, "SERVER_PORT": str(port)}
        with start_app(jar, runtime, port) as app:
            smoke._wait_for_readiness(app, port)
            # 1. Sync JP tickets (Case 1 owned by CS, Case 2 owned by OP)
            demo.request(port, cs_token, "cases/sync", {})
            demo.request(port, op_token, "cases/sync", {})

            # 2. Concurrent dispatch from OP & CS -> must converge onto ONE shared correction
            t0 = perf_counter()
            payload = {
                "mapping": "L-JP",
                "slotKey": "image-2",
                "goalKey": "img2-35mm",
                "expectedValue": "35 mm",
                "targetRev": "V2",
                "operationRef": "change-1",
                "changedAt": "2026-12-12T01:00:00Z",
            }
            with ThreadPoolExecutor(max_workers=2) as pool:
                f1 = pool.submit(demo.request, port, cs_token, "cases/corrections/dispatch", payload | {"requestId": str(uuid4())})
                f2 = pool.submit(demo.request, port, op_token, "cases/corrections/dispatch", payload | {"requestId": str(uuid4())})
                c1, c2 = f1.result(), f2.result()
            dispatch_ms = (perf_counter() - t0) * 1000.0
            assert c1["id"] == c2["id"], "Concurrent dispatch created duplicate corrections"
            corr_id = c1["id"]
            print(f"Concurrent dispatch (HTTP 2 threads): {dispatch_ms:.1f} ms, duplicate=0, id={corr_id}", flush=True)

            # 2b. Cross-merchant WESTOP sees zero EAST data and gets 403 when targeting EAST's correction or case
            try:
                west_board = demo.request(port, west_token, "cases/corrections")
                assert west_board["corrections"] == [] and west_board["cases"] == [], "Cross-merchant data leak!"
            except RuntimeError as err:
                assert "403" in str(err), f"Unexpected error for WESTOP board: {err}"
            for bad_path, bad_body in [
                (f"cases/corrections/{corr_id}/close", {"requestId": str(uuid4()), "result": "RESOLVED", "reason": "cross"}),
                (f"cases/corrections/cases/{CASE_1}/close", {"requestId": str(uuid4()), "result": "RESOLVED", "reason": "cross"}),
            ]:
                try:
                    demo.request(port, west_token, bad_path, bad_body)
                except RuntimeError as err:
                    assert "403" in str(err), f"Expected 403 for cross-merchant {bad_path}, got {err}"
                else:
                    raise AssertionError(f"Cross-merchant WESTOP was allowed to call {bad_path}!")

            # 2c. Non-owner EASTOP cannot mutate Case 1 (owned by EASTCS) -> 403
            try:
                demo.request(port, op_token, f"cases/corrections/cases/{CASE_1}/requirements", {
                    "requestId": str(uuid4()), "itemKey": "hijack", "proofKind": "COMMUNICATION",
                    "required": True, "correctionId": None,
                })
            except RuntimeError as err:
                assert "403" in str(err), f"Expected 403 for non-owner EASTOP on CASE_1, got {err}"
            else:
                raise AssertionError("Non-owner EASTOP was allowed to mutate CASE_1!")

            # 3. Attach per-case requirements on Case 1 (CS) and Case 2 (OP)
            for item_key, kind, cid in [
                ("comm", "COMMUNICATION", None),
                ("img-v2", "DISPLAY_CHANGE", corr_id),
                ("submit", "SUBMISSION", corr_id),
            ]:
                demo.request(port, cs_token, f"cases/corrections/cases/{CASE_1}/requirements", {
                    "requestId": str(uuid4()), "itemKey": item_key, "proofKind": kind,
                    "required": True, "correctionId": cid,
                })
            case2_view = demo.request(port, op_token, f"cases/corrections/cases/{CASE_2}/requirements", {
                "requestId": str(uuid4()), "itemKey": "img-curr", "proofKind": "DISPLAY_CURRENT",
                "required": True, "correctionId": corr_id,
            })
            case2_img_req = next(r["requirementId"] for r in case2_view["requirements"] if r["itemKey"] == "img-curr")

            # 4. End Case 1 customer communication while image is unverified -> Case 1 cannot close RESOLVED (409)
            d1 = demo.request(port, cs_token, f"cases/{CASE_1}")
            demo.request(port, cs_token, f"cases/{CASE_1}", {
                "requestId": str(uuid4()), "version": d1["version"], "assignment": d1["assignment"], "kind": "END",
            })
            try:
                demo.request(port, cs_token, f"cases/corrections/cases/{CASE_1}/close", {
                    "requestId": str(uuid4()), "result": "RESOLVED", "reason": "尝试提前结案",
                })
            except RuntimeError as err:
                assert "409" in str(err), f"Expected 409 on unverified close, got {err}"
            else:
                raise AssertionError("Case 1 closed despite unverified image!")

            # 5. Case 2 confirmed MISSHIP -> exclude image req, verify MISSHIP, close Case 2 (shared correction stays!)
            demo.request(port, op_token, f"cases/corrections/cases/{CASE_2}/requirements/{case2_img_req}/exclude", {
                "requestId": str(uuid4()), "reason": "第二单证实错发，解除错图关联",
            })
            c2_mis = demo.request(port, op_token, f"cases/corrections/cases/{CASE_2}/requirements", {
                "requestId": str(uuid4()), "itemKey": "misship", "proofKind": "MISSHIP",
                "required": True, "correctionId": None,
            })
            misship_id = next(r["requirementId"] for r in c2_mis["requirements"] if r["itemKey"] == "misship")
            demo.request(port, op_token, f"cases/corrections/cases/{CASE_2}/requirements/{misship_id}/verify-misship", {
                "requestId": str(uuid4()), "note": "已核实仓库错发凭证 #SHIP-2",
            })
            c2_closed = demo.request(port, op_token, f"cases/corrections/cases/{CASE_2}/close", {
                "requestId": str(uuid4()), "result": "RESOLVED", "reason": "错发处理已核实结案",
            })
            assert c2_closed["closed"] is True

            # 6. 10:00 ACCEPTED receipt + 11:00 clear 35 mm observation -> explicit human close of correction & Case 1
            demo.request(port, op_token, f"cases/corrections/{corr_id}/evidence", {
                "requestId": str(uuid4()), "kind": "ACCEPTED", "source": "jp-channel", "eventKey": "acc-10",
                "sourceRev": "1", "observedValue": None, "observedRev": "V2", "operationRef": "change-1",
                "coverage": "CLEAR", "evidenceRef": "receipt/acc-10",
                "observedAt": "2026-12-12T01:00:00Z", "receivedAt": "2026-12-12T01:00:20Z",
            })
            demo.request(port, op_token, f"cases/corrections/{corr_id}/evidence", {
                "requestId": str(uuid4()), "kind": "OBSERVATION", "source": "manual-qa", "eventKey": "obs-11",
                "sourceRev": "1", "observedValue": "35 mm", "observedRev": "V2", "operationRef": "change-1",
                "coverage": "CLEAR", "evidenceRef": "shot/obs-11.png",
                "observedAt": "2026-12-12T02:00:00Z", "receivedAt": "2026-12-12T02:00:10Z",
            })
            demo.request(port, op_token, f"cases/corrections/{corr_id}/close", {
                "requestId": str(uuid4()), "result": "RESOLVED", "reason": "11时核实图二已更新为35 mm",
            })
            c1_closed = demo.request(port, cs_token, f"cases/corrections/cases/{CASE_1}/close", {
                "requestId": str(uuid4()), "result": "RESOLVED", "reason": "沟通、受理与改图全部核实",
            })
            assert c1_closed["closed"] is True and c1_closed["reopenCount"] == 0

            # 7. 11:05 late 09:00 screenshot (45 mm) -> history only, zero reopen!
            after_late = demo.request(port, op_token, f"cases/corrections/{corr_id}/evidence", {
                "requestId": str(uuid4()), "kind": "OBSERVATION", "source": "manual-qa", "eventKey": "obs-09-late",
                "sourceRev": "1", "observedValue": "45 mm", "observedRev": "V1", "operationRef": None,
                "coverage": "CLEAR", "evidenceRef": "shot/obs-09.png",
                "observedAt": "2026-12-12T00:00:00Z", "receivedAt": "2026-12-12T02:05:00Z",
            })
            assert after_late["closed"] is True and after_late["reopenCount"] == 0

            # 8. 12:00 credible regression (45 mm) imported TWICE -> reopens EXACTLY ONCE; Case 2 stays CLOSED!
            for idx, (ev_key, obs_at, rcv_at) in enumerate([
                ("obs-12-a", "2026-12-12T03:00:00Z", "2026-12-12T03:00:10Z"),
                ("obs-12-b", "2026-12-12T03:05:00Z", "2026-12-12T03:05:10Z"),
            ], start=1):
                res = demo.request(port, op_token, f"cases/corrections/{corr_id}/evidence", {
                    "requestId": str(uuid4()), "kind": "OBSERVATION", "source": "manual-qa", "eventKey": ev_key,
                    "sourceRev": "1", "observedValue": "45 mm", "observedRev": "V2", "operationRef": "change-1",
                    "coverage": "CLEAR", "evidenceRef": f"shot/{ev_key}.png",
                    "observedAt": obs_at, "receivedAt": rcv_at,
                })
                assert res["closed"] is False and res["reopenCount"] == 1, f"Reopen #{idx} count mismatch: {res['reopenCount']}"

        # 9. Restart JAR and verify persisted state & UI in real Chrome/Playwright browser!
        with start_app(jar, runtime, port) as restarted:
            smoke._wait_for_readiness(restarted, port)
            cs_board = demo.request(port, cs_token, "cases/corrections?comparableOrders=100")
            op_board = demo.request(port, op_token, "cases/corrections?comparableOrders=100")
            c1_row = next(c for c in cs_board["cases"] if c["caseId"] == CASE_1)
            c2_row = next(c for c in op_board["cases"] if c["caseId"] == CASE_2)
            assert c1_row["closed"] is False and c1_row["reopenCount"] == 1 and c1_row["communicationEnded"] is True
            assert c2_row["closed"] is True and c2_row["reopenCount"] == 0
            # Strict ORIGINAL READ scoping: EASTCS sees only CASE_1, EASTOP sees only CASE_2.
            # Yet EASTOP's 12:00 regression STILL reopened CASE_1 via SECURITY DEFINER without leaking CASE_1 to EASTOP!
            assert [c["caseId"] for c in cs_board["cases"]] == [CASE_1]
            assert [c["caseId"] for c in op_board["cases"]] == [CASE_2]
            assert cs_board["feedbackRate"]["observedOrders"] == 1
            assert float(cs_board["feedbackRate"]["ratePercent"]) == 1.0
            assert op_board["feedbackRate"]["observedOrders"] == 1
            assert float(op_board["feedbackRate"]["ratePercent"]) == 1.0

            with sync_playwright() as p:
                launch_kwargs = {"headless": True}
                if chromium:
                    launch_kwargs["executable_path"] = chromium
                browser = p.chromium.launch(**launch_kwargs)
                try:
                    # Verify individual case route loads BOTH CaseDetail AND CorrectionPanel without abort race.
                    page = login(browser, port, cs_token, f"cases/{CASE_1}?panel=contacts&from=cases")
                    expect(page.locator(".case-desk")).to_contain_text("JP-J1")
                    expect(page.locator(".case-desk")).to_contain_text("天板は40 mmです。")
                    panel = page.locator(".correction-panel")
                    expect(panel).to_be_visible()
                    expect(panel).to_contain_text("分母未知（仅报去重订单数）")
                    expect(panel).to_contain_text("重开 1 次")
                    expect(panel).to_contain_text("[仅历史]")
                    # Invalid denominator (0) shows inline validation without signing out.
                    panel.locator("input[type=number]").fill("0")
                    panel.get_by_role("button", name="刷新核验看板").click()
                    expect(panel).to_contain_text("不小于已观察订单数")
                    # Valid denominator computes 1.00% for EASTCS (1 authorized observed order / 100).
                    panel.locator("input[type=number]").fill("100")
                    panel.get_by_role("button", name="刷新核验看板").click()
                    expect(panel).to_contain_text("1.00%")
                    page.close()

                    # Login as EASTOP: verify CASE_2 stayed closed (MISSHIP) and CaseDetail + CorrectionPanel load cleanly.
                    op_page = login(browser, port, op_token, f"cases/{CASE_2}?panel=contacts&from=cases")
                    expect(op_page.locator(".case-desk")).to_contain_text("JP-J2")
                    op_panel = op_page.locator(".correction-panel")
                    expect(op_panel).to_be_visible()
                    expect(op_panel).to_contain_text("已解决")
                    op_panel.locator("input[type=number]").fill("100")
                    op_panel.get_by_role("button", name="刷新核验看板").click()
                    expect(op_panel).to_contain_text("1.00%")
                    op_page.close()
                finally:
                    browser.close()
    print("PRD 5.4 isolated runtime + Chrome/Playwright E2E acceptance PASSED (duplicate=0, wrong_close=0, missed_reopen=0, reopen_count=1).", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--chromium", default=None)
    args = parser.parse_args()
    env = toolchain.environment()
    jar = ROOT / dev.JAR
    toolchain.check(env, docker=True, runtime_only=True)
    run(jar, args.chromium, env)


if __name__ == "__main__":
    main()
