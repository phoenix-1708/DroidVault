package com.phoenix.droidvault.models

/**
 * The backup that runs immediately before a restore.
 *
 * A restore writes an archive back over live data. If that archive was written
 * weeks ago, the user keeps weeks-old data and loses what is on the phone now —
 * restoring is the one operation in this app that can move data BACKWARDS. So a
 * restore is preceded by a backup of the same selection into the same folder,
 * and the restore then reads what this run just wrote — **when the user asked
 * for it**: the switch is in Settings ("Back up before restoring"), it is OFF by
 * default so a restore is a restore, and both tabs ask
 * `InstallerPolicy.isPreRestoreBackupEnabled` at the entry point that runs it.
 * Everything below is about WHAT that backup captures, which is the part that
 * has to be right whenever the phase runs at all.
 *
 * What is NOT captured matters as much as what is:
 *
 *  - An app that is not installed has no live state. Its archive is the only
 *    copy there is — a restore after a ROM flash is exactly this case — so it
 *    is left untouched and the restore installs from it.
 *  - The three device stores that pack a structurally valid archive from an
 *    EMPTY source (Messages, Calls, Contacts) are captured only when they
 *    actually hold rows. Packing an empty archive over the only copy of the
 *    user's messages is precisely what a restore-after-a-flash would do.
 *    Wi-Fi, Wallpaper, Bluetooth and Folders guard themselves: the pipeline
 *    refuses to pack an empty source for those, so an empty one can never
 *    overwrite an archive.
 *  - A store that could not be read at all is left alone too. Null is not
 *    zero — see [deviceItemToCapture].
 *
 * The app half deliberately asks ONE question, "is it installed", and not
 * "does it have data right now". The list a restore runs from is built from
 * `Meta.txt` on disk, so its `appSizeKb`/`dataSizeKb`/`mediaSizeKb` are the
 * sizes the ARCHIVE RECORDED, not what the phone holds this second (measured on
 * the reference device: `AB DM` carries `DataExtSize=0` next to a real
 * `DataSize=11`, because the engine records the two totals differently). A rule
 * that guessed liveness from those numbers would skip almost every app — it did,
 * on the first device run — and a skip costs the freshness this whole phase
 * exists for. Per-part liveness is decided by the engine itself, part by part,
 * when it runs: a part with nothing to read is reported and keeps its earlier
 * archive (invariant 25).
 *
 * Everything here is pure, so both tabs ask the SAME question (invariant 18).
 */
object PreRestoreBackup {

    /**
     * The device items whose backup packs an archive from an empty source.
     *
     * Read off the pipeline, not assumed: `DeviceManager`'s Messages branch
     * always writes a `messages.json` (even with zero rows) and packs it, and
     * the Calls branch writes whatever the cursor yielded — so "no data" there
     * means "an archive that holds nothing", which would replace the only copy
     * of the very data the restore is for. The other four items are guarded
     * inside the pipeline by `hasContent`, so an empty source already cannot
     * overwrite anything.
     */
    private val PROBED_DEVICE_ITEMS = setOf(
        DeviceDataItem.MESSAGES,
        DeviceDataItem.CALLS,
        DeviceDataItem.CONTACTS
    )

    /**
     * True when backing up [app] cannot damage the archive the restore is about
     * to read. False is not a failure: it means the archive stays as it is,
     * which is the strongest protection when there is nothing to refill it with.
     *
     * [globalComponents] is unused by this rule today and stays in the signature
     * because every caller already has it and the rule is about the SELECTION,
     * not the app; a future part-aware rule needs it here rather than at the
     * call sites (invariant 18).
     */
    @Suppress("UNUSED_PARAMETER")
    fun canCapture(app: AppInfo, globalComponents: Set<Int>): Boolean = app.isInstalled

    /** The apps a pre-restore backup may safely capture, in selection order. */
    fun appsToCapture(selection: List<AppInfo>, globalComponents: Set<Int>): List<AppInfo> =
        selection.filter { canCapture(it, globalComponents) }

    /**
     * True when this device item has live data worth capturing.
     *
     * [liveRows] is what the phone holds right now, or null when it could not be
     * measured. Null is not zero: an unmeasurable store must never be treated as
     * empty (that would pack nothing over a good archive) nor as non-empty (that
     * would overwrite an archive the phone cannot refill). It resolves to "do
     * not capture", which leaves the archive alone.
     */
    fun deviceItemToCapture(item: DeviceDataItem, liveRows: Int?): Boolean = when {
        item !in PROBED_DEVICE_ITEMS -> true
        liveRows == null -> false
        else -> liveRows > 0
    }

    /**
     * Why an app the phone no longer has is left alone. The archive is the only
     * copy there is, and overwriting it with nothing is how a restore-after-a-flash
     * loses everything.
     *
     * Named on its own because the installed check has two sources that must agree:
     * the restore list's `isInstalled`, and the live package lookup this phase does
     * immediately before the run. The second one can fail on an app the first one
     * listed, and the reason it prints must be the same sentence.
     */
    const val notInstalledReason: String =
        "not installed on this phone — its archive is the only copy, so it is left untouched"

