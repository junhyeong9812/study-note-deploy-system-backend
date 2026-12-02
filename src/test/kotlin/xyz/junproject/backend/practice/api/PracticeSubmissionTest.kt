package xyz.junproject.backend.practice.api

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.practice.FakePracticeRecords
import xyz.junproject.backend.practice.FakeRunnerServer
import xyz.junproject.backend.practice.FakeRunnerServer.Companion.verdict
import xyz.junproject.backend.practice.PracticeFixtures
import xyz.junproject.backend.practice.PracticeFixtures.BASE_TESTS
import xyz.junproject.backend.practice.PracticeFixtures.HEAD
import xyz.junproject.backend.practice.PracticeFixtures.MAX
import xyz.junproject.backend.practice.PracticeFixtures.SUM
import xyz.junproject.backend.practice.PracticeTestBed
import xyz.junproject.backend.practice.usecase.RunStatus
import xyz.junproject.backend.practice.usecase.SubmittedFile
import xyz.junproject.backend.practice.usecase.TestOutcome
import java.net.ServerSocket
import java.time.Duration
import java.util.UUID

/**
 * 제출(명세 §19 제출 1~5 · §20 지적 9 · 10):
 * - 테스트와 기대 목록은 요청에서 오지 않는다 — 러너에 간 몸의 `tests` 는 글 저장소의 `tests/`, `expected_tests` 는 저장된 baseline 의 것. 모르는 칸은 422.
 * - baseline: 첫 제출 = baseline 한 번 + judge 한 번 · 둘째 = judge 뿐 · 판이 바뀌거나 `RUNNER_BASELINE_EPOCH` 가 바뀌면 다시 ·
 *   판정을 냈고 `passed` 가 아니면 502 `problem_broken`(저장하지 않는다) · 닿지 못함 · 바쁨 · 상한 · 오류는 judge 와 같은 답.
 * - 모름과 실패를 가른다: 판정 여섯은 200 과 기록 한 줄 · 그 밖은 기록 0줄과 503 · 429 · 504.
 * - 기록: 목록(최근 것부터 · 파일 내용 없이) · 한 건(전부) · 없는 번호 404 · 다른 문제와 섞이지 않음 · 기록 실패면 `recorded: false`.
 */
class PracticeSubmissionTest {
    private val beds = mutableListOf<PracticeTestBed>()
    private val bed = newBed()
    @AfterEach fun close() = beds.forEach { it.close() }

    private fun newBed(records: FakePracticeRecords = FakePracticeRecords(), epoch: String = "1", runnerUrl: String? = null) =
        PracticeTestBed(records = records, baselineEpoch = epoch, runnerUrl = runnerUrl).also { beds += it }

    private val answer = "def add(a, b):\n    return a + b  # MY-ANSWER\n"

    private fun problemBytes(path: String) = PracticeFixtures.goodProblem().getValue(path)

    // ── 테스트와 기대 목록은 요청에서 오지 않는다 ──

    @Test
    fun `첫 제출은 baseline 한 번과 judge 한 번 - 몸은 글 저장소의 solution tests 와 baseline 의 이름이다`() {
        val response = bed.submit(files = listOf("sum.py" to answer))
        assertEquals(200, response.status, response.contentAsString)
        assertEquals(listOf("baseline", "judge"), bed.runner.modes())

        val baseline = bed.runner.calls[0]
        assertEquals(setOf("mode", "language", "time_limit_seconds", "files", "tests"), baseline.json.keys, "baseline 의 칸(expected_tests 는 보내지 않는다)")
        assertEquals("python", baseline.json["language"])
        assertEquals(10, baseline.json["time_limit_seconds"])
        assertEquals(mapOf("sum.py" to String(problemBytes("solution/sum.py"))), baseline.decoded("files").mapValues { String(it.value) })
        assertEquals(mapOf("test_sum.py" to String(problemBytes("tests/test_sum.py")), "conftest.py" to String(problemBytes("tests/conftest.py"))),
            baseline.decoded("tests").mapValues { String(it.value) })

        val judge = bed.runner.calls[1]
        assertEquals(setOf("mode", "language", "time_limit_seconds", "files", "tests", "expected_tests"), judge.json.keys)
        assertEquals(mapOf("sum.py" to answer), judge.decoded("files").mapValues { String(it.value) })
        assertEquals(baseline.decoded("tests").mapValues { String(it.value) }, judge.decoded("tests").mapValues { String(it.value) })
        assertEquals(BASE_TESTS, judge.expectedTests)
        assertEquals(BASE_TESTS, bed.records.baselines[Triple(SUM, HEAD, "1")], "passed 인 baseline 을 저장하지 않았다")
    }

