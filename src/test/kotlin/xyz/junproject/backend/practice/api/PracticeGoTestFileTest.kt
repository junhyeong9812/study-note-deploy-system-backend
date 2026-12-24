package xyz.junproject.backend.practice.api

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.practice.PracticeFixtures
import xyz.junproject.backend.practice.PracticeFixtures.LANGUAGES_TOPIC
import xyz.junproject.backend.practice.PracticeTestBed

/**
 * Go 의 "테스트 파일이 있는가"(P7-5a — Go 설계 5절 B1 · [PracticeJvmTestFileTest] 와 같은 꼴):
 * `tests/` 아래 어느 깊이든 마지막 조각이 `_test.go` 로 끝나는 파일이 하나 이상(대소문자 그대로).
 * 없으면 다른 언어와 같은 답 — 주인 422 `problem_invalid` 와 까닭 · 방문자 404 · 목록에서 빠짐(로그에 그 경로) · 제출 422(러너를 부르지 않는다).
 */
class PracticeGoTestFileTest {
    private val bed = PracticeTestBed()
    @AfterEach fun close() = bed.close()

    private fun pathOf(name: String) = "$LANGUAGES_TOPIC/practice/$name"

    /** 맞는 go 문제에서 `tests/` 를 `go.mod` 와 [tests] 로 바꾼 것(이 규칙은 파일 이름만 본다) */
    private fun goWith(vararg tests: String) = PracticeFixtures.goProblem().apply {
        keys.removeIf { it.startsWith("tests/") && it != "tests/go.mod" }
        tests.forEach { put("tests/$it", "package lru_test\n".toByteArray()) }
    }

    private fun listedPaths(): List<Any?> {
        @Suppress("UNCHECKED_CAST")
        return (bed.data(bed.problems(LANGUAGES_TOPIC))["problems"] as List<Map<String, Any?>>).map { it["path"] }
    }

    @Test
    fun `go 는 _test go 로 끝나는 파일 하나가 tests 아래 어느 깊이에 있으면 맞는 꼴이다`() {
        val cases = linkedMapOf(
            "30-go-root" to goWith("lru_test.go"),
            "31-go-nested" to goWith("helper.go", "deep/x_test.go"),
        )
        cases.forEach { (name, files) ->
            bed.source.putProblem(pathOf(name), files)
            val response = bed.problem(pathOf(name), owner = true)
            assertEquals(200, response.status, "$name: ${response.contentAsString}")
        }
        assertEquals(cases.keys.map(::pathOf), listedPaths())
    }

    @Test
    fun `go 문제의 tests 에 _test go 로 끝나는 파일이 없으면 틀린 꼴이다`() {
        val broken = linkedMapOf(
            "40-go-module-only" to goWith(),
            "41-go-helper-only" to goWith("lru.go"),
            "42-go-java-style-name" to goWith("LruTest.go"),
            "43-go-uppercase-suffix" to goWith("lru_Test.go"),
            "44-go-not-source" to goWith("x_test.go.txt"),
            "45-go-folder-named-test" to goWith("x_test.go/helper.go"),
            "46-go-python-test-only" to goWith("test_lru.py"),
        )
        broken.forEach { (name, files) -> bed.source.putProblem(pathOf(name), files) }
        broken.keys.map(::pathOf).forEach { path ->
            val owner = bed.problem(path, owner = true)
            assertEquals(422, owner.status, "$path: ${owner.contentAsString}")
            assertEquals("problem_invalid", bed.errorCode(owner), path)
            assertTrue((bed.errorDetail(owner) as? String)?.contains("*_test.go") == true, "$path: 까닭에 필요한 이름이 없다")
            val visitor = bed.problem(path)
            assertEquals(404, visitor.status, "$path: ${visitor.contentAsString}")
            assertEquals("problem_not_found", bed.errorCode(visitor), path)
            val submitted = bed.submit(path = path, files = listOf("mathutil.go" to "package mathutil\n"))
            assertEquals(422, submitted.status, "$path: ${submitted.contentAsString}")
            assertEquals("problem_invalid", bed.errorCode(submitted), path)
        }
        assertEquals(0, bed.runner.calls.size)
        assertEquals(emptyList<Any?>(), listedPaths(), "틀린 꼴이 목록에 있다")
        broken.keys.map(::pathOf).forEach { path ->
            assertTrue(bed.logs.lines.any { it.contains("practice problem skipped path=$path") }, "$path: 목록에서 빠진 까닭의 로그가 없다")
        }
    }

    // 다른 언어의 규칙은 그대로다 — Go 의 무늬는 다른 언어의 테스트 파일로 세지 않는다
    @Test
    fun `python java 문제의 tests 에 go 의 테스트 파일만 있으면 틀린 꼴이다`() {
        mapOf("60-python-go-test-only" to PracticeFixtures.goodProblem(), "61-java-go-test-only" to PracticeFixtures.javaProblem()).forEach { (name, files) ->
            files.keys.removeIf { it.startsWith("tests/") }
            files["tests/sum_test.go"] = "package sum_test\n".toByteArray()
            bed.source.putProblem(pathOf(name), files)
            val owner = bed.problem(pathOf(name), owner = true)
            assertEquals(422, owner.status, "$name: ${owner.contentAsString}")
            assertEquals("problem_invalid", bed.errorCode(owner), name)
        }
    }
}
