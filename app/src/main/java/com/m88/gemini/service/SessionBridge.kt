package com.m88.gemini.service

/**
 * 화면(액티비티)과 백그라운드 서비스 사이의 얇은 다리.
 *
 * 안드로이드 알림·미디어 버튼(안경 버튼)은 서비스 쪽에서 들어오는데,
 * 실제 대화 엔진은 ViewModel 에 있으므로 이 객체에 동작을 등록해 두고 서비스가 불러 쓴다.
 */
object SessionBridge {

    interface Actions {
        /** 안경 버튼 한 번: 대화 시작/마이크 켜고 끄기 */
        fun onToggleTalk()

        /**
         * 안경 버튼(블루투스 재생 키) 한 번.
         * 대화 중이면 [onToggleTalk] 과 같고, 대기 중이면 방금 사진을 가져와 바로 설명한다.
         */
        fun onGlassesButton() {
            onToggleTalk()
        }

        /** 안경 버튼 두 번: 즉시 사진 촬영 + 분석 */
        fun onCapture()

        /** 지금 재생 중인 답변 멈추기 */
        fun onStopSpeaking()

        /** 알림의 '종료' */
        fun onStopRequested()
    }

    @Volatile
    var actions: Actions? = null

    /** 대화가 살아 있는지 (알림 문구·미디어 세션 상태에 사용) */
    @Volatile
    var live: Boolean = false

    /** 알림에 보여줄 한 줄 상태 */
    @Volatile
    var statusText: String = "대기 중"

    /** 포그라운드 서비스가 돌고 있는지 */
    @Volatile
    var serviceRunning: Boolean = false
}
