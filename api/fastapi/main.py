"""Serveur auto-hébergé facultatif de l'appli Android « Photos NAS » : journal (webhook) et file d'analyse IA.

    appli (Journal.kt) → POST /api/journal → journal/events-AAAA-MM-JJ.ndjson (1 événement = 1 ligne)
      → collecteur de logs de votre choix (ex. Cribl, Splunk Universal Forwarder, Vector, Filebeat)

L'API ne fait que valider et écrire : un collecteur en panne ne bloque ni l'appli ni l'API, les fichiers
s'accumulent et il rattrape. Fichiers de plus de JOURNAL_RETENTION_DAYS jours supprimés (déjà collectés).

Description des photos par IA : voir vision.py (routes /api/vision/...).

Environnement (.env à côté de main.py, ou variables d'environnement) : API_KEY, JOURNAL_FOLDER, JOURNAL_RETENTION_DAYS, VISION_FOLDER,
VISION_WORKER_KEY.
"""
import hmac
import json
import os
import re
import threading
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any, Dict, List, Optional

from dotenv import load_dotenv
from fastapi import FastAPI, HTTPException, Request
from fastapi.responses import JSONResponse
from pydantic import BaseModel, Field

load_dotenv(Path(".") / ".env")

import vision  # noqa: E402  (lit VISION_FOLDER, posé par le .env)

API_KEY = os.getenv("API_KEY", "")
VISION_WORKER_KEY = os.getenv("VISION_WORKER_KEY", "")
JOURNAL_FOLDER = Path(os.getenv("JOURNAL_FOLDER", "./journal"))
RETENTION_DAYS = int(os.getenv("JOURNAL_RETENTION_DAYS", "14"))

MAX_EVENTS = 500            # par requête (l'appli envoie par lots de 500)
MAX_FIELDS = 40             # par événement
MAX_VALUE_LEN = 2000        # caractères par valeur texte
# Un événement daté de plus loin est gardé, mais marqué : horloge du téléphone fausse ou très vieux rattrapage.
MAX_PAST = timedelta(days=30)
MAX_FUTURE = timedelta(hours=1)

_KEY_RE = re.compile(r"[^a-z0-9_]")
_lock = threading.Lock()
_last_purge: Optional[str] = None

app = FastAPI(title="Photos NAS - journal", docs_url=None, redoc_url=None, openapi_url=None)


class Batch(BaseModel):
    install_id: str = Field(max_length=64)
    app_version: str = Field(default="", max_length=32)
    build: str = Field(default="", max_length=16)
    android: str = Field(default="", max_length=16)
    model: str = Field(default="", max_length=80)
    events: List[Dict[str, Any]] = Field(max_length=MAX_EVENTS)


def now() -> datetime:
    return datetime.now(timezone.utc)


def iso(dt: datetime) -> str:
    return dt.astimezone(timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")


def clean_key(key: str) -> str:
    """Nom de champ Splunk sûr : minuscules, chiffres, souligné."""
    return _KEY_RE.sub("_", str(key).lower())[:40] or "champ"


def clean_value(v: Any) -> Any:
    if v is None or isinstance(v, (bool, int, float)):
        return v
    s = v if isinstance(v, str) else json.dumps(v, ensure_ascii=False)
    return s[:MAX_VALUE_LEN]


def resolve_time(raw: Any, received: datetime):
    """Heure de l'événement côté téléphone ; absente, illisible ou aberrante → heure de réception, marquée."""
    try:
        t = datetime.fromisoformat(str(raw).replace("Z", "+00:00"))
        if t.tzinfo is None:
            t = t.replace(tzinfo=timezone.utc)
    except ValueError:
        return received, True
    if t < received - MAX_PAST or t > received + MAX_FUTURE:
        return received, True
    return t, False


def flatten(batch: Batch, event: Dict[str, Any], received: datetime) -> Dict[str, Any]:
    t, suspect = resolve_time(event.get("time"), received)
    record: Dict[str, Any] = {
        "time": iso(t),
        "received_at": iso(received),
        "event": clean_value(event.get("event") or "inconnu"),
        "install_id": batch.install_id,
        "app_version": batch.app_version,
        "build": batch.build,
        "android": batch.android,
        "model": batch.model,
    }
    if suspect:
        record["time_suspect"] = True
        record["time_device"] = clean_value(event.get("time"))
    extra = [(k, v) for k, v in event.items() if k not in ("time", "event")][:MAX_FIELDS]
    for k, v in extra:
        key = clean_key(k)
        if key not in record:  # un champ de l'appli n'écrase jamais un champ posé ici
            record[key] = clean_value(v)
    return record


def purge(today: datetime):
    """Une fois par jour : supprime les fichiers trop vieux."""
    global _last_purge
    day = today.strftime("%Y-%m-%d")
    if _last_purge == day:
        return
    _last_purge = day
    limit = (today - timedelta(days=RETENTION_DAYS)).strftime("%Y-%m-%d")
    for f in JOURNAL_FOLDER.glob("events-*.ndjson"):
        if f.stem.removeprefix("events-") < limit:
            f.unlink(missing_ok=True)


def write(records: List[Dict[str, Any]], received: datetime):
    JOURNAL_FOLDER.mkdir(parents=True, exist_ok=True)
    path = JOURNAL_FOLDER / f"events-{received.strftime('%Y-%m-%d')}.ndjson"
    data = "".join(json.dumps(r, ensure_ascii=False, separators=(",", ":")) + "\n" for r in records)
    with _lock:
        purge(received)
        # une seule écriture par lot : Cribl ne lit jamais une ligne à moitié écrite par une autre requête
        with open(path, "a", encoding="utf-8") as f:
            f.write(data)


app.include_router(vision.router)


def vision_event(event: str, **fields):
    """Événements de la file d'analyse IA : même fichier que le journal de l'appli, origin=api.
    (pas « source » : ce nom est une métadonnée Splunk, le chemin du fichier lu par Cribl)"""
    received = now()
    record = {"time": iso(received), "received_at": iso(received), "event": event, "origin": "api",
              "install_id": "api"}
    for k, v in list(fields.items())[:MAX_FIELDS]:
        record.setdefault(clean_key(k), clean_value(v))
    write([record], received)


vision.emit = vision_event


@app.middleware("http")
async def check_api_key(request: Request, call_next):
    if request.url.path == "/api/health":
        return await call_next(request)
    # worker GPU : sa propre clé (celle de l'appli, extractible de l'APK, n'y donne pas accès)
    key = VISION_WORKER_KEY if request.url.path.startswith("/api/vision/worker/") else API_KEY
    auth = request.headers.get("Authorization") or ""
    if not key or not hmac.compare_digest(auth.encode(), f"Bearer {key}".encode()):
        return JSONResponse({"detail": "Non autorisé"}, status_code=401)
    return await call_next(request)


@app.post("/api/journal")
def post_journal(batch: Batch):
    received = now()
    records = [flatten(batch, e, received) for e in batch.events if isinstance(e, dict)]
    if not records:
        raise HTTPException(400, "Lot vide")
    write(records, received)
    return {"accepted": len(records)}


@app.get("/api/health")
def health():
    """Sans clé (supervision) : ne révèle que le volume du jour."""
    f = JOURNAL_FOLDER / f"events-{now().strftime('%Y-%m-%d')}.ndjson"
    try:
        with open(f, "rb") as fh:
            today = sum(1 for _ in fh)
    except FileNotFoundError:
        today = 0
    return {"status": "ok", "today_events": today}
