/*
 * SPDX-FileCopyrightText: 2026 wjdob
 * SPDX-License-Identifier: GPL-3.0-only
 */

@file:Suppress("DEPRECATION")

package com.chiller3.bcr.headless

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.telecom.TelecomManager
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.annotation.RequiresApi
import com.chiller3.bcr.output.CallDirection
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.Executors
import kotlin.system.exitProcess

data class HeadlessConfig(
    val moduleDir: File,
    val outputDir: File,
    val minDurationSeconds: Int,
    val logEnabled: Boolean,
    val notificationsEnabled: Boolean,
    val stereoEnabled: Boolean,
    val recordingFormat: HeadlessRecordingFormat,
    val bitrate: UInt?,
)

class HeadlessDaemon(
    private val context: Context,
    private val config: HeadlessConfig,
) : HeadlessRecorderSession.Listener {
    private val stateDir = File(config.moduleDir, ".state")
    private val statusWriter = StatusWriter(File(stateDir, "runtime.env"))
    private val recordingLogStore = RecordingLogStore(File(stateDir, "recording-log.json"))
    private val telephonyManager = context.getSystemService(TelephonyManager::class.java)
    private val telecomManager = context.getSystemService(TelecomManager::class.java)
    private val notifier = HeadlessNotifier(config.notificationsEnabled)

    private val completion = Executors.newSingleThreadExecutor()
    private val lifecycle = RecorderLifecycle(
        ::startRecorder, File(stateDir, "daemon.restart"), ::handoffRestart,
    )
    @Volatile private var observationVersion = 0L
    private var lastPollState: Int? = null
    private var lastPollSource = "poll_uninitialized"

    private var modernListener: HeadlessCallStateCallback? = null
    private var legacyListener: HeadlessLegacyCallStateListener? = null
    private var broadcastReceiver: HeadlessPhoneStateReceiver? = null
    private var poller: Thread? = null

    fun start() {
        stateDir.mkdirs()
        config.outputDir.mkdirs()
        if (config.logEnabled) bestEffort("initialize history") { recordingLogStore.ensureExists() }

        // Keep runtime state explicit so UAT can distinguish "daemon is alive"
        // from "daemon can actually observe call state on this ROM".
        statusWriter.update(
            mapOf(
                "daemon.running" to "1",
                "daemon.mode" to "headless",
                "recorder.state" to "idle",
                "config.output_dir" to config.outputDir.absolutePath,
                "config.min_duration" to config.minDurationSeconds.toString(),
                "config.log_enabled" to config.logEnabled.toString(),
                "config.notifications_enabled" to config.notificationsEnabled.toString(),
                "config.stereo_enabled" to config.stereoEnabled.toString(),
                "config.recording_format" to config.recordingFormat.configValue,
                "config.bitrate_per_channel" to config.bitrate?.toString(),
                "telephony.monitor_mode" to "callback+broadcast+poll",
                "telephony.callback_registered" to "0",
                "telephony.receiver_registered" to "0",
                "telephony.poller_running" to "0",
                "last.error" to null,
            ),
        )

        checkNotNull(telephonyManager) { "TelephonyManager service is unavailable" }
        notifier.ensureChannels()

        registerPhoneStateReceiver()
        registerTelephonyListener()
        startPollingFallback()
    }

    private fun registerPhoneStateReceiver() {
        try {
            val receiver = HeadlessPhoneStateReceiver(::onPhoneStateBroadcast)
            broadcastReceiver = receiver
            val filter = IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED)

            // Some ROMs appear to hide TelephonyManager state from this root-side
            // process even though the daemon is alive. A dynamic PHONE_STATE
            // receiver gives us a second call-state path without reinstalling a
            // visible user app.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                context.registerReceiver(receiver, filter)
            }

            statusWriter.update(mapOf("telephony.receiver_registered" to "1"))
            println("Registered ACTION_PHONE_STATE_CHANGED receiver")
        } catch (e: Exception) {
            statusWriter.update(
                mapOf(
                    "telephony.receiver_registered" to "0",
                    "telephony.receiver_error" to (e.localizedMessage ?: e.javaClass.simpleName),
                ),
            )
            println(
                "Phone-state broadcast unavailable on this ROM: " +
                    (e.localizedMessage ?: e.javaClass.simpleName),
            )
        }
    }

    private fun registerTelephonyListener() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val listener = HeadlessCallStateCallback { state ->
                    onCallStateChanged(state, "telephony_callback")
                }
                modernListener = listener
                telephonyManager.registerTelephonyCallback(context.mainExecutor, listener)
            } else {
                @Suppress("DEPRECATION")
                val listener = HeadlessLegacyCallStateListener { state, number ->
                    onCallStateChanged(state, "phone_state_listener", number)
                }
                legacyListener = listener
                @Suppress("DEPRECATION")
                telephonyManager.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
            }

            statusWriter.update(mapOf("telephony.callback_registered" to "1"))
            println("Registered TelephonyManager call-state listener")
        } catch (e: Exception) {
            statusWriter.update(
                mapOf(
                    "telephony.callback_registered" to "0",
                    "telephony.callback_error" to (e.localizedMessage ?: e.javaClass.simpleName),
                ),
            )
            println(
                "Telephony callback unavailable on this ROM: " +
                    (e.localizedMessage ?: e.javaClass.simpleName),
            )
        }
    }

    private fun onPhoneStateBroadcast(intent: Intent) {
        val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
        val mapped = when (state) {
            TelephonyManager.EXTRA_STATE_RINGING -> TelephonyManager.CALL_STATE_RINGING
            TelephonyManager.EXTRA_STATE_OFFHOOK -> TelephonyManager.CALL_STATE_OFFHOOK
            TelephonyManager.EXTRA_STATE_IDLE -> TelephonyManager.CALL_STATE_IDLE
            else -> return
        }

        onCallStateChanged(
            mapped, "phone_state_broadcast", intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER),
        )
    }

    private fun startPollingFallback() {
        val thread = Thread(
            {
                println("Started call-state polling fallback")
                statusWriter.update(mapOf("telephony.poller_running" to "1"))

                while (!Thread.currentThread().isInterrupted) {
                    try {
                        val version = observationVersion
                        val sample = pollCurrentState()

                        if (sample.state != lastPollState || sample.source != lastPollSource) {
                            lastPollState = sample.state
                            lastPollSource = sample.source
                            statusWriter.update(
                                mapOf(
                                    "telephony.poll_state" to (sample.state?.let(::serializeCallState) ?: "unknown"),
                                    "telephony.poll_source" to sample.source,
                                ),
                            )
                        }

                        onCallStateChanged(sample.state, sample.source, pollVersion = version)
                    } catch (e: Exception) {
                        statusWriter.update(
                            mapOf(
                                "telephony.poll_error" to (e.localizedMessage ?: e.javaClass.simpleName),
                            ),
                        )
                        System.err.println("Call-state polling failed")
                        e.printStackTrace()
                    }

                    lifecycle.checkRestart()
                    Thread.sleep(POLL_INTERVAL_MS)
                }
            },
            "HeadlessCallStatePoller",
        )
        thread.isDaemon = true
        poller = thread
        thread.start()
    }

    private fun pollCurrentState(): PolledState {
        val telephonyState = try {
            telephonyManager.callState
        } catch (e: Exception) {
            statusWriter.update(
                mapOf(
                    "telephony.poll_call_state_error" to (e.localizedMessage ?: e.javaClass.simpleName),
                ),
            )
            null
        }

        if (telephonyState != null && telephonyState != TelephonyManager.CALL_STATE_IDLE) {
            return PolledState(telephonyState, "telephony_manager_poll")
        }

        // TelecomManager state is only a fallback for ROMs where direct call-state
        // callbacks fail. Guard it behind the same runtime permission check that
        // lint expects, and keep the fallback limited to normal in-call state.
        val telecomInCall = if (
            context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) ==
                PackageManager.PERMISSION_GRANTED ||
                (
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        context.checkSelfPermission(Manifest.permission.READ_BASIC_PHONE_STATE) ==
                        PackageManager.PERMISSION_GRANTED
                    )
        ) {
            try {
                telecomManager?.isInCall
            } catch (e: Exception) {
                statusWriter.update(
                    mapOf(
                        "telephony.telecom_poll_error" to
                            (e.localizedMessage ?: e.javaClass.simpleName),
                    ),
                )
                null
            }
        } else {
            null
        }

        val state = polledCallState(telephonyState, telecomInCall)
        return PolledState(
            state,
            when {
                state == null -> "unavailable"
                telecomInCall == true || telephonyState == null -> "telecom_manager_poll"
                else -> "telephony_manager_poll"
            },
        )
    }

    @Synchronized
    private fun onCallStateChanged(
        state: Int?,
        source: String,
        number: String? = null,
        pollVersion: Long? = null,
    ) {
        // A callback received during a slow binder query is newer than that poll.
        if (pollVersion != null && observationVersion != pollVersion) return
        if (state == null) return
        observationVersion++
        if (!lifecycle.observe(state, number)) return
        val name = serializeCallState(state)
        println("Call state changed: $name via $source")
        statusWriter.update(
            mapOf(
                "telephony.call_state" to name,
                "telephony.last_source" to source,
                "last.event" to "call-$name",
            ),
        )
    }

    private fun startRecorder(direction: CallDirection): () -> Unit {
        val session = HeadlessRecorderSession(
            outputDir = config.outputDir,
            minDurationSeconds = config.minDurationSeconds,
            direction = direction,
            stereoEnabled = config.stereoEnabled,
            recordingFormat = config.recordingFormat,
            bitrate = config.bitrate,
            listener = this,
        )
        session.start()
        statusWriter.update(
            mapOf(
                "recorder.state" to "recording",
                "recording.direction" to direction.name.lowercase(),
                "last.error" to null,
            ),
        )
        completion.execute {
            bestEffort("notify recording start") {
                notifier.showRecordingInProgress(config.outputDir, direction)
            }
        }
        return session::requestStop
    }

    override fun onRecorderFinished(result: HeadlessRecorderSession.Result) {
        lifecycle.captureFinished { call ->
            statusWriter.update(mapOf("recorder.state" to "finalizing"))
            completion.execute {
                try {
                    finalizeRecording(result, call)
                } finally {
                    lifecycle.finalized {
                        statusWriter.update(mapOf("recorder.state" to "idle", "recording.direction" to null))
                    }
                }
            }
        }
    }

    private fun finalizeRecording(result: HeadlessRecorderSession.Result, call: RecorderCall) {
        val number = try {
            HeadlessCallLogResolver.resolveRecentNumber(context, call)
        } catch (e: Exception) {
            System.err.println("Cannot resolve phone number: ${e.message}")
            null
        }
        val finalResult = try {
            maybeRenameOutputFile(result, number)
        } catch (e: Exception) {
            System.err.println("Cannot rename recording: ${e.message}")
            result
        }
        val historyError = if (config.logEnabled) {
            bestEffort("append history") { appendRecordingLog(finalResult, number) }
        } else {
            null
        }

        println(
            "Recorder finished: status=${finalResult.status.serializedName}, " +
                "duration=${finalResult.durationSeconds}, error=${finalResult.error}",
        )
        statusWriter.update(
            mapOf(
                "last.result" to finalResult.status.serializedName,
                "last.output" to finalResult.outputFile?.absolutePath,
                "last.duration_secs" to finalResult.durationSeconds?.toString(),
                "last.audio_channels" to finalResult.channelCount?.toString(),
                "last.error" to finalResult.error,
                "last.history_error" to historyError,
                "last.event" to "recording-finished",
                "last.phone_number" to number?.display,
            ),
        )
        bestEffort("notify recording completion") {
            notifier.dismissRecordingInProgress()
            when (finalResult.status) {
                HeadlessRecorderSession.Status.Succeeded -> finalResult.outputFile?.let {
                    notifier.showRecordingSuccess(config.outputDir, it, finalResult.durationSeconds)
                }
                HeadlessRecorderSession.Status.Failed ->
                    notifier.showRecordingFailure(config.outputDir, finalResult.error)
                HeadlessRecorderSession.Status.DiscardedTooShort ->
                    notifier.showRecordingDiscarded(config.outputDir, finalResult.durationSeconds)
            }
        }
    }

    private fun handoffRestart() {
        val module = config.moduleDir.canonicalFile
        val script = File(module, "action.sh")
        check(script.isFile) { "Missing restart helper: $script" }
        // The shell owns the marker and waits for this PID to exit before loading settings.
        ProcessBuilder(
            "sh", script.absolutePath, "restart-after-exit", android.os.Process.myPid().toString(),
        )
            .directory(module)
            .redirectInput(File("/dev/null"))
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.appendTo(File(stateDir, "daemon.log")))
            .start()
        exitProcess(0)
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private class HeadlessCallStateCallback(
        private val handler: (Int) -> Unit,
    ) : TelephonyCallback(), TelephonyCallback.CallStateListener {
        override fun onCallStateChanged(state: Int) {
            handler(state)
        }
    }

    private class HeadlessPhoneStateReceiver(
        private val handler: (Intent) -> Unit,
    ) : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            if (intent?.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) {
                return
            }

            handler(intent)
        }
    }

    @Suppress("DEPRECATION")
    private class HeadlessLegacyCallStateListener(
        private val handler: (Int, String?) -> Unit,
    ) : PhoneStateListener() {
        @Deprecated("PhoneStateListener is only used for pre-Android 12 compatibility")
        override fun onCallStateChanged(state: Int, phoneNumber: String?) {
            super.onCallStateChanged(state, phoneNumber)
            handler(state, phoneNumber)
        }
    }

    private fun serializeCallState(state: Int): String = when (state) {
        TelephonyManager.CALL_STATE_IDLE -> "idle"
        TelephonyManager.CALL_STATE_RINGING -> "ringing"
        TelephonyManager.CALL_STATE_OFFHOOK -> "offhook"
        else -> "unknown($state)"
    }

    private data class PolledState(
        val state: Int?,
        val source: String,
    )

    private fun maybeRenameOutputFile(
        result: HeadlessRecorderSession.Result,
        resolvedPhoneNumber: ResolvedPhoneNumber?,
    ): HeadlessRecorderSession.Result {
        val outputFile = result.outputFile ?: return result
        val phoneComponent = resolvedPhoneNumber?.filenameComponent ?: return result
        val extension = outputFile.extension
        val renamed = File(
            outputFile.parentFile,
            "${outputFile.nameWithoutExtension}_$phoneComponent.${extension}",
        )

        if (renamed == outputFile || renamed.exists()) {
            return result
        }

        return if (outputFile.renameTo(renamed)) {
            println("Renamed recording to include phone number: ${renamed.name}")
            result.copy(outputFile = renamed)
        } else {
            result
        }
    }

    private fun appendRecordingLog(
        result: HeadlessRecorderSession.Result,
        resolvedPhoneNumber: ResolvedPhoneNumber?,
    ) {
        val startedAt = result.startedAt
        val timestamp = startedAt?.toString() ?: java.time.ZonedDateTime.now().toString()
        val entryId = buildString {
            append(startedAt?.toInstant()?.toEpochMilli() ?: System.currentTimeMillis())
            append('-')
            append(result.status.serializedName)
        }

        recordingLogStore.append(
            RecordingLogEntry(
                id = entryId,
                timestamp = timestamp,
                direction = serializeDirection(result.direction),
                phoneNumber = resolvedPhoneNumber?.display,
                status = result.status.serializedName,
                durationSeconds = result.durationSeconds,
                audioChannels = result.channelCount,
                outputFile = result.outputFile?.absolutePath,
                error = result.error,
            ),
        )
    }

    private fun serializeDirection(direction: CallDirection?): String? = when (direction) {
        CallDirection.IN -> "incoming"
        CallDirection.OUT -> "outgoing"
        CallDirection.CONFERENCE -> "conference"
        null -> null
    }

    companion object {
        private const val POLL_INTERVAL_MS = 500L
    }
}

