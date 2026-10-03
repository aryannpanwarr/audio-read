#!/usr/bin/env bash
#
# Builds everything the Kokoro voice needs and that is not committed:
#
#   android/app/src/main/assets/kokoro/
#     model.onnx, voices.bin, tokens.txt   Kokoro-7M-Distill int8 with word timing
#                                          (one voice, af_msa; see scripts/kokoro-export/)
#     g2p/us_gold.tsv, g2p/us_silver.tsv   misaki's pronunciation dictionaries
#     espeak-ng-data/                      English-only espeak data, for unknown words
#   android/app/src/main/jniLibs/<abi>/libaudioread_espeak.so
#
# Every input is pinned. Needs: curl, python3, a host C compiler, and the Android
# NDK + SDK CMake (sdkmanager "ndk;27.1.12297006" "cmake;3.22.1").
#
# Usage: bash scripts/setup-kokoro.sh
#        KOKORO_MODEL_DIR=<dir with model.int8.onnx voices.bin tokens.txt> bash scripts/setup-kokoro.sh
#        (to use a model built locally with scripts/kokoro-export/ instead of the release)

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SDK="${ANDROID_HOME:-$ROOT/.toolchains/android-sdk}"
[[ -d "$SDK/ndk" ]] || SDK="$HOME/Android/Sdk"
NDK="$SDK/ndk/27.1.12297006"
CMAKE_BIN="$SDK/cmake/3.22.1/bin"
WORK="$ROOT/.kokoro-build"
ASSETS="$ROOT/android/app/src/main/assets/kokoro"
JNI="$ROOT/android/app/src/main/jniLibs"

ESPEAK_VERSION=1.52.0
MISAKI_VERSION=0.9.4
# Built by scripts/kokoro-export/ from oddadmix/Kokoro-7M-Distill (Apache-2.0)
# and published as release assets; checked against these hashes.
MODEL_BASE="https://github.com/aryannpanwarr/audio-read/releases/download/kokoro-7m-v1"
declare -A MODEL_SHA256=(
  [model.int8.onnx]=08f1fe697f4824fc53f816a33df0807dc6946db9b940771d612fe820dd5dccf7
  [voices.bin]=129d447a7c9bdce1d5b6cb5ecb789bbfd9f427b7775131a97dfa5638583b3b92
  [tokens.txt]=6ebb6bb288f20f3ae8d004d3c2ca27697da27c037d75e81a60e2a6a663f95425
)

mkdir -p "$WORK" "$ASSETS/g2p" "$ASSETS/espeak-ng-data/lang/gmw"

fetch() {
  [[ -s "$2" ]] && return
  echo "  fetch   $1"
  curl -fsSL "$1" -o "$2.part" && mv "$2.part" "$2"
}

echo "==> model"
for f in model.int8.onnx voices.bin tokens.txt; do
  if [[ -n "${KOKORO_MODEL_DIR:-}" ]]; then
    cp "$KOKORO_MODEL_DIR/$f" "$WORK/$f"
  else
    fetch "$MODEL_BASE/$f" "$WORK/$f"
  fi
  echo "${MODEL_SHA256[$f]}  $WORK/$f" | sha256sum -c --quiet
done
cp "$WORK/model.int8.onnx" "$ASSETS/model.onnx"
cp "$WORK/voices.bin" "$WORK/tokens.txt" "$ASSETS/"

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

echo "==> espeak-ng $ESPEAK_VERSION"
SRC="$WORK/espeak-ng-$ESPEAK_VERSION"
if [[ ! -d "$SRC" ]]; then
  curl -fsSL "https://github.com/espeak-ng/espeak-ng/archive/refs/tags/$ESPEAK_VERSION.tar.gz" | tar xz -C "$WORK"
fi
ESPEAK_OPTS=(-DCMAKE_BUILD_TYPE=Release -DUSE_MBROLA=OFF -DUSE_LIBSONIC=OFF -DUSE_LIBPCAUDIO=OFF
  -DUSE_KLATT=OFF -DUSE_SPEECHPLAYER=OFF -DUSE_ASYNC=OFF -DBUILD_SHARED_LIBS=OFF -DESPEAK_BUILD_MANPAGES=OFF)

# English data, compiled by a host build of the same version so the data format
# always matches the library.
"$CMAKE_BIN/cmake" -S "$SRC" -B "$SRC/build-host" -G Ninja -DCMAKE_MAKE_PROGRAM="$CMAKE_BIN/ninja" "${ESPEAK_OPTS[@]}" >/dev/null
"$CMAKE_BIN/ninja" -C "$SRC/build-host" espeak-ng-data/en_dict espeak-ng-data/phondata espeak-ng-data/intonations >/dev/null
DATA="$SRC/build-host/espeak-ng-data"
cp "$DATA"/{phontab,phondata,phonindex,intonations,en_dict} "$ASSETS/espeak-ng-data/"
cp "$DATA/lang/gmw/en-US" "$ASSETS/espeak-ng-data/lang/gmw/"

# arm64 only, like the app (android/app/build.gradle).
declare -A TRIPLES=(
  [arm64-v8a]=aarch64-linux-android
)
for ABI in "${!TRIPLES[@]}"; do
  B="$SRC/build-$ABI"
  "$CMAKE_BIN/cmake" -S "$SRC" -B "$B" -G Ninja -DCMAKE_MAKE_PROGRAM="$CMAKE_BIN/ninja" \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="$ABI" -DANDROID_PLATFORM=android-24 "${ESPEAK_OPTS[@]}" >/dev/null
  "$CMAKE_BIN/ninja" -C "$B" espeak-ng >/dev/null
  mkdir -p "$JNI/$ABI"
  "$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/clang" --target="${TRIPLES[$ABI]}24" -shared -fPIC -O2 \
    -I"$SRC/src/include" "$ROOT/android/app/src/main/cpp/espeak_jni.c" \
    "$B/src/libespeak-ng/libespeak-ng.a" "$B/src/ucd-tools/libucd.a" \
    -llog -lm -Wl,--gc-sections -Wl,-z,max-page-size=16384 -s \
    -o "$JNI/$ABI/libaudioread_espeak.so"
  echo "  built   $ABI/libaudioread_espeak.so"
done

echo "==> $ASSETS ($(du -sh "$ASSETS" | cut -f1))"
