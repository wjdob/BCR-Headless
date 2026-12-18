/*
 * SPDX-FileCopyrightText: 2026 wjdob
 * SPDX-License-Identifier: GPL-3.0-only
 */

@file:Suppress("DEPRECATION")

package com.chiller3.bcr.headless

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.os.Build
import android.os.Looper
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import java.io.File

object HeadlessMain {
    @JvmStatic
    fun main(args: Array<String>) {
        require(args.isNotEmpty()) {
            "Expected subcommand: daemon <module_dir> <output_dir> <min_duration> <log_enabled> <notifications_enabled> <stereo_enabled> <recording_format> [kbps_per_channel] | probe <module_dir> <output_dir> | open-output-dir <output_dir> | open-recording <path> | transcriber ..."
        }

        when (args[0]) {
            "daemon" -> runDaemon(args)
            "probe" -> runProbe(args)
            "recording-capability" -> runRecordingCapability()
            "recording-formats" -> HeadlessRecordingFormat.probe().forEach(::println)
            "remove-assets" -> removeAssets(File(args[1]), args[2], args.getOrNull(3)?.let(::File))
            "clear-history" -> RecordingLogStore(File(args[1], ".state/recording-log.json")).clear()
            "open-output-dir" -> runOpenOutputDir(args)
            "open-recording" -> runOpenRecording(args)
            "transcriber" -> HeadlessTranscriber.run(args.drop(1).toTypedArray())
            else -> throw IllegalArgumentException("Unknown subcommand: ${args[0]}")
        }
    }

    private fun runDaemon(args: Array<String>) {
        require(args.size >= 4) {
            "Usage: daemon <module_dir> <output_dir> <min_duration> <log_enabled> <notifications_enabled> [stereo_enabled] [recording_format] [kbps_per_channel]"
        }

        val moduleDir = File(args[1])
        val outputDir = File(args[2])
        val minDurationSeconds = args[3].toIntOrNull() ?: 0
        // Shell scripts pass booleans as 1/0, so accept both human-readable
        // and shell-style forms to keep WebUI toggles and daemon behavior in
        // sync.
        val logEnabled = parseBooleanArg(args.getOrNull(4), defaultValue = true)
        val notificationsEnabled = parseBooleanArg(args.getOrNull(5), defaultValue = true)
        val stereoEnabled = parseBooleanArg(args.getOrNull(6), defaultValue = false)
        val recordingFormat = HeadlessRecordingFormat.fromConfigValue(args.getOrNull(7))
        val context = getSystemContext()

        HeadlessDaemon(
            context = context,
            config = HeadlessConfig(
                moduleDir = moduleDir,
                outputDir = outputDir,
                minDurationSeconds = minDurationSeconds,
                logEnabled = logEnabled,
                notificationsEnabled = notificationsEnabled,
                stereoEnabled = stereoEnabled,
                recordingFormat = recordingFormat,
                bitrate = recordingFormat.bitrateParam(args.getOrNull(8)),
            ),
        ).start()

        Looper.loop()
    }

