#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Builds the Android app (app/) into build/apk/rootspace.apk with the SDK's command line
# tools (no Gradle).
# Debuggable, so that run-as can put the firmware into its data directory.
set -e
cd "$(dirname "$0")/.."
SDK="${ANDROID_HOME:-$HOME/dev/env/android-sdk}"
JAR="$SDK/platforms/android-37.0/android.jar"
[ -f "$JAR" ] || JAR="$SDK/platforms/android-37/android.jar"
[ -f "$JAR" ] || { echo "Install Android SDK Platform 37" >&2; exit 1; }
BT_VERSION=
if [ -d "$SDK/build-tools" ]; then
  BT_VERSION="$(ls "$SDK/build-tools" | sort -V | tail -1)"
fi
[ -n "$BT_VERSION" ] || { echo "build-apk.sh: install Android SDK Build-Tools under $SDK/build-tools" >&2; exit 1; }
BT="$SDK/build-tools/$BT_VERSION"
# The Windows SDK ships Java wrappers as .bat and native tools as .exe.
tool() {
  for cand in "$BT/$1" "$BT/$1.bat" "$BT/$1.exe"; do
    if [ -f "$cand" ]; then printf '%s\n' "$cand"; return 0; fi
  done
  echo "build-apk.sh: missing $1 in $BT; install or repair Android SDK Build-Tools" >&2
  return 1
}
AAPT2="$(tool aapt2)"
D8="$(tool d8)"
ZIPALIGN="$(tool zipalign)"
APKSIGNER="$(tool apksigner)"
O=build/apk
# The version, from git: the name is the last tag's ("v0.3" makes 0.3), with what came after
# it as git describe says it ("0.3-2-gabc1234", "-dirty" with uncommitted changes); the code
# is the number of commits, which only grows. Without git (a source archive) VERSION_NAME and
# VERSION_CODE give them.
if [ -z "$VERSION_NAME" ]; then
  VERSION_NAME="$(git describe --tags --match 'v[0-9]*' --dirty 2>/dev/null | sed 's/^v//')"
  [ -n "$VERSION_NAME" ] || { VERSION_NAME=0.0-unknown; echo "build-apk.sh: no git tag: version $VERSION_NAME"; }
fi
if [ -z "$VERSION_CODE" ]; then
  VERSION_CODE="$(git rev-list --count HEAD 2>/dev/null)" || VERSION_CODE=
  [ -n "$VERSION_CODE" ] || { VERSION_CODE=1; echo "build-apk.sh: no git history: version code 1"; }
fi
# The zip of the APK's entries; without it nothing can be added to base.apk.
command -v zip >/dev/null || { echo "build-apk.sh: no zip: it packs the APK (install zip, or zip.exe on Windows)"; exit 1; }
rm -rf "$O" && mkdir -p "$O/classes" "$O/hidden-classes" "$O/dex" "$O/gen"
"$AAPT2" compile --dir app/res -o "$O/res.zip"
"$AAPT2" link --debug-mode -o "$O/base.apk" -I "$JAR" --manifest app/AndroidManifest.xml --java "$O/gen" \
  --version-code "$VERSION_CODE" --version-name "$VERSION_NAME" "$O/res.zip"
if [ -d app/hidden-api ]; then
  javac --release 8 -Xlint:-options -cp "$JAR" -d "$O/hidden-classes" $(find app/hidden-api -name '*.java')
fi
JAVAC_CP="$JAR:$O/hidden-classes"
# A runtime jar's name may hold a space: the glob is a list of paths, while `for rj in $RUNTIME_JARS`
# would split such a name in two.
for rj in app/libs/runtime/*.jar; do
  [ -f "$rj" ] || continue
  JAVAC_CP="$JAVAC_CP:$rj"
done
javac --release 8 -Xlint:-options -cp "$JAVAC_CP" -d "$O/classes" $(find app/src "$O/gen" -name '*.java')
# d8 reads a file of its own arguments, which keeps the command line short: where the SDK's
# wrapper is a batch file, the shell hands it to cmd.exe, which limits what a command line
# may carry, and the app's classes are more than that.
find "$O/classes" -name '*.class' > "$O/dex-args.txt"
for rj in app/libs/runtime/*.jar; do
  [ -f "$rj" ] || continue
  printf '%s\n' "$rj" >> "$O/dex-args.txt"
done
"$D8" --lib "$JAR" --min-api 26 --output "$O/dex" "@$O/dex-args.txt"
# The SDK's dexdump reads the dex back; Windows ships it as dexdump.exe, which `-x` does not
# accept, so the leak check below would silently not run there.
DEXDUMP=
for cand in "$BT/dexdump" "$BT/dexdump.exe"; do
  if [ -f "$cand" ]; then DEXDUMP="$cand"; break; fi
done
# D8 can split a large app across classes.dex, classes2.dex, ... (native since API 21).
for dex in "$O"/dex/classes*.dex; do
  if [ -n "$DEXDUMP" ] && "$DEXDUMP" "$dex" | grep -qE "Class descriptor.*Landroid/(net/wifi/IWifiManager|bluetooth/IBluetoothManager|app/IActivityManager)"; then
    echo "build-apk.sh: compile-only hidden-api stub leaked into ${dex##*/}" >&2
    exit 1
  fi
