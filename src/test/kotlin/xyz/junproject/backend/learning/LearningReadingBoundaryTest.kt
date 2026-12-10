package xyz.junproject.backend.learning

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import tools.jackson.databind.json.JsonMapper
import xyz.junproject.backend.learning.api.LearningController
import xyz.junproject.backend.learning.domain.LearningPlan
import xyz.junproject.backend.learning.usecase.LearningPathService
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.progress.usecase.FakeProgressRecords
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.quiz.FakeNoteSource
import xyz.junproject.backend.quiz.MutableClock
import xyz.junproject.backend.quiz.usecase.NewVisitorLimit
import java.time.Duration
import java.time.Instant

/**
 * 읽음 표시의 경계(⑩ S4 조각 2 · 리뷰 1바퀴에서 고장 내도 통과하던 곳을 정확한 값으로).
 * - 415 · 413(4,096 바이트는 받고 4,097 은 거절 — Content-Length 가 있을 때와 없을 때) · 그 응답의 no-store
 * - 새 방문자의 분당 제한을 넘은 읽음의 정확한 응답 · 퀴즈 주제의 read:false 도 409 · 기간 밖의 표시
 * - 지금 reading 이 아닌 주제의 옛 "읽음"은 쓰이지 않는다(선검증 4항) · 거절 로그의 줄 구분 글자
 * 서비스를 바로 세우고(설정은 [LearningPlan.read]) 컨트롤러를 standalone 으로 부른다.
 */
class LearningReadingBoundaryTest {
    private val sha = "4444444444444444444444444444444444444444"
    private val now: Instant = Instant.parse("2026-12-06T03:00:00Z")
    private val notes = FakeNoteSource()
    private val records = FakeProgressRecords()
    private val logs = LogCapture()
    private val clock = MutableClock(now)
    private val json = JsonMapper.builder().build()
    private val services = mutableListOf<LearningPathService>()
    private lateinit var tree: SwitchableTree
    private lateinit var controller: LearningController

    companion object {
        const val FIRST = "history/java/a-one"
        const val SECOND = "history/java/b-two"
        const val QUIZ = "cs/os/01-process"
        private const val QUESTIONS = "# 질문\n\n## 질문\n\n1. 무엇인가?\n"
        private const val ANSWERS = "# 정답\n\n## 정답\n\n### 1. 정답\n\n이것\n"
        /** 학습 콘텐츠 — 종류는 파일이 있는지만 본다(글의 꼴은 학습 경로가 읽지 않는다) */
        private const val STUDY = "# history/java/a-one — 학습\n\n## 절\n"
        private const val PLAN = """{ "groups": [
            { "id": "part-1", "title": "Part 1", "parallel": false, "areas": ["os"] },
            { "id": "history", "title": "변천사", "parallel": true, "root": "history", "section": "history", "areas": ["java"] } ] }"""
    }

    @AfterEach
    fun close() {
        services.forEach { it.close() }
        logs.close()
    }

    private fun put(version: String, path: String, text: String) {
        notes.history[version to path] = text
        notes.current[path] = text
    }

    private fun mockMvc(newVisitorsPerMinute: Int = 30): MockMvc {
        notes.head = sha
        put(sha, "$QUIZ/1-question.md", QUESTIONS)
        put(sha, "$QUIZ/3-answer.md", ANSWERS)
        listOf(FIRST, SECOND).forEach { put(sha, "$it/post.md", "# 편\n") }
        tree = SwitchableTree(notes, logs.requestLog).also { it.rebuild("reading-boundary-test", sha) }
        val service = LearningPathService(LearningPlan.read(PLAN.byteInputStream()), tree, notes, StudyProgressService(records, clock, logs.requestLog),
            logs.requestLog, clock = clock, newVisitorLimit = NewVisitorLimit(clock, newVisitorsPerMinute)).also { services += it }
        controller = LearningController(service, logs.requestLog)
        return MockMvcBuilders.standaloneSetup(controller).build()
    }

