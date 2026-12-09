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
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * 새 질문의 기록과 학습 경로 · 날짜별 공부량 — 명세(study-note 저장소 `docs/cross-cutting/plans/2026-12-07/section-study-process/requirement-spec.md`)
 * "조각 5 의 계약 — 새 질문 N 을 받는다" 4 와 "고침 1"의 1.
 * - **글자까지 같아야 하는 것**: 학습 경로의 주제 `completed` · 질문 총수 · 답함 · 맞음 — 새 질문의 기록(저장의 꼴 `question_number = -k`)이 있는 방문자와
 *   없는(같은 기존 질문 기록만 가진) 방문자가 같다.
 * - **새 질문도 세는 것**: 날짜별 공부량(`/api/learning/history` 의 `answered` · `correct`).
 * [LearningHistoryApiTest] 와 같은 틀 — 실제 앱의 문맥 위에 가짜 글 저장소 · 가짜 기록 저장소 · 시계.
 */
@SpringBootTest(
    properties = [
        "study.db.url=jdbc:postgresql://127.0.0.1:1/study",
        "study.db.user=study",
        "study.db.password=unused",
        "management.health.redis.enabled=false",
    ],
)
@Import(LearningNewQuestionRecordsTest.Fakes::class)
@DirtiesContext
class LearningNewQuestionRecordsTest {

    companion object {
        /** 한국 시각 2026-12-09 12:00 */
        val NOW: Instant = Instant.parse("2026-12-09T03:00:00Z")
        val TODAY: LocalDate = LocalDate.of(2026, 12, 9)
        val EARLIER: Instant = Instant.parse("2026-12-05T03:00:00Z")

        val notes = FakeNoteSource()
        val records = FakeProgressRecords()
        val clock = MutableClock(NOW)
        val requestLog = RequestLog(mockk(relaxed = true))
        val json: JsonMapper = JsonMapper.builder().build()

        const val PROCESS = "cs/os/01-process"
        const val THREAD = "cs/os/03-thread"
        val QUIZ_TOPICS: Map<String, Int> = linkedMapOf(PROCESS to 2, THREAD to 1)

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
            return files
        }

        fun freshSha(): String = (UUID.randomUUID().toString() + UUID.randomUUID().toString()).replace("-", "").take(40)

