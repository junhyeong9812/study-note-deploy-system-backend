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
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.progress.infra.ProgressStore
import xyz.junproject.backend.quiz.domain.QuizSplitResult
import xyz.junproject.backend.quiz.domain.QuizSplitter
import xyz.junproject.backend.study.StudyFixture
import xyz.junproject.backend.study.StudyFixture.ALPHA
import xyz.junproject.backend.study.StudyFixture.BRAVO
import xyz.junproject.backend.study.StudyFixture.CHARLIE
import xyz.junproject.backend.study.StudyFixture.SECOND_TOPIC
import xyz.junproject.backend.study.StudyFixture.TOPIC
import xyz.junproject.backend.study.StudyTestBed
import java.time.ZoneOffset
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 실제 PostgreSQL — 단계 학습(S3a)의 새 표 둘(`study_prediction` · `study_contrast`)과 예측 · 대조의 묶음.
 * 명세 "조각 3a 의 계약" backend 1 · 8 과 "고침 1"(멱등과 겹침 · 묶음 — 방문자 줄 `FOR UPDATE` → 지금 상태의 판정 → 그날(한국 날짜)의 수 → 넣기).
 * UNIQUE · CHECK · CASCADE · 같은 절의 동시 예측 · 남의 번호 · 하루 상한의 원자성 · 방문자끼리 섞이지 않음 · 끝냄 · 복습 · 퀴즈는 그대로.
 * 실제 [ProgressStore] 위의 [StudyTestBed](HTTP). 연결의 세션 시간대는 한국과 날짜가 다른 곳(Pacific/Honolulu)으로 둔다.
 */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StudyPredictionEngineTest {
    private val schema = "study_predict_engine"
    private val administration = EngineSupport.administration()
    private val administrationJdbc = JdbcTemplate(administration)
    private val pool = HikariDataSource(HikariConfig().apply {
        jdbcUrl = "${EngineSupport.databaseUrl}?currentSchema=${this@StudyPredictionEngineTest.schema}"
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
        bed = StudyTestBed(records = store)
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

    private fun predictions(visitorId: Long) = count("SELECT count(*) FROM study_prediction WHERE visitor_id = ?", visitorId)
    private fun contrasts(visitorId: Long) = count("SELECT count(*) FROM study_contrast WHERE visitor_id = ?", visitorId)

    private fun <T> concurrently(count: Int, work: (Int) -> T): List<T> {
        val executor = Executors.newFixedThreadPool(count)
        val start = CountDownLatch(1)
        try {
            val futures = (0 until count).map { index -> executor.submit(Callable { start.await(); work(index) }) }
            start.countDown()
            return futures.map { it.get(60, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
        }
    }

    private fun insertPrediction(visitorId: Long, topic: String, sectionId: String, predictionId: UUID = UUID.randomUUID()) =
        jdbc.update("INSERT INTO study_prediction (prediction_id, visitor_id, topic_path, section_id, study_sha, prediction, submitted_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
            predictionId, visitorId, topic, sectionId, StudyTestBed.HEAD, "심어 둔 예측의 글", bed.clock.instant().atOffset(ZoneOffset.UTC))

    private fun insertContrast(visitorId: Long, topic: String, sectionId: String, verdict: String = "SAME", explanation: String? = null) =
        jdbc.update("INSERT INTO study_contrast (contrast_id, visitor_id, topic_path, section_id, verdict, explanation, submitted_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
            UUID.randomUUID(), visitorId, topic, sectionId, verdict, explanation, bed.clock.instant().atOffset(ZoneOffset.UTC))

    private fun status(responses: List<MockHttpServletResponse>) = responses.map { it.status }

    // ── 표 ───────────────────────────────────────────────

    @Test
    fun `새 표 둘은 방문자 주제 절마다 하나이고 대조의 갈래는 셋뿐이다`() {
        val visitorId = visitorIdOf(bed.knownVisitor())
        val sectionId = StudyFixture.sectionsOf()[ALPHA.order].id
        insertPrediction(visitorId, TOPIC, sectionId)
        assertThrows(DataAccessException::class.java, { insertPrediction(visitorId, TOPIC, sectionId) }, "같은 방문자 · 주제 · 절의 예측 둘을 받았다")
        insertPrediction(visitorId, SECOND_TOPIC, sectionId)           // 다른 주제는 따로
        insertContrast(visitorId, TOPIC, sectionId, "DIFFERENT", "설명")
        assertThrows(DataAccessException::class.java, { insertContrast(visitorId, TOPIC, sectionId) }, "같은 방문자 · 주제 · 절의 대조 둘을 받았다")
        insertContrast(visitorId, SECOND_TOPIC, sectionId, "SAME_DIRECTION", null)
        assertThrows(DataAccessException::class.java, { insertContrast(visitorId, "cs/os/other", sectionId, "WRONG") }, "모르는 갈래를 받았다")
        assertThrows(DataAccessException::class.java, { insertPrediction(9_999_999L, TOPIC, sectionId) }, "없는 방문자의 예측을 받았다")
    }

    @Test
    fun `표 만들기는 여러 번 해도 되고 기존 기록을 건드리지 않는다`() {
        val visitorId = visitorIdOf(bed.knownVisitor())
        insertPrediction(visitorId, TOPIC, StudyFixture.sectionsOf()[ALPHA.order].id)
        ProgressStore(jdbc).createSchema()
        assertEquals(1, predictions(visitorId))
    }

    @Test
    fun `방문자를 지우면 예측과 대조도 사라지고 내 기록 지우기의 응답 칸은 그대로다`() {
        val plain = bed.knownVisitor()
        val studying = bed.knownVisitor()
        bed.predictAndContrast(ALPHA.order, studying)
        assertEquals(200, bed.predict(BRAVO.order, studying).status)
        val studyingId = visitorIdOf(studying)
        assertEquals(2, predictions(studyingId))
        assertEquals(1, contrasts(studyingId))

        val deletedPlain = bed.data(bed.perform(MockMvcRequestBuilders.delete("/api/quiz/my-records").cookie(plain)))
        val deletedStudying = bed.data(bed.perform(MockMvcRequestBuilders.delete("/api/quiz/my-records").cookie(studying)))
        assertEquals(deletedPlain, deletedStudying, "내 기록 지우기의 응답이 예측 · 대조로 달라졌다")
        assertEquals(0, predictions(studyingId), "방문자를 지웠는데 예측이 남았다")
        assertEquals(0, contrasts(studyingId), "방문자를 지웠는데 대조가 남았다")

        val other = visitorIdOf(bed.knownVisitor())
        insertPrediction(other, TOPIC, "deadbeef")
        store.deleteVisitor(other)
        assertEquals(0, count("SELECT count(*) FROM study_prediction"), "저장소의 방문자 지우기가 예측을 남겼다")
    }

    // ── 동시 · 겹침 ──────────────────────────────────────

    @Test
    fun `같은 방문자가 같은 절을 동시에 예측하면 기록은 하나이고 모든 응답이 200 이며 하나만 already 가 아니다`() {
        val cookie = bed.knownVisitor()
        val responses = concurrently(8) { index -> bed.predict(ALPHA.order, cookie, prediction = "동시에 낸 예측 $index 번째의 글") }
        assertEquals(List(8) { 200 }, status(responses), responses.map { bed.text(it).take(200) }.toString())
        assertEquals(1, predictions(visitorIdOf(cookie)))
        assertEquals(1, responses.count { bed.data(it)["already"] == false }, "처음 저장한 응답이 하나가 아니다")
        val stored = jdbc.queryForObject("SELECT prediction FROM study_prediction WHERE visitor_id = ?", String::class.java, visitorIdOf(cookie))
        responses.forEach { response ->
            @Suppress("UNCHECKED_CAST")
            assertEquals(stored, (bed.sectionAt(bed.data(response), ALPHA.order)["prediction"] as Map<String, Any?>)["text"], "응답의 예측이 저장된 것이 아니다")
        }
    }

    @Test
    fun `같은 예측 번호를 동시에 여러 번 보내도 기록은 하나이고 모든 응답이 200 이다`() {
        val cookie = bed.knownVisitor()
        val id = UUID.randomUUID()
        val responses = concurrently(8) { bed.predict(ALPHA.order, cookie, predictionId = id) }
        assertEquals(List(8) { 200 }, status(responses), responses.map { bed.text(it).take(200) }.toString())
        assertEquals(1, predictions(visitorIdOf(cookie)))
    }

    @Test
    fun `두 방문자가 같은 예측 번호를 동시에 쓰면 한쪽만 저장되고 다른 쪽은 409 id_taken 이며 남의 글을 받지 않는다`() {
        val first = bed.knownVisitor()
        val second = bed.knownVisitor()
        val id = UUID.randomUUID()
        val responses = concurrently(2) { index ->
            bed.predict(ALPHA.order, if (index == 0) first else second, prediction = "VISITOR-$index-MARK 내 예측의 글", predictionId = id)
        }
        assertEquals(listOf(200, 409), status(responses).sorted(), responses.map { bed.text(it).take(200) }.toString())
        val loser = responses.single { it.status == 409 }
        assertEquals("id_taken", bed.errorCode(loser))
        assertFalse(bed.text(loser).contains("-MARK 내 예측의 글"), "id_taken 에 남의 글이 실렸다: ${bed.text(loser)}")
        assertEquals(1, count("SELECT count(*) FROM study_prediction WHERE prediction_id = ?", id))

        val visitors = count("SELECT count(*) FROM study_visitor")
        val anonymous = bed.predict(ALPHA.order, predictionId = id)
        assertEquals(409, anonymous.status, bed.text(anonymous))
        assertEquals("id_taken", bed.errorCode(anonymous))
        assertNull(bed.visitorCookieOf(anonymous))
        assertEquals(visitors, count("SELECT count(*) FROM study_visitor"), "남의 번호로 거절된 새 방문자의 줄이 남았다")
    }

    @Test
    fun `남의 대조 번호는 409 id_taken 이고 기록되지 않는다`() {
        val first = bed.knownVisitor()
        val second = bed.knownVisitor()
        val firstAlpha = bed.idAt(bed.data(bed.predict(ALPHA.order, first)), ALPHA.order)
        val secondAlpha = bed.idAt(bed.data(bed.predict(ALPHA.order, second)), ALPHA.order)
        val id = UUID.randomUUID()
        assertEquals(200, bed.contrast(firstAlpha, first, contrastId = id).status)
        val taken = bed.contrast(secondAlpha, second, verdict = "SAME", explanation = null, contrastId = id)
        assertEquals(409, taken.status, bed.text(taken))
        assertEquals("id_taken", bed.errorCode(taken))
        assertEquals(0, contrasts(visitorIdOf(second)))
    }

    @Test
    fun `같은 방문자가 같은 예측 번호를 다른 주제나 같은 주제의 다른 절에 다시 쓰면 409 id_taken 이고 줄이 늘지 않는다`() {
        val cookie = bed.knownVisitor()
        val visitorId = visitorIdOf(cookie)
        val id = UUID.randomUUID()
        val first = bed.predict(ALPHA.order, cookie, predictionId = id)
        assertEquals(200, first.status, bed.text(first))

        val otherTopic = bed.predict(ALPHA.order, cookie, topic = SECOND_TOPIC, predictionId = id)
        assertEquals(409, otherTopic.status, "다른 주제: ${bed.text(otherTopic)}")
        assertEquals("id_taken", bed.errorCode(otherTopic))
        assertEquals(1, predictions(visitorId), "다른 주제에 줄이 생겼다")

        bed.contrast(bed.idAt(bed.data(first), ALPHA.order), cookie, verdict = "SAME", explanation = null)
        val otherSection = bed.predict(BRAVO.order, cookie, predictionId = id)
        assertEquals(409, otherSection.status, "다른 절: ${bed.text(otherSection)}")
        assertEquals("id_taken", bed.errorCode(otherSection))
        assertEquals(1, predictions(visitorId), "다른 절에 줄이 생겼다")
        assertEquals(StudyFixture.sectionsOf()[ALPHA.order].id,
            jdbc.queryForObject("SELECT section_id FROM study_prediction WHERE prediction_id = ?", String::class.java, id), "처음 줄이 옮겨졌다")
    }

    @Test
    fun `같은 방문자가 같은 대조 번호를 다른 주제나 같은 주제의 다른 절에 다시 쓰면 409 id_taken 이고 줄이 늘지 않는다`() {
        val cookie = bed.knownVisitor()
        val visitorId = visitorIdOf(cookie)
        val id = UUID.randomUUID()
        val alphaId = bed.idAt(bed.data(bed.predict(ALPHA.order, cookie)), ALPHA.order)
        assertEquals(200, bed.contrast(alphaId, cookie, verdict = "SAME", explanation = null, contrastId = id).status)

        val secondAlpha = bed.idAt(bed.data(bed.predict(ALPHA.order, cookie, topic = SECOND_TOPIC)), ALPHA.order)
        val otherTopic = bed.contrast(secondAlpha, cookie, verdict = "SAME", explanation = null, topic = SECOND_TOPIC, contrastId = id)
        assertEquals(409, otherTopic.status, "다른 주제: ${bed.text(otherTopic)}")
        assertEquals("id_taken", bed.errorCode(otherTopic))
        assertEquals(1, contrasts(visitorId), "다른 주제에 줄이 생겼다")

        val bravoId = bed.idAt(bed.data(bed.predict(BRAVO.order, cookie)), BRAVO.order)
        val otherSection = bed.contrast(bravoId, cookie, verdict = "SAME", explanation = null, contrastId = id)
        assertEquals(409, otherSection.status, "다른 절: ${bed.text(otherSection)}")
        assertEquals("id_taken", bed.errorCode(otherSection))
        assertEquals(1, contrasts(visitorId), "다른 절에 줄이 생겼다")
    }

    @Test
    fun `하루 예측 상한의 남은 한 자리는 두 주제에서 동시에 와도 한 번만 쓰인다`() {
        val cookie = bed.knownVisitor()
        val visitorId = visitorIdOf(cookie)
        (1..299).forEach { insertPrediction(visitorId, "cs/os/seeded", "seed$it") }
        val responses = concurrently(2) { index -> bed.predict(ALPHA.order, cookie, topic = if (index == 0) TOPIC else SECOND_TOPIC) }
        assertEquals(listOf(200, 429), status(responses).sorted(), responses.map { bed.text(it).take(200) }.toString())
        assertEquals("daily_limit", bed.errorCode(responses.single { it.status == 429 }))
        assertEquals(300, predictions(visitorId))
        // 한국 날짜가 바뀌면 다시 받는다(DB 세션의 시간대가 아니다)
        bed.clock.advance(Duration.ofDays(1))
        val other = if (responses[0].status == 429) TOPIC else SECOND_TOPIC
        assertEquals(200, bed.predict(ALPHA.order, cookie, topic = other).status)
    }

    @Test
    fun `하루 대조 상한의 남은 한 자리는 두 주제에서 동시에 와도 한 번만 쓰인다`() {
        val cookie = bed.knownVisitor()
        val visitorId = visitorIdOf(cookie)
        val ids = listOf(TOPIC, SECOND_TOPIC).map { topic -> bed.idAt(bed.data(bed.predict(ALPHA.order, cookie, topic = topic)), ALPHA.order) }
        (1..299).forEach { insertContrast(visitorId, "cs/os/seeded", "seed$it") }
        val responses = concurrently(2) { index ->
            bed.contrast(ids[index], cookie, verdict = "SAME", explanation = null, topic = if (index == 0) TOPIC else SECOND_TOPIC)
        }
        assertEquals(listOf(200, 429), status(responses).sorted(), responses.map { bed.text(it).take(200) }.toString())
        assertEquals(300, contrasts(visitorId))
    }

    @Test
    fun `다른 방문자의 상태와 기록이 섞이지 않는다`() {
        val first = bed.knownVisitor()
        val second = bed.knownVisitor()
        bed.predictAndContrast(ALPHA.order, first)
        assertEquals(StudyFixture.PREDICT, bed.sectionAt(bed.data(bed.topic(TOPIC, second)), ALPHA.order)["state"], "남의 예측이 내 상태에 섞였다")
        assertEquals(200, bed.predict(ALPHA.order, second).status)
        assertEquals(StudyFixture.CONTRASTED, bed.sectionAt(bed.data(bed.topic(TOPIC, first)), ALPHA.order)["state"])
        assertEquals(1, predictions(visitorIdOf(second)))
        assertEquals(0, contrasts(visitorIdOf(second)))
        assertEquals(1, contrasts(visitorIdOf(first)))
    }

    @Test
    fun `실제 저장소에서도 절을 차례로 끝내면 상태가 계약대로 바뀌고 줄에 그 절과 그때의 판이 남는다`() {
        val response = bed.predict(ALPHA.order)
        assertEquals(200, response.status, bed.text(response))
        val cookie = bed.visitorCookieOf(response)!!
        val alphaId = bed.idAt(bed.data(response), ALPHA.order)
        bed.contrast(alphaId, cookie, verdict = "DIFFERENT", explanation = StudyFixture.EXPLANATION)
        bed.predictAndContrast(BRAVO.order, cookie)
        bed.predictAndContrast(CHARLIE.order, cookie)
        val data = bed.data(bed.topic(TOPIC, cookie))
        assertTrue(bed.states(data).all { it == StudyFixture.OPEN || it == StudyFixture.CONTRASTED }, "다 끝냈는데 닫힌 절이 있다: ${bed.states(data)}")

        val visitorId = visitorIdOf(cookie)
        val sections = StudyFixture.sectionsOf()
        val rows = jdbc.queryForList("SELECT topic_path, section_id, study_sha, prediction FROM study_prediction WHERE visitor_id = ? ORDER BY submitted_at", visitorId)
        assertEquals(listOf(ALPHA, BRAVO, CHARLIE).map { sections[it.order].id }, rows.map { it["section_id"] })
        rows.forEach { row ->
            assertEquals(TOPIC, row["topic_path"])
            assertEquals(StudyTestBed.HEAD, row["study_sha"], "그때 읽은 판이 남지 않았다")
        }
        assertEquals(StudyFixture.PREDICTION, rows.first()["prediction"])
        val explanation = jdbc.queryForObject("SELECT explanation FROM study_contrast WHERE visitor_id = ? AND section_id = ?", String::class.java, visitorId, alphaId)
        assertEquals(StudyFixture.EXPLANATION, explanation)
    }

    // ── 끝냄 · 복습 · 퀴즈 ───────────────────────────────

    @Test
    fun `예측과 대조가 있어도 퀴즈의 질문 복습 지워질 수의 응답이 같다`() {
        val split = QuizSplitter.split(StudyFixture.QUESTIONS, StudyFixture.ANSWERS) as QuizSplitResult.Split
        val plain = bed.knownVisitor()
        val studying = bed.knownVisitor()
        listOf(plain, studying).forEach { cookie ->
            mapOf(1 to "WRONG", 2 to "CORRECT").forEach { (number, grade) ->
                val attemptId = UUID.randomUUID().toString()
                val body = mapOf("attempt_id" to attemptId, "topic" to TOPIC, "question_number" to number, "answer" to "내 답 $number",
                    "content_sha" to StudyTestBed.HEAD, "question_hash" to split.questions.single { it.number == number }.hash)
                assertEquals(true, bed.data(bed.post("/api/quiz/answers", body, cookie))["saved"])
                assertEquals(200, bed.post("/api/quiz/grades", mapOf("attempt_id" to attemptId, "grade" to grade), cookie).status)
            }
        }
        bed.predictAndContrast(ALPHA.order, studying)
        bed.predictAndContrast(BRAVO.order, studying)
        bed.clock.advance(Duration.ofDays(1))
        listOf("/api/quiz/review", "/api/quiz/my-records").forEach { path ->
            val plainData = bed.data(bed.perform(MockMvcRequestBuilders.get(path).cookie(plain)))
            val studyingData = bed.data(bed.perform(MockMvcRequestBuilders.get(path).cookie(studying)))
            assertEquals(plainData, studyingData, "$path 의 응답이 예측 · 대조로 달라졌다")
        }
        val questions = { cookie: Cookie -> bed.data(bed.perform(MockMvcRequestBuilders.get("/api/quiz/questions").param("topic", TOPIC).cookie(cookie))) }
        assertEquals(questions(plain), questions(studying), "질문 목록의 상태가 예측 · 대조로 달라졌다")
    }
}
