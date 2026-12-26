package xyz.junproject.backend.progress.domain

/** 계정의 상태 — 신청 · 승인 · 거절 · 정지. [word] 는 표와 어드민 쪽 API 의 낱말 */
enum class AccountStatus(val word: String) {
    PENDING("pending"), APPROVED("approved"), REJECTED("rejected"), SUSPENDED("suspended");

    /** 주인이 바꿀 수 있는 짝인가 — 신청은 다시 신청으로 돌아가지 않고, 정지는 승인된 계정만 한다 */
    fun canBecome(next: AccountStatus): Boolean = next in when (this) {
        PENDING -> setOf(APPROVED, REJECTED)
        REJECTED -> setOf(APPROVED)
        APPROVED -> setOf(SUSPENDED)
        SUSPENDED -> setOf(APPROVED)
    }

    companion object {
        /** 낱말의 상태 — 없는 낱말이면 null */
        fun of(word: String?): AccountStatus? = entries.firstOrNull { it.word == word }
    }
}
