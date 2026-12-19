#!/usr/bin/env python3
"""Shuishui cloud album: receive clips from the phone app and view them in a phone browser.

Standard library only (Python 3.8+). Start with:  python3 server.py /opt/shuishui/config.json
Routes: /login, /clips, /clip/<id>, /video/<id>, POST /api/upload (X-Upload-Token),
POST /api/status (X-Upload-Token, phone battery), /healthz.
"""
import hashlib
import hmac
import html
import json
import os
import re
import secrets
import shutil
import sqlite3
import struct
import sys
import threading
import time
import urllib.parse
from datetime import datetime, timedelta, timezone
from http.cookies import SimpleCookie
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

TZ = timezone(timedelta(hours=8))  # clips are shown in Beijing time
COOKIE = "shuishui_session"
MAX_FORM = 4096
LOGIN_FAIL_LIMIT = 8
LOGIN_FAIL_WINDOW = 600
PAGE_SIZE = 40

CFG = {}
DATA = VIDEOS = TMP = DB = ""
_login_failures = {}
_login_lock = threading.Lock()


def load_config(path):
    global CFG, DATA, VIDEOS, TMP, DB
    with open(path, "r", encoding="utf-8") as f:
        CFG = json.load(f)
    for key in ("data_dir", "password_hash", "password_salt", "upload_token", "session_secret"):
        if not CFG.get(key):
            raise SystemExit("config is missing " + key)
    DATA = CFG["data_dir"]
    VIDEOS = os.path.join(DATA, "videos")
    TMP = os.path.join(DATA, "tmp")
    DB = os.path.join(DATA, "shuishui.db")
    os.makedirs(VIDEOS, exist_ok=True)
    os.makedirs(TMP, exist_ok=True)
    init_db()


def db():
    conn = sqlite3.connect(DB, timeout=15)
    conn.row_factory = sqlite3.Row
    return conn


def init_db():
    conn = db()
    try:
        conn.execute("""CREATE TABLE IF NOT EXISTS clips (
            id TEXT PRIMARY KEY, file TEXT NOT NULL, name TEXT NOT NULL,
            size INTEGER NOT NULL, sha256 TEXT NOT NULL UNIQUE,
            clip_time_ms INTEGER NOT NULL, uploaded_at_ms INTEGER NOT NULL,
            duration_ms INTEGER, width INTEGER, height INTEGER,
            has_audio INTEGER NOT NULL DEFAULT 0)""")
        conn.execute("CREATE INDEX IF NOT EXISTS idx_clips_time ON clips(clip_time_ms DESC)")
        conn.execute("""CREATE TABLE IF NOT EXISTS device_status (
            id INTEGER PRIMARY KEY CHECK (id = 1),
            level INTEGER NOT NULL,
            charging INTEGER NOT NULL DEFAULT 0,
            updated_at_ms INTEGER NOT NULL)""")
        conn.commit()
    finally:
        conn.close()


# ---------------------------------------------------------------- passwords/sessions

def pbkdf2(password, salt_hex, iterations=200000):
    return hashlib.pbkdf2_hmac("sha256", password.encode("utf-8"),
                               bytes.fromhex(salt_hex), iterations).hex()


def check_password(password):
    return hmac.compare_digest(pbkdf2(password or "", CFG["password_salt"]), CFG["password_hash"])


def _hmac(text):
    return hmac.new(bytes.fromhex(CFG["session_secret"]), text.encode("utf-8"), hashlib.sha256).hexdigest()


def make_session():
    exp = int(time.time()) + int(CFG.get("session_days", 30)) * 86400
    return "%d.%s" % (exp, _hmac("session:%d" % exp))


def valid_session(value):
    if not value or "." not in value:
        return False
    exp_s, sig = value.split(".", 1)
    try:
        exp = int(exp_s)
    except ValueError:
        return False
    if exp < time.time():
        return False
    return hmac.compare_digest(_hmac("session:%d" % exp), sig)


def csrf_for(session_value):
    exp_s = session_value.split(".", 1)[0] if session_value else ""
    return _hmac("csrf:" + exp_s)[:24]


# ---------------------------------------------------------------- mp4 metadata

