#!/usr/bin/env python3
"""CineFeed proxy: serve streamingunity.day con page.js/page.css iniettati.

L'app Tizen punta a http://<ip-mac>:8099/it . Il proxy riscrive il dominio
del sito verso se stesso, cosi' ogni navigazione resta iniettata.
Il proxy mantiene una sessione autenticata (canelupo99) per conto della TV.
"""
import http.server, socketserver, urllib.request, urllib.error, ssl, gzip, zlib
import os, re, sys, io, json, urllib.parse, http.cookiejar, threading, socket, time, collections

UPSTREAM = "https://streamingunity.day"
UPSTREAM_CDN = "https://cdn.streamingunity.day"
UPSTREAM_VIX = "https://vixcloud.cc"
PORT = int(os.environ.get("CF_PORT", "8099"))
# proxy SOCKS5 opzionale per l'upstream (es. Cloudflare WARP su VPS: warp:1080)
SOCKS_PROXY = os.environ.get("CF_SOCKS5", "").strip()
if SOCKS_PROXY:
    try:
        import socks
        _sh, _sp = SOCKS_PROXY.rsplit(":", 1)
        socks.set_default_proxy(socks.SOCKS5, _sh, int(_sp), rdns=True)
        socket.socket = socks.socksocket
        print("SOCKS5 upstream:", SOCKS_PROXY, flush=True)
    except Exception as e:
        print("SOCKS5 ERR", repr(e), flush=True)
HERE = os.path.dirname(os.path.abspath(__file__))
INJECT_DIR = os.environ.get("CF_INJECT_DIR") or (
    "/Users/savino/cinefeed_inject" if os.path.isdir("/Users/savino/cinefeed_inject")
    else os.path.join(HERE, "inject"))

def read(name):
    try:
        with open(os.path.join(INJECT_DIR, name), "r", encoding="utf-8") as f:
            return f.read()
    except Exception as e:
        print("READERR", name, repr(e), flush=True)
        return ""

PAGE_JS = read("page.js")
PAGE_CSS = read("page.css")
BRIDGE_JS = read("player-bridge.js")
SHIM_JS = read("key-shim.js")
print("DEBUG PAGE_JS=%d PAGE_CSS=%d BRIDGE=%d INJECT=%s" % (len(PAGE_JS),len(PAGE_CSS),len(BRIDGE_JS),INJECT_DIR), flush=True)

# Aggiornamento automatico degli script iniettati da GitHub: ogni push su
# cinefeed/inject/ raggiunge tutte le TV Tizen senza toccare il VPS.
REMOTE_INJECT_BASE = os.environ.get(
    "CF_REMOTE_INJECT",
    "https://raw.githubusercontent.com/Glorius0111/bot-calcio/main/cinefeed/inject"
).strip()
REMOTE_INJECT_TTL = int(os.environ.get("CF_REMOTE_INJECT_TTL", "60") or "60")
_INJECT_LOCK = threading.Lock()

def _valid_inject(name, txt):
    if not txt or len(txt) < 200:
        return False
    if name == "page.js":
        return "WATCHTIME_UPDATE" in txt and "CFAndroid" in txt
    if name == "player-bridge.js":
        return "__cfPlayerBridge" in txt
    if name == "key-shim.js":
        return "__cfKeyShim" in txt
    if name == "page.css":
        return ".cf-" in txt or "cf-" in txt
    return True

