package xyz.junproject.backend.learning

import io.mockk.mockk
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import tools.jackson.databind.json.JsonMapper
import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.learning.LearningReadingTestContent.BROKEN
import xyz.junproject.backend.learning.LearningReadingTestContent.CS_READING
import xyz.junproject.backend.learning.LearningReadingTestContent.DATABASE_ERA
import xyz.junproject.backend.learning.LearningReadingTestContent.JAVA_10
import xyz.junproject.backend.learning.LearningReadingTestContent.JAVA_5
import xyz.junproject.backend.learning.LearningReadingTestContent.JAVA_AFTER
import xyz.junproject.backend.learning.LearningReadingTestContent.JAVA_TOPICS
import xyz.junproject.backend.learning.LearningReadingTestContent.JDK_10
import xyz.junproject.backend.learning.LearningReadingTestContent.JDK_11
import xyz.junproject.backend.learning.LearningReadingTestContent.OLD_COLLECTION
import xyz.junproject.backend.learning.LearningReadingTestContent.PLAYGROUND_GRID
import xyz.junproject.backend.learning.LearningReadingTestContent.POST_TOPICS
import xyz.junproject.backend.learning.LearningReadingTestContent.PROCESS
import xyz.junproject.backend.learning.LearningReadingTestContent.RAG
import xyz.junproject.backend.learning.LearningReadingTestContent.SPRING_FIRST
import xyz.junproject.backend.learning.LearningReadingTestContent.SPRING_TOPICS
import xyz.junproject.backend.learning.LearningReadingTestContent.WEB_BUNDLED
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.progress.usecase.AnswerSubmission
import xyz.junproject.backend.progress.usecase.FakeProgressRecords
import xyz.junproject.backend.progress.usecase.ProgressRecords
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.progress.usecase.Visitor
import xyz.junproject.backend.quiz.FakeNoteSource
import xyz.junproject.backend.quiz.MutableClock
import xyz.junproject.backend.shared.infra.RequestLog
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 읽음 표시의 저장과 쓰기 API · 히스토리와 수에의 반영(⑩ S4 조각 2 · T3 의 3 ~ 8 과 "설계 선검증의 반영" 1 ~ 3 · 6 ~ 8 · 10).
 * 명세 `docs/cross-cutting/plans/2026-12-06/learning-path/requirement-spec.md` 의 "조각 2 의 계약" · "조각 2 — 설계 선검증의 반영".
 *
 * [LearningPathApiTest] 와 같은 틀 — 실제 앱의 문맥(실제 설정 `learning-paths.json`)을 세우고 HTTP 로만 본다. 내용 저장소 · 트리 · 공부 기록 · 요청 로그 · 시계만
 * 가짜로 갈아 끼운다(@Primary). 읽음 표시는 **POST 로만 준비한다**(가짜 저장소의 내부에 기대지 않는다) — 시도는 가짜 저장소의 기존 준비 길(put · putGrade)로.
 * 시각은 주입한 시계로 옮긴다. 방문자의 생성은 가짜 저장소의 방문자 목록([FakeProgressRecords.visitorsByHash])으로 본다.
 * 한 문맥을 테스트 사이에 함께 쓰므로 테스트마다 새 판(SHA)을 만든다.
 *
 * 새 방문자의 분당 제한은 앱 전체의 기억이라 이 문맥을 더럽힌다 — [LearningReadingNewVisitorLimitTest] 가 따로 본다.
 */
@SpringBootTest(
    properties = [
        "study.db.url=jdbc:postgresql://127.0.0.1:1/study",
        "study.db.user=study",
        "study.db.password=unused",
        "management.health.redis.enabled=false",
    ],
)
@Import(LearningReadingApiTest.Fakes::class)
@DirtiesContext
class LearningReadingApiTest {

    companion object {
        val ZONE: ZoneId = ZoneId.of("Asia/Seoul")
        /** 한국 시각 2026-12-06 12:00 */
        val NOW: Instant = Instant.parse("2026-12-06T03:00:00Z")
        val TODAY: LocalDate = LocalDate.of(2026, 12, 6)

        val fakeNotes = FakeNoteSource()
        val notes = GatedReadingNotes(fakeNotes)
        val records = FakeProgressRecords()
        val clock = MutableClock(NOW)
        val requestLog = RequestLog(mockk(relaxed = true))
        val tree = SwitchableTree(notes, requestLog)
        val json: JsonMapper = JsonMapper.builder().build()

        fun kst(date: LocalDate, hour: Int, minute: Int = 0): Instant = LocalDateTime.of(date, LocalTime.of(hour, minute)).atZone(ZONE).toInstant()
        fun daysAgo(count: Long): LocalDate = TODAY.minusDays(count)
    }

    @TestConfiguration(proxyBeanMethods = false)
    class Fakes {
        @Bean @Primary
        fun readingTestNotes(): NoteSourcePort = notes

        @Bean @Primary
        fun readingTestTree(): TreeService = tree

        @Bean @Primary
        fun readingTestRequestLog(): RequestLog = requestLog

        @Bean @Primary
        fun readingTestRecords(): ProgressRecords = records

