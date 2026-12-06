package xyz.junproject.backend.learning

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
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
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.quiz.FakeNoteSource
import xyz.junproject.backend.quiz.MutableClock
import xyz.junproject.backend.quiz.domain.QuizSplitResult
import xyz.junproject.backend.quiz.domain.QuizSplitter
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * 진행의 히스토리는 방문자를 먼저 확인한다(⑩ S4 조각 1b · T2b 리뷰 반영) — 방문자가 아니면 글의 계산을 시작하지도 기다리지도 않고 none,
 * 방문자인데 글의 계산이 실패하면 days 는 그대로 · completed 는 비고 · current_path 는 null 로 200(경로 조회는 그대로 503). 식별은 한 번이다.
 */
class LearningHistoryVisitorFirstTest {
    private val now: Instant = Instant.parse("2026-12-06T03:00:00Z")
    private val today: LocalDate = LocalDate.of(2026, 12, 6)
    private val sha = "5555555555555555555555555555555555555555"
    private val topic = "cs/os/01-process"
    private val questions = "# 질문\n\n## 질문\n\n1. 프로세스란 무엇인가?\n"
    private val answers = "# 정답\n\n## 정답\n\n### 1. 정답\n\n실행 중인 프로그램\n"
    private val notes = FakeNoteSource()
    private val records = FakeProgressRecords()
    private val logs = LogCapture()
    private val json = JsonMapper.builder().build()
    private val services = mutableListOf<LearningPathService>()

    @AfterEach
    fun close() {
        services.forEach { it.close() }
        logs.close()
    }

    private fun mockMvc(): MockMvc {
        notes.head = sha
        listOf("$topic/1-question.md" to questions, "$topic/3-answer.md" to answers).forEach { (path, text) ->
            notes.history[sha to path] = text
            notes.current[path] = text
        }
        val tree = TreeService(notes, logs.requestLog).also { it.rebuild("history-visitor-first-test", sha) }
        val plan = javaClass.classLoader.getResourceAsStream(LearningPlan.RESOURCE)!!.use(LearningPlan::read)
        val clock = MutableClock(now)
        val service = LearningPathService(plan, tree, notes, StudyProgressService(records, clock, logs.requestLog), logs.requestLog, clock = clock)
            .also { services += it }
        return MockMvcBuilders.standaloneSetup(LearningController(service, logs.requestLog)).build()
    }

    private fun MockMvc.get(path: String, cookie: Cookie?): MockHttpServletResponse =
        perform(MockMvcRequestBuilders.get(path).apply { if (cookie != null) cookie(cookie) }).andReturn().response

    @Suppress("UNCHECKED_CAST")
    private fun data(response: MockHttpServletResponse): Map<String, Any?> {
        assertEquals(200, response.status, response.contentAsString)
        return (json.readValue(response.contentAsString, Map::class.java) as Map<String, Any?>)["data"] as Map<String, Any?>
    }

    /** 방문자 하나와 그 시도 하나(맞음 — 주제를 끝냄) */
    private fun visitorWithAttempt(): Cookie {
        val token = "V".repeat(43)
        val visitor = records.createVisitor(VisitorToken.hash(token), today.minusDays(1), now)
        val hash = (QuizSplitter.split(questions, answers) as QuizSplitResult.Split).questions.single().hash
        val attemptId = UUID.randomUUID()
        records.put(visitor.id, AnswerSubmission(attemptId, topic, 1, "답", sha, hash), now.minusSeconds(60))
        records.putGrade(attemptId, Grade.CORRECT, now)
        records.calls.clear()
        return Cookie("study_visitor", token)
    }

    @Test
    fun `방문자가 아니면 글의 계산을 시작하지 않고 글 저장소가 장애여도 none 으로 200 이다`() {
        val mockMvc = mockMvc()
        notes.failingPaths += "$topic/1-question.md"
        listOf(null, Cookie("study_visitor", "not-a-token"), Cookie("study_visitor", "U".repeat(43))).forEach { cookie ->
            val data = data(mockMvc.get("/api/learning/history", cookie))
            assertEquals("none", data["progress"], cookie?.value)
            assertEquals(emptyList<Any?>(), data["days"])
        }
        assertEquals(emptyList<Any?>(), notes.readsAt.toList(), "글을 읽지 않았다")
        assertEquals(emptyList<Any?>(), notes.reads.toList(), "글을 읽지 않았다")
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `방문자인데 글의 계산이 실패하면 days 는 그대로이고 completed 는 비고 current_path 는 null 로 200 이다`() {
        val mockMvc = mockMvc()
        val cookie = visitorWithAttempt()
        notes.failingPaths += "$topic/1-question.md"

        val data = data(mockMvc.get("/api/learning/history", cookie))
        assertEquals("loaded", data["progress"])
        val days = data["days"] as List<Map<String, Any?>>
        assertEquals(listOf(today.toString()), days.map { it["date"] })
        assertEquals(1, days.single()["answered"])
        assertEquals(1, days.single()["correct"])
        assertEquals(listOf(mapOf("topic" to topic, "name" to "01-process", "answered" to 1, "correct" to 1)), days.single()["topics"])
        assertEquals(emptyList<Any?>(), days.single()["completed"])
        assertTrue(data.containsKey("current_path") && data["current_path"] == null, data.toString())
        assertEquals(VisitorToken.hash(cookie.value).take(6), data["visitor_label"])
        assertTrue(logs.lines.any { it.startsWith("WARN") && it.contains("learning history") && it.contains("content unavailable") }, logs.lines.toString())

        assertEquals(503, mockMvc.get("/api/learning/paths", cookie).status, "경로 조회는 그대로 503")
    }

    @Test
    fun `식별은 한 번이다 - 마지막 방문의 갱신도 한 번`() {
        val mockMvc = mockMvc()
        val cookie = visitorWithAttempt()

        assertEquals("loaded", data(mockMvc.get("/api/learning/history", cookie))["progress"])
        assertEquals(1, records.calls.count { it == "findVisitor" }, records.calls.toString())
        assertEquals(1, records.calls.count { it == "touchVisit" }, records.calls.toString())
    }
}
