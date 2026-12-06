package xyz.junproject.backend.learning

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.learning.domain.LearningPlan
import xyz.junproject.backend.learning.usecase.LearningOutcome
import xyz.junproject.backend.learning.usecase.LearningPathService
import xyz.junproject.backend.learning.usecase.ReadingResult
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.progress.usecase.FakeProgressRecords
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.quiz.FakeNoteSource
import xyz.junproject.backend.quiz.MutableClock
import java.time.Instant

/**
 * resume 은 다른 갈래(section)로 넘어가지 않는다 — 병행 규칙과 따로, 갈래의 규칙만으로(⑩ S4 조각 2 · "설계 선검증의 반영" 6).
 * 실제 설정은 cs 밖의 묶음이 모두 병행이라 병행 규칙이 먼저 막는다 — 여기서는 **병행이 아닌** history 묶음을 둔 설정을 [LearningPlan.read] 로 읽어
 * 서비스를 바로 세운다. 주제는 질문 글이 없는 reading 주제만 두고 진행은 읽음 표시로 만든다.
 */
class LearningPathSectionResumeTest {
    private val sha = "5555555555555555555555555555555555555555"
    private val notes = FakeNoteSource()
    private val logs = LogCapture()
    private val services = mutableListOf<LearningPathService>()

    @AfterEach
    fun close() {
        services.forEach { it.close() }
        logs.close()
    }

    private fun service(groups: String): LearningPathService {
        notes.head = sha
        listOf("cs/os/01-reading/2-summary.md", "history/java/a-one/post.md", "history/spring/a-one/post.md").forEach { path ->
            notes.current[path] = "# 글\n"
            notes.history[sha to path] = "# 글\n"
        }
        val tree = TreeService(notes, logs.requestLog).also { it.rebuild("section-resume-test", sha) }
        val clock = MutableClock(Instant.parse("2026-12-06T03:00:00Z"))
        val plan = LearningPlan.read("""{ "groups": [ $groups ] }""".byteInputStream())
        return LearningPathService(plan, tree, notes, StudyProgressService(FakeProgressRecords(), clock, logs.requestLog), logs.requestLog, clock = clock)
            .also { services += it }
    }

    private fun LearningPathService.read(topic: String, token: String?): String =
        ((markReading("req", token, topic, true) as LearningOutcome.Done<ReadingResult>).value.cookieToken ?: token)!!

    private fun LearningPathService.resume(token: String) = (paths("req", token) as LearningOutcome.Done).value.resume

    @Test
    fun `cs 의 마지막 경로를 끝내도 병행이 아닌 다른 갈래의 묶음으로 넘어가지 않는다`() {
        val learning = service(
            """{ "id": "part-1", "title": "Part 1", "parallel": false, "areas": ["os"] },
               { "id": "history", "title": "변천사", "parallel": false, "root": "history", "section": "history", "areas": ["java"] }""")
        val token = learning.read("cs/os/01-reading", null)

        assertNull(learning.resume(token), "cs 를 끝내고 history 로 넘어갔다")
    }

    @Test
    fun `같은 갈래 안의 병행이 아닌 다음 묶음으로는 넘어간다`() {
        val learning = service(
            """{ "id": "history-1", "title": "변천사 1", "parallel": false, "root": "history", "section": "history", "areas": ["java"] },
               { "id": "history-2", "title": "변천사 2", "parallel": false, "root": "history", "section": "history", "areas": ["spring"] }""")
        val token = learning.read("history/java/a-one", null)

        assertEquals("history/spring", learning.resume(token)?.pathId)
    }
}