        @Bean @Primary
        fun readingTestProgress(): StudyProgressService = StudyProgressService(records, clock, requestLog)

        @Bean @Primary
        fun readingTestClock(): Clock = clock
    }

    @Autowired private lateinit var context: WebApplicationContext

    private lateinit var mockMvc: MockMvc
    private lateinit var logs: LogCapture
    private lateinit var sha: String
    private var visitorCount = 0

    @BeforeEach
    fun prepare() {
        sha = LearningReadingTestContent.freshSha()
        notes.gate = null
        tree.failing = false
        fakeNotes.currentHeadFails = false
        fakeNotes.failingPaths.clear()
        fakeNotes.failingAt.clear()
        fakeNotes.current.clear()
        fakeNotes.history.clear()
        fakeNotes.reads.clear()
        fakeNotes.readsAt.clear()
        fakeNotes.head = sha
        LearningReadingTestContent.contentFiles().forEach { (path, text) ->
            fakeNotes.history[sha to path] = text
            fakeNotes.current[path] = text
        }
        tree.rebuild("learning-reading-test", sha)

        records.failing.clear()
        records.visitorsByHash.clear()
        records.attempts.clear()
        records.attemptOwners.clear()
        records.calls.clear()
        clock.instant = NOW

        logs = LogCapture()
        mockMvc = MockMvcBuilders.webAppContextSetup(context).build()
    }

    @AfterEach
    fun close() {
        notes.gate?.countDown()
        notes.gate = null
        tree.failing = false
        logs.close()
    }

    // ── 부르기 · 읽기 ─────────────────────────────────────

    private fun perform(builder: MockHttpServletRequestBuilder, cookie: Cookie?): MockHttpServletResponse =
        mockMvc.perform(builder.apply { if (cookie != null) cookie(cookie) }).andReturn().response

    /** `POST /api/learning/reading` — 본문은 [body] 를 JSON 으로(칸을 빼거나 틀린 꼴을 넣을 수 있다) */
    private fun postReading(body: Map<String, Any?>, cookie: Cookie? = null): MockHttpServletResponse =
        postRaw(json.writeValueAsString(body), cookie)

    private fun postRaw(text: String, cookie: Cookie? = null, contentType: MediaType? = MediaType.APPLICATION_JSON): MockHttpServletResponse =
        perform(MockMvcRequestBuilders.post("/api/learning/reading").apply {
            if (contentType != null) contentType(contentType)
            content(text.toByteArray(Charsets.UTF_8))
        }, cookie)

    private fun mark(topic: String, read: Boolean, cookie: Cookie? = null): MockHttpServletResponse = postReading(mapOf("topic" to topic, "read" to read), cookie)

    /** 읽음 표시를 저장하고 200 인지 본다 */
    private fun markOk(topic: String, read: Boolean, cookie: Cookie): Map<String, Any?> = okData(mark(topic, read, cookie))

    private fun paths(cookie: Cookie? = null) = perform(MockMvcRequestBuilders.get("/api/learning/paths"), cookie)
    private fun path(id: String, cookie: Cookie? = null) = perform(MockMvcRequestBuilders.get("/api/learning/path").param("id", id), cookie)
    private fun history(cookie: Cookie? = null) = perform(MockMvcRequestBuilders.get("/api/learning/history"), cookie)
    private fun myRecords(cookie: Cookie? = null) = perform(MockMvcRequestBuilders.get("/api/quiz/my-records"), cookie)
    private fun deleteMyRecords(cookie: Cookie? = null) = perform(MockMvcRequestBuilders.delete("/api/quiz/my-records"), cookie)

    @Suppress("UNCHECKED_CAST")
    private fun body(response: MockHttpServletResponse): Map<String, Any?> =
        json.readValue(response.contentAsString, Map::class.java) as Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    private fun okData(response: MockHttpServletResponse): Map<String, Any?> {
        assertEquals(200, response.status, response.contentAsString)
        val body = body(response)
        assertEquals(true, body["success"], response.contentAsString)
        return body["data"] as Map<String, Any?>
    }

    @Suppress("UNCHECKED_CAST")
    private fun errorCode(response: MockHttpServletResponse): Any? = (body(response)["error"] as Map<String, Any?>?)?.get("code")

    @Suppress("UNCHECKED_CAST")
    private fun topicsOf(data: Map<String, Any?>) = data["topics"] as List<Map<String, Any?>>

    private fun topic(data: Map<String, Any?>, topic: String): Map<String, Any?> =
        topicsOf(data).singleOrNull { it["topic"] == topic } ?: fail("주제 목록에 $topic 이 없다: $data")

    private fun stateOf(topic: String, cookie: Cookie): Any? = topic(okData(path(topic.split("/").take(2).joinToString("/"), cookie)), topic)["state"]

    @Suppress("UNCHECKED_CAST")
    private fun pathSummary(data: Map<String, Any?>, id: String): Map<String, Any?> =
        (data["groups"] as List<Map<String, Any?>>).flatMap { it["paths"] as List<Map<String, Any?>> }.singleOrNull { it["id"] == id }
            ?: fail("경로 목록에 $id 가 없다: $data")

