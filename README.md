# BCR Headless

<img src="app/images/icon.svg" alt="BCR Headless icon" width="72" />

[![latest release badge](https://img.shields.io/github/v/release/wjdob/BCR-Headless?sort=semver)](https://github.com/wjdob/BCR-Headless/releases/latest)
[![license badge](https://img.shields.io/github/license/wjdob/BCR-Headless)](./LICENSE)

BCR Headless is a call recorder module for rooted Android devices. Recording,
configuration, diagnostics, and optional offline transcription are managed from
the module WebUI; no visible companion app is installed.

<p>
  <img src="app/images/webui-recorder.png" alt="Recorder view" width="210" />
  <img src="app/images/webui-library.png" alt="Recording library" width="210" />
  <img src="app/images/webui-transcribe.png" alt="Transcription queue" width="210" />
  <img src="app/images/webui-diagnostics.png" alt="Diagnostics view" width="210" />
</p>

## Credits

This project is based on the original BCR project by Andrew Gunnerson
(`chenxiaolong`) and its contributors.

- Original project: https://github.com/chenxiaolong/BCR
- Original author: Andrew Gunnerson
- Original contributors: see the upstream repository history and contributors
  list
- Interface icons: [Lucide](https://lucide.dev), distributed under its ISC/MIT
  license terms

## Headless Architecture

This rebuild replaces the original system-app interface with a module-owned
runtime and WebUI:

- the helper APK is installed under `tools/bcr-headless.apk`
- configuration and runtime state are stored inside the module
- KernelSU module configuration is updated when that interface is available
- the WebUI is the primary control surface
- Whisper.cpp transcription is optional and runs entirely on the device

## Features

- headless boot-time recorder daemon
- Magisk and KernelSU module packaging
- stereo `VOICE_CALL` capture when supported, with mono fallback
- `WAV/PCM`, `OGG/Opus`, and `M4A/AAC` recording formats
- separate Opus and AAC quality preferences with estimated storage per hour
- configurable output directory and minimum recording duration
- optional module recording history
- compact, searchable, paginated recording library
- persistent multi-selection and transcript availability filters
- manual offline transcription queue with pause, resume, stop, retry, reorder,
  and removal controls
- timestamped `TXT`, `DOCX`, `SRT`, `VTT`, and `JSON` transcripts
- configurable local and remote speaker names
- stereo channel separation and best-effort mono TinyDiarize labeling
- temporary PCM normalization for compressed recordings
- component preparation matched to stereo or mono-fallback operation
- on-demand diagnostics with debug tracking disabled by default
- in-place update preservation for configuration, history, queue state, logs,
  downloaded components, recordings, and transcripts
- atomic transcript publication so interrupted work cannot replace a valid file

## Current Limitations

- transcription and speaker labeling remain experimental
- mono speaker labeling requires a TinyDiarize-capable model
- stereo labeling is optimized for the common two-side call case
- different people sharing one channel may not always be distinguished
- auto-record rules, contacts integration, and filename templates from the
  original BCR app are not part of this headless rebuild

## Installation

1. Build or download the module ZIP.
2. Install it through Magisk or KernelSU.
3. Reboot.
4. Open the module WebUI and review the Recorder settings.
5. To use transcription, enable it and select `Prepare Components`.

The default recording directory is `/sdcard/Recordings/BCRHeadless`. The
default transcript directory is `/sdcard/Recordings/BCRHeadless/transcripts`.
Existing configured paths and user media are preserved during module updates.
Use absolute paths for both folders. Allow enough free space to stage the
installed components during an upgrade. If critical state cannot be copied,
installation stops and reports the affected item.

## WebUI

### Recorder

<img src="app/images/webui-recorder.png" alt="Recorder health and settings" width="720" />

The Recorder view presents daemon health, active recording state, detected
capture support, output health, free space, and the latest recording before its
editable settings.

Saving settings during a call requests a restart after the current recording
finishes. A pending change is shown until the recorder can safely restart.

If a recording format is greyed out, refresh **Recorder** after the phone
finishes starting. This checks the encoders without opening the call input.
For details, select **Diagnostics > Run probe** and look for
`recording.available_formats`, `recording.format.opus.error` or `recording.format.aac.error`.
If the selected encoder is unavailable when a call starts, the recorder uses
WAV for that call and keeps your preference for the next one.

Choose **Recorder settings > Recording format** to use Opus or AAC. Each
format remembers its own bitrate. **High** matches the previous defaults.
WAV remains the default recording format and has no bitrate control.

| Quality | OGG/Opus (kbps per channel) | M4A/AAC (kbps per channel) |
| --- | ---: | ---: |
| Storage saver | 12 | 24 |
| Balanced | 24 | 48 |
| High | 48 | 64 |
| Custom | 6 to 255 | 24 to 128 |

The hourly estimate uses the selected mode. Stereo targets twice the mono
bitrate; actual sizes depend on the encoder and whether capture falls back
to mono. If the encoder rejects a selected rate during setup, the recorder
retries at High for that call. Existing files are not converted.

### Library

<img src="app/images/webui-library.png" alt="Searchable recording library" width="720" />

The Library provides fast server-side search, transcript filtering, sorting,
paging, persistent selection, recording actions, inline queue actions, and
transcript preview.
Duration and direction appear when a matching recording history entry exists.
When adding a selection spanning multiple pages, skipped recordings stay
selected so you can resolve conflicts.

### Transcribe

<img src="app/images/webui-transcribe.png" alt="Transcriber activity and queue" width="720" />

Transcription is deliberately manual. Adding recordings does not start the
worker; select `Start Queue` when processing should begin. The active job and
queue show stage, progress, elapsed time, ETA, timestamps, output target, and
recoverable errors. Component details expand only while preparing or
troubleshooting.

The queue checks the components required by the selected files, including
mixed mono and stereo recordings. Pause keeps the current job queued for a
fresh start. Stop cancels the active job. A stale job is recovered after a
worker crash without automatically starting transcription. Distinct sources
with the same filename stem receive disambiguated transcript names.

### Diagnostics

<img src="app/images/webui-diagnostics.png" alt="On-demand diagnostics" width="720" />

Diagnostics keeps troubleshooting controls and raw details out of the primary
workflow. Debug tracking is off by default; probe and log output appears only
when requested.

## Transcriber Components

`Prepare Components` offers two sets:

- `Stereo`: the device-matched Whisper.cpp CLI and selected Whisper model
- `Mono fallback`: the device-matched Whisper.cpp CLI and selected
  TinyDiarize-capable model

The repository-owned `Transcriber tools` workflow builds Android CLI packages
for supported ABIs. Its pinned Whisper.cpp source and build matrix are stored in
`scripts/transcriber-tools.env`. Preparation reads the release manifest,
selects the matching package and verifies its checksum. Models are verified
against curated SHA-256 digests before installation. Switching presets
keeps other downloaded models available for later use. A model stored under
the wrong name by a previous version may need to be prepared again.
Wait for active jobs and downloads to finish before removing components.

## Shell Control

```bash
su -c sh /data/adb/modules/bcr.headless/action.sh ui-snapshot recorder
su -c sh /data/adb/modules/bcr.headless/action.sh status
su -c sh /data/adb/modules/bcr.headless/action.sh output-health transcripts
su -c sh /data/adb/modules/bcr.headless/action.sh config list
su -c sh /data/adb/modules/bcr.headless/action.sh restart
su -c sh /data/adb/modules/bcr.headless/action.sh probe
su -c sh /data/adb/modules/bcr.headless/action.sh logs
su -c sh /data/adb/modules/bcr.headless/action.sh transcriber status
su -c sh /data/adb/modules/bcr.headless/action.sh ui-snapshot activity
su -c sh /data/adb/modules/bcr.headless/action.sh transcriber library 0 40 '' all newest all
su -c sh /data/adb/modules/bcr.headless/action.sh transcriber enqueue skip /sdcard/Recordings/BCRHeadless/example.wav
su -c sh /data/adb/modules/bcr.headless/action.sh transcriber start-worker
```

Run the action script without arguments to display the complete command list.

## Main Configuration Keys

- `recording.enabled`
- `output.dir`
- `recording.min_duration`
- `recording.log_enabled`
- `recording.stereo`
- `recording.format`
- `recording.opus_kbps` (default `48`, per channel)
- `recording.aac_kbps` (default `64`, per channel)
- `recording.available_formats`
- `debug.enabled`
- `transcriber.enabled`
- `transcriber.output_dir`
- `transcriber.language`
- `transcriber.output_format`
- `transcriber.speaker_self_name`
- `transcriber.speaker_remote_name`
- `transcriber.whisper_path`
- `transcriber.model_path`
- `transcriber.tinydiarize_model_path`
- `transcriber.whisper_manifest_url`
- `transcriber.model_url`
- `transcriber.tinydiarize_model_url`

## Versioning

This rebuild uses its own version line and does not inherit the original BCR
release numbering.

- `1.0.0` is the first standalone headless release
- `1.3.1` is the previous public release
- `1.3.2` is the current public release

## Building And Testing

Use JDK 21 and an Android SDK, then run:

```bash
./gradlew --no-daemon build zipRelease
bash scripts/check-contracts.sh
bash scripts/verify-release.sh 1.3.2 app/build/distributions/release/BCR-Headless-1.3.2-headless.zip
```

Open `app/magisk/webroot/index.html?mock=1` through a local HTTP server to use
the browser mock adapter without a rooted device. The release ZIP is written to
`app/build/distributions/release/`.

Optional Gradle properties:

- `-PprojectUrl=https://github.com/<you>/<repo>`
- `-PreleaseMetadataBranch=main`

## Publishing A Release

1. Update the version, release notes and changelogs. Stage the next Magisk
   metadata in `app/magisk/updates/release/next.json` using the same fields as
   `info.json`. Leave `info.json` pointing to the last working download.
2. Push the release commit to `main` first and wait for CI. Tag that exact
   commit `vX.Y.Z` and push the tag. The workflow does not create or move tags.
3. The build job keeps the verified ZIP and checksum for 30 days. The publish
   job verifies the tag, commit and files, then checks both uploaded digests
   before publishing. It never replaces assets or promotes a private draft.
4. Download both files from the public release and run `sha256sum -c` on the
   checksum. Once verified, rename `next.json` over `info.json` and commit that
   change to `main`. This last step enables the update for Magisk users.

For a manual build, use **Release module** with `publish=false`. Set
`draft=false` for a downloadable stable artifact. Private tests require a
`-test.N` version, `draft=true` and `publish=true` to attach files to an
unpublished draft. No draft ZIP is stored as an Actions artifact.

### Recovering Publication

If the **publish** job fails, correct the cause and select **Re-run failed jobs**
on the original run. The job reuses that run's artifact, resumes a matching
draft and stops on conflicting assets. Do not retag, replace a published ZIP,
or rerun the entire workflow to retry publication.

If GitHub denies the workflow token, a maintainer can publish the same files
with an authenticated GitHub CLI. In a clean checkout of the exact release tag,
verify the run's repository, workflow and `headSha` against `git rev-parse HEAD`
before using the build job's artifact. In Bash:

```bash
set -e
version=X.Y.Z
run_id=RUN_ID
gh run view "$run_id" --json workflowName,headSha,headBranch
test "$(gh run view "$run_id" --json headSha --jq .headSha)" = "$(git rev-parse HEAD)"
dir=$(mktemp -d)
zip="BCR-Headless-$version-headless.zip"
gh run download "$run_id" --name "$zip" --dir "$dir"
bash scripts/verify-release.sh "$version" "$dir/$zip"
node scripts/publish-release.mjs "$version" "$dir" --publish
```

Use this only for stable releases built with this workflow. An already
published matching release is a no-op. A different digest, missing public
asset or unrelated draft requires manual review.

## License

This project remains GPLv3. See [`LICENSE`](./LICENSE).
