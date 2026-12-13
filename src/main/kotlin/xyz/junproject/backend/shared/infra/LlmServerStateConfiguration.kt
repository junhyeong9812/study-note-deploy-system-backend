package xyz.junproject.backend.shared.infra

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import xyz.junproject.backend.chat.usecase.LlmServerStateKeeper

/**
 * LLM 서버의 상태를 간직하는 것의 조립 — `LLM_URL` 이 있으면 그 `/health` 를 확인하고, 없으면 확인하지 않는다(늘 알 수 없음 — 지금의 길 그대로).
 * LLM 의 상태는 `/api/health/dependencies` 에 넣지 않는다(매일 꺼지는 서버라 그 감시가 날마다 알리게 된다)
 */
@Configuration
@EnableScheduling
class LlmServerStateConfiguration {
    private val logger = LoggerFactory.getLogger(LlmServerStateConfiguration::class.java)

    @Bean
    fun llmServerStateKeeper(@Value("\${LLM_URL:}") llmUrl: String, requestLog: RequestLog): LlmServerStateKeeper {
        val keeper = LlmServerStateKeeper(llmUrl.takeIf { it.isNotBlank() }?.let { LlmHealthClient(it) }, requestLog)
        // 확인을 하는지만 — 주소는 싣지 않는다
        logger.info("llm server state: ${if (keeper.watching) "watching /health every ${LlmServerStateKeeper.CHECK_INTERVAL_MILLIS / 1000}s" else "not watching (no LLM_URL)"}")
        return keeper
    }
}

/** 주기 — 스케줄러가 부르는 얇은 껍데기(확인 하나는 [LlmServerStateKeeper.checkOnce] 가 하고 던지지 않는다). 요청의 스레드와 따로 돈다 */
@Component
class LlmServerStateSchedule(private val keeper: LlmServerStateKeeper) {
    @Scheduled(fixedDelay = LlmServerStateKeeper.CHECK_INTERVAL_MILLIS)
    fun checkLlmServer() {
        keeper.checkOnce()
    }
}
