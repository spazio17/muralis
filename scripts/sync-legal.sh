#!/usr/bin/env bash
# The texts have one editable source, the public muralis-site repository. The release workflow
# refuses to release while they differ.

set -euo pipefail

project_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
site_dir=${1:-"${project_dir}/../muralis-site"}

if [[ ! -f "${site_dir}/legal/privacy.txt" ]]; then
    printf 'No canonical texts at %s/legal/; pass the muralis-site checkout as the first argument.\n' \
        "${site_dir}" >&2
    exit 1
fi

changed=0
for name in privacy.txt terms.txt; do
    source_file="${site_dir}/legal/${name}"
    target_file="${project_dir}/app/src/main/res/raw/${name}"
    if cmp -s "${source_file}" "${target_file}"; then
        printf 'res/raw/%s already matches legal/%s\n' "${name}" "${name}"
    else
        cp "${source_file}" "${target_file}"
        printf 'res/raw/%s updated from legal/%s\n' "${name}" "${name}"
        changed=1
    fi
done

if [[ ${changed} -eq 1 ]]; then
    printf 'Review with git diff, then commit.\n'
fi
