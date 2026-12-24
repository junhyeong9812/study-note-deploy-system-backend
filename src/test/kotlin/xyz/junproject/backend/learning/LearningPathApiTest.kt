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
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.progress.usecase.AnswerSubmission
import xyz.junproject.backend.progress.usecase.FakeProgressRecords
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.progress.usecase.Visitor
import xyz.junproject.backend.quiz.FakeNoteSource
import xyz.junproject.backend.quiz.MutableClock
import xyz.junproject.backend.quiz.domain.QuizSplitResult
import xyz.junproject.backend.quiz.domain.QuizSplitter
import xyz.junproject.backend.shared.infra.RequestLog
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * 학습 경로의 조회 API(⑩ S4 조각 1 · T1) — `GET /api/learning/paths` · `GET /api/learning/path?id=`.
 * 명세 `docs/cross-cutting/plans/2026-12-06/learning-path/requirement-spec.md` 의 0절(조각 1) · 2절 불변식 · 9절 "T1 의 계약".
 *
 * 구현의 클래스 이름에 기대지 않는다 — 실제 앱의 문맥을 세우고 HTTP 로 부른다. 내용 저장소 · 공부 기록 · 요청 로그만 가짜로 갈아 끼운다
 * (@Primary — 실습이 쓰는 실제 GitRepository · 기록 DB 의 실제 저장소는 그대로 두고, 그 둘을 인터페이스로 받는 곳만 가짜를 받는다).
 * 공부 기록은 [StudyProgressService] 로 닿는다(퀴즈와 같은 규칙 — 저장소를 바로 부르지 않는다).
 * 한 문맥을 테스트 사이에 함께 쓰므로 테스트마다 새 판(SHA)을 만든다 — 판으로 기억하는 계산이 앞 테스트의 것을 쓰지 않게.
 */
@SpringBootTest(
    properties = [
        "study.db.url=jdbc:postgresql://127.0.0.1:1/study",
        "study.db.user=study",
        "study.db.password=unused",
        "management.health.redis.enabled=false",
    ],
)
@Import(LearningPathApiTest.Fakes::class)
@DirtiesContext
class LearningPathApiTest {

    companion object {
        /** 한국 시각 2026-11-25 10:00 */
        val NOW: Instant = Instant.parse("2026-11-25T01:00:00Z")
        val TODAY: LocalDate = LocalDate.of(2026, 11, 25)
        /** 시도의 기준 시각 — 그 뒤로 분 단위로 쌓는다 */
        val EARLIER: Instant = Instant.parse("2026-11-20T01:00:00Z")

        val notes = FakeNoteSource()
        val records = FakeProgressRecords()
        val clock = MutableClock(NOW)
        val requestLog = RequestLog(mockk(relaxed = true))

        val json: JsonMapper = JsonMapper.builder().build()

        /** 설정의 묶음과 차례 — 트리에 없는 영역(language)은 뺀 기대값 */
        val EXPECTED_GROUPS: List<Pair<String, List<String>>> = listOf(
            "part-0" to listOf("math", "data-structure", "algorithm"),
            "part-1" to listOf("architecture", "os"),
            "part-2" to listOf("network", "security"),
            "part-3" to listOf("database"),
            "part-4" to listOf("distributed", "reliability"),
            "part-5" to listOf("software-design", "domain-modeling", "testing", "api-design", "web-platform", "engineering-practice"),
            "part-6" to listOf("data-engineering", "data-analysis"),
            "part-7" to listOf("ai-engineering"),
        )

        /** 퀴즈가 있는 주제 → 질문 수. 일부러 이름순이 아닌 차례로 둔다 */
        val QUIZ_TOPICS: Map<String, Int> = linkedMapOf(
            "cs/os/05-scheduling" to 1,
            "cs/os/02-thread" to 2,
            "cs/os/01-process" to 3,
            "cs/os/06-group/01-nested" to 1,
            "cs/architecture/02-memory" to 1,
            "cs/architecture/01-cpu" to 1,
            "cs/math/01-sets" to 1,
            "cs/data-structure/01-array" to 1,
            "cs/algorithm/01-sort" to 1,
            "cs/network/01-tcp" to 1,
            "cs/security/01-tls" to 1,
            "cs/database/01-index" to 1,
            "cs/distributed/01-consensus" to 1,
            "cs/reliability/01-slo" to 1,
            "cs/software-design/01-solid" to 1,
            "cs/domain-modeling/01-aggregate" to 1,
            "cs/testing/01-unit" to 1,
            "cs/api-design/01-rest" to 1,
            "cs/web-platform/01-http-cache" to 1,
            "cs/engineering-practice/01-review" to 1,
            "cs/data-engineering/01-etl" to 1,
            "cs/data-analysis/01-sql" to 1,
            "cs/ai-engineering/01-rag" to 1,
            // 설정에 없는 cs 폴더(옛 컬렉션)와 cs 밖
            "cs/foundations/01-old" to 1,
            "playground/java/01-hello" to 1,
        )

        const val PROCESS = "cs/os/01-process"
        const val THREAD = "cs/os/02-thread"
        const val READING = "cs/os/03-reading"
        const val BROKEN = "cs/os/04-broken"
        const val SCHEDULING = "cs/os/05-scheduling"
        /** cs/os 의 주제 — 바로 아래의 주제가 이름순, 06-group 은 묶음 폴더라(아래에 폴더가 있다) 설정에 자리가 없어 맨 뒤에 그 안의 주제를 펼친다 */
        val OS_TOPICS = listOf(PROCESS, THREAD, READING, BROKEN, SCHEDULING, "cs/os/06-group/01-nested")

        /** 응답에 나오면 안 되는 글자 — 질문 · 정답 · 요약의 본문, 내가 쓴 답 */
        val BODY_MARKERS = listOf("QUESTION-MARK", "ANSWER-MARK", "ANSWER-TITLE", "SUMMARY-MARK", "MY-ANSWER-MARK")

        fun questionsText(marker: String, count: Int): String =
            "# $marker — 질문\n\n## 질문\n\n" + (1..count).joinToString("\n") { number -> "$number. QUESTION-MARK $marker 의 질문 $number 은 무엇인가?" } + "\n"

        fun answersText(marker: String, count: Int): String =
            "# $marker — 정답\n\n## 정답\n\n" + (1..count).joinToString("\n\n") { number -> "### $number. ANSWER-TITLE $marker $number\n\nANSWER-MARK $marker 의 정답 $number" } + "\n"

        /** 지금 판의 글 전부(경로 → 글) */
        fun contentFiles(): Map<String, String> {
            val files = linkedMapOf<String, String>()
            QUIZ_TOPICS.forEach { (topic, count) ->
                files["$topic/1-question.md"] = questionsText(topic, count)
                files["$topic/2-summary.md"] = "# 요약\n\nSUMMARY-MARK $topic\n"
                files["$topic/3-answer.md"] = answersText(topic, count)
            }
            // 퀴즈 파일이 없는 주제(요약만)
            files["$READING/2-summary.md"] = "# 요약\n\nSUMMARY-MARK $READING\n"
            // 정답이 모자라 쪼갤 수 없는 주제(질문 2 · 정답 1)
            files["$BROKEN/1-question.md"] = questionsText(BROKEN, 2)
            files["$BROKEN/3-answer.md"] = answersText(BROKEN, 1)
            // 영역 폴더 바로 아래의 글 — 주제가 아니다
            files["cs/os/README.md"] = "# os\n\nSUMMARY-MARK os readme\n"
            return files
        }

        fun freshSha(): String = (UUID.randomUUID().toString() + UUID.randomUUID().toString()).replace("-", "").take(40)
    }

