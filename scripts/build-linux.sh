#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
#
# Builds the native Linux runtime components for Android arm64 into build/linux/:
#   - liblinuxdisplay.so   Android host PanelLink <-> shared fb0.raw + input.sock relay
#   - liblinuxbridge.so    Arch Linux ARM guest console + Xvfb/XTest bridge (glibc)
#   - libproot.so          PRoot rootfs isolator (built from pinned termux/proot)
#   - libprootloader.so    PRoot ELF loader companion
#
# Requires: Android NDK (ANDROID_HOME / ANDROID_NDK).
# Optional: aarch64-linux-gnu-gcc (to build liblinuxbridge.so), git/make/python3 (for proot).
set -e
cd "$(dirname "$0")/.."

SDK="${ANDROID_HOME:-$HOME/dev/env/android-sdk}"
NDK="${ANDROID_NDK:-$SDK/ndk/29.0.14206865}"
HOST_TAG="$(ls "$NDK/toolchains/llvm/prebuilt" | head -1)"
TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/$HOST_TAG/bin"
CC="$TOOLCHAIN/aarch64-linux-android29-clang"
AR="$TOOLCHAIN/llvm-ar"
STRIP="$TOOLCHAIN/llvm-strip"

OUT=build/linux
mkdir -p "$OUT"

echo "== Building liblinuxdisplay.so (Android NDK arm64)"
"$CC" -O3 -march=armv8-a -fomit-frame-pointer -Wall -Wextra -std=c11 -fPIE -pie \
  -o "$OUT/liblinuxdisplay.so" \
  linux/display/rootspace-linux-display.c linux/display/audio-relay.c \
  -pthread -landroid
"$STRIP" "$OUT/liblinuxdisplay.so"

# Guest-side bridge runs inside Arch Linux ARM (glibc) so dlopen("libX11.so.6") works.
if command -v aarch64-linux-gnu-gcc >/dev/null 2>&1; then
  echo "== Building liblinuxbridge.so (glibc arm64)"
  aarch64-linux-gnu-gcc -O3 -march=armv8-a -fomit-frame-pointer -Wall -Wextra -std=c11 \
    -o "$OUT/liblinuxbridge.so" \
    linux/guest/rootspace-linux-bridge.c linux/guest/rootspace-logind.c \
    -lpthread -ldl
  aarch64-linux-gnu-strip "$OUT/liblinuxbridge.so" 2>/dev/null || true
elif [ "$(uname -m)" = "aarch64" ] && [ -f /lib/aarch64-linux-gnu/libc.so.6 ] && command -v gcc >/dev/null 2>&1; then
  echo "== Building liblinuxbridge.so (native glibc aarch64)"
  gcc -O3 -march=armv8-a -fomit-frame-pointer -Wall -Wextra -std=c11 \
    -o "$OUT/liblinuxbridge.so" \
    linux/guest/rootspace-linux-bridge.c linux/guest/rootspace-logind.c \
    -lpthread -ldl
else
  echo "build-linux.sh: skipping liblinuxbridge.so (install gcc-aarch64-linux-gnu)"
fi

# Wayland host (glibc), an experiment that the app does not start yet. See docs/wayland-host.md.
WL_LIBDIR=/usr/lib/aarch64-linux-gnu/pkgconfig:/usr/share/pkgconfig
if command -v aarch64-linux-gnu-gcc >/dev/null 2>&1 && command -v wayland-scanner >/dev/null 2>&1 &&
   PKG_CONFIG_LIBDIR=$WL_LIBDIR pkg-config --exists wayland-server xkbcommon wayland-protocols; then
  echo "== Building liblinuxwlhost.so (glibc arm64)"
  PKG_CONFIG_LIBDIR=$WL_LIBDIR sh scripts/build-wlhost.sh aarch64-linux-gnu-gcc "$OUT/liblinuxwlhost.so"
else
  echo "build-linux.sh: skipping liblinuxwlhost.so (install arm64 libwayland-dev and libxkbcommon-dev)"
fi

# PRoot + libtalloc (GPL-2.0-or-later, GPL-3.0 compatible) with seccomp acceleration.
if [ "${BUILD_PROOT:-1}" = "1" ] && command -v git >/dev/null 2>&1 && command -v make >/dev/null 2>&1; then
  SRC=work/src/linux
  mkdir -p "$SRC"
  TALLOC_VER="2.4.2"
  TALLOC_DIR="$SRC/talloc-$TALLOC_VER"
  TALLOC_OUT="$PWD/$OUT/talloc"
  PROOT_DIR="$SRC/proot"

  if [ ! -f "$TALLOC_OUT/lib/libtalloc.a" ]; then
    echo "== Building libtalloc $TALLOC_VER (static arm64-v8a)"
    if [ ! -d "$TALLOC_DIR" ]; then
      curl -fsSL "https://www.samba.org/ftp/talloc/talloc-$TALLOC_VER.tar.gz" | tar -xz -C "$SRC"
    fi
    mkdir -p "$TALLOC_OUT/include" "$TALLOC_OUT/replace_inc" "$TALLOC_OUT/lib"
    cp "$TALLOC_DIR/talloc.h" "$TALLOC_OUT/include/"
    cat > "$TALLOC_OUT/replace_inc/replace.h" <<'EOF'
