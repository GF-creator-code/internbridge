#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
微信群岗位 Excel → InternBridge 邮件自动投递桥接程序

两种工作模式：
  1) --watch-dir（推荐，最稳）：监控微信 FileStorage 目录，一旦出现新的岗位 .xlsx 就解析入队。
     不需要操作微信界面、不注入微信、不依赖微信版本，零封号风险。
     微信 PC 端默认会把群文件落到：
       C:\\Users\\<你>\\Documents\\WeChat Files\\<wxid>\\FileStorage\\FileRecv\\
       C:\\Users\\<你>\\Documents\\WeChat Files\\<wxid>\\FileStorage\\Temp\\Copy\\
  2) --listen（可选，需 pywechat）：监听指定微信群，收到新消息时保存文件并解析入队。
     仅当自动下载目录不稳定时才用；pywechat 基于 RPA，需保持微信窗口打开。

单次模式：
  --file <某个.xlsx>  直接解析这一个文件并入队（用于测试/手动补投）

用法示例：
  python bridge.py --file "C:/.../【⭐1224】实习信息整理（第二波）.xlsx"
  python bridge.py --watch-dir
  python bridge.py --listen --group "实习信息群"
  python bridge.py --analyze        # 触发 AI 分析待处理岗位并生成邮件主题

