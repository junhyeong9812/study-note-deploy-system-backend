package xyz.junproject.backend.practice.api

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import xyz.junproject.backend.owner.api.OwnerCookie
import xyz.junproject.backend.owner.domain.OwnerMark
import xyz.junproject.backend.practice.PracticeFixtures
import xyz.junproject.backend.practice.PracticeTestBed
import xyz.junproject.backend.practice.usecase.RunStatus
import xyz.junproject.backend.practice.usecase.PracticeSubmission
import java.util.UUID

/**
 * 주인만(명세 §2 첫 불변식 · §19 "주인 판정이 먼저" · §20 지적 1): 주인의 길 넷 — `GET solution` · `POST submissions` · `GET submissions` ·
 * `GET submissions/{id}` — 은 주인 쿠키가 없거나 서명이 틀리면 403 `owner_only` 이고, 그 응답이 **다른 어떤 검사보다 먼저**다:
 * 없는 문제 · 틀린 경로 · 틀린 JSON · 틀린 번호의 꼴 · 러너가 꺼져 있음 — 모두 **같은 몸**의 403. 러너 · 글 저장소 · 기록을 부르지 않는다.
 */
class PracticeOwnerOnlyTest {
    private val beds = mutableListOf<PracticeTestBed>()
    @AfterEach fun close() = beds.forEach { it.close() }
    private fun bed(runnerUrl: String? = null) = PracticeTestBed(runnerUrl = runnerUrl).also { beds += it }

    /** 주인이 아닌 쿠키의 꼴 — 없음 · 서명 한 글자 · 다른 열쇠 */
    private fun visitors(bed: PracticeTestBed): Map<String, (MockHttpServletRequestBuilder) -> MockHttpServletRequestBuilder> {
        val good = OwnerMark.value(PracticeTestBed.OWNER_SECRET, bed.ownerMade)
        val signature = good.substringAfterLast('.')
        return mapOf(
            "쿠키 없음" to { it },
            "서명 한 글자" to { it.cookie(Cookie(OwnerCookie.NAME, "ow1.${bed.ownerMade}.${signature.dropLast(1)}${if (signature.last() == 'A') 'B' else 'A'}")) },
            "다른 열쇠" to { it.cookie(Cookie(OwnerCookie.NAME, OwnerMark.value("fedcba9876543210fedcba9876543210", bed.ownerMade))) },
            "머리글로 주인이라 함" to { it.header("X-Owner", "true").header("X-Study-Owner", good) },
            "다른 쿠키의 이름" to { it.cookie(Cookie("study_visitor", good)) },
        )
    }

    /** 주인의 길 넷 — 저마다 다른 검사에 걸릴 입력과 함께 */
    private fun ownerRoutes(): Map<String, MockHttpServletRequestBuilder> {
        val json = PracticeTestBed.json
        fun post(body: String) = MockMvcRequestBuilders.post("/api/practice/submissions").contentType("application/json").content(body)
        fun submit(path: String) = json.writeValueAsString(mapOf("path" to path, "files" to listOf(mapOf("path" to "sum.py", "content" to "x = 1\n"))))
        return linkedMapOf(
            "제출 · 맞는 몸" to post(submit(PracticeFixtures.SUM)),
            "제출 · 없는 문제" to post(submit("cs/none/practice/01-none")),
            "제출 · 틀린 경로" to post(submit("../../etc/practice/01-x")),
            "제출 · 틀린 JSON" to post("{not json"),
            "제출 · 모르는 칸" to post("""{"path":"${PracticeFixtures.SUM}","files":[],"tests":[]}"""),
            "제출 · 빈 몸" to post(""),
            "모범 답안 · 맞는 문제" to MockMvcRequestBuilders.get("/api/practice/solution").param("path", PracticeFixtures.SUM),
            "모범 답안 · 없는 문제" to MockMvcRequestBuilders.get("/api/practice/solution").param("path", "cs/none/practice/01-none"),
            "모범 답안 · 틀린 경로" to MockMvcRequestBuilders.get("/api/practice/solution").param("path", "/etc/passwd"),
            "모범 답안 · 경로 없음" to MockMvcRequestBuilders.get("/api/practice/solution"),
            "제출 목록 · 맞는 문제" to MockMvcRequestBuilders.get("/api/practice/submissions").param("path", PracticeFixtures.SUM),
            "제출 목록 · 틀린 경로" to MockMvcRequestBuilders.get("/api/practice/submissions").param("path", "cs/a/../practice/01-x"),
            "한 건 · 있는 번호" to MockMvcRequestBuilders.get("/api/practice/submissions/${KNOWN_ID}"),
            "한 건 · 없는 번호" to MockMvcRequestBuilders.get("/api/practice/submissions/${UUID.randomUUID()}"),
            "한 건 · 틀린 번호의 꼴" to MockMvcRequestBuilders.get("/api/practice/submissions/not-a-number"),
        )
    }

