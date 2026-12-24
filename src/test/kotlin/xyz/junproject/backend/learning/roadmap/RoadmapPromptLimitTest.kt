package xyz.junproject.backend.learning.roadmap

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import xyz.junproject.backend.learning.usecase.GroupProgress
import xyz.junproject.backend.learning.usecase.PathList
import xyz.junproject.backend.learning.usecase.PathProgress
import xyz.junproject.backend.learning.usecase.Resume
import xyz.junproject.backend.learning.usecase.RoadmapMaterials
import xyz.junproject.backend.learning.usecase.RoadmapPrompt
import xyz.junproject.backend.learning.usecase.TopicKind
import xyz.junproject.backend.learning.usecase.TopicProgress
import xyz.junproject.backend.learning.usecase.TopicState
import xyz.junproject.backend.progress.usecase.TopicReport
import xyz.junproject.backend.progress.usecase.TopicReportKind
import xyz.junproject.backend.quiz.usecase.ProgressLoad
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID

/** I7(설계 3.1) — 24,000자를 넘으면 이전 대화 → 오래된 보고 → 먼 주제의 차례로, 필요한 만큼만 줄이고 알린다. 구현을 보지 않고 설계에서 썼다 */
class RoadmapPromptLimitTest {
    private val conversation = (1..6).map { "학습자: TURN-$it " + "가".repeat(480) }
    /** 최근 것부터 — 끝낸 날이 하루씩 앞선다 */
    private val completedDays = (0L until 20L).map { LocalDate.of(2026, 11, 30).minusDays(it) }

    private fun topics(path: String, nameLength: Int) =
        (1..60).map { "$path/%02d-".format(it) + "n".repeat(nameLength) }.map { TopicProgress(it, it.substringAfterLast('/'), TopicKind.QUIZ, TopicState.NOT_STARTED, 5, 0, 0) }

    private fun prompt(nameLength: Int, conversation: List<String> = emptyList(), question: String = "QUESTION-TEXT"): String {
        val path = PathProgress("cs/os", "os", topics("cs/os", nameLength))
        val reports = completedDays.map { day ->
            val completedAt = day.atTime(3, 0).toInstant(java.time.ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS)
            TopicReport(UUID.randomUUID(), "cs/os/reported", TopicReportKind.PATH_COMPLETED, "v", "sha",
                """{"schema":1,"questions_total":1,"first_try_correct":1,"questions":[{"question":"Q1","attempts":1,"graded":1,"first_grade":"CORRECT","wrong":0,"partial":0}],"started_at":"$completedAt","completed_at":"$completedAt","active_days":1}""",
                Instant.parse("2026-12-23T00:00:00Z"))
        }
        return RoadmapPrompt.of(RoadmapMaterials(LocalDate.of(2026, 12, 24), PathList(ProgressLoad.LOADED, "sha", Resume(path.id, path.topics[30]),
            listOf(GroupProgress("part", "Part", false, "cs", listOf(path)))), reports, false, null, 0, conversation, question))
    }

    /** 주제 이름의 길이를 늘려, 줄이지 않은 글이 상한에서 [room] 자 안쪽이 되는 자리를 찾는다 */
    private fun nameLengthLeaving(room: Int): Int = (1..400).last { nameLength -> prompt(nameLength).let { it.length <= 24_000 - room && kept(it) == 20 } }

    private fun kept(prompt: String) = completedDays.count { prompt.contains(it.toString()) }

    @Test
    fun `상한을 넘으면 오래된 대화부터 빼고 보고와 주제는 그대로이며 줄였다고 적는다`() {
        val nameLength = nameLengthLeaving(1_600)
        val whole = prompt(nameLength)
        val shrunk = prompt(nameLength, conversation)
        assertTrue(whole.length + conversation.sumOf { it.length } > 24_000, "준비: 대화를 더해도 상한 안이다 ${whole.length}")
        assertTrue(shrunk.length <= 24_000, "${shrunk.length}")
        assertFalse(shrunk.contains("TURN-1 "), "가장 오래된 대화가 남았다")
        assertTrue(shrunk.contains("TURN-6 "), "가장 최근 대화까지 뺐다")
        assertEquals(20, kept(shrunk), "대화보다 보고를 먼저 뺐다")
        assertEquals(60, Regex("cs/os/\\d\\d-n+ \\|").findAll(shrunk).map { it.value }.toSet().size, "대화보다 주제를 먼저 뺐다")
        val dropped = (1..6).count { !shrunk.contains("TURN-$it ") }
        assertTrue(shrunk.lines().any { it.contains("대화") && it.contains("$dropped") }, "대화를 줄였다는 줄이 없다")
        assertTrue(shrunk.contains("QUESTION-TEXT"))
    }

    @Test
    fun `대화를 다 빼도 넘으면 오래된 보고부터 빼고 최근 보고와 주제는 남는다`() {
        val nameLength = nameLengthLeaving(0) + 3
        val shrunk = prompt(nameLength, conversation)
        assertTrue(shrunk.length <= 24_000, "${shrunk.length}")
        assertEquals(0, (1..6).count { shrunk.contains("TURN-$it ") }, "보고보다 대화를 늦게 뺐다")
        assertNotEquals(20, kept(shrunk), "준비: 보고를 줄일 만큼 크지 않다")
        assertTrue(shrunk.contains(completedDays.first().toString()), "최근 보고를 먼저 뺐다")
        assertFalse(shrunk.contains(completedDays.last().toString()), "오래된 보고가 남았다")
        assertEquals(60, Regex("cs/os/\\d\\d-n+ \\|").findAll(shrunk).map { it.value }.toSet().size, "보고보다 주제를 먼저 뺐다")
    }

    @Test
    fun `상한 안이면 아무것도 빼지 않는다`() {
        val whole = prompt(10, conversation)
        assertEquals(20 to 6, kept(whole) to (1..6).count { whole.contains("TURN-$it ") })
    }
}
