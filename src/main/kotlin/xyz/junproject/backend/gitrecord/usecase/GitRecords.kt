package xyz.junproject.backend.gitrecord.usecase

import xyz.junproject.backend.gitrecord.domain.TopicRecord
import xyz.junproject.backend.progress.domain.AccountStatus
import java.time.Instant
import java.util.UUID

/** 깃 저장이 보는 계정 줄 */
data class GitRecordAccount(val accountId: Long, val githubId: Long, val githubLogin: String?, val status: AccountStatus)

/** 연결 줄 — [reason] 은 마지막 저장이 실패한 까닭의 낱말 · [nextSaveAt] 은 자동 저장이 다음에 할 때 */
data class GitRecordLink(
    val linkId: UUID, val installationId: Long, val repositoryId: Long, val repositoryName: String, val private: Boolean, val state: String, val reason: String?,
    val claimedUntil: Instant?, val lastAttemptAt: Instant?, val lastSuccessAt: Instant?, val nextSaveAt: Instant,
) {
    /** 저장이 돌고 있는가 — 차지의 기한이 지났으면 도중에 끊긴 것이다 */
    fun savingAt(now: Instant): Boolean = claimedUntil != null && claimedUntil.isAfter(now)
    fun interruptedAt(now: Instant): Boolean = claimedUntil != null && !claimedUntil.isAfter(now)
}

data class NewGitRecordLink(val linkId: UUID, val installationId: Long, val repositoryId: Long, val repositoryName: String, val private: Boolean)

enum class LinkWrite { WRITTEN, LINK_CHANGED, NOT_PERMITTED }

enum class LinkRemoval { REMOVED, NOT_LINKED, LINK_CHANGED }

/** 저장 하나가 쥔 것 — [visitorId] 는 차지할 때의 기록 주인(없으면 null) · [private] 는 연결할 때나 마지막 성공 때의 공개 여부 */
data class GitRecordClaim(
    val claimId: UUID, val accountId: Long, val githubId: Long, val visitorId: Long?, val installationId: Long, val repositoryId: Long, val private: Boolean,
)

/** 자동 저장의 때가 된 연결 — 계정이 허용되는지는 읽은 쪽이 [githubId] 와 [status] 로 본다 */
data class DueGitRecord(val accountId: Long, val githubId: Long, val status: AccountStatus, val linkId: UUID)

/** 자동 저장이 차지한 것 — [interrupted] 면 앞의 저장이 끝을 적지 못하고 끊긴 것을 이어받았다 */
data class DueGitRecordClaim(val claim: GitRecordClaim, val interrupted: Boolean)

/** [repository] 는 저장소에 닿지 않고 끝났으면 null · [commitSha] 는 커밋하지 않았으면 null */
data class SavedRecord(val topics: Int, val skipped: Int, val repository: GitHubRepository?, val commitSha: String?)

/** 저장이 실패한 까닭 — [stops] 면 사용자가 고칠 때까지 연결을 멈춘다 */
enum class SaveFailure(val stops: Boolean = false) {
    GITHUB_UNAVAILABLE, RATE_LIMITED, CONTENT_UNAVAILABLE, STORAGE_UNAVAILABLE, INTERNAL, BRANCH_MOVED, APP_MISCONFIGURED, REJECTED, TIMED_OUT,
    INSTALLATION_GONE(true), REPOSITORY_GONE(true), PERMISSION_MISSING(true), BECAME_PUBLIC(true), BRANCH_PROTECTED(true),
    PATH_CONFLICT(true), TOO_LARGE(true), TREE_TOO_LARGE(true);

    val word: String get() = name.lowercase()
}

/**
 * 깃 저장의 표와 그 계정의 기록 — 실패는 DataAccessException. [permitted] 는 계정이 쓸 수 있는 상태들(`AccountSessions.permittedStatuses`)이고,
 * 이것을 받는 문장은 계정의 지금 상태가 그 안에 있을 때만 듣는다
 */
interface GitRecords {
    fun accountOf(accountId: Long): GitRecordAccount?
    fun linkOf(accountId: Long): GitRecordLink?
    /** [expected](앞서 본 연결의 번호 · 없었으면 null)가 그대로일 때만 쓴다. 이미 연결돼 있으면 바꾸고 살아 있던 차지는 없어진다 */
    fun writeLink(accountId: Long, expected: UUID?, link: NewGitRecordLink, permitted: List<AccountStatus>, now: Instant): LinkWrite
    /** 연결의 번호가 [linkId] 일 때만 지운다 */
    fun removeLink(accountId: Long, linkId: UUID): LinkRemoval
    /** 저장을 차지한다 — 연결의 번호가 [linkId] 가 아니거나 살아 있는 차지가 있거나 [attemptedBefore] 보다 늦게 시작한 저장이 있거나 허용되지 않는 계정이면 null */
    fun claim(accountId: Long, linkId: UUID, claimId: UUID, permitted: List<AccountStatus>, now: Instant, until: Instant, attemptedBefore: Instant): GitRecordClaim?
    /** 자동 저장의 때가 된 연결 전부 — 이른 것부터. 허용되지 않는 계정의 것도 든다 */
    fun dueLinks(now: Instant): List<DueGitRecord>
    /**
     * 자동 저장을 차지한다 — 연결의 번호가 [linkId] 가 아니거나 멈췄거나 때가 아니거나 살아 있는 차지가 있거나 허용되지 않는 계정이면 null.
     * 끊긴 저장을 이어받으면 실패로 세고, 연달아 [GitRecordSaver.FAILURES_BEFORE_WAIT] 번부터는 이번 것도 끊겼을 때의 다음이 [until] 이 아니라 [later] 다
     */
    fun claimDue(accountId: Long, linkId: UUID, claimId: UUID, permitted: List<AccountStatus>, now: Instant, until: Instant, later: Instant): DueGitRecordClaim?
    /** 그 기록 주인의 파일이 생기는 주제 */
    fun topicsOf(visitorId: Long): List<String>
    fun recordOf(visitorId: Long, topic: String): TopicRecord
    /** 차지가 아직 내 것이고 살아 있으며 저장소 · 허용 · 기록 주인이 그대로인가 */
    fun holds(claim: GitRecordClaim, permitted: List<AccountStatus>, now: Instant): Boolean
    /** 아래 셋은 차지가 내 것일 때만 쓰고 차지를 푼다 */
    fun succeed(claim: GitRecordClaim, saved: SavedRecord, now: Instant, nextSaveAt: Instant)
    /** [soon] = 다음에 다시 할 때, 연달아 실패한 수가 [GitRecordSaver.FAILURES_BEFORE_WAIT] 부터는 [later] */
    fun fail(claim: GitRecordClaim, failure: SaveFailure, soon: Instant, later: Instant)
    fun release(claim: GitRecordClaim)
}
