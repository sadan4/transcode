package zip.sadan.transcode.store

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import zip.sadan.transcode.job.Job
import zip.sadan.transcode.job.JobState
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.exists
import kotlin.io.path.readText

private val logger = KotlinLogging.logger {}

class JobStore(
    private val file: Path,
) {
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            prettyPrint = true
        }
    private val serializer = ListSerializer(Job.serializer())
    private val state = MutableStateFlow(load())

    /** Queue order. */
    val jobs: StateFlow<List<Job>> = state

    fun get(id: String): Job? = state.value.firstOrNull { it.id == id }

    @Synchronized
    fun upsert(job: Job) =
        mutate { list ->
            if (list.any { it.id == job.id }) {
                list.map { if (it.id == job.id) job else it }
            } else {
                list + job
            }
        }

    @Synchronized fun remove(id: String) = mutate { list -> list.filterNot { it.id == id } }

    /** Moves a job by [delta] positions, clamped to the list bounds. */
    @Synchronized
    fun move(
        id: String,
        delta: Int,
    ) = mutate { list ->
        val from = list.indexOfFirst { it.id == id }
        if (from < 0) return@mutate list
        val to = (from + delta).coerceIn(0, list.lastIndex)
        if (to == from) return@mutate list
        list.toMutableList().apply { add(to, removeAt(from)) }
    }

    private inline fun mutate(transform: (List<Job>) -> List<Job>) {
        val next = transform(state.value)
        if (next == state.value) return
        write(next)
        state.value = next
    }

    private fun load(): List<Job> {
        if (!file.exists()) return emptyList()
        return try {
            json.decodeFromString(serializer, file.readText()).map(::recover)
        } catch (e: Exception) {
            val bad = file.resolveSibling(file.fileName.toString() + ".bad")
            logger.error(e) { "cannot read $file; moving it to $bad and starting empty" }
            Files.move(file, bad, StandardCopyOption.REPLACE_EXISTING)
            emptyList()
        }
    }

    /**
     * An encode with a saved pid is re-attached by the scheduler. A stage-out with a saved pid goes
     * back to Encoded: ffmpeg already exited 0 and its output is still in the worker job dir, so it
     * is staged out again. Every other in-flight stage is dead. A job blocked on low disk never
     * started, so it is simply queued again. Staged and Encoded jobs rest between phases and stay
     * as they are.
     */
    private fun recover(job: Job): Job =
        when (job.state) {
            JobState.StagingIn -> {
                job.copy(state = JobState.Interrupted)
            }

            // Never started: queued again, the disk check runs anew.
            JobState.BlockedLowDisk -> {
                job.copy(state = JobState.Queued)
            }

            JobState.StagingOut -> {
                job.copy(
                    state = if (job.encodePid == null) JobState.Interrupted else JobState.Encoded,
                )
            }

            JobState.Encoding -> {
                if (job.encodePid == null) job.copy(state = JobState.Interrupted) else job
            }

            else -> {
                job
            }
        }

    private fun write(jobs: List<Job>) {
        val dir = file.toAbsolutePath().parent
        Files.createDirectories(dir)
        val tmp = Files.createTempFile(dir, file.fileName.toString(), ".tmp")
        try {
            Files.writeString(tmp, json.encodeToString(serializer, jobs))
            Files.move(
                tmp,
                file,
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } finally {
            Files.deleteIfExists(tmp)
        }
    }
}
