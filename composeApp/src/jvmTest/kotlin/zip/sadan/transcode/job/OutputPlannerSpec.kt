package zip.sadan.transcode.job

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class OutputPlannerSpec :
    FunSpec({
        fun plan(
            inputs: List<String>,
            forceMkv: Boolean = false,
            existing: Set<String> = emptySet(),
            queued: Set<String> = emptySet(),
        ) = OutputPlanner.plan(inputs, forceMkv, existing, queued)

        test("outputs go to a hidden temp dir next to each original; targets replace it") {
            plan(listOf("/m/a.mkv", "/m/extras/a.mkv")) shouldBe
                listOf(
                    PlannedOutput("/m/a.mkv", "/m/.transcode/a.mkv", "/m/a.mkv", null),
                    PlannedOutput(
                        "/m/extras/a.mkv",
                        "/m/extras/.transcode/a.mkv",
                        "/m/extras/a.mkv",
                        null,
                    ),
                )
        }
        test("forceMkv replaces the last extension in output and target") {
            plan(listOf("/m/b.mp4"), forceMkv = true).single() shouldBe
                PlannedOutput("/m/b.mp4", "/m/.transcode/b.mkv", "/m/b.mkv", null)
            plan(listOf("/m/c.x.MP4"), forceMkv = true).single().output shouldBe
                "/m/.transcode/c.x.mkv"
            plan(listOf("/m/noext"), forceMkv = true).single().target shouldBe "/m/noext.mkv"
            plan(listOf("/m/b.mp4")).single().output shouldBe "/m/.transcode/b.mp4"
        }
        test("root dir") {
            plan(listOf("/y.mkv")).single().output shouldBe "/.transcode/y.mkv"
        }
        test("forceMkv collisions are duplicates in batch") {
            plan(listOf("/m/a.mp4", "/m/a.mkv"), forceMkv = true).map { it.conflict } shouldBe
                listOf("duplicate in batch", "duplicate in batch")
        }
        test("exists") {
            plan(listOf("/m/a.mkv"), existing = setOf("/m/.transcode/a.mkv"))
                .single()
                .conflict shouldBe "exists"
        }
        test("already queued") {
            plan(listOf("/m/a.mkv"), queued = setOf("/m/.transcode/a.mkv"))
                .single()
                .conflict shouldBe "already queued"
        }
        test("a target that is another existing file would be overwritten") {
            plan(listOf("/m/a.mp4"), forceMkv = true, existing = setOf("/m/a.mkv"))
                .single()
                .conflict shouldBe "would overwrite a.mkv"
            // The original itself is the target: that is the point.
            plan(listOf("/m/a.mkv"), existing = setOf("/m/a.mkv")).single().conflict shouldBe null
        }
        test("priority order") {
            val a = "/m/a.mkv"
            val o = "/m/.transcode/a.mkv"
            plan(listOf(a), existing = setOf(o), queued = setOf(o)).single().conflict shouldBe
                "exists"
            plan(listOf(a, a), queued = setOf(o)).map { it.conflict } shouldBe
                List(2) { "already queued" }
        }
        test("pathsToCheck lists outputs and targets once") {
            OutputPlanner.pathsToCheck(listOf("/m/a.mp4", "/m/b.mkv"), forceMkv = true) shouldBe
                listOf("/m/.transcode/a.mkv", "/m/a.mkv", "/m/.transcode/b.mkv", "/m/b.mkv")
        }
        test("inTempDir") {
            OutputPlanner.inTempDir("/m/.transcode/a.mkv") shouldBe true
            OutputPlanner.inTempDir("/m/av1/a.mkv") shouldBe false
            OutputPlanner.inTempDir("/m/.transcode/x/a.mkv") shouldBe false
        }
    })
