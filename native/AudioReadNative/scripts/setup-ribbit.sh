#!/usr/bin/env bash
#
# Puts everything the Ribbit voice needs and that is not committed in place:
#
#   android/app/src/main/assets/ribbit/
#     ribbit.bin                           the model: two voices, int8, 9 MB
#     g2p.bin, oov_table.tsv               pronunciations for words the dictionaries lack
#     tokens.txt                           phoneme symbols and their ids
#     g2p/us_gold.tsv, g2p/us_silver.tsv   misaki's pronunciation dictionaries
#   android/app/src/main/jniLibs/arm64-v8a/libribbit.so   the engine
#
# The model and engine live in their own repository. Point RIBBIT_DIR at a
# folder with ribbit.bin, g2p.bin, oov_table.tsv, tokens.txt and libribbit.so.
#
# Usage: RIBBIT_DIR=<folder> bash scripts/setup-ribbit.sh      (needs python3)

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ASSETS="$ROOT/android/app/src/main/assets/ribbit"
JNI="$ROOT/android/app/src/main/jniLibs/arm64-v8a"
MISAKI_VERSION=0.9.4

: "${RIBBIT_DIR:?set RIBBIT_DIR to the folder with the Ribbit model and engine (see the top of this script)}"
for f in ribbit.bin g2p.bin oov_table.tsv tokens.txt libribbit.so; do
  [[ -s "$RIBBIT_DIR/$f" ]] || { echo "missing: $RIBBIT_DIR/$f" >&2; exit 1; }
done

mkdir -p "$ASSETS/g2p" "$JNI"
echo "==> model and engine"
cp "$RIBBIT_DIR"/{ribbit.bin,g2p.bin,oov_table.tsv,tokens.txt} "$ASSETS/"
cp "$RIBBIT_DIR/libribbit.so" "$JNI/"

if [[ ! -s "$ASSETS/g2p/us_gold.tsv" || ! -s "$ASSETS/g2p/us_silver.tsv" ]]; then
  echo "==> misaki $MISAKI_VERSION dictionaries"
  python3 - "$MISAKI_VERSION" "$ASSETS/g2p" <<'EOF'
# Rewrites misaki's JSON dictionaries as TSV:  word<TAB>phonemes,  or
# word<TAB>TAG=phonemes<TAB>... for part-of-speech dependent words.
import io, json, sys, urllib.request, zipfile
version, out = sys.argv[1], sys.argv[2]
meta = json.load(urllib.request.urlopen(f"https://pypi.org/pypi/misaki/{version}/json"))
url = next(f["url"] for f in meta["urls"] if f["filename"].endswith(".whl"))
with zipfile.ZipFile(io.BytesIO(urllib.request.urlopen(url).read())) as wheel:
    for name in ("us_gold", "us_silver"):
        lines = []
        for word, value in sorted(json.loads(wheel.read(f"misaki/data/{name}.json")).items()):
            if "\t" in word or "\n" in word:
                continue
            if isinstance(value, str):
                lines.append(f"{word}\t{value}")
            else:
                lines.append("\t".join([word] + [f"{t}={'' if p is None else p}" for t, p in value.items()]))
        open(f"{out}/{name}.tsv", "w", encoding="utf-8").write("\n".join(lines) + "\n")
EOF
fi

echo "==> $ASSETS ($(du -sh "$ASSETS" | cut -f1))"
