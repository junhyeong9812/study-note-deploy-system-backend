package xyz.junproject.backend.practice.api

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletResponse
import xyz.junproject.backend.practice.FakeRunnerServer
import xyz.junproject.backend.practice.PracticeFixtures.BASE_TESTS
import xyz.junproject.backend.practice.PracticeFixtures.HEAD
import xyz.junproject.backend.practice.PracticeFixtures.MAX
import xyz.junproject.backend.practice.PracticeFixtures.SUM
import xyz.junproject.backend.practice.PracticeTestBed
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 한 번에 하나 · 마감(명세 §20 지적 8 · 13 · 14 · 15):
 * - backend 는 제출을 한 번에 하나만 받는다 — 도는 중에 온 제출은 기다리지 않고 429 `runner_busy`(러너에 둘째 요청이 가지 않는다). 다른 문제의 제출도 같다.
 * - 끝나면 다시 받는다(예외로 끝나도 풀린다). 읽기 길은 막히지 않는다.
 * - 제출 전체의 마감 = `time_limit_seconds + 45초`(baseline 과 judge 가 나눠 쓴다) — 시계를 주입해 본다(실제로 기다리지 않는다).
 *   baseline 뒤에 남은 시간이 judge 에 필요한 시간(`time_limit_seconds + 10초` — 러너의 벽시계 상한)보다 모자라면 judge 를 부르지 않고 504 `runner_timeout`.
 */
class PracticeOneAtATimeTest {
    private val bed = PracticeTestBed()
    @AfterEach fun close() = bed.close()

    private fun inBackground(work: () -> MockHttpServletResponse): Pair<Thread, AtomicReference<MockHttpServletResponse>> {
        val result = AtomicReference<MockHttpServletResponse>()
        val thread = Thread { result.set(work()) }.also { it.start() }
        return thread to result
    }

    @Test
    fun `도는 중의 둘째 제출은 기다리지 않고 429 runner_busy 이고 러너에 가지 않으며 끝나면 다시 받는다`() {
        bed.records.baselines[Triple(SUM, HEAD, "1")] = BASE_TESTS
        bed.records.baselines[Triple(MAX, HEAD, "1")] = BASE_TESTS
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        bed.runner.reply = { call -> entered.countDown(); release.await(20, TimeUnit.SECONDS); FakeRunnerServer.defaultReply(call) }

        val (first, firstResult) = inBackground { bed.submit() }
        assertTrue(entered.await(10, TimeUnit.SECONDS), "준비: 첫 제출이 러너에 닿지 않았다")

        listOf(SUM, MAX).forEach { path ->
            val started = System.nanoTime()
            val second = bed.submit(path = path)
            assertTrue(Duration.ofNanos(System.nanoTime() - started).toMillis() < 3_000, "둘째 제출이 기다렸다")
            assertEquals(429, second.status, "$path: ${second.contentAsString}")
            assertEquals("runner_busy", bed.errorCode(second))
        }
        assertEquals(1, bed.runner.calls.size, "도는 중인데 러너에 둘째 요청이 갔다")
        // 읽기 길은 막히지 않는다
        assertEquals(200, bed.submissions(SUM).status)
        assertEquals(200, bed.problem(SUM).status)

        release.countDown()
        first.join(20_000)
        assertEquals(200, firstResult.get()?.status, firstResult.get()?.contentAsString)
        assertEquals(1, bed.records.submissions.size, "바쁨으로 거절한 제출을 기록했다")
        bed.runner.reply = FakeRunnerServer::defaultReply
        assertEquals(200, bed.submit().status, "끝난 뒤에도 받지 않는다")
        assertEquals(2, bed.records.submissions.size)
    }

    @Test
    fun `제출이 예외로 끝나도 다음 제출을 받는다`() {
        bed.records.exploding += "findBaseline"
        val failed = bed.submit()
        assertEquals(500, failed.status, failed.contentAsString)
        bed.records.exploding.clear()
        val next = bed.submit()
        assertEquals(200, next.status, "예외로 끝난 제출이 자리를 풀지 않았다: ${next.contentAsString}")
    }

    @Test
    fun `러너가 판정을 내지 못한 제출도 자리를 푼다`() {
        bed.runner.reply = { FakeRunnerServer.Reply(503, """{"status":"runner_error"}""") }
        assertEquals(503, bed.submit().status)
        bed.runner.reply = FakeRunnerServer::defaultReply
        assertEquals(200, bed.submit().status)
    }

