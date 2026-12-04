package xyz.junproject.backend.practice.api

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.practice.FakeRunnerServer
import xyz.junproject.backend.practice.FakeRunnerServer.Companion.recordedAnswer
import xyz.junproject.backend.practice.FakeRunnerServer.Companion.verdict
import xyz.junproject.backend.practice.PracticeFixtures
import xyz.junproject.backend.practice.PracticeFixtures.BASE_TESTS
import xyz.junproject.backend.practice.PracticeFixtures.HEAD
import xyz.junproject.backend.practice.PracticeFixtures.JAVASCRIPT
import xyz.junproject.backend.practice.PracticeFixtures.JAVASCRIPT_TESTS
import xyz.junproject.backend.practice.PracticeFixtures.SUM
import xyz.junproject.backend.practice.PracticeFixtures.TYPESCRIPT
import xyz.junproject.backend.practice.PracticeFixtures.TYPESCRIPT_TESTS
import xyz.junproject.backend.practice.PracticeTestBed
import xyz.junproject.backend.practice.usecase.RunStatus

/**
 * 러너의 까닭을 버리지 않는다(명세 ⑭ §27 지적 5 — P7-3 의 검증 조건):
 * - judge 가 `incomplete` 이고 까닭이 `build_failed` · `tool_failed` · 그 밖의 모르는 값이어도 응답 · 기록 · 다시 읽기(`GET submissions/{id}`)에 그 글자 그대로.
 *   지금 코드는 까닭을 아는 값의 목록으로 거르지 않는다 — python 으로 그 사실을 지킨다(지금도 초록).
 * - baseline 이 `incomplete`/`build_failed` 면 문제가 깨진 것 — 502 `problem_broken` + 까닭이 든 WARN 한 줄(judge 를 부르지 않는다 · 저장하지 않는다).
 *   (§21 "러너가 준 reason · 메시지를 로그에 싣지 않는다"와 함께: 낱말인 까닭은 싣고 지어낸 글은 싣지 않는다 — `PracticeRunnerLogTest` 가 그대로 본다)
 */
class PracticeRunnerReasonTest {
    private val beds = mutableListOf<PracticeTestBed>()
    @AfterEach fun close() = beds.forEach { it.close() }

    private fun newBed(runnerLanguages: String? = null) = PracticeTestBed(runnerLanguages = runnerLanguages).also { bed ->
        beds += bed
        bed.source.putProblem(JAVASCRIPT, PracticeFixtures.javascriptProblem())
        bed.source.putProblem(TYPESCRIPT, PracticeFixtures.typescriptProblem())
    }

    /** 응답 · 기록 · 다시 읽기의 `reason` 이 [reason] 그대로이고 상태가 `incomplete` 인지 */
    private fun assertReasonKept(bed: PracticeTestBed, response: org.springframework.mock.web.MockHttpServletResponse, reason: String) {
        assertEquals(200, response.status, "$reason: ${response.contentAsString}")
        val data = bed.data(response)
        assertEquals("incomplete", data["status"], reason)
        assertEquals(reason, data["reason"], "$reason: 응답의 까닭")
        assertEquals(true, data["recorded"], reason)
        val stored = bed.records.submissions.last()
        assertEquals(RunStatus.INCOMPLETE, stored.status, reason)
        assertEquals(reason, stored.reason, "$reason: 기록의 까닭")
        val reread = bed.submission(data["submission_id"] as String)
        assertEquals(200, reread.status, reread.contentAsString)
        assertEquals(reason, bed.data(reread)["reason"], "$reason: 다시 읽은 까닭")
        assertEquals("incomplete", bed.data(reread)["status"], reason)
    }

    // 지키는 줄: §27 지적 5 "러너가 준 reason 을 모르는 값이어도 버리지 않고 기록 · 조회 · 화면까지" — 거르지 않는다(지금도 초록)
    @Test
    fun `judge 의 incomplete 까닭은 build_failed tool_failed 모르는 값이어도 응답 기록 다시 읽기에 글자 그대로 남는다`() {
        val bed = newBed()
        bed.records.baselines[Triple(SUM, HEAD, "1")] = BASE_TESTS
        listOf("build_failed", "tool_failed", "reason_from_a_newer_runner", "까닭 — 공백과 한글: 그대로").forEach { reason ->
            bed.runner.reply = { FakeRunnerServer.Reply(200, verdict(status = "incomplete", reason = reason, tests = listOf(BASE_TESTS[0] to "passed"))) }
            assertReasonKept(bed, bed.submit(), reason)
        }
        assertEquals(4, bed.records.submissions.size)
    }

