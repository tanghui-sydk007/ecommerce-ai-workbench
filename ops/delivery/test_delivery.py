"""Offline security and contract tests for container delivery artifacts."""

from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[2]
DOCKERFILE = ROOT / "Dockerfile"
DOCKERIGNORE = ROOT / ".dockerignore"
COMPOSE_PROD = ROOT / "compose.prod.yaml"
DELIVERY_README = ROOT / "ops/delivery/README.md"


class ContainerDeliveryContractTest(unittest.TestCase):
    def test_dockerfile_enforces_multistage_pinned_nonroot_failclosed_runtime(self):
        text = DOCKERFILE.read_text(encoding="utf-8")
        from_lines = [line.strip() for line in text.splitlines() if line.strip().startswith("FROM ")]
        self.assertEqual(3, len(from_lines), "Expected 3-stage Dockerfile (frontend-build, backend-build, runtime)")
        self.assertIn("AS frontend-build", from_lines[0])
        self.assertIn("AS backend-build", from_lines[1])
        self.assertIn("AS runtime", from_lines[2])
        for line in from_lines:
            self.assertNotIn(":latest", line, f"Unpinned :latest base image forbidden: {line}")

        # Runtime must use JRE (not full JDK), numeric non-root UID:GID, exec-form ENTRYPOINT, and liveness HEALTHCHECK.
        self.assertIn("jre", from_lines[2].lower())
        self.assertIn("USER 10001:10001", text)
        self.assertIn('ENTRYPOINT ["java", "-jar", "/app/workbench.jar"]', text)
        self.assertRegex(text, r"(?s)HEALTHCHECK\b.*(/actuator/health/liveness)")

        # Never bake formal auth enablement, demo profiles, or secrets into the image.
        for forbidden in ("WORKBENCH_AUTH_MODE", "SPRING_PROFILES_ACTIVE", "WORKBENCH_DB_PASSWORD", "DEEPSEEK_API_KEY"):
            self.assertNotIn(forbidden, text)

    def test_dockerignore_excludes_secrets_caches_and_judging_datasets(self):
        entries = {
            line.strip()
            for line in DOCKERIGNORE.read_text(encoding="utf-8").splitlines()
            if line.strip() and not line.strip().startswith("#")
        }
        required_excludes = {
            ".git",
            ".local",
            "frontend/node_modules",
            "backend/target",
            "validation",
            "AI运营工作台-验收样例.zip",
            "*.env",
        }
        self.assertTrue(
            required_excludes.issubset(entries),
            f"Missing required .dockerignore exclusions: {required_excludes - entries}",
        )

    def test_compose_prod_enforces_hardening_internal_network_and_no_default_secrets(self):
        text = COMPOSE_PROD.read_text(encoding="utf-8")

        # Require immutable image variable and mandatory secret variables without fallback defaults.
        for var in (
            "${WORKBENCH_IMAGE:?",
            "${WORKBENCH_DB_PASSWORD:?",
            "${WORKBENCH_MIGRATION_PASSWORD:?",
            "${WORKBENCH_REDIS_PASSWORD:?",
        ):
            self.assertIn(var, text)

        # Hardening controls and read-only container hygiene.
        self.assertIn('user: "10001:10001"', text)
        self.assertIn("read_only: true", text)
        self.assertIn("no-new-privileges:true", text)
        self.assertIn("cap_drop:", text)
        self.assertIn("- ALL", text)
        self.assertIn("internal: true", text)
        self.assertIn("--requirepass", text)
        self.assertIn('SPRING_FLYWAY_ENABLED: "${SPRING_FLYWAY_ENABLED:-false}"', text)
        self.assertIn('WORKBENCH_AUTH_MODE: "${WORKBENCH_AUTH_MODE:-}"', text)

        # Host ports: ONLY app may bind a host port, and it MUST bind 127.0.0.1.
        port_lines = [line.strip() for line in text.splitlines() if re.search(r':\d+"?$', line.strip()) and "18080" in line or re.search(r'^\s*-\s*"?[\d.:${}-]+:(5432|6379)"?\s*$', line)]
        published_host_ports = [
            line.strip()
            for line in text.splitlines()
            if re.match(r'^\s*-\s*"[^"]*:\d+"\s*$', line)
        ]
        self.assertEqual(1, len(published_host_ports), f"Expected exactly 1 host port binding, got {published_host_ports}")
        self.assertTrue(published_host_ports[0].startswith('- "127.0.0.1:'), published_host_ports[0])
        self.assertNotIn("5432:5432", text)
        self.assertNotIn("6379:6379", text)
        self.assertNotIn("SPRING_PROFILES_ACTIVE", text)
        self.assertTrue(port_lines)

    def test_delivery_readme_documents_runbook_and_probes(self):
        text = DELIVERY_README.read_text(encoding="utf-8")
        for needle in ("/actuator/health/liveness", "/actuator/health/readiness", "10001:10001", "Revert PR", "ops/delivery"):
            self.assertIn(needle, text)


if __name__ == "__main__":
    unittest.main()
