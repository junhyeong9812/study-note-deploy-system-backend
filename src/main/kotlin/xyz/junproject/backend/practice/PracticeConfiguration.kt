package xyz.junproject.backend.practice

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.JdbcTemplate
import tools.jackson.databind.ObjectMapper
import xyz.junproject.backend.practice.infra.PracticeRunnerClient
import xyz.junproject.backend.practice.infra.PracticeStore
import xyz.junproject.backend.practice.usecase.PracticeService
import xyz.junproject.backend.shared.infra.GitRepository
import xyz.junproject.backend.shared.infra.RequestLog
import java.time.Clock

/**
 * 실습 경로의 조립 — 러너 주소 · 비밀값 · baseline 의 판 · 받는 언어는 환경 변수 `RUNNER_URL` · `RUNNER_SECRET` · `RUNNER_BASELINE_EPOCH`(기본 1)
 * · `RUNNER_LANGUAGES`(날것 그대로 넘긴다 — 비면 서비스가 `python` 하나로 읽는다)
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
}