    /** 러너 포트를 바꿔 끼운 제출 — 나머지(글 저장소 · 기록 · 시계)는 [bed] 의 것 */
    private fun submitWith(runner: xyz.junproject.backend.practice.usecase.PracticeRunnerPort): MockHttpServletResponse {
        val service = xyz.junproject.backend.practice.usecase.PracticeService(bed.source, runner, bed.records, bed.clock, bed.logs.requestLog)
        val mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
            PracticeController(service, bed.logs.requestLog, xyz.junproject.backend.owner.usecase.OwnerJudge(PracticeTestBed.OWNER_SECRET, bed.clock, bed.logs.requestLog)),
        ).setControllerAdvice(xyz.junproject.backend.shared.api.GlobalErrorHandler(bed.logs.requestLog)).build()
        return mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/practice/submissions")
            .contentType("application/json").content(bed.submitBody(SUM, listOf("sum.py" to "x = 1\n"))).cookie(bed.ownerCookie())).andReturn().response
    }

    @Test
    fun `러너를 기다리다 포기하면 504 runner_timeout 이고 기록하지 않는다`() {
        bed.records.baselines[Triple(SUM, HEAD, "1")] = BASE_TESTS
        val response = submitWith(object : xyz.junproject.backend.practice.usecase.PracticeRunnerPort {
            override fun run(requestId: String, request: xyz.junproject.backend.practice.usecase.RunRequest, deadline: Instant) =
                xyz.junproject.backend.practice.usecase.RunResult.Refused(xyz.junproject.backend.practice.usecase.RunRefusal.TIMEOUT)
        })
        assertEquals(504, response.status, response.contentAsString)
        assertEquals("runner_timeout", bed.errorCode(response))
        assertTrue(bed.records.submissions.isEmpty())
    }

    @Test
    fun `제출 전체의 마감은 time_limit 더하기 45초 하나이고 baseline 과 judge 가 같은 마감을 받는다`() {
        val deadlines = mutableListOf<Instant>()
        val response = submitWith(object : xyz.junproject.backend.practice.usecase.PracticeRunnerPort {
            override fun run(requestId: String, request: xyz.junproject.backend.practice.usecase.RunRequest, deadline: Instant) =
                bed.client.run(requestId, request, deadline).also { deadlines += deadline }
        })
        assertEquals(200, response.status, response.contentAsString)
        val expected = PracticeTestBed.NOW.plusSeconds(10 + 45)
        assertEquals(listOf(expected, expected), deadlines, "baseline · judge 의 마감이 제출 전체의 마감(time_limit 10 + 45초)이 아니다")
    }

    @Test
    fun `baseline 이 시간을 다 써 judge 에 필요한 시간이 모자라면 judge 를 부르지 않고 504 이며 baseline 은 남는다`() {
        // time_limit 10 → 마감 55초. baseline 이 36초를 쓰면 남은 19초 < judge 에 필요한 20초(10 + 10)
        bed.runner.reply = { call ->
            if (call.mode == "baseline") bed.clock.advance(Duration.ofSeconds(36))
            FakeRunnerServer.defaultReply(call)
        }
        val response = bed.submit()
        assertEquals(504, response.status, response.contentAsString)
        assertEquals("runner_timeout", bed.errorCode(response))
        assertEquals(listOf("baseline"), bed.runner.modes(), "시간이 모자란데 judge 를 불렀다")
        assertTrue(bed.records.submissions.isEmpty())
        assertEquals(BASE_TESTS, bed.records.baselines[Triple(SUM, HEAD, "1")], "passed 인 baseline 을 남기지 않았다")

        // 다음 제출은 저장된 baseline 으로 바로 채점한다
        bed.runner.reply = FakeRunnerServer::defaultReply
        assertEquals(200, bed.submit().status)
        assertEquals(listOf("baseline", "judge"), bed.runner.modes())
    }

    @Test
    fun `baseline 뒤에 judge 에 필요한 시간이 딱 남으면 judge 를 부른다`() {
        bed.runner.reply = { call ->
            if (call.mode == "baseline") bed.clock.advance(Duration.ofSeconds(35))   // 남은 20초 = 10 + 10
            FakeRunnerServer.defaultReply(call)
        }
        val response = bed.submit()
        assertEquals(200, response.status, response.contentAsString)
        assertEquals(listOf("baseline", "judge"), bed.runner.modes())
    }

    @Test
    fun `러너가 마감 안에 답하지 않으면 504 runner_timeout 이고 기록하지 않는다`() {
        // 시계가 이미 마감 근처 — 남은 실제 시간 0.3초
        bed.records.baselines[Triple(SUM, HEAD, "1")] = BASE_TESTS
        val stepping = object : java.time.Clock() {
            private var calls = 0
            override fun getZone() = java.time.ZoneOffset.UTC
            override fun withZone(zone: java.time.ZoneId?) = this
            @Synchronized override fun instant(): Instant = if (calls++ == 0) PracticeTestBed.NOW else PracticeTestBed.NOW.plusMillis(54_700)
        }
        val client = xyz.junproject.backend.practice.infra.PracticeRunnerClient(bed.runner.url, PracticeTestBed.RUNNER_SECRET, tools.jackson.databind.ObjectMapper(), stepping)
        bed.runner.reply = { call -> Thread.sleep(5_000); FakeRunnerServer.defaultReply(call) }
        val started = System.nanoTime()
        val result = client.run("req-timeout", xyz.junproject.backend.practice.usecase.RunRequest(
            xyz.junproject.backend.practice.usecase.RunMode.JUDGE, "python", 10, emptyList(), emptyList(), BASE_TESTS), PracticeTestBed.NOW.plusSeconds(55))
        val took = Duration.ofNanos(System.nanoTime() - started).toMillis()
        assertEquals(xyz.junproject.backend.practice.usecase.RunResult.Refused(xyz.junproject.backend.practice.usecase.RunRefusal.TIMEOUT), result)
        assertTrue(took < 2_500, "마감에서 끊지 않았다: ${took}ms")
    }
}
