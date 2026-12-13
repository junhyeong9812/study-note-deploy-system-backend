package xyz.junproject.backend.chat

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.http.MediaType
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import tools.jackson.databind.ObjectMapper
import xyz.junproject.backend.chat.api.ChatController
import xyz.junproject.backend.chat.usecase.ChatEvent
import xyz.junproject.backend.chat.usecase.ChatService
import xyz.junproject.backend.chat.usecase.EscalateFixtures
import xyz.junproject.backend.chat.usecase.EscalatePort
import xyz.junproject.backend.chat.usecase.FakeStream
import xyz.junproject.backend.chat.usecase.FakeVisitorQuota
import xyz.junproject.backend.chat.usecase.LlmUnreachable
import xyz.junproject.backend.chat.usecase.VisitorQuotaFixtures.ADDRESS
import xyz.junproject.backend.chat.usecase.VisitorQuotaResult
import xyz.junproject.backend.owner.api.OwnerCookie
import xyz.junproject.backend.owner.usecase.OwnerJudge
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.shared.api.GlobalErrorHandler
import xyz.junproject.backend.shared.infra.ClaudeRunnerClient
import xyz.junproject.backend.shared.infra.EscalateConfiguration
import java.net.ConnectException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * 어느 Claude 쪽이 주입되는가(명세 §20.1 · §21-5) — 앱이 뜨고, [EscalatePort] 의 빈은 **하나**이고 늘 실행 자리([ClaudeRunnerClient])다.
 * 설정(스프링의 설정으로 읽는다 — 환경 변수 이름 그대로): `CLAUDE_RUNNER_URL` · `CLAUDE_RUNNER_SECRET`.
 * - 둘 다 있으면 부를 곳 있음 · 자동 넘김 가능.
 * - 하나라도 비면 부를 곳이 없다(available · autoEscalation 이 거짓) — 단추는 503 `escalate_unavailable` · 자동 넘김 없음 · 방문자의 계수를 묻지 않는다.
 * - 예전 설정(`CLAUDE_BRIDGE_URL` · `BRIDGE_SECRET`)이 남아 있어도 앱은 뜨고 그것을 읽지 않는다.
 * DB · Redis · ES 는 없다(ApplicationWithoutDatabaseTest 와 같은 설정).
 */
private const val DEAD_DATABASE = "study.db.url=jdbc:postgresql://127.0.0.1:1/study"

private fun assertSingle(context: ApplicationContext): EscalatePort {
    val beans = context.getBeansOfType(EscalatePort::class.java)
    assertEquals(1, beans.size, "EscalatePort 의 빈이 하나가 아니다: ${beans.keys}")
    return beans.values.single()
}

@SpringBootTest(properties = [DEAD_DATABASE, "study.db.user=study", "study.db.password=unused", "management.health.redis.enabled=false",
    "CLAUDE_RUNNER_URL=", "CLAUDE_RUNNER_SECRET="])
@DirtiesContext
class EscalateWiringWithoutSettingsTest {
    @Autowired private lateinit var context: ApplicationContext

    @Test
    fun `설정이 없으면 부를 곳이 없다`() {
        val port = assertSingle(context)
        assertFalse(port.available)
        assertFalse(port.autoEscalation)
    }
}

@SpringBootTest(properties = [DEAD_DATABASE, "study.db.user=study", "study.db.password=unused", "management.health.redis.enabled=false",
    "CLAUDE_RUNNER_URL=http://127.0.0.1:1", "CLAUDE_RUNNER_SECRET=runner-secret-for-wiring-test"])
@DirtiesContext
class EscalateWiringRunnerTest {
    @Autowired private lateinit var context: ApplicationContext

    @Test
    fun `실행 자리만 설정돼 있으면 실행 자리를 쓰고 자동 넘김을 할 수 있다`() {
        val port = assertSingle(context)
        assertTrue(port is ClaudeRunnerClient, port.javaClass.name)
        assertTrue(port.available)
        assertTrue(port.autoEscalation)
    }
}

/**
 * 실행 자리의 주소만 비었다 — 계수는 앱의 것이 아니라 늘 `ALLOWED` 를 돌려주는 [FakeVisitorQuota] 를 이어 세므로, 막는 것은 "실행 자리 없음" 하나뿐이다.
 * 앱의 [EscalatePort] 를 실제 [ChatService] · [ChatController] 에 잇고, 로컬은 첫 시도의 연결 단계에서 실패한다(넘김의 다른 조건은 모두 맞다).
 */
@SpringBootTest(properties = [DEAD_DATABASE, "study.db.user=study", "study.db.password=unused", "management.health.redis.enabled=false",
    "CLAUDE_RUNNER_URL=", "CLAUDE_RUNNER_SECRET=runner-secret-for-wiring-test",
    "CLAUDE_VISITOR_DAILY_TOTAL=20", "CLAUDE_VISITOR_DAILY_PER_ADDRESS=5"])
@DirtiesContext
class EscalateWiringWithoutRunnerTest {
    @Autowired private lateinit var context: ApplicationContext