def parse_mp4(path):
    info = {"duration_ms": None, "width": None, "height": None, "has_audio": 0}
    try:
        total = os.path.getsize(path)
        with open(path, "rb") as f:
            def boxes(start, end):
                pos = start
                while pos + 8 <= end:
                    f.seek(pos)
                    hdr = f.read(16)
                    if len(hdr) < 8:
                        return
                    bsize, btype = struct.unpack(">I4s", hdr[:8])
                    hlen = 8
                    if bsize == 1:
                        if len(hdr) < 16:
                            return
                        bsize = struct.unpack(">Q", hdr[8:16])[0]
                        hlen = 16
                    elif bsize == 0:
                        bsize = end - pos
                    if bsize < hlen or pos + bsize > end:
                        return
                    yield btype, pos + hlen, pos + bsize
                    pos += bsize

            moov = None
            for btype, s, e in boxes(0, total):
                if btype == b"moov":
                    moov = (s, e)
                    break
            if not moov:
                return info

            def read(pos, n):
                f.seek(pos)
                return f.read(n)

            for btype, s, e in boxes(*moov):
                if btype == b"mvhd":
                    ver = read(s, 4)[0]
                    if ver == 1:
                        ts, dur = struct.unpack(">IQ", read(s + 20, 12))
                    else:
                        ts, dur = struct.unpack(">II", read(s + 12, 8))
                    if ts:
                        info["duration_ms"] = int(dur * 1000 / ts)
                elif btype == b"trak":
                    is_audio = False
                    tw = th = 0
                    rotated = False
                    for t2, s2, e2 in boxes(s, e):
                        if t2 == b"tkhd":
                            ver = read(s2, 4)[0]
                            w, h = struct.unpack(">II", read(e2 - 8, 8))
                            tw, th = w >> 16, h >> 16
                            moff = s2 + (52 if ver == 1 else 40)
                            m = struct.unpack(">9i", read(moff, 36))
                            rotated = abs(m[1]) >= 65536 or abs(m[3]) >= 65536
                        elif t2 == b"mdia":
                            for t3, s3, e3 in boxes(s2, e2):
                                if t3 == b"hdlr":
                                    if read(s3 + 8, 4) == b"soun":
                                        is_audio = True
                    if is_audio:
                        info["has_audio"] = 1
                    elif tw and th and info["width"] is None:
                        info["width"], info["height"] = (th, tw) if rotated else (tw, th)
    except Exception:
        pass
    return info


# ---------------------------------------------------------------- upload helpers

def sanitize_name(raw):
    name = os.path.basename((raw or "").replace("\\", "/"))
    name = re.sub(r"[\x00-\x1f\x7f]", "", name).strip()[:120]
    if not name:
        name = "clip.mp4"
    if not name.lower().endswith(".mp4"):
        name += ".mp4"
    return name


def clip_time_ms(header_value, name, uploaded_ms):
    try:
        v = int(header_value or "")
        if 946656000000 <= v <= uploaded_ms + 86400000:
            return v
    except (TypeError, ValueError):
        pass
    m = re.match(r"Shui_(\d{8})_(\d{6})_(\d{3})_", name)
    if m:
        try:
            dt = datetime.strptime(m.group(1) + m.group(2) + m.group(3), "%Y%m%d%H%M%S%f")
            return int(dt.replace(tzinfo=TZ).timestamp() * 1000)
        except ValueError:
            pass
    return uploaded_ms


# ---------------------------------------------------------------- formatting

def fmt_time(ms):
    return datetime.fromtimestamp(ms / 1000.0, TZ).strftime("%Y-%m-%d %H:%M:%S")


def fmt_size(n):
    if n >= 1024 ** 3:
        return "%.2f GB" % (n / 1024.0 ** 3)
    if n >= 1024 ** 2:
        return "%.1f MB" % (n / 1024.0 ** 2)
    return "%.0f KB" % (n / 1024.0)