    // 지키는 줄: §26 "빌드 실패 … 출력의 끝부분에 컴파일러의 글이 보인다 · backend 가 이 까닭을 글자로 보인다" · §28 tool_failed — 러너의 실제 몸으로
    @Test
    fun `typescript 의 build_failed 와 javascript 의 tool_failed 는 러너의 실제 답 그대로 까닭과 출력이 남는다`() {
        val bed = newBed(runnerLanguages = "python,javascript,typescript")
        bed.records.baselines[Triple(TYPESCRIPT, HEAD, "1")] = TYPESCRIPT_TESTS
        bed.records.baselines[Triple(JAVASCRIPT, HEAD, "1")] = JAVASCRIPT_TESTS

        bed.runner.reply = { FakeRunnerServer.Reply(200, recordedAnswer("typescript-build-failed")) }
        val buildFailed = bed.submit(path = TYPESCRIPT, files = listOf("mathutil.ts" to "export function clamp(value: number, low: number, high: number): string { return value; }\nexport function sumOfEvens(values: number[]): number { return 0; }\n"))
        assertReasonKept(bed, buildFailed, "build_failed")
        assertTrue((bed.data(buildFailed)["output"] as String).contains("error TS2322"), "컴파일러의 글이 출력에 없다: ${bed.data(buildFailed)["output"]}")
        assertTrue(bed.records.submissions.last().output.contains("error TS2322"))
        assertEquals(emptyList<Any?>(), bed.data(buildFailed)["tests"])

        bed.runner.reply = { FakeRunnerServer.Reply(200, recordedAnswer("javascript-tool-failed")) }
        val toolFailed = bed.submit(path = JAVASCRIPT, files = listOf("mathutil.mjs" to "export const clamp = (value) => value;\nexport const sumOfEvens = () => 0;\n"))
        assertReasonKept(bed, toolFailed, "tool_failed")
        assertTrue((bed.data(toolFailed)["output"] as String).contains("Error: af"), "도구가 실패한 까닭이 출력에 없다")
        assertEquals(listOf("judge", "judge"), bed.runner.modes(), "저장된 baseline 이 있는데 baseline 을 돌렸다")
        assertEquals(listOf("typescript", "javascript"), bed.runner.calls.map { it.json["language"] })
    }

    // 지키는 줄: §27 지적 5 "baseline 의 build_failed 는 문제가 깨진 것 — 502 problem_broken + 까닭이 든 WARN" — 러너의 실제 몸으로
    @Test
    fun `typescript 문제의 baseline 이 build_failed 면 502 problem_broken 이고 까닭이 든 WARN 이 남는다`() {
        val bed = newBed(runnerLanguages = "python,javascript,typescript")
        bed.runner.reply = { FakeRunnerServer.Reply(200, recordedAnswer("typescript-build-failed")) }
        val response = bed.submit(path = TYPESCRIPT, files = listOf("mathutil.ts" to "export const x = 1;\n"))
        assertEquals(502, response.status, response.contentAsString)
        assertEquals("problem_broken", bed.errorCode(response))
        assertEquals(listOf("baseline"), bed.runner.modes(), "깨진 문제인데 judge 를 불렀다")
        assertEquals("typescript", bed.runner.calls.single().json["language"])
        assertTrue(bed.records.baselines.isEmpty() && bed.records.submissions.isEmpty(), "깨진 문제의 baseline · 제출을 남겼다")
        assertTrue(bed.logs.lines.any { it.startsWith("WARN") && it.contains(TYPESCRIPT) && it.contains("build_failed") },
            "까닭(build_failed)이 든 WARN 이 없다: ${bed.logs.lines.filter { it.contains("broken") || it.contains(TYPESCRIPT) }}")
    }

    /** baseline 에 러너가 422 `rejected` 로 답한다 — [paths] 가 `rejected_paths` · 자유로운 글 `reason` 에는 표지 */
    private fun rejectedReply(paths: List<String>) = FakeRunnerServer.Reply(422, PracticeTestBed.json.writeValueAsString(linkedMapOf(
        "status" to "rejected", "reason" to "because REASON-MARK-9c1d", "rejected_paths" to paths)))

    private fun brokenWarnings(bed: PracticeTestBed) = bed.logs.lines.filter { it.startsWith("WARN") && it.contains("practice problem broken") }

