package xyz.junproject.backend.chat.usecase

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.shared.infra.LlmAddress
import xyz.junproject.backend.shared.infra.LlmHealthClient
import xyz.junproject.backend.shared.infra.LlmServerStateConfiguration
import java.net.ServerSocket
import java.time.Duration
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * LLM 서버의 상태를 간직하는 것(명세 2절 task 04) — [LlmServerStateKeeper] 에 가짜 헬스([ScriptedHealth]).
 * - 처음에는 알 수 없음 · 잇달아 [LlmServerStateKeeper.FAILURES_TO_DOWN](2)번 실패하면 꺼짐 · 한 번 성공하면 켜짐.
 * - 요청의 길에서 연결 실패를 보면 곧바로 꺼짐 · 꺼짐인 동안에도 확인을 계속한다(회복을 알아챈다).
 * - 상태가 바뀔 때만 info 한 줄 `llm server state: <from> -> <to> reason=<health_check|request_connect_failure>` · 주소가 없다.
 * - 확인이 늦어도 요청 쪽(상태 읽기 · 연결 실패 적기 · 길 고르기)은 기다리지 않는다.
 */
class LlmServerStateKeeperTest {
    private val logs = LogCapture()
    @AfterEach fun closeLogs() = logs.close()

    private fun watched(health: ScriptedHealth = ScriptedHealth()) = LlmServerStateKeeper(health, logs.requestLog)

    private fun stateLines() = logs.lines.filter { it.contains("llm server state:") }

    // ---- 처음 ----

    @Test
    fun `처음에는 알 수 없음이다`() {
        val health = ScriptedHealth()
        val keeper = watched(health)
        assertTrue(keeper.watching)
        assertEquals(LlmServerState.UNKNOWN, keeper.state)
        assertEquals(0, health.calls.get(), "만들기만 했는데 확인했다")
        assertEquals(emptyList<String>(), stateLines(), "만들기만 했는데 상태의 로그가 있다")
        // 같은 것이 한 번 확인하면 알 수 없음이 아니게 된다 — 위의 알 수 없음이 바꾸지 못해서가 아니다
        keeper.checkOnce()
        assertEquals(LlmServerState.UP, keeper.state)
    }

    // ---- 잇단 실패 ----

    @Test
    fun `잇달아 실패하면 꺼짐으로 본다 - 한 번은 아직이고 두 번째에 꺼짐이다`() {
        val health = ScriptedHealth { false }
        val keeper = watched(health)
        keeper.checkOnce()
        assertEquals(LlmServerState.UNKNOWN, keeper.state, "한 번의 실패로 바뀌었다")
        keeper.checkOnce()
        assertEquals(LlmServerState.DOWN, keeper.state, "두 번 잇달아 실패했는데 꺼짐이 아니다")
        assertEquals(2, health.calls.get())

        // 켜짐에서도 같다 — 한 번은 켜짐 그대로 · 두 번째에 꺼짐
        val fromUpHealth = ScriptedHealth { true }
        val fromUp = watched(fromUpHealth)
        fromUp.checkOnce()
        fromUpHealth.answer = { false }
        fromUp.checkOnce()
        assertEquals(LlmServerState.UP, fromUp.state, "켜짐에서 한 번의 실패로 바뀌었다")
        fromUp.checkOnce()
        assertEquals(LlmServerState.DOWN, fromUp.state, "켜짐에서 두 번 잇달아 실패했는데 꺼짐이 아니다")
    }

    @Test
    fun `잇달아 실패하면 꺼짐으로 본다 - 실패 성공 실패는 잇달아가 아니다`() {
        val health = ScriptedHealth()
        val keeper = watched(health)
        val answers = listOf(false, true, false)
        val states = answers.map { answer -> health.answer = { answer }; keeper.checkOnce(); keeper.state }
        assertEquals(listOf(LlmServerState.UNKNOWN, LlmServerState.UP, LlmServerState.UP), states)
        // 그다음 실패 하나로 둘이 잇따르면 꺼짐 — 위의 켜짐이 꺼짐을 못 만들어서가 아니다
        keeper.checkOnce()
        assertEquals(LlmServerState.DOWN, keeper.state)
    }

    @Test
    fun `잇달아 실패하면 꺼짐으로 본다 - 헬스가 던져도 실패로 세고 다음 확인이 돈다`() {
        val health = ScriptedHealth { throw IllegalStateException("health probe broke") }
        val keeper = watched(health)
        assertDoesNotThrow { keeper.checkOnce() }
        assertEquals(LlmServerState.UNKNOWN, keeper.state)
        assertDoesNotThrow { keeper.checkOnce() }
        assertEquals(LlmServerState.DOWN, keeper.state, "던진 확인을 실패로 세지 않았다")
        assertEquals(2, health.calls.get(), "던진 뒤의 확인이 돌지 않았다")
        // 던지던 것이 다시 답하면 켜짐
        health.answer = { true }
        keeper.checkOnce()
        assertEquals(LlmServerState.UP, keeper.state)
    }

