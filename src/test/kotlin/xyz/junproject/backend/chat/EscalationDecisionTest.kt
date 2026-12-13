package xyz.junproject.backend.chat

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.chat.usecase.AutoEscalationFacts
import xyz.junproject.backend.chat.usecase.AutoEscalationStep
import xyz.junproject.backend.chat.usecase.ButtonRoute
import xyz.junproject.backend.chat.usecase.EscalationCaller
import xyz.junproject.backend.chat.usecase.EscalationDecision
import xyz.junproject.backend.chat.usecase.LlmUnreachable
import xyz.junproject.backend.chat.usecase.LocalAttemptFailure
import xyz.junproject.backend.chat.usecase.NotEscalateReason
import xyz.junproject.backend.chat.usecase.VisitorQuotaResult
import java.io.IOException
import java.time.Duration

/**
 * 넘김의 판정([EscalationDecision]) — 스프링 없이 순수 함수만.
 * 기대값은 판정 자리의 계약(AIG-03 계약 2절의 규칙 표)을 이 파일에서 손으로 다시 적은 [expectedStep] 에서만 온다.
 * - 조건 셋을 차례로 본다: 로컬이 연결 단계에서 실패했는가 → 실행 자리가 자동 넘김을 하는가 → 마감까지 20초 이상 남았는가(정확히 20초면 통과).
 *   하나라도 어긋나면 caller · visitorQuota 가 무엇이든 그 까닭의 NotEscalate 다(둘 이상이면 앞의 까닭).
 * - 셋을 통과하면: caller 를 모르면 AskCaller · 주인은 Escalate · 주소 없는 방문자는 넘기지 않음 ·
 *   주소 있는 방문자는 계수의 답이 없으면 CountVisitor(그 주소) · ALLOWED 면 Escalate · 그 밖의 답이면 넘기지 않음.
 */
class EscalationDecisionTest {
    private val visitorAddress = "203.0.113.7"
    private val twentySeconds = Duration.ofSeconds(20)

    private val localFailures = LocalAttemptFailure.entries
    private val runnerAutoEscalations = listOf(true, false)
    private val remainings = listOf(
        Duration.ofSeconds(170),
        Duration.ofSeconds(20),
        Duration.ofSeconds(20).minusMillis(1),
        Duration.ZERO,
        Duration.ofHours(1).negated(),
    )
    private val callers: List<EscalationCaller?> = listOf(
        null,
        EscalationCaller.Owner,
        EscalationCaller.VisitorWithAddress(visitorAddress),
        EscalationCaller.VisitorWithoutAddress,
    )
    private val visitorQuotas: List<VisitorQuotaResult?> = listOf<VisitorQuotaResult?>(null) + VisitorQuotaResult.entries

