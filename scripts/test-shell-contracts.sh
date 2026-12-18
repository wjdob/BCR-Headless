#!/usr/bin/env bash

# SPDX-FileCopyrightText: 2026 wjdob
# SPDX-License-Identifier: GPL-3.0-only

set -euo pipefail

root_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
fixtures_dir="${root_dir}/scripts/fixtures/shell"
temp_dir=$(mktemp -d)
trap 'rm -rf "${temp_dir}"' EXIT

fail() {
    printf 'Shell contract failed: %s\n' "$*" >&2
    exit 1
}

assert_contains() {
    file=${1}
    expected=${2}
    grep -Fq "${expected}" "${file}" || fail "missing '${expected}' in ${file}"
}

prepare_module() {
    module_dir=${1}
    mkdir -p "${module_dir}/tools" "${module_dir}/.state" "${module_dir}/.config"
    cp "${root_dir}/app/magisk/action.sh" "${module_dir}/action.sh"
    cp "${root_dir}/app/magisk/post-fs-data.sh" "${module_dir}/post-fs-data.sh"
    cp "${root_dir}/app/magisk/module_common.sh" "${module_dir}/module_common.sh"
    cp "${root_dir}/app/magisk/customize.sh" "${module_dir}/customize.sh"
    touch "${module_dir}/tools/bcr-headless.apk"
    cat > "${module_dir}/module.prop" <<'EOF'
id=bcr.headless
version=v1.3.0
EOF
}

fake_bin="${temp_dir}/bin"
mkdir -p "${fake_bin}"
cat > "${fake_bin}/app_process" <<EOF
#!/usr/bin/env bash
printf '%s\n' "\$3" >> "${temp_dir}/helper-calls"
case " \$* " in
    *" transcriber status "*) cat "${fixtures_dir}/transcriber-status.json" ;;
    *" remove-assets "*) exit 1 ;;
    *" transcriber library "*) cat "${fixtures_dir}/library-page.json" ;;
    *" recording-capability "*)
        printf '%s\n' \
            'recording.available_formats=wav,opus,aac' \
            'recording.detected_mode=stereo' \
            'recording.voice_call_stereo_supported=1' \
            'recording.voice_call_probe_status=supported' \
            'recording.voice_call_probe_note=Stereo capture available'
        ;;
    *" recording-formats "*)
        [[ "\${TEST_FORMATS:-}" != fail ]] || exit 1
        printf 'recording.available_formats=%s\n' "\${TEST_FORMATS:-wav,opus,aac}"
        ;;
    *) printf 'unexpected helper command: %s\n' "\$*" >&2; exit 2 ;;
esac
EOF
chmod +x "${fake_bin}/app_process"

config_module="${temp_dir}/config-module"
config_bin="${temp_dir}/config-bin"
ksud_calls="${temp_dir}/ksud-calls"
prepare_module "${config_module}"
mkdir -p "${config_bin}"
cat > "${config_bin}/ksud" <<EOF
#!/usr/bin/env bash
printf '%s\n' "\$*" >> "${ksud_calls}"
if [[ "\${1:-}" == module && "\${2:-}" == config && "\${3:-}" == get ]]; then
    printf 'native-%s' "\${4:-unknown}"
fi
EOF
chmod +x "${config_bin}/ksud"
printf 'local-output' > "${config_module}/.config/output.dir"
config_value=$(PATH="${config_bin}:${fake_bin}:${PATH}" sh "${config_module}/action.sh" config get output.dir)
[[ "${config_value}" == local-output ]] || fail 'local config mirror was not preferred'
[[ ! -e "${ksud_calls}" ]] || fail 'ksud was invoked for a locally mirrored setting'
rm -f "${config_module}/.config/output.dir"
config_value=$(PATH="${config_bin}:${fake_bin}:${PATH}" sh "${config_module}/action.sh" config get output.dir)
[[ "${config_value}" == native-output.dir ]] || fail 'KernelSU config fallback was not read'
[[ $(cat "${config_module}/.config/output.dir") == native-output.dir ]] || fail 'KernelSU fallback was not cached locally'

