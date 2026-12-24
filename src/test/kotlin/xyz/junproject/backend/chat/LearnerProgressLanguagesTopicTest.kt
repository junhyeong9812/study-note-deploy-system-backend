package xyz.junproject.backend.chat

import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.chat.usecase.LearnerProgress
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.learning.domain.LearningPlan
import xyz.junproject.backend.learning.usecase.LearningPathService
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.progress.usecase.AnswerSubmission
import xyz.junproject.backend.progress.usecase.FakeProgressRecords
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.quiz.FakeChatHistory
import xyz.junproject.backend.quiz.FakeNoteSource
import xyz.junproject.backend.quiz.LanguagesQuizContent
import xyz.junproject.backend.quiz.LanguagesQuizContent.ANSWER_MARKERS
import xyz.junproject.backend.quiz.LanguagesQuizContent.DEEP_TOPIC
import xyz.junproject.backend.quiz.LanguagesQuizContent.underCs
import xyz.junproject.backend.quiz.MutableClock
import xyz.junproject.backend.quiz.usecase.QuizService
import xyz.junproject.backend.shared.infra.RequestLog
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * 채팅의 진행 조각 `[학습자의 진행]` 이 경로에 든 언어 주제에 `cs` 와 같이 붙고, 주제 경로가 아닌 언어 폴더에는 붙지 않는다 —
 * 명세 study-note 저장소 `docs/cross-cutting/plans/2026-12-23/languages-in-path/requirement-spec.md` 2절의 불변식 1.
 * `cs` 와 `languages` 에 같은 이름의 영역을 나란히 두고 견주려고 실제 설정 대신 작은 설정을 여기서 만든다.
 */
class LearnerProgressLanguagesTopicTest {
    private val now = Instant.parse("2026-12-23T03:00:00Z")
    private val sha = "7".repeat(40)
    /** 뿌리 뒤 마디 다섯 — 트리에서는 주제이고 경로에도 들지만 퀴즈의 주제 경로가 아니다 */
    private val tooDeep = "languages/java/deep/a/b/c"
    /** 한글 마디 — 위와 같다 */
    private val koreanName = "languages/java/언어-특성"
    private val topics = listOf(DEEP_TOPIC, tooDeep, koreanName).flatMap { listOf(underCs(it), it) }

    private val requestLog = RequestLog(mockk(relaxed = true))
    private val notes = FakeNoteSource().also { source ->
        source.head = sha
        topics.forEach { LanguagesQuizContent.install(source, it) }
    }
    private val records = FakeProgressRecords()
    private val clock = MutableClock(now)
    private val progress = StudyProgressService(records, clock, requestLog)
    private val tree = TreeService(notes, requestLog).also { it.rebuild("languages-progress-test", sha) }
    private val plan = LearningPlan.read("""{ "groups": [
        { "id": "cs-java", "title": "cs", "parallel": true, "root": "cs", "areas": ["java"] },
        { "id": "languages-java", "title": "언어", "parallel": true, "root": "languages", "areas": ["java"] } ] }""".byteInputStream())
    private val learning = LearningPathService(plan, tree, notes, progress, requestLog, clock = clock)
    private val learner = LearnerProgress(learning, QuizService(notes, progress, FakeChatHistory(), clock, requestLog), progress)
    private val token = "R".repeat(43)
    private val visitor = records.createVisitor(VisitorToken.hash(token), LocalDate.of(2026, 12, 23), now)

    @AfterEach
    fun close() = learning.close()

    /** 그 주제의 질문 1 을 틀린 방문자가 정리 글로 물을 때의 조각 */
    private fun fragmentAfterWrongAnswer(topic: String): String? {
        val attemptId = UUID.randomUUID()
        records.put(visitor.id, AnswerSubmission(attemptId, topic, 1, "MY-WRONG-ANSWER", sha, LanguagesQuizContent.hashOf(1)), now.minusSeconds(600))
        records.putGrade(attemptId, Grade.WRONG, now.minusSeconds(500))
        return learner.fragmentFor("languages-progress-test", token, "$topic/2-summary.md")
    }

    @Test
    fun `경로에 든 언어 주제의 정리 글로 물으면 cs 와 같은 진행 조각이 붙고 정답이 없다`() {
        val fragments = listOf(underCs(DEEP_TOPIC), DEEP_TOPIC).map { topic ->
            val fragment = fragmentAfterWrongAnswer(topic) ?: fail("진행 조각이 없다: $topic")
            assertTrue(fragment.contains("질문 2 · 답한 질문 1 · 맞은 질문 0"), fragment)
            assertTrue(fragment.contains("LANG-QUESTION-1") && fragment.contains("MY-WRONG-ANSWER"), fragment)
            ANSWER_MARKERS.forEach { marker -> assertFalse(fragment.contains(marker), "정답 자료($marker)가 조각에 있다: $fragment") }
            fragment
        }
        assertEquals(fragments[0].replace("cs/java", "ROOT/java"), fragments[1].replace("languages/java", "ROOT/java"), "언어 주제의 조각이 cs 와 다르다")
    }

    @Test
    fun `경로에 들었어도 주제 경로가 아닌 폴더에는 cs 와 같이 진행 조각이 붙지 않는다`() {
        listOf(tooDeep, koreanName).flatMap { listOf(underCs(it), it) }.forEach { topic ->
            assertNotNull(learning.quizTopicPlace("languages-progress-test", topic), "준비: $topic 이 경로의 퀴즈 주제가 아니다")
            assertNull(fragmentAfterWrongAnswer(topic), "주제 경로가 아닌 $topic 에 조각이 붙었다")
        }
    }
}