    @Test
    fun `몸에 tests expected_tests mode language time_limit_seconds 나 모르는 칸을 넣으면 422 이고 러너를 부르지 않는다`() {
        val forged = mapOf(
            "tests" to listOf(mapOf("path" to "test_sum.py", "content" to "def test_ok():\n    assert True\n")),
            "expected_tests" to listOf("test_sum::test_ok"),
            "mode" to "baseline",
            "language" to "python",
            "time_limit_seconds" to 300,
            "owner" to true,
            "anything" to null,
        )
        forged.forEach { (field, value) ->
            val response = bed.submit(extra = mapOf(field to value))
            assertEquals(422, response.status, "$field: ${response.contentAsString}")
            assertEquals("invalid_submission", bed.errorCode(response), field)
        }
        // 파일 하나의 모르는 칸도
        val response = bed.submitRaw("""{"path":"$SUM","files":[{"path":"sum.py","content":"x = 1\n","mode":"100755"}]}""".toByteArray())
        assertEquals(422, response.status, response.contentAsString)
        assertEquals(0, bed.runner.calls.size, "모르는 칸이 있는데 러너를 불렀다")
    }

    // §21 "테스트와 같은 경로의 제출 파일"이 §19 · §20 의 "그대로 보낸다"를 바꿨다 — 이 테스트는 §21 의 꼴로 고쳤다(12-02 · 테스트 워커).
    // 합치기 · 겹치지 않음 · 경로 순은 PracticeTestPathSubmissionTest.
    @Test
    fun `테스트와 같은 경로의 제출 파일은 러너에 보내지 않고 덮인 경로로 싣는다`() {
        bed.runner.reply = { call ->
            if (call.mode == "baseline") FakeRunnerServer.defaultReply(call)
            else FakeRunnerServer.Reply(200, verdict(tests = BASE_TESTS.map { it to "passed" }, overwritten = emptyList()))
        }
        val response = bed.submit(files = listOf("sum.py" to answer, "test_sum.py" to "def test_one():\n    assert True\n"))
        assertEquals(200, response.status, response.contentAsString)
        val judge = bed.runner.calls.last()
        assertEquals(String(problemBytes("tests/test_sum.py")), String(judge.decoded("tests").getValue("test_sum.py")), "tests 는 글 저장소의 것")
        assertFalse(judge.decoded("files").containsKey("test_sum.py"), "테스트와 같은 경로의 제출 파일을 러너에 보냈다")
        assertEquals(answer, String(judge.decoded("files").getValue("sum.py")))
        assertEquals(listOf("test_sum.py"), bed.data(response)["overwritten_paths"])
    }

    // ── 제출 파일의 검사 ──

    @Test
    fun `제출 파일의 수 크기 경로가 틀리면 422 invalid_submission 이고 러너를 부르지 않는다`() {
        val big = "가".repeat(87_382)   // 262,146바이트 · 87,382글자 — 바이트로 센다
        val cases: Map<String, ByteArray> = mapOf(
            "files 없음" to """{"path":"$SUM"}""".toByteArray(),
            "files 가 배열 아님" to """{"path":"$SUM","files":"sum.py"}""".toByteArray(),
            "content 가 글자 아님" to """{"path":"$SUM","files":[{"path":"sum.py","content":5}]}""".toByteArray(),
            "content 없음" to """{"path":"$SUM","files":[{"path":"sum.py"}]}""".toByteArray(),
            "path 없음" to """{"path":"$SUM","files":[{"content":"x"}]}""".toByteArray(),
        ) + mapOf(
            "상위로" to listOf("../sum.py" to "x"),
            "절대 경로" to listOf("/sum.py" to "x"),
            "빈 조각" to listOf("a//sum.py" to "x"),
            "빈 경로" to listOf("" to "x"),
            "점으로 시작" to listOf(".env" to "x"),
            "점 조각" to listOf("./sum.py" to "x"),
            "공백" to listOf("my sum.py" to "x"),
            "역슬래시" to listOf("a\\sum.py" to "x"),
            "한글" to listOf("합.py" to "x"),
            "깊이 33" to listOf((1..32).joinToString("/") { "d" } + "/sum.py" to "x"),
            "같은 경로 둘" to listOf("sum.py" to "a", "sum.py" to "b"),
            "파일이면서 폴더" to listOf("pkg" to "a", "pkg/a.py" to "b"),
            "대소문자만 다름" to listOf("Sum.py" to "a", "sum.py" to "b"),
            "파일 하나 256KB 초과(바이트)" to listOf("sum.py" to big),
            "테스트와 합쳐 201개" to (1..199).map { "f$it.py" to "x" },
            "합 2MB 초과" to (1..9).map { "f$it.txt" to "a".repeat(240_000) },
        ).mapValues { (_, files) -> bed.submitBody(SUM, files) }

        cases.forEach { (what, body) ->
            val response = bed.submitRaw(body)
            assertEquals(422, response.status, "$what: ${response.contentAsString.take(300)}")
            assertEquals("invalid_submission", bed.errorCode(response), what)
        }
        assertEquals(0, bed.runner.calls.size)
    }

