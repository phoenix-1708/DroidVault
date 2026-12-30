package com.phoenix.droidvault.utils

import android.content.SharedPreferences
import androidx.core.content.edit
import com.phoenix.droidvault.ui.theme.AccentContrast
import com.phoenix.droidvault.ui.theme.AccentSeed
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The theme keys of `droidvault_prefs`, extracted from MainViewModel.
 *
 * Kept as its own class so the ViewModel delegates instead of holding five
 * more screens' worth of state. The key names and defaults are unchanged; this
 * is a move, not a behaviour change.
 */
class ThemePreferences(private val prefs: SharedPreferences) {

    private val _themeMode = MutableStateFlow(prefs.getInt("theme_mode", 0))
    val themeMode: StateFlow<Int> = _themeMode.asStateFlow()

    fun setTheme(mode: Int) {
        _themeMode.value = mode
        prefs.edit { putInt("theme_mode", mode) }
    }

    /**
     * Dynamic colour is OFF unless the user turns it on.
     *
     * The default was `true`, so every install inherited the wallpaper's palette
     * — including the eight `DvRole` accents, which are contrast-tested against
     * Droid Vault's own surfaces. On a pastel wallpaper a "success" green drops
     * below the 4.5:1 body-text ratio, so a state that is supposed to read as
     * safe can read as a faint smudge, and the app's accent system stops being
     * one thing. Dynamic colour is a good opt-in and a bad identity: it makes the
     * same screen a different colour on every device.
     *
     * The key was already written by `setDynamicColor`, so existing installs
     * keep whatever they chose — only a fresh install sees the new default.
     */
    private val _dynamicColor = MutableStateFlow(prefs.getBoolean("dynamic_color", false))
    val dynamicColor: StateFlow<Boolean> = _dynamicColor.asStateFlow()

    fun setDynamicColor(enabled: Boolean) {
        _dynamicColor.value = enabled
        prefs.edit { putBoolean("dynamic_color", enabled) }
    }

    /**
     * The accent the user chose, or the app's own plum.
     *
     * `accent_seed` holds the chosen colour; 0 means "the app's own". The
     * contrast step is separate, because "I want a different colour" and "I
     * want it quieter" are two different wishes.
     */
    private val _accent = MutableStateFlow(readAccent())
    val accent: StateFlow<AccentSeed> = _accent.asStateFlow()

    private fun readAccent(): AccentSeed {
        val argb = prefs.getInt("accent_seed", 0)
        val contrast = AccentContrast.entries
            .getOrElse(prefs.getInt("accent_contrast", AccentContrast.STANDARD.ordinal)) {
                AccentContrast.STANDARD
            }
        return if (argb == 0) AccentSeed.Plum.copy(contrast = contrast) else AccentSeed(argb, contrast)
    }

    /** The user picked a colour. */
    fun setAccent(argb: Int) {
        val seed = AccentSeed(argb, _accent.value.contrast)
        _accent.value = seed
        prefs.edit { putInt("accent_seed", argb) }
    }

    /** The user picked a contrast step. */
    fun setAccentContrast(contrast: AccentContrast) {
        val seed = _accent.value.copy(contrast = contrast)
        _accent.value = seed
        prefs.edit { putInt("accent_contrast", contrast.ordinal) }
    }

    /** Back to the app's own plum. */
    fun resetAccent() {
        _accent.value = AccentSeed.Plum.copy(contrast = _accent.value.contrast)
        prefs.edit { putInt("accent_seed", 0) }
    }
}
