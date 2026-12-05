package xyz.junproject.backend.practice.api

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.practice.PracticeFixtures
import xyz.junproject.backend.practice.PracticeFixtures.LANGUAGES_TOPIC
import xyz.junproject.backend.practice.PracticeTestBed

/**
 * Java · Kotlin 의 "테스트 파일이 있는가"(P7-2b — python 의 `test_*.py` · Node 의 `*.test.*` 와 같은 자리 · [PracticeNodeTestFileTest] 와 같은 꼴).
 * 정한 것(러너의 README "Java · Kotlin" — JUnit 의 런처가 컴파일한 클래스를 훑어 클래스 이름의 기본 무늬로 테스트 클래스를 줍는다):
 * - `java`: `tests/` 아래 어느 깊이든 마지막 조각이 `.java` 이고 확장자를 뗀 이름이 `Test` 로 시작하거나 `Test` · `Tests` 로 끝나는 파일이 하나 이상
 *   (대소문자 그대로 — 예 `MathUtilTest.java` · `TestMathUtil.java` · `MathUtilTests.java`).
 * - `kotlin`: 같은 무늬의 `.kt` 가 하나 이상(러너는 kotlin 문제에서 `*.kt` 만 컴파일한다 — `.java` · `.kts` 는 컴파일하지 않는다).
 * 없으면 python · Node 와 같은 답 — 주인 422 `problem_invalid` 와 까닭 · 방문자 404 · 목록에서 빠짐(로그에 그 경로) · 제출 422(러너를 부르지 않는다).
 * 이 규칙은 받는 언어의 설정과 상관없이 문제의 꼴이다(설정이 없는 시험대로 본다).
 */
class PracticeJvmTestFileTest {
    private val bed = PracticeTestBed()
    @AfterEach fun close() = bed.close()

    private fun pathOf(name: String) = "$LANGUAGES_TOPIC/practice/$name"

    /** 그 언어의 맞는 문제에서 `tests/` 를 [tests] 로 바꾼 것(내용은 테스트 클래스 하나 — 이 규칙은 파일 이름만 본다) */
    private fun javaWith(vararg tests: String) = PracticeFixtures.javaProblem().apply {
        keys.removeIf { it.startsWith("tests/") }
        tests.forEach { put("tests/$it", "class Placeholder {}\n".toByteArray()) }
    }

    private fun kotlinWith(vararg tests: String) = PracticeFixtures.kotlinProblem().apply {
        keys.removeIf { it.startsWith("tests/") }
        tests.forEach { put("tests/$it", "class Placeholder\n".toByteArray()) }
    }

    // 지키는 줄: P7-2b "테스트 파일이 있는가 — java 는 무늬의 .java · kotlin 은 무늬의 .kt, 어느 깊이든" — 규칙의 안쪽(규칙이 너무 좁아지지 않게)
    @Test
    fun `java 는 이름이 Test 로 시작하거나 Test Tests 로 끝나는 java 하나 kotlin 은 같은 무늬의 kt 하나가 tests 아래 어느 깊이에 있으면 맞는 꼴이다`() {
        val cases = linkedMapOf(
            "30-java-suffix-test" to javaWith("MathUtilTest.java"),
            "31-java-prefix-test" to javaWith("TestMathUtil.java"),
            "32-java-suffix-tests" to javaWith("MathUtilTests.java"),
            "33-java-only-test" to javaWith("Test.java"),
            "34-java-nested" to javaWith("Fixtures.java", "mathutil/deep/MathUtilTest.java"),
            "35-kotlin-suffix-test" to kotlinWith("MathUtilTest.kt"),
            "36-kotlin-prefix-test" to kotlinWith("TestMathUtil.kt"),
            "37-kotlin-suffix-tests" to kotlinWith("MathUtilTests.kt"),
            "38-kotlin-nested" to kotlinWith("Fixtures.kt", "mathutil/MathUtilTest.kt"),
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

    // 지키는 줄: 같은 줄 — 없으면 python 의 test_*.py · Node 의 *.test.* 가 없을 때와 같은 답
    @Test
    fun `java kotlin 문제의 tests 에 그 언어의 테스트 파일이 없으면 틀린 꼴이다`() {
        val broken = linkedMapOf(
            "40-java-helper-only" to javaWith("Fixtures.java"),
            "41-java-kotlin-test-only" to javaWith("MathUtilTest.kt"),
            "42-java-python-test-only" to javaWith("test_mathutil.py"),
            "43-java-node-test-only" to javaWith("mathutil.test.mjs"),
            "44-java-lowercase-neighbors" to javaWith("Contest.java", "testUtil.java", "MyTester.java", "TESTS.java"),
            "45-java-not-source" to javaWith("MathUtilTest.txt", "MathUtilTest.java.txt"),
            "46-java-folder-named-test" to javaWith("MathUtilTest/Helper.java"),
            "47-kotlin-helper-only" to kotlinWith("Fixtures.kt"),
            "48-kotlin-java-test-only" to kotlinWith("MathUtilTest.java"),
            "49-kotlin-script-only" to kotlinWith("MathUtilTest.kts"),
            "50-kotlin-lowercase-neighbors" to kotlinWith("Latest.kt", "Attest.kt", "mathutiltest.kt"),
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
            val submitted = bed.submit(path = path, files = listOf("MathUtil.java" to "public class MathUtil {}\n"))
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

    // 지키는 줄: P7-2b "Python · JavaScript · TypeScript 의 규칙은 바뀌지 않는다" — JVM 의 무늬는 다른 언어의 테스트 파일로 세지 않는다
    @Test
    fun `python javascript 문제의 tests 에 JVM 의 테스트 파일만 있으면 지금처럼 틀린 꼴이다`() {
        val broken = linkedMapOf(
            "60-python-java-test-only" to PracticeFixtures.goodProblem().apply {
                keys.removeIf { it.startsWith("tests/") }; put("tests/SumTest.java", "class SumTest {}\n".toByteArray())
            },
            "61-javascript-kotlin-test-only" to PracticeFixtures.javascriptProblem().apply {
                keys.removeIf { it.startsWith("tests/") }; put("tests/MathUtilTest.kt", "class MathUtilTest\n".toByteArray())
            },
        )
        broken.forEach { (name, files) -> bed.source.putProblem(pathOf(name), files) }
        broken.keys.map(::pathOf).forEach { path ->
            val owner = bed.problem(path, owner = true)
            assertEquals(422, owner.status, "$path: ${owner.contentAsString}")
            assertEquals("problem_invalid", bed.errorCode(owner), path)
        }
    }
}
