package xyz.junproject.backend.practice.api

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.practice.PracticeFixtures
import xyz.junproject.backend.practice.PracticeFixtures.MAX
import xyz.junproject.backend.practice.PracticeFixtures.SOLUTION_MARK
import xyz.junproject.backend.practice.PracticeFixtures.SUM
import xyz.junproject.backend.practice.PracticeFixtures.TESTS_MARK
import xyz.junproject.backend.practice.PracticeFixtures.TOPIC
import xyz.junproject.backend.practice.PracticeTestBed
import xyz.junproject.backend.practice.usecase.PracticeSubmission
import xyz.junproject.backend.practice.usecase.RunStatus
import java.util.UUID

/**
 * 방문자에게 새지 않는다(명세 §7 가림 · §19 길의 표 · §20 지적 2 · 6):
 * - `GET problem` 은 방문자에게 `tests` 를 싣지 않고(칸이 없다) 주인에게만 싣는다 · `solution/` 은 어떤 응답에도 없다.
 * - `GET solution` 은 주인 + 그 문제에 제출이 하나라도 있을 때만 — 없으면 409 `no_submission`.
 * - 방문자에게 꼴이 틀린 문제와 없는 문제의 응답이 같다(404 `problem_not_found` · 같은 몸). 주인에게만 422 `problem_invalid` 와 까닭.
 * - `/api/practice` 의 모든 응답에 `Cache-Control: no-store`.
 * - 판(sha)을 응답에 싣는다.
 */
class PracticeReadTest {
    private val bed = PracticeTestBed()
    @AfterEach fun close() = bed.close()

    private fun files(list: Any?): Map<String, String> =
        (list as List<*>).associate { item -> (item as Map<*, *>)["path"] as String to item["content"] as String }

    private fun putSubmission(path: String = SUM) {
        bed.records.submissions += PracticeSubmission(UUID.randomUUID(), path, PracticeFixtures.HEAD, RunStatus.FAILED, null, emptyList(),
            "", false, emptyList(), emptyList(), listOf(), 5, "runc", PracticeTestBed.NOW)
    }

    @Test
    fun `방문자의 문제 읽기는 글 칸 시작 코드 판을 싣고 테스트와 모범 답안은 싣지 않는다`() {
        val response = bed.problem(SUM)
        assertEquals(200, response.status, response.contentAsString)
        val data = bed.data(response)
        assertEquals(SUM, data["path"])
        assertEquals(PracticeFixtures.HEAD, data["content_sha"])
        assertEquals("두 수의 합", data["title"])
        assertEquals("python", data["language"])
        assertEquals("code", data["kind"])
        assertEquals(10, data["time_limit_seconds"])
        assertEquals(String(PracticeFixtures.goodProblem().getValue("problem.md")), data["problem_md"])
        assertEquals(mapOf("sum.py" to String(PracticeFixtures.goodProblem().getValue("starter/sum.py"))), files(data["starter"]))
        assertFalse(data.containsKey("tests"), "방문자에게 tests 칸이 있다: ${data.keys}")
        assertFalse(data.containsKey("solution"), data.keys.toString())
        assertFalse(response.contentAsString.contains(TESTS_MARK), "방문자에게 테스트 코드가 샜다")
        assertFalse(response.contentAsString.contains(SOLUTION_MARK), "모범 답안이 샜다")
    }

    @Test
    fun `주인의 문제 읽기는 테스트를 싣고 모범 답안은 싣지 않는다`() {
        val response = bed.problem(SUM, owner = true)
        assertEquals(200, response.status, response.contentAsString)
        val data = bed.data(response)
        val problem = PracticeFixtures.goodProblem()
        assertEquals(mapOf("test_sum.py" to String(problem.getValue("tests/test_sum.py")), "conftest.py" to String(problem.getValue("tests/conftest.py"))),
            files(data["tests"]))
        assertFalse(response.contentAsString.contains(SOLUTION_MARK), "주인이라도 문제 읽기에 모범 답안이 샜다")
    }

