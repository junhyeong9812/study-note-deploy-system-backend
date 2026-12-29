package xyz.junproject.backend.account.engine

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.Assertions.assertEquals
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import tools.jackson.databind.json.JsonMapper
import xyz.junproject.backend.account.SignupApplication
import xyz.junproject.backend.account.VISITOR_COOKIE
import xyz.junproject.backend.content.domain.DocumentSections
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.progress.domain.ReviewSchedule
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.quiz.QuizContent
import xyz.junproject.backend.study.RetrieveFixture
import xyz.junproject.backend.study.ReviewFixture
import xyz.junproject.backend.study.StudyFixture
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** 한 사람이 쓴 글의 총량(계약 3절 1 · 2)의 시험대 — 실제 앱 · 실제 PostgreSQL. 50MB 는 DB 가 `repeat` 로 만들어 바로 심는다. 구현을 보지 않고 계약에서 썼다 */
class RecordSizeContractBed(schema: String) : AutoCloseable {
    companion object {
        const val LIMIT = 52_428_800L
        /** 심는 글을 두는 주제 — 다른 요청이 본문을 읽지 않는 곳 */
        const val BALLAST_TOPIC = "cs/os/98-ballast"
        private const val BIG = 52_000_000L
        const val TOPIC = RetrieveFixture.TOPIC
        /** 질문이 없는 주제 — 읽음 표시를 직접 하는 것은 이런 주제뿐이다 */
        const val READING_TOPIC = "cs/os/97-reading"
        /** 총량에 드는 글의 칸 */
        val TEXTS = listOf("quiz_attempt" to "answer", "study_prediction" to "prediction", "study_contrast" to "explanation", "study_hint" to "draft", "study_connection" to "text")
        private val json: JsonMapper = JsonMapper.builder().build()
        fun sectionId(order: Int): String = DocumentSections.of(StudyFixture.SUMMARY)[order].id
    }

    val database = SignupDatabase(schema)
    val jdbc get() = database.jdbc

    init { database.recreate() }

    val application: SignupApplication = database.application(SignupApplication.LOGIN).also { started ->
        QuizContent.install(started.notes)
        (RetrieveFixture.allFiles() + ReviewFixture.files() + ("$READING_TOPIC/2-summary.md" to StudyFixture.SUMMARY)).forEach { (path, text) ->
            started.notes.history[QuizContent.HEAD to path] = text; started.notes.current[path] = text
        }
        started.context.getBean(TreeService::class.java).rebuild("record-size", QuizContent.HEAD)
    }

    fun clear() {
        database.clear()
        database.redis.keys("*").orEmpty().filter { it != "logs" }.takeIf { it.isNotEmpty() }?.let { database.redis.delete(it) }
    }

    override fun close() = database.close()

    // ── 사람 ─────────────────────────────────────────────

