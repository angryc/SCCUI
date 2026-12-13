#!/usr/bin/env bash
# Builds a 64-bit sctool for Linux into resources/linux/x64, from https://github.com/thentenaar/sctools
# (Simplified BSD License, copied as LICENSE-sctools). sctool's read/write/info/boot replace Soarer's
# 32-bit scrd/scwr/scinfo/scboot; ConverterTools uses it first on 64-bit Linux.
#
# Only sctool is taken from there. The scas and scdis in that repository are not used: in tests their
# scas crashed on a config the original accepts, and their scdis leaves out "ifset any", which changes
# what a config read from the converter means.
#
# Needs: git, gcc, libhidapi-dev.
set -euo pipefail

REV=89d998fdf115f9cb2bb4cb7751595a2c774af570   # thentenaar/sctools master, 2024-08-28
root=$(cd "$(dirname "$0")/.." && pwd)
out="$root/resources/linux/x64"
src=$(mktemp -d)
trap 'rm -rf "$src"' EXIT

git -C "$src" init -q
git -C "$src" fetch -q --depth 1 https://github.com/thentenaar/sctools "$REV"
git -C "$src" checkout -q FETCH_HEAD

mkdir -p "$out"
(
  cd "$src/src"
  gcc -O2 -D_XOPEN_SOURCE=500 -o "$out/sctool" sctool.c commands.c hid_tokens.c -lhidapi-libusb
)
cp "$src/LICENSE" "$out/LICENSE-sctools"
file "$out/sctool"
