package zip.sadan.transcode.job

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import zip.sadan.transcode.Preset
import zip.sadan.transcode.machine.Location
import zip.sadan.transcode.machine.Machine

class QueueGroupSpec :
    FunSpec({
        fun job(id: String, state: JobState) =
            Job(
                id = id,
                source = Location(Machine.Local, "/m/$id.mkv"),
                worker = Machine.Local,
                preset = Preset.DEFAULT,
                output = Location(Machine.Local, "/av1/$id.mkv"),
                state = state,
                createdAt = 0,
            )
        val jobs =
            listOf(
                job("failed", JobState.Failed),
                job("q1", JobState.Queued),
                job("review", JobState.AwaitingReview),
                job("enc", JobState.Encoding),
                job("done", JobState.Accepted),
                job("q2", JobState.BlockedLowDisk),
                job("in", JobState.StagingIn),
            )

        test("every state belongs to exactly one group") {
            JobState.entries.forEach { s -> QueueGroup.entries.count { s in it.states } shouldBe 1 }
        }

        test("in progress groups exactly the states that show a progress bar") {
            QueueGroup.InProgress.states shouldBe JobState.entries.filter { it.active }.toSet()
        }

        test(
            "default order: in progress, ready for review, in queue, then the rest; queue order kept within groups",
        ) {
            QueueGroup.sort(jobs, QueueGroup.DEFAULT_ORDER).map { it.id } shouldBe
                listOf("enc", "in", "review", "q1", "q2", "failed", "done")
        }

        test("custom order, with missing groups appended in default order and duplicates dropped") {
            val order = listOf(QueueGroup.Done, QueueGroup.InQueue, QueueGroup.Done)
            QueueGroup.normalize(order) shouldBe
                listOf(
                    QueueGroup.Done,
                    QueueGroup.InQueue,
                    QueueGroup.InProgress,
                    QueueGroup.ReadyForReview,
                    QueueGroup.Stopped,
                )
            QueueGroup.sort(jobs, order).map { it.id } shouldBe
                listOf("done", "q1", "q2", "enc", "in", "review", "failed")
        }

        test("move deltas swap with the neighbour in the same group only") {
            val sorted = QueueGroup.sort(jobs, QueueGroup.DEFAULT_ORDER)
            // q2 (store index 5) above q1 (store index 1).
            QueueGroup.moveDelta(jobs, sorted, "q2", -1) shouldBe -4
            QueueGroup.moveDelta(jobs, sorted, "q1", 1) shouldBe 4
            QueueGroup.moveDelta(jobs, sorted, "q1", -1) shouldBe null
            QueueGroup.moveDelta(jobs, sorted, "q2", 1) shouldBe null
            QueueGroup.moveDelta(jobs, sorted, "done", 1) shouldBe null
            QueueGroup.moveDelta(jobs, sorted, "missing", 1) shouldBe null
        }

        test("applying a move delta swaps the two rows on screen") {
            val sorted = QueueGroup.sort(jobs, QueueGroup.DEFAULT_ORDER)
            val delta = QueueGroup.moveDelta(jobs, sorted, "q2", -1)!!
            val from = jobs.indexOfFirst { it.id == "q2" }
            val moved = jobs.toMutableList().apply { add(from + delta, removeAt(from)) }
            QueueGroup.sort(moved, QueueGroup.DEFAULT_ORDER).map { it.id } shouldBe
                listOf("enc", "in", "review", "q2", "q1", "failed", "done")
        }
    })
