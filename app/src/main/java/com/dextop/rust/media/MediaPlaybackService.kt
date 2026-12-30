package com.dextop.rust.media

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.media.app.NotificationCompat.MediaStyle
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.PlaybackStateCompat
import com.dextop.rust.crash.CrashLogger
import com.dextop.rust.crash.WebDebugLogger
import com.dextop.rust.ui.BrowserActivity
import org.mozilla.geckoview.MediaSession

/**
 * Foreground media-playback service bridging GeckoView's MediaSession
 * to Android's MediaSessionCompat + media notification. Keeps web
 * audio playing in the background (Home/lock screen) with working
 * transport controls. Transport target is injected by BrowserActivity
 * (the per-window TabManager owner).
 */
class MediaPlaybackService : Service() {

    interface MediaTransport {
        fun play()
        fun pause()
        fun stop()
        fun isPlaying(): Boolean
        fun notifyAudioFocusChange(change: Int)
    }

    companion object {
        const val ACTION_SYNC = "com.dextop.rust.media.SYNC"
        const val ACTION_PLAY = "com.dextop.rust.media.PLAY"
        const val ACTION_PAUSE = "com.dextop.rust.media.PAUSE"
        const val ACTION_TOGGLE = "com.dextop.rust.media.TOGGLE"
        const val ACTION_STOP = "com.dextop.rust.media.STOP"
        const val EXTRA_TITLE = "title"
        const val EXTRA_PLAYING = "playing"

        private const val NOTIFICATION_ID = 4211
        private const val CHANNEL_ID = "media_playback"

        @Volatile
        var transport: MediaTransport? = null

        @Volatile
        var onExternalPauseRequested: (() -> Unit)? = null

        internal val fgsCoordinator = FgsStartCoordinator()

        fun requestStart(
            context: Context,
            action: String = ACTION_SYNC,
            title: String = "",
            playing: Boolean = true,
            allowColdStart: Boolean = true
        ) {
            if (!allowColdStart && !fgsCoordinator.isRunning()) return
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, MediaPlaybackService::class.java).setAction(action).apply {
                if (action == ACTION_SYNC) {
                    putExtra(EXTRA_TITLE, title)
                    putExtra(EXTRA_PLAYING, playing)
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                fgsCoordinator.markForegroundStartRequested()
                runCatching { appCtx.startForegroundService(intent) }
                    .onFailure { err ->
                        fgsCoordinator.onForegroundStartDispatchFailed()
                        CrashLogger.logNonFatal(appCtx, "MediaPlaybackFgsStart", err)
                    }
            } else {
                runCatching { appCtx.startService(intent) }
            }
        }

        fun requestStop(context: Context) {
            when (fgsCoordinator.requestStop()) {
                FgsStartCoordinator.StopAction.DEFER_STOP -> {
                    WebDebugLogger.log("MEDIA_DEBUG", "sync: deferring stop until startForeground completes", force = true)
                }
                FgsStartCoordinator.StopAction.STOP_NOW -> {
                    val appCtx = context.applicationContext
                    runCatching { appCtx.stopService(Intent(appCtx, MediaPlaybackService::class.java)) }
                }
                FgsStartCoordinator.StopAction.NONE -> Unit
            }
        }
    }

    private var mediaSession: MediaSessionCompat? = null
    private var audioManager: AudioManager? = null
    private val focusRequest: AudioFocusRequest by lazy {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAcceptsDelayedFocusGain(true)
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener { change -> onAudioFocusChange(change) }
            .build()
    }
    @Volatile private var hasAudioFocus = false
    @Volatile private var focusRequested = false
    @Volatile private var pausedForFocusLoss = false
    private var currentTitle = ""
    @Volatile private var currentPlaying = false
    @Volatile private var isForegroundStarted = false
    private var noisyReceiverRegistered = false

