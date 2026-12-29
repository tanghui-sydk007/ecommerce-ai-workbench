"""AI 运营工作台的本地开发、合包和隔离验收入口。"""

import argparse
from contextlib import contextmanager
import hashlib
import os
from pathlib import Path
import shutil
import socket
import subprocess
import sys
import tempfile
import time
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "tools"))  # python -I 不会把脚本目录加入搜索路径。
import demo
import foundation
import services
import smoke
from smoke import RESOURCES, check_release
import toolchain

HOST = "127.0.0.1"
JAR = Path("backend/target/workbench.jar")


def parse_args(argv):
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    setup = commands.add_parser("setup", help="检查工具链并准备开发依赖")
    setup.add_argument("--no-docker", action="store_true", help="跳过 Docker 检查")
    dev = commands.add_parser("dev", help="增量编译 Java，启动后端和 Vite 热更新")
    commands.add_parser("build", help="干净构建同源 JAR，不依赖 Docker")
    run = commands.add_parser("run", help="构建并运行同源 JAR")
    run.add_argument("--skip-build", action="store_true", help="运行已构建的同源 JAR")
    local = commands.add_parser("demo", help="在一次性数据库中演示交接、固定响应和手工处理")
    local.add_argument("--skip-build", action="store_true", help="使用已构建的同源 JAR")
    local.set_defaults(external=False)
    base = commands.add_parser("foundation", help="在一次性数据库中启动正式认证与三大底座（仅本机回环）")
    base.add_argument("--skip-build", action="store_true", help="使用已构建的同源 JAR")
    base.set_defaults(external=False)
    verify = commands.add_parser("verify", help="独立构建、集成测试并启动成品 JAR 验收")
    verify.add_argument("--report-dir", type=Path, help="导出覆盖率报告的目标目录")
    verify.add_argument("--export-jar", type=Path, help="完整验收后导出同一个 JAR，目标文件必须不存在")
    verify.add_argument("--export-sha256", type=Path, help="与 --export-jar 同用，将验收时的 SHA-256 写入新文件")
    commands.add_parser("stop", help="停止本工作区的开发数据库和缓存，保留数据")
    for cmd in (run, dev, verify):
        cmd.add_argument("--external", action="store_true", help="使用已备好的独立服务，跳过 Docker")
    return parser.parse_args(argv)


def execute(argv, env, cwd):
    print("+", *argv, flush=True)
    subprocess.run(argv, env=env, cwd=cwd, check=True)


def copy_sources(src, dest):
    # 验证时只复制构建输入，避免 npm ci 和 Maven clean 触碰正在使用的开发目录。
    for part in ("backend", "frontend"):
        folder = src / part
        out = dest / part
        out.mkdir(parents=True)
        for item in folder.iterdir():
            if item.name in ("src", "public", ".mvn") and item.is_dir():
                shutil.copytree(item, out / item.name)
            elif item.is_file() and (
                item.name in {"pom.xml", "mvnw", "mvnw.cmd", "package.json", "package-lock.json", "index.html"}
                or item.match("eslint.config.*") or item.match("tsconfig*.json") or item.match("vite.config.*")
            ):
                shutil.copy2(item, out / item.name)
    # Integration tests read the synthetic inputs next to backend/, never from the packaged classpath.
    pack = "AI运营工作台-验收样例.zip"
    with ZipFile(src / pack) as original, ZipFile(dest / pack, "w") as inputs:
        for name in original.namelist():
            if name.startswith("inputs/"):
                inputs.writestr(name, original.read(name))


def build(root, env, db=None):
    # Local launchers run from root. Verification runs Maven in backend/ and the JAR beside itself.
    check_release.check_working_directory(root if db is None else root / "backend")
    scripts = check_release.check_sources(root / RESOURCES)
    toolchain.install(env, root, clean=True)
    for task in ("check", "build"):
        execute([toolchain.npm(), "run", task], env, root / "frontend")
    profile = "-Pweb,integration" if db is not None else "-Pweb"
    execute([*toolchain.maven(env, root), profile, "clean", "verify"], env | (db or {}), root / "backend")
    jar = root / JAR
    check_jar(jar, root=root, cwd=root if db is None else None, env=env, before=scripts)
    if db is not None:
        # Use verify's own artifact and a clean environment without the service settings.
        execute([sys.executable, "-I", "-B", "-X", "utf8",
                 ROOT / "ops/delivery/preview/test_package.py", "-v"], env, root)
    return jar


