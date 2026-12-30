package xyz.junproject.backend.account.engine

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import xyz.junproject.backend.quiz.QuizContent
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/** 질문 하나의 지난 답은 본문을 최근 100개까지만 읽고, 판정 · 복습 · 통계는 모든 시도로 한다(계약 3절 2) */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RecordSizeContractAnswersEngineTest {
    private companion object {
        val START: Instant = Instant.parse("2026-01-01T01:00:00Z")
        fun id(number: Int): UUID = UUID.fromString("00000000-0000-4000-8000-%012d".format(number))
    }

    private val bed = RecordSizeContractBed("record_size_contract_answers")

    @AfterAll fun close() = bed.close()
    @BeforeEach fun clear() = bed.clear()

    private fun RecordSizeContractBed.Person.attempt(number: Int, at: Instant, grade: String? = null, hash: String = QuizContent.hashOf(QuizContent.TOPIC, 2)) {
        bed.jdbc.update("INSERT INTO quiz_attempt (attempt_id, visitor_id, topic_path, question_number, answer, content_sha, question_hash, submitted_at) VALUES (?, ?, ?, 2, ?, ?, ?, ?)",
            id(number), visitorId, QuizContent.TOPIC, "답 $number", QuizContent.HEAD, hash, Timestamp.from(at))
        grade?.let { bed.jdbc.update("INSERT INTO quiz_grade (attempt_id, grade, graded_at) VALUES (?, ?, ?)", id(number), it, Timestamp.from(at)) }
    }

    private fun RecordSizeContractBed.Person.past(): Map<String, Any?> = bed.ok(read("/api/quiz/answers", "topic" to QuizContent.TOPIC, "number" to "2"), "지난 답")
    private fun answersOf(past: Map<String, Any?>, name: String = "attempts"): List<Any?> = (past[name] as List<*>).map { (it as Map<*, *>)["answer"] }

    @Test
    fun `지난 답이 100개면 모두 101개면 가장 오래된 하나를 뺀 100개를 오래된 것부터 돌려준다`() {
        val person = bed.visitor()
        (1..100).forEach { person.attempt(it, START.plusSeconds(it * 60L)) }
        assertEquals((1..100).map { "답 $it" }, answersOf(person.past()))
        person.attempt(101, START.plusSeconds(101 * 60L))
        assertEquals((2..101).map { "답 $it" }, answersOf(person.past()))
        (102..150).forEach { person.attempt(it, START.plusSeconds(it * 60L)) }
        val past = person.past()
        assertEquals((51..150).map { "답 $it" }, answersOf(past))
        assertNotNull(past["correct_answer"])
    }

    @Test
    fun `같은 시각의 답은 시도 번호의 차례로 자른다`() {
        val person = bed.visitor()
        (1..130).shuffled(java.util.Random(7)).forEach { person.attempt(it, START) }
        assertEquals((31..130).map { "답 $it" }, answersOf(person.past()))
    }

    @Test
    fun `바뀌기 전 질문의 답도 함께 세어 최근 100개다`() {
        val person = bed.visitor()
        (1..130).forEach { person.attempt(it, START.plusSeconds(it * 60L), hash = if (it % 2 == 0) QuizContent.hashOf(QuizContent.TOPIC, 2) else QuizContent.oldQuestionTwoHash) }
        val past = person.past()
        assertEquals((31..130).filter { it % 2 == 0 }.map { "답 $it" }, answersOf(past))
        assertEquals((31..130).filter { it % 2 == 1 }.map { "답 $it" }, answersOf(past, "outdated_attempts"))
    }

    @Test
    fun `지금 질문의 답이 최근 100개보다 오래되었어도 정답을 보인다`() {
        val person = bed.visitor()
        person.attempt(1, START)
        (2..121).forEach { person.attempt(it, START.plusSeconds(it * 60L), hash = QuizContent.oldQuestionTwoHash) }
        assertNotNull(person.past()["correct_answer"], "답한 질문의 정답을 가렸다")
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `단계와 다음 복습일과 통계는 최근 100개 앞의 답까지 모두로 계산한다`() {
        val person = bed.visitor()
        // 첫날 · 1일 뒤 · 3일 뒤를 차례로 맞혀 7일 단계가 된 뒤, 같은 날 더 맞힌 120개는 단계를 바꾸지 않는다 — 최근 100개만 보면 1일 단계다
        listOf(0L, 1L, 4L).forEachIndexed { index, day -> person.attempt(index + 1, START.plusSeconds(day * 86_400), "CORRECT") }
        (11..130).forEach { person.attempt(it, START.plusSeconds(4 * 86_400L + it), "CORRECT") }
        val status = (bed.ok(person.read("/api/quiz/questions", "topic" to QuizContent.TOPIC))["questions"] as List<Map<String, Any?>>).single { it["number"] == 2 }["status"] as Map<String, Any?>
        val due = (bed.ok(person.read("/api/quiz/review"))["items"] as List<Map<String, Any?>>).single()
        listOf("질문 목록" to status, "복습 목록" to due, "오늘의 복습" to person.today().single()).forEach { (what, item) ->
            assertEquals("SEVEN_DAYS" to "2026-01-12", item["stage"] to item["next_review_on"], what)
        }
        assertEquals(123, bed.ok(person.read("/api/quiz/my-records"))["quiz_attempts"])
        assertEquals(100, answersOf(person.past()).size)
    }
}
