package xyz.junproject.backend.shared.infra

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import tools.jackson.databind.ObjectMapper
import xyz.junproject.backend.chat.usecase.EscalatePort

/**
 * Claude 쪽의 구현을 만드는 한 곳(명세 §20.1 · §21-5) — 주입되는 [EscalatePort] 는 하나이고 늘 실행 자리([ClaudeRunnerClient])다.
 * 실행 자리(`CLAUDE_RUNNER_URL` · `CLAUDE_RUNNER_SECRET`)가 설정돼 있지 않으면 그 실행 자리가 곧 "넘김 없음"이다 —
 * available · autoEscalation 이 거짓이고 부르지 않는다(단추는 503 `escalate_unavailable` · 자동 넘김 없음).
 */
@Configuration
class EscalateConfiguration {
    private val logger = LoggerFactory.getLogger(EscalateConfiguration::class.java)

    @Bean
    fun escalatePort(
        objectMapper: ObjectMapper,
        @Value("\${CLAUDE_RUNNER_URL:}") runnerUrl: String,
        @Value("\${CLAUDE_RUNNER_SECRET:}") runnerSecret: String,
    ): EscalatePort {
        val runner = ClaudeRunnerClient(runnerUrl, runnerSecret, objectMapper)
        // 쓸 수 있는지만 — 주소 · 비밀값은 싣지 않는다
        logger.info("claude escalation: ${if (runner.available) "runner" else "none"} (auto=${runner.autoEscalation})")
        return runner
    }
}
