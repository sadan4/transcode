package zip.sadan.transcode.review

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import zip.sadan.transcode.fs.PosixPath
import zip.sadan.transcode.machine.Location
import zip.sadan.transcode.machine.MachineRegistry
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Serves files on any machine over loopback HTTP with byte ranges, reading them through the
 * machine's runner (for a remote, the app's own multiplexed ssh connection, so the user's ssh
 * config and keys apply). VLC's own sftp access cannot authenticate with most setups: it ignores
 * ~/.ssh/config, tries only id_rsa/id_dsa, and rejects ed25519 host keys.
 *
 * Each served file gets a random 128-bit token in its URL; nothing else is reachable.
 */
class StreamServer(
    private val registry: MachineRegistry,
) : AutoCloseable {
    private data class Entry(
        val location: Location,
        val size: Long,
    )

    private val entries = ConcurrentHashMap<String, Entry>()
    private val tokens = ConcurrentHashMap<Location, String>()
    private val random = SecureRandom()
    private var server: HttpServer? = null
    private var executor: ExecutorService? = null

    /** A URL that serves [location] until [close]; the file's size is read now. */
    suspend fun url(location: Location): String {
        val size = size(location)
        val token =
            tokens.computeIfAbsent(location) {
                HexFormat.of().formatHex(ByteArray(16).also(random::nextBytes))
            }
        entries[token] = Entry(location, size)
        val name =
            URLEncoder
                .encode(PosixPath.name(location.path), StandardCharsets.UTF_8)
                .replace("+", "%20")
        return "http://127.0.0.1:${port()}/$token/$name"
    }

    @Synchronized
    override fun close() {
        server?.stop(0)
        executor?.shutdownNow()
        server = null
        executor = null
    }

    @Synchronized
    private fun port(): Int {
        val running =
            server
                ?: run {
                    val pool =
                        Executors.newCachedThreadPool { r ->
                            Thread(r, "review-stream").apply { isDaemon = true }
                        }
                    HttpServer
                        .create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
                        .apply {
                            createContext("/") { ex -> ex.use { handle(it) } }
                            executor = pool
                            start()
                        }.also {
                            server = it
                            executor = pool
                        }
                }
        return running.address.port
    }

    private suspend fun size(location: Location): Long {
        val result =
            registry
                .runner(location.machine)
                .run(registry.commands(location.machine).fileSize(location.path))
        if (!result.ok) {
            throw IOException(
                result.stderr.trim().ifEmpty { "cannot read size of ${location.path}" },
            )
        }
        return result.stdout.trim().toLongOrNull()
            ?: throw IOException("unexpected size output: ${result.stdout.trim()}")
    }

    private fun handle(ex: HttpExchange) {
        val head = ex.requestMethod == "HEAD"
        if (!head && ex.requestMethod != "GET") return ex.sendResponseHeaders(405, -1)
        val entry =
            entries[
                ex.requestURI.rawPath
                    .removePrefix("/")
                    .substringBefore('/'),
            ]
                ?: return ex.sendResponseHeaders(404, -1)
        val headers = ex.responseHeaders
        headers["Accept-Ranges"] = "bytes"
        headers["Content-Type"] = "application/octet-stream"
        val range =
            when (val r = parseRange(ex.requestHeaders.getFirst("Range"), entry.size)) {
                RangeResult.Unsatisfiable -> {
                    headers["Content-Range"] = "bytes */${entry.size}"
                    return ex.sendResponseHeaders(416, -1)
                }

                RangeResult.Whole -> {
                    null
                }

                is RangeResult.Part -> {
                    r.range
                }
            }
        val start = range?.first ?: 0L
        val length = if (range == null) entry.size else range.last - range.first + 1
        if (range != null) {
            headers["Content-Range"] = "bytes ${range.first}-${range.last}/${entry.size}"
        }
        val code = if (range == null) 200 else 206
        if (head || length == 0L) {
            headers["Content-Length"] = length.toString()
            return ex.sendResponseHeaders(code, -1)
        }
        ex.sendResponseHeaders(code, length)
        val running =
            registry
                .runner(entry.location.machine)
                .start(
                    registry
                        .commands(entry.location.machine)
                        .streamFrom(entry.location.path, start),
                )
        try {
            running.closeStdin()
            val input = running.process.inputStream
            val out = ex.responseBody
            val buf = ByteArray(256 * 1024)
            var left = length
            while (left > 0) {
                val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (n < 0) break
                out.write(buf, 0, n)
                left -= n
            }
            out.flush()
        } catch (_: IOException) {
            // The player closed the connection, usually to seek.
        } finally {
            running.process.destroyForcibly()
        }
    }

    sealed interface RangeResult {
        data object Whole : RangeResult

        data object Unsatisfiable : RangeResult

        data class Part(
            val range: LongRange,
        ) : RangeResult
    }

    companion object {
        private val SINGLE = Regex("""bytes=(\d*)-(\d*)""")

        /**
         * Parses a single-range `Range` header; anything it does not understand serves the whole
         * file.
         */
        fun parseRange(
            header: String?,
            size: Long,
        ): RangeResult {
            val m = header?.trim()?.let(SINGLE::matchEntire) ?: return RangeResult.Whole
            val [a, b] = m.destructured
            return when {
                a.isEmpty() && b.isEmpty() -> {
                    RangeResult.Whole
                }

                a.isEmpty() -> {
                    val n = b.toLongOrNull() ?: return RangeResult.Whole
                    if (n == 0L || size == 0L) {
                        RangeResult.Unsatisfiable
                    } else {
                        RangeResult.Part(maxOf(0L, size - n)..<size)
                    }
                }

                else -> {
                    val first = a.toLongOrNull() ?: return RangeResult.Whole
                    val last =
                        if (b.isEmpty()) {
                            size - 1
                        } else {
                            (b.toLongOrNull() ?: return RangeResult.Whole).coerceAtMost(size - 1)
                        }
                    when {
                        first >= size -> RangeResult.Unsatisfiable
                        last < first -> RangeResult.Whole
                        else -> RangeResult.Part(first..last)
                    }
                }
            }
        }
    }
}
