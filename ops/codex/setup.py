"""为 Codex Cloud 的 Linux x86_64 工作区准备依赖，可选执行独立验收。"""

import argparse
import hashlib
import os
from pathlib import Path
import platform
import re
import shutil
import stat
import subprocess
import sys
import tarfile
import tempfile
from urllib.parse import urlsplit
from urllib.request import getproxies_environment, proxy_bypass_environment, urlopen

ROOT = Path(__file__).resolve().parents[2]
LOCAL = ROOT / ".local/dev"
TRUST = Path("/etc/ssl/certs/java/cacerts")
URL = ("https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.13%2B9/"
       "OpenJDK21U-jdk_x64_linux_hotspot_21.0.13_9.tar.gz")
SHA256 = "d7f5d5cf865a2902b70ff549b97586a7d3f234e016f041ab447ea740c7d66d1c"


def create_once(path, text):
    with tempfile.TemporaryDirectory(dir=LOCAL) as tmp:
        data = Path(tmp) / "new"
        data.write_text(text + "\n", encoding="utf-8")
        data.chmod(0o600)
        try:
            os.link(data, path)
        except FileExistsError:
            if path.is_symlink() or not path.is_file() or path.read_bytes() != data.read_bytes():
                sys.exit(f"已有不同配置，请检查 {path.name}")


def full_jdk(home):
    try:
        for tool, version in (("java", r"(?:openjdk|java)"), ("javac", "javac")):
            result = subprocess.check_output([home / "bin" / tool, "--version"], timeout=10,
                                             stderr=subprocess.DEVNULL, env={}, text=True)
            if not re.match(version + r" 21(?:[.+\s-]|$)", result):
                return False
        return (home / "jmods/jdk.compiler.jmod").is_file()
    except (OSError, subprocess.SubprocessError):
        return False


def prepare_java():
    pointer = LOCAL / "java-home"
    if pointer.is_file():
        return
    if current := os.environ.get("JAVA_HOME"):
        home = Path(current)
    elif java := shutil.which("java"):
        home = Path(java).resolve().parents[1]
    else:
        home = None
    if home and home.is_absolute() and full_jdk(home):
        return
    dest = LOCAL / "jdk-21.0.13+9"
    if dest.is_symlink():
        sys.exit("私有 JDK 目录不能是符号链接")
    if not dest.exists():
        print("准备 Eclipse Temurin 21.0.13+9", flush=True)
        with tempfile.TemporaryDirectory(dir=LOCAL) as tmp:
            download = Path(tmp) / "jdk.tar.gz"
            with urlopen(URL, timeout=120) as response, download.open("wb") as file:
                shutil.copyfileobj(response, file)
            with download.open("rb") as archive:
                if hashlib.file_digest(archive, "sha256").hexdigest() != SHA256:
                    sys.exit("Temurin SHA-256 校验失败")
            with tarfile.open(download) as package:
                package.extractall(tmp, filter="data")
            jdk = Path(tmp) / dest.name
            if TRUST.is_file():
                (jdk / "lib/security/jssecacerts").symlink_to(TRUST)
            if not full_jdk(jdk):
                sys.exit("下载的 Temurin 无法运行 java 或 javac")
            jdk.rename(dest)
    elif not full_jdk(dest):
        sys.exit("工作区中的 Temurin 不完整，请检查 .local/dev")
    create_once(pointer, str(dest))


def prepare_proxy():
    pointer = LOCAL / "maven-settings"
    proxies = getproxies_environment()
    address = proxies.get("https") or proxies.get("http")
    settings = LOCAL / "codex-settings.xml"
    if pointer.is_file() and pointer.read_text("utf-8-sig").strip() != str(settings):
        return
    if not address or proxy_bypass_environment("repo.maven.apache.org", proxies):
        if pointer.is_file():
            sys.exit("云端代理已停用，请检查 .local/dev/maven-settings")
        return
    try:
        proxy = urlsplit(address)
        port = proxy.port or (443 if proxy.scheme == "https" else 80)
        host = proxy.hostname or ""
        if (proxy.scheme not in ("http", "https") or not re.fullmatch(r"[a-zA-Z0-9.:-]+", host)
                or proxy.username is not None or proxy.path not in ("", "/") or proxy.query or proxy.fragment):
            raise ValueError
    except ValueError:
        sys.exit("仅支持无凭据的 HTTP(S) 代理，其他情况请使用已有的 Maven 配置")
    create_once(settings, f"""<settings><proxies><proxy>
  <id>codex</id><active>true</active><protocol>{proxy.scheme}</protocol>
  <host>{host}</host><port>{port}</port>
  <nonProxyHosts>localhost|127.*|[::1]</nonProxyHosts>
</proxy></proxies></settings>""")
    create_once(pointer, str(settings))


def prepare_sql():
    name = "ops/init-roles.sql"
    path = ROOT / name
    if path.parent.is_symlink() or not stat.S_ISREG(path.lstat().st_mode):
        sys.exit("初始化 SQL 必须为工作区普通文件")
    with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), "rb") as file:
        info = os.fstat(file.fileno())
        if stat.S_IMODE(info.st_mode) != 0o600:
            return
        tree = subprocess.check_output(["git", "ls-tree", "HEAD", "--", name], cwd=ROOT).split()
        index = subprocess.check_output(["git", "ls-files", "--stage", "--", name], cwd=ROOT).split()
        if (not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or info.st_uid != os.getuid()
                or tree[:2] != [b"100644", b"blob"]
                or index[:3] != [b"100644", tree[2], b"0"]
                or file.read() != subprocess.check_output(["git", "cat-file", "blob", tree[2]], cwd=ROOT)):
            sys.exit("初始化 SQL 与 HEAD 不符，保留原权限")
        os.fchmod(file.fileno(), 0o644)


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    mode = cli.add_mutually_exclusive_group()
    mode.add_argument("--verify", action="store_true", help="准备完成后运行 tools/dev.py verify")
    mode.add_argument("--no-docker", action="store_true", help="仅准备编译依赖")
    args = cli.parse_args()
    if sys.platform != "linux" or platform.machine() != "x86_64" or sys.version_info < (3, 12):
        cli.error("需要 Linux x86_64 和 Python 3.12 以上")
    if any(path.is_symlink() for path in (LOCAL.parent, LOCAL, LOCAL / "java-home", LOCAL / "maven-settings")):
        cli.error("请使用工作区内的 .local/dev 目录")
    LOCAL.mkdir(mode=0o700, parents=True, exist_ok=True)
    if not args.no_docker:
        prepare_sql()
    prepare_proxy()
    prepare_java()
    dev = [sys.executable, "-I", "-B", "-X", "utf8", "tools/dev.py"]
    setup = [*dev, "setup"]
    if args.no_docker:
        setup.append("--no-docker")
    subprocess.run(setup, cwd=ROOT, check=True)
    if args.verify:
        subprocess.run([*dev, "verify"], cwd=ROOT, check=True)


if __name__ == "__main__":
    try:
        main()
    except subprocess.CalledProcessError as exc:
        sys.exit(exc.returncode)
    except (OSError, tarfile.TarError):
        sys.exit("准备失败，请检查网络、Temurin 下载和工作区权限")
