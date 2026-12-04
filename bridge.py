#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""手机端签名桥接服务。

电脑上跑着 unidbg 签名服务时，这个脚本把「签名 + 移动端全文接口」封装成
手机 APK 能直接调用的简单 HTTP 接口：

    GET /api/health
    GET /api/chapter?book_id=<书号>&item_id=<章节itemId>

手机和电脑连同一个 Wi-Fi，APK 里填电脑地址（例如 http://192.168.1.5:8098），
锁定章节就能在手机上拿到完整正文。电脑关机/退出后自动回落到试读片段。

用法：
    ./启动手机签名服务
    # 或
    .venv/bin/python bridge.py
"""
from __future__ import annotations

import argparse
import json
import os
import socket
import subprocess
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlsplit, urlparse

BASE = Path(__file__).resolve().parent
if str(BASE) not in sys.path:
    sys.path.insert(0, str(BASE))

import fanqie  # noqa: E402
import fqnet    # noqa: E402

DEFAULT_PORT = 8097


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


DEFAULT_SIGNER = default_signer_url()


def lan_ip() -> str:
    """取本机在局域网里的地址（不会真的发包）。"""
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("8.8.8.8", 80))
        return s.getsockname()[0]
    except OSError:
        return "127.0.0.1"
    finally:
        s.close()


class Bridge:
    def __init__(self, signer_url: str) -> None:
        self.signer = fqnet.Signer(signer_url)
        self.client: fqnet.FqClient | None = None
        self.lock = threading.Lock()

    def _new_client(self, register: bool) -> fqnet.FqClient:
        if not fanqie.DEVICE_PATH.exists():
            if not register:
                raise RuntimeError("本地没有设备，先跑一次 `python3 fanqie.py 注册设备`")
            dev = fqnet.Device.random()
            cli = fqnet.FqClient(dev, self.signer, verbose=False)
            cli.register()
            fanqie.DEVICE_PATH.parent.mkdir(parents=True, exist_ok=True)
            dev.save(fanqie.DEVICE_PATH)
        dev = fqnet.Device.load(fanqie.DEVICE_PATH)
        return fqnet.FqClient(dev, self.signer, min_interval=0.6, verbose=False)

    def _client(self) -> fqnet.FqClient:
        if not self.signer.alive():
            raise RuntimeError("签名服务没启动（先运行 ./签名服务）")
        if self.client is None:
            self.client = self._new_client(register=True)
        return self.client

    def _reset_device(self) -> None:
        """设备被服务端静默拒绝时，换一台新设备。"""
        dev = fqnet.Device.random()
        cli = fqnet.FqClient(dev, self.signer, verbose=False)
        cli.register()
        fanqie.DEVICE_PATH.parent.mkdir(parents=True, exist_ok=True)
        dev.save(fanqie.DEVICE_PATH)
        self.client = fqnet.FqClient(dev, self.signer, min_interval=0.6, verbose=False)

    def chapter(self, book_id: str, item_id: str) -> dict:
        with self.lock:
            last = ""
            for attempt in (1, 2):
                cli = self._client()
                try:
                    key = cli.register_key()
                    data = cli.batch_full([item_id], book_id, download=True)
                    entry = data.get(item_id)
                    if not entry:
                        last = "服务端没有返回这一章"
                    else:
                        text = cli.chapter_text(entry, key)
                        if text.strip():
                            return {
                                "book_id": book_id,
                                "item_id": item_id,
                                "title": entry.get("title", ""),
                                "text": text,
                                "chars": len(text),
                            }
                        last = "正文为空"
                except Exception as e:  # noqa: BLE001
                    last = str(e)
                if attempt == 1:
                    try:
                        self._reset_device()
                    except Exception:
                        pass
            raise RuntimeError(last or "取正文失败")


def start_signer(signer_url: str, wait: float = 300.0) -> bool:
    """签名服务没起来时自动拉起 ./签名服务，并等它健康。"""
    signer = fqnet.Signer(signer_url)
    if signer.alive():
        print("[桥接] 签名服务已在运行")
        return True
    script = BASE / "签名服务"
    if not script.exists():
        print("[桥接] 没找到 ./签名服务，跳过自动启动")
        return False
    env = dict(os.environ)
    java = BASE / ".jdk" / "bin" / "java"
    if java.exists() and not env.get("JAVA"):
        env["JAVA"] = str(java)
    port = urlsplit(signer_url).port or 8099
    print(f"[桥接] 正在启动 unidbg 签名服务（端口 {port}，首次 1~3 分钟）…")
    subprocess.Popen([str(script), str(port)], cwd=str(BASE), env=env,
                     stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    deadline = time.time() + wait
    while time.time() < deadline:
        if signer.alive():
            print("[桥接] 签名服务已就绪")
            return True
        time.sleep(2)
    print("[桥接] 等签名服务超时，请检查 vendor/server.log")
    return False


class Handler(BaseHTTPRequestHandler):
    bridge: Bridge

    def log_message(self, fmt: str, *args) -> None:  # noqa: A003
        print("[桥接] " + (fmt % args), flush=True)

    def _json(self, code: int, obj: dict) -> None:
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self) -> None:  # noqa: N802
        parsed = urlparse(self.path)
        query = parse_qs(parsed.query)
        if parsed.path in ("/", "/api/health"):
            ok = self.bridge.signer.alive()
            self._json(200 if ok else 503, {
                "ok": ok,
                "service": "fanqie-bridge",
                "signer": self.bridge.signer.base,
            })
            return
        if parsed.path == "/api/chapter":
            book_id = (query.get("book_id") or [""])[0].strip()
            item_id = (query.get("item_id") or [""])[0].strip()
            if not book_id.isdigit() or not item_id:
                self._json(400, {"error": "需要 book_id 和 item_id"})
                return
            try:
                self._json(200, self.bridge.chapter(book_id, item_id))
            except Exception as e:  # noqa: BLE001
                self._json(502, {"error": str(e)})
            return
        self._json(404, {"error": "not found"})


def main() -> None:
    parser = argparse.ArgumentParser(description="手机端番茄签名桥接")
    parser.add_argument("--host", default="0.0.0.0", help="监听地址，默认 0.0.0.0")
    parser.add_argument("--port", type=int, default=DEFAULT_PORT,
                        help=f"监听端口，默认 {DEFAULT_PORT}")
    parser.add_argument("--signer", default=DEFAULT_SIGNER,
                        help=f"签名服务地址，默认 {DEFAULT_SIGNER}")
    parser.add_argument("--no-start-signer", action="store_true",
                        help="不自动启动 ./签名服务")
    args = parser.parse_args()

    if not args.no_start_signer:
        start_signer(args.signer)

    Handler.bridge = Bridge(args.signer)
    server = ThreadingHTTPServer((args.host, args.port), Handler)
    ip = lan_ip()
    print()
    print("=" * 56)
    print("  手机签名桥接已启动")
    print(f"  电脑地址：http://{ip}:{args.port}")
    print(f"  本机测试：http://127.0.0.1:{args.port}/api/health")
    print()
    print("  手机和电脑连同一个 Wi-Fi，在 APK 首页点「签名服务」")
    print("  填入上面的电脑地址即可。按 Ctrl+C 停止。")
    print("=" * 56)
    print()
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\n[桥接] 已停止")
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
