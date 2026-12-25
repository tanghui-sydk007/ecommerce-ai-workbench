"""Render backend JaCoCo and frontend Vitest coverage metrics to stdout and GitHub Step Summary."""

from pathlib import Path
import json
import os
import sys
import xml.etree.ElementTree as ET


def parse_jacoco(xml_path: Path) -> dict[str, tuple[int, int, float]]:
    if not xml_path.is_file():
        raise FileNotFoundError(f"Missing JaCoCo report: {xml_path}")
    root = ET.parse(xml_path).getroot()
    metrics: dict[str, tuple[int, int, float]] = {}
    for counter in root.findall("counter"):
        kind = counter.attrib["type"]
        missed = int(counter.attrib["missed"])
        covered = int(counter.attrib["covered"])
        total = missed + covered
        pct = (100.0 * covered / total) if total > 0 else 0.0
        metrics[kind] = (covered, total, pct)
    return metrics


def parse_vitest_summary(json_path: Path) -> dict[str, tuple[int, int, float]]:
    if not json_path.is_file():
        raise FileNotFoundError(f"Missing Vitest coverage summary: {json_path}")
    data = json.loads(json_path.read_text(encoding="utf-8"))
    total = data.get("total")
    if not isinstance(total, dict):
        raise ValueError(f"Invalid Vitest coverage summary structure in {json_path}")
    metrics: dict[str, tuple[int, int, float]] = {}
    for key in ("lines", "statements", "branches", "functions"):
        entry = total.get(key)
        if not isinstance(entry, dict):
            raise ValueError(f"Missing '{key}' metric in {json_path}")
        metrics[key] = (int(entry["covered"]), int(entry["total"]), float(entry["pct"]))
    return metrics


def render_markdown(report_dir: Path) -> str:
    jacoco = parse_jacoco(report_dir / "backend-jacoco" / "jacoco.xml")
    vitest = parse_vitest_summary(report_dir / "frontend-coverage" / "coverage-summary.json")

    lines = [
        "## Test Coverage Summary",
        "",
        "| Suite | Metric | Covered / Total | Coverage | Gate |",
        "| --- | --- | --- | --- | --- |",
    ]
    for label, key, gate in (
        ("Lines", "LINE", ">= 60% (IT) / >= 25% (unit)"),
        ("Instructions", "INSTRUCTION", ">= 60% (IT) / >= 25% (unit)"),
        ("Branches", "BRANCH", "report"),
        ("Methods", "METHOD", "report"),
    ):
        if key in jacoco:
            cov, tot, pct = jacoco[key]
            lines.append(f"| Backend (JaCoCo) | {label} | {cov} / {tot} | **{pct:.2f}%** | {gate} |")

    for label, key in (
        ("Lines", "lines"),
        ("Statements", "statements"),
        ("Branches", "branches"),
        ("Functions", "functions"),
    ):
        cov, tot, pct = vitest[key]
        lines.append(f"| Frontend (Vitest v8) | {label} | {cov} / {tot} | **{pct:.2f}%** | >= 75% |")

    return "\n".join(lines) + "\n"


def main(argv: list[str] | None = None) -> int:
    args = sys.argv[1:] if argv is None else argv
    if len(args) != 1:
        print("Usage: python tools/coverage_summary.py <report-dir>", file=sys.stderr)
        return 2
    markdown = render_markdown(Path(args[0]))
    print(markdown, end="")
    summary_path = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary_path:
        with Path(summary_path).open("a", encoding="utf-8") as fh:
            fh.write("\n" + markdown)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
