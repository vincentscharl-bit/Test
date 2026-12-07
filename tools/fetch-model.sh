#!/usr/bin/env sh
# Lädt das deutsche Offline-Sprachmodell von Vosk (Apache-2.0) in die App-Assets
# und prüft die Prüfsumme. Ohne dieses Modell baut die App, kann aber nicht zuhören.
set -eu
NAME=vosk-model-small-de-0.15
URL="https://alphacephei.com/vosk/models/$NAME.zip"
SHA256=b7e53c90b1f0a38456f4cd62b366ecd58803cd97cd42b06438e2c131713d5e43
DIR="$(cd "$(dirname "$0")/.." && pwd)/app/src/main/assets/model"
OUT="$DIR/$NAME.zip"

sum() { if command -v sha256sum >/dev/null 2>&1; then sha256sum "$1" | cut -d' ' -f1; else shasum -a 256 "$1" | cut -d' ' -f1; fi; }

mkdir -p "$DIR"
if [ -f "$OUT" ] && [ "$(sum "$OUT")" = "$SHA256" ]; then echo "Modell ist schon da: $OUT"; exit 0; fi
echo "Lade $URL …"
curl -fL --retry 3 -o "$OUT.part" "$URL"
if [ "$(sum "$OUT.part")" != "$SHA256" ]; then rm -f "$OUT.part"; echo "Prüfsumme stimmt nicht – abgebrochen." >&2; exit 1; fi
mv "$OUT.part" "$OUT"
echo "Fertig: $OUT"
