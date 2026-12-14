#!/usr/bin/env python3
"""Open Elective Willing Form - single-file Python app (Python 3.8+, no libraries). Run: python main.py"""
import functools
import hashlib
import hmac
import os
import re
import secrets
import socket
import socketserver
import sys
import threading
import time
import traceback
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

S = None
SESSIONS = set()
HTML = "text/html; charset=utf-8"
JSON = "application/json; charset=utf-8"
WAKE = threading.Condition()


def _make_zone():
    name = os.environ.get("TZ_ID", "Asia/Kolkata")
    try:
        from zoneinfo import ZoneInfo
        return ZoneInfo(name)
    except Exception:
        if name == "Asia/Kolkata":
            return timezone(timedelta(hours=5, minutes=30), "IST")
        print("Warning: time zone '" + name + "' not found (try: pip install tzdata). Using UTC.")
        return timezone.utc


ZONE = _make_zone()
MONTHS = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"]


def fmt(ts_ms):
    d = datetime.fromtimestamp(ts_ms / 1000.0, ZONE)
    return "%02d %s %d, %02d:%02d" % (d.day, MONTHS[d.month - 1], d.year, d.hour, d.minute)


def now_ms():
    return int(time.time() * 1000)


def wake():
    with WAKE:
        WAKE.notify_all()


# ---------------------------------------------------------------- outgoing POST to the storage link
class _Redir(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        if code in (301, 302, 303):
            return urllib.request.Request(newurl, origin_req_host=req.origin_req_host, unverifiable=True)
        return urllib.request.Request(newurl, data=req.data, headers=dict(req.header_items()), method=req.get_method(),
                                      origin_req_host=req.origin_req_host, unverifiable=True)
    http_error_308 = urllib.request.HTTPRedirectHandler.http_error_302


_OPENER = urllib.request.build_opener(_Redir)


def post(url, json_text):
    """POST json to the storage link. Returns None when stored, otherwise a short error text."""
    try:
        rq = urllib.request.Request(url, data=json_text.encode("utf-8"), method="POST",
                                    headers={"Content-Type": "application/json; charset=utf-8"})
        with _OPENER.open(rq, timeout=25) as rs:
            body = rs.read().decode("utf-8", "replace").strip()
        if body.lower() == "denied":
            return "The link refused the message: the secret key does not match."
        return None
    except urllib.error.HTTPError as e:
        return "The link answered HTTP " + str(e.code) + " (check the link and that access is set to Anyone)."
    except Exception as e:
        msg = str(e)
        return "Could not reach the link (" + e.__class__.__name__ + (": " + msg if msg else "") + ")"


# ---------------------------------------------------------------- small helpers
_TRIM = "".join(chr(i) for i in range(33))
_INT = re.compile(r"^[+-]?[0-9]+$")


def num(s):
    try:
        t = s.strip(_TRIM)
        if not _INT.match(t):
            return -1
        v = int(t)
        return v if -2147483648 <= v <= 2147483647 else -1
    except Exception:
        return -1


def parse(s):
    m = {}
    if s is None or s == "":
        return m
    for kv in s.split("&"):
        i = kv.find("=")
        k = kv if i < 0 else kv[:i]
        v = "" if i < 0 else kv[i + 1:]
        m[urllib.parse.unquote_plus(k)] = urllib.parse.unquote_plus(v)
    return m


def key(subj, dept):
    return subj * 1000000 + dept


def h(s):
    if s is None:
        return ""
    return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace('"', "&quot;").replace("'", "&#39;")


def js(s):
    b = ['"']
    for c in s:
        if c == '"':
            b.append('\\"')
        elif c == "\\":
            b.append("\\\\")
        elif c == "\n":
            b.append("\\n")
        elif c == "\r":
            pass
        elif c == "<":
            b.append("\\u003c")
        elif ord(c) < 32:
            b.append(" ")
        else:
            b.append(c)
    b.append('"')
    return "".join(b)


def csvCell(s):
    if s and s[0] in "=+-@":
        s = "'" + s
    return '"' + s.replace('"', '""') + '"'


# ---------------------------------------------------------------- Java-compatible .properties files
def props_load(text):
    d = {}
    raw = re.split(r"\r\n|\n|\r", text)
    i = 0
    while i < len(raw):
        line = raw[i].lstrip(" \t\f")
        i += 1
        if not line or line[0] in "#!":
            continue
        while True:  # continuation lines
            n = 0
            while n < len(line) and line[len(line) - 1 - n] == "\\":
                n += 1
            if n % 2 == 1 and i < len(raw):
                line = line[:-1] + raw[i].lstrip(" \t\f")
                i += 1
            else:
                if n % 2 == 1:
                    line = line[:-1]
                break
        k, j = [], 0
        while j < len(line):
            c = line[j]
            if c == "\\" and j + 1 < len(line):
                k.append(line[j:j + 2])
                j += 2
                continue
            if c in "=: \t\f":
                break
            k.append(c)
            j += 1
        while j < len(line) and line[j] in " \t\f":
            j += 1
        if j < len(line) and line[j] in "=:":
            j += 1
        while j < len(line) and line[j] in " \t\f":
            j += 1
        d[_props_unesc("".join(k))] = _props_unesc(line[j:])
    return d


def _props_unesc(s):
    out, i = [], 0
    while i < len(s):
        c = s[i]
        if c == "\\" and i + 1 < len(s):
            i += 1
            c = s[i]
            if c == "u" and i + 4 < len(s) + 0 and re.match(r"^[0-9a-fA-F]{4}$", s[i + 1:i + 5]):
                out.append(chr(int(s[i + 1:i + 5], 16)))
                i += 4
            else:
                out.append({"t": "\t", "n": "\n", "r": "\r", "f": "\f"}.get(c, c))
        else:
            out.append(c)
        i += 1
    return _fix_surrogates("".join(out))


def _fix_surrogates(s):
    try:
        return s.encode("utf-16", "surrogatepass").decode("utf-16")
    except Exception:
        return s


def _props_esc(s, escape_space):
    out = []
    for x, c in enumerate(s):
        o = ord(c)
        if c == "\\":
            out.append("\\\\")
        elif c == " ":
            out.append("\\ " if (x == 0 or escape_space) else " ")
        elif c == "\t":
            out.append("\\t")
        elif c == "\n":
            out.append("\\n")
        elif c == "\r":
            out.append("\\r")
        elif c == "\f":
            out.append("\\f")
        elif c in "=:#!":
            out.append("\\" + c)
        else:
            out.append(c)
    return "".join(out)


def props_store(d, comment):
    lines = ["#" + comment, "#" + datetime.now().strftime("%a %b %d %H:%M:%S ") + (time.tzname[0] or "") + datetime.now().strftime(" %Y")]
    for k, v in d.items():
        lines.append(_props_esc(k, True) + "=" + _props_esc(v, False))
    return "\n".join(lines) + "\n"


# ---------------------------------------------------------------- request / response wrapper
class X:
    def __init__(self, handler):
        self.h = handler
        raw = handler.path
        if raw.startswith("http://") or raw.startswith("https://"):
            sp = urllib.parse.urlsplit(raw)
            raw = sp.path + ("?" + sp.query if sp.query else "")
        raw = raw.split("#", 1)[0]
        if "?" in raw:
            p, q = raw.split("?", 1)
        else:
            p, q = raw, None
        self.path = urllib.parse.unquote(p)
        self.rawq = q
        self.method = handler.command
        self.extra = []
        self.body = b""

    def header(self, name):
        return self.h.headers.get(name)

    def add_header(self, name, value):
        self.extra.append((name, value))

    def local_port(self):
        return self.h.connection.getsockname()[1]


def sid(x):
    c = x.header("Cookie")
    if c is None:
        return ""
    for part in c.split(";"):
        part = part.strip()
        if part.startswith("sid="):
            return part[4:]
    return ""


def send(x, code, ctype, body):
    send_bytes(x, code, ctype, body.encode("utf-8"))


def send_bytes(x, code, ctype, b):
    hd = x.h
    hd.send_response(code)
    hd.send_header("Content-Type", ctype)
    hd.send_header("Cache-Control", "no-store")
    hd.send_header("X-Content-Type-Options", "nosniff")
    hd.send_header("X-Frame-Options", "SAMEORIGIN")
    for k, v in x.extra:
        hd.send_header(k, v)
    hd.send_header("Content-Length", str(len(b)))
    hd.end_headers()
    if b and x.method != "HEAD":
        hd.wfile.write(b)


def redirect(x, to):
    hd = x.h
    hd.send_response(303)
    hd.send_header("Location", to)
    for k, v in x.extra:
        hd.send_header(k, v)
    hd.send_header("Content-Length", "0")
    hd.end_headers()


def flash(x, to, msg, err):
    redirect(x, to + "?m=" + urllib.parse.quote_plus(msg) + ("&e=1" if err else ""))


def logo(x):
    f = S.dir / "logo.png"
    if f.exists():
        send_bytes(x, 200, "image/png", f.read_bytes())
    else:
        send(x, 404, "text/plain", "no logo")


def form(x):
    return parse(x.body.decode("utf-8", "replace"))


# ---------------------------------------------------------------- routing
def route(x):
    try:
        p, m = x.path, x.method
        if len(p) > 1 and p.endswith("/"):
            p = p[:-1]
        if p == "/":
            send(x, 200, HTML, lockedPage() if S.cfg("shareLock") == "true" else publicPage(x, ""))
        elif p.startswith("/f/"):
            if p[3:] == S.cfg("shareToken"):
                send(x, 200, HTML, publicPage(x, p[3:]))
            else:
                send(x, 404, HTML, msgPage("This link is not valid", "The form link has been changed or is wrong. Please ask for the new link."))
        elif p == "/api/avail":
            if allowed(x):
                send(x, 200, JSON, S.availJson())
            else:
                send(x, 403, JSON, "{\"locked\":true}")
        elif p == "/api/submit" and m == "POST":
            submit(x)
        elif p == "/logo.png":
            logo(x)
        elif p.startswith("/admin"):
            admin(x, p, m)
        else:
            send(x, 404, HTML, head("Not found", "pub") + "<div class=col><div class=card><h2>Page not found</h2><a href=/>Go to the form</a></div></div></body></html>")
    except (BrokenPipeError, ConnectionResetError):
        pass
    except Exception:
        traceback.print_exc()
        try:
            send(x, 500, "text/plain; charset=utf-8", "Server error")
        except Exception:
            pass


# ---------------------------------------------------------------- student API
def allowed(x):
    if S.cfg("shareLock") != "true":
        return True
    return S.cfg("shareToken") == parse(x.rawq).get("t")


def msgPage(title, text):
    return head(title, "pub") + "<div class=col><div class=\"card hd\"><h2>" + h(title) + "</h2><p class=mu>" + h(text) + "</p></div></div></body></html>"


def lockedPage():
    return msgPage("Please use the form link", "This form can be opened only through the link shared by the admin.")


def baseUrl(x):
    b = S.cfg("baseUrl")
    if b:
        return b
    proto = x.header("X-Forwarded-Proto")
    host = x.header("X-Forwarded-Host")
    if host is None:
        host = x.header("Host")
    if host is None:
        host = "localhost:" + str(x.local_port())
    return ("http" if proto is None else proto.split(",")[0].strip()) + "://" + host.split(",")[0].strip()


def lanUrls(port):
    ips = []
    try:
        ips.extend(socket.gethostbyname_ex(socket.gethostname())[2])
    except Exception:
        pass
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("10.255.255.255", 1))
        ips.append(s.getsockname()[0])
        s.close()
    except Exception:
        pass
    out = []
    for ip in ips:
        try:
            a, b = [int(v) for v in ip.split(".")[:2]]
        except Exception:
            continue
        if a == 10 or (a == 172 and 16 <= b <= 31) or (a == 192 and b == 168):
            u = "http://" + ip + ":" + str(port)
            if u not in out:
                out.append(u)
    return out


