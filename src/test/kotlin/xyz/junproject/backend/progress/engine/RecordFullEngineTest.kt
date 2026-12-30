package xyz.junproject.backend.progress.engine

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.progress.infra.ProgressStore
import xyz.junproject.backend.progress.usecase.AnswerSubmission
import xyz.junproject.backend.progress.usecase.ReadingMarkWrite
import xyz.junproject.backend.progress.usecase.RecordFull
import xyz.junproject.backend.quiz.QuizTestBed
import xyz.junproject.backend.study.RetrieveFixture
import xyz.junproject.backend.study.RetrieveFixture.ALPHA
import xyz.junproject.backend.study.RetrieveFixture.BRAVO
import xyz.junproject.backend.study.RetrieveFixture.CHARLIE
import xyz.junproject.backend.study.RetrieveFixture.TOPIC
import xyz.junproject.backend.study.ReviewFixture.PLAIN_TOPIC
import xyz.junproject.backend.study.StudyTestBed
import xyz.junproject.backend.study.answer
import xyz.junproject.backend.study.answerItem
import xyz.junproject.backend.study.confirm
import xyz.junproject.backend.study.connect
import xyz.junproject.backend.study.dueToday
import xyz.junproject.backend.study.giveUp
import xyz.junproject.backend.study.hint
import xyz.junproject.backend.study.installRetrieve
import xyz.junproject.backend.study.installReview
import xyz.junproject.backend.study.passQuestion
import xyz.junproject.backend.study.reviewItem
import xyz.junproject.backend.study.todayData
import xyz.junproject.backend.study.visitorAtAlphaQuiz
import java.time.Instant
import java.util.UUID