def check_jar(jar, *, root=None, cwd=None, env=None, before=None, display_baseline=False):
    """Acceptance defaults to smoke.running's cwd. Project launchers specify their actual cwd."""
    java = toolchain.java(toolchain.environment() if env is None else env)
    smoke.check_launch(jar, java, cwd or smoke.working_directory(jar), root=root or ROOT,
                       before=before, display_baseline=display_baseline)


def start_jar(jar, runtime, cwd):
    check_jar(jar, cwd=cwd, env=runtime)
    return child([toolchain.java(runtime), "-jar", str(jar)], runtime, cwd)


def compile_backend(env):
    backend = ROOT / "backend"
    execute([*toolchain.maven(env, ROOT), "compile", "dependency:build-classpath",
             "-DincludeScope=runtime", "-Dmdep.outputFile=target/dev-classpath.txt"], env, backend)
    libs = (backend / "target/dev-classpath.txt").read_text(encoding="utf-8").strip()
    return os.pathsep.join((str(backend / "target/classes"), libs))


def check_classpath(env, classpath, before):
    check_release.verify_compiled(ROOT / RESOURCES, ROOT / "backend/target/classes",
                                  classpath, before, toolchain.java(env))


def checked_compile(env):
    before = check_release.check_sources(ROOT / RESOURCES)
    toolchain.install(env, ROOT, clean=False)
    classpath = compile_backend(env)
    check_classpath(env, classpath, before)
    return classpath, before


@contextmanager
def child(argv, env, cwd):
    process = subprocess.Popen(argv, env=env, cwd=cwd)
    try:
        yield process
    finally:
        if process.poll() is None:
            process.terminate()
            try:
                process.wait(timeout=8)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()


def wait_for_exit(*children):
    # Windows 的无限期 wait 可能让 Python 一直收不到终端中断。
    while True:
        for name, process in children:
            status = process.poll()
            if status is not None:
                if status:
                    raise RuntimeError(f"{name}退出，状态码 {status}")
                return
        time.sleep(0.3)


def launch(jar, runtime):
    print(f"应用启动后访问 http://{HOST}:{runtime['SERVER_PORT']}/，按 Ctrl+C 退出", flush=True)
    with start_jar(jar, runtime, ROOT) as app:
        wait_for_exit(("应用", app))


def require_free(name, port):
    try:
        with socket.socket() as probe:
            probe.bind((HOST, int(port)))
    except OSError as error:
        raise RuntimeError(f"端口 {port} 不可用，请调整 {name}") from error


def develop(env, runtime, classpath, before, web):
    check_release.check_working_directory(ROOT)
    check_classpath(env, classpath, before)
    http = runtime["SERVER_PORT"]
    java = [toolchain.java(env), "-cp", classpath, "io.github.aiops.workbench.WorkbenchApplication"]
    vite = ["node", "node_modules/vite/bin/vite.js", "--host", HOST, "--port", web, "--strictPort"]
    with child(java, runtime, ROOT) as api:
        deadline = time.monotonic() + 90
        while api.poll() is None and time.monotonic() < deadline:
            try:
                with socket.create_connection((HOST, int(http)), timeout=0.5):
                    break
            except OSError:
                time.sleep(0.3)
        else:
            raise RuntimeError("Java 服务未正常启动，请检查上方日志")
        proxy = env | {"WORKBENCH_API_ORIGIN": f"http://{HOST}:{http}"}
        print(f"开发页面 http://{HOST}:{web}/，按 Ctrl+C 退出", flush=True)
        with child(vite, proxy, ROOT / "frontend") as ui:
            wait_for_exit(("前端", ui), ("Java 服务", api))


def export_coverage_reports(root, report_dir):
    dest = Path(report_dir)
    dest.mkdir(parents=True, exist_ok=True)
    for src_rel, dest_name in (
        (Path("backend/target/site/jacoco"), "backend-jacoco"),
        (Path("frontend/coverage"), "frontend-coverage"),
    ):
        src = root / src_rel
        if src.is_dir():
            target = dest / dest_name
            if target.exists():
                shutil.rmtree(target)
            shutil.copytree(src, target)


