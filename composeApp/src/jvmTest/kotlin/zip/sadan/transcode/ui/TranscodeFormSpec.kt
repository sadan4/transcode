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

class TranscodeFormSpec : FunSpec({
    val source = Machine.Remote("src")
    val worker = Machine.Remote("w")
    fun caps(vararg enc: String) = Capabilities("/home/u", true, true, true, true, enc.toSet())
    fun entry(name: String, size: Long) = FileEntry(name, "/media/$name", false, size, 0)
    fun form() = TranscodeForm(source, "/media", listOf(entry("a.mkv", 100), entry("b.mp4", 200)), listOf(Preset.DEFAULT))

    test("worker missing the preset encoder is ineligible") {
        form().workerEligibility(worker, MachineStatus.Online(caps("libx264"))) shouldBe "missing encoder: libsvtav1"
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
        form().workerEligibility(Machine.Local, null, caps("libx264")) shouldBe "missing encoder: libsvtav1"
    }
    test("ensureEligibleWorker prefers source, then Local, then others; keeps the choice when none fit") {
        val f = form()
        val all = listOf(Machine.Local, source, worker)
        f.worker = worker
        f.ensureEligibleWorker(all) { if (it == source || it == Machine.Local) "offline" else null }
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
        val f = TranscodeForm(source, "/media", listOf(entry("a.mkv", 100)), listOf(Preset.DEFAULT), preferredWorker = worker)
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
        val f = TranscodeForm(source, "/media", listOf(entry("a.mkv", 100)), listOf(Preset.DEFAULT), preferredWorker = worker)
        f.pickWorker(Machine.Local)
        f.ensureEligibleWorker(all) { if (it == Machine.Local) "offline" else null }
        f.worker shouldBe worker
    }
    test("preferred worker missing from the machine list is ignored") {
        val gone = Machine.Remote("gone")
        val f = TranscodeForm(source, "/media", listOf(entry("a.mkv", 100)), listOf(Preset.DEFAULT), preferredWorker = gone)
        f.ensureEligibleWorker(listOf(Machine.Local, source)) { if (it == gone) "not connected" else null }
        f.worker shouldBe source
    }
    test("default output root is a sibling av1 folder") {
        form().outputRoot shouldBe "/av1"
    }
    test("toJobs builds jobs on the source machine with sizes and the chosen worker") {
        val f = form()
        f.worker = worker
        val jobs = f.toJobs(42)
        jobs shouldHaveSize 2
        jobs.map { it.output } shouldBe listOf(Location(source, "/av1/a.mkv"), Location(source, "/av1/b.mp4"))
        jobs.map { it.source } shouldBe listOf(Location(source, "/media/a.mkv"), Location(source, "/media/b.mp4"))
        jobs.map { it.inputSize } shouldBe listOf(100L, 200L)
        jobs.all { it.worker == worker && it.createdAt == 42L && it.state == JobState.Queued } shouldBe true
    }
    test("forceMkv changes output extensions") {
        val f = form()
        f.forceMkv = true
        f.toJobs(0).map { it.output.path } shouldBe listOf("/av1/a.mkv", "/av1/b.mkv")
    }
    test("a leading ~ in the output folder expands to the source machine's home") {
        val f = TranscodeForm(source, "/media", listOf(entry("a.mkv", 100)), listOf(Preset.DEFAULT), home = "/home/u")
        f.outputRoot = "~/av1"
        f.plan(emptySet(), emptySet()).single().let {
            it.output shouldBe "/home/u/av1/a.mkv"
            it.conflict shouldBe null
        }
        f.toJobs(0).single().output shouldBe Location(source, "/home/u/av1/a.mkv")
        f.outputRoot = "~"
        f.plan(emptySet(), emptySet()).single().output shouldBe "/home/u/a.mkv"
    }
    test("a relative or blank output folder is a conflict") {
        val f = form()
        f.outputRoot = "av1"
        f.plan(emptySet(), emptySet()).map { it.conflict }.toSet() shouldBe setOf("output folder must be an absolute path")
        f.outputRoot = ""
        f.plan(emptySet(), emptySet()).map { it.conflict }.toSet() shouldBe setOf("output folder must be an absolute path")
        f.outputRoot = "~/av1"
        f.plan(emptySet(), emptySet()).map { it.conflict }.toSet() shouldBe setOf("output folder must be an absolute path")
    }
    test("toJobs throws when the plan has a conflict") {
        val f = form()
        f.plan(setOf("/av1/a.mkv"), emptySet()).map { it.conflict } shouldBe listOf("exists", null)
        shouldThrow<IllegalStateException> { f.toJobs(0) }
    }

    fun probe(video: String, sub: String) = ProbeResult(
        ProbeFormat(),
        listOf(ProbeStream(0, codecType = "video", codecName = video), ProbeStream(1, codecType = "subtitle", codecName = sub)),
        "{}",
    )

    test("expectations judge each file against its own output container") {
        val f = form()
        f.plan(emptySet(), emptySet())
        val notes = f.expectations(mapOf("/media/a.mkv" to probe("h264", "subrip"), "/media/b.mp4" to probe("h264", "mov_text")))
        notes.filter { it.severity == Severity.WARN } shouldBe emptyList()
        notes.any { it.text.startsWith("H.264 → AV1") } shouldBe true
    }

    test("expectations follow the force mkv toggle") {
        val f = TranscodeForm(source, "/media", listOf(entry("c.avi", 1)), listOf(Preset.DEFAULT))
        val probes = mapOf("/media/c.avi" to probe("mpeg4", "xsub"))
        f.plan(emptySet(), emptySet())
        f.expectations(probes).any { it.text.contains(".avi") } shouldBe true
        f.forceMkv = true
        f.plan(emptySet(), emptySet())
        f.expectations(probes).any { it.text.contains(".avi") } shouldBe false
    }
})
