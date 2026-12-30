package xyz.junproject.backend.learning

import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.redis.core.StringRedisTemplate
import tools.jackson.databind.ObjectMapper
import xyz.junproject.backend.chat.usecase.ChatService
import xyz.junproject.backend.learning.usecase.LearningPathService
import xyz.junproject.backend.learning.usecase.RoadmapAgentService
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.shared.infra.ClaudeRunnerClient
import xyz.junproject.backend.shared.infra.RequestLog
import xyz.junproject.backend.study.usecase.QuotaLimits
import xyz.junproject.backend.study.usecase.RedisGradingQuota
import xyz.junproject.backend.study.usecase.StudyService
import java.time.Clock

/**
 * 로드맵 에이전트(T6b)의 조립 — Claude 는 채팅과 같은 실행 자리(`CLAUDE_RUNNER_URL` · `CLAUDE_RUNNER_SECRET`)를 용도 `roadmap` 으로 부른다.
 * 채점 제안([xyz.junproject.backend.study.StudyConfiguration])처럼 여기서 따로 만든다(빈이 아니다 — 주입되는 EscalatePort 는 채팅의 것 하나).
 * 시계는 [Clock] 빈이 있으면 그것(테스트가 넣는다), 없으면 UTC 의 시스템 시계 — 기한을 재는 곳이 둘(서비스 · 클라이언트)이라 같은 시계를 준다
 */
@Configuration
class RoadmapConfiguration {
    @Bean
    fun roadmapAgentService(
        learningPathService: LearningPathService, studyProgressService: StudyProgressService, studyService: StudyService, chatService: ChatService,
        requestLog: RequestLog, clock: ObjectProvider<Clock>, redis: StringRedisTemplate, objectMapper: ObjectMapper,
        @Value("\${CLAUDE_RUNNER_URL:}") runnerUrl: String,
        @Value("\${CLAUDE_RUNNER_SECRET:}") runnerSecret: String,
    ): RoadmapAgentService {
        val chosenClock = clock.getIfAvailable { Clock.systemUTC() }
        return RoadmapAgentService(learningPathService, studyProgressService, studyService, chatService,
            runner = ClaudeRunnerClient(runnerUrl, runnerSecret, objectMapper, chosenClock, purpose = ROADMAP_PURPOSE),
            quota = RedisGradingQuota(redis, chosenClock, QuotaLimits.ROADMAP, QUOTA_KEY_PREFIX),
            clock = chosenClock, requestLog = requestLog)
    }

    companion object {
        /** 실행 자리의 용도 — 실행 자리가 채팅 · 채점과 따로 센다 */
        const val ROADMAP_PURPOSE = "roadmap"
        /** 하루 한도의 키 앞부분 — 채점 제안 · 채팅 넘김과 따로 센다 */
        const val QUOTA_KEY_PREFIX = "study-roadmap:"
    }
}
