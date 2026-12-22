"""Description des photos par IA : file d'analyse et index de recherche.

    appli (sélection) → POST /api/vision/photos (JPEG réduit ~1024 px) → file SQLite + image sur disque
      → worker GPU (tools/vision_worker.py, Ollama) : /api/vision/worker/claim puis /result
      → description, catégorie, mots-clés, texte lu → index FTS5 ; l'image est supprimée dès l'analyse finie
      → l'appli récupère les résultats (/api/vision/results?since=) et cherche hors ligne dans sa copie.

Identité d'une photo : « nom en minuscules|taille en octets », la même clé que l'appli utilise pour reconnaître une
photo du téléphone sur le NAS (une photo analysée depuis le téléphone garde sa description une fois sur le NAS).

Environnement : VISION_FOLDER (base + images en attente), VISION_WORKER_KEY (clé du worker, distincte de celle de
l'appli : la clé de l'APK ne permet pas d'écrire des résultats, ni de lire les images des autres).
"""
import base64
import json
import os
import sqlite3
import threading
import time
import unicodedata
from pathlib import Path
from typing import List, Optional

from fastapi import APIRouter, HTTPException, Query, Request
from pydantic import BaseModel, Field

VISION_FOLDER = Path(os.getenv("VISION_FOLDER", "./vision"))

MAX_IMAGE_BYTES = 1_500_000   # JPEG ~1024-1280 px : 150-500 Ko en pratique
MAX_PENDING = 3000            # images en attente sur le serveur (~1 Go au pire) ; au-delà : 429, l'appli réessaie
MAX_ATTEMPTS = 3              # essais du worker avant de marquer « erreur »
LEASE_S = 600                 # une photo prise par un worker qui ne répond pas repart en file après 10 min
CATEGORIES = [
    "personnes", "animaux", "paysage", "ville", "nourriture", "intérieur", "événement",
    "véhicule", "document", "capture d'écran", "objet", "autre",
]

router = APIRouter(prefix="/api/vision")
_lock = threading.Lock()
_db: Optional[sqlite3.Connection] = None


def emit(event: str, **fields):
    """Événement de la file vers le journal (fichiers NDJSON) ; branché par main.py, inactif sinon."""


def _emit(event: str, **fields):
    try:
        emit(event, **fields)
    except Exception:
        pass  # un journal en panne ne bloque jamais l'analyse

# états d'une photo
PENDING, RUNNING, DONE, ERROR = "pending", "running", "done", "error"


def db() -> sqlite3.Connection:
    global _db
    if _db is None:
        (VISION_FOLDER / "images").mkdir(parents=True, exist_ok=True)
        c = sqlite3.connect(VISION_FOLDER / "vision.db", check_same_thread=False, isolation_level=None)
        c.row_factory = sqlite3.Row
        c.executescript("""
            PRAGMA journal_mode = WAL;
            CREATE TABLE IF NOT EXISTS photo (
                key TEXT PRIMARY KEY,           -- nom en minuscules|taille
                name TEXT NOT NULL,
                state TEXT NOT NULL,
                attempts INTEGER NOT NULL DEFAULT 0,
                lease_until INTEGER NOT NULL DEFAULT 0,
                queued_at INTEGER NOT NULL,
                seq INTEGER NOT NULL,           -- ordre des changements, pour la synchro de l'appli
                description TEXT, categorie TEXT, tags TEXT, texte TEXT, model TEXT, error TEXT,
                done_at INTEGER
            );
            CREATE INDEX IF NOT EXISTS photo_state ON photo(state, queued_at);
            CREATE INDEX IF NOT EXISTS photo_seq ON photo(seq);
            -- recherche sans accents ni casse ; contenu tenu à jour à la main (une ligne par photo analysée)
            CREATE VIRTUAL TABLE IF NOT EXISTS photo_fts USING fts5(
                key UNINDEXED, description, categorie, tags, texte, tokenize = 'unicode61 remove_diacritics 2'
            );
        """)
        _db = c
    return _db


def image_path(key: str) -> Path:
    # nom de fichier sûr, dérivé de la clé (qui contient « | » et des caractères arbitraires)
    return VISION_FOLDER / "images" / (base64.urlsafe_b64encode(key.encode()).decode().rstrip("=")[:200] + ".jpg")


