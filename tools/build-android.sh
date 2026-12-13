#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-only
set -euo pipefail
cd "$(dirname "$0")/.."
: "${ANDROID_HOME:?Set ANDROID_HOME to the Android SDK directory}"
export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-$ANDROID_HOME/ndk/27.2.12479018}"
bin="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64"
app=src/android/app; cpp=$app/src/main/cpp; out=$app/src/main/jniLibs/arm64-v8a
for tool in go gomobile node curl java aarch64-linux-musl-gcc; do
  command -v "$tool" >/dev/null || { echo "Missing: $tool (see BUILDING.md)" >&2; exit 1; }
done
[[ -x $bin/bin/clang ]] || { echo 'Android NDK r27c required' >&2; exit 1; }
node tools/prepare.cjs "$@"
mkdir -p "$out" "$app/libs"
# The three installed executables must work without an Alpine installation.
for pair in "$cpp/minis_chroot.c:minischroot" "$cpp/phone_cli.c:phonecli" 'tools/native/launch.c:agent_exec'; do
  aarch64-linux-musl-gcc -std=c11 -Wall -Wextra -Werror -Os -static-pie -fPIE -fstack-protector-strong \
    -Wl,-z,max-page-size=65536,-z,relro,-z,now -s "${pair%:*}" -o "$out/lib${pair#*:}.so"
done
"$bin/bin/clang" --target=aarch64-linux-android26 -fPIE -pie -std=c11 -Os -fstack-protector-strong \
  -D_FORTIFY_SOURCE=2 -Wl,-z,max-page-size=65536,-z,relro,-z,now -s tools/native/dns.c -o "$out/libagent_dns.so"
for pair in 'minis_crash_handler:crash_handler.cpp' 'jieba_jni:jieba_jni.cpp' 'pty_bridge:pty_bridge.c' 'minis_fsops:fsops.c'; do
  lib="lib${pair%:*}.so"; src=${pair#*:}; cc=clang; extra=()
  if [[ $src == *.cpp ]]; then cc=clang++; extra=(-std=c++17 -I"$cpp/cppjieba/include"); fi
  "$bin/bin/$cc" --target=aarch64-linux-android26 -fPIC -O2 -shared -Wl,-z,max-page-size=16384 \
    "-Wl,-soname,$lib" "${extra[@]}" "$cpp/$src" -llog -o "$out/$lib"
done
cp "$bin/sysroot/usr/lib/aarch64-linux-android/libc++_shared.so" "$out/"
bash deps/build_rclone_android.sh
cp deps/build/rclone/rclone.aar "$app/libs/rclone.aar"
cd src/android
./gradlew --no-daemon --max-workers=2 -Dorg.gradle.jvmargs='-Xmx3700m -XX:ActiveProcessorCount=3 -Dfile.encoding=UTF-8' \
  -Pkotlin.compiler.execution.strategy=in-process :app:assembleGithubRelease
