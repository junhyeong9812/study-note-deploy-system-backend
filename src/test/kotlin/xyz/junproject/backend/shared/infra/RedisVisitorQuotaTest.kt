package xyz.junproject.backend.shared.infra

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.data.redis.core.StringRedisTemplate
import xyz.junproject.backend.chat.usecase.AtomicFakeRedis
import xyz.junproject.backend.chat.usecase.VisitorQuotaFixtures

/**
 * 계수의 계약([VisitorQuotaContract])을 원자 증가를 지키는 가짜 Redis 에 돌린다(단위) + 해시 열쇠의 가르기.
 * 실제 Redis 에 같은 계약을 돌리는 것은 `chat/engine/RedisVisitorQuotaEngineTest`(`bash scripts/engine-test.sh`).
 */
class RedisVisitorQuotaTest : VisitorQuotaContract() {
    private val fake = AtomicFakeRedis()
    override val redis: StringRedisTemplate = fake.redis
    override fun unreachableRedis(): StringRedisTemplate = AtomicFakeRedis().also { it.failing = true }.redis

    // ---- 해시 열쇠 — CLAUDE_RUNNER_SECRET 에서 가른다 ----

    @Test
    fun `해시의 열쇠는 비밀값으로 visitor-quota-v1 을 HMAC-SHA256 한 32바이트다`() {
        val secret = "runner-secret-for-visitor-quota-test"
        val expected = VisitorQuotaFixtures.hmac(secret.toByteArray(Charsets.UTF_8), "visitor-quota-v1")
        val derived = RedisVisitorQuota.deriveHashKey(secret)
        assertNotNull(derived, "비밀값이 있는데 열쇠가 없다")
        assertArrayEquals(expected, derived)
        assertFalse(derived!!.contentEquals(secret.toByteArray(Charsets.UTF_8)), "비밀값을 그대로 열쇠로 썼다")
    }

    @Test
    fun `비밀값이 다르면 열쇠가 다르다`() {
        val first = RedisVisitorQuota.deriveHashKey("runner-secret-one")
        val second = RedisVisitorQuota.deriveHashKey("runner-secret-two")
        assertNotNull(first)
        assertNotNull(second)
        assertFalse(first!!.contentEquals(second!!))
    }

    @Test
    fun `비밀값이 없거나 비었으면 열쇠가 없다`() {
        listOf(null, "", "   ").forEach { secret -> assertNull(RedisVisitorQuota.deriveHashKey(secret), "비밀값 '$secret'") }
    }
}
