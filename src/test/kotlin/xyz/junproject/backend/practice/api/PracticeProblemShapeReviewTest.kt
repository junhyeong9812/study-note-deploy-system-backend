package xyz.junproject.backend.practice.api

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.practice.PracticeFixtures
import xyz.junproject.backend.practice.PracticeFixtures.MIXED_GOOD
import xyz.junproject.backend.practice.PracticeFixtures.MIXED_TOPIC
import xyz.junproject.backend.practice.PracticeFixtures.meta
import xyz.junproject.backend.practice.PracticeTestBed

/**
 * 문제의 꼴 — 리뷰가 찾은 빈 곳(명세 §21 "문제의 꼴"):
 * - `language` 가 `python` 이면 `tests/` 아래(어느 깊이든 — §22 · 검사기 `check_notes.py` 와 같은 눈) `test_*.py` 가 하나 이상(§10 "Python 의 기본").
 * - `practice.json` 의 값 뒤에 다른 글자가 있으면 틀림(공백 · 줄바꿈만은 맞는 꼴 — `PracticeProblemShapeTest` 의 `70-json-whitespace`).
 * 틀린 꼴은 주인 422 `problem_invalid` · 방문자 404 · 목록에서 빠짐 · 제출 422(지금의 틀린 꼴과 같은 답).
 */
class PracticeProblemShapeReviewTest {
    private val bed = PracticeTestBed()
    @AfterEach fun close() = bed.close()

    private fun base() = PracticeFixtures.goodProblem()

    private val broken: Map<String, Map<String, ByteArray>> = linkedMapOf(
        // tests/ 에 파일은 있지만 test_*.py 가 없다(conftest.py 와 다른 이름의 파일만)
        "40-python-no-test-file" to base().apply { remove("tests/test_sum.py"); put("tests/check_sum.py", "def test_one():\n    assert True\n".toByteArray()) },
        "41-python-test-not-py" to base().apply { remove("tests/test_sum.py"); put("tests/test_sum.txt", "def test_one():\n    assert True\n".toByteArray()) },
        "42-json-second-object" to base().apply { put("practice.json", (meta().trimEnd() + "{\"extra\":1}\n").toByteArray()) },
        "43-json-trailing-word" to base().apply { put("practice.json", (meta().trimEnd() + " x\n").toByteArray()) },
    )

    private fun pathOf(name: String) = "$MIXED_TOPIC/practice/$name"

    private fun install() = broken.forEach { (name, files) -> bed.source.putProblem(pathOf(name), files) }

    // 지키는 줄: §21 "문제의 꼴 — language 가 python 이면 tests/ 아래 test_*.py 가 하나 이상(§10) · practice.json 의 값 뒤에 다른 글자가 있으면 틀림"
    @Test
    fun `python 인데 test 파일이 없거나 practice json 뒤에 다른 글자가 있으면 틀린 꼴이다`() {
        install()
        broken.keys.map(::pathOf).forEach { path ->
            val owner = bed.problem(path, owner = true)
            assertEquals(422, owner.status, "$path: ${owner.contentAsString}")
            assertEquals("problem_invalid", bed.errorCode(owner), path)
            assertTrue((bed.errorDetail(owner) as? String)?.isNotBlank() == true, "$path: 까닭이 없다")
            val visitor = bed.problem(path)
            assertEquals(404, visitor.status, "$path: ${visitor.contentAsString}")
            assertEquals("problem_not_found", bed.errorCode(visitor), path)
            val submitted = bed.submit(path = path)
            assertEquals(422, submitted.status, "$path: ${submitted.contentAsString}")
            assertEquals("problem_invalid", bed.errorCode(submitted), path)
        }
        assertEquals(0, bed.runner.calls.size)
        @Suppress("UNCHECKED_CAST")
        val listed = (bed.data(bed.problems(MIXED_TOPIC))["problems"] as List<Map<String, Any?>>).map { it["path"] }
        assertEquals(listOf(MIXED_GOOD), listed, "틀린 꼴이 목록에 있다")
    }

    // 대조군 — 같은 규칙의 안쪽: test_*.py 규칙은 python 에만 · tests/ 바로 아래 test_*.py 하나면 맞는 꼴(하위 폴더는 아래 §22 의 테스트) · 값 뒤의 공백 · 줄바꿈은 맞는 꼴
    @Test
    fun `python 이 아니면 test_ 파일이 없어도 되고 python 은 test_ 파일 하나면 되며 값 뒤의 공백은 맞는 꼴이다`() {
        val cases = linkedMapOf(
            "50-kotlin-no-test-py" to base().apply {
                put("practice.json", meta(language = "kotlin").toByteArray()); remove("tests/test_sum.py"); put("tests/SumTest.kt", "class SumTest\n".toByteArray())
            },
            "51-python-only-test-file" to base().apply { remove("tests/conftest.py") },
            "52-json-trailing-whitespace" to base().apply { put("practice.json", (meta().trimEnd() + " \n\n\t \n").toByteArray()) },
        )
        cases.forEach { (name, files) ->
            bed.source.putProblem(pathOf(name), files)
            val response = bed.problem(pathOf(name), owner = true)
            assertEquals(200, response.status, "$name: ${response.contentAsString}")
        }
    }

    // 지키는 줄: §22 "python 문제의 test_*.py 는 tests/ 아래 어느 깊이든 하나 이상이면 된다(check_notes.py 와 같은 눈) · 어디에도 없으면 틀린 꼴"
    @Test
    fun `python 의 test_ 파일은 tests 아래 어느 깊이에 있어도 되고 어디에도 없으면 틀린 꼴이다`() {
        val nested = pathOf("53-python-nested-test")
        bed.source.putProblem(nested, base().apply { remove("tests/test_sum.py"); put("tests/unit/test_a.py", "def test_one():\n    assert True\n".toByteArray()) })
        val deep = pathOf("54-python-deep-test")
        bed.source.putProblem(deep, base().apply { remove("tests/test_sum.py"); put("tests/a/b/c/test_deep.py", "def test_one():\n    assert True\n".toByteArray()) })
        listOf(nested, deep).forEach { path ->
            val response = bed.problem(path, owner = true)
            assertEquals(200, response.status, "$path: ${response.contentAsString}")
        }

        val nowhere = pathOf("55-python-nested-no-test")
        bed.source.putProblem(nowhere, base().apply { remove("tests/test_sum.py"); put("tests/unit/check_a.py", "def test_one():\n    assert True\n".toByteArray()) })
        val owner = bed.problem(nowhere, owner = true)
        assertEquals(422, owner.status, owner.contentAsString)
        assertEquals("problem_invalid", bed.errorCode(owner))
        assertEquals(404, bed.problem(nowhere).status)
    }
}
