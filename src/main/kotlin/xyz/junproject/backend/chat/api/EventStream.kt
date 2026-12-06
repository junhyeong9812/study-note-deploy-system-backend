package xyz.junproject.backend.chat.api

import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.MediaType
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import tools.jackson.databind.ObjectMapper
import xyz.junproject.backend.chat.usecase.ChatEvent
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * SSE 한 줄기의 틀 — 채팅과 채점 의견이 함께 쓴다: 머리글(엣지가 모아 두지 않게 · no-store · UTF-8) · 180초 · 사건 사이가 길어도 15초마다 주석 줄.
 * 브라우저가 떠난 것을 알면(keep-alive 의 전송 실패 · 시간 초과 · 오류) [onClientGone] 을 부른다 — 무엇을 할지는 쓰는 쪽이 정한다
 * (채팅은 작업 스레드를 깨워 llm 의 대기 자리를 반납하고, 의견은 보내기만 멈추고 모델의 답을 끝까지 받는다).
 */
class EventStream(
    response: HttpServletResponse,
    private val objectMapper: ObjectMapper,
    keepAliveScheduler: ScheduledExecutorService,
    onClientGone: () -> Unit,
) {
    companion object {
        const val TIMEOUT_MILLIS = 180_000L
        const val KEEP_ALIVE_SECONDS = 15L
        // 한글이 변환기 기본 문자셋(ISO-8859-1)에 깨지지 않게 문자셋을 명시한다
        val UTF8_TEXT = MediaType("text", "plain", Charsets.UTF_8)

        /** keep-alive 를 흘리는 스레드 하나 — 쓰는 쪽(컨트롤러)마다 하나를 쥔다 */
        fun keepAliveScheduler(name: String): ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, name).apply { isDaemon = true }
        }
    }

    val emitter = SseEmitter(TIMEOUT_MILLIS)

    init {
        response.setHeader("X-Accel-Buffering", "no")     // 엣지 nginx가 이벤트를 모아두지 않게
        response.setHeader("Cache-Control", "no-store")
        response.characterEncoding = "UTF-8"              // 한글 토큰이 응답 기본 문자셋에 깨지지 않게
        // 이벤트 사이가 길어져도(대기·첫 토큰 전) 엣지 프록시의 무응답 제한(60s)에 끊기지 않게 주석 줄을 흘린다
        val keepAlive = keepAliveScheduler.scheduleAtFixedRate({
            try {
                emitter.send(SseEmitter.event().comment("keep-alive"))
            } catch (_: Exception) {
                onClientGone()
                throw CancellationException("client gone")   // 예외로 끝내면 이 주기 작업은 다시 돌지 않는다
            }
        }, KEEP_ALIVE_SECONDS, KEEP_ALIVE_SECONDS, TimeUnit.SECONDS)
        emitter.onCompletion { keepAlive.cancel(false) }
        emitter.onTimeout { keepAlive.cancel(false); onClientGone() }
        emitter.onError { keepAlive.cancel(false); onClientGone() }
    }

    /** 사건 하나 — 보내지 못하면(브라우저가 떠남) 그 예외를 그대로 던진다 */
    fun send(event: ChatEvent) {
        emitter.send(SseEmitter.event().name(event.name).data(objectMapper.writeValueAsString(event.payload), UTF8_TEXT))
    }
}
