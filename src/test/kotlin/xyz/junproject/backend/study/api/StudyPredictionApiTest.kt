package xyz.junproject.backend.study.api

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import xyz.junproject.backend.quiz.domain.QuizSplitResult
import xyz.junproject.backend.quiz.domain.QuizSplitter
import xyz.junproject.backend.study.StudyFixture
import xyz.junproject.backend.study.StudyFixture.ALPHA
import xyz.junproject.backend.study.StudyFixture.BRAVO
import xyz.junproject.backend.study.StudyFixture.CHARLIE
import xyz.junproject.backend.study.StudyFixture.CONTRAST
import xyz.junproject.backend.study.StudyFixture.CONTRASTED
import xyz.junproject.backend.study.StudyFixture.INTRO
import xyz.junproject.backend.study.StudyFixture.PARTS
import xyz.junproject.backend.study.StudyFixture.PREDICT
import xyz.junproject.backend.study.StudyFixture.PREDICTION
import xyz.junproject.backend.study.StudyFixture.PROBLEM
import xyz.junproject.backend.study.StudyFixture.TOPIC
import xyz.junproject.backend.study.StudyTestBed
import java.time.Duration
import java.util.UUID

/**
 * 예측 `POST /api/study/predictions` · 대조 `POST /api/study/contrasts` — 명세 "조각 3a 의 계약" backend 1 · 4 · 5 · 7 · 8 과 "고침 1"
 * (멱등과 겹침 · 묶음 · 코드 · 입력 · 로그). 예측의 본문 `{prediction_id, topic, section_id, prediction}`(PREDICT 절에는 id 가 실린다 —
 * 고침 1 의 덧붙임) · 대조의 본문 `{contrast_id, topic, section_id, verdict, explanation}`.
 * 응답은 갱신된 주제 상태(+ `already`). 실제 컨트롤러 · 서비스 위에 가짜 저장소 · 가짜 글 저장소([StudyTestBed]).
 */
class StudyPredictionApiTest {
    private var bed = StudyTestBed()

    @AfterEach
    fun close() = bed.close()

    private fun predictionOf(data: Map<String, Any?>, order: Int): Any? {
        @Suppress("UNCHECKED_CAST")
        return (bed.sectionAt(data, order)["prediction"] as Map<String, Any?>?)?.get("text")
    }

    private fun assertRejected(response: MockHttpServletResponse, status: Int, code: String, what: String) {
        assertEquals(status, response.status, "($what) ${bed.text(response)}")
        assertEquals(code, bed.errorCode(response), "($what) 오류 코드")
        assertNull(bed.visitorCookieOf(response), "($what) 거절인데 쿠키를 놓았다")
    }

    /** ALPHA 를 예측해 CONTRAST 로 둔 방문자와 ALPHA 의 id */
    private fun visitorAtContrast(): Pair<Cookie, String> {
        val cookie = bed.knownVisitor()
        return cookie to bed.idAt(bed.data(bed.predict(ALPHA.order, cookie)), ALPHA.order)
    }

    // ── 차례 ──────────────────────────────────────────────

    @Test
    fun `지금이 아닌 절의 예측은 409 not_current 이고 기록되지 않으며 오류에 닫힌 절의 글이 없다`() {
        val cookie = bed.knownVisitor()
        listOf(BRAVO.order, CHARLIE.order, 99, -1 /* 어느 절의 id 도 아님 */).forEach { order ->
            val response = bed.predict(order, cookie)
            assertRejected(response, 409, "not_current", "차례 $order")
            bed.assertClosedHidden(bed.text(response), (2..7).toList(), (3..7).toList(), "(차례 $order 의 409)")
        }
        assertEquals(PREDICT, bed.sectionAt(bed.data(bed.topic(TOPIC, cookie)), ALPHA.order)["state"], "거절된 예측이 상태를 바꿨다")
        assertEquals(200, bed.predict(ALPHA.order, cookie).status, "거절 뒤의 지금 절 예측")
    }

    @Test
    fun `읽기만 절의 예측은 열렸든 잠겼든 409 not_current 이다`() {
        val cookie = bed.knownVisitor()
        listOf(INTRO.order, PROBLEM.order, StudyFixture.ALPHA_SUB.order, StudyFixture.RELATED.order).forEach { order ->
            assertRejected(bed.predict(order, cookie), 409, "not_current", "읽기만 차례 $order")
        }
    }

