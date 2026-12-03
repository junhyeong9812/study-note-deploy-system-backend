package xyz.junproject.backend.chat.engine

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.springframework.data.redis.connection.RedisStandaloneConfiguration
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
import org.springframework.data.redis.core.StringRedisTemplate
import xyz.junproject.backend.shared.infra.VisitorQuotaContract
import java.net.URI
import java.time.Duration

/**
 * 계수의 계약([VisitorQuotaContract])을 **실제 Redis** 에 돌린다 — INCR 의 원자성 · TTL · 키의 꼴을 실제 저장소로 본다.
 * `@Tag("engine")`: Docker 빌드의 test 단계에는 Redis 가 없다 — `bash scripts/engine-test.sh` 가 Redis 컨테이너를 띄우고
 * `BACKEND_TEST_REDIS_URL`(redis://host:port)을 준다. 값이 없으면 실패한다(건너뛰지 않는다).
 * 계수 키(`claude-visitor:*`)만 지운다 — 그 Redis 는 이 실행에서만 쓰는 컨테이너다.
 */
@Tag("engine")
class RedisVisitorQuotaEngineTest : VisitorQuotaContract() {
    private val factories = mutableListOf<LettuceConnectionFactory>()

    private fun template(host: String, port: Int): StringRedisTemplate {
        val client = LettuceClientConfiguration.builder().commandTimeout(Duration.ofSeconds(1)).build()
        val factory = LettuceConnectionFactory(RedisStandaloneConfiguration(host, port), client)
        factory.afterPropertiesSet()
        factory.start()
        factories += factory
        return StringRedisTemplate(factory)
    }

    private val url: URI = URI.create(requireNotNull(System.getenv("BACKEND_TEST_REDIS_URL")?.takeIf { it.isNotBlank() }) {
        "BACKEND_TEST_REDIS_URL 이 없다 — scripts/engine-test.sh 로 돌린다"
    })

    override val redis: StringRedisTemplate = template(url.host, if (url.port > 0) url.port else 6379)

    /** 아무도 듣지 않는 자리 */
    override fun unreachableRedis(): StringRedisTemplate = template("127.0.0.1", 1)

    private fun clearCounterKeys() {
        redis.keys("claude-visitor:*")?.takeIf { it.isNotEmpty() }?.let { redis.delete(it) }
    }

    @BeforeEach fun clearBefore() = clearCounterKeys()

    @AfterEach fun clearAfter() {
        clearCounterKeys()
        factories.forEach { runCatching { it.destroy() } }
    }
}
