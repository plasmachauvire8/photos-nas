"""Worker GPU : décrit les photos en file sur un serveur Photos NAS auto-hébergé avec un modèle de vision local (Ollama).

    API (file) --claim--> ce worker --> Ollama (qwen2.5vl) --> description, catégorie, mots-clés, texte --result--> API

Tourne quand la machine est allumée ; la file attend sur le serveur sinon. Rien d'autre que la photo réduite envoyée
par l'appli ne transite, et l'IA reste locale (Ollama).

Configuration : variables d'environnement, ou fichier vision_worker.env à côté de ce script (hors git) :
    VISION_API_URL=https://api.exemple.fr    (obligatoire : URL du serveur api/fastapi)
    VISION_WORKER_KEY=...                    (clé du worker, distincte de celle de l'appli)
    VISION_MODEL=qwen2.5vl:7b
    OLLAMA_URL=http://localhost:11434
    BUSY_FILE=...                            (facultatif : fichier d'état « machine occupée », voir plus bas)

Pause facultative quand la machine est occupée (jeu, appli plein écran…) : si BUSY_FILE est renseigné, le worker lit
ce fichier JSON, écrit par un outil de votre choix :
    {"ts": <horodatage Unix>, "busy": true|false, "reasons": ["jeu", ...]}
Occupée : plus aucune photo réservée, modèle déchargé d'Ollama (VRAM rendue). Fichier absent ou périmé (> 30 s) :
pause aussi (prudence). Sans BUSY_FILE : jamais de pause.

Lancement :  python tools/vision_worker.py          (--once : vide la file puis s'arrête)
Dépendance facultative : Pillow (réduit les images trop grandes, qui font planter qwen2.5vl).
"""
import base64
import io
import json
import os
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

HERE = Path(__file__).resolve().parent


def load_env():
    f = HERE / "vision_worker.env"
    if f.exists():
        for line in f.read_text(encoding="utf-8").splitlines():
            line = line.strip()
            if line and not line.startswith("#") and "=" in line:
                k, v = line.split("=", 1)
                os.environ.setdefault(k.strip(), v.strip())


load_env()
API = os.getenv("VISION_API_URL", "").rstrip("/")
KEY = os.getenv("VISION_WORKER_KEY", "")
MODEL = os.getenv("VISION_MODEL", "qwen2.5vl:7b")
OLLAMA = os.getenv("OLLAMA_URL", "http://localhost:11434").rstrip("/")
WORKER = (os.getenv("COMPUTERNAME") or os.getenv("HOSTNAME") or "worker").lower()
MAX_SIDE = 1024      # au-delà, qwen2.5vl peut renvoyer 500 (trop de jetons d'image)
BATCH = 2            # photos réservées à la fois (bail de 10 min côté API : large)
IDLE_S = 30          # file vide : on repasse dans 30 s
PAUSE_S = 20         # machine occupée : on revérifie dans 20 s
BUSY_FILE = os.path.expandvars(os.getenv("BUSY_FILE", "")).strip()

CATEGORIES = [
    "personnes", "animaux", "paysage", "ville", "nourriture", "intérieur", "événement",
    "véhicule", "document", "capture d'écran", "objet", "autre",
]
SCHEMA = {
    "type": "object",
    "properties": {
        # bornes dans le schéma (appliquées par la grammaire d'Ollama) : un modèle qui boucle s'arrête quand même
        # sur un JSON valide, au lieu d'être coupé au milieu d'une chaîne
        "description": {"type": "string", "maxLength": 400},
        "categorie": {"type": "string", "enum": CATEGORIES},
        "tags": {"type": "array", "items": {"type": "string", "maxLength": 40}, "maxItems": 12},
        "texte": {"type": "string", "maxLength": 300},
    },
    "required": ["description", "categorie", "tags", "texte"],
}
PROMPT = (
    "Décris cette photo en français pour un moteur de recherche de photos de famille. "
    "description : 1 à 2 phrases factuelles (sujet, lieu, moment, ambiance). "
    "categorie : la plus adaptée. "
    "tags : 5 à 12 mots-clés français en minuscules, au singulier, sans doublon "
    "(objets, lieux, activités, couleurs dominantes, saison). "
    "texte : texte lisible dans l'image, sinon vide. "
    "N'invente rien, ne donne pas de noms de personnes."
)


LOG_FILE = HERE / "vision_worker.log"   # lancé par pythonw (tâche planifiée) : pas de console


def log(msg):
    line = f"{time.strftime('%Y-%m-%d %H:%M:%S')} {msg}"
    if sys.stdout is not None:
        print(line, flush=True)
        return
    try:
        if LOG_FILE.exists() and LOG_FILE.stat().st_size > 1_000_000:
            LOG_FILE.replace(LOG_FILE.with_suffix(".log.1"))
        with open(LOG_FILE, "a", encoding="utf-8") as f:
            f.write(line + "\n")
    except OSError:
        pass


def http(method, url, body=None, headers=None, timeout=60):
    data = json.dumps(body).encode() if body is not None else None
    h = {"Content-Type": "application/json", **(headers or {})}
    req = urllib.request.Request(url, data=data, headers=h, method=method)
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.load(r)


def api(path, body):
    return http("POST", API + path, body, {"Authorization": f"Bearer {KEY}"})


