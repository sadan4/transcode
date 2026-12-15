package zip.sadan.transcode.review

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import zip.sadan.transcode.fs.PosixPath
import zip.sadan.transcode.job.Job
import zip.sadan.transcode.job.Transfer
import zip.sadan.transcode.machine.AppPaths
import zip.sadan.transcode.machine.Location
import zip.sadan.transcode.machine.Machine
import zip.sadan.transcode.machine.MachineRegistry
import java.io.File
import java.nio.file.Path

class Player(
    private val registry: MachineRegistry,
    private val transfer: Transfer,
    /** Turns a remote file into something VLC can open and seek in; see [StreamServer]. */
    private val streamUrl: suspend (Location) -> String = StreamServer(registry)::url,
    private val launch: (List<String>) -> Unit = ::launchDetached,
) {
    companion object {
        private fun launchDetached(argv: List<String>) {
            ProcessBuilder(argv)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        }
    }

    suspend fun play(location: Location) {
        val target =
            when (location.machine) {
                Machine.Local -> location.path
                is Machine.Remote -> streamUrl(location)
            }
        withContext(Dispatchers.IO) { launch(listOf("vlc", target)) }
    }

    /** Plays the local review copy when the job kept one, else the output at its final path. */
    suspend fun playOutput(job: Job) = playPreferring(job.reviewCopy, job.output)

    /** Plays the kept local copy of a remote source when there is one, else the source itself. */
    suspend fun playOriginal(job: Job) = playPreferring(job.reviewInput, job.source)

    private suspend fun playPreferring(
        localCopy: String?,
        fallback: Location,
    ) {
        val local = localCopy?.takeIf { withContext(Dispatchers.IO) { File(it).isFile } }
        if (local == null) {
            play(fallback)
        } else {
            withContext(Dispatchers.IO) { launch(listOf("vlc", local)) }
        }
    }

    suspend fun downloadAndPlay(
        jobId: String,
        location: Location,
        onProgress: (Double?) -> Unit,
    ) {
        val dest = cacheDir(jobId).resolve(PosixPath.name(location.path))
        transfer.copy(
            jobId,
            location,
            Location(Machine.Local, dest.toString()),
            onProgress = onProgress,
        )
        withContext(Dispatchers.IO) { launch(listOf("vlc", dest.toString())) }
    }

    fun clearCache(jobId: String) {
        cacheDir(jobId).toFile().deleteRecursively()
    }

    private fun cacheDir(jobId: String): Path = AppPaths.localCacheDir.resolve("review").resolve(jobId)
}
