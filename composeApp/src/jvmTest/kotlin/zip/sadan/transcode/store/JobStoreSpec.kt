package zip.sadan.transcode.store

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.nio.file.Files
import kotlin.io.path.exists
import kotlin.io.path.writeText
import zip.sadan.transcode.Preset
import zip.sadan.transcode.job.Job
import zip.sadan.transcode.job.JobState
import zip.sadan.transcode.machine.Location
import zip.sadan.transcode.machine.Machine

class JobStoreSpec :
    FunSpec({
        fun tmp() = Files.createTempDirectory("jobstore-spec").resolve("jobs.json")

        fun job(id: String, state: JobState = JobState.Queued) =
            Job(
                id = id,
                source = Location(Machine.Local, "/media/$id.mkv"),
                worker = Machine.Remote("box"),
                preset = Preset.DEFAULT,
                output = Location(Machine.Local, "/media/av1/$id.mkv"),
                state = state,
                createdAt = 1000L,
            )

        test("upsert three jobs and reload keeps order and fields") {
            val file = tmp()
            val store = JobStore(file)
            val a = job("a").copy(error = "e", inputDurationSec = 12.5, workerJobDir = "/w/a")
            store.upsert(a)
            store.upsert(job("b"))
            store.upsert(job("c"))
            JobStore(file).jobs.value shouldBe listOf(a, job("b"), job("c"))
        }

        test("upsert existing id replaces in place") {
            val store = JobStore(tmp())
            store.upsert(job("a"))
            store.upsert(job("b"))
            store.upsert(job("a", JobState.Failed))
            store.jobs.value.map { it.id to it.state } shouldBe
                listOf("a" to JobState.Failed, "b" to JobState.Queued)
            store.get("a")?.state shouldBe JobState.Failed
            store.get("zzz") shouldBe null
        }

        test("remove persists") {
            val file = tmp()
            val store = JobStore(file)
            store.upsert(job("a"))
            store.upsert(job("b"))
            store.remove("a")
            JobStore(file).jobs.value.map { it.id } shouldBe listOf("b")
        }

        test("load rules for interrupted states") {
            val file = tmp()
            val store = JobStore(file)
            store.upsert(job("in", JobState.StagingIn))
            store.upsert(job("out", JobState.StagingOut))
            store.upsert(
                job("outpid", JobState.StagingOut)
                    .copy(
                        encodePid = 456,
                        partialOutput = "/o/.a.partial.mkv",
                        finalMoveStarted = true,
                    ),
            )
            store.upsert(job("low", JobState.BlockedLowDisk))
            store.upsert(job("enc", JobState.Encoding).copy(encodePid = 123))
            store.upsert(job("nopid", JobState.Encoding))
            store.upsert(job("rev", JobState.AwaitingReview))
            store.upsert(job("q", JobState.Queued))
            store.upsert(job("fail", JobState.Failed).copy(cleanupPending = true))
            val staged = job("staged", JobState.Staged).copy(workerJobDir = "/w/s")
            val encoded =
                job("encoded", JobState.Encoded).copy(workerJobDir = "/w/e", encodePid = 7)
            store.upsert(staged)
            store.upsert(encoded)
            val byId = JobStore(file).jobs.value.associateBy { it.id }
            byId["in"]!!.state shouldBe JobState.Interrupted
            byId["out"]!!.state shouldBe JobState.Interrupted
            // ffmpeg already exited 0 before stage-out: the encode waits for its stage-out again.
            byId["outpid"]!!.state shouldBe JobState.Encoded
            byId["staged"] shouldBe staged
            byId["encoded"] shouldBe encoded
            byId["outpid"]!!.encodePid shouldBe 456L
            byId["outpid"]!!.finalMoveStarted shouldBe true
            byId["low"]!!.state shouldBe JobState.Queued
            byId["enc"]!!.state shouldBe JobState.Encoding
            byId["enc"]!!.encodePid shouldBe 123L
            byId["nopid"]!!.state shouldBe JobState.Interrupted
            byId["rev"]!!.state shouldBe JobState.AwaitingReview
            byId["q"]!!.state shouldBe JobState.Queued
            byId["fail"]!!.cleanupPending shouldBe true
        }

        test("move swaps with neighbour and clamps at the ends") {
            val store = JobStore(tmp())
            listOf("a", "b", "c").forEach { store.upsert(job(it)) }
            store.move("b", -1)
            store.jobs.value.map { it.id } shouldBe listOf("b", "a", "c")
            store.move("b", -1)
            store.jobs.value.map { it.id } shouldBe listOf("b", "a", "c")
            store.move("c", 1)
            store.jobs.value.map { it.id } shouldBe listOf("b", "a", "c")
            store.move("b", 1)
            store.jobs.value.map { it.id } shouldBe listOf("a", "b", "c")
        }

        test("withLog keeps the last 200 lines") {
            val lines = (1..250).map { "l$it" }
            val j = job("a").withLog(lines)
            j.log.size shouldBe 200
            j.log.first() shouldBe "l51"
            j.log.last() shouldBe "l250"
            job("a").withLog(listOf("x")).log shouldBe listOf("x")
        }

        test("corrupt file starts empty and is renamed to .bad") {
            val file = tmp()
            file.writeText("{nope")
            JobStore(file).jobs.value shouldBe emptyList()
            file.exists() shouldBe false
            file.resolveSibling("jobs.json.bad").exists() shouldBe true
        }

        test("missing file starts empty") {
            JobStore(tmp()).jobs.value shouldBe emptyList()
        }
    })
