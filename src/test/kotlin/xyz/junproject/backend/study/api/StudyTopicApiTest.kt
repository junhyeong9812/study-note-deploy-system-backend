package xyz.junproject.backend.study.api

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import xyz.junproject.backend.study.StudyFixture
import xyz.junproject.backend.study.StudyFixture.ALPHA
import xyz.junproject.backend.study.StudyFixture.BRAVO
import xyz.junproject.backend.study.StudyFixture.CHARLIE
import xyz.junproject.backend.study.StudyFixture.CLOSED_STATES
import xyz.junproject.backend.study.StudyFixture.CONTRAST
import xyz.junproject.backend.study.StudyFixture.CONTRASTED
import xyz.junproject.backend.study.StudyFixture.LOCKED
import xyz.junproject.backend.study.StudyFixture.OPEN
import xyz.junproject.backend.study.StudyFixture.OPEN_STATES
import xyz.junproject.backend.study.StudyFixture.PARTS
import xyz.junproject.backend.study.StudyFixture.PREDICT
import xyz.junproject.backend.study.StudyFixture.READ_ONLY
import xyz.junproject.backend.study.StudyFixture.STAGED
import xyz.junproject.backend.study.StudyFixture.TOPIC
import xyz.junproject.backend.study.StudyTestBed
import xyz.junproject.backend.study.domain.StudyContentReader
import xyz.junproject.backend.study.domain.StudyContentReading

/**
 * 단계 학습의 주제 상태 `GET /api/study/topic` — 명세 "조각 3a 의 계약" backend 2 · 8 과 "고침 1"(열린 절과 닫힌 절 · 차례 · 판의 변화 ·
 * API 는 셋 · 코드 · 캐시). 상태 기계: 네 단계 절 LOCKED → PREDICT → CONTRAST → CONTRASTED · 읽기만 절은 LOCKED → OPEN.
 * 열린 절(CONTRAST · CONTRASTED · OPEN)에만 `title` · `markdown` · 닫힌 절(LOCKED · PREDICT)은 `order` · `kind` · `state`
 * (PREDICT 는 + `id` · `pre_reading_question` — 고침 1 의 덧붙임)만. 열린 절은 늘 정리 글 차례(`DocumentSections.of`)의 앞쪽 연속.
 * 실제 컨트롤러 · 서비스 위에 가짜 저장소 · 가짜 글 저장소([StudyTestBed]) — HTTP 로만 본다.
 */
class StudyTopicApiTest {
    private val bed = StudyTestBed()

    @AfterEach
    fun close() = bed.close()

    private val all = PARTS.map { it.order }

    /** 단계마다의 기대 — 차례 0 ~ 7 의 상태 */
    private val initial = listOf(OPEN, OPEN, PREDICT, LOCKED, LOCKED, LOCKED, LOCKED, LOCKED)
    private val alphaPredicted = listOf(OPEN, OPEN, CONTRAST, LOCKED, LOCKED, LOCKED, LOCKED, LOCKED)
    private val alphaContrasted = listOf(OPEN, OPEN, CONTRASTED, OPEN, PREDICT, LOCKED, LOCKED, LOCKED)
    private val bravoPredicted = listOf(OPEN, OPEN, CONTRASTED, OPEN, CONTRAST, LOCKED, LOCKED, LOCKED)
    private val bravoContrasted = listOf(OPEN, OPEN, CONTRASTED, OPEN, CONTRASTED, OPEN, PREDICT, LOCKED)
    private val charliePredicted = listOf(OPEN, OPEN, CONTRASTED, OPEN, CONTRASTED, OPEN, CONTRAST, LOCKED)
    private val allContrasted = listOf(OPEN, OPEN, CONTRASTED, OPEN, CONTRASTED, OPEN, CONTRASTED, OPEN)

    private fun closedOrders(states: List<String>) = states.indices.filter { states[it] in CLOSED_STATES }
    private fun lockedOrders(states: List<String>) = states.indices.filter { states[it] == LOCKED }

    /** 응답의 상태가 [expected] 이고 열린 절이 앞쪽 연속이며 닫힌 절의 표지가 응답의 글 어디에도 없다 */
    private fun assertState(response: MockHttpServletResponse, expected: List<String>, what: String) {
        val data = bed.data(response)
        assertEquals(expected, bed.states(data), "($what) 상태가 계약과 다르다: ${bed.text(response).take(1_500)}")
        assertEquals(all, bed.sections(data).map { (it["order"] as Number).toInt() }, "($what) 차례가 정리 글의 차례가 아니다")
        val openOrders = bed.sections(data).filter { it["state"] in OPEN_STATES }.map { (it["order"] as Number).toInt() }
        assertEquals((0 until openOrders.size).toList(), openOrders, "($what) 열린 절이 앞쪽 연속이 아니다")
        bed.assertClosedHidden(bed.text(response), closedOrders(expected), lockedOrders(expected), "($what)")
    }

