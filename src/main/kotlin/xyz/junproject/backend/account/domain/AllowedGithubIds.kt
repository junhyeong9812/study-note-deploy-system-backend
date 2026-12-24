package xyz.junproject.backend.account.domain

/** 로그인을 허용하는 GitHub 계정의 숫자 id 목록 — login 은 바뀌고 남이 다시 쓸 수 있어 쓰지 않는다 */
object AllowedGithubIds {
    private val GITHUB_ID = Regex("^[1-9][0-9]{0,18}$")

    /** 쉼표 목록(항목의 앞뒤 공백은 뗀다) → id 들. 비었으면 빈 집합, 숫자가 아닌 항목이 하나라도 있으면 null(목록 전체를 쓸 수 없다) */
    fun parse(raw: String): Set<Long>? {
        if (raw.isBlank()) return emptySet()
        return raw.split(',').map { item -> item.trim().takeIf(GITHUB_ID::matches)?.toLongOrNull() ?: return null }.toSet()
    }
}
