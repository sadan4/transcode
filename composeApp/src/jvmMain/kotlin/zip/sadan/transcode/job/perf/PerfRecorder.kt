package zip.sadan.transcode.job.perf

import zip.sadan.transcode.machine.Machine

/** Where [zip.sadan.transcode.job.JobRunner] reports what it measured; [PerfStats] in the app. */
interface PerfRecorder {
    fun encode(
        machine: Machine,
        preset: String,
        pixelRate: Double?,
        byteRate: Double?,
    )

    fun transfer(
        from: Machine,
        to: Machine,
        bytesPerSec: Double,
    )

    /** The current rate of the copy [key] is running, or null once it ended. */
    fun live(
        key: String,
        from: Machine,
        to: Machine,
        bytesPerSec: Double?,
    )

    fun outRatio(
        preset: String,
        ratio: Double,
    )

    object None : PerfRecorder {
        override fun encode(
            machine: Machine,
            preset: String,
            pixelRate: Double?,
            byteRate: Double?,
        ) = Unit

        override fun transfer(
            from: Machine,
            to: Machine,
            bytesPerSec: Double,
        ) = Unit

        override fun live(
            key: String,
            from: Machine,
            to: Machine,
            bytesPerSec: Double?,
        ) = Unit

        override fun outRatio(
            preset: String,
            ratio: Double,
        ) = Unit
    }
}
