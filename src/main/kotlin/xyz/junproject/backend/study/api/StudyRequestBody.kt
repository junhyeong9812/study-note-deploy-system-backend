package xyz.junproject.backend.study.api

import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.http.InvalidMediaTypeException
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import xyz.junproject.backend.shared.api.Envelope
import xyz.junproject.backend.shared.infra.RequestLog

/**
 * 단계 학습(`/api/study/…`)과 오늘의 복습(`/api/review/…`)의 POST 몸 — 날것으로 받아 푼다: `Content-Type` 이 JSON 이 아니면 415 ·
 * [MAX_BODY_BYTES] 를 넘으면 413 · JSON 이 깨졌거나 객체가 아니면 null(서비스가 422 invalid_request 로 거절한다)
 */
internal object StudyRequestBody {
    /** 몸의 상한 — 예측 4,000 코드 포인트를 모두 `\uXXXX` 짝(12바이트)으로 적어도 드는 크기(48,000)에 칸의 자리를 더한 것 */
    const val MAX_BODY_BYTES = 64 * 1024
    /** 같은 칸 두 번 · 값 뒤의 글자는 틀린 JSON */
    private val bodyJson: JsonMapper = JsonMapper.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .build()

    fun fail(status: HttpStatus, code: String): ResponseEntity<Map<String, Any?>> = ResponseEntity.status(status).body(Envelope.fail(code))

    /** 몸을 JSON 객체로 — 415 · 413 이면 그 응답(왼쪽), 깨졌거나 객체가 아니면 null(오른쪽). 로그의 갈래는 `study <action>` */
    fun read(requestLog: RequestLog, requestId: String, request: HttpServletRequest, action: String): Pair<ResponseEntity<Map<String, Any?>>?, JsonNode?> {
        val contentType = try {
            request.contentType?.let(MediaType::parseMediaType)
        } catch (_: InvalidMediaTypeException) {
            null
        }
        if (contentType == null || !contentType.equalsTypeAndSubtype(MediaType.APPLICATION_JSON)) {
            requestLog.log(requestId, "study $action rejected(unsupported_media_type)", "warning")
            return fail(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "unsupported_media_type") to null
        }
        if (request.contentLengthLong > MAX_BODY_BYTES) {
            requestLog.log(requestId, "study $action rejected(body_too_large) length=${request.contentLengthLong}", "warning")
            return fail(HttpStatus.CONTENT_TOO_LARGE, "body_too_large") to null
        }
        val raw = request.inputStream.readNBytes(MAX_BODY_BYTES + 1)
        if (raw.size > MAX_BODY_BYTES) {
            requestLog.log(requestId, "study $action rejected(body_too_large) chunked", "warning")
            return fail(HttpStatus.CONTENT_TOO_LARGE, "body_too_large") to null
        }
        val body = try {
            bodyJson.readTree(raw)
        } catch (_: JacksonException) {
            null
        }
        return null to body?.takeIf { it.isObject }
    }
}

/** 글자 칸 — 없거나 글자가 아니면 null(꼴이 틀린 값은 없는 것으로 넘겨 서비스가 거절한다) */
internal fun JsonNode?.text(field: String): String? = this?.get(field)?.takeIf { it.isString }?.stringValue()

/** 배열 칸 — 모든 값이 [accept] 를 지나면 그 목록, 배열이 아니거나 한 값이라도 꼴이 틀리면 null */
internal fun <T> JsonNode?.arrayOf(field: String, accept: (JsonNode) -> T?): List<T>? {
    val node = this?.get(field)?.takeIf { it.isArray } ?: return null
    val values = ArrayList<T>(node.size())
    for (index in 0 until node.size()) values += accept(node.get(index)) ?: return null
    return values
}