def jar_digest(path):
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def verify(root, env, *, external=False, report_dir=None, export_jar=None, export_sha256=None):
    """Build into a fresh directory, leaving this exact JAR and its test reports for the caller."""
    if export_sha256 is not None:
        if export_jar is None or export_sha256.resolve() == export_jar.resolve():
            raise ValueError("--export-sha256 需要同时指定不同的 --export-jar 路径")
        if export_sha256.exists():
            raise FileExistsError(f"拒绝覆盖已有摘要 {export_sha256}")
    if export_jar is not None:
        if external:
            raise ValueError("--external 会跳过部分验收，不能与 --export-jar 同用")
        if export_jar.exists():
            raise FileExistsError(f"拒绝覆盖已有成品 {export_jar}")
    # copytree dereferences links, so check before copying or starting temporary services.
    check_release.check_sources(ROOT / RESOURCES)
    for cwd in (root / "backend", smoke.working_directory(root / JAR)):
        if cwd.exists():
            check_release.check_working_directory(cwd)
    with services.connection(env, verify=True, external=external) as db:
        copy_sources(ROOT, root)
        jar = build(root, env, db)
        if export_jar is not None:
            digest = jar_digest(jar)
        if report_dir is not None:
            export_coverage_reports(root, report_dir)
        smoke.verify(jar, toolchain.java(env), env | db)
        if not external:
            foundation.verify(jar, toolchain.java(env), env | db)
            demo.verify(jar, toolchain.java(env), env | db)
    if export_jar is not None:
        # Stage on the destination filesystem so the final link cannot overwrite a prior release.
        with tempfile.TemporaryDirectory(dir=export_jar.parent) as staging:
            copy = Path(staging) / jar.name
            shutil.copyfile(jar, copy)
            if jar_digest(copy) != digest:
                raise RuntimeError("导出文件与验收的 JAR 摘要不一致")
            os.link(copy, export_jar)
        if export_sha256 is not None:
            # Hand off the digest checked above, without reading the exported path again.
            with export_sha256.open("xb") as target:
                target.write(digest.encode("ascii"))
        print(f"已验收 JAR SHA-256 {digest}", flush=True)
    return jar


def main(argv=None):
    args = parse_args(argv)
    if args.command == "stop":
        return services.stop(toolchain.base_environment())
    env = toolchain.environment()
    if args.command == "setup":
        toolchain.check(env, docker=not args.no_docker)
        checked_compile(env)
        print("开发依赖已就绪")
        return
    if args.command == "build":
        toolchain.check(env, docker=False)
        build(ROOT, env)
        return

    skip = args.command in ("run", "demo", "foundation") and args.skip_build
    toolchain.check(env, docker=not args.external, runtime_only=skip)
    if args.command == "verify":
        with tempfile.TemporaryDirectory(prefix="workbench-verify-") as tmp:
            verify(Path(tmp), env, external=args.external, report_dir=args.report_dir,
                   export_jar=args.export_jar, export_sha256=args.export_sha256)
        print("独立构建、集成测试和成品验收通过，验证目录已清理")
        return

    port = services.port("SERVER_PORT", "18080")
    if args.command in ("demo", "foundation"):
        require_free("SERVER_PORT", port)
    if args.command == "dev":
        web = services.port("WORKBENCH_WEB_PORT", "5173")
        if web == port:
            raise ValueError("前端和 Java 服务不能使用相同端口")
        for name, selected in (("SERVER_PORT", port), ("WORKBENCH_WEB_PORT", web)):
            require_free(name, selected)
        check_release.check_working_directory(ROOT)
        classpath, before = checked_compile(env)
    elif skip:
        check_jar(ROOT / JAR, cwd=ROOT, env=env)
    else:
        build(ROOT, env)
    with services.connection(env, verify=args.command in ("demo", "foundation"), external=args.external) as db:
        runtime = env | db | {"SERVER_ADDRESS": HOST, "SERVER_PORT": port}
        if args.command == "dev":
            develop(env, runtime, classpath, before, web)
        elif args.command == "demo":
            runtime.update(demo.settings())
            with start_jar(ROOT / JAR, runtime, ROOT) as app:
                smoke._wait_for_readiness(app, int(port))
                smoke._get(int(port), "/api/demo/desk", expected=401)
                demo.instructions(runtime)
                wait_for_exit(("应用", app))
        elif args.command == "foundation":
            runtime.update(foundation.settings())
            with start_jar(ROOT / JAR, runtime, ROOT) as app:
                smoke._wait_for_readiness(app, int(port))
                smoke._get(int(port), "/api/v1/auth/me", expected=401)
                foundation.instructions(runtime)
                wait_for_exit(("应用", app))
        else:
            launch(ROOT / JAR, runtime)


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        sys.exit(130)
    except subprocess.CalledProcessError as error:
        sys.exit(error.returncode)
    except (ValueError, OSError, RuntimeError) as error:
        sys.exit(str(error))