    inner class Person(val cookie: Cookie, val visitorId: Long) {
        /** 그 사람이 쓴 글의 UTF-8 바이트 합 */
        fun total(): Long = TEXTS.sumOf { (table, column) ->
            jdbc.queryForObject("SELECT COALESCE(sum(octet_length($column)), 0) FROM $table WHERE visitor_id = ?", Long::class.java, visitorId)!!
        }

        /** 심는 줄로 총량을 꼭 [target] 으로 맞춘다 — 큰 줄은 한 번만 만들고 작은 줄로 맞춘다 */
        fun fillTo(target: Long): Person = apply {
            if (database.count("SELECT count(*) FROM quiz_attempt WHERE visitor_id = ? AND topic_path = ? AND question_number = 1", visitorId, BALLAST_TOPIC) == 0) ballast(1, BIG)
            jdbc.update("DELETE FROM quiz_attempt WHERE visitor_id = ? AND topic_path = ? AND question_number = 2", visitorId, BALLAST_TOPIC)
            val missing = target - total()
            check(missing >= 0) { "준비: 이미 $target 을 넘었다" }
            if (missing > 0) ballast(2, missing)
            assertEquals(target, total(), "준비: 총량")
        }

        private fun ballast(question: Int, bytes: Long) = jdbc.update("INSERT INTO quiz_attempt (attempt_id, visitor_id, topic_path, question_number, answer, content_sha, question_hash, submitted_at) " +
            "VALUES (?, ?, ?, ?, repeat('a', ?), 'sha', 'hash', ?)", UUID.randomUUID(), visitorId, BALLAST_TOPIC, question, bytes.toInt(), Timestamp.from(Instant.now().minus(Duration.ofDays(3))))

        fun removeBallast() = check(jdbc.update("DELETE FROM quiz_attempt WHERE visitor_id = ? AND topic_path = ?", visitorId, BALLAST_TOPIC) > 0)

        /** [column] 한 칸에 [text](SQL 식)를 심는다 */
        fun plant(table: String, text: String) {
            val id = UUID.randomUUID()
            val now = Timestamp.from(Instant.now().minus(Duration.ofDays(3)))
            when (table) {
                "quiz_attempt" -> jdbc.update("INSERT INTO quiz_attempt (attempt_id, visitor_id, topic_path, question_number, answer, content_sha, question_hash, submitted_at) VALUES (?, ?, ?, 1, $text, 'sha', 'hash', ?)",
                    id, visitorId, BALLAST_TOPIC, now)
                "study_prediction" -> jdbc.update("INSERT INTO study_prediction (prediction_id, visitor_id, topic_path, section_id, study_sha, prediction, submitted_at) VALUES (?, ?, ?, 's', 'sha', $text, ?)",
                    id, visitorId, BALLAST_TOPIC, now)
                "study_contrast" -> jdbc.update("INSERT INTO study_contrast (contrast_id, visitor_id, topic_path, section_id, verdict, explanation, submitted_at) VALUES (?, ?, ?, 's', 'SAME', $text, ?)",
                    id, visitorId, BALLAST_TOPIC, now)
                "study_hint" -> jdbc.update("INSERT INTO study_hint (hint_id, visitor_id, topic_path, question_number, slot, draft, opened_at) VALUES (?, ?, ?, 1, 1, $text, ?)", id, visitorId, BALLAST_TOPIC, now)
                "study_connection" -> jdbc.update("INSERT INTO study_connection (connection_id, visitor_id, topic_path, slot, text, submitted_at) VALUES (?, ?, ?, 1, $text, ?)", id, visitorId, BALLAST_TOPIC, now)
                else -> error(table)
            }
        }

        fun clearPlanted() = TEXTS.forEach { (table, _) -> jdbc.update("DELETE FROM $table WHERE visitor_id = ?", visitorId) }

        /** 내용과 무관하게 견줄 수 있는, 그 사람의 모든 글의 지문 */
        fun fingerprint(): List<String> = TEXTS.flatMap { (table, column) ->
            jdbc.queryForList("SELECT '$table ' || md5(COALESCE($column, '')) FROM $table WHERE visitor_id = ? ORDER BY 1", String::class.java, visitorId).filterNotNull()
        }

        fun post(path: String, body: Map<String, Any?>): MockHttpServletResponse = post(path, body, cookie)
        fun read(path: String, vararg parameters: Pair<String, String>): MockHttpServletResponse = read(path, cookie, *parameters)

        // ── 단계 학습의 한 걸음씩 ────────────────────────

        fun prediction(order: Int, id: UUID = UUID.randomUUID()) = post("/api/study/predictions", mapOf("prediction_id" to "$id", "topic" to TOPIC, "section_id" to sectionId(order), "prediction" to StudyFixture.PREDICTION))
        fun contrast(order: Int, explanation: String?, id: UUID = UUID.randomUUID()) = post("/api/study/contrasts",
            mapOf("contrast_id" to "$id", "topic" to TOPIC, "section_id" to sectionId(order), "verdict" to if (explanation == null) "SAME" else "DIFFERENT", "explanation" to explanation))
        fun hint(question: String, id: UUID = UUID.randomUUID(), draft: String = RetrieveFixture.draft(1)) = post("/api/study/hints", mapOf("hint_id" to "$id", "topic" to TOPIC, "question" to question, "draft" to draft))
        fun answer(question: String, id: UUID = UUID.randomUUID()) = post("/api/study/answers", mapOf("attempt_id" to "$id", "topic" to TOPIC, "question" to question, "answer" to RetrieveFixture.ANSWER_TEXT))
        fun confirm(question: String, attempt: UUID, present: Boolean = true) = post("/api/study/confirmations",
            mapOf("attempt_id" to "$attempt", "elements" to List(RetrieveFixture.ELEMENT_COUNTS.getValue(question.drop(1).toInt())) { present }))
        fun connection(id: UUID = UUID.randomUUID()) = post("/api/study/connections", mapOf("connection_id" to "$id", "topic" to TOPIC, "texts" to listOf("CONNECTION-TEXT 인터럽트가 두 모드를 이어 준다")))

        fun learned(order: Int) = apply { ok(prediction(order)); ok(contrast(order, null)) }
        fun passed(question: String) = apply { val attempt = UUID.randomUUID(); ok(answer(question, attempt)); ok(confirm(question, attempt)) }

        // ── 퀴즈와 복습 ──────────────────────────────────

        fun quiz(id: UUID = UUID.randomUUID(), number: Int = 1, answer: String = "QUIZ-ANSWER 프로그램의 실행"): MockHttpServletResponse = quizAnswer(cookie, id, number, answer)

        /** 어제 맞혀 오늘이 복습일인 질문 */
        fun dueToday(topic: String, number: Int = 1): UUID = UUID.randomUUID().also { attempt ->
            val yesterday = Timestamp.from(Instant.now().minus(Duration.ofDays(1)))
            jdbc.update("INSERT INTO quiz_attempt (attempt_id, visitor_id, topic_path, question_number, answer, content_sha, question_hash, submitted_at) VALUES (?, ?, ?, ?, '어제의 답', ?, ?, ?)",
                attempt, visitorId, topic, number, QuizContent.HEAD, ReviewFixture.hashOf(topic, number), yesterday)
            jdbc.update("INSERT INTO quiz_grade (attempt_id, grade, graded_at) VALUES (?, 'CORRECT', ?)", attempt, yesterday)
        }
        @Suppress("UNCHECKED_CAST")
        fun today(): List<Map<String, Any?>> = SignupApplication.dataOf(read("/api/review/today"), "오늘의 복습")["items"] as List<Map<String, Any?>>
        fun review(item: Map<String, Any?>, id: UUID = UUID.randomUUID()) = post("/api/review/answers", listOf("topic", "question", "question_hash", "variant").associateWith { item[it] } +
            mapOf("attempt_id" to "$id", "answer" to RetrieveFixture.ANSWER_TEXT))
    }

