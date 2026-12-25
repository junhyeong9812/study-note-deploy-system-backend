package xyz.junproject.backend.practice.usecase

import org.springframework.dao.DataAccessException
import xyz.junproject.backend.chat.usecase.EscalatePort
import xyz.junproject.backend.chat.usecase.EscalateRefusal
import xyz.junproject.backend.chat.usecase.EscalateResult
import xyz.junproject.backend.shared.infra.RequestLog
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** 제출 하나의 의견을 읽은 것 — [available] 은 새로 부를 수 있는가만 뜻한다(저장된 [review] 는 그와 상관없이 준다) */
class ReviewLookup(val available: Boolean, val review: StoredReview?)

/** 의견을 받은 것 — [saved] 가 거짓이면 다시 열 때 보이지 않는다 */
class ReviewReply(val review: StoredReview, val saved: Boolean)

/**
 * 저장된 제출에 대한 Claude 의 의견(주인 판정은 컨트롤러가 먼저 한다). 제출 하나에 하나이고 이미 있으면 다시 부르지 않는다.
 * 거절과 실패는 저장하지 않는다 — 다시 누르면 다시 부른다. 채점의 기록은 읽기만 한다.
 * 두 번 함께 부르는 것은 막지 않는다: 실행 자리가 하나라 둘째는 `claude_busy` 이고, 둘 다 답을 받았으면 먼저 저장된 것을 둘 다 준다.
 * 로그에는 번호 · 경로 · 낱말 · 길이 · 수만 싣는다(제출 · 프롬프트 · 의견의 글자와 예외의 글은 싣지 않는다).
 */