def refresh_remote_inject():
    global PAGE_JS, PAGE_CSS, BRIDGE_JS, SHIM_JS
    if not REMOTE_INJECT_BASE:
        return
    files = {
        "page.js": "PAGE_JS",
        "page.css": "PAGE_CSS",
        "player-bridge.js": "BRIDGE_JS",
        "key-shim.js": "SHIM_JS",
    }
    changed = []
    for name, var in files.items():
        try:
            url = REMOTE_INJECT_BASE.rstrip("/") + "/" + name + "?t=" + str(int(time.time()))
            req = urllib.request.Request(url, headers={
                "User-Agent": "CineFeedProxy/1.0",
                "Cache-Control": "no-cache",
            })
            with urllib.request.urlopen(req, timeout=8) as resp:
                txt = resp.read().decode("utf-8", "replace")
            if not _valid_inject(name, txt):
                continue
            with _INJECT_LOCK:
                cur = globals().get(var, "")
                if txt != cur:
                    globals()[var] = txt
                    changed.append(name)
        except Exception:
            # GitHub non raggiungibile: si continua con la copia locale.
            pass
    if changed:
        msg = "REMOTE_INJECT updated: %s (%d/%d/%d/%d)" % (
            ",".join(changed), len(PAGE_JS), len(PAGE_CSS), len(BRIDGE_JS), len(SHIM_JS))
        print(msg, flush=True)
        try:
            logdbg(msg)
        except Exception:
            pass

def _remote_inject_loop():
    while True:
        try:
            refresh_remote_inject()
        except Exception as e:
            print("REMOTE_INJECT_ERR", repr(e), flush=True)
        time.sleep(max(15, REMOTE_INJECT_TTL))

STATIC_CACHE = {}
CACHE_LOCK = threading.Lock()
CACHE_MAX = 400

DBG = collections.deque(maxlen=400)
DBG_KEY = "cf9x"
def logdbg(msg):
    try:
        DBG.append("%s %s" % (time.strftime("%H:%M:%S"), str(msg)[:400]))
    except Exception:
        pass

def _dbg_endpoint(h):
    parsed = urllib.parse.urlparse(h.path)
    qs = urllib.parse.parse_qs(parsed.query)
    if parsed.path == "/__log":
        m = (qs.get("m") or [""])[0]
        logdbg("JS " + m)
        h.send_response(204)
        h.send_header("Content-Length", "0")
        h.send_header("Cache-Control", "no-store")
        h.end_headers()
        return True
    if parsed.path == "/__cf_dbg" and (qs.get("k") or [""])[0] == DBG_KEY:
        body = "\n".join(DBG).encode("utf-8", "replace")
        h.send_response(200)
        h.send_header("Content-Type", "text/plain; charset=utf-8")
        h.send_header("Content-Length", str(len(body)))
        h.send_header("Cache-Control", "no-store")
        h.end_headers()
        h.wfile.write(body)
        return True
    return False

CTX = ssl.create_default_context()
CTX.check_hostname = False
CTX.verify_mode = ssl.CERT_NONE

HOP = {"connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
       "te", "trailers", "transfer-encoding", "upgrade", "content-encoding",
       "content-length", "host"}

LOGIN_USER = "canelupo99"
LOGIN_PASS = "12345678"

_session_lock = threading.Lock()
SESSION_COOKIE_STR = None   # "name=val; name2=val2"
SESSION_SET_COOKIES = []   # list of Set-Cookie strings to inject to TV

class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None

# Il proxy NON deve seguire i redirect internamente: cosi' il browser riceve
# 302/303, salva i nuovi cookie di sessione (login/logout) e poi segue il
# Location. Seguirli con urllib perdeva i Set-Cookie intermedi.
OPENER = urllib.request.build_opener(
    NoRedirect(), urllib.request.HTTPSHandler(context=CTX))

def fix_cookie(c, https_client=True):
    """I cookie del sito hanno SameSite=Lax: dentro l'iframe del TV (terza parte)
    il WebView non li invia. Li trasformiamo in SameSite=None; Secure."""
    if not https_client:
        return c
    c = re.sub(r";\s*SameSite\s*=\s*(Lax|Strict)", "; SameSite=None", c, flags=re.I)
    if not re.search(r";\s*SameSite\s*=", c, flags=re.I):
        c += "; SameSite=None"
    if not re.search(r";\s*Secure(\s*;|$)", c, flags=re.I):
        c += "; Secure"
    return c

