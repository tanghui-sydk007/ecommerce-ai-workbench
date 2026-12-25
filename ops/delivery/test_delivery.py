"""Offline security and contract tests for container delivery artifacts."""

from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[2]
DOCKERFILE = ROOT / "Dockerfile"
DOCKERIGNORE = ROOT / ".dockerignore"
COMPOSE_PROD = ROOT / "compose.prod.yaml"
DELIVERY_README = ROOT / "ops/delivery/README.md"


def _strip_comments(text: str) -> list[str]:
    return [line for line in text.splitlines() if line.strip() and not line.lstrip().startswith("#")]


def _parse_compose_sections(text: str) -> dict[str, dict[str, list[str]]]:
    """Parse top-level YAML sections (services/networks) into per-entry raw non-comment lines."""
    sections: dict[str, dict[str, list[str]]] = {}
    current_top: str | None = None
    current_entry: str | None = None
    for line in _strip_comments(text):
        indent = len(line) - len(line.lstrip(" "))
        if indent == 0:
            key = line.split(":", 1)[0].strip()
            current_top = key
            current_entry = None
            sections.setdefault(key, {})
        elif indent == 2 and current_top is not None:
            entry = line.strip().split(":", 1)[0].strip()
            current_entry = entry
            sections[current_top].setdefault(entry, [])
        elif indent > 2 and current_top is not None and current_entry is not None:
            sections[current_top][current_entry].append(line)
    return sections