runtime_module="${temp_dir}/runtime-module"
media_dir="${temp_dir}/media"
prepare_module "${runtime_module}"
PATH="${fake_bin}:${PATH}" sh "${runtime_module}/post-fs-data.sh"
[[ ! -s "${temp_dir}/helper-calls" ]] || fail 'post-fs-data launched an Android helper before Zygote'
history=$(PATH="${fake_bin}:${PATH}" sh "${runtime_module}/action.sh" recording-log list)
[[ "$history" == '[]' ]] || fail 'missing history did not produce an empty list'
[[ ! -e "${runtime_module}/.state/recording-log.json" ]] || fail 'history read wrote a file'
mkdir -p "${media_dir}/transcripts"
printf '%s' "${media_dir}" > "${runtime_module}/.config/output.dir"
printf '%s' "${media_dir}/transcripts" > "${runtime_module}/.config/transcriber.output_dir"
printf '1' > "${runtime_module}/.config/transcriber.enabled"
cp "${fixtures_dir}/components-ready.env" "${runtime_module}/.state/transcriber-components.env"

snapshot_output="${temp_dir}/snapshot.txt"
PATH="${fake_bin}:${PATH}" sh "${runtime_module}/action.sh" \
    ui-snapshot transcriber 0 20 '' all newest all > "${snapshot_output}"
grep '^@@' "${snapshot_output}" > "${temp_dir}/snapshot.sections"
diff -u "${fixtures_dir}/ui-snapshot.sections" "${temp_dir}/snapshot.sections"
assert_contains "${snapshot_output}" 'component.whisper_cli.status=ready'
assert_contains "${snapshot_output}" '"selectedTranscriptExists": true,'
assert_contains "${snapshot_output}" 'recording.available_formats=wav,opus,aac'

# Simulate a preserved v1.3.0 cache after an unsuccessful boot-time probe.
printf 'wav' > "${runtime_module}/.config/recording.available_formats"
printf 'aac' > "${runtime_module}/.config/recording.format"
printf '0' > "${runtime_module}/.config/recording.stereo"
recorder_output="${temp_dir}/recorder.txt"
recorder_snapshot() {
    TEST_FORMATS="$1" PATH="${fake_bin}:${PATH}" sh "${runtime_module}/action.sh" \
        ui-snapshot recorder > "${recorder_output}"
    assert_contains "${recorder_output}" 'recording.format=aac'
    assert_contains "${recorder_output}" 'recording.stereo=0'
}
recorder_snapshot wav,aac
assert_contains "${recorder_output}" 'recording.available_formats=wav,aac'
recorder_snapshot fail
assert_contains "${recorder_output}" 'recording.available_formats=wav,aac'
assert_contains "${recorder_output}" 'recording.format_probe_failed=1'
recorder_snapshot wav,ogg,m4a
assert_contains "${recorder_output}" 'recording.available_formats=wav,aac'
assert_contains "${recorder_output}" 'recording.format_probe_failed=1'
recorder_snapshot wav,opus,aac
assert_contains "${recorder_output}" 'recording.available_formats=wav,opus,aac'
assert_contains "${recorder_output}" 'recording.format_probe_failed=0'
recorder_snapshot fail
assert_contains "${recorder_output}" 'recording.available_formats=wav,opus,aac'
assert_contains "${recorder_output}" 'recording.format_probe_failed=0'
[[ $(grep -c '^recording-capability$' "${temp_dir}/helper-calls") == 1 ]] || fail 'format refresh reopened call audio'
[[ $(grep -c '^recording-formats$' "${temp_dir}/helper-calls") == 4 ]] || fail 'unexpected encoder probe count'
assert_contains "$recorder_output" 'recording.opus_kbps=48'
assert_contains "$recorder_output" 'recording.aac_kbps=64'
sh "$runtime_module/action.sh" config set recording.opus_kbps 32 >/dev/null
sh "$runtime_module/action.sh" config set recording.aac_kbps 24 >/dev/null
for invalid in 'opus 5' 'opus 256' 'aac 23' 'aac 129' 'aac 24.5' 'opus auto' 'aac 000'; do
    if sh "$runtime_module/action.sh" config set "recording.${invalid% *}_kbps" "${invalid#* }" 2>/dev/null; then
        fail "accepted invalid bitrate $invalid"
    fi
done

