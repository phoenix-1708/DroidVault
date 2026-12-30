package com.phoenix.droidvault

import com.phoenix.droidvault.models.AppInfo
import com.phoenix.droidvault.models.DeviceDataItem
import com.phoenix.droidvault.models.PreRestoreBackup
import com.phoenix.droidvault.utils.InstallerPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The backup that runs immediately before a restore.
 *
 * The rule is asymmetric on purpose: it is safe to skip a capture (the older
 * archive stays, and the restore reads it), and unsafe to capture something the
 * phone cannot refill (a not-installed app whose archive is the only copy, an
 * empty store over a full archive). Every case below is one of those two
 * directions.
 */
class PreRestoreBackupTest {

    private fun app(
        pkg: String = "com.example.app",
        installed: Boolean = true,
        appKb: Long = 0,
        dataKb: Long = 0,
        mediaKb: Long = 0,
        archived: Set<Int> = emptySet(),
        selected: Set<Int>? = null
    ) = AppInfo(
        label = pkg,
        packageName = pkg,
        isInstalled = installed,
        appSizeKb = appKb,
        dataSizeKb = dataKb,
        mediaSizeKb = mediaKb,
        availableInBackup = archived,
        activeComponents = selected
    )

    private val all = setOf(1, 2, 4)

    // ---- apps -------------------------------------------------------------

    @Test
    fun `installed app is captured`() {
        val a = app(appKb = 900, dataKb = 4000, mediaKb = 10, archived = all)
        assertTrue(PreRestoreBackup.canCapture(a, all))
        assertEquals(listOf(a), PreRestoreBackup.appsToCapture(listOf(a), all))
    }

    @Test
    fun `an app that is not installed is left alone`() {
        // A restore after a flash is exactly this case: the archive is the only
        // copy there is. Capturing would overwrite it with nothing.
        val gone = app(installed = false, appKb = 0, dataKb = 0, archived = all)
        assertFalse(PreRestoreBackup.canCapture(gone, all))
        assertTrue(PreRestoreBackup.appsToCapture(listOf(gone), all).isEmpty())
        assertTrue(PreRestoreBackup.appSkipReason(gone).contains("only copy"))
    }

    @Test
    fun `recorded archive sizes never decide whether an app is captured`() {
        // THE defect the first version of this rule shipped: the restore list is
        // built from Meta.txt, so these fields are the sizes the ARCHIVE
        // recorded, not what the phone holds this second. `AB DM` carries
        // DataExtSize=0 next to a real DataSize=11, and the old rule read that as
        // "archived but empty on the phone" — so on the first device run it
        // skipped the capture for the very app being restored.
        val abDm = app(appKb = 41493, dataKb = 0, archived = setOf(1, 2, 3), selected = setOf(1, 2, 3))
        assertTrue(PreRestoreBackup.canCapture(abDm, all))
    }

    @Test
    fun `an installed app is captured whatever its recorded sizes are`() {
        val weird = app(appKb = 0, dataKb = 0, mediaKb = 0, archived = all)
        assertTrue(PreRestoreBackup.canCapture(weird, all))
    }

    @Test
    fun `a mixed selection keeps the installed apps and drops the rest`() {
        val live = app(pkg = "a", appKb = 10)
        val gone = app(pkg = "b", installed = false, archived = all)
        val dried = app(pkg = "c", appKb = 10, dataKb = 0, archived = setOf(1, 2))
        assertEquals(
            listOf(live, dried),
            PreRestoreBackup.appsToCapture(listOf(live, gone, dried), all)
        )
    }

    @Test
    fun `a restore-list entry is not a backup target`() {
        // The defect this phase shipped with: the restore list's AppInfo comes
        // from Meta.txt and has no APK path, so a backup built from it compared
        // the archive with itself, wrote nothing, and would have packed the App
        // part out of `/`.
        val fromArchive = app(appKb = 41493, dataKb = 11, archived = all) // no apkPath
        assertFalse(PreRestoreBackup.isLiveTarget(fromArchive))
        val measured = fromArchive.copy(apkPath = "/data/app/com.example.app-1/base.apk")
        assertTrue(PreRestoreBackup.isLiveTarget(measured))
        assertFalse(PreRestoreBackup.isLiveTarget(measured.copy(isInstalled = false)))
    }

