/*
 * SPDX-FileCopyrightText: 2026 wjdob
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.headless

import android.provider.CallLog
import android.telephony.TelephonyManager.CALL_STATE_IDLE
import android.telephony.TelephonyManager.CALL_STATE_OFFHOOK
import android.telephony.TelephonyManager.CALL_STATE_RINGING
import com.chiller3.bcr.headless.HeadlessCallLogResolver.Row
import com.chiller3.bcr.output.CallDirection
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RecorderLifecycleTest {
    @get:Rule val temporary = TemporaryFolder()
    private val marker get() = File(temporary.root, "daemon.restart")
    private val starts = mutableListOf<CallDirection>()
    private var stops = 0
    private var exits = 0
    private val lifecycle by lazy {
        RecorderLifecycle(
            startCapture = { direction ->
                starts.add(direction)
                val stop: () -> Unit = { stops++ }
                stop
            },
            restartMarker = marker,
            handoff = { exits++ },
        )
    }

    @Test
    fun delayedTeardownStartsExactlyOneNextCallAndKeepsEvidenceSeparate() {
        lifecycle.observe(CALL_STATE_OFFHOOK, "111", 10_000)
        lifecycle.observe(CALL_STATE_IDLE, now = 11_000)
        lifecycle.observe(CALL_STATE_RINGING, "222", 11_050)
        lifecycle.observe(CALL_STATE_OFFHOOK, now = 11_100)
        assertEquals(listOf(CallDirection.OUT), starts)
        assertEquals(1, stops)
        lifecycle.captureFinished { assertEquals("111", it.number) }
        lifecycle.observe(CALL_STATE_OFFHOOK, now = 11_200)
        lifecycle.finalized { error("The second capture is still active") }
        assertEquals(listOf(CallDirection.OUT, CallDirection.IN), starts)
        lifecycle.observe(CALL_STATE_IDLE, now = 13_000)
        lifecycle.captureFinished {
            assertEquals(RecorderCall(CallDirection.IN, 11_050, 11_000, 13_000, "222"), it)
        }
        lifecycle.finalized()
        assertEquals(2, stops)
    }

    @Test
    fun simultaneousObserversShareOneCapture() {
        val pool = Executors.newFixedThreadPool(3)
        val ready = CountDownLatch(3)
        try {
            val observers = List(3) {
                pool.submit {
                    ready.countDown()
                    check(ready.await(5, TimeUnit.SECONDS))
                    lifecycle.observe(CALL_STATE_OFFHOOK)
                }
            }
            observers.forEach { it.get(10, TimeUnit.SECONDS) }
            assertEquals(1, starts.size)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun unknownPollDoesNotStopOrSplitCapture() {
        lifecycle.observe(CALL_STATE_OFFHOOK)
        assertNull(polledCallState(null, null))
        lifecycle.observe(polledCallState(null, null))
        lifecycle.observe(polledCallState(null, true))
        lifecycle.observe(CALL_STATE_OFFHOOK)
        assertEquals(0, stops)
        assertEquals(1, starts.size)
        lifecycle.observe(polledCallState(null, false))
        assertEquals(1, stops)
        assertEquals(CALL_STATE_IDLE, polledCallState(CALL_STATE_IDLE, null))
    }

    @Test
    fun failedCaptureDoesNotLoopOnSameOffhookObservation() {
        lifecycle.observe(CALL_STATE_OFFHOOK)
        lifecycle.captureFinished {}
        lifecycle.finalized()
        lifecycle.observe(CALL_STATE_OFFHOOK)
        assertEquals(1, starts.size)
    }

    @Test
    fun restartWaitsForCaptureAndPostprocessingThenFencesNewStarts() {
        lifecycle.observe(CALL_STATE_OFFHOOK)
        marker.writeText("restart\n")
        lifecycle.checkRestart()
        assertEquals(0, stops)
        lifecycle.observe(CALL_STATE_IDLE)
        lifecycle.checkRestart()
        assertEquals(0, exits)
        lifecycle.captureFinished {}
        lifecycle.checkRestart()
        assertEquals(0, exits)
        lifecycle.finalized()
        lifecycle.checkRestart()
        lifecycle.observe(CALL_STATE_OFFHOOK)
        assertEquals(1, exits)
        assertEquals(1, starts.size)
        assertEquals("restart\n", marker.readText())
    }

    @Test
    fun markerBetweenPollsHandsNextCallToReplacementOnlyAfterFinalization() {
        lifecycle.observe(CALL_STATE_OFFHOOK)
        lifecycle.observe(CALL_STATE_IDLE)
        marker.writeText("restart")
        lifecycle.observe(CALL_STATE_OFFHOOK)
        lifecycle.captureFinished {}
        lifecycle.observe(CALL_STATE_OFFHOOK)
        assertEquals(0, exits)
        assertEquals(1, starts.size)
        lifecycle.finalized()
        assertEquals(1, exits)
        assertEquals(1, starts.size)
    }

    @Test
    fun stopWaitsForAllOutstandingFinalizers() {
        repeat(2) {
            lifecycle.observe(CALL_STATE_OFFHOOK)
            lifecycle.observe(CALL_STATE_IDLE)
            lifecycle.captureFinished {}
        }
        marker.writeText("stop")
        lifecycle.finalized()
        assertEquals(0, exits)
        lifecycle.finalized()
        assertEquals(1, exits)
        assertEquals("stop", marker.readText())
    }

    @Test
    fun restartNeedsIdleAndRetriesIfLaunchFails() {
        val controller = RecorderLifecycle({ error("No capture expected") }, marker) {
            if (++exits == 1) throw IOException("Launch failed")
        }
        marker.writeText("restart")
        controller.observe(null)
        controller.checkRestart()
        controller.observe(CALL_STATE_RINGING)
        controller.checkRestart()
        assertEquals(0, exits)
        controller.observe(CALL_STATE_IDLE)
        marker.writeText("incomplete")
        controller.checkRestart()
        assertEquals(0, exits)
        marker.writeText("restart")
        repeat(3) { controller.checkRestart() }
        assertEquals(2, exits)
    }

    @Test
    fun numberBearingBroadcastBeatsUnrelatedHistory() {
        lifecycle.observe(CALL_STATE_RINGING)
        lifecycle.observe(CALL_STATE_RINGING, "5550100")
        lifecycle.observe(CALL_STATE_OFFHOOK)
        lifecycle.observe(CALL_STATE_IDLE)
        lifecycle.captureFinished { call ->
            val raw = HeadlessCallLogResolver.resolveRawNumber(call) { _, _ ->
                error("Session evidence should bypass call history")
            }
            assertEquals("5550100", raw)
        }
    }

    @Test
    fun delayedLogRejectsPreviousSameDirectionCallEvenWithinFiveSeconds() {
        val call = RecorderCall(CallDirection.OUT, 10_000, 9_900, 12_000, null)
        var attempts = 0
        val raw = HeadlessCallLogResolver.resolveRawNumber(call, retry = {}) { dates, type ->
            assertEquals(9_901L..12_000L, dates)
            assertEquals(CallLog.Calls.OUTGOING_TYPE, type)
            buildList {
                add(Row("111", 9_800, type))
                add(Row("333", 10_000, CallLog.Calls.INCOMING_TYPE))
                add(Row("444", 12_100, type))
                if (++attempts == 2) add(Row("222", 10_000, type))
            }
        }
        assertEquals("222", raw)
        assertEquals(2, attempts)
    }

    @Test
    fun ambiguousAndUnrelatedCallsStayUnattributed() {
        val call = RecorderCall(CallDirection.IN, 20_000, null, 80_000, null)
        assertNull(HeadlessCallLogResolver.resolveRawNumber(call, retry = {}) { _, type ->
            listOf(Row("111", 19_900, type), Row("222", 20_000, type))
        })
        assertNull(HeadlessCallLogResolver.resolveRawNumber(call, retry = {}) { _, type ->
            listOf(Row("111", 1_000, type), Row("222", 40_000, type))
        })
    }
}
