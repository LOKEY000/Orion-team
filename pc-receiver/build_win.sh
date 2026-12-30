#!/usr/bin/env bash
set -euo pipefail
ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
OUT_EXE="$ROOT_DIR/pc-receiver/OrionDisplay.exe"

x86_64-w64-mingw32-g++-posix \
  -std=c++17 -O2 -s -Wall -Wextra -Wno-missing-field-initializers \
  -static -static-libgcc -static-libstdc++ \
  -Wl,-Bstatic,--whole-archive -lwinpthread -Wl,--no-whole-archive \
  -municode -mwindows \
  "$ROOT_DIR/pc-receiver/orion_display_pc.cpp" \
  -o "$OUT_EXE" \
  -lws2_32 -liphlpapi -lmfplat -lmf -lmfuuid -lstrmiids \
  -ld3d11 -ldxgi -lwinmm -lole32 -loleaut32 -lgdi32 -luser32 -lcomctl32 -luuid

ls -lh "$OUT_EXE"
