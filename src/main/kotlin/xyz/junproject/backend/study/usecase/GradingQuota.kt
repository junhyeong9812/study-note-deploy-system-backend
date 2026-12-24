package xyz.junproject.backend.study.usecase

import org.springframework.data.redis.core.StringRedisTemplate
import xyz.junproject.backend.chat.usecase.EscalatePort
import xyz.junproject.backend.chat.usecase.EscalateRefusal
import xyz.junproject.backend.chat.usecase.EscalateResult
import java.time.Clock
import java.time.Instant

/**
 * 한도 · 점유 포트의 답(S3b 고침 3 의 4) — 받음 · 거절(한도에 걸림 · 남이 쥠) · 장애(Redis 를 쓸 수 없음 — 거절이 아니다:
 * 제안은 표지 줄 없이 503 `unavailable` · manual 이고 장애가 풀리면 다시 부를 수 있다)
 */
enum class GradingAccess { GRANTED, REFUSED, UNAVAILABLE }

/**
 * 채점 제안의 방문자 한도(S3b 고침 1 의 12) — 방문자(`study_visitor.id`) · 한국 날짜 하루 [RedisGradingQuota.DAILY_LIMIT].
 * 채팅 넘김의 방문자 한도(주소)와 따로 센다. 참이면 이미 센 것이다(되돌리지 않는다) · 계수가 실패하면 거짓(닫는다)
 */
interface GradingQuotaPort {
    fun tryUse(visitorId: Long): Boolean

    /** 장애를 따로 돌려주는 판(고침 3 의 4). 껍데기: 기본은 [tryUse] 를 받음 · 거절로 옮길 뿐 — 구현 워커가 Redis 판에서 장애를 가른다 */
    fun use(visitorId: Long): GradingAccess = if (tryUse(visitorId)) GradingAccess.GRANTED else GradingAccess.REFUSED

    companion object {
        /** 한도가 없는 곳 — 늘 닫는다 */
        val CLOSED: GradingQuotaPort = object : GradingQuotaPort {
            override fun tryUse(visitorId: Long): Boolean = false
        }
    }
}

/**
 * Redis 의 계수(채팅 넘김의 방문자 한도와 같은 꼴) — 키 `study-grading:<서울의 날짜>:<방문자 번호>` 를 INCR 하고 EXPIRE 이틀.
 * 한도를 넘친 증가는 되돌리지 않는다(거절로 끝난다). 저장소의 예외는 던지지 않고 [GradingAccess.UNAVAILABLE](장애 — 한도 초과가 아니다 · 고침 3 의 4)
 * [keyPrefix] 가 다르면 따로 센다 — 기본은 채점 제안의 것(로드맵 에이전트가 제 앞부분을 준다)
 */
class RedisGradingQuota(
    private val redis: StringRedisTemplate,
    private val clock: Clock,
    private val dailyLimit: Int = DAILY_LIMIT,
    private val keyPrefix: String = KEY_PREFIX,
) : GradingQuotaPort {
    companion object {
        const val DAILY_LIMIT = 60
        private val log = org.slf4j.LoggerFactory.getLogger(RedisGradingQuota::class.java)
        private const val KEY_PREFIX = "study-grading:"
        private val TIME_TO_LIVE: java.time.Duration = java.time.Duration.ofDays(2)
    }

    override fun tryUse(visitorId: Long): Boolean = use(visitorId) == GradingAccess.GRANTED

    override fun use(visitorId: Long): GradingAccess {
        if (dailyLimit <= 0) return GradingAccess.REFUSED
        return try {
            val date = clock.instant().atZone(xyz.junproject.backend.progress.domain.ReviewSchedule.ZONE).toLocalDate().toString()
            val key = "$keyPrefix$date:$visitorId"
            val count = redis.opsForValue().increment(key) ?: return GradingAccess.UNAVAILABLE
            // 만료 설정의 실패는 장애가 아니다 — 센 값으로 판정하고 기록만(고침 4 의 4 · 키에 날짜가 있어 계수에는 영향이 없다)
            try {
                redis.expire(key, TIME_TO_LIVE)
            } catch (error: Exception) {
                log.warn("study grading quota expire failed: {}", error.javaClass.simpleName)
            }
            if (count <= dailyLimit) GradingAccess.GRANTED else GradingAccess.REFUSED
        } catch (_: Exception) {
            GradingAccess.UNAVAILABLE
        }
    }
}

/** 점유의 답(S3b 고침 4 의 2) — [access] 가 GRANTED 면 [token] 이 이 요청의 점유 값이다(풀 때 같은 값으로 — 주인만 푼다) */
data class GradingClaim(val access: GradingAccess, val token: String? = null)

/**
 * 채점 제안의 점유(S3b 고침 2 의 10) — 시도마다 한 번(Redis `SET NX` · 기한 120초 — 인스턴스가 둘이어도 Claude 를 한 번).
 * 쥐면 참 · 다른 곳이 쥐고 있으면 거짓(제안은 409 `in_progress` 이고 Claude 를 부르지 않는다).
 * Redis 판은 [RedisGradingClaim]
 */
