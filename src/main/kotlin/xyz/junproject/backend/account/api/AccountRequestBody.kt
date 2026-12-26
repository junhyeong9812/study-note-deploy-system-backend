package xyz.junproject.backend.account.api

import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.InvalidMediaTypeException
import org.springframework.http.MediaType
import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** 계정 API 의 작은 JSON 몸 — 날것으로 받아 푼다(스프링의 변환에 맡기면 틀린 몸이 이 API 의 400 이 아니라 422 로 끝난다) */
internal object AccountRequestBody {
    private const val MAX_BYTES = 4 * 1024
    /** 같은 칸 두 번 · 값 뒤의 글자는 틀린 JSON */
    private val json: JsonMapper = JsonMapper.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .build()

    fun isJson(request: HttpServletRequest): Boolean = try {
        request.contentType?.let(MediaType::parseMediaType)?.equalsTypeAndSubtype(MediaType.APPLICATION_JSON) ?: false
    } catch (_: InvalidMediaTypeException) {
        false
    }

    /** 몸의 JSON 객체 — 너무 크거나 깨졌거나 객체가 아니면 null */
    fun read(request: HttpServletRequest): JsonNode? {
        val raw = request.inputStream.readNBytes(MAX_BYTES + 1)
        if (raw.size > MAX_BYTES) return null
        return try { json.readTree(raw)?.takeIf { it.isObject } } catch (_: JacksonException) { null }
    }

    /** 글자 칸 — 없거나 글자가 아니면 null */
    fun text(body: JsonNode?, field: String): String? = body?.get(field)?.takeIf { it.isString }?.stringValue()
}
