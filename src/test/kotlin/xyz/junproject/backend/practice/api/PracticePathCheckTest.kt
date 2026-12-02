package xyz.junproject.backend.practice.api

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.practice.PracticeFixtures
import xyz.junproject.backend.practice.PracticeFixtures.SUM
import xyz.junproject.backend.practice.PracticeFixtures.TOPIC
import xyz.junproject.backend.practice.PracticeTestBed

/**
 * 문제 폴더 밖을 읽지 않는다 — 경로의 검사(명세 §19 "경로의 검사" · §20 지적 3 · 4):
 * 문제 폴더 = `<조각>/…/practice/<두 자리 번호>-<이름>` · 조각은 `[A-Za-z0-9._-]` · `.` 으로 시작하지 않음 · `..` · 빈 조각 · 절대 경로 · `.git` 없음 ·
 * 400자까지 · `practice` 는 정확히 한 번 끝에서 둘째. 틀리면 422 `invalid_path` 이고 **글 저장소를 읽지 않는다**(판을 굳히는 것조차).
 * 숨긴 주제(`docs/…` · `templates/…`) 아래는 그 판에 있어도 404 `problem_not_found`. `topic` 도 같은 조각 규칙(숨긴 주제는 없는 주제와 같은 빈 목록).
 */
class PracticePathCheckTest {
    private val bed = PracticeTestBed()
    @AfterEach fun close() = bed.close()

    /** 문제 경로로 틀린 것 — (설명, 경로) */
    private val badProblemPaths = listOf(
        "상위로" to "cs/../practice/01-sum",
        "중간의 상위로" to "$TOPIC/practice/../practice/01-sum",
        "끝의 상위로" to "$TOPIC/practice/..",
        "절대 경로" to "/$SUM",
        "인코딩된 빗금" to "cs%2Falgorithm/practice/01-sum",
        "역슬래시" to "cs\\algorithm\\01-sample/practice/01-sum",
        ".git" to "cs/.git/practice/01-sum",
        ".git 만" to ".git/practice/01-sum",
        "점으로 시작" to "cs/.hidden/practice/01-sum",
        "점 조각" to "cs/./practice/01-sum",
        "빈 조각" to "cs//practice/01-sum",
        "끝의 빗금" to "$SUM/",
        "처음의 빗금 둘" to "//$SUM",
        "빈 경로" to "",
        "practice 가 없다" to "cs/algorithm/01-sample/01-sum",
        "practice 가 끝" to "$TOPIC/practice",
        "practice 가 둘" to "cs/practice/x/practice/01-sum",
        "practice 가 끝에서 셋째" to "$TOPIC/practice/01-sum/starter",
        "주제 없이 practice" to "practice/01-sum",
        "번호가 한 자리" to "$TOPIC/practice/1-sum",
        "번호가 세 자리" to "$TOPIC/practice/001-sum",
        "이름에 대문자" to "$TOPIC/practice/01-Sum",
        "이름 없음" to "$TOPIC/practice/01-",
        "판 지정자 HEAD:" to "HEAD:$SUM",
        "판 지정자 @{" to "cs/algorithm@{1}/practice/01-sum",
        "판 지정자 ^" to "cs/algorithm^/practice/01-sum",
        "판 지정자 ~" to "cs/algorithm~1/practice/01-sum",
        "글로브" to "cs/*/practice/01-sum",
        "콜론" to "cs/a:b/practice/01-sum",
        "널 문자" to "cs/algo\u0000/practice/01-sum",
        "줄바꿈" to "cs/algo\n/practice/01-sum",
        "공백" to "cs/algo rithm/practice/01-sum",
        "한글" to "cs/알고리즘/practice/01-sum",
        "401자" to "c".repeat(401 - "/practice/01-sum".length) + "/practice/01-sum",
    )

    @Test
    fun `틀린 문제 경로는 누구에게나 422 invalid_path 이고 글 저장소를 읽지 않는다`() {
        badProblemPaths.forEach { (what, path) ->
            listOf(false, true).forEach { owner ->
                val response = bed.problem(path, owner)
                assertEquals(422, response.status, "$what($path) owner=$owner: ${response.contentAsString}")
                assertEquals("invalid_path", bed.errorCode(response), "$what owner=$owner")
            }
            assertEquals(422, bed.solution(path).status, "모범 답안 · $what")
            assertEquals(422, bed.submissions(path).status, "제출 목록 · $what")
            val submitted = bed.submit(path = path)
            assertEquals(422, submitted.status, "제출 · $what: ${submitted.contentAsString}")
            assertEquals("invalid_path", bed.errorCode(submitted), "제출 · $what")
        }
        assertEquals(0, bed.source.totalCalls, "틀린 경로로 글 저장소를 읽었다: ${bed.source.listCalls}")
        assertEquals(0, bed.runner.calls.size)
        assertFalse(bed.records.calls.contains("submissionsOf") || bed.records.calls.contains("hasSubmission"), bed.records.calls.toString())
    }

