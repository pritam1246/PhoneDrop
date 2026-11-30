#!/usr/bin/env python3
"""PhoneDrop — share files, links and text between your Mac and an Android phone
over your home Wi-Fi. No installs needed: Python 3 (built into macOS dev tools)
on the Mac, any browser on the phone.

Run:  python3 server.py
"""
import http.server
import json
import mimetypes
import os
import secrets
import socket
import subprocess
import threading
import time
import urllib.parse
from http.cookies import SimpleCookie

PORT = int(os.environ.get("PHONEDROP_PORT", "8765"))
BASE = os.path.dirname(os.path.abspath(__file__))
DATA = os.path.join(BASE, "data")
SHARED = os.path.join(DATA, "from-mac")          # files the Mac offers to the phone
INBOX = os.path.expanduser("~/Downloads/PhoneDrop")  # files the phone sends to the Mac
FEED_FILE = os.path.join(DATA, "feed.json")
TOKEN_FILE = os.path.join(DATA, "token")
MAX_ITEMS = 300

os.makedirs(SHARED, exist_ok=True)
os.makedirs(INBOX, exist_ok=True)

if os.path.exists(TOKEN_FILE):
    TOKEN = open(TOKEN_FILE).read().strip()
else:
    TOKEN = secrets.token_urlsafe(12)
    with open(TOKEN_FILE, "w") as f:
        f.write(TOKEN)
    os.chmod(TOKEN_FILE, 0o600)

PAIR = {"code": "%06d" % secrets.randbelow(10**6), "fails": 0}
QR_JS = r"""
ObjC.import('CoreImage'); ObjC.import('AppKit');
function run(argv){
  const data = $(argv[0]).dataUsingEncoding($.NSUTF8StringEncoding);
  const f = $.CIFilter.filterWithName('CIQRCodeGenerator');
  f.setValueForKey(data, 'inputMessage'); f.setValueForKey($('M'), 'inputCorrectionLevel');
  const rep = $.NSBitmapImageRep.alloc.initWithCIImage(f.outputImage);
  rep.representationUsingTypeProperties($.NSBitmapImageFileTypePNG, $({})).writeToFileAtomically(argv[1], true);
}
"""


def new_pair_code():
    PAIR["code"] = "%06d" % secrets.randbelow(10**6)
    PAIR["fails"] = 0


def qr_png(text):
    """Make a QR code with macOS's built-in CoreImage — works with no internet."""
    path = os.path.join(DATA, "qr-%s.png" % abs(hash(text)))
    if not os.path.exists(path):
        subprocess.run(["osascript", "-l", "JavaScript", "-e", QR_JS, text, path],
                       capture_output=True, timeout=10)
    return open(path, "rb").read() if os.path.exists(path) else None


def advertise():
    """Announce PhoneDrop with Bonjour so the phone app finds this Mac on any network."""
    name = "PhoneDrop on " + (socket.gethostname().split(".")[0] or "Mac")
    return subprocess.Popen(["dns-sd", "-R", name, "_phonedrop._tcp", "local", str(PORT)],
                            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


lock = threading.Lock()
state = {"version": 1, "next_id": 1, "items": []}
if os.path.exists(FEED_FILE):
    try:
        state.update(json.load(open(FEED_FILE)))
    except Exception:
        pass


def save():
    tmp = FEED_FILE + ".tmp"
    with open(tmp, "w") as f:
        json.dump(state, f)
    os.replace(tmp, FEED_FILE)


def add_item(item):
    with lock:
        item["id"] = state["next_id"]
        item["time"] = time.time()
        state["next_id"] += 1
        state["items"].append(item)
        while len(state["items"]) > MAX_ITEMS:
            old = state["items"].pop(0)
            drop_file(old)
        state["version"] += 1
        save()
    return item


def drop_file(item):
    # Only delete copies we own (Mac-offered files), never the user's Downloads.
    if item.get("type") == "file" and item.get("from") == "mac":
        try:
            os.remove(item["path"])
        except OSError:
            pass


def lan_ip():
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("10.255.255.255", 1))  # no packet is sent; just picks the LAN interface
        return s.getsockname()[0]
    except OSError:
        return "127.0.0.1"
    finally:
        s.close()


