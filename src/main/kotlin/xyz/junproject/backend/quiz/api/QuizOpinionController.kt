package xyz.junproject.backend.quiz.api

import jakarta.servlet.http.Cookie
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletRequestWrapper
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import tools.jackson.databind.ObjectMapper
import xyz.junproject.backend.chat.api.EventStream
import xyz.junproject.backend.chat.domain.VisitorAddress
import xyz.junproject.backend.chat.usecase.ChatEvent
import xyz.junproject.backend.owner.usecase.OwnerJudge
import xyz.junproject.backend.progress.api.VisitorCookie
import xyz.junproject.backend.quiz.usecase.OpinionRejection
import xyz.junproject.backend.quiz.usecase.OpinionStart
import xyz.junproject.backend.quiz.usecase.QuizOpinionService
import xyz.junproject.backend.shared.api.Envelope
import xyz.junproject.backend.shared.infra.RequestLog
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.atomic.AtomicBoolean

/** 모르는 칸은 무시한다(답은 요청으로 받지 않는다 — 저장된 답을 쓴다) */
data class OpinionIn(val attempt_id: String? = null)

/**
 * 채점 의견 `POST /api/quiz/opinions`(⑩ S4 조각 3) — 거절은 스트림을 열기 전의 JSON 봉투(422 · 404 · 409 · 429 · 503), 받으면 채팅과 같은 사건 꼴의 SSE
 * (queued · start · token · done · error — Claude 로 넘기면 escalated · truncated 도). 저장된 의견은 token 하나와 done.
 * 브라우저가 떠나도 모델의 답은 끝까지 받아 저장한다 — 떠난 뒤에는 보내기만 멈춘다(채팅처럼 작업을 깨우지 않는다). 모든 응답이 `Cache-Control: no-store`.
 * 쿠키를 놓지 않는다(방문자를 만들지 않는다).
 */
@RestController
@RequestMapping("/api/quiz")
class QuizOpinionController(
    private val opinionService: QuizOpinionService,
    private val requestLog: RequestLog,
    private val objectMapper: ObjectMapper,
    private val ownerJudge: OwnerJudge,
    /** keep-alive 를 흘리는 스레드 — 테스트가 바꾼다(예약이 던지는 경우) */
    private val keepAliveScheduler: ScheduledExecutorService = EventStream.keepAliveScheduler("opinion-sse-keep-alive"),
) {
    // 가상 스레드 — 모델의 답을 기다리는 동안 플랫폼 스레드를 붙잡지 않는다(동시 수 상한은 서비스의 동시 하나)
    private val streamExecutor = Executors.newVirtualThreadPerTaskExecutor()

    private fun statusOf(reason: OpinionRejection): HttpStatus = when (reason) {
        OpinionRejection.INVALID_REQUEST -> HttpStatus.UNPROCESSABLE_ENTITY
        OpinionRejection.NOT_FOUND -> HttpStatus.NOT_FOUND
        OpinionRejection.QUESTION_CHANGED, OpinionRejection.IN_PROGRESS -> HttpStatus.CONFLICT
        OpinionRejection.DAILY_LIMIT -> HttpStatus.TOO_MANY_REQUESTS
        OpinionRejection.BUSY, OpinionRejection.STORAGE_UNAVAILABLE, OpinionRejection.CONTENT_UNAVAILABLE, OpinionRejection.UNAVAILABLE ->
            HttpStatus.SERVICE_UNAVAILABLE
    }

    @PostMapping("/opinions")
    fun opinion(
        @RequestBody body: OpinionIn,
        request: HttpServletRequest, response: HttpServletResponse,
        @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
        @RequestHeader("X-Request-Id", required = false) incomingId: String?,
    ): Any {
        val receivedAt = Instant.now()   // Claude 넘김의 마감(170초)은 여기서부터 — 채팅과 같다
        val requestId = requestLog.acceptOrIssue(incomingId)
        val visitorAddress = VisitorAddress.fromHeaderValues(request.getHeaders(VisitorAddress.HEADER)?.toList().orEmpty())
        // 주인 판정은 Claude 로 넘길 때만(게으르게) — 그때는 다른 스레드라 요청의 쿠키를 지금 떠 두고 그것으로 판정한다(끝난 요청은 다시 쓰일 수 있다)
        val cookies = request.cookies?.map { it.clone() as Cookie }?.toTypedArray()
        val cookieSnapshot = object : HttpServletRequestWrapper(request) {
            override fun getCookies(): Array<Cookie>? = cookies
        }
        val owner by lazy { ownerJudge.judge(requestId, cookieSnapshot).owner }
        return when (val start = opinionService.start(requestId, visitorToken, body.attempt_id, receivedAt, visitorAddress) { owner }) {
            is OpinionStart.Rejected -> ResponseEntity.status(statusOf(start.reason)).contentType(MediaType.APPLICATION_JSON)
                .cacheControl(CacheControl.noStore()).body(Envelope.fail(start.reason.name.lowercase()))
            is OpinionStart.Stored -> events(requestId, response, onNotStarted = {}) { send ->
                send(ChatEvent.Token(start.opinion.text))
                send(ChatEvent.Done)
            }
            is OpinionStart.Generate -> events(requestId, response, onNotStarted = start::abandon) { send -> start.run(send) }
        }
    }

    /**
     * SSE 한 줄기 — [work] 는 가상 스레드에서 돈다. 보내기가 실패하면(브라우저가 떠남) 그 뒤로는 보내지 않을 뿐 [work] 는 끝까지 간다.
     * 스트림을 만들지 못하거나(예약이 던짐) 일을 띄우지 못하면 [onNotStarted] 로 쥔 것을 돌려준다
     */
    private fun events(requestId: String, response: HttpServletResponse, onNotStarted: () -> Unit, work: ((ChatEvent) -> Unit) -> Unit): SseEmitter {
        val clientGone = AtomicBoolean(false)
        try {
            val stream = EventStream(response, objectMapper, keepAliveScheduler) { clientGone.set(true) }
            fun send(event: ChatEvent) {
                if (clientGone.get()) return
                try {
                    stream.send(event)
                } catch (_: Exception) {
                    if (clientGone.compareAndSet(false, true)) requestLog.log(requestId, "quiz opinion client gone — receiving to the end")
                }
            }
            streamExecutor.execute {
                try {
                    work(::send)
                } catch (error: Exception) {
                    requestLog.log(requestId, "quiz opinion stream failed: ${error.javaClass.simpleName}", "error")
                    send(ChatEvent.Error("internal"))
                } finally {
                    runCatching { stream.emitter.complete() }
                }
            }
            return stream.emitter
        } catch (error: Exception) {
            onNotStarted()
            throw error
        }
    }
}
