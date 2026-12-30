package com.phoenix.droidvault.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.phoenix.droidvault.ui.theme.DvMotion

/**
 * The app's entrance: a surface that arrives fades up into place instead of
 * simply being there.
 *
 * Several surfaces — the empty state, the trash card, the import progress
 * panel — pop into existence at full opacity between frames, which reads as a
 * glitch rather than an arrival. One named entrance keeps every one of them
 * arriving the same way: [DvMotion.standard] on [DvMotion.easing], a short
 * rise, no bounce. Bounce on a surface the user is about to READ is the same
 * mistake as a bouncing label (see `DvMotion.Springs.settle`).
 *
 * Applied at the composition where the surface first appears; it does not
 * replay on recomposition, and it costs one alpha plus one translation on the
 * render thread.
 *
 * Why a helper and not `AnimatedVisibility`: these surfaces are already
 * conditionally composed by their callers (`if (batches.isEmpty()) return`,
 * `if (running) …`), and wrapping each in an `AnimatedVisibility` would add a
 * second visibility state machine that can disagree with the caller's `if`.
 * The entrance owns only the arrival, never the presence.
 */
@Composable
fun Modifier.dvEnter(): Modifier {
    var arrived by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { arrived = true }
    val progress by animateFloatAsState(
        targetValue = if (arrived) 1f else 0f,
        animationSpec = DvMotion.settle(DvMotion.standard),
        label = "dvEnter"
    )
    val risePx = with(LocalDensity.current) { 12.dp.toPx() }
    return graphicsLayer {
        alpha = progress
        translationY = (1f - progress) * risePx
    }
}