#!/usr/bin/env bash
# Fork (firefountain): builds the unsigned, sideload-ready IPA with the fork's version numbers,
# verifies what ended up inside it, and writes the checksum and build metadata next to it.
#
# Usage: scripts/fork/build-ipa.sh            (Release)
#        IOS_CONFIGURATION=Debug scripts/fork/build-ipa.sh
# Output: build/fork-ipa/NuvioEnhanced-<tag>.ipa, .ipa.sha256, build-info.json
set -euo pipefail

root="$(cd "$(dirname "$0")/../.." && pwd -P)"
cd "${root}"
while IFS='=' read -r key value; do
    [[ -n "${key}" ]] && export "${key}=${value}"
done < <(scripts/fork/version.sh)

configuration="${IOS_CONFIGURATION:-Release}"

# The official Nuvio server address and its publishable (public "anon") key are not in the source;
# upstream injects them from a private local.properties. Nuvio publishes both at its discovery
# endpoint, so read them from there unless they are already provided (env or local.properties).
if [[ -z "${NUVIO_SUPABASE_URL:-}" ]] && ! grep -qs '^NUVIO_SUPABASE_URL=.' local.properties; then
    discovery="$(curl -fsS --max-time 20 https://api.nuvio.tv/.well-known/nuvio)" \
        || { echo "Could not read https://api.nuvio.tv/.well-known/nuvio; sign-in would not work." >&2; exit 1; }
    while IFS='=' read -r key value; do export "${key}=${value}"; done < <(python3 -I -c '
import json, sys
d = json.loads(sys.stdin.read())
assert d.get("service") == "nuvio" and d.get("backend_url", "").startswith("https://") and d.get("publishable_key")
print("NUVIO_SUPABASE_URL=" + d["backend_url"].rstrip("/"))
print("NUVIO_SUPABASE_ANON_KEY=" + d["publishable_key"])' <<< "${discovery}")
    echo "Using the official Nuvio server ${NUVIO_SUPABASE_URL} (publishable key from its discovery document)"
fi
output_directory="${root}/build/fork-ipa"
mkdir -p "${output_directory}"

if [[ "${NUVIO_SKIP_BUILD:-0}" != "1" ]]; then
echo "Building ${DISPLAY_VERSION} (CFBundleShortVersionString ${APPLE_VERSION}, CFBundleVersion ${APPLE_BUILD}) as ${BUNDLE_ID}"
IOS_CONFIGURATION="${configuration}" \
IOS_IPA_OUTPUT_DIR="${root}/build/ios-ipa" \
NUVIO_APP_VERSION_NAME="${DISPLAY_VERSION}" \
NUVIO_XCODEBUILD_EXTRA_SETTINGS="MARKETING_VERSION=${APPLE_VERSION} CURRENT_PROJECT_VERSION=${APPLE_BUILD}" \
    "${root}/scripts/build-ios-ipa.sh" "${APPLE_VERSION}"
fi

slug="$(printf '%s' "${configuration}" | tr '[:upper:]' '[:lower:]')"
built_ipa="${root}/build/ios-ipa/nuvio-${APPLE_VERSION}-enhanced-${slug}.ipa"
suffix=""
[[ "${configuration}" == "Release" ]] || suffix="-${slug}"
ipa="${output_directory}/NuvioEnhanced-${RELEASE_TAG}${suffix}.ipa"
[[ -f "${built_ipa}" ]] && mv "${built_ipa}" "${ipa}"
[[ -f "${ipa}" ]] || { echo "No IPA found at ${ipa}" >&2; exit 1; }

# ---- verify the package, not just the archive step -------------------------------------------
check_dir="$(mktemp -d "${TMPDIR:-/tmp}/nuvio-ipa-check.XXXXXX")"
trap 'rm -rf "${check_dir}"' EXIT
unzip -q "${ipa}" -d "${check_dir}"
apps=("${check_dir}"/Payload/*.app)
[[ ${#apps[@]} -eq 1 && -d "${apps[0]}" ]] || { echo "IPA must contain exactly one Payload/*.app" >&2; exit 1; }
app="${apps[0]}"
plist="${app}/Info.plist"
pb() { /usr/libexec/PlistBuddy -c "Print :$1" "$2"; }
fail() { echo "IPA check failed: $*" >&2; exit 1; }

[[ "$(pb CFBundleIdentifier "${plist}")" == "${BUNDLE_ID}" ]] || fail "bundle id is $(pb CFBundleIdentifier "${plist}")"
[[ "$(pb CFBundleShortVersionString "${plist}")" == "${APPLE_VERSION}" ]] || fail "version mismatch"
[[ "$(pb CFBundleVersion "${plist}")" == "${APPLE_BUILD}" ]] || fail "build number mismatch"
executable="$(pb CFBundleExecutable "${plist}")"
[[ -x "${app}/${executable}" ]] || fail "missing executable ${executable}"
[[ " $(xcrun lipo -archs "${app}/${executable}") " == *" arm64 "* ]] || fail "executable is not arm64"
[[ ! -d "${app}/_CodeSignature" ]] || fail "app is unexpectedly signed"
for key in CFBundleName MinimumOSVersion UIBackgroundModes UILaunchScreen; do
    pb "${key}" "${plist}" >/dev/null 2>&1 || fail "Info.plist lacks ${key}"
done
[[ -f "${app}/Assets.car" ]] || fail "compiled asset catalog missing"
compose_resources="$(find "${app}" -path '*compose-resources*' -type f -print -quit)"
[[ -n "${compose_resources}" ]] || fail "Compose resources missing"
[[ -n "$(grep -rl "downloads_fork_status_connecting" "${app}" 2>/dev/null || true)" ]] || fail "fork download strings missing from resources"
widget="${app}/PlugIns/DownloadsWidgetExtension.appex"
[[ -d "${widget}" ]] || fail "downloads widget extension missing"
[[ "$(pb CFBundleIdentifier "${widget}/Info.plist")" == "${BUNDLE_ID}.DownloadsWidgetExtension" ]] || fail "widget bundle id must be prefixed by the app id"
[[ "$(pb CFBundleVersion "${widget}/Info.plist")" == "${APPLE_BUILD}" ]] || fail "widget build number differs from the app"
# Kotlin/Native keeps string literals as UTF-16, so search both encodings.
python3 -I -c 'import sys; d = open(sys.argv[1], "rb").read(); s = "nuvio_download_journal"; sys.exit(0 if s.encode() in d or s.encode("utf-16-le") in d else 1)' \
    "${app}/${executable}" || fail "executable does not contain the fork downloader"
server_key="${NUVIO_SUPABASE_ANON_KEY:-$(sed -n 's/^NUVIO_SUPABASE_ANON_KEY=//p' local.properties 2>/dev/null | head -n 1)}"
python3 -I -c 'import sys; d = open(sys.argv[1], "rb").read(); s = sys.argv[2]; sys.exit(0 if s and (s.encode() in d or s.encode("utf-16-le") in d) else 1)' \
    "${app}/${executable}" "${server_key}" || fail "Nuvio server key missing from the app: sign-in would not work"
echo "IPA contents verified: ${BUNDLE_ID} ${APPLE_VERSION} (${APPLE_BUILD}), arm64, unsigned, widget OK"

# ---- checksum + metadata --------------------------------------------------------------------
sha="$(shasum -a 256 "${ipa}" | awk '{print $1}')"
printf '%s  %s\n' "${sha}" "$(basename "${ipa}")" > "${ipa}.sha256"
commit="$(git rev-parse HEAD 2>/dev/null || echo unknown)"
upstream_commit="$(git merge-base HEAD upstream/enhanced 2>/dev/null || git merge-base HEAD origin/enhanced 2>/dev/null || echo unknown)"
cat > "${output_directory}/build-info.json" <<JSON
{
  "tag": "${RELEASE_TAG}",
  "displayVersion": "${DISPLAY_VERSION}",
  "upstreamVersion": "${UPSTREAM_VERSION}",
  "upstreamBuild": ${UPSTREAM_BUILD},
  "forkRevision": ${FORK_REVISION},
  "bundleShortVersion": "${APPLE_VERSION}",
  "bundleVersion": "${APPLE_BUILD}",
  "bundleIdentifier": "${BUNDLE_ID}",
  "configuration": "${configuration}",
  "commit": "${commit}",
  "upstreamMergeBase": "${upstream_commit}",
  "xcode": "$(xcodebuild -version | head -n 1)",
  "ipa": "$(basename "${ipa}")",
  "sizeBytes": $(stat -f%z "${ipa}" 2>/dev/null || stat -c%s "${ipa}"),
  "sha256": "${sha}",
  "builtAt": "$(date -u +%Y-%m-%dT%H:%M:%SZ)"
}
JSON
echo "Created ${ipa}"
echo "SHA-256 ${sha}"
