#!/usr/bin/env bash
# Builds the on-device dictation libraries into app/src/main/jniLibs/arm64-v8a (gitignored):
# whisper.cpp at a pinned commit + the *.patch here (flash-attn KV views, NPU session release), the ggml Hexagon NPU backend and its DSP skels
# (libggml-htp-v73…v81), and the JNI bridge libikowhisper.so. Needs podman or docker: the Qualcomm toolchain image
# carries the NDK and the Hexagon SDK. Without these libraries the app still builds; the mic then uses Google's recognizer.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
app=$(cd "$here/../../app" && pwd)
WHISPER_COMMIT=140136e
IMAGE=ghcr.io/snapdragon-toolchain/arm64-android:v0.8
src=${WHISPER_SRC:-$HOME/.cache/ikohub/whisper.cpp}
run=$(command -v podman || command -v docker) || { echo "need podman or docker" >&2; exit 1; }

if [ ! -d "$src/.git" ]; then
    git clone -q https://github.com/ggml-org/whisper.cpp "$src"
fi
git -C "$src" fetch -q origin "$WHISPER_COMMIT" 2>/dev/null || git -C "$src" fetch -q origin
git -C "$src" checkout -q -f "$WHISPER_COMMIT"
for p in "$here"/*.patch; do git -C "$src" apply "$p"; done

out=$here/build
uid=(); [ "$(basename "$run")" = podman ] && uid=(--userns=keep-id)
"$run" run --rm "${uid[@]}" -u "$(id -u):$(id -g)" -v "$here:/native:Z" -v "$src:/whisper:Z" --platform linux/amd64 "$IMAGE" bash -c '
set -e
FLAGS="-march=armv8.7a+fp16+dotprod+i8mm -fvectorize -ffp-model=fast -fno-finite-math-only -D_GNU_SOURCE"
cmake -S /native -B /native/build -G Ninja -DCMAKE_BUILD_TYPE=Release -DWHISPER_SRC=/whisper \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-31 \
  -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_ROOT/build/cmake/android.toolchain.cmake" \
  -DCMAKE_C_FLAGS="$FLAGS" -DCMAKE_CXX_FLAGS="$FLAGS" \
  -DHEXAGON_SDK_ROOT="$HEXAGON_SDK_ROOT" -DHEXAGON_TOOLS_ROOT="$HEXAGON_TOOLS_ROOT" -DPREBUILT_LIB_DIR=android_aarch64
cmake --build /native/build -j"$(nproc)"
mkdir -p /native/build/libs && rm -f /native/build/libs/*.so
find /native/build -name "*.so" -not -path "*/libs/*" -exec cp {} /native/build/libs/ \;
strip=$ANDROID_NDK_ROOT/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip
for f in /native/build/libs/*.so; do case $(basename "$f") in libggml-htp-*) ;; *) "$strip" --strip-unneeded "$f" ;; esac; done
'
git -C "$src" checkout -q -f "$WHISPER_COMMIT"   # leave the cache clean for the next apply

dst=$app/src/main/jniLibs/arm64-v8a
mkdir -p "$dst" && rm -f "$dst"/*.so
cp "$out"/libs/*.so "$dst"/
ls -la "$dst"
