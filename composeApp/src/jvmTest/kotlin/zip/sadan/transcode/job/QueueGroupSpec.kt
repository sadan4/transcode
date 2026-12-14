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
                job("staged", JobState.Staged),
                job("encoded", JobState.Encoded),
            )

        test("every state belongs to exactly one group") {
            JobState.entries.forEach { s -> QueueGroup.entries.count { s in it.states } shouldBe 1 }
        }

        test("in progress groups exactly the states that show a progress bar") {
            QueueGroup.InProgress.states shouldBe JobState.entries.filter { it.active }.toSet()
        }

        test("staged jobs (downloaded, waiting for an encode slot) get their own group") {
            QueueGroup.of(JobState.Staged) shouldBe QueueGroup.Downloaded
            QueueGroup.of(JobState.Encoded) shouldBe QueueGroup.InQueue
        }

        test(
            "default order: in progress, ready for review, downloaded, in queue, then the rest; queue order kept within groups",
        ) {
            QueueGroup.sort(jobs, QueueGroup.DEFAULT_ORDER).map { it.id } shouldBe
                listOf("enc", "in", "review", "staged", "q1", "q2", "encoded", "failed", "done")
        }

        test(
            "custom order: a missing group goes before the next group after it in default order, duplicates dropped",
        ) {
            val order = listOf(QueueGroup.Done, QueueGroup.InQueue, QueueGroup.Done)
            QueueGroup.normalize(order) shouldBe
                listOf(
                    QueueGroup.Stopped,
                    QueueGroup.Done,
                    QueueGroup.InProgress,
                    QueueGroup.ReadyForReview,
                    QueueGroup.Downloaded,
                    QueueGroup.InQueue,
                )
            QueueGroup.sort(jobs, order).map { it.id } shouldBe
                listOf("failed", "done", "enc", "in", "review", "staged", "q1", "q2", "encoded")
        }

        test("an order saved before the downloaded group existed gets it just above in queue") {
            val saved =
                listOf(
                    QueueGroup.InQueue,
                    QueueGroup.InProgress,
                    QueueGroup.ReadyForReview,
                    QueueGroup.Stopped,
                    QueueGroup.Done,
                )
            QueueGroup.normalize(saved) shouldBe listOf(QueueGroup.Downloaded) + saved
        }

        test("a full order is kept as is") {
            val order = QueueGroup.entries.reversed()
            QueueGroup.normalize(order) shouldBe order
        }

        test("move deltas swap with the neighbour in the same group only") {
            val sorted = QueueGroup.sort(jobs, QueueGroup.DEFAULT_ORDER)
            // q2 (store index 5) above q1 (store index 1); encoded follows q2 in the same group.
            QueueGroup.moveDelta(jobs, sorted, "q2", -1) shouldBe -4
            QueueGroup.moveDelta(jobs, sorted, "q1", 1) shouldBe 4
            QueueGroup.moveDelta(jobs, sorted, "q1", -1) shouldBe null
            QueueGroup.moveDelta(jobs, sorted, "q2", 1) shouldBe 3
            QueueGroup.moveDelta(jobs, sorted, "staged", 1) shouldBe null
            QueueGroup.moveDelta(jobs, sorted, "staged", -1) shouldBe null
            QueueGroup.moveDelta(jobs, sorted, "done", 1) shouldBe null
            QueueGroup.moveDelta(jobs, sorted, "missing", 1) shouldBe null
        }

        test("applying a move delta swaps the two rows on screen") {
            val sorted = QueueGroup.sort(jobs, QueueGroup.DEFAULT_ORDER)
            val delta = QueueGroup.moveDelta(jobs, sorted, "q2", -1)!!
            val from = jobs.indexOfFirst { it.id == "q2" }
            val moved = jobs.toMutableList().apply { add(from + delta, removeAt(from)) }
            QueueGroup.sort(moved, QueueGroup.DEFAULT_ORDER).map { it.id } shouldBe
                listOf("enc", "in", "review", "staged", "q2", "q1", "encoded", "failed", "done")
        }
    })
