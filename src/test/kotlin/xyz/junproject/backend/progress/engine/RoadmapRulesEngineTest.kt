package xyz.junproject.backend.progress.engine

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.data.redis.connection.RedisStandaloneConfiguration
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.learning.report.ReportWorld
import xyz.junproject.backend.learning.roadmap.RoadmapBed
import xyz.junproject.backend.learning.roadmap.RoadmapRulesContract
import xyz.junproject.backend.learning.roadmap.StubRunner
import xyz.junproject.backend.progress.infra.ProgressStore
import xyz.junproject.backend.progress.usecase.ProgressRecords
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.shared.infra.RequestLog
import java.net.URI
import java.time.Clock
import java.time.Duration

/**
 * 로드맵 에이전트의 규칙([RoadmapRulesContract])을 실제 PostgreSQL · Redis 에 — I1 은 스키마의 모든 표의 줄을, I8 · I11 은 실제 키와 만료를 본다.
 * 그 Redis 는 이 실행에서만 쓰는 컨테이너다 — 이 시험이 쓰는 키만 지운다.
 */
@Tag("engine")
@SpringBootTest(properties = [
    "study.db.url=jdbc:postgresql://127.0.0.1:1/study", "study.db.user=study", "study.db.password=unused", "management.health.redis.enabled=false",
    "CLAUDE_VISITOR_DAILY_TOTAL=20", "CLAUDE_VISITOR_DAILY_PER_ADDRESS=5",
])
@Import(RoadmapRulesEngineTest.Wiring::class)
@DirtiesContext
class RoadmapRulesEngineTest : RoadmapRulesContract() {
    /** 엔진 시험을 돌 때만 접속을 만든다 */
    class EngineWorld {
        val administration = EngineSupport.administration()
        val administrationJdbc = JdbcTemplate(administration)
        val pool = HikariDataSource(HikariConfig().apply {
            jdbcUrl = "${EngineSupport.databaseUrl}?currentSchema=$SCHEMA"
            username = EngineSupport.databaseUser; password = EngineSupport.databasePassword
            maximumPoolSize = 8
        })
        val jdbc = JdbcTemplate(pool)
        val store = ProgressStore(jdbc)
        val bed = RoadmapBed(ReportWorld(), store)
        private val url = URI.create(requireNotNull(System.getenv("BACKEND_TEST_REDIS_URL")?.takeIf { it.isNotBlank() }) { "BACKEND_TEST_REDIS_URL 이 없다 — scripts/engine-test.sh 로 돌린다" })
        val working = factory(url.host, if (url.port > 0) url.port else 6379)
        /** 아무도 듣지 않는 자리 */
        val unreachable = factory("127.0.0.1", 1)
        val redis = StringRedisTemplate(working)

        private fun factory(host: String, port: Int) = LettuceConnectionFactory(RedisStandaloneConfiguration(host, port),
            LettuceClientConfiguration.builder().commandTimeout(Duration.ofSeconds(1)).build()).also { it.afterPropertiesSet(); it.start() }
    }

    companion object {
        const val SCHEMA = "roadmap_rules_engine"
        const val FIRST_VISITOR_ID = 987_654_321_000L
        val engine: EngineWorld by lazy { EngineWorld() }

        @JvmStatic @DynamicPropertySource
        fun runner(registry: DynamicPropertyRegistry) {
            registry.add("CLAUDE_RUNNER_URL") { engine.bed.runner.url }
            registry.add("CLAUDE_RUNNER_SECRET") { StubRunner.SECRET }
        }

        @JvmStatic @AfterAll
        fun close() {
            engine.administrationJdbc.execute("DROP SCHEMA IF EXISTS $SCHEMA CASCADE")
            engine.pool.close(); engine.administration.close()
            engine.working.destroy(); engine.unreachable.destroy()
            engine.bed.close()
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    class Wiring {
        @Bean @Primary fun rulesNotes(): NoteSourcePort = engine.bed.helper.notes
        @Bean @Primary fun rulesTree(): TreeService = engine.bed.tree
        @Bean @Primary fun rulesRequestLog(): RequestLog = engine.bed.helper.logs.requestLog
        @Bean @Primary fun rulesClock(): Clock = engine.bed.helper.clock
        @Bean @Primary fun rulesRecords(): ProgressRecords = engine.bed.probe.records
        @Bean @Primary fun rulesProgress(): StudyProgressService = engine.bed.progress
        @Bean @Primary fun rulesRedis(): StringRedisTemplate = engine.redis
    }

    override val bed get() = engine.bed
    override val redis: StringRedisTemplate get() = engine.redis

    override fun clearStores() {
        EngineSupport.recreateSchema(engine.administrationJdbc, SCHEMA)
        engine.store.createSchema()
        // 프롬프트 · 로그에서 찾을 수 있게 방문자 번호를 큰 수로 시작한다
        engine.jdbc.execute("ALTER TABLE study_visitor ALTER COLUMN id RESTART WITH $FIRST_VISITOR_ID")
        listOf("chat:*", "study-roadmap:*", "study-grading:*", "claude-visitor:*").forEach { pattern ->
            redis.keys(pattern)?.takeIf { it.isNotEmpty() }?.let { redis.delete(it) }
        }
    }

    override fun breakRedis() { engine.redis.setConnectionFactory(engine.unreachable) }
    override fun restoreRedis() { engine.redis.setConnectionFactory(engine.working) }

    private fun tables(): List<String> =
        engine.jdbc.queryForList("SELECT table_name FROM information_schema.tables WHERE table_schema = ? ORDER BY table_name", String::class.java, SCHEMA).filterNotNull()

    /** 스키마의 모든 표 — 새 표가 생기면 저절로 든다 */
    override fun learningRows(): Map<String, List<String>> = tables().associateWith { table ->
        engine.jdbc.queryForList("SELECT (to_jsonb(row_of) - 'last_visit_on')::text AS line FROM $table row_of ORDER BY line", String::class.java).filterNotNull()
    }

    @Test
    fun `I1 의 견줌은 시도 · 채점 · 의견 · 읽음 · 단계 학습의 표에 줄이 있는 채로 한다`() {
        richLearner()
        val rows = learningRows()
        listOf("quiz_attempt", "quiz_grade", "quiz_opinion", "reading_mark", "study_prediction", "study_contrast", "study_hint", "study_attempt", "study_element_check", "study_connection")
            .forEach { assertTrue(rows.getValue(it).isNotEmpty(), "$it 가 비어 있다 — I1 의 견줌이 빈 것끼리다") }
    }

    @Test
    fun `I5 I10 방문자 번호는 프롬프트와 응답과 로그에 없다`() {
        val learner = learner()
        assertTrue(learner.id >= FIRST_VISITOR_ID, "준비: 번호 ${learner.id}")
        val mark = bed.helper.logMark()
        val asked = ask(learner)
        assertEquals(200, asked.status)
        val texts = mapOf("프롬프트" to bed.runner.roadmap().single().prompt, "응답" to client.text(asked) + client.text(messages(learner)),
            "로드맵의 로그" to bed.helper.linesSince(mark).filter { it.contains("roadmap") }.joinToString("\n"))
        texts.forEach { (what, text) -> assertFalse(text.contains(learner.id.toString()), "$what 에 방문자 번호가 있다: $text") }
    }
}
