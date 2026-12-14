package xyz.junproject.backend.shared.infra

import xyz.junproject.backend.chat.usecase.LlmHealthPort
import xyz.junproject.backend.chat.usecase.LlmServerStateKeeper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * llm 의 `GET /health` 한 번 — 연결 · 머리글 · 몸까지 한 번 전체가 [timeout] 안에. 200 이면 참, 그 밖의 상태 · 닿지 못함 · 시간 초과는 거짓.
 * 요청의 timeout 은 머리글까지만 잰다 — 머리글 뒤 몸에서 멈춘 서버에 갇히지 않게 기다림 전체를 [timeout] 으로 끊고, 넘으면 교환을 취소한다(연결을 닫는다).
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
        val response = client.sendAsync(request, HttpResponse.BodyHandlers.discarding())
        return try {
            response.get(timeout.toMillis(), TimeUnit.MILLISECONDS).statusCode() == 200
        } catch (_: TimeoutException) {
            false   // 한 번 전체가 시간을 넘었다 — 머리글 뒤 몸에서 멈춤 포함
        } catch (_: ExecutionException) {
            false   // 연결 거절 · 연결 · 응답 시간 초과 · 끊김 · 주소를 풀지 못함
        } finally {
            response.cancel(true)   // 끝난 것에는 아무 일도 하지 않는다 · 시간을 넘었거나 끊겼으면 교환을 거둔다
        }
    }
}
