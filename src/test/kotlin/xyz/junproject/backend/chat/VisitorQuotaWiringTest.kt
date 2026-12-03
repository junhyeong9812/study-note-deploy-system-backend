package xyz.junproject.backend.chat

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.test.annotation.DirtiesContext
import xyz.junproject.backend.chat.usecase.ChatService
import xyz.junproject.backend.chat.usecase.VisitorQuotaPort
import xyz.junproject.backend.shared.infra.RedisVisitorQuota

/**
 * 앱이 뜨면 방문자 한도의 계수는 하나([RedisVisitorQuota])이고 설정의 값을 갖고, 채팅 서비스가 **그것을** 쓴다
 * (계수 없이 만든 서비스 — 늘 닫힌 계수 — 가 주입되면 운영에서 방문자가 넘어가지 않는다).
 * DB · Redis · ES 는 없다(EscalateWiringTest 와 같은 설정).
 */
@SpringBootTest(properties = ["study.db.url=jdbc:postgresql://127.0.0.1:1/study", "study.db.user=study", "study.db.password=unused",
    "management.health.redis.enabled=false", "CLAUDE_RUNNER_URL=http://127.0.0.1:1", "CLAUDE_RUNNER_SECRET=runner-secret-for-wiring-test",
    "CLAUDE_BRIDGE_URL=", "CLAUDE_VISITOR_DAILY_TOTAL=20", "CLAUDE_VISITOR_DAILY_PER_ADDRESS=5"])
@DirtiesContext
class VisitorQuotaWiringTest {
    @Autowired private lateinit var context: ApplicationContext

    @Test
    fun `방문자 한도의 계수는 하나이고 설정의 값을 갖고 채팅 서비스가 그것을 쓴다`() {
        val beans = context.getBeansOfType(VisitorQuotaPort::class.java)
        assertEquals(1, beans.size, "VisitorQuotaPort 의 빈이 하나가 아니다: ${beans.keys}")
        val quota = beans.values.single()
        assertTrue(quota is RedisVisitorQuota, quota.javaClass.name)
        assertEquals(20, (quota as RedisVisitorQuota).totalPerDay)
        assertEquals(5, quota.perAddressPerDay)
        val field = ChatService::class.java.getDeclaredField("visitorQuota").also { it.isAccessible = true }
        assertSame(quota, field.get(context.getBean(ChatService::class.java)), "채팅 서비스가 앱의 계수를 쓰지 않는다")
    }
}
