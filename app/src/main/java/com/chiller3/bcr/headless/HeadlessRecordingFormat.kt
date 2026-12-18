/*
 * SPDX-FileCopyrightText: 2026 wjdob
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.headless

import com.chiller3.bcr.format.AacFormat
import com.chiller3.bcr.format.Format
import com.chiller3.bcr.format.OpusFormat
import com.chiller3.bcr.format.WaveFormat

enum class HeadlessRecordingFormat(
    val configValue: String,
    val label: String,
    val extension: String,
    private val factory: () -> Format,
) {
    Wave(
        configValue = "wav",
        label = "WAV/PCM",
        extension = "wav",
        factory = { WaveFormat },
    ),
    Opus(
        configValue = "opus",
        label = "OGG/Opus",
        extension = "ogg",
        factory = { OpusFormat() },
    ),
    Aac(
        configValue = "aac",
        label = "M4A/AAC",
        extension = "m4a",
        factory = { AacFormat() },
    ),
    ;

    // A single per-channel setting must also fit a stereo Opus stream (510 kbps total).
    internal fun bitrateParam(kbps: String?): UInt? {
        val requested = kbps?.toIntOrNull() ?: return null
        val valid = when (this) {
            Wave -> false
            Opus -> requested in 6..255
            Aac -> requested in 24..128
        }
        return if (valid) requested.toUInt() * 1000u else null
    }

    // Resolve the requested encoder once per call, before choosing the file extension.
    // The daemon can start before Android's media services are ready.
    fun resolve(): Pair<HeadlessRecordingFormat, Format> = try {
        this to factory()
    } catch (e: Exception) {
        if (this == Wave) throw e
        System.err.println("$label unavailable, using WAV/PCM: $e")
        Wave to WaveFormat
    }

    companion object {
        internal fun probe(
            checkEncoder: (HeadlessRecordingFormat) -> Unit = { it.factory() },
        ): List<String> = buildList {
            val supported = mutableListOf(Wave.configValue)
            for (format in entries) {
                if (format == Wave) continue
                try {
                    checkEncoder(format)
                    supported.add(format.configValue)
                } catch (e: Exception) {
                    val error = e.toString().lineSequence().first()
                    add("recording.format.${format.configValue}.error=$error")
                }
            }
            add("recording.available_formats=${supported.joinToString(",")}")
        }

        fun fromConfigValue(value: String?): HeadlessRecordingFormat {
            val normalized = value?.trim()?.lowercase()
            return entries.firstOrNull { it.configValue == normalized } ?: Wave
        }
    }
}
