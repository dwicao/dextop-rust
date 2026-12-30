package com.dextop.rust.mcp

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import com.dextop.rust.DextopApp
import com.dextop.rust.R
import com.dextop.rust.crash.CrashLogger
import com.dextop.rust.crash.WebDebugLogger
import com.dextop.rust.media.FgsStartCoordinator
import com.dextop.rust.ui.BrowserActivity

/**
 * Optional foreground service keeping the Dextop loopback MCP HTTP server active
 * when Dextop is minimized behind Antigravity Go on a phone screen.
 */
class DextopMcpService : Service() {

    companion object {
        private const val CHANNEL_ID = "dextop_mcp_server"
        private const val NOTIF_ID = 4401

        internal val fgsCoordinator = FgsStartCoordinator()

        fun syncServiceState(context: Context, state: McpServerState) {
            val appCtx = context.applicationContext
            if (state.enabled && state.keepAliveBackground) {
                val intent = Intent(appCtx, DextopMcpService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    fgsCoordinator.markForegroundStartRequested()
                    runCatching { appCtx.startForegroundService(intent) }
                        .onFailure { err ->
                            fgsCoordinator.onForegroundStartDispatchFailed()
                            WebDebugLogger.log("MCP", "Foreground service start blocked: ${err.message}")
                        }
                } else {
                    runCatching { appCtx.startService(intent) }
                }
            } else {
                when (fgsCoordinator.requestStop()) {
                    FgsStartCoordinator.StopAction.DEFER_STOP -> Unit
                    FgsStartCoordinator.StopAction.STOP_NOW -> {
                        runCatching { appCtx.stopService(Intent(appCtx, DextopMcpService::class.java)) }
                    }
                    FgsStartCoordinator.StopAction.NONE -> Unit
                }
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannel()
        val app = application as DextopApp
        val state = app.mcpServer.state.value
        val shouldRun = state.enabled && state.keepAliveBackground
        val startedFg = runCatching {
            val initialNotif = buildNotification(port = if (state.running && state.port in 1..65535) state.port else null, starting = shouldRun)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIF_ID, initialNotif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, initialNotif)
            }
        }.onFailure { err ->
            fgsCoordinator.onForegroundStartFailed()
            CrashLogger.logNonFatal(applicationContext, "DextopMcpStartForeground", err)
            WebDebugLogger.log("MCP", "startForeground failed: ${err.message}")
        }.isSuccess
        if (!startedFg) {
            stopSelf()
            return START_NOT_STICKY
        }
        val deferredStop = fgsCoordinator.onForegroundStarted()
        if (deferredStop || !shouldRun) {
            stopSelf()
            return START_NOT_STICKY
        }
        Thread({
            val port = app.mcpServer.startIfEnabled()?.takeIf { it in 1..65535 }
            mainHandler.post {
                if (port == null) {
                    stopSelf()
                } else {
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    runCatching { nm?.notify(NOTIF_ID, buildNotification(port = port, starting = false)) }
                }
            }
        }, "DextopMcpStart").apply { isDaemon = true }.start()
        return START_STICKY
    }

    override fun onDestroy() {
        fgsCoordinator.onDestroyed()
        super.onDestroy()
    }

    private fun buildNotification(port: Int?, starting: Boolean): android.app.Notification {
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

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_desktop)
            .setContentTitle(
                when {
                    port != null -> "Dextop MCP Server active"
                    starting -> "Dextop MCP Server starting"
                    else -> "Dextop MCP Server"
                }
            )
            .setContentText(
                when {
                    port != null -> "Listening on 127.0.0.1:$port/mcp for Antigravity Go"
                    starting -> "Starting loopback listener…"
                    else -> "Stopping…"
                }
            )
            .setOngoing(port != null || starting)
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
                        "Antigravity MCP Server",
                        NotificationManager.IMPORTANCE_LOW
                    )
                )
            }
        }
    }
}
