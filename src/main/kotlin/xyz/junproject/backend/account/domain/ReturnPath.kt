package xyz.junproject.backend.account.domain

/** 로그인 뒤 돌아갈 주소 — 이 사이트의 상대 경로만. 다른 사이트로 가는 꼴이면 첫 화면으로 바꾼다 */
object ReturnPath {
    const val HOME = "/"
    const val MAX_CHARS = 512

    /** `/` 로 시작하고 `//` · `/\` 로 시작하지 않으며 제어 문자가 없고 [MAX_CHARS] 자 이하면 그대로, 아니면 [HOME] */
    fun of(raw: String?): String {
        val local = raw != null && raw.length <= MAX_CHARS && raw.startsWith('/') && !raw.startsWith("//") && !raw.startsWith("/\\") &&
            raw.none { it.isISOControl() }
        return if (local) raw else HOME
    }
}