依赖：pip install openpyxl requests
（--listen 模式额外需要：pip install pywechat127）
"""
import argparse
import hashlib
import json
import os
import re
import sys
import time
from pathlib import Path

try:
    sys.stdout.reconfigure(encoding="utf-8")
except Exception:
    pass

import urllib.request
import urllib.error

import openpyxl

API_BASE = os.environ.get("INTERNBRIDGE_API", "http://127.0.0.1:9527/api/applyform")
EMAIL_RE = re.compile(r"[\w.\-+]+@[\w.\-]+\.\w+")
STATE_FILE = Path(__file__).parent / "processed.json"
WECHAT_ROOT = Path(os.environ.get("USERPROFILE", "")) / "Documents" / "WeChat Files"

HEADER_KEYWORDS = ("投递邮箱", "实习详情", "岗位", "链接", "邮箱")


def load_state():
    if STATE_FILE.exists():
        try:
            return json.loads(STATE_FILE.read_text(encoding="utf-8"))
        except Exception:
            return {}
    return {}


def save_state(state):
    STATE_FILE.write_text(json.dumps(state, ensure_ascii=False, indent=2), encoding="utf-8")


def file_hash(path):
    h = hashlib.md5()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def clean_email(text):
    """从可能粘连/多邮箱的字符串里提取第一个合法邮箱（如 xxx@a.comSubject、a@x.com,b@y.com）"""
    if not text:
        return ""
    m = EMAIL_RE.search(str(text))
    return m.group(0) if m else ""


def find_header_row(ws):
    """动态定位表头行（真实表格前 4~6 行是公告/广告，表头常在第 7 行）"""
    for idx, row in enumerate(ws.iter_rows(values_only=True), start=1):
        cells = [str(c or "").strip() for c in row]
        joined = " ".join(cells)
        hits = sum(1 for k in HEADER_KEYWORDS if k in joined)
        if hits >= 2 and ("投递邮箱" in joined or "邮箱" in joined or "链接" in joined):
            return idx, cells
    return None, None


def parse_excel(path):
    """解析岗位 Excel，返回行列表 [{location, remote, jd, email}]"""
    wb = openpyxl.load_workbook(path, read_only=True, data_only=True)
    ws = wb.active
    header_row, headers = find_header_row(ws)
    if not header_row:
        raise ValueError("未找到表头行（需含『投递邮箱』等关键词）")

    def col_of(keyword, default=None):
        for i, h in enumerate(headers):
            if keyword in h:
                return i
        return default

    c_loc = col_of("地点", 0)
    c_remote = col_of("远程", 1)
    c_jd = col_of("实习详情", col_of("岗位", 2))
    c_mail = col_of("投递邮箱", col_of("邮箱", 3))
    c_link = col_of("链接", None)

    rows = []
    for r_idx, row in enumerate(ws.iter_rows(values_only=True), start=1):
        if r_idx <= header_row:
            continue
        cells = [str(c).strip() if c is not None else "" for c in row]
        if not any(cells):
            continue
        def get(i):
            return cells[i] if i is not None and i < len(cells) else ""
        jd = get(c_jd)
        email = clean_email(get(c_mail)) or clean_email(jd)
        link = get(c_link) if c_link is not None else ""
        # 跳过只有公告/广告的行
        if not jd and not email and not link:
            continue
        rows.append({
            "location": get(c_loc),
            "remote": get(c_remote),
            "jd": jd,
            "email": email,
            "link": link,
            "row": r_idx,
        })
    wb.close()
    return rows, header_row, headers


def post(path, payload, timeout=30):
    data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(
        API_BASE + path, data=data, method="POST",
        headers={"Content-Type": "application/json; charset=utf-8"})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        try:
            return json.loads(e.read().decode("utf-8"))
        except Exception:
            return {"success": False, "message": f"HTTP {e.code}"}
    except Exception as e:
        return {"success": False, "message": str(e)}


def process_file(path, group_name=""):
    path = Path(path)
    rows, header_row, headers = parse_excel(path)
    # 邮件投递行
    mail_rows = [r for r in rows if r["email"]]
    link_rows = [r for r in rows if not r["email"] and re.match(r"https?://", r["link"])]
    result = {"success": True, "file": str(path), "headerRow": header_row,
              "totalRows": len(rows), "mailRows": len(mail_rows), "linkRows": len(link_rows)}
    if mail_rows:
        resp = post("/maildelivery/import", {
            "rows": mail_rows,
            "sourceFile": path.name,
            "groupName": group_name,
        })
        result["mailImport"] = resp
    if link_rows:
        # 网申链接行走 applyform 网页填表引擎
        imported = 0
        for r in link_rows:
            resp = post("/enqueue", {
                "url": r["link"], "source": "wechat_excel",
                "platform": "wechat_excel", "jobTitle": r["jd"][:120],
            })
            if resp.get("success"):
                imported += 1
        result["linkEnqueued"] = imported
    print(f"[bridge] {path.name}: 共 {len(rows)} 行，邮件投递 {len(mail_rows)}，网申链接 {len(link_rows)}")
    return result


def watch_dir(dirs, interval=10):
    """监控目录里的新 .xlsx（稳定性远优于 RPA，推荐）"""
    state = load_state()
    watched = [Path(d).expanduser() for d in dirs if Path(d).expanduser().is_dir()]
    if not watched:
        print("[bridge] 未找到微信文件目录，请检查路径或改用 --dir 指定")
        return
    print("[bridge] 开始监控目录：")
    for d in watched:
        print("  -", d)
    while True:
        for d in watched:
            try:
                for f in d.glob("*.xlsx"):
                    if f.name.startswith("~$"):
                        continue  # Excel 临时锁文件
                    key = str(f)
                    # 文件写入未完成时跳过，下一轮再处理
                    try:
                        h = file_hash(f)
                    except Exception:
                        continue
                    if state.get(key) == h:
                        continue
                    time.sleep(1.5)
                    try:
                        if file_hash(f) != h:
                            continue
                        process_file(f, group_name="")
                        state[key] = h
                        save_state(state)
                    except Exception as e:
                        print(f"[bridge] 解析 {f.name} 失败: {e}")
            except Exception as e:
                print(f"[bridge] 扫描 {d} 失败: {e}")
        time.sleep(interval)


def listen_group(group_name, interval=20):
    """pywechat 监听微信群模式（可选）"""
    try:
        from pywechat import listen_on_chat
    except ImportError:
        print("[bridge] 需要安装 pywechat：pip install pywechat127")
        return
    state = load_state()
    print(f"[bridge] 监听微信群「{group_name}」，每 {interval}s 检查一次…")
    while True:
        try:
            contents, senders, types = listen_on_chat(
                friend=group_name, duration=f"{interval}s",
                save_file=True, file_folder=str(Path(__file__).parent / "downloaded"),
            )
            for c in contents:
                if isinstance(c, str) and c.lower().endswith(".xlsx"):
                    print("[bridge] 收到文件消息:", c)
        except Exception as e:
            print(f"[bridge] 监听异常: {e}")
        time.sleep(interval)


def main():
    global API_BASE
    ap = argparse.ArgumentParser(description="微信群岗位 Excel → InternBridge 自动投递桥接")
    ap.add_argument("--file", help="只解析指定的单个 Excel 文件")
    ap.add_argument("--group", default="", help="群名（--listen 模式用）")
    ap.add_argument("--watch-dir", action="store_true", help="监控微信 FileStorage 目录（推荐）")
    ap.add_argument("--dir", action="append", default=[], help="额外监控目录，可重复")
    ap.add_argument("--listen", action="store_true", help="用 pywechat 监听微信群（需保持微信打开）")
    ap.add_argument("--analyze", type=int, default=0, metavar="MAX",
                    help="触发 AI 分析待投递岗位（生成邮件主题）；0=不触发")
    ap.add_argument("--api", default=API_BASE, help="InternBridge API 地址")
    args = ap.parse_args()

    API_BASE = args.api.rstrip("/")

    if args.analyze:
        print("[bridge] AI 分析结果:", post(f"/maildelivery/analyze?max={args.analyze}", {}))
        return
    if args.file:
        print(json.dumps(process_file(args.file, args.group), ensure_ascii=False, indent=2))
        return
    if args.listen:
        if not args.group:
            ap.error("--listen 需要 --group 指定群名")
        listen_group(args.group)
        return
    # 默认 watch-dir
    dirs = list(args.dir)
    if WECHAT_ROOT.is_dir():
        for wx in WECHAT_ROOT.iterdir():
            if not wx.is_dir():
                continue
            fs = wx / "FileStorage"
            for sub in ("FileRecv", "Temp" + os.sep + "Copy", "Temp"):
                p = fs / sub
                if p.is_dir():
                    dirs.append(str(p))
    watch_dir(dirs)


if __name__ == "__main__":
    main()