    // ---- 한 번의 성공 ----

    @Test
    fun `한 번 성공하면 켜짐으로 본다 - 알 수 없음에서와 꺼짐에서`() {
        val fromUnknown = watched(ScriptedHealth { true })
        fromUnknown.checkOnce()
        assertEquals(LlmServerState.UP, fromUnknown.state)

        val health = ScriptedHealth { false }
        val fromDown = watched(health)
        repeat(2) { fromDown.checkOnce() }
        assertEquals(LlmServerState.DOWN, fromDown.state, "준비: 꺼짐이 아니다")
        health.answer = { true }
        fromDown.checkOnce()
        assertEquals(LlmServerState.UP, fromDown.state, "꺼짐에서 한 번 성공했는데 켜짐이 아니다")
    }

    // ---- 요청의 길에서 본 연결 실패 ----

    @Test
    fun `연결 실패를 보면 곧바로 꺼짐으로 적는다 - 알 수 없음에서와 켜짐에서`() {
        val health = ScriptedHealth { true }
        val fromUnknown = watched(health)
        fromUnknown.connectionFailed("req-connect-1")
        assertEquals(LlmServerState.DOWN, fromUnknown.state)
        assertEquals(0, health.calls.get(), "연결 실패를 적으며 헬스를 불렀다")

        val fromUp = watched(ScriptedHealth { true })
        fromUp.checkOnce()
        assertEquals(LlmServerState.UP, fromUp.state)
        fromUp.connectionFailed("req-connect-2")
        assertEquals(LlmServerState.DOWN, fromUp.state, "켜짐에서 연결 실패를 보고도 꺼짐이 아니다")
    }

    @Test
    fun `연결 실패를 보면 곧바로 꺼짐으로 적는다 - 그 뒤 확인 한 번이 성공하면 켜짐이고 그다음 실패 한 번으로는 꺼지지 않는다`() {
        val health = ScriptedHealth { true }
        val keeper = watched(health)
        keeper.checkOnce()
        keeper.connectionFailed("req-connect-3")
        assertEquals(LlmServerState.DOWN, keeper.state)
        keeper.checkOnce()
        assertEquals(LlmServerState.UP, keeper.state, "연결 실패 뒤 확인이 성공했는데 켜짐이 아니다")
        health.answer = { false }
        keeper.checkOnce()
        assertEquals(LlmServerState.UP, keeper.state, "성공 뒤 실패 한 번으로 꺼졌다(잇단 실패의 수가 남았다)")
    }

    @Test
    fun `꺼짐인 동안에도 확인을 계속한다`() {
        val health = ScriptedHealth { false }
        val keeper = watched(health)
        keeper.connectionFailed("req-connect-4")
        assertEquals(LlmServerState.DOWN, keeper.state)
        repeat(3) { keeper.checkOnce() }
        assertEquals(3, health.calls.get(), "꺼짐인 동안 헬스를 부르지 않았다")
        assertEquals(LlmServerState.DOWN, keeper.state)
        health.answer = { true }
        keeper.checkOnce()
        assertEquals(4, health.calls.get())
        assertEquals(LlmServerState.UP, keeper.state, "꺼짐에서 회복을 알아채지 못했다")

        // 두 번의 확인 실패로 꺼진 뒤에도 같다
        val second = ScriptedHealth { false }
        val keeper2 = watched(second)
        repeat(2) { keeper2.checkOnce() }
        assertEquals(LlmServerState.DOWN, keeper2.state)
        second.answer = { true }
        keeper2.checkOnce()
        assertEquals(3, second.calls.get())
        assertEquals(LlmServerState.UP, keeper2.state)
    }

    // ---- 로그 ----

    private val anyRequestId = "[A-Za-z0-9_-]+"
    private fun lineOf(message: String, requestId: String = anyRequestId) =
        Regex("^INFO $requestId:[^:]+:" + Regex.escape(message) + "$")

