#!/usr/bin/env bash
# Diagnostic des envois File Station en 401 (~10 s quelle que soit la taille).
# Essaie plusieurs variantes d'envoi d'un petit fichier et affiche durée + réponse de chacune.
#
#   NAS_URLS="https://nas.exemple.fr:5001 https://192.168.1.10:5001" bash tools/test_upload.sh [dossier_de_test]
#
# Le mot de passe (et le code 2FA éventuel) est saisi ici, jamais enregistré. Le dossier de test
# (par défaut /home/Drive/PhotoBackup/_test_upload) est supprimé à la fin.
set -u
DEST="${1:-/home/Drive/PhotoBackup/_test_upload}"
# URL(s) du DSM à tester, séparées par des espaces (aucune par défaut)
read -ra URLS <<< "${NAS_URLS:-}"
[ ${#URLS[@]} -gt 0 ] || { echo "NAS_URLS manquante (ex. NAS_URLS=\"https://nas.exemple.fr:5001\")" >&2; exit 1; }

read -rp "Compte DSM (comme dans l'appli) : " ACCOUNT
read -rsp "Mot de passe : " PASSWD; echo
read -rp "Code 2FA (vide si aucun) : " OTP

TMP=$(mktemp -d); trap 'rm -rf "$TMP"' EXIT
head -c 50000 /dev/urandom > "$TMP/test.jpg"
MTIME=$(( $(date +%s) * 1000 ))

login() { # $1 = url
  curl -sk --max-time 15 "$1/webapi/entry.cgi" \
    --data-urlencode "api=SYNO.API.Auth" --data-urlencode "version=6" --data-urlencode "method=login" \
    --data-urlencode "account=$ACCOUNT" --data-urlencode "passwd=$PASSWD" \
    --data-urlencode "session=FileStation" --data-urlencode "format=sid" \
    ${OTP:+--data-urlencode "otp_code=$OTP"} | sed -n 's/.*"sid":"\([^"]*\)".*/\1/p'
}

api() { # url sid params...
  local u=$1 s=$2; shift 2
  curl -sk --max-time 30 -G "$u/webapi/entry.cgi" --data-urlencode "_sid=$s" "$@"
}

try() { # libellé url sid [options curl...]
  local label=$1 u=$2 s=$3; shift 3
  local start end out
  start=$(date +%s%3N)
  out=$(curl -sk --max-time 60 "$@" \
    "$u/webapi/entry.cgi?api=SYNO.FileStation.Upload&version=2&method=upload&_sid=$s" \
    -F "path=$DEST" -F "create_parents=true" ${EXTRA_FIELDS:-} \
    -F "file=@$TMP/test.jpg;filename=test-$RANDOM.jpg;type=image/jpeg")
  end=$(date +%s%3N)
  printf '%-34s %6d ms  %s\n' "$label" "$((end - start))" "$out"
}

for U in "${URLS[@]}"; do
  echo "=== $U"
  SID=$(login "$U")
  if [ -z "$SID" ]; then echo "connexion impossible (URL injoignable d'ici, ou identifiants/2FA)"; continue; fi
  api "$U" "$SID" --data-urlencode "api=SYNO.API.Info" --data-urlencode "version=1" --data-urlencode "method=query" \
    --data-urlencode "query=SYNO.FileStation.Upload" ; echo
  api "$U" "$SID" --data-urlencode "api=SYNO.FileStation.CreateFolder" --data-urlencode "version=2" \
    --data-urlencode "method=create" --data-urlencode "folder_path=[\"${DEST%/*}\"]" \
    --data-urlencode "name=[\"${DEST##*/}\"]" --data-urlencode "force_parent=true"; echo

  EXTRA_FIELDS="-F mtime=$MTIME -F crtime=$MTIME" try "comme l'appli (HTTP/2, dates)" "$U" "$SID" --http2
  try "HTTP/2 sans dates" "$U" "$SID" --http2
  try "HTTP/1.1 sans dates" "$U" "$SID" --http1.1
  EXTRA_FIELDS="-F overwrite=true" try "HTTP/1.1 + overwrite" "$U" "$SID" --http1.1
  EXTRA_FIELDS="-F size=50000" try "HTTP/1.1 + size" "$U" "$SID" --http1.1

  api "$U" "$SID" --data-urlencode "api=SYNO.FileStation.Delete" --data-urlencode "version=2" \
    --data-urlencode "method=start" --data-urlencode "path=[\"$DEST\"]" --data-urlencode "recursive=true" >/dev/null
  api "$U" "$SID" --data-urlencode "api=SYNO.API.Auth" --data-urlencode "version=6" --data-urlencode "method=logout" \
    --data-urlencode "session=FileStation" >/dev/null
done