    @Test
    fun `CONTRAST 가 아닌 절의 대조는 409 not_current 이다`() {
        val cookie = bed.knownVisitor()
        val sections = StudyFixture.sectionsOf()
        // 예측 전(PREDICT) · 잠긴 네 단계 절 · 읽기만 절 — id 는 공개된 정리 글을 나눠 알 수 있다
        listOf(ALPHA, BRAVO, INTRO, PROBLEM).forEach { part ->
            val response = bed.contrast(sections[part.order].id, cookie)
            assertRejected(response, 409, "not_current", "${part.name} 의 대조")
            bed.assertClosedHidden(bed.text(response), (2..7).toList(), (3..7).toList(), "(${part.name} 대조의 409)")
        }
        bed.predictAndContrast(ALPHA.order, cookie)
        // 이미 대조한 절의 다른 번호 → already(아래 테스트) · 대조한 절 뒤의 잠긴 절은 여전히 409
        assertRejected(bed.contrast(sections[CHARLIE.order].id, cookie), 409, "not_current", "잠긴 CHARLIE 의 대조")
    }

    @Test
    fun `쿠키 없이 첫 예측을 내면 방문자가 생기고 그 쿠키로 이어 간다`() {
        val response = bed.predict(ALPHA.order)
        assertEquals(200, response.status, bed.text(response))
        val cookie = bed.visitorCookieOf(response)
        assertNotNull(cookie, "새 방문자의 쿠키를 놓지 않았다")
        assertEquals(1, bed.fake.visitorsByHash.size, "방문자가 하나가 아니다")
        assertEquals(CONTRAST, bed.sectionAt(bed.data(bed.topic(TOPIC, cookie!!)), ALPHA.order)["state"])
    }

    @Test
    fun `쿠키 없이 지금이 아닌 절을 예측하거나 대조하면 방문자를 만들지 않는다`() {
        assertRejected(bed.predict(BRAVO.order), 409, "not_current", "쿠키 없는 BRAVO 예측")
        assertRejected(bed.contrast(StudyFixture.sectionsOf()[ALPHA.order].id), 409, "not_current", "쿠키 없는 대조")
        assertTrue(bed.fake.visitorsByHash.isEmpty(), "거절된 요청이 방문자를 만들었다")
    }

    // ── 멱등과 겹침 ───────────────────────────────────────

    @Test
    fun `같은 예측 번호를 다시 보내면 처음 결과이고 기록은 하나다`() {
        val cookie = bed.knownVisitor()
        val id = UUID.randomUUID()
        assertEquals(200, bed.predict(ALPHA.order, cookie, predictionId = id).status)
        val again = bed.predict(ALPHA.order, cookie, prediction = "SECOND-PREDICTION-MARK 두 번째로 보낸 다른 글", predictionId = id)
        val data = bed.data(again)
        assertEquals(PREDICTION, predictionOf(data, ALPHA.order), "다시 보낸 글로 바뀌었다")
        assertFalse(bed.text(again).contains("SECOND-PREDICTION-MARK"), "다시 보낸 글이 실렸다")
        // 대조로 상태가 지나간 뒤의 재전송도 처음 것(409 not_current 가 아니다)
        bed.contrast(bed.idAt(data, ALPHA.order), cookie, verdict = "SAME", explanation = null)
        val late = bed.predict(ALPHA.order, cookie, predictionId = id)
        assertEquals(200, late.status, "대조 뒤의 재전송이 거절됐다: ${bed.text(late)}")
        assertEquals(PREDICTION, predictionOf(bed.data(late), ALPHA.order))
    }

