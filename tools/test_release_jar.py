"""Offline export contract. The integration services and build stay inside the test."""
from contextlib import ExitStack, contextmanager, redirect_stdout
import hashlib
from io import StringIO
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import dev


class VerifiedJarTest(unittest.TestCase):
    def setUp(self):
        stack = ExitStack()
        self.addCleanup(stack.close)
        self.out = Path(stack.enter_context(tempfile.TemporaryDirectory())) / "release.jar"
        self.command = ["verify", "--export-jar", str(self.out)]
        self.release_failure = False

        @contextmanager
        def services(*args, **kwargs):
            yield {"db": "isolated"}
            self.assertFalse(self.out.exists())
            if self.release_failure:
                raise RuntimeError("service cleanup failed")

        def build(root, env, db):
            jar = root / dev.JAR
            jar.parent.mkdir(parents=True)
            jar.write_bytes(b"fresh artifact")
            return jar

        stack.enter_context(patch.object(dev.toolchain, "check"))
        stack.enter_context(patch.object(dev, "copy_sources"))
        stack.enter_context(patch.object(dev.services, "connection", services))
        self.build = stack.enter_context(patch.object(dev, "build", side_effect=build))
        self.gates = [stack.enter_context(patch.object(module, "verify"))
                      for module in (dev.smoke, dev.foundation, dev.demo)]

    def test_exports_the_single_checked_build_after_all_gates(self):
        with redirect_stdout(StringIO()) as output:
            dev.main(self.command)
        self.build.assert_called_once()
        checked = self.gates[0].call_args.args[0]
        for gate in self.gates:
            gate.assert_called_once()
            self.assertEqual(gate.call_args.args[0], checked)
        self.assertFalse(checked.exists())
        self.assertEqual(self.out.read_bytes(), b"fresh artifact")
        self.assertIn(hashlib.sha256(self.out.read_bytes()).hexdigest(), output.getvalue())

    def test_failed_verification_never_exports(self):
        for gate in [self.build, *self.gates]:
            with self.subTest(gate=gate):
                original = gate.side_effect
                gate.side_effect = RuntimeError("failed gate")
                with self.assertRaisesRegex(RuntimeError, "failed gate"):
                    dev.main(self.command)
                self.assertFalse(self.out.exists())
                gate.side_effect = original
        self.release_failure = True
        with self.assertRaisesRegex(RuntimeError, "cleanup"):
            dev.main(self.command)
        self.assertFalse(self.out.exists())

    def test_changed_jar_is_not_exported(self):
        self.gates[-1].side_effect = lambda jar, *_: jar.write_bytes(b"changed")
        with self.assertRaises(RuntimeError):
            dev.main(self.command)
        self.assertFalse(self.out.exists())

    def test_partial_verification_and_existing_output_are_rejected(self):
        with self.assertRaises(ValueError):
            dev.main([*self.command, "--external"])
        self.assertFalse(self.out.exists())
        self.out.write_bytes(b"previous")
        with self.assertRaises(FileExistsError):
            dev.main(self.command)
        self.assertEqual(self.out.read_bytes(), b"previous")
        self.build.assert_not_called()
