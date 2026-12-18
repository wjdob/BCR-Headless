/*
 * SPDX-FileCopyrightText: 2026 wjdob
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.headless

import com.chiller3.bcr.output.CallDirection
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sound.sampled.AudioFileFormat
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioInputStream
import javax.sound.sampled.AudioSystem
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RecordingLogStoreTest {
    @get:Rule val temporary = TemporaryFolder()
    private val file get() = File(temporary.root, ".state/recording-log.json")
    private val store by lazy { RecordingLogStore(file) }

    private fun entry(id: String) = RecordingLogEntry(
        id = id,
        timestamp = "2026-01-01T00:00:00Z",
        direction = "outgoing",
        phoneNumber = null,
        status = "succeeded",
        durationSeconds = 1.0,
        audioChannels = 1,
        outputFile = "/recordings/$id.wav",
        error = null,
    )

    @Test
    fun missingHistoryReadsDoNotInitializeModuleState() {
        assertTrue(store.entries().isEmpty())
        assertEquals("[]", store.toJson())
        assertFalse(file.parentFile!!.exists())
    }

    @Test
    fun malformedHistorySurvivesEveryMutation() {
        file.parentFile!!.mkdirs()
        for (bytes in listOf(byteArrayOf(), "[{bad".toByteArray(), "[{}]".toByteArray())) {
            file.writeBytes(bytes)
            assertTrue(store.entries().isEmpty())
            store.ensureExists()
            val failure = assertThrows(IOException::class.java) { store.append(entry("new")) }
            assertTrue(failure.message!!.contains("restore"))
            assertThrows(IOException::class.java) { store.clear() }
            assertArrayEquals(bytes, file.readBytes())
        }
    }

    @Test
    fun validHistoryRoundTripsNewestFirstAndCanBeCleared() {
        store.ensureExists()
        store.append(entry("first"))
        store.append(entry("second"))
        assertEquals(listOf(entry("second"), entry("first")), RecordingLogStore(file).entries())
        store.clear()
        assertEquals("[]", file.readText().trim())
    }

    @Test
    fun concurrentStoreInstancesKeepBothAppends() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            val jobs = listOf("first", "second").map { id ->
                pool.submit { RecordingLogStore(file).append(entry(id)) }
            }
            jobs.forEach { it.get(10, TimeUnit.SECONDS) }
            assertEquals(setOf("first", "second"), store.entries().map { it.id }.toSet())
        } finally {
            pool.shutdownNow()
        }
    }

    private fun session(results: MutableList<HeadlessRecorderSession.Result>) =
        HeadlessRecorderSession(
            temporary.root, 0, CallDirection.OUT, false, HeadlessRecordingFormat.Wave,
            object : HeadlessRecorderSession.Listener {
                override fun onRecorderFinished(result: HeadlessRecorderSession.Result) {
                    results.add(result)
                    store.append(entry("recorded"))
                }
            },
        )

    @Test
    fun historyWriteFailureCannotDeleteCompletedWaveOrInvokeListenerTwice() {
        // A plain file instead of the state directory forces a real writer failure,
        // including when running tests as a privileged user.
        file.parentFile!!.writeText("blocked")
        val results = mutableListOf<HeadlessRecorderSession.Result>()
        val pcm = ByteArray(16_000) { it.toByte() }
        session(results).runCapture { reserve ->
            val output = reserve("wav")
            val format = AudioFormat(8_000f, 16, 1, true, false)
            AudioInputStream(pcm.inputStream(), format, 8_000L).use {
                AudioSystem.write(it, AudioFileFormat.Type.WAVE, output)
            }
            HeadlessRecorderSession.RecordingInfo(1_000_000_000, 8_000, 8_000, 8_000, 1)
        }
        val result = results.single()
        assertEquals(HeadlessRecorderSession.Status.Succeeded, result.status)
        AudioSystem.getAudioInputStream(result.outputFile!!).use {
            assertEquals(8_000L, it.frameLength)
            assertArrayEquals(pcm, it.readBytes())
        }
    }

    @Test
    fun captureFailureStillRemovesOnlyTheIncompleteOutput() {
        val results = mutableListOf<HeadlessRecorderSession.Result>()
        lateinit var partial: File
        session(results).runCapture { reserve ->
            partial = reserve("wav").apply { writeText("partial") }
            throw IOException("capture interrupted")
        }
        assertFalse(partial.exists())
        assertEquals(HeadlessRecorderSession.Status.Failed, results.single().status)
    }
}
