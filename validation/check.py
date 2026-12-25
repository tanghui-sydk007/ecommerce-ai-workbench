"""默认离线核验。仅 --deepseek-pilot 会额外发送一次合成试调。"""
import json
import os
import sys
from pathlib import Path
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
RECEIPTS = ROOT / ".local" / "validation"
REQUIRED = (
    "AI运营工作台-PRD.md", "prototype/index.html", "prototype/thickness.js", "validation/materials.json",
    "prototype/capabilities/index.html", "prototype/capabilities/center.js",
    "prototype/capabilities/center.css", "prototype/capabilities/assets/banner.png",
    "prototype/capabilities/assets/product.png",
    "validation/answers.json", "validation/sample.py", "validation/replay.py",
    "validation/workbench_http.py", "validation/storefront.py",
)


def check_archive(path):
    with ZipFile(path) as pack:
        # replay.verify 逐项核对 SHA-256。这里补查清单覆盖范围和题目、答案的对应关系。
        names = [line.split()[1] for line in pack.read("SHA256SUMS.txt").decode().splitlines()]
        files = sorted(names + ["SHA256SUMS.txt"])
        if not (len(set(names)) == len(names) == 14) or files != sorted(pack.namelist()):
            raise ValueError("验收包清单不完整。")
        for prefix, expected in (("", 32), ("additional-", 36)):
            data = json.loads(pack.read(f"inputs/{prefix}cases.json"))
            cases = data["cases"] if prefix else data
            answers = json.loads(pack.read(f"judging/{prefix}expected.json"))["cases"]
            ids = {item["id"] for item in cases}
            if not (len(cases) == len(answers) == len(ids) == expected) or ids != {item["id"] for item in answers}:
                raise ValueError("验收样例题量或答案编号不符。")


def main(args):
    if args not in ([], ["--deepseek-pilot"]):
        print("python -I -B -X utf8 validation/check.py [--deepseek-pilot]", file=sys.stderr)
        return 2
    stage = "核心文件"
    try:
        for name in REQUIRED:
            path = ROOT / name
            if not path.is_file() or not path.stat().st_size:
                print("缺少或空白的核心文件", name, file=sys.stderr)
                return 1
        if __package__:
            from . import r1a, r1b, replay, sample
        else:
            if str(ROOT / "validation") not in sys.path:
                sys.path.insert(0, str(ROOT / "validation"))
            import replay
            import r1a
            import r1b
            import sample

        stage = "合成题与参考答案"
        if sample.main([]) != 0:
            return 1
        stage = "验收样例包与回放"
        check_archive(replay.ARCHIVE)
        stage = "R1A 验收入口"
        print(f"R1A 已关联 {len(r1a.plan())} 条检查入口。这里只核对范围，未执行集成和浏览器验收。")
        stage = "R1B 验收入口"
        print(f"R1B 已关联 {len(r1b.plan())} 条检查入口（含 R1A 46 条与 R1B 16 条）。这里只核对范围，未执行集成和浏览器验收。")
        stage = "验收样例包与回放"
        replay.verify()
        print("离线检查通过。验收包 14 项校验通过，基础题 32 道、补充题 36 道，未向外部服务发送请求。")
        if not args:
            return 0
        key = os.environ.get("DEEPSEEK_API_KEY", "")
        if not key.strip():
            print("未设置 DEEPSEEK_API_KEY，未发起试调。", file=sys.stderr)
            return 1
        stage = "试调所需的单行 DEEPSEEK_API_KEY 与 .local/validation/ 回执目录"
        if RECEIPTS.resolve() != RECEIPTS:
            print("回执目录指向其他位置，未发起试调。", file=sys.stderr)
            return 1
        return sample.run("pilot", RECEIPTS, key, portable=True)
    except FileExistsError:
        print(".local/validation/ 已有试调记录或路径冲突，禁止自动重跑。", file=sys.stderr)
    except Exception:
        print("验证停止，请检查" + stage + "。", file=sys.stderr)
    return 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
