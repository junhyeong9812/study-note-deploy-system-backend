package xyz.junproject.backend.progress.engine

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import xyz.junproject.backend.chat.usecase.EscalateRefusal
import xyz.junproject.backend.chat.usecase.EscalateResult
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.progress.infra.ProgressStore
import xyz.junproject.backend.study.RetrieveFixture
import xyz.junproject.backend.study.RetrieveFixture.ALPHA
import xyz.junproject.backend.study.RetrieveFixture.TOPIC
import xyz.junproject.backend.study.StudyTestBed
import xyz.junproject.backend.study.answer
import xyz.junproject.backend.study.confirm
import xyz.junproject.backend.study.connect
import xyz.junproject.backend.study.giveUp
import xyz.junproject.backend.study.hint
import xyz.junproject.backend.study.installRetrieve
import xyz.junproject.backend.study.passQuestion
import xyz.junproject.backend.study.suggest
import xyz.junproject.backend.study.visitorAtAlphaQuiz
import xyz.junproject.backend.study.wikiStatus
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 실제 PostgreSQL — S3b 의 새 표(명세 "조각 3b 의 계약 — 고침 1"의 14: `study_attempt` · `study_hint` · `study_element_check` · `study_connection`)와
 * 묶음(포기 · 확정은 한 트랜잭션 · 하루 상한 15) · CASCADE · 기존 퀴즈 표와의 관계(확정된 학습 시도는 질문 상태에 보이고 확정 전은 건너뛴다).
 * 실제 [ProgressStore] 위의 [StudyTestBed](HTTP). 연결의 세션 시간대는 한국과 날짜가 다른 곳(Pacific/Honolulu).
 */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StudyRetrieveEngineTest {
    private val schema = "study_retrieve_engine"
    private val administration = EngineSupport.administration()
    private val administrationJdbc = JdbcTemplate(administration)
    private val pool = HikariDataSource(HikariConfig().apply {
        jdbcUrl = "${EngineSupport.databaseUrl}?currentSchema=${this@StudyRetrieveEngineTest.schema}"
        username = EngineSupport.databaseUser; password = EngineSupport.databasePassword
        maximumPoolSize = 8
        connectionInitSql = "SET TIME ZONE 'Pacific/Honolulu'"
    })
    private val jdbc = JdbcTemplate(pool)
    private val store = ProgressStore(jdbc)
    private lateinit var bed: StudyTestBed

    @BeforeEach
    fun reset() {
        EngineSupport.recreateSchema(administrationJdbc, schema)
        store.createSchema()
        bed = StudyTestBed(records = store).also { it.installRetrieve() }
    }

    @AfterEach
    fun closeBed() = bed.close()

    @AfterAll
    fun close() {
        administrationJdbc.execute("DROP SCHEMA IF EXISTS $schema CASCADE")
        pool.close()
        administration.close()
    }

    private fun visitorIdOf(cookie: Cookie): Long = store.findVisitor(VisitorToken.hash(cookie.value))!!.id
    private fun count(sql: String, vararg arguments: Any): Int = jdbc.queryForObject(sql, Int::class.java, *arguments)!!
    private fun now() = bed.clock.instant().atOffset(ZoneOffset.UTC)

    @Test
    fun `새 표가 만들어지고 방문자를 지우면 힌트 시도 요소 확인 연결이 함께 사라진다`() {
        val cookie = bed.visitorAtAlphaQuiz()
        val visitorId = visitorIdOf(cookie)
        bed.hint("Q1", RetrieveFixture.draft(1), cookie)
        val attemptId = UUID.randomUUID()
        bed.answer("Q1", cookie, attemptId = attemptId)
        bed.confirm(attemptId, listOf(true, true, true), cookie)
        assertEquals(1, count("SELECT count(*) FROM study_hint WHERE visitor_id = ?", visitorId))
        assertEquals(1, count("SELECT count(*) FROM study_attempt WHERE attempt_id = ?", attemptId))
        assertEquals(3, count("SELECT count(*) FROM study_element_check WHERE attempt_id = ? AND source = 'learner'", attemptId))
        jdbc.update("INSERT INTO study_connection (connection_id, visitor_id, topic_path, slot, text, submitted_at) VALUES (?, ?, ?, ?, ?, ?)",
            UUID.randomUUID(), visitorId, TOPIC, 1, "심어 둔 연결", now())

        store.deleteVisitor(visitorId)
        listOf("study_hint", "study_connection").forEach { table -> assertEquals(0, count("SELECT count(*) FROM $table WHERE visitor_id = ?", visitorId), table) }
        assertEquals(0, count("SELECT count(*) FROM study_attempt"), "시도를 지웠는데 study_attempt 가 남았다")
        assertEquals(0, count("SELECT count(*) FROM study_element_check"), "시도를 지웠는데 요소 확인이 남았다")
    }

    @Test
    fun `표의 제약 — 힌트 칸 하나 · 요소 확인의 쪽 · 시도의 갈래`() {
        val cookie = bed.visitorAtAlphaQuiz()
        val visitorId = visitorIdOf(cookie)
        val insertHint = { id: UUID -> jdbc.update("INSERT INTO study_hint (hint_id, visitor_id, topic_path, question_number, slot, draft, opened_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
            id, visitorId, TOPIC, 1, 1, "초안", now()) }
        insertHint(UUID.randomUUID())
        assertThrows(DataAccessException::class.java, { insertHint(UUID.randomUUID()) }, "같은 질문의 같은 칸을 두 번 받았다")
        assertEquals("learn", jdbc.queryForObject("SELECT round FROM study_hint WHERE visitor_id = ?", String::class.java, visitorId), "round 의 기본값")
        val attemptId = UUID.randomUUID()
        bed.answer("Q1", cookie, attemptId = attemptId)
        assertThrows(DataAccessException::class.java, {
            jdbc.update("INSERT INTO study_element_check (attempt_id, source, element_no, present, quote, created_at) VALUES (?, 'teacher', 1, true, null, ?)", attemptId, now())
        }, "모르는 쪽을 받았다")
        assertThrows(DataAccessException::class.java, {
            jdbc.update("UPDATE study_attempt SET kind = 'OTHER' WHERE attempt_id = ?", attemptId)
        }, "모르는 갈래를 받았다")
    }

    @Test
    fun `ANSWER 에서의 포기는 포기 표지의 시도와 틀림 채점과 GIVE_UP 을 함께 남긴다`() {
        val cookie = bed.visitorAtAlphaQuiz()
        val attemptId = UUID.randomUUID()
        assertEquals(200, bed.giveUp("Q1", cookie, attemptId = attemptId).status)
        assertEquals("(포기)", jdbc.queryForObject("SELECT answer FROM quiz_attempt WHERE attempt_id = ?", String::class.java, attemptId))
        assertEquals("WRONG", jdbc.queryForObject("SELECT grade FROM quiz_grade WHERE attempt_id = ?", String::class.java, attemptId))
        assertEquals("GIVE_UP", jdbc.queryForObject("SELECT kind FROM study_attempt WHERE attempt_id = ?", String::class.java, attemptId))
    }

    @Test
    fun `확정은 학습자의 요소 줄과 채점을 함께 남기고 시도에 힌트 수 차례 판이 남는다`() {
        val cookie = bed.visitorAtAlphaQuiz()
        bed.hint("Q1", RetrieveFixture.draft(1), cookie)
        bed.hint("Q1", RetrieveFixture.draft(2), cookie)
        val attemptId = UUID.randomUUID()
        bed.answer("Q1", cookie, attemptId = attemptId)
        assertEquals(0, count("SELECT count(*) FROM quiz_grade WHERE attempt_id = ?", attemptId), "확정 전에 채점이 있다")
        bed.confirm(attemptId, listOf(true, false, true), cookie)
        assertEquals("PARTIAL", jdbc.queryForObject("SELECT grade FROM quiz_grade WHERE attempt_id = ?", String::class.java, attemptId))
        assertEquals(listOf(true, false, true), jdbc.queryForList("SELECT present FROM study_element_check WHERE attempt_id = ? AND source = 'learner' ORDER BY element_no",
            Boolean::class.java, attemptId))
        val row = jdbc.queryForMap("SELECT kind, ordinal, hints_used, study_sha FROM study_attempt WHERE attempt_id = ?", attemptId)
        assertEquals("ANSWER", row["kind"])
        assertEquals(1, (row["ordinal"] as Number).toInt())
        assertEquals(2, (row["hints_used"] as Number).toInt())
        assertEquals(StudyTestBed.HEAD, row["study_sha"])
    }

    @Test
    fun `제안의 실패는 Claude 쪽의 표지 줄로 남는다`() {
        val cookie = bed.loggedIn(bed.visitorAtAlphaQuiz())
        val attemptId = UUID.randomUUID()
        bed.answer("Q1", cookie, attemptId = attemptId)
        bed.grader.answer = { EscalateResult.Refused(EscalateRefusal.TIMEOUT) }
        bed.suggest(attemptId, cookie)
        val marker = jdbc.queryForList("SELECT element_no, present FROM study_element_check WHERE attempt_id = ? AND source = 'claude'", attemptId)
        assertEquals(1, marker.size, "실패의 표지 줄이 하나가 아니다: $marker")
        assertEquals(0, (marker.single()["element_no"] as Number).toInt())
        assertNull(marker.single()["present"])
    }

    @Test
    fun `두 탭이 같은 질문에 동시에 답해도 학습 시도는 하나이고 500 이 아니다`() {
        val cookie = bed.visitorAtAlphaQuiz()
        val executor = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        try {
            val futures = (0 until 4).map { executor.submit(Callable { start.await(); bed.answer("Q1", cookie) }) }
            start.countDown()
            val statuses = futures.map { it.get(60, TimeUnit.SECONDS).status }
            assertEquals(1, statuses.count { it == 200 }, "동시 답의 응답: $statuses")
            assertTrue(statuses.all { it == 200 || it == 409 }, "동시 답의 응답: $statuses")
        } finally {
            executor.shutdownNow()
        }
        assertEquals(1, count("SELECT count(*) FROM study_attempt"))
    }

    @Test
    fun `확정 전의 학습 시도는 질문 상태에 들지 않고 확정되면 기존 퀴즈 화면에 보인다`() {
        val plain = bed.knownVisitor()
        val cookie = bed.visitorAtAlphaQuiz()
        val attemptId = UUID.randomUUID()
        bed.answer("Q1", cookie, attemptId = attemptId)
        val questions = { visitor: Cookie -> bed.data(bed.perform(MockMvcRequestBuilders.get("/api/quiz/questions").param("topic", TOPIC).cookie(visitor))) }
        assertEquals(questions(plain), questions(cookie), "확정 전의 학습 시도가 질문 상태에 들었다")
        bed.confirm(attemptId, listOf(true, true, true), cookie)
        assertNotEquals(questions(plain), questions(cookie), "확정된 학습 시도가 질문 상태에 없다")
    }

    @Test
    fun `마지막 채점은 힌트를 쓴 답의 확정과 포기의 틀림을 세고 확정 전의 답은 세지 않는다`() {
        val hinted = bed.visitorAtAlphaQuiz()
        assertEquals(200, bed.hint("Q1", RetrieveFixture.draft(1), hinted).status, "준비: 힌트")
        val attemptId = UUID.randomUUID()
        assertEquals(200, bed.answer("Q1", hinted, attemptId = attemptId).status, "준비: 답")
        assertNull(bed.wikiStatus(hinted, TOPIC, 1)!!["last_grade"], "확정 전")
        assertEquals(200, bed.confirm(attemptId, listOf(true, true, true), hinted).status, "준비: 확정")
        assertEquals("CORRECT", bed.wikiStatus(hinted, TOPIC, 1)!!["last_grade"])

        val gaveUp = bed.visitorAtAlphaQuiz()
        assertEquals(200, bed.giveUp("Q1", gaveUp).status, "준비: 포기")
        assertEquals("WRONG", bed.wikiStatus(gaveUp, TOPIC, 1)!!["last_grade"])
    }

    // ── 하루 상한(고침 1 의 15) ──────────────────────────

    @Test
    fun `하루 힌트 300 을 넘으면 429 daily_limit 이다`() {
        val cookie = bed.visitorAtAlphaQuiz()
        val visitorId = visitorIdOf(cookie)
        (1..300).forEach { number ->
            jdbc.update("INSERT INTO study_hint (hint_id, visitor_id, topic_path, question_number, slot, draft, opened_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                UUID.randomUUID(), visitorId, "cs/os/seeded", number, 1, "심어 둔 초안", now())
        }
        val limited = bed.hint("Q1", RetrieveFixture.draft(1), cookie)
        assertEquals(429, limited.status, bed.text(limited))
        assertEquals("daily_limit", bed.errorCode(limited))
    }

    @Test
    fun `하루 연결 쓰기 300 을 넘으면 429 daily_limit 이다`() {
        val cookie = bed.visitorAtAlphaQuiz()
        val visitorId = visitorIdOf(cookie)
        bed.passQuestion("Q1", cookie)
        bed.predictAndContrast(RetrieveFixture.BRAVO.order, cookie, TOPIC)
        bed.predictAndContrast(RetrieveFixture.CHARLIE.order, cookie, TOPIC)
        bed.passQuestion("Q2", cookie)
        (1..300).forEach { number ->
            jdbc.update("INSERT INTO study_connection (connection_id, visitor_id, topic_path, slot, text, submitted_at) VALUES (?, ?, ?, ?, ?, ?)",
                UUID.randomUUID(), visitorId, "cs/os/seeded-$number", 1, "심어 둔 연결", now())
        }
        val limited = bed.connect(listOf("연결 쓰기의 글입니다 열자 넘게"), cookie)
        assertEquals(429, limited.status, bed.text(limited))
        assertEquals("daily_limit", bed.errorCode(limited))
    }

    @Test
    fun `하루 확정 300 은 그날 확정한 시도의 수이고 넘으면 429 daily_limit 이다`() {
        val cookie = bed.visitorAtAlphaQuiz()
        val visitorId = visitorIdOf(cookie)
        // 그날 확정한 학습 시도 300 — 시도 · 채점 · 학습 시도 · 학습자의 요소 줄을 함께 심는다
        (1..300).forEach { number ->
            val attemptId = UUID.randomUUID()
            jdbc.update("INSERT INTO quiz_attempt (attempt_id, visitor_id, topic_path, question_number, answer, content_sha, question_hash, submitted_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?)", attemptId, visitorId, "cs/os/seeded-$number", 1, "심어 둔 답", StudyTestBed.HEAD, "0".repeat(64), now())
            jdbc.update("INSERT INTO quiz_grade (attempt_id, grade, graded_at) VALUES (?, 'CORRECT', ?)", attemptId, now())
            jdbc.update("INSERT INTO study_attempt (attempt_id, kind, ordinal, hints_used, study_sha, submitted_at) VALUES (?, 'ANSWER', 1, 0, ?, ?)",
                attemptId, StudyTestBed.HEAD, now())
            jdbc.update("INSERT INTO study_element_check (attempt_id, source, element_no, present, quote, created_at) VALUES (?, 'learner', 1, true, null, ?)",
                attemptId, now())
        }
        val attemptId = UUID.randomUUID()
        assertEquals(200, bed.answer("Q1", cookie, attemptId = attemptId).status, "준비: 답(시도 300 은 1,000 아래)")
        val limited = bed.confirm(attemptId, listOf(true, true, true), cookie)
        assertEquals(429, limited.status, bed.text(limited))
        assertEquals("daily_limit", bed.errorCode(limited))
        assertEquals(0, count("SELECT count(*) FROM quiz_grade WHERE attempt_id = ?", attemptId), "상한을 넘은 확정이 채점을 남겼다")
    }

    @Test
    fun `답과 포기는 기존 시도의 하루 1000 을 함께 쓴다`() {
        val cookie = bed.visitorAtAlphaQuiz()
        val visitorId = visitorIdOf(cookie)
        (1..1_000).forEach {
            jdbc.update("INSERT INTO quiz_attempt (attempt_id, visitor_id, topic_path, question_number, answer, content_sha, question_hash, submitted_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?)", UUID.randomUUID(), visitorId, "cs/os/seeded", 1, "심어 둔 답", StudyTestBed.HEAD, "0".repeat(64), now())
        }
        listOf(bed.answer("Q1", cookie), bed.giveUp("Q1", cookie)).forEach { response ->
            assertEquals(429, response.status, bed.text(response))
            assertEquals("daily_limit", bed.errorCode(response))
        }
        assertEquals(0, count("SELECT count(*) FROM study_attempt"))
    }

    @Test
    fun `위키의 시도는 학습 흐름의 상태를 바꾸지 않고 학습 시도는 기존 채점 API 로 채점되지 않는다`() {
        val cookie = bed.visitorAtAlphaQuiz()
        val attemptId = UUID.randomUUID()
        bed.answer("Q1", cookie, attemptId = attemptId)
        val graded = bed.post("/api/quiz/grades", mapOf("attempt_id" to attemptId.toString(), "grade" to "CORRECT"), cookie)
        assertEquals(409, graded.status, bed.text(graded))
        assertEquals("study_attempt", bed.errorCode(graded))
        assertEquals(0, count("SELECT count(*) FROM quiz_grade WHERE attempt_id = ?", attemptId))
    }
}
