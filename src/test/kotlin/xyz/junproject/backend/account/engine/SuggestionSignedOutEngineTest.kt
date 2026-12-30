package xyz.junproject.backend.account.engine

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertAll
import xyz.junproject.backend.account.engine.ClaudeGateContractBed.Said
import java.util.UUID

/** 제안을 받는 사이(기록의 잠금을 기다리는 동안) 로그인이 끊기면 Claude 를 부르지 않는다 — 요청의 첫머리에 본 계정으로 부르지 않는다 */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SuggestionSignedOutEngineTest {
    private val bed = ClaudeGateContractBed("suggestion_signed_out")

    @AfterAll fun close() = bed.close()
    @BeforeEach fun clear() = bed.clear()

    /** 한 길이 틀려도 다른 길까지 본다 */
    private fun bothFlows(check: (flow: String) -> Unit) = assertAll(listOf("study", "review").map { flow -> { bed.clear(); check(flow) } })

    private fun signedOutWhileWaiting(flow: String, signOut: (accountId: Long) -> Unit): Pair<Long, UUID> {
        val person = bed.member()
        val attempt = if (flow == "study") person.studyAttempt(0) else person.reviewAttempt(0)
        bed.messages(person.cookie)      // 오늘의 방문을 먼저 적어 둔다 — 기다림이 첫머리의 확인이 아니라 기록의 잠금에서 일어나게
        val accountId = bed.database.jdbc.queryForObject("SELECT account_id FROM study_visitor WHERE id = ?", Long::class.java, person.visitorId)!!
        val keysBefore = bed.keys()
        val asked = bed.database.whileHolding("SELECT id FROM study_visitor WHERE id = ${person.visitorId} FOR UPDATE") {
            bed.database.later { bed.suggestion(flow, attempt, person.cookie) }.also { bed.database.rows.awaitBlocked(); signOut(accountId) }
        }
        bed.assertManual(403, "login_required", bed.database.resultOf(asked), flow)
        assertEquals(0, bed.runs, "$flow 의 실행 자리 부름")
        assertEquals(0, bed.storedChecks(attempt), "$flow 의 표지")
        assertEquals(keysBefore, bed.keys(), "$flow 의 한도나 점유가 남았다")
        return bed.database.jdbc.queryForObject("SELECT github_id FROM account WHERE id = ?", Long::class.java, accountId)!! to attempt
    }

    @Test
    fun `기다리는 사이 정지되고 세션이 지워지면 두 길 모두 부르지 않는다`() = bothFlows { flow ->
        signedOutWhileWaiting(flow) { accountId ->
            bed.database.jdbc.update("DELETE FROM account_session WHERE account_id = ?", accountId)
            bed.database.jdbc.update("UPDATE account SET status = 'suspended' WHERE id = ?", accountId)
        }
    }

    @Test
    fun `기다리는 사이 로그아웃하면 두 길 모두 부르지 않고 다시 로그인하면 그 답의 제안을 받는다`() = bothFlows { flow ->
        val (githubId, attempt) = signedOutWhileWaiting(flow) { accountId -> bed.database.jdbc.update("DELETE FROM account_session WHERE account_id = ?", accountId) }
        assertEquals(Said(200, null), bed.said(bed.suggestion(flow, attempt, bed.application.browser().signIn(githubId))), flow)
    }
}
