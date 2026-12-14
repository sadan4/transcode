package zip.sadan.transcode.review

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldStartWith
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import zip.sadan.transcode.machine.Location
import zip.sadan.transcode.machine.Machine
import zip.sadan.transcode.machine.MachineRegistry
import zip.sadan.transcode.review.StreamServer.RangeResult

class StreamServerSpec :
    FunSpec({
        test("parseRange") {
            StreamServer.parseRange(null, 10) shouldBe RangeResult.Whole
            StreamServer.parseRange("bytes=2-4", 10) shouldBe RangeResult.Part(2L..4L)
            StreamServer.parseRange("bytes=2-", 10) shouldBe RangeResult.Part(2L..9L)
            StreamServer.parseRange("bytes=2-99", 10) shouldBe RangeResult.Part(2L..9L)
            StreamServer.parseRange("bytes=-3", 10) shouldBe RangeResult.Part(7L..9L)
            StreamServer.parseRange("bytes=-30", 10) shouldBe RangeResult.Part(0L..9L)
            StreamServer.parseRange("bytes=10-", 10) shouldBe RangeResult.Unsatisfiable
            StreamServer.parseRange("bytes=5-2", 10) shouldBe RangeResult.Whole
            StreamServer.parseRange("bytes=0-1,4-5", 10) shouldBe RangeResult.Whole
            StreamServer.parseRange("items=0-1", 10) shouldBe RangeResult.Whole
        }

        val registry = MachineRegistry(Files.createTempDirectory("stream-spec"))
        val data = ByteArray(1_000_000) { (it * 31 % 251).toByte() }
        val file = Files.createTempFile("stream it's", ".mkv").also { Files.write(it, data) }
        val server = StreamServer(registry)
        afterSpec {
            server.close()
            Files.delete(file)
        }

        fun get(
            url: String,
            range: String? = null,
            method: String = "GET",
        ): Triple<Int, Map<String, String>, ByteArray> {
            val c = URI(url).toURL().openConnection() as HttpURLConnection
            c.requestMethod = method
            if (range != null) c.setRequestProperty("Range", range)
            val code = c.responseCode
            val body =
                (if (code < 400) c.inputStream else c.errorStream)?.use { it.readBytes() }
                    ?: ByteArray(0)
            val headers = c.headerFields.filterKeys { it != null }.mapValues { it.value.first() }
            return Triple(code, headers, body)
        }

        test("serves the whole file, ranges, and HEAD on loopback") {
            val url = runBlocking { server.url(Location(Machine.Local, file.toString())) }
            url shouldStartWith "http://127.0.0.1:"
            url shouldEndWith
                "/" +
                    java.net.URLEncoder.encode(file.fileName.toString(), Charsets.UTF_8)
                        .replace("+", "%20")

            val (code, headers, body) = get(url)
            code shouldBe 200
            headers["Accept-ranges"] ?: headers["Accept-Ranges"] shouldBe "bytes"
            body.contentEquals(data) shouldBe true

            val (pc, ph, pb) = get(url, "bytes=500000-500009")
            pc shouldBe 206
            (ph["Content-range"] ?: ph["Content-Range"]) shouldBe "bytes 500000-500009/1000000"
            pb.contentEquals(data.copyOfRange(500000, 500010)) shouldBe true

            val (tc, _, tb) = get(url, "bytes=999990-")
            tc shouldBe 206
            tb.contentEquals(data.copyOfRange(999990, 1000000)) shouldBe true

            val (hc, hh, hb) = get(url, method = "HEAD")
            hc shouldBe 200
            (hh["Content-length"] ?: hh["Content-Length"]) shouldBe "1000000"
            hb.size shouldBe 0

            get(url, "bytes=1000000-").first shouldBe 416
        }

        test("same location keeps its url; unknown tokens are 404") {
            val loc = Location(Machine.Local, file.toString())
            val a = runBlocking { server.url(loc) }
            val b = runBlocking { server.url(loc) }
            a shouldBe b
            get(
                    a.replaceAfterLast(":", "") +
                        a.substringAfterLast(":").substringBefore("/") +
                        "/0000/x",
                )
                .first shouldBe 404
        }

        test("a missing file fails before any url is made") {
            shouldThrow<IOException> {
                runBlocking { server.url(Location(Machine.Local, "/nonexistent/x.mkv")) }
            }
        }
    })
