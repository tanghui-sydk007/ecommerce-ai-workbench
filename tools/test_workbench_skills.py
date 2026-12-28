"""Offline checks for the workbench skill entry points and their local references."""

import json
from pathlib import Path
import re
import tempfile
import unittest
from urllib.parse import unquote, urlsplit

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

    def test_local_links(self):
        # Check incoming links too: a heading can change without touching its callers.
        sources = [*ROOT.glob("*.md"), *(ROOT / "docs").rglob("*.md"), *SKILLS.rglob("*.md")]
        for required in ("README.md", "AGENTS.md", "docs/团队协作与Git工作流.md"):
            self.assertIn(ROOT / required, sources)
        poteto_targets = set()
        for source in sources:
            for link in inline_links(markdown(source)):
                with self.subTest(source=source.relative_to(ROOT), link=link):
                    target = local_target(ROOT, source, link)
                    if source == SKILLS / "workbench-poteto" / "SKILL.md":
                        poteto_targets.add(target)
        self.assertIn(SKILLS / "product-discovery" / "SKILL.md", poteto_targets)

    def test_inline_examples_and_balanced_link_destinations(self):
        for example in ("`[a](missing.md)`", "`` `[a](missing.md)` ``"):
            with self.subTest(example=example):
                self.assertEqual(list(inline_links(example + " ![a](missing.png)")), ["missing.png"])
        self.assertEqual(list(inline_links("[a](ok.md)![b](missing.png)")), ["ok.md", "missing.png"])
        self.assertEqual(list(inline_links("[a](<docs/plan (v2).md>)")), ["docs/plan (v2).md"])
        for target in ("docs/plan(v2).md", "docs/plan(v2(a)).md#intro", "docs/topic.md#missing"):
            with self.subTest(target=target):
                self.assertEqual(list(inline_links(f'[a]({target} "title")')), [target])

    def test_local_targets(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            source = root / "交 接.md"
            source.write_text('## First 标题！\n<a id="done"></a>\n~~~\n## Fake\n~~~\n', encoding="utf-8")
            for link in ("#first-标题", "交%20接.md#done"):
                self.assertEqual(local_target(root, source, link), source)
            self.assertIsNone(local_target(root, source, "https://example.org/#other"))
            with self.assertRaises(ValueError):
                local_target(root, root / "SKILL.md", "./")
            for link in ("missing.md", "#fake", "#gone", "%2e%2e/"):
                with self.subTest(link=link), self.assertRaises(ValueError):
                    local_target(root, source, link)


def markdown(path):
    # Ignore examples inside fenced blocks and HTML comments.
    body = re.sub(r"(?ms)^ {0,3}(```|~~~).*?^ {0,3}\1[ \t]*$", "", path.read_text(encoding="utf-8"))
    return re.sub(r"(?s)<!--.*?-->", "", body)


def inline_links(text):
    # Only matching backtick runs delimit code. Keep real links on the same line.
    text = re.sub(r"(?<!`)(`+)(?!`)[^\n]*?(?<!`)\1(?!`)", "", text)
    for match in re.finditer(r"\]\([ \t]*(?:<([^>\n]+)>|(?=(\S+)))", text):
        if match[1] is not None:
            yield match[1]
            continue
        # A bare destination may contain nested parentheses, followed by an optional title.
        value = match[2]
        depth = 0
        for index, char in enumerate(value):
            if char == "(":
                depth += 1
            elif char == ")":
                if not depth:
                    value = value[:index]
                    break
                depth -= 1
        if value:
            yield value


def local_target(root, source, link):
    url = urlsplit(link)
    if url.scheme or url.netloc:
        return None
    path = unquote(url.path)
    target = (source.parent / path).resolve() if path else source
    if not target.is_relative_to(root) or not target.exists():
        raise ValueError(f"Missing or out-of-tree target: {link}")
    if source.name == "SKILL.md" and not target.is_file():
        raise ValueError(f"Expected a file target in a skill: {link}")
    if url.fragment:
        body = markdown(target)
        ids = set(re.findall(r"""<a\s+id=["']([^"']+)["']""", body))
        for title in re.findall(r"^#{1,6} +(.+)$", body, re.MULTILINE):
            slug = re.sub(r"[^\w -]", "", title.strip().lower()).replace(" ", "-")
            ids.add(slug)
        if unquote(url.fragment) not in ids:
            raise ValueError(f"Missing anchor: {link}")
    return target
