package xyz.junproject.backend.progress.usecase

import org.springframework.dao.DataAccessException
import xyz.junproject.backend.progress.domain.AccountStatus
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.progress.domain.ReviewSchedule
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.progress.domain.VisitorTokenKind
import xyz.junproject.backend.shared.infra.RequestLog
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.Period
import java.util.UUID

/** 로그인한 요청의 계정 — [githubLogin] 은 표시용(없으면 null) · [owner] 는 주인(설정의 허용 목록에 있는 계정) */
data class SessionAccount(val accountId: Long, val githubLogin: String?, val owner: Boolean = false)

/** 지금 듣는 계정 세션의 범위 — [allowedGithubIds] = 설정의 허용 목록(GitHub 숫자 id). 비면 로그인 기능이 꺼진 것이라 세션 표를 보지 않는다 */
data class AccountSessions(val allowedGithubIds: Set<Long>) {
    val enabled: Boolean get() = allowedGithubIds.isNotEmpty()

    fun allowedByConfiguration(githubId: Long): Boolean = githubId in allowedGithubIds

    /**
     * 이 계정이 로그인한 채 쓸 수 있는가 — 허용 목록에 있거나 승인됨([status] 가 null 이면 계정 줄이 없다). 로그인 · 요청마다의 확인 · 합치기 안의 재확인이
     * 모두 이것을 부른다. 목록이 상태보다 앞선다 — 어드민에서 실수해도 주인이 잠기지 않는다
     */
    fun permits(githubId: Long, status: AccountStatus?): Boolean = enabled && (allowedByConfiguration(githubId) || status == AccountStatus.APPROVED)

    /** 이 계정이 쓸 수 있는 상태들 — [permits] 가 받는 상태. SQL 의 조건이 같은 판정을 쓰게 한다(비면 어느 상태로도 쓸 수 없다) */
    fun permittedStatuses(githubId: Long): List<AccountStatus> = AccountStatus.entries.filter { status -> permits(githubId, status) }

    companion object {
        val OFF = AccountSessions(emptySet())
    }
}

sealed interface VisitorLookup {
    /** [account] 는 세션 토큰으로 찾았을 때만 — 그때 [visitor] 는 그 계정의 기록 주인이다 */
    data class Found(val visitor: Visitor, val account: SessionAccount? = null) : VisitorLookup
    /** 쿠키 없음 · 꼴이 틀림 · 목록에 없음 · 듣지 않는 세션(만료 · 허용되지 않는 계정 · 로그인 기능 꺼짐) */
    data object Unknown : VisitorLookup
    /** DB 오류로 확인하지 못함 — 새 토큰을 발급하지도 쿠키를 지우지도 않는다 */
    data object Unavailable : VisitorLookup
}

sealed interface SubmitOutcome {
    /** cookieToken: 쿠키로 내보낼 토큰 원문 — 새 방문자면 새로 만든 것, 아는 방문자면 제시된 것(명세 15). newVisitor: 이번에 새로 만들었나 */
    data class Saved(val attempt: StoredAttempt, val cookieToken: String, val newVisitor: Boolean) : SubmitOutcome
    /** 저장할 수 없는 글자(NUL) — 저장소에 닿기 전에 거절한다(명세 15) */
    data object InvalidInput : SubmitOutcome
    data object AnswerTooLong : SubmitOutcome
    data object DailyLimitReached : SubmitOutcome
    /** 쓴 글의 총량이 상한에 닿음 — 지우기 전에는 새 글을 저장하지 않는다 */
    data object RecordFull : SubmitOutcome
    /** 같은 시도 번호를 다른 방문자가 이미 씀 */
    data object AttemptIdTaken : SubmitOutcome
    /** 모르는 방문자(쿠키 없음 · 모르는 토큰)의 첫 답인데 새 방문자 발급의 상한에 닿음 — 저장하지 않고 토큰도 만들지 않는다(명세 18.2) */
    data object NewVisitorRateLimited : SubmitOutcome
    data object StorageUnavailable : SubmitOutcome
}

sealed interface GradeOutcome {
    data class Graded(val attempt: StoredAttempt) : GradeOutcome
    data object AttemptNotFound : GradeOutcome
    /** 학습 흐름(S3b)의 시도 — 채점은 확정(`POST /api/study/confirmations`)으로만(고침 1 의 2) */
    data object StudyAttempt : GradeOutcome
    data object VisitorUnknown : GradeOutcome
    data object StorageUnavailable : GradeOutcome
}

/** [readingMarks] = 지금 "읽음"인 서로 다른 주제의 수 */
sealed interface CountOutcome {
    data class Counted(val attempts: Int, val readingMarks: Int = 0) : CountOutcome
    data object StorageUnavailable : CountOutcome
}

/** [readingMarks] = 지우기 전에 지금 "읽음"이던 서로 다른 주제의 수 · [visitorId] = 지운 방문자 줄의 DB 번호(쿠키로 쓸 수 있는 값이 아니다 · 모르는 방문자면 null) */
sealed interface DeleteOutcome {
    data class Deleted(val attempts: Int, val readingMarks: Int = 0, val visitorId: Long? = null) : DeleteOutcome
    data object StorageUnavailable : DeleteOutcome
}

/** 읽음 표시를 낸 결과 */
sealed interface ReadingOutcome {
    /** 새 표시를 넣음 — [cookieToken]: 쿠키로 내보낼 토큰 원문(새 방문자면 새로 만든 것, 아는 방문자면 제시된 것) */
    data class Saved(val read: Boolean, val markedAt: Instant, val cookieToken: String, val newVisitor: Boolean) : ReadingOutcome
    /** 이미 그 상태 — 넣지 않음(방문자를 만들지도 않는다). [markedAt] 은 그 상태를 만든 표시의 시각(표시가 없으면 null) */
    data class Unchanged(val read: Boolean, val markedAt: Instant?) : ReadingOutcome
    data object DailyLimitReached : ReadingOutcome
    /** 모르는 방문자의 첫 읽음인데 새 방문자 발급의 상한에 닿음 — 저장하지 않고 토큰도 만들지 않는다 */
    data object NewVisitorRateLimited : ReadingOutcome
    data object StorageUnavailable : ReadingOutcome
}