#ifndef _ROOTSPACE_TALLOC_REPLACE_H
#define _ROOTSPACE_TALLOC_REPLACE_H
#define _GNU_SOURCE 1
#include <stdio.h>
#include <stdlib.h>
#include <stdint.h>
#include <stdbool.h>
#include <stdarg.h>
#include <string.h>
#include <strings.h>
#include <unistd.h>
#include <errno.h>
#include <limits.h>
#include <sys/types.h>
#ifndef MIN
#define MIN(a,b) ((a)<(b)?(a):(b))
#endif
#ifndef MAX
#define MAX(a,b) ((a)>(b)?(a):(b))
#endif
#ifndef __location__
#define __TALLOC_STRING_LINE1__(s) #s
#define __TALLOC_STRING_LINE2__(s) __TALLOC_STRING_LINE1__(s)
#define __location__ __FILE__ ":" __TALLOC_STRING_LINE2__(__LINE__)
#endif
#ifndef HAVE_STRNLEN
#define HAVE_STRNLEN 1
#endif
#ifndef HAVE_SYS_AUXV_H
#define HAVE_SYS_AUXV_H 1
#endif
#ifndef HAVE_GETAUXVAL
#define HAVE_GETAUXVAL 1
#endif
#ifndef HAVE_VA_COPY
#define HAVE_VA_COPY 1
#endif
#ifndef HAVE_STRERROR_R
#define HAVE_STRERROR_R 1
#endif
#ifndef HAVE_DECL_STRERROR_R
#define HAVE_DECL_STRERROR_R 1
#endif
#ifndef TALLOC_BUILD_VERSION_MAJOR
#define TALLOC_BUILD_VERSION_MAJOR 2
#define TALLOC_BUILD_VERSION_MINOR 4
#define TALLOC_BUILD_VERSION_RELEASE 2
#endif
#endif
EOF
    "$CC" -O2 -fPIC \
      -I"$TALLOC_OUT/replace_inc" -I"$TALLOC_OUT/include" -I"$TALLOC_DIR" \
      -DHAVE_STRNLEN=1 -DHAVE_CONSTRUCTOR_ATTRIBUTE=1 \
      -DHAVE_DESTRUCTOR_ATTRIBUTE=1 -DHAVE_VA_COPY=1 \
      -c "$TALLOC_DIR/talloc.c" -o "$OUT/talloc.o"
    "$AR" rcs "$TALLOC_OUT/lib/libtalloc.a" "$OUT/talloc.o"
    rm -f "$OUT/talloc.o"
  fi

  if [ ! -d "$PROOT_DIR/.git" ]; then
    echo "== Cloning termux/proot"
    git clone --depth 1 https://github.com/termux/proot.git "$PROOT_DIR"
  fi

  echo "== Building libproot.so & libprootloader.so (Android NDK arm64)"
  make -C "$PROOT_DIR/src" clean >/dev/null 2>&1 || true
  # Build loader first with clean freestanding flags, then proot with -fPIE and static talloc.
  make -C "$PROOT_DIR/src" -j"$(nproc 2>/dev/null || echo 4)" \
    CC="$CC" \
    OBJCOPY="$TOOLCHAIN/llvm-objcopy" \
    OBJDUMP="$TOOLCHAIN/llvm-objdump" \
    STRIP="$STRIP" \
    V=1 \
    loader/loader
  CPPFLAGS="-I$TALLOC_OUT/include -D_FILE_OFFSET_BITS=64 -D_GNU_SOURCE -DARG_MAX=131072" \
  CFLAGS="-O2 -Wall -fPIE -Wno-deprecated-declarations -Wno-unused-function" \
  LDFLAGS="-pie -L$TALLOC_OUT/lib -ltalloc -Wl,-z,noexecstack" \
  make -C "$PROOT_DIR/src" -j"$(nproc 2>/dev/null || echo 4)" \
    CC="$CC" \
    OBJCOPY="$TOOLCHAIN/llvm-objcopy" \
    OBJDUMP="$TOOLCHAIN/llvm-objdump" \
    STRIP="$STRIP" \
    PROOT_UNBUNDLE_LOADER="$OUT" \
    V=1 \
    proot
  cp "$PROOT_DIR/src/proot" "$OUT/libproot.so"
  cp "$PROOT_DIR/src/loader/loader" "$OUT/libprootloader.so"
  "$STRIP" "$OUT/libproot.so" "$OUT/libprootloader.so" 2>/dev/null || true
else
  echo "build-linux.sh: skipping proot (set BUILD_PROOT=1 with git and make)"
fi

ls -lh "$OUT"/lib*.so 2>/dev/null || true