private inline fun bestEffort(operation: String, block: () -> Unit): String? = try {
    block()
    null
} catch (e: Exception) {
    val error = e.message ?: e.javaClass.simpleName
    System.err.println("Failed to $operation: $error")
    error
}

private class StatusWriter(
    private val file: File,
) {
    @Synchronized
    fun update(overrides: Map<String, String?>) {
        bestEffort("write recorder status") { write(overrides) }
    }

    private fun write(overrides: Map<String, String?>) {
        val merged = load()

        for ((key, value) in overrides) {
            if (value == null) {
                merged.remove(key)
            } else {
                merged[key] = sanitize(value)
            }
        }

        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(
            merged.entries
                .sortedBy { it.key }
                .joinToString(separator = "\n", postfix = "\n") { "${it.key}=${it.value}" },
        )
        Files.move(
            tmp.toPath(), file.toPath(),
            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
        )
    }

    private fun load(): LinkedHashMap<String, String> {
        val values = LinkedHashMap<String, String>()
        if (!file.exists()) {
            return values
        }

        for (line in file.readLines()) {
            val separator = line.indexOf('=')
            if (separator <= 0) {
                continue
            }

            values[line.substring(0, separator)] = line.substring(separator + 1)
        }

        return values
    }

    private fun sanitize(value: String): String =
        value.replace('\n', ' ').replace('\r', ' ')
}
