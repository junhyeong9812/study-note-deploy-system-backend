package xyz.junproject.backend.learning.roadmap

import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.AfterAll
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.data.redis.RedisConnectionFailureException
import org.springframework.data.redis.core.Cursor
import org.springframework.data.redis.core.ScanOptions
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.learning.report.ReportWorld
import xyz.junproject.backend.progress.usecase.ProgressRecords
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.quiz.opinion.InMemoryRedis
import xyz.junproject.backend.shared.infra.RequestLog
import xyz.junproject.backend.study.RetrieveFixture
import java.time.Clock

/** 로드맵 에이전트의 규칙([RoadmapRulesContract])을 메모리의 기록 · Redis 에 — 앱의 조립은 그대로이고 실행 자리만 가짜 */
@SpringBootTest(properties = [
    "study.db.url=jdbc:postgresql://127.0.0.1:1/study", "study.db.user=study", "study.db.password=unused", "management.health.redis.enabled=false",
    "CLAUDE_VISITOR_DAILY_TOTAL=20", "CLAUDE_VISITOR_DAILY_PER_ADDRESS=5",
])
@Import(RoadmapRulesTest.Fakes::class)
@DirtiesContext
class RoadmapRulesTest : RoadmapRulesContract() {
    companion object {
        private val helper = ReportWorld()
        val roadmapBed = RoadmapBed(helper, helper.fake)
        /** "내 기록 지우기"는 SCAN 으로 키를 찾는다 — [InMemoryRedis] 에 없는 명령이라 여기서 더한다 */
        val memory = InMemoryRedis().also { memory ->
            every { memory.redis.scan(any()) } answers {
                val found = memory.redis.keys(firstArg<ScanOptions>().pattern!!).toList().iterator()
                mockk<Cursor<String>>(relaxed = true).also { cursor ->
                    every { cursor.hasNext() } answers { found.hasNext() }
                    every { cursor.next() } answers { found.next() }
                }
            }
        }

        @JvmStatic @DynamicPropertySource
        fun runner(registry: DynamicPropertyRegistry) {
            registry.add("CLAUDE_RUNNER_URL") { roadmapBed.runner.url }
            registry.add("CLAUDE_RUNNER_SECRET") { StubRunner.SECRET }
        }

        @JvmStatic @AfterAll
        fun close() = roadmapBed.close()
    }

    @TestConfiguration(proxyBeanMethods = false)
    class Fakes {
        @Bean @Primary fun rulesNotes(): NoteSourcePort = roadmapBed.helper.notes
        @Bean @Primary fun rulesTree(): TreeService = roadmapBed.tree
        @Bean @Primary fun rulesRequestLog(): RequestLog = roadmapBed.helper.logs.requestLog
        @Bean @Primary fun rulesClock(): Clock = roadmapBed.helper.clock
        @Bean @Primary fun rulesRecords(): ProgressRecords = roadmapBed.probe.records
        @Bean @Primary fun rulesProgress(): StudyProgressService = roadmapBed.progress
        @Bean @Primary fun rulesRedis(): StringRedisTemplate = memory.redis
    }

    override val bed get() = roadmapBed
    override val redis: StringRedisTemplate get() = memory.redis

    override fun clearStores() {
        roadmapBed.helper.reset()
        memory.clear()
    }

    override fun breakRedis() {
        every { memory.redis.opsForValue() } throws RedisConnectionFailureException("redis down (fake)")
        every { memory.redis.opsForList() } throws RedisConnectionFailureException("redis down (fake)")
    }

    override fun restoreRedis() {
        every { memory.redis.opsForValue() } returns memory.valueOperations
        every { memory.redis.opsForList() } returns memory.listOperations
    }

    override fun learningRows(): Map<String, List<String>> {
        val fake = roadmapBed.helper.fake
        return mapOf(
            "study_visitor" to fake.visitorsByHash.map { (hash, visitor) -> "$hash ${visitor.id}" },
            "quiz_attempt" to fake.attempts.values.map { it.toString() },
            "reading_mark" to fake.readingMarks.map { it.toString() },
            "study_records" to fake.visitorsByHash.values.map { "${it.id} ${fake.studyRecordsOf(it.id, RetrieveFixture.TOPIC)}" },
            "topic_report" to fake.visitorsByHash.values.flatMap { visitor -> fake.topicReportsOf(visitor.id, 50, 0).map { "${visitor.id} $it" } },
        )
    }
}
