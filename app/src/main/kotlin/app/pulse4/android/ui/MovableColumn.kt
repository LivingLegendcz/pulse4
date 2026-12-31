package app.pulse4.android.ui

import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex

/** Řádky pod sebou, které jdou podržením a tažením přeskládat; [onMove] dostane pořadí řádku a posun o jedno místo. */
@Suppress("FunctionNaming")
@Composable
internal fun <T> MovableColumn(items: List<T>, onMove: (Int, Int) -> Unit, row: @Composable (Int, T) -> Unit) {
    val heights = remember { mutableStateMapOf<Int, Int>() }
    var dragged by remember { mutableIntStateOf(-1) }
    var offset by remember { mutableFloatStateOf(0f) }
    val move by rememberUpdatedState(onMove)
    val count by rememberUpdatedState(items.size)
    Column(
        Modifier.pointerInput(Unit) {
            detectDragGesturesAfterLongPress(
                onDragStart = { start ->
                    var y = start.y
                    dragged = (0 until count).firstOrNull { i -> (heights[i] ?: 0).let { h -> (y < h).also { y -= h } } } ?: -1
                    offset = 0f
                },
                onDragEnd = { dragged = -1 }, onDragCancel = { dragged = -1 },
            ) { change, by ->
                if (dragged < 0) return@detectDragGesturesAfterLongPress
                change.consume()
                offset += by.y
                val side = if (offset > 0) 1 else -1
                val neighbour = heights[dragged + side]?.takeIf { dragged + side in 0 until count } ?: return@detectDragGesturesAfterLongPress
                if (offset * side > neighbour / 2) {
                    // Výšky se prohodí hned, aby další pohyb nečekal na nové rozložení.
                    heights[dragged + side] = heights[dragged] ?: neighbour
                    heights[dragged] = neighbour
                    move(dragged, side)
                    dragged += side
                    offset -= side * neighbour
                }
            }
        },
    ) {
        items.forEachIndexed { i, item ->
            val lifted = i == dragged
            Box(Modifier.zIndex(if (lifted) 1f else 0f).graphicsLayer { translationY = if (lifted) offset else 0f; shadowElevation = if (lifted) 12f else 0f }.onSizeChanged { heights[i] = it.height }.padding(vertical = 4.dp)) { row(i, item) }
        }
    }
}
