package com.m88.gemini.util

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.util.Log

/** 갤러리의 가장 최근 사진을 찾는다. (안경이 갤러리에 막 저장한 사진을 집어 오는 용도) */
object MediaStoreUtils {

    private const val TAG = "MediaStoreUtils"

    data class LatestPhoto(val uri: Uri, val dateAdded: Long, val displayName: String)

    /** 가장 최근 사진 한 장. 권한이 없거나 사진이 없으면 null. */
    fun latestPhoto(context: Context): LatestPhoto? {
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
                        .orEmpty()
                LatestPhoto(
                    ContentUris.withAppendedId(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        id
                    ),
                    dateAdded,
                    name
                )
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "사진 접근 권한이 없습니다.", e)
            null
        } catch (e: Exception) {
            Log.w(TAG, "최신 사진 조회 실패", e)
            null
        }
    }

    /** [seconds]초 안에 찍힌 사진만 최근 사진으로 인정한다. */
    fun latestPhotoWithin(context: Context, seconds: Long): LatestPhoto? {
        val photo = latestPhoto(context) ?: return null
        val age = System.currentTimeMillis() / 1000L - photo.dateAdded
        return if (age <= seconds) photo else null
    }
}
