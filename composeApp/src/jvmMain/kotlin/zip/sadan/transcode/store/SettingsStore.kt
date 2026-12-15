package zip.sadan.transcode.store

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.exists
import kotlin.io.path.readText

private val logger = KotlinLogging.logger {}

class SettingsStore(
    private val file: Path,
) {
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            prettyPrint = true
        }
    private val state = MutableStateFlow(load())

    val settings: StateFlow<Settings> = state

    @Synchronized
    fun update(transform: (Settings) -> Settings) {
        val next = transform(state.value)
        write(next)
        state.value = next
    }

    private fun load(): Settings {
        if (!file.exists()) return Settings()
        return try {
            json.decodeFromString<Settings>(file.readText())
        } catch (e: Exception) {
            val bad = file.resolveSibling(file.fileName.toString() + ".bad")
            logger.error(e) { "cannot read $file; moving it to $bad and using defaults" }
            Files.move(file, bad, StandardCopyOption.REPLACE_EXISTING)
            Settings()
        }
    }

    private fun write(s: Settings) {
        val dir = file.toAbsolutePath().parent
        Files.createDirectories(dir)
        val tmp = Files.createTempFile(dir, file.fileName.toString(), ".tmp")
        try {
            Files.writeString(tmp, json.encodeToString(Settings.serializer(), s))
            Files.move(
                tmp,
                file,
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } finally {
            Files.deleteIfExists(tmp)
        }
    }
}
