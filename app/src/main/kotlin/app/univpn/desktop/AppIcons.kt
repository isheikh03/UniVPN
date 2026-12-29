package app.univpn.desktop

import app.univpn.domain.ConnectionPhase
import app.univpn.platform.Pixels
import java.awt.AlphaComposite
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.nio.ByteBuffer
import javax.imageio.ImageIO

/** The logo in the sizes the desktop asks for. The tray version has a coloured dot for the connection state. */
object AppIcons {
    private val logo: BufferedImage = checkNotNull(AppIcons::class.java.getResourceAsStream("/univpn.png")) { "Icon missing" }.use(ImageIO::read)
    val large: Pixels by lazy { draw(64, null, faded = false) }

    fun tray(phase: ConnectionPhase): List<Pixels> {
        val dot = when (phase) {
            ConnectionPhase.CONNECTED -> Color(0x2FBF71)
            ConnectionPhase.FAILED -> Color(0xE5484D)
            ConnectionPhase.DISCONNECTED -> null
            else -> Color(0xF5A524)
        }
        return listOf(22, 32, 48).map { draw(it, dot, faded = phase == ConnectionPhase.DISCONNECTED) }
    }

    private fun draw(size: Int, dot: Color?, faded: Boolean): Pixels {
        val image = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
        val g = image.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
        if (faded) g.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, 0.6f)
        g.drawImage(logo.getScaledInstance(size, size, java.awt.Image.SCALE_SMOOTH), 0, 0, null)
        if (dot != null) {
            val d = size * 9 / 20
            g.composite = AlphaComposite.Clear
            g.fillOval(size - d - 1, size - d - 1, d + 2, d + 2)
            g.composite = AlphaComposite.SrcOver
            g.color = dot
            g.fillOval(size - d, size - d, d - 1, d - 1)
        }
        g.dispose()
        val bytes = ByteBuffer.allocate(size * size * 4)
        image.getRGB(0, 0, size, size, null, 0, size).forEach(bytes::putInt)
        return Pixels(size, bytes.array())
    }
}
