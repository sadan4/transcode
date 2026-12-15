package zip.sadan.transcode.review

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import zip.sadan.transcode.Preset
import zip.sadan.transcode.job.Job
import zip.sadan.transcode.job.JobState
import zip.sadan.transcode.job.Transfer
import zip.sadan.transcode.machine.Cmd
import zip.sadan.transcode.machine.CommandResult
import zip.sadan.transcode.machine.CommandRunner
import zip.sadan.transcode.machine.Location
import zip.sadan.transcode.machine.Machine
import zip.sadan.transcode.machine.MachineRegistry
import zip.sadan.transcode.probe.Ffprobe
import zip.sadan.transcode.store.JobStore
import zip.sadan.transcode.store.MachineSettings
import zip.sadan.transcode.store.SettingsStore
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.milliseconds

private fun ffmpeg(vararg args: String) {
    val p =
        ProcessBuilder(listOf("ffmpeg", "-hide_banner", "-loglevel", "error", "-y") + args)
            .redirectErrorStream(true)
            .start()
    val out = p.inputStream.bufferedReader().readText()
    check(p.waitFor() == 0) { "ffmpeg failed: $out" }
}

/** Runs everything for real; [afterChange] fires after a real `rm` or `mv` has completed. */
private class HookRunner(
    private val inner: CommandRunner,
    private val afterChange: suspend () -> Unit,
) : CommandRunner by inner {
    override suspend fun run(cmd: Cmd): CommandResult =
        inner.run(cmd).also { if (cmd.argv.firstOrNull() in setOf("rm", "mv")) afterChange() }
}

private class Fixture(
    hook: (suspend () -> Unit)? = null,
) {
    val dir: Path = Files.createTempDirectory("review-spec")
    val registry = MachineRegistry(dir.resolve("control"))
    val settings = SettingsStore(dir.resolve("settings.json"))
    val store = JobStore(dir.resolve("jobs.json"))
    val player =
        Player(
            registry,
            Transfer(registry, { false }, { dir.resolve("hop").resolve(it).toString() }),
            launch = {},
        )
    var afterChange: suspend () -> Unit = { hook?.invoke() }
    val actions =
        ReviewActions(
            store,
            registry,
            Ffprobe(registry, settings),
            player,
            settings,
            runner = { m -> HookRunner(registry.runner(m)) { afterChange() } },
        )
    val source: File = dir.resolve("in it's.mkv").toFile()
    val output: File = dir.resolve(".transcode/in it's.mkv").toFile()

    init {
        output.parentFile.mkdirs()
        // High bitrate input so a low bitrate re-encode is clearly smaller.
        ffmpeg(
            "-f",
            "lavfi",
            "-i",
            "testsrc=size=320x240:rate=30:duration=2",
            "-f",
            "lavfi",
            "-i",
            "sine=frequency=440:duration=2",
            "-c:v",
            "libx264",
            "-crf",
            "1",
            "-preset",
            "ultrafast",
            "-c:a",
            "aac",
            "-shortest",
            source.path,
        )
    }

    fun clean() =
        ffmpeg(
            "-i",
            source.path,
            "-map",
            "0",
            "-c:v",
            "libx264",
            "-crf",
            "40",
            "-preset",
            "ultrafast",
            "-c:a",
            "aac",
            output.path,
        )

    fun noAudio() =
        ffmpeg(
            "-i",
            source.path,
            "-map",
            "0",
            "-an",
            "-c:v",
            "libx264",
            "-crf",
            "40",
            "-preset",
            "ultrafast",
            output.path,
        )

    fun job(state: JobState = JobState.AwaitingReview) =
        Job(
            id = "j1",
            source = Location(Machine.Local, source.path),
            worker = Machine.Local,
            preset = Preset.DEFAULT,
            output = Location(Machine.Local, output.path),
            state = state,
            createdAt = 1,
        ).also { store.upsert(it) }

    fun cleanup() = dir.toFile().deleteRecursively()
}

