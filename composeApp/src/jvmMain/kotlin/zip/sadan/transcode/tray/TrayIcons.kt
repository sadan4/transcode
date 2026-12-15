package zip.sadan.transcode.tray

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import java.awt.image.BufferedImage
import java.nio.ByteBuffer

/** Sizes panels commonly draw tray icons at; the panel scales the nearest one. */
private val PIXMAP_SIZES = listOf(16, 22, 24, 32, 48, 64, 128)

/** Renders [icon] at the usual tray sizes. Needs Compose's graphics, so call it from the UI. */
fun trayPixmaps(icon: Painter): List<Pixmap> = PIXMAP_SIZES.map { pixmap(render(icon, it)) }

/** [image] as a StatusNotifierItem pixmap: ARGB32, unpremultiplied, in network byte order. */
fun pixmap(image: BufferedImage): Pixmap {
    val w = image.width
    val h = image.height
    val argb = image.getRGB(0, 0, w, h, null, 0, w)
    val bytes = ByteBuffer.allocate(argb.size * 4) // big-endian
    bytes.asIntBuffer().put(argb)
    return Pixmap(w, h, bytes.array())
}

private fun render(
    icon: Painter,
    size: Int,
): BufferedImage {
    val drawn = icon.toAwtImage(Density(1f), LayoutDirection.Ltr, Size(size.toFloat(), size.toFloat()))
    val out = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
    val g = out.createGraphics()
    try {
        g.drawImage(drawn, 0, 0, size, size, null)
    } finally {
        g.dispose()
    }
    return out
}
