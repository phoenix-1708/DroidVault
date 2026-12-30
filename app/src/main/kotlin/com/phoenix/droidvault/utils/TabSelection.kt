package com.phoenix.droidvault.utils

import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The selected bottom-navigation tab, extracted from MainViewModel.
 *
 * Shell order is Home (0), Flash (1), Migrate (2), Tools (3), Auto (4). The app
 * always opens on Home; the persisted key is kept (see MainViewModel's note on
 * why the landing page is not restored) but `setTab` still writes it.
 */
class TabSelection(private val prefs: SharedPreferences) {

    private val _tab = MutableStateFlow(TAB_HOME)
    val currentTab: StateFlow<Int> = _tab.asStateFlow()

    fun setTab(index: Int) {
        val safeIndex = index.coerceIn(0, MAX_TAB)
        _tab.value = safeIndex
        prefs.edit { putInt("last_selected_tab_v2", safeIndex) }
    }

    fun goHome() {
        _tab.value = TAB_HOME
    }

    companion object {
        const val TAB_HOME = 0
        const val MAX_TAB = 4
    }
}