    @Test
    fun `상태가 바뀌면 로그를 남긴다 - 바뀔 때마다 info 한 줄 글자 그대로`() {
        val health = ScriptedHealth { true }
        val keeper = watched(health)
        keeper.checkOnce()                                  // unknown -> up
        keeper.connectionFailed("req-state-log-1")          // up -> down (요청)
        keeper.checkOnce()                                  // down -> up
        health.answer = { false }
        repeat(2) { keeper.checkOnce() }                    // up -> down (확인)
        val lines = stateLines()
        val expected = listOf(
            lineOf("llm server state: unknown -> up reason=health_check"),
            lineOf("llm server state: up -> down reason=request_connect_failure", requestId = "req-state-log-1"),
            lineOf("llm server state: down -> up reason=health_check"),
            lineOf("llm server state: up -> down reason=health_check"),
        )
        assertEquals(expected.size, lines.size, "줄의 수가 다르다: $lines")
        expected.zip(lines).forEach { (pattern, line) -> assertTrue(pattern.matches(line), "꼴이 다르다: '$line' ~ ${pattern.pattern}") }

        // 처음 알 수 없음에서 꺼짐으로
        val fromUnknown = watched(ScriptedHealth { false })
        repeat(2) { fromUnknown.checkOnce() }
        val requestDown = watched(ScriptedHealth { true })
        requestDown.connectionFailed("req-state-log-2")
        val later = stateLines().drop(expected.size)
        assertEquals(2, later.size, "$later")
        assertTrue(lineOf("llm server state: unknown -> down reason=health_check").matches(later[0]), later[0])
        assertTrue(lineOf("llm server state: unknown -> down reason=request_connect_failure", requestId = "req-state-log-2").matches(later[1]), later[1])
    }

    @Test
    fun `상태가 바뀌면 로그를 남긴다 - 바뀌지 않으면 줄이 늘지 않는다`() {
        val health = ScriptedHealth { false }
        val keeper = watched(health)
        keeper.checkOnce()                                   // 알 수 없음 그대로(실패 하나)
        assertEquals(0, stateLines().size, "바뀌지 않았는데 줄이 있다: ${stateLines()}")
        keeper.checkOnce()                                   // -> down
        assertEquals(1, stateLines().size)
        repeat(3) { keeper.checkOnce() }                     // down 그대로
        keeper.connectionFailed("req-same-1")                // down 그대로
        assertEquals(1, stateLines().size, "꺼짐 그대로인데 줄이 늘었다: ${stateLines()}")
        health.answer = { true }
        keeper.checkOnce()                                   // -> up
        assertEquals(2, stateLines().size)
        repeat(3) { keeper.checkOnce() }                     // up 그대로
        health.answer = { false }
        keeper.checkOnce()                                   // up 그대로(실패 하나)
        assertEquals(2, stateLines().size, "켜짐 그대로인데 줄이 늘었다: ${stateLines()}")
    }

    @Test
    fun `상태가 바뀌면 로그를 남긴다 - 로그에 LLM 의 주소가 없다`() {
        val closedPort = ServerSocket(0).use { it.localPort }
        val address = "127.0.0.1:$closedPort"
        val keeper = LlmServerStateKeeper(LlmHealthClient("http://$address", Duration.ofSeconds(2)), logs.requestLog)
        repeat(2) { keeper.checkOnce() }
        keeper.connectionFailed("req-address-1")
        assertEquals(LlmServerState.DOWN, keeper.state, "준비: 닫힌 포트인데 꺼짐이 아니다")
        assertEquals(1, stateLines().size, "준비: 상태의 줄이 없다 ${logs.lines}")
        // 조립(뜰 때의 한 줄)에도 주소가 없다
        LlmServerStateConfiguration().llmServerStateKeeper(LlmAddress("http://$address"), logs.requestLog)
        assertTrue(logs.lines.any { it.contains("llm server state: watching") }, "준비: 뜰 때의 줄이 없다 ${logs.lines}")
        val leaked = logs.lines.filter { it.contains("127.0.0.1") || it.contains(closedPort.toString()) }
        assertEquals(emptyList<String>(), leaked, "로그에 주소가 있다")
    }

    // ---- 확인하지 않는 곳 ----

    @Test
    fun `UNWATCHED 는 늘 알 수 없음이다`() {
        val unwatched = LlmServerStateKeeper.UNWATCHED
        assertFalse(unwatched.watching)
        assertEquals(LlmServerState.UNKNOWN, unwatched.state)
        repeat(3) { unwatched.checkOnce() }
        assertEquals(LlmServerState.UNKNOWN, unwatched.state)
        // 헬스 없이 만든 것도 같다(`LLM_URL` 이 없을 때의 조립)
        val withoutHealth = LlmServerStateKeeper(null, logs.requestLog)
        assertFalse(withoutHealth.watching)
        repeat(3) { withoutHealth.checkOnce() }
        assertEquals(LlmServerState.UNKNOWN, withoutHealth.state)
        assertEquals(emptyList<String>(), stateLines())
    }