def next_seq(c: sqlite3.Connection) -> int:
    return (c.execute("SELECT COALESCE(MAX(seq), 0) FROM photo").fetchone()[0]) + 1


def row_out(r: sqlite3.Row) -> dict:
    return {
        "key": r["key"], "state": r["state"], "seq": r["seq"],
        "description": r["description"], "categorie": r["categorie"],
        "tags": json.loads(r["tags"]) if r["tags"] else [], "texte": r["texte"], "error": r["error"],
    }


# ------------------------------------------------------------------ appli

@router.post("/photos")
async def submit(
    request: Request,
    key: str = Query(max_length=300),
    name: str = Query(max_length=255),
    force: bool = False,
):
    """Met une photo en file. Déjà analysée (et pas [force]) : rien à faire, le résultat est renvoyé."""
    data = await request.body()
    if not data or len(data) > MAX_IMAGE_BYTES:
        raise HTTPException(413 if data else 400, "Image absente ou trop lourde")
    if not data.startswith(b"\xff\xd8"):
        raise HTTPException(415, "JPEG attendu")
    with _lock:
        c = db()
        old = c.execute("SELECT * FROM photo WHERE key = ?", (key,)).fetchone()
        if old is not None and old["state"] == DONE and not force:
            return row_out(old)
        if old is None or old["state"] not in (PENDING, RUNNING):
            pending = c.execute("SELECT COUNT(*) FROM photo WHERE state IN (?, ?)", (PENDING, RUNNING)).fetchone()[0]
            if pending >= MAX_PENDING:
                raise HTTPException(429, "File d'analyse pleine, réessayer plus tard")
        image_path(key).write_bytes(data)
        seq = next_seq(c)
        c.execute(
            """INSERT INTO photo (key, name, state, attempts, lease_until, queued_at, seq) VALUES (?, ?, ?, 0, 0, ?, ?)
               ON CONFLICT(key) DO UPDATE SET name = excluded.name, state = excluded.state, attempts = 0,
                 lease_until = 0, queued_at = excluded.queued_at, seq = excluded.seq, error = NULL""",
            (key, name, PENDING, int(time.time()), seq),
        )
        pending = c.execute("SELECT COUNT(*) FROM photo WHERE state IN (?, ?)", (PENDING, RUNNING)).fetchone()[0]
        _emit("vision_queued", name=name, bytes=len(data), force=force, again=old is not None, pending=pending)
        return row_out(c.execute("SELECT * FROM photo WHERE key = ?", (key,)).fetchone())


@router.get("/results")
def results(since: int = 0, limit: int = Query(default=500, le=2000)):
    """Changements après [since] (seq), dans l'ordre : l'appli rappelle avec le dernier seq tant qu'il en reste."""
    with _lock:  # une seule connexion partagée : lectures aussi sous verrou
        rows = db().execute("SELECT * FROM photo WHERE seq > ? ORDER BY seq LIMIT ?", (since, limit)).fetchall()
    return {"items": [row_out(r) for r in rows], "more": len(rows) == limit}


@router.get("/status")
def status():
    with _lock:
        c = db()
        counts = {r[0]: r[1] for r in c.execute("SELECT state, COUNT(*) FROM photo GROUP BY state")}
        last = c.execute("SELECT MAX(done_at) FROM photo").fetchone()[0]
    return {s: counts.get(s, 0) for s in (PENDING, RUNNING, DONE, ERROR)} | {"last_done_at": last}


def fts_query(q: str) -> str:
    """Mots de l'utilisateur → requête FTS5 : chaque mot doit apparaître (préfixe), sans syntaxe FTS injectable."""
    words = []
    for w in unicodedata.normalize("NFC", q).split():
        w = "".join(ch for ch in w if ch.isalnum())
        if w:
            words.append(f'"{w}"*')
    return " AND ".join(words)


@router.get("/search")
def search(q: str = Query(min_length=1, max_length=200), limit: int = Query(default=200, le=1000)):
    match = fts_query(q)
    if not match:
        return {"items": []}
    with _lock:
        rows = db().execute(
            "SELECT p.* FROM photo_fts f JOIN photo p ON p.key = f.key WHERE photo_fts MATCH ? ORDER BY rank LIMIT ?",
            (match, limit),
        ).fetchall()
    return {"items": [row_out(r) for r in rows]}


