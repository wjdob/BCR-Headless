# BCR Headless 1.3.1

**Recording formats:** Fixed [#1](https://github.com/wjdob/BCR-Headless/issues/1).
After updating and rebooting, open Recorder. Refresh if only WAV appears.
Diagnostics > Run probe now reports individual encoder errors.

- Recorder changes wait for active calls to finish. History errors no longer
  delete completed audio. Improved handling of consecutive calls and caller lookup.
- Improved update preservation, queue recovery and transcript conflict handling.
- Fixed stereo and mono component selection, model verification and removal.
- Reduced polling work and fixed cross-page selection and stale status.

**Upgrading:** Install the ZIP over the existing module and reboot. Allow
enough space for a staged copy of downloaded components. Run Prepare Components
if the selected model fails verification. Recording and transcription remain
device-dependent.

[Installation](https://github.com/wjdob/BCR-Headless/blob/v1.3.1/README.md) |
[Changelog](https://github.com/wjdob/BCR-Headless/blob/v1.3.1/CHANGELOG.md)
