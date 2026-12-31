package com.phoenix.droidvault.utils

import com.phoenix.droidvault.models.AppInfo
import java.security.MessageDigest
import java.util.Locale

/**
 * The one place that decides what an app's backup folder is called.
 *
 * A label is not a name: two apps can share a display label ("Settings",
 * "Clock"), two different labels can sanitise to the same portable name
 * (`Foo: Bar` and `Foo - Bar` both become `Foo - Bar`), and `Telegram` and
 * `telegram` are two folders on Android but one on Windows and exFAT. The
 * folder name is also the engine's lookup key (`Apps/User/<folder>`), so a
 * collision silently makes one app's backup overwrite another's.
 *
 * The rule is therefore:
 *
 *  - an app that already owns a folder keeps it, even if its label changed,
 *    so a rename does not orphan all its archives;
 *  - a free portable name is used unchanged — existing vaults are not churned;
 *  - a name already taken by another package is disambiguated with the
 *    package name, deterministically and case-insensitively, so the same
 *    device computes the same folder on every launch and a Windows copy sees
 *    one name per folder;
 *  - every result is capped at 255 UTF-8 bytes and is not a reserved DOS
 *    name, because the vault is meant to be copied off the phone.
 */
object VaultFolders {

    const val MAX_FOLDER_BYTES = ShellQuote.MAX_FOLDER_BYTES

    /** One folder already in the vault and the package its Meta.txt names. */
    data class FolderOwner(val name: String, val packageName: String)

    /** The folder an [AppInfo] already lives in, or its computed name. */
    fun folderFor(app: AppInfo): String =
        app.vaultFolder.ifBlank { ShellQuote.safeLabel(app.label) }

    /**
     * A folder name is a field in the engine's `|`-delimited target file and
     * a path component. Imported archives can carry names the current rule
     * would never write, so a reader must refuse those rather than let them
     * shift the protocol.
     */
    fun isProtocolSafe(name: String): Boolean =
        name.isNotEmpty() &&
            name != "." &&
            name != ".." &&
            name.toByteArray(Charsets.UTF_8).size <= MAX_FOLDER_BYTES &&
            '/' !in name &&
            '\\' !in name &&
            '|' !in name &&
            '\n' !in name &&
            '\r' !in name &&
            name.none { it.isISOControl() }

    /**
     * Allocates deterministically for one area (`Apps/User` or `Apps/System`).
     *
     * Feed it the area's existing folders and their recorded package owners,
     * then call [allocate] in a stable order (the installed list is sorted by
     * package name before allocation). The result depends only on those inputs,
     * never on iteration order of the package manager.
     */
    class Allocator(existing: Iterable<FolderOwner>) {
        /** lower-case folder name -> owning package (null when unrecorded). */
        private val taken = LinkedHashMap<String, String?>()
        /** package -> existing folder names owned by it. */
        private val owned = LinkedHashMap<String, MutableList<String>>()

        init {
            existing.sortedBy { it.name }.forEach { entry ->
                val key = entry.name.lowercase(Locale.ROOT)
                if (!taken.containsKey(key)) {
                    taken[key] = entry.packageName.takeIf { it.isNotBlank() }
                }
                if (entry.packageName.isNotBlank()) {
                    owned.getOrPut(entry.packageName) { mutableListOf() }.add(entry.name)
                }
            }
        }

        fun allocate(label: String, packageName: String): String {
            val base = ShellQuote.safeLabel(label)
            val mine = owned[packageName]?.sorted()
            if (!mine.isNullOrEmpty()) {
                // Reuse the folder this package already owns. Prefer the one
                // matching the current label's portable form so a normal vault
                // keeps the exact spelling it already had.
                return mine.firstOrNull { it.equals(base, ignoreCase = true) } ?: mine.first()
            }
            if (isAvailable(base, packageName)) {
                claim(base, packageName)
                return base
            }
            var attempt = 0
            while (true) {
                val candidate = collisionName(base, packageName, attempt)
                if (isAvailable(candidate, packageName)) {
                    claim(candidate, packageName)
                    return candidate
                }
                attempt++
            }
        }

        private fun isAvailable(name: String, packageName: String): Boolean {
            val key = name.lowercase(Locale.ROOT)
            if (!taken.containsKey(key)) return true
            return taken[key] == packageName
        }

