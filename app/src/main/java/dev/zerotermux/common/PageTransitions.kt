package dev.zerotermux.common

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.ui.unit.IntOffset

/** Going deeper: the new page comes in from the right, over the old one, which moves left. */
internal fun pageForward(): ContentTransform = pageShift(forward = true)

/** Going back: the page on top moves right and fades, uncovering the previous page beneath. */
internal fun pageBackward(): ContentTransform = pageShift(forward = false)

/**
 * Both pages travel a quarter of the width over the whole transition, one above the other.
 * Only the page on top fades: going deeper the new page fades in above the old one, going back
 * the page being left fades out above the previous one, and the page beneath stays opaque. When
 * both pages faded at once they were half transparent together in the middle and the screen
 * flashed nearly empty; with the new page's fade delayed it only appeared when it had almost
 * stopped moving, so entering read as a jump while going back did not.
 * Every page draws the theme background, so the page beneath shows only through the fade.
 */
private fun pageShift(forward: Boolean): ContentTransform {
    val length = PAGE_TRANSITION_MS
    val slide = tween<IntOffset>(length, easing = FastOutSlowInEasing)
    val fade = tween<Float>(length * 3 / 5)
    val direction = if (forward) 1 else -1
    val enter = slideInHorizontally(slide) { direction * it / 4 }
    val exit = slideOutHorizontally(slide) { -direction * it / 4 }
    return if (forward) {
        (enter + fadeIn(fade)) togetherWith exit
    } else {
        (enter togetherWith (exit + fadeOut(fade))).apply { targetContentZIndex = -1f }
    }
}

/**
 * Switching between top-level destinations: the new page fades and grows in over the old one,
 * which stays opaque beneath until the new one is fully drawn. Fading the old page out first
 * left a moment with neither page on screen.
 */
internal fun fadeThrough(): ContentTransform {
    val length = MotionScale.ms(280)
    return (fadeIn(tween(length)) + scaleIn(tween(length), initialScale = 0.94f)) togetherWith
        fadeOut(tween(length, easing = HoldUntilEnd))
}

/** An exit that keeps the leaving content fully drawn until the transition ends, then removes it. */
internal val HoldUntilEnd = Easing { if (it < 1f) 0f else 1f }
