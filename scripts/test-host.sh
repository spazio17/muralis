#!/usr/bin/env bash
#
# Fast validation that needs neither the Android SDK nor a device. It runs in the
# builder image, the one scripts/gradle.sh builds with, so the host needs no JDK
# and the tests compile with the same Java as the app. On GitHub Actions it runs
# on the runner as it is: the image does not exist there, and the workflow sets
# up the same Java 21 itself.
#
# The point is that the pure-Java logic (the dispatcher, the policies, the fleet's
# list and its TLS, the settings file and the rest) stays free of Android imports
# and testable in seconds. Every suite in app/src/test-host runs; grow the javac
# blocks below as more logic becomes host-testable.

set -euo pipefail

script_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
project_dir=$(cd "${1:-${script_dir}/..}" && pwd)
image_name=kiosk-android-builder:36

# Run again inside the builder image. The project keeps its own path in there, so every message
# names a file the way it is seen here; this script's directory is mounted as well, for when the
# project to check is another checkout. HOME is /tmp because --userns=keep-id runs as a user with
# no home in the image, and the /gradle that HOME points at is a mount these checks do not need.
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

# Guard the decisions that are settled and easy to undo by accident: no
# privileged permission may reappear in the manifest, because none of them can
# be granted to a Play-installed, non-platform-signed APK.
forbidden=(
    android.permission.DEVICE_POWER
    android.permission.REBOOT
    android.permission.STATUS_BAR
    android.permission.WRITE_SECURE_SETTINGS
    lineageos.permission.FINISH_SETUP
)
for permission in "${forbidden[@]}"; do
    # Match the attribute, not a bare mention: the manifest's own comment
    # explains why each of these is absent, and that must not trip the check.
    if grep -q "android:name=\"${permission}\"" \
        "${project_dir}/app/src/main/AndroidManifest.xml"; then
        printf 'Manifest requests %s, which no unprivileged APK can hold.\n' \
            "${permission}" >&2
        exit 1
    fi
done

# Every preference file, and every SecretStore, is opened through
# KioskConfig.storageContext: device-protected storage, readable on
# LOCKED_BOOT_COMPLETED, which is when the service starts. 0.6.0 opened the
# web admin's TLS key with the plain context, credential-encrypted storage,
# which a service started before the first unlock cannot read, so a panel could
# serve plain HTTP after a reboot (found 2026-09-25). The one deliberate read of
# that storage carries the words "credential-encrypted on purpose" on the line
# above it; anything else on a plain context fails here.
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

# Same idea for the API-26 traps: any setLockTaskFeatures or WindowInsetsController
# call site must sit near an SDK_INT check, since the MediaPad is API 26.
# `grep -vE` drops comment lines before the scan: a javadoc paragraph explaining *why* a call is
# guarded is not itself a call site, and flagging one sends you looking for a bug that is not there.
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

# Pure-Java sources must not drag in Android, or they stop being host-testable.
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

# The real host tests, ported from ../wall-kiosk-rom/scripts/test-host.sh. These are plain
# main() classes rather than JUnit, deliberately: they run under a bare `java` in seconds with
# no test runner, no Android, and no Gradle, which is the whole point of keeping this logic free
# of Android imports. They are NOT part of the Gradle build for the same reason.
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

# The network speaker's protocol: the descriptions, every SOAP action and fault, the refusal of
# DOCTYPEs and oversize requests, the event bodies, the SSDP texts and the H:MM:SS times.
mkdir -p "${test_dir}/dlna"
javac -d "${test_dir}/dlna" \
    "${pure_java_dir}/DlnaProtocol.java" \
    "${host_test_dir}/DlnaProtocolTest.java"
java -cp "${test_dir}/dlna" org.spazio17.muralis.DlnaProtocolTest

# The ESPHome API: the Noise handshake against an independent implementation's vector, the
# entity keys, the key rules and a plaintext session's pairing rules.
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

# The settings file: its keys, its form and its encrypted passwords.
mkdir -p "${test_dir}/settings"
javac -d "${test_dir}/settings" \
    "${pure_java_dir}/SettingsTransfer.java" \
    "${pure_java_dir}/TinyJson.java" \
    "${host_test_dir}/SettingsTransferTest.java"
java -cp "${test_dir}/settings" org.spazio17.muralis.SettingsTransferTest

# The integrations, one folder each: the registry generated as the build generates it, every
# integration's code compiled with the engine (an Android import fails here: an integration speaks
# only to the engine), and each folder's own test run below.
integrations_dir=${project_dir}/app/src/main/integrations
python3 "${project_dir}/scripts/integration-registry.py" \
    "${integrations_dir}" "${test_dir}/generated"
