/*
 * SPDX-FileCopyrightText: 2026 wjdob
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.headless

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.PrintStream
import java.nio.file.FileAlreadyExistsException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HeadlessTranscriberTest {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun temporaryDirectory(): File = temporaryFolder.newFolder()

    private fun enqueue(root: File, policy: String, vararg files: File) = HeadlessTranscriber.enqueueRecordings(
        root, File(root, "transcripts"), "en", "txt", policy, "Speaker A", "Speaker B", files.toList(),
    )

    private fun status(root: File): TranscriberStatus = json.decodeFromString(captureStdout {
        HeadlessTranscriber.run(arrayOf(
            "status", root.path, root.path, File(root, "transcripts").path,
            File(root, "whisper-cli").path, File(root, "ggml-base.en.bin").path,
            File(root, "ggml-small.en-tdrz.bin").path,
        ))
    })

    private fun control(root: File, command: String, id: String = "") = captureStdout {
        HeadlessTranscriber.run(arrayOf("control", root.path, command, id))
    }

    private fun library(root: File, offset: Int = 0, filter: String = "all"): RecordingCandidatePage =
        json.decodeFromString(captureStdout {
            HeadlessTranscriber.run(arrayOf(
                "library", root.path, root.path, File(root, "transcripts").path,
                "txt", offset.toString(), "10", "", filter, "name", "all",
            ))
        })

    private fun captureStdout(block: () -> Unit): String {
        val original = System.out
        val output = ByteArrayOutputStream()
        try {
            System.setOut(PrintStream(output, true, Charsets.UTF_8))
            block()
        } finally {
            System.setOut(original)
        }
        return output.toString(Charsets.UTF_8)
    }

    @Test
    fun malformedQueueSurvivesStatusWorkerAndAllMutations() {
        val root = temporaryDirectory()
        val recording = File(root, "call.wav").apply { createNewFile() }
        val state = TranscriberState(root)
        state.stateDir.mkdirs()
        for (broken in listOf("{", "{}", """{"jobs":[{}]}""")) {
            state.queueFile.writeText(broken)
            val actions = mutableListOf<() -> Unit>(
                { status(root) },
                { enqueue(root, "overwrite", recording) },
                { HeadlessTranscriber.run(arrayOf("worker", root.path, "cli", "base", "mono", "0")) },
            )
            for (command in listOf("clear", "retry", "remove", "move-up", "move-down", "pause", "resume", "stop")) {
                actions += { control(root, command, "job") }
            }
            for (attempt in actions) {
                val error = runCatching(attempt).exceptionOrNull()
                assertTrue(error is IOException && error.message.orEmpty().contains("queue unchanged"))
                assertEquals(broken, state.queueFile.readText())
                assertFalse(state.stopFile.exists() || state.pauseFile.exists())
            }
        }
    }

    @Test
    fun previewReportsUniqueRecordingPathsWithoutCreatingState() {
        val root = temporaryDirectory()
        val recording = File(root, "call.wav").apply { createNewFile() }
        val next = File(root, "new.wav").apply { createNewFile() }
        val output = File(root, "transcripts")
        assertTrue(enqueue(root, "preview", recording).conflicts.isEmpty())
        assertFalse(output.exists())
        output.mkdirs()
        File(output, "call.txt").writeText("existing")
        val result = json.decodeFromString<EnqueueResult>(captureStdout {
            HeadlessTranscriber.run(arrayOf(
                "enqueue", root.path, output.path, "en", "txt", "preview", "A", "B",
                recording.path, next.path, recording.path,
            ))
        })
        assertEquals(EnqueueResult(emptyList(), emptyList(), listOf(recording.absolutePath), false), result)
        assertFalse(TranscriberState(root).stateDir.exists())
        assertTrue(enqueue(root, "cancel", recording, next).cancelled)
        assertTrue(TranscriberState(root).queue.load().jobs.isEmpty())
    }

    @Test
    fun collisionResolutionMatchesLibraryPreviewAndQueueForEveryPolicy() {
        for (policy in listOf("skip", "cancel", "overwrite")) {
            val root = temporaryDirectory()
            val files = listOf("incoming/call.wav", "archive/call.wav", "incoming/call.m4a").map {
                File(root, it).apply { parentFile!!.mkdirs(); createNewFile() }
            }
            val result = enqueue(root, policy, files[0], *files.toTypedArray())
            assertEquals(listOf(files[0].path), result.skipped)
            assertEquals(3, result.queued.map { it.transcriptPath }.distinct().size)
            val first = result.queued.first()
            File(first.transcriptPath).apply { parentFile!!.mkdirs(); writeText("saved") }
            assertEquals(listOf(first.recordingPath), enqueue(root, "preview", *files.toTypedArray()).conflicts)
            val shown = library(root, filter = "ready").items.single()
            assertEquals(first.recordingPath, shown.path)
            assertEquals(first.transcriptPath, shown.selectedTranscriptPath)
        }
    }

    @Test
    fun simultaneousEnqueuesReserveOneActiveJobAndDistinctDestinations() {
        val pool = Executors.newFixedThreadPool(4)
        try {
            for (policy in listOf("skip", "cancel", "overwrite")) {
                val root = temporaryDirectory()
                val start = CountDownLatch(1)
                val files = listOf("call.wav", "call.m4a").map { File(root, it).apply { createNewFile() } }
                val tasks = (files + files).map { file ->
                    pool.submit<EnqueueResult> {
                        start.await()
                        enqueue(root, policy, file)
                    }
                }
                start.countDown()
                val accepted = tasks.flatMap { it.get(10, TimeUnit.SECONDS).queued }
                assertEquals(2, accepted.size)
                assertEquals(2, accepted.map { it.transcriptPath }.distinct().size)
                assertEquals(2, TranscriberState(root).queue.load().jobs.size)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun enqueueStoresBothSpeakerNamesAndDoesNotStartWork() {
        val root = temporaryDirectory()
        val transcriptDir = File(root, "transcripts")
        val recording = File(root, "incoming.wav").apply { writeBytes(byteArrayOf()) }

        val result = HeadlessTranscriber.enqueueRecordings(
            moduleDir = root,
            transcriptDir = transcriptDir,
            language = "en",
            formatName = "srt",
            conflictPolicyName = "skip",
            speakerSelfName = "Me",
            speakerRemoteName = "Caller",
            recordings = listOf(recording),
        )

        assertEquals(1, result.queued.size)
        assertEquals("Me", result.queued.single().speakerSelfName)
        assertEquals("Caller", result.queued.single().speakerRemoteName)
        assertEquals("srt", result.queued.single().format)
        assertEquals("queued", result.queued.single().status)
        assertFalse(File(root, ".state/transcriber.pid").exists())
    }

    @Test
    fun queueCanBeReorderedAndFailedJobRetried() {
        val root = temporaryDirectory()
        val transcriptDir = File(root, "transcripts")
        val recordings = (1..3).map { index -> File(root, "$index.wav").apply { writeBytes(byteArrayOf()) } }
        val result = HeadlessTranscriber.enqueueRecordings(
            root, transcriptDir, "en", "txt", "skip", "Speaker A", "Speaker B", recordings,
        )
        val firstId = result.queued[0].id

        captureStdout {
            HeadlessTranscriber.run(arrayOf("control", root.absolutePath, "move-down", firstId))
        }
        val queueFile = File(root, ".state/transcriber-queue.json")
        var queue = json.decodeFromString<TranscriptionQueue>(queueFile.readText())
        assertEquals(firstId, queue.jobs[1].id)

        queue = queue.copy(jobs = queue.jobs.mapIndexed { index, job ->
            if (index == 1) job.copy(status = "failed", progress = 61, stage = "failed", error = "test") else job
        })
        queueFile.writeText(json.encodeToString(TranscriptionQueue.serializer(), queue))
        captureStdout {
            HeadlessTranscriber.run(arrayOf("control", root.absolutePath, "retry", firstId))
        }
        val retried = json.decodeFromString<TranscriptionQueue>(queueFile.readText()).jobs.first { it.id == firstId }
        assertEquals("queued", retried.status)
        assertEquals(0, retried.progress)
        assertEquals(null, retried.error)
    }

    @Test
    fun staleRunningJobIsRecoveredBeforeWorkerRespectsPause() {
        val root = temporaryDirectory()
        val recording = File(root, "call.wav").apply { writeBytes(byteArrayOf()) }
        val queued = HeadlessTranscriber.enqueueRecordings(
            root, File(root, "transcripts"), "en", "txt", "skip", "Speaker A", "Speaker B", listOf(recording),
        ).queued.single()
        val queueFile = File(root, ".state/transcriber-queue.json")
        queueFile.writeText(
            json.encodeToString(
                TranscriptionQueue.serializer(),
                TranscriptionQueue(listOf(queued.copy(status = "running", progress = 42, stage = "transcribing"))),
            ),
        )
        File(root, ".state/transcriber.pause").writeText("1\n")

        HeadlessTranscriber.run(
            arrayOf("worker", root.absolutePath, "/missing/cli", "/missing/base", "/missing/tdrz", "0"),
        )

        val recovered = json.decodeFromString<TranscriptionQueue>(queueFile.readText()).jobs.single()
        assertEquals("queued", recovered.status)
        assertEquals("queued", recovered.stage)
        assertEquals(0, recovered.progress)
    }

    @Test
    fun workerLeasePreventsDuplicateRecoveryAndProtectsClaimFromRemoval() {
        val root = temporaryDirectory()
        val state = TranscriberState(root)
        val files = listOf("first.wav", "second.wav").map { File(root, it).apply { createNewFile() } }
        val jobs = enqueue(root, "skip", *files.toTypedArray()).queued
        val operation = File(state.stateDir, "transcriber-operation.lock")
        val claimed = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        try {
            control(root, "remove", jobs[0].id)
            val first = pool.submit<Boolean> {
                state.withWorkerOwnership {
                    assertEquals(jobs[1].id, state.claimNext { true }?.id)
                    claimed.countDown()
                    assertTrue(release.await(10, TimeUnit.SECONDS))
                }
            }
            assertTrue(claimed.await(10, TimeUnit.SECONDS))
            assertFalse(TranscriberState(root).withWorkerOwnership { error("duplicate worker") })
            assertEquals(null, TranscriberState.tryLock(operation))
            control(root, "remove", jobs[1].id)
            val live = status(root)
            assertTrue(live.workerRunning)
            assertEquals("running", live.queue.jobs.single().status)
            release.countDown()
            assertTrue(first.get(10, TimeUnit.SECONDS))
            val orphan = status(root)
            assertFalse(orphan.workerRunning)
            assertEquals("idle", orphan.runtime.state)
            assertEquals("queued", orphan.queue.jobs.single().status)
            assertEquals("queued", state.queue.load().jobs.single().status)
            requireNotNull(TranscriberState.tryLock(operation)).use {
                val failed = runCatching { state.withWorkerOwnership { error("component operation overlaps") } }
                assertTrue(failed.exceptionOrNull() is IOException)
                assertFalse(status(root).workerRunning)
            }
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun pauseOrStopWinsImmediatelyBeforePublication() {
        for (command in listOf("pause", "stop")) {
            val root = temporaryDirectory()
            val state = TranscriberState(root)
            val file = File(root, "call.wav").apply { createNewFile() }
            enqueue(root, "overwrite", file)
            state.withWorkerOwnership {
                val job = requireNotNull(state.claimNext { true })
                val output = File(job.transcriptPath).apply { parentFile!!.mkdirs(); writeText("original") }
                val temporary = File(output.parentFile, ".new").apply { writeText("new") }
                control(root, command)
                assertFalse(HeadlessTranscriber.publishIfOwned(state, job, temporary))
                assertEquals("original", output.readText())
                assertFalse(state.updateRunning(job) { it.copy(status = "failed") })
            }
            val after = status(root)
            assertEquals(if (command == "pause") "queued" else "cancelled", after.queue.jobs.single().status)
            assertEquals(if (command == "pause") "paused" else "stopped", after.runtime.state)
        }
    }

    @Test
    fun nonOverwriteJobSkipsTargetCreatedDuringInference() {
        val root = temporaryDirectory()
        val state = TranscriberState(root)
        enqueue(root, "skip", File(root, "call.wav").apply { createNewFile() })
        state.withWorkerOwnership {
            val job = requireNotNull(state.claimNext { true })
            val output = File(job.transcriptPath).apply { parentFile!!.mkdirs(); writeText("restored") }
            val temporary = File(output.parentFile, ".new").apply { writeText("new") }
            assertFalse(HeadlessTranscriber.publishIfOwned(state, job, temporary))
            assertEquals("restored", output.readText())
            assertEquals("skipped", state.queue.load().jobs.single().status)
        }
    }

    @Test
    fun unsupportedHardLinksStillUseExclusiveCreation() {
        val root = temporaryDirectory()
        val temporary = File(root, ".new").apply { writeText("new") }
        val target = File(root, "out.txt")
        fun publish() = HeadlessTranscriber.publishNew(temporary, target) { _, _ -> throw IOException("EPERM") }
        publish()
        assertEquals("new", target.readText())
        temporary.writeText("replacement")
        assertTrue(runCatching { publish() }.exceptionOrNull() is FileAlreadyExistsException)
        assertEquals("new", target.readText())
    }

    @Test
    fun readinessUsesEachQueuedFileAndVerifiedAssets() {
        val root = temporaryDirectory()
        val file = File(root, "call.wav").apply { createNewFile() }
        val job = enqueue(root, "skip", file).queued.single()
        listOf("whisper-cli", "ggml-base.en.bin", "ggml-small.en-tdrz.bin").forEach {
            File(root, it).apply { createNewFile(); setExecutable(true) }
        }
        val status = status(root)
        val deps = status.dependencies
        assertFalse(status.queueReady || deps.whisperExecutable || deps.modelExists || deps.tinydiarizeModelExists)
        val stereo = deps.copy(readyForStereo = true)
        val mono = deps.copy(readyForMonoDiarization = true)
        val both = stereo.copy(readyForMonoDiarization = true)
        val one = job.copy(audioChannels = 1)
        val two = job.copy(audioChannels = 2, id = "second")
        fun ready(d: TranscriberDependencies, vararg jobs: TranscriptionJob) =
            HeadlessTranscriber.queueReady(TranscriptionQueue(jobs.toList()), d)
        assertFalse(ready(both))
        assertTrue(ready(mono, one))
        assertFalse(ready(stereo, one))
        assertFalse(ready(mono, one, two))
        assertFalse(ready(stereo, one, two))
        assertTrue(ready(both, one, two))
        assertTrue(ready(stereo, job.copy(audioChannels = null)))
        assertTrue(ready(mono, one, two.copy(status = "failed")))
    }

    @Test
    fun resumeRequiresRealPauseEnabledTranscriberAndComponents() {
        val root = temporaryDirectory()
        val state = TranscriberState(root)
        enqueue(root, "skip", File(root, "call.wav").apply { createNewFile() })
        assertTrue(runCatching { control(root, "resume") }.isFailure)
        state.pauseFile.writeText("1")
        val enabled = File(root, ".config/transcriber.enabled").apply { parentFile!!.mkdirs(); writeText("0") }
        assertTrue(runCatching { control(root, "resume") }.isFailure)
        enabled.writeText("1")
        assertTrue(runCatching { control(root, "resume") }.isFailure)
        assertTrue(state.pauseFile.exists())
        assertEquals("queued", state.queue.load().jobs.single().status)
        assertEquals("paused", status(root).runtime.state)
    }

    @Test
    fun libraryJoinsOnlyMatchingPageHistoryWithoutInspectingHeaders() {
        val root = temporaryDirectory()
        repeat(1000) { File(root, "call-${it.toString().padStart(4, '0')}.wav").createNewFile() }
        val history = RecordingLogStore(File(root, ".state/recording-log.json"))
        val entry = RecordingLogEntry(
            id = "42", timestamp = "2026-08-14T12:00:00Z", direction = "INCOMING",
            phoneNumber = null, status = "success", durationSeconds = 42.25, audioChannels = 2,
            outputFile = File(root, "call-0042.wav").absolutePath, error = null,
        )
        history.append(entry.copy(id = "off-page", outputFile = File(root, "call-0001.wav").absolutePath))
        history.append(entry)
        val page = library(root, offset = 40)
        assertEquals(1000, page.total)
        assertEquals(10, page.items.size)
        assertEquals("call-0040.wav", page.items.first().name)
        val matched = page.items.single { it.direction != null }
        assertEquals(entry.outputFile, matched.path)
        assertEquals(entry.direction, matched.direction)
        assertEquals(entry.durationSeconds, matched.durationSeconds)
        assertTrue(page.items.all { it.audioChannels == null })
        assertFalse(library(root, offset = 990).hasMore)
    }

    @Test
    fun libraryPagingFiltersAndSortsWithoutReturningEveryFile() {
        val root = temporaryDirectory()
        val outputDir = File(root, "recordings").apply { mkdirs() }
        val transcriptDir = File(outputDir, "transcripts").apply { mkdirs() }
        (1..5).forEach { index ->
            File(outputDir, "call-$index.wav").apply {
                writeBytes(byteArrayOf())
                setLastModified(1_000L * index)
            }
        }
        File(transcriptDir, "call-3.txt").writeText("done")

        val raw = captureStdout {
            HeadlessTranscriber.run(
                arrayOf(
                    "library", root.absolutePath, outputDir.absolutePath, transcriptDir.absolutePath,
                    "txt", "1", "2", "call", "all", "oldest", "all",
                ),
            )
        }
        val page = json.decodeFromString<RecordingCandidatePage>(raw)
        assertEquals(5, page.total)
        assertEquals(1, page.offset)
        assertEquals(listOf("call-2.wav", "call-3.wav"), page.items.map { it.name })
        assertTrue(page.hasMore)
        assertTrue(page.items.last().selectedTranscriptExists)
        assertTrue(page.items.all { it.audioChannels == null })
    }

    @Test
    fun subtitleExportsKeepTimestampsAndSpeakerOrder() {
        val utterances = listOf(
            TranscriptUtterance(1_200, 3_500, "Speaker A", "Hello."),
            TranscriptUtterance(3_800, 5_900, "Speaker B", "Hi."),
        )
        val metadata = listOf(
            "Recording: call.wav",
            "Diarization: stereo",
            "Speakers: Speaker A, Speaker B",
        )

        val srt = HeadlessTranscriber.formatSrt(utterances, metadata)
        assertTrue(srt.contains("00:00:00,000 --> 00:00:00,001"))
        assertTrue(srt.contains("Recording: call.wav"))
        assertTrue(srt.contains("00:00:01,200 --> 00:00:03,500"))
        assertTrue(srt.indexOf("Speaker A: Hello.") < srt.indexOf("Speaker B: Hi."))

        val vtt = HeadlessTranscriber.formatVtt(utterances, metadata)
        assertTrue(vtt.startsWith("WEBVTT"))
        assertTrue(vtt.contains("NOTE\nRecording: call.wav"))
        assertTrue(vtt.contains("00:00:03.800 --> 00:00:05.900"))
    }

    @Test
    fun everyTranscriptFormatUsesTheRecordingStem() {
        val root = temporaryDirectory()
        val recording = File(root, "call:sample.wav")
        val expected = mapOf(
            TranscriptFormat.Txt to "call_sample.txt",
            TranscriptFormat.Docx to "call_sample.docx",
            TranscriptFormat.Srt to "call_sample.srt",
            TranscriptFormat.Vtt to "call_sample.vtt",
            TranscriptFormat.Json to "call_sample.json",
        )
        for ((format, name) in expected) {
            assertEquals(name, HeadlessTranscriber.transcriptPath(root, recording, format).name)
        }
    }

    @Test
    fun jsonExportContainsSourceDiarizationSpeakersAndTimestamps() {
        val raw = HeadlessTranscriber.formatJsonTranscript(
            sourceName = "call.wav",
            sourceFile = "/recordings/call.wav",
            sourceSizeBytes = 4096,
            generatedAt = "2026-08-14T12:00:00Z",
            language = "en",
            diarizationMode = "stereo",
            speakerSelfName = "Me",
            speakerRemoteName = "Caller",
            utterances = listOf(TranscriptUtterance(1_000, 2_000, "Caller", "Hello.")),
            transcriptText = "[00:00:01.000] Caller: Hello.",
        )
        val root = json.parseToJsonElement(raw).jsonObject
        assertEquals("call.wav", root.getValue("sourceName").jsonPrimitive.content)
        assertEquals("stereo", root.getValue("diarizationMode").jsonPrimitive.content)
        assertEquals("Me", root.getValue("speakerSelfName").jsonPrimitive.content)
        assertEquals("Caller", root.getValue("speakerRemoteName").jsonPrimitive.content)
        assertEquals(
            "1000",
            root.getValue("utterances").jsonArray.single().jsonObject.getValue("startMs").jsonPrimitive.content,
        )
    }

    @Test
    fun oldQueueJsonReceivesBackwardCompatibleDefaults() {
        val oldJson = """{
            "jobs": [{
                "id": "legacy", "recordingPath": "/a.wav", "transcriptPath": "/a.txt",
                "language": "en", "speakerSelfName": "Speaker A", "format": "txt",
                "overwrite": false, "status": "queued", "progress": 0,
                "createdAt": "2026-01-01T00:00:00Z"
            }]
        }"""
        val job = json.decodeFromString<TranscriptionQueue>(oldJson).jobs.single()
        assertEquals("Speaker B", job.speakerRemoteName)
        assertEquals(null, job.stage)
    }

    @Test
    fun atomicReplacementNeverLeavesPartialFinalContent() {
        val root = temporaryDirectory()
        val source = File(root, ".transcript.tmp").apply { writeText("complete transcript") }
        val target = File(root, "transcript.txt").apply { writeText("old transcript") }

        HeadlessTranscriber.replaceFileAtomically(source, target)

        assertEquals("complete transcript", target.readText())
        assertFalse(source.exists())
    }

    @Test
    fun failedAtomicReplacementKeepsExistingFinalContent() {
        val root = temporaryDirectory()
        val missingSource = File(root, ".missing.tmp")
        val target = File(root, "transcript.txt").apply { writeText("valid transcript") }

        assertTrue(runCatching { HeadlessTranscriber.replaceFileAtomically(missingSource, target) }.isFailure)
        assertEquals("valid transcript", target.readText())
    }
}
