"""Offline checks for the workbench skill entry points and their local references."""

import json
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[1]
SKILLS = ROOT / ".agents" / "skills"


def field(header: str, key: str) -> str:
    """Project subset: top-level, single-line text with JSON or YAML single quotes."""
    rows = re.findall(rf"^{re.escape(key)}[ \t]*:(.*)$", header, re.MULTILINE)
    if len(rows) != 1:
        raise ValueError(f"Expected one {key}, found {len(rows)}")
    if not rows[0].startswith((" ", "\t")):
        raise ValueError(f"Expected whitespace after {key}:")

    raw = rows[0].strip()
    if raw.startswith('"'):
        try:
            value, end = json.JSONDecoder().raw_decode(raw)
        except json.JSONDecodeError as exc:
            raise ValueError(f"Invalid double quotes in {key}") from exc
    elif raw.startswith("'"):
        quoted = re.match(r"'((?:[^']|'')*)'", raw)
        if not quoted:
            raise ValueError(f"Unterminated single quote in {key}")
        value, end = quoted[1].replace("''", "'"), quoted.end()
    else:
        # A hash inside a word (e.g. C#) is part of the text.
        value = re.split(r"[ \t]#", rows[0], maxsplit=1)[0].strip()
        if (value in {"~", "null", "Null", "NULL"} or value.startswith(("|", ">", "[", "{"))
                or re.search(r":(?:\s|$)", value)):
            raise ValueError(f"Expected inline text for {key}")
        end = len(raw)

    if not value.strip() or not re.fullmatch(r"(?:[ \t]+#.*)?", raw[end:]):
        raise ValueError(f"Invalid or empty {key}")
    return value


class WorkbenchSkillsTest(unittest.TestCase):
    def test_skill_entries(self):
        folders = sorted(SKILLS.glob("workbench-*"))
        self.assertTrue(folders, "No workbench skills found")
        for folder in folders:
            with self.subTest(skill=folder.name):
                entry = folder / "SKILL.md"
                text = entry.read_text(encoding="utf-8")
                header = re.match(r"\A---\n(.*?)\n---\n", text, re.DOTALL)
                self.assertIsNotNone(header, f"Missing front matter in {entry}")
                for key in ("name", "description"):
                    try:
                        value = field(header[1], key)
                    except ValueError as exc:
                        self.fail(f"{entry}: {exc}")
                    if key == "name":
                        self.assertEqual(value, folder.name)

    def test_invalid_descriptions(self):
        for line in (
            "", "description:无空格", 'description: "" # 示例 "流程"', "description: # 注释",
            "description: ' ' # 备注", "description: null", 'description: "未闭合',
            "description: 甲\ndescription: 乙", "description: |", "description: '甲'乙",
        ):
            with self.subTest(line=line), self.assertRaises(ValueError):
                field(line, "description")

    def test_text_descriptions(self):
        for text, expected in (
            ("C# 排错 # 注释", "C# 排错"),
            ('"排错 # 核实结果" # "注释"', "排错 # 核实结果"),
            ("'it''s #1'", "it's #1"),
            ('"null"', "null"),
            ("NuLl", "NuLl"),
        ):
            with self.subTest(text=text):
                self.assertEqual(field(f"description: {text}", "description"), expected)

    def test_local_skill_links(self):
        # Check relative file targets in inline Markdown links without fetching URLs.
        entries = [
            ROOT / "AGENTS.md", ROOT / "README.md", ROOT / "docs" / "团队协作与Git工作流.md",
            *SKILLS.glob("workbench-*/SKILL.md"),
        ]
        for source in entries:
            text = source.read_text(encoding="utf-8")
            for link in re.findall(r"\]\(([^:\s)]+)\)", text):
                path, _, anchor = link.partition("#")
                if source.name != "SKILL.md" and ".agents/skills/" not in path:
                    continue
                with self.subTest(source=source.relative_to(ROOT), link=link):
                    target = (source.parent / path).resolve() if path else source
                    self.assertTrue(target.is_relative_to(ROOT) and target.is_file(), path)
                    if anchor:
                        # Project links use explicit IDs or simple, unique Markdown headings.
                        body = target.read_text(encoding="utf-8")
                        ids = set(re.findall(r"""<a\s+id=["']([^"']+)["']""", body))
                        titles = re.findall(r"^#{1,6} +(.+)$", body, re.MULTILINE)
                        ids.update(title.strip().lower().replace(" ", "-") for title in titles)
                        self.assertIn(anchor, ids, link)
