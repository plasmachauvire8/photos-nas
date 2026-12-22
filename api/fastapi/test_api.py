"""Tests de l'API du journal :  cd api/fastapi && python -m pytest -q test_api.py"""
import json
import os
import tempfile
from datetime import datetime, timedelta, timezone

os.environ["API_KEY"] = "cle-test"
os.environ["JOURNAL_FOLDER"] = tempfile.mkdtemp()

from fastapi.testclient import TestClient  # noqa: E402

import main  # noqa: E402

client = TestClient(main.app)
AUTH = {"Authorization": "Bearer cle-test"}


def lines():
    out = []
    for f in sorted(main.JOURNAL_FOLDER.glob("events-*.ndjson")):
        out += [json.loads(l) for l in f.read_text(encoding="utf-8").splitlines()]
    return out


def batch(events):
    return {"install_id": "abc", "app_version": "0.1.0", "build": "release", "android": "15", "model": "X", "events": events}


def test_cle_obligatoire():
    assert client.post("/api/journal", json=batch([{"event": "a"}])).status_code == 401
    assert client.post("/api/journal", json=batch([{"event": "a"}]), headers={"Authorization": "Bearer faux"}).status_code == 401


def test_health_sans_cle():
    r = client.get("/api/health")
    assert r.status_code == 200 and r.json()["status"] == "ok"


def test_ecriture_et_aplatissement():
    before = len(lines())
    t = datetime.now(timezone.utc).isoformat()
    r = client.post("/api/journal", headers=AUTH, json=batch([
        {"time": t, "event": "upload_error", "code": 401, "Step": "envoi vers /home", "permanent": False,
         "install_id": "usurpé"},
    ]))
    assert r.status_code == 200 and r.json() == {"accepted": 1}
    rec = lines()[before]
    assert rec["event"] == "upload_error" and rec["code"] == 401 and rec["step"] == "envoi vers /home"
    assert rec["install_id"] == "abc"  # un champ de l'appli n'écrase pas l'identité du lot
    assert "time_suspect" not in rec


def test_heure_aberrante_marquee():
    vieux = (datetime.now(timezone.utc) - timedelta(days=90)).isoformat()
    before = len(lines())
    client.post("/api/journal", headers=AUTH, json=batch([{"time": vieux, "event": "a"}, {"time": "n'importe", "event": "b"}]))
    a, b = lines()[before:]
    assert a["time_suspect"] and b["time_suspect"]


def test_lot_trop_gros_refuse():
    r = client.post("/api/journal", headers=AUTH, json=batch([{"event": "x"}] * 501))
    assert r.status_code == 422


def test_purge():
    vieux = main.JOURNAL_FOLDER / "events-2000-01-01.ndjson"
    vieux.write_text("{}\n")
    main._last_purge = None
    client.post("/api/journal", headers=AUTH, json=batch([{"event": "a"}]))
    assert not vieux.exists()
