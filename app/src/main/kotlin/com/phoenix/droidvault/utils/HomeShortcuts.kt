package com.phoenix.droidvault.utils

import android.content.SharedPreferences
import androidx.core.content.edit
import com.phoenix.droidvault.models.HomeShortcut
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The editable Home quick-access row, extracted from MainViewModel.
 *
 * Behaviour is unchanged (the storage key and its serialisation rule live in
 * [HomeShortcut]); the refusals stay in the accessors so the editor can say why.
 */
class HomeShortcuts(private val prefs: SharedPreferences) {

    private val _shortcuts = MutableStateFlow(
        HomeShortcut.parseList(prefs.getString(KEY_HOME_SHORTCUTS, null))
    )
    val shortcuts: StateFlow<List<HomeShortcut>> = _shortcuts.asStateFlow()

    private fun persist(list: List<HomeShortcut>) {
        _shortcuts.value = list
        prefs.edit { putString(KEY_HOME_SHORTCUTS, HomeShortcut.toStorage(list)) }
    }

    /**
     * Add [item] if absent. Returns false when it was already there, so the
     * editor can stay open and explain rather than silently doing nothing.
     */
    fun add(item: HomeShortcut): Boolean {
        if (_shortcuts.value.any { it == item }) return false
        persist(_shortcuts.value + item)
        return true
    }

    /**
     * Returns false when the refusal below applied, so the caller can TELL the user.
     *
     * An empty row would be a dead zone on the landing page, so the last remaining
     * shortcut is refused — but refusing silently leaves an X button that does
     * nothing when pressed, in a UI whose whole promise is honesty. Same refusal
     * applies to unticking the last pin in the picker.
     */
    fun remove(item: HomeShortcut): Boolean {
        val next = _shortcuts.value.filterNot { it == item }
        if (next.isEmpty()) return false
        persist(next)
        return true
    }

    fun move(from: Int, to: Int) {
        val list = _shortcuts.value.toMutableList()
        if (from !in list.indices || to !in list.indices) return
        list.add(to, list.removeAt(from))
        persist(list)
    }

    fun reset() = persist(HomeShortcut.DEFAULT)

    companion object {
        const val KEY_HOME_SHORTCUTS = "home_shortcut_ids"
    }
}
