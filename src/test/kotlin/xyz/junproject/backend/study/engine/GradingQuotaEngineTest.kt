package xyz.junproject.backend.study.engine

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.data.redis.connection.RedisStandaloneConfiguration
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
import org.springframework.data.redis.core.StringRedisTemplate
import xyz.junproject.backend.progress.usecase.SessionAccount
import xyz.junproject.backend.study.usecase.GradingQuotaContract
import xyz.junproject.backend.study.usecase.GradingQuotaPort
import xyz.junproject.backend.study.usecase.QuotaUse
import java.net.URI
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 하루 한도를 **실제 Redis** 에 — 스크립트 그대로와, 서버의 두 자리(연결이 따로인 둘)에서 겹친 요청.
 * `bash scripts/engine-test.sh` 가 이 실행에서만 쓰는 Redis 를 띄우고 `BACKEND_TEST_REDIS_URL` 을 준다. 값이 없으면 실패한다
 */
@Tag("engine")
class GradingQuotaEngineTest : GradingQuotaContract() {
    private val factories = mutableListOf<LettuceConnectionFactory>()

    private fun template(host: String, port: Int): StringRedisTemplate {
        val client = LettuceClientConfiguration.builder().commandTimeout(Duration.ofSeconds(5)).build()
        val factory = LettuceConnectionFactory(RedisStandaloneConfiguration(host, port), client)
        factory.afterPropertiesSet()
        factory.start()
        factories += factory
        return StringRedisTemplate(factory)
    }

    private val url: URI = URI.create(requireNotNull(System.getenv("BACKEND_TEST_REDIS_URL")?.takeIf { it.isNotBlank() }) {
        "BACKEND_TEST_REDIS_URL 이 없다 — scripts/engine-test.sh 로 돌린다"
    })

    override val redis: StringRedisTemplate = template(url.host, url.port)
    private val otherSlot: StringRedisTemplate = template(url.host, url.port)
    override fun timeToLiveOf(key: String): Duration? = redis.getExpire(key, TimeUnit.SECONDS).takeIf { it > 0 }?.let(Duration::ofSeconds)

    private fun clearCounters() {
        listOf("study-grading:*", "study-roadmap:*").forEach { pattern -> redis.keys(pattern).takeIf { it.isNotEmpty() }?.let(redis::delete) }
    }

    @BeforeEach fun clearBefore() = clearCounters()
    @AfterEach fun clearAfter() {
        clearCounters()
        factories.forEach { runCatching { it.destroy() } }
    }

    /** [accounts] 의 요청을 두 자리에 번갈아 한꺼번에 낸다 */
    private fun together(accounts: List<SessionAccount>, act: (GradingQuotaPort, SessionAccount) -> QuotaUse): List<QuotaUse> {
        val slots = listOf(grading(redis), grading(otherSlot))
        val threads = 32
        val start = CyclicBarrier(threads)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            return (0 until threads).map { thread ->
                pool.submit(Callable {
                    start.await(10, TimeUnit.SECONDS)
                    accounts.withIndex().filter { it.index % threads == thread }.map { (index, account) -> act(slots[index / threads % 2], account) }
                })
            }.flatMap { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `두 자리에서 한 사람의 요청이 겹쳐도 꼭 15 번만 받는다`() {
        val answers = together(List(320) { member(2) }) { quota, account -> quota.use(account) }
        assertEquals(15, answers.count { it is QuotaUse.Granted })
        assertEquals(305, answers.count { it == QuotaUse.PersonLimit })
        assertEquals(15, countOf("study-grading:2026-12-08:account:2"))
        assertEquals(15, countOf(members))
    }

    @Test
    fun `두 자리에서 여러 가입자의 요청이 겹쳐도 모두 합쳐 꼭 240 번이고 주인의 60 번은 막히지 않는다`() {
        val requests = (0 until 960).map { if (it % 4 == 0) owner() else member(100L + it % 40) }
        val answers = together(requests.map { it }) { quota, account -> quota.use(account) }
        assertEquals(240 + 60, answers.count { it is QuotaUse.Granted })
        assertEquals(240, countOf(members))
        assertEquals(60, countOf("study-grading:2026-12-08:account:1"))
        assertEquals(240, (100L..139L).sumOf { countOf("study-grading:2026-12-08:account:$it") }, "사람의 수의 합이 모두의 수와 다르다")
    }

    @Test
    fun `쓰기와 돌려주기가 겹쳐도 한도를 넘지 않고 모두 돌려주면 수가 0 이다`() {
        val answers = together(List(640) { member(2) }) { quota, account ->
            quota.use(account).also { if (it is QuotaUse.Granted) quota.giveBack(it) }
        }
        assertTrue(answers.count { it is QuotaUse.Granted } >= 15)
        assertEquals(0, countOf("study-grading:2026-12-08:account:2"))
        assertEquals(0, countOf(members))
    }
}
