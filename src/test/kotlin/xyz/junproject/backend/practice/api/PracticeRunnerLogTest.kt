package xyz.junproject.backend.practice.api

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.practice.FakeRunnerServer
import xyz.junproject.backend.practice.PracticeFixtures.BASE_TESTS
import xyz.junproject.backend.practice.PracticeFixtures.HEAD
import xyz.junproject.backend.practice.PracticeFixtures.SUM
import xyz.junproject.backend.practice.PracticeTestBed

/**
 * 로그에는 상태의 낱말만(명세 §21 "로그 — 러너가 준 reason · 메시지를 로그에 싣지 않는다(상태의 낱말만)").
 * 러너가 `reason` 과 테스트의 `message` 에 표지 글자를 실어 주고, 로그 전체에 그 글자가 없는지 본다.
 * (baseline 이 깨졌을 때 로그에 문제 경로와 상태의 낱말이 있는 것은 `PracticeSubmissionTest` 가 본다 — 여기서도 낱말이 남는지 함께 본다.)
 */
class PracticeRunnerLogTest {
    private val bed = PracticeTestBed()
    @AfterEach fun close() = bed.close()

    private val reasonMark = "REASON-MARK-7f3a"
    private val messageMark = "MESSAGE-MARK-7f3a"

    private fun failedWithMarks(): String = PracticeTestBed.json.writeValueAsString(linkedMapOf(
        "status" to "failed", "reason" to "because $reasonMark",
        "tests" to listOf(
            linkedMapOf("name" to BASE_TESTS[0], "outcome" to "passed", "message" to "", "duration_seconds" to 0.01),
            linkedMapOf("name" to BASE_TESTS[1], "outcome" to "failed", "message" to "assert $messageMark", "duration_seconds" to 0.01),
        ),
        "output" to "1 failed", "output_truncated" to false, "duration_seconds" to 1.0, "overwritten_paths" to emptyList<String>(), "runtime" to "runc",
    ))

    private fun assertNoMarks(what: String) {
        val leaked = bed.logs.lines.filter { it.contains(reasonMark) || it.contains(messageMark) }
        assertTrue(leaked.isEmpty(), "$what: 러너가 준 reason · 메시지가 로그에 있다 $leaked")
    }

    // 지키는 줄: §21 "로그 — 러너가 준 reason · 메시지를 로그에 싣지 않는다(상태의 낱말만)"
    @Test
    fun `baseline 이 실패하면 로그에 상태의 낱말만 있고 러너의 reason 과 메시지는 없다`() {
        bed.runner.reply = { FakeRunnerServer.Reply(200, failedWithMarks()) }
        val response = bed.submit()
        assertEquals(502, response.status, response.contentAsString)
        assertEquals("problem_broken", bed.errorCode(response))
        assertTrue(bed.logs.lines.any { it.contains(SUM) && it.contains("failed") }, "준비: baseline 의 실패가 로그에 없다 ${bed.logs.lines}")
        assertNoMarks("baseline failed")
    }

    // 지키는 줄: 같은 줄 — judge 의 판정과 러너의 오류(503 의 reason)도
    @Test
    fun `judge 의 판정과 러너의 오류에서도 러너의 reason 과 메시지를 로그에 싣지 않는다`() {
        bed.records.baselines[Triple(SUM, HEAD, "1")] = BASE_TESTS
        bed.runner.reply = { FakeRunnerServer.Reply(200, failedWithMarks()) }
        assertEquals(200, bed.submit().status)
        bed.runner.reply = { FakeRunnerServer.Reply(503, """{"status":"runner_error","reason":"$reasonMark"}""") }
        assertEquals(503, bed.submit().status)
        bed.runner.reply = { FakeRunnerServer.Reply(422, """{"status":"invalid_input","reason":"$reasonMark"}""") }
        assertEquals(503, bed.submit().status)
        assertNoMarks("judge")
    }
}
