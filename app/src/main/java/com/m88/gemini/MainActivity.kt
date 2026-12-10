package com.m88.gemini

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import com.m88.gemini.service.MediaButtonDispatcher
import com.m88.gemini.service.SessionBridge
import com.m88.gemini.ui.MainScreen
import com.m88.gemini.ui.theme.M88GeminiTheme

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 화면을 꺼도 대화 중임을 알려 주는 알림을 보여 주려면 알림 권한이 필요하다.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                runCatching {
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
                }
            }
        }

        setContent {
            M88GeminiTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    val viewModel: MainViewModel = viewModel()
                    MainScreen(viewModel)
                }
            }
        }

        // v2.3.9 — "앱을 꺼도 안경 버튼으로 사진 설명"
        // 뒤로 가기로 앱을 완전히 닫으면 ViewModel(대화 엔진)이 사라져 안경 버튼이 먹통이 된다.
        // 대기용 포그라운드 서비스가 돌고 있으면 앱을 종료하지 않고 백그라운드로 보낸다.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (SessionBridge.serviceRunning) {
                    Toast.makeText(
                        applicationContext,
                        "백그라운드에서 계속 동작합니다. 완전히 끄려면 알림의 ⏹ 종료를 누르세요.",
                        Toast.LENGTH_SHORT
                    ).show()
                    moveTaskToBack(true)
                } else {
                    finish()
                }
            }
        })
    }

    /**
     * 안경(블루투스 헤드셋) 버튼이 앱이 화면에 떠 있을 때 들어오는 경우.
     * 앱이 화면에 없을 때는 포그라운드 서비스의 MediaSession 이 대신 받는다.
     */
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_HEADSETHOOK,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                if ((event?.repeatCount ?: 0) == 0) {
                    MediaButtonDispatcher.onPress()
                }
                return true
            }

            KeyEvent.KEYCODE_CALL -> {
                if ((event?.repeatCount ?: 0) == 0) {
                    // 통화 버튼은 한 번에 바로 AI 비서를 부른다.
                    SessionBridgeActions.toggleTalk()
                }
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }
}

/** 액티비티에서 서비스 브리지를 거치지 않고 바로 엔진을 부르기 위한 작은 도우미 */
private object SessionBridgeActions {
    fun toggleTalk() {
        com.m88.gemini.service.SessionBridge.actions?.onToggleTalk()
    }
}