def submit(x):
    if not allowed(x):
        send(x, 403, JSON, "{\"ok\":false,\"msg\":\"Please open the form using the link shared with you.\"}")
        return
    f = form(x)
    err = S.submit(f.get("name", ""), f.get("reg", ""), f.get("year", ""), num(f.get("dept", "")), num(f.get("subj", "")))
    msg = S.cfg("success") if err is None else err
    if err is None:
        wake()
    send(x, 200, JSON, "{\"ok\":" + ("true" if err is None else "false") + ",\"msg\":" + js(msg) + "}")


# ---------------------------------------------------------------- admin
def admin(x, p, m):
    q = parse(x.rawq)
    if p == "/admin/login" and m == "POST":
        if S.checkPw(form(x).get("pw", "")):
            t = secrets.token_hex(24)
            SESSIONS.add(t)
            x.add_header("Set-Cookie", "sid=" + t + "; Path=/; HttpOnly; SameSite=Strict")
            redirect(x, "/admin/responses")
        else:
            time.sleep(0.6)
            send(x, 200, HTML, loginPage("Wrong password."))
        return
    if sid(x) not in SESSIONS:
        send(x, 200, HTML, loginPage(None if p == "/admin" else "Please log in."))
        return
    post_ = m == "POST"
    f = form(x) if post_ else {}
    if p == "/admin":
        redirect(x, "/admin/responses")
        return
    if p == "/admin/logout":
        SESSIONS.discard(sid(x))
        x.add_header("Set-Cookie", "sid=; Path=/; Max-Age=0")
        redirect(x, "/admin")
        return
    pages = {
        "/admin/responses": lambda: respPage(q),
        "/admin/reports": lambda: reportsPage(q),
        "/admin/storage": lambda: storagePage(q),
        "/admin/share": lambda: sharePage(x, q),
        "/admin/subjects": lambda: subjPage(q),
        "/admin/departments": lambda: deptPage(q),
        "/admin/form": lambda: formPage(q),
    }
    if p == "/admin/export.csv":
        csv(x, q)
        return
    if p in pages:
        send(x, 200, HTML, pages[p]())
        return
    if not post_:
        send(x, 404, HTML, loginPage("Not found."))
        return
    g = f.get
    if p == "/admin/responses/delete":
        S.delResp(num(g("id", "")))
        flash(x, "/admin/responses", "Response deleted. The seat is free again.", False)
    elif p == "/admin/departments/add":
        err = S.addDept(g("name", ""))
        flash(x, "/admin/departments", "Department added. Now set its limits under Subjects & Limits." if err is None else err, err is not None)
    elif p == "/admin/departments/save":
        err = S.saveDepts(f)
        flash(x, "/admin/departments", "Departments saved." if err is None else err, err is not None)
    elif p == "/admin/departments/delete":
        err = S.delDept(num(g("id", "")))
        flash(x, "/admin/departments", "Department deleted." if err is None else err, err is not None)
    elif p == "/admin/subjects/add":
        err = S.addSubj(g("code", ""), g("name", ""), num(g("lim", "")))
        flash(x, "/admin/subjects", "Subject added." if err is None else err, err is not None)
    elif p == "/admin/subjects/save":
        S.saveSubjs(f)
        flash(x, "/admin/subjects", "Subjects and limits saved.", False)
    elif p == "/admin/subjects/delete":
        err = S.delSubj(num(g("id", "")))
        flash(x, "/admin/subjects", "Subject deleted." if err is None else err, err is not None)
    elif p == "/admin/share/base":
        err = S.setBase(g("url", ""))
        flash(x, "/admin/share", "Public address saved. The link below uses it now." if err is None else err, err is not None)
    elif p == "/admin/share/regen":
        S.regenToken()
        flash(x, "/admin/share", "New link generated. The old link no longer works.", False)
    elif p == "/admin/share/lock":
        S.setLock("lock" in f)
        flash(x, "/admin/share", "Locked: the form opens only through the share link." if "lock" in f else "Unlocked: the plain address opens the form too.", False)
    elif p == "/admin/storage/save":
        err = S.saveStore(g("url", ""), g("secret", ""))
        wake()
        flash(x, "/admin/storage", "Saved. Responses are now sent to this link automatically." if err is None else err, err is not None)
    elif p == "/admin/storage/test":
        err = S.testStore()
        flash(x, "/admin/storage", "Test OK - the link accepted the message." if err is None else "Test failed: " + err, err is not None)
    elif p == "/admin/storage/flush" or p == "/admin/storage/resend":
        if p.endswith("resend"):
            S.markAllUnsent()
        S.flush()
        left = S.unsent()
        flash(x, "/admin/storage", "All responses are stored at the link." if left == 0 else str(left) + " response(s) are still pending. " + S.lastErr, left > 0)
    elif p == "/admin/form/save":
        S.saveCfg(f)
        flash(x, "/admin/form", "Form settings saved.", False)
    elif p == "/admin/password":
        err = S.changePw(g("cur", ""), g("new", ""), g("new2", ""))
        flash(x, "/admin/form", "Password changed." if err is None else err, err is not None)
    else:
        send(x, 404, HTML, loginPage("Not found."))


def csv(x, q):
    b = "\ufeffNo,Time,Name,Register No,Year,Department,Subject Code,Subject Name\r\n"
    fd = num(q.get("d", ""))
    fs = num(q.get("s", ""))
    fn = "responses"
    with S.lock:
        if fd >= 0:
            fn += "_" + S.deptName(fd)
        if fs >= 0 and S.subj(fs) is not None:
            fn += "_" + S.subj(fs).code
        n = 0
        for r in S.resps:
            if fd >= 0 and r.dept != fd:
                continue
            if fs >= 0 and r.subj != fs:
                continue
            s = S.subj(r.subj)
            n += 1
            b += (str(n) + "," + csvCell(fmt(r.ts)) + "," + csvCell(r.name) + "," + csvCell(r.reg) + "," + csvCell(r.year) + ","
                  + csvCell(S.deptName(r.dept)) + "," + csvCell("" if s is None else s.code) + ","
                  + csvCell("" if s is None else s.name) + "\r\n")
    x.add_header("Content-Disposition", "attachment; filename=" + re.sub(r"[^A-Za-z0-9_-]", "_", fn) + ".csv")
    send(x, 200, "text/csv; charset=utf-8", b)