    @Test
    fun `이미 예측한 절에 다른 번호로 보내면 200 과 already 이고 처음 예측이 남는다`() {
        val cookie = bed.knownVisitor()
        assertEquals(200, bed.predict(ALPHA.order, cookie).status)
        val other = bed.predict(ALPHA.order, cookie, prediction = "OTHER-PREDICTION-MARK 다른 번호로 낸 다른 글")
        val data = bed.data(other)
        assertEquals(true, data["already"], "already 가 참이 아니다")
        assertEquals(PREDICTION, predictionOf(data, ALPHA.order), "처음 예측이 남지 않았다")
        assertFalse(bed.text(other).contains("OTHER-PREDICTION-MARK"))
        // 대조까지 낸 절도 같다
        bed.contrast(bed.idAt(data, ALPHA.order), cookie, verdict = "SAME", explanation = null)
        val afterContrast = bed.predict(ALPHA.order, cookie)
        assertEquals(true, bed.data(afterContrast)["already"])
        assertEquals(CONTRASTED, bed.sectionAt(bed.data(afterContrast), ALPHA.order)["state"])
    }

    @Test
    fun `남의 예측 번호를 쓰면 409 id_taken 이고 남의 글이 실리지 않으며 새 방문자는 남지 않는다`() {
        val owner = bed.knownVisitor()
        val id = UUID.randomUUID()
        assertEquals(200, bed.predict(ALPHA.order, owner, predictionId = id).status)
        val other = bed.knownVisitor()
        val taken = bed.predict(ALPHA.order, other, prediction = "THIEF-PREDICTION-MARK 남의 번호로 낸 글", predictionId = id)
        assertRejected(taken, 409, "id_taken", "아는 방문자")
        listOf(PREDICTION, ALPHA.titleMark, ALPHA.bodyMark).forEach { mark -> assertFalse(bed.text(taken).contains(mark), "id_taken 에 $mark 가 실렸다") }
        assertEquals(PREDICT, bed.sectionAt(bed.data(bed.topic(TOPIC, other)), ALPHA.order)["state"], "남의 번호로 낸 예측이 저장됐다")

        val visitorsBefore = bed.fake.visitorsByHash.size
        val anonymous = bed.predict(ALPHA.order, predictionId = id)
        assertRejected(anonymous, 409, "id_taken", "새 방문자")
        assertEquals(visitorsBefore, bed.fake.visitorsByHash.size, "남의 번호로 낸 새 방문자의 줄이 남았다")
        assertEquals(PREDICTION, predictionOf(bed.data(bed.topic(TOPIC, owner)), ALPHA.order), "주인의 예측이 바뀌었다")
    }

    @Test
    fun `같은 대조 번호는 처음 결과이고 다른 번호는 already 이며 남의 번호는 409 id_taken 이다`() {
        val (cookie, alphaId) = visitorAtContrast()
        val contrastId = UUID.randomUUID()
        assertEquals(200, bed.contrast(alphaId, cookie, verdict = "DIFFERENT", explanation = StudyFixture.EXPLANATION, contrastId = contrastId).status)
        val again = bed.contrast(alphaId, cookie, verdict = "SAME", explanation = null, contrastId = contrastId)
        @Suppress("UNCHECKED_CAST")
        val contrast = bed.sectionAt(bed.data(again), ALPHA.order)["contrast"] as Map<String, Any?>
        assertEquals("DIFFERENT", contrast["verdict"], "같은 번호의 재전송이 처음 대조를 바꿨다")

        val other = bed.contrast(alphaId, cookie, verdict = "SAME", explanation = null)
        assertEquals(true, bed.data(other)["already"])
        @Suppress("UNCHECKED_CAST")
        assertEquals("DIFFERENT", (bed.sectionAt(bed.data(other), ALPHA.order)["contrast"] as Map<String, Any?>)["verdict"])

        val (thief, thiefAlphaId) = visitorAtContrast()
        val taken = bed.contrast(thiefAlphaId, thief, verdict = "SAME", explanation = null, contrastId = contrastId)
        assertRejected(taken, 409, "id_taken", "남의 대조 번호")
        assertFalse(bed.text(taken).contains(StudyFixture.EXPLANATION), "id_taken 에 남의 설명이 실렸다")
        assertEquals(CONTRAST, bed.sectionAt(bed.data(bed.topic(TOPIC, thief)), ALPHA.order)["state"], "남의 번호로 낸 대조가 저장됐다")
    }

    // ── 입력 ──────────────────────────────────────────────

