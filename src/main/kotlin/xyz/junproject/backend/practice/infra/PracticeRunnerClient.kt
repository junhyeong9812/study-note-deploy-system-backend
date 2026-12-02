package xyz.junproject.backend.practice.infra

import tools.jackson.databind.ObjectMapper
import xyz.junproject.backend.practice.usecase.PracticeRunnerPort
import xyz.junproject.backend.practice.usecase.RunRequest
import xyz.junproject.backend.practice.usecase.RunResult
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * 러너(`study-note-deploy-system-runner`)를 부른다 — `POST <runnerUrl>/runs`(명세 ⑭ §14 · §19). 뼈대(계약 = TESTING-practice.md).
 * 설정(`RUNNER_URL` · `RUNNER_SECRET`)이 비면 [available] 이 거짓이고 부르지 않는다.
 */
class PracticeRunnerClient(
    runnerUrl: String,
    private val secret: String,
    private val objectMapper: ObjectMapper,
    private val clock: Clock = Clock.systemUTC(),
    private val connectTimeout: Duration = Duration.ofSeconds(3),
) : PracticeRunnerPort {
    private val baseUrl = runnerUrl.trim().trimEnd('/')

    val available: Boolean get() = baseUrl.isNotBlank() && secret.isNotBlank()

    override fun run(requestId: String, request: RunRequest, deadline: Instant): RunResult = TODO("P3")
}