/** 한 사람이 쓴 글의 총량 50MB — 실제 PostgreSQL 에서 요청부터 줄까지 */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RecordFullEngineTest {
    private val schema = "record_full_engine"
    private val limit = 52_428_800L
    private val administration = EngineSupport.administration()
    private val pool = EngineSupport.schemaPool(schema)
    private val jdbc = JdbcTemplate(pool)
    private val store = ProgressStore(jdbc)

    @BeforeEach
    fun reset() {
        EngineSupport.recreateSchema(JdbcTemplate(administration), schema)
        store.createSchema()
    }

    @AfterAll
    fun close() {
        JdbcTemplate(administration).execute("DROP SCHEMA IF EXISTS $schema CASCADE")
        pool.close()
        administration.close()
    }

    private fun visitorIdOf(token: String) = store.findVisitor(VisitorToken.hash(token))!!.id
    private fun written(visitorId: Long): Long = jdbc.queryForObject(
        listOf("quiz_attempt" to "answer", "study_prediction" to "prediction", "study_contrast" to "explanation", "study_hint" to "draft", "study_connection" to "text")
            .joinToString(" + ", "SELECT ") { (table, column) -> "(SELECT COALESCE(sum(octet_length($column)), 0) FROM $table WHERE visitor_id = $visitorId)" }, Long::class.java)!!
    /** 모든 글이 [total] 바이트가 되게 다른 주제의 답으로 채운다 — 한 글자가 3바이트 */
    private fun fillTo(visitorId: Long, total: Long) {
        val missing = total - written(visitorId)
        jdbc.update("INSERT INTO quiz_attempt SELECT gen_random_uuid(), ?, 'cs/filler/a', 1, repeat('가', (? / 3)::int) || repeat('a', (? % 3)::int), 'sha', 'hash', TIMESTAMPTZ '2026-01-01'",
            visitorId, missing, missing)
        assertEquals(total, written(visitorId))
    }
    private fun empty(visitorId: Long) = jdbc.update("DELETE FROM quiz_attempt WHERE visitor_id = ? AND topic_path = 'cs/filler/a'", visitorId)

    /** 상한에 닿은 동안 409 `record_full` 이고 아무 줄도 남지 않으며, 지우면 같은 요청이 저장된다 */
    private fun StudyTestBed.assertClosedWhileFull(what: String, visitorId: Long, send: () -> MockHttpServletResponse) {
        fillTo(visitorId, limit)
        val refused = send()
        assertEquals(409 to "record_full", refused.status to errorCode(refused), what)
        assertEquals(limit, written(visitorId), "$what: 거절된 글이 남았다")
        empty(visitorId)
        val saved = send()
        assertEquals(200, saved.status, "$what: 지운 뒤에도 저장되지 않는다: ${text(saved)}")
    }

    @Test
    fun `퀴즈의 답은 넘게 만드는 마지막 하나까지 저장되고 그 뒤에는 정답과 함께 record_full 이다`() {
        QuizTestBed(records = store).use { bed ->
            bed.submit(bed.answerBody())
            val token = bed.issuedTokens.last()
            val cookie = bed.visitorCookie(token)
            val visitorId = visitorIdOf(token)
            fillTo(visitorId, limit - 1)
            val last = bed.answerBody(answer = "가".repeat(4_000))
            assertEquals(true, bed.data(bed.submit(last, cookie))["saved"], "상한 바로 앞에서는 저장된다")
            assertEquals(limit - 1 + 12_000, written(visitorId))

            val refused = bed.data(bed.submit(bed.answerBody(), cookie))
            assertEquals(listOf(false, "record_full"), listOf(refused["saved"], refused["not_saved_reason"]))
            assertNotNull(refused["correct_answer"], "정답은 보인다")
            assertEquals(3, jdbc.queryForObject("SELECT count(*) FROM quiz_attempt WHERE visitor_id = ?", Int::class.java, visitorId))
            assertEquals(true, bed.data(bed.submit(last, cookie))["saved"], "이미 저장된 답의 재전송은 처음 결과다")

            assertEquals(true, bed.data(bed.submit(bed.answerBody()))["saved"], "다른 사람은 막히지 않는다")
            empty(visitorId)
            assertEquals(true, bed.data(bed.submit(bed.answerBody(), cookie))["saved"], "지우면 다시 저장된다")
        }
    }

    @Test
    fun `상한에 닿은 뒤에도 남의 시도 번호는 저장하지 않은 것이 아니라 거절이다`() {
        QuizTestBed(records = store).use { bed ->
            val others = bed.answerBody()
            bed.submit(others)
            bed.submit(bed.answerBody())
            val token = bed.issuedTokens.last()
            fillTo(visitorIdOf(token), limit)
            assertEquals("attempt_id_taken", bed.errorCode(bed.submit(others, bed.visitorCookie(token))))
        }
    }

    @Test
    fun `단계 학습의 글마다 상한에 닿으면 409 이고 지우면 저장된다`() {
        StudyTestBed(records = store).use { bed ->
            bed.installRetrieve()
            val cookie = bed.knownVisitor()
            val visitorId = visitorIdOf(cookie.value)
            bed.assertClosedWhileFull("예측", visitorId) { bed.predict(ALPHA.order, cookie, topic = TOPIC) }
            val sectionId = bed.idAt(bed.data(bed.topic(TOPIC, cookie)), ALPHA.order)
            bed.assertClosedWhileFull("대조", visitorId) { bed.contrast(sectionId, cookie, topic = TOPIC) }
            bed.assertClosedWhileFull("힌트", visitorId) { bed.hint("Q1", RetrieveFixture.draft(1), cookie) }
            bed.assertClosedWhileFull("답", visitorId) { bed.answer("Q1", cookie, attemptId = UUID.nameUUIDFromBytes(byteArrayOf(1))) }
            bed.confirm(UUID.nameUUIDFromBytes(byteArrayOf(1)), List(RetrieveFixture.ELEMENT_COUNTS.getValue(1)) { true }, cookie)
            bed.predictAndContrast(BRAVO.order, cookie, TOPIC)
            bed.predictAndContrast(CHARLIE.order, cookie, TOPIC)
            bed.passQuestion("Q2", cookie)
            bed.assertClosedWhileFull("연결", visitorId) { bed.connect(listOf("연결 쓰기의 글입니다 열자 넘게"), cookie) }
        }
    }

    @Test
    fun `복습의 답도 상한에 닿으면 409 이고 지우면 저장된다`() {
        StudyTestBed(records = store).use { bed ->
            bed.installReview()
            val cookie = bed.knownVisitor()
            bed.dueToday(cookie, PLAIN_TOPIC, 1)
            val item = reviewItem(bed.todayData(cookie), PLAIN_TOPIC, "Q1")
            bed.assertClosedWhileFull("복습", visitorIdOf(cookie.value)) { bed.answerItem(item, cookie) }
        }
    }

    @Test
    fun `글이 없는 쓰기와 읽기와 지우기는 상한에 닿아도 막지 않는다`() {
        StudyTestBed(records = store).use { bed ->
            bed.installRetrieve()
            val cookie = bed.visitorAtAlphaQuiz()
            val visitorId = visitorIdOf(cookie.value)
            val attemptId = UUID.randomUUID()
            bed.answer("Q1", cookie, attemptId = attemptId)
            bed.predict(BRAVO.order, cookie, topic = TOPIC)
            fillTo(visitorId, limit)
            assertEquals(200, bed.confirm(attemptId, List(RetrieveFixture.ELEMENT_COUNTS.getValue(1)) { true }, cookie).status, "확정")
            assertEquals(200, bed.topic(TOPIC, cookie).status, "읽기")
            val now = bed.clock.instant()
            assertEquals(ReadingMarkWrite.Saved(now), store.recordReadingMark(visitorId, TOPIC, true, now, now.minusSeconds(60), now.plusSeconds(60), 300), "읽음 표시")
            assertTrue(store.deleteVisitor(visitorId) > 0, "지우기")
        }
    }

    @Test
    fun `포기는 학습자의 글이 아니라 상한에 닿아도 받는다`() {
        StudyTestBed(records = store).use { bed ->
            bed.installRetrieve()
            val cookie = bed.visitorAtAlphaQuiz()
            fillTo(visitorIdOf(cookie.value), limit)
            assertEquals(200, bed.giveUp("Q1", cookie).status)
        }
    }

    @Test
    fun `앞서 잰 합이 있어도 다른 자리가 넣은 줄과 합치기로 옮겨 온 줄을 센다`() {
        QuizTestBed(records = store).use { bed ->
            bed.submit(bed.answerBody())
            val cookie = bed.visitorCookie(bed.issuedTokens.last())
            repeat(3) { assertEquals(true, bed.data(bed.submit(bed.answerBody(), cookie))["saved"]) }
            fillTo(visitorIdOf(cookie.value), limit)   // 이 자리를 거치지 않은 줄
            assertEquals("record_full", bed.data(bed.submit(bed.answerBody(), cookie))["not_saved_reason"])
        }
        val rows = AccountEngineRows(jdbc, store, JdbcTemplate(administration))
        val account = rows.login(null).visitorId
        rows.attempt(account, "cs/os/process", 1, 1)
        val browser = rows.visitor("browser")
        fillTo(browser, limit)
        rows.login("browser")
        assertThrows(RecordFull::class.java) {
            store.recordAttempt(account, AnswerSubmission(UUID.randomUUID(), "cs/os/process", 1, "답", "sha", "hash"), Instant.now())
        }
    }
}
