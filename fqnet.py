#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""番茄小说移动端协议层：设备注册 / 签名 / 正文解密。

为什么需要这一层
----------------
网页端（fanqienovel.com）对锁定章只给 ~8% 试读，`/api/reader/full` 又带
bdturing 滑块。全文只能在**移动端 App 的接口**上拿：
GET /reading/reader/batch_full/v，但该接口对每个请求校验 X-Helios / X-Medusa
签名头——这两个是 libmetasec_ml.so 里一个自定义字节码 VM 算的，纯静态分析走不通。

所以本模块把签名交给本地 unidbg 服务（vendor/unidbg-boot-server-*.jar，模拟那个
so），其余全部自己实现：设备注册、参数拼装、register_key、AES 解密、gzip 解包。

字节序 / 密钥等常量来自对 libmetasec_ml.so 的逆向，多个独立仓库一致。
"""
from __future__ import annotations

import base64
import gzip
import hashlib
import json
import random
import re
import secrets
import time
import uuid
from dataclasses import dataclass, field, asdict
from pathlib import Path

import requests
from Crypto.Cipher import AES
from Crypto.Util.Padding import pad, unpad

# ---- 常量 -----------------------------------------------------------------

# register_key 的固定 AES-128 密钥（Dlmily / autobcb / linzj 三处一致）
REG_KEY = "ac25c67ddd8f38c1b37a2348828e222e"

# 正文网关。b / c / lf 三个 host 都活着，签名不绑 host。
API_HOST = "https://api5-normal-sinfonlineb.fqnovel.com"
# 设备注册网关（免签）
REGISTER_URL = "https://log5-applog.fqnovel.com/service/2/device_register/"
# 网页端的目录接口，免签，用来省掉一次签名请求
WEB_DIRECTORY = "https://fanqienovel.com/api/reader/directory/detail"

AID = "1967"
VERSION_CODE = "68132"
VERSION_NAME = "6.8.1.32"
PACKAGE = "com.dragon.read.oversea.gp"
CHANNEL = "googleplay"

# batch_full 一次最多塞多少章。实测 100 章请求体很小，但保守取 30 降低风控概率。
BATCH_SIZE = 30

_HTML_TAG = re.compile(r"<[^>]+>")
# 正文里常混着整段 <style>，直接去标签会把 CSS 当正文，必须整块丢掉
_STYLE_BLOCK = re.compile(r"(?is)<(script|style)\b[^>]*>.*?</\1\s*>")
_ENTITIES = (("&nbsp;", " "), ("&amp;", "&"), ("&lt;", "<"),
             ("&gt;", ">"), ("&quot;", '"'), ("&#39;", "'"))

# 本机有全局代理时 requests 会连 127.0.0.1 也走代理，连字节域名还会被风控。
# 注意只设 http/https 不够：ALL_PROXY=socks:// 会直接抛 Missing dependencies。
NO_PROXY = {"http": None, "https": None, "all": None, "no_proxy": "*"}


class FqError(Exception):
    """本模块所有异常的基类。"""


class SignerDown(FqError):
    """本地 unidbg 签名服务不可用。"""


class ApiRejected(FqError):
    """网关接受了请求但拒绝服务（典型表现：HTTP 200 + 空 body）。"""


# ---- 正文清洗 -------------------------------------------------------------

def html_to_text(html: str) -> str:
    """正文 HTML 转纯文本，保留段落分隔。"""
    html = _STYLE_BLOCK.sub("", html or "")
    html = re.sub(r"(?i)<br\s*/?>", "\n", html)
    html = re.sub(r"(?i)</p\s*>", "\n", html)
    text = _HTML_TAG.sub("", html)
    for a, b in _ENTITIES:
        text = text.replace(a, b)
    return "\n".join(line.strip() for line in text.splitlines() if line.strip())


# ---- 设备 -----------------------------------------------------------------

@dataclass
class Device:
    """一台伪造的 Android 设备。字段名对应 device_register 的 payload。"""
    android_id: str
    openudid: str
    clientudid: str
    sig_hash: str
    ipv6: str
    device_brand: str
    device_type: str
    os_version: str
    os_api: int
    release_build: str
    rom_version: str
    rom: str
    resolution: str
    dpi: int
    display_density: str
    host_abi: str
    cpu_abi: str
    cdid: str
    req_id: str
    apk_first_install_time: int
    install_id: str = ""
    device_id: str = ""
    gen_time: int = 0

    @property
    def user_agent(self) -> str:
        return (f"com.dragon.read.oversea.gp/{VERSION_CODE} "
                f"(Linux; U; Android {self.os_version}; zh_CN; {self.device_type}; "
                f"Build/{self.rom_version.split('+')[0]};tt-ok/3.12.13.4-tiktok)")

    @property
    def cookie(self) -> str:
        return (f"store-region=cn-zj; store-region-src=did; "
                f"install_id={self.install_id}")

    @classmethod
    def random(cls) -> "Device":
        brands = {
            "Xiaomi": ["22081212C", "2304FPN6DC", "M2102K1AC", "RedmiK50"],
            "HUAWEI": ["ANA-AN00", "ELS-AN00", "TAS-AL00", "WLZ-AN00"],
            "OPPO": ["CPH2371", "PDSM00", "PGJM10", "PEQM00"],
            "vivo": ["V2197A", "PD2186", "X90", "S15"],
            "OnePlus": ["LE2100", "MT2110", "PJZ110", "OnePlus9"],
            "Samsung": ["SM-G9980", "SM-G9910", "SM-A5260", "GalaxyS23"],
        }
        versions = [("12", 32, "V417IR"), ("13", 33, "V433IR"),
                    ("11", 30, "V394IR"), ("14", 34, "V451IR")]
        screens = [("2400*1080", 480, "xxhdpi"), ("2340*1080", 440, "xxhdpi"),
                   ("1920*1080", 480, "xxhdpi"), ("3200*1440", 640, "xxxhdpi")]
        abis = ["arm64-v8a", "armeabi-v7a"]

        brand = random.choice(list(brands))
        model = random.choice(brands[brand])
        ver, api, rel = random.choice(versions)
        res, dpi, dens = random.choice(screens)
        android_id = secrets.token_hex(8)
        now = int(time.time() * 1000)

        return cls(
            android_id=android_id,
            openudid=hashlib.sha1(android_id.encode()).hexdigest()[:16],
            clientudid=str(uuid.uuid4()),
            sig_hash=secrets.token_hex(16),
            ipv6=("2001:" + ":".join(f"{random.randint(0, 0xffff):x}" for _ in range(7))),
            device_brand=brand,
            device_type=model,
            os_version=ver,
            os_api=api,
            release_build=f"{rel}_20171120",
            rom_version=f"{rel}+release-keys",
            rom=f"V{random.randint(1414, 1420)}IR",
            resolution=res,
            dpi=dpi,
            display_density=dens,
            host_abi=random.choice(abis),
            cpu_abi=random.choice(abis),
            cdid=str(uuid.uuid4()),
            req_id=str(uuid.uuid4()),
            apk_first_install_time=now - random.randint(86400000, 31536000000),
            gen_time=now,
        )

    # -- 持久化 --

    def save(self, path: Path) -> None:
        Path(path).write_text(json.dumps(asdict(self), ensure_ascii=False, indent=1),
                              encoding="utf-8")

    @classmethod
    def load(cls, path: Path) -> "Device":
        return cls(**json.loads(Path(path).read_text(encoding="utf-8")))


# ---- 本地签名服务 ---------------------------------------------------------

class Signer:
    """代理到本地 unidbg 签名服务（vendor/unidbg-boot-server-*.jar）。"""

    def __init__(self, base: str = "http://127.0.0.1:8099", timeout: float = 60.0):
        self.base = base.rstrip("/")
        self.timeout = timeout
        self.session = requests.Session()
        self.session.proxies = NO_PROXY

    def alive(self) -> bool:
        try:
            r = self.session.get(f"{self.base}/api/fq-signature/health", timeout=5)
            return r.status_code == 200
        except requests.RequestException:
            return False

    def sign(self, url: str, headers: dict[str, str]) -> dict[str, str]:
        """返回签名头（X-Helios / X-Medusa / X-Argus ...），失败抛 SignerDown。

        注意端点用 `generateSignatureWithMap`（收 JSON 对象）；`generateSignature`
        收的是 `key\\r\\nvalue\\r\\n` 拼成的**字符串**，传 Map 会 500。
        """
        try:
            r = self.session.post(
                f"{self.base}/api/fq-signature/generateSignatureWithMap",
                json={"url": url, "headerMap": headers},
                timeout=self.timeout)
        except requests.RequestException as e:
            raise SignerDown(f"签名服务连不上（{self.base}）：{e}") from e
        if r.status_code != 200:
            raise SignerDown(f"签名服务返回 HTTP {r.status_code}: {r.text[:200]}")
        data = r.json()
        if not data or "error" in data:
            raise SignerDown(f"签名服务报错：{data}")
        # 只留签名头，避免把服务端自己的头混进真实请求
        return {k: v for k, v in data.items() if k.lower().startswith("x-")}


# ---- 客户端 ---------------------------------------------------------------

@dataclass
class FullChapter:
    item_id: str
    title: str
    content: str
    order: int = 0
    complete: bool = True


class FqClient:
    """移动端全文客户端：注册设备 → 签名 → batch_full → 解密。"""

    def __init__(self, device: Device, signer: Signer,
                 min_interval: float = 0.6, timeout: float = 30.0, verbose: bool = True):
        self.device = device
        self.signer = signer
        self.min_interval = min_interval
        self.timeout = timeout
        self.verbose = verbose
        self._last = 0.0
        self._key: str | None = None
        self.session = requests.Session()
        self.session.proxies = NO_PROXY

    def _log(self, msg: str) -> None:
        if self.verbose:
            print(msg)

    def _throttle(self) -> None:
        wait = self.min_interval - (time.monotonic() - self._last)
        if wait > 0:
            time.sleep(wait + random.uniform(0, 0.2))
        self._last = time.monotonic()

    # -- 设备注册（免签）--

    def register(self) -> Device:
        """向字节上报设备信息，拿到真正的 device_id / install_id。"""
        d = self.device
        d.gen_time = int(time.time() * 1000)
        header = {
            "display_name": "番茄小说", "aid": 1967, "channel": CHANNEL,
            "package": PACKAGE, "app_version": VERSION_NAME,
            "version_code": int(VERSION_CODE), "update_version_code": int(VERSION_CODE),
            "manifest_version_code": int(VERSION_CODE), "app_version_minor": VERSION_NAME,
            "sdk_version": "3.7.0-rc.25-fanqie-xiaoshuo-opt", "sdk_target_version": 29,
            "git_hash": "5b6a0d3", "sdk_flavor": "china", "guest_mode": 0,
            "is_system_app": 0, "pre_installed_channel": "", "not_request_sender": 0,
            "os": "Android", "os_version": d.os_version, "os_api": d.os_api,
            "device_model": d.device_type, "device_brand": d.device_brand,
            "device_manufacturer": d.device_brand, "cpu_abi": d.cpu_abi,
            "release_build": d.release_build, "density_dpi": d.dpi,
            "display_density": d.display_density, "resolution": d.resolution.replace("*", "x"),
            "language": "zh", "timezone": 8, "access": "wifi", "rom": d.rom,
            "rom_version": d.rom_version.replace("+", " "), "cdid": d.cdid,
            "sig_hash": d.sig_hash, "openudid": d.openudid, "clientudid": d.clientudid,
            "ipv6_list": [{"type": "client_anpi", "value": d.ipv6}],
            "region": "CN", "tz_name": "Asia/Shanghai", "tz_offset": 28800,
            "sim_serial_number": [], "oaid_may_support": False, "req_id": d.req_id,
            "device_platform": "android",
            "custom": {"host_bit": 64, "account_region": "cn", "dragon_device_type": "phone"},
            "apk_first_install_time": d.apk_first_install_time,
        }
        payload = {"magic_tag": "ss_app_log", "header": header, "_gen_time": d.gen_time}
        # 实测：body 必须发**纯 JSON**。用 gzip + `log-encode-type: gzip` 会被
        # 网关拒掉（返回 device_id=0），虽然 App 自己就是 gzip 发的。
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")

        params = {"aid": AID, "version_code": VERSION_CODE, "channel": CHANNEL,
                  "package": PACKAGE, "_rticket": d.gen_time,
                  "use_store_region_cookie": "1", "okhttp_version": "4.2.137.76-fanqie"}
        headers = {
            "Content-Type": "application/json", "Accept-Encoding": "gzip",
            "x-ss-req-ticket": str(d.gen_time),
            "x-vc-bdturing-sdk-version": "3.7.2.cn",
            "User-Agent": d.user_agent, "Cookie": d.cookie,
        }
        r = self.session.post(REGISTER_URL, params=params, data=body,
                              headers=headers, timeout=self.timeout)
        if r.status_code != 200:
            raise FqError(f"设备注册 HTTP {r.status_code}: {r.text[:200]}")
        raw = r.content
        if raw[:2] == b"\x1f\x8b":
            raw = gzip.decompress(raw)
        data = json.loads(raw)
        d.device_id = str(data.get("device_id") or "")
        d.install_id = str(data.get("install_id") or "")
        if not d.device_id or d.device_id == "0":
            raise FqError(f"设备注册没拿到 device_id：{json.dumps(data)[:300]}")
        return d

    # -- 请求基础设施 --

    def _base_params(self) -> dict[str, str]:
        d = self.device
        now = int(time.time() * 1000)
        return {
            "aid": AID, "app_name": "novelapp", "version_code": VERSION_CODE,
            "version_name": VERSION_NAME, "device_platform": "android", "os": "android",
            "ssmix": "a", "device_type": d.device_type, "device_brand": d.device_brand,
            "language": "zh", "os_api": str(d.os_api), "os_version": d.os_version,
            "manifest_version_code": VERSION_CODE, "resolution": d.resolution,
            "dpi": str(d.dpi), "update_version_code": VERSION_CODE,
            "_rticket": str(now), "host_abi": d.host_abi, "dragon_device_type": "phone",
            "pv_player": VERSION_CODE, "compliance_status": "0",
            "need_personal_recommend": "1", "player_so_load": "1",
            "is_android_pad_screen": "0", "rom_version": d.rom_version,
            "cdid": d.cdid, "channel": CHANNEL, "ac": "wifi",
            "device_id": d.device_id, "iid": d.install_id,
        }

    def _signed_call(self, method: str, path: str, params: dict[str, str], *,
                     tries: int = 3, body: dict | None = None) -> dict:
        """带签名的请求。空 body 是番茄的静默拒绝，必须显式报错而不是当成空数据。"""
        d = self.device
        url = f"{API_HOST}{path}"
        last: Exception | None = None

        for attempt in range(1, tries + 1):
            self._throttle()
            full = dict(params)
            full["_rticket"] = str(int(time.time() * 1000))
            query = "&".join(f"{k}={v}" for k, v in full.items())
            base_headers = {
                "Accept": "application/json; charset=utf-8,application/x-protobuf",
                "Accept-Encoding": "gzip", "User-Agent": d.user_agent,
                "Cookie": d.cookie, "x-xs-from-web": "0",
                "x-ss-req-ticket": full["_rticket"],
                "x-reading-request": f"{full['_rticket']}-{random.randint(0, 2 * 10**9)}",
                "x-vc-bdturing-sdk-version": "3.7.2.cn",
                "sdk-version": "2", "lc": "101", "passport-sdk-version": "50564",
                "x-tt-store-region": "cn-zj", "x-tt-store-region-src": "did",
            }
            if body is not None:
                base_headers["Content-Type"] = "application/json"
            headers = dict(base_headers)
            headers.update(self.signer.sign(f"{url}?{query}", base_headers))

            try:
                r = self.session.request(method, f"{url}?{query}", headers=headers,
                                         json=body, timeout=self.timeout)
            except requests.RequestException as e:
                last = FqError(f"网络错误：{e}")
                self._log(f"    ! {last}")
                continue

            if r.status_code != 200:
                last = FqError(f"HTTP {r.status_code}: {r.text[:200]}")
                self._log(f"    ! {last}")
            elif not r.content:
                last = ApiRejected(
                    "HTTP 200 但响应体为空——签名或设备被拒（先跑 `签名` 自检）")
                self._log(f"    ! {last}")
            else:
                raw = r.content
                if raw[:2] == b"\x1f\x8b":
                    raw = gzip.decompress(raw)
                return json.loads(raw)

            if attempt < tries:
                time.sleep(2 ** attempt + random.uniform(0, 1))

        raise last or FqError("未知错误")

    def _request(self, path: str, params: dict[str, str], *, tries: int = 3) -> dict:
        """带签名的 GET。"""
        return self._signed_call("GET", path, params, tries=tries)

    # -- register_key --

    def register_key(self, keyver: int = 1) -> str:
        """POST /reading/crypt/registerkey，拿回正文解密密钥（hex）。"""
        if self._key:
            return self._key
        d = self.device
        key_bytes = bytes.fromhex(REG_KEY)
        iv = secrets.token_bytes(16)
        # 明文 = LE64(device_id) || LE64(0)，共 16 字节
        plain = int(d.device_id).to_bytes(8, "little") + (0).to_bytes(8, "little")
        ct = AES.new(key_bytes, AES.MODE_CBC, iv).encrypt(pad(plain, 16))
        content = base64.b64encode(iv + ct).decode()

        params = self._base_params()
        params["keyver"] = str(keyver)
        body = self._signed_call("POST", "/reading/crypt/registerkey", params,
                                 body={"content": content, "keyver": keyver})
        enc = (body.get("data") or {}).get("key")
        if not enc:
            raise FqError(f"registerkey 没返回 key：{json.dumps(body, ensure_ascii=False)[:300]}")

        blob = base64.b64decode(enc)
        dec = unpad(AES.new(key_bytes, AES.MODE_CBC, blob[:16]).decrypt(blob[16:]), 16)
        self._key = dec[:16].hex()
        return self._key

    # -- 正文 --

    def batch_full(self, item_ids: list[str], book_id: str,
                   download: bool = True) -> dict[str, dict]:
        """批量取正文。返回 {item_id: {title, content, ...}}。"""
        params = self._base_params()
        params.update({
            "item_ids": ",".join(item_ids),
            "key_register_ts": "0",
            "book_id": book_id,
            "req_type": "0" if download else "1",
        })
        body = self._request("/reading/reader/batch_full/v", params)
        if not isinstance(body, dict):
            raise FqError("正文接口返回了非 JSON 数据")
        code = body.get("code")
        if code not in (0, None):
            message = str(body.get("message") or "")
            if code == 110 or message == "ILLEGAL_ACCESS":
                raise ApiRejected(
                    "番茄正文接口拒绝访问（code=110 ILLEGAL_ACCESS）："
                    "签名服务本身正常，是服务端风控/版本限制")
            raise FqError(f"正文接口 code={code} {message}".strip())
        return body.get("data") or {}

    def chapter_text(self, entry: dict, key: str) -> str:
        """把 batch_full 里的一条密文解成纯文本。"""
        content = entry.get("content") or ""
        if not content:
            return ""
        blob = base64.b64decode(content)
        plain = AES.new(bytes.fromhex(key), AES.MODE_CBC, blob[:16]).decrypt(blob[16:])
        plain = unpad(plain, 16)
        if plain[:2] == b"\x1f\x8b":
            plain = gzip.decompress(plain)
        return html_to_text(plain.decode("utf-8", "replace"))

    # -- 目录（免签的网页接口）--

    def directory(self, book_id: str) -> list[tuple[str, str, int]]:
        """返回 [(item_id, title, order)]，走网页接口，不消耗签名服务。"""
        r = self.session.get(WEB_DIRECTORY, params={"bookId": book_id},
                             headers={"User-Agent": "Mozilla/5.0 (Windows NT 10.0; "
                                      "Win64; x64) AppleWebKit/537.36 (KHTML, like "
                                      "Gecko) Chrome/120.0.0.0 Safari/537.36",
                                      "Referer": "https://fanqienovel.com/"},
                             timeout=self.timeout)
        data = r.json()
        if data.get("code") != 0:
            raise FqError(f"目录接口 code={data.get('code')} {data.get('message')}")
        out = []
        for volume in (data.get("data") or {}).get("chapterListWithVolume") or []:
            for ch in volume:
                out.append((ch["itemId"], ch.get("title", ""),
                            int(ch.get("realChapterOrder") or len(out) + 1)))
        return sorted(out, key=lambda x: x[2])
