package zip.sadan.transcode.job

/** One executor run: what a job does next, and which slot it holds while doing it. */
enum class Phase {
    StageIn,
    Encode,
    StageOut,
}