    private fun bodyOf(topic: String, read: Boolean, size: Int? = null): String {
        val text = json.writeValueAsString(mapOf("topic" to topic, "read" to read))
        return if (size == null) text else text + " ".repeat(size - text.toByteArray().size)
    }

    private fun MockMvc.post(text: String, cookie: Cookie? = null, type: MediaType? = MediaType.APPLICATION_JSON): MockHttpServletResponse =
        perform(MockMvcRequestBuilders.post("/api/learning/reading").apply {
            if (type != null) contentType(type)
            content(text.toByteArray())
            if (cookie != null) cookie(cookie)
        }).andReturn().response

    private fun MockMvc.get(path: String, cookie: Cookie, vararg params: Pair<String, String>): Map<String, Any?> =
        data(perform(MockMvcRequestBuilders.get(path).cookie(cookie).apply { params.forEach { (key, value) -> param(key, value) } }).andReturn().response)

    @Suppress("UNCHECKED_CAST")
    private fun body(response: MockHttpServletResponse) = json.readValue(response.contentAsString, Map::class.java) as Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    private fun data(response: MockHttpServletResponse): Map<String, Any?> {
        assertEquals(200, response.status, response.contentAsString)
        return body(response)["data"] as Map<String, Any?>
    }

    @Suppress("UNCHECKED_CAST")
    private fun code(response: MockHttpServletResponse) = (body(response)["error"] as Map<String, Any?>)["code"]

    private fun noStore(response: MockHttpServletResponse) =
        assertTrue(response.getHeaders("Cache-Control").any { it.contains("no-store") }, "Cache-Control=${response.getHeaders("Cache-Control")}")

    private fun cookieOf(response: MockHttpServletResponse): Cookie =
        Cookie("study_visitor", response.getHeaders("Set-Cookie").single { it.startsWith("study_visitor=") }.substringAfter("=").substringBefore(";"))

    /** Content-Length 를 모르는(-1) 요청 — 스트림으로 읽어 상한을 넘는지 본다 */
    private fun lengthUnknown(text: String) = object : MockHttpServletRequest("POST", "/api/learning/reading") {
        override fun getContentLengthLong(): Long = -1
        override fun getContentLength(): Int = -1
    }.apply {
        contentType = MediaType.APPLICATION_JSON_VALUE
        setContent(text.toByteArray())
    }

    // ── 415 · 413 ─────────────────────────────────────────

    @Test
    fun `Content-Type 이 json 이 아니거나 없으면 415 unsupported_media_type 이고 no-store 다`() {
        val mvc = mockMvc()
        listOf(MediaType.TEXT_PLAIN, null).forEach { type ->
            val response = mvc.post(bodyOf(FIRST, true), type = type)
            assertEquals(415, response.status, "$type: ${response.contentAsString}")
            assertEquals("unsupported_media_type", code(response))
            noStore(response)
        }
        assertTrue(records.visitorsByHash.isEmpty())
    }

    @Test
    fun `본문 4096 바이트는 받고 4097 바이트는 413 body_too_large 이고 no-store 다 - Content-Length 가 있을 때`() {
        val mvc = mockMvc()
        assertEquals(200, mvc.post(bodyOf(FIRST, true, 4096)).status)
        val over = mvc.post(bodyOf(SECOND, true, 4097))
        assertEquals(413, over.status, over.contentAsString)
        assertEquals("body_too_large", code(over))
        noStore(over)
        assertEquals(1, records.readingMarks.size, "넘는 본문이 저장됐다")
    }

    @Test
    fun `본문 4096 바이트는 받고 4097 바이트는 413 이다 - Content-Length 를 모를 때`() {
        mockMvc()
        assertEquals(200, controller.markReading(lengthUnknown(bodyOf(FIRST, true, 4096)), null, null).statusCode.value())
        val over = controller.markReading(lengthUnknown(bodyOf(SECOND, true, 4097)), null, null)
        assertEquals(413, over.statusCode.value())
        assertEquals("body_too_large", (over.body!!["error"] as Map<*, *>)["code"])
        assertEquals("no-store", over.headers.cacheControl)
        assertEquals(1, records.readingMarks.size)
    }