    @Suppress("UNCHECKED_CAST")
    private fun daysOf(data: Map<String, Any?>) = data["days"] as List<Map<String, Any?>>

    private fun day(data: Map<String, Any?>, date: LocalDate): Map<String, Any?> =
        daysOf(data).singleOrNull { it["date"] == date.toString() } ?: fail("days 에 $date 가 없다: ${daysOf(data)}")

    private fun nameOf(topic: String) = topic.split("/").drop(2).joinToString("/")
    private fun nextOf(topic: String) = mapOf("topic" to topic, "name" to nameOf(topic))

    private fun assertNoStore(response: MockHttpServletResponse) =
        assertTrue(response.getHeaders("Cache-Control").any { it.contains("no-store") }, "${response.status} Cache-Control=${response.getHeaders("Cache-Control")}")

    private fun assertNoSetCookie(response: MockHttpServletResponse) =
        assertTrue(response.getHeaders("Set-Cookie").isEmpty(), "Set-Cookie=${response.getHeaders("Set-Cookie")}")

    /** 내려 준 `study_visitor` 쿠키의 값 — 없으면 null */
    private fun issuedToken(response: MockHttpServletResponse): String? =
        response.getHeaders("Set-Cookie").firstOrNull { it.startsWith("study_visitor=") }?.substringAfter("study_visitor=")?.substringBefore(";")

    // ── 기록 준비 ─────────────────────────────────────────

    private fun knownVisitor(): Pair<Cookie, Visitor> {
        visitorCount += 1
        val token = "M".repeat(40) + "%03d".format(visitorCount)
        val visitor = records.createVisitor(VisitorToken.hash(token), TODAY, NOW)
        records.calls.clear()
        return Cookie("study_visitor", token) to visitor
    }

    /** 퀴즈 주제(질문 하나)의 시도 — 채점이 있으면 낸 시각 1분 뒤 */
    private fun putAttempt(visitor: Visitor, topic: String, submittedAt: Instant, grade: Grade? = null) {
        val attemptId = UUID.randomUUID()
        records.put(visitor.id, AnswerSubmission(attemptId, topic, 1, "MY-ANSWER-MARK", sha, LearningReadingTestContent.hashOf(fakeNotes, sha, topic)), submittedAt)
        if (grade != null) records.putGrade(attemptId, grade, submittedAt.plusSeconds(60))
    }

    // ── 종류와 상태 ─────────────────────────────────────────

    @Test
    fun `history 의 편은 kind reading 이고 cs 의 퀴즈 주제는 kind quiz 이며 질문 글은 있는데 쪼갤 수 없으면 quiz 이고 no_quiz 다`() {
        val java = okData(path("history/java"))
        assertEquals(JAVA_TOPICS, topicsOf(java).map { it["topic"] }, "설정의 orders 의 차례")
        topicsOf(java).forEach {
            assertEquals("reading", it["kind"], it.toString())
            assertEquals("not_started", it["state"], it.toString())
        }
        val os = okData(path("cs/os"))
        assertEquals(listOf("quiz", "reading", "quiz"), topicsOf(os).map { it["kind"] }, os.toString())
        assertEquals(listOf("not_started", "not_started", "no_quiz"), topicsOf(os).map { it["state"] }, os.toString())
        assertEquals(setOf("topic", "name", "kind", "state", "questions_total", "questions_answered", "questions_correct"), topicsOf(os).first().keys)
    }

    @Test
    fun `reading 주제는 git 으로 질문과 정답 글을 읽지 않는다`() {
        okData(paths())
        okData(path("history/java"))
        val readingReads = fakeNotes.everyReadPath().filter { read -> (POST_TOPICS + CS_READING).any { read.startsWith("$it/") } }
        assertEquals(emptyList<String>(), readingReads, "질문 글이 없는 주제를 git 으로 읽었다")
    }

    // ── 읽음의 저장 ───────────────────────────────────────

    @Test
    fun `읽음을 저장하면 응답은 topic read marked_at 이고 그 주제는 completed 이며 no-store 다`() {
        val (cookie, _) = knownVisitor()
        val response = mark(JDK_10, true, cookie)
        val data = okData(response)
        assertNoStore(response)
        assertEquals(setOf("topic", "read", "marked_at"), data.keys, data.toString())
        assertEquals(JDK_10, data["topic"])
        assertEquals(true, data["read"])
        assertEquals(NOW, Instant.parse(data["marked_at"] as String), "marked_at 은 주입한 시계의 지금")

        val java = okData(path("history/java", cookie))
        assertEquals("completed", topic(java, JDK_10)["state"])
        assertEquals("not_started", topic(java, JDK_11)["state"])
        assertEquals(nextOf(JDK_11), java["next_topic"], "읽은 편 다음의 편이 next_topic")
        val summary = pathSummary(okData(paths(cookie)), "history/java")
        assertEquals(1, summary["topics_completed"])
        assertEquals(5, summary["topics_total"])
    }

