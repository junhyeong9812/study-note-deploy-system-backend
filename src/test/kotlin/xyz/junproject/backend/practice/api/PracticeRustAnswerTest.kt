package xyz.junproject.backend.practice.api

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletResponse
import xyz.junproject.backend.practice.FakeRunnerServer
import xyz.junproject.backend.practice.FakeRunnerServer.Companion.recordedAnswer
import xyz.junproject.backend.practice.FakeRunnerServer.Companion.verdict
import xyz.junproject.backend.practice.PracticeFixtures
import xyz.junproject.backend.practice.PracticeFixtures.HEAD
import xyz.junproject.backend.practice.PracticeFixtures.LANGUAGES_TOPIC
import xyz.junproject.backend.practice.PracticeFixtures.RUST
import xyz.junproject.backend.practice.PracticeTestBed
import xyz.junproject.backend.practice.usecase.RunStatus

/**
 * 러너가 Rust 문제에 낸 답이 응답 · 기록 · 다시 읽기에 그대로 실리는가(P7-5b — Rust 설계 4.1 "요청과 응답의 꼴은 바뀌지 않는다").
 * 답의 몸은 실제 러너와 `runner-rust` 이미지가 준 것이다(`runner-answers/rust-*.json` — 12-24 에 채점으로 받음 · 한글 이름의 테스트가 든다).
 * `rust-timeout` 만 상한 1초로 받았다. `memory_exceeded` 는 받아 둔 답이 없어 [verdict] 로 만든다.
 */
class PracticeRustAnswerTest {
    private val bed = PracticeTestBed(runnerLanguages = "python,rust").also { it.source.putProblem(RUST, PracticeFixtures.rustProblem()) }
    @AfterEach fun close() = bed.close()

    private companion object {
        /** 받아 둔 답의 테스트 이름 — `<테스트 파일>::<모듈>::<함수>` */
        val RECORDED_TESTS = listOf("mathutil::clamp_low", "mathutil::경계::위로_넘으면")
    }

    private val answer = listOf("src/lib.rs" to "pub fn clamp(value: i32, low: i32, high: i32) -> i32 { value.max(low).min(high) }\n")

    private fun storeBaseline() { bed.records.baselines[Triple(RUST, HEAD, "1")] = RECORDED_TESTS }

    private fun parsed(body: String): Map<String, Any?> {
        @Suppress("UNCHECKED_CAST")
        return PracticeTestBed.json.readValue(body, Map::class.java) as Map<String, Any?>
    }

    @Suppress("UNCHECKED_CAST")
    private fun testsOf(holder: Map<String, Any?>) = (holder["tests"] as List<Map<String, Any?>>)
        .map { listOf(it["name"], it["outcome"], it["message"], (it["duration_seconds"] as Number).toDouble()) }

    /** 러너의 몸 [runnerBody] 의 칸들이 응답 · 기록 · 다시 읽기에 같은 값으로 있는지 */
    private fun assertCarried(runnerBody: String, response: MockHttpServletResponse, what: String) {
        val runnerAnswer = parsed(runnerBody)
        assertEquals(200, response.status, "$what: ${response.contentAsString}")
        val data = bed.data(response)
        val reread = bed.submission(data["submission_id"] as String)
        assertEquals(200, reread.status, "$what: ${reread.contentAsString}")
        assertEquals(true, data["recorded"], what)
        mapOf("응답" to data, "다시 읽기" to bed.data(reread)).forEach { (where, seen) ->
            assertEquals(runnerAnswer["status"], seen["status"], "$what · $where")
            assertEquals(runnerAnswer["reason"], seen["reason"] ?: "", "$what · $where 의 까닭")
            assertEquals(testsOf(runnerAnswer), testsOf(seen), "$what · $where 의 테스트")
            assertEquals(runnerAnswer["output"], seen["output"], "$what · $where 의 출력")
            assertEquals(runnerAnswer["output_truncated"], seen["output_truncated"], "$what · $where")
        }
        val stored = bed.records.submissions.last()
        assertEquals(RUST, stored.problemPath, what)
        assertEquals(RunStatus.ofWire(runnerAnswer["status"] as String), stored.status, "$what · 기록")
        assertEquals(runnerAnswer["reason"], stored.reason ?: "", "$what · 기록의 까닭")
        assertEquals(testsOf(runnerAnswer), stored.tests.map { listOf(it.name, it.outcome, it.message, it.durationSeconds) }, "$what · 기록의 테스트")
        assertEquals(runnerAnswer["output"], stored.output, "$what · 기록의 출력")
    }

