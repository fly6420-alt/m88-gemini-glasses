package com.m88.gemini.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.m88.gemini.MainActivity
import com.m88.gemini.R

/**
 * 화면을 꺼도 대화가 이어지게 하는 포그라운드 서비스.
 *
 *  - 상단 알림(대화 중 표시 + 말 멈추기 / 촬영 / 종료 버튼)
 *  - PARTIAL_WAKE_LOCK 으로 화면이 꺼져도 CPU 가 잠들지 않게 유지
 *  - MediaSession 으로 안경(블루투스) 버튼 이벤트를 받아 AI 비서를 부른다
 *
 * 실제 대화 엔진은 ViewModel 에 있고, 이 서비스는 [SessionBridge] 로 동작만 전달한다.
 */
class AssistantService : Service() {

    companion object {
        private const val TAG = "AssistantService"
        const val CHANNEL_ID = "m88_assistant"
        private const val NOTIF_ID = 4201

        const val ACTION_START = "com.m88.gemini.action.START"
        const val ACTION_STOP = "com.m88.gemini.action.STOP"
        const val ACTION_TOGGLE = "com.m88.gemini.action.TOGGLE"
        const val ACTION_CAPTURE = "com.m88.gemini.action.CAPTURE"
        const val ACTION_STOP_SPEAKING = "com.m88.gemini.action.STOP_SPEAKING"

        fun start(context: Context) {
            val intent = Intent(context, AssistantService::class.java).setAction(ACTION_START)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                Log.w(TAG, "포그라운드 서비스를 시작하지 못했습니다.", e)
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, AssistantService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "서비스 종료 실패", e)
            }
            SessionBridge.serviceRunning = false
            SessionBridge.live = false
        }

        /** 알림의 한 줄 문구를 갱신한다. 서비스가 없으면 조용히 넘어간다. */
        fun updateStatus(context: Context, text: String) {
            SessionBridge.statusText = text
            if (!SessionBridge.serviceRunning) return
            runCatching {
                if (NotificationManagerCompat.from(context).areNotificationsEnabled()) {
                    NotificationManagerCompat.from(context)
                        .notify(NOTIF_ID, buildNotification(context, text))
                }
            }
        }

        private fun buildNotification(context: Context, text: String): Notification {
            val open = PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle("M88 제미나이")
                .setContentText(text)
                .setContentIntent(open)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setPriority(NotificationCompat.PRIORITY_LOW)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                builder.setForegroundServiceBehavior(
                    NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE
                )
            }

            builder.addAction(0, "🔇 멈추기", serviceIntent(context, ACTION_STOP_SPEAKING, 11))
            builder.addAction(0, "📸 촬영", serviceIntent(context, ACTION_CAPTURE, 12))
            builder.addAction(0, "⏹ 종료", serviceIntent(context, ACTION_STOP, 13))
            return builder.build()
        }

        private fun serviceIntent(context: Context, action: String, requestCode: Int): PendingIntent {
            val intent = Intent(context, AssistantService::class.java).setAction(action)
            return PendingIntent.getService(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var mediaSession: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        SessionBridge.serviceRunning = true
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                SessionBridge.actions?.onStopRequested()
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_TOGGLE -> SessionBridge.actions?.onToggleTalk()
            ACTION_CAPTURE -> SessionBridge.actions?.onCapture()
            ACTION_STOP_SPEAKING -> SessionBridge.actions?.onStopSpeaking()
            else -> Unit
        }

        startInForeground()
        acquireWakeLock()
        setupMediaSession()
        // 서비스(대화 중)에도 안경 버튼 가로채기를 같이 켜 둔다 — 안경이 연결된 것만으로 켜지지 않은 경우 대비.
        MediaButtonGuard.start(this)
        updateNotification()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        // 앱을 최근 목록에서 지우면 대화 엔진(ViewModel)도 함께 사라지므로 서비스도 정리한다.
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        SessionBridge.serviceRunning = false
        SessionBridge.live = false
        releaseWakeLock()
        runCatching {
            mediaSession?.isActive = false
            mediaSession?.release()
        }
        mediaSession = null
        super.onDestroy()
    }

    private fun startInForeground() {
        val notification = buildNotification(this, SessionBridge.statusText)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            0
        }
        try {
            ServiceCompat.startForeground(this, NOTIF_ID, notification, type)
        } catch (e: Exception) {
            // 마이크 권한이 없다거나 시스템이 거부한 경우 — 알림 없이 계속 돌면 ANR 이 나므로 정리한다.
            Log.w(TAG, "포그라운드 전환 실패", e)
            stopSelf()
        }
    }

    private fun updateNotification() {
        val text = SessionBridge.statusText
        runCatching {
            if (NotificationManagerCompat.from(this).areNotificationsEnabled()) {
                NotificationManagerCompat.from(this).notify(NOTIF_ID, buildNotification(this, text))
            }
        }
    }

    private fun createChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "M88 대화 실행 중",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "화면을 꺼도 안경 대화가 계속되도록 실행 중임을 표시합니다."
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock != null) return
        val power = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "m88:assistant")
        lock.setReferenceCounted(false)
        runCatching { lock.acquire() }
        wakeLock = lock
    }

    private fun releaseWakeLock() {
        val lock = wakeLock ?: return
        wakeLock = null
        runCatching { if (lock.isHeld) lock.release() }
    }

    /**
     * 대화 중에는 이 서비스의 세션이 안경 버튼을 받는다.
     * (대화를 켜지 않은 때는 [MediaButtonGuard] 가 같은 일을 한다 — v2.3.7)
     */
    private fun setupMediaSession() {
        if (mediaSession != null) return
        val session = MediaSession(this, "M88Gemini")
        session.setFlags(
            MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or
                MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS
        )
        session.setCallback(object : MediaSession.Callback() {
            override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                val event = IntentCompat.getParcelableExtra(
                    mediaButtonIntent,
                    Intent.EXTRA_KEY_EVENT,
                    KeyEvent::class.java
                ) ?: return false
                if (event.action != KeyEvent.ACTION_DOWN) return true
                when (event.keyCode) {
                    KeyEvent.KEYCODE_HEADSETHOOK,
                    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                    KeyEvent.KEYCODE_MEDIA_PLAY,
                    KeyEvent.KEYCODE_MEDIA_NEXT,
                    KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                        MediaButtonDispatcher.onPress()
                        return true
                    }

                    KeyEvent.KEYCODE_CALL -> {
                        SessionBridge.actions?.onToggleTalk()
                        return true
                    }
                }
                return super.onMediaButtonEvent(mediaButtonIntent)
            }
        })
        session.setSessionActivity(
            PendingIntent.getActivity(
                this,
                1,
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        )
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or
                        PlaybackState.ACTION_PLAY_PAUSE or
                        PlaybackState.ACTION_STOP
                )
                .setState(
                    PlaybackState.STATE_PLAYING,
                    PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                    1f
                )
                .build()
        )
        session.isActive = true
        mediaSession = session
    }
}
