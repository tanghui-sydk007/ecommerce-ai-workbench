"""管理工作区的开发服务、一次性集成环境和外部连接。"""

from collections.abc import Iterator
from contextlib import contextmanager
from dataclasses import dataclass, field
import hashlib
import os
from pathlib import Path
import re
import secrets
import subprocess

ROOT = Path(__file__).resolve().parents[1]
PROJECT = "ai-ops-workbench"
CONNECTION = (
    "SPRING_DATASOURCE_URL", "SPRING_DATASOURCE_USERNAME", "SPRING_DATASOURCE_PASSWORD",
    "SPRING_DATA_REDIS_HOST", "SPRING_DATA_REDIS_PORT",
)
FLYWAY = ("SPRING_FLYWAY_USER", "SPRING_FLYWAY_PASSWORD")
REDIS_AUTH = ("SPRING_DATA_REDIS_USERNAME", "SPRING_DATA_REDIS_PASSWORD")


def _checked_port(name: str, value: str) -> str:
    if not re.fullmatch(r"[0-9]{1,5}", value) or not 1 <= int(value) <= 65535:
        raise ValueError(f"{name} 必须是 1 到 65535 之间的端口号")
    return str(int(value))


def port(name: str, default: str) -> str:
    return _checked_port(name, os.getenv(name, default))


def _development_name() -> str:
    root = ROOT.resolve()
    marker = root / ".local/dev/legacy-project"
    if marker.is_file() and Path(marker.read_text(encoding="utf-8-sig").strip()) == root:
        return PROJECT
    suffix = hashlib.sha256(os.path.normcase(str(root)).encode("utf-8")).hexdigest()[:12]
    return f"{PROJECT}-dev-{suffix}"


def _password(key: str, filename: str) -> str:
    if password := os.getenv(key):
        if not password.strip():
            raise ValueError(f"{key} 不能为空白")
        return password
    path = ROOT / ".local/dev" / filename
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    try:
        fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    except FileExistsError:
        password = path.read_text(encoding="utf-8").strip()
        if not password:
            raise ValueError(f".local/dev/{filename} 为空，无法启动数据库")
        return password
    with os.fdopen(fd, "w", encoding="utf-8") as secret:
        password = secrets.token_urlsafe(32)
        secret.write(password)
        return password


@dataclass(frozen=True)
class LocalProject:
    name: str
    temporary: bool
    options: dict[str, str] = field(repr=False)

    def compose(self, *args: str, capture: bool = False) -> subprocess.CompletedProcess[str]:
        command = ["docker", "compose", "--env-file", os.devnull, "-p", self.name, "-f", "compose.yaml", *args]
        print("+", *command, flush=True)
        return subprocess.run(command, cwd=ROOT, env=self.options, check=True, encoding="utf-8",
                              stdout=subprocess.PIPE if capture else None)

    def published_port(self, service: str, target: str) -> str:
        output = self.compose("port", service, target, capture=True).stdout
        host, _, value = output.strip().partition(":")
        if host != "127.0.0.1":
            raise RuntimeError(f"{service} 未绑定到 127.0.0.1")
        return _checked_port(service, value)


def stop(env: dict[str, str]) -> None:
    options = dict(env, WORKBENCH_DB_PASSWORD="unused", WORKBENCH_MIGRATION_PASSWORD="unused")
    LocalProject(_development_name(), False, options).compose("stop")