done
(cd "$O/dex" && zip -q -j ../base.apk classes*.dex)
mkdir -p "$O/lib/arm64-v8a"
NDK="${ANDROID_NDK:-$SDK/ndk/29.0.14206865}"
CC="$NDK/toolchains/llvm/prebuilt/$(ls "$NDK/toolchains/llvm/prebuilt" | head -1)/bin/aarch64-linux-android29-clang"
"$CC" -O2 -Wall -Wextra -shared -fPIC -o "$O/lib/arm64-v8a/librootspacepanel.so" app/jni/display.c app/jni/video.c \
  -landroid -lnativewindow -ljnigraphics -llog -ldl
"$CC" -O2 -Wall -Wextra -fPIE -pie -o "$O/lib/arm64-v8a/librootspacekeygrab.so" app/jni/keygrab.c
# Native Linux runtime host display/input relay (linux/display/rootspace-linux-display.c).
"$CC" -O3 -march=armv8-a -fomit-frame-pointer -Wall -Wextra -std=c11 -fPIE -pie -o "$O/lib/arm64-v8a/liblinuxdisplay.so" \
  linux/display/rootspace-linux-display.c linux/display/audio-relay.c -pthread -landroid
LINUX_LIBS="lib/arm64-v8a/liblinuxdisplay.so"
for lbin in liblinuxbridge.so liblinuxwlhost.so libproot.so libprootloader.so; do
  if [ -f "build/linux/$lbin" ]; then
    cp "build/linux/$lbin" "$O/lib/arm64-v8a/$lbin"
    LINUX_LIBS="$LINUX_LIBS lib/arm64-v8a/$lbin"
  fi
done
(cd "$O" && zip -q base.apk lib/arm64-v8a/librootspacepanel.so lib/arm64-v8a/librootspacekeygrab.so $LINUX_LIBS)
if [ -f app/libs/LICENSES.txt ]; then
  mkdir -p "$O/assets"
  cat app/libs/LICENSES.txt >> "$O/assets/NOTICES.txt"
  (cd "$O" && zip -q base.apk assets/NOTICES.txt)
fi
# The app's own license, for the settings' license page.
mkdir -p "$O/assets" && cp LICENSE "$O/assets/LICENSE"
(cd "$O" && zip -q base.apk assets/LICENSE)
# Tag names and overridden version names can hide the packaging revision.
# Exclude all tags so even an exact tag gives the full object ID. An unpacked
# archive inside another checkout must not pick up its parent's revision.
if [ -e .git ] && revision=$(git describe --always --exclude='*' --abbrev=64 --dirty 2>/dev/null); then
  printf '%s\n' "$revision" > "$O/assets/revision.txt"
  (cd "$O" && zip -q base.apk assets/revision.txt)
fi
"$ZIPALIGN" -f 4 "$O/base.apk" "$O/aligned.apk"
# One signing key for every build, so a new build installs over the last one.
KS=build/debug.keystore
[ -f "$KS" ] || keytool -genkeypair -keystore "$KS" -storepass android -keypass android -alias debug -keyalg RSA \
  -keysize 2048 -validity 10000 -dname "CN=Rootspace debug" >/dev/null 2>&1
"$APKSIGNER" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android --out "$O/rootspace.apk" "$O/aligned.apk"
ls -l "$O/rootspace.apk"
echo "build-apk.sh: version $VERSION_NAME ($VERSION_CODE)"
