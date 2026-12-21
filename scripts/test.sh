#!/usr/bin/env bash
set -euo pipefail

# Change directory to the root of the project
SCRIPT_PATH="$(cd "$(dirname "$0")" && pwd)/$(basename "$0")"
PROJECT_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$PROJECT_ROOT"

# Re-exec inside `nix develop path:./nix` on NixOS unless we are already inside the Android dev shell
in_nix_dev_shell() {
    [ -n "${JAVA_HOME:-}" ] &&
        [ -x "$JAVA_HOME/bin/jlink" ] &&
        [[ "${GRADLE_OPTS:-}" == *"android.aapt2FromMavenOverride="* ]]
}

if ! in_nix_dev_shell && command -v nix >/dev/null 2>&1; then
    exec nix develop path:./nix --command "$SCRIPT_PATH" "$@"
fi

echo "==> Running Android JVM unit tests..."
GRADLE_ARGS=(testDebugUnitTest --no-daemon --no-configuration-cache)
if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/jlink" ]; then
    GRADLE_ARGS+=(-Dorg.gradle.java.home="$JAVA_HOME" -Porg.gradle.java.installations.auto-detect=false)
fi
./gradlew "${GRADLE_ARGS[@]}" "$@"

echo "==> All tests passed!"