def fmt_duration(ms):
    if not ms or ms <= 0:
        return ""
    s = int(round(ms / 1000.0))
    return "%d:%02d" % (s // 60, s % 60)


def fmt_ago(ms):
    try:
        ms = int(ms)
    except (TypeError, ValueError):
        return ""
    delta = max(0, int(time.time() * 1000) - ms)
    minutes = delta // 60000
    if minutes < 1:
        return "刚刚"
    if minutes < 60:
        return "%d 分钟前" % minutes
    hours = minutes // 60
    if hours < 24:
        return "%d 小时前" % hours
    return "%d 天前" % (hours // 24)


def load_status():
    conn = db()
    try:
        return conn.execute("SELECT level, charging, updated_at_ms FROM device_status WHERE id=1").fetchone()
    except sqlite3.Error:
        return None
    finally:
        conn.close()


def battery_html(status):
    if not status:
        return ('<div class="statusbar"><span class="chip muted">手机电量 暂无数据</span>'
                '<span class="chip muted">打开 App 或开始值守后自动上报</span></div>')
    level = max(0, min(100, int(status["level"])))
    charging = int(status["charging"] or 0)
    cls = "batt" + (" low" if level <= 20 and not charging else "")
    parts = ['<div class="statusbar"><span class="chip"><span class="%s"><i style="width:%d%%"></i></span>'
             '手机电量 %d%%</span>' % (cls, level, level)]
    if charging == 1:
        parts.append('<span class="chip charge">充电中</span>')
    elif charging == 2:
        parts.append('<span class="chip charge">已充满</span>')
    elif level <= 20:
        parts.append('<span class="chip lowtext">电量偏低</span>')
    age = fmt_ago(status["updated_at_ms"])
    if age:
        parts.append('<span class="chip muted">%s更新</span>' % html.escape(age))
    parts.append('</div>')
    return "".join(parts)


STYLE = """
*{box-sizing:border-box}
html{-webkit-text-size-adjust:100%}
body{margin:0;background:#f6f4ee;color:#163f3a;font:16px/1.6 -apple-system,BlinkMacSystemFont,"PingFang SC","Helvetica Neue",sans-serif}
a{color:#176757;text-decoration:none}
main{width:min(100%,720px);margin:0 auto;padding:20px 16px 48px}
header{display:flex;align-items:center;justify-content:space-between;gap:12px;margin:8px 0 4px}
h1{font-size:24px;margin:0}
.sub{color:#5b6f6a;font-size:14px;margin:2px 0 16px}
button,.btn{font:600 15px/1 inherit;color:#fff;background:#176757;border:0;border-radius:12px;padding:12px 16px;display:inline-block;text-align:center;cursor:pointer}
button.link,.btn.light{color:#176757;background:#e3eee8}
button.danger,.btn.danger{color:#a03e32;background:#f8e9e4}
.card{display:flex;align-items:center;justify-content:space-between;gap:10px;background:#fff;border-radius:16px;padding:14px 16px;margin-bottom:10px;color:inherit}
.cardmain{flex:1;display:flex;align-items:center;justify-content:space-between;gap:12px;color:inherit;min-width:0}
.pickbar{display:flex;align-items:center;justify-content:space-between;margin:0 0 10px;color:#5b6f6a;font-size:14px}
.pickbar label{display:flex;align-items:center;gap:6px}
.pick{width:22px;height:22px;flex:0 0 22px;margin:4px 2px 4px 0;accent-color:#176757}
.card .when{font-size:17px;font-weight:600}
.card .meta{font-size:13px;color:#5b6f6a;margin-top:2px}
.card .go{color:#176757;font-weight:600;white-space:nowrap}
.empty{background:#fff;border-radius:16px;padding:36px 20px;text-align:center;color:#5b6f6a}
.login{max-width:420px;margin:0 auto;padding:60px 22px}
.login .paw{font-size:40px}
.login h1{margin:6px 0 22px}
.login input{width:100%;font-size:16px;padding:14px;border-radius:12px;border:1px solid #cfd9d4;background:#fff;margin-bottom:12px;color:#163f3a}
.login button{width:100%;padding:15px}
.error{background:#f8e9e4;color:#a03e32;border-radius:12px;padding:10px 14px;margin-bottom:14px;font-size:14px}
.hint{color:#5b6f6a;font-size:13px;margin-top:16px}
.top{display:flex;align-items:center;justify-content:space-between;gap:10px;margin-bottom:10px}
.player{background:#000;border-radius:16px;overflow:hidden;margin:14px 0}
.player video{display:block;width:100%;max-height:72vh;background:#000}
.actions{display:flex;gap:10px;flex-wrap:wrap;margin-top:14px}
.actions form{margin:0}
.path{color:#5b6f6a;font-size:13px;margin:14px 0 10px;text-align:center}
.more{display:block;text-align:center;color:#176757;padding:14px}
.statusbar{display:flex;align-items:center;gap:6px;flex-wrap:wrap;margin:0 0 8px;font-size:13px;color:#5b6f6a}
.chip{display:inline-flex;align-items:center;gap:6px;background:#fff;border-radius:999px;padding:5px 10px;line-height:1.2}
.chip.muted{background:transparent;padding:5px 2px;color:#7b8c88}
.chip.charge{color:#176757;font-weight:600}
.chip.lowtext{color:#a03e32;font-weight:600}
.batt{position:relative;display:inline-block;width:24px;height:12px;border:1.5px solid #667c77;border-radius:3px}
.batt:after{content:"";position:absolute;right:-4px;top:2.5px;width:2px;height:4px;background:#667c77;border-radius:0 1px 1px 0}
.batt i{position:absolute;left:1.5px;top:1.5px;bottom:1.5px;max-width:calc(100% - 3px);background:#1c8a67;border-radius:1px}
.batt.low{border-color:#b4553f}
.batt.low:after{background:#b4553f}
.batt.low i{background:#b4553f}
"""


def page(title, body):
    return ("<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">"
            "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1,viewport-fit=cover\">"
            "<meta name=\"apple-mobile-web-app-capable\" content=\"yes\">"
            "<meta name=\"theme-color\" content=\"#f6f4ee\">"
            "<title>%s</title><style>%s</style></head><body>%s</body></html>"
            % (html.escape(title), STYLE, body))


def render_login(error=""):
    err = ('<div class="error">%s</div>' % html.escape(error)) if error else ""
    body = ('<main class="login"><div class="paw">🐾</div><h1>水水的云相册</h1>%s'
            '<form method="post" action="/login" autocomplete="off">'
            '<input type="password" name="password" placeholder="访问密码" autofocus required>'
            '<button type="submit">进入</button></form>'
            '<p class="hint">只有输入正确密码才能查看片段</p></main>') % err
    return page("水水的云相册", body)


def render_list(rows, total, page_no, disk_free, disk_total, session_value, status=None):
    csrf = html.escape(csrf_for(session_value))
    parts = ['<main><header><h1>水水的片段</h1>'
             '<form method="post" action="/logout"><button class="link" type="submit">退出</button></form>'
             '</header>']
    parts.append(battery_html(status))
    parts.append('<p class="sub">共 %d 段 · 服务器剩余 %s / %s</p>'
                 % (total, fmt_size(disk_free), fmt_size(disk_total)))
    if not rows:
        parts.append('<div class="empty">还没有片段<br>手机拍完并上传后，就会出现在这里</div>')
    else:
        parts.append(
            '<form method="post" action="/clips/delete" id="pickform" '
            "onsubmit=\"var n=document.querySelectorAll('input[name=ids]:checked').length;"
            "if(!n){alert('请先勾选要删除的片段');return false;}"
            "return confirm('删除选中的 '+n+' 段视频？删除后无法恢复。');\">"
            '<input type="hidden" name="csrf" value="%s">' % csrf)
        parts.append(
            "<div class=\"pickbar\"><label><input type=\"checkbox\" class=\"pick\" id=\"pickall\" "
            "onclick=\"var c=this.checked;document.querySelectorAll('input[name=ids]')"
            ".forEach(function(x){x.checked=c;})\"> 全选本页</label>"
            '<button class="danger" type="submit">删除所选</button></div>')
        for r in rows:
            bits = []
            d = fmt_duration(r["duration_ms"])
            if d:
                bits.append("时长 " + d)
            bits.append(fmt_size(r["size"]))
            bits.append("有声" if r["has_audio"] else "无声")
            when = html.escape(fmt_time(r["clip_time_ms"]))
            parts.append(
                '<div class="card"><input class="pick" type="checkbox" name="ids" value="%s" '
                'aria-label="选择 %s">'
                '<a class="cardmain" href="/clip/%s"><div><div class="when">%s</div>'
                '<div class="meta">%s</div></div><div class="go">播放 ›</div></a></div>'
                % (html.escape(r["id"]), when, html.escape(r["id"]), when,
                   html.escape(" · ".join(bits))))
        parts.append('</form>')
    if total > (page_no + 1) * PAGE_SIZE:
        parts.append('<a class="more" href="/clips?page=%d">下一页 ›</a>' % (page_no + 1))
    if page_no > 0:
        parts.append('<a class="more" href="/clips?page=%d">‹ 上一页</a>' % (page_no - 1))
    parts.append("</main>")
    return page("水水的片段", "".join(parts))


def render_clip(r, session_value, status=None):
    bits = []
    d = fmt_duration(r["duration_ms"])
    if d:
        bits.append("时长 " + d)
    bits.append(fmt_size(r["size"]))
    if r["width"] and r["height"]:
        bits.append("%d×%d" % (r["width"], r["height"]))
    bits.append("有声" if r["has_audio"] else "无声")
    cid = html.escape(r["id"])
    body = (
        '<main><div class="top"><a class="btn light" href="/clips">‹ 全部片段</a></div>'
        '<h1>%s</h1><p class="sub">%s</p>%s'
        '<div class="player"><video controls playsinline webkit-playsinline preload="metadata" '
        'src="/video/%s"></video></div>'
        '<div class="actions">'
        '<a class="btn" href="/video/%s?download=1">下载到手机</a>'
        '<form method="post" action="/clip/%s/delete" '
        'onsubmit="return confirm(\'删除这段视频？删除后无法恢复。\')">'
        '<input type="hidden" name="csrf" value="%s">'
        '<button class="danger" type="submit">删除</button></form></div>'
        '<p class="path">%s</p></main>'
        % (html.escape(fmt_time(r["clip_time_ms"])), html.escape(" · ".join(bits)),
           battery_html(status), cid, cid, cid, html.escape(csrf_for(session_value)),
           html.escape(r["name"])))
    return page("水水 " + fmt_time(r["clip_time_ms"]), body)


# ---------------------------------------------------------------- HTTP handler

class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "ShuishuiAlbum/1.2"
    sys_version = ""

    def log_message(self, fmt, *args):
        pass

    def log_request(self, code="-", size="-"):
        try:
            path = urllib.parse.urlsplit(self.path).path
            sys.stderr.write("%s %s %s %s\n" % (time.strftime("%Y-%m-%d %H:%M:%S"), self.command, path, code))
            sys.stderr.flush()
        except Exception:
            pass

    # ---- helpers

    def session_value(self):
        raw = self.headers.get("Cookie", "")
        if not raw:
            return ""
        try:
            jar = SimpleCookie()
            jar.load(raw)
            m = jar.get(COOKIE)
            return m.value if m else ""
        except Exception:
            return ""

    def authed(self):
        return valid_session(self.session_value())

    def send_body(self, code, body=b"", ctype="text/plain; charset=utf-8", headers=None):
        if isinstance(body, str):
            body = body.encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Referrer-Policy", "no-referrer")
        self.send_header("X-Frame-Options", "DENY")
        for k, v in (headers or []):
            self.send_header(k, v)
        self.send_header("Connection", "close")
        self.end_headers()
        self.close_connection = True
        if self.command != "HEAD" and body:
            try:
                self.wfile.write(body)
            except (BrokenPipeError, ConnectionResetError):
                pass

    def redirect(self, location, headers=None):
        hs = [("Location", location)]
        hs.extend(headers or [])
        self.send_body(302, "", headers=hs)

    def json_body(self, code, obj):
        self.send_body(code, json.dumps(obj, ensure_ascii=True), "application/json; charset=utf-8")

    def read_form(self):
        try:
            length = int(self.headers.get("Content-Length", ""))
        except ValueError:
            return {}
        if length <= 0 or length > MAX_FORM:
            return {}
        data = self.rfile.read(length)
        return {k: v[0] for k, v in urllib.parse.parse_qs(data.decode("utf-8", "replace"),
                                                         keep_blank_values=True).items()}

    # ---- GET / HEAD

    def do_HEAD(self):
        self.do_GET()

    def do_GET(self):
        parsed = urllib.parse.urlsplit(self.path)
        path = parsed.path
        query = urllib.parse.parse_qs(parsed.query)
        if path == "/healthz":
            self.send_body(200, "ok")
            return
        if path == "/login":
            if self.authed():
                self.redirect("/clips")
            else:
                self.send_body(200, render_login(), "text/html; charset=utf-8")
            return
        if not self.authed():
            if path.startswith("/api/"):
                self.json_body(401, {"ok": False, "error": "login required"})
            else:
                self.redirect("/login")
            return
        if path == "/":
            self.redirect("/clips")
        elif path == "/clips":
            try:
                page_no = max(0, int(query.get("page", ["0"])[0]))
            except ValueError:
                page_no = 0
            conn = db()
            try:
                total = conn.execute("SELECT COUNT(*) FROM clips").fetchone()[0]
                rows = conn.execute("SELECT * FROM clips ORDER BY clip_time_ms DESC, id DESC LIMIT ? OFFSET ?",
                                    (PAGE_SIZE, page_no * PAGE_SIZE)).fetchall()
            finally:
                conn.close()
            usage = shutil.disk_usage(DATA)
            self.send_body(200, render_list(rows, total, page_no, usage.free, usage.total,
                                            self.session_value(), load_status()),
                           "text/html; charset=utf-8")
        elif path.startswith("/clip/"):
            cid = path[len("/clip/"):]
            conn = db()
            try:
                row = conn.execute("SELECT * FROM clips WHERE id=?", (cid,)).fetchone()
            finally:
                conn.close()
            if not row:
                self.send_body(404, "没有找到这段视频", "text/plain; charset=utf-8")
                return
            self.send_body(200, render_clip(row, self.session_value(), load_status()), "text/html; charset=utf-8")
        elif path.startswith("/video/"):
            download = "1" in query.get("download", [])
            self.serve_video(path[len("/video/"):], download)
        elif path == "/api/clips":
            conn = db()
            try:
                rows = conn.execute("SELECT id, name, size, clip_time_ms, duration_ms, has_audio "
                                    "FROM clips ORDER BY clip_time_ms DESC").fetchall()
            finally:
                conn.close()
            self.json_body(200, {"ok": True, "clips": [
                {"id": r["id"], "name": r["name"], "size": r["size"], "time_ms": r["clip_time_ms"],
                 "duration_ms": r["duration_ms"], "has_audio": bool(r["has_audio"])} for r in rows]})
        else:
            self.send_body(404, "not found")

    def serve_video(self, cid, download):
        conn = db()
        try:
            row = conn.execute("SELECT * FROM clips WHERE id=?", (cid,)).fetchone()
        finally:
            conn.close()
        if not row:
            self.send_body(404, "not found")
            return
        path = os.path.join(VIDEOS, os.path.basename(row["file"]))
        try:
            f = open(path, "rb")
        except OSError:
            self.send_body(404, "not found")
            return
        try:
            total = os.path.getsize(path)
            start, end = 0, total - 1
            status = 200
            rng = self.headers.get("Range", "")
            if rng and rng.startswith("bytes=") and "," not in rng:
                spec = rng[6:].strip()
                try:
                    a, b = spec.split("-", 1)
                    if a == "":
                        n = int(b)
                        if n <= 0:
                            raise ValueError
                        start = max(0, total - n)
                    else:
                        start = int(a)
                        if b != "":
                            end = min(int(b), total - 1)
                    if start > end or start >= total:
                        raise ValueError
                    status = 206
                except ValueError:
                    self.send_response(416)
                    self.send_header("Content-Range", "bytes */%d" % total)
                    self.send_header("Content-Length", "0")
                    self.send_header("Connection", "close")
                    self.end_headers()
                    self.close_connection = True
                    return
            length = end - start + 1
            self.send_response(status)
            self.send_header("Content-Type", "video/mp4")
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("Content-Length", str(length))
            if status == 206:
                self.send_header("Content-Range", "bytes %d-%d/%d" % (start, end, total))
            disp = "attachment" if download else "inline"
            self.send_header("Content-Disposition", '%s; filename="%s"' % (disp, row["name"].replace('"', "")))
            self.send_header("Cache-Control", "private, max-age=3600")
            self.send_header("Connection", "close")
            self.end_headers()
            self.close_connection = True
            if self.command == "HEAD":
                return
            f.seek(start)
            remaining = length
            try:
                while remaining > 0:
                    chunk = f.read(min(262144, remaining))
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                    remaining -= len(chunk)
            except (BrokenPipeError, ConnectionResetError):
                pass
        finally:
            f.close()

    # ---- POST

    def do_POST(self):
        parsed = urllib.parse.urlsplit(self.path)
        path = parsed.path
        if path == "/api/upload":
            self.handle_upload()
            return
        if path == "/api/status":
            self.handle_status()
            return
        if path == "/login":
            self.handle_login()
            return
        if path == "/logout":
            self.send_body(303, "", headers=[("Location", "/login"),
                                              ("Set-Cookie", COOKIE + "=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax")])
            return
        if path.startswith("/clip/") and path.endswith("/delete"):
            cid = path[len("/clip/"):-len("/delete")]
            self.handle_delete(cid)
            return
        if path == "/clips/delete":
            self.handle_batch_delete()
            return
        self.send_body(404, "not found")

    def _too_many_failures(self, ip):
        now = time.time()
        with _login_lock:
            lst = [t for t in _login_failures.get(ip, []) if now - t < LOGIN_FAIL_WINDOW]
            _login_failures[ip] = lst
            return len(lst) >= LOGIN_FAIL_LIMIT

    def _record_failure(self, ip):
        with _login_lock:
            _login_failures.setdefault(ip, []).append(time.time())

    def handle_login(self):
        ip = self.client_address[0]
        if self._too_many_failures(ip):
            self.send_body(429, render_login("尝试次数过多，请 10 分钟后再试"), "text/html; charset=utf-8")
            return
        form = self.read_form()
        if check_password(form.get("password", "")):
            with _login_lock:
                _login_failures.pop(ip, None)
            max_age = int(CFG.get("session_days", 30)) * 86400
            cookie = "%s=%s; Path=/; Max-Age=%d; HttpOnly; SameSite=Lax" % (COOKIE, make_session(), max_age)
            self.send_body(303, "", headers=[("Location", "/clips"), ("Set-Cookie", cookie)])
        else:
            self._record_failure(ip)
            time.sleep(0.4)
            self.send_body(200, render_login("密码不对，请再试一次"), "text/html; charset=utf-8")

    def handle_delete(self, cid):
        if not self.authed():
            self.redirect("/login")
            return
        form = self.read_form()
        if not hmac.compare_digest(form.get("csrf", ""), csrf_for(self.session_value())):
            self.send_body(403, "请求校验失败，请返回重试", "text/plain; charset=utf-8")
            return
        conn = db()
        try:
            row = conn.execute("SELECT * FROM clips WHERE id=?", (cid,)).fetchone()
            if row:
                conn.execute("DELETE FROM clips WHERE id=?", (cid,))
                conn.commit()
        finally:
            conn.close()
        if row:
            try:
                os.remove(os.path.join(VIDEOS, os.path.basename(row["file"])))
            except OSError:
                pass
            sys.stderr.write("deleted clip %s (%s)\n" % (cid, row["name"]))
        self.redirect("/clips")

    def handle_batch_delete(self):
        if not self.authed():
            self.redirect("/login")
            return
        try:
            length = int(self.headers.get("Content-Length", ""))
        except ValueError:
            length = 0
        if length <= 0 or length > 65536:
            self.send_body(400, "请求无效", "text/plain; charset=utf-8")
            return
        data = self.rfile.read(length).decode("utf-8", "replace")
        form = urllib.parse.parse_qs(data, keep_blank_values=True)
        csrf = (form.get("csrf") or [""])[0]
        if not hmac.compare_digest(csrf, csrf_for(self.session_value())):
            self.send_body(403, "请求校验失败，请返回重试", "text/plain; charset=utf-8")
            return
        ids = form.get("ids", [])
        deleted = 0
        conn = db()
        try:
            for cid in ids:
                row = conn.execute("SELECT * FROM clips WHERE id=?", (cid,)).fetchone()
                if not row:
                    continue
                conn.execute("DELETE FROM clips WHERE id=?", (cid,))
                conn.commit()
                try:
                    os.remove(os.path.join(VIDEOS, os.path.basename(row["file"])))
                except OSError:
                    pass
                deleted += 1
                sys.stderr.write("deleted clip %s (%s)\n" % (cid, row["name"]))
        finally:
            conn.close()
        sys.stderr.write("batch delete removed %d of %d requested\n" % (deleted, len(ids)))
        sys.stderr.flush()
        self.redirect("/clips")

    def handle_status(self):
        token = self.headers.get("X-Upload-Token", "")
        if not hmac.compare_digest(token, CFG["upload_token"]):
            self.json_body(401, {"ok": False, "error": "bad upload token"})
            return
        if self.headers.get("Transfer-Encoding"):
            self.json_body(411, {"ok": False, "error": "Content-Length required"})
            return
        form = self.read_form()
        try:
            level = int(form.get("level", ""))
            charging = int(form.get("charging", "0") or "0")
        except (TypeError, ValueError):
            self.json_body(400, {"ok": False, "error": "bad status"})
            return
        if level < 0 or level > 100 or charging not in (0, 1, 2):
            self.json_body(400, {"ok": False, "error": "bad status"})
            return
        updated_ms = int(time.time() * 1000)
        conn = db()
        try:
            conn.execute("INSERT OR REPLACE INTO device_status (id, level, charging, updated_at_ms) "
                         "VALUES (1, ?, ?, ?)", (level, charging, updated_ms))
            conn.commit()
        finally:
            conn.close()
        sys.stderr.write("battery %d%% charging=%d\n" % (level, charging))
        sys.stderr.flush()
        self.json_body(200, {"ok": True})

    def handle_upload(self):
        token = self.headers.get("X-Upload-Token", "")
        if not hmac.compare_digest(token, CFG["upload_token"]):
            self.json_body(401, {"ok": False, "error": "bad upload token"})
            return
        if self.headers.get("Transfer-Encoding"):
            self.json_body(411, {"ok": False, "error": "Content-Length required"})
            return
        try:
            length = int(self.headers.get("Content-Length", ""))
        except ValueError:
            self.json_body(411, {"ok": False, "error": "Content-Length required"})
            return
        if length <= 0 or length > int(CFG.get("max_upload_bytes", 2 * 1024 ** 3)):
            self.json_body(413 if length > 0 else 400, {"ok": False, "error": "bad size"})
            return
        if shutil.disk_usage(DATA).free - length < int(CFG.get("min_free_bytes", 512 * 1024 * 1024)):
            self.json_body(507, {"ok": False, "error": "not enough disk space"})
            return
        name = sanitize_name(self.headers.get("X-File-Name", "clip.mp4"))
        cid = secrets.token_hex(8)
        part = os.path.join(TMP, cid + ".part")
        sha = hashlib.sha256()
        remaining = length
        ok = False
        try:
            with open(part, "wb") as out:
                while remaining > 0:
                    chunk = self.rfile.read(min(262144, remaining))
                    if not chunk:
                        break
                    out.write(chunk)
                    sha.update(chunk)
                    remaining -= len(chunk)
            ok = remaining == 0
        except Exception:
            ok = False
        if not ok:
            try:
                os.remove(part)
            except OSError:
                pass
            self.json_body(400, {"ok": False, "error": "upload interrupted"})
            return
        digest = sha.hexdigest()
        conn = db()
        try:
            seen = conn.execute("SELECT id FROM clips WHERE sha256=?", (digest,)).fetchone()
        finally:
            conn.close()
        if seen:
            try:
                os.remove(part)
            except OSError:
                pass
            sys.stderr.write("upload duplicate %s\n" % name)
            self.json_body(200, {"ok": True, "duplicate": True, "id": seen["id"]})
            return
        meta = parse_mp4(part)
        uploaded_ms = int(time.time() * 1000)
        clip_ms = clip_time_ms(self.headers.get("X-Clip-Time", ""), name, uploaded_ms)
        stored = cid + ".mp4"
        final = os.path.join(VIDEOS, stored)
        os.replace(part, final)
        conn = db()
        try:
            conn.execute("INSERT INTO clips (id, file, name, size, sha256, clip_time_ms, uploaded_at_ms,"
                         " duration_ms, width, height, has_audio) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                         (cid, stored, name, length, digest, clip_ms, uploaded_ms,
                          meta.get("duration_ms"), meta.get("width"), meta.get("height"),
                          1 if meta.get("has_audio") else 0))
            conn.commit()
        except sqlite3.IntegrityError:
            try:
                os.remove(final)
            except OSError:
                pass
            conn.close()
            conn = db()
            try:
                seen = conn.execute("SELECT id FROM clips WHERE sha256=?", (digest,)).fetchone()
            finally:
                conn.close()
            self.json_body(200, {"ok": True, "duplicate": True, "id": seen["id"] if seen else ""})
            return
        finally:
            try:
                conn.close()
            except Exception:
                pass
        sys.stderr.write("stored clip %s %s %d bytes duration=%s audio=%s\n"
                         % (cid, name, length, meta.get("duration_ms"), meta.get("has_audio")))
        sys.stderr.flush()
        self.json_body(200, {"ok": True, "duplicate": False, "id": cid})


class Server(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True


def main():
    if len(sys.argv) != 2:
        raise SystemExit("usage: server.py <config.json>")
    load_config(sys.argv[1])
    host = CFG.get("host", "0.0.0.0")
    port = int(CFG.get("port", 18080))
    httpd = Server((host, port), Handler)
    sys.stderr.write("shuishui album listening on %s:%d\n" % (host, port))
    sys.stderr.flush()
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        httpd.server_close()


if __name__ == "__main__":
    main()
