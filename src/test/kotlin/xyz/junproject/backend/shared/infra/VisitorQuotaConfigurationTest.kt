package xyz.junproject.backend.shared.infra

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.data.redis.core.StringRedisTemplate
import xyz.junproject.backend.chat.usecase.AtomicFakeRedis
import xyz.junproject.backend.chat.usecase.EscalatePort
import xyz.junproject.backend.chat.usecase.FakeEscalate
import xyz.junproject.backend.chat.usecase.VisitorQuotaFixtures
import xyz.junproject.backend.chat.usecase.VisitorQuotaFixtures.ADDRESS
import xyz.junproject.backend.chat.usecase.VisitorQuotaPort
import xyz.junproject.backend.chat.usecase.VisitorQuotaResult
import xyz.junproject.backend.progress.LogCapture

/**
 * 방문자 한도의 설정(명세 7절) — `CLAUDE_VISITOR_DAILY_TOTAL` · `CLAUDE_VISITOR_DAILY_PER_ADDRESS`(코드의 기본 0 = 끔) ·
 * 해시의 열쇠는 `CLAUDE_RUNNER_SECRET` 에서 가른다(없으면 닫는다). [VisitorQuotaConfiguration] 만 띄우고 Redis 는 원자 증가를 지키는 가짜.
 * 뜰 때의 한 줄(리뷰 1차): `visitor escalation quota: on (total=<수> per_address=<수>)` 는 방문자가 실제로 넘어갈 수 있을 때만 —
 * 두 한도 > 0 · 해시 열쇠 있음 · 주입된 [EscalatePort] 의 `autoEscalation` 참. 아니면 `off (limit_zero|no_secret|no_runner)`(이 차례로 먼저 걸리는 하나).
 * 수준은 INFO · 값은 한도의 수뿐(비밀값 · 주소 없음). 실행 자리는 빈으로 받는다 — 기본은 자동 넘김을 하는 가짜.
 */
class VisitorQuotaConfigurationTest {
    private val fake = AtomicFakeRedis()
    private val runnerSecret = "runner-secret-for-visitor-quota-configuration"

    private fun runner(vararg properties: String, escalate: EscalatePort = FakeEscalate(available = true, autoEscalation = true)) = ApplicationContextRunner()
        .withUserConfiguration(VisitorQuotaConfiguration::class.java)
        .withBean(StringRedisTemplate::class.java, { fake.redis })
        .withBean(EscalatePort::class.java, { escalate })
        .withPropertyValues(*properties)

    /** 그 설정으로 띄웠을 때 남은 `visitor escalation quota:` 줄들(수준 포함) */
    private fun quotaLines(vararg properties: String, escalate: EscalatePort = FakeEscalate(available = true, autoEscalation = true)): List<String> =
        LogCapture().use { logs ->
            runner(*properties, escalate = escalate).run { context -> assertNull(context.startupFailure, context.startupFailure?.toString()) }
            logs.lines.filter { it.contains("visitor escalation quota:") }
        }

    private val noAutoEscalation = mapOf(
        "단추만(자동 넘김 불가)" to FakeEscalate(available = true, autoEscalation = false),
        "부를 곳 없음" to FakeEscalate(available = false, autoEscalation = false),
    )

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

    // ---- 뜰 때의 한 줄(리뷰 1차) ----

    @Test
    fun `두 한도와 해시 열쇠와 자동 넘김을 하는 실행 자리가 모두 있을 때만 on 과 한도의 수를 남긴다`() {
        assertEquals(listOf("INFO visitor escalation quota: on (total=7 per_address=3)"),
            quotaLines("CLAUDE_RUNNER_SECRET=$runnerSecret", "CLAUDE_VISITOR_DAILY_TOTAL=7", "CLAUDE_VISITOR_DAILY_PER_ADDRESS=3"))
    }

