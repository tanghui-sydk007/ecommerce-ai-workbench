"""公开只读演示，检查 Shopify 实际返回的市场、语言和图片位置。无账号、无客户数据。"""
import json
import sys
from datetime import datetime, timezone
from pathlib import Path

if __package__:
    from . import workbench_http
else:
    if sys.flags.isolated:
        sys.path.insert(0, str(Path(__file__).resolve().parent))
    import workbench_http

HOST = workbench_http.SHOP_HOST
QUERY = """query @inContext(country: MARKET, language: LANG) {
  localization { country {isoCode} language {isoCode} availableLanguages {isoCode} }
  tray: product(handle:"wire-bay-cable-tray"){ ...Card }
  clips: product(handle:"holdfast-cable-clips"){ ...Card }
}
fragment Card on Product {
  id title handle updatedAt variants(first:10){ nodes {sku id} }
  images(first:3){ nodes {id} }
}"""


def fetch(market, language):
    request = QUERY.replace("MARKET", market).replace("LANG", language)
    raw = json.dumps({"query": request}).encode()
    payload = workbench_http.post_json(workbench_http.STOREFRONT, raw, timeout=25, limit=100000)
    if payload.get("errors") or not payload.get("data"):
        raise RuntimeError("GraphQL 返回不完整，未取得证据")
    return payload["data"]


def inspect(expected, data):
    locale = data["localization"]
    actual = (locale["country"]["isoCode"], locale["language"]["isoCode"])
    print("请求", "/".join(expected), "实际", "/".join(actual), "可用语言",
          [item["isoCode"] for item in locale["availableLanguages"]])
    for k in ["tray", "clips"]:
        product = data.get(k)
        if not product:
            print(k, "未返回商品，待补证")
            continue
        images = [x["id"] for x in product["images"]["nodes"]]
        skus = [x["sku"] for x in product["variants"]["nodes"]]
        print(product["title"], product["id"], "SKU", skus, "图片", images)
        if actual != expected:
            print("市场或语言不符，不能用作目标站点证据")
        elif len(images) < 2:
            print("站点匹配，缺第二张图，不能核实第 2 图")
        else:
            print("站点匹配，仍需核对商品变体、图片内容及观察时间")


if __name__ == "__main__":
    print("Shopify 公开虚构目录", HOST)
    try:
        for target in [("US", "EN"), ("JP", "JA")]:
            page = fetch(*target)
            print("读取时间", datetime.now(timezone.utc).isoformat())
            inspect(target, page)
    except workbench_http.HTTPStatusError as exc:
        sys.exit(str(exc))
    except Exception:
        sys.exit("请求或数据异常，未取得证据。")
