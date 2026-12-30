#!/usr/bin/env bash
# The whole of /dev/bus/usb, because the bus and device numbers change on every replug. Not
# --privileged, which mounts every host device node and fails when one of them is stale.

set -euo pipefail

project_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
image_name=kiosk-android-builder:36

podman run --rm --interactive \
    --userns=keep-id \
    --security-opt label=disable \
    --volume /dev/bus/usb:/dev/bus/usb \
    --volume "${project_dir}:/src" \
    --volume "${project_dir}/.android-sdk:/sdk" \
    --volume "${project_dir}/.gradle:/gradle" \
    "${image_name}" \
    /sdk/platform-tools/adb "$@"