    private val ownerSecret = "0123456789abcdef0123456789abcdef"
    private val ownerMarkValue = "ow1.1764000000000.SsdDQjHHXxd2qHi5SeD58PoS0zumVJNEKlcZgUAgM54"
    private val ownerClock = Clock.fixed(Instant.ofEpochMilli(1_764_000_000_000L).plusSeconds(60), ZoneOffset.UTC)

    @Test
    fun `실행 자리가 없으면 넘기지 않는다`() {
        val port = assertSingle(context)
        LogCapture().use { logs ->
            val quota = FakeVisitorQuota { VisitorQuotaResult.ALLOWED }
            val service = ChatService(EscalateFixtures.source(), FakeStream { throw LlmUnreachable(ConnectException("refused"), neverConnected = true) },
                port, EscalateFixtures.FakeRedis().redis, logs.requestLog, EscalateFixtures.objectMapper, Clock.systemUTC(), quota)

            // 자동 넘김: 주인 · 주소를 아는 방문자 모두 지금의 llm_unreachable(LlmUnreachable 을 그대로 던진다) · 계수를 묻지 않는다
            for (owner in listOf(true, false)) {
                val events = mutableListOf<ChatEvent>()
                val thrown = try {
                    service.chat("req-wiring-auto", EscalateFixtures.SESSION, EscalateFixtures.DOC_PATH, EscalateFixtures.QUESTION,
                        owner = owner, receivedAt = Instant.now(), visitorAddress = if (owner) null else ADDRESS) { events += it }
                    null
                } catch (error: Throwable) { error }
                val who = if (owner) "주인" else "방문자"
                assertTrue(thrown is LlmUnreachable, "$who: $thrown · $events")
                assertFalse(events.any { it is ChatEvent.Escalated }, "$who: $events")
            }
            assertEquals(0, quota.calls.get(), "방문자의 계수를 물었다")
            assertFalse(logs.lines.any { it.contains("claude run:") }, "실행 자리를 부른 로그가 있다: ${logs.lines}")

            // 단추: 주인이어도 503 escalate_unavailable
            val mockMvc = MockMvcBuilders
                .standaloneSetup(ChatController(service, logs.requestLog, ObjectMapper(), OwnerJudge(ownerSecret, ownerClock, logs.requestLog)))
                .setControllerAdvice(GlobalErrorHandler(logs.requestLog)).build()
            val response = mockMvc.perform(post("/api/chat/escalate").contentType(MediaType.APPLICATION_JSON)
                .content("""{"doc_path":"${EscalateFixtures.DOC_PATH}","question":"질문"}""")
                .cookie(Cookie(OwnerCookie.NAME, ownerMarkValue))).andReturn().response
            assertEquals(503, response.status, response.contentAsString)
            assertTrue(response.contentAsString.contains("\"escalate_unavailable\""), response.contentAsString)
        }
    }

    @Test
    fun `실행 자리가 없으면 뜰 때 none 을 남긴다`() {
        LogCapture().use { logs ->
            EscalateConfiguration().escalatePort(EscalateFixtures.objectMapper, "", "runner-secret-for-wiring-test")
            EscalateConfiguration().escalatePort(EscalateFixtures.objectMapper, "http://127.0.0.1:1", "runner-secret-for-wiring-test")
            assertEquals(listOf("claude escalation: none (auto=false)", "claude escalation: runner (auto=true)"),
                logs.lines.filter { it.contains("claude escalation:") }.map { it.substringAfter(' ') })
        }
    }
}

/** 서버의 `.env` 에 예전 설정이 남아 있어도 앱은 뜨고, 그 설정은 넘김을 열지 않는다 */
@SpringBootTest(properties = [DEAD_DATABASE, "study.db.user=study", "study.db.password=unused", "management.health.redis.enabled=false",
    "CLAUDE_RUNNER_URL=", "CLAUDE_RUNNER_SECRET=", "CLAUDE_BRIDGE_URL=http://127.0.0.1:2", "BRIDGE_SECRET=leftover-secret-for-wiring-test"])
@DirtiesContext
class EscalateWiringLeftoverSettingsTest {
    @Autowired private lateinit var context: ApplicationContext

    @Test
    fun `옛 통로의 설정이 남아 있어도 뜬다`() {
        val port = assertSingle(context)
        assertTrue(port is ClaudeRunnerClient, port.javaClass.name)
        assertFalse(port.available, "예전 설정으로 부를 곳이 생겼다")
        assertFalse(port.autoEscalation)
    }
}

@SpringBootTest(properties = [DEAD_DATABASE, "study.db.user=study", "study.db.password=unused", "management.health.redis.enabled=false",
    "CLAUDE_RUNNER_URL=http://127.0.0.1:1", "CLAUDE_RUNNER_SECRET=runner-secret-for-wiring-test",
    "CLAUDE_BRIDGE_URL=http://127.0.0.1:2", "BRIDGE_SECRET=leftover-secret-for-wiring-test"])
@DirtiesContext
class EscalateWiringRunnerWithLeftoverSettingsTest {
    @Autowired private lateinit var context: ApplicationContext

    @Test
    fun `예전 설정이 남아 있어도 실행 자리를 쓴다`() {
        val port = assertSingle(context)
        assertTrue(port is ClaudeRunnerClient, port.javaClass.name)
        assertTrue(port.available)
        assertTrue(port.autoEscalation)
    }
}
