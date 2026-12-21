"""按验收包范围关联本次 Failsafe 和浏览器实测。只保存合成场景的摘要。"""

import argparse
from collections import Counter, defaultdict
from hashlib import sha256
import json
from pathlib import Path
import re
import sys
import tempfile
from xml.etree import ElementTree
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
PACK = ROOT / "AI运营工作台-验收样例.zip"
TESTS = Path("backend/src/test/java/io/github/aiops/workbench")
BROWSER = {"E18": "revoked_shop", "E26": "review_after_restart"}
STATES = ("通过", "未跑", "受阻", "失败")


def plan(root=ROOT):
    with ZipFile(root / PACK.name) as archive:
        scope = json.loads(archive.read("scope/acceptance.json"))
        targets = next(p["new_cases"] for p in scope["phases"] if p["id"] == "R1A")
        inputs = json.loads(archive.read("inputs/cases.json"))
        extra = json.loads(archive.read("inputs/additional-cases.json"))["cases"]
    cases = {case["id"]: case for case in inputs + extra}
    required = {key: group["requirements"] for group in scope["E_requirements"] for key in group["cases"]}
    methods = defaultdict(list)
    for source in sorted((root / TESTS).glob("R1a*IT.java")):
        for method, key in re.findall(r"\bvoid (([ef]\d\d)\w*)\s*\(", source.read_text(encoding="utf-8")):
            methods[key.upper()].append(source.stem + "." + method)
    for key, name in BROWSER.items():
        methods[key].append("r1a_browser." + name)
    if len(targets) != len(set(targets)) or set(methods) != set(targets):
        raise ValueError("R1A 样例与检查入口不一致 " + str(sorted(set(methods) ^ set(targets))))
    return {key: {"scenario": cases[key].get("description") or cases[key]["scenario"],
                  "requirements": required.get(key) or cases[key]["requirements"], "checks": methods[key]}
            for key in targets}


def integration(root):
    # Read only the current isolated build. Do not copy XML properties, standard output or exception text.
    observed = {}
    for report in (root / "backend/target/failsafe-reports").glob("TEST-*.R1a*IT.xml"):
        for case in ElementTree.parse(report).iter("testcase"):
            # JUnit includes injected parameters in some names, e.g. e25(CapturedOutput).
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


def report(output, cases, observed, build, elapsed):
    totals = Counter()
    rows = []
    for key, case in cases.items():
        checks = {name: observed.get(name, "未跑") for name in case["checks"]}
        status = max(checks.values(), key=STATES.index)
        totals[status] += 1
        rows.append({"id": key, **case, "checks": checks, "status": status})
    receipt = {"suite": "R1A", "source": "synthetic", "jar_sha256": build, "readback_ms": elapsed,
               "counts": {name: totals[name] for name in STATES}, "cases": rows}
    (output / "results.json").write_text(json.dumps(receipt, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print("R1A 合成验收", "，".join(f"{name} {totals[name]}" for name in STATES), output.relative_to(ROOT), flush=True)
    return totals["通过"] == len(cases) and bool(cases)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--chromium", help="本机 Chromium 可执行文件")
    args = parser.parse_args()
    if not __debug__:
        sys.exit("请勿禁用 Python 断言。")
    sys.path.insert(0, str(ROOT / "validation"))
    import r1a_browser
    from collaboration import dev, toolchain
    cases = plan()
    env = toolchain.environment()
    toolchain.check(env, docker=True)
    parent = ROOT / ".local/validation"
    parent.mkdir(parents=True, exist_ok=True)
    output = Path(tempfile.mkdtemp(prefix="r1a-", dir=parent))
    observed = {}
    build = elapsed = None
    with tempfile.TemporaryDirectory(prefix="verify-", dir=output) as tmp:
        root = Path(tmp)
        try:
            jar = dev.verify(root, env)
            build = sha256(jar.read_bytes()).hexdigest()
            elapsed = r1a_browser.run(jar, args.chromium, output, observed)
        finally:
            observed.update(integration(root))
            passed = report(output, cases, observed, build, elapsed)
    if not passed:
        sys.exit("仍有未通过的验收项，请对照本轮 results.json。")


if __name__ == "__main__":
    main()