mapfile -t integration_sources < <(find "${integrations_dir}" -name '*.java' | sort)
# The automations: vocabulary, storage and engine, over a small org.json stand-in in the test
# tree, since the class speaks Android's org.json and the host has none.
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
# Integrations: the model, and the automations acting on their values.
java -cp "${test_dir}/automations" org.spazio17.muralis.IntegrationsTest
for integration_test in $(find "${integrations_dir}" -name '*Test.java' | sort); do
    java -cp "${test_dir}/automations" \
        "org.spazio17.muralis.integrations.$(basename "${integration_test}" .java)"
done
# When an integration asks its service: interval, floor, Retry-After, unavailable, reauth.
mkdir -p "${test_dir}/integrationschedule"
javac -d "${test_dir}/integrationschedule" \
    "${pure_java_dir}/IntegrationSchedule.java" \
    "${host_test_dir}/IntegrationScheduleTest.java"
java -cp "${test_dir}/integrationschedule" org.spazio17.muralis.IntegrationScheduleTest

# Which panel asks for an integration the fleet shares, and when the values it passed on are old.
mkdir -p "${test_dir}/fleetasker"
javac -d "${test_dir}/fleetasker" \
    "${pure_java_dir}/FleetAsker.java" \
    "${host_test_dir}/FleetAskerTest.java"
java -cp "${test_dir}/fleetasker" org.spazio17.muralis.FleetAskerTest

# Whether each panel of the fleet is healthy, the Fleet page's order and its redraw key.
mkdir -p "${test_dir}/fleethealth"
javac -d "${test_dir}/fleethealth" \
    "${pure_java_dir}/FleetHealth.java" \
    "${host_test_dir}/FleetHealthTest.java"
java -cp "${test_dir}/fleethealth" org.spazio17.muralis.FleetHealthTest

# The beacon distance: the trimmed running average, the model and the two calibration steps.
javac -d "${test_dir}/beacons" \
    "${pure_java_dir}/BeaconDistance.java" \
    "${host_test_dir}/BeaconDistanceTest.java"
java -cp "${test_dir}/beacons" org.spazio17.muralis.BeaconDistanceTest

# The generated colour schemes a person chooses on This panel: fifteen colours each, dark and light.
javac -d "${test_dir}/palettes" \
    "${pure_java_dir}/Palettes.java" \
    "${host_test_dir}/PalettesTest.java"
java -cp "${test_dir}/palettes" org.spazio17.muralis.PalettesTest

# The shapes the fleet of 0.7 builds on: shared or one-panel settings, and named lists.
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

# The playlist invariants a database would have held with a UNIQUE column and a transaction, and
# which this app holds in one JSON document instead: unique names, one active playlist, an ordered
# item list, and a reorder that refuses a stale order rather than half-applying it.
mkdir -p "${test_dir}/playlist"
javac -d "${test_dir}/playlist" \
    "${pure_java_dir}/PlaylistDocument.java" \
    "${pure_java_dir}/TinyJson.java" \
    "${host_test_dir}/PlaylistDocumentTest.java"
java -cp "${test_dir}/playlist" org.spazio17.muralis.PlaylistDocumentTest

# Where the corner tap targets land, per device, from whatever the platform reports. Extracted
# from the activity because three of its four cases need a device with visible system bars, and
# the wall panel is not always attached.
mkdir -p "${test_dir}/overlap"
javac -d "${test_dir}/overlap" \
    "${pure_java_dir}/SystemBarOverlap.java" \
    "${host_test_dir}/SystemBarOverlapTest.java"
java -cp "${test_dir}/overlap" org.spazio17.muralis.SystemBarOverlapTest

# Which "display off" a panel gets, and how a sleep that ended is judged. Extracted because the
# rows need a tablet on battery, off the allowlist, mid-update or mid-restart, one per row.
mkdir -p "${test_dir}/displayoff"
javac -d "${test_dir}/displayoff" \
    "${pure_java_dir}/DisplayOffPolicy.java" \
    "${host_test_dir}/DisplayOffPolicyTest.java"
java -cp "${test_dir}/displayoff" org.spazio17.muralis.DisplayOffPolicyTest

# The wait between broker connection attempts after one failed outright, which Paho's own
# reconnect does not cover. Extracted because testing it for real means stopping a broker and
# waiting up to five minutes per row.
mkdir -p "${test_dir}/mqttretry"
javac -d "${test_dir}/mqttretry" \
    "${pure_java_dir}/MqttConnectRetry.java" \
    "${host_test_dir}/MqttConnectRetryTest.java"
java -cp "${test_dir}/mqttretry" org.spazio17.muralis.MqttConnectRetryTest

# What the kernel says about the supply feeding a panel without a battery, against synthetic
# power_supply trees, because every vendor lays that directory out differently.
mkdir -p "${test_dir}/powersupply"
javac -d "${test_dir}/powersupply" \
    "${pure_java_dir}/PowerSupply.java" \
    "${host_test_dir}/PowerSupplyTest.java"
java -cp "${test_dir}/powersupply" org.spazio17.muralis.PowerSupplyTest

