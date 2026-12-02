#!/usr/bin/env bash
# Channel Logos release packager: runs unit tests, assembles the release APK and copies it
# (as the universal APK, with a SHA-256 checksum file) into dist/. Native code is only Compose's
# ~10 KB graphics-path library per ABI, so one APK serves every TV.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$ROOT_DIR"

# JDK 17–21: keep an existing JAVA_HOME, otherwise resolve one dynamically on macOS
if [[ -z "${JAVA_HOME:-}" && -x /usr/libexec/java_home ]]; then
    for v in 25 21 17; do
        if JAVA_HOME="$(/usr/libexec/java_home -v "$v" 2>/dev/null)"; then
            export JAVA_HOME
            break
        fi
        unset JAVA_HOME
    done
fi
if [[ -z "${JAVA_HOME:-}" ]]; then
    for candidate in \
        "/Applications/Android Studio.app/Contents/jbr/Contents/Home" \
        /Library/Java/JavaVirtualMachines/zulu-21.jdk/Contents/Home \
        /Library/Java/JavaVirtualMachines/zulu-17.jdk/Contents/Home \
        /opt/homebrew/opt/openjdk@21 \
        /opt/homebrew/opt/openjdk@17 \
        /opt/homebrew/opt/openjdk; do
        if [[ -d "$candidate" && -x "$candidate/bin/java" ]]; then
            export JAVA_HOME="$candidate"
            break
        fi
    done
fi
if [[ -z "${JAVA_HOME:-}" ]]; then
    echo "❌ JAVA_HOME is not set and no compatible JDK was found." >&2
    exit 1
fi
echo "☕ JAVA_HOME: $JAVA_HOME"

VERSION="$(sed -n 's/^[[:space:]]*versionName = "\(.*\)"/\1/p' app/build.gradle.kts)"
if [[ -z "$VERSION" ]]; then
    echo "❌ Could not read versionName from app/build.gradle.kts." >&2
    exit 1
fi
APK="app/build/outputs/apk/release/app-release.apk"

# Signing check: installed apps (and their in-app update) only accept a new version signed with the
# same key. release-cert.sha256 holds the expected certificate. A different key, a missing
# apksigner or a missing release-cert.sha256 stops the packaging before anything reaches dist/.
# Only for an intentional local test package: CHANNELLOGOS_ALLOW_UNVERIFIED_SIGNING=1 turns the
# stop into a warning and names the APK "…-UNVERIFIED.apk" so it cannot pass for a release.
ALLOW_UNVERIFIED="${CHANNELLOGOS_ALLOW_UNVERIFIED_SIGNING:-0}"
SIGNING_VERIFIED=0

# Newest apksigner of the SDK: ANDROID_HOME / ANDROID_SDK_ROOT, sdk.dir of local.properties, then the usual places.
find_apksigner() {
    local sdk found
    for sdk in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" \
        "$(sed -n 's/^sdk\.dir=//p' local.properties 2>/dev/null | head -n 1 || true)" \
        "$HOME/SDK/Android" "$HOME/Library/Android/sdk" "$HOME/Android/Sdk"; do
        [[ -n "$sdk" ]] || continue
        # "|| true": without a match ls fails, and under "set -euo pipefail" the script would die silently
        found="$(ls -d "$sdk"/build-tools/*/apksigner 2>/dev/null | sort -V | tail -n 1 || true)"
        if [[ -n "$found" ]]; then
            echo "$found"
            return 0
        fi
    done
    return 0
}

# Stops (exit 1) unless the unverified opt-out is set.
signing_problem() {
    if [[ "$ALLOW_UNVERIFIED" == "1" ]]; then
        echo "⚠️  $1"
        echo "⚠️  CHANNELLOGOS_ALLOW_UNVERIFIED_SIGNING=1: continuing with a TEST package that is NOT a release."
        return 0
    fi
    echo "❌ $1" >&2
    echo "❌ No release was packaged; dist/ was not changed. (Local test package only: CHANNELLOGOS_ALLOW_UNVERIFIED_SIGNING=1 ./package.sh)" >&2
    exit 1
}

check_release_signing() {
    local apk="$1"
    local expected actual apksigner
    expected="$(tr -d '[:space:]' < release-cert.sha256 2>/dev/null || true)"
    if [[ -z "$expected" ]]; then
        signing_problem "Signing not verified: release-cert.sha256 is missing or empty."
        return 0
    fi
    apksigner="$(find_apksigner)"
    if [[ -z "$apksigner" ]]; then
        signing_problem "Signing not verified: apksigner not found (set ANDROID_HOME or sdk.dir in local.properties; build-tools must be installed)."
        return 0
    fi
    actual="$("$apksigner" verify --print-certs "$apk" 2>/dev/null | sed -n 's/.*certificate SHA-256 digest: //p' | head -n 1 || true)"
    if [[ -n "$actual" && "$actual" == "$expected" ]]; then
        echo "🔏 Signing key matches release-cert.sha256 (${actual:0:16}…)."
        SIGNING_VERIFIED=1
        return 0
    fi
    cat <<WARN

⚠️⚠️⚠️  SIGNING KEY MISMATCH / İMZA ANAHTARI UYUŞMUYOR  ⚠️⚠️⚠️
   Expected / Beklenen : $expected
   This APK / Bu APK   : ${actual:-unknown}
   Devices that have the app signed with the expected key CANNOT update to this build, and the
   in-app update fails too. On those devices uninstall the app first, then install this version
   (the app's data and settings are removed).
   Beklenen anahtarla kurulu cihazlar bu sürüme GÜNCELLENEMEZ, uygulama içi güncelleme de çalışmaz.
   O cihazlarda uygulamayı önce kaldırın, sonra bu sürümü yeniden kurun (uygulama verileri silinir).
   To keep the key, build where ~/.signing/babadogan-tv-release.p12 and its Keychain password are set up (README, Release signing).

WARN
    signing_problem "The release APK is not signed with the key of release-cert.sha256."
}

echo "🧪 Running unit tests and building release v$VERSION..."
if [[ "$ALLOW_UNVERIFIED" == "1" ]]; then
    ./gradlew clean test assembleRelease
else
    # Gradle then fails instead of signing with the debug key when no release keystore is found
    CHANNELLOGOS_REQUIRE_RELEASE_KEY=1 ./gradlew clean test assembleRelease
fi

if [[ ! -f "$APK" ]]; then
    echo "❌ Expected output not found: $APK" >&2
    exit 1
fi

# Checked before anything is copied: a wrongly signed APK never reaches dist/ as a release
check_release_signing "$APK"

if [[ "$SIGNING_VERIFIED" == "1" ]]; then
    PACKAGE="channel-logos-v${VERSION}-universal-release.apk"
else
    PACKAGE="channel-logos-v${VERSION}-universal-UNVERIFIED.apk"
fi
rm -rf dist
mkdir -p dist
cp "$APK" "dist/$PACKAGE"
(cd dist && shasum -a 256 *.apk > SHA256SUMS)

if [[ "$SIGNING_VERIFIED" != "1" ]]; then
    echo "⚠️  TEST package (signing not verified), not a release:"
    (cd dist && ls -lh *.apk | awk '{print "   " $NF " (" $5 ")"}')
    exit 0
fi

echo "✅ Release package ready in dist/:"
(cd dist && ls -lh *.apk | awk '{print "   " $NF " (" $5 ")"}')
echo "   SHA256SUMS"