    @Test
    fun `400자인 경로는 꼴이 맞다 - 없으면 404 다`() {
        val path = "c".repeat(400 - "/practice/01-sum".length) + "/practice/01-sum"
        assertEquals(400, path.length)
        val response = bed.problem(path)
        assertEquals(404, response.status, response.contentAsString)
        assertEquals("problem_not_found", bed.errorCode(response))
    }

    @Test
    fun `점이나 하이픈을 품은 조각은 꼴이 맞다`() {
        val path = "cs/a.b-c_d/practice/07-x-y"
        bed.source.putProblem(path, PracticeFixtures.goodProblem())
        assertEquals(200, bed.problem(path).status)
    }

    @Test
    fun `숨긴 주제 아래의 문제는 그 판에 있어도 누구에게나 404 다`() {
        listOf("docs/plans/practice/01-sum", "templates/practice/01-sum", "docs/practice/01-sum").forEach { path ->
            bed.source.putProblem(path, PracticeFixtures.goodProblem())
            listOf(false, true).forEach { owner ->
                val response = bed.problem(path, owner)
                assertEquals(404, response.status, "$path owner=$owner: ${response.contentAsString}")
                assertEquals("problem_not_found", bed.errorCode(response))
                assertFalse(response.contentAsString.contains(PracticeFixtures.STARTER_MARK))
            }
            assertEquals(404, bed.solution(path).status, path)
            val submitted = bed.submit(path = path)
            assertEquals(404, submitted.status, "제출 · $path: ${submitted.contentAsString}")
        }
        assertEquals(0, bed.runner.calls.size, "숨긴 주제의 문제를 러너에 보냈다")
        assertTrue(bed.source.blobReads.isEmpty(), "숨긴 주제의 파일을 읽었다")
    }

    @Test
    fun `숨긴 주제의 목록은 없는 주제와 같은 빈 목록이다`() {
        bed.source.putProblem("docs/plans/practice/01-sum", PracticeFixtures.goodProblem())
        val hidden = bed.problems("docs/plans")
        val none = bed.problems("cs/nothing-here")
        assertEquals(200, hidden.status, hidden.contentAsString)
        assertEquals(emptyList<Any>(), bed.data(hidden)["problems"])
        assertEquals(bed.data(none)["problems"], bed.data(hidden)["problems"])
        assertFalse(hidden.contentAsString.contains("01-sum"))
    }

    @Test
    fun `topic 도 같은 조각 규칙이다`() {
        val badTopics = listOf(
            "..", "cs/..", "/cs", "cs//algorithm", "cs/", "cs/.git", ".git", "cs/.hidden", "cs%2Falgorithm", "cs\\algorithm", "HEAD:cs",
            "cs@{1}", "cs^", "cs\u0000", "cs/a b", "", "c".repeat(401),
            // 주제에 practice 조각이 있으면 그 아래의 문제 경로는 practice 가 둘이 된다
            "$TOPIC/practice", "cs/practice/x",
        )
        badTopics.forEach { topic ->
            val response = bed.problems(topic)
            assertEquals(422, response.status, "topic=$topic: ${response.contentAsString}")
            assertEquals("invalid_path", bed.errorCode(response), topic)
        }
        assertEquals(0, bed.source.totalCalls, "틀린 주제로 글 저장소를 읽었다: ${bed.source.listCalls}")
        assertEquals(422, bed.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/practice/problems"), false).status, "topic 없음")
    }

    @Test
    fun `글 저장소는 경로의 글자를 판 지정자로 받지 않고 굳힌 판과 폴더로만 읽는다`() {
        assertEquals(200, bed.problem(SUM).status)
        assertEquals(1, bed.source.currentCommitCalls)
        assertEquals(listOf(PracticeFixtures.HEAD to SUM), bed.source.listCalls.toList(), "문제 폴더 밖을 읽었다")
        assertEquals(200, bed.problems(TOPIC).status)
        assertEquals("$TOPIC/practice", bed.source.listCalls.last().second, "목록은 주제의 practice 폴더만 읽는다")
        assertTrue(bed.source.listCalls.all { it.first == PracticeFixtures.HEAD })
    }

    @Test
    fun `요청 중에 판이 움직여도 한 판에서 읽고 그 판을 싣는다`() {
        val newer = PracticeFixtures.goodProblem().also { it["starter/sum.py"] = "NEW-STARTER\n".toByteArray() }
        bed.source.afterCurrentCommit = {
            bed.source.commit(PracticeFixtures.NEW_SHA, newer.mapKeys { "$SUM/${it.key}" })
        }
        val response = bed.problem(SUM)
        assertEquals(200, response.status, response.contentAsString)
        assertEquals(PracticeFixtures.HEAD, bed.data(response)["content_sha"])
        assertFalse(response.contentAsString.contains("NEW-STARTER"), "움직인 뒤의 판을 섞어 읽었다")
        assertEquals(1, bed.source.currentCommitCalls, "한 요청에서 판을 두 번 읽었다")
        assertTrue(bed.source.listCalls.all { it.first == PracticeFixtures.HEAD })
    }
}
