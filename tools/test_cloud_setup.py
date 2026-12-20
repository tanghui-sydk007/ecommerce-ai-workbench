import importlib.util
import io
import os
from pathlib import Path
import stat
import sys
import tempfile
import unittest
from unittest.mock import patch


script = Path(__file__).resolve().parents[1] / "ops/codex/setup.py"
spec = importlib.util.spec_from_file_location("cloud_setup", script)
cloud = importlib.util.module_from_spec(spec)
spec.loader.exec_module(cloud)


class CloudSetupTest(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.local = self.root / ".local/dev"
        self.local.mkdir(parents=True)
        self.enterContext(patch.multiple(cloud, ROOT=self.root, LOCAL=self.local))
        self.enterContext(patch.dict(os.environ, {"HTTPS_PROXY": "http://proxy.test:8080"}, clear=True))

    def test_repeated_setup_preserves_generated_and_personal_settings(self):
        cloud.prepare_proxy()
        pointer = self.local / "maven-settings"
        settings = Path(pointer.read_text().strip())
        first = settings.read_bytes()
        self.assertIn(b"<host>proxy.test</host>", first)
        cloud.prepare_proxy()
        os.environ["HTTPS_PROXY"] = "http://different.test:8080"
        with self.assertRaises(SystemExit):
            cloud.prepare_proxy()
        self.assertEqual(settings.read_bytes(), first)
        pointer.write_text("private.xml")
        (self.local / "java-home").write_text("private-jdk")
        with patch.object(cloud, "urlopen") as download:
            cloud.prepare_proxy()
            cloud.prepare_java()
            download.assert_not_called()
        self.assertEqual(pointer.read_text(), "private.xml")
        self.assertEqual((self.local / "java-home").read_text(), "private-jdk")

    def test_proxy_credentials_are_neither_saved_nor_reported(self):
        os.environ["HTTPS_PROXY"] = "http://user:example@proxy.test"
        with self.assertRaises(SystemExit) as error:
            cloud.prepare_proxy()
        self.assertNotIn("example", str(error.exception))
        self.assertEqual(list(self.local.iterdir()), [])

    def test_bad_download_leaves_nothing_to_reuse(self):
        with patch.object(cloud.shutil, "which", return_value=None), \
                patch.object(cloud, "urlopen", return_value=io.BytesIO(b"broken")), \
                self.assertRaisesRegex(SystemExit, "SHA-256"):
            cloud.prepare_java()
        self.assertEqual(list(self.local.iterdir()), [])

    @unittest.skipUnless(sys.platform == "linux", "Linux container mount permissions")
    def test_only_the_unmodified_sql_is_made_readable(self):
        sql = self.root / "ops/init-roles.sql"
        sql.parent.mkdir()
        sql.write_bytes(b"local change")
        sql.chmod(0o600)
        git = [b"100644 blob abc init-roles.sql", b"100644 abc 0 init-roles.sql", b"original"]
        with patch.object(cloud.subprocess, "check_output", side_effect=git * 2):
            with self.assertRaises(SystemExit):
                cloud.prepare_sql()
            self.assertEqual(stat.S_IMODE(sql.stat().st_mode), 0o600)
            sql.write_bytes(b"original")
            cloud.prepare_sql()
            self.assertEqual(stat.S_IMODE(sql.stat().st_mode), 0o644)

    def test_build_only_does_not_start_docker_or_change_mount_permissions(self):
        with patch.object(sys, "platform", "linux"), patch.object(cloud.platform, "machine", return_value="x86_64"), \
                patch.object(sys, "argv", ["setup.py", "--no-docker"]), patch.object(cloud, "prepare_java"), \
                patch.object(cloud, "prepare_sql") as sql, patch.object(cloud.subprocess, "run") as run:
            cloud.main()
        sql.assert_not_called()
        run.assert_called_once()
        self.assertEqual(run.call_args.args[0][-3:], ["tools/dev.py", "setup", "--no-docker"])
