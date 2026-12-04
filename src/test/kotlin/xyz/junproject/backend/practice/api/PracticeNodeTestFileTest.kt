package xyz.junproject.backend.practice.api

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.practice.PracticeFixtures
import xyz.junproject.backend.practice.PracticeFixtures.LANGUAGES_TOPIC
import xyz.junproject.backend.practice.PracticeTestBed

/**
 * 언어마다 "테스트 파일이 있는가"(명세 ⑭ §26 "backend: 언어마다 '테스트 파일이 있는가'의 규칙" — python 의 `test_*.py`(§21 · §22)와 같은 자리).
 * 정한 것(가장 작은 꼴 — 러너 README 의 Node 절: `node --test` 가 실행 폴더에서 기본 무늬의 테스트 파일을 줍는다):
 * - `javascript`: `tests/` 아래 어느 깊이든 마지막 조각이 `*.test.js` · `*.test.mjs` · `*.test.cjs` 인 파일이 하나 이상.
 * - `typescript`: 같은 자리에 `*.test.ts` · `*.test.mts` · `*.test.cts` 가 하나 이상(TypeScript 문제의 테스트는 TypeScript 로 쓴다).
 * 없으면 python 과 같은 답 — 주인 422 `problem_invalid` 와 까닭 · 방문자 404 · 목록에서 빠짐 · 제출 422(러너를 부르지 않는다).
 * 이 규칙은 받는 언어의 설정과 상관없이 문제의 꼴이다(설정이 없는 시험대로 본다).
 */
class PracticeNodeTestFileTest {
    private val bed = PracticeTestBed()
    @AfterEach fun close() = bed.close()

    private val body = "import { test } from \"node:test\";\ntest(\"x\", () => {});\n".toByteArray()

    private fun pathOf(name: String) = "$LANGUAGES_TOPIC/practice/$name"

    /** 그 언어의 맞는 문제에서 `tests/` 를 [tests] 로 바꾼 것 */
    private fun javascriptWith(vararg tests: String) = PracticeFixtures.javascriptProblem().apply {
        keys.removeIf { it.startsWith("tests/") }
        tests.forEach { put("tests/$it", body) }
    }

    private fun typescriptWith(vararg tests: String) = PracticeFixtures.typescriptProblem().apply {
        keys.removeIf { it.startsWith("tests/") }
        tests.forEach { put("tests/$it", body) }
    }

    // 지키는 줄: §26 "언어마다 '테스트 파일이 있는가'" — 규칙의 안쪽(지금도 초록 · 규칙이 너무 좁아지지 않게)
    @Test
    fun `javascript 는 test js mjs cjs 하나 typescript 는 test ts mts cts 하나가 tests 아래 어느 깊이에 있으면 맞는 꼴이다`() {
        val cases = linkedMapOf(
            "10-js-mjs" to javascriptWith("mathutil.test.mjs"),
            "11-js-js" to javascriptWith("mathutil.test.js"),
            "12-js-cjs" to javascriptWith("mathutil.test.cjs"),
            "13-js-nested" to javascriptWith("helper.mjs", "unit/deep/mathutil.test.mjs"),
            "14-ts-ts" to typescriptWith("mathutil.test.ts"),
            "15-ts-mts" to typescriptWith("mathutil.test.mts"),
            "16-ts-cts" to typescriptWith("mathutil.test.cts"),
            "17-ts-nested" to typescriptWith("helper.ts", "unit/mathutil.test.ts"),
        )
        cases.forEach { (name, files) ->
            bed.source.putProblem(pathOf(name), files)
            val response = bed.problem(pathOf(name), owner = true)
            assertEquals(200, response.status, "$name: ${response.contentAsString}")
        }
        @Suppress("UNCHECKED_CAST")
        val listed = (bed.data(bed.problems(LANGUAGES_TOPIC))["problems"] as List<Map<String, Any?>>).map { it["path"] }
        assertEquals(cases.keys.map(::pathOf), listed)
    }

    // 지키는 줄: §26 "언어마다 '테스트 파일이 있는가'" — 없으면 python 의 test_*.py 가 없을 때와 같은 답
    @Test
    fun `javascript typescript 문제의 tests 에 그 언어의 테스트 파일이 없으면 틀린 꼴이다`() {
        val broken = linkedMapOf(
            "20-js-helper-only" to javascriptWith("helper.mjs"),
            "21-js-python-test-only" to javascriptWith("test_mathutil.py"),
            "22-js-spec-name" to javascriptWith("mathutil.spec.mjs"),
            "23-js-typescript-test-only" to javascriptWith("mathutil.test.ts"),
            "24-js-test-json" to javascriptWith("mathutil.test.json"),
            "25-ts-helper-only" to typescriptWith("helper.ts"),
            "26-ts-javascript-test-only" to typescriptWith("mathutil.test.mjs"),
            "27-ts-python-test-only" to typescriptWith("test_mathutil.py"),
        )
        broken.forEach { (name, files) -> bed.source.putProblem(pathOf(name), files) }
        broken.keys.map(::pathOf).forEach { path ->
            val owner = bed.problem(path, owner = true)
            assertEquals(422, owner.status, "$path: ${owner.contentAsString}")
            assertEquals("problem_invalid", bed.errorCode(owner), path)
            assertTrue((bed.errorDetail(owner) as? String)?.isNotBlank() == true, "$path: 까닭이 없다")
            val visitor = bed.problem(path)
            assertEquals(404, visitor.status, "$path: ${visitor.contentAsString}")
            assertEquals("problem_not_found", bed.errorCode(visitor), path)
            val submitted = bed.submit(path = path, files = listOf("mathutil.mjs" to "export const x = 1;\n"))
            assertEquals(422, submitted.status, "$path: ${submitted.contentAsString}")
            assertEquals("problem_invalid", bed.errorCode(submitted), path)
        }
        assertEquals(0, bed.runner.calls.size)
        @Suppress("UNCHECKED_CAST")
        val listed = (bed.data(bed.problems(LANGUAGES_TOPIC))["problems"] as List<Map<String, Any?>>).map { it["path"] }
        assertEquals(emptyList<Any?>(), listed, "틀린 꼴이 목록에 있다")
        broken.keys.map(::pathOf).forEach { path ->
            assertTrue(bed.logs.lines.any { it.contains("practice problem skipped path=$path") }, "$path: 목록에서 빠진 까닭의 로그가 없다")
        }
    }
}