def notify(title, text):
    script = 'on run argv\ndisplay notification (item 2 of argv) with title (item 1 of argv)\nend run'
    subprocess.Popen(["osascript", "-e", script, title, text[:200]],
                     stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def copy_to_mac_clipboard(text):
    subprocess.run(["pbcopy"], input=text.encode("utf-8"))


def unique_path(folder, name):
    name = os.path.basename(name).strip().replace("\x00", "") or "file"
    if name.startswith("."):
        name = "_" + name
    root, ext = os.path.splitext(name)
    path, n = os.path.join(folder, name), 1
    while os.path.exists(path):
        path = os.path.join(folder, f"{root} ({n}){ext}")
        n += 1
    return path


class Handler(http.server.BaseHTTPRequestHandler):
    server_version = "PhoneDrop/1.0"

    def log_message(self, fmt, *args):
        pass

    # ---------- helpers ----------
    @property
    def is_mac(self):
        return self.client_address[0] in ("127.0.0.1", "::1", "::ffff:127.0.0.1")

    @property
    def url(self):
        return urllib.parse.urlparse(self.path)

    def authed(self):
        if self.is_mac:
            return True
        q = urllib.parse.parse_qs(self.url.query)
        if secrets.compare_digest(self.headers.get("X-PhoneDrop-Token", ""), TOKEN):
            return True
        if secrets.compare_digest(q.get("t", [""])[0], TOKEN):
            return True
        c = SimpleCookie(self.headers.get("Cookie", ""))
        return "pd" in c and secrets.compare_digest(c["pd"].value, TOKEN)

    def send_json(self, obj, code=200):
        body = json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def read_body(self, limit=1_000_000):
        n = int(self.headers.get("Content-Length") or 0)
        return self.rfile.read(min(n, limit))

    def find(self, item_id):
        with lock:
            return next((i for i in state["items"] if i["id"] == item_id), None)

    def deny(self):
        self.send_response(403)
        self.send_header("Content-Type", "text/html")
        self.end_headers()
        self.wfile.write(b"<h2>Scan the QR code shown on your Mac to connect.</h2>")

    # ---------- routes ----------
    def do_GET(self):
        if self.url.path == "/api/ping":  # lets the app check it found PhoneDrop
            return self.send_json({"app": "phonedrop", "paired": self.authed(),
                                  "name": socket.gethostname().split(".")[0]})
        if not self.authed():
            return self.deny()
        p = self.url.path
        if p == "/":
            body = open(os.path.join(BASE, "index.html"), "rb").read()
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            if not self.is_mac:
                self.send_header("Set-Cookie", f"pd={TOKEN}; Path=/; Max-Age=31536000; SameSite=Lax; HttpOnly")
            self.end_headers()
            self.wfile.write(body)
        elif p == "/api/info":
            self.send_json({
                "me": "mac" if self.is_mac else "phone",
                "phone_url": f"http://{lan_ip()}:{PORT}/?t={TOKEN}" if self.is_mac else None,
                "inbox": INBOX if self.is_mac else None,
                "pair_code": PAIR["code"] if self.is_mac else None,
            })
        elif p == "/api/qr.png" and self.is_mac:
            png = qr_png(f"http://{lan_ip()}:{PORT}/?t={TOKEN}")
            if not png:
                return self.send_json({"error": "qr failed"}, 500)
            self.send_response(200)
            self.send_header("Content-Type", "image/png")
            self.send_header("Content-Length", str(len(png)))
            self.end_headers()
            self.wfile.write(png)
        elif p == "/api/feed":
            v = int((urllib.parse.parse_qs(self.url.query).get("v") or ["0"])[0])
            with lock:
                if v == state["version"]:
                    return self.send_json({"version": v})
                items = [{k: x[k] for k in x if k != "path"} for x in state["items"]]
                return self.send_json({"version": state["version"], "items": items})
        elif p.startswith("/api/file/"):
            item = self.find(int(p.rsplit("/", 1)[1]))
            if not item or item.get("type") != "file" or not os.path.exists(item["path"]):
                return self.send_json({"error": "not found"}, 404)
            size = os.path.getsize(item["path"])
            ctype = mimetypes.guess_type(item["name"])[0] or "application/octet-stream"
            self.send_response(200)
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Length", str(size))
            ascii_name = item["name"].encode("ascii", "replace").decode().replace('"', "_").replace("?", "_")
            self.send_header("Content-Disposition", f'attachment; filename="{ascii_name}"; '
                             "filename*=UTF-8''" + urllib.parse.quote(item["name"]))
            self.end_headers()
            with open(item["path"], "rb") as f:
                while chunk := f.read(1 << 20):
                    self.wfile.write(chunk)
        else:
            self.send_json({"error": "not found"}, 404)

    def do_POST(self):
        if self.url.path == "/api/pair":  # phone app trades the 6-digit code for the key
            code = str(json.loads(self.read_body() or b"{}").get("code", "")).strip()
            with lock:
                ok = PAIR["fails"] < 5 and secrets.compare_digest(code, PAIR["code"])
                if ok:
                    new_pair_code()
                else:
                    PAIR["fails"] += 1
                    if PAIR["fails"] >= 5:
                        new_pair_code()  # too many wrong guesses: issue a fresh code
            if ok:
                notify("PhoneDrop", "A phone was paired")
                return self.send_json({"token": TOKEN, "name": socket.gethostname().split(".")[0]})
            return self.send_json({"error": "wrong code"}, 403)
        if not self.authed():
            return self.deny()
        p = self.url.path
        sender = "mac" if self.is_mac else "phone"
        if p == "/api/text":
            data = json.loads(self.read_body() or b"{}")
            text = data.get("text", "")
            if data.get("mac_clipboard") and self.is_mac:
                text = subprocess.run(["pbpaste"], capture_output=True).stdout.decode("utf-8", "replace")
            text = text.strip()
            if not text:
                return self.send_json({"error": "empty"}, 400)
            item = add_item({"type": "text", "from": sender, "text": text[:100_000]})
            if sender == "phone":
                copy_to_mac_clipboard(item["text"])
                notify("From phone — copied to clipboard", item["text"])
            return self.send_json(item)
        if p.startswith("/api/delete/"):
            item = self.find(int(p.rsplit("/", 1)[1]))
            if item:
                with lock:
                    state["items"].remove(item)
                    state["version"] += 1
                    save()
                drop_file(item)
            return self.send_json({"ok": True})
        if p == "/api/clear":
            with lock:
                for it in state["items"]:
                    drop_file(it)
                state["items"] = []
                state["version"] += 1
                save()
            return self.send_json({"ok": True})
        if self.is_mac and p.startswith("/api/reveal/"):
            item = self.find(int(p.rsplit("/", 1)[1]))
            if item and item.get("type") == "file":
                subprocess.Popen(["open", "-R", item["path"]])
            return self.send_json({"ok": True})
        if self.is_mac and p.startswith("/api/copy/"):
            item = self.find(int(p.rsplit("/", 1)[1]))
            if item and item.get("type") == "text":
                copy_to_mac_clipboard(item["text"])
            return self.send_json({"ok": True})
        self.send_json({"error": "not found"}, 404)

    def do_PUT(self):
        """Raw-body upload: PUT /api/upload?name=<filename>"""
        if not self.authed():
            return self.deny()
        if self.url.path != "/api/upload":
            return self.send_json({"error": "not found"}, 404)
        name = (urllib.parse.parse_qs(self.url.query).get("name") or ["file"])[0]
        sender = "mac" if self.is_mac else "phone"
        path = unique_path(SHARED if sender == "mac" else INBOX, name)
        remaining = int(self.headers.get("Content-Length") or 0)
        with open(path + ".part", "wb") as f:
            while remaining > 0:
                chunk = self.rfile.read(min(remaining, 1 << 20))
                if not chunk:
                    break
                f.write(chunk)
                remaining -= len(chunk)
        if remaining > 0:
            os.remove(path + ".part")
            return self.send_json({"error": "upload interrupted"}, 400)
        os.replace(path + ".part", path)
        item = add_item({"type": "file", "from": sender, "name": os.path.basename(path),
                         "size": os.path.getsize(path), "path": path})
        if sender == "phone":
            notify("File from phone", f"{item['name']} saved to Downloads/PhoneDrop")
        self.send_json({k: item[k] for k in item if k != "path"})


class Server(http.server.ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def handle_error(self, request, client_address):
        import sys
        if isinstance(sys.exc_info()[1], (ConnectionError, TimeoutError)):
            return  # a device dropped the connection mid-request — normal on Wi-Fi
        super().handle_error(request, client_address)


if __name__ == "__main__":
    srv = Server(("0.0.0.0", PORT), Handler)
    bonjour = advertise()
    print(f"PhoneDrop running.\n  On this Mac: http://localhost:{PORT}")
    print(f"  On your phone: http://{lan_ip()}:{PORT}/?t={TOKEN}  (or scan the QR code on the Mac page)")
    print("Press Ctrl+C to stop.")
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        bonjour.terminate()
