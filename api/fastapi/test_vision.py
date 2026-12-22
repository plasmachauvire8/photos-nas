"""Tests de la file d'analyse IA :  cd api/fastapi && python -m pytest -q"""
import os
import tempfile

os.environ["API_KEY"] = "cle-test"
os.environ["VISION_WORKER_KEY"] = "cle-worker"
os.environ.setdefault("JOURNAL_FOLDER", tempfile.mkdtemp())
os.environ["VISION_FOLDER"] = tempfile.mkdtemp()

from fastapi.testclient import TestClient  # noqa: E402

import main  # noqa: E402
import vision  # noqa: E402

client = TestClient(main.app)
APP = {"Authorization": "Bearer cle-test", "Content-Type": "image/jpeg"}
WORKER = {"Authorization": "Bearer cle-worker"}
JPEG = b"\xff\xd8\xff\xe0" + b"x" * 100


def submit(key, data=JPEG, **params):
    return client.post("/api/vision/photos", params={"key": key, "name": key.split("|")[0], **params},
                       content=data, headers=APP)


def claim(n=4):
    return client.post("/api/vision/worker/claim", json={"n": n}, headers=WORKER).json()["items"]


def done(key, **kw):
    body = {"key": key, "description": "Un chien sur la plage", "categorie": "animaux",
            "tags": ["Chien", "plage", "chien", " été "], "texte": "", "model": "qwen2.5vl:7b"} | kw
    return client.post("/api/vision/worker/result", json=body, headers=WORKER).json()


def test_cles_separees():
    # la clé de l'appli n'ouvre pas les routes du worker, et inversement
    assert client.post("/api/vision/worker/claim", json={}, headers={"Authorization": "Bearer cle-test"}).status_code == 401
    assert client.get("/api/vision/status", headers=WORKER).status_code == 401
    assert client.get("/api/vision/status").status_code == 401


def test_refus_non_jpeg_et_trop_gros():
    assert submit("a.png|1", data=b"\x89PNG....").status_code == 415
    assert submit("big.jpg|1", data=b"\xff\xd8" + b"x" * (vision.MAX_IMAGE_BYTES + 1)).status_code == 413


def test_cycle_complet_et_recherche():
    r = submit("img_1.jpg|1000")
    assert r.status_code == 200 and r.json()["state"] == "pending"
    items = [i for i in claim() if i["key"] == "img_1.jpg|1000"]
    assert items and items[0]["image"]
    assert done("img_1.jpg|1000") == {"ok": True, "state": "done"}
    assert not vision.image_path("img_1.jpg|1000").exists()  # image effacée du serveur

    res = client.get("/api/vision/results", params={"since": 0}, headers=APP).json()["items"]
    mine = [i for i in res if i["key"] == "img_1.jpg|1000"][-1]
    assert mine["state"] == "done" and mine["tags"] == ["chien", "plage", "été"] and mine["categorie"] == "animaux"

    # sans accents, préfixe, plusieurs mots
    for q in ["chien", "CHIEN plag", "ete", "animaux"]:
        keys = [i["key"] for i in client.get("/api/vision/search", params={"q": q}, headers=APP).json()["items"]]
        assert "img_1.jpg|1000" in keys, q
    assert client.get("/api/vision/search", params={"q": "chat"}, headers=APP).json()["items"] == []
    # syntaxe FTS neutralisée
    assert client.get("/api/vision/search", params={"q": 'chien" OR *'}, headers=APP).status_code == 200


def test_deja_analysee_pas_renvoyee_sauf_force():
    submit("img_2.jpg|5"); claim(); done("img_2.jpg|5")
    assert submit("img_2.jpg|5").json()["state"] == "done"
    assert not vision.image_path("img_2.jpg|5").exists()
    assert submit("img_2.jpg|5", force="true").json()["state"] == "pending"


def test_erreurs_puis_abandon():
    submit("bad.jpg|7")
    for i in range(vision.MAX_ATTEMPTS):
        assert any(it["key"] == "bad.jpg|7" for it in claim(16))
        st = done("bad.jpg|7", error="modèle KO")["state"]
    assert st == "error"
    assert not any(it["key"] == "bad.jpg|7" for it in claim(16))


def test_categorie_inconnue_ramenee_a_autre():
    submit("x.jpg|9"); claim(16)
    done("x.jpg|9", categorie="licorne")
    res = client.get("/api/vision/results", params={"since": 0}, headers=APP).json()["items"]
    assert [i for i in res if i["key"] == "x.jpg|9"][-1]["categorie"] == "autre"


def test_bail_expire_reprise():
    submit("lease.jpg|3")
    assert any(i["key"] == "lease.jpg|3" for i in claim(16))
    assert not any(i["key"] == "lease.jpg|3" for i in claim(16))  # réservée
    vision.db().execute("UPDATE photo SET lease_until = 0 WHERE key = 'lease.jpg|3'")
    assert any(i["key"] == "lease.jpg|3" for i in claim(16))  # worker disparu : reprise


def test_synchro_incrementale():
    since = max([i["seq"] for i in client.get("/api/vision/results", headers=APP).json()["items"]] or [0])
    submit("sync.jpg|4")
    new = client.get("/api/vision/results", params={"since": since}, headers=APP).json()["items"]
    assert [i["key"] for i in new] == ["sync.jpg|4"]


def test_evenements_journal():
    import json
    submit("evt.jpg|8"); claim(16)
    client.post("/api/vision/worker/result", headers=WORKER, json={
        "key": "evt.jpg|8", "description": "d", "categorie": "ville", "tags": ["rue"], "duration_ms": 2500, "worker": "pc"})
    recs = []
    for f in main.JOURNAL_FOLDER.glob("events-*.ndjson"):
        recs += [json.loads(l) for l in f.read_text(encoding="utf-8").splitlines()]
    evt = [r for r in recs if r.get("name") == "evt.jpg"]
    assert [r["event"] for r in evt][:1] == ["vision_queued"]
    done_ = [r for r in evt if r["event"] == "vision_done"][-1]
    assert done_["origin"] == "api" and done_["duration_ms"] == 2500 and done_["categorie"] == "ville"


def test_status():
    s = client.get("/api/vision/status", headers=APP).json()
    assert {"pending", "running", "done", "error"} <= s.keys()
