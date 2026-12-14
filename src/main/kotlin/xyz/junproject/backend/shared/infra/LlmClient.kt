package xyz.junproject.backend.shared.infra

import xyz.junproject.backend.search.usecase.QueryRewritePort

import xyz.junproject.backend.search.domain.RewriteOutcome

import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.stereotype.Component
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.client.RestClient
import xyz.junproject.backend.chat.usecase.LlmServerStateKeeper
import xyz.junproject.backend.shared.infra.RequestLog
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.Duration

/** llm wrapper /rewrite 호출 — 실패는 전부 "생략 폴백"(검색이 LLM에 인질로 잡히지 않는다). */
@Component
class LlmClient(
    private val requestLog: RequestLog,
    llmUrl: String,
    /** 연결 단계의 실패를 알린다(곧바로 꺼짐) — 주지 않으면 알리지 않는다 */
    private val llmServer: LlmServerStateKeeper = LlmServerStateKeeper.UNWATCHED,
) : QueryRewritePort {
    /** 운영의 주소([LlmAddress] — 헬스 확인과 같은 출처) — 테스트는 가짜 llm 의 주소를 준다 */
    @org.springframework.beans.factory.annotation.Autowired
    constructor(requestLog: RequestLog, llmServer: LlmServerStateKeeper, address: LlmAddress) : this(requestLog, address.url, llmServer)

    private val client = RestClient.builder()
        .baseUrl(llmUrl)
        .requestFactory(SimpleClientHttpRequestFactory().apply {
            setConnectTimeout(Duration.ofSeconds(2))
            setReadTimeout(Duration.ofSeconds(7))   // wrapper 총예산 5s + 여유
        })
        .build()

    @Suppress("UNCHECKED_CAST")
    override fun rewrite(requestId: String, query: String): RewriteOutcome = try {
        val response = client.post().uri("/rewrite")
            .header("Content-Type", "application/json")
            // 추적 ID 를 머리글로도 — 꼴이 맞을 때만(머리글 주입을 막는다). 본문의 request_id 는 호환으로 그대로
            .headers { headers -> if (RequestLog.isRequestId(requestId)) headers.set(RequestLog.REQUEST_ID_HEADER, requestId) }
            .header(RequestLog.CALLER_SERVICE_HEADER, RequestLog.CALLER_SERVICE)   // 우리 서비스(llm)를 부른다 — 자기 이름
            .body(mapOf("request_id" to requestId, "query" to query))
            .retrieve().body(Map::class.java)
        val data = response?.get("data") as? Map<String, Any?>
        if (response?.get("success") == true && data != null) {
            val filters = data["filters"] as? Map<String, Any?> ?: emptyMap()
            RewriteOutcome(
                used = true,
                keywords = (data["keywords"] as? List<String>).orEmpty(),
                expanded = (data["expanded"] as? List<String>).orEmpty(),
                topic = filters["topic"] as? String,
                docKind = filters["doc_kind"] as? String,
            )
        } else fallback(requestId, "success=false")
    } catch (error: Exception) {
        if (failedToConnect(error)) llmServer.connectionFailed(requestId)
        fallback(requestId, error.javaClass.simpleName)
    }

    /**
     * 연결 단계의 실패인가 — 연결 거부 · 경로 없음 · 주소를 풀지 못함 · 연결 시간 초과(2초). 읽기 시간 초과(7초 — 켜져 있지만 바쁨) · 503 · 연결된 뒤의 끊김은 아니다.
     * 연결과 읽기의 시간 초과는 같은 종류(SocketTimeoutException)라 JDK 의 글("Connect timed out")로 가른다 — 글이 바뀌면 연결 시간 초과를 놓친다(넘기지 않는 쪽 · 주기적인 확인이 받친다)
     */
    private fun failedToConnect(error: Exception): Boolean {
        val cause = (error as? ResourceAccessException)?.cause ?: return false
        return cause is ConnectException || cause is NoRouteToHostException || cause is UnknownHostException ||
            (cause is SocketTimeoutException && cause.message == "Connect timed out")
    }

    private fun fallback(requestId: String, reason: String): RewriteOutcome {
        requestLog.log(requestId, "rewrite fallback: $reason", "warning")
        return RewriteOutcome(used = false)
    }
}
