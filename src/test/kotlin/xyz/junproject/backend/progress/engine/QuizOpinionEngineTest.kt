package xyz.junproject.backend.progress.engine

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.context.WebApplicationContext
import xyz.junproject.backend.BackendApplication
import xyz.junproject.backend.chat.usecase.ChatStreamPort
import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.progress.infra.ProgressStore
import xyz.junproject.backend.progress.usecase.AnswerSubmission
import xyz.junproject.backend.quiz.FakeNoteSource
import xyz.junproject.backend.quiz.QuizContent
import xyz.junproject.backend.quiz.opinion.ScriptedChatStream
import xyz.junproject.backend.quiz.opinion.SseReading
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * 실제 PostgreSQL — 채점 의견의 표 `quiz_opinion`(⑩ S4 조각 3 · T5a-1 의 3): 열 · PK(attempt_id) · `quiz_attempt` 로의 ON DELETE CASCADE ·
 * 방문자를 지우거나(내 기록 지우기) 1년 삭제로 방문자가 지워지면 그 의견도 함께 사라진다 · 같은 시도에 두 번 들어가도 처음 것이 남는다.
 * 표는 공부 기록의 저장소가 만든다(`ProgressStore.createSchema` — 덧붙이기만). 의견 줄은 SQL 로 넣는다(구현의 저장 함수 이름에 기대지 않는다).
 * 마지막 테스트는 실제 앱(+ 실제 Redis)에서 의견의 저장이 먼저 있던 줄을 고치지 않음을 본다.
 */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class QuizOpinionEngineTest {
    private val schema = "quiz_opinion_engine"
    private val administration = EngineSupport.administration()
    private val administrationJdbc = JdbcTemplate(administration)
    private val pool = EngineSupport.schemaPool(schema)
    private val jdbc = JdbcTemplate(pool)
    private val store = ProgressStore(jdbc)
    private val now = Instant.parse("2026-12-06T03:00:00Z")
    private val today = LocalDate.of(2026, 12, 6)

    @BeforeEach
    fun reset() {
        EngineSupport.recreateSchema(administrationJdbc, schema)
        store.createSchema()
    }

    @AfterAll
    fun close() {
        administrationJdbc.execute("DROP SCHEMA IF EXISTS $schema CASCADE")
        pool.close()
        administration.close()
    }

    private fun attemptOf(visitorId: Long, answer: String = "답"): UUID {
        val attemptId = UUID.randomUUID()
        store.recordAttempt(visitorId, AnswerSubmission(attemptId, "cs/os/process", 1, answer, "a".repeat(40), "b".repeat(64)), now)!!
        return attemptId
    }

    private fun insertOpinion(attemptId: UUID, text: String, grade: String? = "PARTIAL", source: String = "local"): Int {
        val tableExists = jdbc.queryForObject("SELECT to_regclass('quiz_opinion') IS NOT NULL", Boolean::class.java)
        assertEquals(true, tableExists, "표 quiz_opinion 이 없다")
        return jdbc.update("INSERT INTO quiz_opinion (attempt_id, opinion, suggested_grade, source, created_at) VALUES (?, ?, ?, ?, ?)",
            attemptId, text, grade, source, Timestamp.from(now))
    }

    private fun opinionCount(attemptId: UUID) = jdbc.queryForObject("SELECT count(*) FROM quiz_opinion WHERE attempt_id = ?", Int::class.java, attemptId)!!

    @Test
    fun `quiz_opinion 표는 정해진 열과 시도 번호의 PK 와 quiz_attempt 로의 CASCADE 를 갖는다`() {
        val columns = jdbc.queryForList(
            "SELECT column_name, data_type, is_nullable FROM information_schema.columns WHERE table_schema = ? AND table_name = 'quiz_opinion'", schema)
            .associate { it["column_name"] as String to (it["data_type"] as String to it["is_nullable"] as String) }
        assertEquals(mapOf(
            "attempt_id" to ("uuid" to "NO"),
            "opinion" to ("text" to "NO"),
            "suggested_grade" to ("text" to "YES"),
            "source" to ("text" to "NO"),
            "created_at" to ("timestamp with time zone" to "NO"),
        ), columns)

        val primaryKey = jdbc.queryForList("""
            SELECT kcu.column_name FROM information_schema.table_constraints tc
            JOIN information_schema.key_column_usage kcu ON kcu.constraint_name = tc.constraint_name AND kcu.table_schema = tc.table_schema
            WHERE tc.table_schema = ? AND tc.table_name = 'quiz_opinion' AND tc.constraint_type = 'PRIMARY KEY'
        """.trimIndent(), String::class.java, schema)
        assertEquals(listOf("attempt_id"), primaryKey)

        val foreignKeys = jdbc.queryForList("""
            SELECT c.confdeltype::text AS on_delete, t.relname AS referenced
            FROM pg_constraint c JOIN pg_class s ON s.oid = c.conrelid JOIN pg_namespace n ON n.oid = s.relnamespace JOIN pg_class t ON t.oid = c.confrelid
            WHERE n.nspname = ? AND s.relname = 'quiz_opinion' AND c.contype = 'f'
        """.trimIndent(), schema)
        assertEquals(listOf(mapOf("on_delete" to "c", "referenced" to "quiz_attempt")), foreignKeys, "quiz_attempt 로의 ON DELETE CASCADE 가 아니다")
    }

    @Test
    fun `표를 다시 만들어도 의견은 그대로다`() {
        val visitor = store.createVisitor("h1", today, now)
        val attemptId = attemptOf(visitor.id)
        insertOpinion(attemptId, "남아야 하는 의견")
        store.createSchema()
        assertEquals(1, opinionCount(attemptId))
    }

    @Test
    fun `방문자를 지우면 그 시도의 의견도 함께 사라지고 남의 의견은 남는다`() {
        val visitor = store.createVisitor("h1", today, now)
        val other = store.createVisitor("h2", today, now)
        val mine = attemptOf(visitor.id)
        val others = attemptOf(other.id)
        insertOpinion(mine, "내 시도의 의견")
        insertOpinion(others, "남의 시도의 의견")

        store.deleteVisitor(visitor.id)
        assertEquals(0, opinionCount(mine))
        assertEquals(1, opinionCount(others))
    }

    @Test
    fun `1년 삭제로 방문자가 지워지면 그 의견도 사라진다`() {
        val old = store.createVisitor("h-old", today.minusYears(1).minusDays(1), now)
        val recent = store.createVisitor("h-recent", today, now)
        val oldAttempt = attemptOf(old.id)
        val recentAttempt = attemptOf(recent.id)
        insertOpinion(oldAttempt, "오래된 방문자의 의견")
        insertOpinion(recentAttempt, "최근 방문자의 의견")

        assertEquals(1, store.deleteVisitorsLastVisitedBefore(today.minusYears(1), 100))
        assertEquals(0, opinionCount(oldAttempt))
        assertEquals(1, opinionCount(recentAttempt))
    }

    @Test
    fun `시도 하나에 의견은 한 줄뿐이다`() {
        val visitor = store.createVisitor("h1", today, now)
        val attemptId = attemptOf(visitor.id)
        insertOpinion(attemptId, "처음 의견")
        assertThrows(org.springframework.dao.DataIntegrityViolationException::class.java) { insertOpinion(attemptId, "두 번째 의견") }
        assertEquals("처음 의견", jdbc.queryForObject("SELECT opinion FROM quiz_opinion WHERE attempt_id = ?", String::class.java, attemptId))
    }

    // ── 실제 앱에서 ──────────────────────────────────────

    /** 실제 앱에 갈아 끼우는 것 — 글 저장소와 로컬 모델만(공부 기록 · Redis 는 실제). 스캔에 잡히지 않게 @Configuration 을 달지 않고 소스로 넘긴다 */
    class AppFakes {
        @Bean @Primary fun engineOpinionNotes(): NoteSourcePort = notes
        @Bean @Primary fun engineOpinionChatStream(): ChatStreamPort = chatStream

        companion object {
            val notes = FakeNoteSource().also(QuizContent::install)
            val chatStream = ScriptedChatStream()
        }
    }

    @Test
    fun `만들어지는 중에 같은 시도의 의견이 먼저 들어가 있어도 처음 것이 남고 고치지 않는다`() {
        val redisUrl = requireNotNull(System.getenv("BACKEND_TEST_REDIS_URL")?.takeIf { it.isNotBlank() }) { "BACKEND_TEST_REDIS_URL 이 없다 — scripts/engine-test.sh 로 돌린다" }
        // application.yml 의 spring.data.redis.url(${LOG_REDIS_URL:…})이 builder 의 properties 를 가린다 — LOG_REDIS_URL 을 시스템 속성으로 주고 뜬 뒤 되돌린다
        val previousRedisUrl = System.getProperty("LOG_REDIS_URL")
        System.setProperty("LOG_REDIS_URL", redisUrl)
        val context = try {
            SpringApplicationBuilder(BackendApplication::class.java, AppFakes::class.java).properties(
                "server.port=0",
                "study.db.url=${EngineSupport.databaseUrl}?currentSchema=$schema",
                "study.db.user=${EngineSupport.databaseUser}",
                "study.db.password=${EngineSupport.databasePassword}",
                "spring.data.redis.url=$redisUrl",
                "management.health.redis.enabled=false",
            ).run()
        } finally {
            if (previousRedisUrl == null) System.clearProperty("LOG_REDIS_URL") else System.setProperty("LOG_REDIS_URL", previousRedisUrl)
        }
        try {
            val mockMvc = MockMvcBuilders.webAppContextSetup(context as WebApplicationContext).build()
            val token = "E".repeat(43)
            val visitor = store.createVisitor(VisitorToken.hash(token), today, now)
            val attemptId = UUID.randomUUID()
            store.recordAttempt(visitor.id, AnswerSubmission(attemptId, QuizContent.TOPIC, 1, "ENGINE-ANSWER-MARK 내 답", QuizContent.HEAD,
                QuizContent.hashOf(QuizContent.TOPIC, 1)), now)!!
            val chatStream = AppFakes.chatStream
            chatStream.reset()
            chatStream.behave = ScriptedChatStream.answering("SECOND-OPINION-MARK 나중 의견\n[권하는 채점: 틀림]")
            chatStream.hold()

            val cookie = Cookie("study_visitor", token)
            val running = SseReading.start(mockMvc, SseReading.opinionRequest(attemptId, cookie))
            assertTrue(chatStream.entered.await(10, TimeUnit.SECONDS), "모델을 부르지 않았다: ${running.response.status} ${running.response.contentAsString}")
            insertOpinion(attemptId, "FIRST-OPINION-MARK 먼저 들어간 의견", grade = "CORRECT")
            chatStream.release()
            SseReading.await(running)

            assertEquals(1, opinionCount(attemptId))
            assertEquals("FIRST-OPINION-MARK 먼저 들어간 의견",
                jdbc.queryForObject("SELECT opinion FROM quiz_opinion WHERE attempt_id = ?", String::class.java, attemptId), "먼저 있던 의견을 고쳤다")
            assertEquals("CORRECT", jdbc.queryForObject("SELECT suggested_grade FROM quiz_opinion WHERE attempt_id = ?", String::class.java, attemptId))

            // 저장된 의견이 있으면 모델을 부르지 않고 그 글을 낸다(실제 DB)
            val again = SseReading.send(mockMvc, SseReading.opinionRequest(attemptId, cookie))
            assertEquals("FIRST-OPINION-MARK 먼저 들어간 의견", again.tokens, again.body)
            assertEquals(1, chatStream.calls.get())
        } finally {
            AppFakes.chatStream.release()
            context.close()
        }
    }
}
