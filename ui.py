#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""阅读器 —— 本地桌面小窗口。

功能：
  · 输入 book_id 打开一本书；也可按书名搜索（「找书」按钮）
  · 左侧章节列表，支持按章号/标题搜索、正序/倒序切换
  · 目录栏可收起（Ctrl+B 或左上角 ☰），专注阅读
  · 点击章节，右侧直接阅读
  · 「找书」里可看当前书的相似作品（按分类标签匹配）
  · 优先读 out/{book_id}.full.txt 本地缓存（秒开、断网可用）
  · 本地没有的章节自动在线抓取（需先启动 ./签名服务）

用法：
    .venv/bin/python ui.py
"""
from __future__ import annotations

import hashlib
import html
import json
import os
import re
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import time
from pathlib import Path

from PySide6.QtCore import (
    Qt, QThread, Signal, QSettings, QSize, QTimer, QPoint, QEvent)
from PySide6.QtGui import (
    QColor, QFont, QFontDatabase, QKeySequence, QShortcut, QTextCursor)
from PySide6.QtWidgets import (
    QApplication, QComboBox, QDialog, QFileDialog, QFrame, QHBoxLayout, QLabel,
    QLineEdit, QListWidget, QListWidgetItem, QMainWindow, QMessageBox,
    QPushButton, QSplitter, QTextBrowser, QVBoxLayout, QWidget,
    QAbstractItemView, QSizePolicy, QProgressDialog, QTableWidget,
    QTableWidgetItem, QHeaderView,
)

# 打包成 exe（PyInstaller）后：
#   BASE    可写目录（exe 所在目录），data/out/vendor/.jdk 都在这里
#   RES_DIR 只读资源目录（解包目录），assets 等打包进去的资源在这里
FROZEN = bool(getattr(sys, "frozen", False))
BASE = (Path(sys.executable).resolve().parent if FROZEN
        else Path(__file__).resolve().parent)
RES_DIR = Path(getattr(sys, "_MEIPASS", BASE))
if str(BASE) not in sys.path:
    sys.path.insert(0, str(BASE))

import requests  # noqa: E402
import fanqie    # noqa: E402
import fqnet     # noqa: E402

OUT_DIR = BASE / "out"
DATA_DIR = BASE / "data"
OUT_DIR.mkdir(exist_ok=True)
DATA_DIR.mkdir(exist_ok=True)

NO_PROXY = {"http": None, "https": None, "all": None, "no_proxy": "*"}
WEB_UA = {
    "User-Agent": ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                   "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"),
    "Referer": "https://fanqienovel.com/",
}
HEAD_RE = re.compile(r"={40}\n([^\n]+)\n={40}\n")
SIGNER_DEFAULT_PORT = 8099
SIGNER_PORT_FILE = DATA_DIR / "signer.port"
SHELF_PATH = DATA_DIR / "shelf.json"


def _read_saved_signer_port() -> int:
    """上次签名服务用的端口；没有或无效时返回 0。"""
    try:
        port = int(SIGNER_PORT_FILE.read_text(encoding="utf-8").strip())
        return port if 1 <= port <= 65535 else 0
    except Exception:  # noqa: BLE001
        return 0


SIGNER_URL = f"http://127.0.0.1:{_read_saved_signer_port() or SIGNER_DEFAULT_PORT}"


def _signer_health(port: int, timeout: float = 1.0) -> bool:
    try:
        r = requests.get(f"http://127.0.0.1:{port}/api/fq-signature/health",
                         timeout=timeout, proxies=dict(NO_PROXY))
        return r.status_code == 200 and r.json().get("status") == "UP"
    except Exception:  # noqa: BLE001
        return False


def _port_in_use(port: int) -> bool:
    try:
        with socket.create_connection(("127.0.0.1", port), timeout=0.3):
            return True
    except OSError:
        return False


def _port_bindable(port: int) -> bool:
    """真正试绑一次，能绑上才算空闲。"""
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
            s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            s.bind(("0.0.0.0", port))
        return True
    except OSError:
        return False


def _ss_listeners() -> dict[int, list[int]]:
    """{pid: [监听端口]}；系统没有 ss 时返回空字典。"""
    try:
        out = subprocess.run(["ss", "-ltnpH"], capture_output=True, text=True,
                             timeout=3).stdout
    except Exception:  # noqa: BLE001
        return {}
    res: dict[int, list[int]] = {}
    for line in out.splitlines():
        m = re.search(r":(\d+)\s", line)
        port = int(m.group(1)) if m else 0
        for pid in re.findall(r"pid=(\d+)", line):
            res.setdefault(int(pid), []).append(port)
    return res


def _listening_ports() -> set[int]:
    return {p for ports in _ss_listeners().values() for p in ports if p}


def _signer_pids() -> list[int]:
    """本项目的签名 jar 进程（按命令行识别，排除 shell 包装）。"""
    pids: list[int] = []
    base = str(BASE)
    proc = Path("/proc")
    if not proc.is_dir():  # Windows 没有 /proc
        return pids
    for p in proc.iterdir():
        if not p.name.isdigit():
            continue
        try:
            cmd = (p / "cmdline").read_bytes().replace(b"\0", b" ").decode(
                "utf-8", "replace").strip()
        except Exception:  # noqa: BLE001
            continue
        parts = cmd.split()
        if not parts or Path(parts[0]).name != "java":
            continue
        if "unidbg-boot-server" not in cmd:
            continue
        try:
            cwd = os.readlink(f"/proc/{p.name}/cwd")
        except OSError:
            cwd = ""
        if base in cmd or cwd == base:
            pids.append(int(p.name))
    return pids


def _proc_age(pid: int) -> float:
    """进程已运行秒数；读不到时返回 0。"""
    try:
        uptime = float(Path("/proc/uptime").read_text().split()[0])
        rest = Path(f"/proc/{pid}/stat").read_text().rsplit(")", 1)[1].split()
        return uptime - int(rest[19]) / os.sysconf("SC_CLK_TCK")
    except Exception:  # noqa: BLE001
        return 0.0


def _cleanup_stale_signers() -> list[str]:
    """结束运行超过 60 秒、又没监听任何端口的旧签名进程。"""
    listeners = _ss_listeners()
    killed: list[str] = []
    for pid in _signer_pids():
        if pid == os.getpid():
            continue
        if listeners.get(pid):  # 已经在监听端口，别动
            continue
        if _proc_age(pid) < 60:
            continue
        try:
            os.kill(pid, signal.SIGTERM)
            killed.append(str(pid))
        except OSError:
            pass
    return killed


def _find_live_signer() -> str:
    """在已保存端口、8099 及 8100~8119 中找正在运行的签名服务。"""
    global SIGNER_URL
    listening = _listening_ports()
    candidates: list[int] = []
    for port in (_read_saved_signer_port(), SIGNER_DEFAULT_PORT,
                 *range(SIGNER_DEFAULT_PORT + 1, SIGNER_DEFAULT_PORT + 21)):
        if port and port not in candidates:
            candidates.append(port)
    for port in candidates:
        if port not in listening and not _port_in_use(port):
            continue
        if _signer_health(port):
            SIGNER_URL = f"http://127.0.0.1:{port}"
            if port != _read_saved_signer_port():
                try:
                    SIGNER_PORT_FILE.write_text(str(port), encoding="utf-8")
                except OSError:
                    pass
            return SIGNER_URL
    return ""


def _pick_free_port() -> int:
    """从 8099 起找一个空闲端口，找不到返回 0。"""
    listening = _listening_ports()
    for port in range(SIGNER_DEFAULT_PORT, SIGNER_DEFAULT_PORT + 21):
        if port in listening or not _port_bindable(port):
            continue
        return port
    return 0


def _find_java() -> Path | None:
    """找 java：优先应用目录下的 .jdk，其次系统 PATH。"""
    exe = "java.exe" if os.name == "nt" else "java"
    for cand in (BASE / ".jdk" / "bin" / exe, BASE / "jre" / "bin" / exe):
        if cand.exists():
            return cand
    found = shutil.which("java")
    return Path(found) if found else None


def _find_signer_jar() -> Path | None:
    jars = sorted((BASE / "vendor").glob("unidbg-boot-server-*.jar"))
    return jars[-1] if jars else None


def _launch_signer(port: int, log_path: Path):
    """启动签名服务进程。

    Windows 直接起 java -jar（没有 bash 脚本可用）；Linux 仍走 签名服务 脚本。
    """
    log_path.parent.mkdir(parents=True, exist_ok=True)
    if os.name != "nt":
        script = BASE / "签名服务"
        if not script.exists():
            raise FileNotFoundError(f"没找到 {script}")
        env = dict(os.environ)
        java = BASE / ".jdk" / "bin" / "java"
        if java.exists():
            env["JAVA"] = str(java)
        with open(log_path, "ab") as log:
            return subprocess.Popen(
                [str(script), str(port)], cwd=str(BASE), env=env,
                stdout=log, stderr=subprocess.STDOUT, start_new_session=True)

    java = _find_java()
    jar = _find_signer_jar()
    if jar is None:
        raise FileNotFoundError(
            f"没找到 {BASE / 'vendor' / 'unidbg-boot-server-*.jar'}")
    if java is None:
        raise FileNotFoundError(
            f"没找到 Java 17（需要把 JRE 放到 {BASE / '.jdk'}）")
    creation = (getattr(subprocess, "CREATE_NEW_PROCESS_GROUP", 0)
                | getattr(subprocess, "CREATE_NO_WINDOW", 0))
    with open(log_path, "ab") as log:
        return subprocess.Popen(
            [str(java), "-jar", str(jar), f"--server.port={port}"],
            cwd=str(BASE), stdout=log, stderr=subprocess.STDOUT,
            creationflags=creation)


def _read_log_since(path: Path, offset: int, limit: int = 200_000) -> str:
    try:
        with open(path, "rb") as f:
            f.seek(offset)
            return f.read(limit).decode("utf-8", "replace")
    except Exception:  # noqa: BLE001
        return ""



def load_shelf() -> dict[str, dict]:
    """书架：{book_id: {title, added, last_read, last_order}}。"""
    try:
        data = json.loads(SHELF_PATH.read_text(encoding="utf-8"))
        return data if isinstance(data, dict) else {}
    except Exception:  # noqa: BLE001
        return {}


def save_shelf(shelf: dict[str, dict]) -> None:
    try:
        SHELF_PATH.write_text(json.dumps(shelf, ensure_ascii=False, indent=1),
                              encoding="utf-8")
    except OSError:
        pass


def book_meta(book_id: str) -> dict:
    path = DATA_DIR / f"meta_{book_id}.json"
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
        return data if isinstance(data, dict) else {}
    except Exception:  # noqa: BLE001
        return {}


def is_imported(book_id: str) -> bool:
    return bool(book_meta(book_id).get("imported"))


# ---------------------------------------------------------------- 数据层

def _web_session() -> requests.Session:
    s = requests.Session()
    s.proxies = dict(NO_PROXY)
    s.headers.update(WEB_UA)
    return s


def fetch_directory(book_id: str) -> list[dict]:
    """拉目录：导入的书直接读缓存，其余先走网络，失败时回落到本地缓存。"""
    cache = DATA_DIR / f"directory_{book_id}.json"
    meta = DATA_DIR / f"meta_{book_id}.json"
    if meta.exists():
        try:
            if json.loads(meta.read_text(encoding="utf-8")).get("imported"):
                if cache.exists():
                    return json.loads(cache.read_text(encoding="utf-8"))
                raise RuntimeError("导入缓存已损坏，请重新导入这个文件")
        except (json.JSONDecodeError, OSError):
            pass
    try:
        data = _web_session().get(
            "https://fanqienovel.com/api/reader/directory/detail",
            params={"bookId": book_id}, timeout=15).json()
        rows: list[dict] = []
        for vol in (data.get("data") or {}).get("chapterListWithVolume") or []:
            for ch in vol:
                rows.append({
                    "item_id": str(ch["itemId"]),
                    "title": ch.get("title", ""),
                    "order": int(ch.get("realChapterOrder") or len(rows) + 1),
                    "locked": bool(ch.get("isChapterLock")),
                    "volume": ch.get("volume_name", ""),
                })
        if rows:
            cache.write_text(json.dumps(rows, ensure_ascii=False, indent=1),
                             encoding="utf-8")
            return rows
    except Exception:
        pass
    if cache.exists():
        return json.loads(cache.read_text(encoding="utf-8"))
    raise RuntimeError("目录获取失败：检查网络和书号是否正确")


def fetch_book_name(book_id: str, item_id: str) -> str:
    meta = DATA_DIR / f"meta_{book_id}.json"
    if meta.exists():
        try:
            return json.loads(meta.read_text(encoding="utf-8")).get("book_name", "")
        except Exception:
            pass
    name = ""
    try:
        page = _web_session().get(f"https://fanqienovel.com/reader/{item_id}",
                                  timeout=15).text
        marker = "window.__INITIAL_STATE__="
        i = page.find(marker)
        if i >= 0:
            state, _ = json.JSONDecoder().raw_decode(page[i + len(marker):])
            name = state["reader"]["chapterData"].get("bookName") or ""
            meta.write_text(json.dumps({"book_name": name}, ensure_ascii=False),
                            encoding="utf-8")
    except Exception:
        pass
    return name


# ---------------------------------------------------------------- 通用导入（txt / md / pdf）

CN_NUM = "0-9０-９零〇一二三四五六七八九十百千万两"
_CHAPTER_LINE_RE = re.compile(
    rf"^\s*(第\s*[{CN_NUM}]+\s*[章节回卷集部篇])(?:[\s：:、.\-—·]*(.*))?$")
_EN_CHAPTER_RE = re.compile(
    r"^\s*(chapter\s+\d+)(?:[\s:.\-—]*(.*))?$", re.IGNORECASE)
_MD_HEAD_RE = re.compile(r"^\s{0,3}#{1,6}\s+(.+?)\s*#*\s*$")


def _read_text_guess(path: Path) -> str:
    """按 BOM / UTF-8 / GB18030 / Big5 依次尝试解码。"""
    raw = path.read_bytes()
    if raw.startswith(b"\xff\xfe") or raw.startswith(b"\xfe\xff"):
        return raw.decode("utf-16", errors="replace")
    for enc in ("utf-8-sig", "gb18030", "big5"):
        try:
            return raw.decode(enc)
        except (UnicodeDecodeError, UnicodeError):
            continue
    return raw.decode("utf-8", errors="replace")


def _clean_markdown(text: str) -> str:
    """去掉常见 Markdown 标记，保留可读正文。"""
    text = re.sub(r"```.*?```", "", text, flags=re.S)
    text = re.sub(r"~~~.*?~~~", "", text, flags=re.S)
    text = re.sub(r"!\[[^\]]*\]\([^)]*\)", "", text)
    text = re.sub(r"\[([^\]]+)\]\([^)]*\)", r"\1", text)
    text = re.sub(r"^\s{0,3}>\s?", "", text, flags=re.M)
    text = re.sub(r"^\s{0,3}([-*_])(?:\s*\1){2,}\s*$", "", text, flags=re.M)
    text = re.sub(r"(\*\*|__)(.*?)\1", r"\2", text)
    text = re.sub(r"(\*|_)(.*?)\1", r"\2", text)
    text = re.sub(r"`([^`]*)`", r"\1", text)
    text = re.sub(r"<[^>]+>", "", text)
    text = re.sub(r"[ \t]+\n", "\n", text)
    text = re.sub(r"\n{3,}", "\n\n", text)
    return text.strip()


def _chunk_text(text: str, size: int = 4000) -> list[tuple[str, str]]:
    """没有章节标题时，按段落切成长度约 size 的块。"""
    paras: list[str] = []
    for p in re.split(r"\n\s*\n", text):
        p = p.strip()
        if not p:
            continue
        if len(p) > size * 2 and "\n" in p:
            paras.extend(x.strip() for x in p.splitlines() if x.strip())
        else:
            paras.append(p)
    chunks: list[str] = []
    buf: list[str] = []
    n = 0
    for p in paras:
        if n and n + len(p) > size:
            chunks.append("\n\n".join(buf))
            buf, n = [], 0
        buf.append(p)
        n += len(p)
    if buf:
        chunks.append("\n\n".join(buf))
    if not chunks:
        return []
    return [(f"第{i + 1}节", body) for i, body in enumerate(chunks)]


def _split_chapters(text: str, markdown: bool = False) -> list[tuple[str, str]]:
    """把纯文本/Markdown 解析成 (标题, 正文) 列表。"""
    def finish(title: str, body: str) -> tuple[str, str]:
        return (title, _clean_markdown(body) if markdown else body)

    # 1) 本阅读器自己的全本格式
    marks = list(HEAD_RE.finditer(text))
    if marks:
        out = []
        for i, m in enumerate(marks):
            end = marks[i + 1].start() if i + 1 < len(marks) else len(text)
            title = m.group(1).strip()
            body = text[m.end():end].strip()
            if body:
                out.append(finish(title, body))
        if out:
            return out

    # 2) 逐行找章节标题
    lines = text.splitlines()
    heads: list[tuple[int, str]] = []
    for i, line in enumerate(lines):
        raw = line.strip()
        if not raw or len(raw) > 80:
            continue
        m = _CHAPTER_LINE_RE.match(raw)
        if m:
            num = re.sub(r"\s+", "", m.group(1))
            tail = (m.group(2) or "").strip()
            heads.append((i, f"{num} {tail}".strip()))
            continue
        m = _EN_CHAPTER_RE.match(raw)
        if m:
            tail = (m.group(2) or "").strip()
            heads.append((i, f"{m.group(1).strip().title()} {tail}".strip()))
            continue
        m = _MD_HEAD_RE.match(raw)
        if m:
            heads.append((i, m.group(1).strip()))

    if heads:
        # 过滤明显是目录的连续标题（两个标题之间没有正文）
        out: list[tuple[str, str]] = []
        for k, (line_no, title) in enumerate(heads):
            end = heads[k + 1][0] if k + 1 < len(heads) else len(lines)
            body = "\n".join(lines[line_no + 1:end]).strip()
            if body:
                out.append(finish(title, body))
        if out:
            return out
        # 全是标题没有正文，退回按块切
        body = "\n".join(lines).strip()
        return _chunk_text(_clean_markdown(body))

    return _chunk_text(_clean_markdown(text))


def extract_pdf_text(path: Path) -> str:
    """提取 PDF 文本层：优先系统 pdftotext，没有时退回纯 Python 的 pypdf。"""
    exe = shutil.which("pdftotext")
    if exe:
        tmpdir = Path(tempfile.mkdtemp(prefix="fqpdf-"))
        tmp = tmpdir / "out.txt"
        try:
            proc = subprocess.run(
                [exe, "-layout", "-enc", "UTF-8", str(path), str(tmp)],
                capture_output=True, text=True, timeout=180)
            if proc.returncode != 0:
                msg = (proc.stderr or "").strip() or "PDF 解析失败"
                raise RuntimeError(msg.splitlines()[-1])
            text = tmp.read_text(encoding="utf-8", errors="replace")
        finally:
            shutil.rmtree(tmpdir, ignore_errors=True)
    else:
        try:
            from pypdf import PdfReader
        except ImportError as e:
            raise RuntimeError(
                "系统缺少 pdftotext（poppler-utils），且未安装 pypdf，无法读取 PDF") from e
        try:
            reader = PdfReader(str(path))
            if reader.is_encrypted:
                reader.decrypt("")
            text = "\n\f".join((page.extract_text() or "") for page in reader.pages)
        except Exception as e:  # noqa: BLE001
            raise RuntimeError(f"PDF 解析失败：{e}") from e
    if len(re.sub(r"\s", "", text)) < 50:
        raise RuntimeError("PDF 里没有可提取的文字（可能是扫描版/图片型 PDF）")
    return text.replace("\f", "\n").replace("\uFFFC", "")


def import_book(path: Path) -> tuple[str, str, int]:
    """导入 txt/md/pdf，生成全本缓存。返回 (book_id, 书名, 章数)。"""
    path = Path(path)
    if not path.exists():
        raise RuntimeError("文件不存在")
    suffix = path.suffix.lower()
    is_md = suffix in (".md", ".markdown")
    if suffix == ".pdf":
        raw = extract_pdf_text(path)
    elif suffix in (".txt", ".md", ".markdown"):
        raw = _read_text_guess(path)
    else:
        raise RuntimeError("只支持 txt / md / pdf 文件")

    chapters = _split_chapters(raw, markdown=is_md)
    if not chapters:
        raise RuntimeError("文件里没有可读的正文")

    digest = hashlib.sha1(
        f"{path.name}|{path.stat().st_size}".encode("utf-8")).hexdigest()
    old = re.fullmatch(r"(\d{6,})\.full\.txt", path.name, re.I)
    if old:
        book_id = old.group(1)
        book_name = ""
        meta_path = DATA_DIR / f"meta_{book_id}.json"
        if meta_path.exists():
            try:
                book_name = json.loads(meta_path.read_text(encoding="utf-8")).get(
                    "book_name", "")
            except Exception:
                book_name = ""
        if not book_name:
            book_name = re.sub(r"(?i)\.full$", "", path.stem).strip()
    else:
        book_id = str(int(digest[:15], 16))[:18].zfill(6)
        book_name = path.stem.strip() or f"导入书籍 {book_id}"
        book_name = re.sub(r"\.(txt|md|markdown|pdf)$", "", book_name, flags=re.I)

    parts: list[str] = []
    rows: list[dict] = []
    for i, (title, body) in enumerate(chapters, 1):
        title = title.strip() or f"第{i}章"
        parts.append(f"\n\n{'=' * 40}\n{title}\n{'=' * 40}\n\n{body.strip()}")
        rows.append({"item_id": f"import-{i}", "title": title, "order": i,
                     "locked": False, "volume": ""})

    (OUT_DIR / f"{book_id}.full.txt").write_text(
        "".join(parts).strip() + "\n", encoding="utf-8")
    (DATA_DIR / f"directory_{book_id}.json").write_text(
        json.dumps(rows, ensure_ascii=False, indent=1), encoding="utf-8")
    meta_path = DATA_DIR / f"meta_{book_id}.json"
    # 已经是在线书的 <书号>.full.txt 时，保留原 meta，避免以后不再追更目录
    if not (old and meta_path.exists()):
        meta_path.write_text(
            json.dumps({"book_name": book_name, "imported": True,
                        "source_file": path.name}, ensure_ascii=False, indent=1),
            encoding="utf-8")
    return book_id, book_name, len(rows)


# ---------------------------------------------------------------- 找书 / 相似推荐

FQ_BASE = "https://fanqienovel.com"
_BOOK_INFO_CACHE: dict[str, dict] = {}


def _fq_json(path: str, params: dict | None = None) -> dict:
    r = _web_session().get(FQ_BASE + path, params=params, timeout=15)
    r.raise_for_status()
    if not r.content:
        raise RuntimeError("接口返回空")
    return r.json()


def fetch_book_info(book_id: str) -> dict:
    """取书籍详情（书名、作者、分类标签、字数、阅读量），带内存缓存。"""
    book_id = str(book_id)
    hit = _BOOK_INFO_CACHE.get(book_id)
    if hit:
        return hit

    data = (_fq_json("/api/book/info", {"bookId": book_id}).get("data") or {})
    if not data.get("bookName"):
        raise RuntimeError(f"取不到书籍信息：{book_id}")

    tags: list[str] = []
    tag_ids: list[int] = []
    try:
        cats = json.loads(data.get("categoryV2") or "[]")
        # 主分类、主题标签（Dim=10）优先，玄幻/穿越这类大类放后面
        ordered = ([c for c in cats if c.get("MainCategory")]
                   + [c for c in cats if not c.get("MainCategory")
                      and c.get("Dim") == 10]
                   + [c for c in cats if not c.get("MainCategory")
                      and c.get("Dim") != 10])
        for c in ordered:
            name = c.get("Name")
            if name:
                tags.append(name)
            if c.get("ObjectId"):
                tag_ids.append(int(c["ObjectId"]))
    except (TypeError, ValueError):
        pass

    def _int(v) -> int:
        try:
            return int(str(v).replace(",", ""))
        except (TypeError, ValueError):
            return 0

    info = {
        "book_id": str(data.get("bookId") or book_id),
        "book_name": data.get("bookName") or "",
        "author": data.get("authorName") or data.get("author") or "",
        "abstract": (data.get("abstract") or "").strip(),
        "tags": tags,
        "tag_ids": tag_ids,
        "word_number": _int(data.get("wordNumber")),
        "read_count": _int(data.get("readCount")),
        "creation_status": str(data.get("creationStatus") or ""),
        "last_chapter": data.get("lastChapterTitle") or "",
    }
    _BOOK_INFO_CACHE[book_id] = info
    return info


def _search_fanqie(keyword: str, limit: int = 20) -> list[str]:
    """番茄站内搜索（经常被 bdturing 滑块拦截，能通就用）。"""
    r = _web_session().get(
        FQ_BASE + "/api/author/search/search_book/v1",
        params={"query_word": keyword, "app_id": "2503",
                "offset": "0", "limit": str(limit)},
        timeout=15)
    if not r.content:
        raise RuntimeError("番茄搜索接口被风控")
    data = r.json()
    if data.get("code") != 0:
        raise RuntimeError(data.get("message") or "番茄搜索失败")
    rows = (data.get("data") or {}).get("search_book_data_list") or []
    return [str(b.get("book_id")) for b in rows if b.get("book_id")]


def _search_bing(keyword: str, limit: int = 20) -> list[str]:
    """用必应索引搜站内页面，绕开番茄被滑块拦住的搜索接口。"""
    from urllib.parse import quote
    q = quote(f"site:fanqienovel.com/page {keyword}")
    url = (f"https://www.bing.com/search?format=rss&q={q}"
           "&setlang=zh-CN&count=30")
    r = _web_session().get(url, timeout=20)
    if r.status_code != 200:
        raise RuntimeError(f"必应搜索 HTTP {r.status_code}")
    ids: list[str] = []
    for m in re.finditer(r"fanqienovel\.com/page/(\d{6,})", r.text):
        bid = m.group(1)
        if bid not in ids:
            ids.append(bid)
    return ids[:limit]


def _search_toutiao(keyword: str, limit: int = 20) -> list[str]:
    """头条搜索会收录番茄书页，对新书比必应快。"""
    from urllib.parse import quote
    r = _web_session().get(
        "https://so.toutiao.com/search?keyword=" + quote(keyword), timeout=25)
    if r.status_code != 200:
        raise RuntimeError(f"头条搜索 HTTP {r.status_code}")
    ids: list[str] = []
    for m in re.finditer(r"fanqienovel\.com/(?:page|reader)/(\d{6,})", r.text):
        bid = m.group(1)
        if bid not in ids:
            ids.append(bid)
    return ids[:limit]


def _search_360(keyword: str, limit: int = 20) -> list[str]:
    """360 搜索的站内结果，作为必应/头条的补充。"""
    from urllib.parse import quote
    q = quote(f"site:fanqienovel.com {keyword}")
    r = _web_session().get("https://www.so.com/s?q=" + q, timeout=25)
    if r.status_code != 200:
        raise RuntimeError(f"360 搜索 HTTP {r.status_code}")
    ids: list[str] = []
    for m in re.finditer(r"fanqienovel\.com/(?:page|reader)/(\d{6,})", r.text):
        bid = m.group(1)
        if bid not in ids:
            ids.append(bid)
    return ids[:limit]


def _bing_suggest(keyword: str, limit: int = 6) -> list[str]:
    """短关键词的搜索建议，用来补全书名。"""
    r = _web_session().get("https://api.bing.com/osjson.aspx",
                           params={"query": keyword}, timeout=4)
    if r.status_code != 200 or not r.content:
        return []
    try:
        data = r.json()
    except ValueError:
        return []
    words = data[1] if isinstance(data, list) and len(data) > 1 else []
    return [str(w) for w in words][:limit]


def _query_variants(keyword: str) -> list[str]:
    """原词 + 按标点拆出的片段（主标题 / 副标题分开搜）。"""
    out = [keyword]
    for part in re.split(r"[：:，,、|/]+", keyword):
        part = part.strip()
        if len(part) >= 3 and part not in out:
            out.append(part)
    return out


# 书名里常见的同音/形近手误。搜索时补一个变体，例如「筑无上运朝」→「铸无上运朝」。
_CHAR_VARIANTS = {
    "筑": "铸", "铸": "筑", "诛": "珠", "珠": "诛",
    "萧": "箫", "箫": "萧", "辰": "晨", "晨": "辰", "尘": "晨",
    "凌": "菱", "菱": "凌", "霄": "宵", "宵": "霄",
    "澜": "兰", "兰": "澜", "瑶": "遥", "遥": "瑶",
    "嫣": "焉", "焉": "嫣", "锋": "峰", "峰": "锋",
    "彦": "颜", "颜": "彦", "漫": "慢", "慢": "漫",
}


def _typo_variants(text: str, limit: int = 2) -> list[str]:
    out: list[str] = []
    for i, ch in enumerate(text):
        alt = _CHAR_VARIANTS.get(ch)
        if not alt:
            continue
        cand = text[:i] + alt + text[i + 1:]
        if cand != text and cand not in out:
            out.append(cand)
            if len(out) >= limit:
                break
    return out


def _norm_title(text: str) -> str:
    return re.sub(r"[\s：:，,。！!？?、·\-—_（）()《》\"'“”‘’~～]+", "",
                  text or "").lower()


def _title_score(query: str, title: str) -> float:
    """书名和搜索词的相似度，用来把最像的结果排前面。

    以「最长公共子串 / 搜索词长度」为主：搜索词里被书名覆盖得越多越靠前，
    这样「主标题：副标题」这种混合词也能把真正匹配的书顶上来。
    """
    q, t = _norm_title(query), _norm_title(title)
    if not q or not t:
        return 0.0
    if q == t:
        return 100.0
    best = 0
    prev = [0] * (len(t) + 1)
    for i in range(1, len(q) + 1):
        cur = [0] * (len(t) + 1)
        qi = q[i - 1]
        for j in range(1, len(t) + 1):
            if qi == t[j - 1]:
                cur[j] = prev[j - 1] + 1
                if cur[j] > best:
                    best = cur[j]
        prev = cur
    score = 60.0 * best / len(q)
    if q in t:
        score += 10.0 * len(q) / len(t)
    elif t in q:
        score += 10.0 * len(t) / len(q)
    return score


def _fetch_infos(ids: list[str], timeout: float = 8.0) -> list[dict]:
    from concurrent.futures import ThreadPoolExecutor, as_completed
    out: dict[str, dict] = {}
    if not ids:
        return []
    pool = ThreadPoolExecutor(max_workers=min(10, len(ids)))
    futures = {pool.submit(fetch_book_info, bid): bid for bid in ids}
    try:
        for fut in as_completed(futures, timeout=timeout):
            try:
                info = fut.result()
            except Exception:
                continue
            out[info["book_id"]] = info
    except Exception:
        pass
    pool.shutdown(wait=False)
    return [out[bid] for bid in ids if bid in out]


def search_books(keyword: str) -> list[dict]:
    """按书名搜索，返回书籍详情列表。"""
    keyword = keyword.strip()
    ids: list[str] = []
    try:
        ids = _search_fanqie(keyword)
    except Exception:
        pass

    if len(ids) < 3:
        # 先按原词搜；搜不到再拆主标题/副标题，或用搜索建议补全书名
        queries = _query_variants(keyword)
        for q in list(queries):
            queries += [v for v in _typo_variants(q) if v not in queries]
        try:
            queries += [w for w in _bing_suggest(keyword) if w not in queries]
        except Exception:
            pass
        queries = queries[:6]
        sources = (_search_bing, _search_toutiao, _search_360)

        from concurrent.futures import ThreadPoolExecutor
        pool = ThreadPoolExecutor(max_workers=min(10, len(queries) * len(sources)))
        futures = [pool.submit(fn, q) for q in queries for fn in sources]
        for fut in futures:
            try:
                found = fut.result(timeout=8)
            except Exception:
                found = []
            for bid in found:
                if bid not in ids:
                    ids.append(bid)
        pool.shutdown(wait=False)

    if not ids:
        raise RuntimeError(
            "没搜到。可以只搜书名的一部分（比如副标题），或直接输入 book_id。")

    rows = _fetch_infos(ids[:16])
    if not rows:
        raise RuntimeError("搜到了链接，但读不到书籍信息")
    rows.sort(key=lambda r: _title_score(keyword, r.get("book_name", "")),
              reverse=True)
    return rows[:12]


def similar_books(book_id: str, limit: int = 20) -> list[dict]:
    """按当前书的分类标签，从书库找同类作品。"""
    src = fetch_book_info(book_id)
    tag_ids = src.get("tag_ids") or []
    if not tag_ids:
        raise RuntimeError("这本书没有分类标签，找不到相似作品")

    candidates: list[str] = []
    seen = {str(book_id)}
    # 这个书库接口的 category_id 实际不严格过滤，返回的是综合推荐；
    # 多翻几页扩大候选池，再按分类标签重合度排序。
    for page in range(3):
        try:
            data = _fq_json("/api/library/book_list", {
                "category_id": str(tag_ids[0]), "page_count": "10",
                "page_index": str(page), "book_status": "0",
                "word_count": "0", "sort": "0",
            })
        except Exception:
            continue
        for b in (data.get("data") or {}).get("book_list") or []:
            bid = str(b.get("book_id") or "")
            if bid and bid not in seen:
                seen.add(bid)
                candidates.append(bid)
        if len(candidates) >= 30:
            break

    if not candidates:
        raise RuntimeError("书库里没找到同类作品")

    infos = _fetch_infos(candidates[:30])
    src_tags = set(src.get("tags") or [])
    scored = [(len(src_tags & set(x.get("tags") or [])),
               x.get("read_count", 0), x) for x in infos]
    scored.sort(key=lambda x: (x[0], x[1]), reverse=True)
    matched = [x for x in scored if x[0] > 0]
    if len(matched) >= 5:
        scored = matched
    return [x[2] for x in scored[:limit]]


def _format_count(n: int, unit: str) -> str:
    if n <= 0:
        return ""
    if n >= 10000:
        return f"{n / 10000:.1f} 万{unit}"
    return f"{n} {unit}"


def book_row_text(info: dict) -> str:
    status = "已完结" if info.get("creation_status") == "0" else "连载中"
    tags = " / ".join((info.get("tags") or [])[:4]) or "未分类"
    meta = [info.get("author") or "佚名", tags]
    nums = [x for x in (_format_count(info.get("word_number", 0), "字"),
                        _format_count(info.get("read_count", 0), "阅读")) if x]
    head = f"《{info.get('book_name', '')}》  {status}"
    if (OUT_DIR / f"{info.get('book_id', '')}.full.txt").exists():
        head += "  · 已下载"
    lines = [head, " · ".join(meta)]
    if nums:
        lines.append(" · ".join(nums))
    abstract = re.sub(r"\s+", " ", info.get("abstract") or "").strip()
    if abstract:
        lines.append(abstract[:70] + ("…" if len(abstract) > 70 else ""))
    return "\n".join(lines)


_file_cache: dict[str, tuple[dict[int, str], dict[str, str], float, list]] = {}


def _parse_full(path) -> tuple[dict[int, str], dict[str, str], list[tuple[str, str]]]:
    txt = path.read_text(encoding="utf-8", errors="replace")
    marks = list(HEAD_RE.finditer(txt))
    by_order: dict[int, str] = {}
    by_title: dict[str, str] = {}
    sections: list[tuple[str, str]] = []
    for i, m in enumerate(marks):
        end = marks[i + 1].start() if i + 1 < len(marks) else len(txt)
        title = m.group(1).strip()
        body = txt[m.end():end].strip()
        if body.startswith(title):
            body = body[len(title):].lstrip()
        by_order[i + 1] = body
        by_title.setdefault(title, body)
        sections.append((title, body))
    return by_order, by_title, sections


def load_local(book_id: str):
    """解析 out/{book_id}.full.txt，返回 (按序正文, 按标题正文) 或 None。"""
    path = OUT_DIR / f"{book_id}.full.txt"
    if not path.exists():
        return None
    mtime = path.stat().st_mtime
    hit = _file_cache.get(book_id)
    if hit and hit[2] == mtime:
        return hit[0], hit[1]
    by_order, by_title, sections = _parse_full(path)
    _file_cache[book_id] = (by_order, by_title, mtime, sections)
    return by_order, by_title


def load_local_sections(book_id: str) -> list[tuple[str, str]]:
    """按文件顺序返回 [(标题, 正文)]，用于增量更新时重排整本。"""
    path = OUT_DIR / f"{book_id}.full.txt"
    if not path.exists():
        return []
    mtime = path.stat().st_mtime
    hit = _file_cache.get(book_id)
    if hit and hit[2] == mtime:
        return hit[3]
    by_order, by_title, sections = _parse_full(path)
    _file_cache[book_id] = (by_order, by_title, mtime, sections)
    return sections


_online_client = None


def _get_online_client():
    global _online_client
    if _online_client is None:
        signer = fqnet.Signer(SIGNER_URL)
        if not signer.alive():
            raise RuntimeError("签名服务没启动")
        if not fanqie.DEVICE_PATH.exists():
            dev = fqnet.Device.random()
            cli = fqnet.FqClient(dev, signer, verbose=False)
            cli.register()
            dev.save(fanqie.DEVICE_PATH)
        dev = fqnet.Device.load(fanqie.DEVICE_PATH)
        _online_client = fqnet.FqClient(dev, signer, min_interval=0.8, verbose=False)
    return _online_client


def _native_batch(book_id: str, item_ids: list[str],
                  timeout: float = 120.0) -> dict[str, str]:
    """签名服务自带的正文接口（/api/fqnovel/chapters/batch）。

    它用 jar 内部的设备池和签名取正文，能拿到网页端只给试读的锁定章。
    返回 {item_id: 纯正文}，正文开头的章节标题会被去掉。
    """
    if not item_ids:
        return {}
    r = _web_session().post(
        SIGNER_URL + "/api/fqnovel/chapters/batch",
        json={"bookId": book_id, "chapterIds": list(item_ids)},
        timeout=timeout)
    if r.status_code != 200:
        raise RuntimeError(f"本地正文接口 HTTP {r.status_code}")
    body = r.json()
    if body.get("code") != 0:
        raise RuntimeError(body.get("message") or "本地正文接口失败")
    out: dict[str, str] = {}
    for cid, ch in ((body.get("data") or {}).get("chapters") or {}).items():
        text = (ch.get("txtContent") or "").strip()
        title = (ch.get("chapterName") or "").strip()
        if title and text.startswith(title):
            text = text[len(title):].lstrip()
        if text:
            out[str(cid)] = text
    return out


def _web_chapter(item_id: str) -> tuple[str, bool]:
    """网页 SSR 取一章，返回 (正文, 是否完整)。锁定章只有试读片段。"""
    client = fanqie.FanqieClient(min_interval=0.6)
    ch = fanqie.Chapter(item_id=item_id, title="", order=0, locked=False)
    res = client.chapter(ch, fanqie.Decoder())
    return res.text or "", bool(res.complete)


def fetch_online(book_id: str, item_id: str) -> tuple[str, str]:
    """在线取一章：本地正文接口 → 移动端全文 → 网页试读。"""
    try:
        data = _native_batch(book_id, [item_id], timeout=60)
        text = data.get(item_id)
        if text:
            return "在线", text
    except Exception:
        pass

    try:
        cli = _get_online_client()
        key = cli.register_key()
        data = cli.batch_full([item_id], book_id)
        entry = data.get(item_id)
        if entry:
            text = cli.chapter_text(entry, key)
            if text:
                return "在线", text
    except Exception:
        pass

    text, complete = _web_chapter(item_id)
    if not text:
        raise RuntimeError("这一章取不到正文")
    return ("在线", text) if complete else ("试读", text)


def _fresh_online_client():
    """设备被服务端拒绝时，换一台新设备。

    先不落盘：如果新设备也取不到正文，就保留原来的 device.json，
    避免每次失败的更新都换掉一台设备。
    """
    global _online_client
    signer = fqnet.Signer(SIGNER_URL)
    if not signer.alive():
        raise RuntimeError("签名服务没启动，点顶部「签名」")
    dev = fqnet.Device.random()
    cli = fqnet.FqClient(dev, signer, min_interval=1.0, verbose=False)
    cli.register()
    _online_client = cli
    return cli


def _missing_rows(book_id: str, rows: list[dict]) -> list[dict]:
    """本地文件里还没有的章节。优先按标题比对，标题为空时退回章节序号。"""
    data = load_local(book_id)
    if not data:
        return list(rows)
    by_order, by_title = data
    have_titles = {t for t, body in by_title.items() if body.strip()}
    have_orders = {o for o, body in by_order.items() if body.strip()}
    todo: list[dict] = []
    for r in rows:
        title = (r.get("title") or "").strip()
        if title:
            if title in have_titles:
                continue
        elif r["order"] in have_orders:
            continue
        todo.append(r)
    return todo


def _collect_texts(cli, todo: list[dict], book_id: str, cb):
    """本地正文接口 → 移动端批量 → 网页逐章，三级兜底。

    返回 (texts, last_err)。texts 只含完整正文；网页只拿到试读片段的章节
    会被跳过，连续 5 章都失败就停下，避免为整本锁定书白跑上千次请求。
    """
    texts: dict[int, str] = {}
    last_err = ""
    ticked: set[int] = set()

    def tick(r: dict) -> None:
        if r["order"] in ticked:
            return
        ticked.add(r["order"])
        cb(r["order"], r["title"])

    # 1) 签名服务自带的正文接口：锁定章也能拿全文
    native_dead = False
    for n in range(0, len(todo), fqnet.BATCH_SIZE):
        chunk = todo[n:n + fqnet.BATCH_SIZE]
        try:
            data = _native_batch(book_id, [r["item_id"] for r in chunk])
        except Exception as e:  # noqa: BLE001
            last_err = str(e) or e.__class__.__name__
            native_dead = True
            break
        for r in chunk:
            text = data.get(r["item_id"])
            if text:
                texts[r["order"]] = text
                tick(r)
    if native_dead:
        print(f"本地正文接口失败：{last_err}", file=sys.stderr)

    # 2) Python 直连移动端接口
    mobile_dead = False
    for n in range(0, len(todo), fqnet.BATCH_SIZE):
        chunk = [r for r in todo[n:n + fqnet.BATCH_SIZE]
                 if r["order"] not in texts]
        if not chunk or mobile_dead:
            continue
        try:
            key = cli.register_key()
            data = cli.batch_full([r["item_id"] for r in chunk], book_id,
                                  download=True)
        except Exception as e:  # noqa: BLE001
            last_err = str(e) or e.__class__.__name__
            mobile_dead = True
            continue
        for r in chunk:
            entry = data.get(r["item_id"])
            if not entry:
                continue
            try:
                text = cli.chapter_text(entry, key)
            except Exception:  # noqa: BLE001
                continue
            if text:
                texts[r["order"]] = text
                tick(r)

    # 3) 网页 SSR：免费章能拿全文，锁定章只有试读
    rest = [r for r in todo if r["order"] not in texts]
    consecutive = 0
    for r in rest:
        try:
            text, complete = _web_chapter(r["item_id"])
        except Exception:  # noqa: BLE001
            text, complete = "", False
        if text and complete:
            texts[r["order"]] = text
            consecutive = 0
        else:
            consecutive += 1
        tick(r)
        if consecutive >= 5:
            break

    for r in todo:                 # 中途停下时也把进度补满
        tick(r)
    return texts, last_err


def _write_full(book_id: str, rows: list[dict], sections: list[tuple[str, str]],
                fetched: dict[int, str]) -> None:
    """按目录顺序重写全本：旧章节原样保留，新章节插到对应位置。"""
    old = list(sections)
    title_pos: dict[str, list[int]] = {}
    for i, (title, _body) in enumerate(old):
        title_pos.setdefault(title, []).append(i)
    used: set[int] = set()

    def block(title: str, body: str) -> str:
        return f"\n\n{'=' * 40}\n{title}\n{'=' * 40}\n\n{body}"

    parts: list[str] = []
    for r in rows:
        title = (r.get("title") or "").strip()
        body: str | None = None
        idxs = title_pos.get(title) or []
        idx = next((i for i in idxs if i not in used), None)
        if idx is not None:
            used.add(idx)
            body = old[idx][1]
        elif r["order"] in fetched:
            body = fetched[r["order"]]
        if body:
            parts.append(block(title, body))

    # 目录里已经删掉、但本地还有的章节放到最后，避免丢内容
    for i, (title, body) in enumerate(old):
        if i not in used and body:
            parts.append(block(title, body))

    out = OUT_DIR / f"{book_id}.full.txt"
    tmp = out.with_name(out.name + ".part")
    tmp.write_text("".join(parts).strip() + "\n", encoding="utf-8")
    tmp.replace(out)
    _file_cache.pop(book_id, None)


def download_book(book_id: str, progress=None, should_stop=None):
    """下载/更新整本到 out/{book_id}.full.txt，只补本地没有的章节。

    返回 (本次新增章数, 目录总章数, 目录 rows, 未取到章数)。
    progress(已处理, 总数, 描述) 可选。
    """
    rows = fetch_directory(book_id)          # 同时刷新目录缓存
    if rows and all(str(r.get("item_id", "")).startswith("import-") for r in rows):
        raise RuntimeError("这是本地导入的书，正文已经在本地，不需要下载")
    if not rows:
        raise RuntimeError("目录为空，检查书号或网络")

    todo = _missing_rows(book_id, rows)
    if not todo:
        return 0, len(rows), rows, 0

    total = len(todo)
    done = 0

    def cb(order: int, title: str) -> None:
        nonlocal done
        if should_stop and should_stop():
            raise RuntimeError("已取消下载")
        done += 1
        if progress:
            progress(done, total, f"第{order}章 {title}")

    fetched: dict[int, str] = {}
    mobile_err = ""
    try:
        cli = _get_online_client()
        fetched, mobile_err = _collect_texts(cli, todo, book_id, cb)
    except Exception as e:  # noqa: BLE001
        if "取消" in str(e):
            raise
        mobile_err = str(e) or mobile_err

    if (not fetched and mobile_err and "没启动" not in mobile_err
            and "ILLEGAL_ACCESS" not in mobile_err):
        # 空响应才是设备/签名被单独拒绝，换一台再试；
        # ILLEGAL_ACCESS 是番茄整体风控，换设备也没用，别白改 device.json
        try:
            cli = _fresh_online_client()
            fetched, mobile_err = _collect_texts(cli, todo, book_id, cb)
            if fetched:
                fanqie.DEVICE_PATH.parent.mkdir(parents=True, exist_ok=True)
                cli.device.save(fanqie.DEVICE_PATH)
        except Exception as e:  # noqa: BLE001
            if "取消" in str(e):
                raise
            mobile_err = str(e) or mobile_err

    if not fetched:
        if "没启动" in mobile_err:
            raise RuntimeError(mobile_err)
        raise RuntimeError(
            "没取到新章节：本地正文接口和番茄接口都没返回内容。\n"
            "确认签名服务是 UP（点顶部「签名」），本地已有的章节不受影响，"
            "可以稍后再试。")

    sections = load_local_sections(book_id)
    _write_full(book_id, rows, sections, fetched)
    return len(fetched), len(rows), rows, len(todo) - len(fetched)


# ---------------------------------------------------------------- 后台任务

class Task(QThread):
    ok = Signal(object)
    fail = Signal(str)

    def __init__(self, fn, parent=None):
        super().__init__(parent)
        self.fn = fn

    def run(self) -> None:
        try:
            self.ok.emit(self.fn())
        except Exception as e:  # noqa: BLE001
            self.fail.emit(str(e))


_RUNNING_TASKS: set[Task] = set()


class DownloadTask(QThread):
    """后台下载整本，带进度和取消。"""

    progress = Signal(int, int, str)
    ok = Signal(object)
    fail = Signal(str)

    def __init__(self, book_id: str, parent=None):
        super().__init__(parent)
        self.book_id = book_id
        self._stop = False

    def cancel(self) -> None:
        self._stop = True

    def run(self) -> None:
        try:
            res = download_book(
                self.book_id,
                progress=lambda d, t, m: self.progress.emit(d, t, m),
                should_stop=lambda: self._stop)
            self.ok.emit(res)
        except Exception as e:  # noqa: BLE001
            self.fail.emit(str(e))


_DOWNLOADS: set[DownloadTask] = set()


def start_download(owner, book_id: str, title: str,
                   on_done=None, on_fail=None) -> None:
    """弹进度条下载整本；owner 是父窗口。"""
    dlg = QProgressDialog(f"正在下载《{title}》…", "取消", 0, 100, owner)
    dlg.setWindowTitle("下载全本")
    dlg.setWindowModality(Qt.WindowModality.WindowModal)
    dlg.setMinimumDuration(0)
    dlg.setAutoClose(False)
    dlg.setAutoReset(False)
    dlg.setValue(0)
    dlg.setMinimumWidth(420)

    task = DownloadTask(book_id)
    dlg._task = task  # 防止被垃圾回收
    _DOWNLOADS.add(task)

    def on_prog(done: int, total: int, msg: str) -> None:
        total = max(total, 1)
        dlg.setMaximum(total)
        dlg.setValue(min(done, total))
        dlg.setLabelText(f"正在下载：{msg}\n{done} / {total} 章")

    def cleanup() -> None:
        _DOWNLOADS.discard(task)

    def done(res) -> None:
        cleanup()
        dlg.setValue(dlg.maximum())
        dlg.close()
        if on_done:
            on_done(res)

    def fail(msg: str) -> None:
        cleanup()
        dlg.close()
        if on_fail:
            on_fail(msg)
        elif "取消" not in msg:
            QMessageBox.warning(owner, "下载失败", msg)

    task.progress.connect(on_prog)
    task.ok.connect(done)
    task.fail.connect(fail)

    def on_cancel() -> None:
        task.cancel()
        dlg.setLabelText("正在取消…")

    dlg.canceled.connect(on_cancel)
    task.start()


# ---------------------------------------------------------------- 界面

# 阅读正文配色，与 Android 端保持一致的色值
LIGHT_READER_INK = "#232323"   # 浅色正文
LIGHT_READER_MUTED = "#8A8A8A"
DARK_READER_INK = "#E8E6E3"    # 深色正文（与 App 深色 ink 一致）
DARK_READER_MUTED = "#9A9FA6"

LIGHT_QSS = """
QWidget { background: #f6f6f7; color: #1f2328; }
QLineEdit, QComboBox, QListWidget, QTextBrowser {
    background: #ffffff; border: 1px solid #e4e4e8; border-radius: 8px;
}
QLineEdit { padding: 6px 10px; }
QLineEdit:focus { border-color: #ff7a45; }
QComboBox { padding: 5px 8px; }
QPushButton {
    background: #ffffff; border: 1px solid #e0e0e4; border-radius: 8px;
    padding: 6px 14px;
}
QPushButton:hover { background: #f0f0f2; }
QPushButton:disabled { color: #b0b0b6; }
QPushButton#primary {
    background: #ff6b35; color: #ffffff; border: none; font-weight: 600;
}
QPushButton#primary:hover { background: #ff7f4d; }
QListWidget { outline: none; }
QListWidget::item { padding: 9px 10px; border-bottom: 1px solid #f2f2f4; }
QListWidget::item:hover { background: #fff4ec; }
QListWidget::item:selected { background: #ffe3d1; color: #b23c0a; }
QSplitter::handle { background: transparent; width: 6px; }
QStatusBar { background: #f6f6f7; color: #6b6b73; }
"""

DARK_QSS = """
QWidget { background: #1b1c1f; color: #d8d8dc; }
QLineEdit, QComboBox, QListWidget, QTextBrowser {
    background: #24262a; border: 1px solid #34373d; border-radius: 8px;
}
QLineEdit { padding: 6px 10px; }
QLineEdit:focus { border-color: #ff7a45; }
QComboBox { padding: 5px 8px; }
QPushButton {
    background: #26282d; border: 1px solid #34373d; border-radius: 8px;
    padding: 6px 14px; color: #d8d8dc;
}
QPushButton:hover { background: #2e3137; }
QPushButton:disabled { color: #6a6c72; }
QPushButton#primary {
    background: #e85d2a; color: #ffffff; border: none; font-weight: 600;
}
QPushButton#primary:hover { background: #f26a38; }
QListWidget { outline: none; }
QListWidget::item { padding: 9px 10px; border-bottom: 1px solid #2a2c31; }
QListWidget::item:hover { background: #2d2621; }
QListWidget::item:selected { background: #4a2a1b; color: #ffb08a; }
QSplitter::handle { background: transparent; width: 6px; }
QStatusBar { background: #1b1c1f; color: #8a8c93; }
"""


class ReaderWindow(QMainWindow):
    def __init__(self) -> None:
        super().__init__()
        self.settings = QSettings("fanqie", "reader")

        self.book_id = ""
        self.book_name = ""
        self.chapters: list[dict] = []
        self.index_by_order: dict[int, int] = {}
        self.local = None                 # (by_order, by_title)
        self.online_cache: dict[tuple[str, int], tuple[str, str]] = {}
        self.current_index = -1
        self.current_text = ""
        self.current_title = ""
        self.current_notice = ""
        self.font_px = int(self.settings.value("font_px", 18))
        self.dark = self.settings.value("dark", "0") == "1"
        self.sort_desc = self.settings.value("sort_desc", "0") == "1"
        self.sidebar_collapsed = self.settings.value("sidebar_collapsed", "0") == "1"
        self.view: list[int] = []          # 列表行 -> chapters 下标
        self._split_sizes = [300, 740]
        self._tasks: set[Task] = set()
        self._token = 0
        self._closing = False
        self._signer_alive = False
        self._signer_starting = False
        self._signer_t0 = 0.0
        self._signer_timer = QTimer(self)
        self._signer_timer.setInterval(1000)
        self._signer_timer.timeout.connect(self._tick_signer)

        # 连续阅读
        self.continuous = self.settings.value("continuous", "1") == "1"
        self.cont_items: list[tuple[int, str, str]] = []   # (章节下标, 来源, 正文)
        self.cont_ranges: list[tuple[int, int, int]] = []  # (起始位置, 结束位置, 下标)
        self._cont_loading = False
        self._cont_done = False
        self._cont_token = 0
        self._syncing_selection = False
        self._cont_rendering = False
        self._last_touch = 0.0

        self.setWindowTitle("阅读器")
        self.resize(1040, 720)
        self.setMinimumSize(760, 520)

        self._build_ui()
        self._apply_theme()
        self._restore_state()
        self.check_signer()

    # -- 构建界面 --

    def _build_ui(self) -> None:
        root = QWidget()
        self.setCentralWidget(root)
        outer = QVBoxLayout(root)
        outer.setContentsMargins(12, 10, 12, 8)
        outer.setSpacing(10)

        # 顶栏
        bar = QHBoxLayout()
        bar.setSpacing(8)

        self.sidebar_btn = QPushButton("☰")
        self.sidebar_btn.setFixedWidth(42)
        self.sidebar_btn.setToolTip("收起/展开目录（Ctrl+B）")
        self.sidebar_btn.clicked.connect(self.toggle_sidebar)
        bar.addWidget(self.sidebar_btn)

        bar.addWidget(QLabel("书号"))
        self.input = QLineEdit()
        self.input.setPlaceholderText("输入 book_id，例如 7590221243043826712")
        self.input.setFixedWidth(300)
        self.input.returnPressed.connect(self.open_book)
        bar.addWidget(self.input)

        self.open_btn = QPushButton("打开")
        self.open_btn.setObjectName("primary")
        self.open_btn.clicked.connect(self.open_book)
        bar.addWidget(self.open_btn)

        self.find_btn = QPushButton("找书")
        self.find_btn.setToolTip("按书名搜索，或找当前书的相似作品")
        self.find_btn.clicked.connect(self.open_find_dialog)
        bar.addWidget(self.find_btn)

        self.shelf_btn = QPushButton("书架")
        self.shelf_btn.setToolTip("书架：保存、下载、删除书籍")
        self.shelf_btn.clicked.connect(self.open_shelf)
        bar.addWidget(self.shelf_btn)

        self.import_btn = QPushButton("导入")
        self.import_btn.setToolTip("导入本机 txt / md / pdf 小说")
        self.import_btn.clicked.connect(self.import_file)
        bar.addWidget(self.import_btn)

        self.signer_btn = QPushButton("签名")
        self.signer_btn.setToolTip("启动本地签名服务（锁定章节需要）")
        self.signer_btn.clicked.connect(self.start_signer)
        bar.addWidget(self.signer_btn)

        self.local_combo = QComboBox()
        self.local_combo.setFixedWidth(190)
        self.local_combo.currentIndexChanged.connect(self._pick_local)
        bar.addWidget(self.local_combo)
        self.refresh_local_combo()

        self.title_label = QLabel("")
        self.title_label.setStyleSheet("font-size:15px; font-weight:600;")
        self.title_label.setSizePolicy(QSizePolicy.Policy.Expanding,
                                       QSizePolicy.Policy.Preferred)
        bar.addWidget(self.title_label, 1)

        self.theme_btn = QPushButton("🌙" if not self.dark else "☀")
        self.theme_btn.setFixedWidth(42)
        self.theme_btn.setToolTip("切换日间/夜间")
        self.theme_btn.clicked.connect(self.toggle_theme)
        bar.addWidget(self.theme_btn)
        outer.addLayout(bar)

        # 主体
        split = QSplitter(Qt.Orientation.Horizontal)
        self.split = split
        outer.addWidget(split, 1)

        left = QWidget()
        self.left_panel = left
        lv = QVBoxLayout(left)
        lv.setContentsMargins(0, 0, 0, 0)
        lv.setSpacing(8)
        self.filter = QLineEdit()
        self.filter.setPlaceholderText("搜索章节：章号或标题关键字")
        self.filter.textChanged.connect(self.apply_filter)

        search_row = QHBoxLayout()
        search_row.setSpacing(6)
        search_row.addWidget(self.filter, 1)
        self.sort_btn = QPushButton()
        self.sort_btn.setFixedWidth(84)
        self.sort_btn.setToolTip("切换章节正序 / 倒序")
        self.sort_btn.clicked.connect(self.toggle_sort)
        search_row.addWidget(self.sort_btn)
        lv.addLayout(search_row)

        self.list = QListWidget()
        self.list.setUniformItemSizes(True)
        self.list.setSelectionMode(QAbstractItemView.SelectionMode.SingleSelection)
        self.list.currentRowChanged.connect(self._on_row_changed)
        lv.addWidget(self.list, 1)

        self.count_label = QLabel("尚未打开书籍")
        self.count_label.setStyleSheet("color:#8a8c93; font-size:12px;")
        lv.addWidget(self.count_label)
        split.addWidget(left)

        right = QWidget()
        rv = QVBoxLayout(right)
        rv.setContentsMargins(0, 0, 0, 0)
        rv.setSpacing(8)

        head = QHBoxLayout()
        self.chapter_label = QLabel("")
        self.chapter_label.setStyleSheet("font-size:16px; font-weight:600;")
        head.addWidget(self.chapter_label, 1)

        self.fav_btn = QPushButton("☆ 收藏")
        self.fav_btn.setToolTip("把当前书保存到书架")
        self.fav_btn.setFixedWidth(88)
        self.fav_btn.clicked.connect(self.toggle_favorite)
        head.addWidget(self.fav_btn)

        self.download_btn = QPushButton("下载")
        self.download_btn.setToolTip("把整本书下载到本地，断网也能看")
        self.download_btn.setFixedWidth(70)
        self.download_btn.clicked.connect(self.download_current)
        head.addWidget(self.download_btn)

        self.source_label = QLabel("")
        self.source_label.setStyleSheet("color:#8a8c93; font-size:12px;")
        head.addWidget(self.source_label)
        rv.addLayout(head)

        self.reader = QTextBrowser()
        self.reader.setOpenExternalLinks(False)
        self.reader.setFrameShape(QFrame.Shape.NoFrame)
        self.reader.setReadOnly(True)
        rv.addWidget(self.reader, 1)

        foot = QHBoxLayout()
        self.prev_btn = QPushButton("← 上一章")
        self.prev_btn.clicked.connect(lambda: self.step(-1))
        self.next_btn = QPushButton("下一章 →")
        self.next_btn.clicked.connect(lambda: self.step(1))
        self.progress_label = QLabel("—")
        self.progress_label.setStyleSheet("color:#8a8c93; font-size:12px;")

        small_btn = QPushButton("A−")
        small_btn.setFixedWidth(46)
        small_btn.setToolTip("缩小字号（Ctrl+- / Ctrl+滚轮）")
        small_btn.clicked.connect(lambda: self.change_font(-1))
        big_btn = QPushButton("A+")
        big_btn.setFixedWidth(46)
        big_btn.setToolTip("放大字号（Ctrl++ / Ctrl+滚轮）")
        big_btn.clicked.connect(lambda: self.change_font(1))

        foot.addWidget(self.prev_btn)
        foot.addWidget(self.next_btn)
        self.cont_btn = QPushButton()
        self.cont_btn.setFixedWidth(86)
        self.cont_btn.setToolTip("连续阅读：滚到章末自动加载下一章")
        self.cont_btn.clicked.connect(self.toggle_continuous)
        foot.addWidget(self.cont_btn)
        foot.addStretch(1)
        foot.addWidget(self.progress_label)
        foot.addStretch(1)
        foot.addWidget(small_btn)
        foot.addWidget(big_btn)
        rv.addLayout(foot)

        split.addWidget(right)
        sizes = self.settings.value("split_sizes")
        if isinstance(sizes, list) and len(sizes) == 2:
            try:
                self._split_sizes = [int(sizes[0]), int(sizes[1])]
            except (TypeError, ValueError):
                pass
        split.setSizes(self._split_sizes)
        split.setStretchFactor(0, 0)
        split.setStretchFactor(1, 1)

        self._update_sort_btn()
        self.left_panel.setVisible(not self.sidebar_collapsed)
        self._update_sidebar_btn()

        self.statusBar().showMessage("输入书号后点「打开」")

        for key, delta in ((Qt.Key.Key_Right, 1), (Qt.Key.Key_Left, -1)):
            sc = QShortcut(QKeySequence(key), self.reader)
            sc.setContext(Qt.ShortcutContext.WidgetWithChildrenShortcut)
            sc.activated.connect(lambda d=delta: self.step(d))

        sidebar_sc = QShortcut(QKeySequence("Ctrl+B"), self)
        sidebar_sc.activated.connect(self.toggle_sidebar)

        zoom_in = QShortcut(QKeySequence.StandardKey.ZoomIn, self)
        zoom_in.activated.connect(lambda: self.change_font(1))
        zoom_out = QShortcut(QKeySequence.StandardKey.ZoomOut, self)
        zoom_out.activated.connect(lambda: self.change_font(-1))
        reset_zoom = QShortcut(QKeySequence("Ctrl+0"), self)
        reset_zoom.activated.connect(self.reset_font)

        self.reader.installEventFilter(self)
        self.reader.verticalScrollBar().valueChanged.connect(self._on_reader_scroll)
        self._update_cont_btn()
        self._update_fav_btn()
        self._update_download_btn()

    # -- 主题 / 状态 --

    def _apply_theme(self) -> None:
        self.setStyleSheet(DARK_QSS if self.dark else LIGHT_QSS)
        self.theme_btn.setText("☀" if self.dark else "🌙")
        if self.continuous and self.cont_items:
            self._render_cont(keep_ratio=True)
        elif self.current_text:
            self._render(self.current_title, self.current_text, keep_ratio=True)

    def toggle_theme(self) -> None:
        self.dark = not self.dark
        self.settings.setValue("dark", "1" if self.dark else "0")
        self._apply_theme()

    def _update_sort_btn(self) -> None:
        self.sort_btn.setText("倒序 ↓" if not self.sort_desc else "正序 ↑")

    def toggle_sort(self) -> None:
        self.sort_desc = not self.sort_desc
        self.settings.setValue("sort_desc", "1" if self.sort_desc else "0")
        self._update_sort_btn()
        if self.chapters:
            self._rebuild_list(keep_index=self.current_index)

    def _update_sidebar_btn(self) -> None:
        self.sidebar_btn.setText("☰")
        self.sidebar_btn.setToolTip(
            "展开目录（Ctrl+B）" if self.sidebar_collapsed
            else "收起目录（Ctrl+B）")

    def toggle_sidebar(self) -> None:
        self.sidebar_collapsed = not self.sidebar_collapsed
        if self.sidebar_collapsed:
            self._split_sizes = self.split.sizes()
        self.left_panel.setVisible(not self.sidebar_collapsed)
        if not self.sidebar_collapsed:
            sizes = self._split_sizes if sum(self._split_sizes) > 0 else [300, 740]
            self.split.setSizes(sizes)
        self.settings.setValue("sidebar_collapsed",
                               "1" if self.sidebar_collapsed else "0")
        self._update_sidebar_btn()

    def _restore_state(self) -> None:
        geo = self.settings.value("geometry")
        if geo is not None:
            self.restoreGeometry(geo)
        last = self.settings.value("last_book", "")
        if last:
            self.input.setText(str(last))
            self.open_book()

    def closeEvent(self, event) -> None:  # noqa: N802
        self._closing = True
        self.settings.setValue("geometry", self.saveGeometry())
        if not self.sidebar_collapsed:
            self.settings.setValue("split_sizes", self.split.sizes())
        if self.book_id:
            self.settings.setValue("last_book", self.book_id)
            if 0 <= self.current_index < len(self.chapters):
                self.settings.setValue(f"pos_{self.book_id}",
                                       self.chapters[self.current_index]["order"])
                self._touch_shelf(self.chapters[self.current_index]["order"])
        # 等在跑的后台任务收尾，避免退出时 QThread 还在运行
        for t in list(_DOWNLOADS):
            t.cancel()
        deadline = time.time() + 5
        while (self._tasks or _DOWNLOADS) and time.time() < deadline:
            for t in list(self._tasks) + list(_DOWNLOADS):
                t.wait(100)
        for t in list(self._tasks) + list(_DOWNLOADS):
            if t.isRunning():
                t.terminate()
                t.wait(500)
        super().closeEvent(event)

    # -- 打开书籍 --

    def _start(self, fn, on_ok, on_fail=None) -> None:
        task = Task(fn)
        self._tasks.add(task)
        task.ok.connect(on_ok)
        task.fail.connect(on_fail or (lambda msg: self.statusBar().showMessage(msg)))
        task.finished.connect(lambda t=task: self._tasks.discard(t))
        task.start()

    # -- 签名服务（锁定章节需要） --

    def _probe_signer(self) -> bool:
        return bool(_find_live_signer())

    def _tick_signer(self) -> None:
        if not self._signer_starting:
            self._signer_timer.stop()
            return
        waited = int(time.time() - self._signer_t0)
        port = SIGNER_URL.rsplit(":", 1)[-1]
        self.statusBar().showMessage(
            f"签名服务启动中（端口 {port}），已等 {waited} 秒…")

    def _update_signer_btn(self) -> None:
        if self._signer_starting:
            self.signer_btn.setEnabled(False)
            self.signer_btn.setText("签名启动中…")
            self.signer_btn.setToolTip("签名服务正在启动，通常 10~20 秒")
            return
        self.signer_btn.setEnabled(True)
        if self._signer_alive:
            self.signer_btn.setText("签名 ✓")
            self.signer_btn.setToolTip(
                f"签名服务正在运行（{SIGNER_URL.rsplit(':', 1)[-1]} 端口），锁定章节可看全文")
        else:
            self.signer_btn.setText("签名")
            self.signer_btn.setToolTip("签名服务未启动，点此启动（锁定章节需要）")

    def check_signer(self) -> None:
        """启动时后台探测签名服务，刷新按钮状态。"""
        def done(ok) -> None:
            self._signer_alive = bool(ok)
            self._update_signer_btn()
            if self.chapters:
                self._rebuild_list(self.current_index)

        def fail(_msg: str) -> None:
            self._signer_alive = False
            self._update_signer_btn()

        self._start(self._probe_signer, done, fail)

    def start_signer(self) -> None:
        """启动 ./签名服务，并后台等待它就绪。"""
        if self._signer_starting:
            return
        if self._probe_signer():
            self._signer_alive = True
            self._update_signer_btn()
            self.statusBar().showMessage("签名服务已在运行，锁定章节可看全文", 5000)
            return

        # 清理上次启动失败后卡住的旧进程，再找一个空闲端口
        killed = _cleanup_stale_signers()
        port = _pick_free_port()
        if not port:
            QMessageBox.warning(
                self, "签名服务",
                f"{SIGNER_DEFAULT_PORT}~{SIGNER_DEFAULT_PORT + 20} 都被占用了，"
                "先关掉占端口的程序再试。")
            return

        global SIGNER_URL
        SIGNER_URL = f"http://127.0.0.1:{port}"
        try:
            SIGNER_PORT_FILE.write_text(str(port), encoding="utf-8")
        except OSError:
            pass

        log_path = BASE / "vendor" / "signer-ui.log"
        log_path.parent.mkdir(exist_ok=True)
        offset = log_path.stat().st_size if log_path.exists() else 0
        try:
            proc = _launch_signer(port, log_path)
        except Exception as e:  # noqa: BLE001
            QMessageBox.critical(self, "签名服务", f"启动失败：{e}")
            return

        self._signer_starting = True
        self._signer_t0 = time.time()
        self._update_signer_btn()
        self._signer_timer.start()
        msg = f"签名服务启动中（端口 {port}），通常 10~20 秒…"
        if killed:
            msg += f" 已清理旧进程 {', '.join(killed)}"
        self.statusBar().showMessage(msg)
        self._wait_signer(time.time() + 45, proc, log_path, offset)

    def _wait_signer(self, deadline: float, proc, log_path: Path,
                     offset: int) -> None:
        def poll() -> str:
            while time.time() < deadline:
                if self._closing:
                    return "closed"
                if self._probe_signer():
                    return "ok"
                tail = _read_log_since(log_path, offset)
                if "APPLICATION FAILED TO START" in tail or "BindException" in tail:
                    return "port"
                if proc.poll() is not None:
                    return "exit"
                time.sleep(1)
            return "timeout"

        def done(res) -> None:
            self._signer_starting = False
            self._signer_timer.stop()
            self._signer_alive = res == "ok"
            self._update_signer_btn()
            if self.chapters:
                self._rebuild_list(self.current_index)
            if res == "ok":
                self.statusBar().showMessage("签名服务已就绪，锁定章节可看全文", 8000)
            elif res == "closed":
                return
            elif res == "timeout":
                self.statusBar().showMessage(
                    "签名服务启动超时（45 秒），详见 vendor/signer-ui.log", 12000)
            elif res == "port":
                self.statusBar().showMessage(
                    "签名服务启动失败：端口被占用，详见 vendor/signer-ui.log", 15000)
            else:
                self.statusBar().showMessage(
                    "签名服务启动失败：进程已退出，详见 vendor/signer-ui.log", 15000)

        def fail(msg: str) -> None:
            self._signer_starting = False
            self._signer_timer.stop()
            self._signer_alive = False
            self._update_signer_btn()
            self.statusBar().showMessage(f"签名服务启动失败：{msg}", 12000)

        self._start(poll, done, fail)

    def refresh_local_combo(self) -> None:
        """重建本机书籍下拉框（显示书名，数据存 book_id）。"""
        self.local_combo.blockSignals(True)
        self.local_combo.clear()
        self.local_combo.addItem("本机已下载…", "")
        for p in sorted(OUT_DIR.glob("*.full.txt")):
            bid = p.name.replace(".full.txt", "")
            label = bid
            meta = DATA_DIR / f"meta_{bid}.json"
            if meta.exists():
                try:
                    name = json.loads(meta.read_text(encoding="utf-8")).get("book_name")
                    if name:
                        label = name if len(name) <= 18 else name[:17] + "…"
                except Exception:
                    pass
            self.local_combo.addItem(label, bid)
            self.local_combo.setItemData(self.local_combo.count() - 1, bid,
                                         Qt.ItemDataRole.ToolTipRole)
        self.local_combo.blockSignals(False)

    def import_file(self) -> None:
        path, _ = QFileDialog.getOpenFileName(
            self, "导入小说", "",
            "小说文件 (*.txt *.md *.markdown *.pdf);;所有文件 (*)")
        if not path:
            return
        self.import_btn.setEnabled(False)
        self.statusBar().showMessage(f"正在导入 {Path(path).name} …")

        def ok(result) -> None:
            self.import_btn.setEnabled(True)
            bid, name, count = result
            self.refresh_local_combo()
            self._shelf_ensure(bid, name)
            self.input.setText(bid)
            self.open_book()
            self.statusBar().showMessage(f"已导入《{name}》，共 {count} 章")

        def fail(msg: str) -> None:
            self.import_btn.setEnabled(True)
            QMessageBox.warning(self, "导入失败", msg)

        self._start(lambda: import_book(Path(path)), ok, fail)

    def _pick_local(self, index: int) -> None:
        bid = self.local_combo.itemData(index)
        if bid:
            self.input.setText(bid)
            self.open_book()
        self.local_combo.setCurrentIndex(0)

    # -- 书架 / 下载 --

    def open_shelf(self) -> None:
        dlg = ShelfDialog(self)
        dlg.exec()
        self.refresh_local_combo()
        self._update_fav_btn()
        self._update_download_btn()

    def _update_fav_btn(self) -> None:
        has_book = bool(self.book_id)
        self.fav_btn.setEnabled(has_book)
        if has_book and self.book_id in load_shelf():
            self.fav_btn.setText("★ 已收藏")
            self.fav_btn.setToolTip("已保存到书架，点此移出")
        else:
            self.fav_btn.setText("☆ 收藏")
            self.fav_btn.setToolTip("把当前书保存到书架")

    def _update_download_btn(self) -> None:
        has_book = bool(self.book_id)
        imported = has_book and is_imported(self.book_id)
        self.download_btn.setEnabled(has_book and not imported)
        if not has_book:
            self.download_btn.setText("下载")
            self.download_btn.setToolTip("打开一本书后可下载")
        elif imported:
            self.download_btn.setText("已导入")
            self.download_btn.setToolTip("本地导入的书，正文已经在本地")
        elif (OUT_DIR / f"{self.book_id}.full.txt").exists():
            self.download_btn.setText("更新")
            self.download_btn.setToolTip("重新下载，补齐最新章节")
        else:
            self.download_btn.setText("下载")
            self.download_btn.setToolTip("把整本书下载到本地，断网也能看")

    def toggle_favorite(self) -> None:
        if not self.book_id:
            return
        shelf = load_shelf()
        if self.book_id in shelf:
            shelf.pop(self.book_id, None)
            save_shelf(shelf)
            self.statusBar().showMessage("已移出书架（本地文件保留）", 4000)
        else:
            shelf[self.book_id] = {
                "title": self.book_name or book_meta(self.book_id).get("book_name", ""),
                "added": int(time.time()),
                "last_read": int(time.time()),
                "last_order": (self.chapters[self.current_index]["order"]
                               if 0 <= self.current_index < len(self.chapters)
                               else 0),
            }
            save_shelf(shelf)
            self.statusBar().showMessage("已保存到书架", 4000)
        self._update_fav_btn()

    def _touch_shelf(self, order: int | None = None) -> None:
        """更新书架里的最近阅读时间和进度（节流写盘）。"""
        if not self.book_id or self.book_id not in load_shelf():
            return
        now = time.time()
        if order is not None:
            self.settings.setValue(f"pos_{self.book_id}", order)
        if now - self._last_touch < 15 and order is None:
            return
        self._last_touch = now
        shelf = load_shelf()
        entry = shelf.get(self.book_id)
        if entry is None:
            return
        entry["last_read"] = int(now)
        if self.book_name:
            entry["title"] = self.book_name
        if order is not None:
            entry["last_order"] = order
        elif 0 <= self.current_index < len(self.chapters):
            entry["last_order"] = self.chapters[self.current_index]["order"]
        save_shelf(shelf)

    def _shelf_ensure(self, bid: str, title: str = "") -> None:
        """把书加入书架（已存在则不动）。"""
        shelf = load_shelf()
        if bid in shelf:
            return
        shelf[bid] = {
            "title": title or book_meta(bid).get("book_name", "") or f"《{bid}》",
            "added": int(time.time()),
            "last_read": int(time.time()),
            "last_order": 0,
        }
        save_shelf(shelf)
        if bid == self.book_id:
            self._update_fav_btn()

    def download_current(self) -> None:
        if not self.book_id:
            return
        if is_imported(self.book_id):
            QMessageBox.information(self, "下载", "这本书是本地导入的，正文已经在本地。")
            return
        bid, title = self.book_id, self.book_name or self.book_id
        self._shelf_ensure(bid, self.book_name)
        self.download_btn.setEnabled(False)
        start_download(self, bid, title,
                       on_done=lambda res: self._on_download_done(bid, res),
                       on_fail=lambda msg: self._on_download_fail(msg))

    def _on_download_done(self, bid: str, res) -> None:
        ok, total, rows, missing = res
        shelf = load_shelf()
        if bid in shelf:
            data = load_local(bid)
            shelf[bid]["chapters"] = len(data[0]) if data else total
            shelf[bid]["last_read"] = int(time.time())
            save_shelf(shelf)
        self._update_download_btn()
        self.refresh_local_combo()
        if self.book_id == bid and rows:
            name = self.book_name or book_meta(bid).get("book_name", "")
            self._on_book_loaded(bid, rows, name)

        if missing:
            msg = (f"更新了 {ok} 章，还有 {missing} 章没取到。\n"
                   f"本地已有的章节不受影响，可以稍后再试。")
            self.statusBar().showMessage(
                f"部分更新：新增 {ok} 章，{missing} 章未取到", 10000)
            QMessageBox.information(self, "部分章节未更新", msg)
        elif ok == 0:
            self.statusBar().showMessage(f"已是最新，共 {total} 章", 8000)
        elif ok < total:
            self.statusBar().showMessage(
                f"更新完成：新增 {ok} 章，本地共 {total} 章", 8000)
        else:
            self.statusBar().showMessage(
                f"下载完成：{ok} / {total} 章，已保存到本地", 8000)

    def _on_download_fail(self, msg: str) -> None:
        self._update_download_btn()
        if "取消" in msg:
            self.statusBar().showMessage("已取消下载", 4000)
        else:
            self.statusBar().showMessage(msg.splitlines()[0], 10000)
            QMessageBox.warning(self, "下载 / 更新失败", msg)

    def open_find_dialog(self) -> None:
        dlg = FindBookDialog(self, self.book_id, self.book_name)
        if dlg.exec() == QDialog.DialogCode.Accepted and dlg.selected_book_id:
            self.input.setText(dlg.selected_book_id)
            self.open_book()

    def open_book(self) -> None:
        bid = self.input.text().strip()
        if not re.fullmatch(r"\d{6,}", bid):
            QMessageBox.warning(self, "书号不对", "请输入纯数字的 book_id。")
            return
        self.book_id = bid
        self.book_name = ""
        self.chapters = []
        self.view = []
        self.index_by_order = {}
        self.local = None
        self.online_cache.clear()
        self.current_index = -1
        self.current_text = ""
        self.cont_items = []
        self.cont_ranges = []
        self._cont_token += 1
        self._cont_loading = False
        self._cont_done = True
        self.list.clear()
        self.chapter_label.setText("")
        self.source_label.setText("")
        self.progress_label.setText("—")
        self.count_label.setText("正在获取目录…")
        self.statusBar().showMessage(f"正在打开 {bid} …")
        self.reader.setHtml("<p style='color:#999'>正在加载目录…</p>")
        self._update_fav_btn()
        self._update_download_btn()

        def job():
            rows = fetch_directory(bid)
            name = fetch_book_name(bid, rows[0]["item_id"]) if rows else ""
            return rows, name

        self._start(job, lambda r: self._on_book_loaded(bid, *r))

    def open_book_by_id(self, bid: str) -> None:
        self.input.setText(bid)
        self.open_book()

    def clear_current_book(self) -> None:
        self.book_id = ""
        self.book_name = ""
        self.chapters = []
        self.view = []
        self.index_by_order = {}
        self.local = None
        self.current_index = -1
        self.current_text = ""
        self.cont_items = []
        self.cont_ranges = []
        self._cont_token += 1
        self._cont_loading = False
        self._cont_done = True
        self.list.clear()
        self.chapter_label.setText("")
        self.source_label.setText("")
        self.progress_label.setText("—")
        self.count_label.setText("尚未打开书籍")
        self.title_label.setText("")
        self.setWindowTitle("阅读器")
        self.reader.setHtml("")
        self._update_fav_btn()
        self._update_download_btn()

    def _on_book_loaded(self, bid: str, rows: list[dict], name: str) -> None:
        if bid != self.book_id:
            return
        self.chapters = rows
        self.view = []
        self.book_name = name
        self.local = load_local(bid)
        self.index_by_order = {ch["order"]: i for i, ch in enumerate(rows)}
        self.cont_items = []
        self.cont_ranges = []
        self.current_text = ""

        title = f"《{name}》" if name else f"《{bid}》"
        self.title_label.setText(title)
        self.setWindowTitle(f"{title} - 阅读器")

        cached = len(self.local[0]) if self.local else 0
        self.count_label.setText(f"共 {len(rows)} 章 · 本地缓存 {cached} 章")
        self.statusBar().showMessage(f"已打开 {title}，共 {len(rows)} 章")

        # 书架里已有这本书时，顺便更新书名
        shelf = load_shelf()
        if bid in shelf:
            if name:
                shelf[bid]["title"] = name
            shelf[bid]["chapters"] = len(rows)
            shelf[bid]["last_read"] = int(time.time())
            save_shelf(shelf)
        self._update_fav_btn()
        self._update_download_btn()

        last = self.settings.value(f"pos_{bid}", None)
        target = 0
        if last is not None:
            try:
                target = self.index_by_order.get(int(last), 0)
            except (TypeError, ValueError):
                target = 0

        self.current_index = target
        self._rebuild_list()
        if not self.view:
            self.current_index = -1
            self.reader.setHtml("<p style='color:#999'>这本书没有可读章节。</p>")
            return
        target_row = self.view.index(target) if target in self.view else 0
        item = self.list.item(target_row)
        self.list.setCurrentRow(target_row)
        if item is not None:
            self.list.scrollToItem(item)

    def _has_local(self, ch: dict) -> bool:
        if not self.local:
            return False
        by_order, by_title = self.local
        return ch["order"] in by_order or ch["title"] in by_title

    # -- 章节 --

    def _rebuild_list(self, keep_index: int | None = None) -> None:
        """按当前正序/倒序重建列表；keep_index 是 chapters 里的下标。"""
        self.view = list(range(len(self.chapters)))
        if self.sort_desc:
            self.view.reverse()

        self.list.blockSignals(True)
        self.list.setUpdatesEnabled(False)
        self.list.clear()
        for idx in self.view:
            ch = self.chapters[idx]
            item = QListWidgetItem(ch["title"] or f"第{ch['order']}章")
            if ch.get("locked") and not self._has_local(ch):
                item.setForeground(QColor("#9a9aa2"))
                if self._signer_alive:
                    item.setToolTip("锁定章节，点开即可通过签名服务读取全文")
                else:
                    item.setToolTip("锁定章节，在线只能试读；点顶部「签名」可看全文")
            item.setData(Qt.ItemDataRole.UserRole, idx)
            self.list.addItem(item)
        self.list.setCurrentRow(-1)
        self.list.setUpdatesEnabled(True)
        self.list.blockSignals(False)
        self.apply_filter(self.filter.text())

        if keep_index is not None and keep_index in self.view:
            row = self.view.index(keep_index)
            self.list.blockSignals(True)
            self.list.setCurrentRow(row)
            self.list.blockSignals(False)
            self.list.scrollToItem(self.list.item(row))

    def apply_filter(self, text: str) -> None:
        q = text.strip().lower()
        for i in range(self.list.count()):
            item = self.list.item(i)
            item.setHidden(bool(q) and q not in item.text().lower())

    def _on_row_changed(self, row: int) -> None:
        if row < 0 or row >= len(self.view):
            return
        if self._syncing_selection:
            return
        idx = self.view[row]
        # 切书或重新加载目录的瞬间，列表行可能还指向旧书的章节，直接忽略
        if not 0 <= idx < len(self.chapters):
            return
        self.current_index = idx
        ch = self.chapters[idx]
        self.chapter_label.setText(ch["title"])
        self.progress_label.setText(f"{self.current_index + 1} / {len(self.chapters)}")
        self._touch_shelf(ch["order"])
        if self.continuous:
            self._start_cont(self.current_index)
        else:
            self._load_single(ch)

    def _cached_text(self, ch: dict):
        hit = self.online_cache.get((self.book_id, ch["order"]))
        if hit:
            return hit
        if self.local:
            by_order, by_title = self.local
            # 先按标题找：目录中间插入新章后，文件序号会和章节号错位
            body = by_title.get(ch["title"]) or by_order.get(ch["order"])
            if body:
                return ("本地", body)
        return None

    def _fetch_chapter(self, ch: dict, on_ok, on_fail) -> None:
        hit = self._cached_text(ch)
        if hit:
            on_ok(hit)
            return
        bid, order, item_id = self.book_id, ch["order"], ch["item_id"]

        def ok(result):
            source, text = result
            # 试读不缓存，避免签名服务启动后还一直显示片段
            if source != "试读":
                self.online_cache[(bid, order)] = (source, text)
            on_ok(result)

        self._start(lambda: fetch_online(bid, item_id), ok, on_fail)

    def _load_single(self, ch: dict) -> None:
        self.cont_items = []
        self.cont_ranges = []
        self._cont_done = True
        hit = self._cached_text(ch)
        if hit:
            self._show(hit[0], hit[1])
            return

        self.source_label.setText("加载中…")
        self.current_text = ""
        self.reader.setHtml("<p style='color:#999'>正在获取正文…</p>")
        self._token += 1
        token = self._token

        def ok(result):
            if token != self._token:
                return
            self._show(result[0], result[1])

        def fail(msg: str):
            if token != self._token:
                return
            self._show_fail(msg)

        self._fetch_chapter(ch, ok, fail)

    def _show_fail(self, msg: str) -> None:
        self.source_label.setText("失败")
        self.reader.setHtml(
            "<p style='color:#c0392b'>这一章取不到正文。</p>"
            f"<p style='color:#888;font-size:13px'>{html.escape(msg)}</p>"
            "<p style='color:#888;font-size:13px'>锁定章节需要先点顶部「签名」"
            "启动签名服务。</p>")

    @staticmethod
    def _strip_title(text: str, title: str) -> str:
        stripped = text.lstrip()
        if title and stripped.startswith(title):
            stripped = stripped[len(title):].lstrip()
        return stripped or text

    # -- 连续阅读 --

    def toggle_continuous(self) -> None:
        self.continuous = not self.continuous
        self.settings.setValue("continuous", "1" if self.continuous else "0")
        self._update_cont_btn()
        if self.chapters and 0 <= self.current_index < len(self.chapters):
            ch = self.chapters[self.current_index]
            if self.continuous:
                self._start_cont(self.current_index)
            else:
                self._load_single(ch)

    def _update_cont_btn(self) -> None:
        self.cont_btn.setText("连续 ✓" if self.continuous else "单章")
        self.cont_btn.setToolTip(
            "连续阅读已开启：滚到章末自动加载下一章"
            if self.continuous else "连续阅读已关闭：一次只显示一章")

    def _reader_css(self) -> str:
        fg = DARK_READER_INK if self.dark else LIGHT_READER_INK
        family = "'Source Han Serif SC','Noto Serif CJK SC','SimSun',serif"
        return (
            f"p {{ font-family: {family}; font-size: {self.font_px}px;"
            f" line-height: 1.8; color: {fg};"
            " margin: 0 0 0.55em 0; text-indent: 2em; }"
            f" p.cht {{ font-size: {int(self.font_px * 1.12)}px; font-weight: 600;"
            " text-indent: 0; margin: 1.5em 0 0.8em 0; }"
            f" p.notice {{ color: #c08a2b; font-size: {max(12, self.font_px - 4)}px;"
            " text-indent: 0; }")

    def _chapter_html(self, idx: int, source: str, text: str) -> str:
        ch = self.chapters[idx]
        title = html.escape(ch["title"] or f"第{ch['order']}章")
        body = self._strip_title(text, ch["title"])
        paras = "".join(f"<p>{html.escape(p)}</p>"
                        for p in body.splitlines() if p.strip())
        notice = ""
        if source == "试读":
            notice = ("<p class='notice'>当前只有试读片段，点顶部「签名」"
                      "启动签名服务后可看全文。</p>")
        return f"<p class='cht'>{title}</p>{notice}{paras}"

    def _render_cont(self, keep_ratio: bool = False) -> None:
        bar = self.reader.verticalScrollBar()
        ratio = (bar.value() / bar.maximum()) if keep_ratio and bar.maximum() else 0.0
        self._cont_rendering = True
        self.reader.clear()
        doc = self.reader.document()
        doc.setDefaultStyleSheet(self._reader_css())
        self.cont_ranges = []
        cursor = QTextCursor(doc)
        cursor.movePosition(QTextCursor.MoveOperation.End)
        for idx, source, text in self.cont_items:
            if not 0 <= idx < len(self.chapters):
                continue
            start = cursor.position()
            self._insert_new_html(cursor, self._chapter_html(idx, source, text))
            end = cursor.position()
            self.cont_ranges.append((start, end, idx))
        self._cont_rendering = False
        if keep_ratio:
            QTimer.singleShot(0, lambda: bar.setValue(int(bar.maximum() * ratio)))
        else:
            bar.setValue(0)

    def _start_cont(self, idx: int) -> None:
        self._cont_token += 1
        token = self._cont_token
        self.cont_items = []
        self.cont_ranges = []
        self._cont_loading = True
        self._cont_done = False
        self.current_text = ""
        self.source_label.setText("加载中…")
        self.reader.setHtml("<p style='color:#999'>正在获取正文…</p>")
        ch = self.chapters[idx]

        def ok(result):
            if token != self._cont_token:
                return
            self._cont_loading = False
            self.cont_items = [(idx, result[0], result[1])]
            self._render_cont()
            self._update_source_label()
            QTimer.singleShot(0, self._maybe_append_next)

        def fail(msg: str):
            if token != self._cont_token:
                return
            self._cont_loading = False
            self._show_fail(msg)

        self._fetch_chapter(ch, ok, fail)

    def _update_source_label(self) -> None:
        if not self.cont_items:
            return
        _, source, text = self.cont_items[-1]
        if source == "试读":
            label = "试读 · 点顶部「签名」看全文"
        else:
            label = f"{source} · {len(text)} 字"
        if len(self.cont_items) > 1:
            label += f" · 已加载 {len(self.cont_items)} 章"
        self.source_label.setText(label)

    @staticmethod
    def _insert_new_html(cursor: QTextCursor, html_text: str) -> None:
        """在文末另起一块再插入 HTML。

        QTextCursor.insertHtml 在文末直接插入时，首个块会和上一段合并，
        章节标题就会粘到上一章正文末尾；先 insertBlock 可以断开。
        """
        cursor.movePosition(QTextCursor.MoveOperation.End)
        if not cursor.document().isEmpty():
            cursor.insertBlock()
        cursor.insertHtml(html_text)

    def _append_block(self, idx: int, source: str, text: str) -> None:
        doc = self.reader.document()
        cursor = QTextCursor(doc)
        self._insert_new_html(cursor, self._chapter_html(idx, source, text))
        end = cursor.position()
        start = self.cont_ranges[-1][1] if self.cont_ranges else 0
        self.cont_ranges.append((start, end, idx))
        self.cont_items.append((idx, source, text))
        self._update_source_label()

    def _append_notice(self, text: str) -> None:
        doc = self.reader.document()
        cursor = QTextCursor(doc)
        self._insert_new_html(cursor, f"<p class='notice'>{html.escape(text)}</p>")

    def _maybe_append_next(self) -> None:
        if self._cont_rendering:
            return
        if not self.continuous or not self.chapters or not self.cont_items:
            return
        if self._cont_loading or self._cont_done:
            return
        bar = self.reader.verticalScrollBar()
        if bar.maximum() > 0 and bar.value() < bar.maximum() - 240:
            return
        next_idx = self.cont_items[-1][0] + 1
        if next_idx >= len(self.chapters):
            self._cont_done = True
            self._append_notice("已经读到最后一章了。")
            return
        ch = self.chapters[next_idx]
        self._cont_loading = True
        token = self._cont_token

        def ok(result):
            if token != self._cont_token:
                return
            self._cont_loading = False
            self._append_block(next_idx, result[0], result[1])
            QTimer.singleShot(50, self._maybe_append_next)

        def fail(msg: str):
            if token != self._cont_token:
                return
            self._cont_loading = False
            self._cont_done = True
            self._append_notice(f"下一章加载失败：{msg}（可点顶部「签名」后重试）")

        self._fetch_chapter(ch, ok, fail)

    def _on_reader_scroll(self, value: int) -> None:
        if self._cont_rendering:
            return
        if not self.continuous or not self.cont_ranges:
            return
        self._maybe_append_next()
        self._sync_visible_chapter()

    def _sync_visible_chapter(self) -> None:
        if not self.cont_ranges:
            return
        pos = self.reader.cursorForPosition(QPoint(6, 6)).position()
        idx = None
        for start, end, i in self.cont_ranges:
            if start <= pos <= end:
                idx = i
                break
        if idx is None:
            idx = (self.cont_ranges[0][2] if pos < self.cont_ranges[0][0]
                   else self.cont_ranges[-1][2])
        if not 0 <= idx < len(self.chapters):
            return
        if idx == self.current_index:
            return
        self.current_index = idx
        ch = self.chapters[idx]
        self.chapter_label.setText(ch["title"])
        self.progress_label.setText(f"{idx + 1} / {len(self.chapters)}")
        self._touch_shelf(ch["order"])
        self._syncing_selection = True
        if idx in self.view:
            row = self.view.index(idx)
            self.list.blockSignals(True)
            self.list.setCurrentRow(row)
            self.list.blockSignals(False)
        self._syncing_selection = False

    def _show(self, source: str, text: str) -> None:
        title = self.chapter_label.text().strip()
        text = self._strip_title(text, title)
        self.current_text = text
        self.current_title = title
        if source == "试读":
            self.current_notice = ("当前只有试读片段，点顶部「签名」启动签名服务后可看全文。")
            self.source_label.setText(f"试读 · {len(text)} 字 · 点顶部「签名」看全文")
        else:
            self.current_notice = ""
            self.source_label.setText(f"{source} · {len(text)} 字")
        self._render(self.current_title, text)

    def _render(self, title: str, text: str, keep_ratio: bool = False) -> None:
        bar = self.reader.verticalScrollBar()
        ratio = (bar.value() / bar.maximum()) if keep_ratio and bar.maximum() else 0.0
        fg = DARK_READER_INK if self.dark else LIGHT_READER_INK
        paras = [p.strip() for p in text.splitlines() if p.strip()]
        body = "".join(f"<p>{html.escape(p)}</p>" for p in paras)
        notice = ""
        if self.current_notice:
            notice = (f"<p style='color:#c08a2b;font-size:13px;text-indent:0'>"
                      f"{html.escape(self.current_notice)}</p>")
        doc = f"""
        <html><head><style>
          body {{ font-family: 'Source Han Serif SC','Noto Serif CJK SC','SimSun',serif;
                  font-size: {self.font_px}px; line-height: 1.8; color: {fg};
                  margin: 4px 10px 24px 10px; }}
          p {{ margin: 0 0 0.55em 0; text-indent: 2em; }}
        </style></head><body>{notice}{body}</body></html>"""
        self.reader.setHtml(doc)
        if keep_ratio:
            QTimer.singleShot(0, lambda: bar.setValue(int(bar.maximum() * ratio)))
        else:
            bar.setValue(0)

    def step(self, delta: int) -> None:
        if not self.chapters or not self.view:
            return
        idx = self.current_index + delta
        while 0 <= idx < len(self.chapters):
            if idx not in self.view:
                return
            row = self.view.index(idx)
            if not self.list.item(row).isHidden():
                break
            idx += delta
        if 0 <= idx < len(self.chapters) and idx in self.view:
            row = self.view.index(idx)
            self.list.setCurrentRow(row)
            self.list.scrollToItem(self.list.item(row))

    def change_font(self, delta: int) -> None:
        self.font_px = max(12, min(34, self.font_px + delta * 2))
        self.settings.setValue("font_px", self.font_px)
        self.statusBar().showMessage(
            f"字号 {self.font_px}px（Ctrl+0 恢复默认）", 2000)
        if self.continuous and self.cont_items:
            self._render_cont(keep_ratio=True)
        elif self.current_text:
            self._render(self.current_title, self.current_text, keep_ratio=True)

    def reset_font(self) -> None:
        self.font_px = 18
        self.settings.setValue("font_px", self.font_px)
        self.statusBar().showMessage("字号已恢复默认 18px", 2000)
        if self.continuous and self.cont_items:
            self._render_cont(keep_ratio=True)
        elif self.current_text:
            self._render(self.current_title, self.current_text, keep_ratio=True)

    def eventFilter(self, obj, event):  # noqa: N802
        """阅读区里 Ctrl+滚轮缩放字号。"""
        if obj is self.reader and event.type() == QEvent.Type.Wheel:
            if event.modifiers() & Qt.KeyboardModifier.ControlModifier:
                delta = event.angleDelta().y() or event.angleDelta().x()
                if delta:
                    self.change_font(1 if delta > 0 else -1)
                event.accept()
                return True
        return super().eventFilter(obj, event)


class ShelfDialog(QDialog):
    """书架：保存、下载、删除。"""

    def __init__(self, parent) -> None:
        super().__init__(parent)
        self.parent_window = parent
        self.ids: list[str] = []
        self.setWindowTitle("书架")
        self.resize(820, 520)

        lay = QVBoxLayout(self)
        lay.setContentsMargins(14, 12, 14, 12)
        lay.setSpacing(10)

        tip = QLabel("选中一本书后，可以打开、下载到本地，或删除。")
        tip.setStyleSheet("color:#8a8c93; font-size:12px;")
        lay.addWidget(tip)

        self.table = QTableWidget(0, 4)
        self.table.setHorizontalHeaderLabels(["书名", "章节", "本地", "上次阅读"])
        self.table.verticalHeader().setVisible(False)
        self.table.setSelectionBehavior(QAbstractItemView.SelectionBehavior.SelectRows)
        self.table.setSelectionMode(QAbstractItemView.SelectionMode.SingleSelection)
        self.table.setEditTriggers(QAbstractItemView.EditTrigger.NoEditTriggers)
        self.table.setAlternatingRowColors(True)
        self.table.horizontalHeader().setSectionResizeMode(
            0, QHeaderView.ResizeMode.Stretch)
        for col in (1, 2, 3):
            self.table.horizontalHeader().setSectionResizeMode(
                col, QHeaderView.ResizeMode.ResizeToContents)
        self.table.doubleClicked.connect(lambda _i: self.open_selected())
        lay.addWidget(self.table, 1)

        self.status = QLabel("")
        self.status.setStyleSheet("color:#8a8c93; font-size:12px;")
        lay.addWidget(self.status)

        row = QHBoxLayout()
        row.setSpacing(8)
        self.open_btn = QPushButton("打开")
        self.open_btn.setObjectName("primary")
        self.open_btn.clicked.connect(self.open_selected)
        row.addWidget(self.open_btn)

        self.download_btn = QPushButton("下载 / 更新")
        self.download_btn.clicked.connect(self.download_selected)
        row.addWidget(self.download_btn)

        self.add_btn = QPushButton("收藏当前书")
        self.add_btn.clicked.connect(self.add_current)
        row.addWidget(self.add_btn)

        self.import_btn = QPushButton("导入文件")
        self.import_btn.clicked.connect(self.import_file)
        row.addWidget(self.import_btn)

        row.addStretch(1)
        self.delete_btn = QPushButton("删除")
        self.delete_btn.clicked.connect(self.delete_selected)
        row.addWidget(self.delete_btn)

        close_btn = QPushButton("关闭")
        close_btn.clicked.connect(self.accept)
        row.addWidget(close_btn)
        lay.addLayout(row)

        self.refresh()

    # -- 数据 --

    @staticmethod
    def _stats(book_id: str) -> tuple[int, int]:
        """返回 (目录章数, 本地已下载章数)。"""
        total = 0
        p = DATA_DIR / f"directory_{book_id}.json"
        if p.exists():
            try:
                total = len(json.loads(p.read_text(encoding="utf-8")))
            except Exception:  # noqa: BLE001
                total = 0
        local_n = 0
        if (OUT_DIR / f"{book_id}.full.txt").exists():
            data = load_local(book_id)
            local_n = len(data[0]) if data else 0
        return total, local_n

    def refresh(self) -> None:
        keep = self._selected()
        shelf = load_shelf()
        self.ids = sorted(shelf, key=lambda b: shelf[b].get("last_read", 0),
                          reverse=True)
        self.table.setRowCount(0)
        for bid in self.ids:
            info = shelf.get(bid, {})
            title = info.get("title") or book_meta(bid).get("book_name") or ""
            if not title:
                title = f"《{bid}》"
            total, local_n = self._stats(bid)
            chap = f"共 {total} 章" if total else "—"
            local = f"已下载 {local_n} 章" if local_n else "未下载"
            ts = info.get("last_read") or 0
            when = time.strftime("%m-%d %H:%M", time.localtime(ts)) if ts else "—"
            order = info.get("last_order")
            if order:
                when += f" · 第 {order} 章"

            r = self.table.rowCount()
            self.table.insertRow(r)
            for col, text in enumerate((title, chap, local, when)):
                item = QTableWidgetItem(text)
                item.setToolTip(text)
                self.table.setItem(r, col, item)
            self.table.item(r, 0).setData(Qt.ItemDataRole.UserRole, bid)
            if local_n:
                self.table.item(r, 2).setForeground(QColor("#2e8b57"))
            else:
                self.table.item(r, 2).setForeground(QColor("#9a9aa2"))

        if keep in self.ids:
            self.table.selectRow(self.ids.index(keep))
        elif self.ids:
            self.table.selectRow(0)

        self.status.setText(
            f"共 {len(self.ids)} 本书。下载会把整本正文存到本地，断网也能看。"
            if self.ids else
            "书架还是空的：打开一本书后点阅读区上方的「☆ 收藏」，或点「导入文件」。")
        has_current = bool(getattr(self.parent_window, "book_id", ""))
        self.add_btn.setEnabled(has_current)
        self._update_buttons()

    def _selected(self) -> str:
        row = self.table.currentRow()
        if 0 <= row < len(self.ids):
            return self.ids[row]
        return ""

    def _update_buttons(self) -> None:
        bid = self._selected()
        self.open_btn.setEnabled(bool(bid))
        self.download_btn.setEnabled(bool(bid) and not is_imported(bid))
        self.delete_btn.setEnabled(bool(bid))
        if bid and is_imported(bid):
            self.download_btn.setText("本地导入")
        else:
            self.download_btn.setText("下载 / 更新")

    # -- 操作 --

    def open_selected(self) -> None:
        bid = self._selected()
        if not bid:
            return
        self.accept()
        QTimer.singleShot(0, lambda: self.parent_window.open_book_by_id(bid))

    def add_current(self) -> None:
        self.parent_window.toggle_favorite()
        self.refresh()

    def import_file(self) -> None:
        self.accept()
        QTimer.singleShot(0, self.parent_window.import_file)

    def download_selected(self) -> None:
        bid = self._selected()
        if not bid or is_imported(bid):
            return
        title = load_shelf().get(bid, {}).get("title") or book_meta(bid).get(
            "book_name") or bid

        def done(res) -> None:
            ok, total, _rows, missing = res
            shelf = load_shelf()
            if bid in shelf:
                data = load_local(bid)
                shelf[bid]["chapters"] = len(data[0]) if data else total
                shelf[bid]["last_read"] = int(time.time())
                save_shelf(shelf)
            self.parent_window._on_download_done(bid, res)
            self.refresh()
            if missing:
                self.status.setText(f"更新了 {ok} 章，{missing} 章未取到")
            elif ok == 0:
                self.status.setText(f"已是最新：共 {total} 章")
            else:
                self.status.setText(f"更新完成：新增 {ok} 章，共 {total} 章")

        def fail(msg: str) -> None:
            self.parent_window._on_download_fail(msg)
            self.refresh()

        start_download(self, bid, title, on_done=done, on_fail=fail)

    def delete_selected(self) -> None:
        bid = self._selected()
        if not bid:
            return
        shelf = load_shelf()
        title = shelf.get(bid, {}).get("title") or book_meta(bid).get(
            "book_name") or bid
        local = OUT_DIR / f"{bid}.full.txt"

        box = QMessageBox(self)
        box.setWindowTitle("删除")
        box.setText(f"《{title}》")
        box.setInformativeText("要删除什么？本地文件删掉后，在线书仍可重新下载。")
        b_shelf = box.addButton("仅移出书架", QMessageBox.ButtonRole.ActionRole)
        b_local = box.addButton("删除本地下载", QMessageBox.ButtonRole.DestructiveRole)
        b_all = box.addButton("彻底删除", QMessageBox.ButtonRole.DestructiveRole)
        box.addButton("取消", QMessageBox.ButtonRole.RejectRole)
        box.exec()
        clicked = box.clickedButton()

        if clicked is b_shelf:
            shelf.pop(bid, None)
            save_shelf(shelf)
            self.status.setText("已移出书架，本地文件保留。")
        elif clicked is b_local:
            if local.exists():
                local.unlink()
            _file_cache.pop(bid, None)
            self.status.setText("已删除本地下载，书架和目录保留。")
        elif clicked is b_all:
            for p in (local,
                      DATA_DIR / f"directory_{bid}.json",
                      DATA_DIR / f"meta_{bid}.json"):
                try:
                    p.unlink()
                except FileNotFoundError:
                    pass
            _file_cache.pop(bid, None)
            shelf.pop(bid, None)
            save_shelf(shelf)
            if getattr(self.parent_window, "book_id", "") == bid:
                self.parent_window.clear_current_book()
            self.status.setText("已彻底删除。")
        else:
            return

        self.parent_window.refresh_local_combo()
        self.parent_window._update_fav_btn()
        self.parent_window._update_download_btn()
        self.refresh()


class FindBookDialog(QDialog):
    """按书名搜索 + 按分类找相似。"""

    def __init__(self, parent=None, current_book_id: str = "",
                 current_book_name: str = "") -> None:
        super().__init__(parent)
        self.setWindowTitle("找书 · 番茄小说")
        self.resize(780, 620)
        self.current_book_id = current_book_id or ""
        self.current_book_name = current_book_name or ""
        self.selected_book_id = ""
        self._closed = False
        self._build()

    def _build(self) -> None:
        root = QVBoxLayout(self)
        root.setContentsMargins(14, 12, 14, 12)
        root.setSpacing(10)

        title = QLabel("搜索书名 · 找相似小说")
        title.setStyleSheet("font-size:16px; font-weight:600;")
        root.addWidget(title)

        row = QHBoxLayout()
        row.setSpacing(8)
        self.search_input = QLineEdit()
        self.search_input.setPlaceholderText("输入书名，例如：十日终焉")
        self.search_input.returnPressed.connect(self.do_search)
        row.addWidget(self.search_input, 1)
        self.search_btn = QPushButton("搜索")
        self.search_btn.setObjectName("primary")
        self.search_btn.clicked.connect(self.do_search)
        row.addWidget(self.search_btn)
        root.addLayout(row)

        self.status = QLabel("输入书名搜索；或点「找相似」按当前书的分类找同类作品。")
        self.status.setStyleSheet("color:#8a8c93; font-size:12px;")
        self.status.setWordWrap(True)
        root.addWidget(self.status)

        self.list = QListWidget()
        self.list.setWordWrap(True)
        self.list.setSpacing(2)
        self.list.setSelectionMode(QAbstractItemView.SelectionMode.SingleSelection)
        self.list.itemDoubleClicked.connect(lambda _: self.open_selected())
        root.addWidget(self.list, 1)

        foot = QHBoxLayout()
        self.similar_btn = QPushButton("找相似")
        self.similar_btn.setToolTip("用选中的书；没选中就用当前打开的书")
        self.similar_btn.clicked.connect(self.do_similar)
        self.open_btn = QPushButton("打开阅读")
        self.open_btn.setObjectName("primary")
        self.open_btn.clicked.connect(self.open_selected)
        close_btn = QPushButton("关闭")
        close_btn.clicked.connect(self.reject)
        foot.addWidget(self.similar_btn)
        foot.addStretch(1)
        foot.addWidget(self.open_btn)
        foot.addWidget(close_btn)
        root.addLayout(foot)

        if self.current_book_id:
            name = self.current_book_name or self.current_book_id
            self.status.setText(f"当前书：《{name}》，可直接点「找相似」。")

    def _set_busy(self, busy: bool) -> None:
        self.search_btn.setEnabled(not busy)
        self.similar_btn.setEnabled(not busy)
        self.open_btn.setEnabled(not busy)

    def _run(self, fn, ok, fail) -> None:
        task = Task(fn)
        _RUNNING_TASKS.add(task)
        task.ok.connect(ok)
        task.fail.connect(fail)
        task.finished.connect(lambda t=task: _RUNNING_TASKS.discard(t))
        task.start()

    def do_search(self) -> None:
        kw = self.search_input.text().strip()
        if not kw:
            QMessageBox.information(self, "输入书名", "先输入要搜索的书名。")
            return
        self._set_busy(True)
        self.status.setText(f"正在搜索「{kw}」…")

        def ok(rows):
            if self._closed:
                return
            self._set_busy(False)
            exact = any(_norm_title(r.get("book_name", "")) == _norm_title(kw)
                        for r in rows)
            note = "" if exact else "（没有完全同名的书，下面是相近结果）"
            self._show(rows, f"搜索「{kw}」：{len(rows)} 本{note}")

        def fail(msg):
            if self._closed:
                return
            self._set_busy(False)
            self.status.setText(f"搜索失败：{msg}")

        self._run(lambda: search_books(kw), ok, fail)

    def do_similar(self) -> None:
        item = self.list.currentItem()
        if item is not None:
            info = item.data(Qt.ItemDataRole.UserRole) or {}
            bid = str(info.get("book_id") or "")
            name = info.get("book_name") or bid
        else:
            bid = self.current_book_id
            name = self.current_book_name or bid

        if not bid:
            QMessageBox.information(
                self, "先选一本书",
                "请先搜索并选中一本书，或先在主窗口打开一本书。")
            return

        self._set_busy(True)
        self.status.setText(f"正在找《{name}》的相似作品…")

        def ok(rows):
            if self._closed:
                return
            self._set_busy(False)
            self._show(rows, f"与《{name}》相似：{len(rows)} 本（按分类标签匹配）")

        def fail(msg):
            if self._closed:
                return
            self._set_busy(False)
            self.status.setText(f"找相似失败：{msg}")

        self._run(lambda: similar_books(bid), ok, fail)

    def _show(self, rows: list[dict], status: str) -> None:
        self.list.clear()
        for info in rows:
            item = QListWidgetItem(book_row_text(info))
            item.setData(Qt.ItemDataRole.UserRole, info)
            item.setToolTip(info.get("abstract") or "")
            item.setSizeHint(QSize(0, 108))
            self.list.addItem(item)
        if rows:
            self.list.setCurrentRow(0)
            self.status.setText(status)
        else:
            self.status.setText(status + "（没有结果）")

    def open_selected(self) -> None:
        item = self.list.currentItem()
        if item is None:
            QMessageBox.information(self, "先选一本书", "请先在列表里选中一本书。")
            return
        info = item.data(Qt.ItemDataRole.UserRole) or {}
        bid = str(info.get("book_id") or "")
        if not bid:
            return
        self.selected_book_id = bid
        self.accept()

    def closeEvent(self, event) -> None:  # noqa: N802
        self._closed = True
        super().closeEvent(event)


def main() -> None:
    app = QApplication(sys.argv)
    app.setApplicationName("阅读器")
    font_file = RES_DIR / "assets" / "SourceHanSansSC-Normal.otf"
    if font_file.exists():
        QFontDatabase.addApplicationFont(str(font_file))
    app.setFont(QFont("Source Han Sans SC", 10))
    win = ReaderWindow()
    win.show()
    code = app.exec()
    # 等后台抓取线程收尾，避免 QThread 运行中被销毁导致崩溃
    for task in list(win._tasks) + list(_RUNNING_TASKS):
        task.wait()
    sys.exit(code)


if __name__ == "__main__":
    main()
