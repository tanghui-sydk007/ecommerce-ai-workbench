"""R1B 完整作品验收（62 项：R1A 46 项回归 + R1B 新增 16 项）与 1,000 内容 / 200 问题规模读取基准。"""

import argparse
from collections import Counter, defaultdict
from hashlib import sha256
import json
import math
from pathlib import Path
import re
import sys
import tempfile
from time import perf_counter
from uuid import UUID, uuid4
from xml.etree import ElementTree
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
PACK = ROOT / "AI运营工作台-验收样例.zip"
TESTS = Path("backend/src/test/java/io/github/aiops/workbench")
R1B_BROWSER = {"F12": "case_corrections.prd54_cold_handoff", "F32": "case_corrections.prd54_cold_handoff"}
STATES = ("通过", "未跑", "受阻", "失败")
J1, J2 = str(UUID(int=0x101)), str(UUID(int=0x102))
OP, CS, SHOP = UUID(int=1), UUID(int=2), UUID(int=9)


def percentile(samples: list[float], p: int = 95) -> float:
    if not samples:
        raise ValueError("samples must not be empty")
    ordered = sorted(samples)
    idx = min(len(ordered) - 1, max(0, math.ceil(len(ordered) * (p / 100.0)) - 1))
    return round(ordered[idx], 1)


def summarize_samples(samples: list[float]) -> dict:
    return {
        "count": len(samples),
        "p50_ms": percentile(samples, 50),
        "p95_ms": percentile(samples, 95),
        "max_ms": round(max(samples), 1),
        "over_2000ms": sum(1 for v in samples if v > 2000.0),
    }


def plan(root: Path = ROOT) -> dict:
    if str(root / "validation") not in sys.path:
        sys.path.insert(0, str(root / "validation"))
    import r1a

    r1a_cases = r1a.plan(root)
    with ZipFile(root / PACK.name) as archive:
        scope = json.loads(archive.read("scope/acceptance.json"))
        r1b_targets = next(p["new_cases"] for p in scope["phases"] if p["id"] == "R1B")
        extra = json.loads(archive.read("inputs/additional-cases.json"))["cases"]
    extra_by_id = {case["id"]: case for case in extra}

    methods = defaultdict(list)
    for source in sorted((root / TESTS).glob("R1b*IT.java")):
        for method, key in re.findall(r"\bvoid ((f\d\d)\w*)\s*\(", source.read_text(encoding="utf-8")):
            methods[key.upper()].append(source.stem + "." + method)
    for key, name in R1B_BROWSER.items():
        if key in methods:
            methods[key].append(name)

    if len(r1b_targets) != len(set(r1b_targets)) or set(methods) != set(r1b_targets):
        raise ValueError("R1B 样例与检查入口不一致 " + str(sorted(set(methods) ^ set(r1b_targets))))

    combined = {}
    for key, info in r1a_cases.items():
        combined[key] = {"phase": "R1A", **info}
    for key in r1b_targets:
        combined[key] = {
            "phase": "R1B",
            "scenario": extra_by_id[key].get("description") or extra_by_id[key]["scenario"],
            "requirements": extra_by_id[key]["requirements"],
            "checks": methods[key],
        }
    return combined


def integration(root: Path) -> dict[str, str]:
    observed = {}
    for pattern in ("TEST-*.R1a*IT.xml", "TEST-*.R1b*IT.xml"):
        for report_file in (root / "backend/target/failsafe-reports").glob(pattern):
            for case in ElementTree.parse(report_file).iter("testcase"):
                method = case.attrib["classname"].split(".")[-1] + "." + case.attrib["name"].partition("(")[0]
                status = "通过"
                if any(case.find(tag) is not None for tag in ("error", "failure", "flakyFailure", "flakyError")):
                    status = "失败"
                elif case.find("skipped") is not None:
                    status = "受阻"
                if method in observed:
                    raise ValueError("重复验收入口 " + method)
                observed[method] = status
    return observed