def do_login():
    global SESSION_COOKIE_STR, SESSION_SET_COOKIES
    jar = http.cookiejar.CookieJar()
    opener = urllib.request.build_opener(
        urllib.request.HTTPSHandler(context=CTX),
        urllib.request.HTTPCookieProcessor(jar), NoRedirect())
    # 1) csrf cookie
    try:
        req = urllib.request.Request(UPSTREAM + "/sanctum/csrf-cookie",
            headers={"User-Agent": "CineFeed/1.0", "Accept": "application/json"})
        opener.open(req, timeout=30)
    except Exception as e:
        print("LOGIN csrf err:", repr(e), flush=True)
    xsrf = None
    for c in jar:
        if c.name == "XSRF-TOKEN":
            xsrf = urllib.parse.unquote(c.value)
    cookie_str = "; ".join("%s=%s" % (c.name, c.value) for c in jar)
    # 2) POST login
    body = json.dumps({"username": LOGIN_USER, "password": LOGIN_PASS,
                       "remember": True, "recaptcha_token": ""}).encode()
    headers = {
        "User-Agent": "CineFeed/1.0",
        "Content-Type": "application/json",
        "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "X-Inertia": "true",
        "X-Requested-With": "XMLHttpRequest",
        "X-XSRF-TOKEN": xsrf or "",
        "Cookie": cookie_str,
    }
    try:
        req2 = urllib.request.Request(UPSTREAM + "/login", data=body, headers=headers, method="POST")
        r2 = opener.open(req2, timeout=30)
        status = r2.status
    except urllib.error.HTTPError as e:
        status = e.code
        r2 = e
    except Exception as e:
        print("LOGIN post err:", repr(e), flush=True)
        return False
    # cookie jar updated by processor
    SESSION_COOKIE_STR = "; ".join("%s=%s" % (c.name, c.value) for c in jar)
    sc = []
    for c in jar:
        parts = ["%s=%s" % (c.name, c.value), "Path=/"]
        if c.name == "XSRF-TOKEN":
            pass
        else:
            parts.append("HttpOnly")
        parts.append("SameSite=Lax")
        sc.append("; ".join(parts))
    SESSION_SET_COOKIES = sc
    print("LOGIN status=%s cookies=%s" % (status, [c.name for c in jar]), flush=True)
    return True