class ContainerDeliveryContractTest(unittest.TestCase):
    def test_dockerfile_enforces_multistage_pinned_nonroot_failclosed_runtime(self):
        lines = _strip_comments(DOCKERFILE.read_text(encoding="utf-8"))
        text = "\n".join(lines)
        from_lines = [line.strip() for line in lines if line.strip().upper().startswith("FROM ")]
        self.assertEqual(3, len(from_lines), "Expected 3-stage Dockerfile (frontend-build, backend-build, runtime)")
        self.assertIn("AS frontend-build", from_lines[0])
        self.assertIn("AS backend-build", from_lines[1])
        self.assertIn("AS runtime", from_lines[2])

        # Every FROM must specify an explicit non-latest version tag (reject unpinned `FROM alpine` or `:latest`).
        for line in from_lines:
            image_ref = line.split()[1]
            self.assertIn(":", image_ref, f"Missing explicit tag on base image: {line}")
            self.assertNotIn(":latest", image_ref.lower(), f"Unpinned :latest base image forbidden: {line}")

        # Runtime stage must use JRE, root-owned 0444 JAR, final USER 10001:10001, exec ENTRYPOINT, and liveness check.
        self.assertIn("jre", from_lines[2].lower())
        runtime_idx = next(i for i, line in enumerate(lines) if line.strip() == from_lines[2])
        runtime_lines = lines[runtime_idx:]
        runtime_text = "\n".join(runtime_lines)

        user_directives = [line.strip() for line in runtime_lines if line.strip().upper().startswith("USER ")]
        self.assertTrue(user_directives, "Runtime stage must declare USER")
        self.assertEqual("USER 10001:10001", user_directives[-1], "Final USER in runtime stage must be 10001:10001")

        self.assertIn("--chown=0:0", runtime_text)
        self.assertIn("chmod 0555 /app && chmod 0444 /app/workbench.jar", runtime_text)
        self.assertIn('ENTRYPOINT ["java", "-jar", "/app/workbench.jar"]', runtime_text)
        self.assertRegex(runtime_text, r"(?s)HEALTHCHECK\b.*(/actuator/health/liveness)")

        # Never bake formal auth enablement, demo/foundation profiles, or secrets into the image.
        for forbidden in ("WORKBENCH_AUTH_MODE", "SPRING_PROFILES_ACTIVE", "WORKBENCH_DB_PASSWORD", "DEEPSEEK_API_KEY"):
            self.assertNotIn(forbidden, text)

    def test_dockerignore_excludes_secrets_judging_data_and_never_blocks_build_copy_sources(self):
        entries = set(_strip_comments(DOCKERIGNORE.read_text(encoding="utf-8")))
        required_excludes = {
            ".git",
            ".local",
            "local-only",
            "dist-release",
            "review",
            "frontend/node_modules",
            "backend/target",
            "validation",
            "AI运营工作台-验收样例.zip",
            "*.env",
            "**/*.env",
            "**/*.env.*",
            "**/*.key",
            "**/*.pem",
        }
        self.assertTrue(
            required_excludes.issubset(entries),
            f"Missing required .dockerignore exclusions: {required_excludes - entries}",
        )

        # Verify no host COPY source path in Dockerfile is excluded by .dockerignore.
        copy_sources: list[str] = []
        for line in _strip_comments(DOCKERFILE.read_text(encoding="utf-8")):
            stripped = line.strip()
            if stripped.startswith("COPY ") and "--from=" not in stripped:
                tokens = [t for t in stripped.split()[1:] if not t.startswith("--")]
                copy_sources.extend(tokens[:-1])
        self.assertTrue(copy_sources)
        for src in copy_sources:
            top = src.split("/", 1)[0]
            self.assertNotIn(src, entries, f".dockerignore blocks Dockerfile COPY source: {src}")
            self.assertNotIn(top, entries, f".dockerignore blocks parent directory of Dockerfile COPY source: {src}")

    def test_compose_prod_enforces_per_service_hardening_migration_isolation_and_loopback_ports(self):
        raw_text = COMPOSE_PROD.read_text(encoding="utf-8")
        sections = _parse_compose_sections(raw_text)
        services = sections["services"]
        networks = sections["networks"]

        self.assertEqual({"app", "migrate", "postgres", "redis"}, set(services.keys()))

        # No secret variable may use a fallback default `:-` anywhere in compose.prod.yaml.
        for secret in ("WORKBENCH_IMAGE", "WORKBENCH_DB_PASSWORD", "WORKBENCH_MIGRATION_PASSWORD", "WORKBENCH_REDIS_PASSWORD"):
            self.assertRegex(raw_text, rf"\$\{{{secret}:\?")
            self.assertNotRegex(raw_text, rf"\$\{{{secret}:-")

        self.assertNotIn("SPRING_PROFILES_ACTIVE", "\n".join(_strip_comments(raw_text)))

        # Network isolation: backend must be internal: true.
        backend_net = "\n".join(networks["backend"])
        self.assertIn("internal: true", backend_net)

        # Steady-state app: non-root, read-only, cap_drop ALL, no-new-privileges, Flyway off, zero migration password.
        app_text = "\n".join(services["app"])
        self.assertIn('user: "10001:10001"', app_text)
        self.assertIn("read_only: true", app_text)
        self.assertIn("cap_drop:", app_text)
        self.assertIn("- ALL", app_text)
        self.assertIn("no-new-privileges:true", app_text)
        self.assertIn('SPRING_FLYWAY_ENABLED: "false"', app_text)
        self.assertIn('WORKBENCH_AUTH_MODE: "${WORKBENCH_AUTH_MODE:-}"', app_text)
        self.assertNotIn("WORKBENCH_MIGRATION_PASSWORD", app_text)
        self.assertNotIn("SPRING_FLYWAY_PASSWORD", app_text)

        # One-shot migrate service: gated by profiles: [migrate], non-root, holds migration password.
        mig_text = "\n".join(services["migrate"])
        self.assertIn("profiles:", mig_text)
        self.assertIn("- migrate", mig_text)
        self.assertIn('user: "10001:10001"', mig_text)
        self.assertIn('SPRING_FLYWAY_ENABLED: "true"', mig_text)
        self.assertIn("WORKBENCH_MIGRATION_PASSWORD", mig_text)

        # Redis: non-root 999:1000 matching /data tmpfs uid/gid so cap_drop ALL never crashes entrypoint.
        redis_text = "\n".join(services["redis"])
        self.assertIn('user: "999:1000"', redis_text)
        self.assertIn("read_only: true", redis_text)
        self.assertIn("cap_drop:", redis_text)
        self.assertIn("- ALL", redis_text)
        self.assertIn("no-new-privileges:true", redis_text)
        self.assertIn("uid=999,gid=1000", redis_text)
        self.assertIn("--requirepass", redis_text)

        # Port exposure: ONLY app may declare `ports:`, and every entry must bind 127.0.0.1.
        for svc_name, svc_lines in services.items():
            in_ports = False
            port_entries: list[str] = []
            for line in svc_lines:
                stripped = line.strip()
                indent = len(line) - len(line.lstrip(" "))
                if indent == 4 and stripped.startswith("ports:"):
                    inline = stripped[len("ports:"):].strip()
                    if inline:
                        port_entries.append(inline)
                        in_ports = False
                    else:
                        in_ports = True
                    continue
                if in_ports and indent <= 4:
                    in_ports = False
                if in_ports:
                    port_entries.append(stripped)
            if svc_name != "app":
                self.assertEqual([], port_entries, f"Service {svc_name} must not publish host ports: {port_entries}")
            else:
                self.assertEqual(1, len(port_entries), f"Expected exactly 1 host port on app, got {port_entries}")
                self.assertRegex(
                    port_entries[0],
                    r"""^-\s*["']?127\.0\.0\.1:""",
                    f"App host port must bind 127.0.0.1 loopback only: {port_entries[0]}",
                )

        # Ensure non-web migration mode (--spring.main.web-application-type=none) is supported by SecurityConfiguration.
        sec_cfg = (ROOT / "backend/src/main/java/io/github/aiops/workbench/security/SecurityConfiguration.java").read_text(encoding="utf-8")
        self.assertIn("@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)", sec_cfg)

    def test_delivery_readme_documents_runbook_migration_and_probes(self):
        text = DELIVERY_README.read_text(encoding="utf-8")
        for needle in ("/actuator/health/liveness", "/actuator/health/readiness", "10001:10001", "--profile migrate", "Revert PR"):
            self.assertIn(needle, text)


if __name__ == "__main__":
    unittest.main()