# The certificate fingerprint's format and the plain-HTTP redirect's refusal of a forged Host.
mkdir -p "${test_dir}/tls"
javac -d "${test_dir}/tls" \
    "${pure_java_dir}/TlsPresentation.java" \
    "${host_test_dir}/TlsPresentationTest.java"
java -cp "${test_dir}/tls" org.spazio17.muralis.TlsPresentationTest

# The optional PIN behind the tap combinations: its rules and its stored form.
mkdir -p "${test_dir}/pin"
javac -d "${test_dir}/pin" \
    "${pure_java_dir}/EscapePin.java" \
    "${host_test_dir}/EscapePinTest.java"
java -cp "${test_dir}/pin" org.spazio17.muralis.EscapePinTest

# The screensaver's clock and vocabulary: idle times, the hand-over to display off, the wake choice.
mkdir -p "${test_dir}/screensaver"
javac -d "${test_dir}/screensaver" \
    "${pure_java_dir}/ScreensaverPolicy.java" \
    "${pure_java_dir}/PictureSources.java" \
    "${pure_java_dir}/TinyJson.java" \
    "${host_test_dir}/ScreensaverPolicyTest.java"
java -cp "${test_dir}/screensaver" org.spazio17.muralis.ScreensaverPolicyTest

# The pictures' pure helpers and the JSON reader under the fleet and the playlists. And the
# upload body parser, where one boundary byte off corrupts pictures.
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

# The paid unlock's integrity check, against RSA key pairs generated by the test itself, so it
# proves acceptance and refusal against real signatures rather than fixtures.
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

# Mutual TLS between panels, judged by the key alone: real handshakes on the loopback.
mkdir -p "${test_dir}/fleettls"
javac -d "${test_dir}/fleettls" \
    "${pure_java_dir}/SelfSignedCertificate.java" \
    "${pure_java_dir}/FleetTls.java" \
    "${host_test_dir}/FleetTlsTest.java"
java -cp "${test_dir}/fleettls" org.spazio17.muralis.FleetTlsTest

# The join code: eight digits, single use, ten minutes, proven by SPAKE2, five tries, a lockout.
mkdir -p "${test_dir}/fleetjoin"
javac -d "${test_dir}/fleetjoin" \
    "${pure_java_dir}/FleetJoin.java" \
    "${pure_java_dir}/FleetInvite.java" \
    "${pure_java_dir}/Spake2.java" \
    "${host_test_dir}/FleetJoinTest.java" \
    "${host_test_dir}/FleetInviteTest.java"
java -cp "${test_dir}/fleetjoin" org.spazio17.muralis.FleetJoinTest
# The invitation for a new tablet: one hour, single use, Cancel, five failures.
java -cp "${test_dir}/fleetjoin" org.spazio17.muralis.FleetInviteTest

# The fleet document: canonical form, signature, and how two documents changed apart merge.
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
# Pro's lease through the fleet.
java -cp "${test_dir}/fleetdocument" org.spazio17.muralis.FleetTierTest

# The fleet's alerts: each said once, offline by one panel, the settings' checks.
mkdir -p "${test_dir}/fleetalerts"
javac -d "${test_dir}/fleetalerts" \
    "${pure_java_dir}/FleetAlerts.java" \
    "${pure_java_dir}/TinyJson.java" \
    "${host_test_dir}/FleetAlertsTest.java"
java -cp "${test_dir}/fleetalerts" org.spazio17.muralis.FleetAlertsTest

# What a panel withdraws over MQTT discovery: only what it announced itself.
mkdir -p "${test_dir}/withdrawals"
javac -d "${test_dir}/withdrawals" \
    "${pure_java_dir}/DiscoveryWithdrawals.java" \
    "${host_test_dir}/DiscoveryWithdrawalsTest.java"
java -cp "${test_dir}/withdrawals" org.spazio17.muralis.DiscoveryWithdrawalsTest

# A certificate and key a person uploads for the web admin: every shape, every refusal.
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

# The admin page's JavaScript lives in res/raw as real files (it used to be Java string
# literals, where a syntax error or a name collision shipped and only showed up as a blank box
# in somebody's browser; both happened, see admin_stats.js for the "pct" shadowing story). Real
# files get editor support, but still nothing executes them before a browser does, so this keeps
# checking the two failure classes that shipped: bracket/quote balance, and a function shadowed
# by a var of the same name (var hoists to the top of the enclosing function, so the shadow wins
# even where the declaration sits below the call).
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

    # Balance, which catches a dropped quote or bracket.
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
    # A function shadowed by a var of the same name.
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
    # Four scripts plus the stylesheet. A rename that stops them matching here would otherwise
    # turn this whole check into a silent no-op.
    failures.append("expected at least 5 admin assets, found %d" % checked)
if failures:
    for failure in failures:
        print("admin page asset: " + failure, file=sys.stderr)
    raise SystemExit(1)
print("admin page assets checked: balance and no shadowed helpers (%d files)" % checked)
PYCHECK

printf 'Muralis app host validation passed\n'
