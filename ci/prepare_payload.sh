#!/usr/bin/env bash
# Packs the compiled runtime payload (dex) and native hook libraries into
# app/src/main/assets/cloneforge/ so the patcher can inject them into clone APKs.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
AAR_PAYLOAD="$ROOT/runtime-payload/build/outputs/aar/runtime-payload-release.aar"
AAR_NATIVE="$ROOT/native-bridge/build/outputs/aar/native-bridge-release.aar"
[ -f "$AAR_PAYLOAD" ] || { echo "runtime-payload AAR missing: $AAR_PAYLOAD" >&2; exit 1; }
[ -f "$AAR_NATIVE" ] || { echo "native-bridge AAR missing: $AAR_NATIVE" >&2; exit 1; }

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

ASSETS="$ROOT/app/src/main/assets/cloneforge"
rm -rf "$ASSETS"
mkdir -p "$ASSETS/native"

# 1. Extract payload classes.jar (+ lsplant java classes if present)
unzip -o -q "$AAR_PAYLOAD" classes.jar -d "$WORK/payload"
JARS=("$WORK/payload/classes.jar")
if unzip -o -q "$AAR_NATIVE" classes.jar -d "$WORK/native" 2>/dev/null; then
  [ -f "$WORK/native/classes.jar" ] && JARS+=("$WORK/native/classes.jar")
fi

# 2. Dexify with the D8 tool from the newest installed build-tools.
#    Invoking the D8 jar through java works on Linux, macOS and Windows
#    (Windows only ships d8.bat, which breaks on paths with spaces).
if [ -z "${ANDROID_HOME:-}" ] && [ -n "${ANDROID_SDK_ROOT:-}" ]; then
  ANDROID_HOME="$ANDROID_SDK_ROOT"
fi
[ -n "${ANDROID_HOME:-}" ] || { echo "ANDROID_HOME is not set" >&2; exit 1; }
ANDROID_JAR="$(ls -v "$ANDROID_HOME"/platforms/*/android.jar | tail -n1)"
D8_JAR="$(ls -v "$ANDROID_HOME"/build-tools/*/lib/d8.jar | tail -n1)"
mkdir -p "$WORK/dexout"
java -cp "$D8_JAR" com.android.tools.r8.D8 --release --lib "$ANDROID_JAR" \
  --output "$WORK/dexout" "${JARS[@]}"
mv "$WORK/dexout/classes.dex" "$ASSETS/runtime-payload.dex"

# 3. Copy native libs built by the native-bridge module (jni/* entries of the AAR).
unzip -o -q "$AAR_NATIVE" -d "$WORK/jniroot" || true
for abi_dir in "$WORK/jniroot"/jni/*/; do
  [ -d "$abi_dir" ] || continue
  abi="$(basename "$abi_dir")"
  mkdir -p "$ASSETS/native/$abi"
  cp "$abi_dir"/*.so "$ASSETS/native/$abi/"
done

# Ensure any local jniLibs are copied as well.
if [ -d "$ROOT/native-bridge/src/main/jniLibs" ]; then
  for abi_dir in "$ROOT/native-bridge/src/main/jniLibs"/*/; do
    [ -d "$abi_dir" ] || continue
    abi="$(basename "$abi_dir")"
    mkdir -p "$ASSETS/native/$abi"
    cp "$abi_dir"/*.so "$ASSETS/native/$abi/" 2>/dev/null || true
  done
fi

# 4. libcloneforge_core.so links against the prefab libraries from the
#    shadowhook and lsplant AARs. Android libraries do not bundle those into
#    their own AAR, so copy them from the Gradle cache (prefab libs per ABI).
GRADLE_HOME="${GRADLE_USER_HOME:-$HOME/.gradle}"
for mod in shadowhook lsplant; do
  aar="$(find "$GRADLE_HOME/caches/modules-2/files-2.1" -type f -name "$mod-*.aar" 2>/dev/null | head -n1 || true)"
  if [ -z "$aar" ]; then
    echo "WARNING: $mod AAR not found in Gradle cache; native hook may fail to load" >&2
    continue
  fi
  rm -rf "$WORK/$mod"
  unzip -o -q "$aar" -d "$WORK/$mod" || true
  for so in "$WORK/$mod"/prefab/modules/*/libs/android.*/*.so; do
    [ -f "$so" ] || continue
    abi="$(basename "$(dirname "$so")")"
    abi="${abi#android.}"
    case "$abi" in
      arm64-v8a|armeabi-v7a) ;;
      *) continue ;;
    esac
    mkdir -p "$ASSETS/native/$abi"
    cp "$so" "$ASSETS/native/$abi/"
  done
done

echo "payload assets:"
find "$ASSETS" -type f -exec ls -l {} \;
