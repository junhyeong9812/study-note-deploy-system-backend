package xyz.junproject.backend.chat.usecase

import java.time.Duration

/** 로컬 모델의 시도가 닿지 못한 모양 — 넘김의 판정에 오는 것만(답했거나 오류 사건으로 끝난 시도는 오지 않는다) */
enum class LocalAttemptFailure {
    /** 첫 시도가 연결 단계에서 실패했다 — 서버가 요청을 받지 못했다([LlmUnreachable.neverConnected] 참) */
    NEVER_CONNECTED,
    /** 서버가 요청을 받았을 수 있다 */
    MAYBE_CONNECTED;

    companion object {
        fun of(unreachable: LlmUnreachable): LocalAttemptFailure =
            if (unreachable.neverConnected) NEVER_CONNECTED else MAYBE_CONNECTED
    }
}

/** 넘김을 청한 사람 — 주인 판정 · 주소의 정규화는 부르는 쪽이 이미 했다 */
sealed interface EscalationCaller {
    data object Owner : EscalationCaller
    data class VisitorWithAddress(val visitorAddress: String) : EscalationCaller
    data object VisitorWithoutAddress : EscalationCaller

    companion object {
        /** 주인이면 주소와 무관하게 [Owner] */
        fun of(owner: Boolean, visitorAddress: String?): EscalationCaller = when {
            owner -> Owner
            visitorAddress == null -> VisitorWithoutAddress
            else -> VisitorWithAddress(visitorAddress)
        }
    }
}

/** 자동 넘김의 재료 — 로컬이 실패한 뒤 한 번 만들고, 판정이 더 묻는 것(caller · visitorQuota)만 copy 로 채워 다시 넣는다(remaining 을 다시 재지 않는다) */
data class AutoEscalationFacts(
    val localFailure: LocalAttemptFailure,
    /** [EscalatePort.autoEscalation] — 단추의 [EscalatePort.available] 과 따로 */
    val runnerAutoEscalation: Boolean,
    /** 넘김의 마감까지 남은 시간(음수 가능) */
    val remaining: Duration,
    /** 아직 모르면 null(채점 의견은 주인을 게으르게 판정한다) */
    val caller: EscalationCaller? = null,
    /** 계수의 답 — 아직 세지 않았으면 null. 계수가 던졌으면 부르는 쪽이 COUNTER_UNAVAILABLE 로 넣는다 */
    val visitorQuota: VisitorQuotaResult? = null,
)

sealed interface AutoEscalationStep {
    data class NotEscalate(val reason: NotEscalateReason) : AutoEscalationStep
    /** 조건 셋이 맞았다 — 누가 청했는지 넣어 다시 불러 달라(이때만 주인을 판정한다) */
    data object AskCaller : AutoEscalationStep
    /** 이 주소로 계수를 한 번 세고(되돌리지 않는다) 그 답을 넣어 다시 불러 달라 */
    data class CountVisitor(val visitorAddress: String) : AutoEscalationStep
    data object Escalate : AutoEscalationStep
}

enum class NotEscalateReason { MAYBE_CONNECTED, NO_AUTO_ESCALATION, TOO_LITTLE_TIME, VISITOR_WITHOUT_ADDRESS, VISITOR_QUOTA_CLOSED }

enum class ButtonRoute { CLAUDE, REFUSED_NO_RUNNER }

/** 순수 함수 — 시계 · 계수 · 로그 · 네트워크에 닿지 않는다. 채점 제안(늘 Claude · 따로 세는 한도)은 이 자리에 넣지 않는다 */
object EscalationDecision {
    /** 넘김의 마감까지 이보다 적게 남았으면 넘기지 않는다(정확히 이만큼이면 넘긴다) */
    val AUTO_ESCALATION_MINIMUM: Duration = Duration.ofSeconds(20)

    /** 단추 — 부를 곳([EscalatePort.available])이 있으면 Claude, 없으면 거절 */
    fun escalateButton(runnerAvailable: Boolean): ButtonRoute =
        if (runnerAvailable) ButtonRoute.CLAUDE else ButtonRoute.REFUSED_NO_RUNNER

    /**
     * 자동 넘김 — 조건 셋(첫 시도의 연결 단계 실패 · 자동 넘김을 할 수 있는 곳 · 남은 시간)을 먼저 보고, 셋이 맞은 뒤에만
     * 누가 청했는지([AutoEscalationStep.AskCaller]) · 방문자의 계수([AutoEscalationStep.CountVisitor])를 묻는다
     */
    fun autoEscalation(facts: AutoEscalationFacts): AutoEscalationStep {
        if (facts.localFailure != LocalAttemptFailure.NEVER_CONNECTED) return AutoEscalationStep.NotEscalate(NotEscalateReason.MAYBE_CONNECTED)
        if (!facts.runnerAutoEscalation) return AutoEscalationStep.NotEscalate(NotEscalateReason.NO_AUTO_ESCALATION)
        if (facts.remaining < AUTO_ESCALATION_MINIMUM) return AutoEscalationStep.NotEscalate(NotEscalateReason.TOO_LITTLE_TIME)
        return when (val caller = facts.caller) {
            null -> AutoEscalationStep.AskCaller
            EscalationCaller.Owner -> AutoEscalationStep.Escalate
            EscalationCaller.VisitorWithoutAddress -> AutoEscalationStep.NotEscalate(NotEscalateReason.VISITOR_WITHOUT_ADDRESS)
            is EscalationCaller.VisitorWithAddress -> when (facts.visitorQuota) {
                null -> AutoEscalationStep.CountVisitor(caller.visitorAddress)
                VisitorQuotaResult.ALLOWED -> AutoEscalationStep.Escalate
                else -> AutoEscalationStep.NotEscalate(NotEscalateReason.VISITOR_QUOTA_CLOSED)
            }
        }
    }
}
