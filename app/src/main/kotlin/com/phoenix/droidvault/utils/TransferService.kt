package com.phoenix.droidvault.utils

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.phoenix.droidvault.MainActivity
import com.phoenix.droidvault.R
import com.phoenix.droidvault.models.TransferPhase
import com.phoenix.droidvault.models.VaultTransfer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/** Which half of a transfer is running. */
enum class TransferOp { EXPORT, IMPORT }

/**
 * What the transfer is doing right now, and how it ended.
 *
 * Held here rather than in the ViewModel because the work no longer lives in
 * one: [TransferService] owns it, so the progress has to outlive whichever
 * Activity happened to start it.
 */
data class TransferStatus(
    val op: TransferOp? = null,
    val percent: Int = -1,
    val detail: String = "",
    /**
     * The phase's own human name — "Restoring backups into your vault".
     *
     * `VaultTransferManager` has computed a [TransferPhase] for every callback
     * since the phases were introduced, and the service dropped it on the floor:
     * `TransferBus.report(percent, detail)` forwarded two of the three values,
     * so the one sentence that says WHAT STAGE the run is in never reached any
     * screen. A 34 GB import therefore showed the engine's step text and nothing
     * that distinguished "counting the pieces" from "writing them".
     *
     * Carried as the LABEL, not the enum: this type is read by the UI and by the
     * notification, and both want the words. The enum stays in the model where
     * it is tested.
     */
    val phaseLabel: String = "",
    /**
     * Total bytes of the ONE export being imported, or 0 when not measured.
     *
     * Carried on the status rather than recomputed by the screen: the Import
     * page used to sum every export on the phone, so the displayed transfer
     * rate was multiplied by the number of rows in the list. Zero means "not
     * measured", which hides the rate instead of guessing from a default.
     */
    val totalBytes: Long = 0L,
    val running: Boolean = false
) {
    /** True only once something real has happened. */
    val started: Boolean get() = op != null
}

/**
 * The bridge between [TransferService] and whatever UI is watching.
 *
 * A manual export used to run in `viewModelScope`, which meant pressing Back —
 * finishing the Activity, clearing the ViewModel, cancelling the scope — killed
 * a thirty-gigabyte pack halfway and left it on disk. The service owns the work
 * now; this is how the screen finds out about it, and how it asks it to stop.
 */
object TransferBus {
    private val _status = MutableStateFlow(TransferStatus())
    val status: StateFlow<TransferStatus> = _status.asStateFlow()

    /** Terminal results, consumed once by whoever is listening. */
    private val _done = MutableSharedFlow<VaultTransferManager.Result>(replay = 0, extraBufferCapacity = 4)
    val done = _done.asSharedFlow()

    /** The running operation's cancel flag. Null when idle. */
    @Volatile
    private var cancelFlag: AtomicBoolean? = null

    internal fun begin(op: TransferOp, flag: AtomicBoolean, totalBytes: Long = 0L) {
        cancelFlag = flag
        _status.value = TransferStatus(
            op = op,
            percent = -1,
            detail = "Starting…",
            totalBytes = if (op == TransferOp.IMPORT) totalBytes else 0L,
            running = true
        )
    }

    internal fun report(percent: Int, detail: String, phase: TransferPhase) {
        _status.value = _status.value.copy(
            percent = percent,
            detail = detail,
            phaseLabel = phase.label
        )
    }

    internal fun finish(result: VaultTransferManager.Result) {
        cancelFlag = null
        _status.value = TransferStatus()
        _done.tryEmit(result)
    }

    /** Ask the running transfer to stop. Harmless when nothing is running. */
    fun requestCancel() {
        cancelFlag?.set(true)
        AutomationRunner.requestCancel()
    }

    internal val isRunning: Boolean get() = cancelFlag != null
}

const val TRANSFER_CHANNEL_ID = "transfer"

/**
 * Runs a vault transfer as foreground work.
 *
 * Foreground rather than a plain coroutine because this is the part of the app
 * that most needs to outlive the UI: the user starts a thirty-gigabyte export,
 * switches to a browser to check something, and Android quietly evicts a
 * process with no foreground component. It did, and it left the pack on disk
 * (§2.41).
 */
