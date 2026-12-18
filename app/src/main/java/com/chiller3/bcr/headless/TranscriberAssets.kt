/*
 * SPDX-FileCopyrightText: 2026 wjdob
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.headless

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

internal data class ModelPin(val bytes: Long, val sha256: String)

// Hugging Face LFS object IDs for the curated presets, including TinyDiarize.
internal val modelPins = mapOf(
    "ggml-base.en.bin" to ModelPin(147964211, "a03779c86df3323075f5e796cb2ce5029f00ec8869eee3fdfb897afe36c6d002"),
    "ggml-base.bin" to ModelPin(147951465, "60ed5bc3dd14eea856493d334349b405782ddcaf0028d4b5df4088345fba2efe"),
    "ggml-small.en.bin" to ModelPin(487614201, "c6138d6d58ecc8322097e0f987c32f1be8bb0a18532a3f88f734d1bbf9c41e5d"),
    "ggml-small.bin" to ModelPin(487601967, "1be3a9b2063867b937e64e2ec7483364a79917e157fa98c5d94b5c1fffea987b"),
    "ggml-small.en-tdrz.bin" to ModelPin(487614184, "ceac3ec06d1d98ef71aec665283564631055fd6129b79d8e1be4f9cc33cc54b4"),
)

internal fun sha256Hex(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(128 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

internal fun validHelp(result: ShellCommandResult): Boolean {
    val help = result.stdout + "\n" + result.stderr
    return result.exitCode == 0 && Regex("(?im)^usage:").containsMatchIn(help) &&
        "--model" in help && "--language" in help
}

// Each snapshot is a fresh JVM. Cache a validation result only for unchanged
// module-local files; do not hash hundreds of MB or launch a CLI on every poll.
private fun verified(file: File, identity: String, validate: () -> Boolean): Boolean {
    if (!file.isFile || file.length() == 0L) return false
    val stamp = File(file.parentFile, ".${file.name}.verified")
    val key = "$identity:${file.length()}:${file.lastModified()}"
    return try {
        if (stamp.isFile && stamp.readText() == key) return true
        if (!validate()) return false
        stamp.writeText(key)
        true
    } catch (_: IOException) {
        false
    }
}

internal fun validInstalledModel(file: File): Boolean {
    val pin = modelPins[file.name] ?: return false
    return file.length() == pin.bytes && verified(file, pin.sha256) { sha256Hex(file) == pin.sha256 }
}

internal fun validInstalledCli(file: File): Boolean = file.canExecute() && verified(file, "cli-v1") {
    validHelp(ShellCommandRunner.run(file.absolutePath, "-h", timeoutMs = 15_000))
}

internal fun publishAsset(source: File, destination: File) {
    val stamp = File(destination.parentFile, ".${destination.name}.verified")
    Files.deleteIfExists(stamp.toPath())
    Files.move(source.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
}

internal fun withComponentLock(module: File, action: () -> Unit) {
    val lock = File(module, ".state/transcriber-operation.lock")
    lock.parentFile?.mkdirs()
    val lease = TranscriberState.tryLock(lock) ?: throw IOException("Transcription or component preparation is active. Retry when idle.")
    lease.use { action() }
}

internal fun removeAssets(module: File, component: String, file: File?) = withComponentLock(module) {
    val root = File(module.canonicalFile, "tools/transcriber")
    require(root.canonicalFile == root) { "Unexpected component directory" }
    if (component == "all") {
        // walkFileTree does not follow links to directories outside the module.
        if (root.exists()) Files.walkFileTree(root.toPath(), object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.delete(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.delete(dir)
                return FileVisitResult.CONTINUE
            }
        })
    } else {
        val target = requireNotNull(file).canonicalFile
        val expected = when (component) {
            "whisper_cli" -> File(root, "whisper-cli")
            "base_model" -> {
                require(target.name in modelPins && !target.name.endsWith("-tdrz.bin"))
                File(root, "models/${target.name}")
            }
            "tinydiarize_model" -> File(root, "models/ggml-small.en-tdrz.bin")
            else -> throw IllegalArgumentException("Unknown component")
        }
        require(target == expected && file.absoluteFile == expected) { "Invalid component path" }
        Files.deleteIfExists(target.toPath())
        Files.deleteIfExists(File(target.parentFile, ".${target.name}.verified").toPath())
    }
}
