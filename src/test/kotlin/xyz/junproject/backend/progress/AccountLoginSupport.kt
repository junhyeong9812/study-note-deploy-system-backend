package xyz.junproject.backend.progress

import jakarta.servlet.http.Cookie
import xyz.junproject.backend.progress.domain.AccountStatus
import xyz.junproject.backend.progress.domain.ReviewSchedule
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.progress.usecase.AccountLogin
import xyz.junproject.backend.progress.usecase.AccountSessions
import xyz.junproject.backend.progress.usecase.ProgressRecords
import xyz.junproject.backend.progress.usecase.StudyProgressService
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicLong

/** 시험의 로그인 — 부를 때마다 새 계정이다. [SESSIONS] 의 허용 목록에 든 번호가 주인, 그 밖은 승인된 가입자 */
object AccountLoginSupport {
    private const val OWNERS = 100_000L
    val SESSIONS = AccountSessions((1L..OWNERS).toSet())
    private val accounts = AtomicLong()

    /** [visitor] 의 익명 기록을 계정의 것으로 하고(없으면 빈 기록) 세션의 쿠키를 돌려준다 */
    fun logIn(records: ProgressRecords, visitor: Cookie?, now: Instant, owner: Boolean = true, today: LocalDate = ReviewSchedule.dateOf(now)): Cookie {
        val githubId = accounts.incrementAndGet() + if (owner) 0L else OWNERS
        if (!owner) {
            records.applyForAccount(githubId, "user-$githubId", now, Int.MAX_VALUE, SESSIONS)
            val account = records.listAccounts(1_000, SESSIONS).accounts.single { it.githubId == githubId }
            records.changeAccountStatus(account.id, AccountStatus.APPROVED, now) { null }
        }
        val session = VisitorToken.issueSession()
        checkNotNull(records.mergeIntoAccount(AccountLogin(githubId, "user-$githubId", visitor?.let { VisitorToken.hash(it.value) }, null,
            VisitorToken.hash(session), now.plus(StudyProgressService.SESSION_LIFETIME), now, today), SESSIONS)) { "준비: 로그인하지 못했다" }
        return Cookie("study_visitor", session)
    }
}
