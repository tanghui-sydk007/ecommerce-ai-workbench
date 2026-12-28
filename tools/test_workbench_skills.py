"""Offline checks for the workbench skill entry points and their local references."""

import json
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[1]
SKILLS = ROOT / ".agents" / "skills"
ENTRIES = sorted(folder / "SKILL.md" for folder in SKILLS.iterdir() if folder.is_dir())


def text_value(raw: str) -> str:
    """Read one project text scalar, including an optional trailing comment."""
    raw = raw.strip()
    if raw.startswith('"'):
        # SKILL.md permits literal tabs between words in quoted text.
        value, end = json.JSONDecoder(strict=False).raw_decode(raw)
    elif raw.startswith("'"):
        quoted = re.match(r"'((?:[^']|'')*)'", raw)
        if not quoted:
            raise ValueError("Unterminated single quote")
        value, end = quoted[1].replace("''", "'"), quoted.end()
    else:
        # A hash inside a word (e.g. C#) is part of the text.
        value = re.split(r"[ \t]#", raw, maxsplit=1)[0].rstrip()
        # Keep plain prose such as "[工作台] 核对订单" distinct from a collection.
        if (value in {"~", "null", "Null", "NULL"} or value.endswith(":")
                or re.match(r"^[#|>*&!,\]}%]|^[-?](?:[ \t]|$)", value)
                or re.fullmatch(r"\[.*\]|\{.*\}", value)):
            raise ValueError("Expected inline text. Quote ambiguous values.")
        end = len(raw)

    if not value.strip() or not re.fullmatch(r"(?:[ \t]*#.*)?", raw[end:]):
        raise ValueError("Invalid or empty text")
    return value


def skill_fields(header: str) -> dict[str, str]:
    """Project subset: flat, single-line fields with simple keys. No nested YAML."""
    fields = {}
    for line in header.splitlines():
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        # Match the entire key and separator before interpreting value comments.
        pair = re.fullmatch(r"""(["']?)([A-Za-z_][\w-]*)\1[ \t]*:[ \t]+(.*)""", line)
        if not pair:
            raise ValueError("Expected a top-level 'key: value' line")
        key, raw = pair[2], pair[3]
        if key in fields:
            raise ValueError(f"Repeated key {key!r}")
        try:
            fields[key] = text_value(raw)
        except ValueError as exc:
            raise ValueError(f"{key}: {exc}") from exc
    for key in ("name", "description"):
        if key not in fields:
            raise ValueError(f"Missing {key}")
    return fields


class WorkbenchSkillsTest(unittest.TestCase):
    def test_skill_entries(self):
        self.assertTrue(ENTRIES, "No workbench skills found")
        for entry in ENTRIES:
            with self.subTest(skill=entry.parent.name):
                text = entry.read_text(encoding="utf-8")
                header = re.match(r"\A---\n(.*?)\n---\n", text, re.DOTALL)
                self.assertIsNotNone(header, f"Missing front matter in {entry}")
                try:
                    fields = skill_fields(header[1])
                except ValueError as exc:
                    self.fail(f"{entry}: {exc}")
                self.assertEqual(fields["name"], entry.parent.name)

    def test_invalid_fields(self):
        for line in (
            "", "description:无空格", 'description: "" # 示例 "流程"', "description: # 注释",
            "description: ' ' # 备注", "description: null", 'description: "未闭合',
            "description: 甲\ndescription: 乙", "description: |", "description: '甲'乙",
            'description: 甲\n"description": 乙', "description: 甲\n'name': demo",
            "description: 甲\ndescription：乙", "description: - 只读核对交接",
            "description # 注释: 说明", '"description" # 注释: 说明',
            "description: *missing", "description: &label", "description: !tag",
            "description: , # 备注", "description: [工作台]",
        ):
            with self.subTest(line=line), self.assertRaises(ValueError):
                skill_fields(f"name: demo\n{line}")
        with self.assertRaises(ValueError):
            skill_fields("description: 甲")
        with self.assertRaises(ValueError):
            skill_fields("name # 注释: demo\ndescription: 甲")

    def test_text_descriptions(self):
        for line, expected in (
            ("description: C# 排错 # 注释: 说明", "C# 排错"),
            ("description: 'C#'#备注", "C#"),
            ('description: "排错 # 核实结果" # "注释"', "排错 # 核实结果"),
            ("description: 'it''s #1'", "it's #1"),
            ('description: "null"', "null"),
            ("description: NuLl", "NuLl"),
            ('"description": 甲:　乙', "甲:　乙"),
            ("'description': 甲: 乙", "甲: 乙"),
            ('description: "- 只读核对交接"', "- 只读核对交接"),
            ('description: "," # 备注', ","),
            ("description: [工作台] 核对订单", "[工作台] 核对订单"),
            ('description: "核对\t订单"', "核对\t订单"),
        ):
            with self.subTest(line=line):
                fields = skill_fields(f'"name": demo\n{line}')
                self.assertEqual(fields, {"name": "demo", "description": expected})

    def test_local_skill_links(self):
        # Check relative file targets in inline Markdown links without fetching URLs.
        entries = [
            ROOT / "AGENTS.md", ROOT / "README.md", ROOT / "docs" / "团队协作与Git工作流.md",
            *ENTRIES,
        ]
        poteto_targets = set()
        for source in entries:
            text = source.read_text(encoding="utf-8")
            for link in re.findall(r"\]\(([^:\s)]+)\)", text):
                path, _, anchor = link.partition("#")
                if source.name != "SKILL.md" and ".agents/skills/" not in path:
                    continue
                with self.subTest(source=source.relative_to(ROOT), link=link):
                    target = (source.parent / path).resolve() if path else source
                    self.assertTrue(target.is_relative_to(ROOT) and target.is_file(), path)
                    if source == SKILLS / "workbench-poteto" / "SKILL.md":
                        poteto_targets.add(target)
                    if anchor:
                        # Project links use explicit IDs or simple, unique Markdown headings.
                        body = target.read_text(encoding="utf-8")
                        ids = set(re.findall(r"""<a\s+id=["']([^"']+)["']""", body))
                        titles = re.findall(r"^#{1,6} +(.+)$", body, re.MULTILINE)
                        ids.update(title.strip().lower().replace(" ", "-") for title in titles)
                        self.assertIn(anchor, ids, link)
        self.assertIn(SKILLS / "product-discovery" / "SKILL.md", poteto_targets)
