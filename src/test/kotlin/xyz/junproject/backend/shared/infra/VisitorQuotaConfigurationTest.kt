package xyz.junproject.backend.shared.infra

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.data.redis.core.StringRedisTemplate
import xyz.junproject.backend.chat.usecase.AtomicFakeRedis
import xyz.junproject.backend.chat.usecase.VisitorQuotaFixtures
import xyz.junproject.backend.chat.usecase.VisitorQuotaFixtures.ADDRESS
import xyz.junproject.backend.chat.usecase.VisitorQuotaPort
import xyz.junproject.backend.chat.usecase.VisitorQuotaResult

/**
 * 방문자 한도의 설정(명세 7절) — `CLAUDE_VISITOR_DAILY_TOTAL` · `CLAUDE_VISITOR_DAILY_PER_ADDRESS`(코드의 기본 0 = 끔) ·
 * 해시의 열쇠는 `CLAUDE_RUNNER_SECRET` 에서 가른다(없으면 닫는다). [VisitorQuotaConfiguration] 만 띄우고 Redis 는 원자 증가를 지키는 가짜.
 */
class VisitorQuotaConfigurationTest {
    private val fake = AtomicFakeRedis()
    private val runnerSecret = "runner-secret-for-visitor-quota-configuration"

    private fun runner(vararg properties: String) = ApplicationContextRunner()
        .withUserConfiguration(VisitorQuotaConfiguration::class.java)
        .withBean(StringRedisTemplate::class.java, { fake.redis })
        .withPropertyValues(*properties)

    private fun withQuota(vararg properties: String, check: (VisitorQuotaPort) -> Unit) = runner(*properties).run { context ->
        assertNull(context.startupFailure, context.startupFailure?.toString())
        check(context.getBean(VisitorQuotaPort::class.java))
    }

    @Test
    fun `설정이 없으면 방문자 한도는 꺼져 있고 저장소에 쓰지 않는다`() {
        withQuota("CLAUDE_RUNNER_SECRET=$runnerSecret") { quota ->
            assertNotEquals(VisitorQuotaResult.ALLOWED, quota.tryUse(ADDRESS))
            assertEquals(emptyMap<String, Any>(), fake.counters.toMap())
        }
    }

    @Test
    fun `설정이 0 이면 꺼져 있다`() {
        withQuota("CLAUDE_RUNNER_SECRET=$runnerSecret", "CLAUDE_VISITOR_DAILY_TOTAL=0", "CLAUDE_VISITOR_DAILY_PER_ADDRESS=0") { quota ->
            assertNotEquals(VisitorQuotaResult.ALLOWED, quota.tryUse(ADDRESS))
            assertEquals(emptyMap<String, Any>(), fake.counters.toMap())
        }
    }

    @Test
    fun `설정이 있으면 그 한도대로 센다`() {
        withQuota("CLAUDE_RUNNER_SECRET=$runnerSecret", "CLAUDE_VISITOR_DAILY_TOTAL=7", "CLAUDE_VISITOR_DAILY_PER_ADDRESS=3") { quota ->
            assertEquals(List(3) { VisitorQuotaResult.ALLOWED } + VisitorQuotaResult.PER_ADDRESS_LIMIT, (1..4).map { quota.tryUse(ADDRESS) })
            assertEquals(List(4) { VisitorQuotaResult.ALLOWED } + VisitorQuotaResult.TOTAL_LIMIT,
                (1..5).map { quota.tryUse(VisitorQuotaFixtures.address(10 + it)) })
        }
    }

    @Test
    fun `주소의 해시 열쇠는 CLAUDE_RUNNER_SECRET 에서 가른 것이다`() {
        withQuota("CLAUDE_RUNNER_SECRET=$runnerSecret", "CLAUDE_VISITOR_DAILY_TOTAL=20", "CLAUDE_VISITOR_DAILY_PER_ADDRESS=5") { quota ->
            assertEquals(VisitorQuotaResult.ALLOWED, quota.tryUse(ADDRESS))
            val hashKey = VisitorQuotaFixtures.hmac(runnerSecret.toByteArray(Charsets.UTF_8), "visitor-quota-v1")
            val expectedSuffix = ":address:" + VisitorQuotaFixtures.hmacHex(hashKey, ADDRESS)
            assertTrue(fake.counters.keys.any { it.endsWith(expectedSuffix) }, "${fake.counters.keys}")
        }
    }

    @Test
    fun `CLAUDE_RUNNER_SECRET 이 없으면 설정이 있어도 닫고 저장소에 쓰지 않는다`() {
        listOf(arrayOf<String>(), arrayOf("CLAUDE_RUNNER_SECRET=")).forEach { secret ->
            withQuota(*secret, "CLAUDE_VISITOR_DAILY_TOTAL=20", "CLAUDE_VISITOR_DAILY_PER_ADDRESS=5") { quota ->
                assertEquals(VisitorQuotaResult.COUNTER_UNAVAILABLE, quota.tryUse(ADDRESS))
                assertEquals(emptyMap<String, Any>(), fake.counters.toMap())
            }
        }
    }
}
