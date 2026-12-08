package xyz.junproject.backend.study.api

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletResponse
import xyz.junproject.backend.study.StudyFixture
import xyz.junproject.backend.study.StudyFixture.ALPHA
import xyz.junproject.backend.study.StudyFixture.BRAVO
import xyz.junproject.backend.study.StudyFixture.TOPIC
import xyz.junproject.backend.study.StudyTestBed
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * 예측 · 대조 — 명세 "조각 3a 의 계약 — 고침 2"의 2 · 3 · 7 과 리뷰의 빈 곳(하루 상한의 한국 날짜 경계).
 * - 같은 id 의 처음 결과 = 지금의 주제 상태 · `already=false` · 같은 방문자가 같은 id 를 다른 주제 · 다른 절에 쓰면 409 `id_taken`.
 * - 공백 = 유니코드 White_Space(U+0085 포함 · U+FEFF 아님) · C0 제어 글자(탭 · 줄바꿈 U+000A · U+000D 밖)와 U+007F 는 422 ·
 *   대조 설명의 줄 바꿈 글자(U+000A ~ U+000D · U+0085 · U+2028 · U+2029) 422 · 홀로 선 서로게이트 422.
 * - `available=false` 의 로그는 WARN 한 줄.
 */
class StudyAmendmentApiTest {
    private var bed = StudyTestBed()

    @AfterEach
    fun close() = bed.close()

    private fun assertRejected(response: MockHttpServletResponse, status: Int, code: String, what: String) {
        assertEquals(status, response.status, "($what) ${bed.text(response)}")
        assertEquals(code, bed.errorCode(response), "($what)")
    }

    /** 예측의 글 그대로를 JSON 글에 넣는다 — [escapedText] 는 이미 JSON 문자열 안의 꼴(`\uD800` 같은 이스케이프를 그대로 보낸다) */
    private fun rawPredict(escapedText: String, cookie: Cookie): MockHttpServletResponse =
        bed.rawPost("/api/study/predictions", "{\"prediction_id\":\"${UUID.randomUUID()}\",\"topic\":\"$TOPIC\",\"section_id\":\"${bed.sectionIdAt(ALPHA.order)}\"," +
            "\"prediction\":\"$escapedText\"}", cookie)

    private fun rawContrast(escapedExplanation: String, cookie: Cookie): MockHttpServletResponse =
        bed.rawPost("/api/study/contrasts", "{\"contrast_id\":\"${UUID.randomUUID()}\",\"topic\":\"$TOPIC\",\"section_id\":\"${bed.sectionIdAt(ALPHA.order)}\"," +
            "\"verdict\":\"DIFFERENT\",\"explanation\":\"$escapedExplanation\"}", cookie)

    // ── 2. 같은 id ───────────────────────────────────────

    @Test
    fun `같은 예측 번호의 재전송은 지금의 주제 상태와 already 거짓이다`() {
        val cookie = bed.knownVisitor()
        val id = UUID.randomUUID()
        val first = bed.data(bed.predict(ALPHA.order, cookie, predictionId = id))
        bed.contrast(bed.idAt(first, ALPHA.order), cookie, verdict = "SAME", explanation = null)
        val replay = bed.data(bed.predict(ALPHA.order, cookie, predictionId = id))
        assertEquals(false, replay["already"], "같은 번호의 재전송인데 already 가 참이다")
        assertEquals(StudyFixture.CONTRASTED, bed.sectionAt(replay, ALPHA.order)["state"], "처음 응답을 되살렸다 — 지금 상태가 아니다")
        assertEquals(StudyFixture.PREDICT, bed.sectionAt(replay, BRAVO.order)["state"])
    }

