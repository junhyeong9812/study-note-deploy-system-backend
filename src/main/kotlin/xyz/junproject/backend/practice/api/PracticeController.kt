package xyz.junproject.backend.practice.api

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*
import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import xyz.junproject.backend.owner.usecase.OwnerJudge
import xyz.junproject.backend.practice.domain.PracticeProblem
import xyz.junproject.backend.practice.domain.ProblemFile
import xyz.junproject.backend.practice.usecase.PracticeOutcome
import xyz.junproject.backend.practice.usecase.PracticeRejection
import xyz.junproject.backend.practice.usecase.PracticeService
import xyz.junproject.backend.practice.usecase.PracticeSubmission
import xyz.junproject.backend.practice.usecase.SubmittedFile
import xyz.junproject.backend.shared.api.Envelope
import xyz.junproject.backend.shared.infra.RequestLog
import java.util.UUID

/**
 * 실습 경로 `/api/practice/…`(명세 ⑭ §19 · §20). 기록 · 글 저장소를 바로 부르지 않는다 — [PracticeService] 로만.
 * 주인의 길(모범 답안 · 제출 · 제출 목록 · 한 건)은 **다른 어떤 검사보다 먼저** 주인 판정 — 아니면 같은 몸의 403 `owner_only`.
 * 그래서 제출의 몸은 날것으로 받아 주인 판정 뒤에 푼다(몸의 크기 → JSON → 칸). 모든 응답(오류 · 처리하지 못한 예외 포함)에 `Cache-Control: no-store`
 * — 같은 주소가 주인에게만 테스트 코드를 싣는다.
 */
