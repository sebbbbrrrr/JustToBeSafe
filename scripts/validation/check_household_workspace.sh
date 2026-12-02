#!/usr/bin/env bash
# Pass a JVM org.json classpath, e.g. compiled AOSP libcore org.json implementation, not android.jar stubs.
set -euo pipefail
cd "$(dirname "$0")/../.."
json=${1:?Usage: check_household_workspace.sh /absolute/path/to/AOSP-org-json-classes}
d=app/src/main/java/com/justtobesafe/app/data
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
kotlinc -cp "$json" "$d/HouseholdApi.kt" "$d/HouseholdWorkspace.kt" \
    scripts/validation/HouseholdWorkspaceSmoke.kt -d "$work/smoke.jar"
kotlin -cp "$work/smoke.jar:$json" com.justtobesafe.app.data.HouseholdWorkspaceSmokeKt
