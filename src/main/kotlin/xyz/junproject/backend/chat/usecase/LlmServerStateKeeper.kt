package xyz.junproject.backend.chat.usecase

import xyz.junproject.backend.shared.infra.RequestLog
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference

/**
 * LLM 서버(다른 PC — 매일 몇 시간씩 꺼진다. 장애가 아니다)의 지금 상태를 이 인스턴스의 메모리에 간직한다(블루 · 그린이 각자 — Redis 에 두지 않는다).
 * - 주기적인 확인([checkOnce] — 스케줄러가 [CHECK_INTERVAL_MILLIS] 마다 부른다): 한 번 성공하면 [LlmServerState.UP] ·
 *   잇달아 [FAILURES_TO_DOWN] 번 실패하면 [LlmServerState.DOWN] · 처음 뜬 직후는 [LlmServerState.UNKNOWN].
 * - 요청의 길에서 연결 단계의 실패를 보면([connectionFailed]) 곧바로 꺼짐 — 회복은 주기적인 확인이 알아챈다(꺼짐인 동안에도 확인을 계속한다).
 * - [health] 가 없으면(`LLM_URL` 이 설정돼 있지 않음) 확인하지 않고 연결 실패도 적지 않는다 — 늘 알 수 없음(꺼짐으로 적으면 되돌릴 확인이 없다).
 * 요청은 [state] 를 읽기만 한다(잠금 없이). 상태가 바뀔 때만 로그 한 줄(무엇에서 무엇으로 · 까닭 — 주소 · 비밀값은 싣지 않는다)
 */
class LlmServerStateKeeper(
    private val health: LlmHealthPort?,
    /** 상태가 바뀐 로그 — [health] 가 없으면 바뀌지 않으므로 쓰지 않는다 */
    private val requestLog: RequestLog?,
) {
    companion object {
        /** 확인의 주기 — 앞 확인이 끝난 뒤부터 잰다(확인이 겹쳐 잇단 실패의 수가 섞이지 않게) */
        const val CHECK_INTERVAL_MILLIS = 10_000L
        /** 확인 하나의 시간 제한 — 연결과 응답 모두 */
        val CHECK_TIMEOUT: Duration = Duration.ofSeconds(2)
        /** 잇달아 이만큼 실패하면 꺼짐 */
        const val FAILURES_TO_DOWN = 2

        /** 확인하지 않는 곳 — 늘 알 수 없음(지금의 길 그대로). 받지 않고 만든 서비스의 기본 */
        val UNWATCHED = LlmServerStateKeeper(health = null, requestLog = null)
    }

    /** 상태와 잇단 실패의 수 — 한 값으로 함께 바꾼다(둘이 어긋나지 않게) */
    private data class Snapshot(val state: LlmServerState, val consecutiveFailures: Int)

    private val snapshot = AtomicReference(Snapshot(LlmServerState.UNKNOWN, 0))

    /** 확인을 하는가 — `LLM_URL` 이 설정돼 있다 */
    val watching: Boolean get() = health != null

    val state: LlmServerState get() = snapshot.get().state

    /**
     * 확인 한 번 — 스케줄러의 얇은 껍데기가 부르고, 테스트가 손으로 부른다. 던지지 않는다(확인이 던져도 실패로 세고 다음 주기가 돈다).
     * 기다리는 동안 끊기면(interrupt — 앱이 내려간다) 세지 않고 끊김의 표시를 되살린다
     */
    fun checkOnce() {
        val probe = health ?: return
        val healthy = try {
            probe.healthy()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return
        } catch (_: Exception) {
            false
        }
        val requestId = requestLog?.newRequestId().orEmpty()
        if (healthy) move(requestId, "health_check") { Snapshot(LlmServerState.UP, 0) }
        else move(requestId, "health_check") { before ->
            val failures = before.consecutiveFailures + 1
            Snapshot(if (failures >= FAILURES_TO_DOWN) LlmServerState.DOWN else before.state, failures)
        }
    }

    /** 요청의 길에서 연결 단계의 실패를 봤다 — 곧바로 꺼짐([requestId] 는 그 요청의 것 — 상태가 바뀐 로그에 싣는다) */
    fun connectionFailed(requestId: String) {
        if (health == null) return
        move(requestId, "request_connect_failure") { before ->
            Snapshot(LlmServerState.DOWN, maxOf(before.consecutiveFailures, FAILURES_TO_DOWN))
        }
    }

    /**
     * 원자적으로 바꾼다(잠금 없이 — 비교하고 바꾸기를 되풀이). 확인 · 요청이 겹치면 나중에 적힌 것이 이긴다:
     * 연결 실패로 꺼짐 뒤에 확인 성공이 적히면 켜짐(다음 요청이 로컬을 먼저 시도하고, 또 연결에서 실패하면 다시 꺼짐) ·
     * 확인 성공 뒤에 연결 실패가 적히면 꺼짐(다음 확인까지 — 최대 한 주기)
     */
    private fun move(requestId: String, reason: String, next: (Snapshot) -> Snapshot) {
        while (true) {
            val before = snapshot.get()
            val after = next(before)
            if (!snapshot.compareAndSet(before, after)) continue
            if (before.state != after.state) {
                requestLog?.log(requestId, "llm server state: ${before.state.word} -> ${after.state.word} reason=$reason")
            }
            return
        }
    }
}