    @Test
    fun `cs 의 reading 주제도 읽음으로 끝내고 퀴즈를 끝낸 뒤의 next_topic 이 된다`() {
        val (cookie, visitor) = knownVisitor()
        putAttempt(visitor, PROCESS, kst(daysAgo(1), 9), Grade.CORRECT)
        val before = okData(path("cs/os", cookie))
        assertEquals(nextOf(CS_READING), before["next_topic"], "읽을 글도 다음 주제다")

        markOk(CS_READING, true, cookie)
        val after = okData(path("cs/os", cookie))
        assertEquals("completed", topic(after, CS_READING)["state"])
        assertNull(after["next_topic"], "no_quiz 인 03-broken 은 건너뛴다: $after")
        assertEquals(2, pathSummary(okData(paths(cookie)), "cs/os")["topics_completed"])
    }

    @Test
    fun `읽음을 취소하면 not_started 로 돌아간다`() {
        val (cookie, _) = knownVisitor()
        markOk(JDK_10, true, cookie)
        clock.advance(Duration.ofMinutes(1))
        val data = markOk(JDK_10, false, cookie)
        assertEquals(false, data["read"])
        assertEquals(clock.instant(), Instant.parse(data["marked_at"] as String))
        assertEquals("not_started", stateOf(JDK_10, cookie))
    }

    @Test
    fun `읽음 취소 다시 읽음이면 상태는 읽음이고 같은 시각의 표시도 나중의 것이 이긴다`() {
        val (cookie, _) = knownVisitor()
        markOk(JDK_10, true, cookie)
        markOk(JDK_10, false, cookie)
        markOk(JDK_10, true, cookie)
        assertEquals("completed", stateOf(JDK_10, cookie), "같은 시각의 읽음 · 취소 · 읽음")

        markOk(JDK_11, true, cookie)
        markOk(JDK_11, false, cookie)
        assertEquals("not_started", stateOf(JDK_11, cookie), "같은 시각의 읽음 · 취소")
    }

    @Test
    fun `다른 방문자의 표시가 섞이지 않는다`() {
        val (mine, _) = knownVisitor()
        val (others, _) = knownVisitor()
        markOk(JDK_10, true, others)
        markOk(JDK_11, true, others)

        val myJava = okData(path("history/java", mine))
        assertEquals("loaded", myJava["progress"])
        assertTrue(topicsOf(myJava).all { it["state"] == "not_started" }, myJava.toString())
        assertEquals(0, pathSummary(okData(paths(mine)), "history/java")["topics_completed"])
        assertEquals(emptyList<Any?>(), daysOf(okData(history(mine))))
        assertEquals(0, okData(myRecords(mine))["reading_marks"])

        assertEquals("completed", stateOf(JDK_10, others))
        assertEquals(2, okData(myRecords(others))["reading_marks"])
    }

    // ── 거절 ──────────────────────────────────────────────

    @Test
    fun `질문 글이 있는 주제에 읽음을 보내면 409 quiz_topic 이고 방문자와 표시가 생기지 않는다`() {
        listOf(PROCESS, BROKEN, PLAYGROUND_GRID, RAG).forEach { quizTopic ->
            val response = mark(quizTopic, true)
            assertEquals(409, response.status, "$quizTopic: ${response.contentAsString}")
            assertEquals("quiz_topic", errorCode(response), quizTopic)
            assertNoStore(response)
            assertNoSetCookie(response)
        }
        assertTrue(records.visitorsByHash.isEmpty(), "거절된 요청이 방문자를 만들었다: ${records.visitorsByHash}")

        val (cookie, _) = knownVisitor()
        val response = mark(BROKEN, true, cookie)
        assertEquals(409, response.status, response.contentAsString)
        assertEquals("quiz_topic", errorCode(response))
        assertEquals("no_quiz", stateOf(BROKEN, cookie), "no_quiz 인 주제는 읽음으로 끝낼 수 없다")
        assertEquals(0, okData(myRecords(cookie))["reading_marks"])
    }

    @Test
    fun `경로의 주제가 아니면 404 not_found 이고 방문자를 만들지 않고 쿠키를 내리지 않는다`() {
        listOf(
            "history/java",                  // 영역 폴더 자신
            "history/web/era",               // 묶음 폴더 자신
            OLD_COLLECTION,                  // 설정 밖의 폴더
            "history/java/jdk-9.9",          // 트리에 없는 주제
            "history/kotlin/01-a",           // 설정에 없는 영역
        ).forEach { outside ->
            val response = mark(outside, true)
            assertEquals(404, response.status, "$outside: ${response.contentAsString}")
            assertEquals("not_found", errorCode(response), outside)
            assertNoStore(response)
            assertNoSetCookie(response)
        }
        assertTrue(records.visitorsByHash.isEmpty(), "거절된 요청이 방문자를 만들었다: ${records.visitorsByHash}")
    }

    @Test
    fun `숨김 폴더와 실습 폴더와 글 파일의 경로는 404 또는 422 이고 방문자를 만들지 않는다`() {
        listOf(
            "docs/notes",
            "templates/page",
            "$PROCESS/practice/01-ex",
            "$PROCESS/practice",
            "$JDK_10/post.md",
        ).forEach { hidden ->
            val response = mark(hidden, true)
            assertTrue(response.status == 404 || response.status == 422, "$hidden: ${response.status} ${response.contentAsString}")
            assertNoSetCookie(response)
        }
        assertTrue(records.visitorsByHash.isEmpty(), "거절된 요청이 방문자를 만들었다: ${records.visitorsByHash}")
    }

