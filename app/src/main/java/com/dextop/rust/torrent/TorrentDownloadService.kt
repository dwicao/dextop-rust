package com.dextop.rust.torrent

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.dextop.rust.DextopApp
import com.dextop.rust.R
import com.dextop.rust.crash.CrashLogger
import com.dextop.rust.crash.WebDebugLogger
import com.dextop.rust.data.DownloadRangePlanner
import com.dextop.rust.media.FgsStartCoordinator
import com.dextop.rust.ui.BrowserActivity

/**
 * Foreground service keeping active torrent sessions alive while Dextop
 * is backgrounded (same specialUse pattern as the MCP service).
 */
class TorrentDownloadService : Service() {

    companion object {
        private const val CHANNEL_ID = "dextop_torrent_downloads"
        private const val NOTIF_ID = 4402
        private const val WAKE_LOCK_TIMEOUT_MS = 10 * 60 * 1000L

        internal val fgsCoordinator = FgsStartCoordinator()

        fun sync(context: Context, anyActive: Boolean) {
            val appCtx = context.applicationContext
            if (anyActive) {
                val intent = Intent(appCtx, TorrentDownloadService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    fgsCoordinator.markForegroundStartRequested()
                    runCatching { appCtx.startForegroundService(intent) }
                        .onFailure { err ->
                            fgsCoordinator.onForegroundStartDispatchFailed()
                            WebDebugLogger.log("TORRENT", "Foreground service start blocked: ${err.message}")
                        }
                } else {
                    runCatching { appCtx.startService(intent) }
                }
            } else {
                when (fgsCoordinator.requestStop()) {
                    FgsStartCoordinator.StopAction.DEFER_STOP -> Unit
                    FgsStartCoordinator.StopAction.STOP_NOW -> {
                        runCatching { appCtx.stopService(Intent(appCtx, TorrentDownloadService::class.java)) }
                    }
                    FgsStartCoordinator.StopAction.NONE -> Unit
                }
            }
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    /**
     * Hold the CPU and Wi-Fi radio awake for the lifetime of the
     * foreground service. Without these, the device sleeps as soon as
     * the screen turns off: session threads freeze mid-flight, peers
     * time us out and disconnect, and the download comes back to a
     * swarm of dead connections ("unstable" on screen-off downloads).
     * Released in [onDestroy], i.e. exactly when no session is active.
     */
    private fun acquirePowerLocks() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            wakeLock = runCatching {
                pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dextop:torrent-download")?.apply {
                    setReferenceCounted(false)
                }
            }.getOrNull()
        }
        runCatching { wakeLock?.acquire(WAKE_LOCK_TIMEOUT_MS) }
        if (wifiLock == null) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val wifiMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = runCatching {
                wm?.createWifiLock(wifiMode, "dextop:torrent-download")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }.getOrNull()
        }
    }

    private fun releasePowerLocks() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
        @Suppress("DEPRECATION")
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wifiLock = null
    }

    private val handler = Handler(Looper.getMainLooper())
    private val refreshRunnable = object : Runnable {
        override fun run() {
            val app = application as? DextopApp ?: return
            val active = app.torrentManager.torrents.value.filter { record ->
                record.stateLabel == TorrentState.DOWNLOADING.name ||
                    record.stateLabel == TorrentState.SEEDING.name ||
                    record.stateLabel == TorrentState.FETCHING_METADATA.name
            }
            if (active.isEmpty()) {
                stopSelf()
                return
            }
            // Renew bounded wake lock while active transfers continue.
            runCatching { wakeLock?.acquire(WAKE_LOCK_TIMEOUT_MS) }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            runCatching {
                nm?.notify(NOTIF_ID, buildNotification(app, active.first()))
            }
            handler.postDelayed(this, 3_000L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannel()
        val app = application as? DextopApp
        val active = app?.torrentManager?.torrents?.value?.firstOrNull { record ->
            record.stateLabel == TorrentState.DOWNLOADING.name ||
                record.stateLabel == TorrentState.SEEDING.name ||
                record.stateLabel == TorrentState.FETCHING_METADATA.name
        }
        val notification = if (app != null && active != null) {
            buildNotification(app, active)
        } else {
            NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_downloads)
                .setContentTitle("Torrent service")
                .setContentText("Finishing up…")
                .setSilent(true)
                .build()
        }
        val startedFg = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, notification)
            }
        }.onFailure { err ->
            fgsCoordinator.onForegroundStartFailed()
            CrashLogger.logNonFatal(applicationContext, "TorrentStartForeground", err)
        }.isSuccess
        if (!startedFg) {
            stopSelf()
            return START_NOT_STICKY
        }
        val deferredStop = fgsCoordinator.onForegroundStarted()
        if (deferredStop || active == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        acquirePowerLocks()
        handler.removeCallbacks(refreshRunnable)
        handler.postDelayed(refreshRunnable, 3_000L)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        fgsCoordinator.onDestroyed()
        handler.removeCallbacks(refreshRunnable)
        releasePowerLocks()
        super.onDestroy()
    }

    private fun buildNotification(app: DextopApp, record: TorrentRecord): android.app.Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, BrowserActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                )
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val percent = if (record.totalBytes > 0L) {
            ((record.downloadedBytes * 100L) / record.totalBytes).toInt().coerceIn(0, 100)
        } else {
            0
        }
        val speedText = DownloadRangePlanner.formatSpeed(record.downloadSpeedBytesPerSec)
        val title = when (record.stateLabel) {
            TorrentState.SEEDING.name -> "Seeding torrent"
            TorrentState.FETCHING_METADATA.name -> "Fetching torrent info"
            else -> "Downloading torrent"
        }
        val text = buildString {
            append(record.name)
            if (record.stateLabel != TorrentState.FETCHING_METADATA.name) {
                append(" • $percent%")
                if (speedText.isNotEmpty()) append(" • $speedText")
            }
            append(" • ${record.peerCount} peers")
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_desktop)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .build()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "Torrent Downloads",
                        NotificationManager.IMPORTANCE_LOW
                    )
                )
            }
        }
    }
}
