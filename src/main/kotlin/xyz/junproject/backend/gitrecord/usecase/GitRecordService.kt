package xyz.junproject.backend.gitrecord.usecase

import org.springframework.dao.DataAccessException
import xyz.junproject.backend.gitrecord.domain.GitHubApp
import xyz.junproject.backend.progress.domain.AccountStatus
import xyz.junproject.backend.progress.usecase.AccountSessions
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.progress.usecase.VisitorLookup
import xyz.junproject.backend.shared.infra.RequestLog
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** 깃 저장의 요청이 거절되는 까닭 — 응답의 code 는 이름의 소문자 */
enum class GitRecordRefusal {
    GIT_RECORD_UNAVAILABLE, LOGIN_REQUIRED, STORAGE_UNAVAILABLE, TOO_MANY_REQUESTS,
    ACCOUNT_MISMATCH, NOT_INSTALLED, INSTALLATION_SUSPENDED, PERMISSION_MISSING, ALL_REPOSITORIES, NO_REPOSITORY, TOO_MANY_REPOSITORIES, REPOSITORY_ARCHIVED,
    GITHUB_UNAVAILABLE, GIT_RECORD_MISCONFIGURED,
    REPOSITORY_CHANGED, REPOSITORY_PUBLIC, LINK_CHANGED,
    NOT_LINKED, SAVING, TOO_SOON, BUSY;

    val word: String get() = name.lowercase()
}

sealed interface GitRecordOutcome<out T> {
    data class Done<T>(val value: T) : GitRecordOutcome<T>
    data class Refused(val refusal: GitRecordRefusal) : GitRecordOutcome<Nothing>
}

/**
 * 화면에 보일 연결 — 서버가 도중에 꺼져 끝나지 못한 저장은 [reason] 이 `interrupted`(이미 멈춘 연결이면 멈춘 까닭 그대로).
 * [overdue] = 마지막 성공이 이틀을 넘었다 · [nextAutoSaveAt] 은 멈췄거나 저장 중이면 null
 */
data class GitRecordLinkView(
    val linkId: UUID, val repositoryName: String, val private: Boolean, val state: String, val reason: String?, val saving: Boolean,
    val lastSuccessAt: Instant?, val lastAttemptAt: Instant?, val nextManualSaveAt: Instant?, val settingsUrl: String,
    val overdue: Boolean, val nextAutoSaveAt: Instant?,
)

data class GitRecordStatus(val available: Boolean, val installUrl: String?, val link: GitRecordLinkView?)

enum class RequestGate { PASSED, REFUSED, UNAVAILABLE }

/** 계정마다의 확인 · 연결의 분당 상한 — 던지지 않는다 */
fun interface GitRecordCheckLimit {
    fun admit(accountId: Long): RequestGate
}

/**
 * 깃 저장의 요청(상태 · 확인 · 연결 · 지금 저장 · 끊기)과 때가 된 연결의 자동 저장([saveDue]). [app] 이 null 이면 기능이 꺼진 것이라 DB 에도 GitHub 에도 닿지 않는다.
 * 저장은 뒤에서([executor]) 돌고 이 자리에서 동시에 [CONCURRENT_SAVES] 까지다
 */
