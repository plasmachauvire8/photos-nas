"""Faux DSM minimal (API File Station) pour tester l'appli sur émulateur sans toucher au vrai NAS.

    python tools/fake_dsm.py <dossier_racine> [port]

<dossier_racine> est exposé comme /home dans File Station. Compte : test / test.
Depuis l'émulateur Android : URL locale http://10.0.2.2:<port>
"""
import json
import os
import sys
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from email.parser import BytesParser
from email.policy import default
from urllib.parse import parse_qs, urlparse

ROOT = os.path.abspath(sys.argv[1])
PORT = int(sys.argv[2]) if len(sys.argv) > 2 else 5000
SIDS = set()


def real(path):
    """Chemin File Station (/home/...) -> chemin disque, sans sortir de ROOT."""
    if not path.startswith("/home"):
        return None
    p = os.path.abspath(os.path.join(ROOT, path[len("/home"):].lstrip("/")))
    return p if p == ROOT or p.startswith(ROOT + os.sep) else None


def entry(path):
    p = real(path)
    st = os.stat(p)
    return {
        "isdir": os.path.isdir(p), "name": os.path.basename(path.rstrip("/")) or "home", "path": path,
        "additional": {"size": st.st_size, "time": {"mtime": int(st.st_mtime), "crtime": int(st.st_ctime)}},
    }


def jparam(v):
    """DSM accepte JSON ou texte brut."""
    try:
        return json.loads(v)
    except (ValueError, TypeError):
        return v


class H(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"  # connexions persistantes, comme le nginx de DSM
    def reply(self, obj, code=200):
        body = json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def ok(self, data=None):
        self.reply({"success": True, "data": data or {}})

    def err(self, code):
        self.reply({"success": False, "error": {"code": code}})

    def do_POST(self):
        n = int(self.headers.get("Content-Length", 0))
        raw = self.rfile.read(n)
        ctype = self.headers.get("Content-Type", "")
        if ctype.startswith("multipart/form-data"):
            return self.upload(raw, ctype)
        self.handle_api({k: v[0] for k, v in parse_qs(raw.decode()).items()})

    def upload(self, raw, ctype):
        # SYNO.FileStation.Upload : champs de formulaire puis le fichier ; jamais d'écrasement (erreur 414)
        msg = BytesParser(policy=default).parsebytes(b"Content-Type: " + ctype.encode() + b"\r\n\r\n" + raw)
        form, data, fname = {}, None, None
        for part in msg.iter_parts():
            if part.get_filename():
                fname, data = part.get_filename(), part.get_payload(decode=True)
            else:
                form[part.get_param("name", header="content-disposition")] = part.get_content().strip()
        q = {k: v[0] for k, v in parse_qs(urlparse(self.path).query).items()}
        print("UPLOAD", form, fname, len(data or b""), flush=True)
        if q.get("_sid") not in SIDS:
            return self.err(119)
        dest = real(form.get("path", ""))
        if not dest or not fname:
            return self.err(401)
        os.makedirs(dest, exist_ok=True)
        target = os.path.join(dest, fname)
        if os.path.exists(target):
            return self.err(414)
        with open(target, "wb") as f:
            f.write(data)
        if form.get("mtime"):
            t = int(form["mtime"]) / 1000
            os.utime(target, (t, t))
        self.ok()

    def do_GET(self):
        self.handle_api({k: v[0] for k, v in parse_qs(urlparse(self.path).query).items()})

    def do_HEAD(self):
        self.send_response(200); self.send_header("Content-Length", "0"); self.end_headers()

    def handle_api(self, q):
        api, method = q.get("api"), q.get("method")
        print(api, method, {k: v for k, v in q.items() if k not in ("passwd", "_sid")}, flush=True)
        if api == "SYNO.API.Auth":
            if q.get("account") == "test" and q.get("passwd") == "test":
                sid = uuid.uuid4().hex
                SIDS.add(sid)
                return self.ok({"sid": sid, "did": "device-token"})
            return self.err(400)
        if q.get("_sid") not in SIDS:
            return self.err(119)
        if api == "SYNO.FileStation.List" and method == "list_share":
            return self.ok({"shares": [{"isdir": True, "name": "home", "path": "/home"}], "total": 1})
        if api == "SYNO.FileStation.List" and method == "list":
            folder = jparam(q["folder_path"])
            p = real(folder)
            if not p or not os.path.isdir(p):
                return self.err(408)
            names = sorted(os.listdir(p))
            off, lim = int(q.get("offset", 0)), int(q.get("limit", 1000))
            files = [entry(folder.rstrip("/") + "/" + n) for n in names[off:off + lim]]
            return self.ok({"files": files, "offset": off, "total": len(names)})
        if api == "SYNO.FileStation.List" and method == "getinfo":
            paths = jparam(q["path"])
            paths = paths if isinstance(paths, list) else [paths]
            out = [entry(x) if real(x) and os.path.exists(real(x)) else {"code": 408, "path": x} for x in paths]
            return self.ok({"files": out})
        if api == "SYNO.FileStation.CreateFolder" and method == "create":
            # force_parent=true : crée les parents, aucune erreur si le dossier existe
            # comme DSM : un `name=10` brut est lu comme un nombre → 400 ; en JSON (["10"]) c'est un texte
            folder, name = jparam(q["folder_path"]), jparam(q["name"])
            folder, name = (v[0] if isinstance(v, list) and v else v for v in (folder, name))
            if not isinstance(folder, str) or not isinstance(name, str):
                return self.err(400)
            path = folder.rstrip("/") + "/" + name
            p = real(path)
            if not p:
                return self.err(1100)
            os.makedirs(p, exist_ok=True)
            return self.ok({"folders": [entry(path)]})
        if api in ("SYNO.FileStation.Thumb", "SYNO.FileStation.Download"):
            p = real(jparam(q["path"]))
            if not p or not os.path.isfile(p):
                return self.err(408)
            data = open(p, "rb").read()
            ctype = "video/mp4" if p.lower().endswith(".mp4") else "image/jpeg"
            rng = self.headers.get("Range")
            if rng and rng.startswith("bytes="):
                a, _, b = rng[6:].partition("-")
                a = int(a); b = min(int(b) if b else len(data) - 1, len(data) - 1)
                self.send_response(206)
                self.send_header("Content-Range", f"bytes {a}-{b}/{len(data)}")
                data = data[a:b + 1]
            else:
                self.send_response(200)
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
            return
        self.err(103)


print(f"Faux DSM sur :{PORT}, /home = {ROOT}", flush=True)
ThreadingHTTPServer(("127.0.0.1", PORT), H).serve_forever()
