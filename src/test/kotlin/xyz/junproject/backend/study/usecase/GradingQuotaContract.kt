package xyz.junproject.backend.study.usecase

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.data.redis.core.StringRedisTemplate
import xyz.junproject.backend.progress.usecase.SessionAccount
import xyz.junproject.backend.quiz.MutableClock
import java.time.Duration
import java.time.Instant

/** 하루 한도의 규칙 — 흉내 낸 Redis([RedisGradingQuotaTest])와 실제 Redis(`GradingQuotaEngineTest`)에 같은 것을 돌린다 */
abstract class GradingQuotaContract {
    protected abstract val redis: StringRedisTemplate
    protected abstract fun timeToLiveOf(key: String): Duration?

    protected val clock = MutableClock(Instant.parse("2026-12-08T14:30:00Z"))      // 한국 12-08 23:30
    protected fun owner(id: Long = 1L) = SessionAccount(id, "owner-$id", owner = true)
    protected fun member(id: Long) = SessionAccount(id, "member-$id")
    protected fun grading(template: StringRedisTemplate = redis) = RedisGradingQuota(template, clock)
    protected fun GradingQuotaPort.uses(account: SessionAccount, times: Int): List<QuotaUse.Granted> =
        List(times) { index -> assertInstanceOf(QuotaUse.Granted::class.java, use(account), "${account.githubLogin} 의 ${index + 1} 번째") }
    protected fun countOf(key: String): Int = redis.opsForValue().get(key)?.toInt() ?: 0
    protected val members = "study-grading:2026-12-08:members"

    @Test
    fun `채점은 주인 60 가입자 15 로드맵은 주인 20 가입자 3 이고 한국 날짜가 바뀌면 다시 받는다`() {
        val grading = grading()
        val roadmap = RedisGradingQuota(redis, clock, QuotaLimits.ROADMAP, "study-roadmap:")
        fun fill(quota: GradingQuotaPort, forOwner: Int, forMember: Int) {
            quota.uses(owner(), forOwner)
            assertEquals(QuotaUse.PersonLimit, quota.use(owner()))
            quota.uses(member(2), forMember)
            assertEquals(QuotaUse.PersonLimit, quota.use(member(2)))
            quota.uses(member(3), 1)
        }
        fill(grading, 60, 15)
        fill(roadmap, 20, 3)
        clock.advance(Duration.ofMinutes(40))                                       // 한국 12-09 00:10 · UTC 로는 같은 날
        fill(grading, 60, 15)
        fill(roadmap, 20, 3)
    }

    @Test
    fun `가입자 모두가 240 번을 쓰면 가입자만 막히고 주인은 60 번을 그대로 쓰며 모두의 수에 들지 않는다`() {
        val quota = grading()
        quota.uses(owner(), 30)
        (1L..16L).forEach { quota.uses(member(100 + it), 15) }
        assertEquals(240, countOf(members))
        assertEquals(QuotaUse.EveryoneLimit, quota.use(member(200)))
        assertEquals(QuotaUse.PersonLimit, quota.use(member(101)), "제 한도를 다 쓴 사람에게는 제 한도를 말한다")
        quota.uses(owner(), 30)
        assertEquals(QuotaUse.PersonLimit, quota.use(owner()))
        assertEquals(240, countOf(members))
    }

    @Test
    fun `한도에 걸린 요청은 사람의 수도 모두의 수도 올리지 않는다`() {
        val quota = grading()
        quota.uses(member(2), 15)
        repeat(5) { quota.use(member(2)) }
        assertEquals(15, countOf("study-grading:2026-12-08:account:2"))
        assertEquals(15, countOf(members))
        (1L..15L).forEach { quota.uses(member(100 + it), 15) }
        repeat(5) { assertEquals(QuotaUse.EveryoneLimit, quota.use(member(3))) }
        assertEquals(0, countOf("study-grading:2026-12-08:account:3"))
        assertEquals(240, countOf(members))
    }

    @Test
    fun `돌려주면 사람과 모두의 수가 하나씩 줄고 자정을 넘겨도 쓴 날의 수가 준다`() {
        val quota = grading()
        val used = quota.uses(member(2), 15).last()
        clock.advance(Duration.ofMinutes(40))
        quota.uses(member(2), 1)
        quota.giveBack(used)
        assertEquals(14, countOf("study-grading:2026-12-08:account:2"))
        assertEquals(14, countOf(members))
        assertEquals(1, countOf("study-grading:2026-12-09:account:2"))
        assertEquals(1, countOf("study-grading:2026-12-09:members"))
    }

    @Test
    fun `사라진 수에 돌려주어도 음수가 되지 않아 한도가 늘지 않는다`() {
        val quota = grading()
        val used = quota.uses(member(2), 1).single()
        redis.delete(used.counters)
        quota.giveBack(used)
        quota.uses(member(2), 15)
        assertEquals(QuotaUse.PersonLimit, quota.use(member(2)))
    }

    @Test
    fun `센 수는 이틀 뒤 사라지고 돌려준 뒤에도 만료가 남는다`() {
        val quota = grading()
        val used = quota.uses(member(2), 2).last()
        quota.giveBack(used)
        assertEquals(2, used.counters.size)
        used.counters.forEach { key ->
            val left = requireNotNull(timeToLiveOf(key)) { "$key 에 만료가 없다" }
            assertTrue(left > Duration.ofHours(47) && left <= Duration.ofDays(2), "$key $left")
        }
    }
}