/** 예측 · 대조를 낸 결과(단계 학습 S3a) */
sealed interface StudyWriteOutcome {
    /** 저장됨(새로 · 같은 번호의 재전송 · 이미 낸 절) — [records] 는 그 뒤의 그 주제 기록 · [cookieToken] 은 쿠키로 내보낼 토큰 원문 */
    data class Stored(val records: StudyTopicRecords, val result: StudyWriteResult, val cookieToken: String) : StudyWriteOutcome
    data object IdTaken : StudyWriteOutcome
    data object NotCurrent : StudyWriteOutcome
    data object DailyLimitReached : StudyWriteOutcome
    /** 쓴 글의 총량이 상한에 닿음 */
    data object RecordFull : StudyWriteOutcome
    /** 모르는 방문자의 첫 예측인데 새 방문자 발급의 상한에 닿음 — 저장하지 않고 토큰도 만들지 않는다 */
    data object NewVisitorRateLimited : StudyWriteOutcome
    data object StorageUnavailable : StudyWriteOutcome
}

/** 한 방문자(번호)의 그 주제 예측 · 대조 */
data class VisitorStudyRecords(val visitorId: Long, val records: StudyTopicRecords)

/** 방문자의 시도 목록 — 모르는 방문자는 빈 목록 */
sealed interface AttemptsOutcome {
    data class Listed(val attempts: List<AttemptSummary>) : AttemptsOutcome
    data object StorageUnavailable : AttemptsOutcome
}

/** 방문자의 기록 읽기(명세 15 · 18.2) — 읽음 / 방문자 없음(쿠키 없음 · 모르는 토큰, 방문자를 만들지 않는다) / 저장소 사용 불가 */
sealed interface VisitorRead<out T> {
    data class Read<T>(val value: T) : VisitorRead<T>
    data object NoVisitor : VisitorRead<Nothing>
    data object StorageUnavailable : VisitorRead<Nothing>
}

/**
 * 학습 기록의 히스토리가 읽는 것 — [visitorLabel] = 서버가 쥔 토큰 해시의 앞 [StudyProgressService.VISITOR_LABEL_CHARS] 자(토큰 · 해시 전체는 싣지 않는다 ·
 * 방문자 ID 는 1 · 2 · … 로 느는 수라 방문자 수가 드러나 쓰지 않는다), [questions] = 질문 하나로 접은 시도와 그 마지막 채점된 시도의 낸 시각,
 * [days] = 기간 안의 (한국 날짜, 주제)마다의 수
 */
data class LearningHistoryRecords(
    val visitorLabel: String,
    val questions: List<GradedQuestionAttempts>,
    val days: List<TopicDayAttempts>,
    /** 지금 "읽음"인 주제와 그 표시의 시각(기간을 거르지 않는다 — 끝낸 주제 · 이어서 공부도 쓴다) */
    val readingMarks: List<ReadingMark>,
)

/** 오늘의 복습(S4)이 읽는 것 — 방문자 · 최근 시도(본문 없이 · 낸 시각 차례) · 복습 기록 */
data class ReviewReading(val visitorId: Long, val attempts: List<AttemptSummary>, val review: ReviewRecords)

/** 방문자의 시도 하나 — [attempt] 는 없거나 남의 것이면 null */
data class VisitorAttempt(val visitorId: Long, val attempt: StoredAttempt?)

/** 진행을 아는 채팅이 읽는 것 — 시도 요약으로 세운 [plan] 과 그것이 고른 시도들(답 본문 포함) */
data class LearnerTopicRead<T>(val plan: T, val answers: List<StoredAttempt>)

/** 학습 경로의 상태가 읽는 것 — 질문 하나로 접은 시도와 지금 "읽음"인 주제 */
data class LearningRecords(val questions: List<QuestionAttempts>, val readingMarks: List<ReadingMark>)

sealed interface PurgeOutcome {
    /** remaining: 한 실행의 총량 상한에서 멈춰 아직 남은 수(다 지웠으면 0) */
    data class Purged(val visitors: Int, val remaining: Int) : PurgeOutcome
    data object Failed : PurgeOutcome
}

