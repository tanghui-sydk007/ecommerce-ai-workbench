"""向两个固定端点发送 JSON，沿用系统代理与默认 TLS 信任。"""
import json
from urllib.error import HTTPError
from urllib.request import HTTPRedirectHandler, Request, build_opener

DEEPSEEK = "https://api.deepseek.com/chat/completions"
SHOP_HOST = "desks-and-accessories-desk.mock.shop"
STOREFRONT = f"https://{SHOP_HOST}/api"


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


class HTTPStatusError(RuntimeError):
    def __init__(self, status):
        super().__init__(f"HTTP {status}")


def post_json(url, raw, *, timeout, limit, key=None):
    if url not in (DEEPSEEK, STOREFRONT) or (url == DEEPSEEK) != (key is not None):
        raise ValueError("目标或授权方式不符。")
    request = Request(url, data=raw, headers={"Content-Type": "application/json"}, method="POST")
    if key is not None:
        request.add_unredirected_header("Authorization", "Bearer " + key)
    try:
        with build_opener(NoRedirect).open(request, timeout=timeout) as response:
            if response.status != 200:
                raise HTTPStatusError(response.status)
            data = response.read(limit + 1)
    except HTTPError as exc:
        exc.close()
        raise HTTPStatusError(exc.code) from None
    except HTTPStatusError:
        raise
    except Exception:
        raise RuntimeError("HTTPS 请求失败。") from None
    if len(data) > limit or (key is not None and key.encode() in data):
        raise ValueError("返回内容异常。")
    return json.loads(data)