class TransferService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Cancel from the notification. Stopping the flag is not enough: the
        // manager unwinds, removes what it staged, and only then stops the
        // service, so tearing the service down here would kill the cleanup.
        if (intent?.action == ACTION_CANCEL) {
            TransferBus.requestCancel()
            // NOT sticky. A cancel is the opposite of "keep going": recreating
            // the service to re-run it would re-raise a cancel flag for a
            // transfer that may already have finished and started something
            // else.
            return START_NOT_STICKY
        }
        val op = intent?.getStringExtra(EXTRA_OP)
        if (op == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // The run gate, taken HERE because this is where the work now lives.
        //
        // It has to be non-blocking: a second transfer must be REFUSED, not
        // queued behind the first. An export that waited its turn would sit
        // holding a foreground notification, holding a wake lock, and holding
        // the user's attention, while doing nothing — and a user who taps
        // twice did not ask to queue.
        if (job?.isActive == true) {
            // Same rule as the gate refusal below: the UI is already showing
            // "Exporting…", and only a bus result clears it.
            TransferBus.finish(
                VaultTransferManager.Result.Failed(
                    "A transfer is already running. Wait for it to finish, then try again."
                )
            )
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (!RunCoordinator.tryAcquire("transfer")) {
            // A refusal has to be REPORTED, not just declined. The UI set
            // `isRunning`/`isExporting` before starting us, and the only thing
            // that clears them is a TransferBus result — so declining in
            // silence left the sheet at "Exporting…" forever with no toast, and
            // `isRunning` then refused every later run, including the ordinary
            // Migrate ones. The app was dead until the process was killed.
            //
            // The most likely trigger is the ordinary one: starting an export
            // while a scheduled backup holds the gate.
            TransferBus.finish(
                VaultTransferManager.Result.Failed(
                    "A backup is already running. Wait for it to finish, then try again."
                )
            )
            stopSelf(startId)
            return START_NOT_STICKY
        }
        startInForeground(TransferOp.valueOf(op))
        val vault = intent.getStringExtra(EXTRA_VAULT).orEmpty()
        val archive = intent.getStringExtra(EXTRA_ARCHIVE).orEmpty()
        val parts = intent.getStringArrayListExtra(EXTRA_PARTS).orEmpty()
        val split = intent.getLongExtra(EXTRA_SPLIT, 0L)
        val merge = intent.getStringExtra(EXTRA_MERGE)
        val countsJson = intent.getStringExtra(EXTRA_COUNTS)
        val totalBytes = intent.getLongExtra(EXTRA_TOTAL_BYTES, 0L)
        // The SAF picker's private copy of the chosen archive. Freed here
        // rather than in the ViewModel, because the ViewModel may not outlive
        // this run and a multi-gigabyte cache file is not something to leave to
        // a scope that might already be gone.
        val stagedCopy = intent.getStringExtra(EXTRA_STAGED).orEmpty()

        val flag = AtomicBoolean(false)
        val operation = TransferOp.valueOf(op)
        TransferBus.begin(operation, flag, totalBytes)
        AutomationRunner.clearCancel()

        job = scope.launch {
            val result = try {
                when (operation) {
                    TransferOp.EXPORT -> VaultTransferManager.export(
                        this@TransferService, vault,
                        cancel = flag, splitBytes = split,
                        gateHeld = true
                    ) { pct, detail, phase ->
                        TransferBus.report(pct, detail, phase)
                        refresh(TransferOp.EXPORT, pct, detail, phase.label)
                    }

                    TransferOp.IMPORT -> {
                        val counts = countsJson?.let {
                            runCatching {
                                val o = org.json.JSONObject(it)
                                VaultTransfer.ConfigCounts(
                                    labels = o.optInt("labels"),
                                    configs = o.optInt("configs"),
                                    schedules = o.optInt("schedules"),
                                    // Named, not positional: three positional
                                    // arguments read as the 3-arg constructor and
                                    // silently defaulted `folders` to 0, which is
                                    // how a folder-only phone read as unconfigured.
                                    // Named arguments make a dropped field a
                                    // compile error instead of a wrong consent
                                    // decision in the field.
                                    folders = o.optInt("folders")
                                )
                            }.getOrNull()
                        } ?: VaultTransfer.ConfigCounts(0, 0, 0, 0)
                        VaultTransferManager.import(
                            this@TransferService, counts, vault, archive,
                            VaultTransfer.Merge.valueOf(merge ?: VaultTransfer.Merge.entries.first().name),
                            cancel = flag,
                            sourceParts = parts,
                            gateHeld = true
                        ) { pct, detail, phase ->
                            TransferBus.report(pct, detail, phase)
                            refresh(TransferOp.IMPORT, pct, detail, phase.label)
                        }
                    }
                }
            } catch (e: Exception) {
                // The service is the last line of defence: whatever the manager
                // did not turn into a Result must still stop the run cleanly and
                // say so, rather than leaving a silent transfer behind.
                Log.w(TAG, "transfer service failed", e)
                VaultTransferManager.Result.Failed(e.message ?: "Transfer failed")
            }
            // Everything this run occupied is freed BEFORE the gate opens.
            //
            // The order is the point. The manager's own `finally` blocks have
            // already removed the in-progress archive and the staging tree by
            // the time we get here; the SAF picker's private copy is the last
            // thing, and it can be gigabytes. Releasing the gate first would
            // let the next transfer start allocating while this one is still
            // handing space back — and the moment that matters most is exactly
            // when the disk was too full for this run to begin with.
            if (stagedCopy.isNotEmpty()) {
                runCatching { java.io.File(stagedCopy).delete() }
                runCatching {
                    java.io.File(stagedCopy).parentFile
                        ?.takeIf { it.list()?.isEmpty() == true }?.delete()
                }
            }
            stopForegroundCompat()
            TransferBus.finish(result)
            RunCoordinator.release()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startInForeground(op: TransferOp) {
        acquireWakeLock()
        val notification = build(op, -1, "Starting…")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun build(
        op: TransferOp,
        percent: Int,
        detail: String,
        phaseLabel: String = ""
    ): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val cancel = PendingIntent.getService(
            this, 1,
            Intent(this, TransferService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val title = if (op == TransferOp.EXPORT) "Exporting backups" else "Importing backups"
        return NotificationCompat.Builder(this, TRANSFER_CHANNEL_ID)
            .setContentTitle(title)
            // The stage, above the step text. The shade is often all a user sees
            // of a long run, and "Restoring backups into your vault" answers
            // "why is this slow" in a way the per-file detail cannot.
            .apply { if (phaseLabel.isNotEmpty()) setSubText(phaseLabel) }
            .setContentText(detail)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, "Cancel", cancel)
            .apply { if (percent >= 0) setProgress(100, percent, false) }
            .build()
    }

    /** Push a fresh progress line into the running notification. */
    internal fun refresh(op: TransferOp, percent: Int, detail: String, phaseLabel: String = "") {
        runCatching {
            getSystemService(NotificationManager::class.java)
                ?.notify(NOTIFICATION_ID, build(op, percent, detail, phaseLabel))
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock != null) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DroidVault:transfer").apply {
            setReferenceCounted(false)
            // A safety net, not the mechanism: the foreground notification is
            // what keeps the process alive. This covers the CPU going to sleep
            // mid-write, which would stall a shell job with no error.
            acquire(MAX_WAKE_MS)
        }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
    }

    private fun stopForegroundCompat() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
        releaseWakeLock()
    }

    override fun onDestroy() {
        // The work is cancelled with the scope, and each manager call has its
        // own `finally` that removes what it staged — so a destroyed service
        // leaves no half-written archive and no staging tree behind.
        scope.cancel()
        releaseWakeLock()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "TransferService"
        private const val NOTIFICATION_ID = 4201
        const val EXTRA_OP = "op"
        const val EXTRA_VAULT = "vault"
        const val EXTRA_ARCHIVE = "archive"
        const val EXTRA_PARTS = "parts"
        const val EXTRA_SPLIT = "split"
        const val EXTRA_MERGE = "merge"
        const val EXTRA_COUNTS = "counts"
        const val EXTRA_STAGED = "staged"
        const val EXTRA_TOTAL_BYTES = "totalBytes"
        const val ACTION_CANCEL = "com.phoenix.droidvault.CANCEL_TRANSFER"

        /** Long enough for any real transfer; the notification is the real net. */
        private const val MAX_WAKE_MS = 6L * 60 * 60 * 1000

        fun ensureChannel(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(TRANSFER_CHANNEL_ID) != null) return
            nm.createNotificationChannel(
                android.app.NotificationChannel(
                    TRANSFER_CHANNEL_ID, "Vault transfers", NotificationManager.IMPORTANCE_LOW
                ).apply { setShowBadge(false) }
            )
        }

        /** Start an export. [split] is 0 for a single file. */
        fun startExport(context: Context, vault: String, split: Long) {
            ensureChannel(context)
            val i = Intent(context, TransferService::class.java)
                .putExtra(EXTRA_OP, TransferOp.EXPORT.name)
                .putExtra(EXTRA_VAULT, vault)
                .putExtra(EXTRA_SPLIT, split)
            runCatching { context.startForegroundService(i) }
        }

        /** Start an import of one archive or a verified set of pieces. */
        fun startImport(
            context: Context,
            vault: String,
            archive: String,
            parts: List<String>,
            merge: VaultTransfer.Merge,
            counts: VaultTransfer.ConfigCounts,
            stagedCopy: String? = null,
            totalBytes: Long = 0L
        ) {
            ensureChannel(context)
            val i = Intent(context, TransferService::class.java)
                .putExtra(EXTRA_OP, TransferOp.IMPORT.name)
                .putExtra(EXTRA_VAULT, vault)
                .putExtra(EXTRA_ARCHIVE, archive)
                .putStringArrayListExtra(EXTRA_PARTS, ArrayList(parts))
                .putExtra(EXTRA_MERGE, merge.name)
                .putExtra(EXTRA_STAGED, stagedCopy ?: "")
                .putExtra(EXTRA_TOTAL_BYTES, totalBytes)
                .putExtra(
                    EXTRA_COUNTS,
                    // ALL FOUR, or the count that decides whether to ask the user
                    // never survives the crossing. `folders` was computed and
                    // dropped here, so a phone holding only a backup-folder
                    // registry — an ordinary manual-only user — had its
                    // `isEmpty` (the conjunction of all four) read as
                    // "not configured", and the incoming configurations replaced
                    // its state file without the confirmation this whole prompt
                    // exists to require. A shared name whose two sides disagree is
                    // invariant 29, and it was the count deciding consent that
                    // went missing.
                    org.json.JSONObject()
                        .put("labels", counts.labels)
                        .put("configs", counts.configs)
                        .put("schedules", counts.schedules)
                        .put("folders", counts.folders)
                        .toString()
                )
            runCatching { context.startForegroundService(i) }
        }
    }
}