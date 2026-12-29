package app.univpn.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.ui.Alignment
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import app.univpn.desktop.design.UniColors
import app.univpn.desktop.design.UniIcons
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path

/** `./gradlew :app:renderIcon` draws the application icon from the same logo the UI uses. */
fun main(args: Array<String>) {
    args.forEach { file ->
        Files.write(
            Path.of(file),
            when (file.substringAfterLast('.')) {
                "ico" -> ico(listOf(16, 20, 24, 32, 40, 48, 64, 256))
                "icns" -> icns()
                else -> png(512)
            },
        )
    }
}

/** Without [wanted], small icons get no margin, because they need every pixel. */
private fun png(size: Int, wanted: Float = if (size <= 48) 0f else 24f): ByteArray {
    val scene = ImageComposeScene(size, size) {
        val unit = with(LocalDensity.current) { size.toDp() } / 512
        Box(Modifier.fillMaxSize().padding(unit * wanted).background(UniColors.Light.accent, RoundedCornerShape(unit * 108)), Alignment.Center) {
            Icon(UniIcons.Logo, null, Modifier.size(unit * (396 - wanted)), Color.White)
        }
    }
    return checkNotNull(scene.render().encodeToData()).bytes.also { scene.close() }
}

/** The icon format of Windows: a table, then one PNG for each size. */
private fun ico(sizes: List<Int>): ByteArray {
    val images = sizes.map(::png)
    val table = 6 + 16 * sizes.size
    val out = ByteBuffer.allocate(table + images.sumOf { it.size }).order(ByteOrder.LITTLE_ENDIAN)
    out.putShort(0).putShort(1).putShort(sizes.size.toShort())
    var offset = table
    sizes.zip(images).forEach { (size, image) ->
        // 256 is written as 0. Then: no palette, one plane, 32 bits for each pixel.
        out.put(size.toByte()).put(size.toByte()).putShort(0).putShort(1).putShort(32).putInt(image.size).putInt(offset)
        offset += image.size
    }
    images.forEach(out::put)
    return out.array()
}

/** The icon format of macOS: a PNG for each size, under Apple's name for it. All programs there leave the same margin. */
private fun icns(): ByteArray {
    val images = listOf("ic11" to 32, "ic12" to 64, "ic07" to 128, "ic13" to 256, "ic08" to 256, "ic14" to 512, "ic09" to 512, "ic10" to 1024).map { (name, size) -> name to png(size, 50f) }
    val out = ByteBuffer.allocate(8 + images.sumOf { it.second.size + 8 })
    out.put("icns".toByteArray()).putInt(out.capacity())
    images.forEach { (name, image) -> out.put(name.toByteArray()).putInt(image.size + 8).put(image) }
    return out.array()
}
