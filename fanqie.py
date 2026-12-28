#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""番茄小说抓取工具。

两条链路：
  1. SSR 链路（本项目主力，已实测可用）：直接 GET /reader/{itemId}，
     从 window.__INITIAL_STATE__ 里取正文。无风控，但锁定章节只给试读片段。
  2. API 链路（/api/reader/full）：前端用的接口，被字节 bdturing 滑块风控拦截，
     裸请求返回 HTTP 200 + 空 body。留着做对照和后续签名逆向。

正文里的汉字被替换成私用区码位（U+E000–U+F8FF），需要 assets/pua_map.json 还原。
"""
from __future__ import annotations

import argparse
import json
import random
import re
import sys
import time
from dataclasses import dataclass, field
from pathlib import Path

import requests

# 打包成 exe 后：BASE 是可写的 exe 目录（data/out/vendor），
# 只读的 assets 在 PyInstaller 的解包目录（sys._MEIPASS）里
FROZEN = bool(getattr(sys, "frozen", False))
BASE = (Path(sys.executable).resolve().parent if FROZEN
        else Path(__file__).resolve().parent)
RES_DIR = Path(getattr(sys, "_MEIPASS", BASE))
ASSETS = RES_DIR / "assets"


def default_signer_url() -> str:
    """签名服务地址：优先读阅读器写下的实际端口，其次 8099。"""
    try:
        port = int((BASE / "data" / "signer.port").read_text(
            encoding="utf-8").strip())
        if not 1 <= port <= 65535:
            port = 8099
    except Exception:  # noqa: BLE001
        port = 8099
    return f"http://127.0.0.1:{port}"

UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")

# ---- 错误分类 -------------------------------------------------------------

class FanqieError(Exception):
    """所有本工具抛出异常的基类。"""


class Blocked(FanqieError):
    """被风控（滑块 / 空响应 / 频控）。调用方应当退避，不要继续打。"""


class NetworkError(FanqieError):
    """网络层问题，重试即可。"""


class ParseError(FanqieError):
    """页面结构变了或响应不是预期形态。"""


# ---- 正文还原 -------------------------------------------------------------

_HTML_TAG = re.compile(r"<[^>]+>")
# 正文里常混着整段 <style>，只去标签会把 CSS 当正文输出，必须整块丢掉
_STYLE_BLOCK = re.compile(r"(?is)<(script|style)\b[^>]*>.*?</\1\s*>")

# 本机有全局代理时连字节域名会被风控，默认直连。
# 只设 http/https 不够：ALL_PROXY=socks:// 会让 requests 直接抛错。
NO_PROXY = {"http": None, "https": None, "all": None, "no_proxy": "*"}
_PUA = re.compile(r"[-]")


class Decoder:
    """把私用区码位换回真实汉字。"""

    def __init__(self, map_path: Path | None = None):
        path = map_path or ASSETS / "pua_map.json"
        blob = json.loads(Path(path).read_text(encoding="utf-8"))
        # 兼容两种格式：{"map": {...}} 或直接 {...}
        table = blob.get("map", blob) if isinstance(blob, dict) else blob
        self.table = {int(k, 16): v for k, v in table.items()}

    def __call__(self, text: str) -> str:
        return "".join(self.table.get(ord(c), c) for c in text)

    def unknown(self, text: str) -> set[int]:
        """返回文本里没解出来的私用区码位，用于监控映射表是否过期。"""
        return {ord(c) for c in _PUA.findall(text) if ord(c) not in self.table}


def html_to_text(html: str) -> str:
    """正文 HTML 转纯文本，保留段落分隔。"""
    html = _STYLE_BLOCK.sub("", html or "")
    html = re.sub(r"(?i)<br\s*/?>", "\n", html)
    html = re.sub(r"(?i)</p\s*>", "\n", html)
    text = _HTML_TAG.sub("", html)
    text = (text.replace("&nbsp;", " ").replace("&amp;", "&")
                .replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", '"').replace("&#39;", "'"))
    return "\n".join(line.strip() for line in text.splitlines() if line.strip())


# ---- 客户端 ---------------------------------------------------------------

@dataclass
class Chapter:
    item_id: str
    title: str
    order: int
    locked: bool          # 目录里标的 isChapterLock
    volume: str = ""


@dataclass
class FetchResult:
    chapter: Chapter
    text: str
    expected_words: int
    got_words: int
    complete: bool
    unknown_pua: set[int] = field(default_factory=set)

    @property
    def ratio(self) -> float:
        return self.got_words / self.expected_words if self.expected_words else 0.0


class FanqieClient:
    """节流 + 重试 + 错误分类的番茄客户端。"""

    def __init__(self, cookie: str = "", min_interval: float = 1.2,
                 proxy: str | None = None, timeout: float = 25.0):
        self.min_interval = min_interval
        self.timeout = timeout
        self._last = 0.0
        self.session = requests.Session()
        self.session.headers.update({
            "User-Agent": UA,
            "Accept": "text/html,application/json,*/*",
            "Accept-Language": "zh-CN,zh;q=0.9",
            "Referer": "https://fanqienovel.com/",
        })
        if cookie:
            self.session.headers["Cookie"] = cookie
        # 注意：访问字节的国内域名时用本机代理反而容易被风控，默认直连。
        self.session.proxies = ({"http": proxy, "https": proxy, "all": proxy}
                                if proxy else dict(NO_PROXY))

    # -- 基础设施 --

    def _throttle(self) -> None:
        wait = self.min_interval - (time.monotonic() - self._last)
        if wait > 0:
            time.sleep(wait + random.uniform(0, 0.3))
        self._last = time.monotonic()

    def _get(self, url: str, *, as_json: bool = False, tries: int = 4):
        last: Exception | None = None
        for attempt in range(1, tries + 1):
            self._throttle()
            try:
                r = self.session.get(url, timeout=self.timeout)
            except requests.RequestException as e:
                last = NetworkError(f"{type(e).__name__}: {e}")
            else:
                if r.status_code in (403, 429):
                    raise Blocked(f"HTTP {r.status_code}（疑似风控）")
                if r.status_code >= 500:
                    last = NetworkError(f"HTTP {r.status_code}")
                elif r.status_code != 200:
                    raise FanqieError(f"HTTP {r.status_code}")
                else:
                    # 风控的典型形态：200 但空 body，或响应头带 bdturing
                    if "bdturing" in " ".join(f"{k}:{v}" for k, v in r.headers.items()).lower():
                        raise Blocked("响应头出现 bdturing，触发滑块风控")
                    if as_json and not r.content:
                        raise Blocked("HTTP 200 但响应体为空（典型的滑块拦截）")
                    return r.json() if as_json else r.text
            if attempt < tries:
                back = 2 ** attempt + random.uniform(0, 1)
                print(f"    ! 第 {attempt} 次失败（{last}），{back:.1f}s 后重试",
                      file=sys.stderr)
                time.sleep(back)
        raise last or FanqieError("未知错误")

    # -- 接口 --

    def directory(self, book_id: str) -> list[Chapter]:
        """拉全书目录。"""
        data = self._get(
            f"https://fanqienovel.com/api/reader/directory/detail?bookId={book_id}",
            as_json=True)
        if data.get("code") != 0:
            raise FanqieError(f"目录接口返回 code={data.get('code')} {data.get('message')}")
        out: list[Chapter] = []
        for volume in (data.get("data") or {}).get("chapterListWithVolume") or []:
            for ch in volume:
                out.append(Chapter(
                    item_id=ch["itemId"],
                    title=ch.get("title", ""),
                    order=int(ch.get("realChapterOrder") or len(out) + 1),
                    locked=bool(ch.get("isChapterLock")),
                    volume=ch.get("volume_name", ""),
                ))
        return out

    def chapter_raw(self, item_id: str) -> dict:
        """读 /reader/{itemId}，取出 SSR 里的 chapterData。"""
        html = self._get(f"https://fanqienovel.com/reader/{item_id}")
        marker = "window.__INITIAL_STATE__="
        i = html.find(marker)
        if i < 0:
            raise ParseError("页面里找不到 window.__INITIAL_STATE__，结构可能已变")
        try:
            state, _ = json.JSONDecoder().raw_decode(html[i + len(marker):])
        except json.JSONDecodeError as e:
            raise ParseError(f"INITIAL_STATE 不是合法 JSON：{e}") from e
        try:
            return state["reader"]["chapterData"]
        except KeyError as e:
            raise ParseError(f"INITIAL_STATE 里没有 reader.chapterData：{e}") from e

    def chapter(self, ch: Chapter, decoder: Decoder) -> FetchResult:
        """取一章并还原。complete=False 表示拿到的只是试读片段。"""
        raw = self.chapter_raw(ch.item_id)
        body = html_to_text(raw.get("content") or "")
        unknown = decoder.unknown(body)
        text = decoder(body)
        expected = int(raw.get("chapterWordNumber") or 0)
        # 标称字数是约数，允许 2% 误差判断是否完整
        complete = bool(body) and expected > 0 and len(text) >= expected * 0.98
        return FetchResult(
            chapter=ch, text=text, expected_words=expected,
            got_words=len(text), complete=complete, unknown_pua=unknown)

    # -- 对照用：被风控的官方正文接口 --

    def api_full(self, item_id: str) -> dict:
        """官方 /api/reader/full。目前必被 bdturing 拦，保留做逆向对照。"""
        return self._get(f"https://fanqienovel.com/api/reader/full?itemId={item_id}",
                         as_json=True)

    # -- 搜索（尽力而为）--

    def search(self, keyword: str, limit: int = 10) -> list[dict]:
        """按书名搜索，返回 [{book_id, book_name, author, ...}]。

        注意：这个网页接口（/api/author/search/search_book/v1，前端 muse 用的那个）
        目前被字节 bdturing 滑块单独风控——裸 GET 返回 200 但 body 为空、响应头带
        Bdturing-Verify。同站的 rank/config/directory 都正常，说明只有搜索被拦。
        POST 能到业务层（回「参数有误」）但该端点只收 GET。所以这里能用就用，
        被拦就抛 Blocked，让调用方提示用户直接给 book_id。
        """
        from urllib.parse import quote
        url = ("https://fanqienovel.com/api/author/search/search_book/v1"
               f"?query_word={quote(keyword)}&app_id=2503&offset=0&limit={limit}")
        data = self._get(url, as_json=True)
        if data.get("code") != 0:
            raise ParseError(f"搜索接口 code={data.get('code')} {data.get('message')}")
        rows = (data.get("data") or {}).get("search_book_data_list") or []
        out: list[dict] = []
        for b in rows:
            out.append({
                "book_id": str(b.get("book_id") or ""),
                "book_name": b.get("book_name") or b.get("title") or "",
                "author": b.get("author") or b.get("author_name") or "",
                "abstract": (b.get("abstract") or "")[:60],
                "creation_status": b.get("creation_status"),  # 0 连载中 / 1 已完结
            })
        return out


# ---- 命令行 ---------------------------------------------------------------

def cmd_dir(args) -> None:
    c = FanqieClient(min_interval=args.interval, proxy=args.proxy)
    chapters = c.directory(args.book_id)
    free = [x for x in chapters if not x.locked]
    print(f"共 {len(chapters)} 章，未锁 {len(free)} 章（{len(free)/max(1,len(chapters)):.1%}）")
    for x in chapters[:args.limit]:
        print(f"  {x.order:>5} [{'免费' if not x.locked else '锁定'}] {x.title}")
    (BASE / "data" / f"directory_{args.book_id}.json").write_text(
        json.dumps([x.__dict__ for x in chapters], ensure_ascii=False, indent=1),
        encoding="utf-8")
    print(f"目录已存 data/directory_{args.book_id}.json")



def cmd_fetch(args) -> None:
    c = FanqieClient(min_interval=args.interval, proxy=args.proxy)
    d = Decoder()
    chapters = c.directory(args.book_id)
    if args.free_only:
        chapters = [x for x in chapters if not x.locked]
    if args.limit:
        chapters = chapters[:args.limit]

    out = BASE / "out"
    out.mkdir(exist_ok=True)
    parts, stats = [], {"full": 0, "partial": 0, "fail": 0}
    for n, ch in enumerate(chapters, 1):
        try:
            r = c.chapter(ch, d)
        except Blocked as e:
            print(f"[{n}/{len(chapters)}] 被风控，停止：{e}", file=sys.stderr)
            break
        except FanqieError as e:
            print(f"[{n}/{len(chapters)}] {ch.title} 失败：{e}", file=sys.stderr)
            stats["fail"] += 1
            continue
        if r.complete:
            stats["full"] += 1
            mark = "全文"
        else:
            stats["partial"] += 1
            mark = f"试读 {r.ratio:.0%}"
        print(f"[{n}/{len(chapters)}] {mark:>9}  {ch.title}")
        parts.append(f"\n\n{'=' * 40}\n{ch.title}\n{'=' * 40}\n\n{r.text}")
        if r.unknown_pua:
            print(f"    ! 有 {len(r.unknown_pua)} 个未解码位，映射表可能需要更新",
                  file=sys.stderr)

    (out / f"{args.book_id}.txt").write_text("".join(parts).strip(), encoding="utf-8")
    print(f"\n统计：全文 {stats['full']}，试读 {stats['partial']}，失败 {stats['fail']}")
    print(f"已写出 out/{args.book_id}.txt")


def cmd_api(args) -> None:
    """试探官方正文接口的风控状态。"""
    c = FanqieClient(min_interval=args.interval, proxy=args.proxy)
    try:
        d = c.api_full(args.item_id)
        print("通了：", json.dumps(d, ensure_ascii=False)[:400])
    except Blocked as e:
        print(f"被风控拦下：{e}")
        print("说明：官方 /api/reader/full 需要 bdturing 滑块通过后的 cookie/签名，"
              "裸 HTTP 拿不到。")


def cmd_search(args) -> None:
    """按书名搜书，打印 book_id。搜到后用 `全文 <book_id>` 下载。"""
    c = FanqieClient(min_interval=args.interval, proxy=args.proxy)
    try:
        rows = c.search(args.keyword, limit=args.limit)
    except Blocked:
        print("搜索被字节 bdturing 滑块拦下（搜索接口被单独风控）。")
        print("换个办法：在番茄 App / 网页搜到这本书，把它的书号或链接发我即可下载。")
        return
    if not rows:
        print(f"没搜到「{args.keyword}」。")
        return
    print(f"搜到 {len(rows)} 本「{args.keyword}」：\n")
    for r in rows:
        done = {0: "连载中", 1: "已完结"}.get(r["creation_status"], "?")
        print(f"  {r['book_id']}  [{done}] {r['book_name']}  —— {r['author']}")
        if r["abstract"]:
            print(f"      {r['abstract']}")
    print("\n下载：.venv/bin/python fanqie.py 全文 <book_id>")


# ---- 移动端链路（全文）----------------------------------------------------

DEVICE_PATH = BASE / "data" / "device.json"


def _load_client(args, *, need_device: bool = True):
    """组装移动端客户端。设备不存在时按需注册。"""
    import fqnet

    signer = fqnet.Signer(getattr(args, "signer", default_signer_url()))
    if not signer.alive():
        raise SystemExit(
            f"签名服务没起来（{signer.base}）。先启动本地 unidbg 服务：\n"
            f"  java -jar {BASE}/vendor/unidbg-boot-server-0.0.6.jar\n"
            "或改 --signer 指向别处。")
    if not DEVICE_PATH.exists():
        if not need_device:
            raise SystemExit("还没有设备，先跑：python3 fanqie.py 注册设备")
        print("本地没有设备，正在注册一个…")
        dev = fqnet.Device.random()
        cli = fqnet.FqClient(dev, signer, verbose=True)
        cli.register()
        dev.save(DEVICE_PATH)
        print(f"设备已存 {DEVICE_PATH}  device_id={dev.device_id}")
    dev = fqnet.Device.load(DEVICE_PATH)
    return fqnet.FqClient(dev, signer, min_interval=args.interval, verbose=True)


def cmd_register(args) -> None:
    import fqnet
    signer = fqnet.Signer(args.signer)
    dev = fqnet.Device.random()
    cli = fqnet.FqClient(dev, signer, verbose=False)
    cli.register()
    DEVICE_PATH.parent.mkdir(exist_ok=True)
    dev.save(DEVICE_PATH)
    print(f"注册成功：device_id={dev.device_id}  install_id={dev.install_id}")
    print(f"设备信息已存 {DEVICE_PATH}")
    print(f"机型 {dev.device_brand} {dev.device_type} / Android {dev.os_version}")


def cmd_sign(args) -> None:
    """自检：本地签名服务能不能出签名头。"""
    import fqnet
    signer = fqnet.Signer(args.signer)
    if not signer.alive():
        raise SystemExit(f"签名服务没起来（{signer.base}）")
    url = args.url or (f"{fqnet.API_HOST}/reading/reader/batch_full/v"
                       "?aid=1967&app_name=novelapp&item_ids=1")
    headers = signer.sign(url, {"User-Agent": "com.dragon.read.oversea.gp/68132"})
    if not headers:
        raise SystemExit("签名服务返回了空头")
    print(f"对 {url[:70]}… 拿到 {len(headers)} 个签名头：")
    for k, v in sorted(headers.items()):
        print(f"  {k}: {v[:60]}{'…' if len(v) > 60 else ''}")
    need = {"x-helios", "x-medusa"}
    missing = need - {k.lower() for k in headers}
    if missing:
        print(f"\n! 缺关键头 {sorted(missing)}——服务端只认这两个，缺了必被拒")
    else:
        print("\nX-Helios / X-Medusa 都在，可以用 `全文` 了")


def _pick(args):
    """按标题 / 章号 / item_id 从全书目录里挑章，返回 [(ch, book_id), ...]。

    三种写法，命中任意一个就算；同一次调用里可以同时给（做并集去重）：
      章节 <book_id> 7264304968627257881        # item_id
      章节 <book_id> 1599                        # 章号，可重复传多个
      章节 <book_id> 梦魇                        # 标题子串，模糊匹配
      章节 <book_id> 1599 1600 重启              # 混着写也行

    章号优先匹配「标题里写的第N章」——那才是读者会引用的编号。有的书序位和
    标题编号对不上（卷首/番外占了序），所以命中时报出实际序，让人看到偏差。
    """
    c = FanqieClient(min_interval=args.interval, proxy=args.proxy)
    all_ch = c.directory(args.book_id)
    picked: dict[str, Chapter] = {}

    def num(x: Chapter) -> int | None:
        m = re.search(r"第\s*(\d+)\s*章", x.title)
        return int(m.group(1)) if m else None

    for q in args.选章:
        q = q.strip()
        if not q:
            continue
        hits: list[Chapter] = []
        if re.fullmatch(r"\d{10,}", q):        # item_id
            hits = [x for x in all_ch if x.item_id == q]
        elif re.fullmatch(r"\d+", q):          # 章号：先标题编号，再序
            n = int(q)
            hits = [x for x in all_ch if num(x) == n] or \
                   [x for x in all_ch if x.order == n]
        else:                                  # 标题子串
            hits = [x for x in all_ch if q in x.title]
        if not hits:
            print(f"! 没匹配到：{q}", file=sys.stderr)
            continue
        for x in hits:
            picked.setdefault(x.item_id, x)
            if num(x) and num(x) != x.order:
                print(f"    （标题「第{num(x)}章」，内部序 {x.order}）")
        print(f"「{q}」→ {len(hits)} 章")
    return [x for _, x in sorted(picked.items(), key=lambda kv: kv[1].order)]


def _fresh_device(args):
    """换一台新设备并落盘。旧设备被字节拉黑后只能这样。"""
    import fqnet
    signer = fqnet.Signer(getattr(args, "signer", default_signer_url()))
    dev = fqnet.Device.random()
    cli = fqnet.FqClient(dev, signer, min_interval=args.interval, verbose=True)
    cli.register()
    DEVICE_PATH.parent.mkdir(exist_ok=True)
    dev.save(DEVICE_PATH)
    print(f"新设备 {dev.device_brand} {dev.device_type} 已就位")
    return cli


def cmd_章节(args) -> None:
    """按标题/章号挑几章，走移动端全文链路，支持锁定章。"""
    picked = _pick(args)
    if not picked:
        raise SystemExit("没挑到任何章")
    cli = _load_client(args)
    if not cli.device.device_id:
        cli.register()
        cli.device.save(DEVICE_PATH)

    rows = [(x.item_id, x.title, x.order) for x in picked]   # _pull 吃元组
    parts, stats = [], {"ok": 0, "empty": 0, "fail": 0}
    for round_no in (1, 2):
        parts, stats = _pull(cli, rows, args.book_id)
        if stats["ok"] or round_no == 2:
            break
        print("这台设备取不到正文（被服务端拒了），换一台重新开始…")
        cli = _fresh_device(args)

    if not stats["ok"]:
        raise SystemExit("取不到正文，先跑 `签名` 检查本地签名服务")

    out = Path(args.out) if args.out else BASE / "out" / f"{args.book_id}.章节.txt"
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text("".join(parts).strip(), encoding="utf-8")
    print(f"\n统计：成功 {stats['ok']}，空 {stats['empty']}，失败 {stats['fail']}")
    print(f"已写出 {out}（{out.stat().st_size / 1024:.0f} KB）")


def cmd_单章(args) -> None:
    """挑一章全文打印到屏幕，不落盘。"""
    picked = _pick(args)
    if not picked:
        raise SystemExit("没挑到任何章")
    if len(picked) > 1:
        names = "、".join(x.title for x in picked[:5])
        print(f"匹配到 {len(picked)} 章，先打第 1 章；其余：{names}…")
    cli = _load_client(args)
    if not cli.device.device_id:
        cli.register()
        cli.device.save(DEVICE_PATH)

    parts, stats = _pull(cli, [(picked[0].item_id, picked[0].title,
                                picked[0].order)], args.book_id)
    if not stats["ok"]:
        raise SystemExit("取不到正文，先跑 `签名` 检查本地签名服务")
    print("".join(parts).strip())


def _pull(cli, chapters, book_id, progress=None):
    """跑一轮 batch_full，返回 (正文段落, 统计)。设备被拒时 ok 会是 0。

    progress(已处理章数, 总章数, 描述) 可选，用于下载进度；它抛异常可中断抓取。
    """
    import fqnet

    parts, stats = [], {"ok": 0, "empty": 0, "fail": 0}
    total = len(chapters)
    done = 0

    def tick(order, title):
        nonlocal done
        done += 1
        if progress:
            progress(done, total, f"第{order}章 {title}")

    try:
        key = cli.register_key()
    except fqnet.FqError as e:
        # 被拉黑的设备连 registerkey 都拿不到东西，交给上层换设备重来
        print(f"取正文密钥失败：{e}", file=sys.stderr)
        return parts, stats

    for n in range(0, len(chapters), fqnet.BATCH_SIZE):
        chunk = chapters[n:n + fqnet.BATCH_SIZE]
        ids = [c[0] for c in chunk]
        try:
            data = cli.batch_full(ids, book_id, download=True)
        except fqnet.FqError as e:
            print(f"[{n + 1}-{n + len(chunk)}] 批量失败：{e}", file=sys.stderr)
            stats["fail"] += len(chunk)
            for _, title, order in chunk:
                tick(order, title)
            continue

        for item_id, title, order in chunk:
            entry = data.get(item_id)
            if not entry:
                stats["empty"] += 1
                print(f"[{order}/{total}] 缺章  {title}", file=sys.stderr)
                tick(order, title)
                continue
            try:
                text = cli.chapter_text(entry, key)
            except Exception as e:                       # noqa: BLE001
                stats["fail"] += 1
                print(f"[{order}] 解密失败 {title}：{e}", file=sys.stderr)
                tick(order, title)
                continue
            if not text:
                stats["empty"] += 1
                print(f"[{order}] 空正文 {title}", file=sys.stderr)
                tick(order, title)
                continue
            stats["ok"] += 1
            parts.append(f"\n\n{'=' * 40}\n{title}\n{'=' * 40}\n\n{text}")
            print(f"[{order}] {len(text):>6} 字  {title}")
            tick(order, title)

    return parts, stats


def cmd_full(args) -> None:
    """移动端全本抓取：目录 → registerkey → batch_full → 解密 → 落盘。"""
    cli = _load_client(args)
    if not cli.device.device_id:
        print("设备没有 device_id，重新注册…")
        cli.register()
        cli.device.save(DEVICE_PATH)

    print(f"拉目录 book_id={args.book_id}")
    chapters = cli.directory(args.book_id)
    if not chapters:
        raise SystemExit("目录为空")
    print(f"共 {len(chapters)} 章")

    if args.start or args.end:
        lo, hi = args.start or 1, args.end or 10**9
        chapters = [c for c in chapters if lo <= c[2] <= hi]
    if args.limit:
        chapters = chapters[:args.limit]

    out = Path(args.out) if args.out else BASE / "out" / f"{args.book_id}.full.txt"
    out.parent.mkdir(parents=True, exist_ok=True)

    # 一台设备被字节拒了以后再也不会好了（HTTP 200 + 空 body），换一台即可，
    # 所以第一轮全空就自动重来一次，不用用户去手工跑 `注册设备`。
    parts, stats = [], {"ok": 0, "empty": 0, "fail": 0}
    for round_no in (1, 2):
        parts, stats = _pull(cli, chapters, args.book_id)
        if stats["ok"] or round_no == 2:
            break
        print("这台设备取不到正文（被服务端拒了），换一台重新开始…")
        cli = _fresh_device(args)

    if not stats["ok"]:
        raise SystemExit(
            "换了两台设备都取不到正文。先跑 `签名` 看看本地签名服务是否正常，"
            "再重试 `全文`。")

    out.write_text("".join(parts).strip(), encoding="utf-8")
    print(f"\n统计：成功 {stats['ok']}，空 {stats['empty']}，失败 {stats['fail']}")
    print(f"已写出 {out}（{out.stat().st_size / 1024:.0f} KB）")


def main() -> None:
    # 让 `import fqnet` 在任意工作目录下都能找到
    if str(BASE) not in sys.path:
        sys.path.insert(0, str(BASE))

    p = argparse.ArgumentParser(description="番茄小说抓取")
    p.add_argument("--interval", type=float, default=1.2, help="请求最小间隔秒数")
    p.add_argument("--proxy", default=None, help="HTTP 代理，默认直连")
    p.add_argument("--cookie", default="", help="登录 cookie，风控时可能有用")
    p.add_argument("--signer", default=default_signer_url(),
                   help="本地 unidbg 签名服务地址（移动端链路用）")
    sub = p.add_subparsers(dest="cmd", required=True)

    a = sub.add_parser("目录", help="拉全书目录")
    a.add_argument("book_id")
    a.add_argument("--limit", type=int, default=20)
    a.set_defaults(func=cmd_dir)

    b = sub.add_parser("单章", help="按书号+标题/章号挑一章全文打到屏幕")
    b.add_argument("book_id")
    b.add_argument("选章", nargs="+", metavar="标题|章号|item_id",
                   help="标题子串、章号或 item_id，可给多个")
    b.set_defaults(func=cmd_单章)

    h = sub.add_parser("章节", help="按书号+标题/章号挑几章全文落盘")
    h.add_argument("book_id")
    h.add_argument("选章", nargs="+", metavar="标题|章号|item_id")
    h.add_argument("--out", default="", help="输出文件，默认 out/{book_id}.章节.txt")
    h.set_defaults(func=cmd_章节)

    c = sub.add_parser("抓取", help="批量抓取")
    c.add_argument("book_id")
    c.add_argument("--limit", type=int, default=0)
    c.add_argument("--free-only", action="store_true", help="只抓未锁章节")
    c.set_defaults(func=cmd_fetch)

    d = sub.add_parser("探接口", help="试探 /api/reader/full 的风控状态")
    d.add_argument("item_id")
    d.set_defaults(func=cmd_api)

    s = sub.add_parser("搜索", help="按书名搜书，拿到 book_id（可能被滑块拦）")
    s.add_argument("keyword", metavar="书名")
    s.add_argument("--limit", type=int, default=10)
    s.set_defaults(func=cmd_search)

    e = sub.add_parser("注册设备", help="生成并注册一台模拟设备（移动端链路前置）")
    e.set_defaults(func=cmd_register)

    f = sub.add_parser("签名", help="自检本地签名服务能不能出 X-Helios/X-Medusa")
    f.add_argument("url", nargs="?", default=None, help="要签的 URL，留空用示例")
    f.set_defaults(func=cmd_sign)

    g = sub.add_parser("全文", help="移动端抓全本（含锁定章）")
    g.add_argument("book_id")
    g.add_argument("--start", type=int, default=0, help="起始章序（含）")
    g.add_argument("--end", type=int, default=0, help="结束章序（含）")
    g.add_argument("--limit", type=int, default=0, help="最多抓几章")
    g.add_argument("--out", default="", help="输出文件，默认 out/{book_id}.full.txt")
    g.set_defaults(func=cmd_full)

    args = p.parse_args()
    args.func(args)


if __name__ == "__main__":
    main()
