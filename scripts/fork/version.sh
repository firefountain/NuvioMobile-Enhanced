#!/usr/bin/env bash
# Fork (firefountain): prints the fork's version metadata as KEY=VALUE lines.
#
#   UPSTREAM_VERSION   upstream MARKETING_VERSION, e.g. 1.1.0-beta.4
#   UPSTREAM_BUILD     upstream CURRENT_PROJECT_VERSION, e.g. 162
#   FORK_REVISION      from scripts/fork/fork.env
#   APPLE_VERSION      CFBundleShortVersionString: numeric x.y.z as Apple requires, e.g. 1.1.0
#   APPLE_BUILD        CFBundleVersion: <upstream build>.<fork revision>, e.g. 162.1 (always increases)
#   DISPLAY_VERSION    shown in the app, e.g. 1.1.0-beta.4-fork.1
#   RELEASE_TAG        git tag / GitHub release, e.g. v1.1.0-beta.4-fork.1
#   BUNDLE_ID          stable bundle identifier
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd -P)"
# shellcheck source=/dev/null
source "${root}/scripts/fork/fork.env"
xcconfig="${root}/iosApp/Configuration/Version.xcconfig"
read_setting() { sed -nE "s/^[[:space:]]*$1[[:space:]]*=[[:space:]]*([^[:space:]#]+).*$/\\1/p" "${xcconfig}" | head -n 1; }
upstream_version="$(read_setting MARKETING_VERSION)"
upstream_build="$(read_setting CURRENT_PROJECT_VERSION)"
if [[ ! "${upstream_build}" =~ ^[0-9]+$ ]]; then echo "Unexpected upstream build number: ${upstream_build}" >&2; exit 1; fi
if [[ ! "${FORK_REVISION}" =~ ^[1-9][0-9]*$ ]]; then echo "FORK_REVISION must be a positive integer" >&2; exit 1; fi
apple_version="$(printf '%s' "${upstream_version}" | sed -nE 's/^([0-9]+(\.[0-9]+){0,2}).*$/\1/p')"
if [[ -z "${apple_version}" ]]; then echo "Cannot derive a numeric version from ${upstream_version}" >&2; exit 1; fi
echo "UPSTREAM_VERSION=${upstream_version}"
echo "UPSTREAM_BUILD=${upstream_build}"
echo "FORK_REVISION=${FORK_REVISION}"
echo "APPLE_VERSION=${apple_version}"
echo "APPLE_BUILD=${upstream_build}.${FORK_REVISION}"
echo "DISPLAY_VERSION=${upstream_version}-fork.${FORK_REVISION}"
echo "RELEASE_TAG=v${upstream_version}-fork.${FORK_REVISION}"
echo "BUNDLE_ID=${FORK_BUNDLE_ID}"
