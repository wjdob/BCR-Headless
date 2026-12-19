# BCR Headless

<img src="app/images/icon.svg" alt="BCR Headless icon" width="72" />

[![latest release badge](https://img.shields.io/github/v/release/wjdob/BCR-Headless?sort=semver)](https://github.com/wjdob/BCR-Headless/releases/latest)
[![license badge](https://img.shields.io/github/license/wjdob/BCR-Headless)](./LICENSE)

BCR Headless records calls on rooted Android devices with Magisk or KernelSU.
Manage recordings in the module WebUI without installing a separate recorder
app. Optional transcription runs on your phone without uploading your calls.

[Download the latest release](https://github.com/wjdob/BCR-Headless/releases/latest) |
[Changelog](./CHANGELOG.md) | [Troubleshooting](#troubleshooting)

<p>
  <img src="app/images/webui-recorder.png" alt="Recorder view" width="210" />
  <img src="app/images/webui-library.png" alt="Recording library" width="210" />
  <img src="app/images/webui-transcribe.png" alt="Transcription queue" width="210" />
  <img src="app/images/webui-diagnostics.png" alt="Diagnostics view" width="210" />
</p>

## Features

- Record supported calls in stereo or mono. Choose WAV/PCM, OGG/Opus or M4A/AAC.
- Set the recording folder, minimum call duration and audio quality.
- Search recordings, filter by transcript status and select across pages.
- Transcribe calls offline with timestamps and custom speaker names.
- Export transcripts as TXT, DOCX, SRT, VTT or JSON.

## Installation

1. Download the module ZIP from the [latest release](https://github.com/wjdob/BCR-Headless/releases/latest).
   Choose the file ending in `-headless.zip`, not the source code.
2. Install the ZIP in Magisk or KernelSU and reboot.
3. Open BCR Headless in KernelSU's WebUI or a compatible WebUI app such as
   KSUWebUI for Magisk.
4. Open **Recorder > Recorder settings**, turn on **Recording** and save.
   Recording is off by default on new installations.

**Updating:** Install the new ZIP over the existing module and reboot. Keep
enough free space for a temporary copy of any downloaded transcription models.
Updates preserve settings, recording history, queued jobs, downloaded components
and existing files.

| Files | Default folder |
| --- | --- |
| Recordings | `/sdcard/Recordings/BCRHeadless` |
| Transcripts | `/sdcard/Recordings/BCRHeadless/transcripts` |

You can change either folder independently. Use a full path starting with `/`.

## WebUI

### Recorder

<img src="app/images/webui-recorder.png" alt="Recorder health and settings" width="720" />

Check recording status, available storage and the last recording. Expand
**Recorder settings** to change how calls are recorded. Changes saved during
a call take effect after the recording finishes.

**Capture mode:** Stereo is preferred when supported. If one side of a call
is missing or distorted, try **Mono fallback**.

**Recording format:** WAV/PCM is the default. Choose OGG/Opus or M4A/AAC
to reduce file size. Each format remembers its own **Recording quality**.
The estimated storage per hour updates as you change quality or capture mode.

| Quality | OGG/Opus (kbps per channel) | M4A/AAC (kbps per channel) |
| --- | ---: | ---: |
| Storage saver | 12 | 24 |
| Balanced | 24 | 48 |
| High (default) | 48 | 64 |
| Custom | 6 to 255 | 24 to 128 |

Stereo uses roughly twice the space of mono at the same quality. If your
device rejects a custom bitrate, the recorder retries at **High** for that
call. Changing the format or quality does not convert existing recordings.

### Library

<img src="app/images/webui-library.png" alt="Searchable recording library" width="720" />

Search, sort and play recordings, or filter by transcript status to find
calls that still need transcription. You can preview existing transcripts
and add recordings to the queue across multiple pages. Skipped recordings
stay selected so you can resolve any conflicts.

Turn on **Recording history** in Recorder settings to see call direction
and duration for new recordings.

### Transcribe

<img src="app/images/webui-transcribe.png" alt="Transcriber activity and queue" width="720" />

1. Open **Transcriber settings**, enable **Transcriber**, choose the source
   language and transcript format, then save.
2. Under **Components**, select **Prepare**. Choose the option that matches
   the recordings you want to transcribe.
3. Add recordings from **Library** or **Transcribe**, then select **Start queue**.
   Adding files alone does not start transcription.

The queue shows progress and estimated time remaining. You can reorder,
retry or remove jobs. **Pause** keeps the current recording in the queue;
**Resume** restarts it from the beginning. **Stop** cancels the current job.
Interrupted jobs do not replace existing transcripts with partial files.

#### Transcriber Components

An internet connection is needed to download the components. After setup,
transcription runs offline with whisper.cpp.

- **Stereo** uses the selected Whisper model and labels each side of the call
  by its audio channel. Choose a multilingual model for languages other than English.
- **Mono fallback** uses an English-only TinyDiarize model to estimate
  when the speaker changes in a single audio channel.

For a mix of stereo and mono recordings, run **Prepare** once for each option.
Switching models keeps previous downloads. Wait for jobs and downloads to
finish before removing components.

### Diagnostics

<img src="app/images/webui-diagnostics.png" alt="On-demand diagnostics" width="720" />

Use **Run probe** to check device support. **Debug tracking** is off by
default. Enable it only while troubleshooting and turn it off afterward.

## Troubleshooting

- **OGG/Opus or M4A/AAC is unavailable:** Refresh **Recorder** after the phone
  finishes starting. If the format remains disabled, open **Diagnostics > Run probe**.
  Check `recording.available_formats`, `recording.format.opus.error` and
  `recording.format.aac.error`. If a selected format is unavailable when a call
  starts, the recorder uses WAV for that call and keeps your preference.
- **A transcription model is missing or fails verification:** Run **Prepare**
  again for the affected recording type. For stereo, check the **Whisper model**
  in **Transcriber settings** first.

When reporting a problem, include your Android version, ROM and relevant
error messages. Omit phone numbers, recording filenames and full logs.

## Current Limitations

- Call recording and available formats depend on your device and ROM.
- Transcription and speaker labels are experimental. Stereo works best
  with one person per channel. People sharing a channel may not be
  distinguished reliably.
- Recording rules, contact integration and filename templates from the
  original BCR app are not available in BCR Headless.

<details>
<summary>Advanced: shell commands and configuration</summary>

## Shell Control

From a root shell on the device:

```sh
cd /data/adb/modules/bcr.headless
sh ./action.sh status
sh ./action.sh config list
sh ./action.sh probe
sh ./action.sh transcriber status
sh ./action.sh output-health transcripts
```

To queue a recording without overwriting an existing transcript, then start
the queue:

```sh
sh ./action.sh transcriber enqueue skip /sdcard/Recordings/BCRHeadless/example.wav
sh ./action.sh transcriber start-worker
```

## Main Configuration Keys

| Setting | Keys |
| --- | --- |
| Recording | `recording.enabled`, `recording.stereo`, `recording.format` |
| Storage and history | `output.dir`, `recording.min_duration`, `recording.log_enabled` |
| Bitrate per channel | `recording.opus_kbps`, `recording.aac_kbps` |
| Transcription | `transcriber.enabled`, `transcriber.language`, `transcriber.output_format`, `transcriber.output_dir` |
| Speaker names | `transcriber.speaker_self_name`, `transcriber.speaker_remote_name` |
| Diagnostics | `debug.enabled` |

</details>

## Building from Source

With JDK 21 and the Android SDK installed, run:

```sh
./gradlew --no-daemon build zipRelease
```

The module ZIP is written to `app/build/distributions/release/`.

## Credits

BCR Headless is based on [BCR](https://github.com/chenxiaolong/BCR) by
Andrew Gunnerson (`chenxiaolong`) and its [contributors](https://github.com/chenxiaolong/BCR/graphs/contributors).
Interface icons are from [Lucide](https://lucide.dev), distributed under
the ISC/MIT license terms.

## License

This project remains GPLv3. See [`LICENSE`](./LICENSE).
