package zip.sadan.transcode.review

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import zip.sadan.transcode.Preset
import zip.sadan.transcode.job.Job
import zip.sadan.transcode.job.JobState
import zip.sadan.transcode.job.Transfer
import zip.sadan.transcode.machine.CommandResult
import zip.sadan.transcode.machine.CommandRunner
import zip.sadan.transcode.machine.Location
import zip.sadan.transcode.machine.Machine
import zip.sadan.transcode.machine.MachineRegistry
import zip.sadan.transcode.probe.Ffprobe
import zip.sadan.transcode.store.JobStore
import zip.sadan.transcode.store.SettingsStore

private fun ffmpeg(vararg args: String) {
    val p = ProcessBuilder(listOf("ffmpeg", "-hide_banner", "-loglevel", "error", "-y") + args).redirectErrorStream(true).start()
    val out = p.inputStream.bufferedReader().readText()
    check(p.waitFor() == 0) { "ffmpeg failed: $out" }
}

/** Runs everything for real; [afterRm] fires after a real `rm` has completed. */
private class HookRunner(private val inner: CommandRunner, private val afterRm: suspend () -> Unit) : CommandRunner by inner {
    override suspend fun run(args: List<String>): CommandResult =
        inner.run(args).also { if (args.firstOrNull() == "rm") afterRm() }
}

private class Fixture(hook: (suspend () -> Unit)? = null) {
    val dir: Path = Files.createTempDirectory("review-spec")
    val registry = MachineRegistry(dir.resolve("control"))
    val settings = SettingsStore(dir.resolve("settings.json"))
    val store = JobStore(dir.resolve("jobs.json"))
    val player = Player(registry, Transfer(registry, { false }, { dir.resolve("hop").resolve(it).toString() }), launch = {})
    var afterRm: suspend () -> Unit = { hook?.invoke() }
    val actions = ReviewActions(store, registry, Ffprobe(registry, settings), player, settings,
        runner = { m -> HookRunner(registry.runner(m)) { afterRm() } })
    val source = dir.resolve("in it's.mkv").toFile()
    val output = dir.resolve("av1/out it's.mkv").toFile()

    init {
        output.parentFile.mkdirs()
        // High bitrate input so a low bitrate re-encode is clearly smaller.
        ffmpeg(
            "-f", "lavfi", "-i", "testsrc=size=320x240:rate=30:duration=2", "-f", "lavfi", "-i", "sine=frequency=440:duration=2",
            "-c:v", "libx264", "-crf", "1", "-preset", "ultrafast", "-c:a", "aac", "-shortest", source.path,
        )
    }

    fun clean() = ffmpeg("-i", source.path, "-map", "0", "-c:v", "libx264", "-crf", "40", "-preset", "ultrafast", "-c:a", "aac", output.path)
    fun noAudio() = ffmpeg("-i", source.path, "-map", "0", "-an", "-c:v", "libx264", "-crf", "40", "-preset", "ultrafast", output.path)

    fun job(state: JobState = JobState.AwaitingReview) = Job(
        id = "j1", source = Location(Machine.Local, source.path), worker = Machine.Local, preset = Preset.DEFAULT,
        output = Location(Machine.Local, output.path), state = state, createdAt = 1,
    ).also { store.upsert(it) }

    fun cleanup() = dir.toFile().deleteRecursively()
}

