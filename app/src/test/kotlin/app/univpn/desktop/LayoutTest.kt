package app.univpn.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import app.univpn.application.EngineRegistry
import app.univpn.desktop.model.Destination
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** The Dashboard uses the space there is, from the smallest window to a large screen. */
@OptIn(ExperimentalTestApi::class)
class LayoutTest {
    @TempDir
    lateinit var dir: Path

    private fun ComposeUiTest.place(text: String): DpRect = onNode(hasText(text)).getBoundsInRoot()

    @Test
    fun `columns follow the width, and nothing typed is lost`() = TestApp(dir, engines = EngineRegistry(listOf(ScriptedEngine()))).use { app ->
        seed(app)
        seedMany(app)
        var width by mutableStateOf(1900.dp)
        runDesktopComposeUiTest(1900, 1000) {
            setContent { Box(Modifier.requiredWidth(width).fillMaxHeight()) { App(app.models, app.desktop, dir) } }
            waitUntil(timeoutMillis = 8_000) { app.models.dashboard.state.value.profiles.size > MANY }
            waitForIdle()
            val list = place("Your VPNs")
            val recent = place("Recent connections")
            assertTrue(abs((recent.left - list.left).value) < 2 && recent.top > list.top, "Below each other: $list $recent")
            assertTrue(list.left > 700.dp, "Beside the status: $list")
            val search = onNode(hasContentDescription("Search profiles"))
            search.performTextInput("Branch 09")

            width = 1140.dp
            waitForIdle()
            assertTrue(abs((place("Recent connections").left - place("Your VPNs").left).value) < 2 && place("Recent connections").top > place("Your VPNs").top, "Below each other")
            width = 900.dp
            waitForIdle()
            assertTrue(place("Your VPNs").left < 300.dp, "One column")
            assertEquals("Branch 09", search.fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text)
        }
    }

    @Test
    fun `on the profiles page, edges line up and the scrollbar beside the list works`() = TestApp(dir, engines = EngineRegistry(listOf(ScriptedEngine()))).use { app ->
        seed(app)
        seedMany(app)
        runDesktopComposeUiTest(1555, 700) {
            setContent { App(app.models, app.desktop, dir) }
            app.models.navigator.open(Destination.PROFILES)
            waitUntil(timeoutMillis = 8_000) { app.models.profiles.state.value.all.size > MANY }
            app.models.profiles.edit(app.models.profiles.state.value.all.first { it.name == "Office" })
            waitUntil(timeoutMillis = 8_000) { onAllNodes(hasText("Edit profile")).fetchSemanticsNodes().isNotEmpty() }
            waitForIdle()
            // The fields fill the card, which has 20 dp of padding.
            val field = onAllNodes(hasSetTextAction() and hasText("Office"))[0].getBoundsInRoot()
            // The menu at the left has an "Add VPN" too.
            val add = onAllNodes(hasText("Add VPN")).run { fetchSemanticsNodes().indices.maxOf { this[it].getBoundsInRoot().right } }
            assertEquals(field.right.value + 20, add.value, 1f, "Button and cards")

            fun row() = onAllNodes(isSelectable() and hasText("example.com", substring = true))[0]
            val search = onNode(hasContentDescription("Search profiles")).getBoundsInRoot()
            assertEquals(search.right.value, row().getBoundsInRoot().right.value, 1f, "Search and list")

            val first = row().fetchSemanticsNode().config[SemanticsProperties.Text].first().text
            onRoot().performMouseInput { click(Offset((search.right + 10.dp).toPx(), height - 60f)) }
            waitForIdle()
            assertNotEquals(first, row().fetchSemanticsNode().config[SemanticsProperties.Text].first().text, "The list has moved")
        }
    }

    @Test
    fun `the other pages have one column, equally wide`() = TestApp(dir, engines = EngineRegistry(listOf(ScriptedEngine()))).use { app ->
        seed(app)
        runDesktopComposeUiTest(1918, 4000) {
            setContent { App(app.models, app.desktop, dir) }
            val pages = mapOf(
                Destination.ADD to listOf("Or enter the details yourself"),
                Destination.DIAGNOSTICS to listOf("System", "Requirements", "Your data"),
                Destination.GUIDE to listOf("How it works", "What were you given?"),
                Destination.ABOUT to listOf("Updates", "Developer", "Privacy", "Open source software"),
                Destination.SETTINGS to listOf("General", "Appearance", "Connection", "Security", "Your data", "Logs"),
            )
            for ((page, headings) in pages) {
                app.models.navigator.open(page)
                waitUntil(timeoutMillis = 8_000) { onAllNodes(hasText(headings.last())).fetchSemanticsNodes().isNotEmpty() }
                waitForIdle()
                val places = headings.map { onAllNodes(hasText(it))[0].getBoundsInRoot() }
                // A heading stands above its card, or in it, which is 20 dp further in.
                for ((above, below) in places.zipWithNext()) assertTrue(abs((above.left - below.left).value) < 22 && below.top > above.top, "$page: $places")
                // The page's title marks its left edge. The first one is in the menu.
                val left = onAllNodes(hasText(page.title)).run { fetchSemanticsNodes().indices.maxOf { this[it].getBoundsInRoot().left } }
                assertEquals(232f + (1918 - 232 - 1100) / 2f, left.value, 1f, page.title)
            }
        }
    }
}
