package xyz.junproject.backend.progress.usecase

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import xyz.junproject.backend.progress.domain.Grade
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * 메모리 접기([GradedQuestionAttempts.foldOf])와 저장소의 접기([ProgressRecords.gradedQuestionAttemptsOf])가 같은 답을 내는 꼴들(T6a ② — 한 벌에서의 판정).
 * 끝냄의 판정(학습 경로의 topicProgress)은 이 접은 줄만 보므로, 줄이 같으면 판정도 같다. 같은 꼴을 엔진 시험(QuestionAttemptsEngineTest)이 실제 SQL 과 견준다
 */
object QuestionAttemptsFoldShapes {
    const val HASH = "b"
    private const val OLD_HASH = "c"
    /** 주제의 시도를 읽는 차례를 보는 꼴 — 읽은 채점의 차례는 맞음 · 틀림이어야 한다 */
    const val FIRST_TIE_TOPIC = "cs/fold/first-tie"

    /** 꼴 하나 — 이름과 (기록, 방문자, 기준 시각)에 시도를 심는 일. 꼴마다 주제가 하나다 */
    class Shape(val name: String, val topic: String, val seed: (ProgressRecords, Long, Instant) -> Unit)

    private fun record(records: ProgressRecords, visitorId: Long, topic: String, number: Int, submittedAt: Instant, grade: Grade?,
                       questionHash: String = HASH, attemptId: UUID = UUID.randomUUID()) {
        records.recordAttempt(visitorId, AnswerSubmission(attemptId, topic, number, "답", "a".repeat(40), questionHash.repeat(64)), submittedAt)
        if (grade != null) records.recordGrade(visitorId, attemptId, grade, submittedAt.plusSeconds(60))
    }

    // 부호 있는 견줌(UUID.compareTo)에서는 앞의 것이 작고(음수) 글자 차례(PostgreSQL)에서는 뒤의 것이 작다 — 차례를 잘못 고르면 갈린다
    private val SIGNED_SMALL = UUID.fromString("80000000-0000-4000-8000-000000000000")
    private val SIGNED_LARGE = UUID.fromString("7fffffff-ffff-4fff-bfff-ffffffffffff")

    val shapes: List<Shape> = listOf(
        Shape("시도가 없음", "cs/fold/empty") { _, _, _ -> },
        Shape("채점 전 하나", "cs/fold/ungraded") { records, visitor, now -> record(records, visitor, "cs/fold/ungraded", 1, now, null) },
        Shape("맞음 → 틀림 → 채점 전", "cs/fold/sequence") { records, visitor, now ->
            record(records, visitor, "cs/fold/sequence", 1, now.minusSeconds(300), Grade.CORRECT)
            record(records, visitor, "cs/fold/sequence", 1, now.minusSeconds(200), Grade.WRONG)
            record(records, visitor, "cs/fold/sequence", 1, now.minusSeconds(100), null)
            record(records, visitor, "cs/fold/sequence", 2, now.minusSeconds(300), Grade.WRONG)
            record(records, visitor, "cs/fold/sequence", 2, now.minusSeconds(200), Grade.CORRECT)
        },
        Shape("같은 낸 시각 — 작은 번호 맞음 · 큰 번호 틀림, 그 반대", "cs/fold/tie") { records, visitor, now ->
            record(records, visitor, "cs/fold/tie", 1, now, Grade.CORRECT, attemptId = UUID.fromString("00000000-0000-4000-8000-000000000001"))
            record(records, visitor, "cs/fold/tie", 1, now, Grade.WRONG, attemptId = UUID.fromString("ffffffff-ffff-4fff-bfff-fffffffffff1"))
            record(records, visitor, "cs/fold/tie", 2, now, Grade.WRONG, attemptId = UUID.fromString("00000000-0000-4000-8000-000000000002"))
            record(records, visitor, "cs/fold/tie", 2, now, Grade.CORRECT, attemptId = UUID.fromString("ffffffff-ffff-4fff-bfff-fffffffffff2"))
        },
        Shape("같은 낸 시각 — 부호 있는 견줌과 글자 차례가 갈리는 번호", "cs/fold/signed") { records, visitor, now ->
            record(records, visitor, "cs/fold/signed", 1, now, Grade.CORRECT, attemptId = SIGNED_SMALL)
            record(records, visitor, "cs/fold/signed", 1, now, Grade.PARTIAL, attemptId = SIGNED_LARGE)
        },
        Shape("옛 해시는 따로 접힌다 · 늦게 낸 채점 전 뒤의 앞선 채점", "cs/fold/hash") { records, visitor, now ->
            record(records, visitor, "cs/fold/hash", 1, now.minusSeconds(100), Grade.CORRECT)
            record(records, visitor, "cs/fold/hash", 1, now.minusSeconds(50), Grade.WRONG, questionHash = OLD_HASH)
            record(records, visitor, "cs/fold/hash", 1, now, null)
        },
        Shape("같은 낸 시각 — 큰 번호 틀림을 먼저, 작은 번호 맞음을 나중에 심음", FIRST_TIE_TOPIC) { records, visitor, now ->
            record(records, visitor, FIRST_TIE_TOPIC, 1, now, Grade.WRONG, attemptId = UUID.fromString("ffffffff-ffff-4fff-bfff-fffffffffff3"))
            record(records, visitor, FIRST_TIE_TOPIC, 1, now, Grade.CORRECT, attemptId = UUID.fromString("00000000-0000-4000-8000-000000000003"))
        },
    )