    private val becomingNoisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && currentPlaying) {
                WebDebugLogger.log("MEDIA_DEBUG", "audio becoming noisy -> pausing", force = true)
                pausedForFocusLoss = false
                onExternalPauseRequested?.invoke()
                transport?.pause()
                currentPlaying = false
                updatePlaybackState()
                refreshNotification()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        WebDebugLogger.log("MEDIA_DEBUG", "playback service created", force = true)
        createNotificationChannel()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        runCatching {
            ContextCompat.registerReceiver(
                this,
                becomingNoisyReceiver,
                IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            noisyReceiverRegistered = true
        }
        val session = MediaSessionCompat(this, "DextopMediaPlayback").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() {
                    requestAudioFocus()
                    transport?.play()
                    currentPlaying = true
                    pausedForFocusLoss = false
                    updatePlaybackState()
                    refreshNotification()
                }

                override fun onPause() {
                    onExternalPauseRequested?.invoke()
                    transport?.pause()
                    currentPlaying = false
                    updatePlaybackState()
                    refreshNotification()
                }

                override fun onStop() {
                    transport?.stop()
                    shutdown()
                }
            })
            isActive = true
        }
        mediaSession = session
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        WebDebugLogger.log(
            "MEDIA_DEBUG",
            "service action=${intent?.action} playing=$currentPlaying title=$currentTitle",
            force = true,
        )
        // Satisfy Android 12+ startForegroundService() contract immediately before any
        // audio-focus or transport callbacks can delay or throw.
        if (!isForegroundStarted) {
            updatePlaybackState()
            if (!startForegroundWithNotification()) {
                fgsCoordinator.onForegroundStartFailed()
                stopSelf()
                return START_NOT_STICKY
            }
            if (fgsCoordinator.onForegroundStarted() || intent?.action == ACTION_STOP) {
                if (intent?.action == ACTION_STOP) transport?.stop()
                shutdown()
                return START_NOT_STICKY
            }
        }

        when (intent?.action) {
            ACTION_STOP -> {
                transport?.stop()
                shutdown()
                return START_NOT_STICKY
            }
            ACTION_PLAY -> {
                requestAudioFocus()
                transport?.play()
                currentPlaying = true
                pausedForFocusLoss = false
            }
            ACTION_PAUSE -> {
                onExternalPauseRequested?.invoke()
                transport?.pause()
                currentPlaying = false
            }
            ACTION_TOGGLE -> {
                if (transport?.isPlaying() == true) {
                    onExternalPauseRequested?.invoke()
                    transport?.pause()
                    currentPlaying = false
                } else {
                    requestAudioFocus()
                    transport?.play()
                    currentPlaying = true
                    pausedForFocusLoss = false
                }
            }
            else -> { // ACTION_SYNC / null
                intent?.getStringExtra(EXTRA_TITLE)
                    ?.takeIf { it.isNotBlank() }
                    ?.let { currentTitle = it }
                val nextPlaying = intent?.getBooleanExtra(EXTRA_PLAYING, false) ?: false
                currentPlaying = nextPlaying
                if (nextPlaying) {
                    pausedForFocusLoss = false
                    if (!hasAudioFocus) {
                        requestAudioFocus()
                    }
                }
            }
        }
        updatePlaybackState()
        if (currentPlaying || !isForegroundStarted) {
            if (!startForegroundWithNotification()) {
                fgsCoordinator.onForegroundStartFailed()
                stopSelf()
            } else {
                fgsCoordinator.onForegroundStarted()
            }
        } else {
            refreshNotification()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (noisyReceiverRegistered) {
            runCatching { unregisterReceiver(becomingNoisyReceiver) }
            noisyReceiverRegistered = false
        }
        mediaSession?.apply {
            isActive = false
            setCallback(null)
            release()
        }
        mediaSession = null
        isForegroundStarted = false
        fgsCoordinator.onDestroyed()
        abandonAudioFocus()
        audioManager = null
        super.onDestroy()
    }

    private fun shutdown() {
        WebDebugLogger.log("MEDIA_DEBUG", "playback service shutdown", force = true)
        currentPlaying = false
        pausedForFocusLoss = false
        abandonAudioFocus()
        if (isForegroundStarted) {
            isForegroundStarted = false
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        }
        stopSelf()
    }

    private fun updatePlaybackState() {
        val state = if (currentPlaying) {
            PlaybackStateCompat.STATE_PLAYING
        } else {
            PlaybackStateCompat.STATE_PAUSED
        }
        val speed = if (currentPlaying) 1f else 0f
        mediaSession?.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(
                    PlaybackStateCompat.ACTION_PLAY or
                        PlaybackStateCompat.ACTION_PAUSE or
                        PlaybackStateCompat.ACTION_PLAY_PAUSE or
                        PlaybackStateCompat.ACTION_STOP
                )
                .setState(state, PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN, speed)
                .build()
        )
        mediaSession?.setMetadata(
            MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, currentTitle)
                .build()
        )
    }

    private fun buildNotification(): Notification {
        val playPauseAction = if (currentPlaying) {
            NotificationCompat.Action(
                android.R.drawable.ic_media_pause,
                "Pause",
                mediaPendingIntent(ACTION_PAUSE),
            )
        } else {
            NotificationCompat.Action(
                android.R.drawable.ic_media_play,
                "Play",
                mediaPendingIntent(ACTION_PLAY),
            )
        }
        val stopAction = NotificationCompat.Action(
            android.R.drawable.ic_menu_close_clear_cancel,
            "Stop",
            mediaPendingIntent(ACTION_STOP),
        )
        val contentIntent = PendingIntent.getActivity(
            this,
            NOTIFICATION_ID,
            Intent(this, BrowserActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(currentTitle.ifBlank { "Media playback" })
            .setContentText("Dextop Rust")
            .setContentIntent(contentIntent)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setShowWhen(false)
            .addAction(playPauseAction)
            .addAction(stopAction)
            .setStyle(
                MediaStyle()
                    .setMediaSession(mediaSession?.sessionToken)
                    .setShowActionsInCompactView(0, 1)
            )
            .setOngoing(currentPlaying)
            .build()
    }

    private fun mediaPendingIntent(action: String): PendingIntent {
        val intent = Intent(this, MediaPlaybackService::class.java).setAction(action)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && action == ACTION_PLAY) {
            PendingIntent.getForegroundService(this, action.hashCode(), intent, flags)
        } else {
            PendingIntent.getService(this, action.hashCode(), intent, flags)
        }
    }

    private fun startForegroundWithNotification(): Boolean {
        val notification = buildNotification()
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            isForegroundStarted = true
            true
        }.getOrElse { err ->
            CrashLogger.logNonFatal(applicationContext, "MediaPlaybackStartForeground", err)
            WebDebugLogger.log("MEDIA_DEBUG", "startForeground failed: ${err.message}", force = true)
            false
        }
    }

    private fun refreshNotification() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        manager?.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            if (manager?.getNotificationChannel(CHANNEL_ID) == null) {
                manager?.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "Media playback",
                        NotificationManager.IMPORTANCE_LOW,
                    )
                )
            }
        }
    }

    private fun requestAudioFocus() {
        val manager = audioManager ?: return
        if (hasAudioFocus) return
        val result = manager.requestAudioFocus(focusRequest)
        WebDebugLogger.log("MEDIA_DEBUG", "audio focus request result=$result", force = true)
        if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            hasAudioFocus = true
            focusRequested = true
            // Clear any prior W3C Audio Session interrupt without ever sending
            // PERMANENT_LOSS (which leaves GeckoView stuck auto-pausing).
            transport?.notifyAudioFocusChange(MediaSession.SYSTEM_AUDIO_FOCUS_GAIN)
        } else if (result == AudioManager.AUDIOFOCUS_REQUEST_DELAYED) {
            focusRequested = true
        }
    }

    private fun abandonAudioFocus() {
        val manager = audioManager ?: return
        if (hasAudioFocus || focusRequested) {
            runCatching { manager.abandonAudioFocusRequest(focusRequest) }
            hasAudioFocus = false
            focusRequested = false
        }
    }

    private fun onAudioFocusChange(change: Int) {
        WebDebugLogger.log(
            "MEDIA_DEBUG",
            "audio focus change=$change playing=$currentPlaying hasFocus=$hasAudioFocus",
            force = true,
        )
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                hasAudioFocus = false
                if (currentPlaying) {
                    pausedForFocusLoss = true
                    onExternalPauseRequested?.invoke()
                    transport?.pause()
                    currentPlaying = false
                    updatePlaybackState()
                    refreshNotification()
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                // Keep playing while the OS ducks volume briefly.
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                hasAudioFocus = false
                pausedForFocusLoss = false
                if (currentPlaying) {
                    onExternalPauseRequested?.invoke()
                    transport?.pause()
                    currentPlaying = false
                    updatePlaybackState()
                    refreshNotification()
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasAudioFocus = true
                transport?.notifyAudioFocusChange(MediaSession.SYSTEM_AUDIO_FOCUS_GAIN)
                if (pausedForFocusLoss) {
                    pausedForFocusLoss = false
                    transport?.play()
                    currentPlaying = true
                    updatePlaybackState()
                    refreshNotification()
                }
            }
        }
    }
}
