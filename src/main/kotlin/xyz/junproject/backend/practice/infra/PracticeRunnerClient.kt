package xyz.junproject.backend.practice.infra

import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import xyz.junproject.backend.practice.usecase.PracticeRunnerPort
import xyz.junproject.backend.practice.usecase.RunFile
import xyz.junproject.backend.practice.usecase.RunMode
import xyz.junproject.backend.practice.usecase.RunRefusal
import xyz.junproject.backend.practice.usecase.RunRequest
import xyz.junproject.backend.practice.usecase.RunResult
import xyz.junproject.backend.practice.usecase.RunStatus
import xyz.junproject.backend.practice.usecase.TestOutcome
import xyz.junproject.backend.shared.infra.RequestLog
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.Flow
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * 러너(`study-note-deploy-system-runner`)를 부른다 — `POST <runnerUrl>/runs`(명세 ⑭ §14 · §19). 머리글 `X-Runner-Secret` · `X-Request-Id` ·
 * `X-Caller-Service: backend`(러너는 우리 서비스다) · 몸은 길이가 있는 바이트(파일은 표준 base64) · HTTP/1.1 · 리다이렉트를 따르지 않는다 ·
 * 다시 보내지 않는다 · [deadline] 은 호출 전체의 절대 마감(기다리기 직전에 다시 잰다).
 * 답은 값으로: 판정(200 의 다섯 · 422 `rejected`) · 바쁨 · 하루 상한(429) · 시간 초과 · 그 밖 전부 못 씀 — 계약 밖의 답을 통과로 읽지 않는다.
 * 설정(`RUNNER_URL` · `RUNNER_SECRET`)이 비면 [available] 이 거짓이고 부르지 않는다. 이 클래스는 로그를 남기지 않는다(부르는 쪽이 낱말만 남긴다).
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

    companion object {
        const val SECRET_HEADER = "X-Runner-Secret"
        /** 러너가 200 으로 내는 판정 — `rejected` 는 422 로만 온다(200 의 `rejected` 는 계약 밖) */
        /** 러너의 응답 몸의 상한 — 2 MiB(출력 64KiB · 테스트마다의 메시지 4KiB 를 넉넉히 넘는다) */
        const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024
        private val VERDICTS_OF_200 = setOf(RunStatus.PASSED, RunStatus.FAILED, RunStatus.INCOMPLETE, RunStatus.TIMEOUT, RunStatus.MEMORY_EXCEEDED)
    }

    private fun newClient(): HttpClient = HttpClient.newBuilder()
        .connectTimeout(connectTimeout)
        .followRedirects(HttpClient.Redirect.NEVER)   // 비밀값이 다른 곳으로 가지 않게
        .version(HttpClient.Version.HTTP_1_1)
        .build()

    private fun bodyOf(request: RunRequest): ByteArray {
        fun files(list: List<RunFile>) = list.map { file -> linkedMapOf("path" to file.path, "content_base64" to Base64.getEncoder().encodeToString(file.content)) }
        val body = linkedMapOf<String, Any?>(
            "mode" to if (request.mode == RunMode.BASELINE) "baseline" else "judge",
            "language" to request.language,
            "time_limit_seconds" to request.timeLimitSeconds,
            "files" to files(request.files),
            "tests" to files(request.tests),
        )
        // baseline 에는 칸을 싣지 않는다 — null 도 "준 것"이다(러너 §16)
        request.expectedTests?.let { body["expected_tests"] = it }
        return objectMapper.writeValueAsBytes(body)
    }

    override fun run(requestId: String, request: RunRequest, deadline: Instant): RunResult {
        if (!available) return RunResult.Refused(RunRefusal.UNAVAILABLE)
        val remaining = Duration.between(clock.instant(), deadline)
        if (remaining.isNegative || remaining.isZero) return RunResult.Refused(RunRefusal.TIMEOUT)
        val client = newClient()
        var abandoned = false
        try {
            // 요청을 만들거나 보내다 난 예외(주소의 꼴이 틀린 RUNNER_URL 등)는 못 씀 — 500 으로 새지 않는다
            val call = try {
                // 바이트 배열 = Content-Length(chunked 가 아니다)
                val httpRequest = HttpRequest.newBuilder(URI.create("$baseUrl/runs"))
                    .timeout(remaining)
                    .header("Content-Type", "application/json")
                    .header(SECRET_HEADER, secret)
                    .header(RequestLog.REQUEST_ID_HEADER, requestId)
                    .header(RequestLog.CALLER_SERVICE_HEADER, RequestLog.CALLER_SERVICE)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(bodyOf(request)))
                    .build()
                client.sendAsync(httpRequest, HttpResponse.BodyHandler<ByteArray?> { LimitedBody(MAX_RESPONSE_BYTES) })
            } catch (_: Exception) {
                return RunResult.Refused(RunRefusal.UNAVAILABLE)
            }
            // 남은 시간은 기다리기 직전에 다시 잰다 — 몸을 만드는 데 든 시간만큼 마감을 넘기지 않게
            val waiting = Duration.between(clock.instant(), deadline)
            val response = try {
                if (waiting.isNegative || waiting.isZero) throw TimeoutException()
                call.get(waiting.toNanos(), TimeUnit.NANOSECONDS)
            } catch (_: TimeoutException) {
                abandoned = true
                call.cancel(true)
                return RunResult.Refused(RunRefusal.TIMEOUT)
            } catch (_: InterruptedException) {
                abandoned = true
                call.cancel(true)
                throw InterruptedException("runner call interrupted")
            } catch (failure: ExecutionException) {
                val cause = failure.cause
                return RunResult.Refused(if (cause is HttpTimeoutException && cause !is HttpConnectTimeoutException) RunRefusal.TIMEOUT else RunRefusal.UNAVAILABLE)
            }
            // 몸이 상한을 넘었으면 null — 다 받지 않고 끊었다
            val body = response.body() ?: return RunResult.Refused(RunRefusal.UNAVAILABLE)
            return resultOf(response.statusCode(), body)
        } finally {
            if (abandoned) client.shutdownNow() else client.close()
        }
    }

    /** 응답 몸을 [limit] 바이트까지만 모은다 — 넘으면 구독을 끊고 null(못 씀) */
    private class LimitedBody(private val limit: Int) : HttpResponse.BodySubscriber<ByteArray?> {
        private val result = CompletableFuture<ByteArray?>()
        private val collected = ByteArrayOutputStream()
        private var subscription: Flow.Subscription? = null

        override fun getBody(): CompletionStage<ByteArray?> = result

        override fun onSubscribe(subscription: Flow.Subscription) {
            this.subscription = subscription
            subscription.request(Long.MAX_VALUE)
        }

        /** 덩이마다 남은 허용 바이트를 먼저 본다 — 넘을 덩이는 복사하지 않고 끊는다(한 덩이로 큰 몸이 와도 다 모으지 않는다 · §22) */
        override fun onNext(items: List<ByteBuffer>) {
            if (result.isDone) return
            for (item in items) {
                if (item.remaining() > limit - collected.size()) {
                    result.complete(null)
                    subscription?.cancel()
                    return
                }
                val bytes = ByteArray(item.remaining())
                item.get(bytes)
                collected.write(bytes)
            }
        }

        override fun onError(throwable: Throwable) { result.completeExceptionally(throwable) }

        override fun onComplete() { result.complete(collected.toByteArray()) }
    }

    /** 러너의 답 → 결과(TESTING-practice.md "답의 표") */
    private fun resultOf(status: Int, body: ByteArray): RunResult {
        val unavailable = RunResult.Refused(RunRefusal.UNAVAILABLE)
        // 같은 칸이 두 번인 답은 계약 밖(어느 값을 믿을지 고르지 않는다)
        val parsed: JsonNode? = try { objectMapper.reader().with(StreamReadFeature.STRICT_DUPLICATE_DETECTION).readTree(body) } catch (_: Exception) { null }
        val root = parsed?.takeIf { it.isObject } ?: return unavailable
        val word = root.get("status")?.takeIf { it.isString }?.stringValue()
        return when (status) {
            200 -> verdictOf(root, RunStatus.ofWire(word)?.takeIf { it in VERDICTS_OF_200 } ?: return unavailable) ?: unavailable
            422 -> if (word == RunStatus.REJECTED.wire) rejectedOf(root) ?: unavailable else unavailable
            429 -> when (word) {
                "busy" -> RunResult.Refused(RunRefusal.BUSY)
                "limit_reached" -> RunResult.Refused(RunRefusal.LIMIT_REACHED)
                else -> unavailable
            }
            else -> unavailable
        }
    }

    private fun strings(node: JsonNode?): List<String>? =
        if (node == null || node.isNull) emptyList()
        else if (!node.isArray || !node.values().all { it.isString }) null
        else node.values().map { it.stringValue() }

    /** 200 의 몸 — `tests` 가 배열이고 항목마다 `name` · `outcome` 글자여야 한다(아니면 null = 못 씀) */
    private fun verdictOf(root: JsonNode, status: RunStatus): RunResult.Verdict? {
        val testsNode = root.get("tests")?.takeIf { it.isArray } ?: return null
        val tests = testsNode.values().map { item ->
            val name = item.get("name")?.takeIf { it.isString }?.stringValue() ?: return null
            val outcome = item.get("outcome")?.takeIf { it.isString }?.stringValue() ?: return null
            TestOutcome(name, outcome, item.get("message")?.takeIf { it.isString }?.stringValue(),
                item.get("duration_seconds")?.takeIf { it.isNumber }?.doubleValue() ?: 0.0)
        }
        return RunResult.Verdict(
            status = status,
            reason = root.get("reason")?.takeIf { it.isString }?.stringValue(),
            tests = tests,
            output = root.get("output")?.takeIf { it.isString }?.stringValue() ?: "",
            outputTruncated = root.get("output_truncated")?.let { it.isBoolean && it.booleanValue() } ?: false,
            durationSeconds = root.get("duration_seconds")?.takeIf { it.isNumber }?.doubleValue() ?: 0.0,
            overwrittenPaths = strings(root.get("overwritten_paths")) ?: return null,
            rejectedPaths = emptyList(),
            runtime = root.get("runtime")?.takeIf { it.isString }?.stringValue(),
        )
    }

    /** 422 `rejected` — 러너가 컨테이너를 띄우지 않고 거절한 제출 파일의 경로들 */
    private fun rejectedOf(root: JsonNode): RunResult.Verdict? = RunResult.Verdict(
        status = RunStatus.REJECTED,
        reason = root.get("reason")?.takeIf { it.isString }?.stringValue(),
        tests = emptyList(), output = "", outputTruncated = false, durationSeconds = 0.0, overwrittenPaths = emptyList(),
        rejectedPaths = strings(root.get("rejected_paths")) ?: return null,
        runtime = null,
    )
}