    @Test
    fun `목록은 누구에게나 경로 제목 언어 종류 시간 상한을 싣고 테스트 모범 답안 글을 싣지 않는다`() {
        listOf(false, true).forEach { owner ->
            val response = bed.problems(TOPIC, owner)
            assertEquals(200, response.status, response.contentAsString)
            val data = bed.data(response)
            assertEquals(TOPIC, data["topic"])
            assertEquals(PracticeFixtures.HEAD, data["content_sha"])
            assertEquals(listOf(
                mapOf("path" to SUM, "title" to "두 수의 합", "language" to "python", "kind" to "code", "time_limit_seconds" to 10),
                mapOf("path" to MAX, "title" to "가장 큰 수", "language" to "python", "kind" to "code", "time_limit_seconds" to 20),
            ), data["problems"])
            listOf(TESTS_MARK, SOLUTION_MARK, PracticeFixtures.PROBLEM_MARK).forEach { assertFalse(response.contentAsString.contains(it), it) }
        }
    }

    @Test
    fun `문제가 없는 주제는 빈 목록이다`() {
        val response = bed.problems(PracticeFixtures.EMPTY_TOPIC)
        assertEquals(200, response.status, response.contentAsString)
        assertEquals(emptyList<Any>(), bed.data(response)["problems"])
    }

    @Test
    fun `모범 답안은 제출이 없으면 409 no_submission 이고 있으면 그 판의 solution 을 싣는다`() {
        val none = bed.solution(SUM)
        assertEquals(409, none.status, none.contentAsString)
        assertEquals("no_submission", bed.errorCode(none))
        assertFalse(none.contentAsString.contains(SOLUTION_MARK))

        putSubmission(path = MAX)   // 다른 문제의 제출은 이 문제의 제출이 아니다
        assertEquals(409, bed.solution(SUM).status)

        putSubmission()
        val response = bed.solution(SUM)
        assertEquals(200, response.status, response.contentAsString)
        val data = bed.data(response)
        assertEquals(SUM, data["path"])
        assertEquals(PracticeFixtures.HEAD, data["content_sha"])
        assertEquals(mapOf("sum.py" to String(PracticeFixtures.goodProblem().getValue("solution/sum.py"))), files(data["files"]))
    }

    @Test
    fun `모범 답안의 기록을 읽지 못하면 503 이고 모범 답안을 싣지 않는다`() {
        putSubmission()
        bed.records.failing += "hasSubmission"
        val response = bed.solution(SUM)
        assertEquals(503, response.status, response.contentAsString)
        assertFalse(response.contentAsString.contains(SOLUTION_MARK))
    }

    @Test
    fun `방문자에게 꼴이 틀린 문제는 없는 문제와 같은 404 이고 주인에게만 422 problem_invalid 와 까닭이다`() {
        val broken = "$TOPIC/practice/03-broken"
        bed.source.putProblem(broken, PracticeFixtures.goodProblem().also { it.remove("tests/test_sum.py"); it.remove("tests/conftest.py") })
        val missing = bed.problem("$TOPIC/practice/09-missing")
        assertEquals(404, missing.status, missing.contentAsString)
        assertEquals("problem_not_found", bed.errorCode(missing))
        val visitor = bed.problem(broken)
        assertEquals(missing.status, visitor.status)
        assertEquals(missing.contentAsString, visitor.contentAsString, "방문자에게 꼴이 틀린 문제를 알려 주었다")

        val owner = bed.problem(broken, owner = true)
        assertEquals(422, owner.status, owner.contentAsString)
        assertEquals("problem_invalid", bed.errorCode(owner))
        assertTrue((bed.errorDetail(owner) as? String)?.isNotBlank() == true, "까닭이 없다: ${owner.contentAsString}")
        assertEquals(404, bed.problem("$TOPIC/practice/09-missing", owner = true).status)
    }