@RestController
@RequestMapping("/api/practice")
class PracticeController(
    private val practiceService: PracticeService,
    private val requestLog: RequestLog,
    private val ownerJudge: OwnerJudge,
) {
    companion object {
        /** 제출 몸의 상한(nginx 의 실습 제출 길과 같은 값) — 4 MiB */
        const val MAX_SUBMISSION_BODY_BYTES = 4 * 1024 * 1024
        private val BODY_FIELDS = setOf("path", "files")
        private val FILE_FIELDS = setOf("path", "content")
        /** 제출 번호의 꼴 — `UUID.fromString` 은 줄인 꼴도 받는다 */
        internal val UUID_FORM = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
        /** 같은 칸 두 번 · 값 뒤의 글자는 틀린 JSON */
        private val bodyJson: JsonMapper = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build()

        /** 실습의 길이 함께 쓰는 까닭마다의 상태 */
        internal fun statusOf(reason: PracticeRejection): HttpStatus = when (reason) {
            PracticeRejection.OWNER_ONLY -> HttpStatus.FORBIDDEN
            PracticeRejection.INVALID_BODY -> HttpStatus.BAD_REQUEST
            PracticeRejection.BODY_TOO_LARGE -> HttpStatus.CONTENT_TOO_LARGE
            PracticeRejection.INVALID_SUBMISSION, PracticeRejection.INVALID_PATH, PracticeRejection.INVALID_SUBMISSION_ID,
            PracticeRejection.PROBLEM_INVALID, PracticeRejection.LANGUAGE_NOT_SUPPORTED, PracticeRejection.TOO_LARGE_FOR_REVIEW -> HttpStatus.UNPROCESSABLE_ENTITY
            PracticeRejection.PROBLEM_NOT_FOUND, PracticeRejection.SUBMISSION_NOT_FOUND -> HttpStatus.NOT_FOUND
            PracticeRejection.NO_SUBMISSION, PracticeRejection.NOT_REVIEWABLE -> HttpStatus.CONFLICT
            PracticeRejection.CONTENT_UNAVAILABLE, PracticeRejection.STORAGE_UNAVAILABLE, PracticeRejection.RUNNER_UNAVAILABLE,
            PracticeRejection.CLAUDE_UNAVAILABLE -> HttpStatus.SERVICE_UNAVAILABLE
            PracticeRejection.RUNNER_BUSY, PracticeRejection.RUNNER_LIMIT_REACHED,
            PracticeRejection.CLAUDE_BUSY, PracticeRejection.CLAUDE_LIMIT, PracticeRejection.CLAUDE_DISABLED -> HttpStatus.TOO_MANY_REQUESTS
            PracticeRejection.RUNNER_TIMEOUT, PracticeRejection.CLAUDE_TIMEOUT -> HttpStatus.GATEWAY_TIMEOUT
            PracticeRejection.PROBLEM_BROKEN, PracticeRejection.REVIEW_MALFORMED -> HttpStatus.BAD_GATEWAY
        }
    }

    /** 이 컨트롤러의 모든 처리 앞에서 — 처리 중의 예외가 전역 오류 처리로 가도 머리글이 남는다 */
    @ModelAttribute
    fun noStore(response: HttpServletResponse) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store")
    }

    private fun fail(reason: PracticeRejection, detail: String? = null): ResponseEntity<Map<String, Any?>> =
        ResponseEntity.status(statusOf(reason)).body(Envelope.fail(reason.code, detail))

    private fun <T> respond(outcome: PracticeOutcome<T>, body: (T) -> Map<String, Any?>): ResponseEntity<Map<String, Any?>> = when (outcome) {
        is PracticeOutcome.Done -> ResponseEntity.ok(Envelope.ok(body(outcome.value)))
        is PracticeOutcome.Rejected -> fail(outcome.reason, outcome.detail)
    }

    /** 주인이 아니면 403 — 몸 · 경로 · 번호를 보기 전(문제가 있는지조차 알려 주지 않는다) */
    private fun ownerOnly(requestId: String, request: HttpServletRequest): ResponseEntity<Map<String, Any?>>? =
        if (ownerJudge.judge(requestId, request).owner) null else fail(PracticeRejection.OWNER_ONLY)

    private fun filesJson(files: List<ProblemFile>) = files.map { file -> mapOf("path" to file.path, "content" to file.text) }

    private fun submissionJson(submission: PracticeSubmission, recorded: Boolean): LinkedHashMap<String, Any?> = linkedMapOf(
        "submission_id" to (if (recorded) submission.submissionId.toString() else null),
        "problem_path" to submission.problemPath,
        "content_sha" to submission.contentSha,
        "status" to submission.status.wire,
        "reason" to submission.reason,
        "tests" to submission.tests.map { test ->
            mapOf("name" to test.name, "outcome" to test.outcome, "message" to test.message, "duration_seconds" to test.durationSeconds)
        },
        "output" to submission.output,
        "output_truncated" to submission.outputTruncated,
        "overwritten_paths" to submission.overwrittenPaths,
        "rejected_paths" to submission.rejectedPaths,
        "duration_ms" to submission.durationMs,
        "runtime" to submission.runtime,
        "submitted_at" to submission.submittedAt.toString(),
        "recorded" to recorded,
    )

    @GetMapping("/problems")
    fun problems(
        @RequestParam(required = false) topic: String?,
        @RequestHeader("X-Request-Id", required = false) incomingId: String?,
    ): ResponseEntity<Map<String, Any?>> {
        val requestId = requestLog.acceptOrIssue(incomingId)
        return respond(practiceService.problems(requestId, topic)) { list ->
            mapOf(
                "topic" to list.topic, "content_sha" to list.contentSha,
                "problems" to list.problems.map { problem ->
                    mapOf("path" to problem.path, "title" to problem.meta.title, "language" to problem.meta.language,
                        "kind" to problem.meta.kind, "time_limit_seconds" to problem.meta.timeLimitSeconds)
                },
            )
        }
    }

    /** 누구나 — 주인이면 `tests` 칸을 더 싣는다(방문자에게는 칸 자체가 없다). `solution/` 은 싣지 않는다 */
    @GetMapping("/problem")
    fun problem(
        @RequestParam(required = false) path: String?,
        request: HttpServletRequest,
        @RequestHeader("X-Request-Id", required = false) incomingId: String?,
    ): ResponseEntity<Map<String, Any?>> {
        val requestId = requestLog.acceptOrIssue(incomingId)
        val owner = ownerJudge.judge(requestId, request).owner
        return respond(practiceService.problem(requestId, path, owner)) { problem: PracticeProblem ->
            buildMap<String, Any?> {
                put("path", problem.path)
                put("content_sha", problem.contentSha)
                put("title", problem.meta.title)
                put("language", problem.meta.language)
                put("kind", problem.meta.kind)
                put("time_limit_seconds", problem.meta.timeLimitSeconds)
                put("problem_md", problem.problemMarkdown)
                put("starter", filesJson(problem.starter))
                if (owner) put("tests", filesJson(problem.tests))
            }
        }
    }

    @GetMapping("/solution")
    fun solution(
        @RequestParam(required = false) path: String?,
        request: HttpServletRequest,
        @RequestHeader("X-Request-Id", required = false) incomingId: String?,
    ): ResponseEntity<Map<String, Any?>> {
        val requestId = requestLog.acceptOrIssue(incomingId)
        ownerOnly(requestId, request)?.let { return it }
        return respond(practiceService.solution(requestId, path)) { problem ->
            mapOf("path" to problem.path, "content_sha" to problem.contentSha, "files" to filesJson(problem.solution))
        }
    }

    /** 몸 `{path, files:[{path, content}]}` — 크기(413) → JSON(400) → 칸(422 `invalid_submission`) 뒤에 서비스로 */
    @PostMapping("/submissions")
    fun submit(
        request: HttpServletRequest,
        @RequestHeader("X-Request-Id", required = false) incomingId: String?,
    ): ResponseEntity<Map<String, Any?>> {
        // 받은 때 — 몸을 읽기 전에 잰다(몸을 읽고 푸는 시간도 제출의 마감 안에 든다 · §21)
        val receivedAt = practiceService.receivedNow()
        val requestId = requestLog.acceptOrIssue(incomingId)
        ownerOnly(requestId, request)?.let { return it }
        if (request.contentLengthLong > MAX_SUBMISSION_BODY_BYTES) return fail(PracticeRejection.BODY_TOO_LARGE)
        val raw = request.inputStream.readNBytes(MAX_SUBMISSION_BODY_BYTES + 1)
        if (raw.size > MAX_SUBMISSION_BODY_BYTES) return fail(PracticeRejection.BODY_TOO_LARGE)
        val root: JsonNode = try {
            bodyJson.readTree(raw)
        } catch (_: JacksonException) {
            return fail(PracticeRejection.INVALID_BODY)
        } ?: return fail(PracticeRejection.INVALID_BODY)
        if (root.isMissingNode) return fail(PracticeRejection.INVALID_BODY)
        val (path, files) = when (val body = SubmissionBody.of(root)) {
            is SubmissionBody.Parsed -> body.path to body.files
            is SubmissionBody.Invalid -> return fail(PracticeRejection.INVALID_SUBMISSION, body.detail)
        }
        return respond(practiceService.submit(requestId, receivedAt, path, files)) { result -> submissionJson(result.submission, result.recorded) }
    }

    @GetMapping("/submissions")
    fun submissions(
        @RequestParam(required = false) path: String?,
        request: HttpServletRequest,
        @RequestHeader("X-Request-Id", required = false) incomingId: String?,
    ): ResponseEntity<Map<String, Any?>> {
        val requestId = requestLog.acceptOrIssue(incomingId)
        ownerOnly(requestId, request)?.let { return it }
        return respond(practiceService.submissions(requestId, path)) { list ->
            mapOf(
                "problem_path" to path,
                "submissions" to list.map { summary ->
                    mapOf("submission_id" to summary.submissionId.toString(), "submitted_at" to summary.submittedAt.toString(),
                        "status" to summary.status.wire, "passed_count" to summary.passedCount, "total_count" to summary.totalCount,
                        "duration_ms" to summary.durationMs)
                },
            )
        }
    }

    @GetMapping("/submissions/{id}")
    fun submission(
        @PathVariable id: String,
        request: HttpServletRequest,
        @RequestHeader("X-Request-Id", required = false) incomingId: String?,
    ): ResponseEntity<Map<String, Any?>> {
        val requestId = requestLog.acceptOrIssue(incomingId)
        ownerOnly(requestId, request)?.let { return it }
        if (!UUID_FORM.matches(id)) return fail(PracticeRejection.INVALID_SUBMISSION_ID)
        return respond(practiceService.submission(requestId, UUID.fromString(id))) { submission ->
            submissionJson(submission, recorded = true).also { json ->
                json["files"] = submission.files.map { file -> mapOf("path" to file.path, "content" to file.content) }
            }
        }
    }

    /** 제출 몸의 칸 — `path`(없으면 서비스가 `invalid_path`) · `files`(배열 · 항목마다 글자 `path` · `content` 둘뿐). 그 밖의 칸은 받지 않는다 */
    private sealed interface SubmissionBody {
        class Parsed(val path: String?, val files: List<SubmittedFile>) : SubmissionBody
        class Invalid(val detail: String) : SubmissionBody

        companion object {
            fun of(root: JsonNode): SubmissionBody {
                if (!root.isObject) return Invalid("몸은 JSON 객체")
                root.propertyNames().firstOrNull { it !in BODY_FIELDS }?.let { return Invalid("모르는 칸: ${it.take(40)}") }
                val filesNode = root.get("files")
                if (filesNode == null || !filesNode.isArray) return Invalid("files 는 배열")
                val files = filesNode.values().map { item ->
                    val path = item.get("path")
                    val content = item.get("content")
                    if (!item.isObject || item.propertyNames().any { it !in FILE_FIELDS } || path == null || !path.isString || content == null || !content.isString) {
                        return Invalid("files 의 항목은 {path, content}(둘 다 글자)")
                    }
                    SubmittedFile(path.stringValue(), content.stringValue())
                }
                return Parsed(root.get("path")?.takeIf { it.isString }?.stringValue(), files)
            }
        }
    }
}
