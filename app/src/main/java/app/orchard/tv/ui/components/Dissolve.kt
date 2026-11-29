package app.orchard.tv.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier

/**
 * The new content fades in over the old, which stays whole beneath it until it is covered.
 *
 * A Crossfade fades both at once: two opaque pictures at half each cover only three quarters of
 * the screen mid-way, and the black behind them shows through as a dip. Only for content that is
 * opaque and covers the same area, or the old would vanish in one frame at the end.
 *
 * Each target is held in a [Shown] that is emptied once the change is over. The transition's own
 * state keeps the targets it last went between (Compose's state records hold a value until a
 * later write reuses them), and the targets here are full-screen pictures: after the aerial
 * wallpaper, the film's last picture and the one before it stayed in memory under the next
 * wallpaper, 8 MB each at 1080p and 33 MB in 4K, until the wallpaper changed again (emulator,
 * Android 14: native heap +17 MB, two 1920x1080 bitmaps held by the "ambient" transition).
 * Emptied, what the records keep is an empty box.
 */
@Composable
fun <T> Dissolve(
    targetState: T,
    durationMs: Int,
    easing: Easing,
    modifier: Modifier = Modifier,
    label: String = "dissolve",
    content: @Composable (T) -> Unit,
) {
    val shown = remember(targetState) { Shown(targetState) }
    val passed = remember { ArrayList<Shown<T>>() }
    SideEffect { if (passed.lastOrNull() !== shown) passed += shown }
    val transition = updateTransition(shown, label)
    val settled = transition.currentState === transition.targetState
    LaunchedEffect(settled, shown) {
        if (settled) Shown.emptyAllBut(passed, shown)
    }
    transition.AnimatedContent(
        modifier = modifier,
        transitionSpec = {
            (fadeIn(tween(durationMs, easing = easing)) togetherWith ExitTransition.KeepUntilTransitionsFinished)
                .using(null)
        },
    ) { s -> if (s.held) content(s.value) }
}

/** A target of [Dissolve], let go of once another has replaced it on screen. */
class Shown<T>(value: T) {
    private var kept: Any? = value

    /** False once emptied: there is nothing left to draw. */
    var held = true; private set

    @Suppress("UNCHECKED_CAST")
    val value: T get() = kept as T

    fun empty() {
        held = false
        kept = null
    }

    companion object {
        /** Empties every one of [passed] but [current], and keeps only that. */
        fun <T> emptyAllBut(passed: MutableList<Shown<T>>, current: Shown<T>) {
            for (s in passed) if (s !== current) s.empty()
            passed.retainAll { it === current }
        }
    }
}
