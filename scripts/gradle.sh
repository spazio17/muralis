#!/usr/bin/env bash

set -euo pipefail

project_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
image_name=kiosk-android-builder:36

if [[ ! -d "${project_dir}/.android-sdk/platforms" ]]; then
    printf 'SDK not provisioned; run scripts/build-container.sh first.\n' >&2
    exit 1
fi

# AGP's default place does not survive in this container (see signingConfigs.debug in
# app/build.gradle).
keystore="${project_dir}/.gradle/kiosk-debug.keystore"
if [[ ! -f ${keystore} ]]; then
    printf 'Creating the debug keystore (once): %s\n' "${keystore}"
    podman run --rm \
        --userns=keep-id \
        --security-opt label=disable \
        --volume "${project_dir}/.gradle:/gradle" \
        "${image_name}" \
        keytool -genkeypair -noprompt \
            -keystore /gradle/kiosk-debug.keystore \
            -storepass android -keypass android \
            -alias androiddebugkey \
            -dname 'CN=Android Debug,O=Android,C=US' \
            -keyalg RSA -keysize 2048 -validity 10950
fi

# The password goes through the environment, so Gradle never logs or caches it.
key_dir=${MURALIS_KEY_DIR:-}
key_args=()
if [[ -f "${key_dir}/muralis-upload.p12" ]]; then
    if [[ -z ${MURALIS_KEYSTORE_PASSWORD:-} && -f "${key_dir}/.pw" ]]; then
        MURALIS_KEYSTORE_PASSWORD=$(<"${key_dir}/.pw")
    fi
    key_args=(
        --volume "${key_dir}/muralis-upload.p12:/keys/muralis-upload.p12:ro"
        --env "MURALIS_KEYSTORE=/keys/muralis-upload.p12"
        --env "MURALIS_KEYSTORE_PASSWORD=${MURALIS_KEYSTORE_PASSWORD:-}"
        --env "MURALIS_KEY_ALIAS=${MURALIS_KEY_ALIAS:-muralis-upload}"
    )
fi

version_args=()
if [[ -n ${MURALIS_VERSION_NAME:-} ]]; then
    version_args+=(--env "MURALIS_VERSION_NAME=${MURALIS_VERSION_NAME#v}")
elif version_name=$(git -C "${project_dir}" describe --tags --always --dirty 2>/dev/null); then
    version_args+=(--env "MURALIS_VERSION_NAME=${version_name#v}")
fi
if [[ -n ${MURALIS_VERSION_CODE:-} ]]; then
    version_args+=(--env "MURALIS_VERSION_CODE=${MURALIS_VERSION_CODE}")
elif commit_count=$(git -C "${project_dir}" rev-list --count HEAD 2>/dev/null); then
    version_args+=(--env "MURALIS_VERSION_CODE=$((1000 + commit_count))")
fi

# The container inherits nothing from this shell. Without the key purchases cannot be verified, and
# app/build.gradle refuses a signed release.
entitlement_args=()
license_key=${MURALIS_LICENSE_KEY:-}
if [[ -z ${license_key} && -f "${key_dir}/license-key.txt" ]]; then
    license_key=$(<"${key_dir}/license-key.txt")
fi
# Play Console prints the key wrapped across lines.
license_key=${license_key//[[:space:]]/}
if [[ -n ${license_key} ]]; then
    entitlement_args+=(--env "MURALIS_LICENSE_KEY=${license_key}")
else
    printf 'The licence key is missing (MURALIS_KEY_DIR or MURALIS_LICENSE_KEY): Pro cannot unlock in this build.\n' >&2
fi
if [[ -n ${MURALIS_PRO_OVERRIDE:-} ]]; then
    entitlement_args+=(--env "MURALIS_PRO_OVERRIDE=${MURALIS_PRO_OVERRIDE}")
fi
if [[ -n ${MURALIS_SETUP_APK_URL:-} ]]; then
    entitlement_args+=(--env "MURALIS_SETUP_APK_URL=${MURALIS_SETUP_APK_URL}")
fi

# --no-daemon: a daemon would be killed with the container and only costs startup work.
podman run --rm --interactive \
    --userns=keep-id \
    --security-opt label=disable \
    --volume "${project_dir}:/src" \
    --volume "${project_dir}/.android-sdk:/sdk" \
    --volume "${project_dir}/.gradle:/gradle" \
    "${key_args[@]+"${key_args[@]}"}" \
    "${version_args[@]+"${version_args[@]}"}" \
    "${entitlement_args[@]+"${entitlement_args[@]}"}" \
    "${image_name}" \
    gradle --project-dir /src --no-daemon "$@"
