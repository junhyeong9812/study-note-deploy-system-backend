package xyz.junproject.backend.account.engine

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import xyz.junproject.backend.account.SignupApplication
import xyz.junproject.backend.account.engine.ClaudeGateContractBed.Said
import java.util.UUID

/** 살아 있는 계정 세션이 없는 요청은 실행 자리에 닿지 않는다(계약 2절 1 · 6, I46) */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ClaudeGateContractLoginEngineTest {
    private companion object {
        val LOGIN_REQUIRED = Said(401, "login_required")
        /** 세션이 듣지 않으면 그 시도의 주인인지도 알 수 없다 — 확정 중이 아니라는 거절도 맞다 */
        val NOT_SUGGESTED = setOf(Said(403, "login_required"), Said(409, "not_current"))
    }

    private val bed = ClaudeGateContractBed("claude_gate_contract_login")

    @AfterAll fun close() = bed.close()
    @BeforeEach fun clear() = bed.clear()

    /** [work] 가 실행 자리에 닿지 않고 Redis 에 수 · 점유를, DB 에 제안의 줄을 남기지 않는다 */
    private fun assertUntouched(what: String, work: () -> Unit) {
        val keys = bed.keys()
        val runs = bed.runs
        val checks = bed.database.count("SELECT count(*) FROM study_element_check")
        work()
        assertEquals(runs, bed.runs, "$what: 실행 자리에 닿았다")
        assertEquals(emptySet<String>(), bed.keys() - keys, "$what: 수나 점유를 남겼다")
        assertEquals(checks, bed.database.count("SELECT count(*) FROM study_element_check"), "$what: 제안의 줄을 남겼다")
    }

    @Test
    fun `로그인한 가입자와 주인은 세 길 모두에서 Claude 를 부른다`() {
        listOf("가입자" to bed.member(), "주인" to bed.owner()).forEach { (who, person) ->
            bed.runner.received.clear()
            val study = person.studyAttempt(1)
            val review = person.reviewAttempt(2)
            listOf("study" to study, "review" to review).forEach { (flow, attempt) ->
                val elements = bed.suggestionIn(bed.suggestion(flow, attempt, person.cookie), attempt)?.get("elements") as List<*>?
                assertEquals(3, elements?.size, "$who $flow")
            }
            assertEquals(Said(200, null), person.ask(), who)
            assertEquals(listOf<Any?>("grading", "grading", "roadmap"), bed.runner.received.map { it.purpose }, who)
        }
    }

    @Test
    fun `익명 방문자의 제안은 두 길 모두 403 login_required 이고 아무것도 남기지 않는다`() {
        val person = bed.anonymous()
        listOf("study" to person.studyAttempt(1), "review" to person.reviewAttempt(2)).forEach { (flow, attempt) ->
            assertUntouched(flow) { repeat(2) { bed.assertManual(403, "login_required", bed.suggestion(flow, attempt, person.cookie), flow) } }
        }
    }

    @Test
    fun `익명 방문자의 로드맵 질문은 기록이 있어도 없어도 401 login_required 이고 대화 읽기는 된다`() {
        val recorded = bed.anonymous()
        assertUntouched("로드맵") {
            assertEquals(LOGIN_REQUIRED, recorded.ask(), "기록이 있는 익명")
            assertEquals(LOGIN_REQUIRED, bed.said(bed.question(null)), "쿠키가 없음")
        }
        assertEquals("loaded", SignupApplication.dataOf(bed.messages(recorded.cookie))["progress"])
        assertEquals("none", SignupApplication.dataOf(bed.messages(null))["progress"])
    }

    @Test
    fun `만료된 세션과 정지된 계정은 세 길 모두에서 부르지 않는다`() {
        val expired = bed.member()
        val suspended = bed.member()
        val attempts = listOf(expired, suspended).associateWith { it.withRecord().studyAttempt(1) to it.reviewAttempt(2) }
        bed.database.jdbc.update("UPDATE account_session SET expires_at = now() - interval '1 second' WHERE visitor_id = ?", expired.visitorId)
        bed.database.jdbc.update("UPDATE account SET status = 'suspended' WHERE id = (SELECT account_id FROM study_visitor WHERE id = ?)", suspended.visitorId)
        listOf("만료" to expired, "정지" to suspended).forEach { (what, person) ->
            val (study, review) = attempts.getValue(person)
            assertUntouched(what) {
                assertTrue(person.suggest(study) in NOT_SUGGESTED, "$what 단계 학습")
                assertTrue(person.reviewSuggest(review) in NOT_SUGGESTED, "$what 복습")
                assertEquals(LOGIN_REQUIRED, person.ask(), "$what 로드맵")
            }
        }
    }

    @Test
    fun `로그인 기능이 꺼져 있으면 익명도 앞서 만든 세션도 부르지 못한다`() {
        val anonymous = bed.anonymous()
        val member = bed.member().withRecord()
        val anonymousAttempts = anonymous.studyAttempt(1) to anonymous.reviewAttempt(2)
        val memberAttempts = member.studyAttempt(1) to member.reviewAttempt(2)
        assertUntouched("로그인 꺼짐") {
            assertEquals(Said(403, "login_required"), anonymous.suggest(anonymousAttempts.first, bed.loginOff))
            assertEquals(Said(403, "login_required"), anonymous.reviewSuggest(anonymousAttempts.second, bed.loginOff))
            assertTrue(member.suggest(memberAttempts.first, bed.loginOff) in NOT_SUGGESTED)
            assertTrue(member.reviewSuggest(memberAttempts.second, bed.loginOff) in NOT_SUGGESTED)
            listOf(anonymous, member).forEach { assertEquals(LOGIN_REQUIRED, it.ask(bed.loginOff)) }
        }
    }

    @Test
    fun `이미 저장된 제안은 로그인하지 않아도 그대로 돌려준다`() {
        val person = bed.anonymous()
        val stored = listOf("study" to person.studyAttempt(1), "review" to person.reviewAttempt(2))
        val marked = listOf("study" to person.studyAttempt(3), "review" to person.reviewAttempt(4))
        stored.forEach { bed.store(it.second, marker = false) }
        marked.forEach { bed.store(it.second, marker = true) }
        assertUntouched("저장된 제안") {
            stored.forEach { (flow, attempt) -> assertEquals(3, (bed.suggestionIn(bed.suggestion(flow, attempt, person.cookie), attempt)?.get("elements") as List<*>?)?.size, flow) }
            marked.forEach { (flow, attempt) -> assertEquals(mapOf("manual" to true), bed.suggestionIn(bed.suggestion(flow, attempt, person.cookie), attempt), flow) }
        }
    }

    @Test
    fun `꼴이 틀린 요청과 확정 중이 아닌 질문의 거절이 로그인보다 앞선다`() {
        val person = bed.anonymous()
        val confirmed = listOf("study" to person.studyAttempt(1), "review" to person.reviewAttempt(2))
        confirmed.forEach { bed.database.rows.grade(it.second, 1) }
        assertUntouched("앞선 거절") {
            confirmed.forEach { (flow, attempt) -> assertEquals(Said(409, "not_current"), bed.said(bed.suggestion(flow, attempt, person.cookie)), "$flow 확정한 답") }
            listOf("study", "review").forEach { flow ->
                assertEquals(Said(409, "not_current"), bed.said(bed.suggestion(flow, UUID.randomUUID(), person.cookie)), "$flow 모르는 답")
                assertEquals(Said(422, "invalid_request"), bed.said(bed.suggestion(flow, "not-a-uuid", person.cookie)), "$flow 틀린 번호")
            }
            listOf("", "   ", "가".repeat(1_001), null, 7).forEach { assertEquals(Said(422, "invalid_request"), bed.said(bed.question(person.cookie, it)), "로드맵 $it") }
        }
        assertEquals(Said(409, "no_record"), bed.member().ask(), "로그인했지만 기록이 없음")
    }

    @Test
    fun `거절된 익명의 답은 로그인하면 곧바로 제안을 받는다`() {
        val person = bed.anonymous()
        val attempts = listOf("study" to person.studyAttempt(1), "review" to person.reviewAttempt(2))
        attempts.forEach { (flow, attempt) -> assertEquals(Said(403, "login_required"), bed.said(bed.suggestion(flow, attempt, person.cookie)), flow) }
        bed.database.account(8_999, "approved")
        val session = bed.application.browser(person.cookie).signIn(8_999)
        attempts.forEach { (flow, attempt) ->
            assertEquals(3, (bed.suggestionIn(bed.suggestion(flow, attempt, session), attempt)?.get("elements") as List<*>?)?.size, flow)
        }
        assertEquals(2, bed.runs)
    }

    @Test
    fun `Redis 를 쓸 수 없으면 로그인했어도 부르지 않고 503 이며 표지를 남기지 않는다`() {
        val person = bed.member().withRecord()
        val study = person.studyAttempt(1)
        val review = person.reviewAttempt(2)
        assertUntouched("Redis 장애") {
            bed.assertManual(503, "unavailable", bed.suggestion("study", study, person.cookie, bed.withoutRedis), "단계 학습")
            bed.assertManual(503, "unavailable", bed.suggestion("review", review, person.cookie, bed.withoutRedis), "복습")
            assertEquals(Said(503, "storage_unavailable"), person.ask(bed.withoutRedis))
        }
        assertEquals(Said(200, null), person.suggest(study), "장애가 풀림")
    }
}
