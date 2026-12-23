package xyz.junproject.backend.learning

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import tools.jackson.databind.json.JsonMapper
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.learning.api.LearningController
import xyz.junproject.backend.learning.domain.LearningPlan
import xyz.junproject.backend.learning.usecase.LearningPathService
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.progress.usecase.AnswerSubmission
import xyz.junproject.backend.progress.usecase.FakeProgressRecords
import xyz.junproject.backend.progress.usecase.StoredReadingMark
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.progress.usecase.Visitor
import xyz.junproject.backend.quiz.FakeNoteSource
import xyz.junproject.backend.quiz.MutableClock
import xyz.junproject.backend.quiz.domain.QuizSplitResult
import xyz.junproject.backend.quiz.domain.QuizSplitter
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * 변천사에 갈래 넷(linux-container · typescript · go · kotlin)을 더한 설정의 불변식(학습 경로 설정 명세 2026-12-23 LPC-1 · ② 의 1 · 2).
 * 같은 꾸민 트리 · 같은 방문자 · 같은 기록 위에 옛 설정(테스트 리소스 [BEFORE] — 변천사가 갈래 여덟이던 설정. 변천사 밖의 묶음은 지금 설정과 같게 둔다)과
 * 실제 설정(리소스 `learning-paths.json`)으로 서비스를 둘 세워 HTTP 의 답을 견준다.
 * - 이미 공부한 기록이 떨어지지 않는다: 옛 경로마다 주제의 상태 · 질문 수 · 답한 수 · 맞은 수, 경로의 전체 · 끝냄 · 시작의 수가 같다.
 * - 달라지는 것은 변천사 묶음에 더해진 경로 넷과, 변천사의 경로를 끝낸 방문자의 이어서 공부뿐이다.
 */
class LearningPathConfigHistoryAreasTest {
    companion object {
        const val SHA = "3333333333333333333333333333333333333333"
        const val BEFORE = "learning/learning-paths-before-history-areas.json"
        val NOW: Instant = Instant.parse("2026-12-23T03:00:00Z")
        val TODAY: LocalDate = LocalDate.of(2026, 12, 23)
        val OLD_HISTORY_AREAS = listOf("web", "network", "database", "js", "python", "rust", "java", "spring")
        val NEW_HISTORY_PATHS = setOf("history/linux-container", "history/typescript", "history/go", "history/kotlin")

        /** 변천사 quiz 편(학습 파일 셋) — 옛 갈래와 새 갈래 */
        val HISTORY_QUIZ_EDITIONS = listOf(
            "history/js/01-a", "history/js/02-b", "history/python/01-a", "history/rust/01-a", "history/database/01-a", "history/network/01-a",
            "history/java/jdk-1.0", "history/spring/framework-1.x",
            "history/linux-container/01-유닉스에서-리눅스로", "history/typescript/01-탄생-1.0", "history/go/01-탄생-1.0", "history/kotlin/01-탄생-1.0",
        )
        /** 변천사 reading 편(post.md 뿐) */
        val HISTORY_READING_EDITIONS = listOf("history/web/01-a", "history/java/99-그-뒤")
        /** cs · playground 의 quiz 주제 */
        val QUIZ_TOPICS = listOf("cs/os/01-process", "cs/os/02-thread", "cs/network/01-tcp", "playground/java/java-oop/01-x", "playground/css/grid/01-x")
        /** cs 의 reading 주제(질문 글 없음) */
        val READING_TOPICS = listOf("cs/os/03-memory")

        private const val QUESTIONS = "# 질문\n\n## 질문\n\n1. 무엇인가?\n"
        private const val ANSWERS = "# 정답\n\n## 정답\n\n### 1. 정답\n\n이것\n"
    }

    private val notes = FakeNoteSource()
    private val records = FakeProgressRecords()
    private val clock = MutableClock(NOW)
    private val json = JsonMapper.builder().build()
    private val services = mutableListOf<LearningPathService>()
    private lateinit var logs: LogCapture
    private lateinit var tree: TreeService
    private var visitorCount = 0

    private fun put(path: String, text: String) {
        notes.history[SHA to path] = text
        notes.current[path] = text
    }

    @BeforeEach
    fun prepare() {
        logs = LogCapture()
        notes.head = SHA
        HISTORY_QUIZ_EDITIONS.forEach { edition ->
            put("$edition/post.md", "# 편\n")
            put("$edition/1-question.md", QUESTIONS)
            put("$edition/3-answer.md", ANSWERS)
            put("$edition/4-study.md", "# 학습\n")
        }
        HISTORY_READING_EDITIONS.forEach { edition -> put("$edition/post.md", "# 편\n") }
        QUIZ_TOPICS.forEach { topic ->
            put("$topic/1-question.md", QUESTIONS)
            put("$topic/3-answer.md", ANSWERS)
        }
        READING_TOPICS.forEach { topic -> put("$topic/2-summary.md", "# 정리\n") }
        tree = TreeService(notes, logs.requestLog).also { it.rebuild("history-areas-test", SHA) }
    }

