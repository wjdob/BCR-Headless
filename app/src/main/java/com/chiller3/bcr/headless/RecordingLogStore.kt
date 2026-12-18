/*
 * SPDX-FileCopyrightText: 2026 wjdob
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.headless

import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption

@Serializable
data class RecordingLogEntry(
    val id: String,
    val timestamp: String,
    val direction: String?,
    val phoneNumber: String?,
    val status: String,
    val durationSeconds: Double?,
    val audioChannels: Int? = null,
    val outputFile: String?,
    val error: String?,
)

class RecordingLogStore(
    private val file: File,
) {
    fun ensureExists() {
        if (missing()) {
            withWriterLock {
                if (missing()) save(emptyList())
            }
        }
    }

    fun append(entry: RecordingLogEntry) = withWriterLock {
        save(listOf(entry) + load().take(MAX_ENTRIES - 1))
    }

    fun clear() = withWriterLock {
        load() // Never use clear as implicit recovery of an unreadable history.
        save(emptyList())
    }

    fun toJson(): String = JSON.encodeToString(entries())

    // Library metadata is optional. Only readers may degrade to an empty result.
    internal fun entries(): List<RecordingLogEntry> = try {
        load()
    } catch (e: IOException) {
        System.err.println(e.message)
        emptyList()
    }

    private fun missing() = Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    private fun load(): List<RecordingLogEntry> {
        if (missing()) return emptyList()
        return try {
            JSON.decodeFromString(Files.newBufferedReader(file.toPath()).use { it.readText() })
        } catch (e: Exception) {
            throw IOException(
                "Cannot read recording history at $file. Original preserved; restore a valid " +
                    "backup or move the file aside to start new history.",
                e,
            )
        }
    }

    // Coordinate separate stores in this VM as well as the shell helper process.
    private fun withWriterLock(action: () -> Unit) = synchronized(writerLock) {
        val parent = file.absoluteFile.parentFile!!
        parent.mkdirs()
        RandomAccessFile(File(parent, ".${file.name}.lock"), "rw").use { lock ->
            lock.channel.lock().use { action() }
        }
    }

    private fun save(entries: List<RecordingLogEntry>) {
        val temp = File.createTempFile(".history-", ".tmp", file.absoluteFile.parentFile)
        try {
            FileOutputStream(temp).use { stream ->
                stream.write((JSON.encodeToString(entries) + "\n").toByteArray())
                stream.fd.sync()
            }
            Files.move(
                temp.toPath(), file.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
            )
        } finally {
            temp.delete()
        }
    }

    companion object {
        private val writerLock = Any()
        private const val MAX_ENTRIES = 250
        private val JSON = Json {
            prettyPrint = true
            ignoreUnknownKeys = true
        }
    }
}
