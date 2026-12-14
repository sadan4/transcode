package zip.sadan.transcode.ui

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val units = listOf("KiB", "MiB", "GiB", "TiB", "PiB")

fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    var v = bytes / 1024.0
    var i = 0
    while (v >= 1024 && i < units.lastIndex) {
        v /= 1024
        i++
    }
    return String.format(Locale.ROOT, "%.1f %s", v, units[i])
}

fun formatDuration(sec: Double): String {
    val total = sec.toLong()
    return String.format(Locale.ROOT, "%d:%02d:%02d", total / 3600, total % 3600 / 60, total % 60)
}

private val mtimeFormat =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault())

fun formatMtime(ms: Long): String =
    if (ms <= 0) "" else mtimeFormat.format(Instant.ofEpochMilli(ms))