        private fun claim(name: String, packageName: String) {
            taken[name.lowercase(Locale.ROOT)] = packageName
            owned.getOrPut(packageName) { mutableListOf() }.add(name)
        }
    }

    /**
     * Plan the renames a migration pass needs for one area.
     *
     * Renames two classes of folder:
     *
     *  - a name `safeLabel` changes (refused by storage/Windows, a control
     *    character, a reserved DOS name, or over the byte cap);
     *  - one of two names that differ only by case, because Windows and exFAT
     *    cannot hold both even though Android can.
     *
     * A portable, unique name is left alone — the reference vault's 77 good
     * folders stay byte-identical. Any destination already taken (by a kept
     * folder or an earlier move in this plan) is disambiguated, never
     * overwritten. The map is `old name -> new name` within the area.
     */
    fun planMoves(entries: Iterable<FolderOwner>): Map<String, String> {
        val list = entries.sortedBy { it.name }
        val byLower = list.groupBy { it.name.lowercase(Locale.ROOT) }

        // Names that must move: non-portable, or the loser(s) of a
        // case-insensitive collision. Among a case pair the lexicographically
        // first spelling (upper-case ASCII before lower-case) is kept.
        val moving = LinkedHashMap<String, FolderOwner>()
        for ((_, group) in byLower) {
            val sorted = group.sortedBy { it.name }
            val keeperName = sorted.firstOrNull()?.name
            for (entry in sorted) {
                val nonPortable = ShellQuote.safeLabel(entry.name) != entry.name
                val caseLoser = entry.name != keeperName
                if (nonPortable || caseLoser) moving[entry.name] = entry
            }
        }

        val taken = LinkedHashMap<String, String?>()
        list.forEach { entry ->
            val key = entry.name.lowercase(Locale.ROOT)
            if (!taken.containsKey(key)) {
                taken[key] = entry.packageName.takeIf { it.isNotBlank() }
            }
        }

        val out = LinkedHashMap<String, String>()
        for (entry in list) {
            if (entry.name !in moving) continue
            val oldName = entry.name
            val desired = ShellQuote.safeLabel(oldName)
            val pkg = entry.packageName.takeIf { it.isNotBlank() }
                ?: "legacy-${shortHash(oldName)}"
            val target = if (!taken.containsKey(desired.lowercase(Locale.ROOT))) {
                desired
            } else {
                var attempt = 0
                var candidate: String
                do {
                    candidate = collisionName(desired, pkg, attempt)
                    attempt++
                } while (taken.containsKey(candidate.lowercase(Locale.ROOT)))
                candidate
            }
            out[oldName] = target
            taken[target.lowercase(Locale.ROOT)] = entry.packageName.takeIf { it.isNotBlank() }
        }
        return out
    }

    /**
     * A collision-safe name: `<base> (<package>)`, with `<base>` truncated on
     * a code-point boundary so the whole result still fits in 255 UTF-8 bytes.
     * Repeated collisions append ` 2`, ` 3`, … inside the parenthesis.
     */
    private fun collisionName(base: String, packageName: String, attempt: Int): String {
        val suffixPkg = if (packageName.length > 100 ||
            packageName.toByteArray(Charsets.UTF_8).size > 100
        ) {
            "${ShellQuote.truncateFolderComponent(packageName, 80, 80)}-${shortHash(packageName)}"
        } else {
            packageName
        }.ifEmpty { "app" }
        val suffix = if (attempt == 0) {
            " ($suffixPkg)"
        } else {
            " ($suffixPkg ${attempt + 1})"
        }
        val suffixBytes = suffix.toByteArray(Charsets.UTF_8).size
        val headBytes = (MAX_FOLDER_BYTES - suffixBytes).coerceAtLeast(1)
        val headUnits = (ShellQuote.MAX_LABEL_UNITS - suffix.length).coerceAtLeast(1)
        val head = ShellQuote.truncateFolderComponent(base, headBytes, headUnits)
            .trim()
            .trimStart('.')
            .trimEnd('.', ' ')
            .ifEmpty { "app".take(headUnits.coerceAtMost(3)) }
        return head + suffix
    }

    private fun shortHash(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .take(6)
            .joinToString("") { "%02x".format(it) }
}
