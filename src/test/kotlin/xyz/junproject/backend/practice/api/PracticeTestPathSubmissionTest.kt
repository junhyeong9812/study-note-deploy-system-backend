package xyz.junproject.backend.practice.api

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.practice.FakeRunnerServer
import xyz.junproject.backend.practice.FakeRunnerServer.Companion.verdict
import xyz.junproject.backend.practice.PracticeFixtures
import xyz.junproject.backend.practice.PracticeFixtures.BASE_TESTS
import xyz.junproject.backend.practice.PracticeFixtures.HEAD
import xyz.junproject.backend.practice.PracticeFixtures.SUM
import xyz.junproject.backend.practice.PracticeTestBed

/**
 * 테스트와 같은 경로의 제출 파일(명세 §21 — §19 · §20 의 "그대로 보낸다"보다 우선):
 * 러너는 제출 쪽의 `conftest.py` 를 경로가 같아도 거절한다 → backend 가 문제의 `tests/` 와 같은 경로의 제출 파일을 빼고 러너에 보낸다(어차피 덮인다) ·
 * 뺀 경로는 응답 · 기록의 `overwritten_paths` 에 러너의 것과 합쳐 싣는다(겹치지 않게 · 경로 순 — 테스트 쪽이 정함).
 */
class PracticeTestPathSubmissionTest {
    private val bed = PracticeTestBed()
    @AfterEach fun close() = bed.close()

    private val answer = "def add(a, b):\n    return a + b  # MY-ANSWER\n"

    // 지키는 줄: §21 "backend 가 문제의 tests/ 와 같은 경로의 제출 파일을 빼고 러너에 보낸다 · 뺀 경로는 응답 · 기록의 overwritten_paths 에 러너의 것과 합쳐 싣는다"
    @Test
    fun `tests 와 같은 경로의 제출 파일은 빼고 보내며 overwritten_paths 는 러너의 것과 합쳐 겹치지 않게 경로 순이다`() {
        bed.records.baselines[Triple(SUM, HEAD, "1")] = BASE_TESTS
        // 러너도 덮었다고 답한다 — 하나(conftest.py)는 backend 가 뺀 것과 겹치고 하나(aa_runner.py)는 러너만의 것
        bed.runner.reply = { FakeRunnerServer.Reply(200, verdict(overwritten = listOf("conftest.py", "aa_runner.py"))) }
        val response = bed.submit(files = listOf(
            "sum.py" to answer,
            "conftest.py" to "# MY-CONFTEST\n",
            "test_sum.py" to "def test_one():\n    assert True  # MY-TEST\n",
            "pkg/helper.py" to "X = 1\n",
        ))
        assertEquals(200, response.status, response.contentAsString)

        val judge = bed.runner.calls.single()
        val sent = judge.decoded("files")
        assertEquals(setOf("sum.py", "pkg/helper.py"), sent.keys, "tests/ 와 같은 경로의 제출 파일을 러너에 보냈거나 다른 파일을 뺐다")
        assertEquals(answer, String(sent.getValue("sum.py")), "제출의 다른 파일은 그대로 간다")
        assertEquals("X = 1\n", String(sent.getValue("pkg/helper.py")))
        val repoTests = PracticeFixtures.goodProblem()
        assertEquals(String(repoTests.getValue("tests/conftest.py")), String(judge.decoded("tests").getValue("conftest.py")), "tests 는 글 저장소의 것")
        assertEquals(String(repoTests.getValue("tests/test_sum.py")), String(judge.decoded("tests").getValue("test_sum.py")))

        val expected = listOf("aa_runner.py", "conftest.py", "test_sum.py")
        assertEquals(expected, bed.data(response)["overwritten_paths"], "응답의 덮인 경로")
        assertEquals(expected, bed.records.submissions.single().overwrittenPaths, "기록의 덮인 경로")
        val reread = bed.submission(bed.data(response)["submission_id"] as String)
        assertEquals(expected, bed.data(reread)["overwritten_paths"], "다시 읽은 덮인 경로")
    }

    // 지키는 줄: §21 같은 줄 — 제출이 모두 tests/ 와 같은 경로여도 빼고 보낸다(빈 제출은 받는다 — TESTING-practice.md 제출 파일의 검사)
    @Test
    fun `tests 와 같은 경로의 파일만 낸 제출도 받고 러너에는 빈 목록이 간다`() {
        bed.records.baselines[Triple(SUM, HEAD, "1")] = BASE_TESTS
        val response = bed.submit(files = listOf("conftest.py" to "# MINE\n"))
        assertEquals(200, response.status, response.contentAsString)
        assertEquals(emptyMap<String, ByteArray>(), bed.runner.calls.single().decoded("files"))
        assertEquals(listOf("conftest.py"), bed.data(response)["overwritten_paths"])
    }
}
