#!/usr/bin/env bash
# On GitHub Actions it runs on the runner as it is, since the builder image does not exist there.

set -euo pipefail

script_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
project_dir=$(cd "${1:-${script_dir}/..}" && pwd)
image_name=kiosk-android-builder:36

# The project keeps its own path in there, so every message names a file the way it is seen here.
# HOME is /tmp because --userns=keep-id runs as a user with no home in the image.
if [[ -z ${MURALIS_IN_BUILDER:-} && ${GITHUB_ACTIONS:-} != true ]]; then
    if ! podman image exists "${image_name}"; then
        printf 'Builder image missing; run scripts/build-container.sh first.\n' >&2
        exit 1
    fi
    exec podman run --rm \
        --userns=keep-id \
        --security-opt label=disable \
        --env MURALIS_IN_BUILDER=1 \
        --env HOME=/tmp \
        --volume "${project_dir}:${project_dir}" \
        --volume "${script_dir}:${script_dir}:ro" \
        --workdir "${project_dir}" \
        "${image_name}" \
        bash "${script_dir}/test-host.sh" "${project_dir}"
fi

test_dir=$(mktemp -d /tmp/kiosk-app-host-test.XXXXXX)
trap 'rm -rf "${test_dir}"' EXIT

bash -n "${project_dir}"/scripts/*.sh

xmllint --noout \
    "${project_dir}/app/src/main/AndroidManifest.xml" \
    "${project_dir}"/app/src/main/res/values/*.xml \
    "${project_dir}"/app/src/main/res/xml/*.xml

# None of them can be granted to an app that is not signed with the platform's key.
forbidden=(
    android.permission.DEVICE_POWER
    android.permission.REBOOT
    android.permission.STATUS_BAR
    android.permission.WRITE_SECURE_SETTINGS
    lineageos.permission.FINISH_SETUP
)
for permission in "${forbidden[@]}"; do
    # The attribute, not a bare mention: the manifest's own comment names these permissions.
    if grep -q "android:name=\"${permission}\"" \
        "${project_dir}/app/src/main/AndroidManifest.xml"; then
        printf 'Manifest requests %s, which no unprivileged APK can hold.\n' \
            "${permission}" >&2
        exit 1
    fi
done

# The service starts on LOCKED_BOOT_COMPLETED, and the plain context's storage cannot be read before
# the first unlock. The one deliberate read of it carries the words "credential-encrypted on
# purpose" on the line above.
python3 - "${project_dir}/app/src/main/java/org/spazio17/muralis" <<'PY'
import pathlib, re, sys
root = pathlib.Path(sys.argv[1])
bad = []
for path in sorted(root.glob('*.java')):
    if path.name == 'SecretStore.java':
        continue  # it is handed a context; the callers are what this checks
    lines = path.read_text().split('\n')
    for i, line in enumerate(lines):
        if ('getSharedPreferences(' not in line and 'getPreferences(' not in line
                and 'new SecretStore(' not in line):
            continue
        window = '\n'.join(lines[max(0, i - 2):i + 1])
        if 'storageContext' in window or 'credential-encrypted on purpose' in window.lower():
            continue
        bad.append(f'{path.name}:{i + 1}: {line.strip()}')
if bad:
    print('Preferences opened outside device-protected storage:', file=sys.stderr)
    print('\n'.join('  ' + b for b in bad), file=sys.stderr)
    sys.exit(1)
print('preferences all in device-protected storage')
PY

# setLockTaskFeatures and WindowInsetsController do not exist on API 26.
while IFS=: read -r file line _; do
    [[ -z ${file:-} ]] && continue
    if ! sed -n "$((line > 14 ? line - 14 : 1)),$((line + 6))p" "${file}" \
        | grep -q 'SDK_INT'; then
        printf '%s:%s uses an API 28+/30+ call with no nearby SDK_INT guard.\n' \
            "${file}" "${line}" >&2
        exit 1
    fi
done < <(grep -rn 'setLockTaskFeatures\|WindowInsetsController\|setDecorFitsSystemWindows' \
    "${project_dir}/app/src/main/java" \
    | grep -vE ':[[:space:]]*(\*|//|/\*)' || true)

pure_java_dir=${project_dir}/app/src/main/java/org/spazio17/muralis
host_test_dir=${project_dir}/app/src/test-host/java/org/spazio17/muralis
for name in KioskCommandDispatcher SystemStats RecyclePolicy RecoveryPolicy \
            ServerProbePolicy EscapeSequence KioskRuntimeState \
            Provisioning RequestOrigin AuthThrottle PurchaseSignature \
            SystemBarOverlap DisplayOffPolicy MqttConnectRetry PowerSupply TlsPresentation EscapePin \
            ScreensaverPolicy PictureSources TinyJson MultipartForm PlaylistDocument \
            SelfSignedCertificate CertificateUpload DiscoveryWithdrawals FleetTls FleetJoin FleetDocument \
            FleetAsker FleetHealth FleetAlerts StatusLight BrowserOptions CertificatePins Popup Cameras DigestAuth SettingsTransfer \
            DlnaProtocol EspHomeWire NoiseResponder EspHomeEntities EspHomeSession; do
    source_file=${pure_java_dir}/${name}.java
    [[ -f ${source_file} ]] || continue
    if grep -q '^import android\.' "${source_file}"; then
        printf '%s imports android.*; it must stay host-testable.\n' \
            "${source_file}" >&2
        exit 1
    fi
done

mkdir -p "${test_dir}/dispatcher" "${test_dir}/stats"

javac -d "${test_dir}/dispatcher" \
    "${pure_java_dir}/KioskCommandDispatcher.java" \
    "${pure_java_dir}/DisplayOffPolicy.java" \
    "${pure_java_dir}/ScreensaverPolicy.java" \
    "${pure_java_dir}/StatusLight.java" \
    "${pure_java_dir}/BrowserOptions.java" \
    "${pure_java_dir}/CertificatePins.java" \
    "${pure_java_dir}/Popup.java" \
    "${pure_java_dir}/Cameras.java" \
    "${pure_java_dir}/DigestAuth.java" \
    "${pure_java_dir}/TinyJson.java" \
    "${host_test_dir}/KioskCommandDispatcherTest.java"
java -cp "${test_dir}/dispatcher" org.spazio17.muralis.KioskCommandDispatcherTest

mkdir -p "${test_dir}/dlna"
javac -d "${test_dir}/dlna" \
    "${pure_java_dir}/DlnaProtocol.java" \
    "${host_test_dir}/DlnaProtocolTest.java"
java -cp "${test_dir}/dlna" org.spazio17.muralis.DlnaProtocolTest

mkdir -p "${test_dir}/esphome"
javac -d "${test_dir}/esphome" \
    "${pure_java_dir}/EspHomeWire.java" \
    "${pure_java_dir}/NoiseResponder.java" \
    "${pure_java_dir}/EspHomeEntities.java" \
    "${pure_java_dir}/EspHomeSession.java" \
    "${pure_java_dir}/TinyJson.java" \
    "${host_test_dir}/HostJson.java" \
    "${host_test_dir}/../../json/JSONException.java" \
    "${host_test_dir}/../../json/JSONObject.java" \
    "${host_test_dir}/../../json/JSONArray.java" \
    "${host_test_dir}/EspHomeTest.java"
java -cp "${test_dir}/esphome" org.spazio17.muralis.EspHomeTest

mkdir -p "${test_dir}/settings"
javac -d "${test_dir}/settings" \
    "${pure_java_dir}/SettingsTransfer.java" \
    "${pure_java_dir}/TinyJson.java" \
    "${host_test_dir}/SettingsTransferTest.java"
java -cp "${test_dir}/settings" org.spazio17.muralis.SettingsTransferTest

# An Android import fails here: an integration speaks only to the engine.
integrations_dir=${project_dir}/app/src/main/integrations
python3 "${project_dir}/scripts/integration-registry.py" \
    "${integrations_dir}" "${test_dir}/generated"
mapfile -t integration_sources < <(find "${integrations_dir}" -name '*.java' | sort)
# The automations speak Android's org.json, and the host has none.
javac -d "${test_dir}/automations" \
    "${pure_java_dir}/Automations.java" \
    "${pure_java_dir}/Popup.java" \
    "${pure_java_dir}/Cameras.java" \
    "${pure_java_dir}/KioskCommandDispatcher.java" \
    "${pure_java_dir}/DisplayOffPolicy.java" \
    "${pure_java_dir}/BrowserOptions.java" \
    "${pure_java_dir}/CertificatePins.java" \
    "${pure_java_dir}/Integrations.java" \
    "${test_dir}/generated/org/spazio17/muralis/IntegrationRegistry.java" \
    "${integration_sources[@]}" \
    "${pure_java_dir}/StatusLight.java" \
    "${pure_java_dir}/ScreensaverPolicy.java" \
    "${pure_java_dir}/TinyJson.java" \
    "${host_test_dir}/HostJson.java" \
    "${host_test_dir}/../../json/JSONException.java" \
    "${host_test_dir}/../../json/JSONObject.java" \
    "${host_test_dir}/../../json/JSONArray.java" \
    "${host_test_dir}/AutomationsTest.java" \
    "${host_test_dir}/IntegrationsTest.java"
java -cp "${test_dir}/automations" org.spazio17.muralis.AutomationsTest
java -cp "${test_dir}/automations" org.spazio17.muralis.IntegrationsTest
for integration_test in $(find "${integrations_dir}" -name '*Test.java' | sort); do
    java -cp "${test_dir}/automations" \
        "org.spazio17.muralis.integrations.$(basename "${integration_test}" .java)"
done
mkdir -p "${test_dir}/integrationschedule"
javac -d "${test_dir}/integrationschedule" \
    "${pure_java_dir}/IntegrationSchedule.java" \
    "${host_test_dir}/IntegrationScheduleTest.java"
java -cp "${test_dir}/integrationschedule" org.spazio17.muralis.IntegrationScheduleTest

mkdir -p "${test_dir}/fleetasker"
javac -d "${test_dir}/fleetasker" \
    "${pure_java_dir}/FleetAsker.java" \
    "${host_test_dir}/FleetAskerTest.java"
java -cp "${test_dir}/fleetasker" org.spazio17.muralis.FleetAskerTest

mkdir -p "${test_dir}/fleethealth"
javac -d "${test_dir}/fleethealth" \
    "${pure_java_dir}/FleetHealth.java" \
    "${host_test_dir}/FleetHealthTest.java"
java -cp "${test_dir}/fleethealth" org.spazio17.muralis.FleetHealthTest

javac -d "${test_dir}/beacons" \
    "${pure_java_dir}/BeaconDistance.java" \
    "${host_test_dir}/BeaconDistanceTest.java"
java -cp "${test_dir}/beacons" org.spazio17.muralis.BeaconDistanceTest

javac -d "${test_dir}/palettes" \
    "${pure_java_dir}/Palettes.java" \
    "${host_test_dir}/PalettesTest.java"
java -cp "${test_dir}/palettes" org.spazio17.muralis.PalettesTest

mkdir -p "${test_dir}/fleetshape"
javac -d "${test_dir}/fleetshape" \
    "${pure_java_dir}/SensorSettings.java" \
    "${pure_java_dir}/NamedList.java" \
    "${pure_java_dir}/TinyJson.java" \
    "${host_test_dir}/HostJson.java" \
    "${host_test_dir}/../../json/JSONException.java" \
    "${host_test_dir}/../../json/JSONObject.java" \
    "${host_test_dir}/../../json/JSONArray.java" \
    "${host_test_dir}/FleetShapeTest.java"
java -cp "${test_dir}/fleetshape" org.spazio17.muralis.FleetShapeTest

mkdir -p "${test_dir}/provisioning"
javac -d "${test_dir}/provisioning" \
    "${pure_java_dir}/Provisioning.java" \
    "${host_test_dir}/ProvisioningTest.java"
java -cp "${test_dir}/provisioning" org.spazio17.muralis.ProvisioningTest

mkdir -p "${test_dir}/origin"
javac -d "${test_dir}/origin" \
    "${pure_java_dir}/RequestOrigin.java" \
    "${host_test_dir}/RequestOriginTest.java"
java -cp "${test_dir}/origin" org.spazio17.muralis.RequestOriginTest

mkdir -p "${test_dir}/playlist"
javac -d "${test_dir}/playlist" \
    "${pure_java_dir}/PlaylistDocument.java" \
    "${pure_java_dir}/TinyJson.java" \
    "${host_test_dir}/PlaylistDocumentTest.java"
java -cp "${test_dir}/playlist" org.spazio17.muralis.PlaylistDocumentTest

mkdir -p "${test_dir}/overlap"
javac -d "${test_dir}/overlap" \
    "${pure_java_dir}/SystemBarOverlap.java" \
    "${host_test_dir}/SystemBarOverlapTest.java"
java -cp "${test_dir}/overlap" org.spazio17.muralis.SystemBarOverlapTest

mkdir -p "${test_dir}/displayoff"
javac -d "${test_dir}/displayoff" \
    "${pure_java_dir}/DisplayOffPolicy.java" \
    "${host_test_dir}/DisplayOffPolicyTest.java"
java -cp "${test_dir}/displayoff" org.spazio17.muralis.DisplayOffPolicyTest

mkdir -p "${test_dir}/mqttretry"
javac -d "${test_dir}/mqttretry" \
    "${pure_java_dir}/MqttConnectRetry.java" \
    "${host_test_dir}/MqttConnectRetryTest.java"
java -cp "${test_dir}/mqttretry" org.spazio17.muralis.MqttConnectRetryTest

mkdir -p "${test_dir}/powersupply"
javac -d "${test_dir}/powersupply" \
    "${pure_java_dir}/PowerSupply.java" \
    "${host_test_dir}/PowerSupplyTest.java"
java -cp "${test_dir}/powersupply" org.spazio17.muralis.PowerSupplyTest

mkdir -p "${test_dir}/tls"
javac -d "${test_dir}/tls" \
    "${pure_java_dir}/TlsPresentation.java" \
    "${host_test_dir}/TlsPresentationTest.java"
java -cp "${test_dir}/tls" org.spazio17.muralis.TlsPresentationTest

mkdir -p "${test_dir}/pin"
javac -d "${test_dir}/pin" \
    "${pure_java_dir}/EscapePin.java" \
    "${host_test_dir}/EscapePinTest.java"
java -cp "${test_dir}/pin" org.spazio17.muralis.EscapePinTest

mkdir -p "${test_dir}/screensaver"
javac -d "${test_dir}/screensaver" \
    "${pure_java_dir}/ScreensaverPolicy.java" \
    "${pure_java_dir}/PictureSources.java" \
    "${pure_java_dir}/TinyJson.java" \
    "${host_test_dir}/ScreensaverPolicyTest.java"
java -cp "${test_dir}/screensaver" org.spazio17.muralis.ScreensaverPolicyTest

mkdir -p "${test_dir}/pictures"
javac -d "${test_dir}/pictures" \
    "${pure_java_dir}/PictureSources.java" \
    "${pure_java_dir}/TinyJson.java" \
    "${pure_java_dir}/MultipartForm.java" \
    "${host_test_dir}/PictureSourcesTest.java" \
    "${host_test_dir}/MultipartFormTest.java"
java -cp "${test_dir}/pictures" org.spazio17.muralis.PictureSourcesTest
java -cp "${test_dir}/pictures" org.spazio17.muralis.MultipartFormTest

mkdir -p "${test_dir}/throttle"
javac -d "${test_dir}/throttle" \
    "${pure_java_dir}/AuthThrottle.java" \
    "${host_test_dir}/AuthThrottleTest.java"
java -cp "${test_dir}/throttle" org.spazio17.muralis.AuthThrottleTest

mkdir -p "${test_dir}/signature"
javac -d "${test_dir}/signature" \
    "${pure_java_dir}/PurchaseSignature.java" \
    "${host_test_dir}/PurchaseSignatureTest.java"
java -cp "${test_dir}/signature" org.spazio17.muralis.PurchaseSignatureTest

mkdir -p "${test_dir}/certificate"
javac -d "${test_dir}/certificate" \
    "${pure_java_dir}/SelfSignedCertificate.java" \
    "${host_test_dir}/SelfSignedCertificateTest.java"
java -cp "${test_dir}/certificate" org.spazio17.muralis.SelfSignedCertificateTest

mkdir -p "${test_dir}/fleettls"
javac -d "${test_dir}/fleettls" \
    "${pure_java_dir}/SelfSignedCertificate.java" \
    "${pure_java_dir}/FleetTls.java" \
    "${host_test_dir}/FleetTlsTest.java"
java -cp "${test_dir}/fleettls" org.spazio17.muralis.FleetTlsTest

mkdir -p "${test_dir}/fleetjoin"
javac -d "${test_dir}/fleetjoin" \
    "${pure_java_dir}/FleetJoin.java" \
    "${pure_java_dir}/FleetInvite.java" \
    "${pure_java_dir}/Spake2.java" \
    "${host_test_dir}/FleetJoinTest.java" \
    "${host_test_dir}/FleetInviteTest.java"
java -cp "${test_dir}/fleetjoin" org.spazio17.muralis.FleetJoinTest
java -cp "${test_dir}/fleetjoin" org.spazio17.muralis.FleetInviteTest

mkdir -p "${test_dir}/fleetdocument"
javac -d "${test_dir}/fleetdocument" \
    "${pure_java_dir}/FleetDocument.java" \
    "${pure_java_dir}/FleetTier.java" \
    "${pure_java_dir}/PurchaseSignature.java" \
    "${pure_java_dir}/FleetTls.java" \
    "${pure_java_dir}/TinyJson.java" \
    "${host_test_dir}/FleetDocumentTest.java" \
    "${host_test_dir}/FleetTierTest.java"
java -cp "${test_dir}/fleetdocument" org.spazio17.muralis.FleetDocumentTest
java -cp "${test_dir}/fleetdocument" org.spazio17.muralis.FleetTierTest

mkdir -p "${test_dir}/fleetalerts"
javac -d "${test_dir}/fleetalerts" \
    "${pure_java_dir}/FleetAlerts.java" \
    "${pure_java_dir}/TinyJson.java" \
    "${host_test_dir}/FleetAlertsTest.java"
java -cp "${test_dir}/fleetalerts" org.spazio17.muralis.FleetAlertsTest

mkdir -p "${test_dir}/withdrawals"
javac -d "${test_dir}/withdrawals" \
    "${pure_java_dir}/DiscoveryWithdrawals.java" \
    "${host_test_dir}/DiscoveryWithdrawalsTest.java"
java -cp "${test_dir}/withdrawals" org.spazio17.muralis.DiscoveryWithdrawalsTest

mkdir -p "${test_dir}/upload"
javac -d "${test_dir}/upload" \
    "${pure_java_dir}/CertificateUpload.java" \
    "${host_test_dir}/CertificateUploadTest.java"
java -cp "${test_dir}/upload" org.spazio17.muralis.CertificateUploadTest

javac -d "${test_dir}/stats" \
    "${pure_java_dir}/SystemStats.java" \
    "${pure_java_dir}/RecyclePolicy.java" \
    "${pure_java_dir}/RecoveryPolicy.java" \
    "${pure_java_dir}/ServerProbePolicy.java" \
    "${pure_java_dir}/EscapeSequence.java" \
    "${pure_java_dir}/RelaunchPolicy.java" \
    "${pure_java_dir}/KioskRuntimeState.java" \
    "${host_test_dir}/HostJson.java" \
    "${pure_java_dir}/TinyJson.java" \
    "${host_test_dir}/../../json/JSONException.java" \
    "${host_test_dir}/../../json/JSONObject.java" \
    "${host_test_dir}/../../json/JSONArray.java" \
    "${host_test_dir}/SystemStatsTest.java" \
    "${host_test_dir}/RecyclePolicyTest.java" \
    "${host_test_dir}/RecoveryPolicyTest.java" \
    "${host_test_dir}/ServerProbePolicyTest.java" \
    "${host_test_dir}/EscapeSequenceTest.java" \
    "${host_test_dir}/RelaunchPolicyTest.java"
java -cp "${test_dir}/stats" org.spazio17.muralis.SystemStatsTest
java -cp "${test_dir}/stats" org.spazio17.muralis.RecyclePolicyTest
java -cp "${test_dir}/stats" org.spazio17.muralis.RecoveryPolicyTest
java -cp "${test_dir}/stats" org.spazio17.muralis.ServerProbePolicyTest
java -cp "${test_dir}/stats" org.spazio17.muralis.EscapeSequenceTest
java -cp "${test_dir}/stats" org.spazio17.muralis.RelaunchPolicyTest

# Nothing executes the admin page's scripts before a browser does. A function shadowed by a var of
# the same name leaves a blank box there: var hoists to the top of the enclosing function, so the
# shadow wins even where the declaration sits below the call.
python3 - "${project_dir}/app/src/main/res/raw" <<'PYCHECK'
import os
import re
import sys

raw_dir = sys.argv[1]
failures = []
checked = 0

def strip_comments(text):
    out = []
    i, n, quote = 0, len(text), None
    while i < n:
        c = text[i]
        if quote:
            out.append(c)
            if c == "\\" and i + 1 < n:
                out.append(text[i + 1]); i += 2; continue
            if c == quote:
                quote = None
            i += 1; continue
        if c in "'\"":
            quote = c; out.append(c); i += 1; continue
        if text.startswith("//", i):
            j = text.find("\n", i); i = n if j < 0 else j; continue
        if text.startswith("/*", i):
            j = text.find("*/", i + 2); i = n if j < 0 else j + 2; continue
        out.append(c); i += 1
    return "".join(out)