# ---------------------------------------------------------------- html helpers
def head(title, cls):
    return ("<!DOCTYPE html><html lang=en><head><meta charset=utf-8><meta name=viewport content=\"width=device-width,initial-scale=1\"><title>"
            + h(title) + "</title><style>" + CSS + "</style></head><body class=" + cls + ">")


def layout(active, title, q, body):
    b = head("Admin - " + title, "adm")
    b += "<div class=top><b>Admin Panel</b><nav>"
    nav = [["responses", "Responses"], ["reports", "Dept / Topic Reports"], ["subjects", "Subjects &amp; Limits"], ["departments", "Departments"],
           ["form", "Form Settings"], ["share", "Share Form"], ["storage", "Storage Link"]]
    for n in nav:
        b += "<a href=/admin/" + n[0] + (" class=on" if n[0] == active else "") + ">" + n[1] + "</a>"
    b += "<a href=\"/f/" + S.cfg("shareToken") + "\" target=_blank>View form</a><a href=/admin/logout>Logout</a></nav></div><div class=wrap>"
    if "m" in q:
        b += "<div class=\"msg" + (" err" if "e" in q else "") + "\">" + h(q["m"]) + "</div>"
    return b + body + "</div></body></html>"


def loginPage(msg):
    return (head("Admin login", "adm") + "<div class=login><form class=card method=post action=/admin/login><h2>Admin login</h2>"
            + ("" if msg is None else "<div class=\"msg err\">" + h(msg) + "</div>")
            + "<label class=q>Password</label><input class=in type=password name=pw autofocus required><p><button class=btn>Login</button></p>"
            + "<p class=mu><a href=/>Back to form</a></p></form></div></body></html>")


COPY_JS = ("function copyLink(id,btn){var i=document.getElementById(id);i.select();var ok=false;try{ok=document.execCommand('copy');}catch(e){}"
           "if(navigator.clipboard){navigator.clipboard.writeText(i.value);ok=true;}var o=btn.textContent;btn.textContent=ok?'Copied!':'Press Ctrl+C';setTimeout(function(){btn.textContent=o;},2000);}")


def publicPage(x, token):
    t = PUBLIC.replace("@@TOKEN@@", token)
    bar = ""
    if sid(x) in SESSIONS:
        bar = ("<div class=adminbar><b>Admin preview</b><input id=shl readonly value=\"" + h(baseUrl(x) + "/f/" + S.cfg("shareToken"))
               + "\"><button type=button class=\"btn sm\" onclick=\"copyLink('shl',this)\">Copy link</button><a href=/admin/share>Share options</a><a href=/admin/responses>Back to admin</a></div><script>" + COPY_JS + "</script>")
    t = t.replace("@@BAR@@", bar)
    k = [["TITLE", "title"], ["SUB", "subtitle"], ["COLLEGE", "college"], ["TAG", "tagline"], ["LNAME", "l_name"],
         ["LREG", "l_reg"], ["LYEAR", "l_year"], ["LDEPT", "l_dept"], ["LSUBJ", "l_subj"], ["BTN", "btn"], ["CLOSED", "closedMsg"]]
    for kv in k:
        t = t.replace("@@" + kv[0] + "@@", h(S.cfg(kv[1])))
    return t.replace("@@CSS@@", CSS)


def respPage(q):
    with S.lock:
        fd = num(q.get("d", ""))
        fs = num(q.get("s", ""))
        term = q.get("q", "").strip().lower()
        b = ("<div class=card><div class=bar><h2>Responses <span class=mu>(" + str(len(S.resps)) + " total)</span></h2>"
             + "<a class=\"btn sm\" href=/admin/export.csv>Download CSV</a></div>"
             + "<form class=filters method=get action=/admin/responses><select class=in name=d><option value=''>All departments</option>")
        for d in S.depts:
            b += "<option value=" + str(d.id) + (" selected" if d.id == fd else "") + ">" + h(d.name) + "</option>"
        b += "</select><select class=in name=s><option value=''>All subjects</option>"
        for s in S.subjs:
            b += "<option value=" + str(s.id) + (" selected" if s.id == fs else "") + ">" + h(s.code) + "</option>"
        b += ("</select><input class=in name=q placeholder='Search name / register no' value=\"" + h(q.get("q", ""))
              + "\"><button class=\"btn sm\">Filter</button></form><div class=scroll><table><tr><th>#<th>Time<th>Name<th>Register No<th>Year<th>Department<th>Subject<th></tr>")
        n = 0
        shown = 0
        for r in S.resps:
            n += 1
            if fd >= 0 and r.dept != fd:
                continue
            if fs >= 0 and r.subj != fs:
                continue
            if term and not (term in r.name.lower() or term in r.reg.lower()):
                continue
            shown += 1
            s = S.subj(r.subj)
            b += ("<tr><td>" + str(n) + "<td>" + fmt(r.ts) + "<td>" + h(r.name)
                  + "<td>" + h(r.reg) + "<td>" + h(r.year) + "<td>" + h(S.deptName(r.dept))
                  + "<td>" + ("" if s is None else "<b>" + h(s.code) + "</b> " + h(s.name))
                  + "<td><form method=post action=/admin/responses/delete onsubmit=\"return confirm('Delete this response?')\"><input type=hidden name=id value="
                  + str(r.id) + "><button class=\"btn sm dng\">Delete</button></form></tr>")
        if shown == 0:
            b += "<tr><td colspan=8 class=mu>No responses found.</tr>"
        return layout("responses", "Responses", q, b + "</table></div></div>")


def subjPage(q):
    with S.lock:
        cnt = S.counts()
        b = ("<div class=card><h2>Subjects &amp; department limits</h2><p class=mu>Type the maximum number of students allowed for each subject in each department. "
             "When a subject reaches its limit in a department it is disabled for that department only. Leave a box empty (or 0) to hide the subject from that department.</p>"
             "<form method=post action=/admin/subjects/save oninput=\"document.getElementById('dirty').hidden=false\"><button class=defbtn type=submit tabindex=-1 aria-hidden=true></button><div class=scroll><table><tr><th>Code<th>Subject name")
        for d in S.depts:
            b += "<th>" + h(d.name)
        b += "<th></tr>"
        for s in S.subjs:
            b += ("<tr><td><input class=\"in code\" name=code_" + str(s.id) + " value=\"" + h(s.code) + "\">"
                  + "<td><input class=\"in wide\" name=name_" + str(s.id) + " value=\"" + h(s.name) + "\">")
            names = [h(d.name) for d in S.depts if s.lim.get(d.id, 0) > 0]
            b += ("<small class=full><b>Hidden on the form - no limit set</b></small>" if not names
                  else "<small class=mu>Shown to: " + ", ".join(names) + "</small>")
            for d in S.depts:
                lim = s.lim.get(d.id, 0)
                used = cnt.get(key(s.id, d.id), 0)
                b += ("<td><input class=\"in num\" type=number min=0 max=100000 name=lim_" + str(s.id) + "_" + str(d.id)
                      + (" value=" + str(lim) if lim > 0 else "") + "><small class=mu>" + str(used) + " filled"
                      + (" <b class=full>FULL</b>" if lim > 0 and used >= lim else "") + "</small>")
            b += ("<td><button class=\"btn sm dng\" formaction=/admin/subjects/delete name=id value=" + str(s.id)
                  + " onclick=\"return confirm('Delete this subject?')\">Delete</button></tr>")
        if not S.subjs:
            b += "<tr><td colspan=20 class=mu>No subjects yet. Add one below.</tr>"
        b += ("</table></div><div class=savebar><button class=btn>Save all changes</button><span id=dirty hidden>Unsaved changes - click Save all changes.</span></div></form></div>"
              + "<div class=card><h2>Add a subject</h2><form method=post action=/admin/subjects/add class=filters>"
              + "<input class=in name=code placeholder='Code e.g. U24CSO12' required><input class=in name=name placeholder='Subject name' required>"
              + "<input class=\"in num\" type=number min=0 name=lim placeholder='Limit for all depts'><button class=btn>Add subject</button></form>"
              + "<p class=mu>The optional limit is applied to every department; you can change each one above afterwards.</p></div>")
        return layout("subjects", "Subjects & Limits", q, b)


def deptPage(q):
    with S.lock:
        b = "<div class=card><h2>Departments</h2><form method=post action=/admin/departments/save><button class=defbtn type=submit tabindex=-1 aria-hidden=true></button><table><tr><th>Name<th>Responses<th></tr>"
        per = {}
        for r in S.resps:
            per[r.dept] = per.get(r.dept, 0) + 1
        for d in S.depts:
            b += ("<tr><td><input class=in name=dn_" + str(d.id) + " value=\"" + h(d.name) + "\"><td>" + str(per.get(d.id, 0))
                  + "<td><button class=\"btn sm dng\" formaction=/admin/departments/delete name=id value=" + str(d.id)
                  + " onclick=\"return confirm('Delete this department?')\">Delete</button></tr>")
        b += ("</table><p><button class=btn>Save names</button></p></form></div><div class=card><h2>Add a department</h2>"
              + "<form method=post action=/admin/departments/add class=filters><input class=in name=name placeholder='Department name' required><button class=btn>Add</button></form></div>")
        return layout("departments", "Departments", q, b)


