package xyz.junproject.backend.account.engine

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.data.redis.core.RedisCallback
import xyz.junproject.backend.account.engine.ClaudeGateContractBed.Said
import java.util.concurrent.atomic.AtomicInteger

/** 부르지 못한 답은 나중에 다시 청할 수 있고 그만큼 수가 줄지 않는다(계약 2절 4 · 5, I48) */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ClaudeGateContractRefusalEngineTest {
    private companion object {
        val OK = Said(200, null)
        val PERSONAL = Said(429, "daily_limit")
    }

    private val bed = ClaudeGateContractBed("claude_gate_contract_refusal")

    @AfterAll fun close() = bed.close()
    @BeforeEach fun clear() = bed.clear()
    @AfterEach fun allowRedisWrites() = redisMemory("0")

    /** `1` 이면 Redis 가 새 값을 쓰는 명령을 모두 거절한다(읽기와 지우기는 된다) */
    private fun redisMemory(limit: String) { bed.database.redis.execute(RedisCallback { it.serverCommands().setConfig("maxmemory", limit) }) }

    @Test
    fun `하루 한도에 걸린 답은 표지가 없어 이튿날 제안을 받는다`() {
        val person = bed.member()
        person.studyAttempts(15).forEach { assertEquals(OK, person.suggest(it)) }
        val waiting = listOf("study" to person.studyAttempt(30), "review" to person.reviewAttempt(31))
        repeat(2) { waiting.forEach { (flow, attempt) -> bed.assertManual(429, "daily_limit", bed.suggestion(flow, attempt, person.cookie), flow) } }
        waiting.forEach { (flow, attempt) -> assertEquals(0, bed.storedChecks(attempt), "$flow 의 표지") }
        ClaudeGateContractClock.set(2, "00:00")
        waiting.forEach { (flow, attempt) ->
            assertEquals(OK, bed.said(bed.suggestion(flow, attempt, person.cookie)), flow)
            assertEquals(3, bed.storedChecks(attempt), "$flow 의 제안")
        }
    }

    @Test
    fun `실행 자리가 바쁘거나 제 한도에 걸린 답은 표지가 없어 곧바로 다시 청할 수 있다`() {
        val person = bed.member()
        listOf("busy", "limit_reached").forEachIndexed { index, word ->
            listOf("study" to person.studyAttempt(index), "review" to person.reviewAttempt(10 + index)).forEach { (flow, attempt) ->
                bed.refuse(429, word)
                repeat(2) { bed.assertManual(429, word, bed.suggestion(flow, attempt, person.cookie), "$word $flow") }
                assertEquals(0, bed.storedChecks(attempt), "$word $flow 의 표지")
                bed.succeed()
                assertEquals(3, (bed.suggestionIn(bed.suggestion(flow, attempt, person.cookie), attempt)?.get("elements") as List<*>?)?.size, "$word $flow")
            }
        }
    }

    @Test
    fun `바쁨과 실행 자리의 한도로 부르지 못한 채점은 그 사람의 수를 쓰지 않는다`() {
        val person = bed.member()
        val attempts = person.studyAttempts(16)
        listOf("busy", "limit_reached").forEach { word ->
            bed.refuse(429, word)
            repeat(10) { assertEquals(Said(429, word), person.suggest(attempts.first()), "$word $it") }
        }
        bed.succeed()
        assertEquals(List(15) { OK } + PERSONAL, attempts.map { person.suggest(it) })
    }

    @Test
    fun `바쁨과 실행 자리의 한도로 부르지 못한 로드맵 질문은 그 사람과 모두의 수를 쓰지 않는다`() {
        val people = List(7) { bed.member().withRecord() }
        val owner = bed.owner().withRecord()
        listOf("busy" to "claude_busy", "limit_reached" to "claude_limit").forEach { (word, code) ->
            bed.refuse(429, word)
            people.forEach { person -> repeat(4) { assertEquals(Said(429, code), person.ask(), "$word $it") } }
            repeat(11) { assertEquals(Said(429, code), owner.ask(), "주인 $word $it") }
        }
        bed.succeed()
        people.take(6).forEach { person -> assertEquals(listOf(OK, OK, OK, PERSONAL), List(4) { person.ask() }) }
        assertEquals(listOf(OK, OK, Said(429, "daily_limit_all")), List(3) { people.last().ask() })
        assertEquals(List(20) { OK } + PERSONAL, List(21) { owner.ask() })
    }

    @Test
    fun `겹친 요청의 일부가 바쁨이어도 받아들인 수는 한도를 넘지 않고 모자라지도 않는다`() {
        val person = bed.member().withRecord()
        val turn = AtomicInteger()
        val answered = AtomicInteger()
        bed.runner.respond = { request -> if (turn.incrementAndGet() % 2 == 1) bed.runner.refused(429, "busy") else { answered.incrementAndGet(); bed.answerOf(request) } }
        val asked = bed.together(List(30) { { person.ask() } })
        assertEquals(asked.count { it == OK }, answered.get())
        assertTrue(answered.get() <= 3, "받아들인 수 ${answered.get()}")
        bed.succeed()
        val rest = generateSequence { person.ask() }.takeWhile { it == OK }.count()
        assertEquals(3, answered.get() + rest)
    }

    @Test
    fun `자정을 넘겨 거절되면 쓴 날의 수를 돌려준다`() {
        val person = bed.member().withRecord()
        ClaudeGateContractClock.set(1, "23:59")
        assertEquals(listOf(OK, OK), List(2) { person.ask() })
        bed.runner.respond = { ClaudeGateContractClock.set(2, "00:00"); bed.runner.refused(429, "busy") }
        assertEquals(Said(429, "claude_busy"), person.ask())
        bed.succeed()
        assertEquals(listOf(OK, OK, OK, PERSONAL), List(4) { person.ask() }, "새 날의 수가 줄었다")
        ClaudeGateContractClock.set(1, "23:59")
        assertEquals(listOf(OK, PERSONAL), List(2) { person.ask() }, "쓴 날의 수를 돌려주지 않았다")
    }

    @Test
    fun `수를 돌려주지 못해도 답은 바쁨 그대로다`() {
        val person = bed.member().withRecord()
        val attempt = person.studyAttempt(1)
        bed.runner.respond = { redisMemory("1"); bed.runner.refused(429, "busy") }
        assertEquals(Said(429, "busy"), person.suggest(attempt))
        redisMemory("0")
        assertEquals(Said(429, "claude_busy"), person.ask())
    }

    @Test
    fun `시간 초과와 꺼짐과 장애와 틀린 답은 지금처럼 표지를 남기고 다시 부르지 않는다`() {
        val person = bed.member()
        val failures = listOf(bed.runner.refused(504, "timeout") to "timeout", bed.runner.refused(429, "disabled") to "disabled",
            bed.runner.refused(503, "claude_unavailable") to "unavailable", bed.runner.answered("꼴이 틀린 답") to "malformed")
        failures.forEachIndexed { index, (answer, word) ->
            listOf("study" to person.studyAttempt(index), "review" to person.reviewAttempt(10 + index)).forEach { (flow, attempt) ->
                bed.runner.respond = { answer }
                bed.assertManual(503, word, bed.suggestion(flow, attempt, person.cookie), "$word $flow")
                bed.succeed()
                val runs = bed.runs
                assertEquals(mapOf("manual" to true), bed.suggestionIn(bed.suggestion(flow, attempt, person.cookie), attempt), "$word $flow")
                assertEquals(runs, bed.runs, "$word $flow: 다시 불렀다")
            }
        }
    }

    @Test
    fun `실행 자리에 닿은 뒤의 실패는 한 번으로 센다`() {
        val person = bed.member().withRecord()
        bed.refuse(504, "timeout")
        assertEquals(Said(504, "claude_timeout"), person.ask())
        bed.refuse(503, "claude_unavailable")
        assertEquals(Said(503, "claude_unavailable"), person.ask())
        bed.succeed()
        assertEquals(listOf(OK, PERSONAL), List(2) { person.ask() })
    }

    @Test
    fun `전에 저장된 표지는 그대로 둔다`() {
        val person = bed.member()
        listOf("study" to person.studyAttempt(1), "review" to person.reviewAttempt(2)).forEach { (flow, attempt) ->
            bed.store(attempt, marker = true)
            assertEquals(mapOf("manual" to true), bed.suggestionIn(bed.suggestion(flow, attempt, person.cookie), attempt), flow)
            assertEquals(1, bed.storedChecks(attempt), flow)
        }
        assertEquals(0, bed.runs)
    }
}
