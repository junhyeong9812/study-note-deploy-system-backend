package xyz.junproject.backend.study

import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.redis.core.StringRedisTemplate
import tools.jackson.databind.ObjectMapper
import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.quiz.usecase.NewVisitorLimit
import xyz.junproject.backend.shared.infra.ClaudeRunnerClient
import xyz.junproject.backend.shared.infra.RequestLog
import xyz.junproject.backend.study.usecase.RedisGradingClaim
import xyz.junproject.backend.study.usecase.RedisGradingQuota
import xyz.junproject.backend.study.usecase.StudyService
import xyz.junproject.backend.study.usecase.UnavailableGrader
import java.time.Clock

/**
 * 단계 학습(S3a · S3b)의 조립 — 기록은 [StudyProgressService] 로만 · 새 방문자의 분당 상한은 퀴즈와 같은 [NewVisitorLimit] 빈.
 * 시계는 [Clock] 빈이 있으면 그것(테스트가 넣는다), 없으면 UTC 의 시스템 시계 — 학습 경로와 같은 꼴
 * [StudyService] 는 학습 채팅의 재료([xyz.junproject.backend.chat.usecase.StudyChatPort])로도 쓰인다.
 * 채점 제안(S3b)의 Claude 는 채팅과 같은 실행 자리(`CLAUDE_RUNNER_URL` · `CLAUDE_RUNNER_SECRET`)를 용도 `grading` 으로 부른다 — 주입되는
 * [xyz.junproject.backend.chat.usecase.EscalatePort] 빈은 채팅의 것 하나뿐이어야 해서 여기서 따로 만든다(빈이 아니다). 실행 자리가 없으면 늘 unavailable
 */
@Configuration
class StudyConfiguration {
    @Bean
    fun studyService(
        notes: NoteSourcePort, studyProgressService: StudyProgressService, requestLog: RequestLog, clock: ObjectProvider<Clock>,
        newVisitorLimit: NewVisitorLimit, redis: StringRedisTemplate, objectMapper: ObjectMapper,
        @Value("\${CLAUDE_RUNNER_URL:}") runnerUrl: String,
        @Value("\${CLAUDE_RUNNER_SECRET:}") runnerSecret: String,
    ): StudyService {
        val chosenClock = clock.getIfAvailable { Clock.systemUTC() }
        val runner = ClaudeRunnerClient(runnerUrl, runnerSecret, objectMapper, purpose = GRADING_PURPOSE)
        return StudyService(notes, studyProgressService, chosenClock, requestLog, newVisitorLimit,
            grader = if (runner.available) runner else UnavailableGrader,
            gradingQuota = RedisGradingQuota(redis, chosenClock),
            gradingClaim = RedisGradingClaim(redis))
    }

    companion object {
        /** 러너의 용도 — 러너가 채팅과 따로 센다(고침 1 의 12) */
        const val GRADING_PURPOSE = "grading"
    }
}
