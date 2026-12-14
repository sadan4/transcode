package zip.sadan.transcode.log

import ch.qos.logback.core.PropertyDefinerBase
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineExceptionHandler
import zip.sadan.transcode.machine.AppPaths

private val logger = KotlinLogging.logger {}

/** Gives `logback.xml` the log folder, so [AppPaths] stays the one place paths are decided. */
class LogDirDefiner : PropertyDefinerBase() {
    override fun getPropertyValue(): String = AppPaths.logDir.toString()
}

object Logging {
    /** Logs exceptions no one caught, on any thread, before the default handler prints them. */
    fun installUncaughtHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            logger.error(e) { "uncaught exception on thread ${t.name}" }
            previous?.uncaughtException(t, e)
        }
    }

    /** For a supervisor scope: a failed child is logged instead of only printed to stderr. */
    val coroutineHandler = CoroutineExceptionHandler { ctx, e ->
        logger.error(e) { "coroutine failed: $ctx" }
    }

    /** [s] cut to [max] chars, with how much was cut. */
    fun clip(s: String, max: Int = 2000): String =
        if (s.length <= max) s else s.take(max) + "… (${s.length - max} more chars)"

    /** [s] cut to its last [max] chars, for text whose end is what matters. */
    fun clipStart(s: String, max: Int = 2000): String =
        if (s.length <= max) s else "(${s.length - max} chars before) …" + s.takeLast(max)
}
