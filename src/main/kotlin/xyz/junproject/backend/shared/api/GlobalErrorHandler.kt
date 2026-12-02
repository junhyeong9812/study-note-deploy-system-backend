package xyz.junproject.backend.shared.api

import xyz.junproject.backend.shared.infra.RequestLog

import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.web.bind.MissingRequestHeaderException
import org.springframework.web.bind.MissingServletRequestParameterException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.HttpRequestMethodNotSupportedException
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException
import org.springframework.web.servlet.NoHandlerFoundException
import org.springframework.web.servlet.resource.NoResourceFoundException

/** 어떤 예외도 봉투 밖으로 새지 않는다 — Spring 기본 오류 JSON 차단 (B6, 규약: llm과 동일). */
@RestControllerAdvice
class GlobalErrorHandler(private val requestLog: RequestLog) {

    @ExceptionHandler(
        MissingServletRequestParameterException::class, MissingRequestHeaderException::class,
        MethodArgumentTypeMismatchException::class, HttpMessageNotReadableException::class,
    )
    fun missingInput(error: Exception): ResponseEntity<Map<String, Any?>> =
        ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY)
            .body(Envelope.fail("invalid_request", detail = error.message?.take(200)))

    /**
     * 실습 경로(`/api/practice/…`) 아래의 지원하지 않는 메서드 · 없는 길은 405 · 404 와 `Cache-Control: no-store`(명세 ⑭ §21 — 그 아래의 모든 응답이 no-store).
     * 그 밖의 길은 지금처럼 [unhandled] 로 간다(다른 길의 동작은 바꾸지 않는다)
     */
    @ExceptionHandler(HttpRequestMethodNotSupportedException::class, NoResourceFoundException::class, NoHandlerFoundException::class)
    fun noRoute(error: Exception, request: HttpServletRequest): ResponseEntity<Map<String, Any?>> {
        if (!isPracticePath(request.requestURI)) return unhandled(error, request)
        val methodNotAllowed = error is HttpRequestMethodNotSupportedException
        return ResponseEntity.status(if (methodNotAllowed) HttpStatus.METHOD_NOT_ALLOWED else HttpStatus.NOT_FOUND)
            .cacheControl(CacheControl.noStore())
            .body(Envelope.fail(if (methodNotAllowed) "method_not_allowed" else "not_found"))
    }

    /**
     * 로그의 ID 는 그 요청의 추적 ID — ① 그 요청에서 정한 값(acceptOrIssue) ② 없으면 꼴이 맞는 들어온 머리글 ③ 아니면 새로 만든다
     */
    @ExceptionHandler(Exception::class)
    fun unhandled(error: Exception, request: HttpServletRequest): ResponseEntity<Map<String, Any?>> {
        val requestId = request.getAttribute(RequestLog.REQUEST_ID_ATTRIBUTE) as? String
            ?: request.getHeader(RequestLog.REQUEST_ID_HEADER)?.takeIf { RequestLog.isRequestId(it) }
            ?: requestLog.newRequestId()
        requestLog.log(requestId, "unhandled: ${error.javaClass.simpleName} ${error.message?.take(200)}", "error")
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
            .body(Envelope.fail("internal", detail = error.javaClass.simpleName))
    }

    private companion object {
        const val PRACTICE_ROOT = "/api/practice"

        /** 실습 경로의 아래인가 — 겹친 빗금을 하나로 줄인 경로로 본다(`/api//practice/…` 도 · 뿌리 `/api/practice` 도) */
        fun isPracticePath(requestUri: String): Boolean {
            val normalized = requestUri.replace(Regex("/{2,}"), "/")
            return normalized == PRACTICE_ROOT || normalized.startsWith("$PRACTICE_ROOT/")
        }
    }
}
