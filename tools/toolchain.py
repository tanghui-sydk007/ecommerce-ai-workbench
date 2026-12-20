"""构建、开发和集成验证共用的工具链。"""

import hashlib
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
WINDOWS = os.name == "nt"
ALLOWED_ENV = {
    "PATH", "PATHEXT", "SYSTEMROOT", "SYSTEMDRIVE", "WINDIR", "COMSPEC", "OS", "SHELL",
    "HOME", "USER", "USERNAME", "USERPROFILE", "HOMEDRIVE", "HOMEPATH", "APPDATA", "LOCALAPPDATA",
    "PROGRAMDATA", "PROGRAMFILES", "PROGRAMFILES(X86)", "PROGRAMW6432", "TEMP", "TMP", "TMPDIR",
    "XDG_RUNTIME_DIR", "XDG_CONFIG_HOME", "XDG_CACHE_HOME", "LANG", "LC_ALL", "LC_CTYPE", "TZ", "TERM", "CI",
    "HTTP_PROXY", "HTTPS_PROXY", "NO_PROXY", "ALL_PROXY", "SSL_CERT_DIR", "SSL_CERT_FILE", "CURL_CA_BUNDLE",
    "DOCKER_HOST", "DOCKER_CONTEXT", "DOCKER_CONFIG", "DOCKER_CERT_PATH", "DOCKER_TLS", "DOCKER_TLS_VERIFY",
    "JAVA_HOME", "MAVEN_USER_HOME", "NODE_EXTRA_CA_CERTS", "NPM_CONFIG_CAFILE", "NPM_CONFIG_CACHE",
    "NPM_CONFIG_USERCONFIG", "NPM_CONFIG_GLOBALCONFIG", "NPM_CONFIG_REGISTRY", "NPM_CONFIG_PROXY",
    "NPM_CONFIG_HTTPS_PROXY", "NPM_CONFIG_NOPROXY",
}


def base_environment() -> dict[str, str]:
    return {key: value for key, value in os.environ.items() if key.upper() in ALLOWED_ENV}


def environment() -> dict[str, str]:
    env = base_environment()
    local_java = ROOT / ".local/dev/java-home"
    if local_java.is_file():
        home = Path(local_java.read_text(encoding="utf-8-sig").strip())
        env["JAVA_HOME"] = str(home)
        if not home.is_absolute() or not Path(java(env)).is_file():
            raise ValueError("请在 .local/dev/java-home 中填写 JDK 21 的绝对路径，或移除此文件使用 JAVA_HOME")
        env["PATH"] = os.pathsep.join(filter(None, (str(home / "bin"), env.get("PATH"))))
    return env


def npm() -> str:
    return "npm.cmd" if WINDOWS else "npm"


def _jdk_tool(env, name):
    command = name + ".exe" if WINDOWS else name
    if home := env.get("JAVA_HOME"):
        return str(Path(home) / "bin" / command)
    return command


def java(env) -> str:
    return _jdk_tool(env, "java")


def maven(env, root: Path) -> list[str]:
    args = [str(root.resolve() / "backend/mvnw.cmd")] if WINDOWS else ["sh", "./mvnw"]
    settings = ROOT / ".local/dev/maven-settings"
    if settings.is_file():
        path = Path(settings.read_text(encoding="utf-8-sig").strip())
        if not path.is_absolute() or not path.is_file():
            raise ValueError("请在 .local/dev/maven-settings 中填写 Maven settings.xml 的绝对路径")
        args.extend(["--global-settings", str(path)])
    return [*args, "-B", "-ntp"]


def _probe(env, args, hint):
    try:
        result = subprocess.run(args, env=env, check=True, capture_output=True, timeout=10,
                                encoding="utf-8", errors="replace")
    except (OSError, subprocess.SubprocessError) as error:
        raise RuntimeError(f"无法执行 {' '.join(args)}，{hint}") from error
    return result.stdout.strip()


def check(env, *, docker: bool, runtime_only: bool = False) -> None:
    if sys.version_info < (3, 12):
        raise RuntimeError("请使用 Python 3.12 或更高版本运行 tools/dev.py")
    jdk_hint = "请安装 JDK 21 并检查 JAVA_HOME 或 .local/dev/java-home"
    runtime = _probe(env, [java(env), "--version"], jdk_hint)
    if not re.match(r"(?:openjdk|java) 21(?:[.+\s-]|$)", runtime):
        raise RuntimeError(jdk_hint)
    if not runtime_only:
        compiler = _probe(env, [_jdk_tool(env, "javac"), "--version"], jdk_hint)
        if not re.match(r"javac 21(?:[.+\s-]|$)", compiler):
            raise RuntimeError(jdk_hint)
        node_hint = "请安装 Node.js 24.x，最低版本为 24.15.0"
        node = _probe(env, ["node", "--version"], node_hint)
        version = re.fullmatch(r"v24\.(\d+)\.\d+", node)
        if not version or int(version[1]) < 15:
            raise RuntimeError(node_hint)
        _probe(env, [npm(), "--version"], "请安装 npm 并检查 PATH")
        if sys.platform.startswith("linux") and not shutil.which("unzip", path=env.get("PATH", "")):
            raise RuntimeError("请安装 unzip，Maven Wrapper 需要它解压已校验的 ZIP 文件")
    if docker:
        compose_hint = "请安装 Docker Compose 2.17 或更高版本"
        compose = _probe(env, ["docker", "compose", "version", "--short"], compose_hint)
        version = re.fullmatch(r"v?(\d+)\.(\d+)(?:\.\d+)?(?:[-+]\S+)?", compose)
        if not version or (int(version[1]), int(version[2])) < (2, 17):
            raise RuntimeError(compose_hint)
        _probe(env, ["docker", "version", "--format", "{{.Server.Version}}"], "请启动 Docker 并检查连接")


def install(env, root: Path, *, clean: bool) -> None:
    frontend = root / "frontend"
    stamp = frontend / "node_modules/.workbench-deps"
    digest = hashlib.sha256((frontend / "package.json").read_bytes() + b"\0"
                            + (frontend / "package-lock.json").read_bytes()).hexdigest()
    if not clean and stamp.is_file() and stamp.read_bytes() == digest.encode("ascii"):
        return
    stamp.unlink(missing_ok=True)
    args = [npm(), "ci"]
    print("+", *args, flush=True)
    subprocess.run(args, cwd=frontend, env=env, check=True)
    stamp.write_text(digest, encoding="ascii")