    @AfterEach
    fun close() {
        services.forEach { it.close() }
        logs.close()
    }

    private fun mockMvc(resource: String): MockMvc {
        val plan = checkNotNull(javaClass.classLoader.getResourceAsStream(resource)) { "$resource 가 없다" }.use(LearningPlan::read)
        val service = LearningPathService(plan, tree, notes, StudyProgressService(records, clock, logs.requestLog), logs.requestLog, clock = clock)
            .also { services += it }
        return MockMvcBuilders.standaloneSetup(LearningController(service, logs.requestLog)).build()
    }

    private fun before() = mockMvc(BEFORE)
    private fun after() = mockMvc(LearningPlan.RESOURCE)

    private fun knownVisitor(): Pair<Cookie, Visitor> {
        visitorCount += 1
        val token = "H".repeat(40) + "%03d".format(visitorCount)
        val visitor = records.createVisitor(VisitorToken.hash(token), TODAY, NOW)
        return Cookie("study_visitor", token) to visitor
    }

    private fun hashOf(topic: String): String =
        (QuizSplitter.split(notes.history.getValue(SHA to "$topic/1-question.md"), notes.history.getValue(SHA to "$topic/3-answer.md")) as QuizSplitResult.Split)
            .questions.single { it.number == 1 }.hash

    private fun putAttempt(visitor: Visitor, topic: String, minutesAgo: Long, grade: Grade) {
        val attemptId = UUID.randomUUID()
        val submittedAt = NOW.minus(Duration.ofMinutes(minutesAgo))
        records.put(visitor.id, AnswerSubmission(attemptId, topic, 1, "답", SHA, hashOf(topic)), submittedAt)
        records.putGrade(attemptId, grade, submittedAt.plusSeconds(30))
    }

    private fun putReadingMark(visitor: Visitor, topic: String, minutesAgo: Long) {
        records.readingMarks += StoredReadingMark(records.readingMarks.size + 1L, visitor.id, topic, true, NOW.minus(Duration.ofMinutes(minutesAgo)))
    }

    private fun MockMvc.paths(cookie: Cookie): MockHttpServletResponse =
        perform(MockMvcRequestBuilders.get("/api/learning/paths").cookie(cookie)).andReturn().response

    private fun MockMvc.path(id: String, cookie: Cookie): MockHttpServletResponse =
        perform(MockMvcRequestBuilders.get("/api/learning/path").param("id", id).cookie(cookie)).andReturn().response

    @Suppress("UNCHECKED_CAST")
    private fun data(response: MockHttpServletResponse): Map<String, Any?> {
        assertEquals(200, response.status, response.contentAsString)
        return (json.readValue(response.contentAsString, Map::class.java) as Map<String, Any?>)["data"] as Map<String, Any?>
    }

    @Suppress("UNCHECKED_CAST")
    private fun groupsOf(data: Map<String, Any?>) = data["groups"] as List<Map<String, Any?>>

    @Suppress("UNCHECKED_CAST")
    private fun pathsOf(group: Map<String, Any?>) = group["paths"] as List<Map<String, Any?>>

    /** 여러 갈래에 걸친 기록 — 끝낸 주제 · 하다 만 주제 · 읽음 표시, 그리고 새 갈래의 편을 주소로 열어 푼 시도. 가장 최근 활동은 cs */
    private fun visitorWithRecords(): Cookie {
        val (cookie, visitor) = knownVisitor()
        putAttempt(visitor, "history/js/01-a", 300, Grade.CORRECT)
        putAttempt(visitor, "history/js/02-b", 290, Grade.WRONG)
        putAttempt(visitor, "history/rust/01-a", 280, Grade.CORRECT)
        putAttempt(visitor, "history/java/jdk-1.0", 270, Grade.WRONG)
        putReadingMark(visitor, "history/web/01-a", 260)
        putAttempt(visitor, "history/kotlin/01-탄생-1.0", 250, Grade.CORRECT)
        putAttempt(visitor, "playground/java/java-oop/01-x", 240, Grade.CORRECT)
        putAttempt(visitor, "cs/network/01-tcp", 230, Grade.WRONG)
        putReadingMark(visitor, "cs/os/03-memory", 220)
        putAttempt(visitor, "cs/os/01-process", 10, Grade.CORRECT)
        return cookie
    }

