package zip.sadan.transcode.job

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import zip.sadan.transcode.Preset
import zip.sadan.transcode.job.perf.PerfRecorder
import zip.sadan.transcode.machine.Capabilities
import zip.sadan.transcode.machine.Cmd
import zip.sadan.transcode.machine.CommandResult
import zip.sadan.transcode.machine.CommandRunner
import zip.sadan.transcode.machine.CommandRunner.Companion.run
import zip.sadan.transcode.machine.LocalRunner
import zip.sadan.transcode.machine.Location
import zip.sadan.transcode.machine.Machine
import zip.sadan.transcode.machine.MachineRegistry
import zip.sadan.transcode.machine.RemoteCommands
import zip.sadan.transcode.machine.RemoteOs
import zip.sadan.transcode.machine.RunningProcess
import zip.sadan.transcode.machine.SshRunner
import zip.sadan.transcode.preset.AudioCodec
import zip.sadan.transcode.preset.AudioSource
import zip.sadan.transcode.preset.PresetBuilder
import zip.sadan.transcode.preset.VideoCodec
import zip.sadan.transcode.probe.Ffprobe
import zip.sadan.transcode.store.JobStore
import zip.sadan.transcode.store.MachineSettings
import zip.sadan.transcode.store.SettingsStore
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds

private val sshHost: String? = System.getenv("TRANSCODE_SSH_TEST_HOST")

/** A Windows OpenSSH host (PowerShell, ffmpeg with libx264 on PATH). */
private val windowsHost: String? = System.getenv("TRANSCODE_SSH_WINDOWS_TEST_HOST")

private val REMOTE_HOSTS = listOf(sshHost to RemoteOs.Posix, windowsHost to RemoteOs.Windows)

/** Relative to the remote \$HOME; removed after the spec. */
private val REMOTE_TEMP = ".cache/transcode-test-${UUID.randomUUID()}"

private val FAST =
    Preset("fast", listOf("-map", "0", "-c:a", "copy", "-c:v", "libx264", "-preset", "ultrafast"))

/**
 * Throttled to real time so the encode is still running when a test cancels it. The devshell's
 * ffmpeg 7.1 keeps encoding after SIGTERM, so the local cancel test goes through the TERM -> 5 s ->
 * KILL path.
 */
private val SLOW = Preset("slow", FAST.args + listOf("-vf", "realtime"))

/** Real-time but stops after 4 s of output, so a re-attach finishes quickly. */
private val SLOW_SHORT = Preset("slow-short", SLOW.args + listOf("-t", "4"))

private fun ffmpeg(vararg args: String) {
    val p =
        ProcessBuilder(listOf("ffmpeg", "-hide_banner", "-loglevel", "error", "-y") + args)
            .redirectErrorStream(true)
            .start()
    val out = p.inputStream.bufferedReader().readText()
    check(p.waitFor() == 0) { "ffmpeg failed: $out" }
}

private fun lavfiClip(
    target: File,
    seconds: Int,
) {
    target.parentFile.mkdirs()
    ffmpeg(
        "-f",
        "lavfi",
        "-i",
        "testsrc=size=320x240:rate=30:duration=$seconds",
        "-f",
        "lavfi",
        "-i",
        "sine=frequency=440:duration=$seconds",
        "-c:v",
        "libx264",
        "-preset",
        "ultrafast",
        "-c:a",
        "aac",
        "-shortest",
        target.path,
    )
}

private suspend fun alive(pid: Long): Boolean = LocalRunner().run(listOf("kill", "-0", pid.toString())).exitCode == 0

/**
 * Cancels [run] and returns the ms until [isAlive] turns false (capped at 15 s), then joins [run].
 */
private suspend fun cancelAndTimeDeath(
    run: kotlinx.coroutines.Job,
    isAlive: suspend () -> Boolean,
): Long {
    val t0 = System.currentTimeMillis()
    run.cancel()
    while (isAlive() && System.currentTimeMillis() - t0 < 15_000) {
        kotlinx.coroutines.delay(
            50.milliseconds,
        )
    }
    val elapsed = System.currentTimeMillis() - t0
    run.join()
    return elapsed
}

private fun killPid(pid: Long?) {
    if (pid != null) ProcessHandle.of(pid).ifPresent { it.destroyForcibly() }
}

/** Delegates to [delegate]; [hook] may intercept a call by returning a result or throwing. */
private class SeamRunner(
    private val delegate: CommandRunner,
    private val hook: suspend (List<String>) -> CommandResult? = { null },
) : CommandRunner {
    override val machine: Machine
        get() = delegate.machine

    override suspend fun run(cmd: Cmd): CommandResult = hook(cmd.argv) ?: delegate.run(cmd)

    override fun start(cmd: Cmd): RunningProcess = delegate.start(cmd)
}

private fun isStatusCall(args: List<String>) = args.size == 3 && args[0] == "sh" && "STATUS:" in args[2]

private fun isLaunchCall(args: List<String>) = args.size == 3 && args[0] == "sh" && "nohup" in args[2]

/** Waits up to [timeoutMs] for [pid] to die; true if it did. */
private suspend fun diesWithin(
    pid: Long,
    timeoutMs: Long = 5_000,
): Boolean {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (alive(pid)) {
        if (System.currentTimeMillis() >= deadline) return false
        kotlinx.coroutines.delay(50.milliseconds)
    }
    return true
}

/**
 * Runs phases until the job rests somewhere other than a phase boundary (Staged, or Encoded without
 * an error).
 */
private suspend fun JobRunner.runToRest(
    job: Job,
    onProgress: (JobProgress) -> Unit,
    userCancelled: () -> Boolean,
): Job {
    var j = execute(job, onProgress, userCancelled)
    while (j.state == JobState.Staged || (j.state == JobState.Encoded && j.error == null)) {
        j =
            execute(j, onProgress, userCancelled)
    }
    return j
}

/**
 * A worker that isn't the source machine, served locally: commands run on this machine and
 * [localCopy] copies.
 */
private val FAKE = Machine.Remote("fake")

private val localCopy: suspend (String, Location, Location, Boolean, (Double?) -> Unit) -> Unit =
    { _, from, to, move, _ ->
        withContext(Dispatchers.IO) {
            File(to.path).parentFile.mkdirs()
            File(from.path).copyTo(File(to.path), overwrite = true)
            if (move) File(from.path).delete()
        }
    }

private data class EncodeCall(
    val machine: Machine,
    val preset: String,
    val pixelRate: Double?,
    val byteRate: Double?,
)

private class RecordingPerf : PerfRecorder {
    val encodes = CopyOnWriteArrayList<EncodeCall>()
    val transfers = CopyOnWriteArrayList<Triple<Machine, Machine, Double>>()
    val ratios = CopyOnWriteArrayList<Pair<String, Double>>()
    val live = java.util.concurrent.ConcurrentHashMap<String, Double>()

    override fun encode(
        machine: Machine,
        preset: String,
        pixelRate: Double?,
        byteRate: Double?,
    ) {
        encodes += EncodeCall(machine, preset, pixelRate, byteRate)
    }

    override fun transfer(
        from: Machine,
        to: Machine,
        bytesPerSec: Double,
    ) {
        transfers += Triple(from, to, bytesPerSec)
    }

    override fun live(
        key: String,
        from: Machine,
        to: Machine,
        bytesPerSec: Double?,
    ) {
        if (bytesPerSec == null) live.remove(key) else live[key] = bytesPerSec
    }

    override fun outRatio(
        preset: String,
        ratio: Double,
    ) {
        ratios += preset to ratio
    }
}