    private fun runProbe(args: Array<String>) {
        require(args.size >= 3) {
            "Usage: probe <module_dir> <output_dir>"
        }

        val moduleDir = File(args[1])
        val outputDir = File(args[2])
        HeadlessRecordingFormat.probe().forEach(::println)
        val context = getSystemContext()
        val telephonyManager = context.getSystemService(TelephonyManager::class.java)
        val telecomManager = context.getSystemService(TelecomManager::class.java)
        val minBuffer = AudioRecord.getMinBufferSize(
            HeadlessRecorderSession.DEFAULT_SAMPLE_RATE.toInt(),
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )

        println("module.dir=${moduleDir.absolutePath}")
        println("output.dir=${outputDir.absolutePath}")
        println("output.dir.exists=${outputDir.exists()}")
        println("output.dir.parent.exists=${outputDir.parentFile?.exists() == true}")
        println("sdk.int=${Build.VERSION.SDK_INT}")
        println("system.context=${context.packageName}")
        println("telephony.present=${telephonyManager != null}")
        println("call.state=${telephonyManager?.callState ?: -1}")
        println("telecom.present=${telecomManager != null}")
        // Probe output should follow the same runtime permission contract as the
        // daemon itself so local debugging and CI lint agree on the access pattern.
        val canReadPhoneState =
            context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) ==
                PackageManager.PERMISSION_GRANTED ||
                (
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        context.checkSelfPermission(Manifest.permission.READ_BASIC_PHONE_STATE) ==
                        PackageManager.PERMISSION_GRANTED
                    )
        val telecomInCall = if (canReadPhoneState) {
            try {
                telecomManager?.isInCall == true
            } catch (_: Exception) {
                false
            }
        } else {
            false
        }
        println("telecom.in_call=$telecomInCall")
        println("voice_call.min_buffer=${minBuffer}")
    }

    internal fun runRecordingCapability(
        formats: List<String> = HeadlessRecordingFormat.probe(),
        probeInput: () -> HeadlessRecorderSession.VoiceCallCapability = {
            HeadlessRecorderSession.probeVoiceCallCapability(preferStereo = true)
        },
        emit: (String) -> Unit = ::println,
    ) {
        // Output encoders are independent of whether VOICE_CALL is available right now.
        formats.forEach(emit)
        val capability = try {
            probeInput()
        } catch (_: Exception) {
            emit("recording.voice_call_probe_status=unavailable")
            emit("recording.voice_call_probe_note=Call audio could not be checked. Stereo will be tried first.")
            return
        }
        emit("recording.voice_call_stereo_supported=${if (capability.stereoSupported) 1 else 0}")
        emit("recording.detected_mode=${capability.detectedMode}")
        emit("recording.voice_call_probe_status=${capability.status}")
        emit("recording.voice_call_probe_note=${capability.note}")
    }

    private fun runOpenOutputDir(args: Array<String>) {
        require(args.size >= 2) {
            "Usage: open-output-dir <output_dir>"
        }

        val outputDir = File(args[1])
        val target = HeadlessIntents.createOpenOutputDirTarget(outputDir)
        try {
            // Delegate the launch to the shell's `am start` path instead of the
            // synthetic helper context. Some ROMs reject activity launches from
            // the root-side helper UID even when normal shell launches work.
            val result = ShellCommandRunner.run(
                "am",
                "start",
                "--grant-read-uri-permission",
                "-a",
                Intent.ACTION_VIEW,
                "-d",
                target.uri.toString(),
                "-t",
                target.mimeType,
            )

            if (result.exitCode == 0) {
                println("opened.output_dir=${outputDir.absolutePath}")
            } else {
                println(
                    "open_output_dir.unavailable=" +
                        result.stderr.ifBlank { result.stdout }.ifBlank { "am start failed" },
                )
            }
        } catch (e: Exception) {
            println("open_output_dir.unavailable=${e.localizedMessage ?: e.javaClass.simpleName}")
            println("open_output_dir.path=${outputDir.absolutePath}")
        }
    }

    private fun runOpenRecording(args: Array<String>) {
        require(args.size >= 2) {
            "Usage: open-recording <path>"
        }

        val file = File(args[1])
        if (!file.exists()) {
            println("open_recording.missing=${file.absolutePath}")
            return
        }

        val target = HeadlessIntents.createOpenRecordingTarget(file)

        try {
            val result = ShellCommandRunner.run(
                "am",
                "start",
                "--grant-read-uri-permission",
                "-a",
                Intent.ACTION_VIEW,
                "-d",
                target.uri.toString(),
                "-t",
                target.mimeType,
            )

            if (result.exitCode == 0) {
                println("opened.recording=${file.absolutePath}")
            } else {
                println(
                    "open_recording.unavailable=" +
                        result.stderr.ifBlank { result.stdout }.ifBlank { "am start failed" },
                )
            }
        } catch (e: Exception) {
            println("open_recording.unavailable=${e.localizedMessage ?: e.javaClass.simpleName}")
        }
    }

    private fun getSystemContext(): Context {
        if (Looper.getMainLooper() == null) {
            // app_process entrypoints do not have an application lifecycle, so
            // bootstrap a main looper explicitly before touching framework
            // services that expect one.
            Looper.prepareMainLooper()
        }

        val activityThreadClass = Class.forName("android.app.ActivityThread")
        val systemMain = activityThreadClass.getDeclaredMethod("systemMain")
        val activityThread = systemMain.invoke(null)
        val getSystemContext = activityThreadClass.getDeclaredMethod("getSystemContext")

        return getSystemContext.invoke(activityThread) as Context
    }

    private fun parseBooleanArg(
        value: String?,
        defaultValue: Boolean,
    ): Boolean = when (value?.trim()?.lowercase()) {
        null, "" -> defaultValue
        "1", "true", "yes", "on" -> true
        "0", "false", "no", "off" -> false
        else -> defaultValue
    }
}
