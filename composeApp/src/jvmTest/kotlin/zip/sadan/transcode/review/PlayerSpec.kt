package zip.sadan.transcode.review

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import zip.sadan.transcode.Preset
import zip.sadan.transcode.job.Job
import zip.sadan.transcode.job.Transfer
import zip.sadan.transcode.machine.Location
import zip.sadan.transcode.machine.Machine
import zip.sadan.transcode.machine.MachineRegistry
import java.io.IOException
import java.nio.file.Files

class PlayerSpec :
    FunSpec({
        val controlDir = Files.createTempDirectory("player-spec")
        val registry = MachineRegistry(controlDir)
        val transfer = Transfer(registry, { false }, { "$controlDir/hop-$it" })

        test("local play launches vlc with the path") {
            val argvs = mutableListOf<List<String>>()
            runBlocking {
                Player(registry, transfer) { argvs += it }
                    .play(Location(Machine.Local, "/m/-x y.mkv"))
            }
            argvs shouldBe listOf(listOf("vlc", "/m/-x y.mkv"))
        }
        test("downloadAndPlay copies into the cache then launches; clearCache removes it") {
            val src = Files.createTempFile("src", ".mkv").also { Files.writeString(it, "data") }
            val argvs = mutableListOf<List<String>>()
            val player = Player(registry, transfer) { argvs += it }
            val jobId = "job-${System.nanoTime()}"
            runBlocking {
                player.downloadAndPlay(jobId, Location(Machine.Local, src.toString())) {}
            }
            val copy = argvs.single()[1]
            copy.endsWith("/review/$jobId/${src.fileName}") shouldBe true
            Files.readString(
                java.nio.file.Path
                    .of(copy),
            ) shouldBe "data"
            player.clearCache(jobId)
            Files.exists(
                java.nio.file.Path
                    .of(copy)
                    .parent,
            ) shouldBe false
            Files.delete(src)
        }
        test("remote play launches the stream url") {
            val argvs = mutableListOf<List<String>>()
            val asked = mutableListOf<Location>()
            val player =
                Player(
                    registry,
                    transfer,
                    {
                        asked += it
                        "http://127.0.0.1:1/t/a.mkv"
                    },
                ) {
                    argvs += it
                }
            val loc = Location(Machine.Remote("box"), "/m/a b.mkv")
            runBlocking { player.play(loc) }
            asked shouldBe listOf(loc)
            argvs shouldBe listOf(listOf("vlc", "http://127.0.0.1:1/t/a.mkv"))
        }
        test("remote play surfaces a stream failure and does not launch") {
            val argvs = mutableListOf<List<String>>()
            val player =
                Player(registry, transfer, { throw IOException("no such file") }) { argvs += it }
            val e =
                shouldThrow<IOException> {
                    runBlocking { player.play(Location(Machine.Remote("box"), "/m/a.mkv")) }
                }
            e.message shouldContain "no such file"
            argvs shouldBe emptyList()
        }
        test(
            "playOutput and playOriginal prefer the kept local copies, else fall back to the final locations",
        ) {
            val dir = Files.createTempDirectory("player-review")
            val out = dir.resolve("out.mkv").also { Files.writeString(it, "o") }
            val staged = dir.resolve("in.mkv").also { Files.writeString(it, "i") }
            val argvs = mutableListOf<List<String>>()
            val player = Player(registry, transfer, { "http://stream/${it.path}" }) { argvs += it }
            val job =
                Job(
                    id = "j",
                    source = Location(Machine.Remote("box"), "/m/a.mkv"),
                    worker = Machine.Local,
                    preset = Preset.DEFAULT,
                    output = Location(Machine.Remote("box"), "/m/av1/a.mkv"),
                    createdAt = 1,
                    reviewCopy = out.toString(),
                    reviewInput = staged.toString(),
                )
            runBlocking {
                player.playOutput(job)
                player.playOriginal(job)
                Files.delete(out)
                Files.delete(staged)
                player.playOutput(job)
                player.playOriginal(job)
                player.playOriginal(job.copy(reviewInput = null))
            }
            argvs.map { it[1] } shouldBe
                listOf(
                    out.toString(),
                    staged.toString(),
                    "http://stream//m/av1/a.mkv",
                    "http://stream//m/a.mkv",
                    "http://stream//m/a.mkv",
                )
            Files.delete(dir)
        }
    })
