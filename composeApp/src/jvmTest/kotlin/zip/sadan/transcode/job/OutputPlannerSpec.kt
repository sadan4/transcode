package zip.sadan.transcode.job

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class OutputPlannerSpec : FunSpec({
    fun plan(
        inputs: List<String>,
        root: String = "/m/orig",
        out: String = "/m/av1",
        forceMkv: Boolean = false,
        existing: Set<String> = emptySet(),
        queued: Set<String> = emptySet(),
    ) = OutputPlanner.plan(root, inputs, out, forceMkv, existing, queued)

    test("defaultRoot") {
        OutputPlanner.defaultRoot("/m/orig") shouldBe "/m/av1"
        OutputPlanner.defaultRoot("/") shouldBe "/av1"
    }
    test("an output folder that is not absolute is a conflict for every file") {
        for (out in listOf("av1", "~/av1", "", " /m/av1")) {
            plan(listOf("/m/orig/a.mkv", "/m/orig/b.mkv"), out = out).map { it.conflict } shouldBe
                listOf("output folder must be an absolute path", "output folder must be an absolute path")
        }
    }
    test("mirrors subfolders") {
        plan(listOf("/m/orig/a.mkv", "/m/orig/extras/a.mkv")) shouldBe listOf(
            PlannedOutput("/m/orig/a.mkv", "/m/av1/a.mkv", null),
            PlannedOutput("/m/orig/extras/a.mkv", "/m/av1/extras/a.mkv", null),
        )
    }
    test("forceMkv replaces the last extension") {
        plan(listOf("/m/orig/b.mp4"), forceMkv = true).single().output shouldBe "/m/av1/b.mkv"
        plan(listOf("/m/orig/c.x.MP4"), forceMkv = true).single().output shouldBe "/m/av1/c.x.mkv"
        plan(listOf("/m/orig/noext"), forceMkv = true).single().output shouldBe "/m/av1/noext.mkv"
        plan(listOf("/m/orig/b.mp4")).single().output shouldBe "/m/av1/b.mp4"
    }
    test("forceMkv collisions are duplicates in batch") {
        plan(listOf("/m/orig/a.mp4", "/m/orig/a.mkv"), forceMkv = true).map { it.conflict } shouldBe
            listOf("duplicate in batch", "duplicate in batch")
    }
    test("exists") {
        plan(listOf("/m/orig/a.mkv"), existing = setOf("/m/av1/a.mkv")).single().conflict shouldBe "exists"
    }
    test("already queued") {
        plan(listOf("/m/orig/a.mkv"), queued = setOf("/m/av1/a.mkv")).single().conflict shouldBe "already queued"
    }
    test("output root inside source folder") {
        plan(listOf("/m/orig/a.mkv", "/m/orig/x/b.mkv"), out = "/m/orig/out").map { it.conflict } shouldBe
            List(2) { "output root inside source folder" }
        plan(listOf("/m/orig/a.mkv"), out = "/m/orig").single().conflict shouldBe "output root inside source folder"
        plan(listOf("/m/orig/a.mkv"), out = "/m/orig/").single().conflict shouldBe "output root inside source folder"
        plan(listOf("/m/orig/a.mkv"), root = "/m/orig/", out = "/m/orig/o").single().conflict shouldBe
            "output root inside source folder"
        plan(listOf("/m/orig/a.mkv"), root = "/", out = "/av1").single().conflict shouldBe
            "output root inside source folder"
    }
    test("sibling with shared name prefix is not inside the source") {
        plan(listOf("/m/orig/a.mkv"), out = "/m/orig2").single().conflict shouldBe null
    }
    test("output is the input") {
        plan(listOf("/m/orig/a.mkv"), root = "/m/orig", out = "/m/orig").single().conflict shouldBe
            "output root inside source folder"
        plan(listOf("/x/a.mkv"), root = "/m/orig", out = "/x").single().conflict shouldBe "output is the input"
    }
    test("priority order") {
        val a = "/m/orig/a.mkv"
        val o = "/m/av1/a.mkv"
        plan(listOf(a), existing = setOf(o), queued = setOf(o)).single().conflict shouldBe "exists"
        plan(listOf(a, a), queued = setOf(o)).map { it.conflict } shouldBe List(2) { "already queued" }
        plan(listOf(a), root = "/m/orig", out = "/m/orig", existing = setOf("/m/orig/a.mkv")).single().conflict shouldBe
            "output root inside source folder"
        plan(listOf("/x/a.mkv"), out = "/x", existing = setOf("/x/a.mkv")).single().conflict shouldBe "output is the input"
    }
    test("inputs outside the selection root use the bare file name") {
        plan(listOf("/other/dir/z.mkv")).single().output shouldBe "/m/av1/z.mkv"
    }
    test("root slash") {
        plan(listOf("/x/y.mkv"), root = "/", out = "/av1").single().output shouldBe "/av1/x/y.mkv"
    }
})
