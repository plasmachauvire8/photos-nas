# Exemple : collecter le journal Photos NAS dans Splunk (via Cribl)

Facultatif. L'appli n'envoie rien tant qu'aucun webhook n'est configuré (Réglages du NAS › IA et journal).

```
appli Android (data/Journal.kt, journal activé par l'utilisateur)
  → POST https://<votre-serveur>/api/journal   (en-tête configurable, ex. Authorization: Bearer <clé>)
  → api/fastapi : NDJSON journal/events-AAAA-MM-JJ.ndjson (1 événement = 1 ligne, rétention JOURNAL_RETENTION_DAYS)
  → Cribl Edge (File Monitor) → pipeline photos_nas_journal → Cribl Stream → Splunk
     (sourcetype photos_nas:api:journal, index à choisir)
```

L'appli ne parle qu'à l'API, qui écrit des fichiers : Splunk ou Cribl en panne ne bloque ni l'appli ni l'API,
Cribl rattrape. Tout autre collecteur de fichiers convient (Splunk Universal Forwarder, Vector, Filebeat…), et le
webhook peut aussi pointer vers autre chose que cette API (n8n, relais HEC…) tant qu'il accepte le format ci-dessous.

## Format envoyé par l'appli

```json
{"install_id": "uuid aléatoire", "app_version": "0.1.0", "build": "release", "android": "15", "model": "Fabricant Modèle",
 "events": [{"time": "2026-01-01T12:00:00Z", "event": "upload_ok", "size": 123456, "kbps": 8000, "...": "..."}]}
```

Lots de 500 événements au plus. Réponse 2xx : lot accepté ; 400/413/422 : lot jeté ; autre : nouvel essai plus tard.
Par défaut, les noms de fichiers, dossiers et recherches sont remplacés par une empreinte (`h:…`).

## Déploiement de l'API

1. Clés dans `api/fastapi/.env` (hors git) : `API_KEY` (celle saisie dans l'appli), `VISION_WORKER_KEY`
   (worker d'analyse IA, si utilisé), `JOURNAL_FOLDER`, `JOURNAL_RETENTION_DAYS`, `VISION_FOLDER`.
2. `pip install -r requirements.txt` puis `uvicorn main:app --host 127.0.0.1 --port 8000`, derrière un reverse proxy
   HTTPS (nginx, Caddy…).
3. Dans l'appli : URL du webhook `https://<votre-serveur>/api/journal`, en-tête `Authorization`, valeur
   `Bearer <API_KEY>`.

## Cribl

- pipeline : import de `pipeline_photos_nas_journal.json` (adapter l'index dans l'étape eval, `main` par défaut) ;
- entrée File Monitor : path `<JOURNAL_FOLDER>/`, filenames `*/events-*.ndjson` (Cribl compare au chemin complet :
  `events-*.ndjson` seul ne trouve rien), interval 10 s, mode manual, connexion directe au pipeline.

Pipeline :
1. **serde/json** : éclate la ligne en champs (le NDJSON est plat).
2. **eval** : `_time` depuis `time` (heure du téléphone, arbitrée par l'API : une heure aberrante est
   remplacée par l'heure de réception et marquée `time_suspect`), index, sourcetype.
3. **drop** : ligne sans `event` (tronquée).
4. **serialize + eval** : `_raw` en JSON propre et rien d'autre (un champ laissé sur l'événement serait
   indexé en plus de l'extraction JSON, et deviendrait multivalué).

## App Splunk

`splunk/photos_nas_analytics` : macro `photos_nas` (index `main` par défaut, à surcharger dans
`local/macros.conf`) et vue « Analyse IA ».

```
`photos_nas` event=upload_error | stats count by code, step, error | sort -count
`photos_nas` event=pass_end | table _time trigger result sent already_there failed bytes duration_ms network message
`photos_nas` event=upload_ok | timechart span=1h avg(kbps) by network
`photos_nas` event=vision_done | stats avg(duration_ms) sum(input_tokens) sum(output_tokens) by provider, model
`photos_nas` event=crash | table _time app_version exception error stack
```

Jamais de champ `source` dans les événements : c'est la métadonnée Splunk (chemin du fichier lu par Cribl).

## Vérification

```bash
curl -s https://<votre-serveur>/api/health
```

`today_events` monte mais Splunk reste vide : problème entre le collecteur et Splunk, pas côté appli.
