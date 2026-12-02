package xyz.junproject.backend.practice.api

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.practice.FakeRunnerServer
import xyz.junproject.backend.practice.FakeRunnerServer.Companion.verdict
import xyz.junproject.backend.practice.PracticeFixtures.BASE_TESTS
import xyz.junproject.backend.practice.PracticeFixtures.HEAD
import xyz.junproject.backend.practice.PracticeFixtures.SUM
import xyz.junproject.backend.practice.PracticeTestBed

/**
 * 러너의 답 — 리뷰 2차(재점검)의 빈 곳(명세 §22):
 * - baseline 의 `passed` 인데 테스트 이름에 NUL → 계약 밖(저장하지 않고 503 `runner_unavailable`) — 저장에 실패해 제출마다 baseline 을 다시 돌리는 길을 막는다.
 * - judge 의 `passed` 인데 이름에 NUL → 503.
 * - 응답 몸의 상한(2 MiB = 2,097,152바이트)은 한 덩이(길이가 있는 몸)든 여러 덩이(chunked)든 같다 — 상한까지는 판정 · 1바이트라도 넘으면 503.
 */
class PracticeRunnerAnswerMoreTest {
    private val beds = mutableListOf<PracticeTestBed>()
    private val bed = newBed()
    @AfterEach fun close() = beds.forEach { it.close() }

    private fun newBed() = PracticeTestBed().also { beds += it }

    private val limit = 2 * 1024 * 1024

    /** passed 인 judge 의 답 — 몸이 정확히 [size] 바이트(출력을 'a' 로 채운다 · ASCII) */
    private fun passedOfSize(size: Int): String {
        val empty = verdict(output = "")
        val body = verdict(output = "a".repeat(size - empty.toByteArray().size))
        check(body.toByteArray().size == size) { "준비: 몸의 크기 ${body.toByteArray().size} ≠ $size" }
        return body
    }

    // 지키는 줄: §22 "baseline 의 테스트 이름에 NUL — passed 이고 이름 하나에 \u0000 → 저장하지 않고 503 runner_unavailable"
    @Test
    fun `baseline 의 passed 인데 테스트 이름에 NUL 이 있으면 저장하지 않고 judge 를 부르지 않으며 503 이다`() {
        bed.runner.reply = { FakeRunnerServer.Reply(200, verdict(tests = listOf(BASE_TESTS[0] to "passed", "test_sum::test_two[\u0000]" to "passed"))) }
        val response = bed.submit()
        assertEquals(503, response.status, response.contentAsString)
        assertEquals("runner_unavailable", bed.errorCode(response))
        assertEquals(listOf("baseline"), bed.runner.modes(), "judge 를 불렀다")
        assertTrue(bed.records.baselines.isEmpty(), "NUL 이 든 이름의 baseline 을 저장했다: ${bed.records.baselines}")
        assertTrue(bed.records.submissions.isEmpty())
    }

    // 지키는 줄: §22 "judge 의 이름에 NUL 이 든 passed 도 503"
    @Test
    fun `judge 의 passed 인데 테스트 이름에 NUL 이 있으면 503 이고 기록하지 않는다`() {
        bed.records.baselines[Triple(SUM, HEAD, "1")] = BASE_TESTS
        bed.runner.reply = { FakeRunnerServer.Reply(200, verdict(tests = listOf(BASE_TESTS[0] to "passed", "${BASE_TESTS[1]}\u0000" to "passed"))) }
        val response = bed.submit()
        assertEquals(503, response.status, response.contentAsString)
        assertEquals("runner_unavailable", bed.errorCode(response))
        assertTrue(bed.records.submissions.isEmpty())
    }

    // 지키는 줄: §22 "응답 몸의 상한은 넘기 전에 끊는다 — 한 덩이 · 여러 덩이 둘 다 503" · §21 "2MiB 까지만 읽는다"(경계: 2MiB 는 받고 2MiB + 1 은 503)
    @Test
    fun `응답 몸이 2MiB 를 1바이트라도 넘으면 한 덩이든 여러 덩이든 503 이고 2MiB 까지는 판정이다`() {
        listOf(false, true).forEach { chunked ->
            val what = if (chunked) "여러 덩이(chunked)" else "한 덩이"
            val over = newBed()
            over.records.baselines[Triple(SUM, HEAD, "1")] = BASE_TESTS
            over.runner.reply = { FakeRunnerServer.Reply(200, passedOfSize(limit + 1), chunked = chunked) }
            val overResponse = over.submit()
            assertEquals(503, overResponse.status, "$what 2MiB+1: ${overResponse.contentAsString.take(300)}")
            assertEquals("runner_unavailable", over.errorCode(overResponse), what)
            assertTrue(over.records.submissions.isEmpty(), "$what: 상한을 넘은 답을 기록했다")

            val atLimit = newBed()
            atLimit.records.baselines[Triple(SUM, HEAD, "1")] = BASE_TESTS
            atLimit.runner.reply = { FakeRunnerServer.Reply(200, passedOfSize(limit), chunked = chunked) }
            val atLimitResponse = atLimit.submit()
            assertEquals(200, atLimitResponse.status, "$what 2MiB: ${atLimitResponse.contentAsString.take(300)}")
            assertEquals(1, atLimit.records.submissions.size, what)
        }
    }
}
