package xyz.junproject.backend.practice.api

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import xyz.junproject.backend.owner.usecase.OwnerJudge
import xyz.junproject.backend.practice.FakeRunnerServer
import xyz.junproject.backend.practice.PracticeFixtures
import xyz.junproject.backend.practice.PracticeFixtures.BASE_TESTS
import xyz.junproject.backend.practice.PracticeFixtures.HEAD
import xyz.junproject.backend.practice.PracticeFixtures.LANGUAGES_TOPIC
import xyz.junproject.backend.practice.PracticeTestBed
import xyz.junproject.backend.practice.usecase.PracticeRunnerPort
import xyz.junproject.backend.practice.usecase.PracticeService
import xyz.junproject.backend.practice.usecase.RunRequest
import xyz.junproject.backend.shared.api.GlobalErrorHandler
import java.time.Duration
import java.time.Instant

/**
 * 첫 Rust 문제의 상한은 45초(받아들이는 가장 긴 값)다. 러너는 상한 + 10초에 실행을 죽이고 답한다 —
 * backend 가 기다리는 한도(받은 때 + 상한 + 45초)가 그보다 길고 상한을 따라 늘어나는지, 첫 제출이 그 한도를 둘로 나눠 쓸 때 어디까지 되는지.
 */
class PracticeRustDeadlineTest {
    private val bed = PracticeTestBed(runnerLanguages = "rust")
    @AfterEach fun close() = bed.close()

    private companion object {
        /** 러너가 상한 위에 더 쓰는 시간 */
        const val RUNNER_GRACE_SECONDS = 10L
    }

    private val answer = listOf("src/lib.rs" to "pub fn clamp(value: i32, low: i32, high: i32) -> i32 { value.max(low).min(high) }\n")

    /** 상한이 [timeLimit]초인 rust 문제를 넣고 그 경로를 준다 */
    private fun problemOf(timeLimit: Int): String {
        val path = "$LANGUAGES_TOPIC/practice/80-rust-limit-$timeLimit"
        bed.source.putProblem(path, PracticeFixtures.rustProblem().apply {
            put("practice.json", PracticeFixtures.meta(language = "rust", title = "상한 $timeLimit", timeLimit = timeLimit).toByteArray())
        })
        return path
    }

    /** 러너에 넘긴 마감을 [deadlines] 에 모으며 제출한다 */
    private fun submitCapturing(path: String, deadlines: MutableList<Instant>): MockHttpServletResponse {
        val capturing = object : PracticeRunnerPort {
            override fun run(requestId: String, request: RunRequest, deadline: Instant) = bed.client.run(requestId, request, deadline).also { deadlines += deadline }
        }
        val service = PracticeService(bed.source, capturing, bed.records, bed.clock, bed.logs.requestLog, runnerLanguages = "rust")
        val mockMvc = MockMvcBuilders.standaloneSetup(
            PracticeController(service, bed.logs.requestLog, OwnerJudge(PracticeTestBed.OWNER_SECRET, bed.clock, bed.logs.requestLog)),
        ).setControllerAdvice(GlobalErrorHandler(bed.logs.requestLog)).build()
        return mockMvc.perform(MockMvcRequestBuilders.post("/api/practice/submissions").contentType("application/json")
            .content(bed.submitBody(path, answer)).cookie(bed.ownerCookie())).andReturn().response
    }

    @Test
    fun `rust 문제를 기다리는 한도는 상한을 따라 늘고 러너의 상한 더하기 10초보다 길다`() {
        listOf(1, 30, 45).forEach { timeLimit ->
            val path = problemOf(timeLimit)
            bed.records.baselines[Triple(path, HEAD, "1")] = BASE_TESTS
            bed.runner.calls.clear()
            val deadlines = mutableListOf<Instant>()
            val response = submitCapturing(path, deadlines)
            assertEquals(200, response.status, "$timeLimit: ${response.contentAsString}")
            assertEquals(timeLimit, bed.runner.calls.single().json["time_limit_seconds"], "러너에 간 상한")
            val waiting = Duration.between(PracticeTestBed.NOW, deadlines.single()).seconds
            assertEquals(timeLimit + 45L, waiting, "상한 $timeLimit 초의 한도")
            assertTrue(waiting > timeLimit + RUNNER_GRACE_SECONDS, "러너가 답하기 전에 끊는다: $waiting")
        }
    }

    // 첫 제출은 90초 하나를 baseline 과 judge 가 나눠 쓴다(명세 §20 지적 14) — baseline 이 35초까지면 이어서 채점하고, 넘으면 다음 제출이 채점한다
    @Test
    fun `상한 45초인 rust 문제의 첫 제출은 baseline 이 35초까지면 이어 채점하고 36초면 504 뒤 다음 제출이 채점한다`() {
        fun baselineTaking(seconds: Long): (FakeRunnerServer.Call) -> FakeRunnerServer.Reply = { call ->
            if (call.mode == "baseline") bed.clock.advance(Duration.ofSeconds(seconds))
            FakeRunnerServer.defaultReply(call)
        }
        val path = problemOf(45)

        bed.runner.reply = baselineTaking(35)
        val inTime = bed.submit(path = path, files = answer)
        assertEquals(200, inTime.status, inTime.contentAsString)
        assertEquals(listOf("baseline", "judge"), bed.runner.modes())

        bed.records.baselines.clear()
        bed.runner.calls.clear()
        bed.runner.reply = baselineTaking(36)
        val late = bed.submit(path = path, files = answer)
        assertEquals(504, late.status, late.contentAsString)
        assertEquals("runner_timeout", bed.errorCode(late))
        assertEquals(listOf("baseline"), bed.runner.modes())
        assertEquals(BASE_TESTS, bed.records.baselines[Triple(path, HEAD, "1")], "baseline 이 남지 않으면 다음 제출도 같은 자리에서 멈춘다")

        val next = bed.submit(path = path, files = answer)
        assertEquals(200, next.status, next.contentAsString)
        assertEquals(listOf("baseline", "judge"), bed.runner.modes())
    }
}