        /** 새 질문의 해시 자리(학습 경로는 번호로 질문에 대므로 값은 상관없다 — 꼴만 sha256 의 16진) */
        val NEW_QUESTION_HASH = "ab".repeat(32)
    }

    @TestConfiguration(proxyBeanMethods = false)
    class Fakes {
        @Bean @Primary
        fun newQuestionTestNotes(): NoteSourcePort = notes

        @Bean @Primary
        fun newQuestionTestRequestLog(): RequestLog = requestLog

        @Bean @Primary
        fun newQuestionTestProgress(): StudyProgressService = StudyProgressService(records, clock, requestLog)

        @Bean @Primary
        fun newQuestionTestClock(): Clock = clock
    }

    @Autowired private lateinit var context: WebApplicationContext
    @Autowired private lateinit var treeService: TreeService

    private lateinit var mockMvc: MockMvc
    private lateinit var sha: String
    private var visitorCount = 0

    @BeforeEach
    fun prepare() {
        sha = freshSha()
        notes.current.clear()
        notes.history.clear()
        notes.head = sha
        contentFiles().forEach { (path, text) ->
            notes.history[sha to path] = text
            notes.current[path] = text
        }
        treeService.rebuild("learning-new-question-test", sha)
        records.visitorsByHash.clear()
        records.attempts.clear()
        records.attemptOwners.clear()
        records.calls.clear()
        clock.instant = NOW
        mockMvc = MockMvcBuilders.webAppContextSetup(context).build()
    }

    private fun perform(path: String, cookie: Cookie, vararg params: Pair<String, String>): MockHttpServletResponse =
        mockMvc.perform(MockMvcRequestBuilders.get(path).apply { params.forEach { (name, value) -> param(name, value) } }.cookie(cookie)).andReturn().response

    @Suppress("UNCHECKED_CAST")
    private fun okData(response: MockHttpServletResponse): Map<String, Any?> {
        assertEquals(200, response.status, response.contentAsString)
        val body = json.readValue(response.contentAsString, Map::class.java) as Map<String, Any?>
        assertEquals(true, body["success"], response.contentAsString)
        return body["data"] as Map<String, Any?>
    }

    @Suppress("UNCHECKED_CAST")
    private fun topicsOf(data: Map<String, Any?>) = data["topics"] as List<Map<String, Any?>>

    private fun knownVisitor(): Pair<Cookie, Visitor> {
        visitorCount += 1
        val token = "W".repeat(40) + "%03d".format(visitorCount)
        val visitor = records.createVisitor(VisitorToken.hash(token), TODAY, NOW)
        return Cookie("study_visitor", token) to visitor
    }

    private fun hashOf(topic: String, number: Int): String {
        val split = QuizSplitter.split(notes.history.getValue(notes.head to "$topic/1-question.md"),
            notes.history.getValue(notes.head to "$topic/3-answer.md")) as QuizSplitResult.Split
        return split.questions.single { it.number == number }.hash
    }

    /** 시도 한 줄 — [number] 가 음수면 새 질문(저장의 꼴) · 채점은 낸 시각 1분 뒤 */
    private fun putAttempt(visitor: Visitor, topic: String, number: Int, submittedAt: Instant, grade: Grade?) {
        val attemptId = UUID.randomUUID()
        val hash = if (number < 0) NEW_QUESTION_HASH else hashOf(topic, number)
        records.put(visitor.id, AnswerSubmission(attemptId, topic, number, "MY-ANSWER-MARK", sha, hash), submittedAt)
        if (grade != null) records.putGrade(attemptId, grade, submittedAt.plusSeconds(60))
    }

    /** 두 방문자가 함께 가진 기존 질문의 기록 — PROCESS 는 끝냄 · THREAD 는 틀림 */
    private fun sharedRecords(visitor: Visitor) {
        putAttempt(visitor, PROCESS, 1, EARLIER, Grade.CORRECT)
        putAttempt(visitor, PROCESS, 2, EARLIER.plusSeconds(120), Grade.CORRECT)
        putAttempt(visitor, THREAD, 1, EARLIER.plusSeconds(240), Grade.WRONG)
    }

    @Test
    fun `새 질문의 기록이 있는 방문자와 없는 방문자의 학습 경로 주제가 글자까지 같다`() {
        val (plainCookie, plain) = knownVisitor()
        val (newCookie, withNew) = knownVisitor()
        sharedRecords(plain)
        sharedRecords(withNew)
        // 새 질문의 기록 — 나중에 낸 틀림 · 채점 없음 · 맞음(끝냄 · 답함 · 맞음 · 끝낸 날을 흔들 수 있는 것들)
        putAttempt(withNew, PROCESS, -1, EARLIER.plusSeconds(600), Grade.WRONG)
        putAttempt(withNew, PROCESS, -2, EARLIER.plusSeconds(660), null)
        putAttempt(withNew, THREAD, -1, EARLIER.plusSeconds(720), Grade.CORRECT)
        putAttempt(withNew, THREAD, -3, NOW.minusSeconds(60), Grade.CORRECT)

        val plainTopics = topicsOf(okData(perform("/api/learning/path", plainCookie, "id" to "cs/os")))
        val newTopics = topicsOf(okData(perform("/api/learning/path", newCookie, "id" to "cs/os")))
        val process = plainTopics.single { it["topic"] == PROCESS }
        assertEquals("completed", process["state"], "준비: 기존 질문으로 끝낸 주제")
        assertEquals(2, process["questions_total"])
        assertEquals(1, plainTopics.single { it["topic"] == THREAD }["questions_answered"], "준비")
        assertEquals(plainTopics, newTopics, "새 질문의 기록이 학습 경로의 주제 상태 · 수를 바꿨다")
    }

    @Test
    fun `날짜별 공부량의 answered 와 correct 는 새 질문의 시도도 센다`() {
        val (cookie, visitor) = knownVisitor()
        val morning = NOW.minusSeconds(3_600)
        putAttempt(visitor, PROCESS, 1, morning, Grade.CORRECT)
        putAttempt(visitor, PROCESS, -1, morning.plusSeconds(60), Grade.CORRECT)
        putAttempt(visitor, PROCESS, -2, morning.plusSeconds(120), Grade.WRONG)
        val data = okData(perform("/api/learning/history", cookie, "days" to "7"))
        @Suppress("UNCHECKED_CAST")
        val today = (data["days"] as List<Map<String, Any?>>).single { it["date"] == TODAY.toString() }
        assertEquals(3, today["answered"], "새 질문의 시도가 날짜별 답함에 들지 않았다: $today")
        assertEquals(2, today["correct"], "새 질문의 맞음이 날짜별 맞음에 들지 않았다: $today")
    }
}