    @Test
    fun `예측의 글에 NUL 이 있으면 422 이다`() {
        val cookie = bed.knownVisitor()
        assertRejected(bed.predict(ALPHA.order, cookie, prediction = "가나다라마바사아자차\u0000카"), 422, "invalid_request", "NUL")
        assertRejected(bed.predict(ALPHA.order, prediction = "가나다라마바사아자차\u0000카"), 422, "invalid_request", "새 방문자의 NUL")
        assertTrue(bed.fake.visitorsByHash.size == 1, "거절된 새 방문자의 줄이 생겼다")
    }

    @Test
    fun `예측은 코드 포인트로 4000 까지 받고 4001 은 422 이다`() {
        val emoji = "😀"
        val cookie = bed.knownVisitor()
        assertRejected(bed.predict(ALPHA.order, cookie, prediction = emoji.repeat(4_001)), 422, "invalid_request", "4001 코드 포인트")
        val accepted = bed.predict(ALPHA.order, cookie, prediction = emoji.repeat(4_000))
        assertEquals(200, accepted.status, "4000 코드 포인트(UTF-16 8000)를 거절했다: ${bed.text(accepted).take(300)}")
        assertEquals(emoji.repeat(4_000), predictionOf(bed.data(accepted), ALPHA.order))
    }

    @Test
    fun `예측은 공백을 뺀 글자가 10 이상이어야 하고 유니코드 공백도 공백으로 센다`() {
        val cookie = bed.knownVisitor()
        val nine = "가나다라마바사아자"
        listOf(nine, " $nine ", "$nine  ", "$nine　　　", "가 나 다 라 마 바 사 아 자", "$nine\n\t\r", "").forEach { text ->
            assertRejected(bed.predict(ALPHA.order, cookie, prediction = text), 422, "invalid_request", "공백을 뺀 9자 '${text.take(20)}'")
        }
        assertEquals(200, bed.predict(ALPHA.order, cookie, prediction = "가 나 다 라 마 바 사 아 자 차").status, "공백을 뺀 10자를 거절했다")
    }

    @Test
    fun `대조의 설명 규칙을 어기면 422 이다`() {
        val (cookie, alphaId) = visitorAtContrast()
        val cases = listOf(
            Triple("DIFFERENT", null, "달랐다에 설명이 없다"),
            Triple("DIFFERENT", "", "달랐다에 빈 설명"),
            Triple("DIFFERENT", "첫 줄\n둘째 줄", "설명에 줄바꿈"),
            Triple("DIFFERENT", "가".repeat(1_001), "설명 1001자"),
            Triple("DIFFERENT", "설명\u0000", "설명에 NUL"),
            Triple("SAME", "같았는데 설명", "같았다에 설명"),
            Triple("SAME_DIRECTION", "방향은 같았는데 설명", "방향은 같았다에 설명"),
            Triple("WRONG", null, "모르는 갈래"),
            Triple("same", null, "소문자 갈래"),
        )
        cases.forEach { (verdict, explanation, what) ->
            assertRejected(bed.contrast(alphaId, cookie, verdict = verdict, explanation = explanation), 422, "invalid_request", what)
        }
        assertEquals(CONTRAST, bed.sectionAt(bed.data(bed.topic(TOPIC, cookie)), ALPHA.order)["state"], "거절된 대조가 상태를 바꿨다")
        val accepted = bed.contrast(alphaId, cookie, verdict = "DIFFERENT", explanation = "😀".repeat(1_000))
        assertEquals(200, accepted.status, "1000 코드 포인트의 설명을 거절했다: ${bed.text(accepted).take(300)}")
        // 같았다 · 방향은 같았다는 설명 없이 받는다
        val (other, otherAlphaId) = visitorAtContrast()
        assertEquals(200, bed.contrast(otherAlphaId, other, verdict = "SAME_DIRECTION", explanation = null).status)
    }

