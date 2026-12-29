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
import androidx.compose.ui.unit.dp
import app.univpn.desktop.design.UniColors
import app.univpn.desktop.design.UniIcons
import java.nio.file.Files
import java.nio.file.Path

/** `./gradlew :app:renderIcon` draws the application icon from the same logo the UI uses. */
fun main(args: Array<String>) {
    val scene = ImageComposeScene(512, 512) {
        Box(Modifier.fillMaxSize().padding(24.dp).background(UniColors.Light.accent, RoundedCornerShape(108.dp)), Alignment.Center) {
            Icon(UniIcons.Logo, null, Modifier.size(372.dp), Color.White)
        }
    }
    val png = checkNotNull(scene.render().encodeToData()).bytes
    scene.close()
    args.forEach { Files.write(Path.of(it), png) }
}