def formPage(q):
    with S.lock:
        b = "<div class=card><h2>Form settings</h2><p class=mu>Everything the students see on the form can be edited here.</p><form method=post action=/admin/form/save>"
        fields = [["title", "Form title"], ["subtitle", "Sub title (academic year)"], ["college", "College name"], ["tagline", "College tagline / address"],
                  ["l_name", "Question 1 label (Name)"], ["l_reg", "Question 2 label (Register No)"], ["l_year", "Question 3 label (Year of studying)"],
                  ["l_dept", "Question 4 label (Department)"], ["l_subj", "Question 5 label (Subject)"], ["btn", "Submit button text"],
                  ["success", "Message after successful submit"], ["closedMsg", "Message when form is closed"]]
        b += "<div class=grid2>"
        for f in fields:
            b += "<div><label class=q>" + f[1] + "</label><input class=in name=" + f[0] + " value=\"" + h(S.cfg(f[0])) + "\"></div>"
        b += ("</div><p><label class=chk><input type=checkbox name=open" + (" checked" if S.cfg("open") == "true" else "")
              + "> Form is open for responses</label></p><p><button class=btn>Save settings</button></p></form>"
              + "<p class=mu>To show your college logo, put a file named <b>logo.png</b> in the data folder.</p></div>"
              + "<div class=card><h2>Change admin password</h2><form method=post action=/admin/password class=grid2>"
              + "<div><label class=q>Current password</label><input class=in type=password name=cur required></div><div></div>"
              + "<div><label class=q>New password (min 6 characters)</label><input class=in type=password name=new required minlength=6></div>"
              + "<div><label class=q>Repeat new password</label><input class=in type=password name=new2 required></div>"
              + "<div><button class=btn>Change password</button></div></form></div>")
        return layout("form", "Form Settings", q, b)


def reportTable(rs, byTopic):
    b = "<div class=scroll><table><tr><th>#<th>Time<th>Name<th>Register No<th>Year<th>" + ("Department" if byTopic else "Subject") + "</tr>"
    n = 0
    for r in rs:
        s = S.subj(r.subj)
        n += 1
        b += ("<tr><td>" + str(n) + "<td>" + fmt(r.ts) + "<td>" + h(r.name)
              + "<td>" + h(r.reg) + "<td>" + h(r.year) + "<td>"
              + (h(S.deptName(r.dept)) if byTopic else ("" if s is None else "<b>" + h(s.code) + "</b> " + h(s.name))) + "</tr>")
    if not rs:
        b += "<tr><td colspan=6 class=mu>No responses yet.</tr>"
    return b + "</table></div>"


def chip(label, used, lim):
    return ("<span class=\"chip" + (" fl" if lim > 0 and used >= lim else "") + "\"><b>" + h(label) + "</b> " + str(used)
            + (" / " + str(lim) if lim > 0 else "") + "</span>")


def reportsPage(q):
    with S.lock:
        topic = q.get("by", "dept") == "topic"
        cnt = S.counts()
        b = ("<div class=card><div class=bar><h2>Reports</h2><div class=filters style=margin:0>"
             + "<a class=\"btn sm" + (" sec" if topic else "") + "\" href=\"/admin/reports?by=dept\">Department-wise</a>"
             + "<a class=\"btn sm" + ("" if topic else " sec") + "\" href=\"/admin/reports?by=topic\">Topic-wise</a>"
             + "<a class=\"btn sm sec\" href=/admin/export.csv>Download everything (CSV)</a></div></div>"
             + "<p class=mu style=margin:0>"
             + ("Each subject with the students who chose it. The numbers show filled / limit for every department." if topic
                else "Each department with its students. The numbers show filled / limit for every subject.")
             + " CSV files open in Excel.</p></div>")
        if not topic:
            for d in S.depts:
                rs = [r for r in S.resps if r.dept == d.id]
                chips = ""
                for s in S.subjs:
                    lim = s.lim.get(d.id, 0)
                    used = cnt.get(key(s.id, d.id), 0)
                    if lim > 0 or used > 0:
                        chips += chip(s.code, used, lim)
                if not rs and len(chips) == 0:
                    continue
                b += ("<div class=card><div class=bar><h2>" + h(d.name) + " <span class=mu>(" + str(len(rs)) + " responses)</span></h2>"
                      + "<a class=\"btn sm\" href=\"/admin/export.csv?d=" + str(d.id) + "\">Download CSV</a></div><div class=chips>" + chips + "</div>"
                      + reportTable(rs, False) + "</div>")
        else:
            for s in S.subjs:
                rs = [r for r in S.resps if r.subj == s.id]
                chips = ""
                for d in S.depts:
                    lim = s.lim.get(d.id, 0)
                    used = cnt.get(key(s.id, d.id), 0)
                    if lim > 0 or used > 0:
                        chips += chip(d.name, used, lim)
                if not rs and len(chips) == 0:
                    continue
                b += ("<div class=card><div class=bar><h2>" + h(s.code) + " - " + h(s.name) + " <span class=mu>(" + str(len(rs)) + " responses)</span></h2>"
                      + "<a class=\"btn sm\" href=\"/admin/export.csv?s=" + str(s.id) + "\">Download CSV</a></div><div class=chips>" + chips + "</div>"
                      + reportTable(rs, True) + "</div>")
        return layout("reports", "Reports", q, b)


def storagePage(q):
    with S.lock:
        pending = S.unsent()
        total = len(S.resps)
        on = S.cfg("storeUrl") != ""
        b = ("<div class=card><h2>Storage link</h2><p class=mu>Paste the link where you also want every response to be stored. "
             "Each new response is sent there automatically, in addition to being kept in this admin panel. If the link is down, responses wait and are sent again every 15 seconds.</p>"
             "<form method=post action=/admin/storage/save><label class=q>Link (web app URL)</label><input class=in name=url value=\"" + h(S.cfg("storeUrl"))
             + "\" placeholder=\"https://script.google.com/macros/s/.../exec\"><p></p><label class=q>Secret key (optional)</label><input class=in name=secret value=\""
             + h(S.cfg("storeSecret")) + "\" placeholder=\"any word you also put inside the script\"><p><button class=btn>Save link</button></p></form></div>")
        b += "<div class=card><h2>Status</h2>"
        if not on:
            b += "<p class=mu>No link saved. Responses are kept only in this admin panel.</p>"
        else:
            b += ("<p><b>" + str(total - pending) + "</b> of <b>" + str(total) + "</b> responses stored at the link. <b" + (" class=full" if pending > 0 else "") + ">"
                  + str(pending) + "</b> pending.</p>")
            if S.lastOk:
                b += "<p class=mu>Last stored: " + h(S.lastOk) + "</p>"
            if S.lastErr:
                b += "<div class=\"msg err\">" + h(S.lastErr) + "</div>"
            b += ("<div class=filters><form method=post action=/admin/storage/test><button class=\"btn sm sec\">Send test message</button></form>"
                  + "<form method=post action=/admin/storage/flush><button class=\"btn sm\">Send pending now</button></form>"
                  + "<form method=post action=/admin/storage/resend onsubmit=\"return confirm('Send ALL responses again? The Google Sheet script skips register numbers it already has.')\"><button class=\"btn sm sec\">Re-send all responses</button></form></div>")
        b += ("</div><div class=card><h2>How to get the link</h2><p class=mu>A Word or Excel file link on its own cannot receive data (those files are protected by login). "
              "The link must be a small <b>web app</b> that adds the rows for you. Easy ways:</p>"
              "<h3>1. Google Sheet (free) - recommended</h3><ol><li>Open a Google Sheet, then <b>Extensions &rarr; Apps Script</b>.</li><li>Delete the sample code, paste the script below, press Save.</li>"
              "<li><b>Deploy &rarr; New deployment &rarr; Web app</b>. Execute as: <b>Me</b>. Who has access: <b>Anyone</b>. Deploy and allow the permissions.</li>"
              "<li>Copy the <b>Web app URL</b> (ends with /exec), paste it above and press Save link, then Send test message.</li></ol>"
              "<p class=mu>The sheet gets a tab <b>All</b>, one tab per department (Dept - CSE) and one tab per topic (Topic - U24CSO12), filled automatically. "
              "Use <b>File &rarr; Download &rarr; Microsoft Excel (.xlsx)</b> if you need an Excel file.</p><details><summary><b>Show the Google Sheet script</b></summary><pre>"
              + h(SCRIPT_SHEET) + "</pre></details>"
              + "<h3>2. Google Doc</h3><p class=mu>Same steps, but open a Google Doc, and use this script (each response is added as one line). Download as Word with File &rarr; Download &rarr; .docx.</p>"
              + "<details><summary><b>Show the Google Doc script</b></summary><pre>" + h(SCRIPT_DOC) + "</pre></details>"
              + "<h3>3. Microsoft Excel / Word online</h3><p class=mu>Create a Power Automate flow with the trigger <b>When an HTTP request is received</b>, then the action <b>Add a row into a table</b> (Excel) "
              "or <b>Create file</b> (Word/OneDrive). Paste the flow's HTTP POST URL above. The message fields are: id, time, name, reg, year, department, subjectCode, subjectName. "
              "Note: the HTTP trigger needs a Power Automate plan that includes it.</p><p class=mu>If someone deletes a response in this panel, the copy at the link is not removed.</p></div>")
        return layout("storage", "Storage Link", q, b)


