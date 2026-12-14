package zip.sadan.transcode.machine

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

object AppPaths {
    private fun env(name: String): String? = System.getenv(name)?.takeIf { it.isNotEmpty() }

    private val home: Path
        get() = Path.of(System.getProperty("user.home"))

    val configDir: Path
        get() =
            (env("XDG_CONFIG_HOME")?.let(Path::of) ?: home.resolve(".config")).resolve("transcode")

    val localCacheDir: Path
        get() =
            (env("XDG_CACHE_HOME")?.let(Path::of) ?: home.resolve(".cache")).resolve("transcode")

    /** Rotated log files; see `logback.xml`. */
    val logDir: Path
        get() =
            (env("XDG_STATE_HOME")?.let(Path::of) ?: home.resolve(".local/state"))
                .resolve("transcode")
                .resolve("logs")

    val controlDir: Path by lazy {
        val dir =
            env("XDG_RUNTIME_DIR")?.let { Path.of(it).resolve("transcode") }
                ?: Path.of("/tmp/transcode-${System.getProperty("user.name")}")
        val perms = PosixFilePermissions.fromString("rwx------")
        if (!Files.isDirectory(dir)) {
            Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(perms))
        }
        Files.setPosixFilePermissions(dir, perms)
        dir
    }
}
