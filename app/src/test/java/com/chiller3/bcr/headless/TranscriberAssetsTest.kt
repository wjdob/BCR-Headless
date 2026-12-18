/*
 * SPDX-FileCopyrightText: 2026 wjdob
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.headless

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscriberAssetsTest {
    private val root = Files.createTempDirectory("bcr-assets").toFile()

    @Test
    fun helpMustBeSuccessfulAndRecognizable() {
        val usage = "usage: whisper-cli [options]\n--model FNAME\n--language LANG"
        assertTrue(validHelp(ShellCommandResult(0, "", usage)))
        assertFalse(validHelp(ShellCommandResult(-1, "", "Timed out: whisper-cli")))
        assertFalse(validHelp(ShellCommandResult(1, "", usage)))
        assertFalse(validHelp(ShellCommandResult(0, "whisper-cli", "")))
    }

    @Test
    fun emptyAndTruncatedFilesDoNotPassValidation() {
        val model = File(root, "ggml-base.en.bin")
        model.createNewFile()
        assertFalse(validInstalledCli(model))
        assertFalse(validInstalledModel(model))
        model.writeText("abc")
        assertFalse(validInstalledModel(model))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", sha256Hex(model))
        assertEquals(5, modelPins.size)
        assertTrue(modelPins.values.all { it.sha256.matches(Regex("[a-f0-9]{64}")) })
    }

    @Test
    fun failedInstallKeepsOldFile() {
        val target = File(root, "whisper-cli").apply { writeText("old") }
        assertTrue(runCatching { publishAsset(File(root, "missing"), target) }.isFailure)
        assertEquals("old", target.readText())
    }

    @Test
    fun removingAllComponentsDoesNotFollowDirectoryLinks() {
        val assets = File(root, "tools/transcriber").apply { mkdirs() }
        File(assets, "whisper-cli").writeText("test")
        val media = File(root, "recordings").apply { mkdirs() }
        val audio = File(media, "call.wav").apply { writeText("keep") }
        val link = File(assets, "models").toPath()
        try {
            Files.createSymbolicLink(link, media.toPath())
        } catch (e: java.nio.file.FileSystemException) {
            // Windows can require a privilege to create symbolic links.
            if (File.separatorChar != '\\') throw e
            org.junit.Assume.assumeNoException(e)
        }
        removeAssets(root, "all", null)
        assertFalse(assets.exists())
        assertEquals("keep", audio.readText())
    }

    @Test
    fun removalHonorsWorkerLockAndModuleBoundary() {
        val cli = File(root, "tools/transcriber/whisper-cli")
        cli.parentFile!!.mkdirs()
        cli.writeText("test")
        val external = File(root, "other").apply { writeText("keep") }
        assertTrue(runCatching { removeAssets(root, "whisper_cli", external) }.isFailure)
        assertTrue(TranscriberState(root).withWorkerOwnership {
            assertTrue(runCatching { removeAssets(root, "all", null) }.isFailure)
        })
        assertTrue(cli.isFile)
        removeAssets(root, "whisper_cli", cli)
        assertFalse(cli.exists())
        assertTrue(external.isFile)
    }
}
