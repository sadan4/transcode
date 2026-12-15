package zip.sadan.transcode.ui

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import zip.sadan.transcode.Preset
import zip.sadan.transcode.fs.FileEntry
import zip.sadan.transcode.job.JobState
import zip.sadan.transcode.machine.Capabilities
import zip.sadan.transcode.machine.Location
import zip.sadan.transcode.machine.Machine
import zip.sadan.transcode.machine.MachineStatus
import zip.sadan.transcode.preset.Severity
import zip.sadan.transcode.probe.ProbeFormat
import zip.sadan.transcode.probe.ProbeResult
import zip.sadan.transcode.probe.ProbeStream

class TranscodeFormSpec :
    FunSpec({
        val source = Machine.Remote("src")
        val worker = Machine.Remote("w")

        fun caps(vararg enc: String) =
            Capabilities(
                "/home/u",
                ffmpeg = true,
                ffprobe = true,
                rsync = true,
                gnuFind = true,
                encoders = enc.toSet(),
            )

        fun entry(
            name: String,
            size: Long,
        ) = FileEntry(name, "/media/$name", false, size, 0)

        fun form() =
            TranscodeForm(
                source,
                listOf(entry("a.mkv", 100), entry("b.mp4", 200)),
                listOf(Preset.DEFAULT),
            )

        test("worker missing the preset encoder is ineligible") {
            form().workerEligibility(worker, MachineStatus.Online(caps("libx264"))) shouldBe
                "missing encoder: libsvtav1"
        }
        test("online worker with the encoder is eligible") {
            form().workerEligibility(worker, MachineStatus.Online(caps("libsvtav1"))) shouldBe null
        }
        test("offline worker is ineligible") {
            form().workerEligibility(worker, MachineStatus.Offline("down")) shouldBe "offline"
        }
        test("worker still connecting is ineligible") {
            form().workerEligibility(worker, MachineStatus.Connecting) shouldBe "connecting"
        }
        test("remote with no status is not connected") {
            form().workerEligibility(worker, null) shouldBe "not connected"
            form().workerEligibility(worker, null, caps("libsvtav1")) shouldBe "not connected"
        }
        test("local without status but with capabilities is eligible") {
            form().workerEligibility(Machine.Local, null, caps("libsvtav1")) shouldBe null
        }
        test("local with capabilities missing the encoder is ineligible") {
            form().workerEligibility(Machine.Local, null, caps("libx264")) shouldBe
                "missing encoder: libsvtav1"
        }
        test(
            "ensureEligibleWorker prefers source, then Local, then others; keeps the choice when none fit",
        ) {
            val f = form()
            val all = listOf(Machine.Local, source, worker)
            f.worker = worker
            f.ensureEligibleWorker(all) {
                if (it == source || it == Machine.Local) "offline" else null
            }
            f.worker shouldBe worker
            f.ensureEligibleWorker(all) { if (it == worker) "offline" else null }
            f.worker shouldBe source
            f.ensureEligibleWorker(all) { if (it == worker || it == source) "offline" else null }
            f.worker shouldBe Machine.Local
            f.worker = worker
            f.ensureEligibleWorker(all) { "offline" }
            f.worker shouldBe worker
        }
        test("preferred worker is preselected and taken once eligible, until the user picks") {
            val all = listOf(Machine.Local, source, worker)
            val f =
                TranscodeForm(
                    source,
                    listOf(entry("a.mkv", 100)),
                    listOf(Preset.DEFAULT),
                    preferredWorker = worker,
                )
            f.worker shouldBe worker
            f.ensureEligibleWorker(all) { if (it == worker) "connecting" else null }
            f.worker shouldBe source
            f.ensureEligibleWorker(all) { null }
            f.worker shouldBe worker
            f.pickWorker(Machine.Local)
            f.ensureEligibleWorker(all) { null }
            f.worker shouldBe Machine.Local
        }
        test("preferred worker is first in the fallback order") {
            val all = listOf(Machine.Local, source, worker)
            val f =
                TranscodeForm(
                    source,
                    listOf(entry("a.mkv", 100)),
                    listOf(Preset.DEFAULT),
                    preferredWorker = worker,
                )
            f.pickWorker(Machine.Local)
            f.ensureEligibleWorker(all) { if (it == Machine.Local) "offline" else null }
            f.worker shouldBe worker
        }
        test("preferred worker missing from the machine list is ignored") {
            val gone = Machine.Remote("gone")
            val f =
                TranscodeForm(
                    source,
                    listOf(entry("a.mkv", 100)),
                    listOf(Preset.DEFAULT),
                    preferredWorker = gone,
                )
            f.ensureEligibleWorker(listOf(Machine.Local, source)) {
                if (it == gone) "not connected" else null
            }
            f.worker shouldBe source
        }
        test("toJobs builds jobs on the source machine with sizes and the chosen worker") {
            val f = form()
            f.worker = worker
            val jobs = f.toJobs(42)
            jobs shouldHaveSize 2
            jobs.map { it.output } shouldBe
                listOf(
                    Location(source, "/media/.transcode/a.mkv"),
                    Location(source, "/media/.transcode/b.mp4"),
                )
            jobs.map { it.source } shouldBe
                listOf(Location(source, "/media/a.mkv"), Location(source, "/media/b.mp4"))
            jobs.map { it.inputSize } shouldBe listOf(100L, 200L)
            jobs.all {
                it.worker == worker && it.createdAt == 42L && it.state == JobState.Queued
            } shouldBe true
        }
        test("Auto is eligible when some pool machine is; else says why") {
            val f = form()
            f.autoEligibility(emptyList()) { null } shouldBe "no machine has Use for Auto on"
            f.autoEligibility(listOf(source, worker)) {
                if (it == worker) null else "offline"
            } shouldBe null
            f.autoEligibility(listOf(source, worker)) {
                if (it == worker) "connecting" else "offline"
            } shouldBe "connecting"
            f.autoEligibility(listOf(source, worker)) { "missing encoder: x" } shouldBe
                "no Auto machine online can run this preset"
        }

        test(
            "preferAuto selects Auto once usable, falls back meanwhile, and yields to a picked worker",
        ) {
            val f =
                TranscodeForm(
                    source,
                    listOf(entry("a.mkv", 100)),
                    listOf(Preset.DEFAULT),
                    preferAuto = true,
                )
            val all = listOf(Machine.Local, source, worker)
            f.ensureEligibleWorker(all, autoReason = "connecting") { null }
            f.auto shouldBe false
            f.ensureEligibleWorker(all, autoReason = null) { null }
            f.auto shouldBe true
            f.pickWorker(worker)
            f.ensureEligibleWorker(all, autoReason = null) { null }
            f.auto shouldBe false
            f.worker shouldBe worker
            f.pickAuto()
            f.ensureEligibleWorker(all, autoReason = "offline") {
                if (it == source) null else "offline"
            }
            f.auto shouldBe false
            f.worker shouldBe source
        }

        test("toJobs with Auto marks the jobs Auto with the source machine as placeholder worker") {
            val f = form()
            f.worker = worker
            f.pickAuto()
            f.plan(emptySet(), emptySet())
            f.toJobs(5).forEach {
                it.auto shouldBe true
                it.worker shouldBe source
            }
        }

        test("forceMkv changes output extensions") {
            val f = form()
            f.forceMkv = true
            f.toJobs(0).map { it.output.path } shouldBe
                listOf("/media/.transcode/a.mkv", "/media/.transcode/b.mkv")
        }
        test("pathsToCheck covers outputs and replace targets") {
            val f = form()
            f.forceMkv = true
            f.pathsToCheck() shouldBe
                listOf(
                    "/media/.transcode/a.mkv",
                    "/media/a.mkv",
                    "/media/.transcode/b.mkv",
                    "/media/b.mkv",
                )
        }
        test("toJobs throws when the plan has a conflict") {
            val f = form()
            f.plan(setOf("/media/.transcode/a.mkv"), emptySet()).map { it.conflict } shouldBe
                listOf("exists", null)
            shouldThrow<IllegalStateException> { f.toJobs(0) }
        }

        fun probe(
            video: String,
            sub: String,
        ) = ProbeResult(
            ProbeFormat(),
            listOf(
                ProbeStream(0, codecType = "video", codecName = video),
                ProbeStream(1, codecType = "subtitle", codecName = sub),
            ),
            "{}",
        )

        test("expectations judge each file against its own output container") {
            val f = form()
            f.plan(emptySet(), emptySet())
            val notes =
                f.expectations(
                    mapOf(
                        "/media/a.mkv" to probe("h264", "subrip"),
                        "/media/b.mp4" to probe("h264", "mov_text"),
                    ),
                )
            notes.filter { it.severity == Severity.WARN } shouldBe emptyList()
            notes.any { it.text.startsWith("H.264 → AV1") } shouldBe true
        }

        test("expectations follow the force mkv toggle") {
            val f = TranscodeForm(source, listOf(entry("c.avi", 1)), listOf(Preset.DEFAULT))
            val probes = mapOf("/media/c.avi" to probe("mpeg4", "xsub"))
            f.plan(emptySet(), emptySet())
            f.expectations(probes).any { it.text.contains(".avi") } shouldBe true
            f.forceMkv = true
            f.plan(emptySet(), emptySet())
            f.expectations(probes).any { it.text.contains(".avi") } shouldBe false
        }

        test("a remove-audio form puts the removed tracks on its job") {
            val f =
                TranscodeForm(
                    source,
                    listOf(entry("a.mkv", 100)),
                    listOf(Preset.removeAudio("drop", listOf(1))),
                    preferredWorker = source,
                    removedAudio = listOf(1),
                )
            f.plan(emptySet(), emptySet())
            val job = f.toJobs(0).single()
            job.removedAudio shouldBe listOf(1)
            job.worker shouldBe source
            job.output shouldBe Location(source, "/media/.transcode/a.mkv")
        }
    })