    @Test
    fun `UNWATCHED 는 연결 실패로도 꺼짐이 되지 않는다`() {
        LlmServerStateKeeper.UNWATCHED.connectionFailed("req-unwatched-1")
        assertEquals(LlmServerState.UNKNOWN, LlmServerStateKeeper.UNWATCHED.state, "되돌릴 확인이 없는데 꺼짐으로 적었다")
        val withoutHealth = LlmServerStateKeeper(null, logs.requestLog)
        withoutHealth.connectionFailed("req-unwatched-2")
        assertEquals(LlmServerState.UNKNOWN, withoutHealth.state)
        assertEquals(emptyList<String>(), stateLines())
        // 확인하는 것은 같은 부름으로 꺼짐이 된다 — 위의 알 수 없음이 부름이 닿지 않아서가 아니다
        val watchedKeeper = watched()
        watchedKeeper.connectionFailed("req-unwatched-3")
        assertEquals(LlmServerState.DOWN, watchedKeeper.state)
    }

    // ---- 확인이 늦을 때 ----

    @Test
    fun `확인이 늦어도 요청은 기다리지 않는다`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val health = ScriptedHealth { entered.countDown(); release.await(30, TimeUnit.SECONDS); true }
        val keeper = watched(health)
        val checker = Executors.newSingleThreadExecutor()
        try {
            val checking = checker.submit { keeper.checkOnce() }
            assertTrue(entered.await(5, TimeUnit.SECONDS), "준비: 확인이 시작되지 않았다")

            val started = System.nanoTime()
            val readState = keeper.state
            val routeBefore = EscalationDecision.beforeLocal(LocalModelUse.CHAT, keeper.state)
            keeper.connectionFailed("req-slow-1")
            val stateAfterFailure = keeper.state
            val routeAfter = EscalationDecision.beforeLocal(LocalModelUse.CHAT, keeper.state)
            val rewriteRoute = EscalationDecision.beforeLocal(LocalModelUse.QUERY_REWRITE, keeper.state)
            val tookMillis = (System.nanoTime() - started) / 1_000_000

            assertFalse(checking.isDone, "준비: 확인이 막혀 있지 않았다")
            assertTrue(tookMillis < 1_000, "확인이 막힌 동안 요청 쪽이 ${tookMillis}ms 기다렸다")
            assertEquals(LlmServerState.UNKNOWN, readState)
            assertEquals(LocalRoute.LOCAL_FIRST, routeBefore)
            assertEquals(LlmServerState.DOWN, stateAfterFailure)
            assertEquals(LocalRoute.SKIP_LOCAL, routeAfter)
            assertEquals(LocalRoute.SKIP, rewriteRoute)

            release.countDown()
            checking.get(5, TimeUnit.SECONDS)
            assertEquals(LlmServerState.UP, keeper.state, "늦게 끝난 확인의 성공이 적히지 않았다")
        } finally {
            release.countDown()
            checker.shutdownNow()
        }
    }

    // ---- 동시에 ----

    @Test
    fun `확인과 요청이 동시에 상태를 고쳐도 예외가 없고 그 뒤 규칙이 그대로다`() {
        val flip = AtomicInteger()
        val health = ScriptedHealth { flip.incrementAndGet() % 3 != 0 }
        val keeper = watched(health)
        val threads = 8
        val rounds = 3_000
        val barrier = CyclicBarrier(threads)
        val errors = Collections.synchronizedList(mutableListOf<Throwable>())
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val futures = (0 until threads).map { index ->
                pool.submit {
                    try {
                        barrier.await(10, TimeUnit.SECONDS)
                        repeat(rounds) { round ->
                            if ((round + index) % 2 == 0) keeper.connectionFailed("req-race-$index") else keeper.checkOnce()
                            keeper.state
                        }
                    } catch (error: Throwable) { errors += error }
                }
            }
            futures.forEach { it.get(60, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(emptyList<Throwable>(), errors)
        assertTrue(health.calls.get() > 0, "준비: 확인이 한 번도 돌지 않았다")

        // 그 뒤: 성공 하나 → 켜짐 · 실패 하나 → 켜짐 그대로 · 실패 둘 → 꺼짐 · 성공 하나 → 켜짐
        health.answer = { true }; keeper.checkOnce()
        assertEquals(LlmServerState.UP, keeper.state)
        health.answer = { false }; keeper.checkOnce()
        assertEquals(LlmServerState.UP, keeper.state)
        keeper.checkOnce()
        assertEquals(LlmServerState.DOWN, keeper.state)
        health.answer = { true }; keeper.checkOnce()
        assertEquals(LlmServerState.UP, keeper.state)
    }
}
