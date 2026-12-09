package com.m88.gemini.media

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File

/**
 * 안경에서 받은 사진을 갤러리(MediaStore)에 저장한다.
 * Android 10+ 는 DCIM/M88글래스 폴더에, 그 이전은 공용 DCIM 폴더에 쓴다.
 */
object GlassesGallery {

    private const val TAG = "GlassesGallery"
    const val ALBUM = "M88글래스"

    /**
     * JPEG 바이트를 갤러리에 저장하고 Uri 를 돌려준다.
     * 같은 이름이 이미 있으면 이름 뒤에 번호를 붙인다.
     */
    fun saveJpeg(context: Context, name: String, bytes: ByteArray): Uri? {
        if (bytes.size < 512) return null
        val safeName = sanitize(name)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, safeName)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(
                        MediaStore.Images.Media.RELATIVE_PATH,
                        "${Environment.DIRECTORY_DCIM}/$ALBUM"
                    )
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    values
                ) ?: return null
                resolver.openOutputStream(uri)?.use { it.write(bytes) } ?: run {
                    resolver.delete(uri, null, null)
                    return null
                }
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                uri
            } else {
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM),
                    ALBUM
                )
                if (!dir.exists()) dir.mkdirs()
                val file = File(dir, safeName)
                file.writeBytes(bytes)
                @Suppress("DEPRECATION")
                android.media.MediaScannerConnection.scanFile(
                    context,
                    arrayOf(file.absolutePath),
                    arrayOf("image/jpeg"),
                    null
                )
                Uri.fromFile(file)
            }
        } catch (e: Exception) {
            Log.w(TAG, "사진 저장 실패", e)
            null
        }
    }

    /** 저장 이름에 쓸 수 없는 글자를 지우고 확장자를 JPEG 로 맞춘다. */
    fun sanitize(name: String): String {
        val base = name.substringAfterLast('/').replace(Regex("[^A-Za-z0-9._-]"), "_")
        val stem = base.substringBeforeLast('.', base)
        val ext = if (base.contains('.')) base.substringAfterLast('.') else "jpg"
        val now = System.currentTimeMillis()
        val safeStem = stem.ifBlank { "glasses_$now" }
        val safeExt = if (ext.equals("jpeg", true) || ext.equals("jpg", true)) "jpg" else ext
        return "${safeStem}.$safeExt"
    }
}
