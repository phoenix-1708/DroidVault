package com.phoenix.droidvault.utils

import android.annotation.SuppressLint
import android.app.usage.StorageStatsManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.os.PowerManager
import android.os.storage.StorageManager.UUID_DEFAULT
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.graphics.createBitmap
import com.phoenix.droidvault.BuildConfig
import com.phoenix.droidvault.models.VaultArchive
import com.phoenix.droidvault.models.AppInfo
import com.phoenix.droidvault.models.AppParts
import com.phoenix.droidvault.models.AppSeed
import com.phoenix.droidvault.models.AppState
import com.phoenix.droidvault.models.LiveOp
import com.phoenix.droidvault.models.MigratorMode
import com.phoenix.droidvault.models.EngineEvent
import com.phoenix.droidvault.models.VerificationParser
import com.phoenix.droidvault.models.Trash
import com.phoenix.droidvault.models.VaultTransfer
import com.phoenix.droidvault.models.VerificationReport
import com.phoenix.droidvault.models.findingsLine
import com.phoenix.droidvault.models.summaryLine
import com.phoenix.droidvault.models.Parts
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

object MigratorManager {

    /**
     * What a run did, as far as the work itself is concerned.
     *
     * Two separate questions, because two different callers need each and one
     * boolean answered neither honestly:
     *
     *  - [started] — did the operation begin at all? False for every refusal
     *    that happens before the engine is launched (a busy tracker, a stale
     *    engine, the shared gate, no free space, a protective backup that did
     *    not finish). An automation run that never started must not record its
     *    PLAN as success (§4.22) — that is the exact defect this exists for.
     *  - [completed] — did it finish cleanly, with the engine confirming the
     *    end AND no part reported a failure? A restore must not treat a
     *    half-written protective backup as one it can restore from.
     *
     * A plan is not an outcome, so neither is inferred from one.
     */
    /**
     * What a run actually did, as opposed to what it was asked to do.
     *
     * [started] and [completed] answer "may the work that follows this run read
     * its result?". [cancelled] says the engine obeyed a stop request, and it
     * travels here rather than being re-read from the cancel flag afterwards:
     * the flag is a file the engine clears, so by the time a caller inspects it
     * the evidence may already be gone — and a cancel reported as a failure
     * blames the user's own decision on the app (§4.22).
     */
    data class RunOutcome(
        val started: Boolean,
        val completed: Boolean,
        val cancelled: Boolean = false
    ) {
        companion object {
            /** Refused or aborted before the engine ran. */
            val NotStarted = RunOutcome(started = false, completed = false)

            /** Stopped by the user before the engine ran. */
            val CancelledBeforeStart =
                RunOutcome(started = false, completed = false, cancelled = true)
        }
    }

    // @Volatile: filled from IO coroutines on different threads; a torn/stale
    // read is only a duplicated fetch, but visibility should be guaranteed.
    @Volatile private var userAppsCache: List<AppInfo>? = null
    @Volatile private var sysAppsCache: List<AppInfo>? = null
    @Volatile private var uninstalledCache: List<AppInfo>? = null
    @Volatile private var allInstalledCache: List<AppInfo>? = null
    /** Disk-view cache (AllBackups). Every mutation path clears via [clearCache]. */
    @Volatile private var restoreAppsCache: List<AppInfo>? = null

    // The caches were keyed on `type` alone, so a request for a DIFFERENT vault
    // path — or for a mode that changes what the numbers mean — was served the
    // previous answer. Two concrete bugs this caused: after moving the vault,
    // refreshPathBoundState() re-read everything while these still described
    // the old folder; and a non-manage restore list could be handed the MANAGE
    // list, whose sizes come from a different measurement entirely. The key now
    // covers every input that changes the result.
    @Volatile private var cachedKey: String? = null

    private fun cacheKeyOf(
        currentPath: String, type: String, isManage: Boolean,
        includeOverhead: Boolean, onlyAppSize: Boolean
    ) = "$currentPath|$type|manage=$isManage|ovh=$includeOverhead|only=$onlyAppSize"

    // ---------- Trash (quarantine instead of irreversible delete) ----------

    private fun trashDir(vaultPath: String): String = "$vaultPath/${Trash.DIR_NAME}"
    private fun trashManifest(vaultPath: String): String = "${trashDir(vaultPath)}/index"

    /**
     * The manifest is read and written THROUGH THE ROOT SHELL, staged via the
     * app cache.
     *
     * Direct file I/O into the vault returns EPERM here even when the directory
     * is owned by the app uid: once a root `mv` has touched a directory on
     * emulated storage, the FUSE layer stops the app writing into it. Found on
     * device — the archive moved correctly but the index was never written, so
     * the trash was invisible and unrecoverable. The move already needs root,
     * so the index follows the same path rather than fighting the layer.
     */
    /**
     * Serialises every read-modify-write of the trash index.
     *
     * The index is one file, and all three mutators (`moveToTrash`,
     * `restoreTrashBatch`, `purgeTrashBatch`) read it, change it and write it
     * back. Two of them running at once — two taps on two rows in the trash
     * dialog, or a delete landing while an undo is running — each read a version
     * the other had not yet written, and one batch was saved to disk with no
     * manifest entry: invisible, never purged, and unrecoverable.
     *
     * `deleteDeviceBackups` fixed this by acquiring the RUN gate. That is the
     * wrong level: the trash can be touched with no run in flight at all, and
     * the gate is far coarser than the thing being protected. The lock is here,
     * next to the index, so the rule travels with the code that breaks it and
     * covers all three paths at once.
     */
    private val trashIndexLock = java.util.concurrent.locks.ReentrantLock()


    fun loadTrash(context: Context, vaultPath: String): List<Trash.Batch> {
        ShellQuote.requireAbsPath(vaultPath)
        val out = runCatching {
            Shell.cmd("cat -- ${ShellQuote.q(trashManifest(vaultPath))} 2>/dev/null").exec().out
                .joinToString("\n")
        }.getOrDefault("")
        val batches = Trash.decode(out)
        // Enforce the 7-day promise on READ, not only on write. moveToTrash
        // purges expired batches after every move, but a batch that expires
        // while the app is closed — or when nothing new is ever deleted — sat
        // in .trash forever: the index still listed it, TrashCard still
        // promised "recoverable for 7 days", and the space it held was never
        // reclaimed. Reading is the moment every trash screen passes through,
        // so expiry is enforced here and the stale batches are simply gone.
        val expired = Trash.expiredBatchIds(batches, System.currentTimeMillis())
        if (expired.isNotEmpty()) {
            expired.forEach { stale -> purgeTrashBatch(context, vaultPath, stale) }
            return batches.filterNot { it.id in expired }
        }
        return batches
    }

    private fun saveTrash(context: Context, vaultPath: String, batches: List<Trash.Batch>): Boolean {
        val staged = File(context.cacheDir, "droidvault_trash_index")
        return try {
            staged.writeText(Trash.encode(batches))
            Shell.cmd("mkdir -p ${ShellQuote.q(trashDir(vaultPath))}").exec()
            val res = Shell.cmd(
                "cp -- ${ShellQuote.q(staged.absolutePath)} " +
                        "${ShellQuote.q(trashManifest(vaultPath))} && " +
                        "chmod 600 ${ShellQuote.q(trashManifest(vaultPath))}"
            ).exec()
            staged.delete()
            if (!res.isSuccess) {
                DroidVaultLogger.w("Trash", "manifest write failed: exit ${res.code}")
            }
            res.isSuccess
        } catch (e: Exception) {
            DroidVaultLogger.w("Trash", "manifest write failed: ${e.message}")
            false
        }
    }

    /**
     * Move paths into the quarantine instead of erasing them.
     *
     * A rename within one filesystem is instant and frees nothing, so "delete"
     * here is reversible at no cost. Returns the entries that could NOT be
     * moved; those are still on disk, which the caller must report rather than
     * claim as deleted.
     */
    fun moveToTrash(context: Context, vaultPath: String, paths: List<String>, kind: String): Trash.Batch {
        trashIndexLock.lock()
        try {
            ShellQuote.requireAbsPath(vaultPath)
            val now = System.currentTimeMillis()
            val id = "b$now"
            val base = "${trashDir(vaultPath)}/$id"
            val moved = mutableListOf<Trash.Entry>()
            val failed = mutableListOf<String>()

            for (path in paths) {
                // Files too, not just app directories: the Device/ archives
                // (Messages.vault, CallLogs.vault, Folders.vault) are single
                // files, and a quarantiner that silently skipped them would leave
                // the only unrecoverable deletion in the app un-quarantined.
                if (!File(path).exists() && !Shell.cmd("[ -e ${ShellQuote.q(path)} ]").exec().isSuccess) {
                    continue
                }
                try {
                    Trash.requireEncodable(path)
                    // Nested under the PARENT's name so two batches-worth of
                    // entries sharing a basename cannot clobber each other —
                    // Apps/User/1DM+ and Device/1DM+ would otherwise land on the
                    // same destination and one would silently overwrite the other.
                    val src = File(path)
                    val dest = "$base/${src.parentFile?.name ?: "_"}/${src.name}"
                    val parent = File(dest).parentFile
                    parent?.mkdirs()
                    // Root `du`, NOT java.io. A walk of the vault from the app
                    // process sees no files at all (scoped storage — the same blind
                    // spot a device audit recorded), so this silently reported every
                    // deleted backup as 0 KB and the trash looked empty of data.
                    // Found on device.
                    // Works for a file as well as a directory.
                    val sizeKb = Shell.cmd("du -sk ${ShellQuote.q(path)} 2>/dev/null").exec().out
                        .sumOf { it.trim().split("\\s+".toRegex()).firstOrNull()?.toLongOrNull() ?: 0L }
                    // A quarantined single-file archive (Device/Messages.vault,
                    // Folders.vault, …) has a digest sidecar beside it. Moving
                    // only the .vault left the sidecar behind in Device/; an
                    // orphan digest names an archive nobody has, and an undo
                    // should bring the pair back together. It travels with its
                    // owner under the same trash layout without becoming a
                    // second Entry (which would double the batch's item count).
                    val isFile = Shell.cmd("[ -f ${ShellQuote.q(path)} ]").exec().isSuccess
                    val res = Shell.cmd("mv -- ${ShellQuote.q(path)} ${ShellQuote.q(dest)}").exec()
                    if (res.isSuccess) {
                        if (isFile) {
                            val sidecar = VaultDigest.sidecarFor(path)
                            if (Shell.cmd("[ -f ${ShellQuote.q(sidecar)} ]").exec().isSuccess) {
                                val sidecarDest = VaultDigest.sidecarFor(dest)
                                val sideRes = Shell.cmd(
                                    "mv -- ${ShellQuote.q(sidecar)} ${ShellQuote.q(sidecarDest)}"
                                ).exec()
                                if (!sideRes.isSuccess) {
                                    DroidVaultLogger.w(
                                        "Trash",
                                        "digest sidecar for ${src.name} could not be quarantined"
                                    )
                                }
                            }
                        }
                        moved += Trash.Entry(path, dest, src.parentFile?.name?.let { "$it/${src.name}" } ?: src.name, sizeKb)
                    } else {
                        failed += path
                    }
                } catch (e: Exception) {
                    failed += path
                }
            }

            val batch = Trash.Batch(id, now, moved, kind)
            if (moved.isNotEmpty()) {
                val kept = loadTrash(context, vaultPath) + batch
                // saveTrash returns Boolean precisely so a failed index write can be
                // detected. It was discarded, so a root revoked mid-operation, ENOSPC,
                // or an unwritable .trash produced archives sitting under .trash/<id>
                // with NO index entry — invisible, unrecoverable through the UI, and
                // never purged, because purge is index-driven. Meanwhile the caller
                // reported "recoverable for 7 days".
                val recorded = saveTrash(context, vaultPath, kept)
                // Also record the batch id so a user can at least find it by hand.
                if (!recorded) {
                    // This used to go to `android.util.Log` ONLY. That is the
                    // worst possible destination for it: logcat is stripped by
                    // R8 in release, is not readable through the in-app
                    // Diagnostics screen, and is gone by the time anyone reads a
                    // bug report. This is the failure invariant 24 exists for —
                    // archives under `.trash/<id>/` with no index entry, so
                    // invisible, unrestorable from the app, and never purged
                    // because purge is index-driven — while the user was told
                    // "recoverable for 7 days". It has to be in the file a field
                    // report can actually carry.
                    DroidVaultLogger.e(
                        "Trash",
                        "index write FAILED for batch $id — $id holds " +
                            "${moved.size} item(s) at $base with no manifest entry; " +
                            "they cannot be restored from the app and will not be purged"
                    )
                }
                Trash.expiredBatchIds(kept, System.currentTimeMillis()).forEach { stale ->
                    purgeTrashBatch(context, vaultPath, stale)
                }
            }
            if (failed.isNotEmpty()) {
                DroidVaultLogger.w(
                    "Trash",
                    "${failed.size} of ${paths.size} could not be moved and remain on disk: $failed"
                )
            }
            if (moved.isNotEmpty()) {
                // The record invariant 11 promises. "Delete is a rename" is the
                // app's central claim about its most destructive action, and until
                // this line it left no trace anywhere except a toast: three
                // different routes reach here (the Erase Native dialog, the Manage
                // card's per-item control, and an export delete), and "which batch
                // is b1792073022516?" was unanswerable offline. Names come from
                // `Trash.Entry.label`, already sanitised through `safeLabel`, so
                // this is a file list and never a payload.
                DroidVaultLogger.i(
                    "Trash",
                    "quarantined ${AppParts.count(moved.size, "item")} as $id " +
                        "(${Trash.batchLabel(moved.size, kind)}): " +
                        "${Trash.entrySummary(batch)} — ${batch.totalKb} KB held, " +
                        "recoverable for 7 days"
                )
            }
            return batch
        } finally {
            trashIndexLock.unlock()
        }
    }

