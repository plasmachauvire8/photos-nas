# Photos NAS

Galerie Android qui montre, pour chaque photo et vidéo du téléphone, si elle est déjà sauvegardée sur un NAS
Synology (dossier de Synology Drive / File Station), et qui permet de :

- parcourir ensemble les photos du téléphone et celles du NAS (sauvegarde et collections de dossiers) ;
- envoyer sur le NAS les photos non sauvegardées, à la main ou automatiquement (Wi-Fi, charge, dossiers choisis) ;
- libérer de l'espace : supprimer les copies locales après vérification sur le NAS ;
- remettre sur le téléphone ou partager une photo qui n'est plus que sur le NAS ;
- facultatif : faire décrire les photos par une IA (description, catégorie, mots-clés, texte lu) pour les retrouver
  par recherche ;
- facultatif : envoyer un journal d'événements et de métriques vers un webhook de votre choix.

> Projet personnel indépendant, **non affilié à Synology Inc.** ni approuvé par elle. « Synology », « DSM » et
> « Synology Drive » sont des marques de Synology Inc. L'appli utilise l'API Web publique de DSM (File Station).

## Confidentialité

Par défaut, l'appli ne parle qu'à **votre** NAS. Aucune adresse, aucun serveur ni aucune clé n'est intégré.

- **Identifiants DSM** : chiffrés sur le téléphone (AES-GCM, clé non exportable du Keystore Android), exclus des
  sauvegardes Android (`allowBackup=false`).
- **Analyse IA** : désactivée par défaut. Une fois un fournisseur choisi, chaque photo **sélectionnée** part
  réduite (1024 px, JPEG) vers ce fournisseur avec **votre** clé d'API. Consultez ses conditions de conservation et
  d'utilisation des données.
- **Journal** : désactivé par défaut et sans destination. Une fois un webhook configuré, l'appli y envoie ses
  événements (jamais les photos ni les identifiants). Les noms de fichiers, dossiers et recherches sont remplacés
  par une empreinte, sauf si vous choisissez de les inclure.
- **Certificat auto-signé du NAS** : accepté seulement après comparaison de son empreinte SHA-256 avec celle
  affichée par DSM, puis épinglé.
- HTTP en clair autorisé pour un DSM sur le réseau local (`http://192.168.x.x:5000`) : préférez HTTPS hors de chez vous.

## Installation

Prérequis : Android 11 ou plus, un NAS Synology avec DSM 7 et un compte DSM (lecture seule pour consulter,
écriture sur le dossier de sauvegarde pour envoyer).

```
./gradlew assembleRelease      # ou assembleDebug
```

Le fichier `local.properties` (hors git) indique seulement le SDK Android (`sdk.dir=...`). L'APK de version
release est signé avec la clé de debug locale (usage personnel) : pour le distribuer, configurez votre propre
signature.

Au premier lancement : **Réglages du NAS** → URL locale et/ou distante du DSM, compte, mot de passe, dossier de
sauvegarde (bouton de parcours), puis « Tester ».

## Analyse IA (facultative)

Réglages du NAS › **IA et journal** › Analyse IA des photos :

| Fournisseur | Ce qu'il faut | Modèle proposé (modifiable) |
|---|---|---|
| Google Gemini | clé d'API Google AI Studio | `gemini-2.5-flash` |
| Anthropic Claude | clé d'API Claude Console | `claude-opus-5-5` (ex. `claude-haiku-5-5`, bien moins cher) |
| OpenAI (ChatGPT) | clé d'API OpenAI | `gpt-5-mini` |
| Autre (API compatible OpenAI) | URL jusqu'à `/v1`, modèle avec vision, clé si besoin | Ollama, LM Studio, OpenRouter, Mistral… |
| Serveur auto-hébergé | URL et clé de votre serveur `api/fastapi` | traité par `tools/vision_worker.py` (Ollama) |

« Tester » envoie une petite image générée et affiche la réponse. Les appels sont facturés par le fournisseur
selon votre offre. Les photos se décrivent ensuite par sélection (✨) ou depuis le menu IA de la galerie.

### Serveur auto-hébergé

`api/fastapi` : petite API FastAPI qui reçoit le journal (`POST /api/journal`) et tient une file d'analyse
(`/api/vision/...`). `tools/vision_worker.py` vide cette file avec un modèle de vision local (Ollama) ; il peut se
mettre en pause quand la machine est occupée (voir son en-tête). Configuration par `.env` / `vision_worker.env`,
jamais dans le dépôt. Voir `splunk/cribl/README.md` pour un exemple complet jusqu'à Splunk.

## Journal et métriques (facultatif)

Réglages du NAS › **IA et journal** › Journal et métriques : URL du webhook, en-tête d'authentification facultatif
(ex. `Authorization: Bearer …`), « Tester ».

Envoi par lots (POST JSON) :

```json
{"install_id": "uuid aléatoire", "app_version": "0.1.0", "build": "release", "android": "15", "model": "Fabricant Modèle",
 "events": [{"time": "2026-01-01T12:00:00Z", "event": "upload_ok", "size": 123456, "kbps": 8000}]}
```

Événements : `app_start` (stockage, mémoire, réseau, batterie), `crash` (exception, pile), `screen`, `nas_login*`,
`nas_scan*`, `local_reload`, `gallery_stats`, `pass_start` / `pass_end` (sauvegarde automatique), `upload_*`,
`delete_*`, `free_space`, `restore_*`, `share`, `search`, `vision_*` (fournisseur, modèle, durée, jetons),
`backup_settings`, `ai_config`. Les événements attendent sur le téléphone (4 Mo au plus) quand le webhook est
injoignable.

## Développement

```
./gradlew testDebugUnitTest                  # tests de l'appli
pip install -r api/fastapi/requirements.txt pytest httpx
cd api/fastapi && python -m pytest           # tests de l'API
python tools/fake_dsm.py <dossier> [port]    # faux DSM local (127.0.0.1, compte test/test) pour essayer sans NAS
```

## Licence

[MIT](LICENSE).
