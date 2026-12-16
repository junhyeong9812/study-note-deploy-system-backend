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

/** LLM 서버의 상태([LlmServerStateKeeper] 가 간직한다) — 로그에는 [word] */
enum class LlmServerState(val word: String) { UNKNOWN("unknown"), UP("up"), DOWN("down") }

/** 로컬 모델을 쓰는 곳 — 채팅(위키 · 학습) · 채점 의견 · 검색의 질의 다듬기 */
enum class LocalModelUse { CHAT, QUIZ_OPINION, QUERY_REWRITE }

/** 로컬 모델을 부르기 전의 길 */
enum class LocalRoute {
    /** 로컬을 먼저 시도한다(지금의 길 — 연결 단계에서 실패하면 자동 넘김의 판정으로) */
    LOCAL_FIRST,
    /** 로컬을 시도하지 않고 곧바로 자동 넘김의 판정으로 — 첫 시도의 연결 단계 실패와 같게([LocalAttemptFailure.NEVER_CONNECTED]) 다룬다(채팅 · 채점 의견) */
    SKIP_LOCAL,
    /** 부르지 않는다 — 다듬지 않은 질의로 검색한다(질의 다듬기) */
    SKIP,
}

/** 순수 함수 — 시계 · 계수 · 로그 · 네트워크에 닿지 않는다. 채점 제안(늘 Claude · 따로 세는 한도)은 이 자리에 넣지 않는다 */
object EscalationDecision {
    /** 넘김의 마감까지 이보다 적게 남았으면 넘기지 않는다(정확히 이만큼이면 넘긴다) */
    val AUTO_ESCALATION_MINIMUM: Duration = Duration.ofSeconds(20)

    /** 단추 — 부를 곳([EscalatePort.available])이 있으면 Claude, 없으면 거절 */
    fun escalateButton(runnerAvailable: Boolean): ButtonRoute =
        if (runnerAvailable) ButtonRoute.CLAUDE else ButtonRoute.REFUSED_NO_RUNNER

    /**
     * 로컬 모델을 부르기 전 — 꺼짐이면 기다리지 않는다: 채팅 · 채점 의견은 [LocalRoute.SKIP_LOCAL] · 질의 다듬기는 [LocalRoute.SKIP].
     * 켜짐 · 알 수 없음이면 [LocalRoute.LOCAL_FIRST](상태가 틀렸을 때 · 막 꺼진 순간은 연결 단계의 실패 뒤 넘김이 받친다).
     * "켜져 있지만 바쁨"은 꺼짐이 아니다 — 그것은 상태를 바꾸지 않으므로 여기 오지 않는다
     */
    fun beforeLocal(use: LocalModelUse, llmServer: LlmServerState): LocalRoute = when {
        llmServer != LlmServerState.DOWN -> LocalRoute.LOCAL_FIRST
        use == LocalModelUse.QUERY_REWRITE -> LocalRoute.SKIP
        else -> LocalRoute.SKIP_LOCAL
    }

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