    /**
     * True when [app] carries what a BACKUP target needs, not what a restore
     * entry carries.
     *
     * The restore list is built from `Meta.txt`, so its entries have the
     * archive's recorded sizes and NO apk path. Passing one to a backup run is
     * the defect this phase shipped with: the engine compared `Meta.txt` with
     * `Meta.txt`, called every part unchanged, and wrote nothing — and with an
     * empty apk path the App part it would have packed is read from `/`.
     * A target therefore has to name the APK it is about.
     */
    fun isLiveTarget(app: AppInfo): Boolean =
        app.isInstalled && !app.apkPath.isNullOrBlank()

    /** Why an app was left out of the pre-restore backup. */
    fun appSkipReason(app: AppInfo): String =
        if (!app.isInstalled) notInstalledReason
        else "nothing on the phone to save — the archive in the vault is kept whole"

    /** Why a device item was left out of the pre-restore backup. */
    fun deviceSkipReason(item: DeviceDataItem): String =
        "${item.label}: nothing on the phone to save — the archive in the vault is kept"

    /**
     * What the app half of a restore says when its protective backup failed.
     *
     * An app restore REPLACES the tree it restores into, so starting it without
     * a fresh archive of what is there now is the one thing this must never do.
     */
    fun appCaptureFailed(): String =
        "Restore stopped: the backup before it did not finish, so nothing was restored. " +
            "Your apps and their data are unchanged."

    /**
     * What an app restore says when the user cancelled its protective backup.
     *
     * A cancel is not a failure: the run stopped exactly where it was told to,
     * and nothing on the phone changed. Reporting it as "the backup did not
     * finish" would blame the app for the user's own decision and, on the
     * scheduled path, record a FAILED entry for work nobody attempted (§4.22).
     */
    fun appCaptureCancelled(): String =
        "Cancelled — nothing was restored. Your apps and their data are unchanged."

    /**
     * Did this backup run actually refresh the archives the restore reads?
     *
     * Four ways a run can look finished and not be one:
     *
     *  - the engine never said it finished (a dropped terminal line, a timeout);
     *  - the user stopped it — a cancel makes the engine exit **0**, so the exit
     *    code says success for work that deliberately stopped half way;
     *  - a restore-side install failed;
     *  - a PART failed. This last one is the quiet one, and it is why this rule
     *    is not just `engineSaidDone`: the engine reports
     *    `PART:…|STATE:4|REASON:bundle failed` and **still emits `GLOBAL_DONE`**
     *    for the run. A disk full (or any pack error) on the Data part therefore
     *    reads as a completed backup, and the restore then reads the archive that
     *    failure left behind — the backwards move this whole phase exists to
     *    prevent. Skipped parts are fine: a skip means the archive already
     *    matches the phone (invariant 14, invariant 25).
     */
    fun captureIsFresh(
        engineSaidDone: Boolean,
        failedInstalls: Int,
        failedParts: Int,
        cancelled: Boolean
    ): Boolean = engineSaidDone && failedInstalls == 0 && failedParts == 0 && !cancelled

    /**
     * The device half's report when the protective backup failed for an item.
     *
     * Device restores MERGE into the provider (Messages and Calls dedupe,
     * Contacts and Wi-Fi add), so a failed capture cannot destroy what is on the
     * phone — the archive is simply still the older one, and the restore says so
     * rather than pretending the phone was saved.
     */
    fun deviceCaptureFailed(item: DeviceDataItem, reason: String): String =
        "${item.label}: could not be backed up before the restore ($reason) — " +
            "restoring from the archive already in the vault"

    /** One device item's outcome in the pre-restore backup. */
    data class DeviceCapture(
        /** Items whose current state was written to the vault. */
        val captured: Set<DeviceDataItem> = emptySet(),
        /** Items left alone because the phone holds nothing of them. */
        val skipped: Map<DeviceDataItem, String> = emptyMap(),
        /** Items that had live data and could not be written. */
        val failed: Map<DeviceDataItem, String> = emptyMap(),
        /**
         * True when the phase did not run at all because the switch in Settings
         * is off.
         *
         * A separate field rather than "captured is empty", because the two mean
         * opposite things to whoever reads the log: "nothing to save" describes
         * the PHONE, "off in Settings" describes a choice the user made, and a
         * report that says the first when the second is true is a finding about
         * work nobody attempted (§4.22, §4.58).
         */
        val disabled: Boolean = false
    ) {
        /** True when this run wrote nothing at all. */
        val wroteNothing: Boolean get() = captured.isEmpty()

        /** One line for the run screen / history row. */
        fun summary(): String = if (disabled) {
            "off in Settings — restoring from the archives already in the vault"
        } else {
            buildList {
                if (captured.isNotEmpty()) add("${captured.size} saved")
                if (skipped.isNotEmpty()) add("${skipped.size} left as they were")
                if (failed.isNotEmpty()) add("${failed.size} could not be saved")
            }.joinToString(", ").ifEmpty { "nothing to save" }
        }
    }
}
