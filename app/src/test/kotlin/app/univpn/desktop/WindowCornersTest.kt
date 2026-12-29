package app.univpn.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import java.awt.Frame
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class WindowCornersTest {
    @Test
    fun `only on GNOME, whose title bars are round`() {
        listOf("GNOME", "ubuntu:GNOME", "GNOME-Classic:GNOME").forEach { assertTrue(WindowCorners.wanted(it), it) }
        listOf(null, "", "KDE", "XFCE", "X-Cinnamon").forEach { assertFalse(WindowCorners.wanted(it), "$it") }
    }

    @Test
    fun `a window that touches the edges of the screen is square`() {
        assertTrue(WindowCorners.rounded(Frame.NORMAL))
        assertFalse(WindowCorners.rounded(Frame.MAXIMIZED_BOTH))
        assertFalse(WindowCorners.rounded(Frame.MAXIMIZED_VERT))
    }

    @Test
    fun `the lower corners change their shape, and the content stays`() = runDesktopComposeUiTest(200, 100) {
        var round by mutableStateOf(true)
        var started by mutableIntStateOf(0)
        setContent {
            WindowCorners.Corners(round, focused = true) {
                remember { started++ }
                Box(Modifier.fillMaxSize().background(Color.White))
            }
        }
        fun corners() = onRoot().captureToImage().toPixelMap().let { listOf(it[0, 0], it[199, 0], it[0, 99], it[199, 99]) }
        corners().let {
            assertEquals(listOf(Color.White, Color.White), it.take(2), "The title bar is above these")
            it.drop(2).forEach { lower -> assertNotEquals(Color.White, lower) }
        }
        round = false
        waitForIdle()
        assertEquals(List(4) { Color.White }, corners())
        assertEquals(1, started)
    }
}