def sharePage(x, q):
    with S.lock:
        base = baseUrl(x)
        url = base + "/f/" + S.cfg("shareToken")
        title = S.cfg("title")
        locked = S.cfg("shareLock") == "true"
        text = title + " - " + url
        enc = lambda v: urllib.parse.quote(v, safe="")
        b = ("<div class=card><h2>Share this form</h2><p class=mu>Send this link to the students. It opens <b>only the form</b>. "
             "The admin panel always needs the password and is never shared with this link.</p>"
             "<div class=filters><input class=in id=shl readonly value=\"" + h(url) + "\"><button class=btn type=button onclick=\"copyLink('shl',this)\">Copy link</button></div>"
             + "<div class=filters><a class=\"btn sm sec\" target=_blank href=\"" + h(url) + "\">Open form</a>"
             + "<a class=\"btn sm sec\" target=_blank href=\"https://wa.me/?text=" + enc(text) + "\">Share on WhatsApp</a>"
             + "<a class=\"btn sm sec\" href=\"mailto:?subject=" + enc(title)
             + "&amp;body=" + enc(url) + "\">Share by email</a></div></div>")
        b += ("<div class=card><h2>Public address</h2><p class=mu>The link starts with this address. Students must be able to reach it: <b>localhost</b> works only on this computer. "
              "If you run the app on a college PC, use that PC's network address; if it is hosted online, use the website address.</p>"
              + "<form method=post action=/admin/share/base class=filters><input class=in name=url value=\"" + h(S.cfg("baseUrl"))
              + "\" placeholder=\"e.g. http://192.168.1.10:8080  or  https://yourcollege-form.onrender.com\"><button class=btn>Save address</button></form>")
        host = re.sub(r"^https?://", "", base, count=1)
        if S.cfg("baseUrl") == "" and (host.startswith("localhost") or host.startswith("127.")):
            lan = lanUrls(x.local_port())
            if lan:
                b += "<p class=mu>This computer's network address (for students on the same Wi-Fi / LAN):</p><div class=filters>"
                for u in lan:
                    b += "<form method=post action=/admin/share/base><input type=hidden name=url value=\"" + h(u) + "\"><button class=\"btn sm sec\">Use " + h(u) + "</button></form>"
                b += "</div>"
        b += ("</div><div class=card><h2>Link control</h2><form method=post action=/admin/share/lock><label class=chk><input type=checkbox name=lock" + (" checked" if locked else "")
              + "> Open the form only through this share link</label><p class=mu>When ticked, the plain address (without /f/...) shows a \"use the form link\" page and the form data is not served without the link.</p>"
              "<button class=\"btn sm\">Save</button></form><hr style=\"border:0;border-top:1px solid var(--line);margin:18px 0\">"
              "<form method=post action=/admin/share/regen onsubmit=\"return confirm('Generate a new link? The old link will stop working.')\"><button class=\"btn sm dng\">Generate a new link</button>"
              "<span class=mu> The old link stops working. Use this if the link was shared with the wrong people.</span></form></div><script>" + COPY_JS + "</script>")
        return layout("share", "Share Form", q, b)


# ---------------------------------------------------------------- data model + storage
class Dept:
    def __init__(self, id_=0, name=""):
        self.id = id_
        self.name = name


class Subj:
    def __init__(self, id_=0, code="", name=""):
        self.id = id_
        self.code = code
        self.name = name
        self.lim = {}


class Resp:
    def __init__(self):
        self.id = 0
        self.ts = 0
        self.name = ""
        self.reg = ""
        self.year = ""
        self.dept = 0
        self.subj = 0
        self.sent = False


def sync(fn):
    @functools.wraps(fn)
    def w(self, *a, **k):
        with self.lock:
            return fn(self, *a, **k)
    return w


def _esc(s):
    return s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n").replace("\r", "")


def _unesc(s):
    b = []
    i = 0
    while i < len(s):
        c = s[i]
        if c == "\\" and i + 1 < len(s):
            i += 1
            d = s[i]
            b.append("\t" if d == "t" else "\n" if d == "n" else d)
        else:
            b.append(c)
        i += 1
    return "".join(b)


def _norm(s):
    return re.sub(r"[ \t\n\x0b\f\r]+", "", s).upper()


def clean(s, mx):
    if s is None:
        return ""
    s = re.sub(r"[\x00-\x1f\x7f]", " ", s).strip(" ")
    return s[:mx] if len(s) > mx else s


def _hash(salt, pw):
    return hashlib.pbkdf2_hmac("sha256", pw.encode("utf-8"), salt.encode("utf-8"), 60000, 32).hex()


