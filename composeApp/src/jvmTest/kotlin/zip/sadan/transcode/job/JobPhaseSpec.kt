package zip.sadan.transcode.job

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import zip.sadan.transcode.Preset
import zip.sadan.transcode.job.Job.Companion.needsCopy
import zip.sadan.transcode.machine.Location
import zip.sadan.transcode.machine.Machine

class JobPhaseSpec :
    FunSpec({
        fun job(
            source: Machine,
            worker: Machine,
            state: JobState = JobState.Queued,
        ) = Job(
            id = "j",
            source = Location(source, "/media/a.mkv"),
            worker = worker,
            preset = Preset.DEFAULT,
            output = Location(source, "/media/av1/a.mkv"),
            state = state,
            createdAt = 1000L,
        )

        test("nextPhase per state and copy need") {
            val local = job(source = Machine.Local, worker = Machine.Local)
            val pulled = job(source = Machine.Remote("srv"), worker = Machine.Local)
            local.nextPhase() shouldBe Phase.Encode
            pulled.nextPhase() shouldBe Phase.StageIn
            pulled.copy(state = JobState.BlockedLowDisk).nextPhase() shouldBe Phase.StageIn
            local.copy(state = JobState.BlockedLowDisk).nextPhase() shouldBe Phase.Encode
            pulled.copy(state = JobState.Staged).nextPhase() shouldBe Phase.Encode
            pulled.copy(state = JobState.Encoding, encodePid = 1).nextPhase() shouldBe Phase.Encode
            pulled.copy(state = JobState.Encoding).nextPhase() shouldBe null
            pulled.copy(state = JobState.Encoded).nextPhase() shouldBe Phase.StageOut
            pulled.copy(state = JobState.StagingIn).nextPhase() shouldBe null
            pulled.copy(state = JobState.AwaitingReview).nextPhase() shouldBe null
            pulled.copy(state = JobState.Failed).nextPhase() shouldBe null
        }

        test("transfer slot: stage-in always, stage-out only across machines, encode never") {
            val pulled = job(source = Machine.Remote("srv"), worker = Machine.Local)
            val local = job(source = Machine.Local, worker = Machine.Local)
            pulled.needsCopy shouldBe true
            local.needsCopy shouldBe false
            pulled.usesTransferSlot(Phase.StageIn) shouldBe true
            pulled.usesTransferSlot(Phase.StageOut) shouldBe true
            pulled.usesTransferSlot(Phase.Encode) shouldBe false
            local.usesTransferSlot(Phase.StageOut) shouldBe false
            local.usesTransferSlot(Phase.Encode) shouldBe false
        }

        test("Staged and Encoded are neither active nor terminal") {
            listOf(JobState.Staged, JobState.Encoded).forEach {
                it.active shouldBe false
                it.terminal shouldBe false
            }
        }
    })
