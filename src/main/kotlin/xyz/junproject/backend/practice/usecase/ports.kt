package xyz.junproject.backend.practice.usecase

import java.time.Instant
import java.util.UUID

// 실습 경로(명세 ⑭ §19 · §20)의 포트와 값의 꼴 — 계약은 저장소 루트의 TESTING-practice.md "정한 것".

/** 트리 항목의 종류 — 일반 파일(100644 · 100755) · 심볼릭 링크(120000) · 서브모듈(160000) */
enum class TreeEntryKind { FILE, SYMLINK, SUBMODULE }

/**
 * 특정 판의 폴더 아래 항목 하나. [path] 는 **부른 폴더 기준의 상대 경로**(`starter/a.py`).
 * [objectId] 는 40자 소문자 16진(이것으로만 [PracticeSourcePort.readBlob] 을 부른다). [size] 는 바이트 수(서브모듈은 null).
 */
data class TreeEntry(val path: String, val kind: TreeEntryKind, val objectId: String, val size: Long?)

/**
 * 실습용 읽기(명세 §19 "실습용 읽기" · §20 지적 4 · 5) — 구현은 `GitRepository`.
 * 실패(시간 초과 · 저장소가 아님 · 깨진 객체)는 IllegalStateException. 꼴이 틀린 인자(40자 16진이 아닌 판 · 객체 ID)는 IllegalArgumentException.
 */
interface PracticeSourcePort {
    /** 지금 판의 전체 커밋 SHA(40자 소문자 16진) — 요청의 처음에 한 번 부른다 */
    fun currentCommit(): String

    /** [commit] 판에서 [folder] 아래의 모든 항목(재귀). 폴더가 없거나 폴더가 아니면 빈 목록 */
    fun listTree(commit: String, folder: String): List<TreeEntry>

    /** 객체 ID 로 읽은 바이트 그대로(줄바꿈 · 끝 개행을 바꾸지 않는다) */
    fun readBlob(objectId: String): ByteArray
}

/** 러너의 `mode` */
enum class RunMode { BASELINE, JUDGE }

/** 러너에 보내는 파일 하나 — [path] 는 제출물(또는 `solution/`) · `tests/` 안에서의 상대 경로 */
class RunFile(val path: String, val content: ByteArray) {
    override fun equals(other: Any?) = other is RunFile && other.path == path && other.content.contentEquals(content)
    override fun hashCode() = path.hashCode() * 31 + content.contentHashCode()
    override fun toString() = "RunFile($path, ${content.size}B)"
}

/** 러너 `POST /runs` 의 몸 — baseline 이면 [expectedTests] 는 null(칸을 보내지 않는다) */
data class RunRequest(
    val mode: RunMode,
    val language: String,
    val timeLimitSeconds: Int,
    val files: List<RunFile>,
    val tests: List<RunFile>,
    val expectedTests: List<String>?,
)

/** 러너가 낸 판정 여섯(명세 §19 제출 4) — 응답 · 기록의 글자는 [wire] */
enum class RunStatus(val wire: String) {
    PASSED("passed"), FAILED("failed"), INCOMPLETE("incomplete"), TIMEOUT("timeout"), MEMORY_EXCEEDED("memory_exceeded"), REJECTED("rejected");

    companion object {
        fun ofWire(value: String?): RunStatus? = entries.firstOrNull { it.wire == value }
    }
}

/** 테스트 하나의 결과 — 러너의 `tests[]` 그대로 */
data class TestOutcome(val name: String, val outcome: String, val message: String?, val durationSeconds: Double)

/** 러너가 판정을 내지 못한 까닭 — 기록하지 않는다(모름과 실패를 가른다) */
enum class RunRefusal { UNAVAILABLE, BUSY, LIMIT_REACHED, TIMEOUT }

sealed interface RunResult {
    /** 판정 — 러너의 200(passed · failed · incomplete · timeout · memory_exceeded) 또는 422 `rejected` */
    data class Verdict(
        val status: RunStatus,
        val reason: String?,
        val tests: List<TestOutcome>,
        val output: String,
        val outputTruncated: Boolean,
        val durationSeconds: Double,
        val overwrittenPaths: List<String>,
        val rejectedPaths: List<String>,
        val runtime: String?,
    ) : RunResult

    data class Refused(val reason: RunRefusal) : RunResult
}

/** 러너를 부른다(구현은 `PracticeRunnerClient`) — 예외를 던지지 않고 값으로 답한다. [deadline] 은 이 호출 전체의 절대 마감 */
interface PracticeRunnerPort {
    fun run(requestId: String, request: RunRequest, deadline: Instant): RunResult
}

/** 제출한 파일 하나(글자 — UTF-8) */
data class SubmittedFile(val path: String, val content: String)

/** 기록 한 줄(`practice_submission`) */
data class PracticeSubmission(
    val submissionId: UUID,
    val problemPath: String,
    val contentSha: String,
    val status: RunStatus,
    val reason: String?,
    val tests: List<TestOutcome>,
    val output: String,
    val outputTruncated: Boolean,
    val overwrittenPaths: List<String>,
    val rejectedPaths: List<String>,
    val files: List<SubmittedFile>,
    val durationMs: Long,
    val runtime: String?,
    val submittedAt: Instant,
)

/** 제출 하나에 하나인 의견(`practice_review`) — 제출이 지워지면 함께 지워진다 */
data class StoredReview(val review: PracticeReview, val createdAt: Instant)

/** 목록의 한 줄 — 파일 내용 없이. [passedCount] = outcome 이 `passed` 인 테스트 수 · [totalCount] = 테스트 수 */
data class PracticeSubmissionSummary(
    val submissionId: UUID,
    val submittedAt: Instant,
    val status: RunStatus,
    val passedCount: Int,
    val totalCount: Int,
    val durationMs: Long,
)

/**
 * 풀이의 기록(구현은 `PracticeStore` — 진행 기록 DB). 실패는 DataAccessException(그 밖의 예외는 그대로 올라간다).
 * 보존: [recordSubmission] 이 넣기와 "그 문제의 최근 50개 밖" 지우기를 한 트랜잭션으로 한다.
 */
interface PracticeRecords {
    /** (문제 · 판 · baseline 의 판)의 기대 목록 — 없으면 null */
    fun findBaseline(problemPath: String, contentSha: String, epoch: String): List<String>?

    fun saveBaseline(problemPath: String, contentSha: String, epoch: String, expectedTests: List<String>, createdAt: Instant)

    fun recordSubmission(submission: PracticeSubmission)

    /** 그 문제의 제출 — 최근 것부터 */
    fun submissionsOf(problemPath: String): List<PracticeSubmissionSummary>

    fun findSubmission(submissionId: UUID): PracticeSubmission?

    fun hasSubmission(problemPath: String): Boolean

    /** 그 제출의 의견 — 없으면 null */
    fun findReview(submissionId: UUID): StoredReview?

    /** 의견을 저장하고 저장된 것을 돌려준다 — 먼저 저장된 것이 있으면 그것(바꾸지 않는다). 제출이 지워졌으면 DataAccessException */
    fun saveReview(submissionId: UUID, review: StoredReview): StoredReview
}