    @Test
    fun `the not-installed reason is the same sentence in both places`() {
        // The restore list's flag and the live package lookup can disagree; the
        // reason printed must not depend on which one noticed.
        assertTrue(PreRestoreBackup.appSkipReason(app(installed = false)).contains("only copy"))
        assertEquals(
            PreRestoreBackup.notInstalledReason,
            PreRestoreBackup.appSkipReason(app(installed = false))
        )
    }

    // ---- device items -----------------------------------------------------

    @Test
    fun `a store with rows is captured`() {
        assertTrue(PreRestoreBackup.deviceItemToCapture(DeviceDataItem.MESSAGES, 1))
        assertTrue(PreRestoreBackup.deviceItemToCapture(DeviceDataItem.CALLS, 96))
        assertTrue(PreRestoreBackup.deviceItemToCapture(DeviceDataItem.CONTACTS, 7))
    }

    @Test
    fun `an empty store is not captured`() {
        // Messages and Calls pack a structurally valid archive from zero rows,
        // so capturing an empty one replaces the only copy with an empty file.
        assertFalse(PreRestoreBackup.deviceItemToCapture(DeviceDataItem.MESSAGES, 0))
        assertFalse(PreRestoreBackup.deviceItemToCapture(DeviceDataItem.CALLS, 0))
        assertFalse(PreRestoreBackup.deviceItemToCapture(DeviceDataItem.CONTACTS, 0))
    }

    @Test
    fun `an unmeasurable store is not captured`() {
        // Null is "we could not read it", never zero (§4.58): guessing either
        // way can destroy the archive the restore is for.
        assertFalse(PreRestoreBackup.deviceItemToCapture(DeviceDataItem.MESSAGES, null))
        assertFalse(PreRestoreBackup.deviceItemToCapture(DeviceDataItem.CALLS, null))
        assertFalse(PreRestoreBackup.deviceItemToCapture(DeviceDataItem.CONTACTS, null))
    }

    @Test
    fun `items that guard their own empty source are always captured`() {
        // Wi-Fi, Wallpaper, Bluetooth and Folders refuse to pack an empty source
        // inside the pipeline, so there is nothing for this rule to decide.
        assertTrue(PreRestoreBackup.deviceItemToCapture(DeviceDataItem.WIFI, null))
        assertTrue(PreRestoreBackup.deviceItemToCapture(DeviceDataItem.WALLPAPER, null))
        assertTrue(PreRestoreBackup.deviceItemToCapture(DeviceDataItem.BLUETOOTH, null))
        assertTrue(PreRestoreBackup.deviceItemToCapture(DeviceDataItem.FOLDERS, 0))
    }

    // ---- reporting --------------------------------------------------------

    @Test
    fun `the capture summary counts each outcome separately`() {
        val capture = PreRestoreBackup.DeviceCapture(
            captured = setOf(DeviceDataItem.MESSAGES),
            skipped = mapOf(DeviceDataItem.CALLS to "empty"),
            failed = mapOf(DeviceDataItem.CONTACTS to "refused")
        )
        assertEquals("1 saved, 1 left as they were, 1 could not be saved", capture.summary())
        assertFalse(capture.wroteNothing)
    }

    @Test
    fun `a capture that wrote nothing says so instead of reporting zero`() {
        val capture = PreRestoreBackup.DeviceCapture(
            skipped = mapOf(DeviceDataItem.MESSAGES to "empty")
        )
        assertTrue(capture.wroteNothing)
        assertEquals("1 left as they were", capture.summary())
        assertEquals("nothing to save", PreRestoreBackup.DeviceCapture().summary())
    }

    @Test
    fun `a failed app capture says the restore did not happen`() {
        val msg = PreRestoreBackup.appCaptureFailed()
        assertTrue(msg.startsWith("Restore stopped"))
        assertTrue(msg.contains("unchanged"))
    }