    // ── 표본 ──────────────────────────────────────────────

    @Test
    fun `표본 학습 콘텐츠는 읽는 도메인이 받고 네 단계 절이 정리 글의 그 차례에 있다`() {
        val reading = StudyContentReader.read(StudyFixture.STUDY, StudyFixture.QUESTIONS, StudyFixture.SUMMARY)
        assertTrue(reading is StudyContentReading.Read, "표본이 읽히지 않는다: $reading")
        val sections = StudyFixture.sectionsOf()
        assertEquals(PARTS.size, sections.size, "정리 글의 절 수")
        val stagedIds = (reading as StudyContentReading.Read).content.sections.map { it.sectionId }
        assertEquals(PARTS.filter { it.staged }.map { sections[it.order].id }, stagedIds, "네 단계 절의 자리")
        PARTS.drop(1).forEach { part -> assertEquals(part.title, sections[part.order].title, "차례 ${part.order} 의 제목") }
        listOf(StudyFixture.SECOND_TOPIC).forEach { topic ->
            val files = StudyFixture.topicFiles(topic)
            assertTrue(StudyContentReader.read(files.getValue("$topic/4-study.md"), StudyFixture.QUESTIONS, StudyFixture.SUMMARY) is StudyContentReading.Read)
        }
        val malformed = StudyContentReader.read(StudyFixture.malformedStudy(StudyFixture.MALFORMED_TOPIC), StudyFixture.QUESTIONS, StudyFixture.SUMMARY)
        assertTrue(malformed is StudyContentReading.Malformed, "어긋난 표본이 읽힌다")
        val many = StudyFixture.manySectionFiles(StudyFixture.MANY_TOPIC, 301)
        val manyReading = StudyContentReader.read(many.getValue("${StudyFixture.MANY_TOPIC}/4-study.md"), StudyFixture.QUESTIONS,
            many.getValue("${StudyFixture.MANY_TOPIC}/2-summary.md"))
        assertEquals(301, (manyReading as StudyContentReading.Read).content.sections.size, "큰 표본의 네 단계 절 수")
    }

    // ── 상태 기계 ────────────────────────────────────────

    @Test
    fun `처음 온 방문자는 첫 네 단계 절 앞의 읽기만 절이 열리고 첫 네 단계 절이 PREDICT 이며 나머지는 잠긴다`() {
        val response = bed.topic(TOPIC)
        val data = bed.data(response)
        assertEquals(TOPIC, data["topic"])
        assertEquals(true, data["available"])
        assertNull(data["unavailable_reason"], "콘텐츠가 있는데 까닭이 있다")
        assertEquals(PARTS.map { if (it.staged) STAGED else READ_ONLY }, bed.sections(data).map { it["kind"] }, "절의 갈래")
        assertEquals(StudyFixture.THINKING_PROMPTS, data["thinking_prompts"], "생각의 실마리")
        assertState(response, initial, "처음")
    }

    @Test
    fun `열린 절에는 id 제목 글이 정리 글 그대로 실리고 잠긴 절에는 차례 갈래 상태만 있으며 PREDICT 에는 id 와 읽기 전 질문만 더해진다`() {
        val data = bed.data(bed.topic(TOPIC))
        val sections = StudyFixture.sectionsOf()
        listOf(0, 1).forEach { order ->
            val section = bed.sectionAt(data, order)
            assertEquals(sections[order].id, section["id"], "차례 $order 의 id 가 정리 글의 절 id 가 아니다")
            assertEquals(sections[order].title, section["title"], "차례 $order 의 제목")
            assertEquals(sections[order].markdown, section["markdown"], "차례 $order 의 글이 정리 글의 그 절 그대로가 아니다")
        }
        assertEquals(setOf("order", "kind", "state", "id", "pre_reading_question"), bed.sectionAt(data, ALPHA.order).keys, "PREDICT 절의 칸")
        assertEquals(sections[ALPHA.order].id, bed.sectionAt(data, ALPHA.order)["id"], "PREDICT 절의 id 가 정리 글의 절 id 가 아니다")
        assertEquals(StudyFixture.preReadingOf(ALPHA), bed.sectionAt(data, ALPHA.order)["pre_reading_question"], "읽기 전 질문")
        (3..7).forEach { order -> assertEquals(setOf("order", "kind", "state"), bed.sectionAt(data, order).keys, "잠긴 절(차례 $order)의 칸") }
    }