for name in sorted(os.listdir(raw_dir)):
    if not (name.startswith("admin") and (name.endswith(".js") or name.endswith(".css"))):
        continue
    checked += 1
    js = strip_comments(open(os.path.join(raw_dir, name), encoding="utf-8").read())

    depth = {"(": 0, "[": 0, "{": 0}
    closers = {")": "(", "]": "[", "}": "{"}
    quote = None
    escaped = False
    for character in js:
        if quote:
            if escaped:
                escaped = False
            elif character == "\\":
                escaped = True
            elif character == quote:
                quote = None
            continue
        if character in "'\"":
            quote = character
        elif character in depth:
            depth[character] += 1
        elif character in closers:
            depth[closers[character]] -= 1
    if quote is not None:
        failures.append("%s: unterminated string literal" % name)
    for opener, count in depth.items():
        if count:
            failures.append("%s: unbalanced %s (%+d)" % (name, opener, count))

    if not name.endswith(".js"):
        continue
    functions = set(re.findall(r"function\s+([A-Za-z_$][\w$]*)\s*\(", js))
    bound = set()
    for declaration in re.findall(r"\b(?:var|let|const)\s+([^;{}\n]+)", js):
        for piece in declaration.split(","):
            match = re.match(r"\s*([A-Za-z_$][\w$]*)\s*(=|$)", piece)
            if match:
                bound.add(match.group(1))
    for clash in sorted(functions & bound):
        failures.append(
            "%s: function %s() is shadowed by a var of the same name; rename one" % (name, clash))

if checked < 5:
    # A rename that stops the assets matching here would otherwise turn this check into a silent
    # no-op.
    failures.append("expected at least 5 admin assets, found %d" % checked)
if failures:
    for failure in failures:
        print("admin page asset: " + failure, file=sys.stderr)
    raise SystemExit(1)
print("admin page assets checked: balance and no shadowed helpers (%d files)" % checked)
PYCHECK

printf 'Muralis app host validation passed\n'
