/*
 * SPDX-FileCopyrightText: 2026 wjdob
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.headless

import android.telephony.TelephonyManager.CALL_STATE_IDLE
import android.telephony.TelephonyManager.CALL_STATE_OFFHOOK
import android.telephony.TelephonyManager.CALL_STATE_RINGING
import com.chiller3.bcr.output.CallDirection
import java.io.File

internal data class RecorderCall(
    val direction: CallDirection,
    val observedAt: Long,
    val previousEnd: Long?,
    val endedAt: Long,
    val number: String?,
)

// Observations, audio ownership and exit decisions share one monitor. Long-running
// postprocessing is dispatched in capture order, never performed under the monitor.
internal class RecorderLifecycle(
    private val startCapture: (CallDirection) -> () -> Unit,
    private val restartMarker: File,
    private val handoff: () -> Unit,
) {
    private class Call(val direction: CallDirection, val observedAt: Long, val previousEnd: Long?) {
        var number: String? = null
        var started = false
        var endedAt: Long? = null
        var stop: (() -> Unit)? = null
    }

    private var state: Int? = null
    private var previousEnd: Long? = null
    private var current: Call? = null
    private var capturing: Call? = null
    private var finalizing = 0
    private var exiting = false

    @Synchronized
    fun observe(next: Int?, number: String? = null, now: Long = System.currentTimeMillis()): Boolean {
        if (exiting || next == null) return false
        val changed = next != state
        // A marker can arrive between polls, even while the last capture is
        // closing. Leave the next call to the replacement with the new settings.
        if (changed && state == CALL_STATE_IDLE && checkRestart()) return false
        when (next) {
            CALL_STATE_IDLE -> {
                current?.let { call ->
                    call.endedAt = now
                    previousEnd = now
                    call.stop?.invoke()
                    current = null
                }
            }
            CALL_STATE_RINGING, CALL_STATE_OFFHOOK -> {
                val call = current ?: Call(
                    if (next == CALL_STATE_RINGING) CallDirection.IN else CallDirection.OUT,
                    now,
                    previousEnd,
                ).also { current = it }
                // Number-bearing broadcasts may follow a numberless callback. Do not
                // replace an established session's identity with a waiting caller.
                if (call.number == null && !(next == CALL_STATE_RINGING && call.started)) {
                    call.number = number?.trim()?.takeIf { it.isNotEmpty() }
                }
            }
            else -> return false
        }
        state = next
        startPending()
        return changed
    }

    private fun startPending() {
        val call = current ?: return
        if (exiting || state != CALL_STATE_OFFHOOK || capturing != null || call.started) return
        call.stop = startCapture(call.direction)
        call.started = true
        capturing = call
    }

    @Synchronized
    fun captureFinished(dispatch: (RecorderCall) -> Unit) {
        val call = checkNotNull(capturing)
        capturing = null
        call.stop = null
        finalizing++
        try {
            dispatch(
                RecorderCall(
                    call.direction, call.observedAt, call.previousEnd,
                    call.endedAt ?: System.currentTimeMillis(), call.number,
                ),
            )
        } catch (e: Exception) {
            finalizing--
            throw e
        } finally {
            startPending()
        }
    }

    @Synchronized
    fun finalized(onIdle: () -> Unit = {}) {
        check(finalizing > 0)
        finalizing--
        if (capturing == null && finalizing == 0) onIdle()
        checkRestart()
    }

    @Synchronized
    fun checkRestart(): Boolean {
        if (exiting) return true
        if (state != CALL_STATE_IDLE) return false
        try {
            if (!restartMarker.isFile) return false
            when (restartMarker.readText().trim()) {
                "restart", "stop" -> Unit
                else -> return false
            }
            if (capturing != null || finalizing != 0) return true
            exiting = true
            handoff()
            return true
        } catch (e: Exception) {
            exiting = false
            System.err.println("Recorder restart handoff failed; will retry: ${e.message}")
            return false
        }
    }
}

internal fun polledCallState(telephony: Int?, telecomInCall: Boolean?): Int? = when {
    telephony == CALL_STATE_RINGING || telephony == CALL_STATE_OFFHOOK -> telephony
    telecomInCall == true -> CALL_STATE_OFFHOOK
    telephony == CALL_STATE_IDLE || telecomInCall == false -> CALL_STATE_IDLE
    else -> null
}