    // ── 새 방문자의 분당 제한 · 퀴즈 주제 ─────────────────

    @Test
    fun `새 방문자의 분당 제한을 넘은 읽음은 정확히 200 이고 저장하지 않으며 쿠키와 방문자가 없다`() {
        val response = mockMvc(newVisitorsPerMinute = 0).post(bodyOf(FIRST, true))
        assertEquals(mapOf("topic" to FIRST, "read" to true, "marked_at" to null, "not_saved_reason" to "new_visitor_rate_limited"), data(response))
        assertEquals(emptyList<String>(), response.getHeaders("Set-Cookie"))
        assertTrue(records.visitorsByHash.isEmpty())
        assertTrue(records.readingMarks.isEmpty())
        noStore(response)
    }

    @Test
    fun `퀴즈 주제에 read false 를 보내도 409 quiz_topic 이다`() {
        val response = mockMvc().post(bodyOf(QUIZ, false))
        assertEquals(409, response.status, response.contentAsString)
        assertEquals("quiz_topic", code(response))
    }

    // ── 히스토리의 기간 · 쓰이는 표시 ─────────────────────

    @Test
    fun `히스토리의 read 는 기간 밖의 표시를 세지 않는다`() {
        val mvc = mockMvc()
        clock.instant = now.minus(Duration.ofDays(90))
        val cookie = cookieOf(mvc.post(bodyOf(FIRST, true)))
        clock.instant = now
        assertEquals(emptyList<Any?>(), mvc.get("/api/learning/history", cookie)["days"])
    }

    @Test
    fun `읽음으로 끝낸 주제에 질문 글이 생기면 read 와 completed 와 resume 에서 빠지고 quiz 의 not_started 다`() {
        val mvc = mockMvc()
        val cookie = cookieOf(mvc.post(bodyOf(FIRST, true)))
        assertEquals(1, ((mvc.get("/api/learning/history", cookie)["days"] as List<*>).single() as Map<*, *>)["read"], "준비 확인 — 질문 글이 생기기 전")

        val next = "3333333333333333333333333333333333333333"
        notes.head = next
        notes.history.keys.filter { it.first == sha }.forEach { (_, path) -> notes.history[next to path] = notes.history.getValue(sha to path) }
        put(next, "$FIRST/1-question.md", QUESTIONS)
        put(next, "$FIRST/3-answer.md", ANSWERS)
        // 변천사 갱신 task 02 의 계약 backend 5(study-note 저장소 `docs/cross-cutting/plans/2026-12-10/history-update/requirement-spec.md`)가 바꾼 줄 —
        // history 편은 세 파일(질문 · 정답 · 학습 콘텐츠)이 모두 있어야 quiz 다. 전에는 질문 · 정답만 더해도 quiz 였다. 지키려던 것(읽음으로 끝낸 편이 퀴즈가 되면 퀴즈로 끝낸다)은 그대로
        put(next, "$FIRST/4-study.md", STUDY)
        tree.rebuild("reading-boundary-test", next)

        val history = mvc.get("/api/learning/history", cookie)
        assertEquals(emptyList<Any?>(), history["days"], "퀴즈가 생긴 주제의 옛 읽음을 셌다")
        assertTrue(history.containsKey("current_path") && history["current_path"] == null, "퀴즈가 생긴 주제의 옛 읽음으로 current_path 를 정했다: $history")
        assertNull(mvc.get("/api/learning/paths", cookie)["resume"], "퀴즈가 생긴 주제의 옛 읽음을 활동으로 봤다")
        val topic = (mvc.get("/api/learning/path", cookie, "id" to "history/java")["topics"] as List<*>).map { it as Map<*, *> }.single { it["topic"] == FIRST }
        assertEquals("quiz", topic["kind"])
        assertEquals("not_started", topic["state"])
        assertEquals(1, records.readingMarksOf(records.visitorsByHash.values.single().id).size, "표시는 지우지 않는다")
    }