    @Test
    fun `칸의 꼴이 틀리면 422 invalid_request 이다`() {
        val cookie = bed.knownVisitor()
        val bodies = listOf(
            bed.predictionBody(bed.sectionIdAt(ALPHA.order), predictionId = "not-a-uuid"),
            bed.predictionBody(bed.sectionIdAt(ALPHA.order), predictionId = null),
            bed.predictionBody(null),
            bed.predictionBody(12345),
            bed.predictionBody(bed.sectionIdAt(ALPHA.order), prediction = 12345),
            bed.predictionBody(bed.sectionIdAt(ALPHA.order), prediction = null),
            bed.predictionBody(bed.sectionIdAt(ALPHA.order), topic = "../etc"),
            bed.predictionBody(bed.sectionIdAt(ALPHA.order), topic = "languages/kotlin/basics"),
            bed.predictionBody(bed.sectionIdAt(ALPHA.order), topic = null),
        )
        bodies.forEach { body -> assertRejected(bed.post("/api/study/predictions", body, cookie), 422, "invalid_request", "예측 $body") }
        listOf("not json", "[]", "{\"prediction_id\":").forEach { raw ->
            assertRejected(bed.rawPost("/api/study/predictions", raw, cookie), 422, "invalid_request", "예측 '$raw'")
        }
        val sectionId = StudyFixture.sectionsOf()[ALPHA.order].id
        listOf(
            bed.contrastBody(sectionId, contrastId = "not-a-uuid"),
            bed.contrastBody(null),
            bed.contrastBody(12345),
            bed.contrastBody(sectionId, topic = "../etc"),
        ).forEach { body -> assertRejected(bed.post("/api/study/contrasts", body, cookie), 422, "invalid_request", "대조 $body") }
    }

    // ── 콘텐츠 ───────────────────────────────────────────

    @Test
    fun `학습 콘텐츠가 없거나 꼴이 어긋났거나 없는 주제로의 예측과 대조는 404 not_found 이다`() {
        val cookie = bed.knownVisitor()
        listOf(StudyFixture.PLAIN_TOPIC, StudyFixture.MALFORMED_TOPIC, StudyFixture.MISSING_TOPIC).forEach { topic ->
            assertRejected(bed.predict(ALPHA.order, cookie, topic = topic), 404, "not_found", "$topic 의 예측")
            assertRejected(bed.contrast(StudyFixture.sectionsOf()[ALPHA.order].id, cookie, topic = topic), 404, "not_found", "$topic 의 대조")
        }
        assertRejected(bed.predict(ALPHA.order, topic = StudyFixture.PLAIN_TOPIC), 404, "not_found", "새 방문자")
        assertTrue(bed.fake.visitorsByHash.size == 1, "404 가 방문자를 만들었다")
    }

    // ── 상한 · DB ────────────────────────────────────────

    @Test
    fun `하루에 예측은 300 번째까지 받고 301 번째는 429 daily_limit 이며 다음 날 다시 받는다`() {
        bed.commit("1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a", StudyFixture.manySectionFiles(StudyFixture.MANY_TOPIC, 301))
        val cookie = bed.knownVisitor()
        (1..300).forEach { order -> bed.predictAndContrast(order, cookie, StudyFixture.MANY_TOPIC) }
        val limited = bed.predict(301, cookie, topic = StudyFixture.MANY_TOPIC)
        assertRejected(limited, 429, "daily_limit", "301 번째 예측")
        assertEquals(PREDICT, bed.sectionAt(bed.data(bed.topic(StudyFixture.MANY_TOPIC, cookie)), 301)["state"], "상한을 넘은 예측이 저장됐다")
        bed.clock.advance(Duration.ofDays(1))
        assertEquals(200, bed.predict(301, cookie, topic = StudyFixture.MANY_TOPIC).status, "다음 날(한국 날짜)에 받지 않는다")
    }

    @Test
    fun `하루에 대조는 300 번째까지 받고 301 번째는 429 daily_limit 이다`() {
        bed.commit("2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b", StudyFixture.manySectionFiles(StudyFixture.MANY_TOPIC, 301))
        val cookie = bed.knownVisitor()
        // 첫날: 예측 하나 — 이튿날: 대조 1 · (예측 n · 대조 n) n = 2 ~ 301 → 예측 300 · 대조 301
        val firstId = bed.idAt(bed.data(bed.predict(1, cookie, topic = StudyFixture.MANY_TOPIC)), 1)
        bed.clock.advance(Duration.ofDays(1))
        assertEquals(200, bed.contrast(firstId, cookie, verdict = "SAME", explanation = null, topic = StudyFixture.MANY_TOPIC).status)
        (2..300).forEach { order -> bed.predictAndContrast(order, cookie, StudyFixture.MANY_TOPIC) }
        val predicted = bed.predict(301, cookie, topic = StudyFixture.MANY_TOPIC)
        assertEquals(200, predicted.status, "그날의 300 번째 예측을 거절했다: ${bed.text(predicted).take(300)}")
        val limited = bed.contrast(bed.idAt(bed.data(predicted), 301), cookie, verdict = "SAME", explanation = null, topic = StudyFixture.MANY_TOPIC)
        assertRejected(limited, 429, "daily_limit", "301 번째 대조")
    }

