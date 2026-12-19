# BCR Headless

<img src="app/images/icon.svg" alt="BCR Headless icon" width="72" />

[![latest release badge](https://img.shields.io/github/v/release/wjdob/BCR-Headless?sort=semver)](https://github.com/wjdob/BCR-Headless/releases/latest)
[![license badge](https://img.shields.io/github/license/wjdob/BCR-Headless)](./LICENSE)

BCR Headless is a call recording module for rooted Android devices running
Magisk or KernelSU. Based on [BCR](https://github.com/chenxiaolong/BCR) by
Andrew Gunnerson, it runs in the background and is managed through a WebUI
instead of a standalone Android application.

It also supports offline call transcription using
[whisper.cpp](https://github.com/ggml-org/whisper.cpp).

[Download latest release](https://github.com/wjdob/BCR-Headless/releases/latest) |
[Changelog](./CHANGELOG.md) |
[Report an issue](https://github.com/wjdob/BCR-Headless/issues)

## Features

- Automatic recording of incoming and outgoing calls
- Stereo recording with mono fallback
- WAV/PCM, OGG/Opus and M4A/AAC recording formats
- Configurable recording quality, minimum duration and output directory
- Recording library with search, playback and transcript previews
- Optional offline transcription with speaker labels and timestamps
- TXT, DOCX, SRT, VTT and JSON transcript formats
- Light and dark themes

## Screenshots

<p>
  <img src="app/images/webui-recorder.png" alt="Recorder view" width="210" />
  <img src="app/images/webui-library.png" alt="Recording library" width="210" />
  <img src="app/images/webui-transcribe.png" alt="Transcription queue" width="210" />
  <img src="app/images/webui-diagnostics.png" alt="Diagnostics view" width="210" />
</p>

## Requirements

- A rooted Android device with Magisk or KernelSU
- A compatible WebUI application, such as KSUWebUI, if using Magisk
- A device and ROM that support call recording

## Installation

1. Download the ZIP ending in `-headless.zip` from the [latest release](https://github.com/wjdob/BCR-Headless/releases/latest).
2. Install the ZIP through Magisk or KernelSU and reboot.
3. Open BCR Headless in your WebUI.
4. Under **Recorder > Recorder settings**, enable **Recording** and select **Save changes**.

Recording is off by default on a fresh installation.

I recommend making a short test call and checking that you can hear both
sides of the conversation before relying on the recorder.

### Updating

Install the new ZIP over the existing module and reboot. There's no need
to uninstall the previous version.

Updates preserve your settings, recordings, transcripts, recording history,
transcription queue and downloaded models. If you've installed transcription
models, leave enough free space for a temporary copy during the update.

## Recording

### Stereo and mono

BCR Headless uses stereo by default when your device supports it. On
compatible devices, each side of the conversation is recorded on a separate
channel. This also helps the transcriber tell the two speakers apart.

If one side of the call is missing, unusually quiet or distorted, change
**Capture mode** to **Mono fallback** and try another test call.

### Recording formats

| Format | Description |
| --- | --- |
| **WAV/PCM** | Uncompressed audio. The default recording format. |
| **OGG/Opus** | Efficient compression, particularly well suited to speech. |
| **M4A/AAC** | Compressed audio with broad playback compatibility. |

The available formats depend on your device's audio encoders.

### Recording quality

OGG/Opus and M4A/AAC each remember their own quality setting.

| Quality | OGG/Opus | M4A/AAC |
| --- | ---: | ---: |
| Storage saver | 12 kbps | 24 kbps |
| Balanced | 24 kbps | 48 kbps |
| High (default) | 48 kbps | 64 kbps |
| Custom | 6 to 255 kbps | 24 to 128 kbps |

These bitrates are per channel. At the same quality, stereo recordings use
roughly twice as much space as mono recordings. **Recording quality** shows
the estimated storage per hour.

**Balanced** is a good starting point for everyday calls if storage is a concern.

### Storage

| Content | Default directory |
| --- | --- |
| Recordings | `/sdcard/Recordings/BCRHeadless` |
| Transcripts | `/sdcard/Recordings/BCRHeadless/transcripts` |

You can change either directory independently in the WebUI. Use a full path
starting with `/`.

To discard short calls, set **Minimum duration** in seconds. Leave it at
`0` to keep all recordings.

Changes to recorder settings made during a call take effect once the call ends.

## Recording Library

The **Library** lists recordings in your recording directory. You can search
by filename, sort by date or file size, and filter by transcript status.

Play a recording, preview its transcript or select several calls and tap
**Queue**. Your selection carries over between pages.

Enable **Recording history** in **Recorder settings** to see the direction
and duration of new calls.

## Offline Transcription

BCR Headless uses whisper.cpp to transcribe calls on your device. You'll
need an internet connection to download the components during setup.
After that, transcription works offline.

### Getting started

1. Open **Transcribe > Transcriber settings** and enable **Transcriber**.
2. Choose the language spoken in your recordings and the transcript format, then select **Save changes**.
3. Under **Components**, select **Prepare**.
4. Choose **Stereo** or **Mono fallback** to match the recordings you want to transcribe.
5. Once the components are ready, select your recordings and tap **Add selected**.
6. Select **Start queue**.

### Speaker separation

**Stereo**

When each side of the conversation has its own audio channel, BCR Headless
uses those channels to label the speakers. The default names are
`Speaker A` for your side and `Speaker B` for the other side. You can change
both names in **Transcriber settings**.

**Mono fallback**

Mono recordings contain both sides of the conversation on a single channel.
BCR Headless uses [TinyDiarize](https://github.com/akashmjn/tinydiarize)
to estimate when the speaker changes. The included model supports English only.

If your library contains both stereo and mono recordings, run **Prepare**
once for each option.

### Language and model selection

English is the default language. For stereo recordings in another language,
choose a multilingual Whisper model and set **Source language** to the
language spoken in the call.

| Model | Language support |
| --- | --- |
| Base English | English |
| Base multilingual | Multiple languages |
| Small English | English |
| Small multilingual | Multiple languages |

The Small models generally produce more accurate transcripts but take
longer to run and require more storage and memory.

### Transcript formats

| Format | Intended use |
| --- | --- |
| TXT | Plain text |
| DOCX | Editable Word document |
| SRT | SubRip subtitles |
| VTT | WebVTT subtitles |
| JSON | Structured transcript data |

Transcripts include timestamps and speaker labels. Here's an excerpt from
an example stereo transcript in plain text:

```text
[00:00:02.000 --> 00:00:02.800] Speaker A: Hello?
[00:00:04.000 --> 00:00:07.500] Speaker B: Hi, are you still available this afternoon?
[00:00:08.000 --> 00:00:11.200] Speaker A: Yes, anytime after three should work.
[00:00:12.000 --> 00:00:14.600] Speaker B: Perfect. I'll call you around four.
```

If a transcript already exists in the selected format, you can skip it,
overwrite it or cancel the operation.

### Managing the queue

Start the queue manually when you're ready. You can add more recordings
while the queue is running, change their order, retry failed jobs or remove
them from the queue.

- **Pause** returns the current recording to the queue.
- **Resume** restarts the interrupted recording from the beginning.
- **Stop** cancels the current job.

When you disable transcription, you can also remove the downloaded
components to free up storage.

## Troubleshooting

### Only WAV/PCM is available

Refresh the **Recorder** tab once your device has finished booting.

If OGG/Opus or M4A/AAC is still unavailable, open **Diagnostics > Run probe**
and check these entries:

```text
recording.available_formats
recording.format.opus.error
recording.format.aac.error
```

If your preferred format is temporarily unavailable when a call begins,
BCR Headless uses WAV for that call and keeps your preference for the next one.

### Only one side of the call is audible

Switch to **Mono fallback** in **Recorder settings** and make another test
call. Some devices accept stereo mode but only record one side of the call.

### Transcription components are missing

Check that the installed components match the recording. Stereo recordings
require a Whisper model, while mono recordings require TinyDiarize.

If a component is missing or fails verification, run **Prepare** again for
the appropriate recording type.

### Reporting an issue

If you encounter a problem, please [open an issue](https://github.com/wjdob/BCR-Headless/issues)
and include:

- Device manufacturer and model
- Android version and ROM
- Magisk or KernelSU version
- BCR Headless version
- Steps to reproduce the problem
- Relevant diagnostic messages

**Debug tracking** is off by default. You can enable it under **Diagnostics**
while troubleshooting.

Please remove phone numbers, filenames and other personal information
from diagnostic output before posting it.

## Known Limitations

- Call recording support depends on the device and ROM.
- Transcription and speaker separation are experimental.
- Speaker separation works best with two participants on separate channels.
  People sharing a channel may not be identified reliably.
- Transcription speed and accuracy depend on the device, model and recording quality.

BCR Headless doesn't currently include the recording rules, contact
integration or custom filename templates available in the original BCR app.

## Advanced Configuration

<details>
<summary>Shell commands and configuration keys</summary>

From a root shell on your device, change to the module directory:

```sh
cd /data/adb/modules/bcr.headless
```

| Command | Description |
| --- | --- |
| `sh ./action.sh status` | Recorder status |
| `sh ./action.sh config list` | Current configuration |
| `sh ./action.sh probe` | Device compatibility checks |
| `sh ./action.sh restart` | Restart the recorder |
| `sh ./action.sh logs` | Recorder logs |
| `sh ./action.sh transcriber status` | Transcriber status |
| `sh ./action.sh transcriber start-worker` | Start the queue |
| `sh ./action.sh transcriber pause` | Pause the queue |
| `sh ./action.sh transcriber resume` | Resume the queue |
| `sh ./action.sh transcriber stop` | Stop the current job |

### Configuration keys

| Setting | Configuration key |
| --- | --- |
| Recording | `recording.enabled` |
| Recording directory | `output.dir` |
| Minimum duration | `recording.min_duration` |
| Recording history | `recording.log_enabled` |
| Stereo recording | `recording.stereo` |
| Recording format | `recording.format` |
| Opus bitrate | `recording.opus_kbps` |
| AAC bitrate | `recording.aac_kbps` |
| Transcription | `transcriber.enabled` |
| Transcript directory | `transcriber.output_dir` |
| Source language | `transcriber.language` |
| Transcript format | `transcriber.output_format` |
| Local speaker name | `transcriber.speaker_self_name` |
| Remote speaker name | `transcriber.speaker_remote_name` |
| Debug tracking | `debug.enabled` |

</details>

## Building from Source

With JDK 21 and the Android SDK installed, run:

```sh
./gradlew --no-daemon build zipRelease
```

The module ZIP is written to `app/build/distributions/release/`.

## Credits

BCR Headless is based on [BCR](https://github.com/chenxiaolong/BCR) by
Andrew Gunnerson (`chenxiaolong`) and its
[contributors](https://github.com/chenxiaolong/BCR/graphs/contributors).

- [whisper.cpp](https://github.com/ggml-org/whisper.cpp) for offline speech recognition
- [TinyDiarize](https://github.com/akashmjn/tinydiarize) for speaker turn detection in mono recordings
- [Lucide](https://lucide.dev) for interface icons, distributed under the ISC/MIT license terms

## License

BCR Headless is licensed under the [GNU General Public License v3.0](./LICENSE).
