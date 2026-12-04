package xyz.junproject.backend.practice.usecase

import org.springframework.dao.DataAccessException
import xyz.junproject.backend.practice.domain.PracticePath
import xyz.junproject.backend.practice.domain.PracticeProblem
import xyz.junproject.backend.practice.domain.ProblemFile
import xyz.junproject.backend.practice.domain.ProblemReading
import xyz.junproject.backend.shared.infra.RequestLog
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.Semaphore
import kotlin.math.roundToLong

/**
 * 실습 경로의 일(명세 ⑭ §19 · §20) — 문제 목록 · 문제 · 모범 답안 · 제출(baseline → judge → 기록) · 제출 목록 · 한 건.
 * 주인 판정은 컨트롤러가 먼저 한다. 판은 요청마다 한 번 굳히고([pinCommit]) 그 판의 문제 폴더만 읽는다.
 * 테스트와 기대 목록은 요청에서 오지 않는다 — 글 저장소의 `tests/` 와 저장된(또는 방금 돌린) baseline 에서만.
 * 러너가 판정을 낸 실행만 기록한다(모름과 실패를 가른다). 제출은 한 번에 하나 — 도는 중이면 기다리지 않고 `runner_busy`.
 * 로그에는 문제 경로 · 상태의 낱말만 싣는다(제출의 내용 · 테스트 코드 · 비밀값은 싣지 않는다).
 * [baselineEpoch] = 설정 `RUNNER_BASELINE_EPOCH`(기본 "1").
 * [runnerLanguages] = 설정 `RUNNER_LANGUAGES` 의 날것 값(러너의 같은 설정과 같은 값 — 쉼표 목록 · 조각의 앞뒤 공백을 뗀다 · 비면 `python` 하나).
 * 값의 꼴은 보지 않는다 — 무엇을 채점할 수 있는지는 러너가 정본이다(러너가 켜지 않은 언어는 러너의 422 → 503 `runner_unavailable`).
 */
