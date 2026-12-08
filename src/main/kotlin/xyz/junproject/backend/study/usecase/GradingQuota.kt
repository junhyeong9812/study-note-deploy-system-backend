package xyz.junproject.backend.study.usecase

import org.springframework.data.redis.core.StringRedisTemplate
import xyz.junproject.backend.chat.usecase.EscalatePort
import xyz.junproject.backend.chat.usecase.EscalateRefusal
import xyz.junproject.backend.chat.usecase.EscalateResult
import java.time.Clock
import java.time.Instant

/**
 * 채점 제안의 방문자 한도(S3b 고침 1 의 12) — 방문자(`study_visitor.id`) · 한국 날짜 하루 [RedisGradingQuota.DAILY_LIMIT].
 * 채팅 넘김의 방문자 한도(주소)와 따로 센다. 참이면 이미 센 것이다(되돌리지 않는다) · 계수가 실패하면 거짓(닫는다)
 */
interface GradingQuotaPort {
    fun tryUse(visitorId: Long): Boolean

    companion object {
        /** 한도가 없는 곳 — 늘 닫는다 */
        val CLOSED: GradingQuotaPort = object : GradingQuotaPort {
            override fun tryUse(visitorId: Long): Boolean = false
        }
    }
}

/** Redis 의 계수(채팅 넘김의 방문자 한도와 같은 꼴). 껍데기: S3b 의 구현 워커가 채운다 */
class RedisGradingQuota(
    private val redis: StringRedisTemplate,
    private val clock: Clock,
    private val dailyLimit: Int = DAILY_LIMIT,
) : GradingQuotaPort {
    companion object {
        const val DAILY_LIMIT = 60
    }

    override fun tryUse(visitorId: Long): Boolean = TODO("S3b: 채점 제안의 방문자 한도")
}

/** 채점 제안을 물을 곳이 없음 — 늘 unavailable([StudyService] 의 기본) */
object UnavailableGrader : EscalatePort {
    override val available: Boolean = false
    override val autoEscalation: Boolean = false
    override fun ask(requestId: String, prompt: String, deadline: Instant): EscalateResult = EscalateResult.Refused(EscalateRefusal.UNAVAILABLE)
}