    @Test
    fun `예측을 내면 그 절이 CONTRAST 로 열리고 응답에 그 절의 제목과 글과 내 예측이 실린다`() {
        val cookie = bed.knownVisitor()
        val response = bed.predict(ALPHA.order, cookie)
        assertState(response, alphaPredicted, "예측 뒤의 응답")
        val data = bed.data(response)
        assertEquals(false, data["already"], "처음 낸 예측인데 already 가 참이다")
        val alpha = bed.sectionAt(data, ALPHA.order)
        val sections = StudyFixture.sectionsOf()
        assertEquals(sections[ALPHA.order].id, alpha["id"])
        assertEquals(ALPHA.title, alpha["title"])
        assertEquals(sections[ALPHA.order].markdown, alpha["markdown"])
        @Suppress("UNCHECKED_CAST")
        assertEquals(StudyFixture.PREDICTION, (alpha["prediction"] as Map<String, Any?>)["text"], "내 예측이 실리지 않았다")
        assertState(bed.topic(TOPIC, cookie), alphaPredicted, "예측 뒤의 GET")
    }

    @Test
    fun `대조를 내면 그 절이 CONTRASTED 가 되고 다음 네 단계 절 앞의 읽기만 절이 열리며 다음 네 단계 절이 PREDICT 가 된다`() {
        val cookie = bed.knownVisitor()
        val id = bed.idAt(bed.data(bed.predict(ALPHA.order, cookie)), ALPHA.order)
        val response = bed.contrast(id, cookie, verdict = "DIFFERENT", explanation = StudyFixture.EXPLANATION)
        assertState(response, alphaContrasted, "대조 뒤의 응답")
        @Suppress("UNCHECKED_CAST")
        val contrast = bed.sectionAt(bed.data(response), ALPHA.order)["contrast"] as Map<String, Any?>
        assertEquals("DIFFERENT", contrast["verdict"])
        assertEquals(StudyFixture.EXPLANATION, contrast["explanation"])
        assertEquals(StudyFixture.preReadingOf(BRAVO), bed.sectionAt(bed.data(response), BRAVO.order)["pre_reading_question"])
        assertState(bed.topic(TOPIC, cookie), alphaContrasted, "대조 뒤의 GET")
    }

    @Test
    fun `절을 차례로 끝내면 단계마다 상태가 계약대로 바뀌고 열린 절은 늘 정리 글 차례의 앞쪽 연속이며 닫힌 절의 표지는 어느 응답에도 없다`() {
        val cookie = bed.knownVisitor()
        assertState(bed.topic(TOPIC, cookie), initial, "처음")
        val steps = listOf(ALPHA to (alphaPredicted to alphaContrasted), BRAVO to (bravoPredicted to bravoContrasted),
            CHARLIE to (charliePredicted to allContrasted))
        steps.forEach { (part, expected) ->
            val predicted = bed.predict(part.order, cookie)
            assertState(predicted, expected.first, "${part.name} 예측의 응답")
            assertState(bed.topic(TOPIC, cookie), expected.first, "${part.name} 예측 뒤의 GET")
            val contrasted = bed.contrast(bed.idAt(bed.data(predicted), part.order), cookie, verdict = "SAME_DIRECTION", explanation = null)
            assertState(contrasted, expected.second, "${part.name} 대조의 응답")
            assertState(bed.topic(TOPIC, cookie), expected.second, "${part.name} 대조 뒤의 GET")
        }
        // 다 열린 뒤의 절은 정리 글 그대로다(이으면 글 전체)
        val data = bed.data(bed.topic(TOPIC, cookie))
        assertEquals(StudyFixture.SUMMARY, bed.sections(data).joinToString("") { it["markdown"] as String }, "열린 절들을 이은 글이 정리 글이 아니다")
    }

    @Test
    fun `다른 방문자의 기록은 내 상태에 섞이지 않는다`() {
        val first = bed.knownVisitor()
        bed.predictAndContrast(ALPHA.order, first)
        val second = bed.knownVisitor()
        assertState(bed.topic(TOPIC, second), initial, "다른 방문자")
        assertState(bed.topic(TOPIC), initial, "쿠키 없음")
        assertState(bed.topic(TOPIC, first), alphaContrasted, "처음 방문자")
    }

