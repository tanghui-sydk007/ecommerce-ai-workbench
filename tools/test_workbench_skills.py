"""Offline checks for the workbench skill entry points and their local references."""

from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[1]
SKILLS = ROOT / ".agents" / "skills"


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
                # The project uses simple, single-line metadata. This is not a YAML parser.
                for key in ("name", "description"):
                    fields = re.findall(rf"^{key}:[ \t]*(.*)$", header[1], re.MULTILINE)
                    self.assertEqual(len(fields), 1, f"Expected one {key} in {entry}")
                    value = fields[0].strip().strip("\"'").strip()
                    self.assertTrue(value, f"Empty {key} in {entry}")
                    if key == "name":
                        self.assertEqual(value, folder.name)

    def test_local_skill_links(self):
        # Check relative file targets in inline Markdown links without fetching URLs.
        entries = [ROOT / "AGENTS.md", ROOT / "README.md", *SKILLS.glob("workbench-*/SKILL.md")]
        for source in entries:
            text = source.read_text(encoding="utf-8")
            for path in re.findall(r"\]\(([^#:\s)]+)(?:#[^)]*)?\)", text):
                if source.parent == ROOT and ".agents/skills/" not in path:
                    continue
                with self.subTest(source=source.relative_to(ROOT), link=path):
                    target = (source.parent / path).resolve()
                    self.assertTrue(target.is_relative_to(ROOT) and target.is_file(), path)