    /** 가짜를 앱의 문맥에 넣는다 — 인터페이스(NoteSourcePort) · 서비스(StudyProgressService) · 요청 로그로 받는 곳만 가짜를 받는다 */
    @TestConfiguration(proxyBeanMethods = false)
    class Fakes {
        @Bean @Primary
        fun learningTestNotes(): NoteSourcePort = notes

        @Bean @Primary
        fun learningTestRequestLog(): RequestLog = requestLog

        @Bean @Primary
        fun learningTestProgress(): StudyProgressService = StudyProgressService(records, clock, requestLog)
    }

    @Autowired private lateinit var context: WebApplicationContext
    @Autowired private lateinit var treeService: TreeService

    private lateinit var mockMvc: MockMvc
    private lateinit var logs: LogCapture
    private lateinit var sha: String
    private var visitorCount = 0

    @BeforeEach
    fun prepare() {
        sha = freshSha()
        notes.currentHeadFails = false
        notes.failingPaths.clear()
        notes.failingAt.clear()
        notes.current.clear()
        notes.history.clear()
        notes.reads.clear()
        notes.readsAt.clear()
        notes.head = sha
        contentFiles().forEach { (path, text) ->
            notes.history[sha to path] = text
            notes.current[path] = text
        }
        treeService.rebuild("learning-path-test", sha)     // 동기화가 하는 일 — 새 판의 트리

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
    fun close() = logs.close()

    // ── 부르기 · 읽기 ─────────────────────────────────────

    private fun perform(builder: MockHttpServletRequestBuilder, cookie: Cookie?): MockHttpServletResponse =
        mockMvc.perform(builder.apply { if (cookie != null) cookie(cookie) }).andReturn().response

    private fun paths(cookie: Cookie? = null) = perform(MockMvcRequestBuilders.get("/api/learning/paths"), cookie)

    private fun path(id: String?, cookie: Cookie? = null) =
        perform(MockMvcRequestBuilders.get("/api/learning/path").apply { if (id != null) param("id", id) }, cookie)

    @Suppress("UNCHECKED_CAST")
    private fun body(response: MockHttpServletResponse): Map<String, Any?> =
        json.readValue(response.contentAsString, Map::class.java) as Map<String, Any?>

    /** 200 이고 성공의 봉투인지 본 뒤의 data */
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
    private fun groupsOf(data: Map<String, Any?>) = data["groups"] as List<Map<String, Any?>>

    @Suppress("UNCHECKED_CAST")
    private fun pathsOf(group: Map<String, Any?>) = group["paths"] as List<Map<String, Any?>>

    /** 경로 목록에서 그 경로 하나 */
    private fun pathSummary(data: Map<String, Any?>, id: String): Map<String, Any?> =
        groupsOf(data).flatMap(::pathsOf).singleOrNull { it["id"] == id } ?: fail("경로 목록에 $id 가 없다: $data")

    @Suppress("UNCHECKED_CAST")
    private fun topicsOf(data: Map<String, Any?>) = data["topics"] as List<Map<String, Any?>>

    private fun topic(data: Map<String, Any?>, topic: String): Map<String, Any?> =
        topicsOf(data).singleOrNull { it["topic"] == topic } ?: fail("주제 목록에 $topic 이 없다: $data")

    private fun nextTopic(topic: String) = mapOf("topic" to topic, "name" to topic.substringAfterLast("/"))

    private fun assertNoStore(response: MockHttpServletResponse) =
        assertTrue(response.getHeaders("Cache-Control").any { it.contains("no-store") }, "Cache-Control=${response.getHeaders("Cache-Control")}")

    private fun assertNoSetCookie(response: MockHttpServletResponse) =
        assertTrue(response.getHeaders("Set-Cookie").isEmpty(), "Set-Cookie=${response.getHeaders("Set-Cookie")}")

    /** 주제 글(질문 · 정답 파일)을 읽은 수 — 작업 트리 읽기와 판을 지정한 읽기 모두 */
    private fun topicFileReads(): Int =
        notes.everyReadPath().count { it.endsWith("/1-question.md") || it.endsWith("/3-answer.md") }

    // ── 기록 준비(가짜 저장소에 바로 넣는다 — 부른 것으로 세지 않는다) ──

    private fun knownVisitor(): Pair<Cookie, Visitor> {
        visitorCount += 1
        val token = "K".repeat(40) + "%03d".format(visitorCount)
        val visitor = records.createVisitor(VisitorToken.hash(token), TODAY, NOW)
        records.calls.clear()
        return Cookie("study_visitor", token) to visitor
    }

    /** 지금 판의 그 질문의 해시 */
    private fun hashOf(topic: String, number: Int): String {
        val split = QuizSplitter.split(notes.history.getValue(notes.head to "$topic/1-question.md"),
            notes.history.getValue(notes.head to "$topic/3-answer.md")) as QuizSplitResult.Split
        return split.questions.single { it.number == number }.hash
    }

    /** 시도 한 줄 — 채점이 있으면 낸 시각 1분 뒤로 붙인다 */
    private fun putAttempt(
        visitor: Visitor, topic: String, number: Int, minutesAfter: Long, grade: Grade? = null,
        questionHash: String = hashOf(topic, number), contentSha: String = sha,
    ): UUID {
        val attemptId = UUID.randomUUID()
        val submittedAt = EARLIER.plus(Duration.ofMinutes(minutesAfter))
        records.put(visitor.id, AnswerSubmission(attemptId, topic, number, "MY-ANSWER-MARK $topic $number", contentSha, questionHash), submittedAt)
        if (grade != null) records.putGrade(attemptId, grade, submittedAt.plusSeconds(60))
        return attemptId
    }

    /** 그 주제의 질문마다 맞음 하나씩 */
    private fun completeTopic(visitor: Visitor, topic: String, minutesAfter: Long) {
        val count = QUIZ_TOPICS.getValue(topic)
        (1..count).forEach { number -> putAttempt(visitor, topic, number, minutesAfter + number, Grade.CORRECT) }
    }

    // ── 묶음 · 차례 ───────────────────────────────────────

    @Test
    fun `경로 목록은 Part 0 부터 7 까지의 묶음과 설정의 차례 그대로의 경로를 낸다`() {
        val response = paths()
        val data = okData(response)
        assertNoStore(response)
        assertEquals(sha, data["content_sha"])

        val groups = groupsOf(data)
        // 트리에 있는 playground/java 는 언어 묶음 Java(병행)의 경로다(languages · history 와 playground 묶음의 폴더는 이 트리에 없어 빠진다)
        assertEquals(EXPECTED_GROUPS.map { it.first } + "lang-java", groups.map { it["id"] }, data.toString())
        assertEquals((0..7).map { "Part $it" } + "Java", groups.map { it["title"] })
        assertEquals(listOf(true) + List(7) { false } + true, groups.map { it["parallel"] }, "Part 0 과 언어 묶음만 병행이다")
        EXPECTED_GROUPS.zip(groups).forEach { (expected, group) ->
            assertEquals(expected.second.map { "cs/$it" }, pathsOf(group).map { it["id"] }, "${expected.first} 의 경로와 차례")
            assertEquals(expected.second, pathsOf(group).map { it["name"] }, "${expected.first} 의 경로 이름")
        }
    }

    @Test
    fun `설정에 없는 cs 폴더와 cs 밖의 폴더는 경로에 없다`() {
        val data = okData(paths())
        val ids = groupsOf(data).flatMap(::pathsOf).map { it["id"] }
        assertFalse(ids.contains("cs/foundations"), ids.toString())
        // 조각 2: cs 밖의 경로는 설정의 뿌리(languages · history · playground)의 것뿐 — 이 트리에서는 playground/java 하나
        assertEquals(listOf("playground/java"), ids.filterNot { it.toString().startsWith("cs/") }, ids.toString())

        val response = path("cs/foundations")
        assertEquals(404, response.status, response.contentAsString)
        assertEquals("not_found", errorCode(response))
    }

    @Test
    fun `트리에 없는 영역은 빠지고 나머지는 답하며 WARN 한 줄을 남긴다`() {
        val response = paths()
        val data = okData(response)
        val ids = groupsOf(data).flatMap(::pathsOf).map { it["id"] }
        assertFalse(ids.contains("cs/language"), ids.toString())
        // 조각 2: playground/java 경로 하나가 더해진다
        assertEquals(EXPECTED_GROUPS.sumOf { it.second.size } + 1, ids.size, ids.toString())
        assertTrue(logs.lines.any { it.startsWith("WARN") && it.contains("language") },
            "트리에 없는 영역(language)의 WARN 이 없다: ${logs.lines.filter { it.startsWith("WARN") }}")
    }

    @Test
    fun `영역 안의 주제는 바로 아래 주제 폴더의 이름순 뒤에 묶음 안의 주제이고 name 은 영역에서부터의 상대 경로다`() {
        val response = path("cs/os")
        val data = okData(response)
        assertNoStore(response)
        assertEquals("cs/os", data["id"])
        assertEquals("os", data["name"])
        assertEquals(sha, data["content_sha"])
        assertEquals(OS_TOPICS, topicsOf(data).map { it["topic"] }, "06-group(아래에 폴더가 있다)은 펼친다 · README 는 주제가 아니다")
        assertEquals(OS_TOPICS.map { it.removePrefix("cs/os/") }, topicsOf(data).map { it["name"] })
    }

    // ── 응답에 싣지 않는 것 ─────────────────────────────────

    @Test
    fun `응답에 글의 본문 칸이 없다 - 질문 정답 요약 내 답의 글자가 없고 주제의 칸은 상태와 수뿐이다`() {
        val (cookie, visitor) = knownVisitor()
        putAttempt(visitor, PROCESS, 1, 1, Grade.CORRECT)
        putAttempt(visitor, THREAD, 1, 2)

        listOf(paths(), paths(cookie), path("cs/os"), path("cs/os", cookie)).forEach { response ->
            assertEquals(200, response.status, response.contentAsString)
            BODY_MARKERS.forEach { marker -> assertFalse(response.contentAsString.contains(marker), "본문($marker)이 응답에 있다: ${response.contentAsString}") }
        }
        val data = okData(path("cs/os", cookie))
        topicsOf(data).forEach { item ->
            // 조각 2: 주제마다 종류(kind)가 더해진다
            assertEquals(setOf("topic", "name", "kind", "state", "questions_total", "questions_answered", "questions_correct"), item.keys, item.toString())
        }
    }

    // ── 쿠키 ─────────────────────────────────────────────

    @Test
    fun `쿠키가 없으면 progress 는 none 이고 방문자를 만들지 않고 쿠키를 내리지 않는다`() {
        val listResponse = paths()
        val pathResponse = path("cs/os")
        val list = okData(listResponse)
        val single = okData(pathResponse)

        assertEquals("none", list["progress"])
        assertEquals("none", single["progress"])
        assertTrue(list.containsKey("resume") && list["resume"] == null, "기록이 없으면 resume 은 null: $list")
        assertNoSetCookie(listResponse)
        assertNoSetCookie(pathResponse)
        assertTrue(records.visitorsByHash.isEmpty(), "방문자 표가 그대로여야 한다: ${records.visitorsByHash}")
        assertFalse(records.calls.any { it in setOf("createVisitor", "recordFirstAttempt", "recordAttempt") }, records.calls.toString())

        // 조각 2: 질문 글이 없는 03-reading 은 reading 주제라 not_started(no_quiz 는 질문 글은 있는데 쪼갤 수 없는 04-broken 뿐)
        assertEquals(listOf("not_started", "not_started", "not_started", "no_quiz", "not_started", "not_started"), topicsOf(single).map { it["state"] })
        assertEquals(3, topic(single, PROCESS)["questions_total"], "질문 수는 쿠키와 상관없이 지금 판의 글에서 센다")
        assertEquals(0, topic(single, PROCESS)["questions_answered"])
        assertEquals(0, topic(single, PROCESS)["questions_correct"])
        assertEquals(nextTopic(PROCESS), single["next_topic"])
    }

    @Test
    fun `모르는 쿠키 값이면 progress 는 none 이고 방문자를 만들지 않는다`() {
        val (_, visitor) = knownVisitor()
        completeTopic(visitor, PROCESS, 0)
        val visitorsBefore = records.visitorsByHash.toMap()

        listOf("U".repeat(43), "not-a-token").forEach { value ->
            val cookie = Cookie("study_visitor", value)
            val listResponse = paths(cookie)
            val pathResponse = path("cs/os", cookie)
            assertEquals("none", okData(listResponse)["progress"], value)
            val single = okData(pathResponse)
            assertEquals("none", single["progress"], value)
            assertEquals("not_started", topic(single, PROCESS)["state"], "남의 기록이 섞였다($value)")
            assertNoSetCookie(listResponse)
            assertNoSetCookie(pathResponse)
        }
        assertEquals(visitorsBefore, records.visitorsByHash.toMap())
    }

    @Test
    fun `경로의 조회는 기록을 바꾸지 않는다`() {
        val (cookie, visitor) = knownVisitor()
        putAttempt(visitor, PROCESS, 1, 1, Grade.CORRECT)
        putAttempt(visitor, PROCESS, 2, 2, Grade.WRONG)
        putAttempt(visitor, THREAD, 1, 3)
        val attemptsBefore = records.attempts.toMap()
        val visitorsBefore = records.visitorsByHash.toMap()

        assertEquals("loaded", okData(paths(cookie))["progress"])
        assertEquals("loaded", okData(path("cs/os", cookie))["progress"])
        assertEquals("loaded", okData(path("cs/network", cookie))["progress"])

        assertEquals(attemptsBefore, records.attempts.toMap(), "시도 · 채점이 바뀌었다")
        assertEquals(visitorsBefore, records.visitorsByHash.toMap(), "방문자 표가 바뀌었다")
        val writes = setOf("createSchema", "createVisitor", "recordAttempt", "recordGrade", "recordFirstAttempt", "deleteVisitor", "deleteVisitorsLastVisitedBefore")
        assertTrue(records.calls.none { it in writes }, "조회가 저장소에 썼다: ${records.calls}")
    }

    @Test
    fun `다른 방문자의 기록은 섞이지 않는다`() {
        val (mine, _) = knownVisitor()
        val (others, other) = knownVisitor()
        completeTopic(other, PROCESS, 0)
        putAttempt(other, THREAD, 1, 10, Grade.CORRECT)

        val myPath = okData(path("cs/os", mine))
        assertEquals("loaded", myPath["progress"])
        assertEquals("not_started", topic(myPath, PROCESS)["state"])
        assertEquals("not_started", topic(myPath, THREAD)["state"])
        assertEquals(0, topic(myPath, PROCESS)["questions_answered"])
        val myList = okData(paths(mine))
        assertEquals(0, pathSummary(myList, "cs/os")["topics_started"])
        assertNull(myList["resume"], "내 기록이 없으면 resume 은 null(남의 기록으로 정하지 않는다)")

        val otherPath = okData(path("cs/os", others))
        assertEquals("completed", topic(otherPath, PROCESS)["state"])
        assertEquals("in_progress", topic(otherPath, THREAD)["state"])
    }

    // ── 주제의 상태 ───────────────────────────────────────

    @Test
    fun `모든 질문의 마지막 채점이 맞음이면 completed 다`() {
        val (cookie, visitor) = knownVisitor()
        putAttempt(visitor, PROCESS, 1, 1, Grade.WRONG)
        putAttempt(visitor, PROCESS, 1, 2, Grade.CORRECT)     // 틀린 뒤 맞힘 — 마지막이 맞음
        putAttempt(visitor, PROCESS, 2, 3, Grade.CORRECT)
        putAttempt(visitor, PROCESS, 3, 4, Grade.CORRECT)

        val process = topic(okData(path("cs/os", cookie)), PROCESS)
        assertEquals("completed", process["state"])
        assertEquals(3, process["questions_total"])
        assertEquals(3, process["questions_answered"])
        assertEquals(3, process["questions_correct"])
    }

    @Test
    fun `질문 하나가 틀림이면 completed 가 아니다`() {
        listOf(Grade.WRONG, Grade.PARTIAL).forEach { grade ->
            val (cookie, visitor) = knownVisitor()
            putAttempt(visitor, PROCESS, 1, 1, Grade.CORRECT)
            putAttempt(visitor, PROCESS, 2, 2, grade)
            putAttempt(visitor, PROCESS, 3, 3, Grade.CORRECT)

            val process = topic(okData(path("cs/os", cookie)), PROCESS)
            assertEquals("in_progress", process["state"], "질문 2 가 $grade")
            assertEquals(3, process["questions_answered"], "$grade")
            assertEquals(2, process["questions_correct"], "$grade")
        }
    }

    @Test
    fun `마지막 채점이 틀림이면 앞의 맞음은 세지 않는다`() {
        val (cookie, visitor) = knownVisitor()
        putAttempt(visitor, PROCESS, 1, 1, Grade.CORRECT)
        putAttempt(visitor, PROCESS, 2, 2, Grade.CORRECT)
        putAttempt(visitor, PROCESS, 3, 3, Grade.CORRECT)
        putAttempt(visitor, PROCESS, 3, 4, Grade.WRONG)        // 다시 풀어 틀림

        val process = topic(okData(path("cs/os", cookie)), PROCESS)
        assertEquals("in_progress", process["state"])
        assertEquals(3, process["questions_answered"])
        assertEquals(2, process["questions_correct"])
    }

    @Test
    fun `채점하지 않은 질문이 있으면 completed 가 아니다`() {
        val (cookie, visitor) = knownVisitor()
        putAttempt(visitor, PROCESS, 1, 1, Grade.CORRECT)
        putAttempt(visitor, PROCESS, 2, 2)                     // 채점 전 — 앞선 채점이 없다
        putAttempt(visitor, PROCESS, 3, 3, Grade.CORRECT)

        val process = topic(okData(path("cs/os", cookie)), PROCESS)
        assertEquals("in_progress", process["state"])
        assertEquals(3, process["questions_answered"])
        assertEquals(2, process["questions_correct"])
    }

    @Test
    fun `안 푼 질문이 있으면 completed 가 아니다`() {
        val (cookie, visitor) = knownVisitor()
        putAttempt(visitor, PROCESS, 1, 1, Grade.CORRECT)
        putAttempt(visitor, PROCESS, 2, 2, Grade.CORRECT)

        val process = topic(okData(path("cs/os", cookie)), PROCESS)
        assertEquals("in_progress", process["state"])
        assertEquals(2, process["questions_answered"])
        assertEquals(2, process["questions_correct"])
    }

    @Test
    fun `나중 시도가 채점 전이고 그 앞 시도가 맞음이면 맞은 것으로 센다`() {
        val (cookie, visitor) = knownVisitor()
        completeTopic(visitor, PROCESS, 0)
        putAttempt(visitor, PROCESS, 2, 100)                   // 다시 풀고 채점하지 않고 떠남

        val process = topic(okData(path("cs/os", cookie)), PROCESS)
        assertEquals("completed", process["state"])
        assertEquals(3, process["questions_answered"])
        assertEquals(3, process["questions_correct"])
    }

    @Test
    fun `채점 전의 시도 하나만 있어도 in_progress 다`() {
        val (cookie, visitor) = knownVisitor()
        putAttempt(visitor, THREAD, 2, 1)

        val thread = topic(okData(path("cs/os", cookie)), THREAD)
        assertEquals("in_progress", thread["state"])
        assertEquals(2, thread["questions_total"])
        assertEquals(1, thread["questions_answered"])
        assertEquals(0, thread["questions_correct"])
    }

    @Test
    fun `옛 판의 질문에 대한 시도는 세지 않는다 - 질문의 글자가 바뀌어 해시가 다른 시도`() {
        val (cookie, visitor) = knownVisitor()
        val oldSha = freshSha()
        val oldHash = QuizSplitter.questionHash("QUESTION-MARK 옛 판의 질문 2 — 글자가 달랐다")
        putAttempt(visitor, PROCESS, 1, 1, Grade.CORRECT)
        putAttempt(visitor, PROCESS, 2, 2, Grade.CORRECT, questionHash = oldHash, contentSha = oldSha)
        putAttempt(visitor, PROCESS, 3, 3, Grade.CORRECT)
        // 옛 판의 시도뿐인 주제
        putAttempt(visitor, THREAD, 1, 4, Grade.CORRECT, questionHash = oldHash, contentSha = oldSha)

        val data = okData(path("cs/os", cookie))
        val process = topic(data, PROCESS)
        assertEquals("in_progress", process["state"])
        assertEquals(2, process["questions_answered"])
        assertEquals(2, process["questions_correct"])
        val thread = topic(data, THREAD)
        assertEquals("not_started", thread["state"], "옛 판의 시도뿐이면 시작하지 않은 것이다")
        assertEquals(0, thread["questions_answered"])
    }

    @Test
    fun `글자가 그대로인 질문은 옛 판에서 낸 시도도 센다 - 판이 아니라 질문의 해시로 가른다`() {
        val (cookie, visitor) = knownVisitor()
        val oldSha = freshSha()
        (1..3).forEach { number -> putAttempt(visitor, PROCESS, number, number.toLong(), Grade.CORRECT, contentSha = oldSha) }

        val process = topic(okData(path("cs/os", cookie)), PROCESS)
        assertEquals("completed", process["state"])
        assertEquals(3, process["questions_correct"])
    }

    @Test
    fun `번호가 다른 질문의 해시를 가진 시도는 세지 않는다 - 같은 번호와 같은 해시일 때만 지금 질문의 시도다`() {
        val (cookie, visitor) = knownVisitor()
        putAttempt(visitor, PROCESS, 1, 1, Grade.CORRECT)
        putAttempt(visitor, PROCESS, 2, 2, Grade.CORRECT, questionHash = hashOf(PROCESS, 1))   // 번호 2 인데 질문 1 의 글
        putAttempt(visitor, PROCESS, 3, 3, Grade.CORRECT)

        val process = topic(okData(path("cs/os", cookie)), PROCESS)
        assertEquals("in_progress", process["state"])
        assertEquals(2, process["questions_answered"])
        assertEquals(2, process["questions_correct"])
    }

    @Test
    fun `퀴즈 파일이 없거나 쪼갤 수 없는 주제는 no_quiz 다`() {
        val (cookie, visitor) = knownVisitor()
        putAttempt(visitor, PROCESS, 1, 1, Grade.CORRECT)
        val data = okData(path("cs/os", cookie))
        // 조각 2: 요약만 있는 주제는 reading 주제 — 읽음 표시가 없으면 not_started
        assertEquals("not_started", topic(data, READING)["state"], "요약만 있는 주제")
        assertEquals("no_quiz", topic(data, BROKEN)["state"], "정답이 모자라 쪼갤 수 없는 주제")
    }

    // ── 다음 주제 · 경로의 수 ──────────────────────────────

    @Test
    fun `next_topic 은 completed 도 no_quiz 도 아닌 첫 주제다`() {
        val (cookie, visitor) = knownVisitor()
        assertEquals(nextTopic(PROCESS), okData(path("cs/os", cookie))["next_topic"], "기록이 없으면 첫 주제")

        putAttempt(visitor, PROCESS, 1, 1, Grade.CORRECT)
        completeTopic(visitor, THREAD, 10)
        assertEquals(nextTopic(PROCESS), okData(path("cs/os", cookie))["next_topic"], "뒤 주제를 끝냈어도 앞의 미완료 주제가 먼저")

        completeTopic(visitor, PROCESS, 20)
        val data = okData(path("cs/os", cookie))
        // 조각 2: 03-reading 은 reading 주제라 다음 주제가 된다(no_quiz 인 04 만 건너뛴다)
        assertEquals(nextTopic(READING), data["next_topic"], "reading 인 03 이 다음 주제다")
        assertEquals(nextTopic(READING), pathSummary(okData(paths(cookie)), "cs/os")["next_topic"], "목록의 next_topic 도 같다")
    }

    @Test
    fun `바로 아래의 주제를 모두 끝내도 묶음 안의 주제가 next_topic 이고 수는 no_quiz 를 포함한 주제 수다`() {
        val (cookie, visitor) = knownVisitor()
        completeTopic(visitor, PROCESS, 0)
        completeTopic(visitor, THREAD, 10)
        completeTopic(visitor, SCHEDULING, 20)

        val single = okData(path("cs/os", cookie))
        // 조각 2: 읽기 전의 reading 주제 03-reading 이 묶음 안의 주제보다 앞의 다음 주제다
        assertEquals(nextTopic(READING), single["next_topic"], "reading 인 03-reading 이 남았다")
        val summary = pathSummary(okData(paths(cookie)), "cs/os")
        assertEquals(nextTopic(READING), summary["next_topic"], "reading 인 03-reading 이 남았다")
        assertEquals(6, summary["topics_total"])
        assertEquals(3, summary["topics_completed"])
        assertEquals(3, summary["topics_started"])
    }

    @Test
    fun `topics_started 는 in_progress 와 completed 의 합이다`() {
        val (cookie, visitor) = knownVisitor()
        putAttempt(visitor, PROCESS, 1, 1)                      // in_progress
        completeTopic(visitor, THREAD, 10)                      // completed

        val data = okData(paths(cookie))
        val os = pathSummary(data, "cs/os")
        assertEquals(6, os["topics_total"])
        assertEquals(1, os["topics_completed"])
        assertEquals(2, os["topics_started"])
        assertEquals(nextTopic(PROCESS), os["next_topic"])

        val architecture = pathSummary(data, "cs/architecture")
        assertEquals(2, architecture["topics_total"])
        assertEquals(0, architecture["topics_completed"])
        assertEquals(0, architecture["topics_started"])
        assertEquals(nextTopic("cs/architecture/01-cpu"), architecture["next_topic"])
    }

    // ── 이어서 공부 ───────────────────────────────────────

    @Test
    fun `기록이 없는 방문자의 resume 은 null 이다`() {
        val (cookie, _) = knownVisitor()
        val data = okData(paths(cookie))
        assertEquals("loaded", data["progress"])
        assertTrue(data.containsKey("resume") && data["resume"] == null, data.toString())
    }

    @Test
    fun `resume 은 가장 최근에 시도한 주제가 속한 경로의 next_topic 이다`() {
        val (cookie, visitor) = knownVisitor()
        putAttempt(visitor, "cs/network/01-tcp", 1, 1, Grade.WRONG)
        putAttempt(visitor, THREAD, 1, 2)                       // 가장 최근 — cs/os

        assertEquals(mapOf("path_id" to "cs/os", "topic" to PROCESS, "name" to "01-process"), okData(paths(cookie))["resume"])

        completeTopic(visitor, PROCESS, 10)
        putAttempt(visitor, THREAD, 2, 30)                      // 가장 최근 — 여전히 cs/os
        assertEquals(mapOf("path_id" to "cs/os", "topic" to THREAD, "name" to "02-thread"), okData(paths(cookie))["resume"])
    }

    @Test
    fun `가장 최근에 시도한 경로를 다 끝냈으면 resume 은 설정의 차례에서 그다음 경로의 next_topic 이다`() {
        val (cookie, visitor) = knownVisitor()
        putAttempt(visitor, PROCESS, 1, 1)
        completeTopic(visitor, "cs/network/01-tcp", 10)         // network 의 주제는 하나 — 다 끝남, 가장 최근

        assertEquals(mapOf("path_id" to "cs/security", "topic" to "cs/security/01-tls", "name" to "01-tls"), okData(paths(cookie))["resume"])
    }

    @Test
    fun `경로 밖의 주제에만 기록이 있으면 resume 은 null 이다`() {
        val (cookie, visitor) = knownVisitor()
        putAttempt(visitor, "cs/foundations/01-old", 1, 1, Grade.CORRECT)
        putAttempt(visitor, "playground/java/01-hello", 1, 2)

        val data = okData(paths(cookie))
        assertEquals("loaded", data["progress"])
        // 조각 2: playground/java 는 이제 경로다 — 그 시도가 가장 최근의 활동(경로 밖은 설정 밖의 cs/foundations 뿐)
        assertEquals(mapOf("path_id" to "playground/java", "topic" to "playground/java/01-hello", "name" to "01-hello"), data["resume"], data.toString())
    }

    // ── 기록을 읽지 못함 ───────────────────────────────────

    @Test
    fun `기록을 읽지 못해도 경로는 보인다 - progress 는 unavailable 이고 진행 0 으로 200 이다`() {
        val (cookie, visitor) = knownVisitor()
        completeTopic(visitor, PROCESS, 0)
        records.failing += "findVisitor"

        val listResponse = paths(cookie)
        val list = okData(listResponse)
        assertEquals("unavailable", list["progress"])
        // playground/java 가 든 언어 묶음이 더해진다
        assertEquals(EXPECTED_GROUPS.map { it.first } + "lang-java", groupsOf(list).map { it["id"] })
        val os = pathSummary(list, "cs/os")
        assertEquals(6, os["topics_total"])
        assertEquals(0, os["topics_completed"])
        assertEquals(0, os["topics_started"])
        assertEquals(nextTopic(PROCESS), os["next_topic"])
        assertNull(list["resume"])
        assertNoSetCookie(listResponse)

        val pathResponse = path("cs/os", cookie)
        val single = okData(pathResponse)
        assertEquals("unavailable", single["progress"])
        assertEquals("not_started", topic(single, PROCESS)["state"])
        assertEquals(3, topic(single, PROCESS)["questions_total"])
        assertEquals(0, topic(single, PROCESS)["questions_answered"])
        assertNoSetCookie(pathResponse)
    }

    // ── 같은 판의 계산 ─────────────────────────────────────

    @Test
    fun `같은 판의 두 번째 조회는 글을 다시 읽지 않고 판이 바뀌면 다시 센다`() {
        val first = okData(paths())
        assertEquals(sha, first["content_sha"])
        val readsAfterFirst = topicFileReads()

        okData(paths())
        val single = okData(path("cs/os"))
        assertEquals(1, topic(single, SCHEDULING)["questions_total"])
        assertEquals(readsAfterFirst, topicFileReads(), "같은 판인데 주제 글을 다시 읽었다: ${notes.everyReadPath().takeLast(10)}")

        // 새 판 — 05-scheduling 의 질문이 둘로 늘었다(동기화가 판을 옮기고 트리를 다시 만든다)
        val newSha = freshSha()
        notes.commit(newSha, mapOf(
            "$SCHEDULING/1-question.md" to questionsText(SCHEDULING, 2),
            "$SCHEDULING/3-answer.md" to answersText(SCHEDULING, 2),
        ))
        treeService.rebuild("learning-path-test", newSha)

        val changed = okData(path("cs/os"))
        assertEquals(newSha, changed["content_sha"])
        assertEquals(2, topic(changed, SCHEDULING)["questions_total"], "판이 바뀌었는데 옛 판의 질문 수다")
    }

    // ── 입력 검증 ─────────────────────────────────────────

    @Test
    fun `설정에 없는 경로의 id 는 404 not_found 다`() {
        // 조각 2: playground/java 는 이제 설정의 경로라 뺐다 — 설정에 없는 playground 의 갈래로 바꾼다
        listOf("cs/nothing", "cs/os/01-process", "playground/kotlin", "cs/" + "a".repeat(253)).forEach { id ->
            val response = path(id)
            assertEquals(404, response.status, "$id: ${response.contentAsString}")
            assertEquals("not_found", errorCode(response), id)
        }
    }

    @Test
    fun `id 가 비었거나 꼴이 틀리면 422 invalid_request 다`() {
        listOf(null, "", "cs/../etc", "../cs/os", "/cs/os", "cs/" + "a".repeat(254)).forEach { id ->
            val response = path(id)
            assertEquals(422, response.status, "$id: ${response.contentAsString}")
            assertEquals("invalid_request", errorCode(response), id.toString())
        }
    }
}