    /** 계약 2절의 규칙 표를 그대로 옮긴 것 — 구현을 부르지 않는다 */
    private fun expectedStep(facts: AutoEscalationFacts): AutoEscalationStep {
        if (facts.localFailure != LocalAttemptFailure.NEVER_CONNECTED) return AutoEscalationStep.NotEscalate(NotEscalateReason.MAYBE_CONNECTED)
        if (!facts.runnerAutoEscalation) return AutoEscalationStep.NotEscalate(NotEscalateReason.NO_AUTO_ESCALATION)
        if (facts.remaining < twentySeconds) return AutoEscalationStep.NotEscalate(NotEscalateReason.TOO_LITTLE_TIME)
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

    private fun allFacts(): List<AutoEscalationFacts> =
        localFailures.flatMap { localFailure ->
            runnerAutoEscalations.flatMap { runnerAutoEscalation ->
                remainings.flatMap { remaining ->
                    callers.flatMap { caller ->
                        visitorQuotas.map { visitorQuota ->
                            AutoEscalationFacts(localFailure, runnerAutoEscalation, remaining, caller, visitorQuota)
                        }
                    }
                }
            }
        }

    private fun passingFacts(
        caller: EscalationCaller?,
        visitorQuota: VisitorQuotaResult?,
        remaining: Duration = Duration.ofSeconds(170),
    ) = AutoEscalationFacts(LocalAttemptFailure.NEVER_CONNECTED, true, remaining, caller, visitorQuota)

    private fun notEscalate(reason: NotEscalateReason) = AutoEscalationStep.NotEscalate(reason)

    @Test
    fun `판정의 표 - 입력의 곱 전부가 규칙 표의 기대값과 같다`() {
        val facts = allFacts()
        val countByStep = mutableMapOf<AutoEscalationStep, Int>()
        facts.forEach { fact ->
            val expected = expectedStep(fact)
            assertEquals(expected, EscalationDecision.autoEscalation(fact), "조합: $fact")
            countByStep.merge(expected, 1, Int::plus)
        }

        val quotaCount = visitorQuotas.size
        val closedQuotaCount = VisitorQuotaResult.entries.size - 1
        val passingRemainingCount = 2 // 170초 · 정확히 20초
        assertEquals(2 * 2 * 5 * 4 * quotaCount, facts.size, "돌린 조합의 수")
        assertEquals(1 * 2 * 5 * 4 * quotaCount, countByStep[notEscalate(NotEscalateReason.MAYBE_CONNECTED)])
        assertEquals(1 * 1 * 5 * 4 * quotaCount, countByStep[notEscalate(NotEscalateReason.NO_AUTO_ESCALATION)])
        assertEquals(1 * 1 * 3 * 4 * quotaCount, countByStep[notEscalate(NotEscalateReason.TOO_LITTLE_TIME)])
        assertEquals(passingRemainingCount * quotaCount, countByStep[AutoEscalationStep.AskCaller])
        assertEquals(passingRemainingCount * quotaCount, countByStep[notEscalate(NotEscalateReason.VISITOR_WITHOUT_ADDRESS)])
        assertEquals(passingRemainingCount * 1, countByStep[AutoEscalationStep.CountVisitor(visitorAddress)])
        assertEquals(passingRemainingCount * closedQuotaCount, countByStep[notEscalate(NotEscalateReason.VISITOR_QUOTA_CLOSED)])
        // 주인(계수의 답 전부) + 주소 있는 방문자의 ALLOWED
        assertEquals(passingRemainingCount * (quotaCount + 1), countByStep[AutoEscalationStep.Escalate])
        assertEquals(8, countByStep.size, "결과의 종류: $countByStep")
        NotEscalateReason.entries.forEach { reason ->
            assertTrue((countByStep[notEscalate(reason)] ?: 0) > 0, "한 번도 나오지 않은 까닭: $reason")
        }
    }

    @Test
    fun `조건 셋은 연결 자동 넘김 남은 시간의 차례로 보고 둘 이상 어긋나면 앞의 까닭이다`() {
        val maybeConnected = AutoEscalationFacts(LocalAttemptFailure.MAYBE_CONNECTED, false, Duration.ZERO)
        assertEquals(notEscalate(NotEscalateReason.MAYBE_CONNECTED), EscalationDecision.autoEscalation(maybeConnected))
        assertEquals(notEscalate(NotEscalateReason.MAYBE_CONNECTED), EscalationDecision.autoEscalation(maybeConnected.copy(runnerAutoEscalation = true)))
        assertEquals(notEscalate(NotEscalateReason.MAYBE_CONNECTED), EscalationDecision.autoEscalation(maybeConnected.copy(remaining = Duration.ofSeconds(170))))

        val noAutoEscalation = AutoEscalationFacts(LocalAttemptFailure.NEVER_CONNECTED, false, Duration.ZERO)
        assertEquals(notEscalate(NotEscalateReason.NO_AUTO_ESCALATION), EscalationDecision.autoEscalation(noAutoEscalation))

        val tooLittleTime = AutoEscalationFacts(LocalAttemptFailure.NEVER_CONNECTED, true, Duration.ZERO)
        assertEquals(notEscalate(NotEscalateReason.TOO_LITTLE_TIME), EscalationDecision.autoEscalation(tooLittleTime))
    }

    @Test
    fun `조건이 어긋나면 caller 와 계수의 답이 무엇이든 AskCaller 도 CountVisitor 도 내지 않는다`() {
        val failingConditions = listOf(
            Triple(LocalAttemptFailure.MAYBE_CONNECTED, true, Duration.ofSeconds(170)) to NotEscalateReason.MAYBE_CONNECTED,
            Triple(LocalAttemptFailure.NEVER_CONNECTED, false, Duration.ofSeconds(170)) to NotEscalateReason.NO_AUTO_ESCALATION,
            Triple(LocalAttemptFailure.NEVER_CONNECTED, true, Duration.ofSeconds(20).minusMillis(1)) to NotEscalateReason.TOO_LITTLE_TIME,
        )
        failingConditions.forEach { (condition, reason) ->
            callers.forEach { caller ->
                visitorQuotas.forEach { visitorQuota ->
                    val facts = AutoEscalationFacts(condition.first, condition.second, condition.third, caller, visitorQuota)
                    val step = EscalationDecision.autoEscalation(facts)
                    assertEquals(notEscalate(reason), step, "조합: $facts")
                    assertFalse(step is AutoEscalationStep.AskCaller || step is AutoEscalationStep.CountVisitor, "조합: $facts")
                }
            }
        }
    }

    @Test
    fun `남은 시간이 정확히 20초면 통과하고 1ms 모자라면 넘기지 않는다`() {
        assertEquals(AutoEscalationStep.AskCaller, EscalationDecision.autoEscalation(passingFacts(null, null, remaining = Duration.ofSeconds(20))))
        assertEquals(
            notEscalate(NotEscalateReason.TOO_LITTLE_TIME),
            EscalationDecision.autoEscalation(passingFacts(null, null, remaining = Duration.ofSeconds(20).minusMillis(1))),
        )
        assertEquals(
            notEscalate(NotEscalateReason.TOO_LITTLE_TIME),
            EscalationDecision.autoEscalation(passingFacts(EscalationCaller.Owner, null, remaining = Duration.ofHours(1).negated())),
        )
    }

    @Test
    fun `셋을 통과하고 누가 청했는지 모르면 AskCaller 다`() {
        visitorQuotas.forEach { visitorQuota ->
            assertEquals(AutoEscalationStep.AskCaller, EscalationDecision.autoEscalation(passingFacts(null, visitorQuota)), "계수의 답: $visitorQuota")
        }
    }

    @Test
    fun `주인은 계수의 답이 무엇이든 넘긴다 - 닫힌 답이어도`() {
        visitorQuotas.forEach { visitorQuota ->
            assertEquals(
                AutoEscalationStep.Escalate,
                EscalationDecision.autoEscalation(passingFacts(EscalationCaller.Owner, visitorQuota)),
                "계수의 답: $visitorQuota",
            )
        }
    }

    @Test
    fun `주소를 모르는 방문자는 계수의 답이 ALLOWED 여도 넘기지 않는다`() {
        visitorQuotas.forEach { visitorQuota ->
            assertEquals(
                notEscalate(NotEscalateReason.VISITOR_WITHOUT_ADDRESS),
                EscalationDecision.autoEscalation(passingFacts(EscalationCaller.VisitorWithoutAddress, visitorQuota)),
                "계수의 답: $visitorQuota",
            )
        }
    }

    @Test
    fun `주소 있는 방문자의 계수를 아직 세지 않았으면 CountVisitor 가 받은 주소를 그대로 싣는다`() {
        listOf("203.0.113.7", "198.51.100.23", "2001:db8:1:2::/64").forEach { address ->
            assertEquals(
                AutoEscalationStep.CountVisitor(address),
                EscalationDecision.autoEscalation(passingFacts(EscalationCaller.VisitorWithAddress(address), null)),
                address,
            )
        }
    }

    @Test
    fun `주소 있는 방문자는 계수의 답이 ALLOWED 일 때만 넘긴다`() {
        VisitorQuotaResult.entries.forEach { visitorQuota ->
            val expected = if (visitorQuota == VisitorQuotaResult.ALLOWED) {
                AutoEscalationStep.Escalate
            } else {
                notEscalate(NotEscalateReason.VISITOR_QUOTA_CLOSED)
            }
            assertEquals(
                expected,
                EscalationDecision.autoEscalation(passingFacts(EscalationCaller.VisitorWithAddress(visitorAddress), visitorQuota)),
                "계수의 답: $visitorQuota",
            )
        }
    }

    @Test
    fun `단추는 실행 자리가 있으면 Claude 로 없으면 거절이다`() {
        assertEquals(ButtonRoute.CLAUDE, EscalationDecision.escalateButton(true))
        assertEquals(ButtonRoute.REFUSED_NO_RUNNER, EscalationDecision.escalateButton(false))
    }

    @Test
    fun `청한 사람 - 주인이면 주소와 무관하게 Owner 이고 아니면 주소의 유무로 방문자 둘이다`() {
        assertEquals(EscalationCaller.Owner, EscalationCaller.of(true, null))
        assertEquals(EscalationCaller.Owner, EscalationCaller.of(true, visitorAddress))
        assertEquals(EscalationCaller.VisitorWithAddress(visitorAddress), EscalationCaller.of(false, visitorAddress))
        assertEquals(EscalationCaller.VisitorWithoutAddress, EscalationCaller.of(false, null))
    }

    @Test
    fun `로컬의 실패 - 연결 단계에서 실패했으면 NEVER_CONNECTED 아니면 MAYBE_CONNECTED`() {
        val cause = IOException("connection refused")
        assertEquals(LocalAttemptFailure.NEVER_CONNECTED, LocalAttemptFailure.of(LlmUnreachable(cause, neverConnected = true)))
        assertEquals(LocalAttemptFailure.MAYBE_CONNECTED, LocalAttemptFailure.of(LlmUnreachable(cause, neverConnected = false)))
    }

    @Test
    fun `자동 넘김의 최소 남은 시간은 20초다`() {
        assertEquals(Duration.ofSeconds(20), EscalationDecision.AUTO_ESCALATION_MINIMUM)
    }
}