class ReviewActionsSpec : FunSpec({
    test("accept deletes the source, keeps the output, sets Accepted") {
        val f = Fixture(); f.clean()
        val r = f.actions.accept(f.job())
        r.isSuccess shouldBe true
        r.getOrThrow().state shouldBe JobState.Accepted
        r.getOrThrow().finishedAt!! shouldBe f.store.get("j1")!!.finishedAt!!
        f.source.exists() shouldBe false
        f.output.exists() shouldBe true
        f.store.get("j1")!!.state shouldBe JobState.Accepted
        f.cleanup()
    }

    test("reject deletes the output, keeps the source, sets Rejected") {
        val f = Fixture(); f.clean()
        val r = f.actions.reject(f.job())
        r.isSuccess shouldBe true
        f.output.exists() shouldBe false
        f.source.exists() shouldBe true
        f.store.get("j1")!!.state shouldBe JobState.Rejected
        f.cleanup()
    }

    test("accept with the output deleted fails and keeps the source") {
        val f = Fixture(); f.clean()
        val job = f.job()
        f.output.delete()
        f.actions.accept(job).isFailure shouldBe true
        f.source.exists() shouldBe true
        f.store.get("j1")!!.state shouldBe JobState.AwaitingReview
        f.cleanup()
    }

    test("accept with an empty output fails and keeps the source") {
        val f = Fixture()
        f.output.writeBytes(ByteArray(0))
        f.actions.accept(f.job()).isFailure shouldBe true
        f.source.exists() shouldBe true
        f.cleanup()
    }

    test("accept on a Queued job fails and keeps the source") {
        val f = Fixture(); f.clean()
        val r = f.actions.accept(f.job(JobState.Queued))
        r.isFailure shouldBe true
        r.exceptionOrNull()!!.message!! shouldContain "AwaitingReview"
        f.source.exists() shouldBe true
        f.output.exists() shouldBe true
        f.cleanup()
    }

    test("accept uses the stored state, not the passed copy") {
        val f = Fixture(); f.clean()
        val stale = f.job()
        f.store.upsert(stale.copy(state = JobState.Rejected))
        f.actions.accept(stale).isFailure shouldBe true
        f.source.exists() shouldBe true
        f.cleanup()
    }

    test("reject on a Queued job fails and keeps the output") {
        val f = Fixture(); f.clean()
        f.actions.reject(f.job(JobState.Queued)).isFailure shouldBe true
        f.output.exists() shouldBe true
        f.cleanup()
    }

    test("report of a clean output has no issues and is cached") {
        val f = Fixture(); f.clean()
        val job = f.job()
        val r = f.actions.report(job).getOrThrow()
        r.issues shouldBe emptyList()
        f.output.delete()
        f.actions.report(job).getOrThrow() shouldBe r
        f.cleanup()
    }

    test("onFinished with autoAccept off leaves AwaitingReview") {
        val f = Fixture(); f.clean()
        f.actions.onFinished(f.job())
        f.store.get("j1")!!.state shouldBe JobState.AwaitingReview
        f.source.exists() shouldBe true
        f.cleanup()
    }

    test("autoAccept with an audio-less output stays AwaitingReview") {
        val f = Fixture(); f.noAudio()
        f.settings.update { it.copy(autoAccept = true) }
        val job = f.job()
        f.actions.report(job).getOrThrow().issues.any { it is VerifyIssue.StreamCountMismatch } shouldBe true
        f.actions.onFinished(job)
        f.store.get("j1")!!.state shouldBe JobState.AwaitingReview
        f.source.exists() shouldBe true
        f.cleanup()
    }

    test("autoAccept with a clean output accepts") {
        val f = Fixture(); f.clean()
        f.settings.update { it.copy(autoAccept = true) }
        f.actions.onFinished(f.job())
        f.store.get("j1")!!.state shouldBe JobState.Accepted
        f.source.exists() shouldBe false
        f.output.exists() shouldBe true
        f.cleanup()
    }

    test("concurrent accepts delete once and both resolve") {
        val f = Fixture(); f.clean()
        val job = f.job()
        val results = coroutineScope {
            listOf(async { f.actions.accept(job) }, async { f.actions.accept(job) }).awaitAll()
        }
        results.count { it.isSuccess } shouldBe 1
        f.output.exists() shouldBe true
        f.cleanup()
    }

    test("accept cancelled right after rm still records Accepted") {
        val f = Fixture(); f.clean()
        val job = f.job()
        lateinit var caller: kotlinx.coroutines.Job
        f.afterRm = { caller.cancel(); delay(50) }
        coroutineScope {
            caller = launch(start = CoroutineStart.UNDISPATCHED) { f.actions.accept(job) }
            caller.join()
        }
        f.source.exists() shouldBe false
        f.output.exists() shouldBe true
        f.store.get("j1")!!.state shouldBe JobState.Accepted
        f.cleanup()
    }

    test("reject cancelled right after rm still records Rejected") {
        val f = Fixture(); f.clean()
        val job = f.job()
        lateinit var caller: kotlinx.coroutines.Job
        f.afterRm = { caller.cancel(); delay(50) }
        coroutineScope {
            caller = launch(start = CoroutineStart.UNDISPATCHED) { f.actions.reject(job) }
            caller.join()
        }
        f.output.exists() shouldBe false
        f.store.get("j1")!!.state shouldBe JobState.Rejected
        f.cleanup()
    }

    test("reject when the original is already gone fails and keeps the output") {
        val f = Fixture(); f.clean()
        val job = f.job()
        f.source.delete()
        val r = f.actions.reject(job)
        r.isFailure shouldBe true
        r.exceptionOrNull()!!.message!! shouldContain "original is gone"
        f.output.exists() shouldBe true
        f.store.get("j1")!!.state shouldBe JobState.AwaitingReview
        f.cleanup()
    }

    test("accept with an unreachable output machine fails and keeps the source") {
        val f = Fixture()
        val job = f.job().copy(output = Location(Machine.Remote("transcode-no-such-host.invalid"), "/x/out.mkv"))
        f.store.upsert(job)
        f.actions.accept(job).isFailure shouldBe true
        f.source.exists() shouldBe true
        f.store.get("j1")!!.state shouldBe JobState.AwaitingReview
        f.cleanup()
    }

    test("accept refuses when source and output are the same file") {
        val f = Fixture()
        val job = f.job().copy(output = Location(Machine.Local, f.source.path))
        f.store.upsert(job)
        f.actions.accept(job).isFailure shouldBe true
        f.source.exists() shouldBe true
        f.cleanup()
    }

    test("a job removed during accept is not re-inserted") {
        val f = Fixture(); f.clean()
        val job = f.job()
        f.afterRm = { f.store.remove("j1") }
        f.actions.accept(job).isSuccess shouldBe true
        f.store.get("j1") shouldBe null
        f.cleanup()
    }
    test("accept and reject delete the local job dir holding the review copies") {
        for (decide in listOf<suspend (Fixture, Job) -> Result<Job>>({ f, j -> f.actions.accept(j) }, { f, j -> f.actions.reject(j) })) {
            val f = Fixture(); f.clean()
            val jobDir = f.dir.resolve("tc/j1").toFile().apply { mkdirs() }
            val copy = java.io.File(jobDir, "out.mkv").apply { writeText("o") }
            val staged = java.io.File(jobDir, "in.mkv").apply { writeText("i") }
            val job = f.job().copy(workerJobDir = jobDir.path, reviewCopy = copy.path, reviewInput = staged.path).also { f.store.upsert(it) }
            decide(f, job).isSuccess shouldBe true
            jobDir.exists() shouldBe false
            f.store.get("j1")!!.let {
                it.reviewCopy shouldBe null
                it.reviewInput shouldBe null
                it.cleanupPending shouldBe false
            }
            f.cleanup()
        }
    }

    test("a job dir that is not named after the job is never deleted") {
        val f = Fixture(); f.clean()
        val other = f.dir.resolve("tc/other").toFile().apply { mkdirs() }
        val copy = java.io.File(other, "out.mkv").apply { writeText("o") }
        val job = f.job().copy(workerJobDir = other.path, reviewCopy = copy.path).also { f.store.upsert(it) }
        f.actions.accept(job).isSuccess shouldBe true
        copy.exists() shouldBe true
        f.cleanup()
    }
})
