/*
 * SPDX-FileCopyrightText: 2026 wjdob
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.headless

import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

data class ShellCommandResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
)

object ShellCommandRunner {
    fun run(
        vararg args: String,
        timeoutMs: Long = 5_000,
    ): ShellCommandResult {
        val process = ProcessBuilder(*args)
            .redirectErrorStream(false)
            .start()

        // Help output can fill a pipe on Android. Drain both streams before waiting.
        val failure = AtomicReference<IOException>()
        fun read(stream: InputStream): String = try {
            stream.bufferedReader().use { it.readText().trim() }
        } catch (e: IOException) {
            // Destroying a timed-out process can also close its pipes.
            failure.compareAndSet(null, e)
            ""
        }
        var stdout = ""
        var stderr = ""
        val out = thread(isDaemon = true) {
            stdout = read(process.inputStream)
        }
        val err = thread(isDaemon = true) {
            stderr = read(process.errorStream)
        }
        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            return ShellCommandResult(
                exitCode = -1,
                stdout = "",
                stderr = "Timed out while running: ${args.joinToString(" ")}",
            )
        }

        out.join(timeoutMs)
        err.join(timeoutMs)
        if (out.isAlive || err.isAlive) return ShellCommandResult(-1, "", "Timed out reading command output")
        failure.get()?.let { return ShellCommandResult(-1, "", "Failed to read command output: ${it.message}") }

        return ShellCommandResult(
            exitCode = process.exitValue(),
            stdout = stdout,
            stderr = stderr,
        )
    }
}
