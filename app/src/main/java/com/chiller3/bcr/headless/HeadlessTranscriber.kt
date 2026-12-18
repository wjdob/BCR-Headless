/*
 * SPDX-FileCopyrightText: 2026 wjdob
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.bcr.headless

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.OverlappingFileLockException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.abs
import kotlin.math.roundToInt

object HeadlessTranscriber {
    private val JSON = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun run(args: Array<String>) {
        require(args.isNotEmpty()) {
            "Usage: transcriber [status|list|library|enqueue|worker|control|prepare-components|refresh-component-metadata|open-transcript|preview] ..."
        }

        when (args[0]) {
            "status" -> runStatus(args)
            "list" -> runList(args)
            "library" -> runLibrary(args)
            "enqueue" -> runEnqueue(args)
            "worker" -> runWorker(args)
            "control" -> runControl(args)
            "prepare-components" -> HeadlessTranscriberComponents.runPrepare(args)
            "refresh-component-metadata" -> HeadlessTranscriberComponents.runRefreshMetadata(args)
            "open-transcript" -> runOpenTranscript(args)
            "preview" -> runPreview(args)
            else -> throw IllegalArgumentException("Unknown transcriber subcommand: ${args[0]}")
        }
    }

    private fun runStatus(args: Array<String>) {
        require(args.size >= 7) {
            "Usage: transcriber status <module_dir> <output_dir> <transcript_dir> <whisper_path> <model_path> <tinydiarize_model_path>"
        }

        val moduleDir = File(args[1])
        val outputDir = File(args[2])
        val transcriptDir = File(args[3])
        val whisperPath = File(args[4])
        val modelPath = File(args[5])
        val tinydiarizeModelPath = File(args[6])
        val state = TranscriberState(moduleDir)

        val dependencies = dependencyStatus(whisperPath, modelPath, tinydiarizeModelPath)
        lateinit var status: TranscriberStatus
        state.queue.update { current ->
            val running = state.workerRunningLocked()
            val queue = (if (running) current else state.recoverLocked(current)).withQueuedChannels()
            status = TranscriberStatus(
                dependencies = dependencies,
                outputDir = outputDir.absolutePath,
                transcriptDir = transcriptDir.absolutePath,
                queue = queue,
                runtime = state.runtime.load(),
                paused = state.pauseFile.exists(),
                stopRequested = state.stopFile.exists(),
                workerRunning = running,
                queueReady = queueReady(queue, dependencies),
            )
            queue
        }
        println(JSON.encodeToString(status))
    }

    private fun runList(args: Array<String>) {
        require(args.size >= 5) {
            "Usage: transcriber list <module_dir> <output_dir> <transcript_dir> <format>"
        }

        val moduleDir = File(args[1])
        val outputDir = File(args[2])
        val transcriptDir = File(args[3])
        val format = TranscriptFormat.from(args[4])
        val files = recordingFiles(outputDir, transcriptDir)
        val targets = TranscriptTargets(transcriptDir, files, TranscriberState(moduleDir).queue.load())
        val history = pageHistory(moduleDir, files)
        val candidates = files.sortedByDescending { it.lastModified() }
            .map { buildRecordingCandidate(targets, it, format, inspectChannels = true, history = history) }

        println(JSON.encodeToString(candidates))
    }

    private fun runLibrary(args: Array<String>) {
        require(args.size >= 11) {
            "Usage: transcriber library <module_dir> <output_dir> <transcript_dir> <format> <offset> <limit> <search> <transcript_filter> <sort> <channel_filter>"
        }

        val outputDir = File(args[2])
        val transcriptDir = File(args[3])
        val format = TranscriptFormat.from(args[4])
        val offset = (args[5].toIntOrNull() ?: 0).coerceAtLeast(0)
        val limit = (args[6].toIntOrNull() ?: 80).coerceIn(1, 250)
        val search = args[7].trim()
        val transcriptFilter = args[8].lowercase(Locale.ROOT)
        val sort = args[9].lowercase(Locale.ROOT)
        val channelFilter = args[10].lowercase(Locale.ROOT)

        val moduleDir = File(args[1])
        val files = recordingFiles(outputDir, transcriptDir)
        val targets = TranscriptTargets(transcriptDir, files, TranscriberState(moduleDir).queue.load())
        val byValue = compareBy<LibraryRow> { it.value }
        val order = when (sort) {
            "name" -> compareBy { row: LibraryRow -> row.file.name.lowercase(Locale.ROOT) }
            "oldest", "smallest" -> byValue
            else -> byValue.reversed()
        }.thenBy { it.file.absolutePath }

        // Keep only the requested prefix. Stat just the sort key; build candidates after paging.
        val prefix = java.util.PriorityQueue(order.reversed())
        val end = (offset.toLong() + limit).coerceAtMost(files.size.toLong()).toInt()
        var total = 0
        for (file in files) {
            if (search.isNotBlank() && !file.name.contains(search, ignoreCase = true)) continue
            when (transcriptFilter) {
                "ready", "with-transcript" -> if (!targets.path(file, format).isFile) continue
                "missing", "without-transcript" -> if (targets.path(file, format).isFile) continue
            }
            val channels = if (channelFilter != "all") inspectAudioChannels(file) else null
            if (channelFilter == "mono" && channels != 1) continue
            if (channelFilter == "stereo" && (channels ?: 0) < 2) continue
            val value = when (sort) {
                "largest", "smallest" -> file.length()
                "name" -> 0L
                else -> file.lastModified()
            }
            total++
            prefix.add(LibraryRow(file, value, channels))
            if (prefix.size > end) prefix.remove()
        }
        val page = prefix.sortedWith(order).drop(offset)
        val history = pageHistory(moduleDir, page.map { it.file })
        val pageItems = page.map {
            buildRecordingCandidate(targets, it.file, format, inspectChannels = false, history = history, channels = it.channels)
        }

        println(
            JSON.encodeToString(
                RecordingCandidatePage(
                    total = total,
                    offset = offset,
                    limit = limit,
                    items = pageItems,
                    hasMore = offset.toLong() + pageItems.size < total,
                ),
            ),
        )
    }

    private fun recordingFiles(outputDir: File, transcriptDir: File): List<File> {
        if (!outputDir.isDirectory) {
            return emptyList()
        }

        val transcriptCanonical = runCatching { transcriptDir.canonicalFile }.getOrElse { transcriptDir.absoluteFile }
        return outputDir.walkTopDown()
            .onEnter { dir ->
                runCatching { dir.canonicalFile != transcriptCanonical }.getOrDefault(true)
            }
            .filter { it.isFile && it.extension.lowercase(Locale.ROOT) in AUDIO_EXTENSIONS }
            .toList()
    }

    private data class LibraryRow(val file: File, val value: Long, val channels: Int?)

    private fun pageHistory(moduleDir: File, files: List<File>): Map<String, RecordingLogEntry> {
        if (files.isEmpty()) return emptyMap()
        val paths = files.mapTo(mutableSetOf()) { it.absolutePath }
        val history = mutableMapOf<String, RecordingLogEntry>()
        for (entry in RecordingLogStore(File(moduleDir, ".state/recording-log.json")).entries()) {
            val path = entry.outputFile ?: continue
            if (paths.remove(path)) history[path] = entry
            if (paths.isEmpty()) break
        }
        return history
    }

    private fun buildRecordingCandidate(
        targets: TranscriptTargets,
        file: File,
        format: TranscriptFormat,
        inspectChannels: Boolean,
        history: Map<String, RecordingLogEntry>,
        channels: Int? = null,
    ): RecordingCandidate {
        val txt = targets.path(file, TranscriptFormat.Txt)
        val docx = targets.path(file, TranscriptFormat.Docx)
        val selected = when (format) {
            TranscriptFormat.Txt -> txt
            TranscriptFormat.Docx -> docx
            else -> targets.path(file, format)
        }
        val entry = history[file.absolutePath]
        return RecordingCandidate(
            path = file.absolutePath,
            name = file.name,
            sizeBytes = file.length(),
            modifiedAt = Instant.ofEpochMilli(file.lastModified()).toString(),
            audioChannels = if (inspectChannels) inspectAudioChannels(file) else channels,
            transcriptTxtPath = txt.absolutePath,
            transcriptDocxPath = docx.absolutePath,
            transcriptTxtExists = txt.isFile,
            transcriptDocxExists = docx.isFile,
            selectedTranscriptPath = selected.absolutePath,
            selectedTranscriptExists = selected.isFile,
            audioFormat = file.extension.lowercase(Locale.ROOT),
            durationSeconds = entry?.durationSeconds,
            direction = entry?.direction,
        )
    }

    private fun runEnqueue(args: Array<String>) {
        require(args.size >= 9) {
            "Usage: transcriber enqueue <module_dir> <transcript_dir> <language> <format> <conflict_policy> <speaker_self_name> <speaker_remote_name> <recording>..."
        }

        val moduleDir = File(args[1])
        val transcriptDir = File(args[2])
        val language = args[3].ifBlank { "en" }
        val format = args[4]
        val conflictPolicy = args[5]
        val speakerSelfName = args[6]
        val speakerRemoteName = args[7]
        val recordings = args.drop(8).map(::File)
        println(
            JSON.encodeToString(
                enqueueRecordings(
                    moduleDir = moduleDir,
                    transcriptDir = transcriptDir,
                    language = language,
                    formatName = format,
                    conflictPolicyName = conflictPolicy,
                    speakerSelfName = speakerSelfName,
                    speakerRemoteName = speakerRemoteName,
                    recordings = recordings,
                ),
            ),
        )
    }

    private fun runWorker(args: Array<String>) {
        require(args.size >= 6) {
            "Usage: transcriber worker <module_dir> <whisper_path> <model_path> <tinydiarize_model_path> <notifications_enabled> [speaker_self_name]"
        }

        val moduleDir = File(args[1])
        val whisperPath = File(args[2])
        val modelPath = File(args[3])
        val tinydiarizeModelPath = File(args[4])
        val notificationsEnabled = parseBoolean(args[5], default = true)
        val defaultSpeakerSelfName = normalizeSpeakerName(args.getOrNull(6))
        val state = TranscriberState(moduleDir)
        val notifier = TranscriberNotifier(notificationsEnabled)

        state.withWorkerOwnership(start = { current ->
            val recovered = state.recoverLocked(current).withQueuedChannels().repairCollisions()
            if (!state.pauseFile.exists() && transcriberEnabled(moduleDir)) {
                Files.deleteIfExists(state.stopFile.toPath())
            }
            recovered
        }) {
            val dependencies = dependencyStatus(whisperPath, modelPath, tinydiarizeModelPath)
            while (true) {
                val job = state.claimNext { transcriberEnabled(moduleDir) && queueReady(it, dependencies) }
                    ?: break
                val keepGoing = processJob(
                    state = state,
                    notifier = notifier,
                    job = job,
                    whisperPath = whisperPath,
                    modelPath = modelPath,
                    tinydiarizeModelPath = tinydiarizeModelPath,
                    defaultSpeakerSelfName = defaultSpeakerSelfName,
                )
                if (!keepGoing) break
            }
        }
    }

    private fun configFile(moduleDir: File, key: String) = File(moduleDir, ".config/$key")

    private fun transcriberEnabled(moduleDir: File): Boolean {
        val file = configFile(moduleDir, "transcriber.enabled")
        return file.isFile && parseBoolean(file.readText().trim(), default = false)
    }

    private fun configuredDependencies(moduleDir: File): TranscriberDependencies {
        fun path(key: String, fallback: String): File {
            val setting = configFile(moduleDir, "transcriber.$key")
            return if (setting.isFile) File(setting.readText().trim()) else File(moduleDir, "tools/transcriber/$fallback")
        }
        return dependencyStatus(
            path("whisper_path", "whisper-cli"),
            path("model_path", "models/ggml-base.en.bin"),
            path("tinydiarize_model_path", "models/ggml-small.en-tdrz.bin"),
        )
    }

    private fun TranscriptionQueue.withQueuedChannels(): TranscriptionQueue {
        if (jobs.none { it.status == "queued" && it.audioChannels == null }) return this
        return copy(jobs = jobs.map {
            if (it.status == "queued" && it.audioChannels == null) {
                it.copy(audioChannels = inspectAudioChannels(File(it.recordingPath)))
            } else it
        })
    }

    internal fun queueReady(queue: TranscriptionQueue, dependencies: TranscriberDependencies): Boolean {
        var any = false
        for (job in queue.jobs) {
            if (job.status != "queued") continue
            any = true
            val ready = when (job.audioChannels) {
                null -> dependencies.readyForStereo || dependencies.readyForMonoDiarization
                1 -> dependencies.readyForMonoDiarization
                else -> dependencies.readyForStereo
            }
            if (!ready) return false
        }
        return any
    }

    private fun runControl(args: Array<String>) {
        require(args.size >= 3) {
            "Usage: transcriber control <module_dir> <pause|resume|stop|clear|remove|retry|move-up|move-down> [job_id]"
        }

        val state = TranscriberState(File(args[1]))
        val command = args[2]
        when (command) {
            "pause", "resume", "stop" -> state.queue.update { current ->
                val running = state.workerRunningLocked()
                val queue = if (running) current else state.recoverLocked(current)
                when (command) {
                    "resume" -> {
                        check(!running && state.pauseFile.exists()) { "Queue is not paused or is still pausing" }
                        check(transcriberEnabled(state.moduleDir)) { "Transcriber is disabled" }
                        val pending = queue.withQueuedChannels()
                        check(queueReady(pending, configuredDependencies(state.moduleDir))) {
                            "No queued recordings or required components are missing"
                        }
                        Files.deleteIfExists(state.stopFile.toPath())
                        Files.delete(state.pauseFile.toPath())
                        state.runtime.save(TranscriberRuntime(state = "resuming", stage = "resuming"))
                        pending
                    }
                    "pause" -> {
                        check(running && !state.stopFile.exists()) { "No running worker to pause" }
                        state.pauseFile.writeText("1\n")
                        state.runtime.save(TranscriberRuntime(state = "paused", stage = "paused"))
                        queue.interruptRunning(stopped = false)
                    }
                    else -> {
                        state.stopFile.writeText("1\n")
                        Files.deleteIfExists(state.pauseFile.toPath())
                        val stage = if (running) "stopping" else "stopped"
                        state.runtime.save(TranscriberRuntime(state = stage, stage = stage))
                        queue.interruptRunning(stopped = true)
                    }
                }
            }

            "clear" -> {
                state.queue.update { queue ->
                    queue.copy(jobs = queue.jobs.filter { it.status in ACTIVE_STATUSES })
                }
            }
            "remove" -> {
                val id = args.getOrNull(3) ?: throw IllegalArgumentException("Missing job id")
                state.queue.update { queue ->
                    queue.copy(jobs = queue.jobs.filterNot { it.id == id && it.status != JobStatus.Running.serializedName })
                }
            }
            "retry" -> {
                val id = args.getOrNull(3) ?: throw IllegalArgumentException("Missing job id")
                state.queue.replace(id) { job ->
                    if (job.status == JobStatus.Running.serializedName) {
                        job
                    } else {
                        job.copy(
                            status = JobStatus.Queued.serializedName,
                            progress = 0,
                            startedAt = null,
                            completedAt = null,
                            error = null,
                        )
                    }
                }
            }
            "move-up", "move-down" -> {
                val id = args.getOrNull(3) ?: throw IllegalArgumentException("Missing job id")
                val direction = if (command == "move-up") -1 else 1
                state.queue.update { queue ->
                    val jobs = queue.jobs.toMutableList()
                    val index = jobs.indexOfFirst { it.id == id && it.status == JobStatus.Queued.serializedName }
                    val target = index + direction
                    if (index >= 0 && target in jobs.indices && jobs[target].status == JobStatus.Queued.serializedName) {
                        val moved = jobs.removeAt(index)
                        jobs.add(target, moved)
                    }
                    queue.copy(jobs = jobs)
                }
            }
            else -> throw IllegalArgumentException("Unknown transcriber control: $command")
        }

        println(JSON.encodeToString(state.queue.load()))
    }

    private fun runOpenTranscript(args: Array<String>) {
        require(args.size >= 2) {
            "Usage: transcriber open-transcript <path>"
        }

        val file = File(args[1])
        if (!file.exists()) {
            println("open_transcript.missing=${file.absolutePath}")
            return
        }

        val target = HeadlessIntents.createOpenTranscriptTarget(file)
        try {
            val result = ShellCommandRunner.run(
                "am",
                "start",
                "--grant-read-uri-permission",
                "-a",
                android.content.Intent.ACTION_VIEW,
                "-d",
                target.uri.toString(),
                "-t",
                target.mimeType,
            )

            if (result.exitCode == 0) {
                println("opened.transcript=${file.absolutePath}")
            } else {
                println(
                    "open_transcript.unavailable=" +
                        result.stderr.ifBlank { result.stdout }.ifBlank { "am start failed" },
                )
            }
        } catch (e: Exception) {
            println("open_transcript.unavailable=${e.localizedMessage ?: e.javaClass.simpleName}")
        }
    }

    private fun runPreview(args: Array<String>) {
        require(args.size >= 2) {
            "Usage: transcriber preview <path> [max_chars]"
        }

        val file = File(args[1])
        val maxChars = (args.getOrNull(2)?.toIntOrNull() ?: 12_000).coerceIn(500, 30_000)
        if (!file.isFile) {
            println(JSON.encodeToString(TranscriptPreview(available = false, error = "Transcript file is missing")))
            return
        }
        if (file.extension.equals("docx", ignoreCase = true)) {
            println(JSON.encodeToString(TranscriptPreview(available = false, error = "Preview is unavailable for Word documents")))
            return
        }

        val fullText = file.readText()
        println(
            JSON.encodeToString(
                TranscriptPreview(
                    available = true,
                    text = fullText.take(maxChars),
                    truncated = fullText.length > maxChars,
                ),
            ),
        )
    }

    internal fun enqueueRecordings(
        moduleDir: File,
        transcriptDir: File,
        language: String,
        formatName: String,
        conflictPolicyName: String,
        speakerSelfName: String,
        speakerRemoteName: String,
        recordings: List<File>,
    ): EnqueueResult {
        val format = TranscriptFormat.from(formatName)
        val conflictPolicy = ConflictPolicy.from(conflictPolicyName)
        val resolvedSpeakerSelfName = normalizeSpeakerName(speakerSelfName)
        val resolvedSpeakerRemoteName = normalizeSpeakerName(speakerRemoteName, DEFAULT_REMOTE_SPEAKER_NAME)
        val state = TranscriberState(moduleDir)

        val sources = recordings.map { it.absoluteFile.normalize() }
        val outputSetting = configFile(moduleDir, "output.dir")
        val library = if (outputSetting.isFile) {
            val root = File(outputSetting.readText().trim())
            if (root.isAbsolute) recordingFiles(root, transcriptDir) else emptyList()
        } else emptyList()

        fun destinations(queue: TranscriptionQueue): Map<File, File> {
            val targets = TranscriptTargets(transcriptDir, library + sources, queue)
            return sources.associateWith { targets.path(it, format) }
        }

        fun conflicts(paths: Map<File, File>) = paths.filterValues { it.exists() }.keys.map { it.absolutePath }

        if (conflictPolicy == ConflictPolicy.Preview) {
            // A read-only snapshot: the real enqueue rechecks the conflict set under lock.
            return EnqueueResult(emptyList(), emptyList(), conflicts(destinations(state.queue.load())), false)
        }

        val candidates = sources.distinct().filter {
            it.isFile && it.extension.lowercase(Locale.ROOT) in AUDIO_EXTENSIONS
        }.associateWith { inspectAudioChannels(it) }
        lateinit var result: EnqueueResult
        state.queue.update { queue ->
            val paths = destinations(queue)
            val existing = conflicts(paths)
            if (conflictPolicy == ConflictPolicy.Cancel && existing.isNotEmpty()) {
                result = EnqueueResult(emptyList(), emptyList(), existing, true)
                return@update queue
            }
            val active = queue.jobs.filter { it.status in ACTIVE_STATUSES }
                .mapTo(mutableSetOf()) { File(it.recordingPath).absoluteFile.normalize() }
            val jobs = mutableListOf<TranscriptionJob>()
            val skipped = mutableListOf<String>()
            for (recording in sources) {
                val transcript = paths.getValue(recording)
                if (recording !in candidates || !active.add(recording) ||
                    (transcript.exists() && conflictPolicy == ConflictPolicy.Skip)
                ) {
                    skipped += recording.absolutePath
                    continue
                }
                jobs += TranscriptionJob(
                    id = "${Instant.now().toEpochMilli()}-${UUID.randomUUID().toString().take(8)}",
                    recordingPath = recording.absolutePath,
                    transcriptPath = transcript.absolutePath,
                    language = language.ifBlank { "en" },
                    format = format.serializedName,
                    overwrite = conflictPolicy == ConflictPolicy.Overwrite,
                    status = JobStatus.Queued.serializedName,
                    createdAt = Instant.now().toString(),
                    audioChannels = candidates[recording],
                    speakerSelfName = resolvedSpeakerSelfName,
                    speakerRemoteName = resolvedSpeakerRemoteName,
                )
            }
            result = EnqueueResult(jobs, skipped, existing, false)
            queue.copy(jobs = queue.jobs + jobs)
        }
        return result
    }

    internal fun hasPendingJobs(moduleDir: File): Boolean {
        val state = TranscriberState(moduleDir)
        return state.queue.load().jobs.any { it.status in ACTIVE_STATUSES }
    }

    internal fun hasRunningJobs(moduleDir: File): Boolean {
        val state = TranscriberState(moduleDir)
        return state.queue.load().jobs.any { it.status == JobStatus.Running.serializedName }
    }

    private fun processJob(
        state: TranscriberState,
        notifier: TranscriberNotifier,
        job: TranscriptionJob,
        whisperPath: File,
        modelPath: File,
        tinydiarizeModelPath: File,
        defaultSpeakerSelfName: String,
    ): Boolean {
        val recording = File(job.recordingPath)
        var workDir: File? = null
        try {
            if (!recording.isFile) throw IOException("Recording is missing")
            if (!job.overwrite && File(job.transcriptPath).exists()) {
                state.updateRunning(job) { it.skipped() }
                return true
            }
            state.workDir.mkdirs()
            val scratch = Files.createTempDirectory(state.workDir.toPath(), "job-").toFile()
            workDir = scratch
            return executeJob(
                state, notifier, job, whisperPath, modelPath, tinydiarizeModelPath,
                defaultSpeakerSelfName, recording, scratch,
            )
        } catch (e: Exception) {
            val message = e.localizedMessage ?: e.javaClass.simpleName
            val failed = state.updateRunning(job) {
                it.copy(
                    status = "failed", progress = 0, stage = "failed",
                    error = message, completedAt = Instant.now().toString(),
                )
            }
            if (failed) notifier.showFailure(recording, message)
            return true
        } finally {
            workDir?.deleteRecursively()
        }
    }

    private fun executeJob(
        state: TranscriberState,
        notifier: TranscriberNotifier,
        job: TranscriptionJob,
        whisperPath: File,
        modelPath: File,
        tinydiarizeModelPath: File,
        defaultSpeakerSelfName: String,
        recording: File,
        workDir: File,
    ): Boolean {
        val startedAt = Instant.parse(job.startedAt)
        val transcript = File(job.transcriptPath)
        val speakerSelfName = normalizeSpeakerName(job.speakerSelfName.ifBlank { defaultSpeakerSelfName })
        val speakerRemoteName = normalizeSpeakerName(job.speakerRemoteName, DEFAULT_REMOTE_SPEAKER_NAME)
        val preparedRecording = prepareRecordingForWhisper(recording, workDir)
        val channels = preparedRecording.audioChannels ?: job.audioChannels
        val diarization = if ((channels ?: 1) >= 2) DiarizationMode.Stereo else DiarizationMode.TinyDiarize
        val chosenModel = if (diarization == DiarizationMode.Stereo) modelPath else tinydiarizeModelPath
        if (!validInstalledCli(whisperPath) || !validInstalledModel(chosenModel)) {
            state.updateRunning(job) {
                state.runtime.save(TranscriberRuntime(state = "blocked", stage = "blocked"))
                it.copy(
                    status = "queued", stage = "queued", startedAt = null, audioChannels = channels,
                    error = "Prepare the required ${diarization.serializedName} components",
                )
            }
            return false
        }
        val owned = state.updateRunning(job) {
            state.runtime.save(
                TranscriberRuntime(
                    state = "running", stage = "transcribing", activeJobId = job.id,
                    activeFile = recording.absolutePath, progress = 0, diarizationMode = diarization.serializedName,
                ),
            )
            it.copy(stage = "transcribing", audioChannels = channels, diarizationMode = diarization.serializedName)
        }
        if (!owned) return true
        notifier.showStarted(recording, diarization)

        val execution = when (diarization) {
            DiarizationMode.Stereo -> transcribeStereoRecording(
                state = state,
                job = job,
                startedAt = startedAt,
                activeFile = recording,
                whisperPath = whisperPath,
                modelPath = modelPath,
                language = job.language,
                workDir = workDir,
                preparedRecording = preparedRecording.file,
                speakerSelfName = speakerSelfName,
            )
            DiarizationMode.TinyDiarize -> transcribeSinglePass(
                state = state,
                job = job,
                startedAt = startedAt,
                activeFile = recording,
                whisperPath = whisperPath,
                modelPath = chosenModel,
                recording = preparedRecording.file,
                language = job.language,
                outputBase = File(workDir, "whisper"),
                diarization = diarization,
                progressBase = 0,
                progressSpan = 100,
            ) { outputBase, rawTranscript ->
                buildNormalizedTranscript(
                    diarization = diarization,
                    outputBase = outputBase,
                    rawTranscript = rawTranscript,
                    speakerSelfName = speakerSelfName,
                )
            }
        }
        val normalized = when (execution) {
            is TranscriptionExecutionResult.Cancelled -> return true
            is TranscriptionExecutionResult.Failure -> throw IOException(execution.message)
            is TranscriptionExecutionResult.Success -> applyRemoteSpeakerName(execution.transcript, speakerRemoteName)
        }

        val exporting = state.updateRunning(job) {
            state.runtime.save(state.runtime.load().copy(stage = "exporting", progress = 99))
            it.copy(stage = "exporting", progress = 99)
        }
        if (!exporting) return true
        stageTranscript(
            transcript = transcript,
            format = TranscriptFormat.from(job.format),
            job = job,
            recording = recording,
            normalized = normalized,
            speakerSelfName = speakerSelfName,
            speakerRemoteName = speakerRemoteName,
            diarization = diarization,
        ) { temporary ->
            if (publishIfOwned(state, job, temporary)) notifier.showSuccess(recording, transcript)
        }
        return true
    }

    private fun TranscriptionJob.skipped() = copy(
        status = "skipped", stage = "skipped", progress = 100, error = "Transcript already exists",
        completedAt = Instant.now().toString(),
    )

    internal fun publishIfOwned(state: TranscriberState, job: TranscriptionJob, temporary: File): Boolean {
        var published = false
        state.updateRunning(job) { current ->
            val destination = File(current.transcriptPath)
            if (current.overwrite) {
                replaceFileAtomically(temporary, destination)
            } else {
                try {
                    publishNew(temporary, destination)
                } catch (_: FileAlreadyExistsException) {
                    return@updateRunning current.skipped()
                }
            }
            published = true
            current.copy(
                status = "succeeded", progress = 100, stage = "complete",
                error = null, completedAt = Instant.now().toString(),
            )
        }
        return published
    }

    internal fun publishNew(source: File, target: File, link: (Path, Path) -> Path = Files::createLink) {
        // A hard link publishes the complete inode without replacing a concurrent writer.
        // Emulated storage may deny links; CREATE_NEW still guarantees no clobber there.
        try {
            link(target.toPath(), source.toPath())
            return
        } catch (e: FileAlreadyExistsException) {
            throw e
        } catch (_: UnsupportedOperationException) {
        } catch (_: SecurityException) {
        } catch (_: IOException) {
        }
        val output = Files.newOutputStream(target.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        try {
            output.use { out -> source.inputStream().use { it.copyTo(out) } }
        } catch (e: IOException) {
            target.delete()
            throw e
        }
    }

    private fun buildWhisperCommand(
        whisperPath: File,
        modelPath: File,
        recording: File,
        language: String,
        outputBase: File,
        diarization: DiarizationMode?,
        maxLenChars: Int? = null,
        splitOnWord: Boolean = false,
    ): List<String> {
        val command = mutableListOf(
            whisperPath.absolutePath,
            "-m",
            modelPath.absolutePath,
            "-f",
            recording.absolutePath,
            "-l",
            language.ifBlank { "en" },
            "-pp",
            "-otxt",
            "-oj",
            "-ojf",
            "-of",
            outputBase.absolutePath,
        )

        if (maxLenChars != null && maxLenChars > 0) {
            command += listOf("-ml", maxLenChars.toString())
        }
        if (splitOnWord) {
            command += "-sow"
        }

        when (diarization) {
            DiarizationMode.Stereo -> command += "-di"
            DiarizationMode.TinyDiarize -> command += "-tdrz"
            null -> Unit
        }

        return command
    }

    private fun transcribeSinglePass(
        state: TranscriberState,
        job: TranscriptionJob,
        startedAt: Instant,
        activeFile: File,
        whisperPath: File,
        modelPath: File,
        recording: File,
        language: String,
        outputBase: File,
        diarization: DiarizationMode?,
        progressBase: Int,
        progressSpan: Int,
        maxLenChars: Int? = null,
        splitOnWord: Boolean = false,
        normalizer: (File, String) -> NormalizedTranscript?,
    ): TranscriptionExecutionResult {
        return when (
            val pass = executeWhisperPass(
                state = state,
                job = job,
                startedAt = startedAt,
                activeFile = activeFile,
                whisperPath = whisperPath,
                modelPath = modelPath,
                recording = recording,
                language = language,
                outputBase = outputBase,
                diarization = diarization,
                progressBase = progressBase,
                progressSpan = progressSpan,
                maxLenChars = maxLenChars,
                splitOnWord = splitOnWord,
            )
        ) {
            is WhisperPassExecutionResult.Cancelled -> TranscriptionExecutionResult.Cancelled(pass.reason)
            is WhisperPassExecutionResult.Failure -> TranscriptionExecutionResult.Failure(pass.message)
            is WhisperPassExecutionResult.Success -> {
                val normalized = normalizer(pass.outputBase, pass.rawTranscript)
                    ?: return TranscriptionExecutionResult.Failure(
                        "Whisper completed but did not emit timestamped transcription data",
                    )
                if (!normalized.hasSpeakerLabels) {
                    return TranscriptionExecutionResult.Failure(
                        "Whisper completed but did not emit speaker labels for ${diarization?.serializedName ?: "stereo"}",
                    )
                }

                TranscriptionExecutionResult.Success(normalized)
            }
        }
    }

    private fun executeWhisperPass(
        state: TranscriberState,
        job: TranscriptionJob,
        startedAt: Instant,
        activeFile: File,
        whisperPath: File,
        modelPath: File,
        recording: File,
        language: String,
        outputBase: File,
        diarization: DiarizationMode?,
        progressBase: Int,
        progressSpan: Int,
        maxLenChars: Int? = null,
        splitOnWord: Boolean = false,
    ): WhisperPassExecutionResult {
        val command = buildWhisperCommand(
            whisperPath = whisperPath,
            modelPath = modelPath,
            recording = recording,
            language = language,
            outputBase = outputBase,
            diarization = diarization,
            maxLenChars = maxLenChars,
            splitOnWord = splitOnWord,
        )

        val result = runWhisperProcess(
            command = command,
            state = state,
            job = job,
            startedAt = startedAt,
            activeFile = activeFile,
            diarization = diarization ?: DiarizationMode.Stereo,
            progressBase = progressBase,
            progressSpan = progressSpan,
        )

        if (result.cancelled) {
            return WhisperPassExecutionResult.Cancelled(result.cancelReason ?: CancellationReason.Stopped)
        }
        if (result.exitCode != 0) {
            return WhisperPassExecutionResult.Failure(
                result.stderr.ifBlank { result.stdout }.ifBlank { "whisper.cpp exited with ${result.exitCode}" },
            )
        }

        val rawTranscript = result.stdout.ifBlank {
            File("${outputBase.absolutePath}.txt").takeIf { it.isFile }?.readText().orEmpty()
        }
        return WhisperPassExecutionResult.Success(
            outputBase = outputBase,
            rawTranscript = rawTranscript,
        )
    }

    private fun transcribeStereoRecording(
        state: TranscriberState,
        job: TranscriptionJob,
        startedAt: Instant,
        activeFile: File,
        whisperPath: File,
        modelPath: File,
        language: String,
        workDir: File,
        preparedRecording: File,
        speakerSelfName: String,
    ): TranscriptionExecutionResult {
        val split = splitStereoWave(preparedRecording, workDir)
        if (split == null) {
            return transcribeSinglePass(
                state = state,
                job = job,
                startedAt = startedAt,
                activeFile = activeFile,
                whisperPath = whisperPath,
                modelPath = modelPath,
                recording = preparedRecording,
                language = language,
                outputBase = File(workDir, "whisper"),
                diarization = DiarizationMode.Stereo,
                progressBase = 0,
                progressSpan = 100,
            ) { outputBase, rawTranscript ->
                buildNormalizedTranscript(
                    diarization = DiarizationMode.Stereo,
                    outputBase = outputBase,
                    rawTranscript = rawTranscript,
                    speakerSelfName = speakerSelfName,
                )
            }
        }

        val leftSpeechRegions = detectMonoSpeechRegions(split.left)
        val rightSpeechRegions = detectMonoSpeechRegions(split.right)

        val fullPass = when (
            val pass = executeWhisperPass(
                state = state,
                job = job,
                startedAt = startedAt,
                activeFile = activeFile,
                whisperPath = whisperPath,
                modelPath = modelPath,
                recording = preparedRecording,
                language = language,
                outputBase = File(workDir, "whisper-stereo"),
                diarization = null,
                progressBase = 0,
                progressSpan = 34,
            )
        ) {
            is WhisperPassExecutionResult.Cancelled -> return TranscriptionExecutionResult.Cancelled(pass.reason)
            is WhisperPassExecutionResult.Failure -> {
                return TranscriptionExecutionResult.Failure("Stereo transcription failed: ${pass.message}")
            }
            is WhisperPassExecutionResult.Success -> pass
        }

        val leftPass = when (
            val pass = executeWhisperPass(
                state = state,
                job = job,
                startedAt = startedAt,
                activeFile = activeFile,
                whisperPath = whisperPath,
                modelPath = modelPath,
                recording = split.left,
                language = language,
                outputBase = File(workDir, "whisper-left"),
                diarization = null,
                progressBase = 34,
                progressSpan = 33,
            )
        ) {
            is WhisperPassExecutionResult.Cancelled -> return TranscriptionExecutionResult.Cancelled(pass.reason)
            is WhisperPassExecutionResult.Failure -> {
                return TranscriptionExecutionResult.Failure("Left channel transcription failed: ${pass.message}")
            }
            is WhisperPassExecutionResult.Success -> pass
        }

        val rightPass = when (
            val pass = executeWhisperPass(
                state = state,
                job = job,
                startedAt = startedAt,
                activeFile = activeFile,
                whisperPath = whisperPath,
                modelPath = modelPath,
                recording = split.right,
                language = language,
                outputBase = File(workDir, "whisper-right"),
                diarization = null,
                progressBase = 67,
                progressSpan = 33,
            )
        ) {
            is WhisperPassExecutionResult.Cancelled -> return TranscriptionExecutionResult.Cancelled(pass.reason)
            is WhisperPassExecutionResult.Failure -> {
                return TranscriptionExecutionResult.Failure("Right channel transcription failed: ${pass.message}")
            }
            is WhisperPassExecutionResult.Success -> pass
        }

        val normalized = buildStereoHybridTranscript(
            fullOutputBase = fullPass.outputBase,
            leftOutputBase = leftPass.outputBase,
            rightOutputBase = rightPass.outputBase,
            leftSpeechRegions = leftSpeechRegions.orEmpty(),
            rightSpeechRegions = rightSpeechRegions.orEmpty(),
            speakerSelfName = speakerSelfName,
        ) ?: return TranscriptionExecutionResult.Failure(
            "Whisper completed but did not emit stable stereo diarization data",
        )

        return TranscriptionExecutionResult.Success(normalized)
    }

    private fun runWhisperProcess(
        command: List<String>,
        state: TranscriberState,
        job: TranscriptionJob,
        startedAt: Instant,
        activeFile: File,
        diarization: DiarizationMode,
        progressBase: Int,
        progressSpan: Int,
    ): ProcessResult {
        val stdout = StringBuilder()
        val stderr = StringBuilder()
        val process = ProcessBuilder(command)
            .redirectErrorStream(false)
            .start()

        fun consumeLines(
            stream: java.io.InputStream,
            sink: StringBuilder,
        ) = Thread {
            stream.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    synchronized(sink) {
                        sink.appendLine(line)
                    }

                    parseProgress(line)?.let { progress ->
                        val scaledProgress = scaleProgress(progress, progressBase, progressSpan)
                        val etaSeconds = estimateEtaSeconds(startedAt, scaledProgress, state.queue.load())
                        state.updateRunning(job) { active ->
                            if (active.stage != "transcribing") return@updateRunning active
                            state.runtime.save(
                                TranscriberRuntime(
                                    state = "running",
                                    stage = "transcribing",
                                    activeJobId = job.id,
                                    activeFile = activeFile.absolutePath,
                                    progress = scaledProgress,
                                    etaSeconds = etaSeconds,
                                    diarizationMode = diarization.serializedName,
                                ),
                            )
                            active.copy(progress = scaledProgress)
                        }
                    }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        val stdoutThread = consumeLines(process.inputStream, stdout)
        val stderrThread = consumeLines(process.errorStream, stderr)

        while (true) {
            val cancelReason = when {
                state.stopFile.exists() -> CancellationReason.Stopped
                state.pauseFile.exists() -> CancellationReason.Paused
                else -> null
            }
            if (cancelReason != null) {
                process.destroy()
                if (!process.waitFor(2, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                }
                stdoutThread.join(1_000)
                stderrThread.join(1_000)
                return ProcessResult(
                    exitCode = -1,
                    stdout = synchronized(stdout) { stdout.toString() },
                    stderr = synchronized(stderr) { stderr.toString() },
                    cancelled = true,
                    cancelReason = cancelReason,
                )
            }

            if (process.waitFor(1, TimeUnit.SECONDS)) {
                stdoutThread.join(1_000)
                stderrThread.join(1_000)
                return ProcessResult(
                    exitCode = process.exitValue(),
                    stdout = synchronized(stdout) { stdout.toString() },
                    stderr = synchronized(stderr) { stderr.toString() },
                    cancelled = false,
                    cancelReason = null,
                )
            }
        }
    }

    private fun buildNormalizedTranscript(
        diarization: DiarizationMode,
        outputBase: File,
        rawTranscript: String,
        speakerSelfName: String,
    ): NormalizedTranscript = when (diarization) {
        DiarizationMode.Stereo -> normalizeStereoTranscript(outputBase, speakerSelfName) ?: normalizeSpeakerTranscript(rawTranscript, speakerSelfName)
        DiarizationMode.TinyDiarize -> normalizeTinydiarizeTranscript(outputBase, speakerSelfName) ?: normalizeSpeakerTranscript(rawTranscript, speakerSelfName)
    }

    private fun normalizeStereoTranscript(outputBase: File, speakerSelfName: String): NormalizedTranscript? {
        val transcription = readWhisperTranscription(outputBase) ?: return null
        val pending = transcription.mapNotNull { segment ->
            val offsets = segment.offsets ?: return@mapNotNull null
            val text = cleanTranscriptFragment(segment.text)
            if (text.isEmpty()) {
                return@mapNotNull null
            }

            PendingTranscriptSpan(
                startMs = offsets.from.coerceAtLeast(0),
                endMs = offsets.to.coerceAtLeast(offsets.from),
                speaker = mapStereoSpeaker(segment.speaker, speakerSelfName),
                text = text,
            )
        }
        if (pending.isEmpty()) {
            return null
        }

        val spans = resolvePendingStereoSpeakers(pending)

        val utterances = regroupStereoSpans(spans)
        if (utterances.isEmpty()) {
            return null
        }

        return NormalizedTranscript(
            text = formatTranscriptUtterances(utterances),
            hasSpeakerLabels = utterances.isNotEmpty(),
            utterances = utterances,
        )
    }

    private fun resolvePendingStereoSpeakers(pending: List<PendingTranscriptSpan>): List<TranscriptSpan> {
        val resolved = mutableListOf<TranscriptSpan>()
        var lastSpeaker = pending.firstNotNullOfOrNull { it.speaker } ?: "Speaker A"

        for (index in pending.indices) {
            val current = pending[index]
            val speaker = current.speaker
                ?: pending.drop(index + 1).firstNotNullOfOrNull { it.speaker }
                ?: lastSpeaker
            lastSpeaker = speaker
            resolved += TranscriptSpan(
                startMs = current.startMs,
                endMs = current.endMs,
                speaker = speaker,
                text = current.text,
            )
        }

        return resolved
    }

    private fun normalizeTinydiarizeTranscript(outputBase: File, speakerSelfName: String): NormalizedTranscript? {
        val transcription = readWhisperTranscription(outputBase) ?: return null
        val utterances = mutableListOf<TranscriptUtterance>()
        var speakerIndex = 0

        for (segment in transcription) {
            val offsets = segment.offsets ?: continue
            val text = cleanTranscriptFragment(segment.text)
                .replace(" [SPEAKER_TURN]", "")
                .trim()
            if (text.isEmpty()) {
                if (segment.speakerTurnNext) {
                    speakerIndex = (speakerIndex + 1) % 2
                }
                continue
            }

            val speaker = if (speakerIndex % 2 == 0) {
                speakerSelfName
            } else {
                DEFAULT_REMOTE_SPEAKER_NAME
            }
            utterances += TranscriptUtterance(
                startMs = offsets.from.coerceAtLeast(0),
                endMs = offsets.to.coerceAtLeast(offsets.from),
                speaker = speaker,
                text = text,
            )

            if (segment.speakerTurnNext) {
                speakerIndex = (speakerIndex + 1) % 2
            }
        }

        if (utterances.isEmpty()) {
            return null
        }

        val merged = mergeAdjacentUtterances(utterances)
        return NormalizedTranscript(
            text = formatTranscriptUtterances(merged),
            hasSpeakerLabels = merged.isNotEmpty(),
            utterances = merged,
        )
    }

    private fun readWhisperTranscription(outputBase: File): List<WhisperTranscriptionSegment>? {
        val file = File("${outputBase.absolutePath}.json")
        if (!file.isFile) {
            return null
        }

        return try {
            val payload = JSON.decodeFromString<WhisperTranscriptionPayload>(file.readText())
            payload.transcription
        } catch (_: Exception) {
            null
        }
    }

    private fun buildStereoHybridTranscript(
        fullOutputBase: File,
        leftOutputBase: File,
        rightOutputBase: File,
        leftSpeechRegions: List<SpeechRegion>,
        rightSpeechRegions: List<SpeechRegion>,
        speakerSelfName: String,
    ): NormalizedTranscript? {
        val timelineTranscription = readWhisperTranscription(fullOutputBase) ?: return null
        val leftTranscription = readWhisperTranscription(leftOutputBase) ?: return null
        val rightTranscription = readWhisperTranscription(rightOutputBase) ?: return null
        val timelineSentences = buildStereoTimelineSentences(timelineTranscription)
        if (timelineSentences.isEmpty()) {
            return null
        }

        val leftWords = buildReferenceWords(leftTranscription)
        val rightWords = buildReferenceWords(rightTranscription)
        var leftCursor = 0
        var rightCursor = 0
        var previousSpeaker: String? = null
        val utterances = mutableListOf<TranscriptUtterance>()

        for (sentence in timelineSentences) {
            val leftMatch = findBestChannelWindow(leftWords, sentence.normalizedWords, leftCursor)
            val rightMatch = findBestChannelWindow(rightWords, sentence.normalizedWords, rightCursor)
            val speaker = chooseStereoSentenceSpeaker(
                sentence = sentence,
                leftMatch = leftMatch,
                rightMatch = rightMatch,
                previousSpeaker = previousSpeaker,
                leftSpeechRegions = leftSpeechRegions,
                rightSpeechRegions = rightSpeechRegions,
                speakerSelfName = speakerSelfName,
            )

            if (speaker == speakerSelfName && leftMatch.endIndex > leftCursor) {
                leftCursor = leftMatch.endIndex
            } else if (speaker == DEFAULT_REMOTE_SPEAKER_NAME && rightMatch.endIndex > rightCursor) {
                rightCursor = rightMatch.endIndex
            }

            utterances += TranscriptUtterance(
                startMs = sentence.startMs,
                endMs = sentence.endMs.coerceAtLeast(sentence.startMs),
                speaker = speaker,
                text = sentence.text,
            )
            previousSpeaker = speaker
        }

        val merged = mergeAdjacentUtterances(utterances.filter { it.text.isNotBlank() })
        if (merged.isEmpty()) {
            return null
        }

        return NormalizedTranscript(
            text = formatTranscriptUtterances(merged),
            hasSpeakerLabels = true,
            utterances = merged,
        )
    }

    private fun buildStereoTimelineSentences(
        transcription: List<WhisperTranscriptionSegment>,
    ): List<TimelineSentence> {
        val sentences = mutableListOf<TimelineSentence>()
        val text = StringBuilder()
        var startMs: Long? = null
        var endMs: Long? = null

        fun flushSentence() {
            val cleaned = cleanTranscriptFragment(text.toString())
            val words = tokenizeReferenceWords(cleaned)
            val resolvedStart = startMs
            val resolvedEnd = endMs
            if (
                cleaned.isNotEmpty() &&
                words.isNotEmpty() &&
                resolvedStart != null &&
                resolvedEnd != null
            ) {
                sentences += TimelineSentence(
                    startMs = resolvedStart.coerceAtLeast(0),
                    endMs = resolvedEnd.coerceAtLeast(resolvedStart),
                    text = cleaned,
                    normalizedWords = words,
                )
            }

            text.clear()
            startMs = null
            endMs = null
        }

        fun appendFragment(rawText: String, offsets: WhisperSegmentOffsets?) {
            if (isWhisperControlToken(rawText)) {
                return
            }

            val cleaned = cleanTranscriptFragment(rawText)
            if (cleaned.isEmpty()) {
                return
            }

            if (hasLexicalContent(cleaned) && startMs == null && offsets != null) {
                startMs = offsets.from.coerceAtLeast(0)
            }
            if (offsets != null) {
                endMs = offsets.to.coerceAtLeast(offsets.from).let { candidate ->
                    if (endMs == null) candidate else maxOf(endMs!!, candidate)
                }
            }

            text.append(rawText)
            val trimmed = rawText.trim()
            if (trimmed.isNotEmpty() && trimmed.last() in ".?!") {
                flushSentence()
            }
        }

        for (segment in transcription) {
            if (segment.tokens.isNotEmpty()) {
                for (token in segment.tokens) {
                    appendFragment(token.text, token.offsets)
                }
            } else {
                appendFragment(segment.text, segment.offsets)
            }
        }

        flushSentence()
        return sentences
    }

    private fun buildReferenceWords(
        transcription: List<WhisperTranscriptionSegment>,
    ): List<String> = tokenizeReferenceWords(
        transcription.joinToString(" ") { segment -> cleanTranscriptFragment(segment.text) },
    )

    private fun tokenizeReferenceWords(text: String): List<String> {
        val normalized = normalizeReferenceText(text)
        if (normalized.isEmpty()) {
            return emptyList()
        }

        return normalized.split(' ').filter { it.isNotBlank() }
    }

    private fun normalizeReferenceText(text: String): String =
        text
            .lowercase(Locale.ROOT)
            .replace(Regex("""\bgonna\b"""), "going to")
            .replace(Regex("""\bwanna\b"""), "want to")
            .replace("i'm", "im")
            .replace("you're", "youre")
            .replace("we're", "were")
            .replace("let's", "lets")
            .replace("mm-hmm", "mmhmm")
            .replace("boo-boo", "boo boo")
            .replace(Regex("""[^a-z0-9\s]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()

    private fun findBestChannelWindow(
        corpusWords: List<String>,
        sentenceWords: List<String>,
        cursor: Int,
    ): ChannelMatch {
        if (sentenceWords.isEmpty() || cursor >= corpusWords.size) {
            return ChannelMatch.EMPTY
        }

        val targetLength = sentenceWords.size
        val minSpan = maxOf(1, targetLength - 2)
        val maxSpan = minOf(16, targetLength + 6)
        val maxStartExclusive = minOf(corpusWords.size, cursor + STEREO_MATCH_CURSOR_LOOKAHEAD)
        var best = ChannelMatch.EMPTY

        for (start in cursor until maxStartExclusive) {
            for (span in minSpan..maxSpan) {
                val end = start + span
                if (end > corpusWords.size) {
                    break
                }

                val candidateWords = corpusWords.subList(start, end)
                val score = calculateWindowMatchScore(sentenceWords, candidateWords)
                if (score > best.score) {
                    best = ChannelMatch(
                        score = score,
                        startIndex = start,
                        endIndex = end,
                    )
                }
            }
        }

        return best
    }

    private fun calculateWindowMatchScore(
        sentenceWords: List<String>,
        candidateWords: List<String>,
    ): Double {
        if (sentenceWords.isEmpty() || candidateWords.isEmpty()) {
            return 0.0
        }

        val sentenceText = sentenceWords.joinToString(" ")
        val candidateText = candidateWords.joinToString(" ")
        val similarity = levenshteinSimilarity(sentenceText, candidateText)
        val sentenceVocabulary = sentenceWords.toSet()
        val overlap = sentenceVocabulary
            .intersect(candidateWords.toSet())
            .size
            .toDouble() / sentenceVocabulary.size.coerceAtLeast(1)

        return similarity * 0.8 + overlap * 0.2
    }

    private fun levenshteinSimilarity(left: String, right: String): Double {
        if (left == right) {
            return 1.0
        }
        if (left.isEmpty() || right.isEmpty()) {
            return 0.0
        }

        val maxLength = maxOf(left.length, right.length)
        if (maxLength == 0) {
            return 1.0
        }

        val distance = levenshteinDistance(left, right)
        return (maxLength - distance).toDouble() / maxLength.toDouble()
    }

    private fun levenshteinDistance(left: String, right: String): Int {
        if (left == right) {
            return 0
        }
        if (left.isEmpty()) {
            return right.length
        }
        if (right.isEmpty()) {
            return left.length
        }

        val previous = IntArray(right.length + 1) { it }
        val current = IntArray(right.length + 1)

        for (leftIndex in left.indices) {
            current[0] = leftIndex + 1
            for (rightIndex in right.indices) {
                val substitutionCost = if (left[leftIndex] == right[rightIndex]) 0 else 1
                current[rightIndex + 1] = minOf(
                    current[rightIndex] + 1,
                    previous[rightIndex + 1] + 1,
                    previous[rightIndex] + substitutionCost,
                )
            }
            current.copyInto(previous)
        }

        return previous[right.length]
    }

    private fun chooseStereoSentenceSpeaker(
        sentence: TimelineSentence,
        leftMatch: ChannelMatch,
        rightMatch: ChannelMatch,
        previousSpeaker: String?,
        leftSpeechRegions: List<SpeechRegion>,
        rightSpeechRegions: List<SpeechRegion>,
        speakerSelfName: String,
    ): String {
        val leftScore = leftMatch.score
        val rightScore = rightMatch.score
        val bestScore = maxOf(leftScore, rightScore)
        val scoreDiff = abs(leftScore - rightScore)

        if (bestScore >= STEREO_MATCH_STRONG_THRESHOLD && scoreDiff >= STEREO_MATCH_STRONG_DIFF) {
            return if (leftScore >= rightScore) speakerSelfName else DEFAULT_REMOTE_SPEAKER_NAME
        }
        if (scoreDiff >= STEREO_MATCH_CLEAR_DIFF) {
            return if (leftScore >= rightScore) speakerSelfName else DEFAULT_REMOTE_SPEAKER_NAME
        }
        if (isShortAcknowledgement(sentence.normalizedWords) && previousSpeaker != null) {
            return oppositeStereoSpeaker(previousSpeaker, speakerSelfName)
        }
        if (bestScore >= STEREO_MATCH_LEAN_THRESHOLD) {
            return if (leftScore >= rightScore) speakerSelfName else DEFAULT_REMOTE_SPEAKER_NAME
        }

        val leftOverlap = overlapDuration(sentence.startMs, sentence.endMs, leftSpeechRegions)
        val rightOverlap = overlapDuration(sentence.startMs, sentence.endMs, rightSpeechRegions)
        if (leftOverlap != rightOverlap) {
            return if (leftOverlap >= rightOverlap) speakerSelfName else DEFAULT_REMOTE_SPEAKER_NAME
        }

        if (leftScore > rightScore) {
            return speakerSelfName
        }
        if (rightScore > leftScore) {
            return DEFAULT_REMOTE_SPEAKER_NAME
        }
        if (previousSpeaker != null && isShortAcknowledgement(sentence.normalizedWords)) {
            return oppositeStereoSpeaker(previousSpeaker, speakerSelfName)
        }

        return speakerSelfName
    }

    private fun oppositeStereoSpeaker(currentSpeaker: String, speakerSelfName: String): String =
        if (currentSpeaker == speakerSelfName) {
            DEFAULT_REMOTE_SPEAKER_NAME
        } else {
            speakerSelfName
        }

    private fun isShortAcknowledgement(words: List<String>): Boolean =
        words.size <= 2 && words.any { it in STEREO_ACKNOWLEDGEMENT_WORDS }

    private fun overlapDuration(
        startMs: Long,
        endMs: Long,
        regions: List<SpeechRegion>,
    ): Long {
        if (endMs <= startMs) {
            return 0L
        }

        return regions.sumOf { region ->
            val overlapStart = maxOf(startMs, region.startMs)
            val overlapEnd = minOf(endMs, region.endMs)
            (overlapEnd - overlapStart).coerceAtLeast(0L)
        }
    }

    private fun hasLexicalContent(text: String): Boolean = text.any { it.isLetterOrDigit() }

    private fun normalizeChannelTranscript(
        outputBase: File,
        primarySpeaker: String,
        alternateSpeaker: String? = null,
        speechRegions: List<SpeechRegion>? = null,
    ): NormalizedTranscript? {
        val transcription = readWhisperTranscription(outputBase) ?: return null
        val segmentUtterances = buildChannelSegmentUtterances(
            transcription = transcription,
            speaker = primarySpeaker,
            speechRegions = speechRegions,
        )
        if (segmentUtterances.isNotEmpty()) {
            return NormalizedTranscript(
                text = formatTranscriptUtterances(segmentUtterances),
                hasSpeakerLabels = true,
                utterances = segmentUtterances,
            )
        }

        val spans = buildChannelTranscriptSpans(transcription, primarySpeaker, alternateSpeaker)
        if (spans.isEmpty()) {
            return null
        }

        val merged = regroupChannelSpans(spans, speechRegions)
        if (merged.isEmpty()) {
            return null
        }

        return NormalizedTranscript(
            text = formatTranscriptUtterances(merged),
            hasSpeakerLabels = merged.isNotEmpty(),
            utterances = merged,
        )
    }

    private fun buildChannelSegmentUtterances(
        transcription: List<WhisperTranscriptionSegment>,
        speaker: String,
        speechRegions: List<SpeechRegion>?,
    ): List<TranscriptUtterance> {
        val chunks = transcription.flatMap { segment ->
            val text = cleanTranscriptFragment(segment.text)
            if (text.isEmpty()) {
                return@flatMap emptyList()
            }

            val offsets = segment.offsets
            val pieces = splitTranscriptIntoChunks(text)
            if (pieces.isEmpty()) {
                emptyList()
            } else if (offsets == null || pieces.size == 1) {
                pieces.map {
                    ChannelTextChunk(
                        startMs = offsets?.from?.coerceAtLeast(0),
                        endMs = offsets?.to?.coerceAtLeast(offsets.from),
                        text = it,
                    )
                }
            } else {
                distributeChunksAcrossRange(
                    chunks = pieces,
                    startMs = offsets.from.coerceAtLeast(0),
                    endMs = offsets.to.coerceAtLeast(offsets.from),
                )
            }
        }

        if (chunks.isEmpty()) {
            return emptyList()
        }

        val regions = speechRegions.orEmpty()
            .filter { it.endMs > it.startMs }
            .sortedBy { it.startMs }
        val utterances = if (regions.isNotEmpty()) {
            assignChunksToSpeechRegions(chunks, regions, speaker)
        } else {
            chunks.mapIndexed { index, chunk ->
                val start = chunk.startMs ?: (index * 1000L)
                val end = chunk.endMs?.coerceAtLeast(start + 1L) ?: (start + estimateChunkDurationMs(chunk.text))
                TranscriptUtterance(
                    startMs = start,
                    endMs = end,
                    speaker = speaker,
                    text = chunk.text,
                )
            }
        }

        return mergeAdjacentUtterances(
            utterances
                .filter { it.text.isNotBlank() }
                .sortedWith(compareBy<TranscriptUtterance> { it.startMs }.thenBy { it.endMs }),
        )
    }

    private fun distributeChunksAcrossRange(
        chunks: List<String>,
        startMs: Long,
        endMs: Long,
    ): List<ChannelTextChunk> {
        val duration = (endMs - startMs).coerceAtLeast(chunks.size.toLong())
        val weights = chunks.map { estimateChunkWeight(it) }
        val totalWeight = weights.sum().takeIf { it > 0 } ?: chunks.size.toLong()
        var cursor = startMs

        return chunks.mapIndexed { index, text ->
            val isLast = index == chunks.lastIndex
            val chunkDuration = if (isLast) {
                endMs - cursor
            } else {
                (duration * weights[index] / totalWeight).coerceAtLeast(1L)
            }
            val chunkEnd = if (isLast) {
                endMs
            } else {
                (cursor + chunkDuration).coerceAtMost(endMs)
            }
            ChannelTextChunk(
                startMs = cursor,
                endMs = chunkEnd.coerceAtLeast(cursor + 1L),
                text = text,
            ).also {
                cursor = chunkEnd
            }
        }
    }

    private fun assignChunksToSpeechRegions(
        chunks: List<ChannelTextChunk>,
        regions: List<SpeechRegion>,
        speaker: String,
    ): List<TranscriptUtterance> {
        val utterances = mutableListOf<TranscriptUtterance>()
        var regionIndex = 0

        for ((chunkIndex, chunk) in chunks.withIndex()) {
            val region = chooseSpeechRegionForChunk(chunk, regions, regionIndex)
            if (region != null) {
                regionIndex = (regions.indexOf(region) + 1).coerceAtMost(regions.size)
            }

            val fallbackStart = chunk.startMs ?: utterances.lastOrNull()?.endMs ?: (chunkIndex * 1000L)
            val start = region?.startMs ?: fallbackStart
            val end = region?.endMs
                ?: chunk.endMs?.coerceAtLeast(start + 1L)
                ?: (start + estimateChunkDurationMs(chunk.text))

            utterances += TranscriptUtterance(
                startMs = start,
                endMs = end.coerceAtLeast(start + 1L),
                speaker = speaker,
                text = chunk.text,
            )
        }

        return utterances
    }

    private fun chooseSpeechRegionForChunk(
        chunk: ChannelTextChunk,
        regions: List<SpeechRegion>,
        startIndex: Int,
    ): SpeechRegion? {
        if (startIndex >= regions.size) {
            return null
        }

        val start = chunk.startMs
        val end = chunk.endMs
        if (start == null || end == null) {
            return regions[startIndex]
        }

        val overlapping = regions
            .drop(startIndex)
            .firstOrNull { region ->
                rangesOverlap(
                    start - SPEECH_REGION_ASSIGN_TOLERANCE_MS,
                    end + SPEECH_REGION_ASSIGN_TOLERANCE_MS,
                    region.startMs,
                    region.endMs,
                )
            }
        if (overlapping != null) {
            return overlapping
        }

        return regions[startIndex]
    }

    private fun splitTranscriptIntoChunks(text: String): List<String> {
        val cleaned = cleanTranscriptFragment(text)
        if (cleaned.isEmpty()) {
            return emptyList()
        }

        val chunks = mutableListOf<String>()
        val current = StringBuilder()
        for (index in cleaned.indices) {
            val char = cleaned[index]
            current.append(char)

            val atEnd = index == cleaned.lastIndex
            val next = cleaned.getOrNull(index + 1)
            if ((char == '.' || char == '?' || char == '!') && (atEnd || next?.isWhitespace() == true)) {
                chunks += current.toString().trim()
                current.clear()
            }
        }

        val tail = current.toString().trim()
        if (tail.isNotEmpty()) {
            chunks += tail
        }

        return chunks.ifEmpty { listOf(cleaned) }
            .flatMap { splitLongTranscriptChunk(it) }
            .filter { it.isNotBlank() }
    }

    private fun splitLongTranscriptChunk(text: String): List<String> {
        if (text.length <= 140) {
            return listOf(text)
        }

        val parts = text.split(Regex("""(?<=,)\s+"""))
        if (parts.size <= 1) {
            return listOf(text)
        }

        val chunks = mutableListOf<String>()
        val current = StringBuilder()
        for (part in parts) {
            if (current.isNotEmpty() && current.length + part.length + 1 > 140) {
                chunks += current.toString().trim()
                current.clear()
            }
            if (current.isNotEmpty()) {
                current.append(' ')
            }
            current.append(part)
        }

        val tail = current.toString().trim()
        if (tail.isNotEmpty()) {
            chunks += tail
        }
        return chunks
    }

    private fun estimateChunkWeight(text: String): Long =
        text.split(Regex("""\s+""")).count { it.isNotBlank() }.coerceAtLeast(1).toLong()

    private fun estimateChunkDurationMs(text: String): Long =
        (estimateChunkWeight(text) * 420L).coerceIn(600L, 8_000L)

    private fun rangesOverlap(
        firstStart: Long,
        firstEnd: Long,
        secondStart: Long,
        secondEnd: Long,
    ): Boolean = firstStart < secondEnd && secondStart < firstEnd

    private fun buildChannelTranscriptSpans(
        transcription: List<WhisperTranscriptionSegment>,
        primarySpeaker: String,
        alternateSpeaker: String? = null,
    ): List<TranscriptSpan> {
        val spans = mutableListOf<TranscriptSpan>()
        var speakerIndex = 0

        for (segment in transcription) {
            val speaker = if (alternateSpeaker != null && speakerIndex % 2 == 1) {
                alternateSpeaker
            } else {
                primarySpeaker
            }

            val tokenSpans = segment.tokens.mapNotNull { token ->
                val offsets = token.offsets ?: return@mapNotNull null
                val text = cleanTokenFragment(token.text)
                if (text.isEmpty()) {
                    return@mapNotNull null
                }

                TranscriptSpan(
                    startMs = offsets.from.coerceAtLeast(0),
                    endMs = offsets.to.coerceAtLeast(offsets.from),
                    speaker = speaker,
                    text = text,
                )
            }

            if (tokenSpans.isNotEmpty()) {
                spans += tokenSpans
            } else {
                val offsets = segment.offsets
                val text = cleanTokenFragment(segment.text)
                if (offsets != null && text.isNotEmpty()) {
                    spans += TranscriptSpan(
                        startMs = offsets.from.coerceAtLeast(0),
                        endMs = offsets.to.coerceAtLeast(offsets.from),
                        speaker = speaker,
                        text = text,
                    )
                }
            }

            if (alternateSpeaker != null && segment.speakerTurnNext) {
                speakerIndex = (speakerIndex + 1) % 2
            }
        }

        return spans
    }

    private fun regroupChannelSpans(
        spans: List<TranscriptSpan>,
        speechRegions: List<SpeechRegion>?,
    ): List<TranscriptUtterance> {
        if (spans.isEmpty()) {
            return emptyList()
        }
        if (speechRegions.isNullOrEmpty()) {
            return regroupStereoSpans(spans)
        }

        val assignments = spans.mapNotNull { span ->
            val regionIndex = findSpeechRegionIndex(span, speechRegions) ?: return@mapNotNull null
            regionIndex to span
        }
        if (assignments.isEmpty()) {
            return regroupStereoSpans(spans)
        }

        return assignments
            .groupBy({ it.first }, { it.second })
            .toSortedMap()
            .flatMap { (regionIndex, regionSpans) ->
                val region = speechRegions[regionIndex]
                regroupStereoSpans(regionSpans)
                    .map { utterance ->
                        val startMs = maxOf(region.startMs, utterance.startMs)
                        val endMs = minOf(region.endMs, maxOf(utterance.endMs, startMs + 1L))
                        utterance.copy(startMs = startMs, endMs = endMs)
                    }
            }
            .sortedWith(compareBy<TranscriptUtterance> { it.startMs }.thenBy { it.endMs })
    }

    private fun findSpeechRegionIndex(
        span: TranscriptSpan,
        speechRegions: List<SpeechRegion>,
    ): Int? {
        val center = (span.startMs + span.endMs) / 2
        val direct = speechRegions.indexOfFirst { region ->
            center in (region.startMs - SPEECH_REGION_ASSIGN_TOLERANCE_MS)..(region.endMs + SPEECH_REGION_ASSIGN_TOLERANCE_MS)
        }
        if (direct >= 0) {
            return direct
        }

        var bestIndex: Int? = null
        var bestOverlap = 0L
        for ((index, region) in speechRegions.withIndex()) {
            val overlap = minOf(span.endMs, region.endMs) - maxOf(span.startMs, region.startMs)
            if (overlap > bestOverlap) {
                bestOverlap = overlap
                bestIndex = index
            }
        }

        return bestIndex
    }

    private fun regroupStereoSpans(spans: List<TranscriptSpan>): List<TranscriptUtterance> {
        if (spans.isEmpty()) {
            return emptyList()
        }

        val sorted = spans.sortedWith(compareBy<TranscriptSpan> { it.startMs }.thenBy { it.endMs })
        val utterances = mutableListOf<TranscriptUtterance>()
        var currentSpeaker: String? = null
        var currentStart = 0L
        var currentEnd = 0L
        val currentText = StringBuilder()

        fun flushCurrent() {
            val speaker = currentSpeaker ?: return
            val text = currentText.toString().trim()
            if (text.isNotEmpty()) {
                utterances += TranscriptUtterance(
                    startMs = currentStart,
                    endMs = currentEnd,
                    speaker = speaker,
                    text = text,
                )
            }

            currentSpeaker = null
            currentStart = 0L
            currentEnd = 0L
            currentText.clear()
        }

        for (index in sorted.indices) {
            val span = sorted[index]
            if (currentSpeaker == null) {
                currentSpeaker = span.speaker
                currentStart = span.startMs
                currentEnd = span.endMs
            } else if (currentSpeaker != span.speaker) {
                flushCurrent()
                currentSpeaker = span.speaker
                currentStart = span.startMs
                currentEnd = span.endMs
            } else {
                currentEnd = maxOf(currentEnd, span.endMs)
            }

            appendTranscriptFragment(currentText, span.text)

            val next = sorted.getOrNull(index + 1)
            val nextGap = next?.let { it.startMs - currentEnd } ?: Long.MAX_VALUE
            val shouldFlush =
                next == null ||
                    next.speaker != currentSpeaker ||
                    nextGap > 900L ||
                    (endsSentence(currentText) && nextGap > 250L) ||
                    currentText.length >= 160

            if (shouldFlush) {
                flushCurrent()
            }
        }

        return mergeAdjacentUtterances(utterances)
    }

    private fun mergeAdjacentUtterances(utterances: List<TranscriptUtterance>): List<TranscriptUtterance> {
        if (utterances.isEmpty()) {
            return emptyList()
        }

        val merged = mutableListOf<TranscriptUtterance>()
        for (utterance in utterances.sortedWith(compareBy<TranscriptUtterance> { it.startMs }.thenBy { it.endMs })) {
            val previous = merged.lastOrNull()
            if (
                previous != null &&
                previous.speaker == utterance.speaker &&
                utterance.startMs - previous.endMs <= 350L &&
                previous.text.length + utterance.text.length < 180
            ) {
                merged[merged.lastIndex] = previous.copy(
                    endMs = maxOf(previous.endMs, utterance.endMs),
                    text = joinTranscriptText(previous.text, utterance.text),
                )
            } else {
                merged += utterance
            }
        }

        return merged
    }

    private fun formatTranscriptUtterances(utterances: List<TranscriptUtterance>): String = utterances.joinToString("\n") { utterance ->
        "[${formatTranscriptTimestamp(utterance.startMs)} --> ${formatTranscriptTimestamp(utterance.endMs)}] ${utterance.speaker}: ${utterance.text}"
    }

    private fun appendTranscriptFragment(builder: StringBuilder, fragment: String) {
        val cleaned = cleanTranscriptFragment(fragment)
        if (cleaned.isEmpty()) {
            return
        }

        if (builder.isEmpty()) {
            builder.append(cleaned)
            return
        }

        if (needsSpaceBefore(cleaned)) {
            builder.append(' ')
        }
        builder.append(cleaned)
    }

    private fun joinTranscriptText(left: String, right: String): String =
        buildString {
            append(left.trim())
            if (needsSpaceBefore(right.trim())) {
                append(' ')
            }
            append(right.trim())
        }.trim()

    private fun cleanTranscriptFragment(text: String): String =
        text
            .replace(WHISPER_CONTROL_TOKEN_PATTERN, " ")
            .replace(Regex("""\s+"""), " ")
            .trim()

    private fun cleanTokenFragment(text: String): String =
        if (isWhisperControlToken(text)) {
            ""
        } else {
            cleanTranscriptFragment(text)
        }

    private fun isWhisperControlToken(text: String): Boolean =
        WHISPER_CONTROL_TOKEN_PATTERN.matches(text.trim())

    private fun needsSpaceBefore(fragment: String): Boolean {
        if (fragment.isEmpty()) {
            return false
        }

        val first = fragment.first()
        return first !in ",.!?;:)]}%'’"
    }

    private fun endsSentence(builder: StringBuilder): Boolean {
        val text = builder.toString().trimEnd()
        if (text.isEmpty()) {
            return false
        }

        return text.last() in ".!?"
    }

    internal fun formatTranscriptTimestamp(totalMs: Long): String {
        val safeMs = totalMs.coerceAtLeast(0)
        val hours = safeMs / 3_600_000
        val minutes = (safeMs % 3_600_000) / 60_000
        val seconds = (safeMs % 60_000) / 1_000
        val millis = safeMs % 1_000
        return "%02d:%02d:%02d.%03d".format(hours, minutes, seconds, millis)
    }

    private fun applyRemoteSpeakerName(
        transcript: NormalizedTranscript,
        speakerRemoteName: String,
    ): NormalizedTranscript {
        if (speakerRemoteName == DEFAULT_REMOTE_SPEAKER_NAME) {
            return transcript
        }

        val utterances = transcript.utterances.map { utterance ->
            if (utterance.speaker == DEFAULT_REMOTE_SPEAKER_NAME) {
                utterance.copy(speaker = speakerRemoteName)
            } else {
                utterance
            }
        }
        val text = if (utterances.isNotEmpty()) {
            formatTranscriptUtterances(utterances)
        } else {
            transcript.text.replace(
                Regex("(?m)^(\\[[^]]+\\]\\s*)?${Regex.escape(DEFAULT_REMOTE_SPEAKER_NAME)}:"),
            ) { match -> "${match.groups[1]?.value.orEmpty()}$speakerRemoteName:" }
        }
        return transcript.copy(text = text, utterances = utterances)
    }

    private fun transcriptMetadataLines(
        job: TranscriptionJob,
        recording: File,
        speakerSelfName: String,
        speakerRemoteName: String,
        diarization: DiarizationMode,
        generatedAt: String,
    ): List<String> = listOf(
        "BCR Headless Transcript",
        "Recording: ${recording.name}",
        "Source: ${recording.absolutePath}",
        "Source size: ${recording.length()} bytes",
        "Generated: $generatedAt",
        "Language: ${job.language}",
        "Diarization: ${diarization.serializedName}",
        "Speakers: $speakerSelfName, $speakerRemoteName",
    )

    private fun formatTranscriptDocument(
        metadataLines: List<String>,
        transcript: NormalizedTranscript,
    ): String = buildString {
        metadataLines.forEach { appendLine(it) }
        appendLine()
        append(transcript.text.trim())
    }.trimEnd()

    internal fun formatSrt(
        utterances: List<TranscriptUtterance>,
        metadataLines: List<String> = emptyList(),
    ): String {
        val blocks = mutableListOf<String>()
        if (metadataLines.isNotEmpty()) {
            blocks += buildString {
                appendLine(1)
                appendLine("00:00:00,000 --> 00:00:00,001")
                append(metadataLines.joinToString("\n"))
            }.trimEnd()
        }
        blocks += utterances.mapIndexed { index, utterance ->
            buildString {
                appendLine(index + if (metadataLines.isEmpty()) 1 else 2)
                append(formatSubtitleTimestamp(utterance.startMs, ','))
                append(" --> ")
                appendLine(formatSubtitleTimestamp(utterance.endMs, ','))
                appendLine("${utterance.speaker}: ${utterance.text}")
            }.trimEnd()
        }
        return blocks.joinToString("\n\n", postfix = if (blocks.isEmpty()) "" else "\n")
    }

    internal fun formatVtt(
        utterances: List<TranscriptUtterance>,
        metadataLines: List<String> = emptyList(),
    ): String = buildString {
        appendLine("WEBVTT")
        appendLine()
        if (metadataLines.isNotEmpty()) {
            appendLine("NOTE")
            metadataLines.forEach { appendLine(it) }
            appendLine()
        }
        utterances.forEach { utterance ->
            append(formatSubtitleTimestamp(utterance.startMs, '.'))
            append(" --> ")
            appendLine(formatSubtitleTimestamp(utterance.endMs, '.'))
            appendLine("${utterance.speaker}: ${utterance.text}")
            appendLine()
        }
    }

    internal fun formatJsonTranscript(
        sourceName: String,
        sourceFile: String,
        sourceSizeBytes: Long,
        generatedAt: String,
        language: String,
        diarizationMode: String,
        speakerSelfName: String,
        speakerRemoteName: String,
        utterances: List<TranscriptUtterance>,
        transcriptText: String,
    ): String = JSON.encodeToString(
        TranscriptExport(
            sourceName = sourceName,
            sourceFile = sourceFile,
            sourceSizeBytes = sourceSizeBytes,
            generatedAt = generatedAt,
            language = language,
            diarizationMode = diarizationMode,
            speakerSelfName = speakerSelfName,
            speakerRemoteName = speakerRemoteName,
            utterances = utterances,
            text = transcriptText,
        ),
    ) + "\n"

    private fun formatSubtitleTimestamp(totalMs: Long, separator: Char): String =
        formatTranscriptTimestamp(totalMs).replace('.', separator)

    private fun stageTranscript(
        transcript: File,
        format: TranscriptFormat,
        job: TranscriptionJob,
        recording: File,
        normalized: NormalizedTranscript,
        speakerSelfName: String,
        speakerRemoteName: String,
        diarization: DiarizationMode,
        commit: (File) -> Unit,
    ) {
        val parent = transcript.parentFile ?: throw IOException("Transcript path has no parent directory")
        parent.mkdirs()
        val temporary = File(parent, ".${transcript.name}.${UUID.randomUUID()}.tmp")
        val generatedAt = Instant.now().toString()
        val metadataLines = transcriptMetadataLines(
            job = job,
            recording = recording,
            speakerSelfName = speakerSelfName,
            speakerRemoteName = speakerRemoteName,
            diarization = diarization,
            generatedAt = generatedAt,
        )
        try {
            when (format) {
                TranscriptFormat.Txt -> temporary.writeText(
                    formatTranscriptDocument(
                        metadataLines,
                        normalized,
                    ) + "\n",
                )
                TranscriptFormat.Docx -> writeDocx(
                    temporary,
                    formatTranscriptDocument(
                        metadataLines,
                        normalized,
                    ),
                )
                TranscriptFormat.Srt -> temporary.writeText(formatSrt(normalized.utterances, metadataLines))
                TranscriptFormat.Vtt -> temporary.writeText(formatVtt(normalized.utterances, metadataLines))
                TranscriptFormat.Json -> temporary.writeText(
                    formatJsonTranscript(
                        sourceName = recording.name,
                        sourceFile = recording.absolutePath,
                        sourceSizeBytes = recording.length(),
                        generatedAt = generatedAt,
                        language = job.language,
                        diarizationMode = diarization.serializedName,
                        speakerSelfName = speakerSelfName,
                        speakerRemoteName = speakerRemoteName,
                        utterances = normalized.utterances,
                        transcriptText = normalized.text,
                    ),
                )
            }

            commit(temporary)
        } finally {
            temporary.delete()
        }
    }

    internal fun replaceFileAtomically(source: File, target: File) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }

    private fun mapStereoSpeaker(rawSpeaker: String?, speakerSelfName: String): String? {
        val normalized = rawSpeaker
            ?.trim()
            ?.lowercase(Locale.ROOT)
            ?.replace(" ", "")
            ?: return null

        return when (normalized) {
            "0", "a", "speakera" -> speakerSelfName
            "1", "b", "speakerb" -> DEFAULT_REMOTE_SPEAKER_NAME
            else -> null
        }
    }

    private fun normalizeSpeakerTranscript(raw: String, speakerSelfName: String): NormalizedTranscript {
        val speakerMap = linkedMapOf<String, String>()
        var nextSpeaker = 0
        var sawSpeaker = false
        val lines = mutableListOf<String>()
        val existingSpeaker = Regex("""^\s*(?:\[[^\]]+\]\s*)?Speaker\s+[A-Z]\s*:""")
        val speakerMarker = Regex(
            """(?i)(?:\[|\()?speaker[\s_-]*(\d+|[a-z])(?:\]|\))?\s*[:\-]*""",
        )
        val timestamp = Regex("""^(\s*\[[^\]]+\]\s*)""")

        fun labelFor(rawId: String): String {
            val key = rawId.lowercase(Locale.ROOT)
            if (key.length == 1 && key[0] in 'a'..'z') {
                return when (key) {
                    "a" -> speakerSelfName
                    "b" -> DEFAULT_REMOTE_SPEAKER_NAME
                    else -> "Speaker ${key.uppercase(Locale.ROOT)}"
                }
            }
            return speakerMap.getOrPut(key) {
                val label = when (nextSpeaker) {
                    0 -> speakerSelfName
                    1 -> DEFAULT_REMOTE_SPEAKER_NAME
                    else -> "Speaker ${('A'.code + nextSpeaker).toChar()}"
                }
                nextSpeaker += 1
                label
            }
        }

        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                continue
            }
            if (
                trimmed.startsWith("whisper_", ignoreCase = true) ||
                trimmed.startsWith("main:", ignoreCase = true) ||
                trimmed.startsWith("system_info", ignoreCase = true)
            ) {
                continue
            }

            if (existingSpeaker.containsMatchIn(trimmed)) {
                sawSpeaker = true
                lines += trimmed
                continue
            }

            val marker = speakerMarker.find(trimmed)
            if (marker == null) {
                lines += trimmed
                continue
            }

            sawSpeaker = true
            val label = labelFor(marker.groupValues[1])
            val withoutMarker = trimmed.replaceRange(marker.range, "").trim()
            val timestampMatch = timestamp.find(withoutMarker)

            if (timestampMatch != null) {
                val prefix = timestampMatch.groupValues[1]
                val body = withoutMarker.removePrefix(prefix).trim()
                lines += "$prefix$label: $body"
            } else {
                lines += "$label: $withoutMarker"
            }
        }

        return NormalizedTranscript(lines.joinToString("\n"), sawSpeaker)
    }

    private fun scaleProgress(
        progress: Int,
        base: Int,
        span: Int,
    ): Int = (base + (progress.coerceIn(0, 100) * span / 100.0).roundToInt()).coerceIn(0, 100)

    private fun parseProgress(line: String): Int? {
        val patterns = listOf(
            Regex("""(?i)progress\s*=\s*(\d{1,3})%"""),
            Regex("""\[\s*(\d{1,3})%\s*]"""),
            Regex("""(?i)\b(\d{1,3})%\s+done\b"""),
        )

        for (pattern in patterns) {
            val value = pattern.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (value != null) {
                return value.coerceIn(0, 100)
            }
        }

        return null
    }

    private fun estimateEtaSeconds(startedAt: Instant, progress: Int, queue: TranscriptionQueue): Long? {
        if (progress <= 0) {
            return null
        }

        val elapsed = Instant.now().epochSecond - startedAt.epochSecond
        if (elapsed <= 0) {
            return null
        }

        val activeTotal = elapsed * 100.0 / progress
        val activeRemaining = (activeTotal - elapsed).coerceAtLeast(0.0)
        val queuedRemaining = queue.jobs.count { it.status == JobStatus.Queued.serializedName }

        return (activeRemaining + activeTotal * queuedRemaining).roundToInt().toLong()
    }

    private fun dependencyStatus(
        whisperPath: File,
        modelPath: File,
        tinydiarizeModelPath: File,
    ): TranscriberDependencies {
        val cliReady = validInstalledCli(whisperPath)
        val modelReady = validInstalledModel(modelPath)
        val monoReady = validInstalledModel(tinydiarizeModelPath)
        return TranscriberDependencies(
            whisperPath = whisperPath.absolutePath,
            whisperExists = whisperPath.isFile,
            whisperExecutable = cliReady,
            modelPath = modelPath.absolutePath,
            modelExists = modelReady,
            tinydiarizeModelPath = tinydiarizeModelPath.absolutePath,
            tinydiarizeModelExists = monoReady,
            readyForStereo = cliReady && modelReady,
            readyForMonoDiarization = cliReady && monoReady,
        )
    }

    private val unsafeStemCharacters = Regex("""[\\/:*?"<>|]""")
    private val reservedSuffix = Regex("(?i)_bcr_[0-9a-f]{32}$")

    private fun stem(recording: File) =
        recording.nameWithoutExtension.replace(unsafeStemCharacters, "_").ifBlank { "recording" }

    internal fun transcriptPath(transcriptDir: File, recording: File, format: TranscriptFormat): File =
        File(transcriptDir, "${stem(recording)}.${format.extension}")

    private fun taggedPath(dir: File, source: File, format: TranscriptFormat): File {
        val id = UUID.nameUUIDFromBytes(source.absolutePath.toByteArray()).toString().replace("-", "")
        return File(dir, "${stem(source)}_bcr_$id.${format.extension}")
    }

    // Index all source names before filtering or paging. A prior queue reservation is
    // evidence of ownership, but an ambiguous legacy file alone is not.
    private class TranscriptTargets(val dir: File, files: List<File>, queue: TranscriptionQueue) {
        private val ambiguous = mutableSetOf<String>()
        private val reservations = mutableMapOf<String, MutableSet<String>>()

        init {
            val first = mutableMapOf<String, String>()
            fun register(file: File) {
                val key = stem(file).lowercase(Locale.ROOT)
                val prior = first.putIfAbsent(key, file.absolutePath)
                if (prior != null && prior != file.absolutePath) ambiguous += key
            }
            files.forEach(::register)
            for (job in queue.jobs) {
                val target = File(job.transcriptPath)
                if (target.parentFile != dir.absoluteFile) continue
                register(File(job.recordingPath))
                reservations.getOrPut(target.name.lowercase(Locale.ROOT)) { mutableSetOf() }.add(job.recordingPath)
            }
        }

        fun path(file: File, format: TranscriptFormat): File {
            val legacy = transcriptPath(dir, file, format)
            val owners = reservations[legacy.name.lowercase(Locale.ROOT)]
            val tagged = taggedPath(dir, file, format)
            return when {
                reservedSuffix.containsMatchIn(legacy.nameWithoutExtension) -> tagged
                owners != null -> if (owners.singleOrNull() == file.absolutePath) legacy else tagged
                legacy.nameWithoutExtension.lowercase(Locale.ROOT) in ambiguous -> tagged
                tagged.name.lowercase(Locale.ROOT) in reservations || tagged.isFile -> tagged
                else -> legacy
            }
        }
    }

    private fun TranscriptionQueue.repairCollisions(): TranscriptionQueue {
        val shared = jobs.groupBy { it.transcriptPath.lowercase(Locale.ROOT) }
            .filterValues { group -> group.any { it.recordingPath != group.first().recordingPath } }.keys
        if (shared.isEmpty()) return this
        return copy(jobs = jobs.map { job ->
            if (job.status != "queued" || job.transcriptPath.lowercase(Locale.ROOT) !in shared) return@map job
            val parent = File(job.transcriptPath).absoluteFile.parentFile ?: return@map job
            val unique = taggedPath(parent, File(job.recordingPath), TranscriptFormat.from(job.format))
            job.copy(transcriptPath = unique.absolutePath)
        })
    }

    private fun inspectAudioChannels(file: File): Int? {
        return readWaveMetadata(file)?.channelCount ?: inspectExtractorAudioTrack(file)?.channelCount
    }

    private fun prepareRecordingForWhisper(recording: File, workDir: File): PreparedRecording {
        val waveMetadata = readWaveMetadata(recording)
        if (waveMetadata != null && waveMetadata.audioFormat == 1 && waveMetadata.bitsPerSample == 16) {
            return PreparedRecording(
                file = recording,
                audioChannels = waveMetadata.channelCount,
            )
        }

        val normalized = File(workDir, "${recording.nameWithoutExtension}.whisper.wav")
        normalizeRecordingToWave(recording, normalized)
        val normalizedMetadata = readWaveMetadata(normalized)
            ?: throw IOException("Unable to inspect normalized audio: ${recording.name}")
        return PreparedRecording(
            file = normalized,
            audioChannels = normalizedMetadata.channelCount,
        )
    }

    private fun normalizeRecordingToWave(recording: File, destination: File) {
        destination.parentFile?.mkdirs()
        if (destination.exists()) {
            destination.delete()
        }

        val extractor = MediaExtractor()
        var codec: MediaCodec? = null

        try {
            extractor.setDataSource(recording.absolutePath)
            val track = findAudioTrack(extractor)
                ?: throw IOException("Unsupported audio file for transcription: ${recording.name}")
            extractor.selectTrack(track.index)

            codec = MediaCodec.createDecoderByType(track.mimeType)
            codec.configure(extractor.getTrackFormat(track.index), null, null, 0)
            codec.start()

            var channelCount = track.channelCount?.coerceAtLeast(1) ?: 1
            var sampleRate = track.sampleRate?.coerceAtLeast(1) ?: HeadlessRecorderSession.DEFAULT_SAMPLE_RATE.toInt()
            var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT
            var bytesWritten = 0L
            var inputEnded = false
            var outputEnded = false
            val bufferInfo = MediaCodec.BufferInfo()

            BufferedOutputStream(destination.outputStream()).use { output ->
                output.write(ByteArray(44))

                while (!outputEnded) {
                    if (!inputEnded) {
                        val inputIndex = codec.dequeueInputBuffer(10_000)
                        if (inputIndex >= 0) {
                            val inputBuffer = codec.getInputBuffer(inputIndex)
                                ?: throw IOException("Decoder input buffer unavailable")
                            inputBuffer.clear()
                            val sampleSize = extractor.readSampleData(inputBuffer, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(
                                    inputIndex,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                )
                                inputEnded = true
                            } else {
                                codec.queueInputBuffer(
                                    inputIndex,
                                    0,
                                    sampleSize,
                                    extractor.sampleTime.coerceAtLeast(0L),
                                    0,
                                )
                                extractor.advance()
                            }
                        }
                    }

                    when (val outputIndex = codec.dequeueOutputBuffer(bufferInfo, 10_000)) {
                        MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                        MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val outputFormat = codec.outputFormat
                            if (outputFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                                channelCount = outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                            }
                            if (outputFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                                sampleRate = outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(1)
                            }
                            if (outputFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                                pcmEncoding = outputFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
                            }
                        }
                        else -> if (outputIndex >= 0) {
                            val outputBuffer = codec.getOutputBuffer(outputIndex)
                                ?: throw IOException("Decoder output buffer unavailable")
                            if (bufferInfo.size > 0) {
                                outputBuffer.position(bufferInfo.offset)
                                outputBuffer.limit(bufferInfo.offset + bufferInfo.size)
                                bytesWritten += writeDecodedPcm(
                                    outputBuffer = outputBuffer,
                                    pcmEncoding = pcmEncoding,
                                    output = output,
                                )
                            }
                            codec.releaseOutputBuffer(outputIndex, false)
                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                outputEnded = true
                            }
                        }
                    }
                }
            }

            RandomAccessFile(destination, "rw").use { output ->
                output.seek(0)
                output.write(buildWaveHeaderBytes(sampleRate, channelCount, 16, bytesWritten))
            }
        } catch (e: Exception) {
            destination.delete()
            throw IOException(
                "Unable to prepare ${recording.name} for transcription: " +
                    (e.localizedMessage ?: e.javaClass.simpleName),
                e,
            )
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun inspectExtractorAudioTrack(file: File): AudioTrackInfo? {
        if (!file.isFile) {
            return null
        }

        val extractor = runCatching { MediaExtractor() }.getOrNull() ?: return null
        return try {
            extractor.setDataSource(file.absolutePath)
            findAudioTrack(extractor)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun findAudioTrack(extractor: MediaExtractor): AudioTrackInfo? {
        for (index in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(index)
            val mimeType = format.getString(MediaFormat.KEY_MIME) ?: continue
            if (!mimeType.startsWith("audio/")) {
                continue
            }

            return AudioTrackInfo(
                index = index,
                mimeType = mimeType,
                channelCount = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                    format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                } else {
                    null
                },
                sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                    format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                } else {
                    null
                },
            )
        }

        return null
    }

    private fun writeDecodedPcm(
        outputBuffer: ByteBuffer,
        pcmEncoding: Int,
        output: OutputStream,
    ): Long {
        return when (pcmEncoding) {
            0, AudioFormat.ENCODING_PCM_16BIT -> {
                val bytes = ByteArray(outputBuffer.remaining())
                outputBuffer.get(bytes)
                output.write(bytes)
                bytes.size.toLong()
            }
            AudioFormat.ENCODING_PCM_8BIT -> {
                val input = ByteArray(outputBuffer.remaining())
                outputBuffer.get(input)
                val converted = ByteArray(input.size * 2)
                var outputOffset = 0
                for (sample in input) {
                    val centered = ((sample.toInt() and 0xff) - 128) shl 8
                    converted[outputOffset++] = (centered and 0xff).toByte()
                    converted[outputOffset++] = ((centered ushr 8) and 0xff).toByte()
                }
                output.write(converted, 0, outputOffset)
                outputOffset.toLong()
            }
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val converted = ByteArray((outputBuffer.remaining() / 4) * 2)
                val floatBuffer = outputBuffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
                var outputOffset = 0
                while (floatBuffer.remaining() >= 4) {
                    val sample = floatBuffer.float.coerceIn(-1f, 1f)
                    val pcm16 = (sample * 32767f).roundToInt().coerceIn(-32768, 32767)
                    converted[outputOffset++] = (pcm16 and 0xff).toByte()
                    converted[outputOffset++] = ((pcm16 ushr 8) and 0xff).toByte()
                }
                output.write(converted, 0, outputOffset)
                outputOffset.toLong()
            }
            else -> throw IOException("Unsupported decoder PCM encoding: $pcmEncoding")
        }
    }

    private fun detectMonoSpeechRegions(recording: File): List<SpeechRegion>? {
        val metadata = readWaveMetadata(recording) ?: return null
        if (
            metadata.audioFormat != 1 ||
            metadata.channelCount != 1 ||
            metadata.bitsPerSample != 16 ||
            metadata.blockAlign <= 0 ||
            metadata.sampleRate <= 0
        ) {
            return null
        }

        val totalSamples = metadata.dataSize / metadata.blockAlign
        if (totalSamples <= 0) {
            return emptyList()
        }

        val samplesPerWindow = maxOf(1, metadata.sampleRate * SPEECH_WINDOW_MS / 1000)
        val frames = mutableListOf<SpeechFrame>()

        RandomAccessFile(recording, "r").use { input ->
            input.seek(metadata.dataOffset)
            val buffer = ByteArray(samplesPerWindow * metadata.blockAlign)
            var samplesRead = 0L

            while (samplesRead < totalSamples) {
                val samplesToRead = minOf(samplesPerWindow.toLong(), totalSamples - samplesRead).toInt()
                val bytesToRead = samplesToRead * metadata.blockAlign
                input.readFully(buffer, 0, bytesToRead)

                var sumAbs = 0.0
                var offset = 0
                repeat(samplesToRead) {
                    val sample = readSigned16LittleEndian(buffer, offset)
                    sumAbs += abs(sample).coerceAtMost(32767) / 32768.0
                    offset += metadata.blockAlign
                }

                val startMs = samplesRead * 1000L / metadata.sampleRate
                val endMs = (samplesRead + samplesToRead) * 1000L / metadata.sampleRate
                frames += SpeechFrame(
                    startMs = startMs,
                    endMs = endMs,
                    energy = sumAbs / samplesToRead,
                )
                samplesRead += samplesToRead
            }
        }

        if (frames.isEmpty()) {
            return emptyList()
        }

        val sortedEnergies = frames.map { it.energy }.sorted()
        val noiseFloor = percentile(sortedEnergies, 0.20)
        val highEnergy = percentile(sortedEnergies, 0.95)
        if (highEnergy < 0.0015) {
            return emptyList()
        }
        val threshold = maxOf(0.0025, noiseFloor * 3.5, highEnergy * 0.08)
        val durationMs = totalSamples * 1000L / metadata.sampleRate
        val regions = mutableListOf<SpeechRegion>()
        var currentStart: Long? = null
        var lastActiveEnd = 0L

        fun addRegion(startMs: Long, endMs: Long) {
            val start = startMs.coerceAtLeast(0)
            val end = minOf(durationMs, endMs.coerceAtLeast(start))
            if (end - start < SPEECH_MIN_REGION_MS) {
                return
            }

            val previous = regions.lastOrNull()
            if (previous != null && previous.endMs >= start) {
                regions[regions.lastIndex] = previous.copy(endMs = maxOf(previous.endMs, end))
            } else {
                regions += SpeechRegion(startMs = start, endMs = end)
            }
        }

        for (frame in frames) {
            if (frame.energy < threshold) {
                continue
            }

            val paddedStart = (frame.startMs - SPEECH_PAD_START_MS).coerceAtLeast(0)
            val activeStart = currentStart
            if (activeStart == null) {
                currentStart = paddedStart
            } else if (frame.startMs - lastActiveEnd > SPEECH_MAX_SILENCE_GAP_MS) {
                addRegion(activeStart, lastActiveEnd + SPEECH_PAD_END_MS)
                currentStart = paddedStart
            }
            lastActiveEnd = frame.endMs
        }

        currentStart?.let { addRegion(it, lastActiveEnd + SPEECH_PAD_END_MS) }
        return regions
    }

    private fun splitStereoWave(recording: File, workDir: File): StereoSplitFiles? {
        if (recording.extension.lowercase(Locale.ROOT) != "wav") {
            return null
        }

        val metadata = readWaveMetadata(recording) ?: return null
        if (
            metadata.audioFormat != 1 ||
            metadata.channelCount != 2 ||
            metadata.bitsPerSample <= 0 ||
            metadata.bitsPerSample % 8 != 0
        ) {
            return null
        }

        val bytesPerSample = metadata.bitsPerSample / 8
        val expectedBlockAlign = metadata.channelCount * bytesPerSample
        if (metadata.blockAlign != expectedBlockAlign || metadata.blockAlign <= 0) {
            return null
        }

        val frameCount = metadata.dataSize / metadata.blockAlign
        if (frameCount <= 0) {
            return null
        }

        val left = File(workDir, "${recording.nameWithoutExtension}-left.wav")
        val right = File(workDir, "${recording.nameWithoutExtension}-right.wav")
        val monoDataSize = frameCount * bytesPerSample.toLong()

        RandomAccessFile(recording, "r").use { input ->
            input.seek(metadata.dataOffset)
            BufferedOutputStream(left.outputStream()).use { leftOut ->
                BufferedOutputStream(right.outputStream()).use { rightOut ->
                    writeWaveHeader(
                        output = leftOut,
                        sampleRate = metadata.sampleRate,
                        channelCount = 1,
                        bitsPerSample = metadata.bitsPerSample,
                        dataSize = monoDataSize,
                    )
                    writeWaveHeader(
                        output = rightOut,
                        sampleRate = metadata.sampleRate,
                        channelCount = 1,
                        bitsPerSample = metadata.bitsPerSample,
                        dataSize = monoDataSize,
                    )

                    val framesPerChunk = 2048
                    val buffer = ByteArray(metadata.blockAlign * framesPerChunk)
                    var framesRemaining = frameCount

                    while (framesRemaining > 0) {
                        val framesToRead = minOf(framesPerChunk.toLong(), framesRemaining).toInt()
                        val bytesToRead = framesToRead * metadata.blockAlign
                        input.readFully(buffer, 0, bytesToRead)

                        var offset = 0
                        repeat(framesToRead) {
                            leftOut.write(buffer, offset, bytesPerSample)
                            rightOut.write(buffer, offset + bytesPerSample, bytesPerSample)
                            offset += metadata.blockAlign
                        }

                        framesRemaining -= framesToRead
                    }
                }
            }
        }

        return StereoSplitFiles(left = left, right = right)
    }

    private fun readWaveMetadata(file: File): WaveMetadata? {
        if (!file.isFile || file.length() < 44) {
            return null
        }

        return try {
            RandomAccessFile(file, "r").use { input ->
                val header = ByteArray(12)
                input.readFully(header)
                val riff = String(header, 0, 4, Charsets.US_ASCII)
                val wave = String(header, 8, 4, Charsets.US_ASCII)
                if (riff != "RIFF" || wave != "WAVE") {
                    return null
                }

                var audioFormat: Int? = null
                var channelCount: Int? = null
                var sampleRate: Int? = null
                var blockAlign: Int? = null
                var bitsPerSample: Int? = null
                var dataOffset: Long? = null
                var dataSize: Long? = null

                while (input.filePointer + 8 <= input.length()) {
                    val chunkId = ByteArray(4).also(input::readFully).toString(Charsets.US_ASCII)
                    val chunkSize = readLittleEndianInt(input).toLong() and 0xffffffffL
                    val chunkDataOffset = input.filePointer

                    when (chunkId) {
                        "fmt " -> {
                            if (chunkSize < 16) {
                                return null
                            }

                            audioFormat = readLittleEndianShort(input)
                            channelCount = readLittleEndianShort(input)
                            sampleRate = readLittleEndianInt(input)
                            readLittleEndianInt(input) // byte rate
                            blockAlign = readLittleEndianShort(input)
                            bitsPerSample = readLittleEndianShort(input)
                        }
                        "data" -> {
                            dataOffset = chunkDataOffset
                            dataSize = chunkSize
                        }
                    }

                    input.seek(chunkDataOffset + chunkSize + (chunkSize and 1L))
                }

                val resolvedAudioFormat = audioFormat ?: return null
                val resolvedChannelCount = channelCount ?: return null
                val resolvedSampleRate = sampleRate ?: return null
                val resolvedBlockAlign = blockAlign ?: return null
                val resolvedBitsPerSample = bitsPerSample ?: return null
                val resolvedDataOffset = dataOffset ?: return null
                val resolvedDataSize = dataSize ?: return null

                WaveMetadata(
                    audioFormat = resolvedAudioFormat,
                    channelCount = resolvedChannelCount,
                    sampleRate = resolvedSampleRate,
                    blockAlign = resolvedBlockAlign,
                    bitsPerSample = resolvedBitsPerSample,
                    dataOffset = resolvedDataOffset,
                    dataSize = resolvedDataSize,
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun writeWaveHeader(
        output: OutputStream,
        sampleRate: Int,
        channelCount: Int,
        bitsPerSample: Int,
        dataSize: Long,
    ) {
        output.write(buildWaveHeaderBytes(sampleRate, channelCount, bitsPerSample, dataSize))
    }

    private fun buildWaveHeaderBytes(
        sampleRate: Int,
        channelCount: Int,
        bitsPerSample: Int,
        dataSize: Long,
    ): ByteArray {
        val bytesPerSample = bitsPerSample / 8
        val blockAlign = channelCount * bytesPerSample
        val byteRate = sampleRate * blockAlign
        val chunkSize = if (dataSize >= Int.MAX_VALUE) 0 else dataSize.toInt() + 36
        val resolvedDataSize = if (dataSize >= Int.MAX_VALUE) 0 else dataSize.toInt()

        return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(chunkSize)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1)
            putShort(channelCount.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort(blockAlign.toShort())
            putShort(bitsPerSample.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(resolvedDataSize)
            flip()
        }.array()
    }

    private fun readLittleEndianShort(input: RandomAccessFile): Int =
        java.lang.Short.toUnsignedInt(java.lang.Short.reverseBytes(input.readShort()))

    private fun readLittleEndianInt(input: RandomAccessFile): Int =
        Integer.reverseBytes(input.readInt())

    private fun readSigned16LittleEndian(buffer: ByteArray, offset: Int): Int {
        val low = buffer[offset].toInt() and 0xff
        val high = buffer[offset + 1].toInt()
        return ((high shl 8) or low).toShort().toInt()
    }

    private fun percentile(sortedValues: List<Double>, percentile: Double): Double {
        if (sortedValues.isEmpty()) {
            return 0.0
        }

        val index = ((sortedValues.size - 1) * percentile)
            .roundToInt()
            .coerceIn(0, sortedValues.lastIndex)
        return sortedValues[index]
    }

    private fun writeDocx(file: File, transcript: String) {
        file.parentFile?.mkdirs()

        ZipOutputStream(file.outputStream()).use { zip ->
            zip.writestr("[Content_Types].xml", CONTENT_TYPES_XML)
            zip.writestr("_rels/.rels", RELS_XML)
            zip.writestr("word/_rels/document.xml.rels", DOCUMENT_RELS_XML)
            zip.writestr("word/document.xml", buildDocumentXml(transcript))
        }
    }

    private fun ZipOutputStream.writestr(name: String, value: String) {
        putNextEntry(ZipEntry(name))
        write(value.toByteArray(Charsets.UTF_8))
        closeEntry()
    }

    private fun buildDocumentXml(transcript: String): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        append(
            """<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>""",
        )

        for (line in transcript.lineSequence()) {
            append("<w:p><w:r><w:t xml:space=\"preserve\">")
            append(xmlEscape(line))
            append("</w:t></w:r></w:p>")
        }

        append("<w:sectPr><w:pgSz w:w=\"12240\" w:h=\"15840\"/><w:pgMar w:top=\"1440\" w:right=\"1440\" w:bottom=\"1440\" w:left=\"1440\"/></w:sectPr>")
        append("</w:body></w:document>")
    }

    private fun xmlEscape(value: String): String = buildString {
        for (c in value) {
            when (c) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(c)
            }
        }
    }

    private fun parseBoolean(value: String?, default: Boolean): Boolean = when (value?.lowercase(Locale.ROOT)) {
        null, "" -> default
        "1", "true", "yes", "on" -> true
        "0", "false", "no", "off" -> false
        else -> default
    }

    private fun normalizeSpeakerName(
        value: String?,
        fallback: String = DEFAULT_SELF_SPEAKER_NAME,
    ): String =
        value
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: fallback

    private val AUDIO_EXTENSIONS = setOf("wav", "m4a", "ogg", "opus", "aac")
    private val ACTIVE_STATUSES = setOf(JobStatus.Queued.serializedName, JobStatus.Running.serializedName)
    private val WHISPER_CONTROL_TOKEN_PATTERN =
        Regex("""(?i)<\|[^|]+?\|>|\[_[A-Z0-9]+(?:_[A-Z0-9]+)*_?\]|\[SPEAKER[ _]TURN\]""")
    private const val DEFAULT_SELF_SPEAKER_NAME = "Speaker A"
    private const val DEFAULT_REMOTE_SPEAKER_NAME = "Speaker B"
    private const val STEREO_MATCH_CURSOR_LOOKAHEAD = 10
    private const val STEREO_MATCH_STRONG_THRESHOLD = 0.90
    private const val STEREO_MATCH_STRONG_DIFF = 0.05
    private const val STEREO_MATCH_CLEAR_DIFF = 0.12
    private const val STEREO_MATCH_LEAN_THRESHOLD = 0.72
    private const val SPEECH_REGION_ASSIGN_TOLERANCE_MS = 400L
    private const val SPEECH_WINDOW_MS = 50
    private const val SPEECH_PAD_START_MS = 160L
    private const val SPEECH_PAD_END_MS = 220L
    private const val SPEECH_MAX_SILENCE_GAP_MS = 360L
    private const val SPEECH_MIN_REGION_MS = 220L
    private val STEREO_ACKNOWLEDGEMENT_WORDS = setOf(
        "mmhmm",
        "mhm",
        "uhhuh",
        "yeah",
        "yep",
        "okay",
        "ok",
        "bye",
        "hello",
        "hi",
        "yes",
        "no",
    )

    private const val CONTENT_TYPES_XML =
        """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>"""
    private const val RELS_XML =
        """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>"""
    private const val DOCUMENT_RELS_XML =
        """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"/>"""
}

private fun writeStateFileAtomically(file: File, contents: String) {
    file.parentFile?.mkdirs()
    val temporary = File(file.parentFile, ".${file.name}.${UUID.randomUUID()}.tmp")
    try {
        temporary.writeText(contents)
        HeadlessTranscriber.replaceFileAtomically(temporary, file)
    } finally {
        temporary.delete()
    }
}

// FileChannel.lock serializes processes, but overlapping locks in one JVM throw instead.
private val queueMonitor = Any()

private fun <T> withStateFileLock(file: File, action: () -> T): T = synchronized(queueMonitor) {
    val lockFile = File(file.parentFile, ".${file.name}.lock")
    lockFile.parentFile?.mkdirs()
    RandomAccessFile(lockFile, "rw").use { lock ->
        lock.channel.lock().use { action() }
    }
}

internal class TranscriberState(val moduleDir: File) {
    val stateDir = File(moduleDir, ".state")
    val queueFile = File(stateDir, "transcriber-queue.json")
    val pauseFile = File(stateDir, "transcriber.pause")
    val stopFile = File(stateDir, "transcriber.stop")
    val workDir = File(stateDir, "transcriber-work")
    val queue = TranscriptionQueueStore(queueFile)
    val runtime = TranscriberRuntimeStore(File(stateDir, "transcriber-runtime.json"))
    private val workerLock = File(stateDir, "transcriber-worker.lock")
    private val operationLock = File(stateDir, "transcriber-operation.lock")

    // Probes and worker startup take the queue lock first, so probes never see one another.
    fun workerRunningLocked(): Boolean {
        val probe = tryLock(workerLock) ?: return true
        probe.close()
        return false
    }

    fun withWorkerOwnership(
        start: (TranscriptionQueue) -> TranscriptionQueue = { it },
        action: () -> Unit,
    ): Boolean {
        var worker: AutoCloseable? = null
        var operation: AutoCloseable? = null
        try {
            queue.update { current ->
                worker = tryLock(workerLock) ?: return@update current
                operation = tryLock(operationLock) ?: throw IOException("Transcriber components are busy")
                start(current)
            }
            if (worker == null) return false
            action()
            return true
        } finally {
            try {
                operation?.close()
            } finally {
                worker?.close()
            }
        }
    }

    // Called only with the queue locked and either no worker or a newly acquired lease.
    fun recoverLocked(current: TranscriptionQueue): TranscriptionQueue {
        val stopped = stopFile.exists()
        val paused = pauseFile.exists()
        val recovered = current.interruptRunning(stopped)
        val cached = runtime.load()
        if (paused || stopped || recovered != current ||
            cached.state in setOf("running", "resuming", "stopping", "paused", "stopped")
        ) {
            val state = when {
                stopped -> "stopped"
                paused -> "paused"
                else -> "idle"
            }
            val next = TranscriberRuntime(state = state, stage = state)
            if (cached != next) runtime.save(next)
        }
        return recovered
    }

    fun claimNext(ready: (TranscriptionQueue) -> Boolean): TranscriptionJob? {
        var claimed: TranscriptionJob? = null
        queue.update { current ->
            val index = current.jobs.indexOfFirst { it.status == "queued" }
            val inactiveState = when {
                stopFile.exists() -> "stopped"
                pauseFile.exists() -> "paused"
                index < 0 -> "idle"
                !ready(current) -> "blocked"
                else -> null
            }
            if (inactiveState != null) {
                runtime.save(TranscriberRuntime(state = inactiveState, stage = inactiveState))
                return@update current
            }
            val job = current.jobs[index].copy(
                status = "running", stage = "preparing", progress = 0,
                startedAt = Instant.now().toString(), completedAt = null, error = null,
            )
            claimed = job
            runtime.save(
                TranscriberRuntime(
                    state = "running", stage = "preparing", activeJobId = job.id,
                    activeFile = job.recordingPath, progress = 0,
                ),
            )
            current.copy(jobs = current.jobs.toMutableList().apply { this[index] = job })
        }
        return claimed
    }

    fun updateRunning(job: TranscriptionJob, change: (TranscriptionJob) -> TranscriptionJob): Boolean {
        var owned = false
        queue.replace(job.id) { current ->
            if (current.status != "running" || current.startedAt != job.startedAt ||
                stopFile.exists() || pauseFile.exists()
            ) {
                current
            } else {
                owned = true
                change(current)
            }
        }
        return owned
    }

    companion object {
        // Avoid opening and closing a second descriptor to a locally held POSIX lock.
        private val held = mutableSetOf<File>()

        internal fun tryLock(file: File): AutoCloseable? = synchronized(held) {
            val key = file.canonicalFile
            if (key in held) return null
            key.parentFile?.mkdirs()
            val handle = RandomAccessFile(key, "rw")
            val lock = try {
                handle.channel.tryLock()
            } catch (_: OverlappingFileLockException) {
                null
            } catch (e: Throwable) {
                handle.close()
                throw e
            }
            if (lock == null) {
                handle.close()
                return null
            }
            held.add(key)
            AutoCloseable {
                synchronized(held) {
                    try {
                        handle.use { lock.release() }
                    } finally {
                        held.remove(key)
                    }
                }
            }
        }
    }
}

private fun TranscriptionQueue.interruptRunning(stopped: Boolean): TranscriptionQueue {
    if (jobs.none { it.status == "running" }) return this
    return copy(jobs = jobs.map { job ->
        when {
            job.status != "running" -> job
            stopped -> job.copy(
                status = "cancelled", stage = "cancelled", error = "Stopped by user",
                completedAt = Instant.now().toString(),
            )
            else -> job.copy(
                status = "queued", progress = 0, stage = "queued", startedAt = null,
                completedAt = null, error = null,
            )
        }
    })
}

internal class TranscriptionQueueStore(private val file: File) {
    fun load(): TranscriptionQueue {
        if (Files.notExists(file.toPath())) return TranscriptionQueue()
        try {
            val queue = HeadlessTranscriberJson.decodeFromString<TranscriptionQueue>(file.readText())
            require(queue.jobs.distinctBy { it.id }.size == queue.jobs.size) { "Duplicate job IDs" }
            return queue
        } catch (e: Exception) {
            throw IOException("Cannot read ${file.absolutePath}; queue unchanged. Back it up and restore a valid queue before retrying.", e)
        }
    }

    fun update(transform: (TranscriptionQueue) -> TranscriptionQueue): TranscriptionQueue =
        withStateFileLock(file) {
            val current = load()
            val updated = transform(current)
            if (updated != current || Files.notExists(file.toPath())) {
                writeStateFileAtomically(file, HeadlessTranscriberJson.encodeToString(updated) + "\n")
            }
            updated
        }

    fun replace(id: String, transform: (TranscriptionJob) -> TranscriptionJob) {
        update { queue ->
            queue.copy(jobs = queue.jobs.map { if (it.id == id) transform(it) else it })
        }
    }
}

// Runtime is a cache. All writers already hold the queue lock.
internal class TranscriberRuntimeStore(private val file: File) {
    fun load(): TranscriberRuntime = try {
        HeadlessTranscriberJson.decodeFromString(file.readText())
    } catch (_: Exception) {
        TranscriberRuntime()
    }

    fun save(runtime: TranscriberRuntime) {
        writeStateFileAtomically(file, HeadlessTranscriberJson.encodeToString(runtime) + "\n")
    }
}

private val HeadlessTranscriberJson = Json {
    prettyPrint = true
    ignoreUnknownKeys = true
    encodeDefaults = true
}

private class TranscriberNotifier(private val enabled: Boolean) {
    fun showStarted(recording: File, mode: DiarizationMode) {
        post("Transcribing call recording", "${recording.name}\nSpeaker mode: ${mode.serializedName}")
    }

    fun showSuccess(recording: File, transcript: File) {
        post("Transcript saved", "${recording.name}\n${transcript.absolutePath}")
    }

    fun showFailure(recording: File, error: String) {
        post("Transcription failed", "${recording.name}\n$error")
    }

    private fun post(title: String, text: String) {
        if (!enabled) {
            return
        }

        try {
            ShellCommandRunner.run(
                "cmd",
                "notification",
                "post",
                "-S",
                "bigtext",
                "-i",
                "@android:drawable/stat_sys_speakerphone",
                "-t",
                title,
                "bcr_headless_transcriber",
                text,
            )
        } catch (_: Exception) {
            // Notification failures must never affect transcription state.
        }
    }
}

@Serializable
data class TranscriptionQueue(
    @kotlinx.serialization.Required
    val jobs: List<TranscriptionJob> = emptyList(),
)

@Serializable
data class TranscriptionJob(
    val id: String,
    val recordingPath: String,
    val transcriptPath: String,
    val language: String,
    val speakerSelfName: String = "Speaker A",
    val speakerRemoteName: String = "Speaker B",
    val format: String,
    val overwrite: Boolean,
    val status: String,
    val progress: Int = 0,
    val stage: String? = null,
    val createdAt: String,
    val startedAt: String? = null,
    val completedAt: String? = null,
    val error: String? = null,
    val audioChannels: Int? = null,
    val diarizationMode: String? = null,
)

@Serializable
data class TranscriberRuntime(
    val state: String = "idle",
    val stage: String? = null,
    val activeJobId: String? = null,
    val activeFile: String? = null,
    val progress: Int? = null,
    val etaSeconds: Long? = null,
    val diarizationMode: String? = null,
    val error: String? = null,
)

@Serializable
data class TranscriberStatus(
    val dependencies: TranscriberDependencies,
    val outputDir: String,
    val transcriptDir: String,
    val queue: TranscriptionQueue,
    val runtime: TranscriberRuntime,
    val paused: Boolean,
    val stopRequested: Boolean,
    val workerRunning: Boolean = false,
    val queueReady: Boolean = false,
)

@Serializable
data class TranscriberDependencies(
    val whisperPath: String,
    val whisperExists: Boolean,
    val whisperExecutable: Boolean,
    val modelPath: String,
    val modelExists: Boolean,
    val tinydiarizeModelPath: String,
    val tinydiarizeModelExists: Boolean,
    val readyForStereo: Boolean,
    val readyForMonoDiarization: Boolean,
)

@Serializable
data class RecordingCandidate(
    val path: String,
    val name: String,
    val sizeBytes: Long,
    val modifiedAt: String,
    val audioChannels: Int?,
    val transcriptTxtPath: String,
    val transcriptDocxPath: String,
    val transcriptTxtExists: Boolean,
    val transcriptDocxExists: Boolean,
    val selectedTranscriptPath: String = "",
    val selectedTranscriptExists: Boolean,
    val audioFormat: String = "",
    val durationSeconds: Double? = null,
    val direction: String? = null,
)

@Serializable
data class RecordingCandidatePage(
    val total: Int,
    val offset: Int,
    val limit: Int,
    val items: List<RecordingCandidate>,
    val hasMore: Boolean,
)

@Serializable
data class TranscriptPreview(
    val available: Boolean,
    val text: String = "",
    val truncated: Boolean = false,
    val error: String? = null,
)

@Serializable
data class EnqueueResult(
    val queued: List<TranscriptionJob>,
    val skipped: List<String>,
    val conflicts: List<String>,
    val cancelled: Boolean,
)

private data class ProcessResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val cancelled: Boolean,
    val cancelReason: CancellationReason?,
)

private data class NormalizedTranscript(
    val text: String,
    val hasSpeakerLabels: Boolean,
    val utterances: List<TranscriptUtterance> = emptyList(),
)

private sealed interface TranscriptionExecutionResult {
    data class Success(val transcript: NormalizedTranscript) : TranscriptionExecutionResult
    data class Failure(val message: String) : TranscriptionExecutionResult
    data class Cancelled(val reason: CancellationReason) : TranscriptionExecutionResult
}

private sealed interface WhisperPassExecutionResult {
    data class Success(
        val outputBase: File,
        val rawTranscript: String,
    ) : WhisperPassExecutionResult

    data class Failure(val message: String) : WhisperPassExecutionResult
    data class Cancelled(val reason: CancellationReason) : WhisperPassExecutionResult
}

private enum class CancellationReason {
    Stopped,
    Paused,
}

@Serializable
private data class WhisperTranscriptionPayload(
    val transcription: List<WhisperTranscriptionSegment> = emptyList(),
)

@Serializable
private data class WhisperTranscriptionSegment(
    val text: String = "",
    val speaker: String? = null,
    val offsets: WhisperSegmentOffsets? = null,
    val tokens: List<WhisperToken> = emptyList(),
    @SerialName("speaker_turn_next")
    val speakerTurnNext: Boolean = false,
)

@Serializable
private data class WhisperSegmentOffsets(
    val from: Long = 0,
    val to: Long = 0,
)

@Serializable
private data class WhisperToken(
    val text: String = "",
    val id: Long? = null,
    val offsets: WhisperSegmentOffsets? = null,
)

private data class TranscriptSpan(
    val startMs: Long,
    val endMs: Long,
    val speaker: String,
    val text: String,
)

private data class SpeechRegion(
    val startMs: Long,
    val endMs: Long,
)

private data class SpeechFrame(
    val startMs: Long,
    val endMs: Long,
    val energy: Double,
)

private data class ChannelTextChunk(
    val startMs: Long?,
    val endMs: Long?,
    val text: String,
)

private data class PendingTranscriptSpan(
    val startMs: Long,
    val endMs: Long,
    val speaker: String?,
    val text: String,
)

@Serializable
internal data class TranscriptUtterance(
    val startMs: Long,
    val endMs: Long,
    val speaker: String,
    val text: String,
)

@Serializable
private data class TranscriptExport(
    val sourceName: String,
    val sourceFile: String,
    val sourceSizeBytes: Long,
    val generatedAt: String,
    val language: String,
    val diarizationMode: String,
    val speakerSelfName: String,
    val speakerRemoteName: String,
    val utterances: List<TranscriptUtterance>,
    val text: String,
)

private data class TimelineSentence(
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val normalizedWords: List<String>,
)

private data class ChannelMatch(
    val score: Double,
    val startIndex: Int,
    val endIndex: Int,
) {
    companion object {
        val EMPTY = ChannelMatch(
            score = 0.0,
            startIndex = 0,
            endIndex = 0,
        )
    }
}

private data class WaveMetadata(
    val audioFormat: Int,
    val channelCount: Int,
    val sampleRate: Int,
    val blockAlign: Int,
    val bitsPerSample: Int,
    val dataOffset: Long,
    val dataSize: Long,
)

private data class PreparedRecording(
    val file: File,
    val audioChannels: Int?,
)

private data class AudioTrackInfo(
    val index: Int,
    val mimeType: String,
    val channelCount: Int?,
    val sampleRate: Int?,
)

private data class StereoSplitFiles(
    val left: File,
    val right: File,
)

private enum class JobStatus(val serializedName: String) {
    Queued("queued"),
    Running("running"),
    Succeeded("succeeded"),
    Failed("failed"),
    Skipped("skipped"),
    Cancelled("cancelled"),
}

private enum class ConflictPolicy {
    Preview,
    Overwrite,
    Skip,
    Cancel;

    companion object {
        fun from(value: String): ConflictPolicy = when (value.lowercase(Locale.ROOT)) {
            "preview" -> Preview
            "overwrite" -> Overwrite
            "skip" -> Skip
            "cancel" -> Cancel
            else -> throw IllegalArgumentException("Unknown conflict policy: $value")
        }
    }
}

internal enum class TranscriptFormat(val serializedName: String, val extension: String) {
    Txt("txt", "txt"),
    Docx("docx", "docx"),
    Srt("srt", "srt"),
    Vtt("vtt", "vtt"),
    Json("json", "json");

    companion object {
        fun from(value: String): TranscriptFormat = when (value.lowercase(Locale.ROOT)) {
            "txt" -> Txt
            "docx" -> Docx
            "srt" -> Srt
            "vtt" -> Vtt
            "json" -> Json
            else -> Txt
        }
    }
}

private enum class DiarizationMode(val serializedName: String) {
    Stereo("stereo"),
    TinyDiarize("tinydiarize"),
}
