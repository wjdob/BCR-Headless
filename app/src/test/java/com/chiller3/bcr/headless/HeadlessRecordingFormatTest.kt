/*
 * SPDX-FileCopyrightText: 2026 wjdob
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.headless

import com.chiller3.bcr.format.WaveFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class HeadlessRecordingFormatTest {
    @Test
    fun callInputFailureDoesNotHideEncoders() {
        val lines = mutableListOf<String>()
        HeadlessMain.runRecordingCapability(
            formats = HeadlessRecordingFormat.probe {},
            probeInput = { throw SecurityException("VOICE_CALL unavailable") },
            emit = { lines.add(it) },
        )
        assertEquals("recording.available_formats=wav,opus,aac", lines.first())
        assertTrue("recording.voice_call_probe_status=unavailable" in lines)
    }

    @Test
    fun unsupportedEncodersAreIsolatedAndReportedOnOneLine() {
        val results = HeadlessRecordingFormat.probe {
            if (it == HeadlessRecordingFormat.Opus) error("Unsupported\nsecond line")
        }
        assertEquals("recording.available_formats=wav,aac", results.last())
        assertTrue(results.first().startsWith("recording.format.opus.error="))
        assertTrue(results.none { '\n' in it })
        assertEquals(
            "recording.available_formats=wav,opus",
            HeadlessRecordingFormat.probe { require(it != HeadlessRecordingFormat.Aac) }.last(),
        )
        assertEquals(
            "recording.available_formats=wav",
            HeadlessRecordingFormat.probe { error("No encoder") }.last(),
        )
    }

    @Test
    fun unsupportedOpusFallsBackToWaveWithMatchingExtension() {
        // The local Android stub reports SDK 0, below the Ogg muxer's API 29 minimum.
        val preference = HeadlessRecordingFormat.fromConfigValue("opus")
        val (actual, encoder) = preference.resolve()
        assertSame(WaveFormat, encoder)
        assertEquals("wav", actual.extension)
        assertEquals("opus", preference.configValue)
    }

    @Test
    fun loadingPreferencesDoesNotRequireMediaServices() {
        assertEquals("ogg", HeadlessRecordingFormat.fromConfigValue("opus").extension)
        assertEquals("m4a", HeadlessRecordingFormat.fromConfigValue("aac").extension)
        assertEquals("wav", HeadlessRecordingFormat.fromConfigValue("unknown").extension)
        assertEquals("wav", HeadlessRecordingFormat.Wave.resolve().first.extension)
    }
}