    @Test
    fun `경로 조작은 404 또는 422 이고 방문자를 만들지 않는다`() {
        val (cookie, _) = knownVisitor()
        listOf(
            "history/java/../java/jdk-1.0", "/history/java/jdk-1.0", "history//java/jdk-1.0", "history/java/./jdk-1.0",
            "history/java/jdk-1.0/", "../history/java/jdk-1.0", ".git/config", "history/java/jdk-1.0\nFAKE", "history\\java\\jdk-1.0",
        ).forEach { forged ->
            listOf(null, cookie).forEach { presented ->
                val response = mark(forged, true, presented)
                assertTrue(response.status == 404 || response.status == 422, "$forged: ${response.status} ${response.contentAsString}")
                assertNoSetCookie(response)
            }
        }
        assertEquals(1, records.visitorsByHash.size, "거절된 요청이 방문자를 만들었다")
        assertEquals("not_started", stateOf(JDK_10, cookie), "조작된 경로가 그 편의 표시로 남았다")
        assertEquals(0, okData(myRecords(cookie))["reading_marks"])
    }

    @Test
    fun `본문의 칸이 없거나 꼴이 틀리면 422 invalid_request 이고 no-store 이며 방문자를 만들지 않는다`() {
        listOf(
            emptyMap(),
            mapOf("topic" to JDK_10),
            mapOf("read" to true),
            mapOf("topic" to JDK_10, "read" to null),
            mapOf("topic" to null, "read" to true),
            mapOf("topic" to "", "read" to true),
        ).forEach { request ->
            val response = postReading(request)
            assertEquals(422, response.status, "$request: ${response.contentAsString}")
            assertEquals("invalid_request", errorCode(response), request.toString())
            assertNoStore(response)
            assertNoSetCookie(response)
        }
        assertTrue(records.visitorsByHash.isEmpty(), records.visitorsByHash.toString())
    }

    @Test
    fun `본문을 읽을 수 없으면 422 이고 방문자를 만들지 않는다`() {
        listOf(
            """{""",
            """{"topic": "$JDK_10", "read": "yes"}""",
            """{"topic": ["$JDK_10"], "read": true}""",
            """{"topic": "$JDK_10", "read": {"value": true}}""",
            """[]""",
        ).forEach { text ->
            val response = postRaw(text)
            assertEquals(422, response.status, "$text: ${response.contentAsString}")
            assertNoSetCookie(response)
        }
        assertTrue(records.visitorsByHash.isEmpty(), records.visitorsByHash.toString())
    }

    @Test
    fun `본문이 상한보다 크면 거절하고 방문자를 만들지 않는다`() {
        val response = postRaw("""{"topic": "$JDK_10", "read": true, "padding": "${"x".repeat(64 * 1024)}"}""")
        assertTrue(response.status in 400..499, "${response.status} ${response.contentAsString.take(200)}")
        assertNoSetCookie(response)
        assertTrue(records.visitorsByHash.isEmpty(), records.visitorsByHash.toString())
    }

    @Test
    fun `Content-Type 이 application json 이 아니면 4xx 로 거절하고 방문자와 표시가 생기지 않는다`() {
        val text = """{"topic": "$JDK_10", "read": true}"""
        listOf(MediaType.TEXT_PLAIN, MediaType.APPLICATION_FORM_URLENCODED, null).forEach { type ->
            val response = postRaw(text, contentType = type)
            assertTrue(response.status in 400..499, "$type: ${response.status} ${response.contentAsString}")
            assertNoSetCookie(response)
        }
        val form = perform(MockMvcRequestBuilders.post("/api/learning/reading").contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .param("topic", JDK_10).param("read", "true"), null)
        assertTrue(form.status in 400..499, "${form.status} ${form.contentAsString}")
        assertNoSetCookie(form)
        assertTrue(records.visitorsByHash.isEmpty(), "다른 꼴의 요청이 방문자를 만들었다: ${records.visitorsByHash}")

        val (cookie, _) = knownVisitor()
        val known = postRaw(text, cookie, MediaType.TEXT_PLAIN)
        assertTrue(known.status in 400..499, "${known.status} ${known.contentAsString}")
        assertEquals("not_started", stateOf(JDK_10, cookie), "다른 꼴의 요청이 표시를 남겼다")
    }

    // ── 방문자 ────────────────────────────────────────────

    @Test
    fun `쿠키가 없으면 첫 읽음에서 방문자를 만들고 쿠키를 내린다`() {
        val response = mark(JDK_10, true)
        val data = okData(response)
        assertEquals(true, data["read"])
        val token = issuedToken(response) ?: fail("쿠키를 내리지 않았다: ${response.getHeaders("Set-Cookie")}")
        assertTrue(VisitorToken.isWellFormed(token), token)
        val line = response.getHeaders("Set-Cookie").single { it.startsWith("study_visitor=") }
        assertTrue(line.contains("HttpOnly") && line.contains("Path=/"), line)
        assertEquals(setOf(VisitorToken.hash(token)), records.visitorsByHash.keys, "방문자 하나를 만든다")

        val cookie = Cookie("study_visitor", token)
        assertEquals("completed", stateOf(JDK_10, cookie))
        assertEquals("loaded", okData(history(cookie))["progress"])
    }

