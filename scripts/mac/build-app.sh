#!/bin/sh
# Builds Kiran Beam on macOS with a portable Temurin 17 JDK (never Homebrew OpenJDK).
# Deletes stale Compose runtime directories before invoking Gradle so packaged bundles stay clean.
#
#   scripts/mac/build-app.sh <gradle-task> <version> <variant>
set -eu

TASK=${1:?gradle task (e.g. :desktop:mac:createReleaseDistributable)}
VERSION=${2:?version (e.g. 1.9.1)}
VARIANT=${3:?variant (prod or dev)}

ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/../.." && pwd)

TEMURIN_HOME=""
if [ -n "${KS_TEMURIN_17_HOME:-}" ]; then
    TEMURIN_HOME=$KS_TEMURIN_17_HOME
    if [ ! -x "$TEMURIN_HOME/bin/java" ]; then
        echo "ERROR: KS_TEMURIN_17_HOME does not contain bin/java: $TEMURIN_HOME" >&2
        exit 1
    fi
else
    for candidate in \
        "$HOME/ks-build-tools/temurin-17.jdk/Contents/Home" \
        "/Library/Java/JavaVirtualMachines/temurin-17.jdk/Contents/Home" \
        "$HOME/Library/Java/JavaVirtualMachines/temurin-17.jdk/Contents/Home"; do
        if [ -x "$candidate/bin/java" ]; then
            TEMURIN_HOME=$candidate
            break
        fi
    done
fi

if [ -z "$TEMURIN_HOME" ]; then
    echo "ERROR: Temurin 17 JDK not found. Set KS_TEMURIN_17_HOME or install Temurin 17 under \$HOME/ks-build-tools/temurin-17.jdk, /Library/Java/JavaVirtualMachines/temurin-17.jdk, or \$HOME/Library/Java/JavaVirtualMachines/temurin-17.jdk." >&2
    exit 1
fi

REAL_JDK=$(CDPATH= cd -- "$TEMURIN_HOME" && pwd -P)
case "$REAL_JDK" in
    /opt/homebrew/*|/usr/local/*)
        echo "ERROR: refusing non-Temurin JDK under $REAL_JDK" >&2
        exit 1
        ;;
esac

JAVA_INFO=$("$TEMURIN_HOME/bin/java" -version 2>&1 || true)
RELEASE_INFO=""
if [ -f "$TEMURIN_HOME/release" ]; then
    RELEASE_INFO=$(cat "$TEMURIN_HOME/release")
fi

if ! printf '%s\n' "$JAVA_INFO" | grep -qE 'version "17([."]|$)'; then
    echo "ERROR: expected Java 17 at $TEMURIN_HOME, got:" >&2
    echo "$JAVA_INFO" >&2
    exit 1
fi

if ! printf '%s\n%s\n' "$JAVA_INFO" "$RELEASE_INFO" | grep -qiE 'Temurin|Eclipse Adoptium'; then
    echo "ERROR: refusing non-Temurin JDK at $TEMURIN_HOME:" >&2
    echo "$JAVA_INFO" >&2
    exit 1
fi

BAD_DYLIBS=$(find "$TEMURIN_HOME" -type f -name '*.dylib' | sort | while IFS= read -r lib; do
    otool -L "$lib" | tail -n +2 | grep -E '/opt/homebrew/|/usr/local/' | while IFS= read -r ref; do
        echo "$lib -> $ref"
    done
done)
if [ -n "$BAD_DYLIBS" ]; then
    echo "ERROR: refusing JDK with non-system dylib links:" >&2
    echo "$BAD_DYLIBS" >&2
    exit 1
fi

rm -rf "$ROOT/desktop/mac/build/compose/tmp/main/runtime" \
       "$ROOT/desktop/mac/build/compose/tmp/main-release/runtime"

# Resolve ANDROID_HOME portably so Gradle finds the Android SDK in own-computer releases.
if [ -z "${ANDROID_HOME:-}" ]; then
    if [ -n "${ANDROID_SDK_ROOT:-}" ] && [ -d "$ANDROID_SDK_ROOT" ]; then
        ANDROID_HOME=$ANDROID_SDK_ROOT
    else
        for sdk_cand in \
            "$HOME/Library/Android/sdk" \
            "/Users/Shared/Android/sdk" \
            "/opt/homebrew/share/android-commandlinetools"; do
            if [ -d "$sdk_cand" ]; then
                ANDROID_HOME=$sdk_cand
                break
            fi
        done
    fi
fi

if [ -z "${ANDROID_HOME:-}" ] || [ ! -d "$ANDROID_HOME" ]; then
    echo "ERROR: Android SDK not found. Set ANDROID_HOME or install the Android SDK at \$HOME/Library/Android/sdk." >&2
    exit 1
fi

export ANDROID_HOME
export ANDROID_SDK_ROOT="${ANDROID_SDK_ROOT:-$ANDROID_HOME}"
export JAVA_HOME="$TEMURIN_HOME"
export KS_BUILD_JAVA_HOME="$TEMURIN_HOME"
exec "$ROOT/gradlew" --no-daemon "$TASK" \
    -PversionName="$VERSION" \
    -PksVariant="$VARIANT" \
    -Porg.gradle.java.installations.auto-detect=false \
    -Porg.gradle.java.installations.fromEnv=KS_BUILD_JAVA_HOME \
    -Porg.gradle.java.installations.paths="$TEMURIN_HOME"
