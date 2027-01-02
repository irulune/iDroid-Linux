#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
#
# Runs rootspace-wlhost on this Linux machine, with rootful Xwayland on top, and checks the
# picture and the input. Needs the packages of build-wlhost.sh, plus Xwayland, xsetroot, xev
# and python3. Set CFLAGS=-fsanitize=address,undefined to check memory use.
set -e
cd "$(dirname "$0")/.."
T="$(mktemp -d)"
export XDG_RUNTIME_DIR="$T" ASAN_OPTIONS=detect_leaks=0
PIDS=
trap 'kill $PIDS 2>/dev/null || true; rm -rf "$T"' EXIT
# shellcheck disable=SC2086
sh scripts/build-wlhost.sh "${CC:-cc}" "$T/wlhost" $CFLAGS

# Stands in for liblinuxdisplay.so: writes an empty fb0.raw, then serves input.sock.
cat > "$T/host.py" <<'PY'
import os, socket, struct, sys, time
t = sys.argv[1]
open(t + "/fb0.raw", "wb").write(struct.pack("<10I24x", 0x42464C49, 1, 640, 360, 2560, 0, 0, 0, 0, 0)
                                 + bytes(640 * 360 * 4))
s = socket.socket(socket.AF_UNIX)
s.bind(t + "/input.sock")
s.listen(1)
c, _ = s.accept()
while not os.path.exists(t + "/go"):
    time.sleep(0.1)
def ev(kind, a=0, b=0, down=0, x=0, y=0, wy=0):
    c.sendall(struct.pack("<5I4fI", 0x4E494C49, kind, a, b, down, x, y, 0, wy, 0))
ev(2, 0, 0, x=0.5, y=0.5)
ev(2, 0, 2, x=0.5, y=0.5)
ev(5, wy=-2)
for page, usage in ((7, 4), (0xFF10, ord("B"))):
    for down in (1, 0):
        ev(1, page, usage, down)
time.sleep(30)
PY
python3 "$T/host.py" "$T" & PIDS="$PIDS $!"
sleep 0.5
"$T/wlhost" --fb "$T/fb0.raw" --input-socket "$T/input.sock" & WL=$!
PIDS="$PIDS $WL"
sleep 0.5
WAYLAND_DISPLAY=wayland-rootspace Xwayland :77 -shm -noreset -geometry 640x360 >"$T/x.log" 2>&1 &
PIDS="$PIDS $!"
sleep 1.5
export DISPLAY=:77

fail() { echo "FAIL: $1" >&2; exit 1; }

xsetroot -solid '#aa2200'
sleep 0.5
pixel="$(python3 -c 'import sys; print(open(sys.argv[1], "rb").read()[64:68].hex())' "$T/fb0.raw")"
[ "$pixel" = aa2200ff ] || fail "first pixel is $pixel, not aa2200ff"

stdbuf -oL xev -geometry 640x360+0+0 >"$T/xev.log" & PIDS="$PIDS $!"
sleep 0.5
touch "$T/go"
sleep 1.5
grep -q "button 1," "$T/xev.log" || fail "no tap"
[ "$(grep -A3 '^ButtonPress' "$T/xev.log" | grep -c 'button 5,')" = 2 ] || fail "scroll"
grep -q "keysym 0x61, a)" "$T/xev.log" || fail "no HID key"
grep -q "keysym 0x42, B)" "$T/xev.log" || fail "no soft keyboard text"
kill -0 "$WL" || fail "the host exited"
echo "PASS: picture, tap, scroll and keys"