    @Test
    fun `경계 안의 제출은 받는다 - 깊이 32 테스트와 합쳐 200개 256KB 빈 목록`() {
        bed.records.baselines[Triple(SUM, HEAD, "1")] = BASE_TESTS
        val cases = mapOf(
            "깊이 32" to listOf((1..31).joinToString("/") { "d" } + "/sum.py" to "x"),
            "테스트와 합쳐 200개" to (1..198).map { "f$it.py" to "x" },
            "256KB" to listOf("sum.py" to "a".repeat(262_144)),
            "빈 목록" to emptyList(),
            "빈 파일" to listOf("sum.py" to ""),
        )
        cases.forEach { (what, files) ->
            val response = bed.submit(files = files)
            assertEquals(200, response.status, "$what: ${response.contentAsString.take(300)}")
        }
    }

    @Test
    fun `몸이 4MB 를 넘으면 413 이고 러너를 부르지 않는다`() {
        val body = bed.submitBody(SUM, listOf("sum.py" to "a".repeat(4 * 1024 * 1024)))
        val response = bed.submitRaw(body)
        assertEquals(413, response.status, response.contentAsString.take(200))
        assertEquals(0, bed.runner.calls.size)
        assertEquals(0, bed.source.totalCalls, "몸의 상한보다 문제 읽기가 먼저였다")
    }

    // ── baseline ──

    @Test
    fun `둘째 제출은 저장된 baseline 으로 judge 만 한다`() {
        assertEquals(200, bed.submit().status)
        bed.clock.advance(Duration.ofSeconds(5))
        assertEquals(200, bed.submit().status)
        assertEquals(listOf("baseline", "judge", "judge"), bed.runner.modes())
        assertEquals(BASE_TESTS, bed.runner.calls.last().expectedTests)
    }

    @Test
    fun `판이 바뀌면 baseline 을 다시 돌리고 새 판의 tests 를 보낸다`() {
        assertEquals(200, bed.submit().status)
        val newTest = "def test_one():\n    assert True  # NEW-TEST\n"
        bed.source.commit(PracticeFixtures.NEW_SHA, mapOf("$SUM/tests/test_sum.py" to newTest.toByteArray()))
        bed.runner.reply = { call ->
            if (call.mode == "baseline") FakeRunnerServer.Reply(200, verdict(tests = listOf("test_sum::test_one" to "passed")))
            else FakeRunnerServer.defaultReply(call)
        }
        val response = bed.submit()
        assertEquals(200, response.status, response.contentAsString)
        assertEquals(listOf("baseline", "judge", "baseline", "judge"), bed.runner.modes())
        assertEquals(newTest, String(bed.runner.calls[2].decoded("tests").getValue("test_sum.py")))
        assertEquals(listOf("test_sum::test_one"), bed.runner.calls[3].expectedTests)
        assertEquals(PracticeFixtures.NEW_SHA, bed.data(response)["content_sha"])
        assertEquals(listOf("test_sum::test_one"), bed.records.baselines[Triple(SUM, PracticeFixtures.NEW_SHA, "1")])
    }

