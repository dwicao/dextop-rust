package com.dextop.rust.mcp

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.dextop.rust.DextopApp
import com.dextop.rust.R
import com.dextop.rust.ui.BrowserActivity

/**
 * Optional foreground service keeping the Dextop loopback MCP HTTP server active
 * when Dextop is minimized behind Antigravity Go on a phone screen.
 */
class DextopMcpService : Service() {

    companion object {
        private const val CHANNEL_ID = "dextop_mcp_server"
        private const val NOTIF_ID = 4401

        fun syncServiceState(context: Context, state: McpServerState) {
            val appCtx = context.applicationContext
            if (state.enabled && state.keepAliveBackground) {
                val intent = Intent(appCtx, DextopMcpService::class.java)
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        appCtx.startForegroundService(intent)
                    } else {
                        appCtx.startService(intent)
                    }
                }
            } else {
                runCatching { appCtx.stopService(Intent(appCtx, DextopMcpService::class.java)) }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannel()
        val app = application as DextopApp
        val state = app.mcpServer.state.value
        val port = if (state.enabled && state.keepAliveBackground) {
            app.mcpServer.startIfEnabled()?.takeIf { it in 1..65535 }
        } else {
            null
        }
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

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_desktop)
            .setContentTitle(if (port != null) "Dextop MCP Server active" else "Dextop MCP Server")
            .setContentText(
                if (port != null) "Listening on 127.0.0.1:$port/mcp for Antigravity Go"
                else "Stopping…"
            )
            .setOngoing(port != null)
            .setContentIntent(openIntent)
            .build()

        val startedFg = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, notification)
            }
        }.isSuccess
        if (!startedFg || port == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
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