    @Test
    fun `모르는 토큰이면 새 방문자를 만들고 새 토큰을 내린다`() {
        val forged = "U".repeat(43)
        val response = mark(JDK_10, true, Cookie("study_visitor", forged))
        okData(response)
        val token = issuedToken(response) ?: fail("쿠키를 내리지 않았다")
        assertNotEquals(forged, token, "지어낸 토큰을 그대로 쓰면 안 된다")
        assertEquals(setOf(VisitorToken.hash(token)), records.visitorsByHash.keys)
    }

    @Test
    fun `방문자가 없는 첫 read false 는 방문자를 만들지 않고 200 이고 marked_at 은 null 이다`() {
        listOf(null, Cookie("study_visitor", "U".repeat(43))).forEach { cookie ->
            val response = mark(JDK_10, false, cookie)
            assertEquals(mapOf("topic" to JDK_10, "read" to false, "marked_at" to null), okData(response))
            assertNoStore(response)
            assertNoSetCookie(response)
        }
        assertTrue(records.visitorsByHash.isEmpty(), records.visitorsByHash.toString())
    }

    @Test
    fun `같은 상태를 다시 보내면 200 이고 새 표시로 세지 않는다`() {
        val (cookie, _) = knownVisitor()
        clock.instant = kst(daysAgo(2), 10)
        markOk(JDK_10, true, cookie)
        clock.instant = NOW
        val again = markOk(JDK_10, true, cookie)
        assertEquals(true, again["read"])

        val data = okData(history(cookie))
        assertEquals(listOf(daysAgo(2).toString()), daysOf(data).map { it["date"] }, "다시 보낸 날(오늘)은 표시한 날이 아니다")
        assertEquals(1, day(data, daysAgo(2))["read"])
    }

    @Test
    fun `하루 표시 상한 300 을 넘으면 429 daily_limit 이고 상태가 바뀌지 않으며 한국 날짜가 바뀌면 다시 받는다`() {
        val (cookie, _) = knownVisitor()
        clock.instant = kst(TODAY, 23, 59)                    // 한국 12-06 23:59 = UTC 12-06 14:59
        (1..300).forEach { count ->
            val response = mark(JDK_10, count % 2 == 1, cookie)
            assertEquals(200, response.status, "$count 번째: ${response.contentAsString}")
        }
        // 300 번째가 취소 — 지금은 읽기 전
        val over = mark(JDK_10, true, cookie)
        assertEquals(429, over.status, over.contentAsString)
        assertEquals("daily_limit", errorCode(over))
        assertNoStore(over)
        assertEquals("not_started", stateOf(JDK_10, cookie), "상한을 넘은 표시가 남았다")

        val same = mark(JDK_10, false, cookie)
        assertEquals(200, same.status, "같은 상태의 재요청은 상한에 닿았어도 200: ${same.contentAsString}")

        clock.instant = kst(TODAY.plusDays(1), 0)              // 한국 12-07 00:00 = UTC 12-06 15:00 — UTC 날짜는 그대로
        val nextDay = mark(JDK_10, true, cookie)
        assertEquals(200, nextDay.status, "한국 날짜가 바뀌면 다시 받는다: ${nextDay.contentAsString}")
        assertEquals("completed", stateOf(JDK_10, cookie))
    }

    @Test
    fun `읽음의 저장은 판의 질문 수 계산을 기다리지 않는다`() {
        val (cookie, _) = knownVisitor()
        val gate = CountDownLatch(1)
        notes.gate = gate
        val executor = Executors.newFixedThreadPool(2)
        try {
            val blocked = executor.submit<Int> { paths().status }      // 판의 계산을 시작해 글 읽기에서 막힌다
            Thread.sleep(300)
            val write = executor.submit<MockHttpServletResponse> { mark(JDK_10, true, cookie) }
            val response = write.get(5, TimeUnit.SECONDS)               // 계산을 기다리면 여기서 시간이 넘는다
            okData(response)
            assertFalse(blocked.isDone, "판의 계산이 막혀 있지 않았다 — 테스트의 준비가 틀렸다")
            val conflict = executor.submit<MockHttpServletResponse> { mark(PROCESS, true, cookie) }.get(5, TimeUnit.SECONDS)
            assertEquals(409, conflict.status, "질문 글이 있는 주제는 계산과 무관하게 409: ${conflict.contentAsString}")
            gate.countDown()
            blocked.get(30, TimeUnit.SECONDS)
        } finally {
            gate.countDown()
            executor.shutdownNow()
        }
        assertEquals("completed", stateOf(JDK_10, cookie))
    }

