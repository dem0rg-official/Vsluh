package com.vsluh.app.tts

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
import android.graphics.Bitmap
import android.graphics.Canvas
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.media.app.NotificationCompat.MediaStyle
import com.vsluh.app.MainActivity
import com.vsluh.app.R
import com.vsluh.app.VsluhApplication
import kotlinx.coroutines.*

/**
 * Foreground Media Playback Service enabling screen-off listening and full Lock Screen /
 * Notification Shade media controls with a real draggable timeline seekbar.
 */
class VsluhPlaybackService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var mediaSession: MediaSessionCompat
    private lateinit var notificationManager: NotificationManager
    private var artworkBitmap: Bitmap? = null
    private var observerJob: Job? = null
    private var isInForeground = false
    private var noisyReceiverRegistered = false

    private var lastTitle = ""
    private var lastAuthor = ""
    private var lastDurationMs = -1
    private var lastPlaybackState: PlaybackState? = null
    private var lastMediaSessionUpdateMs = 0L

    private val ttsController: TtsController
        get() = VsluhApplication.instance.ttsController

    private val becomingNoisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                ttsController.pause()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureNotificationChannel()
        artworkBitmap = renderAppArtwork()

        mediaSession = MediaSessionCompat(this, "VsluhMediaSession").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() {
                    ttsController.resumeCurrent()
                }

                override fun onPause() {
                    ttsController.pause()
                }

                override fun onStop() {
                    ttsController.stop(resetIndex = false)
                }

                override fun onSeekTo(pos: Long) {
                    ttsController.seekToMs(pos.toInt())
                    pushSessionState(ttsController.state.value, force = true)
                }

                override fun onSkipToNext() {
                    ttsController.stepNextCurrent()
                    pushSessionState(ttsController.state.value, force = true)
                }

                override fun onSkipToPrevious() {
                    ttsController.stepPreviousCurrent()
                    pushSessionState(ttsController.state.value, force = true)
                }

                override fun onRewind() {
                    ttsController.seekByDeltaMs(-5000)
                    pushSessionState(ttsController.state.value, force = true)
                }

                override fun onFastForward() {
                    ttsController.seekByDeltaMs(5000)
                    pushSessionState(ttsController.state.value, force = true)
                }
            })
            isActive = true
        }

        registerBecomingNoisy()
        startObservingState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PLAY_PAUSE -> ttsController.togglePlayPause()
            ACTION_PREV -> ttsController.stepPreviousCurrent()
            ACTION_NEXT -> ttsController.stepNextCurrent()
            ACTION_STOP -> {
                ttsController.stop(resetIndex = false)
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                val st = ttsController.state.value
                pushSessionState(st, force = true)
                val notif = buildNotification(st)
                promoteToForeground(notif)
            }
        }
        return START_NOT_STICKY
    }

    private fun startObservingState() {
        observerJob?.cancel()
        observerJob = serviceScope.launch {
            ttsController.state.collect { st ->
                val stateChanged = st.playbackState != lastPlaybackState
                val metaChanged = st.activeDocumentTitle != lastTitle ||
                    st.activeDocumentAuthor != lastAuthor ||
                    st.durationMs != lastDurationMs

                if (st.playbackState == PlaybackState.IDLE) {
                    lastPlaybackState = PlaybackState.IDLE
                    stopForegroundCompat(removeNotification = true)
                    stopSelf()
                    return@collect
                }

                if (metaChanged) {
                    pushMetadata(st)
                }

                val now = System.currentTimeMillis()
                if (stateChanged || metaChanged || now - lastMediaSessionUpdateMs >= 800L) {
                    pushSessionState(st, force = true)
                }

                if (stateChanged || metaChanged) {
                    lastPlaybackState = st.playbackState
                    val notif = buildNotification(st)
                    val activeAudio = st.playbackState == PlaybackState.SPEAKING ||
                        st.playbackState == PlaybackState.PAUSED_BETWEEN_LINES ||
                        st.playbackState == PlaybackState.COUNTDOWN ||
                        st.playbackState == PlaybackState.PREPARING_TRACK
                    if (activeAudio) {
                        promoteToForeground(notif)
                    } else {
                        // Paused / waiting step: keep notification on lock screen so user can resume or seek,
                        // while detaching foreground priority cleanly.
                        stopForegroundCompat(removeNotification = false)
                        runCatching { notificationManager.notify(NOTIFICATION_ID, notif) }
                    }
                }
            }
        }
    }

    private fun pushMetadata(st: TtsUiState) {
        lastTitle = st.activeDocumentTitle
        lastAuthor = st.activeDocumentAuthor
        lastDurationMs = st.durationMs

        val builder = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, st.activeDocumentTitle.ifBlank { "Вслух" })
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, st.activeDocumentAuthor.ifBlank { "Вслух · Суфлёр" })
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, st.durationMs.toLong().coerceAtLeast(0L))
        artworkBitmap?.let {
            builder.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, it)
        }
        mediaSession.setMetadata(builder.build())
    }

    private fun pushSessionState(st: TtsUiState, force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - lastMediaSessionUpdateMs < 500L) return
        lastMediaSessionUpdateMs = now

        val pbState = when (st.playbackState) {
            PlaybackState.SPEAKING,
            PlaybackState.PAUSED_BETWEEN_LINES -> PlaybackStateCompat.STATE_PLAYING
            PlaybackState.PREPARING_TRACK,
            PlaybackState.COUNTDOWN -> PlaybackStateCompat.STATE_BUFFERING
            PlaybackState.PAUSED,
            PlaybackState.WAITING_MANUAL_STEP -> PlaybackStateCompat.STATE_PAUSED
            PlaybackState.IDLE -> PlaybackStateCompat.STATE_STOPPED
        }
        val speed = if (pbState == PlaybackStateCompat.STATE_PLAYING) 1.0f else 0.0f
        val actions = PlaybackStateCompat.ACTION_PLAY or
            PlaybackStateCompat.ACTION_PAUSE or
            PlaybackStateCompat.ACTION_PLAY_PAUSE or
            PlaybackStateCompat.ACTION_STOP or
            PlaybackStateCompat.ACTION_SEEK_TO or
            PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
            PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
            PlaybackStateCompat.ACTION_REWIND or
            PlaybackStateCompat.ACTION_FAST_FORWARD

        val stateCompat = PlaybackStateCompat.Builder()
            .setActions(actions)
            .setState(pbState, st.positionMs.toLong().coerceAtLeast(0L), speed)
            .build()
        mediaSession.setPlaybackState(stateCompat)
    }

    private fun buildNotification(st: TtsUiState): Notification {
        val isPlaying = st.playbackState == PlaybackState.SPEAKING ||
            st.playbackState == PlaybackState.PAUSED_BETWEEN_LINES ||
            st.playbackState == PlaybackState.COUNTDOWN

        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_DOCUMENT_ID, st.activeDocumentId)
        }
        val contentPending = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val prevPending = servicePendingIntent(ACTION_PREV, 1)
        val playPausePending = servicePendingIntent(ACTION_PLAY_PAUSE, 2)
        val nextPending = servicePendingIntent(ACTION_NEXT, 3)
        val stopPending = servicePendingIntent(ACTION_STOP, 4)

        val playPauseIcon = if (isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        val playPauseLabel = if (isPlaying) "Пауза" else "Играть"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setLargeIcon(artworkBitmap)
            .setContentTitle(st.activeDocumentTitle.ifBlank { "Вслух" })
            .setContentText(st.activeDocumentAuthor.ifBlank { "Офлайн суфлёр" })
            .setContentIntent(contentPending)
            .setDeleteIntent(stopPending)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(isPlaying)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .addAction(android.R.drawable.ic_media_previous, "Назад", prevPending)
            .addAction(playPauseIcon, playPauseLabel, playPausePending)
            .addAction(android.R.drawable.ic_media_next, "Вперёд", nextPending)
            .setStyle(
                MediaStyle()
                    .setMediaSession(mediaSession.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .build()
    }

    private fun servicePendingIntent(action: String, reqCode: Int): PendingIntent {
        val intent = Intent(this, VsluhPlaybackService::class.java).setAction(action)
        return PendingIntent.getService(
            this,
            reqCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun promoteToForeground(notification: Notification) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            isInForeground = true
        }
    }

    private fun stopForegroundCompat(removeNotification: Boolean) {
        if (!isInForeground) {
            if (removeNotification) notificationManager.cancel(NOTIFICATION_ID)
            return
        }
        val flag = if (removeNotification) STOP_FOREGROUND_REMOVE else STOP_FOREGROUND_DETACH
        stopForeground(flag)
        isInForeground = false
    }

    private fun ensureNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Воспроизведение текста",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Управление озвучкой и перемотка трека с экрана блокировки"
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun renderAppArtwork(): Bitmap? {
        return runCatching {
            val drawable = ContextCompat.getDrawable(this, R.mipmap.ic_launcher) ?: return null
            val size = 256
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            drawable.setBounds(0, 0, size, size)
            drawable.draw(canvas)
            bmp
        }.getOrNull()
    }

    private fun registerBecomingNoisy() {
        if (noisyReceiverRegistered) return
        val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        ContextCompat.registerReceiver(
            this,
            becomingNoisyReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        noisyReceiverRegistered = true
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        observerJob?.cancel()
        if (noisyReceiverRegistered) {
            runCatching { unregisterReceiver(becomingNoisyReceiver) }
            noisyReceiverRegistered = false
        }
        mediaSession.isActive = false
        mediaSession.release()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_ID = "vsluh_playback_channel"
        const val NOTIFICATION_ID = 1001
        const val EXTRA_OPEN_DOCUMENT_ID = "extra_open_document_id"

        private const val ACTION_PLAY_PAUSE = "com.vsluh.app.action.PLAY_PAUSE"
        private const val ACTION_PREV = "com.vsluh.app.action.PREV"
        private const val ACTION_NEXT = "com.vsluh.app.action.NEXT"
        private const val ACTION_STOP = "com.vsluh.app.action.STOP"

        fun start(context: Context) {
            val intent = Intent(context, VsluhPlaybackService::class.java)
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, VsluhPlaybackService::class.java).setAction(ACTION_STOP)
            runCatching { context.stopService(intent) }
        }
    }
}
