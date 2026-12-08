package xyz.junproject.backend.chat.api

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import tools.jackson.databind.ObjectMapper
import xyz.junproject.backend.chat.domain.VisitorAddress
import xyz.junproject.backend.chat.usecase.ChatEvent
import xyz.junproject.backend.chat.usecase.ChatService
import xyz.junproject.backend.chat.usecase.EscalateRefusal
import xyz.junproject.backend.chat.usecase.EscalateResult
import xyz.junproject.backend.chat.usecase.LlmUnreachable
import xyz.junproject.backend.content.domain.PathGuard
import xyz.junproject.backend.progress.api.VisitorCookie
import xyz.junproject.backend.study.usecase.StudyService
import xyz.junproject.backend.shared.api.Envelope
import xyz.junproject.backend.shared.infra.RequestLog
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * [companion_doc_path]: 함께 보는 글(선택) — 프롬프트에 주 글 다음으로 싣는다. 기록의 키에는 들지 않는다.
 * [section_id]: 지금 보는 절(선택 — `GET /api/doc/sections` 의 `id`). 기록의 키에는 들지 않는다
 * [study_topic]: 단계 학습의 채팅(선택 — 단계 학습 S3a) — 있으면 `doc_path` 는 그 주제의 `2-summary.md` · 함께 보는 글 없음 · SSE 여야 한다(아니면 422)
 */
data class ChatIn(val doc_path: String? = null, val question: String? = null, val companion_doc_path: String? = null,
                  val section_id: String? = null, val study_topic: String? = null)

