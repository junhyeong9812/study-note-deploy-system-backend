package xyz.junproject.backend.study.usecase

import org.springframework.data.redis.core.StringRedisTemplate
import xyz.junproject.backend.chat.usecase.EscalatePort
import xyz.junproject.backend.chat.usecase.EscalateRefusal
import xyz.junproject.backend.chat.usecase.EscalateResult
import xyz.junproject.backend.progress.domain.ReviewSchedule
import xyz.junproject.backend.progress.usecase.SessionAccount
import java.time.Clock
import java.time.Instant

/**
 * 점유 포트의 답(S3b 고침 3 의 4) — 받음 · 거절(남이 쥠) · 장애(Redis 를 쓸 수 없음 — 거절이 아니다:
 * 제안은 표지 줄 없이 503 `unavailable` · manual 이고 장애가 풀리면 다시 부를 수 있다)
 */
enum class GradingAccess { GRANTED, REFUSED, UNAVAILABLE }

/** 한도의 답 — 받음 · 그 사람의 하루 한도 · 주인 아닌 사람 모두의 하루 한도 · 장애(Redis 를 쓸 수 없음 — 부르지 않는다) */
sealed interface QuotaUse {
    /** 이미 셌다 — [counters] 는 올린 수의 키(쓴 날의 것이라 자정을 넘겨 돌려줘도 그날의 수가 준다) */
    data class Granted(val counters: List<String> = emptyList()) : QuotaUse
    data object PersonLimit : QuotaUse
    data object EveryoneLimit : QuotaUse
    data object Unavailable : QuotaUse
}

/**
 * Claude 를 부르기 전의 하루 한도(한국 날짜) — 채점 제안(단계 학습 · 복습을 합쳐)과 로드맵 질문이 저마다 하나씩 갖는다.
 * 로그인한 계정으로만 센다. 채팅 넘김의 방문자 한도(주소)와 따로다
 */
interface GradingQuotaPort {
    /** 하나 쓰기 — [QuotaUse.Granted] 가 아니면 어느 수도 올리지 않았다 */
    fun use(account: SessionAccount): QuotaUse

    /** 하나 돌려주기 — 실행 자리가 부르지 않고 거절했을 때([neverRan]). 던지지 않는다 */
    fun giveBack(used: QuotaUse.Granted)

    companion object {
        /** 한도가 없는 곳 — 늘 닫는다 */
        val CLOSED: GradingQuotaPort = object : GradingQuotaPort {
            override fun use(account: SessionAccount): QuotaUse = QuotaUse.Unavailable
            override fun giveBack(used: QuotaUse.Granted) {}
        }
    }
}

/** 실행 자리가 Claude 를 부르지 않고 거절했다(자리가 참 · 실행 자리의 한도) — 센 수를 돌려주고, 나중에 다시 청할 수 있다 */
val EscalateRefusal.neverRan: Boolean get() = this == EscalateRefusal.BUSY || this == EscalateRefusal.LIMIT_REACHED

/** 하루 한도 — 주인 한 사람 · 그 밖의 한 사람 · 주인 아닌 사람 모두. 모두의 수는 실행 자리의 하루 몫에서 주인의 몫을 뺀 것이다 */
data class QuotaLimits(val owner: Int, val member: Int, val everyMember: Int) {
    companion object {
        /** 실행 자리의 `grading` 하루 몫 300 */
        val GRADING = QuotaLimits(owner = 60, member = 15, everyMember = 240)
        /** 실행 자리의 `roadmap` 하루 몫 40 */
        val ROADMAP = QuotaLimits(owner = 20, member = 3, everyMember = 20)
    }
}

/**
 * Redis 의 계수 — 키 `<앞부분><서울의 날짜>:account:<계정 번호>` 와(주인이 아니면) `<앞부분><날짜>:members`, 만료 이틀.
 * 방문자 번호가 아니라 계정 번호로 센다 — "내 기록 지우기"가 방문자 번호를 새로 만들어도 그날의 수가 남는다.
 * 견줌과 올림을 한 스크립트로 한다 — 두 자리의 요청이 겹쳐도 한도를 넘지 않고, 거절된 요청은 어느 수도 건드리지 않는다
 */
class RedisGradingQuota(
    private val redis: StringRedisTemplate,
    private val clock: Clock,
    private val limits: QuotaLimits = QuotaLimits.GRADING,
    private val keyPrefix: String = KEY_PREFIX,
) : GradingQuotaPort {
    companion object {
        private val log = org.slf4j.LoggerFactory.getLogger(RedisGradingQuota::class.java)
        private const val KEY_PREFIX = "study-grading:"
        private val TIME_TO_LIVE: java.time.Duration = java.time.Duration.ofDays(2)

        /** KEYS 마다의 한도가 같은 차례의 ARGV, 마지막 ARGV 는 만료(초). 걸린 키의 차례(1부터)를, 모두 받으면 0 을 돌려준다 */
        internal val USE_SCRIPT = org.springframework.data.redis.core.script.DefaultRedisScript(
            """
            for index = 1, #KEYS do
              if tonumber(redis.call('GET', KEYS[index]) or '0') >= tonumber(ARGV[index]) then return index end
            end
            for index = 1, #KEYS do
              redis.call('INCR', KEYS[index])
              redis.call('EXPIRE', KEYS[index], ARGV[#KEYS + 1])
            end
            return 0
            """.trimIndent(),
            java.lang.Long::class.java,
        )

        /** 0 아래로는 내리지 않는다 — 만료된 키를 음수로 되살리면 한도가 늘어난다 */
        internal val GIVE_BACK_SCRIPT = org.springframework.data.redis.core.script.DefaultRedisScript(
            """
            for index = 1, #KEYS do
              if tonumber(redis.call('GET', KEYS[index]) or '0') > 0 then redis.call('DECR', KEYS[index]) end
            end
            return 0
            """.trimIndent(),
            java.lang.Long::class.java,
        )
    }

    override fun use(account: SessionAccount): QuotaUse {
        val day = "$keyPrefix${ReviewSchedule.dateOf(clock.instant())}"
        val person = "$day:account:${account.accountId}"
        val counters = if (account.owner) listOf(person) else listOf(person, "$day:members")
        val ceilings = if (account.owner) listOf(limits.owner) else listOf(limits.member, limits.everyMember)
        val reached = try {
            redis.execute(USE_SCRIPT, counters, *(ceilings + TIME_TO_LIVE.seconds).map(Any::toString).toTypedArray())?.toLong()
        } catch (_: Exception) {
            null
        }
        return when (reached) {
            0L -> QuotaUse.Granted(counters)
            1L -> QuotaUse.PersonLimit
            2L -> QuotaUse.EveryoneLimit
            else -> QuotaUse.Unavailable
        }
    }

    override fun giveBack(used: QuotaUse.Granted) {
        try {
            redis.execute(GIVE_BACK_SCRIPT, used.counters)
        } catch (error: Exception) {
            log.warn("claude quota give back failed: {}", error.javaClass.simpleName)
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
