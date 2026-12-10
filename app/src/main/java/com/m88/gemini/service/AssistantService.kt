package com.m88.gemini.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
 * 화면을 꺼도 대화와 안경 버튼이 살아 있게 하는 포그라운드 서비스.
 *
 *  - 상단 알림(대화 중 표시 + 말 멈추기 / 촬영 / 종료 버튼)
 *  - PARTIAL_WAKE_LOCK 으로 화면이 꺼져도 CPU 가 잠들지 않게 유지
 *  - MediaSession 으로 안경(블루투스) 버튼 이벤트를 받아 AI 비서를 부른다
 *
 * v2.3.9: **대화를 켜지 않은 대기 상태에서도** 안경이 연결되어 있으면 이 서비스를 계속 돌린다.
 *  1) 화면이 꺼지거나 앱이 백그라운드로 가면 프로세스가 곧바로 백그라운드 상태가 되는데,
 *     안드로이드의 `WifiNetworkFactory` 는 **포그라운드 앱/서비스**에서 온
 *     `WifiNetworkSpecifier` 요청만 받아 준다. 그래서 서비스가 없으면 안경 Wi-Fi(AP) 접속이
 *     `onUnavailable` 로 **즉시(1초 이내)** 거절되고, 앱은 안경 AP 를 곧바로 꺼 버렸다.
 *  2) 서비스가 돌면 프로세스가 `PROCESS_STATE_FOREGROUND_SERVICE` 로 유지되어
 *     화면이 꺼진 상태에서도 사진 가져오기·FTP 다운로드가 된다.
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
        const val ACTION_REFRESH = "com.m88.gemini.action.REFRESH"

        /** 지금 이 서비스가 돌고 있는지 (ViewModel 이 중복 시작을 피할 때 쓴다) */
        fun isRunning(): Boolean = SessionBridge.serviceRunning

        fun start(context: Context) {
            val intent = Intent(context, AssistantService::class.java).setAction(ACTION_START)
            try {
                if (SessionBridge.serviceRunning) {
                    // 이미 포그라운드 서비스가 떠 있으면 알림만 갱신하면 된다.
                    // (백그라운드에서 startForegroundService 를 다시 부르면 Android 12+ 에서 막힌다)
                    context.startService(intent)
                } else {
                    ContextCompat.startForegroundService(context, intent)
                }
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
            // 대화가 시작/종료되면 포그라운드 서비스 타입(마이크)도 따라 바뀌어야 한다.
            if (desiredType(context) != currentType) {
                runCatching {
                    context.startService(
                        Intent(context, AssistantService::class.java).setAction(ACTION_REFRESH)
                    )
                }
            }
            runCatching {
                if (NotificationManagerCompat.from(context).areNotificationsEnabled()) {
                    NotificationManagerCompat.from(context)
                        .notify(NOTIF_ID, buildNotification(context, text))
                }
            }
        }

        private fun hasRecordPermission(context: Context): Boolean =
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED

        private fun hasBluetoothPermission(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        }

        /**
         * 지금 필요한 포그라운드 서비스 타입.
         *
         *  - `connectedDevice`: 안경(블루투스)과 이어져 화면이 꺼진 채로 동작한다 (대기 중 기본값)
         *  - `microphone`: 실제 대화 중이고 마이크 권한이 있을 때만 더한다
         *
         * Android 14+ 는 타입마다 권한을 확인하므로, 권한이 없으면 그 타입은 넣지 않는다.
         */
        private fun desiredType(context: Context): Int {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return 0
            var type = 0
            if (hasBluetoothPermission(context)) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            }
            if (SessionBridge.live && hasRecordPermission(context)) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            return type
        }

        /** 실제로 startForeground 에 넘긴 타입 (같은 타입이면 다시 부르지 않는다) */
        @Volatile
        private var currentType: Int = -1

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

            // 대화 중일 때만 '말 멈추기' 가 의미가 있다 (대기 중에는 사진 가져오기·종료만).
            if (SessionBridge.live) {
                builder.addAction(0, "🔇 멈추기", serviceIntent(context, ACTION_STOP_SPEAKING, 11))
            }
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
        currentType = -1
        releaseWakeLock()
        runCatching {
            mediaSession?.isActive = false
            mediaSession?.release()
        }
        mediaSession = null
        super.onDestroy()
    }

    /**
     * 포그라운드로 전환한다.
     *
     * Android 14+ 는 선언한 타입마다 권한을 확인하고, 하나라도 빠지면 예외를 던진다.
     * 대화 중(마이크 타입)에 마이크 권한이 없는 등의 경우에도 서비스가 통째로 죽지 않도록
     * 타입을 하나씩 줄여 가며 다시 시도한다.
     */
    private fun startInForeground() {
        val notification = buildNotification(this, SessionBridge.statusText)
        val desired = desiredType(this)
        val attempts = LinkedHashSet<Int>()
        attempts.add(desired)
        if (desired and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE != 0) {
            attempts.add(desired and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE.inv())
        }
        attempts.add(0)

        for (type in attempts) {
            val started = try {
                ServiceCompat.startForeground(this, NOTIF_ID, notification, type)
                true
            } catch (e: Exception) {
                Log.w(TAG, "포그라운드 전환 실패 (type=$type): ${e.message}")
                false
            }
            if (started) {
                currentType = type
                return
            }
        }
        // 어떤 타입으로도 안 되면 알림 없이 계속 도는 상태가 되므로 정리한다.
        Log.w(TAG, "포그라운드 전환을 모두 실패해 서비스를 정리합니다.")
        stopSelf()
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
                "M88 대화·안경 버튼 대기",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "화면을 꺼도 안경 대화와 사진 설명이 계속되도록 실행 중임을 표시합니다."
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
