package com.m88.gemini.media

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/** 새 사진 자동 설명에 필요한 사진 접근 권한을 다룬다. */
object PhotoPermissions {

    /** 이 기기에서 요청해야 하는 사진 권한 */
    fun requiredPermission(): String = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
            Manifest.permission.READ_MEDIA_IMAGES

        else -> Manifest.permission.READ_EXTERNAL_STORAGE
    }

    /** 전체 사진 접근이 허용되었는지 */
    fun hasFullAccess(context: Context): Boolean {
        val permission = requiredPermission()
        return ContextCompat.checkSelfPermission(
            context,
            permission
        ) == PackageManager.PERMISSION_GRANTED
    }

    /** Android 14+ 에서 "일부 사진만 허용"을 고른 상태인지 */
    fun hasPartialAccessOnly(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        if (hasFullAccess(context)) return false
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun permissionStateText(context: Context): String = when {
        hasFullAccess(context) -> "사진 접근 허용됨"
        hasPartialAccessOnly(context) ->
            "일부 사진만 허용됨 · 설정에서 '모든 사진 허용'으로 바꿔야 새 사진을 잡습니다"

        else -> "사진 접근 권한 없음"
    }

    /** 권한 요청 창에 넘길 권한 목록 (Android 14 부터는 '일부만 허용' 선택지 포함) */
    fun requestPermissions(): Array<String> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
            )
        }
        return arrayOf(requiredPermission())
    }
}
