package xyz.junproject.backend.account.domain

/** 가입 신청을 여는 스위치이자 대기 줄의 상한 — 0 이면 신청을 받지 않는다 */
object PendingLimit {
    const val CLOSED = 0
    const val MAX = 1_000
    private val DIGITS = Regex("^[0-9]{1,4}$")

    /** 0 ~ [MAX] 의 정수(숫자만 — 부호도 앞뒤 공백도 틀린 꼴이다) · 비었으면 [CLOSED] · 꼴이 틀리면 null */
    fun parse(raw: String): Int? {
        if (raw.isBlank()) return CLOSED
        return raw.takeIf(DIGITS::matches)?.toInt()?.takeIf { it <= MAX }
    }
}