    // ── 콘텐츠 · 주제 ───────────────────────────────────

    @Test
    fun `학습 콘텐츠가 없는 주제는 available 이 거짓이고 절이 없다`() {
        val data = bed.data(bed.topic(StudyFixture.PLAIN_TOPIC))
        assertEquals(false, data["available"])
        assertEquals("no_content", data["unavailable_reason"])
        assertEquals(emptyList<Any>(), data["sections"])
    }

    @Test
    fun `꼴이 어긋난 학습 콘텐츠의 주제는 available 이 거짓이고 WARN 에 글자를 남기지 않는다`() {
        val response = bed.topic(StudyFixture.MALFORMED_TOPIC)
        val data = bed.data(response)
        assertEquals(false, data["available"])
        assertEquals("malformed", data["unavailable_reason"])
        assertEquals(emptyList<Any>(), data["sections"])
        bed.assertClosedHidden(bed.text(response), (2..7).toList(), what = "(꼴 어긋남의 응답)")
        val warnings = bed.logs.lines.filter { it.startsWith("WARN") }
        assertTrue(warnings.isNotEmpty(), "꼴이 어긋난 주제에 WARN 이 없다: ${bed.logs.lines}")
        val marks = PARTS.flatMap { listOf(it.titleMark, it.bodyMark, it.preMark) }
        warnings.forEach { line -> marks.forEach { mark -> assertFalse(line.contains(mark), "WARN 에 글자($mark)가 남았다: $line") } }
    }

    @Test
    fun `없는 주제는 404 not_found 이고 주제 경로의 꼴이 틀리면 422 invalid_request 이다`() {
        val missing = bed.topic(StudyFixture.MISSING_TOPIC)
        assertEquals(404, missing.status, bed.text(missing))
        assertEquals("not_found", bed.errorCode(missing))
        listOf(null, "", "../etc", "cs/../secret", "languages/kotlin/basics", "cs/os/90-study-sample/", "cs/os/90-study-sample/2-summary.md").forEach { topic ->
            val response = bed.topic(topic)
            assertEquals(422, response.status, "($topic) ${bed.text(response)}")
            assertEquals("invalid_request", bed.errorCode(response), "($topic)")
        }
    }

    @Test
    fun `글 저장소를 읽지 못하면 503 content_unavailable 이고 닫힌 절의 글이 없다`() {
        bed.notes.currentHeadFails = true
        bed.notes.failingPaths += StudyFixture.topicFiles(TOPIC).keys
        val response = bed.topic(TOPIC)
        assertEquals(503, response.status, bed.text(response))
        assertEquals("content_unavailable", bed.errorCode(response))
        bed.assertClosedHidden(bed.text(response), (2..7).toList(), what = "(내용 장애)")
    }

    // ── 쿠키 · 방문자 ────────────────────────────────────

    @Test
    fun `쿠키 없는 GET 은 방문자를 만들지 않고 쿠키를 놓지 않는다`() {
        val response = bed.topic(TOPIC)
        assertState(response, initial, "쿠키 없음")
        assertNull(bed.visitorCookieOf(response), "쿠키를 놓았다")
        assertTrue(bed.fake.visitorsByHash.isEmpty(), "방문자를 만들었다")
        assertFalse(bed.fake.calls.any { it.startsWith("create") || it.startsWith("recordFirst") }, "방문자를 만드는 저장소 함수를 불렀다: ${bed.fake.calls}")
    }

    @Test
    fun `모르는 토큰과 꼴이 틀린 토큰과 지운 방문자는 쿠키 없음과 같다`() {
        listOf("U".repeat(43), "abc", "").forEach { token ->
            val response = bed.topic(TOPIC, Cookie(StudyTestBed.VISITOR_COOKIE, token))
            assertState(response, initial, "토큰 '$token'")
            assertNull(bed.visitorCookieOf(response), "($token) 쿠키를 놓았다")
        }
        val cookie = bed.knownVisitor()
        bed.predictAndContrast(ALPHA.order, cookie)
        val deleted = bed.perform(MockMvcRequestBuilders.delete("/api/quiz/my-records").cookie(cookie))
        assertEquals(200, deleted.status, bed.text(deleted))
        assertState(bed.topic(TOPIC, cookie), initial, "지운 방문자")
    }