private class Env(
    val dir: File,
    sources: Map<String, File>,
    ctl: Path,
) {
    val registry = MachineRegistry(ctl)
    val settings =
        SettingsStore(dir.toPath().resolve("settings.json")).also { s ->
            s.update {
                it.copy(
                    machines =
                        listOf(
                            MachineSettings(Machine.Local, tempDir = "tmp-home/tc"),
                            MachineSettings(FAKE, tempDir = "tmp-home/tc"),
                        ),
                )
            }
        }
    val store = JobStore(dir.toPath().resolve("jobs.json"))
    val home: String = dir.path
    val caps =
        Capabilities(
            home,
            ffmpeg = true,
            ffprobe = true,
            rsync = true,
            gnuFind = true,
            encoders = emptySet(),
        )
    val hopRoot = File(dir, "hop")
    val inputs =
        sources.mapValues { [name, f] ->
            File(dir, "src/$name").also {
                it.parentFile.mkdirs()
                f.copyTo(it)
            }
        }
    val seen = CopyOnWriteArrayList<JobProgress>()

    fun runner(
        runnerFor: (Machine) -> CommandRunner = { m ->
            if (m == FAKE) LocalRunner() else registry.runner(m)
        },
        pollIntervalMs: Long = 200,
        maxBackoffMs: Long = 800,
        stageOutRetryMs: Long = 2_000,
        perf: PerfRecorder = PerfRecorder.None,
    ) = JobRunner(
        registry = registry,
        settings = settings,
        store = store,
        capabilities = { caps },
        hopDirFor = { File(hopRoot, it).path },
        runnerFor = runnerFor,
        pollIntervalMs = pollIntervalMs,
        maxBackoffMs = maxBackoffMs,
        stageOutRetryMs = stageOutRetryMs,
        perf = perf,
    )

    fun job(
        input: File,
        preset: Preset = FAST,
        output: File = File(dir, "out/${input.name}"),
    ) = Job(
        id = UUID.randomUUID().toString(),
        source = Location(Machine.Local, input.path),
        worker = Machine.Local,
        preset = preset,
        output = Location(Machine.Local, output.path),
        createdAt = System.currentTimeMillis(),
    ).also(store::upsert)

    /** Source here, worker [FAKE]: the job is staged in and out. */
    fun pulledJob(
        input: File,
        preset: Preset = FAST,
    ) = job(input, preset).copy(worker = FAKE).also(store::upsert)

    fun jobDir(job: Job) = File("$home/tmp-home/tc/${job.id}")

    /**
     * A local worker keeps its output in the job dir until the review ends; it matches the final
     * output.
     */
    fun keptForReview(job: Job) {
        val copy =
            File(
                store
                    .get(job.id)
                    .shouldNotBeNull()
                    .reviewCopy
                    .shouldNotBeNull(),
            )
        copy.parentFile shouldBe jobDir(job)
        copy.readBytes().contentEquals(File(job.output.path).readBytes()) shouldBe true
    }

    fun record(p: JobProgress) {
        seen += p
    }

    suspend fun streams(f: File) =
        Ffprobe(registry, settings)
            .probe(Location(Machine.Local, f.path))
            .getOrThrow()
            .streams.size
}

