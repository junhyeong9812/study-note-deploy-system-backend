package xyz.junproject.backend.learning

import io.mockk.mockk
import jakarta.servlet.http.Cookie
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
 * 묶음 폴더를 경로에 넣는다(⑩ S4 조각 1b · T2b 의 1) — 영역 아래의 폴더가 주제가 아니면(아래에 주제 폴더가 있으면) 그 안의 주제를 펼쳐 넣는다.
 * 명세 `docs/cross-cutting/plans/2026-12-06/learning-path/requirement-spec.md` 의 "조각 1b 의 계약 — T2b" 1.
 * 차례는 바로 아래의 주제가 이름순이고 설정에 자리가 없는 묶음은 맨 뒤(묶음 안은 주제 경로 글자의 이름순 · 깊이는 끝까지) · `name` 은 영역에서부터의 상대 경로(바로 아래의 주제는 폴더 이름) ·
 * `topics_total` · `next_topic` · `resume` · 상태 계산이 모두 이 목록을 따른다.
 *
 * [LearningPathApiTest] 와 같은 틀 — 실제 앱의 문맥을 세우고 HTTP 로 부른다. 내용 저장소 · 공부 기록 · 요청 로그만 가짜로 갈아 끼운다.
 */
@SpringBootTest(
    properties = [
        "study.db.url=jdbc:postgresql://127.0.0.1:1/study",
        "study.db.user=study",
        "study.db.password=unused",
        "management.health.redis.enabled=false",
    ],
)
@Import(LearningPathBundleFolderTest.Fakes::class)
@DirtiesContext
class LearningPathBundleFolderTest {

    companion object {
        /** 한국 시각 2026-12-06 12:00 */
        val NOW: Instant = Instant.parse("2026-12-06T03:00:00Z")
        val TODAY: LocalDate = LocalDate.of(2026, 12, 6)
        val EARLIER: Instant = Instant.parse("2026-12-01T01:00:00Z")

        val notes = FakeNoteSource()
        val records = FakeProgressRecords()
        val clock = MutableClock(NOW)
        val requestLog = RequestLog(mockk(relaxed = true))
        val json: JsonMapper = JsonMapper.builder().build()

        const val PROCESS = "cs/os/01-process"
        /** 묶음 폴더 02-basic(제 README 도 있다) 안의 주제 */
        const val INTRO = "cs/os/02-basic/01-intro"
        /** 묶음 안의 묶음 — 깊이는 끝까지 */
        const val DEEP = "cs/os/02-basic/02-more/01-deep"
        const val THREAD = "cs/os/03-thread"
        /** 요약만 있는 주제(no_quiz) */
        const val READING = "cs/os/04-reading"

        /** cs/os 의 주제 — 바로 아래의 주제가 이름순, 설정에 자리가 없는 묶음 02-basic 은 맨 뒤(묶음 안은 경로 글자의 이름순) */
        val OS_TOPICS = listOf(PROCESS, THREAD, READING, INTRO, DEEP)
        /** 영역에서부터의 상대 경로 */
        val OS_NAMES = listOf("01-process", "03-thread", "04-reading", "02-basic/01-intro", "02-basic/02-more/01-deep")

        /** 퀴즈가 있는 주제 → 질문 수 */
        val QUIZ_TOPICS: Map<String, Int> = linkedMapOf(
            PROCESS to 2,
            INTRO to 1,
            DEEP to 2,
            THREAD to 1,
            "cs/architecture/01-cpu" to 1,
            "cs/network/01-tcp" to 1,
            "cs/foundations/01-old" to 1,
            "playground/java/01-hello" to 1,
        )

        val BODY_MARKERS = listOf("QUESTION-MARK", "ANSWER-MARK", "ANSWER-TITLE", "SUMMARY-MARK", "MY-ANSWER-MARK")

        fun questionsText(marker: String, count: Int): String =
            "# $marker — 질문\n\n## 질문\n\n" + (1..count).joinToString("\n") { number -> "$number. QUESTION-MARK $marker 의 질문 $number 은 무엇인가?" } + "\n"

        fun answersText(marker: String, count: Int): String =
            "# $marker — 정답\n\n## 정답\n\n" + (1..count).joinToString("\n\n") { number -> "### $number. ANSWER-TITLE $marker $number\n\nANSWER-MARK $marker 의 정답 $number" } + "\n"

        fun contentFiles(): Map<String, String> {
            val files = linkedMapOf<String, String>()
            QUIZ_TOPICS.forEach { (topic, count) ->
                files["$topic/1-question.md"] = questionsText(topic, count)
                files["$topic/2-summary.md"] = "# 요약\n\nSUMMARY-MARK $topic\n"
                files["$topic/3-answer.md"] = answersText(topic, count)
            }
            files["$READING/2-summary.md"] = "# 요약\n\nSUMMARY-MARK $READING\n"
            // 묶음 폴더 자신의 글 — 아래에 폴더가 있으니 주제가 아니다
            files["cs/os/02-basic/README.md"] = "# basic\n\nSUMMARY-MARK basic readme\n"
            files["cs/os/README.md"] = "# os\n\nSUMMARY-MARK os readme\n"
            return files
        }

        fun freshSha(): String = (UUID.randomUUID().toString() + UUID.randomUUID().toString()).replace("-", "").take(40)
    }