interface GradingClaimPort {
    fun tryClaim(attemptId: java.util.UUID): Boolean

    /** 장애를 따로 돌려주는 판(고침 3 의 4). 껍데기: 기본은 [tryClaim] 을 받음 · 거절로 옮길 뿐 — 구현 워커가 Redis 판에서 장애를 가른다 */
    fun claim(attemptId: java.util.UUID): GradingAccess = if (tryClaim(attemptId)) GradingAccess.GRANTED else GradingAccess.REFUSED

    /** 쥔 점유를 푼다 — 한도 포트의 장애나 자리가 참(`busy`)으로 제안을 못 냈을 때(풀리면 다시 부를 수 있게 — 고침 3 의 4). 기본은 아무것도 하지 않는다 */
    fun release(attemptId: java.util.UUID) {}

    /**
     * 토큰 꼴의 점유(고침 4 의 2) — 점유 값 = 요청마다의 토큰. 껍데기: 기본은 [claim] 을 옮기고 아무 토큰을 붙일 뿐 —
     * 구현 워커가 Redis 판(`SET NX` 값 = 토큰)을 쓰고 서비스가 이 판을 부른다
     */
    fun acquire(attemptId: java.util.UUID): GradingClaim {
        val access = claim(attemptId)
        return GradingClaim(access, if (access == GradingAccess.GRANTED) java.util.UUID.randomUUID().toString() else null)
    }

    /** 값이 [token] 일 때만 지운다(원자적 — Redis 스크립트 · 고침 4 의 2). 껍데기: 기본은 옛 [release] 를 부를 뿐 */
    fun release(attemptId: java.util.UUID, token: String) = release(attemptId)

    companion object {
        /** 점유를 두지 않는 곳 — 늘 쥔다 */
        val NONE: GradingClaimPort = object : GradingClaimPort {
            override fun tryClaim(attemptId: java.util.UUID): Boolean = true
        }
    }
}

/**
 * Redis 의 점유 — `SET NX` `study-grading-claim:<시도 번호>` · 기한 [TIME_TO_LIVE](제안의 줄을 남겼으면 풀지 않는다 — 기한 안의 다시 부름은
 * 저장된 제안을 먼저 본다 · 남기지 못하고 끝나면 [release]). 저장소의 예외는 던지지 않고 [GradingAccess.UNAVAILABLE](장애 — 503 unavailable · 고침 3 의 4)
 */
class RedisGradingClaim(private val redis: StringRedisTemplate) : GradingClaimPort {
    companion object {
        private const val KEY_PREFIX = "study-grading-claim:"
        val TIME_TO_LIVE: java.time.Duration = java.time.Duration.ofSeconds(120)
        private val RELEASE_SCRIPT = org.springframework.data.redis.core.script.DefaultRedisScript(
            "if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) else return 0 end",
            java.lang.Long::class.java,
        )
    }

    override fun tryClaim(attemptId: java.util.UUID): Boolean = acquire(attemptId).access == GradingAccess.GRANTED

    override fun claim(attemptId: java.util.UUID): GradingAccess = acquire(attemptId).access

    /** 점유 값 = 요청마다의 토큰(고침 4 의 2) */
    override fun acquire(attemptId: java.util.UUID): GradingClaim {
        val token = java.util.UUID.randomUUID().toString()
        return try {
            when (redis.opsForValue().setIfAbsent("$KEY_PREFIX$attemptId", token, TIME_TO_LIVE)) {
                true -> GradingClaim(GradingAccess.GRANTED, token)
                false -> GradingClaim(GradingAccess.REFUSED)
                null -> GradingClaim(GradingAccess.UNAVAILABLE)      // 파이프라인 · 트랜잭션 밖에서는 오지 않는다 — 답을 모르면 장애
            }
        } catch (_: Exception) {
            GradingClaim(GradingAccess.UNAVAILABLE)
        }
    }

    /**
     * 값이 [token] 일 때만 지운다 — 견줌과 지움을 한 스크립트로(원자적 · 기한이 지나 다른 요청이 쥔 점유를 지우지 않는다).
     * 풀기의 실패는 던지지 않는다 — 기한(120초)이 지나면 풀린다. 옛 판 `release(attemptId)`(값을 보지 않는 지움)는 재정의하지 않는다(아무것도 하지 않음)
     */
    override fun release(attemptId: java.util.UUID, token: String) {
        try {
            redis.execute(RELEASE_SCRIPT, listOf("$KEY_PREFIX$attemptId"), token)
        } catch (_: Exception) {
        }
    }
}

/** 채점 제안을 물을 곳이 없음 — 늘 unavailable([StudyService] 의 기본) */
object UnavailableGrader : EscalatePort {
    override val available: Boolean = false
    override val autoEscalation: Boolean = false
    override fun ask(requestId: String, prompt: String, deadline: Instant): EscalateResult = EscalateResult.Refused(EscalateRefusal.UNAVAILABLE)
}