printf 'daemon.running=1\nrecorder.state=recording\nlast.result=saved\n' > "$runtime_module/.state/runtime.env"
printf '%s 1\n' "$$" > "$runtime_module/.state/daemon.pid"
printf 'MissingRelativePath' > "$runtime_module/.config/output.dir"
PATH="$fake_bin:$PATH" sh "$runtime_module/action.sh" status > "$recorder_output"
[[ $(grep -c '^daemon.running=' "$recorder_output") == 1 ]] || fail 'duplicate daemon state'
assert_contains "$recorder_output" 'daemon.running=0'
assert_contains "$recorder_output" 'last.result=saved'
assert_contains "$recorder_output" 'output.dir.writable=0'
assert_contains "$recorder_output" 'recording.opus_kbps=32'
assert_contains "$recorder_output" 'recording.aac_kbps=24'
if sh "$runtime_module/action.sh" config set output.dir relative 2>/dev/null; then fail 'relative path accepted'; fi
printf '%s' "$media_dir" > "$runtime_module/.config/output.dir"
printf '%s' 'https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-small.bin' > "$runtime_module/.config/transcriber.model_url"
PATH="$fake_bin:$PATH" sh "$runtime_module/action.sh" ui-snapshot activity > "$recorder_output"
assert_contains "$recorder_output" '@@TRANSCRIBER'
if grep -q '^@@RECORDINGS' "$recorder_output"; then fail 'poll queried library'; fi
assert_contains "$runtime_module/.config/transcriber.model_path" '/models/ggml-small.bin'
if (cd "$runtime_module" && PATH="$fake_bin:$PATH" sh ./action.sh transcriber remove-component base_model 2>/dev/null); then
    fail 'removal helper failure masked by status'
fi
(
    cd "$runtime_module"
    BASH_ARGV0=./action.sh
    . ./module_common.sh
    run_helper_foreground() { printf '%s\n' "${!#}"; }
    for mode in 0 1; do
        config_set recording.stereo "$mode"
        for requested in stereo mono; do
            prepare_profile=$requested
            component_status_reset "$requested"
            assert_contains "$transcriber_components_file" "transcriber.components.profile=$requested"
            [[ $(install_transcriber_dependencies_foreground "$prepare_profile") == "$requested" ]] || fail 'profile overridden'
        done
    done
)

while IFS= read -r expected; do
    assert_contains "${snapshot_output}" "${expected}"
done < "${fixtures_dir}/path-health.expected"
grep -Eq '^output\.dir\.free_bytes=[0-9]+$' "${snapshot_output}" || \
    fail 'output free-space health is missing or invalid'
health_output="${temp_dir}/transcript-health.txt"
PATH="${fake_bin}:${PATH}" sh "${runtime_module}/action.sh" output-health transcripts > "${health_output}"
assert_contains "${health_output}" 'health.kind=transcripts'
assert_contains "${health_output}" "health.path=${media_dir}/transcripts"
assert_contains "${health_output}" 'health.writable=1'

legacy_module="${temp_dir}/legacy-module"
prepare_module "${legacy_module}"
printf '0' > "${legacy_module}/.config/output.write_metadata"
printf '1' > "${legacy_module}/.config/transcriber.auto_queue"
printf '1' > "${legacy_module}/.config/transcriber.auto_queue_require_charging"
printf '30' > "${legacy_module}/.config/transcriber.auto_queue_charge_delay_seconds"
printf '/sdcard/Download/custom-whisper.zip' > "${legacy_module}/.config/transcriber.whisper_local_path"
printf 'https://example.invalid/whisper-cli.zip' > "${legacy_module}/.config/transcriber.whisper_url"
printf 'https://example.invalid/tools.env' > "${legacy_module}/.config/transcriber.whisper_manifest_url"
printf 'https://example.invalid/model.bin' > "${legacy_module}/.config/transcriber.model_url"
printf 'https://example.invalid/tdrz.bin' > "${legacy_module}/.config/transcriber.tinydiarize_model_url"
PATH="${fake_bin}:${PATH}" sh "${legacy_module}/action.sh" ui-snapshot recorder > /dev/null

legacy_actual="${temp_dir}/legacy-config.actual"
for key in recording.log_enabled debug.enabled transcriber.speaker_remote_name; do
    printf '%s=' "${key}" >> "${legacy_actual}"
    cat "${legacy_module}/.config/${key}" >> "${legacy_actual}"
    printf '\n' >> "${legacy_actual}"