    @Test
    fun `옛 설정은 변천사에 갈래 여덟을 두고 실제 설정은 그 여덟과 새 넷을 둔다`() {
        val cookie = knownVisitor().first
        val historyBefore = groupsOf(data(before().paths(cookie))).single { it["section"] == "history" }
        val historyAfter = groupsOf(data(after().paths(cookie))).single { it["section"] == "history" }
        assertEquals(OLD_HISTORY_AREAS.map { "history/$it" }, pathsOf(historyBefore).map { it["id"] }, "옛 설정의 리소스가 더하기 전의 것이 아니다")
        assertEquals(OLD_HISTORY_AREAS.map { "history/$it" }.toSet() + NEW_HISTORY_PATHS, pathsOf(historyAfter).map { it["id"] }.toSet())
    }

    @Test
    fun `설정을 바꾸기 전과 뒤에 기존 경로의 주제마다 상태와 수가 같다`() {
        val cookie = visitorWithRecords()
        val oldMvc = before()
        val newMvc = after()
        val oldPathIds = groupsOf(data(oldMvc.paths(cookie))).flatMap { group -> pathsOf(group).map { it["id"] as String } }
        assertTrue(oldPathIds.size >= 10, "견줄 옛 경로가 꾸민 트리에 너무 적다: $oldPathIds")
        oldPathIds.forEach { id ->
            val before = data(oldMvc.path(id, cookie))
            assertEquals("loaded", before["progress"], id)
            assertEquals(before, data(newMvc.path(id, cookie)), "경로 $id 의 응답이 달라졌다")
        }
        // 기록이 실제로 붙어 있는지 — 견줌이 빈 기록끼리의 같음이 되지 않게
        val js = data(newMvc.path("history/js", cookie))
        @Suppress("UNCHECKED_CAST")
        assertEquals(listOf("completed", "in_progress"), (js["topics"] as List<Map<String, Any?>>).map { it["state"] }, "history/js 의 기록: $js")
    }

    @Test
    fun `새 설정의 경로 목록은 옛 목록에 변천사의 경로 넷을 더한 것뿐이다`() {
        val cookie = visitorWithRecords()
        val before = data(before().paths(cookie))
        val after = data(after().paths(cookie))
        assertEquals(before - "groups", after - "groups", "묶음 밖의 칸(진행 · 판 · 이어서 공부)이 달라졌다")
        assertEquals("cs/os", (before["resume"] as Map<*, *>?)?.get("path_id"), "준비: 가장 최근 활동이 cs/os 다")
        val groupsBefore = groupsOf(before)
        val groupsAfter = groupsOf(after)
        assertEquals(groupsBefore.map { it["id"] }, groupsAfter.map { it["id"] }, "묶음의 차례")
        groupsBefore.zip(groupsAfter).forEach { (old, new) ->
            assertEquals(old - "paths", new - "paths", "묶음 ${old["id"]} 의 칸")
            val oldIds = pathsOf(old).map { it["id"] }
            assertEquals(pathsOf(old), pathsOf(new).filter { it["id"] in oldIds }, "묶음 ${old["id"]} 의 옛 경로(차례 · 수 · 다음 주제)")
            val added = pathsOf(new).map { it["id"] }.filter { it !in oldIds }.toSet()
            assertEquals(if (old["id"] == "history") NEW_HISTORY_PATHS else emptySet<String>(), added, "묶음 ${old["id"]} 에 더해진 경로")
        }
        // 새 경로는 그 편의 기록을 센다 — 주소로 열어 푼 kotlin 01 편은 끝냄
        val kotlin = pathsOf(groupsAfter.single { it["id"] == "history" }).single { it["id"] == "history/kotlin" }
        assertEquals(1, kotlin["topics_total"], kotlin.toString())
        assertEquals(1, kotlin["topics_completed"], kotlin.toString())
    }

    @Test
    fun `js 를 끝낸 방문자의 이어서 공부는 python 대신 typescript 의 첫 편이다 - 바뀌는 곳에 적은 하나`() {
        val (cookie, visitor) = knownVisitor()
        putAttempt(visitor, "history/js/01-a", 20, Grade.CORRECT)
        putAttempt(visitor, "history/js/02-b", 10, Grade.CORRECT)
        val resumeBefore = data(before().paths(cookie))["resume"] as Map<*, *>?
        val resumeAfter = data(after().paths(cookie))["resume"] as Map<*, *>?
        assertEquals("history/python", resumeBefore?.get("path_id"), "옛 설정: $resumeBefore")
        assertEquals("history/typescript", resumeAfter?.get("path_id"), "새 설정: $resumeAfter")
        assertEquals("history/typescript/01-탄생-1.0", resumeAfter?.get("topic"), "새 설정: $resumeAfter")
    }
}