def client_login(username, password):
    """Login per conto del browser/TV con le credenziali inviate dal form.
    Restituisce (ok, lista_set_cookie). Bypassa eventuali problemi CSRF del TV."""
    try:
        jar = http.cookiejar.CookieJar()
        opener = urllib.request.build_opener(
            urllib.request.HTTPSHandler(context=CTX),
            urllib.request.HTTPCookieProcessor(jar), NoRedirect())
        try:
            opener.open(urllib.request.Request(UPSTREAM + "/sanctum/csrf-cookie",
                headers={"User-Agent": "Mozilla/5.0", "Accept": "application/json"}), timeout=30)
        except Exception:
            pass
        xsrf = None
        for c in jar:
            if c.name == "XSRF-TOKEN":
                xsrf = urllib.parse.unquote(c.value)
        body = json.dumps({"username": username, "password": password,
                           "remember": True, "recaptcha_token": ""}).encode()
        headers = {
            "User-Agent": "Mozilla/5.0",
            "Content-Type": "application/json",
            "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "X-Inertia": "true",
            "X-Requested-With": "XMLHttpRequest",
            "X-XSRF-TOKEN": xsrf or "",
            "Cookie": "; ".join("%s=%s" % (c.name, c.value) for c in jar),
        }
        try:
            r = opener.open(urllib.request.Request(UPSTREAM + "/login", data=body, headers=headers, method="POST"), timeout=30)
            status = r.status
        except urllib.error.HTTPError as e:
            status = e.code
        except Exception as e:
            print("CLIENT_LOGIN err", repr(e), flush=True)
            return False, []
        if status not in (200, 201, 204, 301, 302, 303):
            print("CLIENT_LOGIN status=%s" % status, flush=True)
            return False, []
        # verifica che la sessione sia autenticata
        try:
            vop = urllib.request.build_opener(
                urllib.request.HTTPSHandler(context=CTX),
                urllib.request.HTTPCookieProcessor(jar), NoRedirect())
            r2 = vop.open(urllib.request.Request(UPSTREAM + "/it", headers={
                "User-Agent": "Mozilla/5.0", "Accept-Language": "it-IT,it;q=0.9"}), timeout=30)
            html = r2.read().decode("utf-8", "replace")
        except urllib.error.HTTPError as e:
            html = e.read().decode("utf-8", "replace") if hasattr(e, "read") else ""
        except Exception:
            html = ""
        import html as _htmlmod
        mdp = re.search(r'data-page="([^"]*)"', html)
        dp = _htmlmod.unescape(mdp.group(1)) if mdp else html
        if '"user":{"id"' not in dp:
            print("CLIENT_LOGIN not authenticated", flush=True)
            return False, []
        out = []
        for c in jar:
            if c.name not in ("XSRF-TOKEN", "streamingcommunity_session") and not c.name.startswith("remember_web_"):
                continue
            sc = "%s=%s; Path=/; SameSite=Lax" % (c.name, c.value)
            if c.name != "XSRF-TOKEN":
                sc += "; HttpOnly"
            out.append(sc)
        return True, out
    except Exception as e:
        print("CLIENT_LOGIN exc", repr(e), flush=True)
        return False, []

def ensure_login():
    global SESSION_COOKIE_STR
    if SESSION_COOKIE_STR is None:
        with _session_lock:
            if SESSION_COOKIE_STR is None:
                do_login()

import re as _re
def rewrite(text, host):
    hp = host.split("//")[1]
    esc_host = host.replace("/", "\\/")
    # URL normali (http/https) verso il sito o i suoi sottodomini -> proxy
    text = _re.sub(r'https?://([a-z0-9-]+\.)*streamingunity\.day', host, text)
    # URL in JSON/JS con slash escapati: https:\/\/streamingunity.day
    text = _re.sub(r'https?:\\/\\/([a-z0-9-]+\.)*streamingunity\.day', esc_host, text)
    # eventuali doppi escape
    text = _re.sub(r'https?:\\\\/\\\\/([a-z0-9-]+\.)*streamingunity\.day', host.replace("/", "\\\\/"), text)
    # solo hostname rimasto
    text = _re.sub(r'([a-z0-9-]+\.)*streamingunity\.day', hp, text)
    # vixcloud (normale ed escapato)
    text = text.replace("https://vixcloud.cc/", host + "/vx/")
    text = text.replace("https:\\/\\/vixcloud.cc\\/", esc_host + "\\/vx\\/")
    text = text.replace("https://vixcloud.cc\"", host + '/vx"')
    text = text.replace("https:\\/\\/vixcloud.cc\\\"", esc_host + '\\/vx\\"')
    # block known ad domains -> /blocked
    def _blk(m):
        url = m.group(0)
        try:
            from urllib.parse import urlparse
            h = urlparse(url).hostname or ''
        except Exception:
            return url
        if _re.search(r'(^|\.)((ay[0-9]+)\.com|spbgc\.com|popads\.net|adnxs\.com|doubleclick\.net|popcash\.net|propellerads\.com)$', h, _re.I):
            return host + '/blocked'
        return url
    text = _re.sub(r'https?://[^\s"\'<>)]+', _blk, text)
    # normalizza eventuali URL verso il proxy allo schema con cui lo si
    # raggiunge (http in locale, https dietro Caddy), anche in forma escapata.
    scheme = host.split("://")[0]
    other = "http" if scheme == "https" else "https"
    esc_hp = hp
    for src, dst in (
        (other + "://" + esc_hp, scheme + "://" + esc_hp),
        (other + ":\\/\\/" + esc_hp, scheme + ":\\/\\/" + esc_hp),
        (other + ":\\\\/\\\\/" + esc_hp, scheme + ":\\\\/\\\\/" + esc_hp),
    ):
        text = text.replace(src, dst)
    return text