# ------------------------------------------------------------------ worker (clé VISION_WORKER_KEY)

class Claim(BaseModel):
    n: int = Field(default=1, ge=1, le=16)
    worker: str = Field(default="", max_length=64)


@router.post("/worker/claim")
def claim(body: Claim):
    """Réserve jusqu'à n photos (en attente, ou prises par un worker disparu) et renvoie leurs images."""
    now = int(time.time())
    out = []
    with _lock:
        c = db()
        rows = c.execute(
            """SELECT key, name FROM photo
               WHERE (state = ? OR (state = ? AND lease_until < ?)) ORDER BY queued_at, key LIMIT ?""",
            (PENDING, RUNNING, now, body.n),
        ).fetchall()
        for r in rows:
            p = image_path(r["key"])
            if not p.exists():  # image perdue (disque nettoyé à la main) : rien à analyser
                c.execute("UPDATE photo SET state = ?, error = ?, seq = ? WHERE key = ?",
                          (ERROR, "image absente du serveur", next_seq(c), r["key"]))
                continue
            c.execute("UPDATE photo SET state = ?, lease_until = ?, attempts = attempts + 1 WHERE key = ?",
                      (RUNNING, now + LEASE_S, r["key"]))
            _emit("vision_claimed", name=r["name"], worker=body.worker)
            out.append({"key": r["key"], "name": r["name"], "image": base64.b64encode(p.read_bytes()).decode()})
    return {"items": out}


class Result(BaseModel):
    key: str = Field(max_length=300)
    description: str = Field(default="", max_length=2000)
    categorie: str = Field(default="", max_length=40)
    tags: List[str] = Field(default_factory=list, max_length=30)
    texte: str = Field(default="", max_length=2000)
    model: str = Field(default="", max_length=100)
    error: Optional[str] = Field(default=None, max_length=1000)
    duration_ms: int = Field(default=0, ge=0)  # temps d'analyse côté worker
    worker: str = Field(default="", max_length=64)


@router.post("/worker/result")
def result(r: Result):
    with _lock:
        c = db()
        row = c.execute("SELECT * FROM photo WHERE key = ?", (r.key,)).fetchone()
        if row is None or row["state"] != RUNNING:
            return {"ok": False, "reason": "photo non réservée"}  # remise en file entre-temps (nouvel envoi, bail expiré)
        if r.error:
            final = row["attempts"] >= MAX_ATTEMPTS
            c.execute("UPDATE photo SET state = ?, error = ?, lease_until = 0, seq = ? WHERE key = ?",
                      (ERROR if final else PENDING, r.error, next_seq(c), r.key))
            if final:
                image_path(r.key).unlink(missing_ok=True)
            _emit("vision_failed", name=row["name"], error=r.error, attempts=row["attempts"], final=final,
                  model=r.model, worker=r.worker, duration_ms=r.duration_ms)
            return {"ok": True, "state": ERROR if final else PENDING}
        cat = r.categorie if r.categorie in CATEGORIES else "autre"
        # mots-clés : minuscules, sans doublons, ordre gardé
        tags = list(dict.fromkeys(t.strip().lower() for t in r.tags if t.strip()))[:20]
        c.execute(
            """UPDATE photo SET state = ?, description = ?, categorie = ?, tags = ?, texte = ?, model = ?, error = NULL,
                 lease_until = 0, done_at = ?, seq = ? WHERE key = ?""",
            (DONE, r.description.strip(), cat, json.dumps(tags, ensure_ascii=False), r.texte.strip(), r.model,
             int(time.time()), next_seq(c), r.key),
        )
        c.execute("DELETE FROM photo_fts WHERE key = ?", (r.key,))
        c.execute("INSERT INTO photo_fts (key, description, categorie, tags, texte) VALUES (?, ?, ?, ?, ?)",
                  (r.key, r.description, cat, " ".join(tags), r.texte))
        image_path(r.key).unlink(missing_ok=True)  # la photo ne reste pas sur le serveur
        _emit("vision_done", name=row["name"], categorie=cat, n_tags=len(tags), tags=", ".join(tags),
              has_text=bool(r.texte.strip()), attempts=row["attempts"], model=r.model, worker=r.worker,
              duration_ms=r.duration_ms, wait_s=int(time.time()) - row["queued_at"])
        return {"ok": True, "state": DONE}
