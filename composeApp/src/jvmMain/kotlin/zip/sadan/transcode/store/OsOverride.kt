package zip.sadan.transcode.store

import kotlinx.serialization.Serializable

@Serializable
enum class OsOverride {
    Auto,
    Posix,
    Windows,
}