    @Test
    fun `새 방문자의 분당 상한을 넘으면 429 new_visitor_rate_limited 이고 남의 번호로 거절된 새 방문자는 칸을 돌려준다`() {
        bed.close()
        bed = StudyTestBed(newVisitorsPerMinute = 1)
        val owner = bed.knownVisitor()
        val ownerId = UUID.randomUUID()
        assertEquals(200, bed.predict(ALPHA.order, owner, predictionId = ownerId).status)
        // 남의 번호 — 칸을 받았다가 돌려준다
        assertRejected(bed.predict(ALPHA.order, predictionId = ownerId), 409, "id_taken", "남의 번호")
        val first = bed.predict(ALPHA.order)
        assertEquals(200, first.status, "돌려받은 칸으로 받지 않았다: ${bed.text(first)}")
        assertNotNull(bed.visitorCookieOf(first))
        val visitors = bed.fake.visitorsByHash.size
        val limited = bed.predict(ALPHA.order)
        assertRejected(limited, 429, "new_visitor_rate_limited", "분당 두 번째 새 방문자")
        assertEquals(visitors, bed.fake.visitorsByHash.size, "상한에 걸린 새 방문자의 줄이 생겼다")
        // 아는 방문자는 상한과 상관없다
        assertEquals(200, bed.predict(ALPHA.order, bed.knownVisitor()).status)
    }

    @Test
    fun `DB 를 쓸 수 없으면 주제 상태와 예측과 대조가 503 storage_unavailable 이고 새 방문자를 만들지 않는다`() {
        val (cookie, alphaId) = visitorAtContrast()
        bed.fake.failingAll = true
        val visitors = bed.fake.visitorsByHash.size
        assertRejected(bed.topic(TOPIC, cookie), 503, "storage_unavailable", "GET")
        assertRejected(bed.contrast(alphaId, cookie), 503, "storage_unavailable", "대조")
        assertRejected(bed.predict(ALPHA.order, cookie), 503, "storage_unavailable", "예측")
        assertRejected(bed.predict(ALPHA.order), 503, "storage_unavailable", "새 방문자의 예측")
        assertEquals(visitors, bed.fake.visitorsByHash.size)
        bed.assertClosedHidden(bed.text(bed.topic(TOPIC, cookie)), (2..7).toList(), what = "(503)")
    }

    // ── 로그 ──────────────────────────────────────────────