def _external(verify: bool) -> dict[str, str]:
    migrate = verify or any(key in os.environ for key in FLYWAY)
    keys = CONNECTION + (FLYWAY if migrate else ())
    missing = [key for key in keys if not os.getenv(key, "").strip()]
    if missing:
        raise ValueError("--external 缺少环境变量 " + ", ".join(missing))
    config = {key: os.environ[key] for key in keys + REDIS_AUTH if key in os.environ}
    if any("${" in value for value in config.values()):
        raise ValueError("--external 请直接提供连接参数，不支持 Spring 变量占位符")
    config["SPRING_DATA_REDIS_PORT"] = _checked_port("SPRING_DATA_REDIS_PORT", config["SPRING_DATA_REDIS_PORT"])
    url = re.fullmatch(r"jdbc:postgresql://([\w.-]+|\[[0-9A-Fa-f:]+\])(?::([1-9][0-9]{0,4}))?/([a-zA-Z0-9_-]+)"
                       r"(\?sslmode=(?:disable|allow|prefer|require|verify-ca|verify-full))?",
                       config["SPRING_DATASOURCE_URL"])
    if not url:
        raise ValueError("SPRING_DATASOURCE_URL 需要 PostgreSQL JDBC 地址，请通过独立变量提供账号和密码")
    host, pg, database, query = url.groups()
    if pg:
        _checked_port("SPRING_DATASOURCE_URL", pg)
    if verify:
        if host != "127.0.0.1" or config["SPRING_DATA_REDIS_HOST"] != host or not pg or query:
            raise ValueError("verify --external 仅接受 127.0.0.1、显式端口和无附加参数的 JDBC 地址")
        if database.lower() in ("workbench", "postgres", "template0", "template1"):
            raise ValueError("verify --external 请指定独立测试库，不能使用开发库或系统库")
    if not migrate:
        config["SPRING_FLYWAY_ENABLED"] = "false"
    elif (config["SPRING_DATASOURCE_USERNAME"].strip().casefold() == config["SPRING_FLYWAY_USER"].strip().casefold()
          or config["SPRING_DATASOURCE_PASSWORD"] == config["SPRING_FLYWAY_PASSWORD"]):
        raise ValueError("应用和迁移必须使用不同的数据库账号和密码")
    return config


@contextmanager
def connection(env: dict[str, str], *, verify: bool, external: bool) -> Iterator[dict[str, str]]:
    if external:
        yield _external(verify)
        return
    with local_project(env, temporary=verify) as (_, database):
        yield database


@contextmanager
def local_project(env: dict[str, str], *, temporary: bool) -> Iterator[tuple[LocalProject, dict[str, str]]]:
    """Let isolated checks address their own Compose project without looking up containers by name or port."""
    if temporary:
        name = f"{PROJECT}-verify-{secrets.token_hex(12)}"
        pg = redis = "0"
        password, migration = secrets.token_urlsafe(32), secrets.token_urlsafe(32)
    else:
        name = _development_name()
        pg = port("WORKBENCH_PG_PORT", "15432")
        redis = port("WORKBENCH_REDIS_PORT", "16379")
        if pg == redis:
            raise ValueError("PostgreSQL 与 Redis 不能使用同一个本地端口")
        password = _password("WORKBENCH_DB_PASSWORD", "db-password")
        migration = _password("WORKBENCH_MIGRATION_PASSWORD", "migration-password")
        if password == migration:
            raise ValueError("应用和迁移必须使用不同的数据库密码")
    options = dict(env, WORKBENCH_PG_PORT=pg, WORKBENCH_REDIS_PORT=redis,
                   WORKBENCH_DB_PASSWORD=password, WORKBENCH_MIGRATION_PASSWORD=migration)
    project = LocalProject(name, temporary, options)
    try:
        project.compose("up", "-d", "--wait", "--wait-timeout", "120")
        if project.temporary:
            pg = project.published_port("postgres", "5432")
            redis = project.published_port("redis", "6379")
        yield project, {
            "SPRING_DATASOURCE_URL": f"jdbc:postgresql://127.0.0.1:{pg}/workbench",
            "SPRING_DATASOURCE_USERNAME": "workbench",
            "SPRING_DATASOURCE_PASSWORD": password,
            "SPRING_FLYWAY_USER": "workbench_migrator",
            "SPRING_FLYWAY_PASSWORD": migration,
            "SPRING_DATA_REDIS_HOST": "127.0.0.1",
            "SPRING_DATA_REDIS_PORT": redis,
        }
    finally:
        if project.temporary:
            project.compose("down", "--volumes")