    @Test
    fun `한도가 없거나 0 이면 off (limit_zero) 다`() {
        val cases = mapOf(
            "설정 없음" to arrayOf("CLAUDE_RUNNER_SECRET=$runnerSecret"),
            "전체 0" to arrayOf("CLAUDE_RUNNER_SECRET=$runnerSecret", "CLAUDE_VISITOR_DAILY_TOTAL=0", "CLAUDE_VISITOR_DAILY_PER_ADDRESS=5"),
            "한 주소 0" to arrayOf("CLAUDE_RUNNER_SECRET=$runnerSecret", "CLAUDE_VISITOR_DAILY_TOTAL=20", "CLAUDE_VISITOR_DAILY_PER_ADDRESS=0"),
        )
        val wrong = cases.mapNotNull { (name, properties) ->
            val lines = quotaLines(*properties)
            if (lines == listOf("INFO visitor escalation quota: off (limit_zero)")) null else "$name: $lines"
        }
        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    fun `한도가 있어도 CLAUDE_RUNNER_SECRET 이 없거나 비면 off (no_secret) 다`() {
        val wrong = listOf(arrayOf<String>(), arrayOf("CLAUDE_RUNNER_SECRET="), arrayOf("CLAUDE_RUNNER_SECRET=   ")).mapNotNull { secret ->
            val lines = quotaLines(*secret, "CLAUDE_VISITOR_DAILY_TOTAL=20", "CLAUDE_VISITOR_DAILY_PER_ADDRESS=5")
            if (lines == listOf("INFO visitor escalation quota: off (no_secret)")) null else "${secret.toList()}: $lines"
        }
        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    fun `한도와 열쇠가 있어도 자동 넘김을 하는 실행 자리가 없으면 off (no_runner) 다`() {
        val wrong = noAutoEscalation.mapNotNull { (name, escalate) ->
            val lines = quotaLines("CLAUDE_RUNNER_SECRET=$runnerSecret", "CLAUDE_VISITOR_DAILY_TOTAL=20", "CLAUDE_VISITOR_DAILY_PER_ADDRESS=5", escalate = escalate)
            if (lines == listOf("INFO visitor escalation quota: off (no_runner)")) null else "$name: $lines"
        }
        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    fun `까닭이 여럿이면 limit_zero 그다음 no_secret 그다음 no_runner 의 차례로 먼저 걸리는 하나만 남긴다`() {
        val noRunner = noAutoEscalation.getValue("부를 곳 없음")
        val cases = listOf(
            Triple("한도 0 · 열쇠 없음 · 실행 자리 없음", arrayOf("CLAUDE_VISITOR_DAILY_TOTAL=0", "CLAUDE_VISITOR_DAILY_PER_ADDRESS=5"), "limit_zero"),
            Triple("한도 0 · 열쇠 있음 · 실행 자리 없음", arrayOf("CLAUDE_RUNNER_SECRET=$runnerSecret", "CLAUDE_VISITOR_DAILY_TOTAL=20", "CLAUDE_VISITOR_DAILY_PER_ADDRESS=0"), "limit_zero"),
            Triple("한도 있음 · 열쇠 없음 · 실행 자리 없음", arrayOf("CLAUDE_VISITOR_DAILY_TOTAL=20", "CLAUDE_VISITOR_DAILY_PER_ADDRESS=5"), "no_secret"),
        )
        val wrong = cases.mapNotNull { (name, properties, reason) ->
            val lines = quotaLines(*properties, escalate = noRunner)
            if (lines == listOf("INFO visitor escalation quota: off ($reason)")) null else "$name: $lines"
        }
        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    fun `뜰 때의 줄에는 비밀값이 없다`() {
        val lines = quotaLines("CLAUDE_RUNNER_SECRET=$runnerSecret", "CLAUDE_VISITOR_DAILY_TOTAL=20", "CLAUDE_VISITOR_DAILY_PER_ADDRESS=5") +
            quotaLines("CLAUDE_RUNNER_SECRET=$runnerSecret", "CLAUDE_VISITOR_DAILY_TOTAL=20", "CLAUDE_VISITOR_DAILY_PER_ADDRESS=5",
                escalate = noAutoEscalation.getValue("부를 곳 없음"))
        assertEquals(2, lines.size, "준비: 줄이 없다 $lines")
        assertEquals(emptyList<String>(), lines.filter { it.contains(runnerSecret) })
    }
}
