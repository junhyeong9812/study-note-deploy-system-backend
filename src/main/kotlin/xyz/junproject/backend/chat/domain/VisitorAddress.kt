package xyz.junproject.backend.chat.domain

/**
 * 방문자 주소(머리글 `X-Visitor-Address` — front 의 채팅 중계만 싣는다 · 명세 불변식 8)를 한도의 계수에 쓰는 꼴로 바꾼다.
 * IPv4 는 그대로 · IPv6 는 앞 64비트 · 꼴이 틀리면 null(방문자를 넘기지 않는다). 꼴의 정본: TESTING-visitor-escalation.md
 * 뼈대 — 구현은 구현 워커가 쓴다(지금은 늘 null)
 */
object VisitorAddress {
    const val HEADER = "X-Visitor-Address"

    fun normalize(raw: String?): String? = null
}
