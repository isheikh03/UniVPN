package app.univpn.desktop.design

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/** How wide a page may get. A wider window leaves the same space on both sides. */
object PageWidth {
    /** Pages whose cards stand below each other. The same for all, so that nothing jumps when changing the page. */
    val STANDARD = 1100.dp

    /** Pages with two columns. */
    val WIDE = 1400.dp
}

/** One column: its share of the width, and the numbers of the sections in it, from top to bottom. */
class ColumnPlan(val weight: Float, val sections: List<Int>)

/**
 * Sections below each other, or in the columns that [plan] chooses for the width. They are only moved, never rebuilt, so
 * what the user typed or opened survives a change of the window's size. Empty sections take no space.
 */
@Composable
fun Columns(vararg sections: @Composable () -> Unit, plan: (width: Dp) -> List<ColumnPlan>) = BoxWithConstraints {
    val columns = plan(maxWidth).ifEmpty { listOf(ColumnPlan(1f, sections.indices.toList())) }
    Layout({ sections.forEach { section -> Column(verticalArrangement = Arrangement.spacedBy(GAP)) { section() } } }) { measurables, constraints ->
        val gap = GAP.roundToPx()
        val between = BETWEEN.roundToPx()
        val room = constraints.maxWidth - between * (columns.size - 1)
        val total = columns.sumOf { it.weight.toDouble() }
        val placed = mutableListOf<Triple<Placeable, Int, Int>>()
        var x = 0
        var height = 0
        for (column in columns) {
            val width = (room * column.weight / total).roundToInt()
            var y = 0
            for (section in column.sections) {
                val item = measurables[section].measure(Constraints(minWidth = width, maxWidth = width))
                if (item.height > 0 && y > 0) y += gap
                placed += Triple(item, x, y)
                y += item.height
            }
            height = maxOf(height, y)
            x += width + between
        }
        layout(constraints.maxWidth, height) { placed.forEach { (item, left, top) -> item.placeRelative(left, top) } }
    }
}

private val GAP = 20.dp
private val BETWEEN = 24.dp
