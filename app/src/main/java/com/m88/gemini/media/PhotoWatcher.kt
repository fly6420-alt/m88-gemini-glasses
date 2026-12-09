package com.m88.gemini.media

import android.content.ContentUris
import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log

/**
 * 갤러리(MediaStore)에 새 사진이 추가되는지 지켜본다.
 *
 * M88 안경으로 찍은 사진은 Wheat AI 앱이 휴대폰 갤러리(DCIM)로 동기화하므로,
 * 이 감시자만 있으면 "안경으로 찍은 사진"을 별도 SDK 없이 자동으로 잡아낼 수 있다.
 *
 * 주의: Android 13+ 는 READ_MEDIA_IMAGES, Android 12 이하는 READ_EXTERNAL_STORAGE
 * 권한이 있어야 다른 앱(카메라/Wheat AI)이 저장한 사진을 읽을 수 있다.
 */
class PhotoWatcher(
    private val context: Context,
    private val onNewPhoto: (Uri) -> Unit
) {

    companion object {
        private const val TAG = "PhotoWatcher"
        private const val DEBOUNCE_MS = 1_200L
        private const val SETTLE_MS = 900L
        private const val MAX_AGE_SECONDS = 600L
    }

    private val handler = Handler(Looper.getMainLooper())
    private var observer: ContentObserver? = null
    private var lastSeenId = 0L
    private val checkRunnable = Runnable { checkLatest() }

    /** 이 시각까지는 안경 사진이 갤러리에 들어오는지 자주 확인한다. */
    @Volatile
    private var expectUntil = 0L

    private val expectRunnable = object : Runnable {
        override fun run() {
            if (System.currentTimeMillis() > expectUntil) return
            checkLatest()
            handler.postDelayed(this, 1_500L)
        }
    }

    /** 지금 있는 사진은 기준점으로만 잡고, 이후에 추가되는 사진부터 알린다. */
    fun start(): Boolean {
        if (observer != null) return true
        lastSeenId = queryLatest()?.id ?: 0L

        val newObserver = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                schedule()
            }

            override fun onChange(selfChange: Boolean) {
                schedule()
            }
        }

        return try {
            context.contentResolver.registerContentObserver(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                true,
                newObserver
            )
            observer = newObserver
            true
        } catch (e: SecurityException) {
            Log.w(TAG, "사진 접근 권한이 없어 감시를 시작할 수 없습니다.", e)
            false
        } catch (e: Exception) {
            Log.w(TAG, "ContentObserver 등록 실패", e)
            false
        }
    }

    fun stop() {
        observer?.let {
            try {
                context.contentResolver.unregisterContentObserver(it)
            } catch (e: Exception) {
                // 무시
            }
        }
        observer = null
        expectUntil = 0L
        handler.removeCallbacks(checkRunnable)
        handler.removeCallbacks(expectRunnable)
    }

    /**
     * 안경 버튼/촬영 신호를 받았을 때, 사진이 갤러리에 들어오는지 1.5초 간격으로 확인한다.
     * Wheat AI 같은 기본 앱이 갤러리로 동기화하기 전까지는 새 사진이 보이지 않으므로
     * 잠시 넉넉히(기본 25초) 기다린다.
     */
    fun expectPhotoSoon(windowMs: Long = 25_000L) {
        expectUntil = System.currentTimeMillis() + windowMs
        handler.removeCallbacks(expectRunnable)
        handler.post(expectRunnable)
    }

    private fun schedule() {
        handler.removeCallbacks(checkRunnable)
        handler.postDelayed(checkRunnable, DEBOUNCE_MS)
    }

    private fun checkLatest() {
        val latest = queryLatest() ?: return
        if (latest.id <= lastSeenId) return
        lastSeenId = latest.id

        val ageSeconds = System.currentTimeMillis() / 1000L - latest.dateAdded
        if (ageSeconds > MAX_AGE_SECONDS) return // 미디어 재스캔 등으로 나타난 옛 사진
        if (latest.isScreenshot) return

        // 파일 쓰기가 끝난 뒤에 읽도록 잠깐 더 기다린다.
        handler.postDelayed({
            try {
                onNewPhoto(latest.uri)
            } catch (e: Exception) {
                Log.w(TAG, "새 사진 콜백 실패", e)
            }
        }, SETTLE_MS)
    }

    private data class PhotoRow(
        val id: Long,
        val dateAdded: Long,
        val displayName: String
    ) {
        val uri: Uri
            get() = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)

        val isScreenshot: Boolean
            get() {
                val name = displayName.lowercase()
                return name.contains("screenshot") || name.contains("스크린샷")
            }
    }

    private fun queryLatest(): PhotoRow? {
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.DISPLAY_NAME
        )
        return try {
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                null,
                null,
                MediaStore.Images.Media.DATE_ADDED + " DESC"
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return null
                val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID))
                val dateAdded =
                    cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED))
                val name =
                    cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME))
                        ?: ""
                PhotoRow(id, dateAdded, name)
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "사진 접근 권한이 없습니다.", e)
            null
        } catch (e: Exception) {
            Log.w(TAG, "MediaStore 조회 실패", e)
            null
        }
    }
}
