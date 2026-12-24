package xyz.junproject.backend.practice.api

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletResponse
import xyz.junproject.backend.practice.PracticeFixtures
import xyz.junproject.backend.practice.PracticeFixtures.LANGUAGES_TOPIC
import xyz.junproject.backend.practice.PracticeTestBed

/**
 * Rust 를 더해도 다른 여섯 언어는 그대로다(P7-5b — Rust 설계 4.1) — 테스트 파일의 규칙이 섞이지 않고, Rust 를 켜든 끄든 응답과 러너에 가는 몸이 같다.
 * 틀린 꼴의 Rust 문제가 목록에서 빠질 때 까닭이 로그에 남는지도 본다(다른 언어와 같은 줄).
 */
class PracticeRustNeighborLanguagesTest {
    private val beds = mutableListOf<PracticeTestBed>()
    @AfterEach fun close() = beds.forEach { it.close() }

    private fun newBed(runnerLanguages: String) = PracticeTestBed(runnerLanguages = runnerLanguages).also { beds += it }

    private fun pathOf(name: String) = "$LANGUAGES_TOPIC/practice/$name"

    private companion object {
        const val SIX_LANGUAGES = "python,javascript,typescript,java,kotlin,go"
    }

    /** 언어 → 맞는 꼴의 문제 */
    private fun sixProblems() = linkedMapOf(
        "python" to PracticeFixtures.goodProblem(),
        "javascript" to PracticeFixtures.javascriptProblem(),
        "typescript" to PracticeFixtures.typescriptProblem(),
        "java" to PracticeFixtures.javaProblem(),
        "kotlin" to PracticeFixtures.kotlinProblem(),
        "go" to PracticeFixtures.goProblem(),
    )

    private fun listedPaths(bed: PracticeTestBed): List<Any?> {
        @Suppress("UNCHECKED_CAST")
        return (bed.data(bed.problems(LANGUAGES_TOPIC))["problems"] as List<Map<String, Any?>>).map { it["path"] }
    }

    @Test
    fun `틀린 꼴의 rust 문제가 목록에서 빠지면 그 경로가 로그에 남고 맞는 문제는 남지 않는다`() {
        val bed = newBed("python,rust")
        val broken = pathOf("40-rust-cargo-files-only")
        bed.source.putProblem(PracticeFixtures.RUST, PracticeFixtures.rustProblem())
        bed.source.putProblem(broken, PracticeFixtures.rustProblem().apply { remove("tests/tests/mathutil.rs") })
        assertEquals(listOf<Any?>(PracticeFixtures.RUST), listedPaths(bed))
        val skipped = bed.logs.lines.filter { it.contains("practice problem skipped") }
        assertEquals(1, skipped.size, "$skipped")
        assertTrue(skipped.single().contains("practice problem skipped path=$broken"), skipped.single())
        assertFalse(bed.logs.lines.any { it.contains(PracticeFixtures.SOLUTION_MARK) }, "문제의 내용이 로그에 있다")
    }

    @Test
    fun `여섯 언어 문제의 tests 에 rs 파일만 있으면 틀린 꼴이다`() {
        val bed = newBed("$SIX_LANGUAGES,rust")
        sixProblems().forEach { (language, files) ->
            files.keys.removeIf { it.startsWith("tests/") }
            files["tests/tests/mathutil.rs"] = "#[test]\nfn clamp_low() {}\n".toByteArray()
            val path = pathOf("60-$language-rust-test-only")
            bed.source.putProblem(path, files)
            val owner = bed.problem(path, owner = true)
            assertEquals(422, owner.status, "$language: ${owner.contentAsString}")
            assertEquals("problem_invalid", bed.errorCode(owner), language)
            assertFalse((bed.errorDetail(owner) as String).contains("*.rs"), "$language: 까닭이 Rust 의 이름을 말한다 ${bed.errorDetail(owner)}")
        }
        assertEquals(emptyList<Any?>(), listedPaths(bed))
    }

    /** 제출마다 새로 만드는 번호를 뺀 응답 — 나머지는 글자까지 같아야 한다 */
    private fun comparable(bed: PracticeTestBed, response: MockHttpServletResponse): Pair<Int, Map<String, Any?>> {
        val body = bed.body(response)
        @Suppress("UNCHECKED_CAST")
        val data = body["data"] as Map<String, Any?>?
        return response.status to (body + ("data" to data?.minus("submission_id")))
    }

    @Test
    fun `rust 를 켜든 끄든 여섯 언어 문제의 응답과 러너에 간 몸이 같다`() {
        /** 언어마다 [목록의 한 줄까지 든 응답 넷 · 러너에 간 몸 둘] */
        fun observed(runnerLanguages: String): Map<String, List<Any?>> {
            val bed = newBed(runnerLanguages)
            val problems = sixProblems()
            problems.forEach { (language, files) -> bed.source.putProblem(pathOf("50-$language"), files) }
            assertEquals(problems.keys.map { pathOf("50-$it") }.sorted(), listedPaths(bed).map { it as String }.sorted(), runnerLanguages)
            val listed = bed.body(bed.problems(LANGUAGES_TOPIC))
            return problems.mapValues { (language, files) ->
                val path = pathOf("50-$language")
                bed.runner.calls.clear()
                val sourceName = files.keys.single { it.startsWith("starter/") }.removePrefix("starter/")
                // Rust 의 빌드 설정과 이름이 같은 파일도 다른 언어에서는 평범한 제출 파일이다
                val submitted = bed.submit(path = path, files = listOf(sourceName to "answer\n", "Cargo.toml" to "[package]\n"))
                assertEquals(200, submitted.status, "$language: ${submitted.contentAsString}")
                assertEquals(listOf("baseline", "judge"), bed.runner.modes(), language)
                val judge = bed.runner.calls[1]
                assertEquals(language, judge.json["language"])
                assertEquals(setOf(sourceName, "Cargo.toml"), judge.decoded("files").keys, language)
                assertEquals(files.keys.filter { it.startsWith("tests/") }.map { it.removePrefix("tests/") }.toSet(), judge.decoded("tests").keys, language)
                listOf(listed, comparable(bed, bed.problem(path)), comparable(bed, bed.problem(path, owner = true)), comparable(bed, submitted)) +
                    bed.runner.calls.map { it.json }
            }
        }
        val withoutRust = observed(SIX_LANGUAGES)
        val withRust = observed("$SIX_LANGUAGES,rust")
        withoutRust.forEach { (language, seen) -> assertEquals(seen, withRust[language], language) }
    }
}
