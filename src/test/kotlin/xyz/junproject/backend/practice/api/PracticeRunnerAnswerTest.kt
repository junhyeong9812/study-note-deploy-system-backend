package xyz.junproject.backend.practice.api

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.practice.FakePracticeRecords
import xyz.junproject.backend.practice.FakeRunnerServer
import xyz.junproject.backend.practice.FakeRunnerServer.Companion.verdict
import xyz.junproject.backend.practice.PracticeFixtures.BASE_TESTS
import xyz.junproject.backend.practice.PracticeFixtures.HEAD
import xyz.junproject.backend.practice.PracticeFixtures.SUM
import xyz.junproject.backend.practice.PracticeTestBed

/**
 * 러너의 답을 더 의심한다(명세 §21 — P3-3 리뷰 1차):
 * - 같은 칸 두 번인 JSON 은 계약 밖 · `passed` 는 테스트가 하나 이상이고 전부 `passed` 이며 이름이 겹치지 않을 때만 판정 ·
 *   judge 의 `passed` 는 이름의 집합이 보낸 기대 목록과 같을 때만 · baseline 의 `passed` 는 이름이 하나 이상일 때만 저장 — 아니면 503 `runner_unavailable`.
 * - 러너의 응답 몸은 2MiB 까지만 읽는다 — 넘으면 503.
 * - 요청을 만들거나 보내다 난 예외(틀린 `RUNNER_URL` 등)는 503 `runner_unavailable`(500 이 아니다).
 * 모두 기록 0줄(조용히 통과로 적지 않는다).
 */
class PracticeRunnerAnswerTest {
    private val beds = mutableListOf<PracticeTestBed>()
    private val bed = newBed()
    @AfterEach fun close() = beds.forEach { it.close() }

    private fun newBed(runnerUrl: String? = null) = PracticeTestBed(records = FakePracticeRecords(), runnerUrl = runnerUrl).also { beds += it }

    private fun test(name: String, outcome: String = "passed") =
        """{"name":"$name","outcome":"$outcome","message":"","duration_seconds":0.01}"""

    private fun assertNotRecorded(local: PracticeTestBed, what: String) {
        assertTrue(local.records.submissions.isEmpty(), "$what: 기록했다 ${local.records.submissions.map { it.status }}")
        assertTrue(local.records.calls.none { it == "recordSubmission" }, "$what: recordSubmission 을 불렀다")
    }

    // 지키는 줄: §21 "러너의 답을 더 의심한다" — 같은 칸 두 번 · passed 의 조건 셋 · judge 의 이름 집합 → 503 runner_unavailable · 기록 0줄
    @Test
    fun `judge 의 답이 계약 밖이면 503 runner_unavailable 이고 기록하지 않는다`() {
        val tail = """"output":"2 passed","output_truncated":false,"duration_seconds":1.0,"overwritten_paths":[],"runtime":"runc""""
        val cases = linkedMapOf(
            "같은 칸 두 번(failed 다음 passed)" to """{"status":"failed","status":"passed","reason":"","tests":[${test(BASE_TESTS[0])},${test(BASE_TESTS[1])}],$tail}""",
            "같은 칸 두 번(passed 다음 failed)" to """{"status":"passed","reason":"","tests":[${test(BASE_TESTS[0])},${test(BASE_TESTS[1])}],"status":"failed",$tail}""",
            "같은 칸 두 번(tests)" to """{"status":"passed","reason":"","tests":[],"tests":[${test(BASE_TESTS[0])},${test(BASE_TESTS[1])}],$tail}""",
            "passed 인데 tests 가 빈 배열" to verdict(tests = emptyList()),
            "passed 인데 한 테스트가 failed" to verdict(tests = listOf(BASE_TESTS[0] to "passed", BASE_TESTS[1] to "failed")),
            "passed 인데 같은 이름이 두 번" to verdict(tests = listOf(BASE_TESTS[0] to "passed", BASE_TESTS[0] to "passed", BASE_TESTS[1] to "passed")),
            "judge 의 passed 인데 기대 목록에서 하나 빠짐" to verdict(tests = listOf(BASE_TESTS[0] to "passed")),
            "judge 의 passed 인데 기대 목록에 없는 이름이 하나 남음" to verdict(tests = (BASE_TESTS + "test_sum::test_extra").map { it to "passed" }),
        )
        bed.records.baselines[Triple(SUM, HEAD, "1")] = BASE_TESTS
        cases.forEach { (what, body) ->
            bed.runner.reply = { FakeRunnerServer.Reply(200, body) }
            val response = bed.submit()
            assertEquals(503, response.status, "$what: ${response.contentAsString}")
            assertEquals("runner_unavailable", bed.errorCode(response), what)
        }
        assertEquals(cases.size, bed.runner.calls.size, "준비: 사례마다 judge 한 번")
        assertNotRecorded(bed, "judge")
    }