class Store:
    DEF = {
        "title": "Open Elective Willing Form",
        "subtitle": "Academic Year 2026 - 2027 (Even Semester)",
        "college": "Selvam College of Technology",
        "tagline": "An Autonomous Institution | Salem Road (NH 44), Namakkal - 637 003, Tamil Nadu",
        "l_name": "Name",
        "l_reg": "Register No",
        "l_year": "Year of Studying",
        "l_dept": "Department",
        "l_subj": "Select your Willing Open Elective Subject from the below list",
        "btn": "Submit",
        "success": "Your response has been recorded. Thank you!",
        "closedMsg": "This form is currently closed.",
        "open": "true",
    }

    def __init__(self, dir_):
        self.dir = dir_
        self.lock = threading.RLock()
        self.props = {}
        self.depts = []
        self.subjs = []
        self.resps = []
        self.nextId = 1
        self.lastErr = ""
        self.lastOk = ""
        dir_.mkdir(parents=True, exist_ok=True)
        if (dir_ / "config.properties").exists():
            self.load()
        else:
            self.seed()
        if self.props.get("shareToken", "") == "":
            self.props["shareToken"] = self.newToken()
            self.persist()

    @staticmethod
    def newToken():
        return secrets.token_hex(6)

    @sync
    def regenToken(self):
        self.props["shareToken"] = self.newToken()
        self.persist()

    @sync
    def setLock(self, on):
        self.props["shareLock"] = "true" if on else "false"
        self.persist()

    @sync
    def setBase(self, url):
        url = clean(url, 200)
        while url.endswith("/"):
            url = url[:-1]
        if url != "" and not (url.startswith("http://") or url.startswith("https://")):
            return "The address must start with http:// or https://"
        self.props["baseUrl"] = url
        self.persist()
        return None

    @sync
    def cfg(self, k):
        return self.props.get(k, self.DEF.get(k, ""))

    def seed(self):
        pw = os.environ.get("ADMIN_PASSWORD", "admin123")
        self.setPw(pw)
        for d in ["CSE", "CIVIL", "Biotech", "BME", "AIDS", "IT", "ECE", "EEE", "Mech"]:
            self.depts.append(Dept(self.nextId, d))
            self.nextId += 1
        sj = [["U24CSO12", "DIGITAL MARKETING"], ["U24IT011", "INDUSTRIAL INTERNET OF THINGS"], ["U24ADO11", "DATA SCIENCE FUNDAMENTALS"],
              ["U24BMO11", "PHARMACEUTICAL NANOTECHNOLOGY"], ["U24BT014", "FOOD SCIENCE AND NUTRITION"], ["U24EEO16", "BATTERIES AND MANAGEMENT SYSTEM"],
              ["U24ME016", "MAINTENANCE ENGINEERING"], ["U24ECO16", "RADAR TECHNOLOGIES"]]
        for s in sj:
            self.subjs.append(Subj(self.nextId, s[0], s[1]))
            self.nextId += 1
        self.save()

    def setPw(self, pw):
        salt = secrets.token_hex(16)
        self.props["salt"] = salt
        self.props["pw"] = _hash(salt, pw)

    def checkPw(self, pw):
        with self.lock:
            salt = self.props.get("salt", "")
            want = self.props.get("pw", "")
        return hmac.compare_digest(_hash(salt, pw).encode("utf-8"), want.encode("utf-8"))

    @sync
    def changePw(self, cur, n, n2):
        if not self.checkPw(cur):
            return "Current password is wrong."
        if len(n) < 6:
            return "New password must be at least 6 characters."
        if n != n2:
            return "New passwords do not match."
        self.setPw(n)
        self.persist()
        return None

    # ---- file format helpers
    def lines(self, f):
        p = self.dir / f
        out = []
        if p.exists():
            for l in re.split(r"\r\n|\n|\r", p.read_text(encoding="utf-8")):
                if l.strip() != "":
                    out.append(l)
        return out

    def load(self):
        self.props = props_load((self.dir / "config.properties").read_text(encoding="utf-8"))
        for l in self.lines("departments.tsv"):
            p = l.split("\t")
            d = Dept(int(p[0]), _unesc(p[1]))
            self.depts.append(d)
            self.nextId = max(self.nextId, d.id + 1)
        for l in self.lines("subjects.tsv"):
            p = l.split("\t")
            s = Subj(int(p[0]), _unesc(p[1]), _unesc(p[2]))
            if len(p) > 3 and p[3] != "":
                for kv in p[3].split(","):
                    a = kv.split(":")
                    s.lim[int(a[0])] = int(a[1])
            self.subjs.append(s)
            self.nextId = max(self.nextId, s.id + 1)
        for l in self.lines("responses.tsv"):
            p = l.split("\t")
            r = Resp()
            r.id = int(p[0])
            r.ts = int(p[1])
            r.name = _unesc(p[2])
            r.reg = _unesc(p[3])
            r.year = _unesc(p[4])
            r.dept = int(p[5])
            r.subj = int(p[6])
            r.sent = len(p) > 7 and p[7] == "1"
            self.resps.append(r)
            self.nextId = max(self.nextId, r.id + 1)

    def write(self, f, content):
        tmp = self.dir / (f + ".tmp")
        dst = self.dir / f
        tmp.write_bytes(content.encode("utf-8"))
        os.replace(str(tmp), str(dst))

    def save(self):
        self.write("config.properties", props_store(self.props, "Open Elective form settings"))
        b = ""
        for d in self.depts:
            b += str(d.id) + "\t" + _esc(d.name) + "\n"
        self.write("departments.tsv", b)
        b = ""
        for s in self.subjs:
            j = ",".join(str(k) + ":" + str(v) for k, v in s.lim.items())
            b += str(s.id) + "\t" + _esc(s.code) + "\t" + _esc(s.name) + "\t" + j + "\n"
        self.write("subjects.tsv", b)
        b = ""
        for r in self.resps:
            b += (str(r.id) + "\t" + str(r.ts) + "\t" + _esc(r.name) + "\t" + _esc(r.reg) + "\t" + _esc(r.year)
                  + "\t" + str(r.dept) + "\t" + str(r.subj) + "\t" + ("1" if r.sent else "0") + "\n")
        self.write("responses.tsv", b)

    def persist(self):
        self.save()

    # ---- lookups
    def subj(self, id_):
        for s in self.subjs:
            if s.id == id_:
                return s
        return None

    def dept(self, id_):
        for d in self.depts:
            if d.id == id_:
                return d
        return None

    def deptName(self, id_):
        d = self.dept(id_)
        return "?" if d is None else d.name

    def counts(self):
        m = {}
        for r in self.resps:
            k = key(r.subj, r.dept)
            m[k] = m.get(k, 0) + 1
        return m

    # ---- student submit (the limit check and the save happen together under one lock)
    @sync
    def submit(self, name, reg, year, deptId, subjId):
        if self.cfg("open") != "true":
            return self.cfg("closedMsg")
        name = clean(name, 100)
        reg = clean(reg, 40)
        year = clean(year, 30)
        if name == "" or reg == "" or year == "":
            return "Please fill in all the fields."
        d = self.dept(deptId)
        s = self.subj(subjId)
        if d is None:
            return "Please select your department."
        if s is None:
            return "Please select a subject."
        limit = s.lim.get(d.id, 0)
        if limit <= 0:
            return "This subject is not open for the " + d.name + " department."
        for r in self.resps:
            if _norm(r.reg) == _norm(reg):
                return "This register number has already submitted a response."
        used = self.counts().get(key(s.id, d.id), 0)
        if used >= limit:
            return "Sorry, " + s.code + " is already full for the " + d.name + " department. Please choose another subject."
        r = Resp()
        r.id = self.nextId
        self.nextId += 1
        r.ts = now_ms()
        r.name = name
        r.reg = reg
        r.year = year
        r.dept = d.id
        r.subj = s.id
        self.resps.append(r)
        try:
            self.save()
        except OSError:
            self.resps.remove(r)
            return "Could not save your response. Please try again."
        return None

    @sync
    def availJson(self):
        cnt = self.counts()
        b = "{\"open\":" + ("true" if self.cfg("open") == "true" else "false") + ",\"depts\":["
        firstDept = True
        for d in self.depts:
            offered = False
            for s in self.subjs:
                if s.lim.get(d.id, 0) > 0:
                    offered = True
                    break
            if not offered:
                continue   # students only see departments the admin has set limits for
            b += ("" if firstDept else ",") + "{\"id\":" + str(d.id) + ",\"name\":" + js(d.name) + "}"
            firstDept = False
        b += "],\"subjects\":["
        for i, s in enumerate(self.subjs):
            b += ("," if i > 0 else "") + "{\"id\":" + str(s.id) + ",\"code\":" + js(s.code) + ",\"name\":" + js(s.name) + ",\"avail\":{"
            first = True
            for d in self.depts:
                lim = s.lim.get(d.id, 0)
                if lim <= 0:
                    continue
                b += ("" if first else ",") + "\"" + str(d.id) + "\":{\"limit\":" + str(lim) + ",\"left\":" + str(lim - cnt.get(key(s.id, d.id), 0)) + "}"
                first = False
            b += "}}"
        return b + "]}"

    # ---- storage link (Google Sheet / Doc web app, Power Automate, any webhook)
    @sync
    def unsent(self):
        n = 0
        for r in self.resps:
            if not r.sent:
                n += 1
        return n

    @sync
    def saveStore(self, url, secret):
        url = clean(url, 1000)
        secret = clean(secret, 100)
        if url != "" and not (url.startswith("https://") or url.startswith("http://")):
            return "The link must start with https://"
        changed = url != self.cfg("storeUrl")
        self.props["storeUrl"] = url
        self.props["storeSecret"] = secret
        if changed:
            for r in self.resps:
                r.sent = False   # a new link gets every response again
        self.lastErr = ""
        self.persist()
        return None

    @sync
    def markAllUnsent(self):
        for r in self.resps:
            r.sent = False
        self.persist()

    def testStore(self):
        with self.lock:
            url = self.cfg("storeUrl")
            secret = self.cfg("storeSecret")
        if url == "":
            return "No link is saved yet."
        err = post(url, "{\"test\":true,\"secret\":" + js(secret) + "}")
        self.lastErr = "" if err is None else err
        return err

    def payload(self, r):
        s = self.subj(r.subj)
        return ("{\"id\":" + str(r.id) + ",\"time\":" + js(fmt(r.ts)) + ",\"name\":" + js(r.name) + ",\"reg\":" + js(r.reg)
                + ",\"year\":" + js(r.year) + ",\"department\":" + js(self.deptName(r.dept)) + ",\"subjectCode\":" + js("" if s is None else s.code)
                + ",\"subjectName\":" + js("" if s is None else s.name) + ",\"formTitle\":" + js(self.cfg("title")) + ",\"secret\":" + js(self.cfg("storeSecret")) + "}")

    def flush(self):
        """Sends every response that is not stored yet, oldest first. Stops at the first failure and tries again later."""
        while True:
            r = None
            with self.lock:
                url = self.cfg("storeUrl")
                if url == "":
                    return
                for x in self.resps:
                    if not x.sent:
                        r = x
                        break
                if r is None:
                    return
                json_text = self.payload(r)
            err = post(url, json_text)
            with self.lock:
                if url != self.cfg("storeUrl"):
                    continue
                if err is not None:
                    self.lastErr = err
                    return
                r.sent = True
                self.lastErr = ""
                self.lastOk = fmt(now_ms())
                self.persist()

    # ---- admin edits
    @sync
    def delResp(self, id_):
        before = len(self.resps)
        self.resps[:] = [r for r in self.resps if r.id != id_]
        if len(self.resps) != before:
            self.persist()

    @sync
    def saveCfg(self, f):
        for k in self.DEF.keys():
            if k != "open" and k in f:
                v = clean(f[k], 300)
                if v != "":
                    self.props[k] = v
        self.props["open"] = "true" if "open" in f else "false"
        self.persist()

    def dup(self, name, exceptId):
        for d in self.depts:
            if d.id != exceptId and d.name.lower() == name.lower():
                return True
        return False

    @sync
    def addDept(self, name):
        name = clean(name, 40)
        if name == "":
            return "Enter a department name."
        if self.dup(name, -1):
            return "That department already exists."
        d = Dept(self.nextId, name)
        self.nextId += 1
        self.depts.append(d)
        self.persist()
        return None

    @sync
    def saveDepts(self, f):
        for d in self.depts:
            n = clean(f.get("dn_" + str(d.id)), 40)
            if n == "":
                continue
            if self.dup(n, d.id):
                return "Two departments cannot have the same name: " + n
        for d in self.depts:
            n = clean(f.get("dn_" + str(d.id)), 40)
            if n != "":
                d.name = n
        self.persist()
        return None

    @sync
    def delDept(self, id_):
        n = len([r for r in self.resps if r.dept == id_])
        if n > 0:
            return "Cannot delete: " + str(n) + " response(s) belong to this department. Delete or export them first."
        self.depts[:] = [d for d in self.depts if d.id != id_]
        for s in self.subjs:
            s.lim.pop(id_, None)
        self.persist()
        return None

    @sync
    def addSubj(self, code, name, lim):
        code = clean(code, 30)
        name = clean(name, 120)
        if code == "" or name == "":
            return "Enter both a code and a name."
        s = Subj(self.nextId, code, name)
        self.nextId += 1
        if lim > 0:
            for d in self.depts:
                s.lim[d.id] = min(lim, 100000)
        self.subjs.append(s)
        self.persist()
        return None

    @sync
    def saveSubjs(self, f):
        for s in self.subjs:
            c = clean(f.get("code_" + str(s.id)), 30)
            n = clean(f.get("name_" + str(s.id)), 120)
            if c != "":
                s.code = c
            if n != "":
                s.name = n
            for d in self.depts:
                v = num(f.get("lim_" + str(s.id) + "_" + str(d.id), ""))
                if v > 0:
                    s.lim[d.id] = min(v, 100000)
                else:
                    s.lim.pop(d.id, None)
        self.persist()

    @sync
    def delSubj(self, id_):
        n = len([r for r in self.resps if r.subj == id_])
        if n > 0:
            return "Cannot delete: " + str(n) + " response(s) chose this subject. Delete or export them first (or set its limits to empty to hide it)."
        self.subjs[:] = [s for s in self.subjs if s.id != id_]
        self.persist()
        return None