/** 방문자 식별과 공부 기록(명세 2.1 · 2.2 · 11.2). 시각은 주입한 시계, 날짜는 한국 시각 */
class StudyProgressService(
    private val records: ProgressRecords,
    private val clock: Clock,
    private val requestLog: RequestLog,
    /** 보관 삭제의 한 묶음(명세 15 — 기본 500) */
    private val purgeBatchSize: Int = PURGE_BATCH_SIZE,
    /** 보관 삭제 한 실행의 총량 상한(명세 15) */
    private val purgeMaxPerRun: Int = PURGE_MAX_PER_RUN,
    /** 지금 듣는 계정 세션 — 기본은 로그인 기능 꺼짐 */
    private val accountSessions: AccountSessions = AccountSessions.OFF,
    private val issueToken: () -> String = { VisitorToken.issue() },
) {
    companion object {
        const val ANSWER_MAX_CHARS = 4_000
        const val DAILY_ATTEMPT_LIMIT = 1_000
        val RETENTION: Period = Period.ofYears(1)
        const val PURGE_BATCH_SIZE = 500
        /** 한 실행의 총량 상한 — 넘는 만큼은 다음 날의 실행이 이어 지운다 */
        const val PURGE_MAX_PER_RUN = 50_000
        /** 화면에 내는 방문자 표시의 길이 */
        const val VISITOR_LABEL_CHARS = 6
        /** 방문자 하나가 한국 날짜 하루에 남기는 읽음 표시(읽음 · 취소 모두)의 상한 */
        const val DAILY_READING_MARK_LIMIT = 300
        /** 방문자 하나가 한국 날짜 하루에 내는 예측 · 대조(모든 주제를 함께 센다)의 상한 — 갈래마다 따로 */
        const val DAILY_PREDICTION_LIMIT = 300
        const val DAILY_CONTRAST_LIMIT = 300
        /** 인출(S3b)의 하루 상한 — 힌트 칸 · 확정한 학습 시도 · 연결 쓰기의 줄(답 · 포기는 [DAILY_ATTEMPT_LIMIT] 을 위키와 함께 쓴다) */
        const val DAILY_HINT_LIMIT = 300
        const val DAILY_CONFIRMATION_LIMIT = 300
        const val DAILY_CONNECTION_LIMIT = 300
        /**
         * 세션의 수명과 연장의 문턱 — 만료까지 문턱보다 적게 남았을 때만 늘려 세션 줄의 쓰기는 하루에 많아야 한 번이다.
         * 그래서 마지막으로 쓴 때부터 적어도 30일, 많아야 31일 뒤에 풀린다
         */
        val SESSION_LIFETIME: Duration = Duration.ofDays(31)
        val SESSION_EXTEND_BELOW: Duration = Duration.ofDays(30)
    }

    private fun today() = ReviewSchedule.dateOf(clock.instant())

    /** 저장소 오류의 로그 — 예외의 문구는 싣지 않는다(SQL 오류 문구에 값이 섞여 나올 수 있다). 종류만 */
    private fun logStorageFailure(requestId: String, action: String, error: DataAccessException) =
        requestLog.log(requestId, "progress $action failed: ${error.javaClass.simpleName}", "error")

    /**
     * 쿠키의 토큰으로 방문자를 찾는다 — 읽기만 하는 요청은 방문자를 만들지 않는다.
     * 한국 날짜가 바뀐 뒤의 첫 식별에서만 마지막 방문을 갱신하고, 그 실패는 요청을 막지 않는다.
     * 익명 꼴은 방문자 표로만, 세션 꼴은 세션 표로만 찾는다.
     */
    fun identify(requestId: String, presentedToken: String?): VisitorLookup {
        if (presentedToken == null) return VisitorLookup.Unknown
        val found = try {
            when (VisitorToken.kindOf(presentedToken)) {
                VisitorTokenKind.MALFORMED -> null
                VisitorTokenKind.ANONYMOUS -> records.findVisitor(VisitorToken.hash(presentedToken))?.let { VisitorLookup.Found(it) }
                VisitorTokenKind.SESSION -> findSession(requestId, VisitorToken.hash(presentedToken))
            }
        } catch (error: DataAccessException) {
            logStorageFailure(requestId, "identify", error)
            return VisitorLookup.Unavailable
        } ?: return VisitorLookup.Unknown
        val today = today()
        if (!found.visitor.lastVisitOn.isBefore(today)) return found
        return try {
            records.touchVisit(found.visitor.id, today)
            found.copy(visitor = found.visitor.copy(lastVisitOn = today))
        } catch (error: DataAccessException) {
            logStorageFailure(requestId, "touch visit", error)
            found
        }
    }

    /** 세션 토큰의 계정과 그 기록 주인 — 로그인 기능이 꺼져 있으면 저장소에 묻지 않고, 허용되지 않는 계정이면 null. 연장의 실패는 요청을 막지 않는다 */
    private fun findSession(requestId: String, tokenHash: String): VisitorLookup.Found? {
        if (!accountSessions.enabled) return null
        val now = clock.instant()
        val session = records.findSessionVisitor(tokenHash, now) ?: return null
        if (!accountSessions.permits(session.githubId, session.status)) return null
        val extendBefore = now.plus(SESSION_EXTEND_BELOW)
        if (session.expiresAt.isBefore(extendBefore)) {
            try {
                records.extendSession(tokenHash, now.plus(SESSION_LIFETIME), extendBefore)
            } catch (error: DataAccessException) {
                logStorageFailure(requestId, "extend session", error)
            }
        }
        return VisitorLookup.Found(session.visitor, SessionAccount(session.accountId, session.githubLogin, accountSessions.allowedByConfiguration(session.githubId)))
    }

    /**
     * 답을 덧붙인다. 입력 검사(NUL · 길이)가 먼저(저장소 · 토큰 발급에 닿기 전), 모르는 방문자면 여기서 처음 토큰을 발급하고
     * 방문자 줄과 시도를 한 묶음으로 넣는다(명세 15 — 시도가 저장되지 않으면 방문자 줄도 남지 않는다).
     * 확인 불가(DB 오류)면 발급하지 않는다. 로그에는 주제 · 질문 번호 · 길이 · 결과만 — 답의 본문 · 토큰은 쓰지 않는다.
     * [admitNewVisitor] 는 모르는 방문자로 확인된 뒤에만 부른다(새 방문자 발급의 상한 — 아는 방문자 · 확인 불가는 세지 않는다).
     * 받은 칸은 방문자 줄이 실제로 만들어졌을 때만 쓴다 — 첫 답이 저장되지 않으면(이미 쓰인 시도 번호 · DB 오류) [releaseNewVisitor] 로 돌려준다(명세 20).
     */
    fun submitAnswer(
        requestId: String,
        presentedToken: String?,
        submission: AnswerSubmission,
        admitNewVisitor: () -> Boolean = { true },
        releaseNewVisitor: () -> Unit = {},
    ): SubmitOutcome {
        val subject = "topic=${submission.topicPath} question=${submission.questionNumber}"
        val length = submission.answer.codePointCount(0, submission.answer.length)
        // PostgreSQL 의 글 칸은 NUL 을 담지 못한다 — 저장소 장애가 아니라 잘못된 입력이다(그래서 ERROR 로 남기지 않는다)
        val textFields = listOf(submission.answer, submission.topicPath, submission.contentSha, submission.questionHash)
        if (textFields.any { it.contains('\u0000') }) {
            requestLog.log(requestId, "progress answer rejected(invalid input: NUL) question=${submission.questionNumber} length=$length", "warning")
            return SubmitOutcome.InvalidInput
        }
        if (length > ANSWER_MAX_CHARS) {
            requestLog.log(requestId, "progress answer rejected(too long) $subject length=$length", "warning")
            return SubmitOutcome.AnswerTooLong
        }
        val now = clock.instant()
        val today = ReviewSchedule.dateOf(now)
        try {
            val visitor = when (val lookup = identify(requestId, presentedToken)) {
                is VisitorLookup.Found -> lookup.visitor
                VisitorLookup.Unavailable -> return SubmitOutcome.StorageUnavailable
                VisitorLookup.Unknown -> {
                    if (!admitNewVisitor()) {
                        requestLog.log(requestId, "progress answer rejected(new visitor rate limited) $subject length=$length", "warning")
                        return SubmitOutcome.NewVisitorRateLimited
                    }
                    val token = issueToken()
                    val stored = try {
                        records.recordFirstAttempt(VisitorToken.hash(token), today, submission, now)
                    } catch (error: DataAccessException) {
                        releaseNewVisitor()
                        throw error
                    }
                    if (stored == null) {
                        releaseNewVisitor()
                        requestLog.log(requestId, "progress answer rejected(attempt id taken) $subject newVisitor=true", "warning")
                        return SubmitOutcome.AttemptIdTaken
                    }
                    requestLog.log(requestId, "progress answer saved $subject length=$length newVisitor=true")
                    return SubmitOutcome.Saved(stored, token, newVisitor = true)
                }
            }
            val cookieToken = presentedToken!!      // Found 는 꼴이 맞는 제시된 토큰에서만 나온다
            // 단순화: 세고 나서 넣는다(원자적이 아니다) — 한 방문자의 요청이 동시에 몰리면 상한을 그 동시 수만큼 넘길 수 있다(1,000 에 몇 건).
            // 정확히 막아야 하면 방문자 줄을 잠그고(SELECT ... FOR UPDATE) 세기와 넣기를 한 트랜잭션으로 묶는다.
            val dayStart = today.atStartOfDay(ReviewSchedule.ZONE).toInstant()
            val dayEnd = today.plusDays(1).atStartOfDay(ReviewSchedule.ZONE).toInstant()
            if (records.countAttemptsBetween(visitor.id, dayStart, dayEnd) >= DAILY_ATTEMPT_LIMIT) {
                // 상한에 닿은 뒤에도 이미 저장한 시도의 재전송(두 번 눌림)은 처음 결과를 돌려준다
                records.findAttempt(visitor.id, submission.attemptId)?.let { return SubmitOutcome.Saved(it, cookieToken, newVisitor = false) }
                requestLog.log(requestId, "progress answer rejected(daily limit) $subject length=$length", "warning")
                return SubmitOutcome.DailyLimitReached
            }
            val stored = records.recordAttempt(visitor.id, submission, now)
            if (stored == null) {
                requestLog.log(requestId, "progress answer rejected(attempt id taken) $subject", "warning")
                return SubmitOutcome.AttemptIdTaken
            }
            requestLog.log(requestId, "progress answer saved $subject length=$length newVisitor=false")
            return SubmitOutcome.Saved(stored, cookieToken, newVisitor = false)
        } catch (_: RecordFull) {
            requestLog.log(requestId, "progress answer rejected(record full) $subject length=$length", "warning")
            return SubmitOutcome.RecordFull
        } catch (error: DataAccessException) {
            logStorageFailure(requestId, "submit answer($subject)", error)
            return SubmitOutcome.StorageUnavailable
        }
    }

    /**
     * 읽음 표시를 덧붙인다(⑩ S4 조각 2) — 주제가 경로의 읽을 주제인지는 부르는 쪽이 먼저 본다.
     * 아는 방문자: 저장소가 방문자 줄을 잠근 채 같은 상태면 넣지 않고, 그날(한국 날짜)의 표시가 [DAILY_READING_MARK_LIMIT] 에 닿았으면 넣지 않는다.
     * 모르는 방문자(쿠키 없음 · 모르는 토큰): "읽음"이면 첫 답과 같은 길로 방문자를 만든다 — [admitNewVisitor] 의 칸을 받은 뒤 방문자 줄과 표시를
     * 한 묶음으로 넣고, 저장하지 못하면 [releaseNewVisitor] 로 칸을 돌려준다. "안 읽음"이면 이미 그 상태라 아무것도 만들지 않는다.
     * 확인 불가(DB 오류)면 발급하지 않는다. 로그에는 주제 · 상태 · 결과만 — 토큰은 쓰지 않는다.
     */
    fun markReading(
        requestId: String,
        presentedToken: String?,
        topicPath: String,
        read: Boolean,
        admitNewVisitor: () -> Boolean = { true },
        releaseNewVisitor: () -> Unit = {},
    ): ReadingOutcome {
        val subject = "topic=$topicPath read=$read"
        val now = clock.instant()
        val today = ReviewSchedule.dateOf(now)
        try {
            val visitor = when (val lookup = identify(requestId, presentedToken)) {
                is VisitorLookup.Found -> lookup.visitor
                VisitorLookup.Unavailable -> return ReadingOutcome.StorageUnavailable
                VisitorLookup.Unknown -> {
                    if (!read) {
                        requestLog.log(requestId, "progress reading mark unchanged(no visitor) $subject")
                        return ReadingOutcome.Unchanged(false, null)
                    }
                    if (!admitNewVisitor()) {
                        requestLog.log(requestId, "progress reading mark rejected(new visitor rate limited) $subject", "warning")
                        return ReadingOutcome.NewVisitorRateLimited
                    }
                    val token = issueToken()
                    val markedAt = try {
                        records.recordFirstReadingMark(VisitorToken.hash(token), today, topicPath, now)
                    } catch (error: DataAccessException) {
                        releaseNewVisitor()
                        throw error
                    }
                    requestLog.log(requestId, "progress reading mark saved $subject newVisitor=true")
                    return ReadingOutcome.Saved(true, markedAt, token, newVisitor = true)
                }
            }
            val dayStart = today.atStartOfDay(ReviewSchedule.ZONE).toInstant()
            val dayEnd = today.plusDays(1).atStartOfDay(ReviewSchedule.ZONE).toInstant()
            return when (val written = records.recordReadingMark(visitor.id, topicPath, read, now, dayStart, dayEnd, DAILY_READING_MARK_LIMIT)) {
                is ReadingMarkWrite.Saved -> {
                    requestLog.log(requestId, "progress reading mark saved $subject newVisitor=false")
                    ReadingOutcome.Saved(read, written.markedAt, presentedToken!!, newVisitor = false)     // Found 는 꼴이 맞는 제시된 토큰에서만 나온다
                }
                is ReadingMarkWrite.Unchanged -> {
                    requestLog.log(requestId, "progress reading mark unchanged $subject")
                    ReadingOutcome.Unchanged(read, written.markedAt)
                }
                ReadingMarkWrite.DailyLimitReached -> {
                    requestLog.log(requestId, "progress reading mark rejected(daily limit) $subject", "warning")
                    ReadingOutcome.DailyLimitReached
                }
            }
        } catch (error: DataAccessException) {
            logStorageFailure(requestId, "reading mark($subject)", error)
            return ReadingOutcome.StorageUnavailable
        }
    }

    // ── 단계 학습(S3a)의 예측 · 대조 ──────────────────────────

    /** 이 방문자의 그 주제 예측 · 대조 — 방문자를 만들지 않는다. DB 오류는 결과로 */
    fun studyRecords(requestId: String, presentedToken: String?, topicPath: String): VisitorRead<StudyTopicRecords> =
        readFor(requestId, presentedToken, "list study records") { visitor -> records.studyRecordsOf(visitor.id, topicPath) }

    /** 학습 채팅의 재료 — 그 방문자의 번호와 그 주제의 예측 · 대조(기록 키가 방문자에 묶인다 — 고침 3 의 1). 방문자를 만들지 않는다 */
    fun visitorStudyRecords(requestId: String, presentedToken: String?, topicPath: String): VisitorRead<VisitorStudyRecords> =
        readFor(requestId, presentedToken, "list study records") { visitor -> VisitorStudyRecords(visitor.id, records.studyRecordsOf(visitor.id, topicPath)) }

    /** 그날(한국 날짜)의 시작과 끝 */
    fun dayOf(now: Instant): Pair<Instant, Instant> {
        val today = ReviewSchedule.dateOf(now)
        return today.atStartOfDay(ReviewSchedule.ZONE).toInstant() to today.plusDays(1).atStartOfDay(ReviewSchedule.ZONE).toInstant()
    }

    private fun outcomeOf(written: StudyWrite, cookieToken: String): StudyWriteOutcome = when (written) {
        is StudyWrite.Stored -> StudyWriteOutcome.Stored(written.records, written.result, cookieToken)
        StudyWrite.IdTaken -> StudyWriteOutcome.IdTaken
        StudyWrite.NotCurrent -> StudyWriteOutcome.NotCurrent
        StudyWrite.DailyLimitReached -> StudyWriteOutcome.DailyLimitReached
    }

    /** 로그의 낱말 — 결과의 갈래만(학습자의 글 · 토큰은 싣지 않는다) */
    private fun wordOf(outcome: StudyWriteOutcome): String = when (outcome) {
        is StudyWriteOutcome.Stored -> outcome.result.name.lowercase()
        StudyWriteOutcome.IdTaken -> "rejected(id taken)"
        StudyWriteOutcome.NotCurrent -> "rejected(not current)"
        StudyWriteOutcome.DailyLimitReached -> "rejected(daily limit)"
        StudyWriteOutcome.RecordFull -> "rejected(record full)"
        StudyWriteOutcome.NewVisitorRateLimited -> "rejected(new visitor rate limited)"
        StudyWriteOutcome.StorageUnavailable -> "unavailable"
    }

    private fun logStudyWrite(requestId: String, what: String, subject: String, outcome: StudyWriteOutcome, newVisitor: Boolean) =
        requestLog.log(requestId, "progress $what ${wordOf(outcome)} $subject newVisitor=$newVisitor",
            if (outcome is StudyWriteOutcome.Stored) "info" else "warning")

    /**
     * 예측을 덧붙인다 — 입력 · 절의 존재는 부르는 쪽이 먼저 본다. [isCurrent] = "이 기록이면 그 절이 지금 PREDICT 인가"(저장소가 잠금 아래에서 부른다).
     * 아는 방문자: 저장소의 묶음(방문자 줄 잠금 → 같은 번호 → 남의 번호 → 이미 낸 절 → 지금 상태 → 그날의 수 → 넣기).
     * 모르는 방문자(쿠키 없음 · 모르는 토큰): 빈 기록으로 지금 PREDICT 가 아니면 만들지 않고 거절 → [admitNewVisitor] 의 칸 → 방문자 줄과 예측을 한 묶음으로
     * (남의 번호면 되돌리고 칸을 돌려준다 · DB 오류도 칸을 돌려준다 — 퀴즈의 첫 답과 같은 길). 확인 불가(DB 오류)면 발급하지 않는다.
     * 로그에는 주제 · 절 id · 길이 · 결과만
     */
    fun submitPrediction(
        requestId: String, presentedToken: String?, prediction: StudyPrediction, isCurrent: (StudyTopicRecords) -> Boolean,
        admitNewVisitor: () -> Boolean = { true }, releaseNewVisitor: () -> Unit = {},
    ): StudyWriteOutcome {
        val subject = "topic=${prediction.topicPath} section=${prediction.sectionId} length=${prediction.text.codePointCount(0, prediction.text.length)}"
        val (dayStart, dayEnd) = dayOf(prediction.submittedAt)
        try {
            val visitor = when (val lookup = identify(requestId, presentedToken)) {
                is VisitorLookup.Found -> lookup.visitor
                VisitorLookup.Unavailable -> return StudyWriteOutcome.StorageUnavailable
                VisitorLookup.Unknown -> {
                    val outcome = when {
                        !isCurrent(StudyTopicRecords.EMPTY) -> StudyWriteOutcome.NotCurrent
                        !admitNewVisitor() -> StudyWriteOutcome.NewVisitorRateLimited
                        else -> {
                            val token = issueToken()
                            val stored = try {
                                records.recordFirstPrediction(VisitorToken.hash(token), ReviewSchedule.dateOf(prediction.submittedAt), prediction)
                            } catch (error: DataAccessException) {
                                releaseNewVisitor()
                                throw error
                            }
                            if (stored == null) releaseNewVisitor()
                            stored?.let { StudyWriteOutcome.Stored(it, StudyWriteResult.SAVED, token) } ?: StudyWriteOutcome.IdTaken
                        }
                    }
                    logStudyWrite(requestId, "prediction", subject, outcome, newVisitor = true)
                    return outcome
                }
            }
            val written = records.recordPrediction(visitor.id, prediction, isCurrent, dayStart, dayEnd, DAILY_PREDICTION_LIMIT)
            return outcomeOf(written, presentedToken!!).also { logStudyWrite(requestId, "prediction", subject, it, newVisitor = false) }    // Found 는 꼴이 맞는 제시된 토큰에서만
        } catch (_: RecordFull) {
            return StudyWriteOutcome.RecordFull.also { logStudyWrite(requestId, "prediction", subject, it, newVisitor = false) }
        } catch (error: DataAccessException) {
            logStorageFailure(requestId, "prediction($subject)", error)
            return StudyWriteOutcome.StorageUnavailable
        }
    }

    /**
     * 대조를 덧붙인다 — [isCurrent] = "이 기록이면 그 절이 지금 CONTRAST 인가". 모르는 방문자는 예측이 없어 대조할 절이 없다 — 방문자를 만들지 않고 거절.
     * 묶음 · 차례는 [submitPrediction] 의 아는 방문자와 같다. 로그에는 주제 · 절 id · 갈래 · 길이 · 결과만.
     * [onSaved] 는 새로 넣었을 때 같은 묶음 안에서 불린다([ProgressRecords.recordContrast] — 보고 T6a ①)
     */
    fun submitContrast(
        requestId: String, presentedToken: String?, contrast: StudyContrast, isCurrent: (StudyTopicRecords) -> Boolean,
        onSaved: (StudyTopicRecords, StudyTopicRecords, (TopicReport) -> TopicReportWrite) -> Unit = { _, _, _ -> },
    ): StudyWriteOutcome {
        val subject = "topic=${contrast.topicPath} section=${contrast.sectionId} verdict=${contrast.verdict} " +
            "length=${contrast.explanation?.let { it.codePointCount(0, it.length) } ?: 0}"
        val (dayStart, dayEnd) = dayOf(contrast.submittedAt)
        try {
            val visitor = when (val lookup = identify(requestId, presentedToken)) {
                is VisitorLookup.Found -> lookup.visitor
                VisitorLookup.Unavailable -> return StudyWriteOutcome.StorageUnavailable
                VisitorLookup.Unknown -> return StudyWriteOutcome.NotCurrent.also { logStudyWrite(requestId, "contrast", subject, it, newVisitor = false) }
            }
            val written = records.recordContrast(visitor.id, contrast, isCurrent, dayStart, dayEnd, DAILY_CONTRAST_LIMIT, onSaved)
            return outcomeOf(written, presentedToken!!).also { logStudyWrite(requestId, "contrast", subject, it, newVisitor = false) }
        } catch (_: RecordFull) {
            return StudyWriteOutcome.RecordFull.also { logStudyWrite(requestId, "contrast", subject, it, newVisitor = false) }
        } catch (error: DataAccessException) {
            logStorageFailure(requestId, "contrast($subject)", error)
            return StudyWriteOutcome.StorageUnavailable
        }
    }

    /** 이 방문자의 그 학습 시도(S3b) — 방문자는 [identify] 로 이미 찾은 것. DataAccessException 은 부르는 쪽이 503 으로 */
    fun studyAttemptOf(visitorId: Long, attemptId: UUID): StudyAttemptRecord? = records.studyAttemptOf(visitorId, attemptId)

    /** 인출(S3b)의 쓰기 묶음([ProgressRecords.inStudyLock]) — 판정은 부르는 쪽이 잠금 아래의 기록으로. DataAccessException 은 부르는 쪽이 503 으로 */
    fun <T> inStudyLock(visitorId: Long, topicPath: String, work: (StudyRetrieveSession) -> T): T = records.inStudyLock(visitorId, topicPath, work)

    /**
     * 오늘의 복습(S4)이 읽는 것 — 가장 최근 시도 [attemptLimit] 줄까지(채점 없는 복습 시도는 빠진다 — 본문 없이)와 그날([now] 의 한국 날짜)의 복습 기록.
     * 쿠키 없음 · 모르는 토큰은 방문자 없음(만들지 않는다)
     */
    fun reviewReading(requestId: String, presentedToken: String?, attemptLimit: Int, now: Instant): VisitorRead<ReviewReading> =
        readFor(requestId, presentedToken, "list review records") { visitor -> reviewReadingOf(visitor.id, attemptLimit, now) }

    /** 이 방문자의 그날 복습 기록만(복습의 확정 · 채점 · 제안이 그 시도를 찾는다) — DataAccessException 은 부르는 쪽이 장애로 */
    fun reviewRecordsOf(visitorId: Long, now: Instant): ReviewRecords {
        val (dayStart, dayEnd) = dayOf(now)
        return records.reviewRecordsOf(visitorId, dayStart, dayEnd)
    }

    /** [reviewReading] 의 방문자를 이미 찾은 쪽(POST · 새 절의 잠금) — DataAccessException 은 부르는 쪽이 장애로 */
    fun reviewReadingOf(visitorId: Long, attemptLimit: Int, now: Instant): ReviewReading {
        val (dayStart, dayEnd) = dayOf(now)
        return ReviewReading(visitorId, records.recentAttemptsOf(visitorId, attemptLimit), records.reviewRecordsOf(visitorId, dayStart, dayEnd))
    }

    /** 방문자의 시도 목록(낸 시각 차례) — 쿠키 없음 · 모르는 토큰은 빈 목록이고 방문자를 만들지 않는다. DB 오류는 결과로(명세 15) */
    fun attempts(requestId: String, presentedToken: String?): AttemptsOutcome {
        val visitor = when (val lookup = identify(requestId, presentedToken)) {
            is VisitorLookup.Found -> lookup.visitor
            VisitorLookup.Unknown -> return AttemptsOutcome.Listed(emptyList())
            VisitorLookup.Unavailable -> return AttemptsOutcome.StorageUnavailable
        }
        return try {
            AttemptsOutcome.Listed(records.attemptsOf(visitor.id))
        } catch (error: DataAccessException) {
            logStorageFailure(requestId, "list attempts", error)
            AttemptsOutcome.StorageUnavailable
        }
    }

    /** 쿠키의 방문자로 [work] 를 읽는다 — 방문자를 만들지 않고, DB 오류는 결과로(명세 15) */
    private fun <T> readFor(requestId: String, presentedToken: String?, action: String, work: (Visitor) -> T): VisitorRead<T> {
        val visitor = when (val lookup = identify(requestId, presentedToken)) {
            is VisitorLookup.Found -> lookup.visitor
            VisitorLookup.Unknown -> return VisitorRead.NoVisitor
            VisitorLookup.Unavailable -> return VisitorRead.StorageUnavailable
        }
        return try {
            VisitorRead.Read(work(visitor))
        } catch (error: DataAccessException) {
            logStorageFailure(requestId, action, error)
            VisitorRead.StorageUnavailable
        }
    }

    /** 그 주제의 시도만(본문 없이, 낸 시각 차례) — 질문 목록의 상태 계산(명세 18.2) */
    fun attemptsOfTopic(requestId: String, presentedToken: String?, topicPath: String): VisitorRead<List<AttemptSummary>> =
        readFor(requestId, presentedToken, "list topic attempts") { visitor -> records.attemptsOfTopic(visitor.id, topicPath) }

    /** 그 질문 하나의 최근 시도 [QUESTION_ANSWERS]개(답 본문 포함, 낸 시각 차례) — 다시 보기(명세 16 · 18.1) */
    fun attemptsOfQuestion(requestId: String, presentedToken: String?, topicPath: String, questionNumber: Int): VisitorRead<List<StoredAttempt>> =
        readFor(requestId, presentedToken, "list question attempts") { visitor -> records.attemptsOfQuestion(visitor.id, topicPath, questionNumber) }

    /** 이 방문자의 그 시도(없거나 남의 것이면 null) — 이미 저장된 시도의 재전송을 판 확인보다 먼저 알아보는 데 쓴다(명세 20) */
    fun ownAttempt(requestId: String, presentedToken: String?, attemptId: UUID): VisitorRead<StoredAttempt?> =
        readFor(requestId, presentedToken, "find attempt") { visitor -> records.findAttempt(visitor.id, attemptId) }

    /**
     * 이 방문자의 그 시도와 방문자 번호(채점 의견 — 하루 한도를 방문자마다 센다). 시도가 없거나 남의 것이면 [VisitorAttempt.attempt] 가 null
     * (없는 시도와 남의 시도는 같은 조회 한 번 — 가를 수 없다). 방문자를 만들지 않는다
     */
    fun visitorAttempt(requestId: String, presentedToken: String?, attemptId: UUID): VisitorRead<VisitorAttempt> =
        readFor(requestId, presentedToken, "find attempt") { visitor -> VisitorAttempt(visitor.id, records.findAttempt(visitor.id, attemptId)) }

    /**
     * 진행을 아는 채팅의 재료(⑩ S4 조각 3) — 한 번의 식별로 그 주제의 시도(본문 없이)를 읽고, [plan] 이 그것으로 고른 시도 번호들의 답 본문을 한 번의 조회로 읽는다
     * (본문은 고른 시도의 것만 — 명세 16). [plan] 이 null 이면(재료를 더 읽지 못함) 본문을 읽지 않고 [LearnerTopicRead] 도 null. 방문자를 만들지 않는다
     */
    fun <T : Any> learnerTopicRecords(
        requestId: String, presentedToken: String?, topicPath: String, plan: (List<AttemptSummary>) -> Pair<T, Collection<UUID>>?,
    ): VisitorRead<LearnerTopicRead<T>?> =
        readFor(requestId, presentedToken, "list learner topic records") { visitor ->
            plan(records.attemptsOfTopic(visitor.id, topicPath))?.let { (planned, attemptIds) ->
                LearnerTopicRead(planned, if (attemptIds.isEmpty()) emptyList() else records.answersOf(visitor.id, attemptIds))
            }
        }

    /** 시도 번호들의 채점 의견(시도 번호 → 의견) — 소유는 부르는 쪽이 이미 본 번호만 넘긴다. 빈 목록이면 저장소에 닿지 않는다. DB 오류면 null(로그) */
    fun opinionsOf(requestId: String, attemptIds: Collection<UUID>): Map<UUID, QuizOpinion>? {
        if (attemptIds.isEmpty()) return emptyMap()
        return try {
            records.opinionsOf(attemptIds).associateBy { it.attemptId }
        } catch (error: DataAccessException) {
            logStorageFailure(requestId, "list opinions", error)
            null
        }
    }

    /** 채점 의견을 한 번 넣는다 — 넣었으면 참, 이미 있었으면 거짓(처음 것이 남는다), DB 오류면 null(로그 — 글자는 싣지 않는다) */
    fun recordOpinion(requestId: String, opinion: QuizOpinion): Boolean? =
        try {
            records.recordOpinion(opinion)
        } catch (error: DataAccessException) {
            logStorageFailure(requestId, "record opinion", error)
            null
        }

    /**
     * 가장 최근 기존 질문 시도 [limit] 줄까지(본문 없이, 낸 시각 차례) — 위키의 복습 목록(명세 18.2). 새 질문의 줄은 창을 세기 전에 빠진다 —
     * 음수 번호를 빼는 자리는 위키 쪽 읽기의 여기 한 곳(조각 5 의 계약(새 질문 N) 고침 1 의 2 — 오늘의 복습은 [reviewReadingOf] 로 새 질문의 줄도 읽는다)
     */
    fun recentAttempts(requestId: String, presentedToken: String?, limit: Int): VisitorRead<List<AttemptSummary>> =
        readFor(requestId, presentedToken, "list recent attempts") { visitor -> records.recentAttemptsOf(visitor.id, limit, existingQuestionsOnly = true) }

    /** 질문 하나로 접은 시도 [limit] 줄까지(본문 없이) — 학습 경로의 주제 상태 · 이어서 공부 */
    fun questionAttempts(requestId: String, presentedToken: String?, limit: Int): VisitorRead<List<QuestionAttempts>> =
        readFor(requestId, presentedToken, "list question attempts summary") { visitor -> records.questionAttemptsOf(visitor.id, limit) }

    /** 학습 경로의 주제 상태 · 이어서 공부 — 한 번의 식별로 질문 하나로 접은 시도 [limit] 줄까지와 지금 "읽음"인 주제 */
    fun learningRecords(requestId: String, presentedToken: String?, limit: Int): VisitorRead<LearningRecords> =
        readFor(requestId, presentedToken, "list learning records") { visitor ->
            LearningRecords(records.questionAttemptsOf(visitor.id, limit), records.readingMarksOf(visitor.id))
        }

    /**
     * 학습 기록의 히스토리 — 한 번의 식별로 질문 하나로 접은 시도 [questionLimit] 줄까지와 [from, until) 에 낸 시도의 (한국 날짜, 주제)마다의 수를 읽는다.
     * 접은 시도를 먼저 읽는다 — 시도는 덧붙이기만 하므로 뒤에 읽는 날짜별 수에는 접은 줄이 가리키는 시도가 모두 들어 있다
     */
    fun learningHistory(requestId: String, presentedToken: String?, questionLimit: Int, from: Instant, until: Instant): VisitorRead<LearningHistoryRecords> =
        readFor(requestId, presentedToken, "list learning history") { visitor ->
            val questions = records.gradedQuestionAttemptsOf(visitor.id, questionLimit)
            val days = records.topicDayAttemptsOf(visitor.id, from, until)
            val readingMarks = records.readingMarksOf(visitor.id)
            // 식별을 지난 토큰은 꼴이 맞는 제시된 토큰이다(Found 는 그때만 나온다)
            LearningHistoryRecords(VisitorToken.hash(presentedToken!!).take(VISITOR_LABEL_CHARS), questions, days, readingMarks)
        }

    // ── 주제를 끝낼 때의 보고(T6a) ─────────────────────────

    /**
     * 보고 조회의 묶음 — 한 번의 식별로 [work](방문자 번호, 방문자 표지 — 토큰 해시의 앞 [VISITOR_LABEL_CHARS] 자)를 돈다.
     * 방문자를 만들지 않는다. [work] 안의 DB 오류(DataAccessException)는 로그와 [VisitorRead.StorageUnavailable] 로
     */
    fun <T> visitorReports(requestId: String, presentedToken: String?, work: (Long, String) -> T): VisitorRead<T> =
        readFor(requestId, presentedToken, "list topic reports") { visitor ->
            // 식별을 지난 토큰은 꼴이 맞는 제시된 토큰이다(Found 는 그때만 나온다)
            work(visitor.id, VisitorToken.hash(presentedToken!!).take(VISITOR_LABEL_CHARS))
        }

    /** 질문 하나로 접은 시도와 마지막 채점된 시도의 낸 시각(②의 채우기) — 방문자는 이미 찾은 것. DataAccessException 은 부르는 쪽이 */
    fun gradedQuestionAttemptsOf(visitorId: Long, limit: Int): List<GradedQuestionAttempts> = records.gradedQuestionAttemptsOf(visitorId, limit)

    /** 그 주제의 보이는 시도(본문 없이 · 낸 시각 차례 — ②의 수치) — DataAccessException 은 부르는 쪽이 */
    fun topicAttemptsOf(visitorId: Long, topicPath: String): List<AttemptSummary> = records.attemptsOfTopic(visitorId, topicPath)

    /** 이미 있는 ② 보고의 (주제, 판) — DataAccessException 은 부르는 쪽이 */
    fun pathReportKeysOf(visitorId: Long): Set<Pair<String, String>> = records.pathReportKeysOf(visitorId)

    /** ②의 넣기(한 문장) — 넣기 문장의 실패는 결과로 · DB 에 닿지 못하면 DataAccessException */
    fun insertTopicReport(visitorId: Long, report: TopicReport): TopicReportWrite = records.insertTopicReport(visitorId, report)

    /** 이 방문자의 보고 한 쪽 — DataAccessException 은 부르는 쪽이 */
    fun topicReportsOf(visitorId: Long, limit: Int, offset: Int): List<TopicReport> = records.topicReportsOf(visitorId, limit, offset)

    /** 스스로 고른 결과를 그 시도에 덧붙인다 — 모르는 방문자는 만들지 않는다 */
    fun grade(requestId: String, presentedToken: String?, attemptId: UUID, grade: Grade): GradeOutcome {
        val visitor = when (val lookup = identify(requestId, presentedToken)) {
            is VisitorLookup.Found -> lookup.visitor
            VisitorLookup.Unknown -> return GradeOutcome.VisitorUnknown
            VisitorLookup.Unavailable -> return GradeOutcome.StorageUnavailable
        }
        return try {
            // 학습 흐름(round 와 상관없이) · 복습의 시도는 그 흐름에서만 채점한다(S4 고침 2 의 6)
            if (records.isStudyFlowAttempt(visitor.id, attemptId)) {
                requestLog.log(requestId, "progress grade rejected(study attempt)", "warning")
                return GradeOutcome.StudyAttempt
            }
            val graded = records.recordGrade(visitor.id, attemptId, grade, clock.instant())
                ?: return GradeOutcome.AttemptNotFound
            requestLog.log(requestId, "progress graded topic=${graded.topicPath} question=${graded.questionNumber} grade=${graded.grade}")
            GradeOutcome.Graded(graded)
        } catch (error: DataAccessException) {
            logStorageFailure(requestId, "grade", error)
            GradeOutcome.StorageUnavailable
        }
    }

    /**
     * 이 방문자에게 학습 기록이 하나라도 있는가 — 시도(위키 · 단계 학습 · 복습 · 확정 전) · 단계 학습의 기록 · 지금 "읽음"인 주제.
     * 방문자 줄만 있거나 읽음을 모두 되돌렸으면 없음이다. 방문자는 이미 찾은 것. 읽지 못하면 로그와 null
     */
    fun hasRecords(requestId: String, visitorId: Long): Boolean? = try {
        records.countAttempts(visitorId) > 0 || records.hasStudyRecord(visitorId) || records.readingMarksOf(visitorId).isNotEmpty()
    } catch (error: DataAccessException) {
        logStorageFailure(requestId, "find any record", error)
        null
    }

    /** 내 기록 지우기 전에 보일 수 — 모르는 방문자는 0 */
    fun countForDeletion(requestId: String, presentedToken: String?): CountOutcome {
        val visitor = when (val lookup = identify(requestId, presentedToken)) {
            is VisitorLookup.Found -> lookup.visitor
            VisitorLookup.Unknown -> return CountOutcome.Counted(0)
            VisitorLookup.Unavailable -> return CountOutcome.StorageUnavailable
        }
        return try {
            CountOutcome.Counted(records.countAttempts(visitor.id), records.readingMarksOf(visitor.id).size)
        } catch (error: DataAccessException) {
            logStorageFailure(requestId, "count", error)
            CountOutcome.StorageUnavailable
        }
    }

    /**
     * 그 방문자의 시도 · 채점 · 읽음 표시 · 방문자 줄을 지운다 — 모르는 방문자는 지울 것이 없다(0).
     * 로그인한 요청이면 계정의 기록 전부와 그 계정의 세션 전부(모든 기기에서 로그아웃 · 계정 줄은 남는다)
     */
    fun deleteMine(requestId: String, presentedToken: String?): DeleteOutcome {
        val (visitor, account) = when (val lookup = identify(requestId, presentedToken)) {
            is VisitorLookup.Found -> lookup
            VisitorLookup.Unknown -> return DeleteOutcome.Deleted(0)
            VisitorLookup.Unavailable -> return DeleteOutcome.StorageUnavailable
        }
        return try {
            // 단순화: 지우기 전에 따로 센다(지우기와 한 문장이 아니다) — 그 사이에 남긴 표시는 수에 빠질 수 있다(지우기는 그 표시까지 지운다)
            val readingMarks = records.readingMarksOf(visitor.id).size
            val deleted = if (account == null) records.deleteVisitor(visitor.id) else records.deleteAccountRecords(account.accountId)
            requestLog.log(requestId, "progress visitor deleted attempts=$deleted readingMarks=$readingMarks")
            DeleteOutcome.Deleted(deleted, readingMarks, visitor.id)
        } catch (error: DataAccessException) {
            logStorageFailure(requestId, "delete", error)
            DeleteOutcome.StorageUnavailable
        }
    }

    /**
     * 마지막 방문이 한국 날짜로 [RETENTION] 전보다 앞선 방문자를 지운다 — 한 묶음은 [purgeBatchSize] 명(한 문장이 시간 제한에
     * 걸리지 않게), 남으면 되풀이하고 한 실행에서 [purgeMaxPerRun] 명에 닿으면 멈춰 남은 수를 결과와 로그에 남긴다(명세 15).
     * 어떤 실패도 던지지 않고 로그와 결과로 남긴다 — 앞 묶음에서 지운 것은 그대로 지워진 채다.
     * 계정의 기록 주인은 지우지 않는다. 같은 실행에서 만료된 세션도 지운다(그 성패는 결과에 섞지 않고 로그로).
     */
    fun purgeInactiveVisitors(requestId: String): PurgeOutcome {
        purgeExpiredSessions(requestId)
        val cutoff = today().minus(RETENTION)
        var purged = 0
        return try {
            while (purged < purgeMaxPerRun) {
                val limit = minOf(purgeBatchSize, purgeMaxPerRun - purged)
                val deleted = records.deleteVisitorsLastVisitedBefore(cutoff, limit)
                purged += deleted
                if (deleted < limit) break
            }
            val remaining = if (purged >= purgeMaxPerRun) records.countVisitorsLastVisitedBefore(cutoff) else 0
            val level = if (remaining > 0) "warning" else "info"
            requestLog.log(requestId, "progress retention purged visitors=$purged remaining=$remaining lastVisitBefore=$cutoff", level)
            PurgeOutcome.Purged(purged, remaining)
        } catch (error: Exception) {
            requestLog.log(requestId, "progress retention failed: ${error.javaClass.simpleName} purgedBeforeFailure=$purged lastVisitBefore=$cutoff", "error")
            PurgeOutcome.Failed
        }
    }

    private fun purgeExpiredSessions(requestId: String) {
        try {
            val deleted = records.deleteExpiredSessions(clock.instant())
            if (deleted > 0) requestLog.log(requestId, "progress expired sessions purged=$deleted")
        } catch (error: Exception) {
            requestLog.log(requestId, "progress expired sessions purge failed: ${error.javaClass.simpleName}", "error")
        }
    }
}