    @Test
    fun `a cancelled protective backup is reported as a cancel, not a failure`() {
        // The user stopped the run on purpose. Telling them "the backup did not
        // finish" blames the app for their own decision, and on the scheduled
        // path it recorded a FAILED entry for work nobody attempted (§4.22).
        val msg = PreRestoreBackup.appCaptureCancelled()
        assertTrue(msg.startsWith("Cancelled"))
        assertFalse(msg.contains("did not finish"))
        assertTrue(msg.contains("nothing was restored"))
        assertTrue(msg.contains("unchanged"))
        assertTrue(msg != PreRestoreBackup.appCaptureFailed())
    }

    @Test
    fun `a clean backup is usable`() {
        assertTrue(
            PreRestoreBackup.captureIsFresh(
                engineSaidDone = true,
                failedInstalls = 0,
                failedParts = 0,
                cancelled = false
            )
        )
    }

    @Test
    fun `a backup that lost a part is not usable, even though the engine said done`() {
        // Measured on the reference device: a Data pack aborted mid-write emits
        // `PART:Data|STATE:4|REASON:bundle failed` and the run STILL emits
        // GLOBAL_DONE. Treating that as a captured backup let a restore read the
        // archive the failure left behind — a restore moving data backwards.
        assertFalse(
            PreRestoreBackup.captureIsFresh(
                engineSaidDone = true,
                failedInstalls = 0,
                failedParts = 1,
                cancelled = false
            )
        )
    }

    @Test
    fun `a cancelled backup is not usable however cleanly it exited`() {
        // A cancel makes the engine stop at a safe point and exit 0 — the exit
        // code says success for work that deliberately stopped half way.
        assertFalse(
            PreRestoreBackup.captureIsFresh(
                engineSaidDone = true,
                failedInstalls = 0,
                failedParts = 0,
                cancelled = true
            )
        )
    }

    @Test
    fun `an engine that never said done is not usable`() {
        // A dropped terminal line or a timeout is not evidence of a written
        // archive, and neither is a failed restore-side install.
        assertFalse(
            PreRestoreBackup.captureIsFresh(
                engineSaidDone = false,
                failedInstalls = 0,
                failedParts = 0,
                cancelled = false
            )
        )
        assertFalse(
            PreRestoreBackup.captureIsFresh(
                engineSaidDone = true,
                failedInstalls = 1,
                failedParts = 0,
                cancelled = false
            )
        )
    }

    @Test
    fun `the protective backup is off unless the user asks for it`() {
        // The default is the promise: "restore" means restore. The switch in
        // Settings is the only way to get the backup-before-restore phase, and
        // both tabs read this one value rather than each keeping an answer
        // (invariant 18).
        assertFalse(InstallerPolicy.DEFAULT_PRE_RESTORE_BACKUP)
    }

    @Test
    fun `the persisted key is a contract with every install that already has one`() {
        // Renaming the key silently resets a user's choice to the default on
        // the next launch — the setting would look like it had unpinned itself,
        // and the only symptom is a restore that used to back up and now does
        // not. A key name shared between a writer and a reader is an interface
        // (§4.29), so it is asserted rather than assumed.
        assertEquals("pre_restore_backup", InstallerPolicy.KEY_PRE_RESTORE_BACKUP)
        // And the files this app owns are the `droidvault_*` family: a key that
        // landed in a legacy `shifter_*` file would be read by nobody.
        assertTrue(InstallerPolicy.PREFS_NAME.startsWith("droidvault_"))
    }

    @Test
    fun `a capture that did not run because the switch is off does not report an empty phone`() {
        // "nothing to save" describes the PHONE; "off in Settings" describes a
        // choice. A report that says the first when the second is true claims a
        // finding about work nobody attempted (§4.22, §4.58).
        val report = PreRestoreBackup.DeviceCapture(disabled = true)
        assertTrue(report.wroteNothing)
        assertTrue(report.summary().contains("off in Settings"))
        assertFalse(report.summary().contains("nothing to save"))
        assertTrue(report.failed.isEmpty())
    }

    @Test
    fun `a failed device capture names the item and says what the restore reads`() {
        val msg = PreRestoreBackup.deviceCaptureFailed(DeviceDataItem.MESSAGES, "store unreadable")
        assertTrue(msg.contains("Messages"))
        assertTrue(msg.contains("store unreadable"))
        assertTrue(msg.contains("already in the vault"))
    }
}