    @Test
    fun `같은 방문자가 같은 예측 번호를 다른 주제나 다른 절에 쓰면 409 id_taken 이다`() {
        val cookie = bed.knownVisitor()
        val id = UUID.randomUUID()
        bed.predictAndContrast(ALPHA.order, cookie)
        val alpha = bed.predict(ALPHA.order, cookie, topic = StudyFixture.SECOND_TOPIC, predictionId = id)
        assertEquals(200, alpha.status, bed.text(alpha))
        assertRejected(bed.predict(ALPHA.order, cookie, predictionId = id), 409, "id_taken", "같은 번호를 다른 주제에")
        bed.contrast(bed.idAt(bed.data(alpha), ALPHA.order), cookie, verdict = "SAME", explanation = null, topic = StudyFixture.SECOND_TOPIC)
        assertRejected(bed.predict(BRAVO.order, cookie, topic = StudyFixture.SECOND_TOPIC, predictionId = id), 409, "id_taken", "같은 번호를 다른 절에")
        assertEquals(StudyFixture.PREDICT, bed.sectionAt(bed.data(bed.topic(StudyFixture.SECOND_TOPIC, cookie)), BRAVO.order)["state"], "다른 절에 저장됐다")
    }

    @Test
    fun `같은 방문자가 같은 대조 번호를 다른 주제나 다른 절에 쓰면 409 id_taken 이다`() {
        val cookie = bed.knownVisitor()
        val id = UUID.randomUUID()
        val alphaId = bed.idAt(bed.data(bed.predict(ALPHA.order, cookie)), ALPHA.order)
        assertEquals(200, bed.contrast(alphaId, cookie, verdict = "SAME", explanation = null, contrastId = id).status)
        val bravoId = bed.idAt(bed.data(bed.predict(BRAVO.order, cookie)), BRAVO.order)
        assertRejected(bed.contrast(bravoId, cookie, verdict = "SAME", explanation = null, contrastId = id), 409, "id_taken", "같은 번호를 다른 절에")
        val secondAlpha = bed.idAt(bed.data(bed.predict(ALPHA.order, cookie, topic = StudyFixture.SECOND_TOPIC)), ALPHA.order)
        assertRejected(bed.contrast(secondAlpha, cookie, verdict = "SAME", explanation = null, topic = StudyFixture.SECOND_TOPIC, contrastId = id),
            409, "id_taken", "같은 번호를 다른 주제에")
        assertEquals(StudyFixture.CONTRAST, bed.sectionAt(bed.data(bed.topic(TOPIC, cookie)), BRAVO.order)["state"], "다른 절에 저장됐다")
    }

    // ── 3. 공백 · 제어 글자 ──────────────────────────────

    @Test
    fun `예측의 공백은 유니코드 White_Space 이고 U+FEFF 는 공백이 아니다`() {
        val nine = "가".repeat(9)
        assertRejected(bed.predict(ALPHA.order, bed.knownVisitor(), prediction = "$nine\u0085"), 422, "invalid_request", "9자 + U+0085")
        assertRejected(bed.predict(ALPHA.order, bed.knownVisitor(), prediction = "$nine    "), 422, "invalid_request", "9자 + 줄 · 문단 구분")
        val feff = bed.predict(ALPHA.order, bed.knownVisitor(), prediction = "$nine﻿")
        assertEquals(200, feff.status, "U+FEFF 를 공백으로 셌다: ${bed.text(feff)}")
    }

    @Test
    fun `예측에 C0 제어 글자나 U+007F 나 홀로 선 서로게이트가 있으면 422 이고 탭과 줄바꿈은 받는다`() {
        val valid = "가나다라마바사아자차"
        listOf("\u0001", "\u001C", "\u007F", "\u000B", "\u000C").forEach { control ->
            assertRejected(bed.predict(ALPHA.order, bed.knownVisitor(), prediction = "$valid$control 끝"), 422, "invalid_request",
                "제어 글자 U+%04X".format(control[0].code))
        }
        assertRejected(rawPredict("$valid\\uD800 끝", bed.knownVisitor()), 422, "invalid_request", "홀로 선 앞쪽 서로게이트")
        assertRejected(rawPredict("$valid\\uDC00", bed.knownVisitor()), 422, "invalid_request", "홀로 선 뒤쪽 서로게이트")
        val accepted = bed.predict(ALPHA.order, bed.knownVisitor(), prediction = "가나다\t라마바\n사아자\r\n차카")
        assertEquals(200, accepted.status, "탭 · 줄바꿈을 거절했다: ${bed.text(accepted)}")
        assertEquals(200, rawPredict("$valid \\uD83D\\uDE00", bed.knownVisitor()).status, "짝을 이룬 서로게이트를 거절했다")
    }