    @Test
    fun `학습 API 의 모든 응답에 Cache-Control no-store 가 있다`() {
        val cookie = bed.knownVisitor()
        val responses = mutableMapOf<String, MockHttpServletResponse>()
        responses["GET 200"] = bed.topic(TOPIC, cookie)
        responses["GET 200 콘텐츠 없음"] = bed.topic(StudyFixture.PLAIN_TOPIC)
        responses["GET 404"] = bed.topic(StudyFixture.MISSING_TOPIC)
        responses["GET 422"] = bed.topic("../x")
        responses["예측 409"] = bed.predict(BRAVO.order, cookie)
        responses["예측 422"] = bed.predict(ALPHA.order, cookie, prediction = "짧다")
        responses["예측 404"] = bed.predict(ALPHA.order, cookie, topic = StudyFixture.PLAIN_TOPIC)
        val predicted = bed.predict(ALPHA.order, cookie)
        responses["예측 200"] = predicted
        responses["대조 422"] = bed.contrast(bed.idAt(bed.data(predicted), ALPHA.order), cookie, verdict = "SAME", explanation = "설명이 오면 안 된다")
        responses["대조 200"] = bed.contrast(bed.idAt(bed.data(predicted), ALPHA.order), cookie, verdict = "SAME", explanation = null)
        bed.fake.failingAll = true
        responses["GET 503"] = bed.topic(TOPIC, cookie)
        responses["예측 503"] = bed.predict(BRAVO.order, cookie)
        bed.fake.failingAll = false
        responses.forEach { (what, response) ->
            assertTrue(response.getHeader("Cache-Control")?.contains("no-store") == true,
                "($what · ${response.status}) Cache-Control 이 no-store 가 아니다: ${response.getHeader("Cache-Control")}")
        }
        assertEquals(setOf(200, 404, 422, 409, 503), responses.values.map { it.status }.toSet(), "준비: 응답 코드의 갈래가 기대와 다르다")
    }

    // ── 판의 변화 ────────────────────────────────────────

    private fun renamed(text: String) = text.replace(ALPHA.title, "1. 새 이름 NEWALPHA-TITLE-MARK")

    @Test
    fun `정리 글의 제목이 바뀌면 그 절의 기록은 쓰이지 않고 500 이 아니며 제목을 되돌리면 지우지 않은 기록이 다시 쓰인다`() {
        val cookie = bed.knownVisitor()
        bed.predictAndContrast(ALPHA.order, cookie)
        assertState(bed.topic(TOPIC, cookie), alphaContrasted, "준비")

        val files = StudyFixture.topicFiles(TOPIC)
        bed.commit("b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2", files.mapValues { (_, text) -> renamed(text) })
        val response = bed.topic(TOPIC, cookie)
        assertEquals(200, response.status, bed.text(response))
        assertEquals(initial, bed.states(bed.data(response)), "제목이 바뀐 절의 옛 기록이 쓰였다")
        assertFalse(bed.text(response).contains("NEWALPHA-TITLE-MARK"), "다시 닫힌 절의 새 제목이 실렸다")
        assertFalse(bed.text(response).contains(StudyFixture.PREDICTION), "지금 판에 없는 절의 예측이 실렸다")

        bed.commit("c3c3c3c3c3c3c3c3c3c3c3c3c3c3c3c3c3c3c3c3", files)
        val restored = bed.topic(TOPIC, cookie)
        assertState(restored, alphaContrasted, "제목을 되돌린 뒤")
        @Suppress("UNCHECKED_CAST")
        assertEquals(StudyFixture.PREDICTION, (bed.sectionAt(bed.data(restored), ALPHA.order)["prediction"] as Map<String, Any?>)["text"],
            "지우지 않은 옛 기록이 다시 쓰이지 않는다")
    }