class Handler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def _log(self, msg):
        import sys; sys.stderr.write(msg+"\n"); sys.stderr.flush()

    def _send_cors(self):
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Methods", "GET,POST,PUT,DELETE,OPTIONS")
        self.send_header("Access-Control-Allow-Headers", "*")
        self.send_header("Access-Control-Allow-Credentials", "true")

    def _proxy(self):
        self._log("REQ %s %s from %s" % (self.command, self.path, self.client_address))
        try:
            if _dbg_endpoint(self):
                return
        except Exception:
            pass
        if self.path == "/blocked" or self.path.startswith("/blocked?") or self.path.startswith("/blocked/"):
            self.send_response(204)
            self.send_header("Content-Length", "0")
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            return
        if self.command == "OPTIONS":
            self.send_response(204)
            self._send_cors()
            self.send_header("Content-Length", "0")
            self.end_headers()
            return

        ensure_login()

        _p = urllib.parse.urlparse(self.path or "/").path or "/"
        _static = any(x in _p for x in ("/images/", "/build/assets/", "/vx/build/", "jwplayer", "/sw.js", ".webp", ".png", ".jpg", ".css", ".js", ".woff"))
        if not _static or self.command != "GET":
            _ck = self.headers.get("Cookie") or ""
            _ckn = ",".join(part.split("=")[0].strip() for part in _ck.split(";") if "=" in part)
            logdbg("REQ %s %s ua=%s ck=[%s]" % (self.command, self.path, (self.headers.get("User-Agent") or "")[:60], _ckn[:140]))

        proto = (self.headers.get("X-Forwarded-Proto") or "http").split(",")[0].strip() or "http"
        host = "%s://%s" % (proto, self.headers.get("Host", "127.0.0.1:%d" % PORT))
        if self.path.startswith("/vxc/"):
            # CDN media (segmenti HLS, chiavi) passati dal proxy: i token
            # di vixcloud sono legati all'IP del VPS/WARP.
            _rest = self.path[5:]
            _chost, _sep, _ctail = _rest.partition("/")
            if _chost and "." in _chost:
                upstream_base = "https://" + _chost
                upstream_path = ("/" + _ctail) if _sep else "/"
            else:
                upstream_base = UPSTREAM
                upstream_path = self.path
        elif self.path.startswith("/vx"):
            upstream_base = UPSTREAM_VIX
            upstream_path = self.path[3:]
            if not upstream_path.startswith("/"):
                upstream_path = "/" + upstream_path
        elif self.path.startswith("/images/"):
            upstream_base = UPSTREAM_CDN
            upstream_path = self.path
        elif self.path.startswith("/jwplayer") or self.path.startswith("/sw.js"):
            upstream_base = UPSTREAM_VIX
            upstream_path = self.path
        elif "/vx/" in (self.headers.get("Referer") or "") or "/vx?" in (self.headers.get("Referer") or ""):
            upstream_base = UPSTREAM_VIX
            upstream_path = self.path
        else:
            upstream_base = UPSTREAM
            upstream_path = self.path
        url = upstream_base + upstream_path
        cache_key = None
        if self.command == "GET" and _static:
            cache_key = (host, upstream_base, upstream_path)
            _hit = None
            with CACHE_LOCK:
                _hit = STATIC_CACHE.get(cache_key)
            if _hit is not None:
                _ctype, _raw = _hit
                _body = _raw
                _enc = None
                if len(_body) > 1024 and "gzip" in (self.headers.get("Accept-Encoding") or "").lower():
                    try:
                        _body = gzip.compress(_body, 5)
                        _enc = "gzip"
                    except Exception:
                        _enc = None
                self.send_response(200)
                self.send_header("Content-Type", _ctype)
                self.send_header("Content-Length", str(len(_body)))
                if _enc:
                    self.send_header("Content-Encoding", _enc)
                self.send_header("Cache-Control", "public, max-age=86400")
                self._send_cors()
                self.end_headers()
                if self.command != "HEAD":
                    self.wfile.write(_body)
                return
        length = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(length) if length else None

        # Login gestito direttamente dal proxy: evita problemi CSRF/cookie del TV.
        if (self.command == "POST" and upstream_base == UPSTREAM and
                re.match(r"^/login(\?|$)", self.path or "")):
            data = None
            try:
                rawbody = (body or b"").decode("utf-8", "replace")
                if "json" in (self.headers.get("Content-Type") or "").lower():
                    data = json.loads(rawbody or "{}")
                else:
                    qs = urllib.parse.parse_qs(rawbody)
                    data = {k: (v[0] if v else "") for k, v in qs.items()}
            except Exception:
                data = None
            if isinstance(data, dict) and data.get("username") and data.get("password"):
                logdbg("LOGIN_POST user=%r ua=%s" % (str(data.get("username"))[:40], (self.headers.get("User-Agent") or "")[:60]))
                ok, cookies = client_login(str(data.get("username")), str(data.get("password")))
                logdbg("LOGIN_RESULT ok=%s cookies=%s" % (ok, [c.split("=")[0] for c in cookies]))
                if ok:
                    is_inertia = (self.headers.get("X-Inertia") or "").lower() == "true"
                    self.send_response(409 if is_inertia else 302)
                    https_client = (self.headers.get("X-Forwarded-Proto") or "").lower().startswith("https")
                    for c in cookies:
                        self.send_header("Set-Cookie", fix_cookie(c, https_client))
                    self.send_header("Set-Cookie", fix_cookie("cf_guest=; Path=/; Max-Age=0; SameSite=Lax", https_client))
                    if is_inertia:
                        self.send_header("X-Inertia-Location", "/it")
                    else:
                        self.send_header("Location", "/it")
                    self.send_header("Content-Length", "0")
                    self.send_header("Cache-Control", "no-store")
                    self.end_headers()
                    return
                else:
                    errbody = json.dumps({"message": "Credenziali non valide",
                                          "errors": {"username": "Credenziali non valide"}}).encode()
                    self.send_response(422)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(errbody)))
                    self.send_header("Cache-Control", "no-store")
                    self.end_headers()
                    self.wfile.write(errbody)
                    return

        headers = {k: v for k, v in self.headers.items() if k.lower() not in HOP}
        headers["Accept-Encoding"] = "gzip, deflate"
        if self.path.startswith("/vxc/"):
            headers.setdefault("Referer", "https://vixcloud.cc/")
        headers["Host"] = upstream_base.split("//")[1]
        in_cookie = self.headers.get("Cookie") or ""
        is_upstream = upstream_base == UPSTREAM
        has_session = "streamingcommunity_session=" in in_cookie
        is_guest = "cf_guest=1" in in_cookie
        def clean_cookie(c):
            parts = [x.strip() for x in c.split(";") if x.strip() and not x.strip().startswith("cf_guest=")]
            return "; ".join(parts)
        seed_session = False
        # sessione: se il TV ha gia' i suoi cookie li usiamo cosi' come sono
        # (login/logout dal TV funzionano); altrimenti seminiamo la sessione
        # automatica del proxy, tranne dopo un logout esplicito.
        if is_upstream:
            # UI sempre in italiano (la TV invia Accept-Language inglese e
            # /login e la home senza prefisso verrebbero renderizzate in inglese).
            headers["Accept-Language"] = "it-IT,it;q=0.9"
            if has_session:
                headers["Cookie"] = in_cookie
            elif is_guest:
                ck = clean_cookie(in_cookie)
                if ck:
                    headers["Cookie"] = ck
                else:
                    headers.pop("Cookie", None)
            elif SESSION_COOKIE_STR:
                headers["Cookie"] = SESSION_COOKIE_STR
                seed_session = True
            if is_guest and "Cookie" in headers:
                headers["Cookie"] = clean_cookie(headers["Cookie"])

        req = urllib.request.Request(url, data=body, headers=headers, method=self.command)
        retried = False
        _transport_try = 0
        while True:
            try:
                resp = OPENER.open(req, timeout=45)
                status = resp.status
                raw = resp.read()
                ctype = resp.headers.get("Content-Type", "")
            except urllib.error.HTTPError as e:
                status = e.code
                raw = e.read()
                ctype = e.headers.get("Content-Type", "text/html")
                resp = e
            except Exception as e:
                _transport_try += 1
                if _transport_try <= 2:
                    time.sleep(0.25 * _transport_try)
                    continue
                logdbg("UPSTREAM_ERR %s %s" % (self.path[:100], repr(e)[:180]))
                self.send_error(502, "upstream: %s" % e)
                return

            # re-login on auth failure (mai se l'utente ha fatto logout)
            if status in (401, 419) and not retried and is_upstream and not is_guest:
                retried = True
                do_login()
                if SESSION_COOKIE_STR:
                    headers["Cookie"] = SESSION_COOKIE_STR
                    seed_session = True
                req = urllib.request.Request(url, data=body, headers=headers, method=self.command)
                continue
            break

        enc = (resp.headers.get("Content-Encoding") or "").lower() if hasattr(resp, "headers") else ""
        if enc == "gzip":
            try: raw = gzip.decompress(raw)
            except Exception: pass
        elif enc == "deflate":
            try: raw = zlib.decompress(raw)
            except Exception: pass

        texty = any(t in (ctype or "") for t in ("text/", "javascript", "json", "xml", "css"))
        is_playlist = (upstream_base == UPSTREAM_VIX and
                       ("/playlist/" in upstream_path or "mpegurl" in (ctype or "").lower() or
                        raw[:7] == b"#EXTM3U"))
        if texty or is_playlist:
            try:
                s = raw.decode("utf-8", "replace")
                s = rewrite(s, host)
                if is_playlist:
                    # chiavi relative (es. URI="/storage/enc.key") -> via proxy vix
                    s = re.sub(r'URI="/(?!vx/)', 'URI="/vx/', s)
                    # CDN segmenti (vix-content.net ecc.) -> /vxc/<host>/...
                    hp = host.split("//")[1]
                    def _cdn(m):
                        hn = m.group(1)
                        if hn == hp:
                            return m.group(0)
                        return host + "/vxc/" + hn + "/"
                    s = re.sub(r'https://([A-Za-z0-9.-]+)/', _cdn, s)
                if "text/html" in (ctype or ""):
                    inject = ""
                    if upstream_base == UPSTREAM_VIX:
                        inject += '<base href="%s/vx/">' % host
                    if PAGE_CSS:
                        inject += "<style>%s</style>" % PAGE_CSS
                    if BRIDGE_JS:
                        inject += "<script>%s</script>" % BRIDGE_JS
                    if SHIM_JS:
                        inject += "<script>%s</script>" % SHIM_JS
                    if PAGE_JS and upstream_base == UPSTREAM:
                        inject += "<script>%s</script>" % PAGE_JS
                    if "</head>" in s and upstream_base == UPSTREAM_VIX:
                        s = s.replace("</head>", inject + "</head>", 1)
                        inject = ""
                    if "</body>" in s:
                        s = s.replace("</body>", inject + "</body>", 1)
                    else:
                        s += inject
                raw = s.encode("utf-8")
            except Exception:
                pass

        if cache_key is not None and status == 200 and len(raw) < 5000000:
            with CACHE_LOCK:
                if len(STATIC_CACHE) > CACHE_MAX:
                    STATIC_CACHE.clear()
                STATIC_CACHE[cache_key] = (ctype or "application/octet-stream", raw)
        if not _static or self.command != "GET":
            logdbg("RESP %s %s %s" % (self.command, self.path, status))
        out_enc = None
        if (texty or is_playlist) and len(raw) > 1024 and "gzip" in (self.headers.get("Accept-Encoding") or "").lower():
            try:
                raw = gzip.compress(raw, 5)
                out_enc = "gzip"
            except Exception:
                out_enc = None
        self.send_response(status)
        for k, v in (resp.headers.items() if hasattr(resp, "headers") else []):
            lk = k.lower()
            if lk in HOP or lk == "set-cookie" or lk == "location":
                continue
            if lk in ("content-security-policy", "content-security-policy-report-only", "x-frame-options"):
                continue
            self.send_header(k, v)
        # rewrite Location to proxy host
        loc = None
        try:
            loc = resp.headers.get("Location")
        except Exception:
            loc = None
        if loc:
            loc = loc.replace(UPSTREAM, host)
            self.send_header("Location", loc)
        # forward upstream set-cookie (domain stripped)
        upstream_cookies = []
        try:
            upstream_cookies = resp.headers.get_all("Set-Cookie") or []
        except Exception:
            upstream_cookies = []
        https_client = (self.headers.get("X-Forwarded-Proto") or "").lower().startswith("https")
        for c in upstream_cookies:
            self.send_header("Set-Cookie", fix_cookie(re.sub(r";\s*domain=[^;]+", "", c, flags=re.I), https_client))
        # seed della sessione automatica solo al primo accesso (o dopo
        # scadenza), mai dopo logout o durante login/logout.
        auth_path = bool(re.search(r"/(login|logout|register)(\?|$|/)", self.path or ""))
        got_session = any("streamingcommunity_session=" in c for c in upstream_cookies)
        if seed_session and not auth_path and is_upstream and not got_session:
            for c in SESSION_SET_COOKIES:
                self.send_header("Set-Cookie", fix_cookie(c, https_client))
        if is_upstream and auth_path and self.command == "POST":
            if re.search(r"/logout(\?|$|/)", self.path or ""):
                self.send_header("Set-Cookie", fix_cookie("cf_guest=1; Path=/; Max-Age=2592000; SameSite=Lax", https_client))
            else:
                # login/register riuscito: togliamo il marker guest
                if got_session or (200 <= status < 400 and any("streamingcommunity_session=" in c for c in upstream_cookies)):
                    self.send_header("Set-Cookie", fix_cookie("cf_guest=; Path=/; Max-Age=0; SameSite=Lax", https_client))
        if out_enc:
            self.send_header("Content-Encoding", out_enc)
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("Cache-Control", "no-store, no-cache, must-revalidate")
        self.send_header("Pragma", "no-cache")
        self._send_cors()
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(raw)

    do_GET = _proxy
    do_POST = _proxy
    do_OPTIONS = _proxy
    do_PUT = _proxy
    do_DELETE = _proxy

    def log_message(self, *a):
        pass

class ThreadingHTTPServer(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True
    allow_reuse_address = True

if __name__ == "__main__":
    # warm up login
    try:
        do_login()
    except Exception as e:
        print("WARMUP ERR", repr(e), flush=True)
    # aggiornamento automatico script iniettati da GitHub
    try:
        threading.Thread(target=_remote_inject_loop, daemon=True).start()
    except Exception as e:
        print("REMOTE_INJECT_THREAD_ERR", repr(e), flush=True)
    httpd = ThreadingHTTPServer(("0.0.0.0", PORT), Handler)
    print("CineFeed proxy on 0.0.0.0:%d" % PORT, flush=True)
    httpd.serve_forever()