    @Test
    fun `트리를 읽지 못하면 503 content_unavailable 이고 아무것도 만들지 않는다`() {
        val (cookie, _) = knownVisitor()
        tree.failing = true
        listOf(null, cookie).forEach { presented ->
            val response = mark(JDK_10, true, presented)
            assertEquals(503, response.status, response.contentAsString)
            assertEquals("content_unavailable", errorCode(response))
            assertNoStore(response)
            assertNoSetCookie(response)
        }
        tree.failing = false
        assertEquals(1, records.visitorsByHash.size, "방문자를 만들었다")
        assertEquals("not_started", stateOf(JDK_10, cookie))
    }

    @Test
    fun `응답과 로그에 쿠키의 토큰과 그 해시가 없다`() {
        val (cookie, _) = knownVisitor()
        val responses = listOf(mark(JDK_10, true, cookie), mark(PROCESS, true, cookie), mark("history/java", true, cookie), postReading(emptyMap(), cookie))
        val issued = mark(JDK_11, true)
        val newToken = issuedToken(issued) ?: fail("쿠키를 내리지 않았다")
        (responses + issued).forEach { response ->
            assertFalse(response.contentAsString.contains(cookie.value), response.contentAsString)
            assertFalse(response.contentAsString.contains(newToken), response.contentAsString)
        }
        val joined = logs.lines.joinToString("\n")
        listOf(cookie.value, VisitorToken.hash(cookie.value), newToken, VisitorToken.hash(newToken)).forEach { secret ->
            assertFalse(joined.contains(secret), "로그에 토큰 또는 그 해시가 있다")
        }
    }

    // ── 히스토리 ──────────────────────────────────────────

    @Test
    fun `읽음 표시만 있는 날도 days 에 있고 answered 는 0 이며 read 는 그날 읽음인 주제의 수다`() {
        val (cookie, visitor) = knownVisitor()
        clock.instant = kst(daysAgo(2), 9)
        markOk(JDK_10, true, cookie)
        markOk(JDK_11, true, cookie)
        clock.instant = kst(TODAY, 9)
        markOk(DATABASE_ERA, true, cookie)
        putAttempt(visitor, PROCESS, kst(TODAY, 10), Grade.CORRECT)
        clock.instant = NOW

        val data = okData(history(cookie))
        assertEquals(listOf(TODAY.toString(), daysAgo(2).toString()), daysOf(data).map { it["date"] })
        val earlier = day(data, daysAgo(2))
        assertEquals(0, earlier["answered"])
        assertEquals(0, earlier["correct"])
        assertEquals(2, earlier["read"])
        assertEquals(emptyList<Any?>(), earlier["topics"])
        assertEquals(setOf(mapOf("topic" to JDK_10, "name" to "jdk-1.0"), mapOf("topic" to JDK_11, "name" to "jdk-1.1")),
            (earlier["completed"] as List<*>).toSet(), "읽음으로 끝낸 편은 그 날의 completed")
        val today = day(data, TODAY)
        assertEquals(1, today["answered"])
        assertEquals(1, today["read"])
        assertTrue((today["completed"] as List<*>).contains(mapOf("topic" to DATABASE_ERA, "name" to "01-관계형-시대")), today.toString())
        assertTrue((today["completed"] as List<*>).contains(mapOf("topic" to PROCESS, "name" to "01-process")), today.toString())
    }

    @Test
    fun `날 하나의 칸에 read 가 더해진다`() {
        val (cookie, _) = knownVisitor()
        markOk(JDK_10, true, cookie)
        val today = day(okData(history(cookie)), TODAY)
        assertEquals(setOf("date", "answered", "correct", "read", "topics", "completed"), today.keys, today.toString())
    }

    @Test
    fun `취소만 한 날은 days 에 없다`() {
        val (cookie, _) = knownVisitor()
        clock.instant = kst(daysAgo(3), 9)
        markOk(JDK_10, true, cookie)
        clock.instant = kst(daysAgo(1), 9)
        markOk(JDK_10, false, cookie)
        clock.instant = NOW

        assertEquals(emptyList<Any?>(), daysOf(okData(history(cookie))), "지금 읽음이 아닌 편은 어느 날에도 세지 않는다")
    }

    @Test
    fun `읽음 취소 다시 읽음이면 마지막 읽음의 날에만 센다`() {
        val (cookie, _) = knownVisitor()
        clock.instant = kst(daysAgo(3), 9)
        markOk(JDK_10, true, cookie)
        clock.instant = kst(daysAgo(2), 9)
        markOk(JDK_10, false, cookie)
        clock.instant = kst(TODAY, 9)
        markOk(JDK_10, true, cookie)
        clock.instant = NOW

        val data = okData(history(cookie))
        assertEquals(listOf(TODAY.toString()), daysOf(data).map { it["date"] })
        assertEquals(1, day(data, TODAY)["read"])
        assertEquals(listOf(mapOf("topic" to JDK_10, "name" to "jdk-1.0")), day(data, TODAY)["completed"])
    }

    @Test
    fun `current_path 와 resume 은 가장 나중의 읽음 표시도 활동으로 본다`() {
        val (cookie, visitor) = knownVisitor()
        putAttempt(visitor, PROCESS, kst(daysAgo(2), 9))
        clock.instant = kst(daysAgo(1), 9)
        markOk(JAVA_5, true, cookie)
        clock.instant = NOW

        val current = okData(history(cookie))["current_path"] as Map<*, *>?
        assertEquals("history/java", current?.get("id"), "가장 나중의 활동은 history/java 의 읽음: $current")
        assertEquals(1, current?.get("topics_completed"))
        assertEquals(mapOf("path_id" to "history/java", "topic" to JDK_10, "name" to "jdk-1.0"), okData(paths(cookie))["resume"])
    }

