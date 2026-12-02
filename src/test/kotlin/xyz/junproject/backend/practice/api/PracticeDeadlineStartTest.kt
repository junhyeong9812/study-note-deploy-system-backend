package xyz.junproject.backend.practice.api

import jakarta.servlet.Filter
import jakarta.servlet.FilterChain
import jakarta.servlet.ReadListener
import jakarta.servlet.ServletInputStream
import jakarta.servlet.ServletRequest
import jakarta.servlet.ServletResponse
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletRequestWrapper
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.test.web.servlet.setup.StandaloneMockMvcBuilder
import xyz.junproject.backend.owner.usecase.OwnerJudge
import xyz.junproject.backend.practice.PracticeFixtures.SUM
import xyz.junproject.backend.practice.PracticeTestBed
import xyz.junproject.backend.practice.usecase.PracticeRunnerPort
import xyz.junproject.backend.practice.usecase.PracticeService
import xyz.junproject.backend.practice.usecase.RunRequest
import xyz.junproject.backend.shared.api.GlobalErrorHandler
import java.io.BufferedReader
import java.io.InputStreamReader
import java.time.Duration
import java.time.Instant
import java.util.Collections

/**
 * 마감의 시작은 받은 때(명세 §21 "컨트롤러가 요청을 받은 시각에서 시작한다(몸을 읽고 푸는 시간이 마감 안에 든다)").
 * 몸을 읽는 동안 시계가 흐른 것을 만든다 — 요청의 몸(InputStream · Reader)을 처음 읽는 순간 주입한 시계를 [BODY_READ]만큼 민다(MockMvc 의 필터).
 * 받은 때 = 몸을 읽기 전 · 그래서 baseline · judge 가 받는 마감은 몸을 읽기 전의 시각 + `time_limit_seconds` + 45초다.
 */
class PracticeDeadlineStartTest {
    private val bed = PracticeTestBed()
    @AfterEach fun close() = bed.close()

    companion object {
        val BODY_READ: Duration = Duration.ofSeconds(20)
    }

    /** 요청의 몸을 처음 읽을 때 한 번 시계를 민다 */
    private inner class AdvanceClockOnBodyRead : Filter {
        @Volatile var advanced = false

        private fun tick() {
            if (!advanced) { advanced = true; bed.clock.advance(BODY_READ) }
        }

        override fun doFilter(request: ServletRequest, response: ServletResponse, chain: FilterChain) {
            chain.doFilter(object : HttpServletRequestWrapper(request as HttpServletRequest) {
                override fun getInputStream(): ServletInputStream {
                    val inner = super.getInputStream()
                    return object : ServletInputStream() {
                        override fun read(): Int { tick(); return inner.read() }
                        override fun read(buffer: ByteArray, offset: Int, length: Int): Int { tick(); return inner.read(buffer, offset, length) }
                        override fun readAllBytes(): ByteArray { tick(); return inner.readAllBytes() }
                        override fun readNBytes(length: Int): ByteArray { tick(); return inner.readNBytes(length) }
                        override fun readNBytes(buffer: ByteArray, offset: Int, length: Int): Int { tick(); return inner.readNBytes(buffer, offset, length) }
                        override fun isFinished() = inner.isFinished
                        override fun isReady() = inner.isReady
                        override fun setReadListener(listener: ReadListener?) = inner.setReadListener(listener)
                    }
                }

                override fun getReader(): BufferedReader = BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8))
            }, response)
        }
    }

    // 지키는 줄: §21 "마감의 시작은 받은 때 — 컨트롤러가 요청을 받은 시각에서 시작한다(몸을 읽고 푸는 시간이 마감 안에 든다)" · §20 지적 14(마감 하나)
    @Test
    fun `몸을 읽는 동안 흐른 시간은 마감에서 빠진다 - 마감은 받은 때 더하기 time_limit 더하기 45초다`() {
        val deadlines: MutableList<Instant> = Collections.synchronizedList(mutableListOf())
        val capturing = object : PracticeRunnerPort {
            override fun run(requestId: String, request: RunRequest, deadline: Instant) = bed.client.run(requestId, request, deadline).also { deadlines += deadline }
        }
        val filter = AdvanceClockOnBodyRead()
        val service = PracticeService(bed.source, capturing, bed.records, bed.clock, bed.logs.requestLog)
        val mvc = MockMvcBuilders.standaloneSetup(
            PracticeController(service, bed.logs.requestLog, OwnerJudge(PracticeTestBed.OWNER_SECRET, bed.clock, bed.logs.requestLog)),
        ).setControllerAdvice(GlobalErrorHandler(bed.logs.requestLog)).addFilters<StandaloneMockMvcBuilder>(filter).build()

        val response: MockHttpServletResponse = mvc.perform(MockMvcRequestBuilders.post("/api/practice/submissions").contentType("application/json")
            .content(bed.submitBody(SUM, listOf("sum.py" to "def add(a, b):\n    return a + b\n"))).cookie(bed.ownerCookie())).andReturn().response

        assertTrue(filter.advanced, "준비: 몸을 읽지 않았다(시계를 밀 틈이 없었다) — 이 테스트는 아무것도 보지 않는다")
        assertEquals(PracticeTestBed.NOW.plus(BODY_READ), bed.clock.instant(), "준비: 시계가 몸을 읽는 동안 밀리지 않았다")
        assertEquals(200, response.status, response.contentAsString)
        val expected = PracticeTestBed.NOW.plusSeconds(10 + 45)
        assertEquals(listOf(expected, expected), deadlines,
            "마감이 받은 때(몸을 읽기 전 ${PracticeTestBed.NOW}) + time_limit 10 + 45초가 아니다 — 몸을 읽은 뒤의 시각(${PracticeTestBed.NOW.plus(BODY_READ)})에서 시작했다면 ${PracticeTestBed.NOW.plus(BODY_READ).plusSeconds(55)}")
    }
}