# ---------------------------------------------------------------- front-end
SCRIPT_SHEET = r"""// Google Sheet: Extensions > Apps Script > paste > Deploy > New deployment > Web app (Execute as Me, Anyone)
const SECRET = '';   // same text as "Secret key" in the admin panel, or leave empty
const HEAD = ['Time', 'Name', 'Register No', 'Year', 'Department', 'Subject Code', 'Subject Name'];

function doPost(e) {
  const lock = LockService.getScriptLock();
  lock.waitLock(30000);
  try {
    const d = JSON.parse(e.postData.contents);
    if (SECRET && d.secret !== SECRET) return ContentService.createTextOutput('denied');
    if (d.test) return ContentService.createTextOutput('ok (test)');
    const ss = SpreadsheetApp.getActiveSpreadsheet();
    const all = tab(ss, 'All');
    if (all.createTextFinder(d.reg).matchEntireCell(true).findNext()) return ContentService.createTextOutput('ok (already stored)');
    const row = [d.time, d.name, d.reg, d.year, d.department, d.subjectCode, d.subjectName];
    [all, tab(ss, 'Dept - ' + d.department), tab(ss, 'Topic - ' + d.subjectCode)].forEach(function (s) { s.appendRow(row); });
    return ContentService.createTextOutput('ok');
  } finally {
    lock.releaseLock();
  }
}

function tab(ss, name) {
  name = name.replace(/[^A-Za-z0-9 _-]/g, ' ').substring(0, 99);
  let s = ss.getSheetByName(name);
  if (!s) {
    s = ss.insertSheet(name);
    s.getRange('C:C').setNumberFormat('@');   // keep register numbers as text
    s.appendRow(HEAD);
    s.setFrozenRows(1);
  }
  return s;
}
"""

SCRIPT_DOC = r"""// Google Doc: Extensions > Apps Script > paste > Deploy > New deployment > Web app (Execute as Me, Anyone)
const SECRET = '';   // same text as "Secret key" in the admin panel, or leave empty

function doPost(e) {
  const d = JSON.parse(e.postData.contents);
  if (SECRET && d.secret !== SECRET) return ContentService.createTextOutput('denied');
  if (d.test) return ContentService.createTextOutput('ok (test)');
  DocumentApp.getActiveDocument().getBody().appendParagraph(
    d.time + ' | ' + d.name + ' | ' + d.reg + ' | Year ' + d.year + ' | ' + d.department + ' | ' + d.subjectCode + ' - ' + d.subjectName);
  return ContentService.createTextOutput('ok');
}
"""

CSS = r""":root{--g:#12b76a;--ink:#10241a;--mu:#5b7467;--line:#d6e6dc}
*{box-sizing:border-box}
body{margin:0;font:16px/1.5 system-ui,-apple-system,"Segoe UI",Roboto,sans-serif;color:var(--ink)}
h2{margin:0 0 10px;font-size:22px}
a{color:#0b7a45}
.mu,.mu a{color:var(--mu)}
.card{background:#fff;border:1px solid var(--line);border-radius:16px;padding:22px;margin-bottom:14px;box-shadow:0 6px 24px rgba(16,36,26,.06)}
.in{width:100%;padding:11px 13px;border:1.5px solid var(--line);border-radius:10px;font:inherit;background:#fff;color:var(--ink)}
.in:focus{outline:none;border-color:var(--g);box-shadow:0 0 0 3px rgba(18,183,106,.2)}
.q{display:block;font-weight:700;margin-bottom:8px}
.req{color:#d92d20}
.btn{background:linear-gradient(135deg,#12b76a,#0e9f5b);color:#fff;border:0;border-radius:10px;padding:12px 24px;font:inherit;font-weight:700;cursor:pointer;text-decoration:none;display:inline-block;transition:transform .15s,box-shadow .15s}
.btn:hover{transform:translateY(-2px);box-shadow:0 8px 18px rgba(18,183,106,.35)}
.btn:disabled{opacity:.6;cursor:wait;transform:none}
.btn.sm{padding:7px 14px;font-size:14px}
.btn.dng{background:#d92d20}
.btn.sec{background:#fff;color:var(--ink);border:1.5px solid var(--line)}
.msg{padding:11px 15px;border-radius:10px;background:#e5fbef;border:1px solid #9be0bd;margin-bottom:14px}
.msg.err{background:#fde8e8;border-color:#f1a7a7}
.full{color:#b4121b}
/* student form */
body.pub{background:linear-gradient(160deg,#d3f9e3,#e7f4ff 60%,#f1e9ff);min-height:100vh}
.col{max-width:720px;margin:0 auto;padding:22px 14px 60px}
.brand{text-align:center;margin-bottom:14px}
.brand img{max-width:100%;max-height:120px}
.brand h1{margin:6px 0 2px;font-size:26px;color:#c8102e}
.brand p{margin:0;color:var(--mu);font-size:14px}
.hd{border-top:10px solid var(--g)}
.hd h2{font-size:30px;margin-bottom:4px}
.fld{margin-bottom:20px}
.dgrid{display:grid;grid-template-columns:repeat(auto-fill,minmax(130px,1fr));gap:8px}
.tile{display:flex;gap:10px;align-items:center;border:1.5px solid var(--line);border-radius:12px;padding:11px 13px;cursor:pointer;transition:.15s;background:#fff}
.tile:hover{border-color:var(--g);background:#f3fff8}
.tile:has(input:checked){border-color:var(--g);background:#e5fbef;box-shadow:0 0 0 3px rgba(18,183,106,.18)}
.tile input{accent-color:var(--g);width:18px;height:18px;flex-shrink:0;margin:0}
.tile .t{flex:1}
.tile em{font-style:normal;font-size:12.5px;font-weight:700;border-radius:99px;padding:2px 10px;white-space:nowrap}
.tile em.left{background:#e5fbef;color:#0b7a45}
.tile em.full{background:#fde8e8;color:#b4121b}
.tile.off{opacity:.55;cursor:not-allowed;background:#f1f1f1}
.tile.off:hover{border-color:var(--line);background:#f1f1f1}
#subjs .tile{margin:8px 0}
.hint{color:var(--mu);margin:0}
#err{color:#d92d20;font-weight:600;margin:0 0 12px;min-height:1px}
.ok{text-align:center}.ok .tick{font-size:52px}
[hidden]{display:none!important}
/* admin */
body.adm{background:#f3f7f5}
.top{background:#0f3d28;color:#fff;display:flex;gap:16px;align-items:center;padding:12px 20px;flex-wrap:wrap}
.top nav{display:flex;gap:4px;flex-wrap:wrap;margin-left:auto}
.top a{color:#cfeedd;padding:6px 12px;border-radius:8px;text-decoration:none;font-size:15px}
.top a:hover,.top a.on{background:rgba(255,255,255,.16);color:#fff}
.wrap{max-width:1250px;margin:0 auto;padding:20px 16px 60px}
.login{max-width:380px;margin:12vh auto;padding:0 14px}
.scroll{overflow-x:auto}
table{border-collapse:collapse;width:100%;font-size:14.5px}
th,td{padding:8px 10px;border-bottom:1px solid var(--line);text-align:left;vertical-align:middle}
th{background:#f0f7f3;font-size:12.5px;text-transform:uppercase;letter-spacing:.04em;color:var(--mu);white-space:nowrap}
td small{display:block;font-size:12px;color:var(--mu);margin-top:2px}
.bar{display:flex;justify-content:space-between;align-items:center;gap:10px;flex-wrap:wrap;margin-bottom:10px}
.filters{display:flex;gap:10px;flex-wrap:wrap;margin-bottom:14px}
.filters .in{flex:1;min-width:150px;width:auto}
.grid2{display:grid;grid-template-columns:1fr 1fr;gap:14px}
@media(max-width:700px){.grid2{grid-template-columns:1fr}}
input.num{width:84px!important;min-width:0!important;flex:none!important}
input.code{min-width:120px}input.wide{min-width:240px}
.chk{display:flex;gap:8px;align-items:center;font-weight:600}
.chips{display:flex;flex-wrap:wrap;gap:8px;margin:0 0 12px}
.chip{background:#eef7f2;border:1px solid var(--line);border-radius:99px;padding:3px 12px;font-size:13.5px}
.chip.fl{background:#fde8e8;border-color:#f1a7a7}
pre{background:#10241a;color:#d8ffe9;padding:14px;border-radius:10px;overflow:auto;font-size:13px}
details{margin:8px 0}summary{cursor:pointer}
.adminbar{display:flex;gap:10px;align-items:center;flex-wrap:wrap;background:#0f3d28;color:#fff;padding:8px 14px;font-size:14px}
.adminbar input{flex:1;min-width:200px;padding:6px 10px;border-radius:8px;border:0;font:inherit}
.adminbar a{color:#cfeedd}
.defbtn{position:absolute;left:-9999px;width:1px;height:1px;opacity:0}
.savebar{position:sticky;bottom:0;background:#fff;border-top:1px solid var(--line);padding:12px 0;margin-top:10px;display:flex;gap:14px;align-items:center}
#dirty{color:#b54708;font-weight:700}
"""

