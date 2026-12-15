package zip.sadan.transcode

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import zip.sadan.transcode.job.Job
import zip.sadan.transcode.job.JobState
import zip.sadan.transcode.machine.Location
import zip.sadan.transcode.machine.Machine
import java.nio.file.Files

class AppModelSpec :
    FunSpec({
        fun model(): AppModel {
            val tmp = Files.createTempDirectory("appmodel")
            return AppModel(
                CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
                configDir = tmp.resolve("config"),
                controlDir = tmp.resolve("control"),
                sshConfig = tmp.resolve("ssh_config"),
            )
        }

        test("remote browser requires an Online machine") {
            val m = model()
            val e = shouldThrow<IllegalStateException> { m.browser(Machine.Remote("nohost")) }
            e.message shouldBe "ssh:nohost is not online"
            m.close()
        }

        test(
            "queuedOutputs counts unfinished jobs and finished ones whose cleanup is still pending",
        ) {
            val m = model()

            fun job(
                id: String,
                state: JobState,
                cleanupPending: Boolean = false,
            ) = Job(
                id = id,
                source = Location(Machine.Remote("nohost"), "/m/$id.mkv"),
                worker = Machine.Remote("nohost"),
                preset = Preset.DEFAULT,
                output = Location(Machine.Remote("nohost"), "/av1/$id.mkv"),
                state = state,
                cleanupPending = cleanupPending,
                createdAt = 0,
            )
            m.jobStore.upsert(job("q", JobState.Queued))
            m.jobStore.upsert(job("f", JobState.Failed))
            m.jobStore.upsert(job("fp", JobState.Failed, cleanupPending = true))
            m.jobStore.upsert(job("cp", JobState.Cancelled, cleanupPending = true))
            m.queuedOutputs() shouldBe setOf("/av1/q.mkv", "/av1/fp.mkv", "/av1/cp.mkv")
            m.close()
        }

        test("local browser starts in user.home and is reused") {
            val m = model()
            val b = m.browser(Machine.Local)
            b.dir.value shouldBe System.getProperty("user.home")
            (m.browser(Machine.Local) === b) shouldBe true
            m.close()
        }
    })