    @TestConfiguration(proxyBeanMethods = false)
    class Fakes {
        @Bean @Primary
        fun bundleTestNotes(): NoteSourcePort = notes

        @Bean @Primary
        fun bundleTestRequestLog(): RequestLog = requestLog

        @Bean @Primary
        fun bundleTestProgress(): StudyProgressService = StudyProgressService(records, clock, requestLog)
    }

    @Autowired private lateinit var context: WebApplicationContext
    @Autowired private lateinit var treeService: TreeService

    private lateinit var mockMvc: MockMvc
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
        treeService.rebuild("learning-bundle-test", sha)

        records.failing.clear()
        records.visitorsByHash.clear()
        records.attempts.clear()
        records.attemptOwners.clear()
        records.calls.clear()
        clock.instant = NOW

        mockMvc = MockMvcBuilders.webAppContextSetup(context).build()
    }

    // ── 부르기 · 읽기 ─────────────────────────────────────

    private fun perform(builder: MockHttpServletRequestBuilder, cookie: Cookie?): MockHttpServletResponse =
        mockMvc.perform(builder.apply { if (cookie != null) cookie(cookie) }).andReturn().response

    private fun paths(cookie: Cookie? = null) = perform(MockMvcRequestBuilders.get("/api/learning/paths"), cookie)

    private fun path(id: String, cookie: Cookie? = null) = perform(MockMvcRequestBuilders.get("/api/learning/path").param("id", id), cookie)

    @Suppress("UNCHECKED_CAST")
    private fun okData(response: MockHttpServletResponse): Map<String, Any?> {
        assertEquals(200, response.status, response.contentAsString)
        val body = json.readValue(response.contentAsString, Map::class.java) as Map<String, Any?>
        assertEquals(true, body["success"], response.contentAsString)
        return body["data"] as Map<String, Any?>
    }

    @Suppress("UNCHECKED_CAST")
    private fun topicsOf(data: Map<String, Any?>) = data["topics"] as List<Map<String, Any?>>

    private fun topic(data: Map<String, Any?>, topic: String): Map<String, Any?> =
        topicsOf(data).singleOrNull { it["topic"] == topic } ?: fail("주제 목록에 $topic 이 없다: $data")

    @Suppress("UNCHECKED_CAST")
    private fun pathSummary(data: Map<String, Any?>, id: String): Map<String, Any?> =
        (data["groups"] as List<Map<String, Any?>>).flatMap { it["paths"] as List<Map<String, Any?>> }.singleOrNull { it["id"] == id }
            ?: fail("경로 목록에 $id 가 없다: $data")

    private fun pointer(topic: String, name: String) = mapOf("topic" to topic, "name" to name)

    // ── 기록 준비(가짜 저장소에 바로 넣는다) ──────────────────

    private fun knownVisitor(): Pair<Cookie, Visitor> {
        visitorCount += 1
        val token = "B".repeat(40) + "%03d".format(visitorCount)
        val visitor = records.createVisitor(VisitorToken.hash(token), TODAY, NOW)
        records.calls.clear()
        return Cookie("study_visitor", token) to visitor
    }

    private fun hashOf(topic: String, number: Int): String {
        val split = QuizSplitter.split(notes.history.getValue(notes.head to "$topic/1-question.md"),
            notes.history.getValue(notes.head to "$topic/3-answer.md")) as QuizSplitResult.Split
        return split.questions.single { it.number == number }.hash
    }

    private fun putAttempt(visitor: Visitor, topic: String, number: Int, minutesAfter: Long, grade: Grade? = null) {
        val attemptId = UUID.randomUUID()
        val submittedAt = EARLIER.plus(Duration.ofMinutes(minutesAfter))
        records.put(visitor.id, AnswerSubmission(attemptId, topic, number, "MY-ANSWER-MARK $topic $number", sha, hashOf(topic, number)), submittedAt)
        if (grade != null) records.putGrade(attemptId, grade, submittedAt.plusSeconds(60))
    }

    private fun completeTopic(visitor: Visitor, topic: String, minutesAfter: Long) {
        (1..QUIZ_TOPICS.getValue(topic)).forEach { number -> putAttempt(visitor, topic, number, minutesAfter + number, Grade.CORRECT) }
    }

    // ── 경로의 주제 목록 ───────────────────────────────────

    @Test
    fun `묶음 폴더 안의 주제를 경로에 펼쳐 넣고 설정에 자리가 없는 묶음은 맨 뒤이며 깊이는 끝까지다`() {
        val data = okData(path("cs/os"))
        assertEquals(OS_TOPICS, topicsOf(data).map { it["topic"] }, "설정에 자리가 없는 묶음 02-basic 안의 주제가 맨 뒤에, 02-more 안의 주제까지")
    }

    @Test
    fun `묶음 안의 주제의 name 은 영역에서부터의 상대 경로이고 바로 아래의 주제는 폴더 이름이다`() {
        val data = okData(path("cs/os"))
        assertEquals(OS_NAMES, topicsOf(data).map { it["name"] })
    }

    @Test
    fun `묶음 폴더 자신은 주제가 아니고 그 폴더의 글은 응답에 없다`() {
        val response = path("cs/os")
        val data = okData(response)
        val topics = topicsOf(data).map { it["topic"] }
        assertFalse(topics.contains("cs/os/02-basic"), topics.toString())
        assertFalse(topics.contains("cs/os/02-basic/02-more"), topics.toString())
        BODY_MARKERS.forEach { marker -> assertFalse(response.contentAsString.contains(marker), "본문($marker)이 응답에 있다: ${response.contentAsString}") }
    }

    @Test
    fun `묶음 폴더는 경로가 아니다 - 그 id 는 404 not_found 다`() {
        listOf("cs/os/02-basic", "cs/os/02-basic/02-more").forEach { id ->
            val response = path(id)
            assertEquals(404, response.status, "$id: ${response.contentAsString}")
        }
    }

    // ── 상태 · 수 · 다음 주제 ─────────────────────────────

    @Test
    fun `묶음 안의 주제도 시도와 채점에서 상태를 계산한다`() {
        val (cookie, visitor) = knownVisitor()
        completeTopic(visitor, INTRO, 0)
        putAttempt(visitor, DEEP, 1, 10, Grade.CORRECT)

        val data = okData(path("cs/os", cookie))
        val intro = topic(data, INTRO)
        assertEquals("completed", intro["state"], intro.toString())
        assertEquals(1, intro["questions_total"])
        assertEquals(1, intro["questions_correct"])
        val deep = topic(data, DEEP)
        assertEquals("in_progress", deep["state"], deep.toString())
        assertEquals(2, deep["questions_total"])
        assertEquals(1, deep["questions_answered"])
        assertEquals(1, deep["questions_correct"])
    }

    @Test
    fun `topics_total 은 묶음 안의 주제를 포함한 수다`() {
        val (cookie, visitor) = knownVisitor()
        completeTopic(visitor, DEEP, 0)
        val os = pathSummary(okData(paths(cookie)), "cs/os")
        assertEquals(5, os["topics_total"], os.toString())
        assertEquals(1, os["topics_completed"], os.toString())
        assertEquals(1, os["topics_started"], os.toString())
    }

    @Test
    fun `next_topic 은 새 차례의 첫 미완료 주제다 - 자리가 없는 묶음은 바로 아래의 주제 뒤에 온다`() {
        val (cookie, visitor) = knownVisitor()
        completeTopic(visitor, PROCESS, 0)

        val expected = pointer(THREAD, "03-thread")
        assertEquals(expected, okData(path("cs/os", cookie))["next_topic"])
        assertEquals(expected, pathSummary(okData(paths(cookie)), "cs/os")["next_topic"], "목록의 next_topic 도 같다")
    }

    @Test
    fun `묶음 안의 주제를 끝내지 않았으면 경로는 다 끝난 것이 아니다`() {
        val (cookie, visitor) = knownVisitor()
        completeTopic(visitor, PROCESS, 0)
        completeTopic(visitor, THREAD, 10)
        completeTopic(visitor, INTRO, 20)

        val os = pathSummary(okData(paths(cookie)), "cs/os")
        assertEquals(3, os["topics_completed"], os.toString())
        // 조각 2: 질문 글이 없는 04-reading 은 reading 주제라 묶음 안의 주제보다 앞의 다음 주제다
        assertEquals(pointer(READING, "04-reading"), os["next_topic"], "읽기 전의 reading 주제가 남았다")
    }

    @Test
    fun `퀴즈가 있는 주제를 묶음 안까지 모두 끝내야 next_topic 이 null 이다`() {
        val (cookie, visitor) = knownVisitor()
        listOf(PROCESS, INTRO, DEEP, THREAD).forEachIndexed { index, topic -> completeTopic(visitor, topic, index * 10L) }

        val os = pathSummary(okData(paths(cookie)), "cs/os")
        // 조각 2: 퀴즈 주제를 모두 끝내도 읽기 전의 reading 주제 04-reading 이 다음 주제로 남는다
        assertEquals(pointer(READING, "04-reading"), os["next_topic"], os.toString())
        assertEquals(4, os["topics_completed"], os.toString())
    }

    // ── 이어서 공부 ───────────────────────────────────────

    @Test
    fun `묶음 안의 주제의 시도도 경로 안의 시도로 보아 resume 을 정한다`() {
        val (cookie, visitor) = knownVisitor()
        putAttempt(visitor, "cs/network/01-tcp", 1, 1)
        putAttempt(visitor, DEEP, 1, 5)                          // 가장 최근 — 깊은 묶음 안의 주제(cs/os)

        assertEquals(mapOf("path_id" to "cs/os", "topic" to PROCESS, "name" to "01-process"), okData(paths(cookie))["resume"])
    }

    @Test
    fun `바로 아래의 주제를 다 끝내도 묶음 안의 주제가 남았으면 resume 은 그 경로에 머문다`() {
        val (cookie, visitor) = knownVisitor()
        completeTopic(visitor, PROCESS, 0)
        completeTopic(visitor, THREAD, 10)                       // 가장 최근 — cs/os 의 바로 아래 주제는 다 끝남

        // 조각 2: 읽기 전의 reading 주제 04-reading 이 묶음보다 앞의 다음 주제다
        assertEquals(mapOf("path_id" to "cs/os", "topic" to READING, "name" to "04-reading"), okData(paths(cookie))["resume"])
    }
}