    @Test
    // 위 테스트의 반대쪽(계약 backend 5) — 학습 콘텐츠 없이 질문 · 정답 글만 생긴 history 편은 reading 으로 남고 옛 "다 읽음"이 그대로 끝냄이다
    fun `읽음으로 끝낸 history 편에 질문과 정답 글만 생기면 reading 으로 남고 completed 와 read 가 그대로다`() {
        val mvc = mockMvc()
        val cookie = cookieOf(mvc.post(bodyOf(FIRST, true)))
        val next = "3333333333333333333333333333333333333333"
        notes.head = next
        notes.history.keys.filter { it.first == sha }.forEach { (_, path) -> notes.history[next to path] = notes.history.getValue(sha to path) }
        put(next, "$FIRST/1-question.md", QUESTIONS)
        put(next, "$FIRST/3-answer.md", ANSWERS)
        tree.rebuild("reading-boundary-test", next)

        val topic = (mvc.get("/api/learning/path", cookie, "id" to "history/java")["topics"] as List<*>).map { it as Map<*, *> }.single { it["topic"] == FIRST }
        assertEquals("reading", topic["kind"], "학습 콘텐츠가 없는 history 편이 quiz 가 됐다")
        assertEquals("completed", topic["state"], "옛 다 읽음이 끝냄으로 남지 않았다")
        assertEquals(1, ((mvc.get("/api/learning/history", cookie)["days"] as List<*>).single() as Map<*, *>)["read"], "읽음 수가 줄었다")
        assertEquals(200, mvc.post(bodyOf(FIRST, false), cookie).status, "reading 편의 다 읽음 끄기가 거절됐다")
    }

    @Test
    fun `읽음으로 끝낸 주제 폴더가 사라지면 그 옛 읽음은 days 와 current_path 와 resume 에서 빠진다`() {
        val mvc = mockMvc()
        val cookie = cookieOf(mvc.post(bodyOf(FIRST, true)))
        assertEquals("history/java", (mvc.get("/api/learning/history", cookie)["current_path"] as Map<*, *>?)?.get("id"), "준비 확인 — 폴더가 사라지기 전")

        val next = "2222222222222222222222222222222222222222"
        notes.head = next
        notes.current.remove("$FIRST/post.md")
        notes.current.keys.forEach { path -> notes.history[next to path] = notes.current.getValue(path) }
        tree.rebuild("reading-boundary-test", next)

        val history = mvc.get("/api/learning/history", cookie)
        assertEquals(emptyList<Any?>(), history["days"], "경로에서 빠진 주제의 옛 읽음을 셌다")
        assertTrue(history.containsKey("current_path") && history["current_path"] == null, history.toString())
        val list = mvc.get("/api/learning/paths", cookie)
        assertTrue(list.containsKey("resume") && list["resume"] == null, "경로에서 빠진 주제의 옛 읽음을 활동으로 봤다: ${list["resume"]}")
    }

    @Test
    fun `트리를 읽지 못하면 히스토리는 읽음을 세지 않고 200 이다`() {
        val mvc = mockMvc()
        val cookie = cookieOf(mvc.post(bodyOf(FIRST, true)))
        tree.failing = true
        val history = mvc.get("/api/learning/history", cookie)
        assertEquals("loaded", history["progress"])
        assertEquals(emptyList<Any?>(), history["days"], "트리를 모르는데 읽음을 셌다")
    }

    // ── 로그 ──────────────────────────────────────────────

    @Test
    fun `거절 로그의 topic 과 id 에 줄 구분 글자가 남지 않는다`() {
        val mvc = mockMvc()
        val forged = "history/java/x FAKE LINE"
        assertEquals(404, mvc.post(bodyOf(forged, true)).status)
        assertEquals(404, mvc.perform(MockMvcRequestBuilders.get("/api/learning/path").param("id", forged)).andReturn().response.status)
        val rejected = logs.lines.filter { it.contains("rejected(not_found)") }
        assertEquals(2, rejected.size, logs.lines.toString())
        rejected.forEach { line ->
            assertFalse(line.contains(' ') || line.contains(' '), line)
            assertTrue(line.contains("x?FAKE?LINE"), line)
        }
    }
}