class GitRecordService(
    private val app: GitHubApp?,
    private val github: GitHubAppPort?,
    private val records: GitRecords,
    private val saver: GitRecordSaver?,
    private val progress: StudyProgressService,
    private val sessions: AccountSessions,
    private val checkLimit: GitRecordCheckLimit,
    private val clock: Clock,
    private val requestLog: RequestLog,
    private val executor: Executor,
) {
    val available: Boolean get() = app != null && github != null && saver != null
    private val saveSlots = Semaphore(CONCURRENT_SAVES)
    /** 이 자리에서 도는 자동 저장의 살핌 — 없으면 null */
    private val dailyPass = AtomicReference<DailyPass?>()

    private class Refused(val refusal: GitRecordRefusal, val status: Int? = null) : RuntimeException(null, null, false, false)

    fun status(requestId: String, sessionToken: String?): GitRecordOutcome<GitRecordStatus> {
        if (!available) return GitRecordOutcome.Done(GitRecordStatus(available = false, installUrl = null, link = null))
        return answering(requestId, "status", sessionToken) { account -> GitRecordStatus(true, app!!.installUrl, viewOf(account.accountId)) }
    }

    /** 지금 연결할 수 있는 저장소 — 아무것도 쓰지 않는다 */
    fun check(requestId: String, sessionToken: String?): GitRecordOutcome<GitHubRepository> = answering(requestId, "check", sessionToken) { account ->
        admit(account)
        confirm(account).second
    }

    /** 다시 확인한 저장소가 사용자가 본 [repositoryId] 일 때만 연결하고 첫 저장을 시작한다 — 시작하지 못해도 연결은 성공이다 */
    fun link(requestId: String, sessionToken: String?, repositoryId: Long, publicConfirmed: Boolean): GitRecordOutcome<GitRecordLinkView?> =
        answering(requestId, "link", sessionToken) { account ->
            admit(account)
            val seen = records.linkOf(account.accountId)
            val (installation, repository) = confirm(account)
            if (repository.id != repositoryId) throw Refused(GitRecordRefusal.REPOSITORY_CHANGED)
            if (!repository.private && !publicConfirmed) throw Refused(GitRecordRefusal.REPOSITORY_PUBLIC)
            val link = NewGitRecordLink(UUID.randomUUID(), installation.id, repository.id, repository.name, repository.private)
            val now = clock.instant()
            when (records.writeLink(account.accountId, seen?.linkId, link, sessions.permittedStatuses(account.githubId), now)) {
                LinkWrite.WRITTEN -> requestLog.log(requestId, "git record linked account_id=${account.accountId}")
                LinkWrite.LINK_CHANGED -> throw Refused(GitRecordRefusal.LINK_CHANGED)
                LinkWrite.NOT_PERMITTED -> throw Refused(GitRecordRefusal.LOGIN_REQUIRED)
            }
            startFirstSave(requestId, account, link, now, seen?.takeIf { it.repositoryId == link.repositoryId })
        }

    /** 연결은 이미 되었으므로 무엇이 실패해도 던지지 않는다. [before] = 같은 저장소의 앞 연결(지난 저장의 시각이 남는다) */
    private fun startFirstSave(requestId: String, account: GitRecordAccount, link: NewGitRecordLink, linkedAt: Instant, before: GitRecordLink?): GitRecordLinkView? {
        var known = GitRecordLink(link.linkId, link.installationId, link.repositoryId, link.repositoryName, link.private, state = LINKED, reason = null,
            claimedUntil = null, lastAttemptAt = before?.lastAttemptAt, lastSuccessAt = before?.lastSuccessAt, nextSaveAt = linkedAt)
        try {
            when (val start = startSave(requestId, account, link.linkId)) {
                is SaveStart.Started -> known = start.link
                is SaveStart.NotStarted -> requestLog.log(requestId, "git record first save not started(${start.refusal.word}) account_id=${account.accountId}")
            }
        } catch (error: Exception) {
            requestLog.log(requestId, "git record first save not started(${error.javaClass.simpleName}) account_id=${account.accountId}", "error")
        }
        return viewAfterWriting(requestId, account.accountId, known)
    }

    /** 화면이 본 연결([linkId])에만 저장한다 — 다른 창에서 바뀐 연결은 화면에 보이지 않는 저장소라 시작하지 않는다 */
    fun save(requestId: String, sessionToken: String?, linkId: UUID): GitRecordOutcome<GitRecordLinkView?> = answering(requestId, "save", sessionToken) { account ->
        when (val start = startSave(requestId, account, linkId)) {
            is SaveStart.Started -> viewAfterWriting(requestId, account.accountId, start.link)
            is SaveStart.NotStarted -> throw Refused(start.refusal)
        }
    }

    /** 이미 쓴 일(연결 · 차지)은 다시 읽지 못해도 바뀌지 않는다 — 그때는 쓴 값([known])으로 답한다 */
    private fun viewAfterWriting(requestId: String, accountId: Long, known: GitRecordLink): GitRecordLinkView? = try {
        viewOf(accountId)
    } catch (error: Exception) {
        requestLog.log(requestId, "git record written but reading back failed: ${error.javaClass.simpleName} account_id=$accountId", "error")
        viewOf(known)
    }

    /** 화면이 본 연결([linkId])이 있어 끊었는가 — 다른 창에서 바뀐 연결은 끊지 않는다. 돌던 저장은 올리기 직전의 확인에서 그만둔다 */
    fun unlink(requestId: String, sessionToken: String?, linkId: UUID): GitRecordOutcome<Boolean> = answering(requestId, "unlink", sessionToken) { account ->
        when (records.removeLink(account.accountId, linkId)) {
            LinkRemoval.REMOVED -> true.also { requestLog.log(requestId, "git record unlinked account_id=${account.accountId}") }
            LinkRemoval.NOT_LINKED -> false
            LinkRemoval.LINK_CHANGED -> throw Refused(GitRecordRefusal.LINK_CHANGED)
        }
    }

    private fun <T> answering(requestId: String, action: String, sessionToken: String?, work: (GitRecordAccount) -> T): GitRecordOutcome<T> = try {
        if (!available) throw Refused(GitRecordRefusal.GIT_RECORD_UNAVAILABLE)
        GitRecordOutcome.Done(work(signedIn(requestId, sessionToken)))
    } catch (refused: Refused) {
        // 로그인하지 않은 요청은 화면을 열 때마다 온다 — 남기지 않는다
        if (refused.refusal != GitRecordRefusal.LOGIN_REQUIRED) {
            requestLog.log(requestId, "git record $action rejected(${refused.refusal.word}) status=${refused.status ?: "-"}", "warning")
        }
        GitRecordOutcome.Refused(refused.refusal)
    } catch (error: DataAccessException) {
        requestLog.log(requestId, "git record $action failed: ${error.javaClass.simpleName}", "error")
        GitRecordOutcome.Refused(GitRecordRefusal.STORAGE_UNAVAILABLE)
    }

    private fun signedIn(requestId: String, sessionToken: String?): GitRecordAccount {
        val account = when (val lookup = progress.identify(requestId, sessionToken)) {
            is VisitorLookup.Found -> lookup.account?.let { records.accountOf(it.accountId) }
            VisitorLookup.Unknown -> null
            VisitorLookup.Unavailable -> throw Refused(GitRecordRefusal.STORAGE_UNAVAILABLE)
        }
        return account?.takeIf { sessions.permits(it.githubId, it.status) } ?: throw Refused(GitRecordRefusal.LOGIN_REQUIRED)
    }

    private fun admit(account: GitRecordAccount) = when (checkLimit.admit(account.accountId)) {
        RequestGate.PASSED -> Unit
        RequestGate.REFUSED -> throw Refused(GitRecordRefusal.TOO_MANY_REQUESTS)
        RequestGate.UNAVAILABLE -> throw Refused(GitRecordRefusal.STORAGE_UNAVAILABLE)
    }

    /** 이 계정의 설치와 그 하나의 저장소를 GitHub 에 묻는다 — 브라우저가 준 설치 번호는 쓰지 않는다 */
    private fun confirm(account: GitRecordAccount): Pair<GitHubInstallation, GitHubRepository> = try {
        val login = account.githubLogin ?: throw Refused(GitRecordRefusal.ACCOUNT_MISMATCH)
        val lastCallBy = clock.instant().plus(LAST_CALL_WITHIN)
        fun requireTime() { if (clock.instant().isAfter(lastCallBy)) throw Refused(GitRecordRefusal.GITHUB_UNAVAILABLE) }
        val installation = github!!.installationOf(login) ?: throw Refused(GitRecordRefusal.NOT_INSTALLED)
        when {
            // 이름은 바뀌어 남의 것이 될 수 있다 — 숫자 id 로 본다
            installation.accountId != account.githubId -> throw Refused(GitRecordRefusal.ACCOUNT_MISMATCH)
            installation.suspended -> throw Refused(GitRecordRefusal.INSTALLATION_SUSPENDED)
            installation.contents != "write" -> throw Refused(GitRecordRefusal.PERMISSION_MISSING)
            installation.repositorySelection != "selected" -> throw Refused(GitRecordRefusal.ALL_REPOSITORIES)
        }
        requireTime()
        val token = github.issueToken(installation.id, repositoryId = null, permissions = mapOf("metadata" to "read"))
        requireTime()
        val listed = github.repositories(token)
        if (listed.totalCount == 0) throw Refused(GitRecordRefusal.NO_REPOSITORY)
        if (listed.totalCount > 1) throw Refused(GitRecordRefusal.TOO_MANY_REPOSITORIES)
        val repository = listed.repositories.singleOrNull() ?: throw Refused(GitRecordRefusal.GITHUB_UNAVAILABLE)
        if (repository.ownerId != account.githubId) throw Refused(GitRecordRefusal.ACCOUNT_MISMATCH)
        if (repository.frozen) throw Refused(GitRecordRefusal.REPOSITORY_ARCHIVED)
        installation to repository
    } catch (failed: GitHubCallFailed) {
        throw Refused(if (failed.failure == GitHubFailure.APP_UNAUTHORIZED) GitRecordRefusal.GIT_RECORD_MISCONFIGURED else GitRecordRefusal.GITHUB_UNAVAILABLE, failed.status)
    }

    /** 연결 [linkId] 의 저장을 차지하고 뒤에서 돌린다. 자리를 먼저 잡아 자리가 없을 때 차지를 남기지 않는다 */
    private fun startSave(requestId: String, account: GitRecordAccount, linkId: UUID): SaveStart {
        val seen = records.linkOf(account.accountId)
        obstacleIn(seen, linkId, clock.instant())?.let { return SaveStart.NotStarted(it) }
        if (!saveSlots.tryAcquire()) return SaveStart.NotStarted(GitRecordRefusal.BUSY)
        var started = false
        try {
            val now = clock.instant()
            val permitted = sessions.permittedStatuses(account.githubId)
            val claim = records.claim(account.accountId, linkId, UUID.randomUUID(), permitted, now, now.plus(CLAIM_LIFETIME), now.minus(BETWEEN_SAVES))
                ?: return SaveStart.NotStarted(whyNotClaimed(account.accountId, linkId, permitted, now))
            try {
                executor.execute {
                    try {
                        saver!!.run(requestId, claim)
                    } finally {
                        saveSlots.release()
                    }
                }
                started = true
            } catch (failure: Throwable) {
                records.release(claim)
                throw failure
            }
            return SaveStart.Started(seen!!.copy(claimedUntil = now.plus(CLAIM_LIFETIME), lastAttemptAt = now))
        } finally {
            if (!started) saveSlots.release()
        }
    }

    /** 본 뒤에 달라져 [now] 에 차지하지 못한 까닭. 다시 보아도 걸리는 것이 없으면 그때 돌던 저장이 그 사이 끝난 것이다 — 번호는 되돌아오지 않고 시작한 시각은 [now] 로 견준다 */
    private fun whyNotClaimed(accountId: Long, linkId: UUID, permitted: List<AccountStatus>, now: Instant): GitRecordRefusal =
        if (records.accountOf(accountId)?.status !in permitted) GitRecordRefusal.LOGIN_REQUIRED
        else obstacleIn(records.linkOf(accountId), linkId, now) ?: GitRecordRefusal.SAVING

    private fun obstacleIn(link: GitRecordLink?, linkId: UUID, now: Instant): GitRecordRefusal? {
        if (link == null) return GitRecordRefusal.NOT_LINKED
        return when {
            link.linkId != linkId -> GitRecordRefusal.LINK_CHANGED
            link.savingAt(now) -> GitRecordRefusal.SAVING
            nextManualSaveAt(link, now) != null -> GitRecordRefusal.TOO_SOON
            else -> null
        }
    }

    private fun nextManualSaveAt(link: GitRecordLink, now: Instant): Instant? = link.lastAttemptAt?.plus(BETWEEN_SAVES)?.takeIf { it.isAfter(now) }

    /** 자동 저장의 살핌 하나 — [heldSince] 부터 지금의 연결에 매여 있다. 버려지면 자리를 새 살핌이 대신 돌려주므로 한 번만 돌려준다 */
    private inner class DailyPass(@Volatile var heldSince: Instant) {
        private val holdsSlot = AtomicBoolean()
        fun abandonedAt(now: Instant): Boolean = Duration.between(heldSince, now) > CLAIM_LIFETIME
        fun takeSlot(): Boolean = saveSlots.tryAcquire().also { if (it) holdsSlot.set(true) }
        fun returnSlot() { if (holdsSlot.compareAndSet(true, false)) saveSlots.release() }
    }

    /**
     * 때가 된 연결을 뒤에서 하나씩 저장한다 — 던지지 않고 곧바로 돌아온다. 이 자리의 앞 살핌이 돌고 있으면 하지 않는다.
     * 앞 살핌이 한 연결에 차지의 수명보다 오래 매여 있으면 버리고 새로 시작한다(돌아오지 않는 읽기 하나가 자동 저장을 세우지 않게)
     */
    fun saveDue() {
        if (!available) return
        val now = clock.instant()
        val running = dailyPass.get()
        if (running != null && !running.abandonedAt(now)) return
        val pass = DailyPass(now)
        if (!dailyPass.compareAndSet(running, pass)) return
        running?.returnSlot()
        try {
            executor.execute {
                try { saveAllDue(pass) } finally { dailyPass.compareAndSet(pass, null) }
            }
        } catch (failure: Throwable) {
            dailyPass.compareAndSet(pass, null)
            logPassFailure(requestLog.newRequestId(), failure)
        }
    }

    private fun saveAllDue(pass: DailyPass) {
        val requestId = requestLog.newRequestId()
        val due = try {
            records.dueLinks(clock.instant()).filter { sessions.permits(it.githubId, it.status) }
        } catch (failure: Throwable) {
            return logPassFailure(requestId, failure)
        }
        var claimed = 0
        for (link in due) {
            pass.heldSince = clock.instant()
            if (dailyPass.get() !== pass || !pass.takeSlot()) break
            val saveId = requestLog.newRequestId()
            try {
                val claim = claimDue(saveId, link) ?: continue
                claimed++
                saver!!.run(saveId, claim)
            } catch (failure: Throwable) {
                logPassFailure(saveId, failure)
            } finally {
                pass.returnSlot()
            }
        }
        if (claimed > 0) requestLog.log(requestId, "git record daily pass: claimed=$claimed")
    }

    /** 읽은 뒤 달라졌으면 null. 끊긴 저장은 스스로 로그를 남기지 못하므로 이어받을 때 남긴다 */
    private fun claimDue(requestId: String, link: DueGitRecord): GitRecordClaim? {
        val now = clock.instant()
        val due = records.claimDue(link.accountId, link.linkId, UUID.randomUUID(), sessions.permittedStatuses(link.githubId), now, now.plus(CLAIM_LIFETIME), GitRecordSaver.nextMorning(now))
        if (due?.interrupted == true) requestLog.log(requestId, "git record save failed reason=$INTERRUPTED stage=claim status=-", "warning")
        return due?.claim
    }

    private fun logPassFailure(requestId: String, failure: Throwable) = requestLog.log(requestId, "git record daily pass failed: ${failure.javaClass.simpleName}", "error")

    private fun viewOf(accountId: Long): GitRecordLinkView? = records.linkOf(accountId)?.let(::viewOf)

    private fun viewOf(link: GitRecordLink): GitRecordLinkView {
        val now = clock.instant()
        return GitRecordLinkView(link.linkId, link.repositoryName, link.private, link.state, if (link.interruptedAt(now) && link.state != STOPPED) INTERRUPTED else link.reason, link.savingAt(now),
            link.lastSuccessAt, link.lastAttemptAt, nextManualSaveAt(link, now), "https://github.com/settings/installations/${link.installationId}",
            overdue = link.lastSuccessAt != null && Duration.between(link.lastSuccessAt, now) > OVERDUE_AFTER,
            nextAutoSaveAt = link.nextSaveAt.takeIf { link.state == LINKED && !link.savingAt(now) })
    }

    private sealed interface SaveStart {
        /** [link] = 차지한 값까지 든 연결 */
        data class Started(val link: GitRecordLink) : SaveStart
        data class NotStarted(val refusal: GitRecordRefusal) : SaveStart
    }

    private companion object {
        const val CONCURRENT_SAVES = 2
        const val INTERRUPTED = "interrupted"
        const val LINKED = "linked"
        const val STOPPED = "stopped"
        val BETWEEN_SAVES: Duration = Duration.ofMinutes(5)
        val OVERDUE_AFTER: Duration = Duration.ofHours(48)
        /** 확인의 마지막 호출은 이 안에 시작한다 — 호출 하나의 기한 10초를 더해 45초를 넘지 않는다(front 의 중계는 55초에 끊는다) */
        val LAST_CALL_WITHIN: Duration = Duration.ofSeconds(35)
        /** 저장의 기한([GitRecordSaver.TIME_LIMIT])보다 길다 — 도중에 서버가 꺼지면 이때 풀린다 */
        val CLAIM_LIFETIME: Duration = Duration.ofMinutes(15)
    }
}
