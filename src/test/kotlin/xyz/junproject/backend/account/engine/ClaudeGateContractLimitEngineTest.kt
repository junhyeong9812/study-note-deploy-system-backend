package xyz.junproject.backend.account.engine

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import xyz.junproject.backend.account.engine.ClaudeGateContractBed.Said

/** 한 사람의 하루 · 모두의 하루 · 주인의 몫(계약 2절 2 · 3 · 5, I47) */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ClaudeGateContractLimitEngineTest {
    private companion object {
        val OK = Said(200, null)
        val PERSONAL = Said(429, "daily_limit")
        val EVERYONE = Said(429, "daily_limit_all")
        const val MEMBER_GRADING = 15
        const val MEMBER_ROADMAP = 3
        const val ALL_ROADMAP = 20
    }

    private val bed = ClaudeGateContractBed("claude_gate_contract_limit")

    @AfterAll fun close() = bed.close()
    @BeforeEach fun clear() = bed.clear()

    private fun members(count: Int) = List(count) { bed.member().withRecord() }
    private fun assertAsked(expected: List<Said>, person: ClaudeGateContractBed.Person, what: String) = assertEquals(expected, expected.map { person.ask() }, what)

    /** 성공이 더 나오지 않을 때까지 차례로 묻는다 — 성공한 수 */
    private fun fill(people: List<ClaudeGateContractBed.Person>): Int = people.sumOf { person -> generateSequence { person.ask() }.takeWhile { it == OK }.count() }

    @Test
    fun `가입자의 채점은 단계 학습과 복습을 합쳐 하루 15번이다`() {
        val person = bed.member()
        val study = (0 until 9).map(person::studyAttempt)
        val review = (20 until 28).map(person::reviewAttempt)
        assertEquals(List(MEMBER_GRADING) { OK }, study.take(8).map { person.suggest(it) } + review.take(7).map { person.reviewSuggest(it) })
        bed.assertManual(429, "daily_limit", bed.suggestion("study", study.last(), person.cookie), "열여섯째 단계 학습")
        bed.assertManual(429, "daily_limit", bed.suggestion("review", review.last(), person.cookie), "열여섯째 복습")
        assertEquals(MEMBER_GRADING, bed.runs)
        // 채점을 다 써도 로드맵은 따로 센다
        assertEquals(OK, person.ask())
    }

    @Test
    fun `가입자의 로드맵은 하루 3번이고 다른 가입자의 몫을 쓰지 않는다`() {
        val (first, second) = members(2)
        assertAsked(List(MEMBER_ROADMAP) { OK } + PERSONAL + PERSONAL, first, "첫 사람")
        assertAsked(List(MEMBER_ROADMAP) { OK } + PERSONAL, second, "둘째 사람")
        assertEquals(2 * MEMBER_ROADMAP, bed.runs)
    }

    @Test
    fun `주인의 채점은 하루 60번이고 로드맵은 20번이다`() {
        val owner = bed.owner().withRecord()
        val attempts = owner.studyAttempts(61)
        assertEquals(List(60) { OK } + PERSONAL, attempts.map { owner.suggest(it) })
        assertAsked(List(20) { OK } + PERSONAL, owner, "로드맵")
        assertEquals(80, bed.runs)
    }

    @Test
    fun `모두의 채점 240번이 차도 주인은 60번을 다 쓰고 걸린 답은 이튿날 다시 청할 수 있다`() {
        val people = List(16) { bed.member() }
        val attempts = people.associateWith { it.studyAttempts(MEMBER_GRADING) }
        val late = bed.member()
        val lateStudy = late.studyAttempt(0)
        val lateReview = late.reviewAttempt(1)
        val owner = bed.owner()
        val owned = owner.studyAttempts(60)
        val used = bed.together(people.map { person -> { attempts.getValue(person).map { person.suggest(it) } } }).flatten()
        assertEquals(mapOf(OK to 240), used.groupingBy { it }.eachCount())
        repeat(2) {
            bed.assertManual(429, "daily_limit_all", bed.suggestion("study", lateStudy, late.cookie), "단계 학습")
            bed.assertManual(429, "daily_limit_all", bed.suggestion("review", lateReview, late.cookie), "복습")
        }
        assertEquals(0, bed.storedChecks(lateStudy) + bed.storedChecks(lateReview), "모두의 한도에 걸린 답에 표지를 남겼다")
        assertEquals(240, bed.runs)
        assertEquals(mapOf(OK to 60), owned.map { owner.suggest(it) }.groupingBy { it }.eachCount())
        ClaudeGateContractClock.set(2, "00:00")
        assertEquals(listOf(OK, OK), listOf(late.suggest(lateStudy), late.reviewSuggest(lateReview)), "이튿날")
    }

    @Test
    fun `모두의 로드맵 20번이 차면 남은 사람은 daily_limit_all 이고 그 거절은 그 사람의 수를 쓰지 않는다`() {
        val people = members(7)
        assertEquals(18, fill(people.take(6)))
        assertAsked(listOf(OK, OK) + List(5) { EVERYONE }, people.last(), "두 번 쓴 사람")
        assertEquals(ALL_ROADMAP, bed.runs)
        assertAsked(List(20) { OK } + PERSONAL, bed.owner().withRecord(), "주인")
    }

    @Test
    fun `주인이 쓴 것과 한 사람의 한도에 걸린 것은 모두의 수에 들지 않는다`() {
        listOf(ClaudeGateContractBed.OWNER, ClaudeGateContractBed.CO_OWNER).forEach { assertAsked(List(20) { OK } + PERSONAL, bed.owner(it).withRecord(), "허용 목록의 $it") }
        val people = members(8)
        assertAsked(List(MEMBER_ROADMAP) { OK } + List(10) { PERSONAL }, people.first(), "넘쳐 묻는 사람")
        assertEquals(ALL_ROADMAP - MEMBER_ROADMAP, fill(people.drop(1)))
        assertEquals(EVERYONE, people.last().ask())
    }

    @Test
    fun `한 사람의 겹친 요청 30개에서 받아들인 수가 한도를 넘지 않고 모자라지도 않는다`() {
        val person = bed.member().withRecord()
        val asked = bed.together(List(30) { { person.ask() } })
        assertEquals(emptySet<Said>(), asked.toSet() - setOf(OK, PERSONAL))
        assertEquals(asked.count { it == OK }, bed.runs)
        assertTrue(bed.runs <= MEMBER_ROADMAP, "받아들인 수 ${bed.runs}")
        fill(listOf(person))
        assertEquals(MEMBER_ROADMAP, bed.runs, "로드맵")

        bed.runner.received.clear()
        val attempts = person.studyAttempts(30)
        val suggested = bed.together(attempts.map { attempt -> { person.suggest(attempt) } })
        assertEquals(emptySet<Said>(), suggested.toSet() - setOf(OK, PERSONAL))
        assertTrue(bed.runs <= MEMBER_GRADING, "받아들인 수 ${bed.runs}")
        attempts.filterIndexed { index, _ -> suggested[index] != OK }.forEach { person.suggest(it) }
        assertEquals(MEMBER_GRADING, bed.runs, "채점")
    }

    @Test
    fun `서른 사람의 겹친 요청에서 받아들인 수가 모두의 한도를 넘지 않고 모자라지도 않는다`() {
        val people = members(30)
        val asked = bed.together(people.map { person -> { person.ask() } })
        assertEquals(emptySet<Said>(), asked.toSet() - setOf(OK, EVERYONE))
        assertEquals(asked.count { it == OK }, bed.runs)
        assertTrue(bed.runs <= ALL_ROADMAP, "받아들인 수 ${bed.runs}")
        fill(people)
        assertEquals(ALL_ROADMAP, bed.runs)
    }

    @Test
    fun `하루는 한국 날짜로 바뀐다`() {
        val person = bed.member().withRecord()
        // 한국의 09:00 은 UTC 의 날짜가 바뀌는 때다
        ClaudeGateContractClock.set(1, "08:59")
        assertAsked(List(MEMBER_ROADMAP) { OK } + PERSONAL, person, "09:00 앞")
        ClaudeGateContractClock.set(1, "09:00")
        assertEquals(PERSONAL, person.ask(), "UTC 의 날짜만 바뀜")
        ClaudeGateContractClock.set(1, "23:59")
        assertEquals(PERSONAL, person.ask(), "자정 앞")
        ClaudeGateContractClock.set(2, "00:00")
        assertAsked(List(MEMBER_ROADMAP) { OK } + PERSONAL, person, "이튿날")
    }
}
