package app.orcamobile.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// A phone held sideways has the width but not the height for bars above and below the plate. There, what is
// otherwise at the top and at the foot stands in one panel at the right, and the 3D view has the rest to itself.
// A tablet has room for the upright layout either way.

/** Whether the window is that of a phone held sideways: wide enough for a panel beside the view, too low for bars. */
@Composable
fun sideways(): Boolean = LocalConfiguration.current.let { it.screenWidthDp >= 560 && it.screenHeightDp < 520 && it.screenWidthDp > it.screenHeightDp }

/** While something is typed there the keyboard leaves a strip of the screen: a sheet folds its title and tabs away for it. */
@Composable
fun typingSideways(): Boolean = sideways() && WindowInsets.ime.getBottom(LocalDensity.current) > 0

/** What the system puts at the edges: its bars, and the camera hole of a phone on its side. */
private val edges: WindowInsets @Composable get() = WindowInsets.systemBars.union(WindowInsets.displayCutout)

/** How much of the window's width the side panel takes, with what the system keeps for itself at that edge. */
@Composable
fun sidePanelWidth(): Dp {
    val end = with(LocalDensity.current) { edges.getRight(this, LocalLayoutDirection.current).toDp() }
    return (LocalConfiguration.current.screenWidthDp * 0.42f).dp.coerceIn(320.dp, 360.dp) + end
}

/** The 3D view beside the panel. Upright it is the whole window, with the bars over it. */
@Composable
fun Modifier.besidePanel(): Modifier = if (sideways()) padding(end = sidePanelWidth()) else this

/** Keeps what lies over the 3D view clear of the system's bars and the camera hole on the side away from the panel. */
@Composable
fun Modifier.clearOfEdges(): Modifier = windowInsetsPadding(edges.only(WindowInsetsSides.Start + WindowInsetsSides.Vertical))

/** Keeps a whole page clear of them, at both sides. */
@Composable
fun Modifier.clearOfSides(): Modifier = windowInsetsPadding(edges.only(WindowInsetsSides.Horizontal))

@Composable
fun BoxScope.SidePanel(content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.align(Alignment.CenterEnd).width(sidePanelWidth()).fillMaxHeight(), color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(topStart = 24.dp, bottomStart = 24.dp), tonalElevation = 3.dp) {
        Column(Modifier.fillMaxSize().windowInsetsPadding(edges.union(WindowInsets.ime).only(WindowInsetsSides.End + WindowInsetsSides.Vertical)), content = content)
    }
}