    private fun seed(bed: PracticeTestBed) {
        bed.records.submissions += PracticeSubmission(KNOWN_ID, PracticeFixtures.SUM, PracticeFixtures.HEAD, RunStatus.PASSED, null, emptyList(),
            "", false, emptyList(), emptyList(), emptyList(), 10, "runc", PracticeTestBed.NOW)
        bed.records.calls.clear()
    }

    private fun assertOwnerOnly(response: MockHttpServletResponse, reference: String, what: String) {
        assertEquals(403, response.status, "$what: ${response.contentAsString}")
        assertEquals(reference, response.contentAsString, "$what — 403 의 몸이 다르다(다른 검사의 결과가 섞였다)")
        assertNull(response.getHeader("Set-Cookie"), what)
    }

    @Test
    fun `주인이 아니면 네 길 모두 어떤 입력이든 같은 403 owner_only 이고 러너 글 저장소 기록에 닿지 않는다`() {
        val bed = bed()
        seed(bed)
        val reference = bed.mockMvc.perform(MockMvcRequestBuilders.get("/api/practice/submissions").param("path", PracticeFixtures.SUM)).andReturn().response
        assertEquals(403, reference.status, reference.contentAsString)
        assertEquals("owner_only", bed.errorCode(reference))
        assertEquals(false, bed.body(reference)["success"])

        visitors(bed).forEach { (who, cookie) ->
            ownerRoutes().forEach { (route, request) ->
                assertOwnerOnly(bed.mockMvc.perform(cookie(request)).andReturn().response, reference.contentAsString, "$who · $route")
            }
        }
        assertEquals(0, bed.runner.calls.size, "주인이 아닌데 러너를 불렀다")
        assertEquals(0, bed.source.totalCalls, "주인이 아닌데 글 저장소를 읽었다")
        assertEquals(emptyList<String>(), bed.records.calls, "주인이 아닌데 기록에 닿았다")
    }

    @Test
    fun `러너가 꺼져 있어도 주인이 아니면 같은 403 이다`() {
        val bed = bed(runnerUrl = "")
        val response = bed.submit(owner = false)
        assertEquals(403, response.status, response.contentAsString)
        assertEquals("owner_only", bed.errorCode(response))
        assertEquals(0, bed.source.totalCalls)
    }

    @Test
    fun `몸에 주인이라는 칸을 넣어도 제출되지 않는다`() {
        val bed = bed()
        val response = bed.submit(owner = false, extra = mapOf("owner" to true, "study_owner" to OwnerMark.value(PracticeTestBed.OWNER_SECRET, bed.ownerMade)))
        assertEquals(403, response.status, response.contentAsString)
        assertEquals(0, bed.runner.calls.size)
    }

    @Test
    fun `주인이 아닌 요청의 판정이 로그에 남고 쿠키의 값은 남지 않는다`() {
        val bed = bed()
        val forged = OwnerMark.value("fedcba9876543210fedcba9876543210", bed.ownerMade)
        bed.mockMvc.perform(MockMvcRequestBuilders.get("/api/practice/submissions").param("path", PracticeFixtures.SUM)
            .header("X-Request-Id", "req-practice-forged").cookie(Cookie(OwnerCookie.NAME, forged))).andReturn()
        assertTrue(bed.logs.lines.any { it.contains("req-practice-forged:") && it.contains("owner=false") }, bed.logs.lines.toString())
        assertTrue(bed.logs.lines.none { it.contains(forged.substringAfterLast('.')) }, "쿠키의 서명이 로그에 있다")
    }

    @Test
    fun `주인이면 같은 길이 열린다 - 주인 판정 뒤의 검사가 저마다의 답을 낸다`() {
        val bed = bed()
        seed(bed)
        assertEquals(200, bed.submissions(PracticeFixtures.SUM).status)
        assertEquals(200, bed.submission(KNOWN_ID.toString()).status)
        assertEquals(404, bed.submission(UUID.randomUUID().toString()).status)
        val badId = bed.submission("not-a-number")
        assertTrue(badId.status == 400 || badId.status == 422, "틀린 번호의 꼴은 주인에게 400/422: ${badId.status} ${badId.contentAsString}")
        val badJson = bed.submitRaw("{not json".toByteArray())
        assertEquals(400, badJson.status, badJson.contentAsString)
        assertEquals("invalid_body", bed.errorCode(badJson))
        assertEquals(422, bed.solution("../x/practice/01-a").status)
    }

    companion object {
        val KNOWN_ID: UUID = UUID.fromString("00000000-0000-4000-8000-000000000001")
    }
}
