package xyz.junproject.backend.chat

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.scheduling.config.ScheduledTaskHolder
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import tools.jackson.databind.json.JsonMapper
import xyz.junproject.backend.chat.usecase.LlmServerState
import xyz.junproject.backend.chat.usecase.LlmServerStateKeeper
import xyz.junproject.backend.chat.usecase.ScriptedHealth
import xyz.junproject.backend.shared.infra.LlmServerStateSchedule

/**
 * LLM 서버의 상태를 간직하는 것의 조립(명세 2절 task 04) — 앱이 뜨고 [LlmServerStateKeeper] 의 빈은 **하나**다.
 * - `LLM_URL` 이 비면 확인하지 않는다(늘 알 수 없음) · 있으면 확인한다. 주기의 껍데기([LlmServerStateSchedule])가 부르면 확인 한 번이 돈다 ·
 *   그 껍데기가 앱의 스케줄러에 10초 주기(앞 확인이 끝난 뒤부터)로 올라 있다.
 * - LLM 의 상태는 `/api/health/dependencies` 에 들지 않는다 — 꺼짐이어도 칸 이름의 집합이 그대로다.
 * DB · Redis · ES 는 없다(EscalateWiringTest 와 같은 설정). LLM 의 주소는 아무도 듣지 않는 `127.0.0.1:1`.
 */
private const val DEAD_DATABASE = "study.db.url=jdbc:postgresql://127.0.0.1:1/study"

private fun singleKeeper(context: ApplicationContext): LlmServerStateKeeper {
    val beans = context.getBeansOfType(LlmServerStateKeeper::class.java)
    assertEquals(1, beans.size, "LlmServerStateKeeper 의 빈이 하나가 아니다: ${beans.keys}")
    return beans.values.single()
}

@SpringBootTest(properties = [DEAD_DATABASE, "study.db.user=study", "study.db.password=unused", "management.health.redis.enabled=false", "LLM_URL="])
@DirtiesContext
class LlmServerStateWiringWithoutUrlTest {
    @Autowired private lateinit var context: ApplicationContext

    @Test
    fun `LLM_URL 이 비면 확인하지 않고 늘 알 수 없음이다`() {
        val keeper = singleKeeper(context)
        assertFalse(keeper.watching)
        keeper.checkOnce()
        keeper.connectionFailed("req-wiring-no-url")
        assertEquals(LlmServerState.UNKNOWN, keeper.state)
    }
}

@SpringBootTest(properties = [DEAD_DATABASE, "study.db.user=study", "study.db.password=unused", "management.health.redis.enabled=false",
    "LLM_URL=http://127.0.0.1:1"])
@DirtiesContext
class LlmServerStateWiringTest {
    @Autowired private lateinit var context: WebApplicationContext

    @Test
    fun `LLM_URL 이 있으면 확인한다`() {
        val keeper = singleKeeper(context)
        assertTrue(keeper.watching)
        // 요청의 길이 쓰는 것과 같은 것 — 연결 실패를 적으면 꺼짐이다
        keeper.connectionFailed("req-wiring-url")
        assertEquals(LlmServerState.DOWN, keeper.state)
    }

    @Test
    fun `주기의 껍데기가 부르면 확인 한 번이 돌고 앱의 스케줄러에 10초 주기로 올라 있다`() {
        val health = ScriptedHealth { true }
        val keeper = LlmServerStateKeeper(health, null)
        LlmServerStateSchedule(keeper).checkLlmServer()
        assertEquals(1, health.calls.get(), "껍데기가 확인을 부르지 않았다")
        assertEquals(LlmServerState.UP, keeper.state)

        val method = LlmServerStateSchedule::class.java.getMethod("checkLlmServer")
        val scheduled = method.getAnnotation(Scheduled::class.java) ?: fail("checkLlmServer 에 @Scheduled 가 없다")
        assertEquals(10_000L, scheduled.fixedDelay, "주기는 앞 확인이 끝난 뒤부터 10초")
        assertEquals(LlmServerStateKeeper.CHECK_INTERVAL_MILLIS, scheduled.fixedDelay)

        val tasks = context.getBeansOfType(ScheduledTaskHolder::class.java).values.flatMap { it.scheduledTasks }
        assertTrue(tasks.any { it.task.runnable.toString().contains("LlmServerStateSchedule.checkLlmServer") },
            "앱의 스케줄러에 확인이 올라 있지 않다: ${tasks.map { it.task.runnable.toString() }}")
        assertEquals(1, context.getBeansOfType(LlmServerStateSchedule::class.java).size)
    }

    @Test
    fun `의존 헬스의 칸은 그대로다`() {
        val keeper = singleKeeper(context)
        keeper.connectionFailed("req-wiring-dependencies")
        assertEquals(LlmServerState.DOWN, keeper.state, "준비: 꺼짐이 아니다")
        val response = MockMvcBuilders.webAppContextSetup(context).build().perform(get("/api/health/dependencies")).andReturn().response
        assertEquals(200, response.status, response.contentAsString)
        @Suppress("UNCHECKED_CAST")
        val components = JsonMapper.builder().build().readValue(response.contentAsString, Map::class.java)["components"] as Map<String, Any?>
        assertEquals(setOf("elasticsearch", "embedding", "redis", "postgres"), components.keys, response.contentAsString)
        assertFalse(response.contentAsString.contains("llm", ignoreCase = true), "의존 헬스에 LLM 이 실렸다: ${response.contentAsString}")
    }
}
