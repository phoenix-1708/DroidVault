package com.phoenix.droidvault.ui.theme

import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

/**
 * The app's one haptic voice.
 *
 * Before this existed the app had zero haptic feedback of any kind: every tap
 * was confirmed by ripple alone, which on a silent phone with the ringer off
 * confirms nothing at all. Haptics are the cheapest half of "the UI answers
 * the finger" — the other half is the press-scale on [DvButton] and
 * `DvMotion`.
 *
 * ## One gesture, one weight
 *
 * `tap` is the confirmation for a control being activated, and it is the ONLY
 * weight the app has, deliberately. A second weight ("important action") is a
 * second decision every future call site has to make, and a vocabulary nobody
 * maintains becomes noise: two haptic weights that differ by 10 ms are
 * indistinguishable, and the ones that differ enough to feel are felt as
 * "the app is buzzing at me". If a genuinely distinct weight is ever needed,
 * it gets named here first — not open-coded at a call site.
 *
 * ## Why `LongPress` and not the platform's click
 *
 * The platform exposes five haptic primitives (long press, drag start/end,
 * text-handle move, virtual key) and none of them is "a tap was accepted".
 * `LongPress` is the short, low-amplitude confirmation the platform itself
 * uses for accepted gestures, which is exactly the semantics of a control
 * acknowledging a press. It is also the one Android's own accessibility
 * guidance pairs with `performHapticFeedback` for confirmations.
 *
 * [HapticFeedback] no-ops on devices without a vibrator and when the system
 * haptics setting is off, so no capability check belongs here — the platform
 * already answers "can this device confirm with a buzz".
 */
class DvHaptics internal constructor(private val haptics: HapticFeedback) {

    /** A control was activated. The app's only haptic weight; see the class doc. */
    fun tap() {
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
    }
}

/**
 * The app's haptics, remembered for the caller's lifetime.
 *
 * Remembered against [LocalHapticFeedback] so a configuration change (the
 * system haptics toggle) swaps the wrapper instead of the wrapper holding a
 * stale one.
 */
@Composable
fun rememberDvHaptics(): DvHaptics {
    val haptics = LocalHapticFeedback.current
    return remember(haptics) { DvHaptics(haptics) }
}