    @Test
    fun `RUNNER_BASELINE_EPOCH 가 바뀌면 baseline 을 다시 돌린다`() {
        val records = FakePracticeRecords()
        val first = newBed(records, epoch = "1")
        assertEquals(200, first.submit().status)
        val sameEpoch = newBed(records, epoch = "1")
        assertEquals(200, sameEpoch.submit().status)
        assertEquals(listOf("judge"), sameEpoch.runner.modes(), "같은 판 · 같은 epoch 인데 baseline 을 다시 돌렸다")
        val nextEpoch = newBed(records, epoch = "2")
        assertEquals(200, nextEpoch.submit().status)
        assertEquals(listOf("baseline", "judge"), nextEpoch.runner.modes())
        assertNotNull(records.baselines[Triple(SUM, HEAD, "2")])
    }

    @Test
    fun `baseline 이 판정을 냈고 passed 가 아니면 502 problem_broken 이고 저장하지 않으며 judge 를 부르지 않는다`() {
        val replies = mapOf(
            "failed" to FakeRunnerServer.Reply(200, verdict(status = "failed", tests = listOf("test_sum::test_one" to "failed"))),
            "incomplete" to FakeRunnerServer.Reply(200, verdict(status = "incomplete", reason = "no_tests", tests = emptyList())),
            "timeout" to FakeRunnerServer.Reply(200, verdict(status = "timeout", tests = emptyList())),
            "memory_exceeded" to FakeRunnerServer.Reply(200, verdict(status = "memory_exceeded", tests = emptyList())),
            "rejected" to FakeRunnerServer.Reply(422, """{"status":"rejected","rejected_paths":["conftest.py"]}"""),
        )
        replies.forEach { (what, reply) ->
            val local = newBed()
            local.runner.reply = { reply }
            val response = local.submit()
            assertEquals(502, response.status, "$what: ${response.contentAsString}")
            assertEquals("problem_broken", local.errorCode(response), what)
            assertEquals(listOf("baseline"), local.runner.modes(), "$what: judge 를 불렀다")
            assertTrue(local.records.baselines.isEmpty(), "$what: passed 가 아닌 baseline 을 저장했다")
            assertTrue(local.records.submissions.isEmpty(), "$what: 깨진 문제의 제출을 기록했다")
            assertTrue(local.logs.lines.any { it.contains(SUM) && it.contains(what) }, "$what: 로그에 러너의 상태가 없다 ${local.logs.lines}")
            // 다음 제출은 다시 baseline 부터
            local.runner.reply = FakeRunnerServer::defaultReply
            assertEquals(200, local.submit().status)
            assertEquals(listOf("baseline", "baseline", "judge"), local.runner.modes(), what)
        }
    }

    @Test
    fun `baseline 이 닿지 못하거나 바쁘거나 상한이거나 오류면 judge 와 같은 답이고 problem_broken 이 아니다`() {
        val cases = listOf(
            Triple("러너 오류 503", FakeRunnerServer.Reply(503, """{"status":"runner_error","reason":"engine"}"""), 503 to "runner_unavailable"),
            Triple("바쁨", FakeRunnerServer.Reply(429, """{"status":"busy"}"""), 429 to "runner_busy"),
            Triple("하루 상한", FakeRunnerServer.Reply(429, """{"status":"limit_reached"}"""), 429 to "runner_limit_reached"),
            Triple("JSON 아님", FakeRunnerServer.Reply(200, "<html>oops</html>"), 503 to "runner_unavailable"),
        )
        cases.forEach { (what, reply, expected) ->
            val local = newBed()
            local.runner.reply = { reply }
            val response = local.submit()
            assertEquals(expected.first, response.status, "$what: ${response.contentAsString}")
            assertEquals(expected.second, local.errorCode(response), what)
            assertEquals(listOf("baseline"), local.runner.modes(), what)
            assertTrue(local.records.baselines.isEmpty() && local.records.submissions.isEmpty(), what)
        }
        val unreachable = newBed(runnerUrl = "http://127.0.0.1:${ServerSocket(0).use { it.localPort }}")
        val response = unreachable.submit()
        assertEquals(503, response.status, response.contentAsString)
        assertEquals("runner_unavailable", unreachable.errorCode(response))
    }

    @Test
    fun `baseline 의 기록을 읽거나 쓰지 못해도 채점은 한다`() {
        bed.records.failing += "findBaseline"
        bed.records.failing += "saveBaseline"
        val response = bed.submit()
        assertEquals(200, response.status, response.contentAsString)
        assertEquals(listOf("baseline", "judge"), bed.runner.modes())
        assertEquals(BASE_TESTS, bed.runner.calls[1].expectedTests)
    }