    @Test
    fun `네 단계 절이 더해지면 열렸던 뒤 절이 다시 닫힐 수 있고 그 절의 기록은 차례가 오면 그대로 쓰인다`() {
        val cookie = bed.knownVisitor()
        bed.predictAndContrast(ALPHA.order, cookie)
        val bravoPrediction = "BRAVO-PREDICTION-MARK 경계를 넘을 때 상태를 챙기겠다"
        assertEquals(200, bed.predict(BRAVO.order, cookie, prediction = bravoPrediction).status)

        val inserted = "## 1.5 끼운 절 DELTA-TITLE-MARK\n\nDELTA-BODY-MARK 끼운 절의 글\n\n"
        val summary = StudyFixture.SUMMARY.replace("## ${BRAVO.title}", inserted + "## ${BRAVO.title}")
        val staged = listOf(ALPHA.title to StudyFixture.preReadingOf(ALPHA), "1.5 끼운 절 DELTA-TITLE-MARK" to "PRE-DELTA-MARK 끼운 절의 문제는?",
            BRAVO.title to StudyFixture.preReadingOf(BRAVO), CHARLIE.title to StudyFixture.preReadingOf(CHARLIE))
        bed.commit("d4d4d4d4d4d4d4d4d4d4d4d4d4d4d4d4d4d4d4d4", mapOf("$TOPIC/2-summary.md" to summary,
            "$TOPIC/4-study.md" to StudyFixture.studyMarkdown(TOPIC, staged)))

        // 새 차례: 0 intro · 1 문제 · 2 ALPHA · 3 ALPHA 아래 · 4 DELTA · 5 BRAVO · 6 읽기만 · 7 CHARLIE · 8 관련
        val changed = bed.topic(TOPIC, cookie)
        assertEquals(listOf(OPEN, OPEN, CONTRASTED, OPEN, PREDICT, LOCKED, LOCKED, LOCKED, LOCKED), bed.states(bed.data(changed)),
            "더해진 절이 PREDICT 가 아니거나 뒤 절이 닫히지 않았다: ${bed.text(changed).take(1_500)}")
        listOf(BRAVO.titleMark, BRAVO.bodyMark, bravoPrediction, "DELTA-TITLE-MARK", "DELTA-BODY-MARK").forEach { mark ->
            assertFalse(bed.text(changed).contains(mark), "다시 닫힌 절의 $mark 가 실렸다")
        }

        val deltaPredicted = bed.predict(4, cookie)
        val contrasted = bed.contrast(bed.idAt(bed.data(deltaPredicted), 4), cookie, verdict = "SAME", explanation = null)
        val data = bed.data(contrasted)
        assertEquals(listOf(OPEN, OPEN, CONTRASTED, OPEN, CONTRASTED, CONTRAST, LOCKED, LOCKED, LOCKED), bed.states(data),
            "뒤 절의 옛 예측이 차례가 와도 쓰이지 않았다")
        @Suppress("UNCHECKED_CAST")
        assertEquals(bravoPrediction, (bed.sectionAt(data, 5)["prediction"] as Map<String, Any?>)["text"])
    }

    @Test
    fun `읽은 뒤 판이 바뀌어 그 id 가 지금 절이 아니면 예측은 409 not_current 이고 다른 절에 붙지 않는다`() {
        val cookie = bed.knownVisitor()
        val alphaId = bed.idAt(bed.data(bed.topic(TOPIC, cookie)), ALPHA.order)
        val files = StudyFixture.topicFiles(TOPIC)
        bed.commit("b7b7b7b7b7b7b7b7b7b7b7b7b7b7b7b7b7b7b7b7", files.mapValues { (_, text) -> renamed(text) })
        val response = bed.post("/api/study/predictions", bed.predictionBody(alphaId), cookie)
        assertEquals(409, response.status, bed.text(response))
        assertEquals("not_current", bed.errorCode(response))
        assertFalse(bed.text(response).contains("NEWALPHA-TITLE-MARK"), "오류에 새 판의 닫힌 절 제목이 실렸다")
        val data = bed.data(bed.topic(TOPIC, cookie))
        assertEquals(initial, bed.states(data), "옛 id 의 예측이 새 판의 절에 붙었다")
        assertNotEquals(alphaId, bed.idAt(data, ALPHA.order), "준비: 제목이 바뀌었는데 id 가 같다")
    }

    @Test
    fun `학습 콘텐츠가 어긋난 판으로 바뀌면 기록이 있어도 available 이 거짓이고 500 이 아니다`() {
        val cookie = bed.knownVisitor()
        bed.predictAndContrast(ALPHA.order, cookie)
        bed.commit("e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5", mapOf("$TOPIC/4-study.md" to StudyFixture.malformedStudy(TOPIC)))
        val data = bed.data(bed.topic(TOPIC, cookie))
        assertEquals(false, data["available"])
        assertEquals("malformed", data["unavailable_reason"])
        bed.commit("f6f6f6f6f6f6f6f6f6f6f6f6f6f6f6f6f6f6f6f6", mapOf("$TOPIC/4-study.md" to null))
        assertEquals("no_content", bed.data(bed.topic(TOPIC, cookie))["unavailable_reason"])
    }
}