    @Test
    fun `읽음의 취소는 활동이 아니다`() {
        val (cookie, visitor) = knownVisitor()
        clock.instant = kst(daysAgo(3), 9)
        markOk(JAVA_5, true, cookie)
        putAttempt(visitor, PROCESS, kst(daysAgo(2), 9))
        clock.instant = kst(daysAgo(1), 9)
        markOk(JAVA_5, false, cookie)
        clock.instant = NOW

        assertEquals(mapOf("path_id" to "cs/os", "topic" to PROCESS, "name" to "01-process"), okData(paths(cookie))["resume"])
        assertEquals("cs/os", (okData(history(cookie))["current_path"] as Map<*, *>?)?.get("id"))
    }

    @Test
    fun `history java 를 끝내면 resume 은 같은 갈래의 다음 경로 history spring 의 첫 편이다`() {
        val (cookie, _) = knownVisitor()
        JAVA_TOPICS.forEach { markOk(it, true, cookie) }

        assertNull(okData(path("history/java", cookie))["next_topic"])
        assertEquals(mapOf("path_id" to "history/spring", "topic" to SPRING_FIRST, "name" to "framework-1.x"), okData(paths(cookie))["resume"])
        assertEquals("history/spring", (okData(history(cookie))["current_path"] as Map<*, *>?)?.get("id"))
    }

    @Test
    fun `cs 의 마지막 경로를 끝내도 resume 은 history 로 넘어가지 않는다`() {
        val (cookie, visitor) = knownVisitor()
        putAttempt(visitor, RAG, kst(daysAgo(1), 9), Grade.CORRECT)

        assertNull(okData(path("cs/ai-engineering", cookie))["next_topic"])
        val list = okData(paths(cookie))
        assertTrue(list.containsKey("resume") && list["resume"] == null, "cs 를 끝내도 history · playground 로 가지 않는다: ${list["resume"]}")
        val data = okData(history(cookie))
        assertTrue(data.containsKey("current_path") && data["current_path"] == null, data.toString())
    }

    @Test
    fun `history 의 마지막 경로를 끝내도 resume 은 playground 로 넘어가지 않는다`() {
        val (cookie, _) = knownVisitor()
        SPRING_TOPICS.forEach { markOk(it, true, cookie) }

        val list = okData(paths(cookie))
        assertTrue(list.containsKey("resume") && list["resume"] == null, "history 의 뒤에는 따라갈 경로가 없다: ${list["resume"]}")
    }

    @Test
    fun `묶음 폴더 안의 편도 읽음으로 끝낸다`() {
        val (cookie, _) = knownVisitor()
        markOk(WEB_BUNDLED, true, cookie)
        val web = okData(path("history/web", cookie))
        assertEquals("completed", topic(web, WEB_BUNDLED)["state"])
        assertEquals("era/01-a", topic(web, WEB_BUNDLED)["name"])
    }

    // ── 수와 지우기 ─────────────────────────────────────────

    @Test
    fun `my-records 의 reading_marks 는 지금 읽음인 서로 다른 주제의 수다`() {
        val (cookie, _) = knownVisitor()
        markOk(JDK_10, true, cookie)
        markOk(JDK_11, true, cookie)
        markOk(JDK_11, true, cookie)                           // 같은 상태 — 줄이 늘지 않는다
        markOk(JAVA_10, true, cookie)
        markOk(JAVA_10, false, cookie)                         // 취소 — 지금 읽음이 아니다
        markOk(JAVA_AFTER, true, cookie)
        markOk(JAVA_AFTER, false, cookie)
        markOk(JAVA_AFTER, true, cookie)                       // 다시 읽음 — 주제 하나

        val response = myRecords(cookie)
        val data = okData(response)
        assertEquals(3, data["reading_marks"], data.toString())
        assertEquals(0, data["quiz_attempts"])
        assertNoSetCookie(response)
    }

    @Test
    fun `쿠키가 없으면 reading_marks 는 0 이다`() {
        assertEquals(0, okData(myRecords())["reading_marks"])
    }

    @Test
    fun `내 기록 지우기의 응답에 reading_marks 가 있고 지운 뒤에는 표시가 남지 않는다`() {
        val (cookie, visitor) = knownVisitor()
        markOk(JDK_10, true, cookie)
        markOk(JDK_11, true, cookie)
        putAttempt(visitor, PROCESS, kst(TODAY, 9))

        val deleted = okData(deleteMyRecords(cookie))
        assertEquals(2, deleted["reading_marks"], deleted.toString())
        assertEquals(1, deleted["deleted_attempts"])
        assertTrue(records.visitorsByHash.isEmpty(), "방문자 줄이 남았다")

        assertEquals(0, okData(myRecords(cookie))["reading_marks"])
        assertEquals("none", okData(path("history/java", cookie))["progress"])
    }
}