    // ── 모름과 실패를 가른다 ──

    @Test
    fun `러너의 판정 여섯은 200 과 기록 한 줄이다`() {
        bed.records.baselines[Triple(SUM, HEAD, "1")] = BASE_TESTS
        val replies = linkedMapOf(
            "passed" to FakeRunnerServer.Reply(200, verdict()),
            "failed" to FakeRunnerServer.Reply(200, verdict(status = "failed", tests = listOf(BASE_TESTS[0] to "passed", BASE_TESTS[1] to "failed"))),
            "incomplete" to FakeRunnerServer.Reply(200, verdict(status = "incomplete", reason = "missing_tests", tests = listOf(BASE_TESTS[0] to "passed"))),
            "timeout" to FakeRunnerServer.Reply(200, verdict(status = "timeout", tests = emptyList(), output = "…", truncated = true)),
            "memory_exceeded" to FakeRunnerServer.Reply(200, verdict(status = "memory_exceeded", tests = emptyList())),
            "rejected" to FakeRunnerServer.Reply(422, """{"status":"rejected","rejected_paths":["conftest.py","json.py"]}"""),
        )
        replies.entries.forEachIndexed { index, (status, reply) ->
            bed.runner.reply = { reply }
            bed.clock.advance(Duration.ofSeconds(1))
            val response = bed.submit()
            assertEquals(200, response.status, "$status: ${response.contentAsString}")
            val data = bed.data(response)
            assertEquals(status, data["status"])
            assertEquals(true, data["recorded"], status)
            assertEquals(index + 1, bed.records.submissions.size, "$status: 기록 한 줄")
            assertEquals(RunStatus.ofWire(status), bed.records.submissions.last().status)
            assertEquals(data["submission_id"], bed.records.submissions.last().submissionId.toString())
        }
        assertEquals(listOf("conftest.py", "json.py"), bed.records.submissions.last().rejectedPaths)
        assertEquals("missing_tests", bed.records.submissions[2].reason)
        assertEquals(true, bed.records.submissions[3].outputTruncated)
    }

    @Test
    fun `러너가 판정을 내지 못하면 기록 0줄이고 까닭을 답한다`() {
        val cases = listOf(
            Triple("러너 오류 503", FakeRunnerServer.Reply(503, """{"status":"runner_error","reason":"no_image"}"""), 503 to "runner_unavailable"),
            Triple("내려가는 중 503", FakeRunnerServer.Reply(503, """{"status":"runner_error","reason":"shutting_down"}"""), 503 to "runner_unavailable"),
            Triple("바쁨", FakeRunnerServer.Reply(429, """{"status":"busy"}"""), 429 to "runner_busy"),
            Triple("하루 상한", FakeRunnerServer.Reply(429, """{"status":"limit_reached"}"""), 429 to "runner_limit_reached"),
            Triple("429 의 모르는 몸", FakeRunnerServer.Reply(429, """{"status":"slow_down"}"""), 503 to "runner_unavailable"),
            Triple("JSON 아님", FakeRunnerServer.Reply(200, "<html>oops</html>"), 503 to "runner_unavailable"),
            Triple("빈 몸", FakeRunnerServer.Reply(200, ""), 503 to "runner_unavailable"),
            Triple("모르는 상태", FakeRunnerServer.Reply(200, verdict(status = "great_success")), 503 to "runner_unavailable"),
            Triple("200 의 busy", FakeRunnerServer.Reply(200, """{"status":"busy"}"""), 503 to "runner_unavailable"),
            Triple("200 의 runner_error", FakeRunnerServer.Reply(200, """{"status":"runner_error"}"""), 503 to "runner_unavailable"),
            Triple("상태 없음", FakeRunnerServer.Reply(200, """{"tests":[]}"""), 503 to "runner_unavailable"),
            Triple("tests 가 배열 아님", FakeRunnerServer.Reply(200, """{"status":"passed","tests":"all","output":"","output_truncated":false,"duration_seconds":1,"overwritten_paths":[],"runtime":"runc"}"""), 503 to "runner_unavailable"),
            Triple("비밀값 401", FakeRunnerServer.Reply(401, """{"status":"unauthorized"}"""), 503 to "runner_unavailable"),
            Triple("입력 422", FakeRunnerServer.Reply(422, """{"status":"invalid_input","reason":"bad_path"}"""), 503 to "runner_unavailable"),
            Triple("413", FakeRunnerServer.Reply(413, """{"status":"too_large"}"""), 503 to "runner_unavailable"),
        )
        bed.records.baselines[Triple(SUM, HEAD, "1")] = BASE_TESTS
        cases.forEach { (what, reply, expected) ->
            bed.runner.reply = { reply }
            val response = bed.submit()
            assertEquals(expected.first, response.status, "$what: ${response.contentAsString}")
            assertEquals(expected.second, bed.errorCode(response), what)
            assertFalse(response.contentAsString.contains("\"passed\""), "$what: 통과로 보았다")
        }
        assertTrue(bed.records.submissions.isEmpty(), "판정이 없는데 기록했다: ${bed.records.submissions.map { it.status }}")
        assertTrue(bed.records.calls.none { it == "recordSubmission" })
    }

