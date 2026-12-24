package xyz.junproject.backend.practice

import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.JdbcTemplate
import tools.jackson.databind.ObjectMapper
import xyz.junproject.backend.practice.infra.PracticeRunnerClient
import xyz.junproject.backend.practice.infra.PracticeStore
import xyz.junproject.backend.practice.usecase.PracticeReviewService
import xyz.junproject.backend.practice.usecase.PracticeService
import xyz.junproject.backend.shared.infra.ClaudeRunnerClient
import xyz.junproject.backend.shared.infra.GitRepository
import xyz.junproject.backend.shared.infra.RequestLog
import java.time.Clock

/**
 * 실습 경로의 조립 — 러너 주소 · 비밀값 · baseline 의 판 · 받는 언어는 환경 변수 `RUNNER_URL` · `RUNNER_SECRET` · `RUNNER_BASELINE_EPOCH`(기본 1)
 * · `RUNNER_LANGUAGES`(날것 그대로 넘긴다 — 비면 서비스가 `python` 하나로 읽는다).
 * 의견의 Claude 는 채팅과 같은 실행 자리(`CLAUDE_RUNNER_URL` · `CLAUDE_RUNNER_SECRET`)를 용도 `practice_review` 로 부른다 — 여기서 따로 만든다(빈이 아니다)
 */
@Configuration
class PracticeConfiguration {
    @Bean
    fun practiceRunnerClient() = PracticeRunnerClient(System.getenv("RUNNER_URL") ?: "", System.getenv("RUNNER_SECRET") ?: "", ObjectMapper())

    @Bean
    fun practiceStore(studyJdbc: JdbcTemplate) = PracticeStore(studyJdbc)

    @Bean
    fun practiceService(git: GitRepository, practiceRunnerClient: PracticeRunnerClient, practiceStore: PracticeStore, requestLog: RequestLog) =
        PracticeService(git, practiceRunnerClient, practiceStore, Clock.systemUTC(), requestLog,
            System.getenv("RUNNER_BASELINE_EPOCH")?.takeIf { it.isNotBlank() } ?: "1", System.getenv("RUNNER_LANGUAGES") ?: "")

    @Bean
    fun practiceReviewService(
        git: GitRepository, practiceStore: PracticeStore, requestLog: RequestLog, objectMapper: ObjectMapper,
        @Value("\${CLAUDE_RUNNER_URL:}") claudeUrl: String,
        @Value("\${CLAUDE_RUNNER_SECRET:}") claudeSecret: String,
    ) = PracticeReviewService(git, practiceStore, ClaudeRunnerClient(claudeUrl, claudeSecret, objectMapper, purpose = REVIEW_PURPOSE), Clock.systemUTC(), requestLog)

    companion object {
        /** 실행 자리의 용도 — 실행 자리가 채팅 · 채점 · 로드맵과 따로 센다 */
        const val REVIEW_PURPOSE = "practice_review"
    }
}
