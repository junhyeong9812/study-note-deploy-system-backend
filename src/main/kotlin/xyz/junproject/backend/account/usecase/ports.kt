package xyz.junproject.backend.account.usecase

/** GitHub 의 답 — access token 은 어댑터 안에서 버려지고 여기까지 오지 않는다 */
sealed interface GitHubIdentity {
    /** [login] 은 표시용 — 꼴이 틀리면 null(로그인은 그대로 진행한다) */
    data class Identified(val id: Long, val login: String?) : GitHubIdentity
    /** code 가 만료됐거나 이미 쓰였다 */
    data object CodeRejected : GitHubIdentity
    /** [stage] = token · user, [cause] = 정해진 낱말만(GitHub 의 글을 옮기지 않는다), [misconfigured] = 우리 설정(client id · secret · 콜백 주소)이 틀렸다 */
    data class Unavailable(val stage: String, val cause: String, val misconfigured: Boolean = false) : GitHubIdentity
}

/** code 를 GitHub 의 숫자 id 로 바꾼다 — 던지지 않는다. 재시도하지 않는다 */
fun interface GitHubIdentityPort {
    fun identify(code: String, verifier: String): GitHubIdentity
}

/** 로그인 흐름이 서버에 남기는 표시의 결과 — [UNAVAILABLE] = 저장소에 닿지 못함(로그인은 닫는 쪽으로 간다) */
enum class LoginGate { PASSED, REFUSED, UNAVAILABLE }

/** 로그인 흐름의 짧은 기억(두 자리가 함께 본다) — 던지지 않는다 */
interface LoginStatePort {
    /** 주소마다 분당 콜백 수 — 넘으면 [LoginGate.REFUSED] */
    fun admit(visitorAddress: String?): LoginGate
    /** state 를 소비한다 — 이미 쓴 것이면 [LoginGate.REFUSED] */
    fun consumeState(state: String): LoginGate
    /** 이 브라우저의 익명 기록을 이 GitHub 계정이 차지한다 — 다른 계정이 먼저 차지했으면 [LoginGate.REFUSED] · 같은 계정이면 통과 */
    fun claimSource(anonymousTokenHash: String, githubId: Long): LoginGate
    /** 합치지 못했을 때 차지를 푼다(이 계정의 것일 때만) — 풀었거나 풀 것이 없으면 참 */
    fun releaseSource(anonymousTokenHash: String, githubId: Long): Boolean
}