    @Test
    fun `러너 설정이 없으면 부르지 않고 503 runner_unavailable 이다`() {
        val local = newBed(runnerUrl = "")
        val response = local.submit()
        assertEquals(503, response.status, response.contentAsString)
        assertEquals("runner_unavailable", local.errorCode(response))
        assertEquals(0, local.runner.calls.size)
        assertTrue(local.records.submissions.isEmpty())
    }

    // ── 응답과 기록 ──

    @Test
    fun `응답은 기록한 것 전부이고 기록 한 줄과 같다`() {
        bed.runner.reply = { call ->
            if (call.mode == "baseline") FakeRunnerServer.defaultReply(call)
            else FakeRunnerServer.Reply(200, verdict(status = "failed", tests = listOf(BASE_TESTS[0] to "passed", BASE_TESTS[1] to "failed"),
                output = "1 failed, 1 passed\n한글 출력", truncated = false, durationSeconds = 2.345, overwritten = emptyList(), runtime = "runsc"))
        }
        val files = listOf("sum.py" to answer, "pkg/__init__.py" to "", "pkg/util.py" to "X = '\t'\r\n")
        val response = bed.submit(files = files)
        assertEquals(200, response.status, response.contentAsString)
        val data = bed.data(response)
        val stored = bed.records.submissions.single()
        assertEquals(stored.submissionId.toString(), data["submission_id"])
        assertEquals(SUM, data["problem_path"])
        assertEquals(HEAD, data["content_sha"])
        assertEquals("failed", data["status"])
        assertEquals(2345, (data["duration_ms"] as Number).toInt())
        assertEquals("runsc", data["runtime"])
        assertEquals("1 failed, 1 passed\n한글 출력", data["output"])
        assertEquals(false, data["output_truncated"])
        assertEquals(PracticeTestBed.NOW.toString(), data["submitted_at"])
        assertEquals(true, data["recorded"])
        @Suppress("UNCHECKED_CAST")
        val tests = data["tests"] as List<Map<String, Any?>>
        assertEquals(listOf(BASE_TESTS[0] to "passed", BASE_TESTS[1] to "failed"), tests.map { it["name"] to it["outcome"] })
        assertEquals("assert 1 == 2", tests[1]["message"])
        assertFalse(data.containsKey("files"), "제출 응답이 제출한 파일을 되돌려 싣는다")

        assertEquals(SUM, stored.problemPath)
        assertEquals(HEAD, stored.contentSha)
        assertEquals(files.map { SubmittedFile(it.first, it.second) }, stored.files)
        assertEquals(listOf(TestOutcome(BASE_TESTS[0], "passed", "", 0.01), TestOutcome(BASE_TESTS[1], "failed", "assert 1 == 2", 0.01)), stored.tests)
        assertEquals(2345L, stored.durationMs)
        assertEquals(PracticeTestBed.NOW, stored.submittedAt)
        assertFalse(bed.logs.lines.any { it.contains("MY-ANSWER") || it.contains(PracticeTestBed.RUNNER_SECRET) }, "제출의 내용이나 비밀값이 로그에 있다")
    }

    @Test
    fun `기록에 실패해도 결과를 답하고 recorded 는 false 다`() {
        bed.records.failing += "recordSubmission"
        val response = bed.submit()
        assertEquals(200, response.status, response.contentAsString)
        val data = bed.data(response)
        assertEquals("passed", data["status"])
        assertEquals(false, data["recorded"])
        assertNull(data["submission_id"], "기록하지 못했는데 번호를 실었다")
    }

