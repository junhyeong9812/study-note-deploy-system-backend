package xyz.junproject.backend.shared.infra

import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component

/**
 * LLM 서버의 주소 — 스프링 속성 `LLM_URL`(같은 이름의 환경 변수도 이리로 들어온다)을 이 한 곳에서 읽는다.
 * 헬스 확인([LlmServerStateConfiguration]) · 질의 다듬기([LlmClient]) · 채팅([LlmChatStreamClient])이 같은 값을 받는다 —
 * 확인하는 주소와 요청하는 주소가 어긋나면 확인이 닿지 않아 꺼짐에 갇힌다.
 */
@Component
class LlmAddress(@Value("\${LLM_URL:}") value: String) {
    companion object {
        /** 설정되지 않았을 때 두 클라이언트가 부르는 곳 — compose 의 서비스 이름 */
        const val DEFAULT_URL = "http://llm:8000"
    }

    /** 설정된 주소 — 없으면 null(헬스를 확인하지 않는다) */
    val configured: String? = value.takeIf { it.isNotBlank() }

    /** 두 클라이언트가 부르는 주소 */
    val url: String = configured ?: DEFAULT_URL
}
