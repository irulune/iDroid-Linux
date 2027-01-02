#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
#
# Builds linux/guest/rootspace-wlhost.c (glibc). Usage: build-wlhost.sh CC OUTPUT [CFLAGS...]
# Requires wayland-scanner, wayland-protocols, and libwayland and libxkbcommon development
# files for CC's target. Set PKG_CONFIG_LIBDIR when cross compiling.
set -e
cd "$(dirname "$0")/.."
CC="$1"
OUTPUT="$2"
shift 2

XML="$(pkg-config --variable=pkgdatadir wayland-protocols)/stable/xdg-shell/xdg-shell.xml"
GEN="$(mktemp -d)"
trap 'rm -rf "$GEN"' EXIT
wayland-scanner server-header "$XML" "$GEN/xdg-shell-server-protocol.h"
wayland-scanner private-code "$XML" "$GEN/xdg-shell.c"
# shellcheck disable=SC2046
"$CC" -O3 -Wall -Wextra -std=c11 "$@" -I"$GEN" \
  linux/guest/rootspace-wlhost.c "$GEN/xdg-shell.c" -o "$OUTPUT" \
  $(pkg-config --cflags --libs wayland-server xkbcommon)