    fun quizAnswer(cookie: Cookie?, id: UUID = UUID.randomUUID(), number: Int = 1, answer: String = "QUIZ-ANSWER 프로그램의 실행"): MockHttpServletResponse = post("/api/quiz/answers",
        mapOf("attempt_id" to "$id", "topic" to QuizContent.TOPIC, "question_number" to number, "answer" to answer, "content_sha" to QuizContent.HEAD,
            "question_hash" to QuizContent.hashOf(QuizContent.TOPIC, number)), cookie)

    fun visitor(): Person {
        val token = VisitorToken.issue()
        return Person(Cookie(VISITOR_COOKIE, token), database.rows.visitor(VisitorToken.hash(token), ReviewSchedule.dateOf(Instant.now())))
    }
    fun member(githubId: Long): Person = Person(database.member(application, githubId), database.visitorIdOf(githubId))
    fun owner(): Person = Person(application.browser().signIn(SignupApplication.OWNER), database.visitorIdOf(SignupApplication.OWNER))

    // ── 부르기 ───────────────────────────────────────────

    fun post(path: String, body: Map<String, Any?>, cookie: Cookie?): MockHttpServletResponse =
        application.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body)).apply { cookie?.let { cookie(it) } })
    fun read(path: String, cookie: Cookie?, vararg parameters: Pair<String, String>): MockHttpServletResponse =
        application.perform(get(path).apply { parameters.forEach { (name, value) -> param(name, value) }; cookie?.let { cookie(it) } })
    fun forget(cookie: Cookie): MockHttpServletResponse = application.perform(delete("/api/quiz/my-records").cookie(cookie))

    fun ok(response: MockHttpServletResponse, what: String = "준비"): Map<String, Any?> = SignupApplication.dataOf(response, what)

    /** 퀴즈의 답이 저장되었다 */
    fun assertQuizSaved(response: MockHttpServletResponse, what: String) {
        val data = ok(response, what)
        assertEquals(listOf(true, null), listOf(data["saved"], data["not_saved_reason"]), what)
    }

    /** 저장하지 못했고, 채점(정답)은 그대로 보인다 */
    fun assertQuizFull(response: MockHttpServletResponse, what: String) {
        val data = ok(response, what)
        assertEquals(listOf(false, "record_full", null), listOf(data["saved"], data["not_saved_reason"], data["attempt"]), what)
        assertEquals("ANSWER-TITLE-1 실행 중인 프로그램", (data["correct_answer"] as Map<*, *>?)?.get("title"), "$what 정답")
        assertEquals(null, response.getHeader("Set-Cookie"), "$what 쿠키")
    }
}