    @Test
    fun `예측과 대조의 글과 절의 제목과 글은 로그에 없다`() {
        val owner = bed.knownVisitor()
        val id = UUID.randomUUID()
        assertEquals(200, bed.predict(ALPHA.order, owner, predictionId = id).status, "준비: 예측이 저장되지 않았다")
        bed.predict(ALPHA.order, owner, prediction = "LOG-AGAIN-MARK 다시 보낸 예측의 글")
        bed.predict(ALPHA.order, bed.knownVisitor(), prediction = "LOG-TAKEN-MARK 남의 번호로 낸 글", predictionId = id)
        bed.predict(BRAVO.order, owner, prediction = "LOG-NOT-CURRENT-MARK 지금이 아닌 절의 글")
        bed.predict(ALPHA.order, owner, prediction = "LOG-NUL-MARK 글\u0000")
        val alphaId = StudyFixture.sectionsOf()[ALPHA.order].id
        assertEquals(200, bed.contrast(alphaId, owner, verdict = "DIFFERENT", explanation = StudyFixture.EXPLANATION).status, "준비: 대조가 저장되지 않았다")
        bed.contrast(alphaId, owner, verdict = "SAME", explanation = "LOG-INVALID-EXPLANATION-MARK")
        bed.predict(ALPHA.order, prediction = "LOG-NEW-VISITOR-MARK 새 방문자의 글")
        bed.topic(TOPIC, owner)
        val marks = listOf(PREDICTION, StudyFixture.EXPLANATION, "LOG-AGAIN-MARK", "LOG-TAKEN-MARK", "LOG-NOT-CURRENT-MARK", "LOG-NUL-MARK",
            "LOG-INVALID-EXPLANATION-MARK", "LOG-NEW-VISITOR-MARK", "PREDICTION-TEXT", "EXPLANATION-TEXT") +
            PARTS.flatMap { listOf(it.titleMark, it.bodyMark, it.preMark) }
        assertTrue(bed.logs.lines.isNotEmpty(), "준비: 로그가 하나도 없다")
        val leaked = bed.logs.lines.filter { line -> marks.any { line.contains(it) } }
        assertTrue(leaked.isEmpty(), "로그에 학습자의 글이나 절의 글자가 남았다: $leaked")
    }

    // ── 끝냄 · 복습 · 퀴즈는 그대로 ─────────────────────

    private fun quizBody(number: Int, attemptId: UUID): Map<String, Any?> {
        val split = QuizSplitter.split(StudyFixture.QUESTIONS, StudyFixture.ANSWERS) as QuizSplitResult.Split
        return linkedMapOf("attempt_id" to attemptId.toString(), "topic" to TOPIC, "question_number" to number, "answer" to "내 답 $number",
            "content_sha" to StudyTestBed.HEAD, "question_hash" to split.questions.single { it.number == number }.hash)
    }

    private fun quizData(path: String, cookie: Cookie): Map<String, Any?> {
        val response = bed.perform(MockMvcRequestBuilders.get(path).apply { if (path.contains("questions")) param("topic", TOPIC) }.cookie(cookie))
        return bed.data(response)
    }

    @Test
    fun `예측과 대조가 있어도 퀴즈의 질문 복습 지워질 수와 내 기록 지우기의 응답이 같다`() {
        val plain = bed.knownVisitor()
        val studying = bed.knownVisitor()
        listOf(plain, studying).forEach { cookie ->
            mapOf(1 to "WRONG", 2 to "CORRECT").forEach { (number, grade) ->
                val attemptId = UUID.randomUUID()
                val answered = bed.post("/api/quiz/answers", quizBody(number, attemptId), cookie)
                assertEquals(true, bed.data(answered)["saved"], "준비: 퀴즈의 답이 저장되지 않았다: ${bed.text(answered)}")
                assertEquals(200, bed.post("/api/quiz/grades", mapOf("attempt_id" to attemptId.toString(), "grade" to grade), cookie).status)
            }
        }
        bed.predictAndContrast(ALPHA.order, studying)
        assertEquals(200, bed.predict(BRAVO.order, studying).status)
        // 틀린 질문이 오늘 복습으로 나오는 날(1일 단계)
        bed.clock.advance(Duration.ofDays(1))
        @Suppress("UNCHECKED_CAST")
        assertTrue((quizData("/api/quiz/review", plain)["items"] as List<Any?>).isNotEmpty(), "준비: 복습 목록이 비었다")

        listOf("/api/quiz/questions", "/api/quiz/review", "/api/quiz/my-records").forEach { path ->
            assertEquals(quizData(path, plain), quizData(path, studying), "$path 의 응답이 예측 · 대조로 달라졌다")
        }
        val deletedPlain = bed.data(bed.perform(MockMvcRequestBuilders.delete("/api/quiz/my-records").cookie(plain)))
        val deletedStudying = bed.data(bed.perform(MockMvcRequestBuilders.delete("/api/quiz/my-records").cookie(studying)))
        assertEquals(deletedPlain, deletedStudying, "내 기록 지우기의 응답이 예측 · 대조로 달라졌다")
        assertEquals(PREDICT, bed.sectionAt(bed.data(bed.topic(TOPIC, studying)), ALPHA.order)["state"], "지운 뒤에도 예측이 남았다")
    }
}
