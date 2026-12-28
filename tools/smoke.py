"""在临时回环端口验证打包后的可执行 JAR。"""

from contextlib import closing, contextmanager
from html.parser import HTMLParser
from http.client import HTTPConnection, HTTPException
import json
from pathlib import Path
import socket
import subprocess
import sys
import time
from zipfile import BadZipFile

ROOT = Path(__file__).resolve().parents[1]
RESOURCES = Path("backend/src/main/resources")
sys.path.insert(0, str(ROOT / "ops/delivery"))
from preview import check_release

HOST = "127.0.0.1"
START_TIMEOUT = 60


class _Home(HTMLParser):
    def __init__(self):
        super().__init__()
        self.assets = {}

    def handle_starttag(self, tag, attrs):
        fields = dict(attrs)
        path = fields.get("src") or fields.get("href")
        if path and path.startswith("/assets/"):
            self.assets[path] = fields.get("rel") if tag == "link" else tag


def _get(port, path, expected=200):
    label = path.partition("?")[0]
    try:
        with closing(HTTPConnection(HOST, port, timeout=5)) as connection:
            connection.request("GET", path)
            with connection.getresponse() as response:
                if response.status != expected:
                    raise RuntimeError(f"JAR GET {label} 预期 HTTP {expected}，实际 HTTP {response.status}")
                return response.headers.get_content_type(), response.read()
    except (OSError, HTTPException) as error:
        raise RuntimeError(f"JAR GET {label} 失败（{type(error).__name__}）") from None


def _probe(port, group):
    path = f"/actuator/health/{group}"
    _, body = _get(port, path)
    try:
        health = json.loads(body)
    except ValueError:
        raise RuntimeError(f"JAR GET {path} 未返回有效 JSON") from None
    if health != {"status": "UP"}:
        raise RuntimeError(f"JAR GET {path} 应只返回 UP 状态")


def _wait_for_readiness(process, port):
    deadline = time.monotonic() + START_TIMEOUT
    while True:
        if (code := process.poll()) is not None:
            raise RuntimeError(f"JAR 在就绪前退出，退出码 {code}")
        try:
            _probe(port, "readiness")
            return
        except RuntimeError as error:
            if time.monotonic() >= deadline:
                raise RuntimeError(f"JAR 在 {START_TIMEOUT} 秒内未就绪。{error}") from None
        time.sleep(0.25)


def _check_home(port):
    mime, body = _get(port, "/")
    page = _Home()
    page.feed(body.decode("utf-8"))
    page.close()
    if mime != "text/html" or not {"script", "stylesheet"}.issubset(page.assets.values()):
        raise RuntimeError("JAR 首页应为 HTML 并引用 /assets/ 下的脚本和样式表")
    for path, kind in page.assets.items():
        mime, data = _get(port, path)
        if (not data.strip() or mime == "text/html"
                or kind == "script" and mime not in ("application/javascript", "text/javascript")
                or kind == "stylesheet" and mime != "text/css"):
            raise RuntimeError(f"JAR 首页资源为空或类型错误，路径为 {path.partition('?')[0]}")


def working_directory(jar: Path) -> Path:
    return jar.resolve().parent


def check_launch(jar, java, cwd, *, root=ROOT, before=None, display_baseline=False):
    """Use the same launch contract both before service setup and at every process start."""
    check_release.check_working_directory(cwd)
    try:
        if display_baseline:
            return check_release.verify_display_baseline(jar, java)
        resources = root / RESOURCES
        scripts = check_release.check_sources(resources)
        if before is not None and scripts != before:
            raise ValueError("构建期间迁移资源发生变化")
        check_release.verify_build(resources, jar, scripts, java=java)
    except (BadZipFile, FileNotFoundError) as exc:
        raise RuntimeError("找不到完整的同源 JAR 或资源，请先运行 python tools/dev.py build") from exc


@contextmanager
def running(jar: Path, java: str, env: dict[str, str], *, display_baseline=False):
    cwd = working_directory(jar)
    check_launch(jar, java, cwd, display_baseline=display_baseline)
    jar = jar.resolve()
    with socket.socket() as listener:
        listener.bind((HOST, 0))
        port = listener.getsockname()[1]
    command = [java, "-jar", str(jar), f"--server.address={HOST}", f"--server.port={port}"]
    process = subprocess.Popen(command, cwd=cwd, env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    try:
        _wait_for_readiness(process, port)
        yield port
    finally:
        if process.poll() is None:
            process.terminate()
        try:
            process.wait(timeout=10)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()


def verify(jar: Path, java: str, env: dict[str, str]) -> None:
    with running(jar, java, env) as port:
        _check_home(port)
        _probe(port, "liveness")
        _probe(port, "cache")
        for path in ("/actuator/health", "/actuator/env", "/api/private", "/api/demo/desk",
                     "/api/v1/auth/me", "/api/v1/ai/capabilities", "/api/v1/connectors/connections"):
            _get(port, path, expected=403)
    print("JAR 冒烟通过，已检查首页、静态资源、三项健康探针和受限路径。", flush=True)
