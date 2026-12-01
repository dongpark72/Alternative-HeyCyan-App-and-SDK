#!/usr/bin/env bash
# Hosted (ubuntu-latest) debug APK build for CyanBridge, called by
# .github/workflows/android-debug-apk.yml.
#
# The build logic lives here on purpose: a GitHub App connection without the `workflows` permission
# cannot edit files under .github/workflows, so everything that may need fixing stays in this script.
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$repo_root"

# The GitHub-hosted ubuntu image ships the Android SDK; do not reinstall the cmdline tools through
# android-actions/setup-android (its `sdkmanager tools` step fails on current images).
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/usr/local/lib/android/sdk}}"
if [[ ! -d "$SDK" ]]; then
  echo "Android SDK not found at $SDK" >&2
  exit 1
fi
export ANDROID_HOME="$SDK"
export ANDROID_SDK_ROOT="$SDK"

SDKMANAGER="$(find "$SDK/cmdline-tools" -maxdepth 3 -name sdkmanager -type f 2>/dev/null | sort | tail -1)"
if [[ -z "$SDKMANAGER" ]]; then
  echo "sdkmanager not found under $SDK/cmdline-tools" >&2
  exit 1
fi

echo "== Toolchain"
echo "Java: $(java -version 2>&1 | head -1)"
echo "SDK: $SDK"
echo "sdkmanager: $SDKMANAGER"

echo "== Accept licenses"
yes | "$SDKMANAGER" --licenses > /dev/null 2>&1 || true

echo "== Install NDK/CMake (AGP installs the platform and build-tools itself)"
"$SDKMANAGER" --install "platform-tools" "ndk;27.2.12479018" "cmake;3.22.1"

echo "== Installed SDK packages"
"$SDKMANAGER" --list_installed | sed -n '1,40p'

cd android/CyanBridge

echo "== Shared protocol tests and debug APK"
./gradlew --no-daemon --stacktrace --max-workers=4 \
  :shared:portabilityTest \
  :app:assembleDebug

# The Live token routing, direct-key prefs and settings changes this fork adds are covered by app
# unit tests that the upstream self-hosted workflow does not run for the fork. Keep the gate narrow
# so an unrelated test elsewhere cannot block a field-test APK.
echo "== Live unit tests"
./gradlew --no-daemon --stacktrace --max-workers=4 \
  :app:testDebugUnitTest \
  --tests 'com.fersaiyan.cyanbridge.ai.live.GeminiLiveDirectPrefsTest' \
  --tests 'com.fersaiyan.cyanbridge.ai.live.GeminiLiveProtocolTest' \
  --tests 'com.fersaiyan.cyanbridge.ai.live.GeminiLiveSocketFailurePolicyTest' \
  --tests 'com.fersaiyan.cyanbridge.ai.live.LiveControlToolPolicyTest'

apk=app/build/outputs/apk/debug/app-debug.apk
echo "== APK"
ls -l "$apk"
aapt2="$(find "$SDK/build-tools" -maxdepth 2 -name aapt2 -type f | sort | tail -1)"
if [[ -n "$aapt2" ]]; then
  "$aapt2" dump badging "$apk" | sed -n '1,4p' || true
fi

# The debug APK is signed with the fixed tools/ci/debug.keystore so every field-test build has the
# same certificate and `adb install -r` upgrades in place. Print the signer so a run shows it, and
# fail if the build fell back to a generated debug key.
APKSIGNER="$(find "$SDK/build-tools" -maxdepth 2 -name apksigner -type f | sort | tail -1)"
if [[ -n "$APKSIGNER" ]]; then
  echo "== APK signer"
  "$APKSIGNER" verify --print-certs "$apk" | sed -n '1,4p'
  expected="d151e276f954c4da58ada824099af0367e1ae63dca018d2dfc39245e61fbf51f"
  certs="$("$APKSIGNER" verify --print-certs "$apk" | tr -d ':' | tr 'A-Z' 'a-z')"
  if [[ "$certs" != *"$expected"* ]]; then
    echo "The debug APK is not signed with tools/ci/debug.keystore (expected SHA-256 $expected)" >&2
    exit 1
  fi
fi