    @Test
    fun `대조 설명에 줄을 바꾸는 글자나 제어 글자나 홀로 선 서로게이트가 있으면 422 이다`() {
        listOf("\u000B", "\u000C", "\u0085", " ", " ", "\r", "\u0001", "\u007F").forEach { character ->
            val cookie = bed.knownVisitor()
            val alphaId = bed.idAt(bed.data(bed.predict(ALPHA.order, cookie)), ALPHA.order)
            assertRejected(bed.contrast(alphaId, cookie, verdict = "DIFFERENT", explanation = "앞${character}뒤"), 422, "invalid_request",
                "설명에 U+%04X".format(character[0].code))
        }
        val cookie = bed.knownVisitor()
        bed.predict(ALPHA.order, cookie)
        assertRejected(rawContrast("앞\\uD800뒤", cookie), 422, "invalid_request", "설명에 홀로 선 서로게이트")
        assertEquals(200, bed.contrast(bed.sectionIdAt(ALPHA.order), cookie, verdict = "DIFFERENT", explanation = "탭은\t한 줄 안이다").status,
            "한 줄 안의 탭을 거절했다")
    }

    // ── 7. available=false 의 로그 ───────────────────────

    @Test
    fun `학습 콘텐츠가 없거나 꼴이 어긋난 주제의 상태는 WARN 한 줄을 남긴다`() {
        listOf(StudyFixture.PLAIN_TOPIC to "no_content", StudyFixture.MALFORMED_TOPIC to "malformed").forEach { (topic, reason) ->
            val before = bed.logs.lines.count { it.startsWith("WARN") }
            assertEquals(reason, bed.data(bed.topic(topic))["unavailable_reason"])
            val warnings = bed.logs.lines.filter { it.startsWith("WARN") }.drop(before)
            assertEquals(1, warnings.size, "($topic) WARN 이 한 줄이 아니다: $warnings")
        }
    }

    // ── 리뷰의 빈 곳: 하루 상한의 한국 날짜 경계 ─────────

    @Test
    fun `하루 상한은 한국 날짜로 센다 - 한국 00시 30분에 300 을 채우면 같은 한국 날짜에는 429 이고 다음 한국 날짜에 받는다`() {
        bed.close()
        bed = StudyTestBed(start = Instant.parse("2026-12-07T15:30:00Z"))      // 한국 12-08 00:30 · UTC 로는 12-07
        bed.commit("3c3c3c3c3c3c3c3c3c3c3c3c3c3c3c3c3c3c3c3c", StudyFixture.manySectionFiles(StudyFixture.MANY_TOPIC, 301))
        val cookie = bed.knownVisitor()
        (1..300).forEach { order -> bed.predictAndContrast(order, cookie, StudyFixture.MANY_TOPIC) }
        bed.clock.instant = Instant.parse("2026-12-08T10:00:00Z")              // 한국 12-08 19:00 · UTC 로는 날짜가 바뀌었다
        assertRejected(bed.predict(301, cookie, topic = StudyFixture.MANY_TOPIC), 429, "daily_limit", "같은 한국 날짜의 301 번째")
        bed.clock.advance(Duration.ofHours(5))                                // 한국 12-09 00:00
        assertEquals(200, bed.predict(301, cookie, topic = StudyFixture.MANY_TOPIC).status, "다음 한국 날짜에 받지 않는다")
    }
}
