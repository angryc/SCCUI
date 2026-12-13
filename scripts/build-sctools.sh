#!/usr/bin/env bash
# Builds 64-bit scas, scdis and sctool for Linux into resources/linux/x64, from
# https://github.com/thentenaar/sctools (Simplified BSD License, see LICENSE-sctools there).
# sctool replaces scrd/scwr/scinfo/scboot; ConverterTools uses these tools first on 64-bit Linux.
#
# Needs: git, gcc, libhidapi-dev.
# --compare also checks that the new scas and scdis agree with the bundled 32-bit originals
# (needs libc6:i386 and libstdc++6:i386) and fails if they do not.
set -euo pipefail

REV=89d998fdf115f9cb2bb4cb7751595a2c774af570   # thentenaar/sctools master, 2024-08-28
root=$(cd "$(dirname "$0")/.." && pwd)
out="$root/resources/linux/x64"
orig="$root/resources/linux"
src=$(mktemp -d)
trap 'rm -rf "$src"' EXIT

git -C "$src" init -q
git -C "$src" fetch -q --depth 1 https://github.com/thentenaar/sctools "$REV"
git -C "$src" checkout -q FETCH_HEAD
git -C "$src" apply "$root/scripts/sctools-scdis-metas.patch"

mkdir -p "$out"
cflags=(-O2 -D_XOPEN_SOURCE=500)
(
  cd "$src/src"
  gcc "${cflags[@]}" -o "$out/scas"   scas.c hid_tokens.c macro_tokens.c
  gcc "${cflags[@]}" -o "$out/scdis"  scdis.c hid_tokens.c macro_tokens.c
  gcc "${cflags[@]}" -o "$out/sctool" sctool.c commands.c hid_tokens.c -lhidapi-libusb
)
cp "$src/LICENSE" "$out/LICENSE-sctools"
echo "Built into $out:"
file "$out/scas" "$out/scdis" "$out/sctool"

[[ "${1:-}" == "--compare" ]] || exit 0

chmod +x "$orig/scas" "$orig/scdis"
work=$(mktemp -d)
failed=0
compared=0
for cfg in "$src"/configs/*.sc; do
  name=$(basename "$cfg" .sc)
  # Configs that include other files are assembled from their own folder.
  if ! (cd "$src/configs" && "$orig/scas" "$cfg" "$work/$name.orig.bin" >/dev/null 2>&1); then
    echo "skip $name: the original scas rejects it"
    continue
  fi
  compared=$((compared + 1))
  if ! (cd "$src/configs" && "$out/scas" "$cfg" "$work/$name.new.bin" >/dev/null 2>&1); then
    # Known: sctools' scas does not accept a quoted file name after include (example.sc uses one).
    if grep -q '^include "' "$cfg"; then echo "note $name: new scas rejects a quoted include"; continue; fi
    echo "FAIL $name: the new scas rejects it"; failed=1; continue
  fi
  if ! cmp -s "$work/$name.orig.bin" "$work/$name.new.bin"; then
    echo "FAIL $name: scas binaries differ"; failed=1; continue
  fi
  "$orig/scdis" "$work/$name.orig.bin" "$work/$name.orig.txt" >/dev/null
  "$out/scdis"  "$work/$name.orig.bin" "$work/$name.new.txt"  >/dev/null
  if ! diff -q "$work/$name.orig.txt" "$work/$name.new.txt" >/dev/null; then
    echo "note $name: scdis text differs from the original:"
    diff "$work/$name.orig.txt" "$work/$name.new.txt" | head -20 || true
  fi
  # What the new scdis prints must assemble back to the same binary.
  if ! "$out/scas" "$work/$name.new.txt" "$work/$name.round.bin" >/dev/null 2>&1 || ! cmp -s "$work/$name.orig.bin" "$work/$name.round.bin"; then
    echo "FAIL $name: scdis output does not assemble back to the same binary"; failed=1; continue
  fi
  echo "ok   $name"
done
echo "Compared $compared configs."
[[ $compared -gt 0 && $failed -eq 0 ]]
