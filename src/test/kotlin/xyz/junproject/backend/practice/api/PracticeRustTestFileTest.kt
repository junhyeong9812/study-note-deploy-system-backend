package xyz.junproject.backend.practice.api

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.practice.PracticeFixtures
import xyz.junproject.backend.practice.PracticeFixtures.LANGUAGES_TOPIC
import xyz.junproject.backend.practice.PracticeTestBed

/**
 * Rust 의 "테스트 파일이 있는가"(P7-5b — Rust 설계 4.1 · [PracticeGoTestFileTest] 와 같은 꼴):
 * `tests/` 아래 어느 깊이든 마지막 조각이 `.rs` 로 끝나는 파일이 하나 이상(대소문자 그대로). cargo 가 줍는 자리인지는 보지 않는다(검사기의 몫).
 */
class PracticeRustTestFileTest {
    private val bed = PracticeTestBed()
    @AfterEach fun close() = bed.close()

    private fun pathOf(name: String) = "$LANGUAGES_TOPIC/practice/$name"

    /** 맞는 rust 문제에서 `tests/` 를 두 Cargo 파일과 [tests] 로 바꾼 것(이 규칙은 파일 이름만 본다) */
    private fun rustWith(vararg tests: String) = PracticeFixtures.rustProblem().apply {
        remove("tests/tests/mathutil.rs")
        tests.forEach { put("tests/$it", "// 자리만\n".toByteArray()) }
    }

    private fun listedPaths(): List<Any?> {
        @Suppress("UNCHECKED_CAST")
        return (bed.data(bed.problems(LANGUAGES_TOPIC))["problems"] as List<Map<String, Any?>>).map { it["path"] }
    }

    @Test
    fun `rust 는 rs 로 끝나는 파일 하나가 tests 아래 어느 깊이에 있으면 맞는 꼴이다`() {
        val cases = linkedMapOf(
            "30-rust-integration" to rustWith("tests/lru.rs"),
            "31-rust-folder-main" to rustWith("tests/lru/main.rs"),
        )
        cases.forEach { (name, files) ->
            bed.source.putProblem(pathOf(name), files)
            val response = bed.problem(pathOf(name), owner = true)
            assertEquals(200, response.status, "$name: ${response.contentAsString}")
        }
        assertEquals(cases.keys.map(::pathOf), listedPaths())
    }

    @Test
    fun `rust 문제의 tests 에 rs 로 끝나는 파일이 없으면 틀린 꼴이다`() {
        val broken = linkedMapOf(
            "40-rust-cargo-files-only" to rustWith(),
            "41-rust-uppercase-extension" to rustWith("tests/lru.RS"),
            "42-rust-not-source" to rustWith("tests/lru.rs.txt"),
            "43-rust-folder-named-source" to rustWith("tests/lru.rs/notes.txt"),
            "44-rust-go-test-only" to rustWith("tests/lru_test.go"),
        )
        broken.forEach { (name, files) -> bed.source.putProblem(pathOf(name), files) }
        broken.keys.map(::pathOf).forEach { path ->
            val owner = bed.problem(path, owner = true)
            assertEquals(422, owner.status, "$path: ${owner.contentAsString}")
            assertEquals("problem_invalid", bed.errorCode(owner), path)
            assertTrue((bed.errorDetail(owner) as? String)?.contains("*.rs") == true, "$path: 까닭에 필요한 이름이 없다")
            assertEquals(404, bed.problem(path).status, "$path: 방문자")
            val submitted = bed.submit(path = path, files = listOf("src/lib.rs" to "\n"))
            assertEquals(422, submitted.status, "$path: ${submitted.contentAsString}")
            assertEquals("problem_invalid", bed.errorCode(submitted), path)
        }
        assertEquals(0, bed.runner.calls.size)
        assertEquals(emptyList<Any?>(), listedPaths(), "틀린 꼴이 목록에 있다")
    }
}