done
diff -u "${fixtures_dir}/legacy-config.expected" "${legacy_actual}"
for removed in transcriber.auto_queue transcriber.auto_queue_require_charging transcriber.auto_queue_charge_delay_seconds; do
    [[ ! -e "${legacy_module}/.config/${removed}" ]] || fail "legacy key ${removed} was not removed"
done
for removed in transcriber.whisper_local_path transcriber.whisper_url; do
    [[ ! -e "${legacy_module}/.config/${removed}" ]] || fail "unsupported source key ${removed} was not removed"
done
[[ $(cat "${legacy_module}/.config/transcriber.whisper_manifest_url") == 'https://github.com/wjdob/BCR-Headless/releases/download/transcriber-tools/transcriber-tools.env' ]] || fail 'manifest source was not restored'
[[ $(cat "${legacy_module}/.config/transcriber.model_url") == 'https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-base.en.bin' ]] || fail 'Whisper model source was not restored'
[[ $(cat "${legacy_module}/.config/transcriber.tinydiarize_model_url") == 'https://huggingface.co/akashmjn/tinydiarize-whisper.cpp/resolve/main/ggml-small.en-tdrz.bin' ]] || fail 'TinyDiarize source was not restored'

modules_root="${temp_dir}/modules"
current_module="${modules_root}/bcr.headless"
staged_module="${temp_dir}/staged-module"
user_media="${temp_dir}/user-media"
mkdir -p "${current_module}/.config" "${current_module}/.state" \
    "${current_module}/tools/transcriber" "${staged_module}/system/addon.d" "${user_media}/transcripts"
cp "${root_dir}/app/magisk/customize.sh" "${staged_module}/customize.sh"
cat > "${staged_module}/module.prop" <<'EOF'
id=bcr.headless
version=v1.3.0
EOF
printf '%s' "${user_media}" > "${current_module}/.config/output.dir"
printf '32' > "${current_module}/.config/recording.opus_kbps"
printf '24' > "${current_module}/.config/recording.aac_kbps"
printf 'native-cli' > "${current_module}/tools/transcriber/whisper-cli"
printf 'recording-history' > "${current_module}/.state/recording-log.json"
printf 'queue-state' > "${current_module}/.state/transcriber-queue.json"
printf '1' > "${current_module}/.state/transcriber.pause"
printf 'runtime-state' > "${current_module}/.state/transcriber-runtime.json"
printf 'component-state' > "${current_module}/.state/transcriber-components.env"
printf 'manifest-state' > "${current_module}/.state/transcriber-tools.env"
printf 'daemon-log' > "${current_module}/.state/daemon.log"
printf 'transcriber-log' > "${current_module}/.state/transcriber.log"
printf 'keep recording' > "${user_media}/call.wav"
printf 'keep transcript' > "${user_media}/transcripts/call.txt"

MODPATH="${staged_module}" BCR_MODULES_DIR="${modules_root}" sh "${staged_module}/customize.sh"
while IFS= read -r relative; do
    [[ -f "${staged_module}/${relative}" ]] || fail "update did not preserve ${relative}"
    cmp "${current_module}/${relative}" "${staged_module}/${relative}" || \
        fail "preserved file changed: ${relative}"
done < "${fixtures_dir}/preserved-files.txt"
[[ ! -e "${staged_module}/.state/daemon.pid" ]] || fail 'stale daemon PID was preserved'
assert_contains "$staged_module/.config/recording.opus_kbps" '32'
assert_contains "$staged_module/.config/recording.aac_kbps" '24'
[[ $(cat "${user_media}/call.wav") == 'keep recording' ]] || fail 'recording media changed during update'
[[ $(cat "${user_media}/transcripts/call.txt") == 'keep transcript' ]] || fail 'transcript media changed during update'
[[ -f "$staged_module/.state/transcriber.pause" ]] || fail 'lost paused state'
mkdir -p "$temp_dir/copy-failure"
printf '#!/bin/sh\nexit 1\n' > "$temp_dir/copy-failure/cp"
chmod +x "$temp_dir/copy-failure/cp"
if PATH="$temp_dir/copy-failure:$PATH" MODPATH="$staged_module" BCR_MODULES_DIR="$modules_root" sh "$staged_module/customize.sh" 2>/dev/null; then
    fail 'update continued after failed configuration copy'
fi

printf 'Shell contract checks passed\n'