class PracticeReviewService(
    private val source: PracticeSourcePort,
    private val records: PracticeRecords,
    private val claude: EscalatePort,
    private val clock: Clock,
    private val requestLog: RequestLog,
) {
    companion object {
        /** 요청을 받은 때부터 — 실행 자리(50초)보다 길고 앞단 서버의 읽기 한도(60초)보다 짧다 */
        val TIMEOUT: Duration = Duration.ofSeconds(55)
        /** 남은 시간이 이보다 적으면 부르지 않는다 — 실행 자리는 이쪽이 포기한 뒤에도 하나뿐인 자리를 쥔다 */
        val MINIMUM_RUN_TIME: Duration = Duration.ofSeconds(25)
    }

    /** 처리를 멈추는 까닭 — 이 클래스 안에서만 던지고 [outcomeOf] 가 결과로 옮긴다 */
    private class Stopped(val reason: PracticeRejection, val note: String, val level: String = "info") : RuntimeException(null, null, false, false)

    private fun <T> outcomeOf(requestId: String, action: String, submissionId: UUID, work: () -> T): PracticeOutcome<T> = try {
        PracticeOutcome.Done(work())
    } catch (stopped: Stopped) {
        requestLog.log(requestId, "practice review $action rejected=${stopped.reason.code} id=$submissionId ${stopped.note}".trimEnd(), stopped.level)
        PracticeOutcome.Rejected(stopped.reason)
    } catch (failure: DataAccessException) {
        requestLog.log(requestId, "practice review $action rejected=${PracticeRejection.STORAGE_UNAVAILABLE.code} id=$submissionId ${failure.javaClass.simpleName}", "warning")
        PracticeOutcome.Rejected(PracticeRejection.STORAGE_UNAVAILABLE)
    }

    /** 지금 받은 요청의 기한 */
    fun deadlineFromNow(): Instant = clock.instant().plus(TIMEOUT)

    fun find(requestId: String, submissionId: UUID): PracticeOutcome<ReviewLookup> = outcomeOf(requestId, "read", submissionId) {
        val submission = submissionOf(submissionId)
        ReviewLookup(claude.available && PracticeReviewRequest.canReview(submission), records.findReview(submissionId))
    }

    /** 앞 단계에서 걸리면 뒤로 가지 않는다: 제출 → 저장된 의견 → 줄 수 있는 판정 → 실행 자리 설정 → 채점한 판의 문제 → 크기 → 남은 시간 → Claude → 답 확인 → 저장 */
    fun request(requestId: String, submissionId: UUID, deadline: Instant): PracticeOutcome<ReviewReply> = outcomeOf(requestId, "request", submissionId) {
        val submission = submissionOf(submissionId)
        records.findReview(submissionId)?.let { return@outcomeOf ReviewReply(it, saved = true) }
        if (!PracticeReviewRequest.canReview(submission)) throw Stopped(PracticeRejection.NOT_REVIEWABLE, "status=${submission.status.wire}")
        if (!claude.available) throw Stopped(PracticeRejection.CLAUDE_UNAVAILABLE, "not_configured", "warning")
        val request = when (val prepared = PracticeReviewRequest.prepare(submission, source)) {
            is ReviewPreparation.Ready -> prepared.request
            is ReviewPreparation.ContentUnavailable -> throw Stopped(PracticeRejection.CONTENT_UNAVAILABLE, prepared.note, "warning")
            is ReviewPreparation.TooLarge -> throw Stopped(PracticeRejection.TOO_LARGE_FOR_REVIEW, "prompt=${prepared.length}chars")
        }
        val startedAt = clock.instant()
        if (Duration.between(startedAt, deadline) < MINIMUM_RUN_TIME) throw Stopped(PracticeRejection.CLAUDE_TIMEOUT, "no_time_for_claude", "warning")
        val result = ask(requestId, request.prompt, deadline)
        val finishedAt = clock.instant()
        val run = "path=${submission.problemPath} status=${submission.status.wire} duration_ms=${Duration.between(startedAt, finishedAt).toMillis()} prompt=${request.prompt.length}chars"
        val answered = when (result) {
            is EscalateResult.Answered -> result
            is EscalateResult.Refused -> throw refused(result, run)
        }
        val sizes = "$run answer=${answered.text.length}chars"
        val review = when (val reading = request.read(answered.text, answered.truncated)) {
            is ReviewReading.Accepted -> reading.review
            is ReviewReading.Unusable -> throw Stopped(PracticeRejection.REVIEW_MALFORMED, "reason=${reading.reason.name.lowercase()} $sizes", "warning")
        }
        val reply = save(requestId, submissionId, StoredReview(review, finishedAt.truncatedTo(ChronoUnit.MICROS)))   // 기록(TIMESTAMPTZ)의 정밀도와 같게
        requestLog.log(requestId, "practice review answered id=$submissionId $sizes good=${review.good.size} issues=${review.issues.size} dropped=${review.dropped} saved=${reply.saved}")
        reply
    }

    private fun submissionOf(submissionId: UUID): PracticeSubmission =
        records.findSubmission(submissionId) ?: throw Stopped(PracticeRejection.SUBMISSION_NOT_FOUND, "")

    private fun ask(requestId: String, prompt: String, deadline: Instant): EscalateResult = try {
        claude.ask(requestId, prompt, deadline)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()          // 앱이 닫히는 중
        EscalateResult.Refused(EscalateRefusal.UNAVAILABLE)
    }

    /** 실행 자리가 답하지 않은 까닭 — rejected(용도를 모름 등 설정이 틀림)는 ERROR */
    private fun refused(result: EscalateResult.Refused, run: String): Stopped {
        val detail = listOfNotNull(result.status?.let { "http=$it" }, result.code?.let { "code=$it" }).joinToString("") { " $it" }
        val reason = when (result.reason) {
            EscalateRefusal.BUSY -> PracticeRejection.CLAUDE_BUSY
            EscalateRefusal.LIMIT_REACHED -> PracticeRejection.CLAUDE_LIMIT
            EscalateRefusal.DISABLED -> PracticeRejection.CLAUDE_DISABLED
            EscalateRefusal.TIMEOUT -> PracticeRejection.CLAUDE_TIMEOUT
            EscalateRefusal.UNAVAILABLE, EscalateRefusal.REJECTED -> PracticeRejection.CLAUDE_UNAVAILABLE
        }
        return Stopped(reason, "claude=${result.reason.word} $run$detail", if (result.reason == EscalateRefusal.REJECTED) "error" else "warning")
    }

    /** 저장하지 못해도(기다리는 사이 제출이 지워짐 · DB 장애) 받은 의견은 버리지 않는다 */
    private fun save(requestId: String, submissionId: UUID, review: StoredReview): ReviewReply = try {
        ReviewReply(records.saveReview(submissionId, review), saved = true)
    } catch (failure: DataAccessException) {
        requestLog.log(requestId, "practice review not saved id=$submissionId: ${failure.javaClass.simpleName}", "warning")
        ReviewReply(review, saved = false)
    }
}
