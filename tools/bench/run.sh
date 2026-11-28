#!/usr/bin/env bash
# Banc de test du moteur natif sur PC : compile pixr_engine.cpp pour le PC et lance GalleryBench.
# Usage : tools/bench/run.sh [nombre_de_photos] [niveau_de_bruit]
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
JH="${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(which javac)")")")}"
OUT="${TMPDIR:-/tmp}/pixr_bench"; mkdir -p "$OUT"
g++ -O2 -std=c++17 -DPIXR_BENCH -pthread -shared -fPIC -I"$JH/include" -I"$JH/include/linux" \
  "$ROOT/app/src/main/cpp/pixr_engine.cpp" -o "$OUT/libpixr_engine.so"
javac -d "$OUT/classes" "$HERE/com/pixr/app/NativeEngine.java" "$HERE/GalleryBench.java"
exec java -Xmx2g -cp "$OUT/classes" GalleryBench "$OUT/libpixr_engine.so" "${1:-4}" "${2:-0.85}"
