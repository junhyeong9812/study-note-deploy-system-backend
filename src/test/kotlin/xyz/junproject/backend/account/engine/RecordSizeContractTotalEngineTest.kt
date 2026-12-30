package xyz.junproject.backend.account.engine

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.mock.web.MockHttpServletResponse
import xyz.junproject.backend.account.SignupApplication
import xyz.junproject.backend.account.engine.RecordSizeContractBed.Companion.LIMIT
import xyz.junproject.backend.account.engine.RecordSizeContractBed.Companion.TEXTS
import xyz.junproject.backend.quiz.QuizContent
import xyz.junproject.backend.study.RetrieveFixture
import xyz.junproject.backend.study.ReviewFixture
import xyz.junproject.backend.study.StudyFixture
import java.util.UUID

/** 한 사람이 쓴 글의 총량 50MB(계약 3절 1, I49) */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RecordSizeContractTotalEngineTest {
    private val bed = RecordSizeContractBed("record_size_contract_total")

    @AfterAll fun close() = bed.close()
    @BeforeEach fun clear() = bed.clear()

    /**
     * 꼭 50MB 면 409 record_full 이고 아무 글도 바뀌지 않으며, 한 바이트 모자라면 같은 요청이 저장된다(넘는 마지막 하나는 들어간다).
     * 그 뒤 다음 글은 다시 막힌다
     */
    private fun assertBounded(what: String, person: RecordSizeContractBed.Person, write: () -> MockHttpServletResponse) {
        person.fillTo(LIMIT)
        val before = person.fingerprint()
        repeat(2) { SignupApplication.assertError(409, "record_full", write(), "$what: 꼭 50MB") }
        assertEquals(before, person.fingerprint(), "$what: 막힌 쓰기가 글을 바꿨다")
        person.fillTo(LIMIT - 1)
        val rows = person.fingerprint().size
        bed.ok(write(), "$what: 한 바이트 모자람")
        assertEquals(rows + 1, person.fingerprint().size, "$what: 저장된 글의 수")
        bed.assertQuizFull(person.quiz(), "$what: 넘은 뒤의 다음 글")
    }

    @Test
    fun `퀴즈의 답은 50MB 에 닿으면 채점은 보이고 record_full 로 저장되지 않는다`() {
        listOf("방문자" to bed.visitor(), "가입자" to bed.member(9_001), "주인" to bed.owner()).forEach { (who, person) ->
            person.fillTo(LIMIT)
            val before = person.fingerprint()
            val attempt = UUID.randomUUID()
            repeat(2) { bed.assertQuizFull(person.quiz(attempt), "$who: 꼭 50MB") }
            assertEquals(before, person.fingerprint(), "$who: 막힌 쓰기가 글을 바꿨다")
            person.fillTo(LIMIT - 1)
            bed.assertQuizSaved(person.quiz(attempt), "$who: 한 바이트 모자람")
            bed.assertQuizFull(person.quiz(), "$who: 넘은 뒤")
        }
    }

    @Test
    fun `예측은 50MB 에 닿으면 막힌다`() {
        val person = bed.visitor()
        val id = UUID.randomUUID()
        assertBounded("예측", person) { person.prediction(StudyFixture.ALPHA.order, id) }
    }

    @Test
    fun `대조의 글은 50MB 에 닿으면 막힌다`() {
        val person = bed.visitor()
        bed.ok(person.prediction(StudyFixture.ALPHA.order))
        val id = UUID.randomUUID()
        assertBounded("대조", person) { person.contrast(StudyFixture.ALPHA.order, StudyFixture.EXPLANATION, id) }
    }

    @Test
    fun `힌트를 열 때 쓰던 글은 50MB 에 닿으면 막힌다`() {
        val person = bed.visitor().learned(StudyFixture.ALPHA.order)
        val id = UUID.randomUUID()
        assertBounded("힌트", person) { person.hint("Q1", id) }
    }

    @Test
    fun `단계 학습의 첫 답과 다시 쓴 답은 50MB 에 닿으면 막힌다`() {
        val person = bed.visitor().learned(StudyFixture.ALPHA.order)
        val first = UUID.randomUUID()
        assertBounded("첫 답", person) { person.answer("Q1", first) }
        bed.ok(person.confirm("Q1", first, present = false), "확정은 글이 없다")
        person.removeBallast()
        val second = UUID.randomUUID()
        assertBounded("다시 쓴 답", person) { person.answer("Q1", second) }
    }

    @Test
    fun `연결해 쓴 글은 50MB 에 닿으면 막힌다`() {
        val person = bed.visitor().learned(StudyFixture.ALPHA.order).passed("Q1").learned(StudyFixture.BRAVO.order).learned(StudyFixture.CHARLIE.order).passed("Q2")
        val id = UUID.randomUUID()
        assertBounded("연결", person) { person.connection(id) }
    }

    @Test
    fun `복습의 답은 요소로 확정하는 것도 스스로 채점하는 것도 50MB 에 닿으면 막힌다`() {
        listOf(ReviewFixture.STAGED_TOPIC, ReviewFixture.PLAIN_TOPIC).forEach { topic ->
            val person = bed.visitor()
            person.dueToday(topic)
            val item = person.today().single()
            val id = UUID.randomUUID()
            assertBounded("복습 $topic", person) { person.review(item, id) }
        }
    }

    @Test
    fun `다섯 갈래의 글이 저마다 그리고 합쳐서 총량에 든다`() {
        val person = bed.visitor()
        TEXTS.forEach { (table, _) ->
            person.plant(table, "repeat('a', $LIMIT::int)")
            bed.assertQuizFull(person.quiz(), "$table 한 갈래로 50MB")
            person.clearPlanted()
        }
        TEXTS.forEach { (table, _) -> person.plant(table, "repeat('a', ${LIMIT / 5}::int)") }
        assertEquals(LIMIT, person.total(), "준비")
        bed.assertQuizFull(person.quiz(), "다섯 갈래를 합쳐 50MB")
        bed.jdbc.update("UPDATE study_hint SET draft = substr(draft, 2) WHERE visitor_id = ?", person.visitorId)
        bed.assertQuizSaved(person.quiz(), "합쳐서 한 바이트 모자람")
    }

    @Test
    fun `글자가 아니라 UTF-8 바이트로 센다`() {
        val person = bed.visitor()
        val letters = (LIMIT / 3).toInt()
        person.plant("study_prediction", "repeat('가', $letters) || 'aa'")
        assertEquals(LIMIT, person.total(), "준비: ${letters + 2}글자")
        bed.assertQuizFull(person.quiz(), "한글로 꼭 50MB")
        person.clearPlanted()
        person.plant("study_prediction", "repeat('가', $letters) || 'a'")
        bed.assertQuizSaved(person.quiz(answer = "가"), "한글로 한 바이트 모자람")
        assertEquals(LIMIT + 2, person.total())
        bed.assertQuizFull(person.quiz(), "한글 한 글자가 넘긴 뒤")
    }

    @Test
    fun `모델의 의견과 인용과 보고 그리고 남의 글은 세지 않는다`() {
        val other = bed.visitor().fillTo(LIMIT)
        val person = bed.visitor().learned(StudyFixture.ALPHA.order)
        val attempt = UUID.randomUUID()
        bed.ok(person.answer("Q1", attempt))
        val quiz = UUID.randomUUID()
        bed.assertQuizSaved(person.quiz(quiz), "준비")
        bed.jdbc.update("INSERT INTO quiz_opinion (attempt_id, opinion, suggested_grade, source, created_at) VALUES (?, repeat('a', 30000000), 'WRONG', 'claude', now())", quiz)
        bed.jdbc.update("INSERT INTO study_element_check (attempt_id, source, element_no, present, quote, created_at) VALUES (?, 'claude', 1, true, repeat('a', 30000000), now())", attempt)
        bed.jdbc.update("INSERT INTO topic_report (report_id, visitor_id, topic_path, kind, version, content_sha, metrics, created_at) VALUES (?, ?, 'cs/os/x', 'study_done', 'v', 'sha', " +
            "jsonb_build_object('schema', 1, 'text', repeat('a', 30000000)), now())", UUID.randomUUID(), person.visitorId)
        bed.assertQuizSaved(person.quiz(), "모델의 글이 90MB")
        person.fillTo(LIMIT - 1)
        bed.assertQuizSaved(person.quiz(), "내 글이 한 바이트 모자람")
        // 남이 가득 찼어도 처음 온 방문자의 첫 답과 첫 예측은 저장된다
        bed.assertQuizSaved(bed.quizAnswer(null), "첫 답")
        bed.ok(bed.post("/api/study/predictions", mapOf("prediction_id" to "${UUID.randomUUID()}", "topic" to RetrieveFixture.TOPIC,
            "section_id" to RecordSizeContractBed.sectionId(StudyFixture.ALPHA.order), "prediction" to StudyFixture.PREDICTION), null), "첫 예측")
        assertEquals(LIMIT, other.total(), "남의 글이 바뀌었다")
    }

    @Test
    fun `가득 차도 글이 없는 쓰기와 읽기는 된다`() {
        val person = bed.visitor().learned(StudyFixture.ALPHA.order)
        val waiting = UUID.randomUUID()
        bed.ok(person.answer("Q1", waiting))
        val quiz = UUID.randomUUID()
        bed.assertQuizSaved(person.quiz(quiz), "준비")
        person.dueToday(ReviewFixture.PLAIN_TOPIC); person.dueToday(ReviewFixture.STAGED_TOPIC)
        val reviews = person.today().associate { item -> item["mode"] to UUID.randomUUID().also { bed.ok(person.review(item, it)) } }
        assertEquals(setOf<Any?>("self", "elements"), reviews.keys, "준비")
        person.fillTo(LIMIT)
        val before = person.fingerprint()
        bed.ok(person.post("/api/quiz/grades", mapOf("attempt_id" to "$quiz", "grade" to "CORRECT")), "퀴즈의 채점")
        bed.ok(person.confirm("Q1", waiting), "단계 학습의 확정")
        bed.ok(person.post("/api/review/grades", mapOf("attempt_id" to "${reviews["self"]}", "grade" to "CORRECT")), "복습의 채점")
        bed.ok(person.post("/api/review/confirmations", mapOf("attempt_id" to "${reviews["elements"]}", "elements" to listOf(true, true, true))), "복습의 확정")
        listOf(true, false).forEach { bed.ok(person.post("/api/learning/reading", mapOf("topic" to RecordSizeContractBed.READING_TOPIC, "read" to it)), "읽음 표시 $it") }
        listOf("/api/study/topic" to listOf("topic" to RetrieveFixture.TOPIC), "/api/review/today" to emptyList(), "/api/quiz/questions" to listOf("topic" to QuizContent.TOPIC),
            "/api/quiz/answers" to listOf("topic" to QuizContent.TOPIC, "number" to "1"), "/api/quiz/review" to emptyList(), "/api/quiz/my-records" to emptyList(),
            "/api/learning/history" to emptyList()).forEach { (path, parameters) -> bed.ok(person.read(path, *parameters.toTypedArray()), path) }
        assertEquals(before, person.fingerprint())
    }

    @Test
    fun `가득 차도 설명 없는 대조는 된다`() {
        val person = bed.visitor()
        bed.ok(person.prediction(StudyFixture.ALPHA.order))
        person.fillTo(LIMIT)
        bed.ok(person.contrast(StudyFixture.ALPHA.order, null), "글이 없는 대조")
    }

    @Test
    fun `이미 저장된 글을 같은 번호로 다시 보내면 가득 차도 처음 결과다`() {
        val person = bed.visitor().learned(StudyFixture.ALPHA.order)
        val (hint, answer, quiz) = List(3) { UUID.randomUUID() }
        bed.ok(person.hint("Q1", hint)); bed.ok(person.answer("Q1", answer)); bed.assertQuizSaved(person.quiz(quiz), "준비")
        person.fillTo(LIMIT)
        val before = person.fingerprint()
        bed.assertQuizSaved(person.quiz(quiz), "퀴즈")
        bed.ok(person.hint("Q1", hint), "힌트")
        bed.ok(person.answer("Q1", answer), "단계 학습")
        assertEquals(before, person.fingerprint())
    }

    @Test
    fun `내 기록 지우기로 지우면 방문자도 가입자도 다시 저장된다`() {
        val visitor = bed.visitor().fillTo(LIMIT)
        bed.assertQuizFull(visitor.quiz(), "방문자")
        bed.ok(bed.forget(visitor.cookie), "방문자의 지우기")
        bed.assertQuizSaved(bed.quizAnswer(visitor.cookie), "방문자의 다음 답")

        val member = bed.member(9_002).fillTo(LIMIT)
        bed.assertQuizFull(member.quiz(), "가입자")
        bed.ok(bed.forget(member.cookie), "가입자의 지우기")
        val again = bed.application.browser().signIn(9_002)
        assertNotEquals(member.visitorId, bed.database.visitorIdOf(9_002), "준비")
        bed.assertQuizSaved(bed.quizAnswer(again), "가입자의 다음 답")
    }
}