    // 대조군 — 같은 규칙의 안쪽: 이름의 "집합"이 같으면 차례가 달라도 판정이다(테스트가 고쳐진 구현에서 초록이 될 수 있음을 보인다)
    @Test
    fun `judge 의 passed 가 기대 목록과 같은 이름의 집합이면 차례가 달라도 판정이고 기록한다`() {
        bed.records.baselines[Triple(SUM, HEAD, "1")] = BASE_TESTS
        bed.runner.reply = { FakeRunnerServer.Reply(200, verdict(tests = BASE_TESTS.reversed().map { it to "passed" })) }
        val response = bed.submit()
        assertEquals(200, response.status, response.contentAsString)
        assertEquals("passed", bed.data(response)["status"])
        assertEquals(1, bed.records.submissions.size)
    }

    // 지키는 줄: §21 "baseline 의 passed 는 이름이 하나 이상일 때만 저장한다" + passed 의 조건(전부 passed · 이름이 겹치지 않음) — 아니면 503 · 저장 안 함 · judge 안 부름
    @Test
    fun `baseline 의 passed 가 계약 밖이면 저장하지 않고 judge 를 부르지 않으며 503 이다`() {
        val cases = linkedMapOf(
            "tests 가 빈 배열" to verdict(tests = emptyList()),
            "한 테스트가 failed" to verdict(tests = listOf(BASE_TESTS[0] to "passed", BASE_TESTS[1] to "failed")),
            "같은 이름이 두 번" to verdict(tests = listOf(BASE_TESTS[0] to "passed", BASE_TESTS[0] to "passed")),
        )
        cases.forEach { (what, body) ->
            val local = newBed()
            local.runner.reply = { FakeRunnerServer.Reply(200, body) }
            val response = local.submit()
            assertEquals(503, response.status, "$what: ${response.contentAsString}")
            assertEquals("runner_unavailable", local.errorCode(response), what)
            assertEquals(listOf("baseline"), local.runner.modes(), "$what: judge 를 불렀다")
            assertTrue(local.records.baselines.isEmpty(), "$what: 계약 밖의 baseline 을 저장했다 ${local.records.baselines}")
            assertNotRecorded(local, what)
        }
    }

    // 지키는 줄: §21 "러너의 응답 몸에 상한 — 2MiB 까지만 읽는다 · 넘으면 503"
    @Test
    fun `러너의 응답 몸이 2MiB 를 넘으면 503 runner_unavailable 이고 기록하지 않는다`() {
        bed.records.baselines[Triple(SUM, HEAD, "1")] = BASE_TESTS
        bed.runner.reply = { FakeRunnerServer.Reply(200, verdict(output = "a".repeat(3 * 1024 * 1024))) }
        val response = bed.submit()
        assertEquals(503, response.status, response.contentAsString.take(300))
        assertEquals("runner_unavailable", bed.errorCode(response))
        assertNotRecorded(bed, "3MiB")
    }

    // 대조군 — 상한 안쪽(1MiB 의 출력 · 몸은 2MiB 아래)은 그대로 판정이다
    @Test
    fun `러너의 응답 몸이 2MiB 아래면 판정이다`() {
        bed.records.baselines[Triple(SUM, HEAD, "1")] = BASE_TESTS
        val output = "b".repeat(1024 * 1024)
        bed.runner.reply = { FakeRunnerServer.Reply(200, verdict(output = output)) }
        val response = bed.submit()
        assertEquals(200, response.status, response.contentAsString.take(300))
        assertEquals(output, bed.records.submissions.single().output)
    }

    // 지키는 줄: §21 "러너를 부르다 나는 예외 — 틀린 RUNNER_URL 등 요청을 만들거나 보내다 난 예외는 503 runner_unavailable(500 이 아니다)"
    @Test
    fun `RUNNER_URL 이 주소의 꼴이 아니면 500 이 아니라 503 runner_unavailable 이다`() {
        listOf("ht!tp://x", "http://exa mple.com", "runner:8080").forEach { url ->
            val local = runCatching { newBed(runnerUrl = url) }
            assertTrue(local.isSuccess, "$url: 러너 클라이언트를 만드는 데서 예외가 났다 ${local.exceptionOrNull()}")
            val response = local.getOrThrow().submit()
            assertEquals(503, response.status, "$url: ${response.contentAsString}")
            assertEquals("runner_unavailable", local.getOrThrow().errorCode(response), url)
            assertNotRecorded(local.getOrThrow(), url)
        }
    }
}