    /** Put a quarantined batch back where it came from. */
    fun restoreTrashBatch(context: Context, vaultPath: String, batchId: String): Result<Int> {
        trashIndexLock.lock()
        try {
            ShellQuote.requireAbsPath(vaultPath)
            return runCatching {
                val batches = loadTrash(context, vaultPath)
                val batch = batches.firstOrNull { it.id == batchId }
                    ?: return@runCatching 0
                var restored = 0
                for (e in batch.entries) {
                    File(e.originalPath).parentFile?.mkdirs()
                    val res = Shell.cmd("mv -- ${ShellQuote.q(e.trashPath)} ${ShellQuote.q(e.originalPath)}")
                        .exec()
                    if (res.isSuccess) {
                        // A single-file archive's digest sidecar was quarantined
                        // beside it (see moveToTrash). Bring the pair back
                        // together, or the recovered archive has no digest and
                        // the undo leaves an orphan in the trash.
                        val trashSidecar = VaultDigest.sidecarFor(e.trashPath)
                        if (Shell.cmd("[ -f ${ShellQuote.q(trashSidecar)} ]").exec().isSuccess) {
                            val sideRes = Shell.cmd(
                                "mv -- ${ShellQuote.q(trashSidecar)} " +
                                    ShellQuote.q(VaultDigest.sidecarFor(e.originalPath))
                            ).exec()
                            if (!sideRes.isSuccess) {
                                DroidVaultLogger.w(
                                    "Trash",
                                    "digest sidecar for ${File(e.originalPath).name} could not be restored"
                                )
                            }
                        }
                        restored++
                    }
                }
                saveTrash(context, vaultPath, batches.filterNot { it.id == batchId })
                // Drop the now-empty directory tree. Leaving it behind accumulates
                // one tree per undo, and the manifest no longer references them, so
                // nothing would ever reclaim them.
                //
                // Two earlier attempts were wrong and the device caught both:
                //  - `rmdir <batch>` refuses outright when `<batch>/Device/` still
                //    exists, because rmdir does not recurse.
                //  - `rmdir -p <batch>` fails for the SAME reason: it removes the
                //    target first, cannot, and so never walks up. Verified — the
                //    orphan survived, while `rmdir -p <batch>/Device` run by hand
                //    removed both.
                // `-depth` visits children before parents, so every directory that
                // is now empty goes, and one that is not (a partially-restored
                // batch) is simply skipped rather than aborting the walk.
                //
                // The exit status is deliberately NOT checked: `find -exec rmdir`
                // is non-zero if any rmdir refused, which is the normal case for a
                // batch that still holds something. The check that matters is
                // whether the batch directory is gone.
                Shell.cmd(
                    "find ${ShellQuote.q("${trashDir(vaultPath)}/$batchId")} -depth -type d " +
                        "-exec rmdir -- {} + 2>/dev/null"
                ).exec()
                // The undo side of the same record. An undo that silently put back
                // two of six items is a state neither the user nor the next person
                // to read the log can account for, and `restored` is the only
                // number that knows. `batch.entries` names are already sanitised
                // labels, so nothing identifying is added here.
                DroidVaultLogger.i(
                    "Trash",
                    if (batch.entries.isEmpty()) {
                        "restore $batchId: batch was empty"
                    } else {
                        "restored ${AppParts.count(restored, "item")} from $batchId " +
                            "(${Trash.batchLabel(batch.entries.size, batch.kind)}: " +
                            "${Trash.entrySummary(batch)})${
                                if (restored == batch.entries.size) ""
                                else " — ${batch.entries.size - restored} did NOT move"
                            }"
                    }
                )
                if (restored < batch.entries.size) {
                    DroidVaultLogger.w(
                        "Trash",
                        "restore $batchId left ${batch.entries.size - restored} item(s) " +
                            "in the trash; the index entry is gone, so they are now unreferenced"
                    )
                }
                restored
            }
        } finally {
            trashIndexLock.unlock()
        }
    }

    /** Irreversibly erase one quarantined batch. */
    fun purgeTrashBatch(context: Context, vaultPath: String, batchId: String): Boolean {
        trashIndexLock.lock()
        try {
            ShellQuote.requireAbsPath(vaultPath)
            val batches = loadTrash(context, vaultPath)
            val batch = batches.firstOrNull { it.id == batchId } ?: return false
            batch.entries.forEach {
                Shell.cmd("rm -rf -- ${ShellQuote.q(it.trashPath)}").exec()
            }
            Shell.cmd("rm -rf -- ${ShellQuote.q("${trashDir(vaultPath)}/$batchId")}").exec()
            saveTrash(context, vaultPath, batches.filterNot { it.id == batchId })
            // The one irreversible action in the app, and the only one that
            // destroys data. It is confirmed in a dialog and it leaves a toast,
            // and neither of those survives the week between doing it and
            // asking about it. This is the line that answers "did I empty the
            // trash, and what did it take".
            DroidVaultLogger.w(
                "Trash",
                "ERASED $batchId permanently: ${AppParts.count(batch.entries.size, "item")} " +
                    "(${Trash.batchLabel(batch.entries.size, batch.kind)}: " +
                    "${Trash.entrySummary(batch)}) — ${batch.totalKb} KB, not recoverable"
            )
            return true
        } finally {
            trashIndexLock.unlock()
        }
    }

    fun trashHeldKb(context: Context, vaultPath: String): Long =
        Trash.heldKb(loadTrash(context, vaultPath))

    /**
     * Verify every archive in the vault by asking the engine to read it back.
     *
     * Exposed because a corrupt archive is otherwise discovered at restore time,
     * which is the worst possible moment: the device may already be wiped. The
     * engine returns one line per app plus a summary; parsing and the
     * restore-gate decision live in [com.phoenix.droidvault.models.VerificationParser]
     * so they stay testable without root.
     *
     * Fails closed on an unavailable engine rather than reporting "no backups",
     * because an empty report and a vault with nothing in it look identical and
     * only one of them is true.
     */
    /**
     * Verify the vault's archives.
     *
     * [packages] narrows the APP half to the apps a restore is about to touch.
     * It is not an optimisation: the check's cost is the bytes it reads, and
     * hashing every archive in the vault to vouch for eight of them was 85
     * seconds of waiting before an eight-app restore began (measured on the
     * reference device — the gate was four fifths of the wall clock, and the
     * plan's own eight apps were a ninth of the bytes it read).
     *
     * A filter the engine cannot read makes it check EVERYTHING rather than
     * less: a gate that quietly skipped an archive would vouch for bytes
     * nobody read.
     */
    suspend fun verifyBackups(
        context: Context,
        vaultPath: String,
        deviceData: Boolean = false,
        packages: Set<String>? = null,
        onProgress: ((checked: Int, total: Int) -> Unit)? = null
    ): VerificationReport = withContext(Dispatchers.IO) {
        ShellQuote.requireAbsPath(vaultPath)
        if (!BackendInstaller.isEngineUpToDate(context) && !BackendInstaller.installEngine(context)) {
            return@withContext VerificationReport(
                error = "Backup engine unavailable — cannot verify archives"
            )
        }
        val verb = if (deviceData) "--verify-device" else "--verify-apps"
        val env = InstallerPolicy.shellEnv(context)
        // The filter is one quoted argument: package names cannot contain a
        // comma, and the engine refuses to read a filter it does not
        // understand.
        val filter = if (deviceData) "" else ShellQuote.q(packages.orEmpty().joinToString(","))
        val command =
            "$env sh /data/adb/DroidVault/DroidVault.sh $verb ${ShellQuote.q(vaultPath)} $filter"
        var report = VerificationReport()
        // Verification reads every archive back through zapdos + tar, so its
        // cost scales with the bytes in the vault. The flat half hour this used
        // to carry is a bound on speed rather than on liveness: a vault several
        // times this device's would be SIGTERMed mid-read and reported as an
        // error while every archive was in fact intact.
        val vaultKb = Shell.cmd("du -sk ${ShellQuote.q(vaultPath)} 2>/dev/null").exec().out.sumOf {
            it.trim().split("\\s+".toRegex()).firstOrNull()?.toLongOrNull() ?: 0L
        }
        val verifyWatchdogMs = VaultTransfer.transferWatchdogMs(
            vaultKb * 1024L, VaultTransfer.RUN_WATCHDOG_MS
        )
        ShellEngine.executeEngineCommand(command, timeoutMs = verifyWatchdogMs)
            .collect { event ->
                when (event) {
                    is EngineEvent.RawLog -> {
                        val before = report.apps.size
                        report = VerificationParser.parse(event.line, report)
                        // One line per app checked: the caller shows the check
                        // moving instead of a frozen screen.
                        if (report.apps.size != before) {
                            onProgress?.invoke(report.apps.size, packages?.size ?: 0)
                        }
                    }
                    is EngineEvent.Error -> report = report.copy(error = event.msg)
                    is EngineEvent.Cancelled -> report = report.copy(cancelled = true)
                    else -> Unit
                }
            }
        DroidVaultLogger.i("Verify", report.summaryLine())
        // The summary is COUNTS. A field report that says "Restore did nothing"
        // needs the file name, and the counts alone make the log a worse record
        // than the dialog the user was looking at — invariant 41 requires a
        // finding to name the artefact it is about, and that was satisfied on
        // screen while the log, which is what actually gets sent, still said
        // "1 of 7 device data archives damaged".
        //
        // Capped, because a vault with 110 damaged apps would otherwise produce
        // one unreadable line, which defeats the purpose. The cap is stated in
        // the line itself rather than silently truncating, so a reader can tell
        // the difference between "these are all of them" and "there are more".
        DroidVaultLogger.i("Verify", report.findingsLine())
        report
    }

    fun clearCache() {
        userAppsCache = null
        sysAppsCache = null
        uninstalledCache = null
        allInstalledCache = null
        restoreAppsCache = null
        cachedKey = null
    }

    /** True when the file exists per the root-shell [vaultFileIndex]. */
    private fun indexed(vault: Map<String, Long>, path: String): Boolean =
        vault.containsKey(path)

    /**
     * Absolute path -> mtime (ms) for every artifact under the vault's Apps
     * tree, gathered in ONE root `find` pass (audit A-09).
     *
     * Why root: the vault lives on /sdcard and the app declares no all-files
     * access. Under enforced scoped storage `java.io`'s File.exists() and
     * lastModified() return false/0 for the app uid — every app silently
     * showed "No backup on device", and the automation restore planner reads
     * the same flags, so scheduled RESTOREs would skip every app.
     */
    private fun vaultFileIndex(currentPath: String): Map<String, Long> {
        // find -printf gathers mtimes with ZERO forks. The previous
        // `-exec stat {} ';'` forked once PER FILE — 2.7s for ~300 files on
        // the reference device, paid on EVERY list fetch in every tab (the
        // "Automation/Migrate load slowly" field report). Batched `-exec +`
        // stays as the fallback for find builds without -printf.
        val fastCmd = "find ${ShellQuote.q("$currentPath/Apps")} -maxdepth 3 -type f " +
            "-printf '%T@|%p\\n' 2>/dev/null"
        var out: List<String> = emptyList()
        try {
            val res = Shell.cmd(fastCmd).exec()
            if (res.isSuccess && res.out.isNotEmpty()) {
                out = res.out
            }
        } catch (_: Exception) {
        }
        if (out.isEmpty()) {
            try {
                out = Shell.cmd(
                    "find ${ShellQuote.q("$currentPath/Apps")} -maxdepth 3 -type f " +
                        "-exec stat -c '%Y|%n' {} + 2>/dev/null"
                ).exec().out
            } catch (_: Exception) {
            }
        }
        val map = HashMap<String, Long>(out.size * 2)
        for (line in out) {
            val sep = line.indexOf('|')
            if (sep <= 0) continue
            // %T@ is seconds.nanoseconds — keep whole seconds only.
            val secs = line.substring(0, sep).trim().substringBefore('.').toLongOrNull() ?: continue
            map[line.substring(sep + 1).trim()] = secs * 1000L
        }
        return map
    }

    /**
     * Which package owns each backup folder, read from the vault's Meta.txt
     * files in one grep.
     *
     * The folder name is a wire format shared by every writer and reader, and
     * two apps can share a label or differ only by case. Knowing the recorded
     * owner is what lets allocation reuse an app's own folder across label
     * changes while never letting two apps share one folder. A folder with no
     * readable `Package=` is kept with a blank owner so it is still treated as
     * taken rather than silently adopted.
     */
    private fun vaultFolderOwners(currentPath: String): Map<String, List<VaultFolders.FolderOwner>> {
        val out = mapOf(
            "User" to mutableListOf<VaultFolders.FolderOwner>(),
            "System" to mutableListOf()
        )
        try {
            val result = Shell.cmd(
                "grep -H '^Package=' ${ShellQuote.q("$currentPath/Apps")}/*/*/Meta.txt 2>/dev/null"
            ).exec()
            result.out.forEach { line ->
                val sep = line.lastIndexOf("/Meta.txt:")
                if (sep <= 0) return@forEach
                val path = line.substring(0, sep)
                val value = line.substring(sep + "/Meta.txt:".length)
                val pkg = value.removePrefix("Package=").trim()
                val rel = path.removePrefix("$currentPath/Apps/")
                val pieces = rel.split('/', limit = 2)
                if (pieces.size != 2) return@forEach
                val area = pieces[0]
                val folder = pieces[1]
                if (area != "User" && area != "System") return@forEach
                if (folder.isEmpty()) return@forEach
                out.getValue(area).add(VaultFolders.FolderOwner(folder, pkg))
            }
        } catch (_: Exception) {
        }
        return out
    }

    @SuppressLint("SimpleDateFormat")
    suspend fun fetchAppsList(
        context: Context, currentPath: String, type: String,
        append: Boolean = false, currentList: List<AppInfo> = emptyList(),
        isManage: Boolean = false, includeOverhead: Boolean = true,
        onlyAppSize: Boolean = false
    ): List<AppInfo> = withContext(Dispatchers.IO) {
        val fetchStart = System.currentTimeMillis()
        val cacheKey = cacheKeyOf(currentPath, type, isManage, includeOverhead, onlyAppSize)
        // A cache entry is only valid for the exact inputs that produced it.
        val keyMatches = cachedKey == cacheKey
        if (!append && keyMatches) {
            when (type) {
                "User" -> userAppsCache?.let { return@withContext it }
                "System" -> sysAppsCache?.let { return@withContext it }
                "Uninstalled" -> uninstalledCache?.let { return@withContext it }
                // Entering Migrate repeatedly re-ran the full expensive fetch
                // (shell + stats per app). Same invalidation as the rest.
                "AllInstalled" -> allInstalledCache?.let { return@withContext it }
                // The restore disk-view was NEVER cached: every entry into a
                // restore screen/preview re-ran the Meta grep + icon copy +
                // per-app stats (the "Restore pages load slowly" report).
                // Mutation paths (run completion, manual ops, manage deletes)
                // all clear via [clearCache], so the list stays honest.
                "AllBackups" -> restoreAppsCache?.let {
                    DroidVaultLogger.d("Migrate", "fetch AllBackups: ${it.size} app(s) (cached)")
                    return@withContext it
                }
            }
        }

        val pm = context.packageManager
        val apps = if (append) currentList.toMutableList() else mutableListOf()
        val sdf = java.text.SimpleDateFormat("hh:mm a • dd MMM, yyyy", Locale.getDefault())
        // One root pass for all vault-side existence/mtime probes (audit A-09).
        val vaultFiles = vaultFileIndex(currentPath)

        when (type) {
            "User", "System", "AllInstalled", "Uninstalled" -> {
                val sysModCmd =
                    "ls -1 /data/adb/modules/DroidVault/system/product/priv-app /data/adb/modules_update/DroidVault/system/product/priv-app 2>/dev/null"
                val systemizedLabels = Shell.cmd(sysModCmd).exec().out.toSet()

                val iconCacheDir = File(context.cacheDir, "droidvault_icons").apply { mkdirs() }

                val (mediaSizes, obbSizes) = fetchMediaAndObbSizes()

                // ONE grep for the whole vault instead of one per backed-up app
                // (63 root round-trips per fetch → 1; a measurable slice of the
                // list latency on label-keyed vaults). Returned paths are the
                // Meta.txt files that carry an SSAID line.
                val ssaidMetaFiles: Set<String> = try {
                    // The vault folder is the user's choice, so it is quoted rather
                    // than hand-wrapped in double quotes: a folder named with a `$
                    // or a backtick is a command otherwise, and the globs after it
                    // must stay outside the quotes to expand.
                    Shell.cmd(
                        "grep -l '^SSAID=' ${ShellQuote.q("$currentPath/Apps")}/*/*/Meta.txt 2>/dev/null"
                    )
                        .exec().out.map { it.trim() }.toSet()
                } catch (_: Exception) {
                    emptySet()
                }

                // ONE grep for every recorded size, batched like the SSAID pass.
                // The engine compares these against the live size to decide
                // whether a part is re-written, so reading them here is what
                // lets the estimate and the "changed only" filter agree with
                // what a run will actually do instead of the full app size.
                val recordedSizes: Map<String, Triple<Long, Long, Long>> = try {
                    val acc = mutableMapOf<String, Triple<Long, Long, Long>>()
                    Shell.cmd(
                        "grep -H -e '^AppSize=' -e '^DataExtSize=' -e '^MediaOBBSize=' " +
                                "\"$currentPath\"/Apps/*/*/Meta.txt 2>/dev/null"
                    ).exec().out.forEach { line ->
                        val sep = line.indexOf("/Meta.txt:")
                        if (sep == -1) return@forEach
                        val dir = line.substring(0, sep)
                        val kv = line.substring(sep + 10).split("=", limit = 2)
                        if (kv.size != 2) return@forEach
                        val prev = acc[dir] ?: Triple(-1L, -1L, -1L)
                        val value = kv[1].trim().toLongOrNull() ?: -1L
                        acc[dir] = when (kv[0]) {
                            "AppSize" -> prev.copy(first = value)
                            "DataExtSize" -> prev.copy(second = value)
                            "MediaOBBSize" -> prev.copy(third = value)
                            else -> prev
                        }
                    }
                    acc
                } catch (_: Exception) {
                    emptyMap()
                }

                val installedApps = if (type == "Uninstalled") {
                    pm.getInstalledApplications(PackageManager.MATCH_UNINSTALLED_PACKAGES)
                } else {
                    pm.getInstalledApplications(0)
                }
                // Resolve every app's vault folder BEFORE the parallel fetch:
                // two apps can sanitise to the same portable name (`Foo: Bar`
                // and `Foo - Bar`), and two can differ only by case, which
                // Windows/exFAT cannot hold. Allocating in package order makes
                // the disambiguated name deterministic on every launch, while
                // any folder the package already owns is reused unchanged.
                val folderOwners = vaultFolderOwners(currentPath)
                val userAllocator = VaultFolders.Allocator(folderOwners["User"].orEmpty())
                val systemAllocator = VaultFolders.Allocator(folderOwners["System"].orEmpty())
                val labelByPkg = HashMap<String, String>()
                val folderByPkg = HashMap<String, String>()
                installedApps.sortedBy { it.packageName }.forEach { ai ->
                    val isSys = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                    val isInst = (ai.flags and ApplicationInfo.FLAG_INSTALLED) != 0
                    val include = when (type) {
                        "AllInstalled" -> isInst
                        "System" -> isInst && isSys
                        "User" -> isInst && !isSys
                        "Uninstalled" -> !isInst
                        else -> false
                    }
                    if (include) {
                        val label = ai.loadLabel(pm).toString().replace("|", "").replace("\n", "").trim()
                        val pkg = ai.packageName.replace("|", "").replace("\n", "").trim()
                        labelByPkg.putIfAbsent(pkg, label)
                        if (!folderByPkg.containsKey(pkg)) {
                            val allocator = if (isSys) systemAllocator else userAllocator
                            folderByPkg[pkg] = allocator.allocate(label, pkg)
                        }
                    }
                }
                val fetchedApps = installedApps.chunked(16).flatMap { chunk ->
                    chunk.map { app ->
                        async(Dispatchers.IO) {
                        val isSys = (app.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                        val isInst = (app.flags and ApplicationInfo.FLAG_INSTALLED) != 0

                        val shouldInclude = when (type) {
                            "AllInstalled" -> isInst
                            "System" -> isInst && isSys
                            "User" -> isInst && !isSys
                            "Uninstalled" -> !isInst
                            else -> false
                        }

                        if (shouldInclude) {
                            val pkg = app.packageName.replace("|", "").replace("\n", "").trim()
                            val label = labelByPkg[pkg]
                                ?: app.loadLabel(pm).toString().replace("|", "").replace("\n", "").trim()
                            var version = ""
                            var vCode = 0L
                            val aPath = app.sourceDir

                            try {
                                val pi = pm.getPackageInfo(app.packageName, 0)
                                version = pi.versionName ?: ""
                                vCode = PackageInfoCompat.getLongVersionCode(pi)
                                } catch (e: Exception) {
                                    DroidVaultLogger.d("Migrate", "Icon cache write skipped")
                                }

                            val iconFile = File(iconCacheDir, "${pkg}_icon.png")
                            if (!iconFile.exists()) {
                                try {
                                    val rawIcon = app.loadIcon(pm)
                                    val bitmap = getTinyBitmap(rawIcon)
                                    if (bitmap != null) {
                                        FileOutputStream(iconFile).use { out ->
                                            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                                        }
                                    }
                                } catch (_: Exception) {
                                }
                            }
                            val iconPath = if (iconFile.exists()) iconFile.absolutePath else null

                            // The folder the allocator picked for this app —
                            // the same value the engine target will carry, so
                            // availability and recorded sizes come from the
                            // app's actual (possibly disambiguated) folder.
                            val vaultFolder = folderByPkg[pkg] ?: ShellQuote.safeLabel(label)
                            val appDir =
                                "$currentPath/Apps/${if (isSys) "System" else "User"}/$vaultFolder"
                            val metaMtime = vaultFiles["$appDir/Meta.txt"] ?: 0L
                            val bTime = if (metaMtime > 0L) {
                                sdf.format(java.util.Date(metaMtime))
                            } else "No backup on device"

                            val availInBackup = mutableSetOf<Int>()
                            if (metaMtime > 0L) {
                                // Resolved under either extension: an archive
                                // written before the extension moved is still
                                // this app's backup, and a plan that missed it
                                // would back the app up a second time.
                                if (VaultArchive.present(vaultFiles, appDir, "App")) availInBackup.add(1)
                                if (VaultArchive.present(vaultFiles, appDir, "Data") ||
                                    VaultArchive.present(vaultFiles, appDir, "ExtData") ||
                                    VaultArchive.present(vaultFiles, appDir, "UserDe")
                                ) availInBackup.add(2)
                                if (indexed(vaultFiles, "$appDir/Permissions.txt")) availInBackup.add(3)
                                if (VaultArchive.present(vaultFiles, appDir, "Media") ||
                                    VaultArchive.present(vaultFiles, appDir, "Obb")
                                ) availInBackup.add(4)

                                if (ssaidMetaFiles.contains("$appDir/Meta.txt")) availInBackup.add(5)
                            }

                            val stats = getDetailedPackageSizes(context, pkg)
                            val duMedia = mediaSizes[pkg] ?: 0L
                            val duObb = obbSizes[pkg] ?: 0L

                            val (appSizeKb, dataSizeKb, mediaSizeKb) =
                                partSizes(stats, duMedia, duObb)

                            val displaySizeKb = if (onlyAppSize) {
                                appSizeKb
                            } else {
                                appSizeKb + dataSizeKb + mediaSizeKb + if (includeOverhead) 31 else 0
                            }

                            val safeLabel = label.replace(Regex("[^a-zA-Z0-9_]"), "")
                            val isSystemizedApp = systemizedLabels.contains(safeLabel)
                            val isLaunchable = pm.getLaunchIntentForPackage(pkg) != null

                            AppInfo(
                                label = label,
                                packageName = pkg,
                                version = version,
                                isSystem = isSys,
                                iconPath = iconPath,
                                backupTime = bTime,
                                size = formatSize(displaySizeKb.toString()),
                                isSystemized = isSystemizedApp,
                                appSizeKb = appSizeKb,
                                dataSizeKb = dataSizeKb,
                                mediaSizeKb = mediaSizeKb,
                                isInstalled = isInst,
                                versionCode = vCode,
                                vaultFolder = vaultFolder,
                                apkPath = aPath,
                                isLaunchable = isLaunchable,
                                availableInBackup = availInBackup,
                                // Mirrors the engine's own change test so the
                                // estimate and the "changed only" filter agree
                                // with what a run will actually re-write.
                                backedUpAppKb = recordedSizes[appDir]?.first ?: -1L,
                                backedUpDataKb = recordedSizes[appDir]?.second ?: -1L,
                                backedUpMediaKb = recordedSizes[appDir]?.third ?: -1L
                            )
                        } else {
                            null
                        }
                        }
                    }
                }.awaitAll().filterNotNull()
                apps.addAll(fetchedApps)
            }
            "RestoreUser", "RestoreSystem", "AllBackups" -> {
                val pathType = when (type) { "RestoreUser" -> "User"; "RestoreSystem" -> "System"; else -> "*" }

                // `UserDeSize` joins the list the engine writes: it records
                // `/data/user_de/0` on its own, alongside `DataSize` for
                // `/data/data`. The restore space gate reads these per-archive
                // figures, so a grep that left one out would silently drop a root
                // the gate is asked about.
                val command =
                    "grep -H -e \"^Name=\" -e \"^Package=\" -e \"^Version=\" -e \"^VersionCode=\" -e \"^AppSize=\" -e \"^DataExtSize=\" -e \"^MediaOBBSize=\" -e \"^DataSize=\" -e \"^UserDeSize=\" -e \"^ExtDataSize=\" -e \"^MediaSize=\" -e \"^ObbSize=\" -e \"^SSAID=\" \"$currentPath\"/Apps/$pathType/*/Meta.txt 2>/dev/null"
                val result = Shell.cmd(command).exec()
                val iconCacheDir = File(context.cacheDir, "droidvault_icons").apply { mkdirs() }

                val appMap = mutableMapOf<String, MutableMap<String, String>>()
                result.out.forEach { line ->
                    val delimiterIdx = line.indexOf("/Meta.txt:")
                    if (delimiterIdx != -1) {
                        val filePath = line.substring(0, delimiterIdx)
                        val kv = line.substring(delimiterIdx + 10)
                        val splitKv = kv.split("=", limit = 2)
                        if (splitKv.size == 2) {
                            appMap.getOrPut(filePath) { mutableMapOf() }[splitKv[0].trim()] = splitKv[1].trim()
                        }
                    }
                }

                val diskSizes = mutableMapOf<String, Long>()
                if (isManage && appMap.isNotEmpty()) {
                    appMap.keys.chunked(20).forEach { batch ->
                        batch.forEach { p ->
                            Shell.cmd("du -sk ${ShellQuote.q(p)} 2>/dev/null")
                                .exec().out.forEach { line ->
                                    val parts = line.trim().split(Regex("\\s+"), 2)
                                    if (parts.size == 2) {
                                        diskSizes[parts[1]] = parts[0].toLongOrNull() ?: 0L
                                    }
                                }
                        }
                    }
                }

                val iconScript = StringBuilder()
                appMap.forEach { (basePath, data) ->
                    val pkg = data["Package"] ?: return@forEach
                    if (!pkg.matches(Regex("^[A-Za-z][A-Za-z0-9_.]*$"))) return@forEach
                    val cacheFile = File(iconCacheDir, "${pkg}_icon.png")
                    if (!cacheFile.exists()) {
                        iconScript.append("cp ${ShellQuote.q("$basePath/Icon.png")} ${ShellQuote.q(cacheFile.absolutePath)} && chmod 644 ${ShellQuote.q(cacheFile.absolutePath)}\n")
                    }
                }
                if (iconScript.isNotEmpty()) {
                    Shell.cmd(iconScript.toString()).exec()
                }

                val deferredBackups = appMap.map { (basePath, data) ->
                    async(Dispatchers.IO) {
                        val sysType = basePath.split("/").lastOrNull { it == "System" || it == "User" } ?: "User"
                        val isSys = sysType == "System"
                        val label = data["Name"] ?: ""
                        val pkg = data["Package"] ?: ""
                        val version = data["Version"] ?: ""
                        val vCode = data["VersionCode"]?.toLongOrNull() ?: 0L

                        val appSizeKb: Long
                        val dataSizeKb: Long
                        val mediaSizeKb: Long

                        // What Meta.txt RECORDED, kept separate from the live
                        // sizes below: in Manage mode appSizeKb is the on-disk
                        // size, not the recorded one, and conflating them would
                        // make every app look "unchanged".
                        var recordedAppKb = -1L
                        var recordedDataKb = -1L
                        var recordedMediaKb = -1L

                        if (isManage) {
                            appSizeKb = diskSizes[basePath] ?: 0L
                            dataSizeKb = 0
                            mediaSizeKb = 0
                        } else {
                            val aSize = data["AppSize"]?.toLongOrNull() ?: 0L

                            val deSize = data["DataExtSize"]?.toLongOrNull()
                                ?: ((data["DataSize"]?.toLongOrNull()
                                    ?: 0L) + (data["ExtDataSize"]?.toLongOrNull() ?: 0L))

                            val moSize = data["MediaOBBSize"]?.toLongOrNull()
                                ?: ((data["MediaSize"]?.toLongOrNull()
                                    ?: 0L) + (data["ObbSize"]?.toLongOrNull() ?: 0L))

                            appSizeKb = aSize
                            dataSizeKb = deSize
                            mediaSizeKb = moSize
                            recordedAppKb = aSize
                            recordedDataKb = deSize
                            recordedMediaKb = moSize
                        }

                        val displaySizeKb = if (onlyAppSize) {
                            appSizeKb
                        } else {
                            appSizeKb + dataSizeKb + mediaSizeKb + if (includeOverhead) 31 else 0
                        }

                        if (label.isNotBlank() && pkg.isNotBlank()) {
                            val cacheFile = File(iconCacheDir, "${pkg}_icon.png")
                            val iconPath =
                                if (cacheFile.exists() && cacheFile.length() > 0) cacheFile.absolutePath else null

                            val appDir = basePath
                            // The folder's actual name on disk, which is not
                            // always safeLabel(Name): a disambiguated folder
                            // carries the package suffix, and restore/manage
                            // must address the folder they came from.
                            val vaultFolder = basePath.substringAfterLast('/')
                            val metaMtime = vaultFiles["$appDir/Meta.txt"] ?: 0L
                            val bTime = if (metaMtime > 0L) {
                                sdf.format(java.util.Date(metaMtime))
                            } else "No backup on device"

                            val isInst = try {
                                pm.getPackageInfo(pkg, 0); true
                            } catch (_: Exception) {
                                false
                            }

                            val availInBackup = mutableSetOf<Int>()
                            if (VaultArchive.present(vaultFiles, appDir, "App")) availInBackup.add(1)
                            if (VaultArchive.present(vaultFiles, appDir, "Data") ||
                                VaultArchive.present(vaultFiles, appDir, "ExtData") ||
                                VaultArchive.present(vaultFiles, appDir, "UserDe")
                            ) availInBackup.add(2)
                            if (indexed(vaultFiles, "$appDir/Permissions.txt")) availInBackup.add(3)
                            if (VaultArchive.present(vaultFiles, appDir, "Media") ||
                                VaultArchive.present(vaultFiles, appDir, "Obb")
                            ) availInBackup.add(4)
                            if (data.containsKey("SSAID")) availInBackup.add(5)

                            AppInfo(
                                label = label,
                                packageName = pkg,
                                version = version,
                                isSystem = isSys,
                                iconPath = iconPath,
                                backupTime = bTime,
                                size = formatSize(displaySizeKb.toString()),
                                isInstalled = isInst,
                                appSizeKb = appSizeKb,
                                dataSizeKb = dataSizeKb,
                                mediaSizeKb = mediaSizeKb,
                                versionCode = vCode,
                                vaultFolder = vaultFolder,
                                availableInBackup = availInBackup,
                                // Mirrors what the engine compares the live size
                                // against, so the Kotlin-side estimate and the
                                // "changed only" filter agree with what a run
                                // will actually re-write.
                                backedUpAppKb = recordedAppKb,
                                backedUpDataKb = recordedDataKb,
                                backedUpMediaKb = recordedMediaKb
                            )
                        } else null
                    }
                }
                apps.addAll(deferredBackups.awaitAll().filterNotNull())
            }
            else -> {}
        }

        val finalApps = apps.filter { it.packageName != BuildConfig.APPLICATION_ID }
            .distinctBy { it.packageName }.sortedBy { it.label.lowercase(Locale.ROOT) }

        if (!append) {
            when (type) {
                "User" -> userAppsCache = finalApps
                "System" -> sysAppsCache = finalApps
                "Uninstalled" -> uninstalledCache = finalApps
                "AllInstalled" -> allInstalledCache = finalApps
                "AllBackups" -> restoreAppsCache = finalApps
            }
            cachedKey = cacheKey
        }

        DroidVaultLogger.d(
            "Migrate",
            "fetch $type: ${finalApps.size} app(s) in ${System.currentTimeMillis() - fetchStart}ms" +
                (if (append) " (append)" else "")
        )
        return@withContext finalApps
    }

    @SuppressLint("SdCardPath")
    suspend fun runDynamicOperation(
        context: Context, state: AppState, selectedApps: List<AppInfo>, currentPath: String,
        updateProgress: (String, String, Int) -> Unit, onComplete: (String, String) -> Unit,
        trackProgress: Boolean = false,
        /** False for background/scheduled runs: tracked, but never auto-pops UI. */
        interactiveRun: Boolean = true,
        /**
         * True when the CALLER already holds [RunCoordinator] (the automation
         * worker): this call must not try to take the same non-reentrant gate.
         */
        gateHeld: Boolean = false,
        /**
         * True only for the backup this function runs immediately before a
         * restore. It exists so that phase cannot recurse into its own
         * pre-restore backup, and for nothing else.
         */
        backupPhase: Boolean = false
    ): RunOutcome = withContext(Dispatchers.IO) {
        var wakeLock: PowerManager.WakeLock? = null
        try {
            val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DroidVault::OperationWakelock")
            wakeLock.acquire(15 * 60 * 1000L)
        } catch (e: SecurityException) {
            DroidVaultLogger.w(
                "Migrate",
                "WakeLock denied — continuing without it; a long run may be cut short"
            )
        }

        // Live progress: when [trackProgress] the run feeds ProgressTracker so the
        // Processing screen can render per-app/per-part status. Owner id = hash of
        // this invocation (endRun only releases if still owned).
        //
        // SEED ORDER MATTERS: do_backup/do_restore sort targets by size
        // descending (DroidVault.sh: sort -t'|' -k1 -n -r) before processing.
        // Mirroring that order here is what keeps the hero app, the list
        // highlight, and "App N of M" on the SAME app.
        val isRestore = state.migratorMode.name.contains("RESTORE")
        DroidVaultLogger.i(
            "Migrate",
            "${if (isRestore) "RESTORE" else "BACKUP"} run: ${selectedApps.size} app(s) mode=${state.migratorMode}"
        )

        // ---- The backup that runs immediately before a restore -------------
        //
        // A restore REPLACES the tree it restores into. If the archive was
        // written weeks ago, the user keeps weeks-old data and what was on the
        // phone is gone — restoring is the one operation here that can move
        // data backwards. So a restore is preceded by a backup of the same
        // selection into the same folder, and the restore then reads what that
        // run just wrote — when the user has asked for it (the switch in
        // Settings, off by default).
        //
        // It runs through THIS function rather than beside it, so the rule that
        // decides what a backup writes is the same rule in both places (one
        // gate, one implementation — invariant 18): the recursive call is a
        // plain BACKUP_APPS run with [backupPhase] set, which is what stops it
        // recursing again.
        //
        // It happens BEFORE the tracker is claimed and before the gate is
        // taken, so the two phases are two clean runs on the run screen
        // ("Backing up before the restore" then "Restoring") instead of two
        // engines fighting over one owner's progress.
        //
        // What is NOT captured matters as much as what is (see
        // [com.phoenix.droidvault.models.PreRestoreBackup]): an app that is not
        // installed has no live state, and its archive is the only copy there
        // is — a restore after a ROM flash is exactly that case.
        //
        // And whether ANY of it runs is the user's choice: the switch in
        // Settings ("Back up before restoring") is OFF by default, and this is
        // where both tabs honour it — automation restores through this same
        // function, so there is one place to ask and no second copy of the rule
        // (invariant 18). Off means a plain restore of the archives already in
        // the vault, which is what the word "restore" means to most people.
        val preRestoreBackupOn = isRestore && !backupPhase &&
            InstallerPolicy.isPreRestoreBackupEnabled(context)
        if (isRestore && !backupPhase && !preRestoreBackupOn) {
            DroidVaultLogger.i(
                "Migrate",
                "before-restore backup: off in Settings — restoring from the archives already in the vault"
            )
        }
        if (preRestoreBackupOn) {
            val candidates = com.phoenix.droidvault.models.PreRestoreBackup
                .appsToCapture(selectedApps, state.globalComponents)
            (selectedApps - candidates.toSet()).forEach { app ->
                DroidVaultLogger.i(
                    "Migrate",
                    "before-restore backup: ${app.label} left alone — " +
                        com.phoenix.droidvault.models.PreRestoreBackup.appSkipReason(app)
                )
            }
            // MEASURED FROM THE PHONE, not read from the archive. This is the
            // whole difference between a protective backup and a no-op: the
            // restore list is built from `Meta.txt`, so its AppInfo carries the
            // sizes the ARCHIVE recorded and no `apkPath` at all. Handing those
            // objects to a backup run made the engine compare Meta against Meta
            // — measured on the reference device, every App and Data part came
            // back "already backed up" for the very app being restored, so the
            // restore read the archive it was supposed to replace. An empty apk
            // path is worse than useless: the engine would fall back to scanning
            // `/` for APKs, pack none, and delete the App archive it failed to
            // validate. One measurement per app, through the same helpers a
            // normal backup uses, so the numbers agree with what that path
            // writes.
            val (mediaSizes, obbSizes) = fetchMediaAndObbSizes()
            // One `du` for every app this pass will capture: the sizes that
            // decide what the engine rewrites must come from the disk, because
            // the platform's own figure is cached until the next install.
            val dataSizes = duSizesKb(candidates.map { "/data/data/${it.packageName}" })
            val live = candidates.mapNotNull { app ->
                val target = liveTargetFor(context, app, dataSizes, mediaSizes, obbSizes)
                if (target == null) {
                    DroidVaultLogger.i(
                        "Migrate",
                        "before-restore backup: ${app.label} left alone — " +
                            com.phoenix.droidvault.models.PreRestoreBackup.notInstalledReason
                    )
                    return@mapNotNull null
                }
                // Fail closed on a target that cannot name its own APK: the
                // engine would pack nothing for the App part and delete the
                // archive it failed to validate, so this is a refusal, not a
                // warning to run past.
                if (!com.phoenix.droidvault.models.PreRestoreBackup.isLiveTarget(target)) {
                    DroidVaultLogger.w(
                        "Migrate",
                        "before-restore backup: ${app.label} left alone — no APK path " +
                            "for the running package, so there is nothing safe to write"
                    )
                    return@mapNotNull null
                }
                target
            }
            if (live.isNotEmpty()) {
                DroidVaultLogger.i(
                    "Migrate",
                    "before-restore backup: capturing ${live.size} of ${selectedApps.size} app(s)"
                )
                updateProgress(
                    "Backing up first",
                    "Saving what is on the phone now (${live.size} app" +
                        (if (live.size == 1) "" else "s") + "), so the restore cannot go back in time...",
                    -1
                )
                val captured = runDynamicOperation(
                    context = context,
                    state = state.copy(migratorMode = MigratorMode.BACKUP_APPS),
                    selectedApps = live,
                    currentPath = currentPath,
                    updateProgress = updateProgress,
                    // The protective backup's own completion line is not the
                    // run's result: the restore that follows reports that.
                    onComplete = { _, _ -> },
                    trackProgress = trackProgress,
                    interactiveRun = interactiveRun,
                    gateHeld = gateHeld,
                    backupPhase = true
                )
                if (!captured.started) {
                    // The protective backup refused for a reason it has already
                    // reported (a busy tracker, a stale engine, another run).
                    // Restoring the same story a second, different way would
                    // hide the real cause behind a plausible one.
                    wakeLock?.let { if (it.isHeld) it.release() }
                    return@withContext RunOutcome.NotStarted
                }
                if (!captured.completed) {
                    // Never start a restore that skipped its protective backup:
                    // the archive it would read is the older one, and starting
                    // it is precisely the data loss this phase exists to stop.
                    //
                    // A cancel is not a failure, and it must not be told as one.
                    // The user stopped the run on purpose; the phone is untouched
                    // and that is exactly what they asked for. Which of the two
                    // happened is read from the run that just ended rather than
                    // from the cancel flag, because the engine clears that flag
                    // and a cancel would then be reported as a failure.
                    val cancelled = captured.cancelled
                    val action = if (cancelled) "Cancelled" else "Restore stopped"
                    val msg = if (cancelled) {
                        com.phoenix.droidvault.models.PreRestoreBackup.appCaptureCancelled()
                    } else {
                        com.phoenix.droidvault.models.PreRestoreBackup.appCaptureFailed()
                    }
                    if (cancelled) {
                        DroidVaultLogger.i("Migrate", "restore not started — $msg")
                    } else {
                        DroidVaultLogger.w("Migrate", "restore stopped — $msg")
                    }
                    updateProgress(action, msg, -1)
                    onComplete(action, msg)
                    // The protective backup's own page finished normally — it
                    // did write what it was asked to — so the run page would
                    // still claim "Completed" over a restore that never
                    // happened. The run's verdict belongs on that page too:
                    // this is the one screen the user ends on (§2.67).
                    if (trackProgress) {
                        ProgressTracker.complete(action, msg, cancelled = cancelled)
                    }
                    wakeLock?.let { if (it.isHeld) it.release() }
                    return@withContext RunOutcome(
                        started = false,
                        completed = false,
                        cancelled = cancelled
                    )
                }
            } else {
                DroidVaultLogger.i(
                    "Migrate",
                    "before-restore backup: no app has live data to save — " +
                        "restoring from the archives already in the vault"
                )
            }
        }

        // The CLI comps flag filters Perm/AndID by consent (same rule as the
        // engine's global gate). Per-app comps OVERRIDE the flag entirely, so
        // restore per-app comps must apply the consent filter themselves or an
        // app-level override would bypass the user's consent choice.
        val consentComps = state.globalComponents.filter {
            when (it) {
                3 -> state.allowPermRestore
                5 -> state.allowSsaidRestore
                else -> true
            }
        }.toSet().ifEmpty { setOf(1, 2, 4) }
        val trackOwner = if (trackProgress) "mig-${System.nanoTime()}" else null
        if (trackOwner != null) {
            val op = if (isRestore) LiveOp.RESTORE else LiveOp.BACKUP
            val iconCacheDir = File(context.cacheDir, "droidvault_icons")
            val seeds = selectedApps.map { app ->
                val compsRaw = app.activeComponents ?: state.globalComponents
                // RESTORE seeds reflect what the backup actually contains, not
                // just the selection: the engine require_part-skips missing
                // artifacts at runtime, so seeding them produced "5/5 parts"
                // with three grayed "no X in backup" chips on APK-only
                // restores (user report 2026-10-05). AllBackups fetches carry
                // per-app availability — intersect. Empty availability (list
                // not fetched from AllBackups) keeps the raw selection. The
                // consent filter is folded in (see consentComps above).
                val comps = if (isRestore) {
                    com.phoenix.droidvault.models.SeedPolicy.restoreComponents(
                        compsRaw intersect consentComps, app.availableInBackup
                    )
                } else compsRaw
                DroidVaultLogger.v(
                    "Seed",
                    "${app.label}: comps=$compsRaw avail=${app.availableInBackup} -> ${comps.sorted()}"
                )
                val sysType = if (app.isSystem) "System" else "User"
                // Label dirs are created from the SANITIZED label — probe the
                // same value so the byte watch tracks the real artifacts.
                val appDir = "$currentPath/Apps/$sysType/${VaultFolders.folderFor(app)}"
                // Byte watch per part. Backup polls the growing archive outputs;
                // RESTORE polls the extraction TARGET dirs (root-only — the
                // tracker measures them with one batched root `du` per tick).
                // Without it a 15 GB extraction sat on a motionless spinner
                // while backup showed the same fill treatment (parity gap).
                val safePkg = try {
                    ShellQuote.requirePackage(app.packageName)
                } catch (_: Exception) {
                    ""
                }
                val watch = when {
                    !isRestore -> buildMap {
                        // The files a backup is growing. The NEW names: a
                        // backup writes those, and the byte watch follows the
                        // write, not what an older run left behind.
                        if (comps.contains(1)) put(Parts.APP, listOf("$appDir/${VaultArchive.name("App")}"))
                        if (comps.contains(2)) put(
                            Parts.DATA,
                            listOf(
                                "$appDir/${VaultArchive.name("Data")}",
                                "$appDir/${VaultArchive.name("UserDe")}",
                                "$appDir/${VaultArchive.name("ExtData")}"
                            )
                        )
                        if (comps.contains(4)) put(
                            Parts.MEDIA,
                            listOf(
                                "$appDir/${VaultArchive.name("Media")}",
                                "$appDir/${VaultArchive.name("Obb")}"
                            )
                        )
                    }
                    safePkg.isNotEmpty() -> buildMap {
                        if (comps.contains(2)) put(
                            Parts.DATA,
                            listOf(
                                "/data/data/$safePkg",
                                "/data/user_de/0/$safePkg",
                                "/data/media/0/Android/data/$safePkg"
                            )
                        )
                        if (comps.contains(4)) put(
                            Parts.MEDIA,
                            listOf(
                                "/data/media/0/Android/media/$safePkg",
                                "/data/media/0/Android/obb/$safePkg"
                            )
                        )
                    }
                    else -> emptyMap()
                }
                val expected = buildMap {
                    if (comps.contains(1)) put(Parts.APP, app.appSizeKb)
                    if (comps.contains(2)) put(Parts.DATA, app.dataSizeKb)
                    if (comps.contains(4)) put(Parts.MEDIA, app.mediaSizeKb)
                }.filterValues { it > 0 }
                AppSeed(
                    packageName = app.packageName,
                    label = app.label,
                    isSystem = app.isSystem,
                    // Resolve icon from the app's own cache entry when present;
                    // missing icons stay letter avatars — never an app mismatch.
                    iconPath = app.iconPath ?: File(iconCacheDir, "${app.packageName}_icon.png")
                        .takeIf { it.exists() && it.length() > 0 }?.absolutePath,
                    parts = buildList {
                        if (comps.contains(1)) add(Parts.APP)
                        if (comps.contains(2)) add(Parts.DATA)
                        if (comps.contains(3)) add(Parts.PERM)
                        if (comps.contains(5)) add(Parts.SSAID)
                        if (comps.contains(4)) add(Parts.MEDIA)
                    },
                    sizeKb = app.appSizeKb + app.dataSizeKb + app.mediaSizeKb,
                    watchFiles = if (isRestore) emptyMap() else watch,
                    watchDirs = if (isRestore) watch else emptyMap(),
                    partExpectedKb = expected,
                )
            }.sortedByDescending { it.sizeKb }
            val started = ProgressTracker.startRun(
                ownerId = trackOwner,
                op = op,
                seeds = seeds,
                title = if (isRestore) "Restoring" else "Backing up",
                interactive = interactiveRun,
            )
            // A refused start means another live run owns the tracker. Running
            // anyway put two engines under one UI (audit A-08): abort with an
            // honest error instead of corrupting both runs' progress.
            if (!started) {
                DroidVaultLogger.w(
                    "Migrate",
                    "ProgressTracker refused startRun — another tracked run is active"
                )
                DroidVaultLogger.w("Migrate", "Tracker refused startRun — another run is active")
                updateProgress(
                    "Another operation is in progress",
                    "Wait for it to finish, then try again.",
                    -1
                )
                onComplete(
                    "Operation Failed!",
                    "Another operation is already being tracked. Please wait for it to finish."
                )
                wakeLock?.let { if (it.isHeld) it.release() }
                return@withContext RunOutcome.NotStarted
            }
        }

        // Fail-closed engine-freshness gate: a backup/restore must never run
        // on a stale deployed script (an outdated engine reported completions
        // before the real work — the "10/10 apps done while 15 GB still
        // compressing" bug class). Deploy is normally done at app launch, but
        // that path can silently fail (e.g. pending root grant), so verify
        // deployed == bundled right here; if stale, attempt one repair; if
        // that fails, abort with a clear error instead of running old logic.
        if (state.migratorMode != MigratorMode.MANAGE && !BackendInstaller.isEngineUpToDate(context)) {
            android.util.Log.w("MigratorManager", "Engine stale — attempting repair before operation")
            DroidVaultLogger.w("Migrate", "Engine stale — attempting repair before operation")
            val repaired = BackendInstaller.installEngine(context)
            if (!repaired || !BackendInstaller.isEngineUpToDate(context)) {
                val msg = "Engine update required but could not be applied. " +
                    "Grant root access to Droid Vault and try again."
                android.util.Log.e("MigratorManager", "Aborting operation: $msg")
                DroidVaultLogger.e("Migrate", "Aborting operation: $msg")
                updateProgress("Operation Failed!", msg, -1)
                if (trackOwner != null) {
                    ProgressTracker.fail("Operation Failed!", msg)
                    // Same ownership leak as the gate refusal below: this
                    // return is also ahead of the try/finally that ends the
                    // run, so the tracker must be released explicitly or the
                    // next manual backup/restore is refused forever.
                    ProgressTracker.endRun(trackOwner)
                }
                onComplete("Operation Failed!", msg)
                return@withContext RunOutcome.NotStarted
            }
        }

        // Process-wide run gate (audit A-05): a manual run must never overlap a
        // scheduled or another manual run — a double restore duplicates
        // messages/call logs and two SMS-role handoffs would fight. Refuse
        // clearly instead of waiting (a run can take 30 minutes).
        val acquiredHere =
            if (gateHeld) false else RunCoordinator.tryAcquire("manual:${state.migratorMode.name}")
        if (!gateHeld && !acquiredHere) {
            val holder = RunCoordinator.currentOwner ?: "another operation"
            DroidVaultLogger.w("Gate", "run refused: gate held by $holder")
            updateProgress("Another operation is in progress", "$holder is still running.", -1)
            // The tracker was claimed above, BEFORE the gate, and this return
            // happens before the try/finally that releases it. Without an
            // explicit release the tracker stays Running with this owner for
            // the life of the process: beginRun then refuses every later manual
            // backup/restore (Migrate tab permanently dead), the BACKUP byte
            // poller started by startRun is never cancelled, and the live
            // overlay shows a phantom run that can never advance.
            if (trackOwner != null) {
                ProgressTracker.fail("Operation not started", "$holder is still running.")
                ProgressTracker.endRun(trackOwner)
            }
            onComplete(
                "Another operation is in progress",
                "$holder is still running. Please wait for it to finish and try again."
            )
            wakeLock?.let { if (it.isHeld) it.release() }
            return@withContext RunOutcome.NotStarted
        }

        // The run's own verdict, for the pre-restore backup phase above (which
        // must not start the restore when this is false). Defaults to failure:
        // an ambiguous outcome is not a captured archive.
        var workSucceeded = false
        // The engine said it obeyed a stop request. Kept beside the verdict
        // because the caller needs to know WHICH way the work ended, and the
        // flag that caused it may already be gone by the time this returns.
        var runCancelled = false
        try {
            val actText = if (isRestore) "Restoring Apps" else "Backing up Apps"

            // Free-space pre-flight for MANUAL runs too (audit A-21): the
            // automation path had this; manual backups could start with
            // near-zero space and fail per-file with cryptic ENOSPC. -1 =
            // df unavailable → never block on a failed probe.
            if (!isRestore && state.migratorMode != MigratorMode.MANAGE) {
                val freeKb = AutomationSafety.freeSpaceKb(currentPath)
                if (freeKb in 0 until AutomationSafety.MIN_FREE_KB) {
                    val msg = "Not enough free space at $currentPath (${freeKb / 1024} MB free, " +
                        "${AutomationSafety.MIN_FREE_KB / 1024} MB required)"
                    updateProgress("Operation Failed!", msg, -1)
                    if (trackOwner != null) ProgressTracker.fail("Operation Failed!", msg)
                    onComplete("Operation Failed!", msg)
                    return@withContext RunOutcome.NotStarted
                }
            }

            if (state.migratorMode == MigratorMode.MANAGE) {
                val baseDir = File(currentPath)
                if (!baseDir.exists()) {
                    ShellQuote.requireAbsPath(currentPath)
                    Shell.cmd("mkdir -p ${ShellQuote.q("$currentPath/Apps")} ${ShellQuote.q("$currentPath/Partitions")} && touch ${ShellQuote.q("$currentPath/.droidvault_dir")}")
                        .exec()
                }
                val appDirs = selectedApps.map {
                    val sys = if (it.isSystem) "System" else "User"
                    val folder = VaultFolders.folderFor(it)
                    "$currentPath/Apps/$sys/$folder"
                }
                // Quote each path individually to avoid word-split/glob.
                //
                // These are MOVED to the quarantine, not erased. A backup archive
                // is the one thing here that cannot be re-derived from the
                // device — deleting it destroys the only copy until the next full
                // backup of every app. A rename frees the same space instantly
                // and can be undone, so the irreversible step is an explicit
                // "empty trash" the user has to ask for.
                var totalFreedKb = 0L
                appDirs.forEach { dir ->
                    val sizeOut = Shell.cmd("du -sk ${ShellQuote.q(dir)} 2>/dev/null").exec().out
                    totalFreedKb += sizeOut.sumOf {
                        it.trim().split("\\s+".toRegex()).firstOrNull()?.toLongOrNull() ?: 0L
                    }
                }
                val batch = moveToTrash(context, currentPath, appDirs, "apps")
                if (batch.entries.isEmpty()) {
                    // Nothing moved. Report the failure rather than claiming a
                    // deletion that did not happen.
                    val msg = "Could not remove the selected backups. Nothing was deleted."
                    updateProgress("Deletion Failed", msg, -1)
                    if (trackOwner != null) ProgressTracker.fail("Deletion Failed!", msg)
                    onComplete("Deletion Failed!", msg)
                    return@withContext RunOutcome.NotStarted
                }
                val notMoved = batch.entries.size
                val formattedSize = formatSize(totalFreedKb.toString())
                updateProgress("Backups Deleted", "Moved to trash", 100)
                onComplete(
                    "Deletion Complete!",
                    // A rename within one filesystem frees NOTHING. The archives
                    // are still on the phone, in .trash, and the free-space figure
                    // is unchanged. Saying "$formattedSize freed" is the most direct
                    // way to make a user skip the cleanup they still need — and it
                    // contradicted TrashUi, which correctly says the space is only
                    // reclaimed when the trash is emptied.
                    if (notMoved == selectedApps.size) {
                        "${AppParts.count(notMoved, "backup")} moved to Recently deleted, " +
                            "$formattedSize held. Nothing is erased and no space is freed " +
                            "until you empty the trash."
                    } else {
                        "$notMoved of ${selectedApps.size} moved to Recently deleted, $formattedSize held. " +
                            "No space is freed until you empty the trash."
                    }
                )
                return@withContext RunOutcome(started = true, completed = true)
            }

            val appPartsMap = mutableMapOf<String, String>()
            // What the DISK holds per app, read once here and used below to
            // build the run's own comps. The pre-restore backup has just
            // written archives, so the availability that was fetched with the
            // list can be older than the vault — and a restore planned from an
            // older answer would skip parts that are on disk this second.
            val diskComps = mutableMapOf<String, Set<Int>>()

            if (isRestore) {
                // Root-shell vault index: the java.io probes here were blind
                // under scoped storage (audit A-09). SafeLabel matches the
                // on-disk directory names the engine creates.
                val vaultFiles = vaultFileIndex(currentPath)
                selectedApps.forEachIndexed { index, app ->
                    updateProgress(
                        actText,
                        "Analyzing backups (${index + 1}/${selectedApps.size})...",
                        -1
                    )
                    val sysType = if (app.isSystem) "System" else "User"
                    val basePath = "$currentPath/Apps/$sysType/${VaultFolders.folderFor(app)}"
                    val parts = mutableListOf<String>()
                    val present = mutableSetOf<Int>()

                    val activeComps = app.activeComponents ?: state.globalComponents
                    val curApp = activeComps.contains(1)
                    val curData = activeComps.contains(2)
                    val curPerm = activeComps.contains(3)
                    val curMedia = activeComps.contains(4)
                    val curId = activeComps.contains(5)

                    // Resolved under either extension — the restore plan must
                    // offer the archive that is actually there.
                    if (curApp && VaultArchive.present(vaultFiles, basePath, "App")) {
                        parts.add("App"); present.add(1)
                    }
                    if (curData && (VaultArchive.present(vaultFiles, basePath, "Data") ||
                            VaultArchive.present(vaultFiles, basePath, "UserDe") ||
                            VaultArchive.present(vaultFiles, basePath, "ExtData"))
                    ) {
                        parts.add("Data"); present.add(2)
                    }
                    if (curPerm && indexed(vaultFiles, "$basePath/Permissions.txt")) {
                        parts.add("Perm"); present.add(3)
                    }
                    if (curMedia && (VaultArchive.present(vaultFiles, basePath, "Media") ||
                            VaultArchive.present(vaultFiles, basePath, "Obb"))
                    ) {
                        parts.add("Media"); present.add(4)
                    }
                    if (curId) {
                        try {
                            val metaPath = "$currentPath/Apps/$sysType/${VaultFolders.folderFor(app)}/Meta.txt"
                            val hasAndId = Shell.cmd("grep -q '^SSAID=' ${ShellQuote.q(metaPath)} && echo YES")
                                .exec().out.joinToString("").trim() == "YES"
                            if (hasAndId) {
                                parts.add("AndID"); present.add(5)
                            }
                        } catch (e: Exception) {
                            DroidVaultLogger.d("Migrate", "AndID check skipped: ${e.message}")
                        }
                    }
                    appPartsMap[app.packageName] = parts.joinToString(" • ")
                    // Only a POSITIVE read replaces the fetched availability; an
                    // unreadable listing leaves the earlier answer in place, so a
                    // probe failure can never turn a full backup into an empty
                    // restore plan (invariant 58: a failed read is not an empty
                    // folder).
                    if (present.isNotEmpty()) diskComps[app.packageName] = present
                }
            } else {
                updateProgress(actText, "Checking app components...", -1)
                val d = "/data"
                val dlr = "$"
                val script = buildString {
                    selectedApps.forEach { app ->
                        // $pkg is interpolated straight into a generated shell
                        // script, so it MUST be validated — every sibling call
                        // site already does this. Without it a package name
                        // carrying a quote or `$()` would become code inside
                        // check_comps.sh, which then runs as root.
                        val pkg = ShellQuote.requirePackage(app.packageName)
                        val activeComps = app.activeComponents ?: state.globalComponents
                        val curApp = activeComps.contains(1)
                        val curData = activeComps.contains(2)
                        val curPerm = activeComps.contains(3)
                        val curMedia = activeComps.contains(4)
                        val curId = activeComps.contains(5)

                        appendLine("res=\"\"")
                        if (curApp) appendLine("res=\"${dlr}res|App\"")
                        if (curData) {
                            appendLine("res=\"${dlr}res|Data\"")
                            appendLine("if [ -d \"$d/media/0/Android/data/$pkg\" ] && [ \"${dlr}(ls -A $d/media/0/Android/data/$pkg 2>/dev/null)\" ]; then res=\"${dlr}res|ExtData\"; fi")
                        }
                        if (curPerm) appendLine("res=\"${dlr}res|Perm\"")
                        if (curMedia) {
                            appendLine("if [ -d \"$d/media/0/Android/media/$pkg\" ] && [ \"${dlr}(ls -A $d/media/0/Android/media/$pkg 2>/dev/null)\" ]; then res=\"${dlr}res|Media\"; fi")
                            appendLine("if [ -d \"$d/media/0/Android/obb/$pkg\" ] && [ \"${dlr}(ls -A $d/media/0/Android/obb/$pkg 2>/dev/null)\" ]; then res=\"${dlr}res|Obb\"; fi")
                        }
                        if (curId) appendLine("if grep -q 'package=\"$pkg\"' $d/system/users/0/settings_ssaid.xml 2>/dev/null; then res=\"${dlr}res|AndID\"; fi")
                        appendLine("echo \"$pkg==${dlr}res\"")
                    }
                }

                val scriptFile = File(context.cacheDir, "check_comps.sh")
                scriptFile.writeText(script)
                val out = Shell.cmd("sh ${ShellQuote.q(scriptFile.absolutePath)}").exec().out
                scriptFile.delete()

                out.forEach { line ->
                    val split = line.split("==")
                    if (split.size == 2) {
                        val comps = split[1].split("|").filter { it.isNotBlank() }.joinToString(" • ")
                        appPartsMap[split[0]] = comps
                    }
                }
            }

            val targetData = selectedApps.joinToString("\n") { app ->
                val sysType = if (app.isSystem) "System" else "User"
                // Per-app comps are what the engine CHK-gates per app. For
                // RESTORE they must carry selection ∩ availability ∩ consent:
                // empty comps fall back to the (unfiltered) global flag inside
                // the engine, which re-introduced the "5/5 parts with grayed
                // no-X-in-backup chips" bug on APK-only restores and could
                // restore Perm/AndID against the user's consent choice.
                val comps = if (isRestore) {
                    val raw = app.activeComponents ?: state.globalComponents
                    // The plan is what the DISK holds. `availableInBackup` came
                    // with the list and can predate the backup this run just
                    // wrote, so the fresher per-app read above wins when it has
                    // something to say.
                    val available = diskComps[app.packageName] ?: app.availableInBackup
                    com.phoenix.droidvault.models.SeedPolicy.restoreComponents(
                        raw intersect consentComps, available
                    ).sorted().joinToString(" ")
                } else {
                    app.activeComponents?.sorted()?.joinToString(" ") ?: ""
                }
                // The label field names the backup folder under Apps/User or
                // Apps/System AND is a pipe-delimited protocol field. The
                // resolved folder (possibly disambiguated with the package
                // name) is used, and checked so a legacy/imported folder name
                // cannot shift the field parse.
                // For RESTORE the package name is read back out of Meta.txt in
                // the archive, i.e. it is attacker-supplied, so validate it and
                // reject any field that could break the `|`-delimited protocol
                // (a newline would inject an entirely new install line).
                val pkg = try {
                    ShellQuote.requirePackage(app.packageName)
                } catch (_: IllegalArgumentException) {
                    DroidVaultLogger.w(
                        "Migrate",
                        "skipping target with invalid package id: ${app.packageName}"
                    )
                    return@joinToString ""
                }
                val apk = app.apkPath ?: ""
                if ('\n' in apk || '\r' in apk || '|' in apk) {
                    DroidVaultLogger.w(
                        "Migrate",
                        "skipping target with unsafe apk path: ${app.packageName}"
                    )
                    return@joinToString ""
                }
                val folder = VaultFolders.folderFor(app)
                if (!VaultFolders.isProtocolSafe(folder)) {
                    DroidVaultLogger.w(
                        "Migrate",
                        "skipping target whose backup folder name is unsafe: ${app.packageName}"
                    )
                    return@joinToString ""
                }
                // Display label is separate from the folder (11th field): the
                // folder may be disambiguated with a package suffix, while
                // progress lines and Meta.txt keep the app's own name.
                val displayLabel = app.label
                    .map { if (it == '\t') ' ' else it }
                    .filterNot { it.isISOControl() }
                    .joinToString("")
                    .replace("|", "")
                    .trim()
                    .ifBlank { folder }
                "$pkg|$folder|${ShellQuote.safeLabel(app.version)}|${app.versionCode}|$sysType|$apk|${app.appSizeKb}|${app.dataSizeKb}|${app.mediaSizeKb}|$comps|$displayLabel"
            } + "\n"

            val targetFile = File(context.cacheDir, "droidvault_targets.txt")
            targetFile.writeText(targetData)
            // Private staging: keep targets in app-private cache (0600) and stream via stdin-safe copy
            targetFile.setReadable(false, false)
            targetFile.setReadable(true, true)
            targetFile.setWritable(true, true)
            // Write through a fresh temp and rename into place. The old
            // `cat src > /data/local/tmp/droidvault_targets.txt` followed a
            // pre-planted symlink (that directory is shell-writable and had no
            // sticky bit), so root's redirect truncated whatever it pointed at.
            // A root-owned temp plus a same-directory rename removes the
            // symlink window entirely. The rename REPLACES the live target
            // file, so there is no need to remove it first — and the engine's
            // own live target list is not ours to delete (AGENTS.md §7).
            val targetsTmp = "/data/local/tmp/.dv_targets_$$"
            Shell.cmd(
                "rm -f ${ShellQuote.q(targetsTmp)}" +
                    " && cat ${ShellQuote.q(targetFile.absolutePath)} > ${ShellQuote.q(targetsTmp)}" +
                    " && chmod 600 ${ShellQuote.q(targetsTmp)}" +
                    " && mv -f ${ShellQuote.q(targetsTmp)} /data/local/tmp/droidvault_targets.txt" +
                    " && chmod 600 /data/local/tmp/droidvault_targets.txt" +
                    " && rm -f ${ShellQuote.q(targetsTmp)}"
            )
                .exec()
            targetFile.delete()
            val operation = if (isRestore) "--restore" else "--backup"
            // Consent enforcement: strip Perm(3)/AndID(5) unless explicitly allowed
            val effectiveComps = state.globalComponents.filter {
                when (it) {
                    3 -> state.allowPermRestore
                    5 -> state.allowSsaidRestore
                    else -> true
                }
            }.sorted().ifEmpty { listOf(1, 2, 4) }
            val compsString = ShellQuote.requireComps(effectiveComps.joinToString(" "))
            val env = InstallerPolicy.shellEnv(context)

            val command =
                "$env sh /data/adb/DroidVault/DroidVault.sh $operation ${ShellQuote.q(compsString)} ${ShellQuote.q(currentPath)}"
            if (state.migratorMode == MigratorMode.BACKUP_APPS) {
                val iconScript = java.lang.StringBuilder()
                val iconCacheDir = File(context.cacheDir, "droidvault_icons")

                selectedApps.forEachIndexed { index, app ->
                    updateProgress(
                        actText,
                        "Preparing icons (${index + 1}/${selectedApps.size})...",
                        -1
                    )
                    val sysType = if (app.isSystem) "System" else "User"
                    val destDir = "$currentPath/Apps/$sysType/${VaultFolders.folderFor(app)}"
                    val destIcon = File(destDir, "Icon.png")

                    if (destIcon.exists() && destIcon.length() > 0) return@forEachIndexed

                    try {
                        val cacheFile = File(iconCacheDir, "${app.packageName}_icon.png")

                        if (cacheFile.exists() && cacheFile.length() > 0) {
                            iconScript.append("mkdir -p ${ShellQuote.q(destDir)}\n")
                            iconScript.append("cp ${ShellQuote.q(cacheFile.absolutePath)} ${ShellQuote.q(destIcon.absolutePath)}\n")
                            iconScript.append("chmod 644 ${ShellQuote.q(destIcon.absolutePath)}\n")
                        } else {
                            val rawIcon = context.packageManager.getApplicationIcon(app.packageName)
                            val bitmap = getTinyBitmap(rawIcon)

                            if (bitmap != null) {
                                val tempFile = File(context.cacheDir, "icon_${app.packageName}.png")
                                FileOutputStream(tempFile).use { out ->
                                    bitmap.compress(
                                        Bitmap.CompressFormat.PNG,
                                        100,
                                        out
                                    )
                                }

                                try {
                                    FileOutputStream(cacheFile).use { out ->
                                        bitmap.compress(
                                            Bitmap.CompressFormat.PNG,
                                            100,
                                            out
                                        )
                                    }
                                } catch (_: Exception) {
                                }

                                iconScript.append("mkdir -p ${ShellQuote.q(destDir)}\n")
                                iconScript.append("cp ${ShellQuote.q(tempFile.absolutePath)} ${ShellQuote.q(destIcon.absolutePath)}\n")
                                iconScript.append("chmod 644 ${ShellQuote.q(destIcon.absolutePath)}\n")
                                iconScript.append("rm -f ${ShellQuote.q(tempFile.absolutePath)}\n")
                            }
                        }
                    } catch (e: Exception) {
                        DroidVaultLogger.w("Migrate", "Icon prepare failed: ${e.message}")
                    }
                }
                if (iconScript.isNotEmpty()) {
                    val scriptFile = File(context.cacheDir, "copy_icons.sh")
                    scriptFile.writeText(iconScript.toString())
                    Shell.cmd("sh ${ShellQuote.q(scriptFile.absolutePath)}").exec()
                    scriptFile.delete()
                }
            }
            // Overall guard: the UI must never stick forever even if the backend
            // exits without GLOBAL_DONE (lost final line, killed shell, etc.).
            //
            // Both bounds below scale with the bytes this run can write. They
            // used to be flat — 15 minutes inside ShellEngine (inherited from
            // its default) and 30 here — which is a bound on speed rather than
            // on liveness, and the inner one SIGTERMs the engine when it
            // fires. A large library is legitimately slower than either, so a
            // full backup died mid-write and the user was told it timed out.
            // The engine's stall detector only watches the TRANSFER steps, so
            // nothing else covered this path.
            //
            // Both are derived from one value on purpose: scaling only the inner
            // would leave this outer `withTimeoutOrNull` as the tighter and
            // therefore effective ceiling, which cancels the coroutine while
            // the engine keeps running unobserved.
            val runWatchdogMs = VaultTransfer.runWatchdogMs(selectedApps)
            val failedInstalls = mutableMapOf<String, String>()
            // Parts the engine reported as FAILED, this run only. A backup that
            // loses a part still emits GLOBAL_DONE, so without this the run reads
            // as complete and a restore goes on to read the stale archive that
            // failure left behind — see PreRestoreBackup.captureIsFresh.
            val failedParts = mutableSetOf<String>()
            // True only when the engine itself said this run finished. A clean
            // exit, a GLOBAL_DONE line or a success exit all qualify; a cancel,
            // an ERROR line or a timeout do not.
            var engineSaidDone = false
            val finished = kotlinx.coroutines.withTimeoutOrNull(runWatchdogMs) {
                // Exactly-once completion: the backend exit is ALSO reported via
                // BackendExited (final stdout lines can be lost in async dispatch),
                // so guard against double onComplete.
                var completed = false
                fun completeOnce(action: String, step: String) {
                    if (!completed) {
                        completed = true
                        onComplete(action, step)
                    }
                }
                ShellEngine.executeEngineCommand(command, timeoutMs = runWatchdogMs).collect { event ->
                    if (trackOwner != null) ProgressTracker.onEngineEvent(event, if (isRestore) LiveOp.RESTORE else LiveOp.BACKUP)
                    when (event) {
                    is EngineEvent.BackupProgress -> {
                        val app = selectedApps.find { it.label == event.label }
                        val activeParts = appPartsMap[app?.packageName] ?: ""
                        val partsString = if (activeParts.isNotEmpty()) "\n• $activeParts" else ""

                        val rawKb = event.size.replace(Regex("[^0-9]"), "").toLongOrNull() ?: 0L
                        val formattedSize = if (rawKb > 0) formatSize(rawKb.toString()) else ""
                        val sizeInfo = if (formattedSize.isNotEmpty()) " [Size: $formattedSize]" else ""

                        val title =
                            if (event.jobs > 0) "$actText (+${event.jobs} more)" else actText
                        updateProgress(
                            title,
                            "${event.label}$sizeInfo (${event.current}/${event.total})$partsString",
                            event.percent
                        )
                    }

                    is EngineEvent.InfoStep -> {
                        val title =
                            if (event.jobs > 0) "$actText (+${event.jobs} more)" else actText
                        updateProgress(title, event.msg, -1)
                    }

                    is EngineEvent.Error -> {
                        completeOnce("Operation Failed!", event.msg)
                    }

                    is EngineEvent.Cancelled -> {
                        // A cancel is not a completion. The engine obeys the flag,
                        // stops at the next safe point and exits 0, so every
                        // "did the engine finish?" test passes on a run that
                        // deliberately did not — measured on the reference device,
                        // where a cancelled protective backup reported `completed`,
                        // and the restore it was protecting then ran anyway on a
                        // half-written archive.
                        runCancelled = true
                        completeOnce("Operation Cancelled!", "Stopped. Finished apps are kept.")
                        if (trackOwner != null) {
                            ProgressTracker.complete(
                                "Operation Cancelled",
                                "Stopped. Finished apps are kept.",
                                cancelled = true
                            )
                        }
                    }

                    is EngineEvent.BackendExited -> {
                        // Backend is gone but no terminal line arrived (lost in
                        // dispatch). Complete from the exit code instead of
                        // hanging until the 30-min guard.
                        if (event.success) {
                            engineSaidDone = true
                            val done = if (isRestore) "Restore Complete!" else "Backup Complete!"
                            completeOnce(done, "Finished (exit confirmed)")
                        } else {
                            completeOnce("Operation Failed!", "backend exited abnormally")
                        }
                    }

                    is EngineEvent.GlobalDone -> {
                        engineSaidDone = true
                        val smartSize = formatSize(event.totalKb)
                        val actDone = if (isRestore) "Restore Complete!" else "Backup Complete!"
                        if (trackOwner != null) ProgressTracker.complete(actDone, "Total Size: $smartSize | Time: ${event.timeSec}s")

                        val timeSecInt = event.timeSec.toIntOrNull() ?: 0
                        val timeStr = if (timeSecInt >= 60) "${timeSecInt / 60}m ${timeSecInt % 60}s" else "${timeSecInt}s"

                        if (failedInstalls.isNotEmpty()) {
                            val names = failedInstalls.keys.take(3).joinToString(", ")
                            val more = if (failedInstalls.size > 3) " +${failedInstalls.size - 3} more" else ""
                            completeOnce("Restore Partial!", "Failed: $names$more — others restored")
                        } else {
                            completeOnce(actDone, "Total Size: $smartSize | Time: $timeStr")
                        }
                    }
                    is EngineEvent.PartEvent -> if (
                        com.phoenix.droidvault.models.enginePartState(event.state) ==
                        com.phoenix.droidvault.models.PartState.FAILED
                    ) {
                        failedParts.add("${event.pkg}|${event.part}")
                        updateProgress(actText, "${event.part} failed: ${event.reason}", -1)
                    }
                    is EngineEvent.InstallDone -> {
                        failedInstalls.remove(event.pkg)
                    }
                    is EngineEvent.InstallError -> {
                        failedInstalls[event.pkg] = event.msg
                        updateProgress(actText, "Install failed: ${event.pkg}", -1)
                    }
                    else -> {}
                    }
                }
            }
            if (finished == null) {
                // State the bound that ACTUALLY applied. It used to say "30 min"
                // as a literal, which became a lie the moment the bound scaled:
                // a five-hour ceiling reporting "did not finish in 30 min" would
                // have the user hunting for a deadline that never existed.
                val limit = when {
                    runWatchdogMs % 3_600_000L == 0L -> "${runWatchdogMs / 3_600_000L} h"
                    runWatchdogMs % 60_000L == 0L -> "${runWatchdogMs / 60_000L} min"
                    else -> "${runWatchdogMs / 1000L} s"
                }
                val detail = "Backend did not finish in $limit. Your files on disk are safe — retry or check the backup folder."
                onComplete("Operation timed out!", detail)
                if (trackOwner != null) ProgressTracker.fail("Operation timed out", detail)
            }
            // A cancel can land while the engine is inside its LAST app, where
            // there is no next app to notice it: measured on the reference
            // device, a flag written 0.3 s into a one-app Data pack produced no
            // CANCELLED line at all — the pack finished, GLOBAL_DONE was
            // skipped and the engine exited 0, which read as a clean run. The
            // flag is only cleared by the run that starts next, so a flag still
            // standing when this run returns is evidence that THIS run was the
            // one it stopped. Both signals, because either alone misses a case.
            if (com.phoenix.droidvault.utils.AutomationRunner.isCancelRequested()) {
                runCancelled = true
            }
            // One verdict from the work: the engine finished it, no part of it
            // failed, AND nobody stopped it. A restore that reports "Restore
            // Partial!" is not a captured backup of what it restored, a run that
            // lost a part is not one either, and a cancelled one is not a backup
            // at all — it holds whatever had been written when the user pressed
            // Cancel. The rule itself lives in the pure model so it is tested.
            workSucceeded = com.phoenix.droidvault.models.PreRestoreBackup.captureIsFresh(
                engineSaidDone = engineSaidDone,
                failedInstalls = failedInstalls.size,
                failedParts = failedParts.size,
                cancelled = runCancelled
            )
            return@withContext RunOutcome(
                started = true,
                completed = workSucceeded,
                cancelled = runCancelled
            )
        } catch (e: Exception) {
            if (trackOwner != null && e !is kotlinx.coroutines.CancellationException) {
                ProgressTracker.fail("Operation Failed", e.message ?: "unknown error")
            }
            throw e
        } finally {
            if (trackOwner != null) ProgressTracker.endRun(trackOwner)
            wakeLock?.let { if (it.isHeld) it.release() }
            if (acquiredHere) RunCoordinator.release()
        }
    }

    private fun getTinyBitmap(drawable: Drawable?): Bitmap? {
        if (drawable == null) return null
        return try {
            val size = 120
            val bitmap = createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(bitmap)
            drawable.setBounds(0, 0, canvas.width, canvas.height)
            drawable.draw(canvas)
            bitmap
        } catch (_: Exception) {
            null
        }
    }

    fun getAvailableSpaceKb(path: String): Long {
        return try {
            var file: File? = File(path)
            while (file != null && !file.exists()) {
                file = file.parentFile
            }
            val stat = android.os.StatFs(file?.absolutePath ?: "/")
            (stat.availableBlocksLong * stat.blockSizeLong) / 1024
        } catch (_: Exception) {
            0L
        }
    }

    fun getTotalSpaceKb(path: String): Long {
        return try {
            var file: File? = File(path)
            while (file != null && !file.exists()) {
                file = file.parentFile
            }
            val stat = android.os.StatFs(file?.absolutePath ?: "/")
            (stat.blockCountLong * stat.blockSizeLong) / 1024
        } catch (_: Exception) {
            0L
        }
    }

    /**
     * The three part sizes a backup target line carries, computed ONE way.
     *
     * The engine's per-part skip test is a size comparison against what
     * `Meta.txt` recorded, so the numbers here decide what a run actually
     * re-writes (invariant 14). Two copies of this arithmetic — one in the app
     * list, one in the pre-restore backup — would drift into "the estimate says
     * changed, the run says unchanged" with nothing to catch it.
     *
     * Media is `Android/media` plus OBB, and it is subtracted from the data
     * figure because [getDetailedPackageSizes] counts it: the engine packs those
     * two roots into their own part, so charging them to Data would make every
     * app with media look permanently changed.
     *
     * [measuredDataKb] is for callers that measured the data root from the disk
     * themselves. `queryStatsForPackage` answers from a platform cache that is
     * invalidated by an INSTALL, not by a write — measured on the reference
     * device, 8 MB written into a running app's data dir left the reported size
     * unchanged, and a backup then told the engine the part was "already backed
     * up" while the disk said otherwise. A backup that decides what to write
     * must be built from bytes, so the protective pass measures with `du`.
     */
    private fun partSizes(
        detailed: Pair<Long, Long>,
        duMedia: Long,
        duObb: Long,
        measuredDataKb: Long? = null
    ): Triple<Long, Long, Long> = Triple(
        (detailed.first - duObb).coerceAtLeast(0L),
        measuredDataKb ?: (detailed.second - duMedia).coerceAtLeast(0L),
        duMedia + duObb
    )

    /**
     * `du -sk` for a batch of absolute paths, keyed by the path as given.
     *
     * One root shell call for the whole batch: the protective backup runs right
     * before a restore, so a per-app round trip would add its own seconds to the
     * wait. `du` reports the bytes on disk, which is what the engine packs and
     * what it compares against `Meta.txt` — a path it cannot read is simply
     * absent from the result, and callers treat that as "cannot tell".
     */
    private fun duSizesKb(paths: List<String>): Map<String, Long> {
        if (paths.isEmpty()) return emptyMap()
        val sizes = mutableMapOf<String, Long>()
        paths.chunked(40).forEach { batch ->
            val args = batch.joinToString(" ") { ShellQuote.q(it) }
            Shell.cmd("du -sk $args 2>/dev/null").exec().out.forEach { line ->
                val parts = line.trim().split(Regex("\\s+"), 2)
                if (parts.size == 2) {
                    parts[0].toLongOrNull()?.let { sizes[parts[1]] = it }
                }
            }
        }
        return sizes
    }

    /**
     * A BACKUP target for [app] measured from the phone rather than read from its
     * archive — see the call site for why that is not optional.
     *
     * [app.label] and [app.isSystem] are carried over from the ARCHIVE on
     * purpose: together they name the vault folder the backup is written into
     * and the restore reads from. Taking them from the live package instead
     * would let a renamed app (or one that became a system app) write a second
     * folder beside its own history, after which the restore reads the old one.
     *
     * Returns null when the package is no longer installed — the archive is then
     * the only copy there is, which is exactly the restore-after-a-flash case.
     */
    private fun liveTargetFor(
        context: Context,
        app: AppInfo,
        dataSizes: Map<String, Long>,
        mediaSizes: Map<String, Long>,
        obbSizes: Map<String, Long>
    ): AppInfo? {
        val pm = context.packageManager
        val pi = try {
            pm.getPackageInfo(app.packageName, 0)
        } catch (_: Exception) {
            return null
        }
        val ai = pi.applicationInfo ?: return null
        // The data root comes from `du`, never from the platform's cached
        // figure — see [partSizes]. A root this pass could not read counts as
        // 0, which makes the engine treat the part as CHANGED: "we cannot tell"
        // must never resolve to "unchanged" (invariant 14).
        val (appKb, dataKb, mediaKb) = partSizes(
            getDetailedPackageSizes(context, app.packageName),
            mediaSizes[app.packageName] ?: 0L,
            obbSizes[app.packageName] ?: 0L,
            measuredDataKb = dataSizes["/data/data/${app.packageName}"] ?: 0L
        )
        return app.copy(
            version = pi.versionName ?: "",
            versionCode = PackageInfoCompat.getLongVersionCode(pi),
            // The App part packs the APKs next to this path; empty is not "unknown",
            // it is the engine scanning `/`.
            apkPath = ai.sourceDir,
            appSizeKb = appKb,
            dataSizeKb = dataKb,
            mediaSizeKb = mediaKb,
            isInstalled = true
        )
    }

    private fun getDetailedPackageSizes(context: Context, packageName: String): Pair<Long, Long> {
        try {
            val storageStatsManager =
                context.getSystemService(Context.STORAGE_STATS_SERVICE) as StorageStatsManager
            val stats = storageStatsManager.queryStatsForPackage(
                UUID_DEFAULT,
                packageName,
                android.os.Process.myUserHandle()
            )

            val appSize = stats.appBytes / 1024
            val dataSize = (stats.dataBytes - stats.cacheBytes) / 1024

            return appSize to dataSize
        } catch (_: Exception) {
            try {
                val pathCmd = "pm path $packageName"
                val apkPath = Shell.cmd(pathCmd).exec().out.firstOrNull()?.removePrefix("package:")
                if (!apkPath.isNullOrBlank() && (apkPath.startsWith("/data/app") || apkPath.startsWith(
                        "/data/priv-app"
                    ))
                ) {
                    val sizeCmd = "du -sk $(dirname \"$apkPath\") 2>/dev/null | awk '{print $1}'"
                    val sizeKb = Shell.cmd(sizeCmd).exec().out.firstOrNull()?.toLongOrNull() ?: 0L
                    return sizeKb to 0L
                }
            } catch (_: Exception) {
            }
            return 0L to 0L
        }
    }

    private fun fetchMediaAndObbSizes(): Pair<Map<String, Long>, Map<String, Long>> {
        val mediaSizes = mutableMapOf<String, Long>()
        val obbSizes = mutableMapOf<String, Long>()

        Shell.cmd("du -sk /data/media/0/Android/media/* 2>/dev/null")
            .exec().out.forEach { line ->
            val parts = line.trim().split(Regex("\\s+"), 2)
            if (parts.size == 2) {
                val size = parts[0].toLongOrNull() ?: 0L
                val pkg = parts[1].split("/").lastOrNull() ?: ""
                if (pkg.isNotEmpty()) mediaSizes[pkg] = size
            }
        }

        Shell.cmd("du -sk /data/media/0/Android/obb/* 2>/dev/null")
            .exec().out.forEach { line ->
            val parts = line.trim().split(Regex("\\s+"), 2)
            if (parts.size == 2) {
                val size = parts[0].toLongOrNull() ?: 0L
                val pkg = parts[1].split("/").lastOrNull() ?: ""
                if (pkg.isNotEmpty()) obbSizes[pkg] = size
            }
        }

        return mediaSizes to obbSizes
    }

    /** KB-string -> human size. Delegates to the shared [Formatters] (P6 dedupe). */
    fun formatSize(kbString: String): String {
        val kb = kbString.trim().toLongOrNull() ?: return "$kbString KB"
        return Formatters.formatKb(kb)
    }
}