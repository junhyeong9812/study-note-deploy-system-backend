package xyz.junproject.backend.account.engine

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.data.redis.connection.RedisStandaloneConfiguration
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
import org.springframework.data.redis.core.StringRedisTemplate
import xyz.junproject.backend.account.infra.LoginStateConsumption
import xyz.junproject.backend.account.usecase.LoginGate
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.shared.infra.RedisVisitorQuota
import java.net.URI
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/** 로그인 흐름의 표시를 실제 Redis 에 — `scripts/engine-test.sh` 가 `BACKEND_TEST_REDIS_URL` 을 준다(없으면 실패한다) */
@Tag("engine")
class LoginStateConsumptionEngineTest {
    private val factories = mutableListOf<LettuceConnectionFactory>()

    private fun template(host: String, port: Int): StringRedisTemplate {
        val factory = LettuceConnectionFactory(RedisStandaloneConfiguration(host, port), LettuceClientConfiguration.builder().commandTimeout(Duration.ofSeconds(1)).build())
        factory.afterPropertiesSet()
        factory.start()
        factories += factory
        return StringRedisTemplate(factory)
    }

    private val redis = URI.create(requireNotNull(System.getenv("BACKEND_TEST_REDIS_URL")?.takeIf { it.isNotBlank() }) {
        "BACKEND_TEST_REDIS_URL 이 없다 — scripts/engine-test.sh 로 돌린다"
    }).let { template(it.host, if (it.port > 0) it.port else 6379) }
    private val clock = Clock.fixed(Instant.parse("2026-12-23T01:00:30Z"), ZoneOffset.UTC)
    private val hashKey = RedisVisitorQuota.deriveHashKey("test-runner-secret")
    private val states = LoginStateConsumption(redis, clock, hashKey)

    private fun clear() { redis.keys("account-login*")?.takeIf { it.isNotEmpty() }?.let { redis.delete(it) } }
    @BeforeEach fun clearBefore() = clear()
    @AfterEach fun close() { clear(); factories.forEach { runCatching { it.destroy() } } }

    @Test
    fun `state 는 한 번만 받고 원문은 Redis 에 없으며 600초 뒤 사라진다`() {
        assertEquals(listOf(LoginGate.PASSED, LoginGate.REFUSED), List(2) { states.consumeState("STATE-MARKER") })
        val key = redis.keys("account-login*")!!.single()
        assertEquals("account-login-state:${VisitorToken.hash("STATE-MARKER")}", key)
        assertTrue(redis.getExpire(key) in 590..600)
    }

    @Test
    fun `익명 기록은 먼저 온 계정만 차지하고 그 계정만 풀 수 있다`() {
        assertEquals(listOf(LoginGate.PASSED, LoginGate.PASSED, LoginGate.REFUSED), listOf(1L, 1L, 2L).map { states.claimSource("hash", it) })
        assertTrue(states.releaseSource("hash", 2))
        assertEquals(LoginGate.REFUSED, states.claimSource("hash", 2))
        assertTrue(states.releaseSource("hash", 1))
        assertEquals(LoginGate.PASSED, states.claimSource("hash", 2))
    }

    @Test
    fun `한 주소의 콜백은 분당 10번까지이고 주소가 없으면 한 칸을 함께 쓴다`() {
        assertEquals(List(10) { LoginGate.PASSED } + LoginGate.REFUSED, List(11) { states.admit("203.0.113.7") })
        assertEquals(LoginGate.PASSED, states.admit(null))
        val minute = clock.instant().epochSecond / 60
        val keys = redis.keys("account-login*")!!
        assertTrue(keys.none { it.contains("203.0.113.7") }, "키에 주소가 글자로 있다: $keys")
        val addressKey = (keys - "account-login:unknown:$minute").single()
        assertTrue(Regex("account-login:[0-9a-f]{64}:$minute").matches(addressKey), addressKey)
        assertEquals(LoginGate.PASSED, states.admit("203.0.113.8"), "다른 주소가 같은 칸을 쓴다")
        assertTrue(redis.getExpire("account-login:unknown:$minute") in 110..120)
    }

    @Test
    fun `주소를 해시할 열쇠가 없으면 세지 않고 닫는다`() {
        assertEquals(LoginGate.UNAVAILABLE, LoginStateConsumption(redis, clock, null).admit("203.0.113.7"))
        assertTrue(redis.keys("account-login*").isNullOrEmpty())
    }

    @Test
    fun `Redis 에 닿지 못하면 던지지 않고 닫는다`() {
        val unreachable = LoginStateConsumption(template("127.0.0.1", 1), clock, hashKey)
        assertEquals(List(3) { LoginGate.UNAVAILABLE }, listOf(unreachable.admit("a"), unreachable.consumeState("s"), unreachable.claimSource("h", 1)))
        assertFalse(unreachable.releaseSource("h", 1))
    }
}