def shrink(jpeg: bytes) -> bytes:
    """≤ MAX_SIDE px, côtés multiples de 28 (taille des patchs de qwen2.5vl : sinon GGML_ASSERT dans Ollama)."""
    try:
        from PIL import Image
    except ImportError:
        return jpeg
    im = Image.open(io.BytesIO(jpeg))
    scale = min(1.0, MAX_SIDE / max(im.size))
    w, h = (max(28, round(v * scale / 28) * 28) for v in im.size)
    if (w, h) == im.size:
        return jpeg
    out = io.BytesIO()
    im.convert("RGB").resize((w, h), Image.LANCZOS).save(out, "JPEG", quality=88)
    return out.getvalue()


def describe(jpeg: bytes) -> dict:
    img = base64.b64encode(shrink(jpeg)).decode()
    body = {
        "model": MODEL, "stream": False, "format": SCHEMA, "keep_alive": "10m",
        # num_predict : filet de sécurité (le schéma borne déjà la sortie) ; sans borne, une génération qui boucle
        # fait déborder le contexte et qwen2.5vl plante (GGML_ASSERT) au bout d'une minute et demie
        "options": {"temperature": 0.1, "num_predict": 1000, "num_ctx": 8192},
        "messages": [{"role": "user", "content": PROMPT, "images": [img]}],
    }
    last = None
    for attempt in range(2):  # 500 ponctuel d'Ollama (chargement du modèle, VRAM) : un second essai
        try:
            r = http("POST", OLLAMA + "/api/chat", body, timeout=300)
            return json.loads(r["message"]["content"])
        except urllib.error.HTTPError as e:
            last = f"Ollama {e.code}: {e.read().decode(errors='replace')[:300]}"
            time.sleep(3)
    raise RuntimeError(last)


def ollama_ready() -> bool:
    try:
        http("GET", OLLAMA + "/api/version", timeout=5)
        return True
    except Exception:
        return False


def machine_busy() -> str | None:
    """Raison de la pause, ou None si la machine est libre (ou sans BUSY_FILE). État absent / périmé : pause."""
    if not BUSY_FILE or BUSY_FILE.lower() == "off":
        return None
    try:
        d = json.loads(Path(BUSY_FILE).read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return "état de la machine inconnu (fichier BUSY_FILE absent ou illisible)"
    if time.time() - float(d.get("ts", 0)) > 30:
        return "état de la machine périmé (BUSY_FILE n'est plus mis à jour)"
    busy = d.get("busy", d.get("occupe"))
    reasons = d.get("reasons") or d.get("raisons") or ["?"]
    return ", ".join(reasons) if busy else None


def decharger():
    """Rend la VRAM au jeu : Ollama décharge le modèle tout de suite (keep_alive 0)."""
    try:
        http("POST", OLLAMA + "/api/generate", {"model": MODEL, "keep_alive": 0}, timeout=30)
    except Exception as e:
        log(f"déchargement de {MODEL} impossible : {e}")


def run(once=False):
    if not API or not KEY:
        sys.exit("VISION_API_URL et VISION_WORKER_KEY requises (variables d'environnement ou tools/vision_worker.env)")
    log(f"worker {MODEL} → {API}" + (f", pause si machine occupée ({BUSY_FILE})" if BUSY_FILE else ""))
    pause = None
    while True:
        raison = machine_busy()
        if raison:
            if raison != pause:
                log(f"pause : machine occupée ({raison})")
                if pause is None and ollama_ready():
                    decharger()
                pause = raison
            if once:
                return
            time.sleep(PAUSE_S)
            continue
        if pause:
            log("reprise : machine libre")
            pause = None
        if not ollama_ready():
            log("Ollama injoignable, nouvel essai dans 60 s")
            if once:
                return
            time.sleep(60)
            continue
        try:
            items = api("/api/vision/worker/claim", {"n": BATCH, "worker": WORKER})["items"]
        except Exception as e:
            log(f"API injoignable : {e}")
            items = None
        if not items:
            if once:
                return
            time.sleep(IDLE_S if items is not None else 120)
            continue
        for it in items:
            t = time.time()
            if machine_busy():  # jeu lancé entre deux photos : la réservation expirera, la photo repartira en file
                break
            try:
                d = describe(base64.b64decode(it["image"]))
                tags = d.get("tags") or []
                api("/api/vision/worker/result", {
                    "key": it["key"], "model": MODEL, "worker": WORKER,
                    "duration_ms": int((time.time() - t) * 1000),
                    "description": str(d.get("description", ""))[:2000],
                    "categorie": str(d.get("categorie", "autre")),
                    "tags": [str(x)[:60] for x in tags][:30],
                    "texte": str(d.get("texte", ""))[:2000],
                })
                log(f"{it['name']} ({time.time() - t:.1f} s) : {d.get('categorie')} · {', '.join(tags[:6])}")
            except Exception as e:
                log(f"{it['name']} : échec {e}")
                try:
                    api("/api/vision/worker/result", {"key": it["key"], "error": str(e)[:1000], "model": MODEL,
                                                      "worker": WORKER, "duration_ms": int((time.time() - t) * 1000)})
                except Exception:
                    pass  # le bail expirera : la photo repartira en file


if __name__ == "__main__":
    run(once="--once" in sys.argv)
