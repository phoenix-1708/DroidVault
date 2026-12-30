package com.phoenix.droidvault.utils

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

/**
 * Consent gates for dangerous operations, and the one restore-side behaviour
 * switch that belongs beside them.
 *
 * Posture since 2.0.4: the two RESTORE-side consents (Android ID cloning,
 * silent permission restore) default ON so a fresh install restores a
 * migration faithfully out of the box — a failed silent restore is recoverable
 * (re-run with the toggle off), whereas a silently broken SSAID is not
 * discoverable at all. The INSTALL-side consent (fast install: verifier
 * disable + installer spoof) stays default OFF: it weakens a security check
 * for every install, not just restores, so it remains strict opt-in.
 *
 * The pre-restore backup (invariant 80) is **not** a consent — nothing is
 * disclosed or weakened by turning it on — but it is the same kind of choice:
 * a restore-side behaviour the user sets once, read by every entry point. It
 * lives here so there is ONE accessor, and both tabs ask it rather than each
 * keeping its own answer (invariant 18).
 */
object InstallerPolicy {
    const val KEY_FAST_INSTALL = "allow_fast_install"      // verifier-disable + Play-source spoof + dexopt assume-verified
    const val KEY_SSAID_RESTORE = "allow_ssaid_restore"    // Android ID cloning
    const val KEY_PERM_RESTORE = "allow_perm_restore"      // silent grant/appops restore
    const val KEY_PRE_RESTORE_BACKUP = "pre_restore_backup" // back up the live state before overwriting it

    /**
     * The prefs file these switches live in. Named once, because the file name
     * is just as much an interface as the key names: a read from a different
     * file would find nothing and answer with the defaults — which, for the
     * protective backup, is silently "off".
     */
    const val PREFS_NAME = "droidvault_consent_prefs"

    /** Restore-side consents default ON (see class kdoc); install-side stays OFF. */
    const val DEFAULT_SSAID_RESTORE = true
    const val DEFAULT_PERM_RESTORE = true
    const val DEFAULT_FAST_INSTALL = false

    /**
     * The protective backup is OFF unless the user asks for it.
     *
     * A restore is then a restore: it reads the archive that is already in the
     * vault and nothing is written first. The guarantee it gives up is that a
     * restore can move data BACKWARDS — an archive written weeks ago replaces
     * what is on the phone now — so the switch exists in Settings, says that in
     * one sentence, and every entry point honours it.
     *
     * OFF is the default because it is what a user expects from the word
     * "restore", and because the extra phase costs a full backup of the
     * selection before every run: on a 700 MB selection that is seconds, on a
     * 13 GB one it is minutes, every single time.
     */
    const val DEFAULT_PRE_RESTORE_BACKUP = false

    fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isFastInstallAllowed(context: Context): Boolean =
        prefs(context).getBoolean(KEY_FAST_INSTALL, DEFAULT_FAST_INSTALL)

    fun isSsaidAllowed(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SSAID_RESTORE, DEFAULT_SSAID_RESTORE)

    fun isPermRestoreAllowed(context: Context): Boolean =
        prefs(context).getBoolean(KEY_PERM_RESTORE, DEFAULT_PERM_RESTORE)

    /** Ask before every restore, in both tabs — see [DEFAULT_PRE_RESTORE_BACKUP]. */
    fun isPreRestoreBackupEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_PRE_RESTORE_BACKUP, DEFAULT_PRE_RESTORE_BACKUP)

    fun setFastInstall(context: Context, allowed: Boolean) =
        prefs(context).edit { putBoolean(KEY_FAST_INSTALL, allowed) }

    fun setSsaid(context: Context, allowed: Boolean) =
        prefs(context).edit { putBoolean(KEY_SSAID_RESTORE, allowed) }

    fun setPermRestore(context: Context, allowed: Boolean) =
        prefs(context).edit { putBoolean(KEY_PERM_RESTORE, allowed) }

    fun setPreRestoreBackup(context: Context, enabled: Boolean) =
        prefs(context).edit { putBoolean(KEY_PRE_RESTORE_BACKUP, enabled) }

    /** Env prefix for shell backend, e.g. "ALLOW_VERIFIER_DISABLE=1 ALLOW_SSAID=0 ..." */
    fun shellEnv(context: Context): String {
        val v = if (isFastInstallAllowed(context)) "1" else "0"
        val s = if (isSsaidAllowed(context)) "1" else "0"
        val p = if (isPermRestoreAllowed(context)) "1" else "0"
        return "ALLOW_VERIFIER_DISABLE=$v ALLOW_SSAID=$s ALLOW_PERM=$p"
    }
}