class JobRunnerSpec :
    FunSpec({
        val root = tempdir()
        val clips = File(root, "clips")
        val shortClip = File(clips, "short.mkv")
        val longClip = File(clips, "long.mkv")

        beforeSpec {
            lavfiClip(shortClip, 2)
            lavfiClip(longClip, 120)
        }

        // One short control dir: ssh ControlPath sockets must stay under the 108-byte unix socket
        // limit.
        val ctl by lazy {
            Files.createTempDirectory(
                "jr",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")),
            )
        }

        fun env(vararg sources: Pair<String, File>) = Env(File(root, UUID.randomUUID().toString()).apply { mkdirs() }, sources.toMap(), ctl)

        afterSpec {
            for ([h, os] in REMOTE_HOSTS) {
                if (h == null) continue
                val runner = SshRunner(h, ctl)
                val cmds = RemoteCommands.of(os)
                val probe = runner.run(cmds.capabilityProbe(MachineSettings(Machine.Remote(h))))
                if (probe.ok) {
                    runner.run(
                        cmds.removeTree(Capabilities.parse(probe.stdout).resolve(REMOTE_TEMP)),
                    )
                }
            }
            ctl.toFile().deleteRecursively()
        }

        test("happy path with a hostile name: AwaitingReview, output in place, kept for review") {
            val name = $$"it's a $test \"x\".mkv"
            val e = env(name to shortClip)
            val input = e.inputs.getValue(name)
            val job = e.job(input)
            val result = e.runner().runToRest(job, e::record) { false }

            result.state shouldBe JobState.AwaitingReview
            result.encodePid shouldBe null
            result.finishedAt.shouldNotBeNull()
            val started = result.encodeStartedAt.shouldNotBeNull()
            result.encodeEndedAt.shouldNotBeNull() shouldBeGreaterThanOrEqual started
            e.store.get(job.id) shouldBe result
            val out = File(job.output.path)
            out.exists() shouldBe true
            e.streams(out) shouldBe 2
            e.keptForReview(job)
            input.exists() shouldBe true
            out.parentFile
                .listFiles()!!
                .filter { ".partial" in it.name }
                .shouldBeEmpty()
            e.seen.any { it.phase == JobState.Encoding && (it.fraction ?: 0.0) > 0.0 } shouldBe true
            result.log.any { "Stream mapping" in it } shouldBe true
        }

        test("builder limited to FLAC converts the FLAC track to Opus and copies the AAC one") {
            val clip = File(clips, "flac-aac.mkv")
            if (!clip.exists()) {
                ffmpeg(
                    "-f",
                    "lavfi",
                    "-i",
                    "testsrc=size=160x120:rate=10:duration=1",
                    "-f",
                    "lavfi",
                    "-i",
                    "sine=frequency=440:duration=1",
                    "-map",
                    "0:v",
                    "-map",
                    "1:a",
                    "-map",
                    "1:a",
                    "-c:v",
                    "libx264",
                    "-preset",
                    "ultrafast",
                    "-c:a:0",
                    "aac",
                    "-c:a:1",
                    "flac",
                    "-shortest",
                    clip.path,
                )
            }
            val e = env("in.mkv" to clip)
            val preset =
                Preset.fromBuilder(
                    "flac",
                    PresetBuilder(
                        video = VideoCodec.COPY,
                        audio = AudioCodec.OPUS,
                        audioBitrateK = 96,
                        audioFrom = setOf(AudioSource.FLAC),
                    ),
                )
            val job = e.job(e.inputs.getValue("in.mkv"), preset)
            val result = e.runner().runToRest(job, e::record) { false }

            result.state shouldBe JobState.AwaitingReview
            result.encodeArgs.shouldNotBeNull() shouldContain "-c:a:1"
            val out =
                Ffprobe(e.registry, e.settings)
                    .probe(Location(Machine.Local, job.output.path))
                    .getOrThrow()
            out.streams.filter { it.codecType == "audio" }.map { it.codecName } shouldBe
                listOf("aac", "opus")
        }

        test("removeAudio drops the picked audio track and copies the rest") {
            val clip = File(clips, "two-audio.mkv")
            if (!clip.exists()) {
                ffmpeg(
                    "-f",
                    "lavfi",
                    "-i",
                    "testsrc=size=160x120:rate=10:duration=1",
                    "-f",
                    "lavfi",
                    "-i",
                    "sine=frequency=440:duration=1",
                    "-map",
                    "0:v",
                    "-map",
                    "1:a",
                    "-map",
                    "1:a",
                    "-c:v",
                    "libx264",
                    "-preset",
                    "ultrafast",
                    "-c:a:0",
                    "aac",
                    "-c:a:1",
                    "flac",
                    "-metadata:s:a:1",
                    "language=jpn",
                    "-shortest",
                    clip.path,
                )
            }
            val e = env("in.mkv" to clip)
            val job = e.job(e.inputs.getValue("in.mkv"), Preset.removeAudio("drop jpn", listOf(1)))
            val result = e.runner().runToRest(job, e::record) { false }

            result.state shouldBe JobState.AwaitingReview
            val out =
                Ffprobe(e.registry, e.settings)
                    .probe(Location(Machine.Local, job.output.path))
                    .getOrThrow()
            out.streams.map { it.codecType to it.codecName } shouldBe
                listOf("video" to "h264", "audio" to "aac")
        }

        test(
            "Review Focus 4: ffmpeg failure -> Failed with stderr tail, job dir gone, input kept",
        ) {
            val e = env("in.mkv" to shortClip)
            val input = e.inputs.getValue("in.mkv")
            val job = e.job(input, Preset("bad", listOf("-c:v", "doesnotexist")))
            val result = e.runner().runToRest(job, e::record) { false }

            result.state shouldBe JobState.Failed
            result.error.shouldNotBeNull() shouldContain "ffmpeg exited"
            result.log.shouldNotBeEmpty()
            e.store.get(job.id)!!.state shouldBe JobState.Failed
            e.jobDir(job).exists() shouldBe false
            input.exists() shouldBe true
            File(job.output.path).exists() shouldBe false
        }

        test(
            "Review Focus 3: output created after enqueue is not overwritten; the encode is kept until it can be moved in",
        ) {
            val e = env("in.mkv" to shortClip)
            val input = e.inputs.getValue("in.mkv")
            val job = e.job(input)
            val out =
                File(job.output.path).apply {
                    parentFile.mkdirs()
                    writeBytes(byteArrayOf(1, 2, 3))
                }
            val kept = e.runner().runToRest(job, e::record) { false }

            kept.state shouldBe JobState.Encoded
            kept.encodePid.shouldNotBeNull()
            kept.error.shouldNotBeNull() shouldBe
                "output exists: ${out.path} — move or delete it; retrying automatically"
            e.store.get(job.id) shouldBe kept
            out.readBytes().toList() shouldBe listOf<Byte>(1, 2, 3)
            File(e.jobDir(job), "out.mkv").exists() shouldBe true
            out.parentFile
                .listFiles()!!
                .filter { ".partial" in it.name }
                .shouldBeEmpty()
            input.exists() shouldBe true

            out.delete()
            val result = e.runner().runToRest(kept, e::record) { false }
            result.state shouldBe JobState.AwaitingReview
            result.error shouldBe null
            e.streams(out) shouldBe 2
            e.keptForReview(job)
        }

        test(
            "mv -n skipped by a file that appeared meanwhile: flag cleared before the partial goes, a crash there adopts nothing",
        ) {
            val e = env("in.mkv" to shortClip)
            val job = e.job(e.inputs.getValue("in.mkv"))
            val out = File(job.output.path)
            val partial = JobRunner.partialPath(job.output.path)
            val jobsFile = e.dir.toPath().resolve("jobs.json")
            val atCrash = File(e.dir, "jobs-at-crash.json")
            var mvRan = false
            val runner =
                e.runner(
                    runnerFor = { m ->
                        val real = e.registry.runner(m)
                        SeamRunner(real) { args ->
                            when {
                                args.take(2) == listOf("mv", "-n") -> {
                                    out.writeBytes(byteArrayOf(1, 2, 3))
                                    mvRan = true
                                    null
                                }

                                mvRan &&
                                    args == listOf("rm", "-f", "--", partial) &&
                                    !atCrash.exists() -> {
                                    real.run(args).also { Files.copy(jobsFile, atCrash.toPath()) }
                                }

                                else -> {
                                    null
                                }
                            }
                        }
                    },
                )
            val kept = runner.runToRest(job, e::record) { false }

            kept.state shouldBe JobState.Encoded
            kept.error.shouldNotBeNull() shouldStartWith "output exists: ${out.path}"
            out.readBytes().toList() shouldBe listOf<Byte>(1, 2, 3)
            File(e.jobDir(job), "out.mkv").exists() shouldBe true
            File(partial).exists() shouldBe false

            // The app dies right after the partial was removed: reload what was persisted then and
            // re-attach.
            Files.copy(
                atCrash.toPath(),
                jobsFile,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            )
            val crashed = JobStore(jobsFile).get(job.id)!!
            crashed.finalMoveStarted shouldBe false
            val again = e.runner().runToRest(crashed, e::record) { false }
            again.state shouldBe JobState.Encoded
            out.readBytes().toList() shouldBe listOf<Byte>(1, 2, 3)
            File(e.jobDir(job), "out.mkv").exists() shouldBe true
        }

        test("final mv failing outright keeps the encode for a retry") {
            val e = env("in.mkv" to shortClip)
            val job = e.job(e.inputs.getValue("in.mkv"))
            val runner =
                e.runner(
                    runnerFor = { m ->
                        SeamRunner(e.registry.runner(m)) { args ->
                            if (args.take(2) == listOf("mv", "-n")) {
                                CommandResult(1, "", "mv: cannot move: Permission denied")
                            } else {
                                null
                            }
                        }
                    },
                )
            val kept = runner.runToRest(job, e::record) { false }

            kept.state shouldBe JobState.Encoded
            kept.encodePid.shouldNotBeNull()
            kept.error shouldBe
                "final move failed: mv: cannot move: Permission denied — retrying automatically"
            kept.finalMoveStarted shouldBe false
            File(e.jobDir(job), "out.mkv").exists() shouldBe true
            File(job.output.path)
                .parentFile
                .listFiles()!!
                .filter { ".partial" in it.name }
                .shouldBeEmpty()

            e.runner().runToRest(kept, e::record) { false }.state shouldBe JobState.AwaitingReview
            e.streams(File(job.output.path)) shouldBe 2
        }

        test(
            "a non-transport exception during stage-out (disk full) keeps the encode instead of deleting it",
        ) {
            val e = env("in.mkv" to shortClip)
            val job = e.job(e.inputs.getValue("in.mkv"))
            var calls = 0
            val runner = e.runner(stageOutRetryMs = 20)
            runner.copy = { _, _, _, _, _ ->
                calls++
                throw IOException("No space left on device")
            }
            val kept = runner.runToRest(job, e::record) { false }

            calls shouldBe 5
            kept.state shouldBe JobState.Encoded
            kept.encodePid.shouldNotBeNull()
            kept.error.shouldNotBeNull() shouldContain "No space left on device"
            File(e.jobDir(job), "out.mkv").exists() shouldBe true
        }

        test("user cancel kills ffmpeg, removes the job dir and persists Cancelled") {
            val e = env("long.mkv" to longClip)
            val job = e.job(e.inputs.getValue("long.mkv"), SLOW)
            val encoding = CompletableDeferred<Unit>()
            val runner = e.runner()
            val run =
                launch(Dispatchers.Default) {
                    runner.runToRest(
                        job,
                        { p ->
                            e.record(p)
                            if (p.phase == JobState.Encoding) encoding.complete(Unit)
                        },
                    ) {
                        true
                    }
                }
            var pid: Long? = null
            try {
                withTimeout(30_000.milliseconds) { encoding.await() }
                pid =
                    e.store
                        .get(job.id)!!
                        .encodePid
                        .shouldNotBeNull()
                alive(pid) shouldBe true
                val pidOf = pid
                (cancelAndTimeDeath(run) { alive(pidOf) } < 6_000) shouldBe true
                e.jobDir(job).exists() shouldBe false
                val saved = e.store.get(job.id)!!
                saved.state shouldBe JobState.Cancelled
                saved.cleanupPending shouldBe false
                File(job.output.path).exists() shouldBe false
            } finally {
                run.cancel()
                killPid(pid)
            }
        }

        test("shutdown leaves the encode running; re-attach completes it") {
            val e = env("long.mkv" to longClip)
            val job = e.job(e.inputs.getValue("long.mkv"), SLOW_SHORT)
            val encoding = CompletableDeferred<Unit>()
            val runner = e.runner()
            val run =
                launch(Dispatchers.Default) {
                    runner.runToRest(
                        job,
                        { p ->
                            e.record(p)
                            if (p.phase == JobState.Encoding) encoding.complete(Unit)
                        },
                    ) {
                        false
                    }
                }
            var pid: Long? = null
            try {
                withTimeout(30_000.milliseconds) { encoding.await() }
                run.cancelAndJoin()
                val saved = e.store.get(job.id)!!
                pid = saved.encodePid.shouldNotBeNull()
                saved.state shouldBe JobState.Encoding
                val started = saved.encodeStartedAt.shouldNotBeNull()
                alive(pid) shouldBe true
                e.jobDir(job).exists() shouldBe true

                val result = e.runner().runToRest(saved, e::record) { false }
                result.state shouldBe JobState.AwaitingReview
                // A re-attach keeps the original start.
                result.encodeStartedAt shouldBe started
                result.encodeEndedAt.shouldNotBeNull()
                File(job.output.path).exists() shouldBe true
                e.keptForReview(job)
            } finally {
                run.cancel()
                killPid(pid)
            }
        }

        test("re-attach to a process that vanished without exit.code -> Failed (disappeared)") {
            val e = env("in.mkv" to shortClip)
            val base = e.job(e.inputs.getValue("in.mkv"))
            val jobDir = e.jobDir(base).apply { mkdirs() }
            val dead = ProcessBuilder("true").start().also { it.waitFor() }.pid()
            val job =
                base.copy(
                    state = JobState.Encoding,
                    workerJobDir = jobDir.path,
                    encodePid = dead,
                    inputDurationSec = 2.0,
                )
            e.store.upsert(job)
            val result = e.runner().runToRest(job, e::record) { false }

            result.state shouldBe JobState.Failed
            result.error.shouldNotBeNull() shouldContain "disappeared"
            jobDir.exists() shouldBe false
        }

        test("status failures report reconnecting and the job still completes") {
            val e = env("in.mkv" to shortClip)
            val job = e.job(e.inputs.getValue("in.mkv"))
            var failures = 0
            val runner =
                e.runner(
                    runnerFor = { m ->
                        SeamRunner(e.registry.runner(m)) { args ->
                            if (isStatusCall(args) && failures < 2) {
                                failures++
                                throw IOException("connection lost")
                            }
                            null
                        }
                    },
                )
            val result = runner.runToRest(job, e::record) { false }

            failures shouldBe 2
            e.seen.any { it.reconnecting } shouldBe true
            result.state shouldBe JobState.AwaitingReview
        }

        test("shutdown before the encode starts requeues with runtime fields cleared") {
            val e = env("in.mkv" to shortClip)
            val job = e.job(e.inputs.getValue("in.mkv"))
            val blocked = CompletableDeferred<Unit>()
            val runner =
                e.runner(
                    runnerFor = { m ->
                        SeamRunner(e.registry.runner(m)) { args ->
                            if (args.first() == "mkdir") {
                                blocked.complete(Unit)
                                awaitCancellation()
                            }
                            null
                        }
                    },
                )
            val run = launch(Dispatchers.Default) { runner.runToRest(job, e::record) { false } }
            withTimeout(10_000.milliseconds) { blocked.await() }
            run.cancelAndJoin()
            val saved = e.store.get(job.id)!!
            saved.state shouldBe JobState.Queued
            saved.workerJobDir shouldBe null
            saved.encodePid shouldBe null
            saved.hopDir shouldBe null
            saved.partialOutput shouldBe null
        }

        test(
            "user cancel with the worker unreachable -> Cancelled + cleanupPending; cleanupInterrupted finishes later",
        ) {
            val e = env("long.mkv" to longClip)
            val job = e.job(e.inputs.getValue("long.mkv"), SLOW)
            val offline =
                java.util.concurrent.atomic
                    .AtomicBoolean(false)
            val runnerFor: (Machine) -> CommandRunner = { m ->
                SeamRunner(e.registry.runner(m)) {
                    if (offline.get()) throw IOException("no route to host") else null
                }
            }
            val encoding = CompletableDeferred<Unit>()
            val run =
                launch(Dispatchers.Default) {
                    e.runner(runnerFor).runToRest(
                        job,
                        { p -> if (p.phase == JobState.Encoding) encoding.complete(Unit) },
                    ) {
                        true
                    }
                }
            var pid: Long? = null
            try {
                withTimeout(30_000.milliseconds) { encoding.await() }
                pid =
                    e.store
                        .get(job.id)!!
                        .encodePid
                        .shouldNotBeNull()
                offline.set(true)
                run.cancelAndJoin()
                val saved = e.store.get(job.id)!!
                saved.state shouldBe JobState.Cancelled
                saved.cleanupPending shouldBe true
                saved.encodePid shouldBe pid
                alive(pid) shouldBe true

                e.runner(runnerFor).cleanupInterrupted(saved)
                e.store.get(job.id)!!.let {
                    it.cleanupPending shouldBe true
                    it.error.shouldNotBeNull() shouldStartWith "cleanup pending: local offline"
                }

                offline.set(false)
                e.runner(runnerFor).cleanupInterrupted(e.store.get(job.id)!!)
                val cleaned = e.store.get(job.id)!!
                cleaned.cleanupPending shouldBe false
                cleaned.error shouldBe null
                alive(pid) shouldBe false
                e.jobDir(job).exists() shouldBe false
            } finally {
                run.cancel()
                killPid(pid)
            }
        }

        test(
            "launch reports failure after ffmpeg started: the owned encode is killed, then the job dir removed",
        ) {
            val e = env("long.mkv" to longClip)
            val job = e.job(e.inputs.getValue("long.mkv"), SLOW)
            var pid: Long? = null
            val runner =
                e.runner(
                    runnerFor = { m ->
                        val real = e.registry.runner(m)
                        SeamRunner(real) { args ->
                            if (isLaunchCall(args)) {
                                pid =
                                    Regex("""PID:(\d+)""")
                                        .find(real.run(args).stdout)!!
                                        .groupValues[1]
                                        .toLong()
                                CommandResult(1, "", "encoder did not start")
                            } else {
                                null
                            }
                        }
                    },
                )
            try {
                val result = runner.runToRest(job, e::record) { false }
                val started = pid.shouldNotBeNull()
                result.state shouldBe JobState.Failed
                result.error shouldBe "could not start ffmpeg: encoder did not start"
                result.cleanupPending shouldBe false
                diesWithin(started) shouldBe true
                e.jobDir(job).exists() shouldBe false
            } finally {
                killPid(pid)
            }
        }

        test(
            "launch loses the worker after ffmpeg started: cleanupPending, nothing deleted; a later cleanup kills it",
        ) {
            val e = env("long.mkv" to longClip)
            val job = e.job(e.inputs.getValue("long.mkv"), SLOW)
            val offline =
                java.util.concurrent.atomic
                    .AtomicBoolean(false)
            val runnerFor: (Machine) -> CommandRunner = { m ->
                val real = e.registry.runner(m)
                SeamRunner(real) { args ->
                    if (offline.get()) throw IOException("no route to host")
                    if (isLaunchCall(args)) {
                        real.run(args)
                        offline.set(true)
                        throw IOException("connection reset")
                    }
                    null
                }
            }
            var pid: Long? = null
            try {
                val result = e.runner(runnerFor).runToRest(job, e::record) { false }
                pid = File(e.jobDir(job), "ffmpeg.pid").readText().trim().toLong()
                result.state shouldBe JobState.Failed
                result.error.shouldNotBeNull() shouldStartWith "could not start ffmpeg"
                result.cleanupPending shouldBe true
                e.store.get(job.id) shouldBe result
                e.jobDir(job).exists() shouldBe true
                alive(pid) shouldBe true

                offline.set(false)
                e.runner(runnerFor).cleanupInterrupted(e.store.get(job.id)!!)
                diesWithin(pid) shouldBe true
                e.jobDir(job).exists() shouldBe false
                e.store.get(job.id)!!.cleanupPending shouldBe false
            } finally {
                killPid(pid)
            }
        }

        test("cleanupInterrupted removes job dir, hop dir, partial and kills the saved pid") {
            val e = env("in.mkv" to shortClip)
            val base = e.job(e.inputs.getValue("in.mkv"))
            val jobDir =
                e.jobDir(base).apply {
                    mkdirs()
                    File(this, "out.mkv").writeText("x")
                }
            val hop =
                File(e.hopRoot, base.id).apply {
                    mkdirs()
                    File(this, "in.mkv").writeText("x")
                }
            val partial =
                File(e.dir, "out/.in.partial.mkv").apply {
                    parentFile.mkdirs()
                    writeText("x")
                }
            // Its command line contains the job dir, like a real encode's.
            val sleeper = ProcessBuilder("tail", "-f", File(jobDir, "out.mkv").path).start()
            try {
                val job =
                    base.copy(
                        state = JobState.Interrupted,
                        workerJobDir = jobDir.path,
                        hopDir = hop.path,
                        partialOutput = partial.path,
                        encodePid = sleeper.pid(),
                        cleanupPending = true,
                    )
                e.store.upsert(job)
                e.runner().cleanupInterrupted(job)

                jobDir.exists() shouldBe false
                hop.exists() shouldBe false
                partial.exists() shouldBe false
                sleeper.waitFor(5, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
                e.store.get(job.id)!!.cleanupPending shouldBe false
            } finally {
                sleeper.destroyForcibly()
            }
        }

        test("cleanupInterrupted never signals a pid whose command line lacks the job dir") {
            val e = env("in.mkv" to shortClip)
            val base = e.job(e.inputs.getValue("in.mkv"))
            val jobDir = e.jobDir(base).apply { mkdirs() }
            val stranger = ProcessBuilder("sleep", "30").start()
            try {
                val job =
                    base.copy(
                        state = JobState.Interrupted,
                        workerJobDir = jobDir.path,
                        encodePid = stranger.pid(),
                    )
                e.store.upsert(job)
                e.runner().cleanupInterrupted(job)
                stranger.isAlive shouldBe true
                jobDir.exists() shouldBe false
                e.store.get(job.id)!!.cleanupPending shouldBe false
            } finally {
                stranger.destroyForcibly()
            }
        }

        test(
            "re-attach to a recycled pid (live, but not our encode) -> Failed (disappeared), stranger untouched",
        ) {
            val e = env("in.mkv" to shortClip)
            val base = e.job(e.inputs.getValue("in.mkv"))
            val jobDir = e.jobDir(base).apply { mkdirs() }
            val stranger = ProcessBuilder("sleep", "30").start()
            try {
                val job =
                    base.copy(
                        state = JobState.Encoding,
                        workerJobDir = jobDir.path,
                        encodePid = stranger.pid(),
                    )
                e.store.upsert(job)
                val result = e.runner().runToRest(job, e::record) { false }
                result.state shouldBe JobState.Failed
                result.error.shouldNotBeNull() shouldContain "disappeared"
                stranger.isAlive shouldBe true
            } finally {
                stranger.destroyForcibly()
            }
        }

        test("cleanupInterrupted keeps a state change made while it ran (e.g. an Accept)") {
            val e = env("in.mkv" to shortClip)
            val base = e.job(e.inputs.getValue("in.mkv"))
            val jobDir = e.jobDir(base).apply { mkdirs() }
            val job =
                base.copy(
                    state = JobState.AwaitingReview,
                    workerJobDir = jobDir.path,
                    cleanupPending = true,
                    finishedAt = 1L,
                )
            e.store.upsert(job)
            val runner =
                e.runner(
                    runnerFor = { m ->
                        SeamRunner(e.registry.runner(m)) { args ->
                            if (args.take(2) == listOf("rm", "-rf")) {
                                e.store.upsert(
                                    e.store.get(job.id)!!.copy(state = JobState.Accepted),
                                )
                            }
                            null
                        }
                    },
                )
            runner.cleanupInterrupted(job)
            e.store.get(job.id)!!.let {
                it.state shouldBe JobState.Accepted
                it.cleanupPending shouldBe false
            }
            jobDir.exists() shouldBe false
        }

        test("cleanupInterrupted does not re-add a job removed from the store") {
            val e = env("in.mkv" to shortClip)
            val base = e.job(e.inputs.getValue("in.mkv"))
            val jobDir = e.jobDir(base).apply { mkdirs() }
            val job =
                base.copy(
                    state = JobState.Cancelled,
                    workerJobDir = jobDir.path,
                    cleanupPending = true,
                )
            e.store.remove(job.id)
            e.runner().cleanupInterrupted(job)
            jobDir.exists() shouldBe false
            e.store.get(job.id) shouldBe null
        }

        test("stage-out transfer failures are retried with reconnecting progress, then succeed") {
            val e = env("in.mkv" to shortClip)
            val job = e.job(e.inputs.getValue("in.mkv"))
            val real = Transfer(e.registry, { true }, { File(e.hopRoot, it).path })
            var calls = 0
            val runner = e.runner(stageOutRetryMs = 50)
            runner.copy = { id, from, to, move, p ->
                if (++calls <= 2) {
                    File(to.path).apply {
                        parentFile.mkdirs()
                        writeText("half")
                    }
                    throw TransferException("connection reset")
                }
                real.copy(id, from, to, move, p)
            }
            val result = runner.runToRest(job, e::record) { false }

            calls shouldBe 3
            e.seen.any { it.phase == JobState.StagingOut && it.reconnecting } shouldBe true
            result.state shouldBe JobState.AwaitingReview
            e.streams(File(job.output.path)) shouldBe 2
            File(job.output.path)
                .parentFile
                .listFiles()!!
                .filter { ".partial" in it.name }
                .shouldBeEmpty()
        }

        test(
            "stage-out still failing after 5 attempts keeps the encode: Encoded + pid, job dir kept; re-run completes",
        ) {
            val e = env("in.mkv" to shortClip)
            val job = e.job(e.inputs.getValue("in.mkv"))
            var calls = 0
            val runner = e.runner(stageOutRetryMs = 20)
            runner.copy = { _, _, to, _, _ ->
                calls++
                File(to.path).apply {
                    parentFile.mkdirs()
                    writeText("half")
                }
                throw TransferException("connection reset")
            }
            val kept = runner.runToRest(job, e::record) { false }

            calls shouldBe 5
            kept.state shouldBe JobState.Encoded
            kept.encodePid.shouldNotBeNull()
            kept.error.shouldNotBeNull() shouldContain "stage out failed"
            e.store.get(job.id) shouldBe kept
            File(e.jobDir(job), "out.mkv").exists() shouldBe true
            File(job.output.path)
                .parentFile
                .listFiles()!!
                .filter { ".partial" in it.name }
                .shouldBeEmpty()
            e.seen.any { it.phase == JobState.StagingOut && it.reconnecting } shouldBe true

            val result = e.runner().runToRest(kept, e::record) { false }
            result.state shouldBe JobState.AwaitingReview
            result.error shouldBe null
            e.streams(File(job.output.path)) shouldBe 2
            e.keptForReview(job)
        }

        test("source unreachable during stage-out checks is retried; the encode is not deleted") {
            val e = env("in.mkv" to shortClip)
            val job = e.job(e.inputs.getValue("in.mkv"))
            var failures = 0
            val runner =
                e.runner(
                    stageOutRetryMs = 20,
                    runnerFor = { m ->
                        SeamRunner(e.registry.runner(m)) { args ->
                            if (args.first() == "test" && failures < 2) {
                                failures++
                                throw IOException("no route to host")
                            }
                            null
                        }
                    },
                )
            val result = runner.runToRest(job, e::record) { false }

            failures shouldBe 2
            result.state shouldBe JobState.AwaitingReview
            e.streams(File(job.output.path)) shouldBe 2
            e.keptForReview(job)
        }

        test(
            "connection drops after mv -n ran: the retry sees the move went through -> AwaitingReview",
        ) {
            val e = env("in.mkv" to shortClip)
            val job = e.job(e.inputs.getValue("in.mkv"))
            var dropped = false
            val runner =
                e.runner(
                    stageOutRetryMs = 20,
                    runnerFor = { m ->
                        val real = e.registry.runner(m)
                        SeamRunner(real) { args ->
                            if (args.take(2) == listOf("mv", "-n") && !dropped) {
                                dropped = true
                                real.run(args)
                                throw IOException("connection reset after the remote command ran")
                            }
                            null
                        }
                    },
                )
            val result = runner.runToRest(job, e::record) { false }

            dropped shouldBe true
            result.state shouldBe JobState.AwaitingReview
            e.streams(File(job.output.path)) shouldBe 2
            e.keptForReview(job)
        }

        test(
            "local worker: AwaitingReview keeps the output for review and never removes the job dir",
        ) {
            val e = env("in.mkv" to shortClip)
            val job = e.job(e.inputs.getValue("in.mkv"))
            val rms = CopyOnWriteArrayList<List<String>>()
            val runner =
                e.runner(
                    runnerFor = { m ->
                        SeamRunner(e.registry.runner(m)) { args ->
                            if (args.take(2) == listOf("rm", "-rf")) rms += args
                            null
                        }
                    },
                )
            val result = runner.runToRest(job, e::record) { false }

            result.state shouldBe JobState.AwaitingReview
            result.cleanupPending shouldBe false
            rms.shouldBeEmpty()
            e.keptForReview(job)
            result.reviewInput shouldBe null // the worker read the source in place
        }

        test(
            "cleanupInterrupted (removing a job under review) deletes the review copy and clears it",
        ) {
            val e = env("in.mkv" to shortClip)
            val base = e.job(e.inputs.getValue("in.mkv"))
            val jobDir = e.jobDir(base).apply { mkdirs() }
            val copy = File(jobDir, "out.mkv").apply { writeText("x") }
            val staged = File(jobDir, "in.mkv").apply { writeText("x") }
            val job =
                base.copy(
                    state = JobState.AwaitingReview,
                    workerJobDir = jobDir.path,
                    reviewCopy = copy.path,
                    reviewInput = staged.path,
                    finishedAt = 1L,
                )
            e.store.upsert(job)
            e.runner().cleanupInterrupted(job)

            jobDir.exists() shouldBe false
            e.store.get(job.id)!!.let {
                it.state shouldBe JobState.AwaitingReview
                it.reviewCopy shouldBe null
                it.reviewInput shouldBe null
            }
        }

        test(
            "crash after the output was moved in: cleanupInterrupted removes the job dir, job stays AwaitingReview",
        ) {
            val e = env("in.mkv" to shortClip)
            val base = e.job(e.inputs.getValue("in.mkv"))
            val jobDir =
                e.jobDir(base).apply {
                    mkdirs()
                    File(this, "out.mkv").writeText("x")
                }
            val final =
                File(base.output.path).apply {
                    parentFile.mkdirs()
                    writeBytes(shortClip.readBytes())
                }
            val job =
                base.copy(
                    state = JobState.AwaitingReview,
                    workerJobDir = jobDir.path,
                    cleanupPending = true,
                    finishedAt = 1L,
                )
            e.store.upsert(job)
            e.runner().cleanupInterrupted(job)

            jobDir.exists() shouldBe false
            final.readBytes().contentEquals(shortClip.readBytes()) shouldBe true
            e.store.get(job.id)!!.let {
                it.state shouldBe JobState.AwaitingReview
                it.cleanupPending shouldBe false
            }
        }

        test(
            "shutdown during stage-out keeps the encode: persisted Encoded with pid, re-attach stages out again",
        ) {
            val e = env("in.mkv" to shortClip)
            val job = e.job(e.inputs.getValue("in.mkv"))
            val real = Transfer(e.registry, { true }, { File(e.hopRoot, it).path })
            val inStageOut = CompletableDeferred<Unit>()
            val runner = e.runner()
            // Same machine: stage-out copies (never moves) out of the job dir, so out.mkv survives
            // the shutdown.
            runner.copy = { id, from, to, move, p ->
                real.copy(id, from, to, move, p)
                inStageOut.complete(Unit)
                awaitCancellation()
            }
            val run = launch(Dispatchers.Default) { runner.runToRest(job, e::record) { false } }
            withTimeout(30_000.milliseconds) { inStageOut.await() }
            run.cancelAndJoin()

            val saved = e.store.get(job.id)!!
            saved.state shouldBe JobState.Encoded
            saved.encodePid.shouldNotBeNull()
            File(e.jobDir(job), "out.mkv").exists() shouldBe true
            File(job.output.path)
                .parentFile
                .listFiles()!!
                .filter { ".partial" in it.name }
                .shouldBeEmpty()

            val result = e.runner().runToRest(saved, e::record) { false }
            result.state shouldBe JobState.AwaitingReview
            e.streams(File(job.output.path)) shouldBe 2
            e.keptForReview(job)
        }

        test(
            "crash mid-copy during stage-out: reload as Encoded, stage-out replaces the stale partial",
        ) {
            val e = env("in.mkv" to shortClip)
            val base = e.job(e.inputs.getValue("in.mkv"))
            val jobDir = e.jobDir(base).apply { mkdirs() }
            shortClip.copyTo(File(jobDir, "out.mkv"))
            File(jobDir, "exit.code").writeText("0\n")
            val dead = ProcessBuilder("true").start().also { it.waitFor() }.pid()
            val partial =
                File(JobRunner.partialPath(base.output.path)).apply {
                    parentFile.mkdirs()
                    writeText("half")
                }
            e.store.upsert(
                base.copy(
                    state = JobState.StagingOut,
                    workerJobDir = jobDir.path,
                    encodePid = dead,
                    partialOutput = partial.path,
                    inputDurationSec = 2.0,
                ),
            )
            val reloaded = JobStore(e.dir.toPath().resolve("jobs.json")).get(base.id)!!
            reloaded.state shouldBe JobState.Encoded

            val result = e.runner().runToRest(reloaded, e::record) { false }
            result.state shouldBe JobState.AwaitingReview
            File(base.output.path).readBytes().contentEquals(shortClip.readBytes()) shouldBe true
            partial.exists() shouldBe false
            e.keptForReview(base)
        }

        test(
            "crash after mv -n but before AwaitingReview was saved: re-attach adopts the moved output",
        ) {
            val e = env("in.mkv" to shortClip)
            val base = e.job(e.inputs.getValue("in.mkv"))
            val jobDir = e.jobDir(base).apply { mkdirs() }
            shortClip.copyTo(File(jobDir, "out.mkv"))
            File(jobDir, "exit.code").writeText("0\n")
            val dead = ProcessBuilder("true").start().also { it.waitFor() }.pid()
            val final =
                File(base.output.path).apply {
                    parentFile.mkdirs()
                    writeBytes(shortClip.readBytes())
                }
            e.store.upsert(
                base.copy(
                    state = JobState.StagingOut,
                    workerJobDir = jobDir.path,
                    encodePid = dead,
                    partialOutput = JobRunner.partialPath(base.output.path),
                    inputDurationSec = 2.0,
                    finalMoveStarted = true,
                ),
            )
            val reloaded = JobStore(e.dir.toPath().resolve("jobs.json")).get(base.id)!!
            reloaded.state shouldBe JobState.Encoded
            reloaded.finalMoveStarted shouldBe true

            val result = e.runner().runToRest(reloaded, e::record) { false }
            result.state shouldBe JobState.AwaitingReview
            final.readBytes().contentEquals(shortClip.readBytes()) shouldBe true
            e.keptForReview(base)
        }

        test(
            "pulled job: stage-in phase ends Staged with the probed input in the job dir, no encode started",
        ) {
            val e = env("in.mkv" to shortClip)
            val job = e.pulledJob(e.inputs.getValue("in.mkv"))
            val r = e.runner().apply { copy = localCopy }
            val staged = r.execute(job, e::record) { false }

            staged.state shouldBe JobState.Staged
            staged.encodePid shouldBe null
            staged.inputDurationSec.shouldNotBeNull()
            File(e.jobDir(job), "in.mkv").readBytes().contentEquals(shortClip.readBytes()) shouldBe
                true
            File(e.jobDir(job), "out.mkv").exists() shouldBe false
            e.store.get(job.id) shouldBe staged
            e.seen.none { it.phase == JobState.Encoding } shouldBe true
        }

        test(
            "encode phase from Staged ends Encoded with pid and out.<ext> kept; stage-out phase reaches AwaitingReview",
        ) {
            val e = env("in.mkv" to shortClip)
            val job = e.pulledJob(e.inputs.getValue("in.mkv"))
            val r = e.runner().apply { copy = localCopy }
            val staged = r.execute(job, e::record) { false }

            val encoded = r.execute(staged, e::record) { false }
            encoded.state shouldBe JobState.Encoded
            encoded.encodePid.shouldNotBeNull()
            encoded.error shouldBe null
            e.store.get(job.id) shouldBe encoded
            File(e.jobDir(job), "out.mkv").exists() shouldBe true
            File(job.output.path).exists() shouldBe false

            val done = r.execute(encoded, e::record) { false }
            done.state shouldBe JobState.AwaitingReview
            e.streams(File(job.output.path)) shouldBe 2
            // Not a local worker: nothing is kept for review, the job dir is gone.
            e.jobDir(job).exists() shouldBe false
            done.reviewCopy shouldBe null
        }

        test(
            "a pulled job reports copy rates both ways, its encode speed and output ratio; stage-in saves the frame size",
        ) {
            val e = env("in.mkv" to shortClip)
            val input = e.inputs.getValue("in.mkv")
            val job = e.pulledJob(input).copy(inputSize = input.length()).also(e.store::upsert)
            val rec = RecordingPerf()
            // Every clock read is 6 s later: each copy takes 6 s, long enough to count as a sample.
            var clock = 0L
            val r =
                e.runner(perf = rec).apply {
                    copy = localCopy
                    monoMs = {
                        clock += 6_000
                        clock
                    }
                }
            val done = r.runToRest(job, e::record) { false }

            done.state shouldBe JobState.AwaitingReview
            done.inputWidth shouldBe 320
            done.inputHeight shouldBe 240
            rec.transfers.map { it.first to it.second } shouldBe
                listOf(Machine.Local to FAKE, FAKE to Machine.Local)
            rec.transfers[0].third shouldBe input.length() * 1000.0 / 6_000
            val (machine, preset, pixelRate, byteRate) = rec.encodes.single()
            machine shouldBe FAKE
            preset shouldBe FAST.name
            (pixelRate!! > 0) shouldBe true
            (byteRate!! > 0) shouldBe true
            rec.ratios.single().first shouldBe FAST.name
            rec.live shouldBe emptyMap()
        }

        test("a long copy reports its live rate while it runs and clears it after") {
            val e = env("in.mkv" to shortClip)
            val input = e.inputs.getValue("in.mkv")
            val job = e.pulledJob(input).copy(inputSize = 1_200_000).also(e.store::upsert)
            val rec = RecordingPerf()
            var clock = 0L
            var liveDuring: List<Double> = emptyList()
            val r =
                e.runner(perf = rec).apply {
                    monoMs = {
                        clock += 6_000
                        clock
                    }
                    copy = { id, from, to, move, p ->
                        p(0.25) // 6 s in: too early for a live rate
                        p(0.5) // 12 s in
                        liveDuring = rec.live.values.toList()
                        localCopy(id, from, to, move, p)
                    }
                }
            r.execute(job, e::record) { false }.state shouldBe JobState.Staged
            liveDuring shouldBe listOf(0.5 * 1_200_000 * 1000 / 12_000)
            rec.live shouldBe emptyMap()
        }

        test("a copy quicker than the sample minimum records no rate") {
            val e = env("in.mkv" to shortClip)
            val input = e.inputs.getValue("in.mkv")
            val job = e.pulledJob(input).copy(inputSize = input.length()).also(e.store::upsert)
            val rec = RecordingPerf()
            val r = e.runner(perf = rec).apply { copy = localCopy }
            r.execute(job, e::record) { false }.state shouldBe JobState.Staged
            rec.transfers.shouldBeEmpty()
        }

        test(
            "Review Focus 1: Staged job whose staged input vanished -> Failed 'staged input missing', no ffmpeg launched",
        ) {
            val e = env("in.mkv" to shortClip)
            val job = e.pulledJob(e.inputs.getValue("in.mkv"))
            var launches = 0
            val r =
                e
                    .runner(
                        runnerFor = { m ->
                            if (m == FAKE) {
                                SeamRunner(LocalRunner()) { args ->
                                    if (isLaunchCall(args)) launches++
                                    null
                                }
                            } else {
                                e.registry.runner(m)
                            }
                        },
                    ).apply { copy = localCopy }
            val staged = r.execute(job, e::record) { false }
            File(e.jobDir(job), "in.mkv").delete()

            val result = r.execute(staged, e::record) { false }
            result.state shouldBe JobState.Failed
            result.error.shouldNotBeNull() shouldContain "staged input missing"
            launches shouldBe 0
            e.jobDir(job).exists() shouldBe false
        }

        test(
            "Review Focus 5: shutdown at the start of an encode / stage-out phase leaves Staged / Encoded and their files",
        ) {
            val e = env("in.mkv" to shortClip)
            val job = e.pulledJob(e.inputs.getValue("in.mkv"))
            val staged = e.runner().apply { copy = localCopy }.execute(job, e::record) { false }
            val stagedInput = File(e.jobDir(job), "in.mkv")

            val blocked = CompletableDeferred<Unit>()
            val blocking =
                e
                    .runner(
                        runnerFor = { m ->
                            val real = if (m == FAKE) LocalRunner() else e.registry.runner(m)
                            SeamRunner(real) { args ->
                                if (args.firstOrNull() == "test") {
                                    blocked.complete(Unit)
                                    awaitCancellation()
                                }
                                null
                            }
                        },
                    ).apply { copy = localCopy }
            val run = launch(Dispatchers.Default) { blocking.execute(staged, e::record) { false } }
            withTimeout(10_000.milliseconds) { blocked.await() }
            run.cancelAndJoin()
            e.store.get(job.id) shouldBe staged
            stagedInput.exists() shouldBe true

            val encoded = e.runner().apply { copy = localCopy }.execute(staged, e::record) { false }
            encoded.state shouldBe JobState.Encoded
            val blocked2 = CompletableDeferred<Unit>()
            val blocking2 =
                e
                    .runner(
                        runnerFor = { m ->
                            val real = if (m == FAKE) LocalRunner() else e.registry.runner(m)
                            SeamRunner(real) { args ->
                                if (args.firstOrNull() == "test") {
                                    blocked2.complete(Unit)
                                    awaitCancellation()
                                }
                                null
                            }
                        },
                    ).apply { copy = localCopy }
            val run2 =
                launch(Dispatchers.Default) { blocking2.execute(encoded, e::record) { false } }
            withTimeout(10_000.milliseconds) { blocked2.await() }
            run2.cancelAndJoin()
            val saved = e.store.get(job.id)!!
            saved.state shouldBe JobState.Encoded
            saved.encodePid shouldBe encoded.encodePid
            File(e.jobDir(job), "out.mkv").exists() shouldBe true
            File(job.output.path)
                .parentFile
                .listFiles()
                .orEmpty()
                .filter { ".partial" in it.name }
                .shouldBeEmpty()

            e
                .runner()
                .apply { copy = localCopy }
                .execute(saved, e::record) { false }
                .state shouldBe
                JobState.AwaitingReview
        }

        test(
            "user cancel of an encode phase started from Staged kills ffmpeg and removes the job dir -> Cancelled",
        ) {
            val e = env("long.mkv" to longClip)
            val job = e.pulledJob(e.inputs.getValue("long.mkv"), SLOW_SHORT)
            val r = e.runner().apply { copy = localCopy }
            val staged = r.execute(job, e::record) { false }
            val encoding = CompletableDeferred<Unit>()
            val run =
                launch(Dispatchers.Default) {
                    r.execute(
                        staged,
                        { p -> if (p.phase == JobState.Encoding) encoding.complete(Unit) },
                    ) {
                        true
                    }
                }
            var pid: Long? = null
            try {
                withTimeout(30_000.milliseconds) { encoding.await() }
                pid =
                    e.store
                        .get(job.id)!!
                        .encodePid
                        .shouldNotBeNull()
                run.cancelAndJoin()
                val saved = e.store.get(job.id)!!
                saved.state shouldBe JobState.Cancelled
                saved.cleanupPending shouldBe false
                e.jobDir(job).exists() shouldBe false
                diesWithin(pid) shouldBe true
            } finally {
                run.cancel()
                killPid(pid)
            }
        }

        test(
            "Review Focus 4: a pre-upgrade kept encode (Encoding + pid + error) re-attaches, ends Encoded, then AwaitingReview",
        ) {
            val e = env("in.mkv" to shortClip)
            val base = e.job(e.inputs.getValue("in.mkv"))
            val jobDir = e.jobDir(base).apply { mkdirs() }
            shortClip.copyTo(File(jobDir, "out.mkv"))
            File(jobDir, "exit.code").writeText("0\n")
            val dead = ProcessBuilder("true").start().also { it.waitFor() }.pid()
            val kept =
                base
                    .copy(
                        state = JobState.Encoding,
                        workerJobDir = jobDir.path,
                        encodePid = dead,
                        inputDurationSec = 2.0,
                        error = "stage out failed (encode kept, will retry): connection reset",
                    ).also(e.store::upsert)
            val reloaded = JobStore(e.dir.toPath().resolve("jobs.json")).get(base.id)!!
            reloaded shouldBe kept

            val encoded = e.runner().execute(reloaded, e::record) { false }
            encoded.state shouldBe JobState.Encoded
            encoded.encodePid shouldBe dead
            val result = e.runner().execute(encoded, e::record) { false }
            result.state shouldBe JobState.AwaitingReview
            result.error shouldBe null
            File(base.output.path).readBytes().contentEquals(shortClip.readBytes()) shouldBe true
        }

        for ([hostName, os] in REMOTE_HOSTS) {
            context("remote worker ($os)").config(
                enabledIf = { hostName != null },
            ) {
                val host = Machine.Remote(hostName ?: "unset")
                val cmds = RemoteCommands.of(os)
                lateinit var remoteCaps: Capabilities

                suspend fun remoteEnv(): Pair<Env, JobRunner> {
                    val e = env("long.mkv" to longClip, "short.mkv" to shortClip)
                    e.settings.update {
                        it.copy(machines = it.machines + MachineSettings(host, tempDir = REMOTE_TEMP))
                    }
                    val r =
                        e.registry
                            .runner(host)
                            .run(
                                cmds.capabilityProbe(
                                    e.settings.settings.value
                                        .machineSettings(host),
                                ),
                            )
                    check(r.ok) { r.stderr }
                    remoteCaps = Capabilities.parse(r.stdout)
                    remoteCaps.os shouldBe os
                    check(remoteCaps.ffmpeg && remoteCaps.ffprobe) {
                        "$hostName has no ffmpeg/ffprobe on PATH for the ssh user"
                    }
                    e.registry.setOs(host, os)
                    val runner =
                        JobRunner(
                            registry = e.registry,
                            settings = e.settings,
                            store = e.store,
                            capabilities = { m -> if (m == host) remoteCaps else e.caps },
                            hopDirFor = { File(e.hopRoot, it).path },
                            pollIntervalMs = 200,
                            maxBackoffMs = 800,
                        )
                    return e to runner
                }

                fun Env.remoteJob(
                    input: File,
                    preset: Preset,
                ) = job(input, preset).copy(worker = host).also(store::upsert)

                suspend fun Env.remoteExists(path: String) = registry.runner(host).run(cmds.exists(path)).exitCode == 0

                suspend fun Env.remoteAlive(
                    jobDir: String,
                    pid: Long,
                ) = registry.runner(host).run(cmds.signalEncode(jobDir, pid, "0")).exitCode == 0

                suspend fun Env.remoteKill(
                    jobDir: String,
                    pid: Long,
                ) = registry.runner(host).run(cmds.signalEncode(jobDir, pid, "KILL"))

                test("remote worker, local source -> AwaitingReview, remote job dir gone") {
                    val [e, runner] = remoteEnv()
                    val job = e.remoteJob(e.inputs.getValue("short.mkv"), FAST)
                    val result = runner.runToRest(job, e::record) { false }
                    withClue(result) { result.state shouldBe JobState.AwaitingReview }
                    e.streams(File(job.output.path)) shouldBe 2
                    e.remoteExists(result.workerJobDir.shouldNotBeNull()) shouldBe false
                }

                test("local worker, remote source -> staged input and output kept for review") {
                    val [e, runner] = remoteEnv()
                    val remote = e.registry.runner(host)
                    val temp = remoteCaps.resolve(REMOTE_TEMP)
                    val src = "$temp/src/short it's.mkv"
                    Transfer(e.registry, { false }, { File(e.hopRoot, it).path }).copy(
                        "upload",
                        Location(Machine.Local, shortClip.path),
                        Location(host, src),
                    ) {}
                    // The output goes next to the source, on the remote.
                    val out = "$temp/out/short it's.mkv"
                    val job =
                        e
                            .job(e.inputs.getValue("short.mkv"))
                            .copy(source = Location(host, src), output = Location(host, out))
                            .also(e.store::upsert)

                    val result = runner.runToRest(job, e::record) { false }

                    result.state shouldBe JobState.AwaitingReview
                    File(result.reviewCopy.shouldNotBeNull()).let {
                        it.parentFile shouldBe e.jobDir(job)
                        remote.run(cmds.fileSize(out)).stdout.trim() shouldBe it.length().toString()
                    }
                    File(result.reviewInput.shouldNotBeNull()).let {
                        it.parentFile shouldBe e.jobDir(job)
                        it.readBytes().contentEquals(shortClip.readBytes()) shouldBe true
                    }
                }

                test("remote user cancel kills the remote ffmpeg within 6 s") {
                    val [e, runner] = remoteEnv()
                    val job = e.remoteJob(e.inputs.getValue("long.mkv"), SLOW)
                    val encoding = CompletableDeferred<Unit>()
                    val run =
                        launch(Dispatchers.Default) {
                            runner.runToRest(
                                job,
                                { p -> if (p.phase == JobState.Encoding) encoding.complete(Unit) },
                            ) {
                                true
                            }
                        }
                    var pid: Long? = null
                    var dir: String? = null
                    try {
                        withTimeout(60_000.milliseconds) { encoding.await() }
                        val started = e.store.get(job.id)!!
                        pid = started.encodePid.shouldNotBeNull()
                        dir = started.workerJobDir.shouldNotBeNull()
                        val pidOf = pid
                        val dirOf = dir
                        e.remoteAlive(dirOf, pidOf) shouldBe true
                        (cancelAndTimeDeath(run) { e.remoteAlive(dirOf, pidOf) } < 6_000) shouldBe true
                        val saved = e.store.get(job.id)!!
                        saved.state shouldBe JobState.Cancelled
                        e.remoteExists(saved.workerJobDir.shouldNotBeNull()) shouldBe false
                    } finally {
                        run.cancel()
                        if (pid != null && dir != null) e.remoteKill(dir, pid)
                    }
                }

                test("remote shutdown-detach then re-attach -> AwaitingReview") {
                    val [e, runner] = remoteEnv()
                    val job = e.remoteJob(e.inputs.getValue("long.mkv"), SLOW_SHORT)
                    val encoding = CompletableDeferred<Unit>()
                    val run =
                        launch(Dispatchers.Default) {
                            runner.runToRest(
                                job,
                                { p -> if (p.phase == JobState.Encoding) encoding.complete(Unit) },
                            ) {
                                false
                            }
                        }
                    var pid: Long? = null
                    var dir: String? = null
                    try {
                        withTimeout(60_000.milliseconds) { encoding.await() }
                        run.cancelAndJoin()
                        val saved = e.store.get(job.id)!!
                        pid = saved.encodePid.shouldNotBeNull()
                        dir = saved.workerJobDir.shouldNotBeNull()
                        saved.state shouldBe JobState.Encoding
                        // Survived the detach: still running, or already done (slow hosts).
                        val st =
                            EncodeScripts.parseStatus(
                                e.registry
                                    .runner(host)
                                    .run(cmds.encodeStatus(dir, pid))
                                    .stdout,
                            )
                        withClue(st) {
                            (
                                st is EncodeStatus.Running ||
                                    (st is EncodeStatus.Exited && st.code == 0)
                            ) shouldBe true
                        }

                        val result = runner.runToRest(saved, e::record) { false }
                        result.state shouldBe JobState.AwaitingReview
                        File(job.output.path).exists() shouldBe true
                        e.remoteExists(saved.workerJobDir.shouldNotBeNull()) shouldBe false
                    } finally {
                        run.cancel()
                        if (pid != null && dir != null) e.remoteKill(dir, pid)
                    }
                }
            }
        }
    })