    @Test
    fun `글 저장소를 읽지 못하면 503 이다 - 없음과 장애를 가른다`() {
        bed.source.failing = true
        listOf(bed.problem(SUM), bed.problems(TOPIC), bed.problem(SUM, owner = true)).forEach { response ->
            assertEquals(503, response.status, response.contentAsString)
            assertEquals("content_unavailable", bed.errorCode(response))
        }
    }

    @Test
    fun `글 저장소가 꼴이 틀린 판을 주면 그 판으로 읽지 않고 503 이다`() {
        bed.source.reportedHead = "HEAD"
        val response = bed.problem(SUM)
        assertEquals(503, response.status, response.contentAsString)
        assertEquals(0, bed.source.listCalls.size, "꼴이 틀린 판으로 읽었다")
    }

    @Test
    fun `실습 경로의 모든 응답에 Cache-Control no-store 가 있다`() {
        putSubmission()
        val responses = mapOf(
            "목록" to bed.problems(TOPIC), "목록 422" to bed.problems("../x"), "문제 방문자" to bed.problem(SUM), "문제 주인" to bed.problem(SUM, owner = true),
            "문제 404" to bed.problem("$TOPIC/practice/09-missing"), "문제 422" to bed.problem("a/../practice/01-x"),
            "모범 답안" to bed.solution(SUM), "모범 답안 409" to bed.solution(MAX), "모범 답안 403" to bed.solution(SUM, owner = false),
            "제출 목록" to bed.submissions(SUM), "제출 목록 403" to bed.submissions(SUM, owner = false),
            "한 건 404" to bed.submission(UUID.randomUUID().toString()), "한 건 403" to bed.submission(UUID.randomUUID().toString(), owner = false),
            "제출 200" to bed.submit(), "제출 403" to bed.submit(owner = false), "제출 400" to bed.submitRaw("{".toByteArray()),
        )
        responses.forEach { (what, response) ->
            assertTrue(response.getHeader("Cache-Control")?.contains("no-store") == true, "$what(${response.status}): Cache-Control=${response.getHeader("Cache-Control")}")
        }
        bed.source.failing = true
        assertTrue(bed.problem(SUM).getHeader("Cache-Control")?.contains("no-store") == true, "503 에 no-store 가 없다")
    }

    @Test
    fun `실제 문제 둘은 시간 상한이 45초를 넘어 실습으로 뜨지 않고 45초로 고친 사본은 맞는 꼴이다`() {
        val real = PracticeFixtures.realProblems()
        real.forEach { (path, bytes) -> bed.source.put(path, bytes) }
        listOf(PracticeFixtures.REAL_BINARY_SEARCH, PracticeFixtures.REAL_LRU).forEach { problem ->
            // 사본 그대로(60초 · 120초) — §19 "45초까지만"
            val asIs = bed.problem(problem, owner = true)
            assertEquals(422, asIs.status, "$problem: ${asIs.contentAsString}")
            assertEquals("problem_invalid", bed.errorCode(asIs))
            assertEquals(emptyList<Any>(), bed.data(bed.problems(problem.substringBefore("/practice/")))["problems"])

            val json = String(real.getValue("$problem/practice.json")).replace(Regex("\"time_limit_seconds\": *[0-9]+"), "\"time_limit_seconds\": 45")
            bed.source.put("$problem/practice.json", json.toByteArray())
            val fixed = bed.problem(problem, owner = true)
            assertEquals(200, fixed.status, "$problem: ${fixed.contentAsString}")
            val data = bed.data(fixed)
            val starter = files(data["starter"])
            val tests = files(data["tests"])
            assertEquals(real.filterKeys { it.startsWith("$problem/starter/") }.map { (k, v) -> k.removePrefix("$problem/starter/") to String(v) }.toMap(), starter)
            assertEquals(real.filterKeys { it.startsWith("$problem/tests/") }.map { (k, v) -> k.removePrefix("$problem/tests/") to String(v) }.toMap(), tests)
            assertEquals(String(real.getValue("$problem/problem.md")), data["problem_md"])
            val visitor = bed.problem(problem)
            assertFalse(bed.data(visitor).containsKey("tests"))
        }
    }
}
