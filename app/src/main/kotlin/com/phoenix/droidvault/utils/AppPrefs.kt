package com.phoenix.droidvault.utils

import android.content.Context
import android.content.SharedPreferences

/**
 * The single door to this app's own settings files.
 *
 * `docs/STABILITY.md` listed "preferences are read directly from
 * SharedPreferences at the call sites" as unfinished work. The dangerous part
 * of that was never verbosity — it was that the SAME key was opened by hand in
 * several classes, so a rename or a default change had to be made in every
 * one of them and being missed in one produced a silent split-brain (the
 * "which folder is the vault?" question answered differently by two screens).
 *
 * This object is the repository layer for the two files that hold shared
 * settings:
 *  - `droidvault_prefs` — the vault path and cross-class markers;
 *  - `droidvault_transfer_prefs` — the transfer dialog's last split choice.
 *
 * Deliberately NOT here: per-domain stores with their own files
 * (`AutomationStore`, `BackupFolderStore`, `VaultVerdictStore`, …) — a store
 * that owns its file IS a repository for its slice — and the view-state keys
 * that only `MainViewModel` reads and writes (theme, accent, last tab), which
 * no other class may depend on. `SettingsManager` stays what it is: stateless
 * path helpers and the folder-move/migrate commands.
 *
 * Remaining direct readers of `base_path` outside this object are
 * `SettingsManager.migrateFolder`/`autoDetectFolder` (they receive the prefs
 * handle as a parameter from onboarding) and `LegacyMigration` (one-shot
 * upgrade code); both write through the same key constant's literal and were
 * left untouched on purpose.
 */
object AppPrefs {
    /** The shared settings file. */
    const val FILE = "droidvault_prefs"

    /** The transfer dialog's own file (split size memory). */
    private const val TRANSFER_FILE = "droidvault_transfer_prefs"

    /** The vault folder. Read by Main, Automation, the scheduler and the app. */
    const val KEY_BASE_PATH = "base_path"

    private const val KEY_STATE_OFFER_DECLINED = "state_offer_declined"
    private const val KEY_SPLIT_CHOICE = "split_choice"

    fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /**
     * The saved vault folder, or the default when nothing is saved. Every
     * reader in the app must agree on this one answer — including the
     * `?: default` fallback, which is why it lives here and not at each call
     * site.
     */
    fun basePath(context: Context): String {
        val default = SettingsManager.getDefaultPath()
        return prefs(context).getString(KEY_BASE_PATH, default) ?: default
    }

    fun setBasePath(context: Context, path: String) {
        prefs(context).edit().putString(KEY_BASE_PATH, path).apply()
    }

    /** The per-file "don't offer this state backup again" marker, or null. */
    fun stateOfferDeclined(context: Context): String? =
        prefs(context).getString(KEY_STATE_OFFER_DECLINED, null)

    fun setStateOfferDeclined(context: Context, marker: String) {
        prefs(context).edit().putString(KEY_STATE_OFFER_DECLINED, marker).apply()
    }

    fun clearStateOfferDeclined(context: Context) {
        prefs(context).edit().remove(KEY_STATE_OFFER_DECLINED).apply()
    }

    /** Last chosen transfer split size. Callers coerce against their own list. */
    fun transferSplitChoice(context: Context): Int =
        context.applicationContext
            .getSharedPreferences(TRANSFER_FILE, Context.MODE_PRIVATE)
            .getInt(KEY_SPLIT_CHOICE, 0)

    fun setTransferSplitChoice(context: Context, value: Int) {
        context.applicationContext
            .getSharedPreferences(TRANSFER_FILE, Context.MODE_PRIVATE)
            .edit().putInt(KEY_SPLIT_CHOICE, value).apply()
    }
}