def report(output: Path, cases: dict, observed: dict[str, str], build: str | None,
           benchmark: dict | None = None) -> bool:
    totals = Counter()
    phase_totals = {"R1A": Counter(), "R1B": Counter()}
    rows = []
    for key, case in cases.items():
        checks = {name: observed.get(name, "未跑") for name in case["checks"]}
        status = max(checks.values(), key=STATES.index)
        totals[status] += 1
        phase_totals[case["phase"]][status] += 1
        rows.append({"id": key, **case, "checks": checks, "status": status})
    receipt = {
        "suite": "R1B",
        "source": "synthetic",
        "jar_sha256": build,
        "evidence_separation": {
            "software_behavior": "合成资料隔离运行（PG18 + Redis + 合包 + Chrome/Playwright）",
            "ai_quality": "未测（真实付费模型 30 题留出集需另行获权与预算后执行）",
            "channel_outcome": "未测（无真实线上渠道写入与真实站点回执）",
            "merchant_value": "仅合成三方案逻辑对照，真实商家返工与经营效果未测",
        },
        "counts": {name: totals[name] for name in STATES},
        "phase_counts": {
            phase: {name: cnt[name] for name in STATES}
            for phase, cnt in phase_totals.items()
        },
        "benchmark": benchmark,
        "cases": rows,
    }
    (output / "results.json").write_text(json.dumps(receipt, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    r1a_n = sum(phase_totals["R1A"].values())
    r1b_n = sum(phase_totals["R1B"].values())
    print(
        f"R1B 合成验收（共 {len(cases)} 项：R1A {r1a_n} + R1B {r1b_n}）",
        "，".join(f"{name} {totals[name]}" for name in STATES),
        output.relative_to(ROOT) if output.is_relative_to(ROOT) else output,
        flush=True,
    )
    return totals["通过"] == len(cases) and bool(cases)


def _psql(project, merchant: str, actor: UUID, statement: str):
    assert project.temporary
    sql = f"""BEGIN;
    SET LOCAL workbench.merchant = '{UUID(merchant)}';
    SET LOCAL workbench.subject = '{actor}';
    {statement}
    COMMIT;"""
    return project.compose(
        "exec", "-T", "postgres", "psql", "-X", "-v", "ON_ERROR_STOP=1",
        "-U", "workbench_migrator", "-d", "workbench", "-c", sql, capture=True,
    )


def run_benchmark(jar: Path, chromium: str | None, env: dict, output: Path) -> dict:
    """Measure 1,000 content items + 200 cases (3 warmup + 30 measured reads per view) and cold handoff."""
    sys.path.insert(0, str(ROOT / "validation"))
    from collaboration import demo, expect, login, services, smoke, sync_playwright, toolchain
    import display_load

    settings = demo.settings()
    users = {key: settings["WORKBENCH_DEMO_" + key] for key in demo.USERS}
    east_tenant = str(UUID(settings["SPRING_FLYWAY_PLACEHOLDERS_EAST"]))
    west_tenant = str(UUID(settings["SPRING_FLYWAY_PLACEHOLDERS_WEST"]))

    with services.local_project(env, temporary=True) as (project, db):
        assert project.temporary
        runtime = env | db | settings
        with smoke.running(jar, toolchain.java(env), runtime) as port:
            # 1. Sync initial 2 JP tickets (J1 owned by CS, J2 owned by OP) and dispatch shared correction.
            demo.request(port, users["EASTCS"], "cases/sync", {})
            demo.request(port, users["EASTOP"], "cases/sync", {})
            corr = demo.request(port, users["EASTCS"], "cases/corrections/dispatch", {
                "requestId": str(uuid4()), "mapping": "L-JP", "slotKey": "image-2",
                "goalKey": "img2-35mm", "expectedValue": "35 mm", "targetRev": "V2",
                "operationRef": "change-1", "changedAt": "2026-12-12T01:00:00Z",
            })
            demo.request(port, users["EASTCS"], f"cases/corrections/cases/{J1}/requirements", {
                "requestId": str(uuid4()), "itemKey": "img-v2", "proofKind": "DISPLAY_CHANGE",
                "required": True, "correctionId": corr["id"],
            })

            # 2. Seed 198 extra cases (total 200) + 1,000 copy_action content versions (EAST, co-resident DB load)
            #    + 1,000 display_record slots on US-203 L-JP (WEST, measured 1,000-slot read endpoint).
            seeded = _psql(project, east_tenant, OP, f"""
                CREATE TEMP TABLE extra ON COMMIT DROP AS
                    SELECT gen_random_uuid() AS id, i::text AS ref FROM generate_series(1,198) i;
                INSERT INTO object_access(merchant_id,subject_id,store_id,workspace,object_id,field_name,operation)
                    SELECT '{east_tenant}','{OP}','{SHOP}','CASE',id,f,op FROM extra CROSS JOIN
                    (VALUES ('SUMMARY','READ'),('SUMMARY','EDIT'),('ORIGINAL','READ')) grants(f,op);
                INSERT INTO object_access(merchant_id,subject_id,store_id,workspace,object_id,field_name,operation)
                    VALUES ('{east_tenant}','{OP}','{SHOP}','CASE','{J1}','ORIGINAL','READ')
                    ON CONFLICT DO NOTHING;
                INSERT INTO assignment(merchant_id,store_id,workspace,object_id,due_at,requires_original)
                    SELECT '{east_tenant}','{SHOP}','CASE',id,now(),true FROM extra;
                INSERT INTO assignment_event(merchant_id,store_id,workspace,object_id,revision,actor_id,operation,reason,request_key)
                    SELECT '{east_tenant}','{SHOP}','CASE',id,1,'{OP}','INITIALIZE','MISSING_PROOF',gen_random_uuid() FROM extra;
                INSERT INTO case_contact(merchant_id,store_id,object_id,source,ticket_key,order_key,messages,revision)
                    SELECT '{east_tenant}','{SHOP}',id,'load','tk-'||ref,'ord-'||ref,1,1 FROM extra;
                INSERT INTO case_order_ref(merchant_id,store_id,object_id,ticket,order_ref,market,source_zone,due_at,
                                            deadline_ref,deadline_observed_at)
                    SELECT '{east_tenant}','{SHOP}',id,'load-'||ref,'ord-'||ref,'JP','Asia/Tokyo',now(),ref,now() FROM extra;
                INSERT INTO case_message_owner(merchant_id,store_id,object_id,source,external_message)
                    SELECT '{east_tenant}','{SHOP}',id,'load',ref FROM extra;
                INSERT INTO case_message(merchant_id,store_id,object_id,source,external_message,source_rev,excerpt,
                        digest,received_at)
                    SELECT '{east_tenant}','{SHOP}',id,'load',ref,1,'合成摘要',ref,now() FROM extra;
                INSERT INTO copy_action(merchant_id,store_id,workspace,object_id,mapping,version,id,actor_id,request_id,
                        parameter_digest,operation,draft_version,draft,report,created_at)
                    SELECT '{east_tenant}','{UUID(int=3)}','PRODUCT','{UUID(int=5)}','L-JP',i,gen_random_uuid(),'{OP}',
                        gen_random_uuid(),sha256(convert_to(i::text,'UTF8')),'SAVE',i,
                        jsonb_build_object('title','合成版本'||i,'feature','合成','spec','测试','condition','合成'),
                        jsonb_build_object('blocked',true,'lines','[]'::jsonb,'ruleVersion','load'),now()
                        FROM generate_series(1,1000) i;
            """)
            assert "INSERT 0 1000" in seeded.stdout
            display_load.seed(project, port, users["WESTOP"], west_tenant)

        # 3. Cold Handoff: restart JAR (close all in-memory state/chat), then second authorized user (EASTOP)
        #    reads and verifies persisted state directly from PostgreSQL + runs 30-iteration benchmarks!
        with smoke.running(jar, toolchain.java(env), runtime) as port:
            # Verify cold handoff: EASTOP sees EASTCS's shared correction, J1's img-v2 requirement, linkedCaseCount=1, and 200 cases.
            handoff_board = demo.request(port, users["EASTOP"], "cases/corrections?comparableOrders=200")
            assert len(handoff_board["cases"]) == 200, f"Expected 200 cases, got {len(handoff_board['cases'])}"
            corr_row = next((c for c in handoff_board["corrections"] if c["id"] == corr["id"]), None)
            assert corr_row is not None, "Shared correction missing after restart"
            assert corr_row["linkedCaseCount"] == 1, f"Expected linkedCaseCount=1, got {corr_row['linkedCaseCount']}"
            j1_row = next((c for c in handoff_board["cases"] if c["caseId"] == J1), None)
            assert j1_row is not None, "J1 case missing after restart"
            assert any(
                r["itemKey"] == "img-v2" and r["correctionId"] == corr["id"]
                for r in j1_row["requirements"]
            ), f"J1 img-v2 requirement did not persist across cold restart: {j1_row['requirements']}"
            cold_handoff_ok = True

            def measure_http(label: str, token: str, path: str, body_fn=None) -> dict:
                for _ in range(3):
                    demo.request(port, token, path, body_fn() if body_fn else None)
                samples = []
                for _ in range(30):
                    t0 = perf_counter()
                    demo.request(port, token, path, body_fn() if body_fn else None)
                    samples.append((perf_counter() - t0) * 1000.0)
                stats = summarize_samples(samples)
                print(f"[Benchmark] {label}: P50={stats['p50_ms']} ms, P95={stats['p95_ms']} ms, max={stats['max_ms']} ms (>2s: {stats['over_2000ms']}/30)", flush=True)
                return stats

            metrics = {
                "cases_inbox_200_http": measure_http("200 问题列表 HTTP", users["EASTOP"], "cases"),
                "cases_detail_200_http": measure_http("200 问题单单详情 HTTP", users["EASTOP"], f"cases/{J1}"),
                "corrections_board_200_http": measure_http("200 问题共享纠正看板 HTTP", users["EASTOP"], "cases/corrections?comparableOrders=200"),
                "display_1000_slots_http": measure_http("1,000 展示位置回读 HTTP", users["WESTCS"], "tasks/US-203/display?mapping=L-JP"),
                "slow_task_accept_http": measure_http(
                    "共享纠正幂等受理 HTTP",
                    users["EASTOP"],
                    "cases/corrections/dispatch",
                    lambda: {
                        "requestId": str(uuid4()), "mapping": "L-JP", "slotKey": "image-2",
                        "goalKey": "img2-35mm", "expectedValue": "35 mm", "targetRev": "V2",
                        "operationRef": "change-1", "changedAt": "2026-12-12T01:00:00Z",
                    },
                ),
            }

            # Browser first-feedback and full-read under 200 cases + 1,000 content versions in real Chromium!
            with sync_playwright() as p:
                launch_kwargs = {"headless": True}
                if chromium:
                    launch_kwargs["executable_path"] = chromium
                browser = p.chromium.launch(**launch_kwargs)
                try:
                    page = login(browser, port, users["EASTOP"], f"cases/{J1}?panel=contacts&from=cases")
                    expect(page.locator(".case-desk")).to_contain_text("JP-J1")
                    panel = page.locator(".correction-panel")
                    expect(panel).to_be_visible()
                    expect(panel).to_contain_text("去重观察订单 200")
                    browser_first, browser_full = [], []
                    for i in range(33):
                        t0 = perf_counter()
                        page.reload(wait_until="domcontentloaded")
                        expect(page.locator(".case-desk h1")).to_be_visible()
                        first_ms = (perf_counter() - t0) * 1000.0
                        expect(page.locator(".correction-panel")).to_contain_text("去重观察订单 200")
                        expect(page.locator(".case-desk")).to_contain_text("JP-J1")
                        full_ms = (perf_counter() - t0) * 1000.0
                        if i >= 3:
                            browser_first.append(first_ms)
                            browser_full.append(full_ms)
                    metrics["browser_200_cases_first_feedback"] = summarize_samples(browser_first)
                    metrics["browser_200_cases_full_read"] = summarize_samples(browser_full)
                    print(
                        f"[Benchmark] Chrome 200 问题页首次反馈: P95={metrics['browser_200_cases_first_feedback']['p95_ms']} ms; "
                        f"完整回读: P95={metrics['browser_200_cases_full_read']['p95_ms']} ms",
                        flush=True,
                    )
                    page.close()
                finally:
                    browser.close()

    summary = {
        "scale": {"content_items": 1000, "cases": 200, "warmup_rounds": 3, "measured_rounds": 30},
        "baseline_note": "首次 R1B 200 问题 + 1,000 内容完整基线（此前尚无 200 问题共享纠正看板基线）；性能判定参考 #2 建议目标（读取 P95 <= 2,000 ms）",
        "cold_handoff_passed": cold_handoff_ok,
        "metrics": metrics,
    }
    (output / "benchmark.json").write_text(json.dumps(summary, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return summary


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--chromium", default=None, help="本机 Chromium 可执行文件（省略时使用 Playwright 内置）")
    parser.add_argument("--plan-only", action="store_true", help="仅离线核对 62 项 R1A+R1B 映射，不启服务")
    parser.add_argument("--benchmark-only", action="store_true", help="复用已有合包，仅运行冷交接与 1,000 内容 / 200 问题基准")
    args = parser.parse_args()
    if not __debug__:
        sys.exit("请勿禁用 Python 断言。")

    cases = plan()
    if args.plan_only:
        print(f"R1B 验收计划核对通过：共 {len(cases)} 项（R1A 46 + R1B 16）。", flush=True)
        return

    sys.path.insert(0, str(ROOT / "validation"))
    from collaboration import dev, toolchain

    env = toolchain.environment()
    toolchain.check(env, docker=True, runtime_only=args.benchmark_only)
    parent = ROOT / ".local/validation"
    parent.mkdir(parents=True, exist_ok=True)
    output = Path(tempfile.mkdtemp(prefix="r1b-", dir=parent))

    if args.benchmark_only:
        jar = ROOT / dev.JAR
        dev.check_jar(jar)
        summary = run_benchmark(jar, args.chromium, env, output)
        print("R1B 基准结果保存至", (output / "benchmark.json").relative_to(ROOT), flush=True)
        return

    import case_corrections
    import r1a_browser

    observed: dict[str, str] = {}
    build = None
    benchmark = None
    with tempfile.TemporaryDirectory(prefix="verify-", dir=output) as tmp:
        root = Path(tmp)
        try:
            jar = dev.verify(root, env)
            build = sha256(jar.read_bytes()).hexdigest()
            r1a_browser.run(jar, args.chromium, output, observed)
            # Pre-mark failure before executing real PRD 5.4 E2E + cold handoff benchmark (mirrors r1a_browser.run).
            observed["case_corrections.prd54_cold_handoff"] = "失败"
            case_corrections.run(jar, args.chromium, env)
            benchmark = run_benchmark(jar, args.chromium, env, output)
            if benchmark.get("cold_handoff_passed"):
                observed["case_corrections.prd54_cold_handoff"] = "通过"
        finally:
            observed.update(integration(root))
            passed = report(output, cases, observed, build, benchmark)
    if not passed:
        sys.exit("R1B 仍有未通过的验收项，请对照本轮 results.json。")


if __name__ == "__main__":
    main()
