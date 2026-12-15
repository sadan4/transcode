package zip.sadan.transcode.machine

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import zip.sadan.transcode.log.Logging
import java.util.concurrent.atomic.AtomicLong

private val logger = KotlinLogging.logger {}

/**
 * Logs every command [inner] runs: what, where, exit code, time and stderr at DEBUG; stdout at
 * TRACE. Each command gets a number so its start and end lines can be matched.
 */
class LoggedRunner(
    private val inner: CommandRunner,
) : CommandRunner by inner {
    override suspend fun run(cmd: Cmd): CommandResult {
        val n = counter.incrementAndGet()
        logger.debug { "#$n ${machine.id} running command" }
        logger.trace { "#$n ${machine.id} run: ${describe(cmd)}" }
        val start = System.nanoTime()
        val r =
            try {
                inner.run(cmd)
            } catch (e: CancellationException) {
                logger.debug { "#$n cancelled after ${ms(start)} ms" }
                throw e
            } catch (e: Exception) {
                logger.warn(e) { "#$n ${machine.id} could not run: ${describe(cmd)}" }
                throw e
            }
        logger.debug {
            "#$n exit ${r.exitCode} in ${ms(start)} ms, stdout ${r.stdout.length} chars" +
                r.stderr.trim().let { if (it.isEmpty()) "" else ", stderr: ${Logging.clip(it)}" }
        }
        logger.trace { "#$n stdout: ${Logging.clip(r.stdout)}" }
        return r
    }

    override fun start(cmd: Cmd): RunningProcess {
        val n = counter.incrementAndGet()
        logger.debug { "#$n ${machine.id} start: ${describe(cmd)}" }
        val start = System.nanoTime()
        val p =
            try {
                inner.start(cmd)
            } catch (e: Exception) {
                logger.warn(e) { "#$n ${machine.id} could not start: ${describe(cmd)}" }
                throw e
            }
        val pid = p.process.pid()
        logger.debug { "#$n started as pid $pid" }
        p.process.onExit().thenAccept {
            logger.debug { "#$n pid $pid exited ${it.exitValue()} after ${ms(start)} ms" }
        }
        return p
    }

    companion object {
        private val counter = AtomicLong()

        private fun ms(startNanos: Long) = (System.nanoTime() - startNanos) / 1_000_000

        /** The argv as a shell would read it; a PowerShell script is shown decoded. */
        fun describe(cmd: Cmd): String {
            PowerShell.script(cmd)?.let {
                return "powershell script: ${Logging.clipStart(it)}"
            }
            val argv = Logging.clip(ShellQuote.joinMinimal(cmd.argv))
            return if (cmd.stdin == null) argv else "$argv <<< ${Logging.clip(cmd.stdin)}"
        }
    }
}
