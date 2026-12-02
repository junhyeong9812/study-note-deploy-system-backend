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
 * NUL 이 든 결과도 기록된다(명세 §21 "NUL 이 든 결과는 기록되지 않는다"):
 * PostgreSQL 의 TEXT · jsonb 는 `\u0000` 을 받지 않는다 → 기록하기 전에 NUL 을 U+FFFD 로 바꾼다 —
 * 러너의 `output` · 테스트의 `message` 와 `name` · 제출 파일의 내용 모두. 응답은 `recorded: true` 와 번호.
 * 이 클래스는 가짜 기록으로(기록에 간 값을 본다) — 실제 PostgreSQL 로는 `engine/PracticeNulEngineTest`.
 */
class PracticeNulRecordTest {
    private val bed = PracticeTestBed()
    @AfterEach fun close() = bed.close()

    companion object {
        const val NUL = "\u0000"
        const val REPLACEMENT = "�"
        val NUL_NAME = "test_sum::test_two[a${NUL}b]"
        val NUL_MESSAGE = "assert 'x${NUL}' == 'x'"
        val NUL_OUTPUT = "out${NUL}put\n1 failed, 1 passed"
        val NUL_FILE = "x = '${NUL}'\n"

        /** 러너의 200 몸 — failed 이고 이름 · 메시지 · 출력에 NUL(JSON 의 `\u0000`) */
        fun nulVerdict(): String = PracticeTestBed.json.writeValueAsString(linkedMapOf(
            "status" to "failed", "reason" to "",
            "tests" to listOf(
                linkedMapOf("name" to BASE_TESTS[0], "outcome" to "passed", "message" to "", "duration_seconds" to 0.01),
                linkedMapOf("name" to NUL_NAME, "outcome" to "failed", "message" to NUL_MESSAGE, "duration_seconds" to 0.01),
            ),
            "output" to NUL_OUTPUT, "output_truncated" to false, "duration_seconds" to 1.5,
            "overwritten_paths" to emptyList<String>(), "runtime" to "runc",
        ))

        fun replaced(text: String) = text.replace(NUL, REPLACEMENT)
    }

    // 지키는 줄: §21 "NUL 이 든 결과는 기록되지 않는다 → 기록하기 전에 NUL 을 U+FFFD 로 바꾼다(제출 파일의 내용 포함 — 응답에 recorded: true)"
    //           · §19 제출 5 "응답 = 기록한 것"
    @Test
    fun `NUL 이 든 출력 메시지 이름 제출 파일도 기록되고 다시 읽으면 NUL 자리가 U+FFFD 다`() {
        bed.records.baselines[Triple(SUM, HEAD, "1")] = BASE_TESTS
        bed.runner.reply = { FakeRunnerServer.Reply(200, nulVerdict()) }
        assertTrue(nulVerdict().contains("\\u0000"), "준비: 러너의 몸에 JSON 의 NUL 이 없다")

        val response = bed.submit(files = listOf("sum.py" to NUL_FILE))
        assertEquals(200, response.status, response.contentAsString)
        val data = bed.data(response)
        assertEquals(true, data["recorded"], "NUL 이 든 결과를 기록하지 못했다")
        val id = data["submission_id"] as? String
        assertNotNull(id, "기록했는데 번호가 없다")

        // 러너에는 낸 바이트 그대로 간다(바꾸는 것은 기록이다)
        assertTrue(NUL_FILE.toByteArray().contentEquals(bed.runner.calls.last().decoded("files").getValue("sum.py")), "러너에 간 제출 파일이 바뀌었다")

        // 기록에 간 값 — NUL 이 없고 그 자리가 U+FFFD
        val stored = bed.records.submissions.single()
        assertEquals(replaced(NUL_OUTPUT), stored.output)
        assertEquals(listOf(BASE_TESTS[0], replaced(NUL_NAME)), stored.tests.map { it.name })
        assertEquals(replaced(NUL_MESSAGE), stored.tests[1].message)
        assertEquals(replaced(NUL_FILE), stored.files.single().content)
        assertFalse(stored.toString().contains(NUL), "기록에 NUL 이 남았다: $stored")

        // 응답 = 기록한 것
        assertEquals(replaced(NUL_OUTPUT), data["output"])
        assertFalse(response.contentAsString.contains("\\u0000"), "응답에 NUL 이 남았다")

        // 다시 읽기
        val again = bed.submission(id!!)
        assertEquals(200, again.status, again.contentAsString)
        val reread = bed.data(again)
        assertEquals(replaced(NUL_OUTPUT), reread["output"])
        @Suppress("UNCHECKED_CAST")
        val tests = reread["tests"] as List<Map<String, Any?>>
        assertEquals(replaced(NUL_NAME), tests[1]["name"])
        assertEquals(replaced(NUL_MESSAGE), tests[1]["message"])
        assertEquals(listOf(mapOf("path" to "sum.py", "content" to replaced(NUL_FILE))), reread["files"])
    }
}