PUBLIC = r"""<!DOCTYPE html><html lang=en><head><meta charset=utf-8><meta name=viewport content="width=device-width,initial-scale=1">
<title>@@TITLE@@</title><style>@@CSS@@</style></head><body class=pub>@@BAR@@<div class=col>
<div class=brand><img src=/logo.png alt="" onerror="this.remove()"><h1>@@COLLEGE@@</h1><p>@@TAG@@</p></div>
<div class="card hd"><h2>@@TITLE@@</h2><div class=mu>@@SUB@@</div></div>
<div id=closed class=card hidden><h2>@@CLOSED@@</h2></div>
<div id=done class="card ok" hidden><div class=tick>&#9989;</div><h2 id=donemsg></h2><p><button class="btn sec" onclick="location.reload()">Submit another response</button></p></div>
<form id=f autocomplete=off>
<div id=formwrap>
<div class=card><div class=fld><label class=q for=name>@@LNAME@@ <span class=req>*</span></label><input class=in id=name name=name required maxlength=100 placeholder="Your answer"></div>
<div class=fld><label class=q for=reg>@@LREG@@ <span class=req>*</span></label><input class=in id=reg name=reg required maxlength=40 placeholder="Your answer"></div>
<div class=fld style="margin:0"><label class=q for=year>@@LYEAR@@ <span class=req>*</span></label><input class=in id=year name=year required maxlength=30 placeholder="Your answer"></div></div>
<div class=card><label class=q>@@LDEPT@@ <span class=req>*</span></label><div id=depts class=dgrid><p class=hint>Loading...</p></div></div>
<div class=card><label class=q>@@LSUBJ@@ <span class=req>*</span></label><div id=subjs><p class=hint>Please choose your department first.</p></div></div>
<p id=err role=alert></p>
<p><button class=btn id=go type=submit>@@BTN@@</button></p>
</div></form></div>
<script>
const $=s=>document.querySelector(s);
const TOKEN="@@TOKEN@@";
let data=null,dept=null,sig='';
function esc(s){return String(s).replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));}
async function load(){
  try{const r=await fetch('/api/avail?t='+encodeURIComponent(TOKEN),{cache:'no-store'});data=await r.json();}catch(e){return;}
  if(!data.open){$('#formwrap').hidden=true;$('#closed').hidden=false;return;}
  $('#closed').hidden=true;
  const s=JSON.stringify(data.depts);
  if(s!==sig){sig=s;
    if(!data.depts.some(d=>String(d.id)===dept))dept=null;
    $('#depts').innerHTML=!data.depts.length?'<p class=hint>No electives have been opened yet. Please check back later.</p>':data.depts.map(d=>'<label class=tile><input type=radio name=dept value="'+d.id+'"'+(String(d.id)===dept?' checked':'')+'><span class=t>'+esc(d.name)+'</span></label>').join('');}
  render();
}
function render(){
  const box=$('#subjs');
  const chk=document.querySelector('input[name=dept]:checked');dept=chk?chk.value:null;
  if(!dept){box.innerHTML='<p class=hint>Please select your department in the box above. The subjects open for your department will appear here.</p>';return;}
  const cur=document.querySelector('input[name=subj]:checked');const sel=cur?cur.value:null;
  let html='',n=0;
  data.subjects.forEach(s=>{const a=s.avail[dept];if(!a)return;n++;const full=a.left<=0;
    html+='<label class="tile'+(full?' off':'')+'"><input type=radio name=subj value="'+s.id+'"'+(full?' disabled':'')+(sel===String(s.id)&&!full?' checked':'')+'><span class=t><b>'+esc(s.code)+'</b> - '+esc(s.name)+'</span><em class="'+(full?'full':'left')+'">'+(full?'Full':a.left+' left')+'</em></label>';});
  box.innerHTML=n?html:'<p class=hint>No subjects are open for this department yet.</p>';
}
$('#depts').addEventListener('change',e=>{if(e.target.name==='dept'){dept=e.target.value;render();}});
$('#f').addEventListener('submit',async e=>{
  e.preventDefault();const err=$('#err');err.textContent='';
  const fd=new FormData(e.target);
  const chk=document.querySelector('input[name=dept]:checked');dept=chk?chk.value:null;
  if(!dept){err.textContent='Please select your department.';return;}
  if(!fd.get('subj')){err.textContent='Please select a subject.';return;}
  const btn=$('#go');btn.disabled=true;
  try{
    const r=await fetch('/api/submit?t='+encodeURIComponent(TOKEN),{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},
      body:new URLSearchParams({name:fd.get('name'),reg:fd.get('reg'),year:fd.get('year'),dept:dept,subj:fd.get('subj')})});
    const j=await r.json();
    if(j.ok){$('#formwrap').hidden=true;$('#done').hidden=false;$('#donemsg').textContent=j.msg;window.scrollTo({top:0,behavior:'smooth'});}
    else{err.textContent=j.msg;await load();}
  }catch(x){err.textContent='Network error. Please try again.';}
  btn.disabled=false;
});
load();setInterval(load,8000);
</script></body></html>
"""


# ---------------------------------------------------------------- server
class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    timeout = 120

    def log_message(self, *args):
        pass

    def _go(self):
        x = X(self)
        try:
            n = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            n = 0
        if n > 0:
            x.body = self.rfile.read(min(n, 1 << 20))
            if n > (1 << 20):
                self.close_connection = True
        route(x)

    do_GET = do_POST = do_HEAD = do_PUT = do_DELETE = do_PATCH = do_OPTIONS = _go


class _Base(HTTPServer):
    daemon_threads = True
    request_queue_size = 64

    def process_request(self, request, client_address):
        t = threading.Thread(target=self.process_request_thread, args=(request, client_address))
        t.daemon = True
        t.start()

    def process_request_thread(self, request, client_address):
        try:
            self.finish_request(request, client_address)
        except Exception:
            self.handle_error(request, client_address)
        finally:
            self.shutdown_request(request)

    def server_bind(self):
        socketserver.TCPServer.server_bind(self)
        self.server_name = "localhost"
        self.server_port = self.server_address[1]

    def handle_error(self, request, client_address):
        e = sys.exc_info()[1]
        if not isinstance(e, (BrokenPipeError, ConnectionResetError, ConnectionAbortedError)):
            traceback.print_exc()


class _Server4(_Base):
    pass


class _Server6(_Base):
    address_family = socket.AF_INET6

    def server_bind(self):
        try:
            self.socket.setsockopt(socket.IPPROTO_IPV6, socket.IPV6_V6ONLY, 0)
        except Exception:
            pass
        _Base.server_bind(self)


def make_server(port):
    if socket.has_ipv6:
        try:
            return _Server6(("::", port), Handler)
        except OSError as e:
            if getattr(e, "errno", None) in (98, 10048, 48):   # port already in use
                raise
    return _Server4(("0.0.0.0", port), Handler)


def sender_loop():
    while True:
        try:
            with WAKE:
                WAKE.wait(15)
            S.flush()
        except Exception:
            traceback.print_exc()


def main():
    global S
    S = Store(Path(os.environ.get("DATA_DIR", "data")))
    port = int(os.environ.get("PORT", "8080"))
    srv = make_server(port)
    sender = threading.Thread(target=sender_loop, name="storage-sender", daemon=True)
    sender.start()
    print("Form : http://localhost:" + str(port) + "/")
    print("Admin: http://localhost:" + str(port) + "/admin")
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