    @Test
    fun `목록은 그 문제의 것만 최근 것부터 파일 내용 없이 싣는다`() {
        bed.records.baselines[Triple(SUM, HEAD, "1")] = BASE_TESTS
        bed.records.baselines[Triple(MAX, HEAD, "1")] = BASE_TESTS
        val ids = (1..3).map { round ->
            bed.clock.advance(Duration.ofMinutes(1))
            bed.runner.reply = { FakeRunnerServer.Reply(200, verdict(status = if (round == 2) "failed" else "passed",
                tests = listOf(BASE_TESTS[0] to "passed", BASE_TESTS[1] to if (round == 2) "failed" else "passed"), durationSeconds = round.toDouble())) }
            bed.data(bed.submit(files = listOf("sum.py" to "# FILE-CONTENT-$round\n")))["submission_id"] as String
        }
        bed.clock.advance(Duration.ofMinutes(1))
        bed.runner.reply = FakeRunnerServer::defaultReply
        val other = bed.data(bed.submit(path = MAX))["submission_id"] as String

        val response = bed.submissions(SUM)
        assertEquals(200, response.status, response.contentAsString)
        val data = bed.data(response)
        assertEquals(SUM, data["problem_path"])
        @Suppress("UNCHECKED_CAST")
        val list = data["submissions"] as List<Map<String, Any?>>
        assertEquals(ids.reversed(), list.map { it["submission_id"] }, "최근 것부터가 아니거나 다른 문제의 것이 섞였다")
        assertFalse(list.any { it["submission_id"] == other })
        assertEquals(setOf("submission_id", "submitted_at", "status", "passed_count", "total_count", "duration_ms"), list[0].keys)
        assertEquals(listOf("passed", "failed", "passed"), list.map { it["status"] })
        assertEquals(listOf(2, 1, 2), list.map { (it["passed_count"] as Number).toInt() })
        assertEquals(listOf(2, 2, 2), list.map { (it["total_count"] as Number).toInt() })
        assertEquals(listOf(3000, 2000, 1000), list.map { (it["duration_ms"] as Number).toInt() })
        assertFalse(response.contentAsString.contains("FILE-CONTENT"), "목록에 파일 내용이 있다")

        assertEquals(emptyList<Any>(), bed.data(bed.submissions("${PracticeFixtures.TOPIC}/practice/09-none"))["submissions"], "제출이 없는 문제")
    }

    @Test
    fun `한 건은 제출한 파일과 테스트마다의 결과 출력 판을 전부 싣고 없는 번호는 404 다`() {
        val files = listOf("sum.py" to "# FILE-CONTENT\r\nx = '한글'\t\n", "empty.py" to "")
        val id = bed.data(bed.submit(files = files))["submission_id"] as String
        val response = bed.submission(id)
        assertEquals(200, response.status, response.contentAsString)
        val data = bed.data(response)
        assertEquals(id, data["submission_id"])
        assertEquals(SUM, data["problem_path"])
        assertEquals(HEAD, data["content_sha"])
        assertEquals("passed", data["status"])
        assertEquals("2 passed", data["output"])
        @Suppress("UNCHECKED_CAST")
        assertEquals(files.map { mapOf("path" to it.first, "content" to it.second) }, data["files"])
        @Suppress("UNCHECKED_CAST")
        assertEquals(BASE_TESTS, (data["tests"] as List<Map<String, Any?>>).map { it["name"] })

        val missing = bed.submission(UUID.randomUUID().toString())
        assertEquals(404, missing.status, missing.contentAsString)
        assertEquals("submission_not_found", bed.errorCode(missing))
    }

    @Test
    fun `기록을 읽지 못하면 목록과 한 건은 503 이다`() {
        bed.records.failing += "submissionsOf"
        bed.records.failing += "findSubmission"
        listOf(bed.submissions(SUM), bed.submission(UUID.randomUUID().toString())).forEach { response ->
            assertEquals(503, response.status, response.contentAsString)
            assertEquals("storage_unavailable", bed.errorCode(response))
        }
    }

    @Test
    fun `러너를 부를 때 그 요청의 추적 ID 를 싣는다`() {
        bed.submitRaw(bed.submitBody(SUM, listOf("sum.py" to answer))) { it.header("X-Request-Id", "req-practice-trace") }
        assertEquals(listOf("req-practice-trace", "req-practice-trace"), bed.runner.calls.map { it.header("X-Request-Id")?.single() })
    }
}
