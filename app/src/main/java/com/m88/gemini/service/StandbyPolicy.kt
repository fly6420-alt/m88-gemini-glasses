package com.m88.gemini.service

/**
 * 대기 중 포그라운드 서비스 유지 규칙 (v2.3.9).
 *
 * 안드로이드의 Wi-Fi 스택은 **포그라운드 앱/서비스**에서 온 `WifiNetworkSpecifier` 요청만 받아 준다
 * (`WifiNetworkFactory.acceptRequest` → `isRequestFromForegroundAppOrService`).
 * 그래서 화면이 꺼지거나 앱이 뒤로 가 있으면 안경 Wi-Fi(AP) 접속이 즉시 거절되고,
 * 앱은 안경 AP 를 켜자마자 꺼 버렸다 (2026-12-10 22:37:48 → 22:37:49).
 *
 * 이 객체는 그 판단만 따로 떼어 둔 순수 로직이라 단위 테스트로 확인할 수 있다.
 */
object StandbyPolicy {

    /**
     * 대화 중이 아닐 때도 포그라운드 서비스를 유지해야 하는가.
     *
     * @param backgroundMode 사용자 설정 "화면이 꺼져도 계속 실행"
     * @param bleConnected 안경 BLE 가 연결되어 있는가
     * @param sessionActive 대화 중(연결 중 포함)인가 — 대화 중이면 대화 쪽에서 서비스를 관리한다
     */
    fun keepService(
        backgroundMode: Boolean,
        bleConnected: Boolean,
        sessionActive: Boolean
    ): Boolean = backgroundMode && bleConnected && !sessionActive

    /** 대기 중 알림에 보여줄 문구 */
    fun idleNotification(backgroundMode: Boolean, bleConnected: Boolean): String =
        if (backgroundMode && bleConnected) "안경 연결됨 · 버튼 대기 중" else "대기 중"
}