    @Test
    fun `rust 의 통과 실패 빌드 실패 시간 초과 메모리 초과가 응답과 기록과 다시 읽기에 그대로 실린다`() {
        storeBaseline()
        val bodies = linkedMapOf(
            "passed" to recordedAnswer("rust-passed"),
            "failed" to recordedAnswer("rust-failed"),
            "error" to recordedAnswer("rust-error"),
            "build_failed" to recordedAnswer("rust-build-failed"),
            "timeout" to recordedAnswer("rust-timeout"),
            "memory_exceeded" to verdict(status = "memory_exceeded", tests = emptyList(), output = "   Compiling mathutil v0.0.0 (/work/src)\n"),
        )
        bodies.forEach { (what, body) ->
            bed.runner.reply = { FakeRunnerServer.Reply(200, body) }
            assertCarried(body, bed.submit(path = RUST, files = answer), what)
        }
        assertEquals(bodies.size, bed.records.submissions.size)

        // 받아 둔 답이 정말 그 경우인지 — 자료가 바뀌면 위의 비교는 무엇이 와도 같다고 한다
        assertEquals(listOf("passed", "failed", "failed", "incomplete", "timeout", "memory_exceeded"), bed.records.submissions.map { it.status.wire })
        val (_, failed, ended, buildFailed) = bed.records.submissions
        assertEquals(listOf("passed", "failed"), failed.tests.map { it.outcome })
        assertTrue(failed.tests[1].message.orEmpty().contains("위의 끝을 넘었다"), "실패의 까닭: ${failed.tests[1].message}")
        assertEquals(listOf("passed", "error"), ended.tests.map { it.outcome })
        assertEquals("build_failed", buildFailed.reason)
        assertTrue(buildFailed.output.contains("error[E0308]: mismatched types"), "컴파일러의 글: ${buildFailed.output}")
    }

    // 지키는 줄: 설계 2.4 의 거절 — 러너가 정한 거절을 backend 는 판정으로 받아 경로까지 싣는다
    @Test
    fun `rust 의 rejected 는 거절된 경로와 함께 응답과 기록과 다시 읽기에 실린다`() {
        storeBaseline()
        bed.runner.reply = { FakeRunnerServer.Reply(422, recordedAnswer("rust-rejected")) }
        val response = bed.submit(path = RUST, files = answer + listOf("build.rs" to "fn main() {}\n", "tests/mine.rs" to "#[test]\nfn mine() {}\n"))
        assertEquals(200, response.status, response.contentAsString)
        val data = bed.data(response)
        val rejected = listOf("build.rs", "tests/mine.rs")
        listOf(data, bed.data(bed.submission(data["submission_id"] as String))).forEach { seen ->
            assertEquals("rejected", seen["status"])
            assertEquals(rejected, seen["rejected_paths"])
        }
        val stored = bed.records.submissions.single()
        assertEquals(RunStatus.REJECTED, stored.status)
        assertEquals(rejected, stored.rejectedPaths)
        // 거절은 러너의 몫 — backend 가 미리 빼면 러너가 볼 것이 없다
        assertTrue(bed.runner.calls.single().decoded("files").keys.containsAll(rejected), "거절할 파일이 러너에 가지 않았다")
    }

    @Test
    fun `rust 의 첫 제출은 모범 답안의 테스트 이름을 저장하고 judge 에 그대로 보낸다`() {
        bed.runner.reply = { FakeRunnerServer.Reply(200, recordedAnswer("rust-passed")) }
        val response = bed.submit(path = RUST, files = answer)
        assertEquals(200, response.status, response.contentAsString)
        assertEquals(listOf("baseline", "judge"), bed.runner.modes())
        assertEquals(RECORDED_TESTS, bed.records.baselines[Triple(RUST, HEAD, "1")])
        assertEquals(RECORDED_TESTS, bed.runner.calls[1].expectedTests)
    }

    // 지키는 줄: 설계 4.1 "cargo 가 줍는 자리인지는 보지 않는다 — 줍는 것이 없는 문제는 모범 답안의 채점이 build_failed 로 끝나 502 problem_broken"
    @Test
    fun `cargo 가 줍지 않는 자리에만 rs 가 있는 문제는 보이되 제출은 502 problem_broken 이고 저장하지 않는다`() {
        val path = "$LANGUAGES_TOPIC/practice/70-rust-not-collected"
        bed.source.putProblem(path, PracticeFixtures.rustProblem().apply { put("tests/helper.rs", requireNotNull(remove("tests/tests/mathutil.rs"))) })
        assertEquals(200, bed.problem(path).status, "문제의 꼴은 맞다")
        bed.runner.reply = { FakeRunnerServer.Reply(200, recordedAnswer("rust-build-failed")) }
        val response = bed.submit(path = path, files = answer)
        assertEquals(502, response.status, response.contentAsString)
        assertEquals("problem_broken", bed.errorCode(response))
        assertEquals(listOf("baseline"), bed.runner.modes(), "깨진 문제인데 judge 를 불렀다")
        assertTrue(bed.records.baselines.isEmpty() && bed.records.submissions.isEmpty(), "깨진 문제를 저장했다")
        val warning = bed.logs.lines.single { it.startsWith("WARN") && it.contains("practice problem broken") }
        assertTrue(warning.contains(path) && warning.contains("incomplete") && warning.contains("build_failed"), warning)
        assertFalse(bed.logs.lines.any { it.contains("E0308") }, "러너의 출력이 로그에 있다")
    }
}
