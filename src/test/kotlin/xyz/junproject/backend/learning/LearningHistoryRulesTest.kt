package xyz.junproject.backend.learning

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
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
 * 진행의 히스토리 · 묶음 폴더(⑩ S4 조각 1b · T2b)의 규칙 가운데 앱 문맥 없이 서비스 · 컨트롤러를 바로 세워 보는 것 —
 * 방문자 표시는 토큰 해시의 앞 6자 · 방문자를 찾은 뒤의 기록 읽기(접은 시도 · 날짜별 수)가 DB 오류면 unavailable · 오늘은 시계의 한국 날짜 · 주제의 차례는 경로 글자의 이름순.
 */
class LearningHistoryRulesTest {
    private val sha = "3333333333333333333333333333333333333333"
    private val notes = FakeNoteSource()
    private val records = FakeProgressRecords()
    private val logs = LogCapture()
    private val json = JsonMapper.builder().build()
    private val services = mutableListOf<LearningPathService>()

    private val questions = "# 질문\n\n## 질문\n\n1. 프로세스란 무엇인가?\n"
    private val answers = "# 정답\n\n## 정답\n\n### 1. 정답\n\n실행 중인 프로그램\n"

    @AfterEach
    fun close() {
        services.forEach { it.close() }
        logs.close()
    }

    /** [topics] 마다 질문 하나짜리 퀴즈를 두고 서비스를 세운다 */
    private fun mockMvc(topics: List<String>, now: Instant): MockMvc {
        notes.head = sha
        topics.forEach { topic ->
            listOf("$topic/1-question.md" to questions, "$topic/3-answer.md" to answers).forEach { (path, text) ->
                notes.history[sha to path] = text
                notes.current[path] = text
            }
        }
        val tree = TreeService(notes, logs.requestLog).also { it.rebuild("history-rules-test", sha) }
        val plan = javaClass.classLoader.getResourceAsStream(LearningPlan.RESOURCE)!!.use(LearningPlan::read)
        val clock = MutableClock(now)
        val service = LearningPathService(plan, tree, notes, StudyProgressService(records, clock, logs.requestLog), logs.requestLog, clock = clock)
            .also { services += it }
        return MockMvcBuilders.standaloneSetup(LearningController(service, logs.requestLog)).build()
    }

    @Suppress("UNCHECKED_CAST")
    private fun MockMvc.data(path: String, cookie: Cookie? = null): Map<String, Any?> {
        val response = perform(MockMvcRequestBuilders.get(path).apply { if (cookie != null) cookie(cookie) }).andReturn().response
        assertEquals(200, response.status, response.contentAsString)
        return (json.readValue(response.contentAsString, Map::class.java) as Map<String, Any?>)["data"] as Map<String, Any?>
    }

    @Test
    fun `방문자를 찾은 뒤 기록 읽기가 실패하면 progress 는 unavailable 이고 나머지는 비어 있다`() {
        val now = Instant.parse("2026-12-06T03:00:00Z")
        val topic = "cs/os/01-process"
        val mockMvc = mockMvc(listOf(topic), now)
        val token = "R".repeat(43)
        val visitor = records.createVisitor(VisitorToken.hash(token), LocalDate.of(2026, 12, 6), now)
        val hash = (QuizSplitter.split(questions, answers) as QuizSplitResult.Split).questions.single().hash
        val attemptId = UUID.randomUUID()
        records.put(visitor.id, AnswerSubmission(attemptId, topic, 1, "답", sha, hash), now.minusSeconds(60))
        records.putGrade(attemptId, Grade.CORRECT, now)
        val cookie = Cookie("study_visitor", token)

        val loaded = mockMvc.data("/api/learning/history", cookie)
        assertEquals("loaded", loaded["progress"], "준비 확인 — 실패가 없으면 기록을 읽는다")
        assertEquals(VisitorToken.hash(token).take(6), loaded["visitor_label"], "방문자 표시 = 서버가 쥔 토큰 해시의 앞 6자(방문자 ID 가 아니다)")
        listOf("gradedQuestionAttemptsOf", "topicDayAttemptsOf").forEach { failingRead ->
            records.failing.clear()
            records.failing += failingRead
            val data = mockMvc.data("/api/learning/history", cookie)
            assertEquals("unavailable", data["progress"], failingRead)
            assertEquals("2026-12-06", data["today"], failingRead)
            assertTrue(data.containsKey("visitor_label") && data["visitor_label"] == null, "$failingRead: $data")
            assertTrue(data.containsKey("current_path") && data["current_path"] == null, "$failingRead: $data")
            assertEquals(emptyList<Any?>(), data["days"], failingRead)
        }
    }

    @Test
    fun `today 는 시계의 한국 날짜다 - UTC 로는 아직 전날이어도`() {
        val mockMvc = mockMvc(listOf("cs/os/01-process"), Instant.parse("2026-12-06T16:00:00Z"))      // 한국 12-07 01:00
        assertEquals("2026-12-07", mockMvc.data("/api/learning/history")["today"])
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `주제의 차례는 경로 글자의 이름순이다 - 트리를 밟는 차례가 아니다`() {
        // 트리는 폴더 이름순으로 02-basic 다음에 02-basic-extra 를 두지만, 경로 글자로는 '-' 가 '/' 보다 앞이라 02-basic-extra 가 먼저다
        val topics = listOf("cs/os/01-process", "cs/os/02-basic/01-intro", "cs/os/02-basic-extra", "cs/os/03-thread")
        val mockMvc = mockMvc(topics, Instant.parse("2026-12-06T03:00:00Z"))
        val listed = (mockMvc.data("/api/learning/path?id=cs/os")["topics"] as List<Map<String, Any?>>).map { it["topic"] }
        assertEquals(listOf("cs/os/01-process", "cs/os/02-basic-extra", "cs/os/02-basic/01-intro", "cs/os/03-thread"), listed)
    }
}
