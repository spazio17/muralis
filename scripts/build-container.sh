#!/usr/bin/env bash

set -euo pipefail

project_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
image_name=kiosk-android-builder:36

# From 2026-08-31 Google Play requires new apps and updates to target API 36; build-tools tracks the
# same level. The floor moves every August:
# https://developer.android.com/google/play/requirements/target-sdk
sdk_packages=(
    "platform-tools"
    "platforms;android-36"
    "build-tools;36.0.0"
)

podman build \
    --tag "${image_name}" \
    --file "${project_dir}/build/Containerfile.android" \
    "${project_dir}/build"

mkdir -p "${project_dir}/.android-sdk" "${project_dir}/.gradle"

# sdkmanager offers no non-interactive flag for the licence prompts.
podman run --rm \
    --userns=keep-id \
    --security-opt label=disable \
    --volume "${project_dir}/.android-sdk:/sdk" \
    --volume "${project_dir}/.gradle:/gradle" \
    "${image_name}" \
    bash -lc "yes | sdkmanager --sdk_root=/sdk --licenses >/dev/null \
        && sdkmanager --sdk_root=/sdk ${sdk_packages[*]@Q}"

printf 'Muralis Android builder ready: %s\n' "${image_name}"
