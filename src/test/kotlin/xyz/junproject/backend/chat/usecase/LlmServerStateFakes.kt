package xyz.junproject.backend.chat.usecase

import xyz.junproject.backend.shared.infra.RequestLog
import java.util.concurrent.atomic.AtomicInteger

/** 가짜 헬스 — 부른 수를 세고 [answer] 를 돌려준다(던지면 그대로 던진다) */
class ScriptedHealth(@Volatile var answer: () -> Boolean = { true }) : LlmHealthPort {
    val calls = AtomicInteger()
    override fun healthy(): Boolean {
        calls.incrementAndGet()
        return answer()
    }
}

/** 상태를 손으로 옮기는 간직하는 쪽 — 가짜 헬스의 답과 확인으로 원하는 상태에 둔다(헬스의 답은 그 상태와 맞게 남긴다) */
class SteeredLlmServer(requestLog: RequestLog?) {
    val health = ScriptedHealth()
    val keeper = LlmServerStateKeeper(health, requestLog)

    fun up(): SteeredLlmServer = also {
        health.answer = { true }
        keeper.checkOnce()
        check(keeper.state == LlmServerState.UP) { "켜짐으로 옮기지 못했다: ${keeper.state}" }
    }

    fun down(): SteeredLlmServer = also {
        health.answer = { false }
        repeat(LlmServerStateKeeper.FAILURES_TO_DOWN) { keeper.checkOnce() }
        check(keeper.state == LlmServerState.DOWN) { "꺼짐으로 옮기지 못했다: ${keeper.state}" }
    }

    companion object {
        /** [state] 에 둔 간직하는 쪽(알 수 없음이면 확인하지 않은 채) */
        fun at(state: LlmServerState, requestLog: RequestLog?): SteeredLlmServer = SteeredLlmServer(requestLog).let { steered ->
            when (state) {
                LlmServerState.UNKNOWN -> steered
                LlmServerState.UP -> steered.up()
                LlmServerState.DOWN -> steered.down()
            }
        }
    }
}
