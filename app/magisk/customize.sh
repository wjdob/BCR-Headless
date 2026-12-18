#!/system/bin/sh

# SPDX-FileCopyrightText: 2024 Harin Lee
# SPDX-License-Identifier: GPL-3.0-only

# Fail the staged update rather than booting with incomplete user state.
preservation_failed() {
    message="BCR Headless: unable to preserve $1. Check storage and retry."
    if command -v abort >/dev/null 2>&1; then
        abort "$message"
    fi
    echo "$message" >&2
    exit 1
}

copy_tree_preserve() {
    src="${1}"
    dest="${2}"

    [ -d "${src}" ] || return 0
    mkdir -p "${dest}" || return 1
    cp -af "${src}/." "${dest}/" || return 1
    if [ "${3:-}" = verify ]; then
        for setting in "${src}"/*; do
            [ -f "$setting" ] || continue
            cmp -s "$setting" "${dest}/${setting##*/}" || return 1
        done
    fi
}

copy_file_preserve() {
    src="${1}"
    dest="${2}"

    [ -f "${src}" ] || return 0
    mkdir -p "${dest%/*}" || return 1
    cat "${src}" > "${dest}" 2>/dev/null || return 1
    cmp -s "$src" "$dest"
}

preserve_existing_state() {
    [ -n "${MODPATH}" ] || return 0
    module_prop_file="${MODPATH}/module.prop"
    [ -f "${module_prop_file}" ] || return 0

    module_id=$(grep '^id=' "${module_prop_file}" 2>/dev/null | cut -d= -f2-)
    [ -n "${module_id}" ] || return 0

    modules_root="${BCR_MODULES_DIR:-/data/adb/modules}"
    current_modpath="${modules_root}/${module_id}"
    [ -d "${current_modpath}" ] || return 0
    [ "${current_modpath}" != "${MODPATH}" ] || return 0

    copy_tree_preserve "${current_modpath}/.config" "${MODPATH}/.config" verify || preservation_failed configuration
    copy_tree_preserve "${current_modpath}/tools/transcriber" "${MODPATH}/tools/transcriber" || preservation_failed components

    for state_file in \
        recording-log.json \
        transcriber-queue.json \
        transcriber-runtime.json \
        transcriber-components.env \
        transcriber-tools.env \
        transcriber.pause; do
        copy_file_preserve "${current_modpath}/.state/${state_file}" "${MODPATH}/.state/${state_file}" || preservation_failed "$state_file"
    done

    # Active logs can grow during the copy.
    for log in daemon.log transcriber.log; do
        if [ -f "$current_modpath/.state/$log" ]; then
            mkdir -p "$MODPATH/.state" || preservation_failed logs
            cp "$current_modpath/.state/$log" "$MODPATH/.state/$log" || preservation_failed "$log"
        fi
    done

    rm -f \
        "${MODPATH}/.state/daemon.pid" \
        "${MODPATH}/.state/runtime.env" \
        "${MODPATH}/.state/transcriber.pid" \
        "${MODPATH}/.state/transcriber.stop" \
        "${MODPATH}/.state/daemon.restart" \
        "${MODPATH}/.state/transcriber-components.pid"
}

[ -n "$MODPATH" ] && preserve_existing_state