    // 지키는 줄: 리뷰의 반영(12-04) "baseline 이 rejected 면 그 문제가 깨졌다는 WARN 에 러너가 준 거절된 경로들이 실린다 — 502 의 몸은 그대로".
    // 정한 꼴: 그 WARN 줄 끝에 ` rejected_paths=<경로>,<경로>…`(러너가 준 차례) · 처음 10개까지 · 넘으면 ` more=<남은 수>` ·
    // 줄바꿈 · 제어 문자가 든 경로도 그 한 줄 안에(로그 줄을 지어내지 못한다) · 러너의 자유로운 글(reason)은 싣지 않는다
    @Test
    fun `javascript 문제의 baseline 이 rejected 면 거절된 경로들이 WARN 한 줄에 실리고 많으면 10개와 남은 수다`() {
        val honest = listOf("package.json", "test-data.mjs", "data_test.mjs", "test/fixtures.mjs")
        val bed = newBed(runnerLanguages = "python,javascript")
        bed.runner.reply = { rejectedReply(honest) }
        val response = bed.submit(path = JAVASCRIPT, files = listOf("mathutil.mjs" to "export const x = 1;\n"))
        assertEquals(502, response.status, response.contentAsString)
        assertEquals("problem_broken", bed.errorCode(response))
        assertEquals("모범 답안이 테스트를 통과하지 못했다: rejected", bed.errorDetail(response), "주인에게 가는 502 의 몸이 바뀌었다")
        honest.forEach { assertFalse(response.contentAsString.contains(it), "502 의 몸에 경로 $it 가 실렸다") }
        assertEquals(listOf("baseline"), bed.runner.modes())
        assertTrue(bed.records.baselines.isEmpty() && bed.records.submissions.isEmpty())
        val warning = brokenWarnings(bed).single()
        assertTrue(warning.contains(JAVASCRIPT) && warning.contains("baseline=rejected"), warning)
        assertTrue(warning.contains("rejected_paths=package.json,test-data.mjs,data_test.mjs,test/fixtures.mjs"), "거절된 경로들이 WARN 에 없다: $warning")
        assertFalse(warning.contains(" more="), "10개 이하인데 남은 수를 실었다: $warning")
        assertFalse(bed.logs.lines.any { it.contains("REASON-MARK-9c1d") }, "러너의 자유로운 글이 로그에 있다")

        // 경로 500개 — 처음 10개와 남은 수만(줄이 끝없이 길어지지 않는다)
        val many = (0 until 500).map { index -> "fixtures/" + "d".repeat(120) + "/p%03d.mjs".format(index) }
        val crowded = newBed(runnerLanguages = "python,javascript")
        crowded.runner.reply = { rejectedReply(many) }
        assertEquals(502, crowded.submit(path = JAVASCRIPT, files = listOf("mathutil.mjs" to "export const x = 1;\n")).status)
        val long = brokenWarnings(crowded).single()
        assertTrue(long.contains("rejected_paths=" + many.take(10).joinToString(",")), "처음 10개가 차례대로 없다: ${long.take(400)}")
        assertFalse(long.contains("p010.mjs"), "11번째 경로를 실었다")
        assertTrue(long.contains(" more=490"), "남은 수가 없다: ${long.takeLast(200)}")
        assertTrue(long.length < 2_000, "줄이 너무 길다: ${long.length}자")

        // 줄바꿈 · 캐리지 리턴 · 공백 · 유니코드의 줄 구분(U+2028) · 문단 구분(U+2029)이 든 거짓 답 — 그 한 줄 안에 있고 다른 줄로 시작하는 글이 생기지 않는다
        // (U+2028 · U+2029 는 ISO 제어 문자가 아니지만 일부 로그 처리기가 새 줄로 읽는다 — 재점검의 반영 12-04)
        val forged = listOf("a b.mjs", "evil\nWARN req-forged:backend:practice problem forged-line", "cr\rINFO forged-cr", "tab\there\u0000nul",
            "ls WARN forged-ls", "ps WARN forged-ps")
        val hostile = newBed(runnerLanguages = "python,javascript")
        hostile.runner.reply = { rejectedReply(forged) }
        assertEquals(502, hostile.submit(path = JAVASCRIPT, files = listOf("mathutil.mjs" to "export const x = 1;\n")).status)
        val single = brokenWarnings(hostile).single()
        assertTrue(single.contains("rejected_paths="), single)
        val lineBreaking = listOf('\n', '\r', '\u0000', ' ', ' ')
        assertFalse(hostile.logs.lines.any { line -> lineBreaking.any { it in line } },
            "로그 한 줄 안에 줄바꿈 · CR · NUL · U+2028 · U+2029 가 날것으로 있다: ${hostile.logs.lines.filter { line -> lineBreaking.any { it in line } }}")
        assertTrue(hostile.logs.lines.none { it.contains("forged-line") || it.contains("forged-cr") } || listOf("forged-line", "forged-cr").all { mark ->
            hostile.logs.lines.filter { it.contains(mark) } == listOf(single) }, "지어낸 글이 WARN 밖의 줄에 있다")
    }

    // 지키는 줄: 같은 줄 — 언어 설정과 상관없이(python 의 시험대로 — 설정 인자 없이도 빨강의 까닭이 WARN 의 단언이 되게)
    @Test
    fun `baseline 이 incomplete build_failed 면 WARN 에 상태와 함께 까닭의 낱말이 있다`() {
        val bed = newBed()
        bed.runner.reply = { FakeRunnerServer.Reply(200, verdict(status = "incomplete", reason = "build_failed", tests = emptyList(), output = "compile error")) }
        val response = bed.submit()
        assertEquals(502, response.status, response.contentAsString)
        assertEquals("problem_broken", bed.errorCode(response))
        assertEquals(listOf("baseline"), bed.runner.modes())
        val warning = bed.logs.lines.filter { it.startsWith("WARN") && it.contains(SUM) && it.contains("incomplete") }
        assertTrue(warning.any { it.contains("build_failed") }, "baseline 의 WARN 에 까닭이 없다: $warning")
    }
}