    /** 저장소의 접기 가운데 [topic] 의 줄 — 차례를 맞춰 견준다 */
    fun storeFold(records: ProgressRecords, visitorId: Long, topic: String): List<GradedQuestionAttempts> =
        records.gradedQuestionAttemptsOf(visitorId, 100_000).filter { it.question.topicPath == topic }.sortedWith(ORDER)

    /** 한 벌(주제의 시도를 읽은 것)의 메모리 접기 */
    fun memoryFold(records: ProgressRecords, visitorId: Long, topic: String): List<GradedQuestionAttempts> =
        GradedQuestionAttempts.foldOf(records.attemptsOfTopic(visitorId, topic)).sortedWith(ORDER)

    private val ORDER = compareBy<GradedQuestionAttempts>({ it.question.topicPath }, { it.question.questionNumber }, { it.question.questionHash })
}

class QuestionAttemptsFoldTest {
    @Test
    fun `메모리 접기는 여러 꼴의 시도에서 가짜 저장소의 접기와 같은 줄을 낸다`() {
        // 고장 내기: foldOf 의 같은 시각 차례를 시도 번호의 오름차순(minWith)으로 바꾸면 같은 시각의 꼴에서 lastGrade 가 달라 빨강
        val records = FakeProgressRecords()
        val now = Instant.parse("2026-12-20T00:00:00Z")
        QuestionAttemptsFoldShapes.shapes.forEachIndexed { index, shape ->
            val visitor = records.createVisitor("fold-$index", LocalDate.of(2026, 12, 20), now)
            shape.seed(records, visitor.id, now)
            val expected = QuestionAttemptsFoldShapes.storeFold(records, visitor.id, shape.topic)
            assertEquals(expected, QuestionAttemptsFoldShapes.memoryFold(records, visitor.id, shape.topic), "꼴: ${shape.name}")
        }
        val tie = records.gradedQuestionAttemptsOf(records.findVisitor("fold-3")!!.id, 100).map { it.question.lastGrade }
        assertEquals(listOf(Grade.WRONG, Grade.CORRECT), tie, "준비: 같은 시각에서는 큰 번호의 채점이 마지막이다")
    }

    @Test
    fun `같은 낸 시각의 마지막은 부호 있는 UUID 견줌이 아니라 글자 차례로 고른다`() {
        // 고장 내기: foldOf 의 차례를 attemptId 의 compareTo 로 바꾸면 CORRECT 가 아니라 PARTIAL 이 남아 빨강
        val now = Instant.parse("2026-12-20T00:00:00Z")
        val attempts = listOf(
            AttemptSummary(UUID.fromString("80000000-0000-4000-8000-000000000000"), "cs/fold/signed", 1, "a", "h", now, Grade.CORRECT, now),
            AttemptSummary(UUID.fromString("7fffffff-ffff-4fff-bfff-ffffffffffff"), "cs/fold/signed", 1, "a", "h", now, Grade.PARTIAL, now),
        )
        assertTrue(attempts[0].attemptId < attempts[1].attemptId, "준비: 부호 있는 견줌에서는 80… 이 작다")
        val folded = GradedQuestionAttempts.foldOf(attempts).single()
        assertEquals(Grade.CORRECT, folded.question.lastGrade, "글자 차례에서 80… 이 7f… 보다 뒤라 마지막이다")
        assertEquals(now, folded.lastGradedSubmittedAt)
        assertEquals(2, folded.question.attempts)
    }
}