class ReviewActionsSpec :
    FunSpec({
        test("reject deletes the output, keeps the source, sets Rejected") {
            val f = Fixture()
            f.clean()
            val r = f.actions.reject(f.job())
            r.isSuccess shouldBe true
            f.output.exists() shouldBe false
            f.source.exists() shouldBe true
            f.store.get("j1")!!.state shouldBe JobState.Rejected
            f.cleanup()
        }

        test("replace with the output deleted fails and keeps the source") {
            val f = Fixture()
            f.clean()
            val job = f.job()
            f.output.delete()
            f.actions.replace(job).isFailure shouldBe true
            f.source.exists() shouldBe true
            f.store.get("j1")!!.state shouldBe JobState.AwaitingReview
            f.cleanup()
        }

        test("replace with an empty output fails and keeps the source") {
            val f = Fixture()
            f.output.writeBytes(ByteArray(0))
            f.actions.replace(f.job()).isFailure shouldBe true
            f.source.exists() shouldBe true
            f.cleanup()
        }

        test("replace on a Queued job fails and keeps the source") {
            val f = Fixture()
            f.clean()
            val r = f.actions.replace(f.job(JobState.Queued))
            r.isFailure shouldBe true
            r.exceptionOrNull()!!.message!! shouldContain "AwaitingReview"
            f.source.exists() shouldBe true
            f.output.exists() shouldBe true
            f.cleanup()
        }

        test("replace uses the stored state, not the passed copy") {
            val f = Fixture()
            f.clean()
            val stale = f.job()
            f.store.upsert(stale.copy(state = JobState.Rejected))
            f.actions.replace(stale).isFailure shouldBe true
            f.source.exists() shouldBe true
            f.cleanup()
        }

        test("reject on a Queued job fails and keeps the output") {
            val f = Fixture()
            f.clean()
            f.actions.reject(f.job(JobState.Queued)).isFailure shouldBe true
            f.output.exists() shouldBe true
            f.cleanup()
        }

        test("report of a clean output has no issues and is cached") {
            val f = Fixture()
            f.clean()
            val job = f.job()
            val r = f.actions.report(job).getOrThrow()
            r.issues shouldBe emptyList()
            f.output.delete()
            f.actions.report(job).getOrThrow() shouldBe r
            f.cleanup()
        }

        test("onFinished with autoAccept off leaves AwaitingReview") {
            val f = Fixture()
            f.clean()
            f.actions.onFinished(f.job())
            f.store.get("j1")!!.state shouldBe JobState.AwaitingReview
            f.source.exists() shouldBe true
            f.cleanup()
        }

        test("autoAccept with an audio-less output stays AwaitingReview") {
            val f = Fixture()
            f.noAudio()
            f.settings.update { it.copy(autoAccept = true) }
            val job = f.job()
            f.actions.report(job).getOrThrow().issues.any {
                it is VerifyIssue.StreamCountMismatch
            } shouldBe true
            f.actions.onFinished(job)
            f.store.get("j1")!!.state shouldBe JobState.AwaitingReview
            f.source.exists() shouldBe true
            f.cleanup()
        }

        test("verifyAudio with a clean output adds no issues and still auto-accepts") {
            val f = Fixture()
            f.clean()
            f.settings.update { it.copy(autoAccept = true, verifyAudio = true) }
            val job = f.job()
            f.actions
                .report(job)
                .getOrThrow()
                .issues shouldBe emptyList()
            f.actions.onFinished(job)
            f.store.get("j1")!!.state shouldBe JobState.Accepted
            f.cleanup()
        }

        test("verifyAudio with a failing audio check blocks auto-accept") {
            val f = Fixture()
            f.clean()
            f.settings.update {
                it.copy(
                    autoAccept = true,
                    verifyAudio = true,
                    machines = listOf(MachineSettings(Machine.Local, ffmpeg = f.dir.resolve("no-ffmpeg").toString())),
                )
            }
            val job = f.job()
            f.actions
                .report(job, includeAudio = false)
                .getOrThrow()
                .issues shouldBe emptyList()
            f.actions
                .report(job)
                .getOrThrow()
                .issues
                .single()
                .shouldBeInstanceOf<VerifyIssue.AudioCheckFailed>()
            f.actions.onFinished(job)
            f.store.get("j1")!!.state shouldBe JobState.AwaitingReview
            f.source.exists() shouldBe true
            f.cleanup()
        }

        test("autoAccept with a clean output replaces the original") {
            val f = Fixture()
            f.clean()
            val encoded = f.output.readBytes()
            f.settings.update { it.copy(autoAccept = true) }
            f.actions.onFinished(f.job())
            f.store.get("j1")!!.state shouldBe JobState.Accepted
            f.source.readBytes() shouldBe encoded
            f.output.exists() shouldBe false
            f.cleanup()
        }

        test("replace with removeReplaced removes the job from the queue") {
            val f = Fixture()
            f.clean()
            f.settings.update { it.copy(removeReplaced = true) }
            val r = f.actions.replace(f.job())
            r.isSuccess shouldBe true
            r.getOrThrow().state shouldBe JobState.Accepted
            f.store.get("j1") shouldBe null
            f.cleanup()
        }

        test("replace without removeReplaced keeps the job") {
            val f = Fixture()
            f.clean()
            f.actions.replace(f.job()).isSuccess shouldBe true
            f.store.get("j1")!!.state shouldBe JobState.Accepted
            f.cleanup()
        }

        test("a failed replace with removeReplaced keeps the job") {
            val f = Fixture()
            f.settings.update { it.copy(removeReplaced = true) }
            f.actions.replace(f.job()).isFailure shouldBe true
            f.store.get("j1")!!.state shouldBe JobState.AwaitingReview
            f.cleanup()
        }

        test("autoAccept with removeReplaced removes the job") {
            val f = Fixture()
            f.clean()
            f.settings.update { it.copy(autoAccept = true, removeReplaced = true) }
            f.actions.onFinished(f.job())
            f.store.get("j1") shouldBe null
            f.cleanup()
        }

        test("concurrent replaces act once") {
            val f = Fixture()
            f.clean()
            val job = f.job()
            val results =
                coroutineScope {
                    listOf(async { f.actions.replace(job) }, async { f.actions.replace(job) })
                        .awaitAll()
                }
            results.count { it.isSuccess } shouldBe 1
            f.source.exists() shouldBe true
            f.output.exists() shouldBe false
            f.cleanup()
        }

        test("replace cancelled right after the move still records Accepted") {
            val f = Fixture()
            f.clean()
            val job = f.job()
            lateinit var caller: kotlinx.coroutines.Job
            f.afterChange = {
                caller.cancel()
                delay(50.milliseconds)
            }
            coroutineScope {
                caller = launch(start = CoroutineStart.UNDISPATCHED) { f.actions.replace(job) }
                caller.join()
            }
            f.source.exists() shouldBe true
            f.output.exists() shouldBe false
            f.store.get("j1")!!.state shouldBe JobState.Accepted
            f.cleanup()
        }

        test("reject cancelled right after rm still records Rejected") {
            val f = Fixture()
            f.clean()
            val job = f.job()
            lateinit var caller: kotlinx.coroutines.Job
            f.afterChange = {
                caller.cancel()
                delay(50.milliseconds)
            }
            coroutineScope {
                caller = launch(start = CoroutineStart.UNDISPATCHED) { f.actions.reject(job) }
                caller.join()
            }
            f.output.exists() shouldBe false
            f.store.get("j1")!!.state shouldBe JobState.Rejected
            f.cleanup()
        }

        test("reject when the original is already gone fails and keeps the output") {
            val f = Fixture()
            f.clean()
            val job = f.job()
            f.source.delete()
            val r = f.actions.reject(job)
            r.isFailure shouldBe true
            r.exceptionOrNull()!!.message!! shouldContain "original is gone"
            f.output.exists() shouldBe true
            f.store.get("j1")!!.state shouldBe JobState.AwaitingReview
            f.cleanup()
        }

        test("replace refuses when source and output are the same file") {
            val f = Fixture()
            val job = f.job().copy(output = Location(Machine.Local, f.source.path))
            f.store.upsert(job)
            f.actions.replace(job).isFailure shouldBe true
            f.source.exists() shouldBe true
            f.cleanup()
        }

        test("a job removed during replace is not re-inserted") {
            val f = Fixture()
            f.clean()
            val job = f.job()
            f.afterChange = { f.store.remove("j1") }
            f.actions.replace(job).isSuccess shouldBe true
            f.store.get("j1") shouldBe null
            f.cleanup()
        }
        test("replace and reject delete the local job dir holding the review copies") {
            for (
            decide in
            listOf<suspend (Fixture, Job) -> Result<Job>>(
                { f, j -> f.actions.replace(j) },
                { f, j -> f.actions.reject(j) },
            )
            ) {
                val f = Fixture()
                f.clean()
                val jobDir =
                    f.dir
                        .resolve("tc/j1")
                        .toFile()
                        .apply { mkdirs() }
                val copy = File(jobDir, "out.mkv").apply { writeText("o") }
                val staged = File(jobDir, "in.mkv").apply { writeText("i") }
                val job =
                    f
                        .job()
                        .copy(
                            workerJobDir = jobDir.path,
                            reviewCopy = copy.path,
                            reviewInput = staged.path,
                        ).also { f.store.upsert(it) }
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

        test("replace with the same extension moves the output over the original") {
            val f = Fixture()
            f.clean()
            val encoded = f.output.readBytes()
            val r = f.actions.replace(f.job())
            r.isSuccess shouldBe true
            f.source.readBytes() shouldBe encoded
            f.output.exists() shouldBe false
            f.store.get("j1")!!.let {
                it.state shouldBe JobState.Accepted
                it.output shouldBe Location(Machine.Local, f.source.path)
            }
            f.cleanup()
        }

        test("replace with a new extension deletes the original and moves the output next to it") {
            val f = Fixture()
            f.clean()
            val mp4 =
                f.dir
                    .resolve(".transcode/in it's.mp4")
                    .toFile()
                    .also { f.output.renameTo(it) }
            val encoded = mp4.readBytes()
            val job =
                f.job().copy(output = Location(Machine.Local, mp4.path)).also { f.store.upsert(it) }
            val target = f.dir.resolve("in it's.mp4").toFile()
            f.actions.replace(job).isSuccess shouldBe true
            f.source.exists() shouldBe false
            mp4.exists() shouldBe false
            target.readBytes() shouldBe encoded
            f.store.get("j1")!!.output shouldBe Location(Machine.Local, target.path)
            f.cleanup()
        }

        test("replace refuses when another file sits at the target") {
            val f = Fixture()
            f.clean()
            val mp4 =
                f.dir
                    .resolve(".transcode/in it's.mp4")
                    .toFile()
                    .also { f.output.renameTo(it) }
            val job =
                f.job().copy(output = Location(Machine.Local, mp4.path)).also { f.store.upsert(it) }
            val other =
                f.dir
                    .resolve("in it's.mp4")
                    .toFile()
                    .apply { writeText("other") }
            val r = f.actions.replace(job)
            r.isFailure shouldBe true
            r.exceptionOrNull()!!.message!! shouldContain "already exists"
            f.source.exists() shouldBe true
            mp4.exists() shouldBe true
            other.readText() shouldBe "other"
            f.store.get("j1")!!.state shouldBe JobState.AwaitingReview
            f.cleanup()
        }

        test("replace with the output missing fails and keeps the original") {
            val f = Fixture()
            f.clean()
            val job = f.job()
            val original = f.source.readBytes()
            f.output.delete()
            f.actions.replace(job).isFailure shouldBe true
            f.source.readBytes() shouldBe original
            f.store.get("j1")!!.state shouldBe JobState.AwaitingReview
            f.cleanup()
        }

        test("replace retried after the move only deletes the original") {
            val f = Fixture()
            f.clean()
            val target =
                f.dir
                    .resolve("in it's.mp4")
                    .toFile()
                    .also { f.output.renameTo(it) }
            val job =
                f.job().copy(output = Location(Machine.Local, target.path)).also {
                    f.store.upsert(it)
                }
            f.actions.replace(job).isSuccess shouldBe true
            f.source.exists() shouldBe false
            target.exists() shouldBe true
            f.store.get("j1")!!.state shouldBe JobState.Accepted
            f.cleanup()
        }

        test("replace refuses output on a different machine") {
            val f = Fixture()
            f.clean()
            val job =
                f
                    .job()
                    .copy(
                        output =
                            Location(
                                Machine.Remote("transcode-no-such-host.invalid"),
                                "/x/out.mkv",
                            ),
                    ).also { f.store.upsert(it) }
            f.actions.replace(job).isFailure shouldBe true
            f.source.exists() shouldBe true
            f.cleanup()
        }

        test("replace and reject remove the temp dir once empty") {
            for (
            decide in
            listOf<suspend (Fixture, Job) -> Result<Job>>(
                { f, j -> f.actions.replace(j) },
                { f, j -> f.actions.reject(j) },
            )
            ) {
                val f = Fixture()
                f.clean()
                decide(f, f.job()).isSuccess shouldBe true
                f.output.parentFile.exists() shouldBe false
                f.cleanup()
            }
        }

        test("the temp dir stays while another encode is in it") {
            val f = Fixture()
            f.clean()
            val other = File(f.output.parentFile, "other.mkv").apply { writeText("x") }
            f.actions.replace(f.job()).isSuccess shouldBe true
            other.exists() shouldBe true
            f.cleanup()
        }

        test("replace moves an output from an old output folder too") {
            val f = Fixture()
            f.clean()
            val old =
                f.dir.resolve("av1/in it's.mkv").toFile().also {
                    it.parentFile.mkdirs()
                    f.output.renameTo(it)
                }
            val encoded = old.readBytes()
            val job =
                f.job().copy(output = Location(Machine.Local, old.path)).also { f.store.upsert(it) }
            f.actions.replace(job).isSuccess shouldBe true
            f.source.readBytes() shouldBe encoded
            old.parentFile.exists() shouldBe true
            f.cleanup()
        }

        test("replaceTarget keeps the original's folder and name with the output's extension") {
            fun target(
                src: String,
                out: String,
            ) = ReviewActions
                .replaceTarget(
                    Job(
                        id = "j",
                        source = Location(Machine.Local, src),
                        worker = Machine.Local,
                        preset = Preset.DEFAULT,
                        output = Location(Machine.Local, out),
                        createdAt = 1,
                    ),
                ).path
            target("/m/a/show.ep1.mp4", "/m/av1/a/show.ep1.mkv") shouldBe "/m/a/show.ep1.mkv"
            target("/m/a/movie.mkv", "/m/av1/a/movie.mkv") shouldBe "/m/a/movie.mkv"
            target("/m/a/noext", "/m/av1/a/noext.mkv") shouldBe "/m/a/noext.mkv"
            target("/m/a/.hidden", "/m/av1/a/.hidden") shouldBe "/m/a/.hidden"
        }

        test("a job dir that is not named after the job is never deleted") {
            val f = Fixture()
            f.clean()
            val other =
                f.dir
                    .resolve("tc/other")
                    .toFile()
                    .apply { mkdirs() }
            val copy = File(other, "out.mkv").apply { writeText("o") }
            val job =
                f.job().copy(workerJobDir = other.path, reviewCopy = copy.path).also {
                    f.store.upsert(it)
                }
            f.actions.replace(job).isSuccess shouldBe true
            copy.exists() shouldBe true
            f.cleanup()
        }
    })
