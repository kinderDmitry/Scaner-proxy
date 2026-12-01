#!/usr/bin/env bash
set -euo pipefail

LIBBOX_VERSION="${LIBBOX_VERSION:-v1.14.6}"
ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-${ANDROID_HOME:?ANDROID_HOME is required}/ndk/28.0.13004108}"
SOURCE_DIR="${RUNNER_TEMP:-/tmp}/scaner-proxy-sing-box"

if ! command -v go >/dev/null 2>&1; then
  echo "Go toolchain is required" >&2
  exit 1
fi

if ! command -v java >/dev/null 2>&1 || ! java --version 2>&1 | grep -q "openjdk 17"; then
  echo "OpenJDK 17 is required to build libbox" >&2
  exit 1
fi

if [[ ! -f "$ANDROID_NDK_HOME/source.properties" ]]; then
  echo "Android NDK r28 not found at $ANDROID_NDK_HOME" >&2
  exit 1
fi

export ANDROID_NDK_HOME
export ANDROID_SDK_HOME="${ANDROID_HOME:?ANDROID_HOME is required}"
export NDK="$ANDROID_NDK_HOME"
export PATH="$PATH:$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin"

go install -v github.com/sagernet/gomobile/cmd/gomobile@v0.1.13
go install -v github.com/sagernet/gomobile/cmd/gobind@v0.1.13

rm -rf "$SOURCE_DIR"
git clone --depth 1 --branch "$LIBBOX_VERSION" https://github.com/SagerNet/sing-box.git "$SOURCE_DIR"

(
  cd "$SOURCE_DIR"
  go run -v ./cmd/internal/build_libbox -target android -platform android/arm64
)

mkdir -p app/libs
install -m 0644 "$SOURCE_DIR/libbox.aar" app/libs/libbox.aar

echo "Built libbox from SagerNet/sing-box $LIBBOX_VERSION"
echo "Go toolchain: $(go version)"
echo "AAR SHA-256: $(sha256sum app/libs/libbox.aar | awk '{print $1}')"