class PracticeService(
    private val source: PracticeSourcePort,
    private val runner: PracticeRunnerPort,
    private val records: PracticeRecords,
    private val clock: Clock,
    private val requestLog: RequestLog,
    private val baselineEpoch: String = "1",
    runnerLanguages: String = "python",
) {
    companion object {
        /** 제출 전체의 마감 = 받은 때 + `time_limit_seconds` + 이 값(baseline 과 judge 가 나눠 쓴다 — §20 지적 14) */
        val SUBMISSION_ALLOWANCE: Duration = Duration.ofSeconds(45)
        /** 러너의 준비 여유(§14 — 벽시계 상한 = `time_limit_seconds` + 이 값). judge 에 필요한 시간을 이것으로 잰다 */
        val RUNNER_PREPARATION: Duration = Duration.ofSeconds(10)
        private const val DEFAULT_LANGUAGE = "python"
        private val COMMIT_SHA = Regex("[0-9a-f]{40}")
        /** 로그에 실어도 되는 러너의 까닭 — 낱말 꼴만(러너의 자유로운 글은 싣지 않는다 · §21 · §27 지적 5) */
        private val REASON_WORD = Regex("[a-z0-9_]{1,64}")
        /** baseline 의 WARN 에 싣는 거절된 경로의 수와 경로 하나의 글자 수 — 줄이 끝없이 길어지지 않게(10 × 150 이면 한 줄이 2,000자 안) */
        private const val LOGGED_REJECTED_PATHS = 10
        private const val LOGGED_PATH_CHARS = 150
    }

    /** 제출을 받는 언어 — 목록에 없는 언어의 문제는 보이되 제출은 422 `language_not_supported` */
    private val acceptedLanguages: Set<String> =
        runnerLanguages.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet().ifEmpty { setOf(DEFAULT_LANGUAGE) }

    /** 제출을 받은 때 — 컨트롤러가 몸을 읽기 전에 잰다(몸을 읽고 푸는 시간이 마감 안에 든다 — §21) */
    fun receivedNow(): Instant = clock.instant()

    /** 제출의 자리 하나 — 서비스 하나에 하나(러너가 하나만 돌린다). 읽기 길은 쓰지 않는다 */
    private val submissionSlot = Semaphore(1)

    private fun rejected(requestId: String, action: String, reason: PracticeRejection, note: String, detail: String? = null): PracticeOutcome.Rejected {
        requestLog.log(requestId, "practice $action rejected=${reason.code} $note")
        return PracticeOutcome.Rejected(reason, detail)
    }

    /** 지금 판의 전체 커밋 SHA — 한 요청에 한 번. 읽지 못했거나 꼴이 틀리면 null(그 판으로 읽지 않는다) */
    private fun pinCommit(requestId: String, action: String): String? {
        val commit = try {
            source.currentCommit()
        } catch (failure: IllegalStateException) {
            requestLog.log(requestId, "practice $action content unavailable: ${failure.message?.take(200)}", "warning")
            return null
        }
        if (!COMMIT_SHA.matches(commit)) {
            requestLog.log(requestId, "practice $action content unavailable: 판의 꼴이 틀렸다", "warning")
            return null
        }
        return commit
    }

    fun problems(requestId: String, topic: String?): PracticeOutcome<ProblemList> {
        if (topic == null || !PracticePath.isTopic(topic)) return rejected(requestId, "problems", PracticeRejection.INVALID_PATH, "topic")
        val commit = pinCommit(requestId, "problems") ?: return PracticeOutcome.Rejected(PracticeRejection.CONTENT_UNAVAILABLE)
        // 숨긴 주제는 없는 주제와 같은 답 — 그 아래를 읽지 않는다
        if (PracticePath.isUnderHiddenTopic(topic)) return PracticeOutcome.Done(ProblemList(topic, commit, emptyList()))
        val practiceFolder = "$topic/practice"
        val problems = try {
            source.listTree(commit, practiceFolder)
                .filter { it.path.contains('/') }   // practice/ 바로 아래의 파일은 문제가 아니다
                .groupBy { it.path.substringBefore('/') }.toSortedMap()
                .mapNotNull { (folder, entries) ->
                    val path = "$practiceFolder/$folder"
                    if (!PracticePath.isProblemPath(path)) {
                        requestLog.log(requestId, "practice problem skipped path=$path reason=folder_name", "warning")
                        return@mapNotNull null
                    }
                    val inFolder = entries.map { it.copy(path = it.path.removePrefix("$folder/")) }
                    when (val reading = ProblemShape.read(path, commit, inFolder, source::readBlob)) {
                        is ProblemReading.Valid -> reading.problem
                        is ProblemReading.Defective -> {
                            requestLog.log(requestId, "practice problem skipped path=$path reason=${reading.word}", "warning")
                            null
                        }
                    }
                }
        } catch (failure: IllegalStateException) {
            requestLog.log(requestId, "practice problems content unavailable: ${failure.message?.take(200)}", "warning")
            return PracticeOutcome.Rejected(PracticeRejection.CONTENT_UNAVAILABLE)
        }
        return PracticeOutcome.Done(ProblemList(topic, commit, problems))
    }

    /** 문제 하나 — 꼴이 틀리면 주인에게만 422 와 까닭, 방문자에게는 없는 문제와 같은 404 */
    fun problem(requestId: String, path: String?, owner: Boolean): PracticeOutcome<PracticeProblem> = readProblem(requestId, "problem", path, owner)

    private fun readProblem(requestId: String, action: String, path: String?, owner: Boolean): PracticeOutcome<PracticeProblem> {
        if (path == null || !PracticePath.isProblemPath(path)) return rejected(requestId, action, PracticeRejection.INVALID_PATH, "path")
        if (PracticePath.isUnderHiddenTopic(path)) return rejected(requestId, action, PracticeRejection.PROBLEM_NOT_FOUND, "path=$path")
        val commit = pinCommit(requestId, action) ?: return PracticeOutcome.Rejected(PracticeRejection.CONTENT_UNAVAILABLE)
        val reading = try {
            val entries = source.listTree(commit, path)
            if (entries.isEmpty()) return rejected(requestId, action, PracticeRejection.PROBLEM_NOT_FOUND, "path=$path")
            ProblemShape.read(path, commit, entries, source::readBlob)
        } catch (failure: IllegalStateException) {
            requestLog.log(requestId, "practice $action content unavailable path=$path: ${failure.message?.take(200)}", "warning")
            return PracticeOutcome.Rejected(PracticeRejection.CONTENT_UNAVAILABLE)
        }
        return when (reading) {
            is ProblemReading.Valid -> PracticeOutcome.Done(reading.problem)
            is ProblemReading.Defective ->
                if (owner) rejected(requestId, action, PracticeRejection.PROBLEM_INVALID, "path=$path reason=${reading.word}", reading.detail)
                else rejected(requestId, action, PracticeRejection.PROBLEM_NOT_FOUND, "path=$path")
        }
    }

    /** 모범 답안(주인) — 그 문제에 제출이 하나라도 있을 때만 */
    fun solution(requestId: String, path: String?): PracticeOutcome<PracticeProblem> {
        val problem = when (val read = readProblem(requestId, "solution", path, owner = true)) {
            is PracticeOutcome.Done -> read.value
            is PracticeOutcome.Rejected -> return read
        }
        val submitted = try {
            records.hasSubmission(problem.path)
        } catch (failure: DataAccessException) {
            return rejected(requestId, "solution", PracticeRejection.STORAGE_UNAVAILABLE, "${failure.javaClass.simpleName}")
        }
        if (!submitted) return rejected(requestId, "solution", PracticeRejection.NO_SUBMISSION, "path=${problem.path}")
        return PracticeOutcome.Done(problem)
    }

    fun submissions(requestId: String, path: String?): PracticeOutcome<List<PracticeSubmissionSummary>> {
        if (path == null || !PracticePath.isProblemPath(path)) return rejected(requestId, "submissions", PracticeRejection.INVALID_PATH, "path")
        if (PracticePath.isUnderHiddenTopic(path)) return rejected(requestId, "submissions", PracticeRejection.PROBLEM_NOT_FOUND, "path=$path")
        return try {
            PracticeOutcome.Done(records.submissionsOf(path))
        } catch (failure: DataAccessException) {
            rejected(requestId, "submissions", PracticeRejection.STORAGE_UNAVAILABLE, failure.javaClass.simpleName)
        }
    }

    fun submission(requestId: String, submissionId: UUID): PracticeOutcome<PracticeSubmission> {
        val found = try {
            records.findSubmission(submissionId)
        } catch (failure: DataAccessException) {
            return rejected(requestId, "submission", PracticeRejection.STORAGE_UNAVAILABLE, failure.javaClass.simpleName)
        }
        return found?.let { PracticeOutcome.Done(it) } ?: rejected(requestId, "submission", PracticeRejection.SUBMISSION_NOT_FOUND, "id=$submissionId")
    }

    /**
     * 제출(주인 · 몸의 칸은 컨트롤러가 보았다) — 경로 → 숨김 · 문제 읽기 → 언어 → 모범 답안 있음 → 제출 파일 검사 → 한 번에 하나 → baseline → judge → 기록.
     * 마감은 하나: [receivedAt](컨트롤러가 몸을 읽기 전에 [receivedNow] 로 잰 때) + `time_limit_seconds` + 45초 — baseline 과 judge 가 같은 마감을 받는다.
     */
    fun submit(requestId: String, receivedAt: Instant, path: String?, files: List<SubmittedFile>): PracticeOutcome<SubmissionResult> {
        val problem = when (val read = readProblem(requestId, "submit", path, owner = true)) {
            is PracticeOutcome.Done -> read.value
            is PracticeOutcome.Rejected -> return read
        }
        if (problem.meta.language !in acceptedLanguages) {
            return rejected(requestId, "submit", PracticeRejection.LANGUAGE_NOT_SUPPORTED, "path=${problem.path} language=${problem.meta.language}")
        }
        if (problem.solution.isEmpty()) {
            return rejected(requestId, "submit", PracticeRejection.PROBLEM_INVALID, "path=${problem.path} reason=no_solution",
                "모범 답안(solution/)이 없어 기대 목록을 만들 수 없다")
        }
        val checkedFiles = when (val checked = SubmissionFiles.check(files, problem.tests)) {
            is SubmissionFiles.Checked.Accepted -> checked.files
            is SubmissionFiles.Checked.Rejected -> return rejected(requestId, "submit", PracticeRejection.INVALID_SUBMISSION, "path=${problem.path}", checked.detail)
        }
        // 문제의 tests/ 와 같은 경로의 제출 파일은 빼고 보낸다(어차피 덮인다 — 러너는 제출 쪽의 conftest.py 를 경로가 같아도 거절한다 · §21)
        val testPaths = problem.tests.map { it.path }.toSet()
        val (overwritten, runFiles) = checkedFiles.partition { it.path in testPaths }
        if (!submissionSlot.tryAcquire()) return rejected(requestId, "submit", PracticeRejection.RUNNER_BUSY, "path=${problem.path} reason=one_at_a_time")
        try {
            return judge(requestId, problem, runFiles, overwritten.map { it.path }, files, receivedAt)
        } finally {
            submissionSlot.release()
        }
    }

    private fun judge(
        requestId: String, problem: PracticeProblem, runFiles: List<RunFile>, withheldPaths: List<String>, files: List<SubmittedFile>, receivedAt: Instant,
    ): PracticeOutcome<SubmissionResult> {
        val limit = Duration.ofSeconds(problem.meta.timeLimitSeconds.toLong())
        val deadline = receivedAt.plus(limit).plus(SUBMISSION_ALLOWANCE)
        val tests = problem.tests.map(::runFileOf)
        val expectedTests = when (val expected = expectedTests(requestId, problem, tests, deadline)) {
            is PracticeOutcome.Done -> expected.value
            is PracticeOutcome.Rejected -> return expected
        }
        // judge 에 필요한 시간(러너의 벽시계 상한)이 남지 않았으면 부르지 않는다 — 저장된 baseline 으로 다음 제출이 바로 채점한다
        if (Duration.between(clock.instant(), deadline) < limit.plus(RUNNER_PREPARATION)) {
            return rejected(requestId, "submit", PracticeRejection.RUNNER_TIMEOUT, "path=${problem.path} reason=no_time_for_judge")
        }
        val verdict = when (val result = runner.run(requestId, RunRequest(RunMode.JUDGE, problem.meta.language, problem.meta.timeLimitSeconds, runFiles, tests, expectedTests), deadline)) {
            is RunResult.Verdict -> result
            is RunResult.Refused -> return rejected(requestId, "submit", rejectionOf(result.reason), "path=${problem.path} mode=judge runner=${result.reason.name.lowercase()}")
        }
        if (!isTrustworthy(verdict, expectedTests)) return untrustworthy(requestId, problem, RunMode.JUDGE, verdict)
        // 기록 = 응답(§19 제출 5). NUL 은 PostgreSQL 의 TEXT · jsonb 가 받지 않는다 — 기록하기 전에 U+FFFD 로(러너에는 낸 바이트 그대로 갔다 · §21)
        val submission = PracticeSubmission(
            UUID.randomUUID(), problem.path, problem.contentSha, verdict.status, verdict.reason?.let(::withoutNul),
            verdict.tests.map { test -> TestOutcome(withoutNul(test.name), withoutNul(test.outcome), test.message?.let(::withoutNul), test.durationSeconds) },
            withoutNul(verdict.output), verdict.outputTruncated,
            (withheldPaths + verdict.overwrittenPaths).map(::withoutNul).distinct().sorted(), verdict.rejectedPaths.map(::withoutNul),
            // 낸 그대로(빼고 보낸 테스트 경로의 파일 포함) — 다시 열어 이어 쓸 수 있게
            files.map { file -> SubmittedFile(file.path, withoutNul(file.content)) },
            (verdict.durationSeconds * 1000).roundToLong(), verdict.runtime?.let(::withoutNul),
            receivedAt.truncatedTo(ChronoUnit.MICROS),   // 기록(TIMESTAMPTZ)의 정밀도와 같게 — 응답과 다시 연 한 건의 시각이 같다
        )
        val recorded = try {
            records.recordSubmission(submission)
            true
        } catch (failure: DataAccessException) {
            requestLog.log(requestId, "practice submission not recorded path=${problem.path}: ${failure.javaClass.simpleName}", "warning")
            false
        }
        requestLog.log(requestId, "practice submission path=${problem.path} status=${verdict.status.wire} tests=${verdict.tests.size} recorded=$recorded")
        return PracticeOutcome.Done(SubmissionResult(submission, recorded))
    }

    /**
     * 기대 목록 — (문제 · 판 · baseline 의 판)으로 저장된 것, 없으면 그 판의 `solution/` + `tests/` 로 baseline 을 돌려 얻는다.
     * baseline 이 판정을 냈고 `passed` 가 아니면 깨진 문제(502 — 저장하지 않는다). 판정을 내지 못하면 judge 와 같은 답.
     * 기록의 장애는 채점을 막지 않는다(없는 것으로 보고 돌리고, 저장하지 못해도 이어 간다).
     */
    private fun expectedTests(requestId: String, problem: PracticeProblem, tests: List<RunFile>, deadline: Instant): PracticeOutcome<List<String>> {
        val stored = try {
            records.findBaseline(problem.path, problem.contentSha, baselineEpoch)
        } catch (failure: DataAccessException) {
            requestLog.log(requestId, "practice baseline unreadable path=${problem.path}: ${failure.javaClass.simpleName}", "warning")
            null
        }
        if (stored != null) return PracticeOutcome.Done(stored)
        val request = RunRequest(RunMode.BASELINE, problem.meta.language, problem.meta.timeLimitSeconds, problem.solution.map(::runFileOf), tests, null)
        val verdict = when (val result = runner.run(requestId, request, deadline)) {
            is RunResult.Verdict -> result
            is RunResult.Refused -> return rejected(requestId, "submit", rejectionOf(result.reason), "path=${problem.path} mode=baseline runner=${result.reason.name.lowercase()}")
        }
        if (!isTrustworthy(verdict, expectedTests = null)) return untrustworthy(requestId, problem, RunMode.BASELINE, verdict)
        if (verdict.status != RunStatus.PASSED) {
            // 러너의 까닭은 낱말 꼴일 때만 싣는다(`build_failed` 등 — §27 지적 5) · rejected 면 거절된 경로들. 자유로운 글 · 메시지는 싣지 않는다(§21)
            val reasonWord = verdict.reason?.takeIf { REASON_WORD.matches(it) }?.let { " reason=$it" } ?: ""
            requestLog.log(requestId, "practice problem broken path=${problem.path} baseline=${verdict.status.wire}$reasonWord${if (verdict.status == RunStatus.REJECTED) rejectedPathsField(verdict.rejectedPaths) else ""}", "warning")
            return PracticeOutcome.Rejected(PracticeRejection.PROBLEM_BROKEN, "모범 답안이 테스트를 통과하지 못했다: ${verdict.status.wire}")
        }
        val names = verdict.tests.map { it.name }
        try {
            records.saveBaseline(problem.path, problem.contentSha, baselineEpoch, names, clock.instant())
        } catch (failure: DataAccessException) {
            requestLog.log(requestId, "practice baseline not saved path=${problem.path}: ${failure.javaClass.simpleName}", "warning")
        }
        return PracticeOutcome.Done(names)
    }

    private fun runFileOf(file: ProblemFile) = RunFile(file.path, file.bytes)

    /**
     * 러너의 `passed` 를 판정으로 받는가(§21 · §22) — 테스트가 하나 이상 · 전부 `passed` · 이름이 겹치지 않음 · 이름에 NUL 이 없음(기록 · 기대 목록에 그대로
     * 남길 수 없다 — baseline 이면 저장에 실패해 제출마다 다시 돌게 된다), judge 면 이름의 집합이 보낸 [expectedTests] 와 같음.
     * `passed` 가 아닌 판정의 이름은 보지 않는다
     */
    private fun isTrustworthy(verdict: RunResult.Verdict, expectedTests: List<String>?): Boolean {
        if (verdict.status != RunStatus.PASSED) return true
        val names = verdict.tests.map { it.name }
        if (names.isEmpty() || verdict.tests.any { it.outcome != RunStatus.PASSED.wire } || names.toSet().size != names.size) return false
        if (names.any { '\u0000' in it }) return false
        return expectedTests == null || names.toSet() == expectedTests.toSet()
    }

    /** 계약 밖의 `passed` — 판정으로 받지 않는다(기록 · 저장하지 않고 503 · 조용히 통과로 적지 않는다) */
    private fun untrustworthy(requestId: String, problem: PracticeProblem, mode: RunMode, verdict: RunResult.Verdict): PracticeOutcome.Rejected {
        requestLog.log(requestId, "practice runner answer rejected path=${problem.path} mode=${mode.name.lowercase()} status=${verdict.status.wire} tests=${verdict.tests.size}", "warning")
        return PracticeOutcome.Rejected(PracticeRejection.RUNNER_UNAVAILABLE)
    }

    private fun withoutNul(text: String): String = text.replace('\u0000', '\uFFFD')

    /**
     * baseline 이 `rejected` 일 때 WARN 에 붙일 거절된 경로들(러너가 준 차례 · 처음 [LOGGED_REJECTED_PATHS]개 · 넘으면 남은 수) — 없으면 빈 글.
     * 러너가 준 글자라 제어 문자와 줄 구분 문자(U+2028 · U+2029)는 `\uXXXX` 로 적어 로그 한 줄을 지어내지 못하게 하고, 경로 하나는 [LOGGED_PATH_CHARS]자까지(넘으면 `…`).
     */
    private fun rejectedPathsField(paths: List<String>): String {
        if (paths.isEmpty()) return ""
        val shown = paths.take(LOGGED_REJECTED_PATHS).joinToString(",") { path ->
            val escaped = path.map { char -> if (char.isISOControl() || char == '\u2028' || char == '\u2029') "\\u%04x".format(char.code) else char.toString() }.joinToString("")
            if (escaped.length > LOGGED_PATH_CHARS) escaped.take(LOGGED_PATH_CHARS) + "…" else escaped
        }
        val more = paths.size - LOGGED_REJECTED_PATHS
        return " rejected_paths=$shown" + if (more > 0) " more=$more" else ""
    }

    private fun rejectionOf(refusal: RunRefusal): PracticeRejection = when (refusal) {
        RunRefusal.UNAVAILABLE -> PracticeRejection.RUNNER_UNAVAILABLE
        RunRefusal.BUSY -> PracticeRejection.RUNNER_BUSY
        RunRefusal.LIMIT_REACHED -> PracticeRejection.RUNNER_LIMIT_REACHED
        RunRefusal.TIMEOUT -> PracticeRejection.RUNNER_TIMEOUT
    }
}