/** 채팅 API — 세션 쿠키(id만, HttpOnly) 발급/검증은 여기(중앙 발급 규약). 스트림은 MVC 비동기. */
@RestController
@RequestMapping("/api/chat")
class ChatController @org.springframework.beans.factory.annotation.Autowired constructor(
    private val chatService: ChatService, private val requestLog: RequestLog,
    private val objectMapper: ObjectMapper,
    /** Claude 로 가는 경로(`/escalate` · SSE 의 자동 넘김)의 주인 판정 */
    private val ownerJudge: xyz.junproject.backend.owner.usecase.OwnerJudge,
) {
    /** 주인 판정 없이 만든 것 — 열쇠가 없는 판정(누구도 주인이 아니다)을 쓴다 */
    constructor(chatService: ChatService, requestLog: RequestLog, objectMapper: ObjectMapper) :
        this(chatService, requestLog, objectMapper, xyz.junproject.backend.owner.usecase.OwnerJudge(null, java.time.Clock.systemUTC(), requestLog))

    // 가상 스레드 — 대기열에 선 연결(최대 2+8)을 플랫폼 스레드 없이 붙잡는다. 동시 수 상한은 llm 대기열이 소유
    private val streamExecutor = Executors.newVirtualThreadPerTaskExecutor()
    private val keepAliveScheduler = EventStream.keepAliveScheduler("chat-sse-keep-alive")

    private companion object {
        val UTF8_TEXT = EventStream.UTF8_TEXT
        /** 학습 채팅이 받는 글 — 그 주제의 정리 글 */
        const val STUDY_SUMMARY_FILE = "2-summary.md"
    }

    /** `study_visitor` 쿠키의 값 — 진행을 아는 채팅의 조각에만 쓴다(채팅은 방문자를 만들지 않는다 · 쿠키를 놓지 않는다) */
    private fun visitorTokenOf(request: HttpServletRequest): String? =
        request.cookies?.firstOrNull { it.name == VisitorCookie.NAME }?.value

    private fun sessionOf(request: HttpServletRequest, response: HttpServletResponse): String {
        val existing = request.cookies?.firstOrNull { it.name == ChatSessionCookie.NAME }?.value
        if (existing != null && ChatService.isSessionId(existing)) return existing
        val issued = UUID.randomUUID().toString()
        // Servlet Cookie 로는 SameSite 를 붙일 수 없어 Set-Cookie 헤더로 낸다(명세 2.1 — Secure · SameSite=Lax 를 더함)
        response.addHeader(HttpHeaders.SET_COOKIE, ChatSessionCookie.issue(issued).toString())
        return issued
    }

    /** 글 경로의 검증 — 안전한 md 경로 · 숨김 아님(`doc_path` · `companion_doc_path` 공통) */
    private fun isChatDocumentPath(path: String) = PathGuard.isSafeMarkdownPath(path) && !PathGuard.isHidden(path)

    /** 함께 보는 글 — 없음 · null · 빈 글자 · `doc_path` 와 같은 값은 없는 것(null)으로 친다 */
    private fun companionOf(body: ChatIn, docPath: String): String? =
        body.companion_doc_path?.takeIf { it.isNotEmpty() && it != docPath }

    /** 지금 보는 절 — 없음 · null · 꼴이 틀린 값(빈 글자 · 너무 긴 값 · 제어 글자 등)은 없는 것(null)으로 친다(거절하지 않는다 · 로그도 남기지 않는다) */
    private fun sectionOf(body: ChatIn): String? = body.section_id?.takeIf { ChatService.isSectionId(it) }

    /**
     * 학습 채팅의 요청 꼴 — `study_topic` 이 없으면 참(위키 채팅). 있으면 주제 경로의 꼴(퀴즈의 주제) · `doc_path` 가 그 주제의 정리 글 · 함께 보는 글이 없을 때만 참
     */
    private fun isStudyRequestValid(body: ChatIn, docPath: String): Boolean {
        val studyTopic = body.study_topic ?: return true
        return StudyService.isTopicPath(studyTopic) && docPath == "$studyTopic/$STUDY_SUMMARY_FILE" && body.companion_doc_path.isNullOrEmpty()
    }

    /** 클라이언트가 떠나 전송이 실패함 — 오류가 아니라 스트림을 접는 신호 */
    private class ClientGone(cause: Throwable) : RuntimeException(cause)

    @PostMapping
    fun chat(@RequestBody body: ChatIn,
             request: HttpServletRequest, response: HttpServletResponse,
             @RequestHeader("X-Request-Id", required = false) incomingId: String?,
             @RequestHeader("Accept", required = false) accept: String?): Any {
        val receivedAt = java.time.Instant.now()   // 자동 넘김의 마감(170초)은 여기서부터
        val requestId = requestLog.acceptOrIssue(incomingId)
        val docPath = body.doc_path ?: ""
        val question = body.question?.trim() ?: ""
        val companionDocPath = companionOf(body, docPath)
        if (!isChatDocumentPath(docPath) || (companionDocPath != null && !isChatDocumentPath(companionDocPath)) ||
            question.isEmpty() || question.length > 2000) {
            return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Envelope.fail("invalid_request", detail = "doc_path(.md)·companion_doc_path(.md · 선택)·question(1~2000자)"))
        }
        val streaming = accept?.contains(MediaType.TEXT_EVENT_STREAM_VALUE) == true
        // 학습 채팅은 SSE 만 — 글자 흐름의 옛 길은 열린 절의 규칙을 모른다
        if (!isStudyRequestValid(body, docPath) || (body.study_topic != null && !streaming)) {
            return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Envelope.fail("invalid_request", detail = "study_topic: doc_path 는 그 주제의 2-summary.md · companion_doc_path 없음 · SSE"))
        }
        val sessionId = sessionOf(request, response)
        return if (streaming) {
            // 주인은 스트림을 시작하기 전에 요청의 쿠키로 판정해 참/거짓만 넘긴다(서비스는 요청을 모른다)
            val owner = ownerJudge.judge(requestId, request).owner
            chatEvents(requestId, sessionId, docPath, companionDocPath, question, response, owner, receivedAt, visitorAddressOf(request),
                visitorTokenOf(request), sectionOf(body), body.study_topic)
        } else chatPlainText(requestId, sessionId, docPath, companionDocPath, question, visitorTokenOf(request))   // 옛 계약의 글자 흐름은 넘기지 않는다
    }

    /**
     * 방문자 주소 — 머리글 `X-Visitor-Address`(front 의 채팅 중계만 싣는다)가 꼭 하나일 때 그 값의 정규화, 아니면 null.
     * 방문자 한도의 계수에만 쓰인다 — 주인 판정에 닿지 않는다(명세 불변식 9)
     */
    private fun visitorAddressOf(request: HttpServletRequest): String? {
        return VisitorAddress.fromHeaderValues(request.getHeaders(VisitorAddress.HEADER)?.toList().orEmpty())
    }

    /** SSE — 대기(queued)·시작·토큰·오류·완료를 이벤트로. 오류도 이벤트다(본문에 글자를 섞지 않는다). */
    private fun chatEvents(requestId: String, sessionId: String, docPath: String, companionDocPath: String?, question: String,
                           response: HttpServletResponse, owner: Boolean, receivedAt: java.time.Instant,
                           visitorAddress: String?, visitorToken: String?, sectionId: String?, studyTopic: String?): SseEmitter {
        // 브라우저가 떠난 걸 알게 되면 스트림 작업을 깨운다 — llm 읽기가 끊기며 대기 자리·생성 슬롯이 반납된다.
        // (토큰이 안 오는 구간에는 전송 실패로 알 기회가 keep-alive뿐이다)
        val streamWorker = AtomicReference<Thread>()
        val clientGone = AtomicBoolean(false)
        fun stopStreamWorker() {
            clientGone.set(true)                 // 작업이 아직 시작 전이어도 시작하자마자 알 수 있게 남긴다
            streamWorker.get()?.interrupt()
        }
        val stream = EventStream(response, objectMapper, keepAliveScheduler, ::stopStreamWorker)
        val emitter = stream.emitter
        fun send(event: ChatEvent) {
            try {
                stream.send(event)
            } catch (error: Exception) {
                throw ClientGone(error)
            }
        }
        streamExecutor.execute {
            streamWorker.set(Thread.currentThread())
            if (clientGone.get()) Thread.currentThread().interrupt()   // 등록 전에 온 이탈 신호를 놓치지 않는다
            try {
                if (studyTopic == null) {
                    chatService.chat(requestId, sessionId, docPath, question, owner, receivedAt, visitorAddress, companionDocPath, visitorToken, sectionId, ::send)
                } else {
                    chatService.studyChat(requestId, sessionId, docPath, question, studyTopic, owner, receivedAt, visitorAddress, visitorToken, sectionId, ::send)
                }
                emitter.complete()
            } catch (gone: ClientGone) {
                // 던져진 예외가 llm 스트림을 닫는다 → llm이 대기 자리·생성 슬롯을 반납
                requestLog.log(requestId, "chat client gone")
                emitter.completeWithError(gone)
            } catch (gone: InterruptedException) {
                // Claude 를 기다리다 브라우저가 떠났다 — 호출은 끊었고 이력은 쓰지 않았다
                requestLog.log(requestId, "chat client gone while waiting for claude")
                emitter.completeWithError(gone)
            } catch (error: Exception) {
                val code = if (error is LlmUnreachable) "llm_unreachable" else "internal"
                // 예외의 글은 남기지 않는다 — 질문 · 답 · 문서가 섞일 수 있다(종류만)
                requestLog.log(requestId, "chat failed($code): ${error.javaClass.simpleName}", "error")
                runCatching { send(ChatEvent.Error(code)) }
                emitter.complete()                // complete 누락 = 연결·스레드 누수 (비교 문서 §4)
            } finally {
                streamWorker.set(null)            // 끝난 뒤 늦게 온 신호가 다른 작업을 깨우지 않게
                Thread.interrupted()
            }
        }
        return emitter
    }

    /** 구 계약(text/plain 청크) — SSE를 요청하지 않는 구 front용. 토큰만 흘리고 오류는 기존 문구. */
    private fun chatPlainText(requestId: String, sessionId: String, docPath: String, companionDocPath: String?,
                              question: String, visitorToken: String?): ResponseBodyEmitter {
        val emitter = ResponseBodyEmitter(180_000L)
        val failureText = "\n[오류] 응답 생성에 실패했습니다. 잠시 후 다시 시도해주세요."
        streamExecutor.execute {
            try {
                chatService.chat(requestId, sessionId, docPath, question, companionDocPath = companionDocPath, visitorToken = visitorToken) { event ->
                    when (event) {
                        is ChatEvent.Token -> emitter.send(event.text, UTF8_TEXT)
                        is ChatEvent.Error -> emitter.send(failureText, UTF8_TEXT)
                        else -> Unit
                    }
                }
                emitter.complete()
            } catch (error: Exception) {
                requestLog.log(requestId, "chat failed: ${error.javaClass.simpleName}", "error")
                runCatching { emitter.send(failureText, UTF8_TEXT) }
                emitter.completeWithError(error)
            }
        }
        return emitter
    }

    /** 대화 기록 — `doc_path`(위키 채팅) 또는 `study_topic`(학습 채팅 — 지금 판의 학습 키만 · 위키의 기록을 보여 주지 않는다). 둘 다 오면 `study_topic` */
    @GetMapping("/history")
    fun history(@RequestParam(required = false) doc_path: String?,
                @RequestParam(required = false) study_topic: String?,
                request: HttpServletRequest, response: HttpServletResponse,
                @RequestHeader("X-Request-Id", required = false) incomingId: String?):
            ResponseEntity<Map<String, Any?>> {
        val invalid = ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(Envelope.fail("invalid_request"))
        val messages = when {
            study_topic != null -> {
                if (!StudyService.isTopicPath(study_topic)) return invalid
                chatService.studyHistory(requestLog.acceptOrIssue(incomingId), sessionOf(request, response), study_topic, visitorTokenOf(request))
            }
            doc_path != null && PathGuard.isSafeMarkdownPath(doc_path) && !PathGuard.isHidden(doc_path) ->
                chatService.history(sessionOf(request, response), doc_path)
            else -> return invalid
        }
        val items = messages
            .map { message -> buildMap { put("role", message.role); put("content", message.content); message.source?.let { put("source", it) } } }
        return ResponseEntity.ok(Envelope.ok(mapOf("messages" to items)))
    }

    @PostMapping("/escalate")
    fun escalate(@RequestBody body: ChatIn,
                 request: HttpServletRequest, response: HttpServletResponse,
                 @RequestHeader("X-Request-Id", required = false) incomingId: String?):
            ResponseEntity<Map<String, Any?>> {
        val requestId = requestLog.acceptOrIssue(incomingId)
        // 주인의 판정이 먼저 — 주인이 아니면 몸의 검증 결과도 보이지 않고, 세션 쿠키도 심지 않으며, Claude 쪽에 닿지 않는다
        if (!ownerJudge.judge(requestId, request).owner) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Envelope.fail("owner_only"))
        }
        val docPath = body.doc_path ?: ""
        val question = body.question?.trim() ?: ""
        val companionDocPath = companionOf(body, docPath)
        if (!isChatDocumentPath(docPath) || (companionDocPath != null && !isChatDocumentPath(companionDocPath)) ||
            question.isEmpty() || question.length > 2000 || !isStudyRequestValid(body, docPath)) {
            return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY)
                .body(Envelope.fail("invalid_request"))
        }
        val sessionId = sessionOf(request, response)
        val result = try {
            chatService.escalateAnswer(requestId, sessionId, docPath, question, companionDocPath, visitorTokenOf(request), sectionOf(body), body.study_topic)
        } catch (error: IllegalStateException) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(Envelope.fail("escalate_unavailable", detail = "Claude 연결 설정 없음"))
        } catch (error: Exception) {
            requestLog.log(requestId, "escalate failed: ${error.javaClass.simpleName}", "error")
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Envelope.fail("escalate_failed"))
        }
        // 실행 자리의 코드는 응답에 싣지 않는다(로그에만)
        return when (result) {
            is EscalateResult.Answered -> ResponseEntity.ok(Envelope.ok(mapOf("answer" to result.text, "truncated" to result.truncated)))
            is EscalateResult.Refused -> when (result.reason) {
                EscalateRefusal.BUSY -> ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(Envelope.fail("claude_busy"))
                EscalateRefusal.LIMIT_REACHED -> ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(Envelope.fail("claude_limit"))
                EscalateRefusal.DISABLED -> ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(Envelope.fail("claude_disabled"))
                EscalateRefusal.TIMEOUT -> ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT).body(Envelope.fail("claude_timeout"))
                EscalateRefusal.UNAVAILABLE, EscalateRefusal.REJECTED ->
                    ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Envelope.fail("escalate_failed"))
            }
        }
    }
}
