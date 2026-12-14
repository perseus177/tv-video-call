#!/usr/bin/env bash
# Zostaví knižnicu webrtc-audio-processing (AEC3, NS, AGC2) pre Android a nakopíruje
# statické knižnice + hlavičky do app/src/main/cpp/prebuilt/<ABI>/.
# Potrebné: Android SDK s NDK 27.2.12479018, python3-venv (meson, ninja).
# Použitie: ANDROID_SDK=~/android-capture/sdk scripts/build-aec3.sh
set -euo pipefail
SDK="${ANDROID_SDK:?nastav ANDROID_SDK}"
NDK="$SDK/ndk/27.2.12479018"
API=26
WORK="${WORK:-$HOME/aec-build}"
TAG=v1.3
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
T="$NDK/toolchains/llvm/prebuilt/linux-x86_64"

mkdir -p "$WORK" && cd "$WORK"
[ -d webrtc-audio-processing ] || git clone -q https://gitlab.freedesktop.org/pulseaudio/webrtc-audio-processing.git
git -C webrtc-audio-processing checkout -q "$TAG"
[ -d mesonenv ] || { python3 -m venv mesonenv && mesonenv/bin/pip install -q meson ninja; }
export PATH="$WORK/mesonenv/bin:$PATH"

build_abi() {
  local abi=$1 triple=$2 family=$3 cpu=$4
  cat > "cross-$abi.txt" <<X
[binaries]
c = '$T/bin/${triple}${API}-clang'
cpp = '$T/bin/${triple}${API}-clang++'
ar = '$T/bin/llvm-ar'
strip = '$T/bin/llvm-strip'
[built-in options]
c_args = ['-fPIC', '-fvisibility=hidden', '-ffunction-sections', '-fdata-sections']
cpp_args = ['-fPIC', '-fvisibility=hidden', '-fvisibility-inlines-hidden', '-ffunction-sections', '-fdata-sections']
[host_machine]
system = 'android'
cpu_family = '$family'
cpu = '$cpu'
endian = 'little'
X
  rm -rf "build-$abi" "install-$abi"
  meson setup "build-$abi" webrtc-audio-processing --cross-file "cross-$abi.txt" --buildtype=release \
    -Ddefault_library=static -Dgnustl=disabled -Dneon=yes --prefix="$WORK/install-$abi" >/dev/null
  ninja -C "build-$abi" >/dev/null
  ninja -C "build-$abi" install >/dev/null
  local out="$ROOT/app/src/main/cpp/prebuilt/$abi"
  rm -rf "$out" && mkdir -p "$out/lib"
  cp -r "$WORK/install-$abi/include" "$out/include"
  # Meson robí „tenké“ archívy (len odkazy na .o) → zlúčime všetko do jedného plného archívu
  # libaec3_all.a (MRI skript llvm-ar načíta členy tenkých archívov podľa ich umiestnenia).
  local AR="$T/bin/llvm-ar"
  {
    echo "CREATE $out/lib/libaec3_all.a"
    echo "ADDLIB $WORK/build-$abi/webrtc/modules/audio_processing/libwebrtc-audio-processing-1.a"
    find "$WORK/build-$abi/subprojects" -name 'libabsl_*.a' | sort | sed 's/^/ADDLIB /'
    echo "SAVE"
    echo "END"
  } | "$AR" -M
  "$AR" t "$out/lib/libaec3_all.a" | wc -l | xargs echo "  objektov v libaec3_all.a:"
  echo "OK $abi -> $out ($(ls "$out/lib" | wc -l) knižníc)"
}

build_abi arm64-v8a aarch64-linux-android aarch64 armv8-a
# 32-bit ARM (staršie/lacnejšie Android TV, napr. Xiaomi Mi TV 4S, mnohé Philips)
build_abi armeabi-v7a armv7a-linux-androideabi arm armv7-a
