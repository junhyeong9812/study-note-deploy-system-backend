package xyz.junproject.backend.shared.infra

import xyz.junproject.backend.chat.usecase.LlmHealthPort
import xyz.junproject.backend.chat.usecase.LlmServerStateKeeper
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.channels.UnresolvedAddressException
import java.time.Duration

/**
 * llm 의 `GET /health` 한 번 — 연결과 응답(머리글까지) 모두 [timeout] 안에. 200 이면 참, 그 밖의 상태 · 닿지 못함 · 시간 초과는 거짓.
 * 머리글은 우리 서비스를 부를 때의 자기 이름뿐이다(비밀값 · 추적 ID 없음 — [LlmClient] 의 요청과 같은 규약)
 */
class LlmHealthClient(private val llmUrl: String, private val timeout: Duration = LlmServerStateKeeper.CHECK_TIMEOUT) : LlmHealthPort {
    private val client = HttpClient.newBuilder().connectTimeout(timeout).build()

    override fun healthy(): Boolean {
        // 요청은 여기서 만든다 — 주소의 꼴이 틀려도 뜨기를 막지 않고 확인의 실패로 센다
        val request = HttpRequest.newBuilder(URI.create("$llmUrl/health"))
            .timeout(timeout)
            .header(RequestLog.CALLER_SERVICE_HEADER, RequestLog.CALLER_SERVICE)
            .GET()
            .build()
        return try {
            client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() == 200
        } catch (_: IOException) {
            false   // 연결 거절 · 연결 · 응답 시간 초과 · 끊김 · 주소를 풀지 못함
        } catch (_: UnresolvedAddressException) {
            false   // 주소를 풀지 못함이 감싸이지 않고 올라올 때([LlmChatStreamClient] 와 같은 대비)
        }
    }
}
