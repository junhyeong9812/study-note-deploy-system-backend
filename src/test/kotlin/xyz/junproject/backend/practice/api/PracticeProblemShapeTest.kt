package xyz.junproject.backend.practice.api

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.practice.PracticeFixtures
import xyz.junproject.backend.practice.PracticeFixtures.MIXED_GOOD
import xyz.junproject.backend.practice.PracticeFixtures.MIXED_TOPIC
import xyz.junproject.backend.practice.PracticeFixtures.meta
import xyz.junproject.backend.practice.PracticeTestBed
import xyz.junproject.backend.practice.usecase.TreeEntryKind

/**
 * 문제의 꼴 = 명세 §10 전부(§19 "문제의 꼴" · §20 지적 7 — backend 는 검사기를 믿지 않는다):
 * 필수 파일 · `practice.json` 의 칸 · 값의 범위 · 모르는 칸 · 같은 칸 두 번 · 그 밖의 파일 · 경로의 겹침 · `solution/` 이 `starter/` 의 경로를 다 가짐 ·
 * UTF-8 · 이름의 규칙 · 수 · 크기 · 링크 · 서브모듈 · `time_limit_seconds` 46 이상(§19).
 * 틀린 문제는 목록에서 빠지고(같은 주제의 맞는 문제는 그대로 나온다) 로그에 그 경로와 까닭 한 줄 · 주인이 직접 열면 422 `problem_invalid`.
 */
class PracticeProblemShapeTest {
    private val bed = PracticeTestBed()
    @AfterEach fun close() = bed.close()

    private fun base() = PracticeFixtures.goodProblem()

    /** 틀린 꼴 — (이름, 문제 폴더의 파일). 이름은 폴더 이름(`NN-…`)이 된다 */
    private val brokenProblems: List<Pair<String, Map<String, ByteArray>>> = listOf(
        "no-problem-md" to base().apply { remove("problem.md") },
        "no-practice-json" to base().apply { remove("practice.json") },
        "no-starter" to base().apply { remove("starter/sum.py") },
        "no-tests" to base().apply { remove("tests/test_sum.py"); remove("tests/conftest.py") },
        "json-not-json" to base().apply { put("practice.json", "{language: python".toByteArray()) },
        "json-array" to base().apply { put("practice.json", "[]".toByteArray()) },
        "json-unknown-field" to base().apply { put("practice.json", """{"language":"python","kind":"code","title":"t","time_limit_seconds":10,"entry":"python x.py"}""".toByteArray()) },
        "json-duplicate-field" to base().apply { put("practice.json", """{"language":"python","kind":"code","title":"t","time_limit_seconds":10,"time_limit_seconds":5}""".toByteArray()) },
        "json-no-language" to base().apply { put("practice.json", """{"kind":"code","title":"t","time_limit_seconds":10}""".toByteArray()) },
        "json-bad-language" to base().apply { put("practice.json", meta(language = "cobol").toByteArray()) },
        "json-language-case" to base().apply { put("practice.json", meta(language = "Python").toByteArray()) },
        "json-no-kind" to base().apply { put("practice.json", """{"language":"python","title":"t","time_limit_seconds":10}""".toByteArray()) },
        "json-bad-kind" to base().apply { put("practice.json", meta(kind = "quiz").toByteArray()) },
        "json-no-title" to base().apply { put("practice.json", """{"language":"python","kind":"code","time_limit_seconds":10}""".toByteArray()) },
        "json-empty-title" to base().apply { put("practice.json", meta(title = "").toByteArray()) },
        "json-long-title" to base().apply { put("practice.json", meta(title = "가".repeat(81)).toByteArray()) },
        "json-title-newline" to base().apply { put("practice.json", meta(title = "두 줄\n제목").toByteArray()) },
        "json-title-tab" to base().apply { put("practice.json", meta(title = "탭\t제목").toByteArray()) },
        "json-title-nul" to base().apply { put("practice.json", meta(title = "널\u0000제목").toByteArray()) },
        "json-title-number" to base().apply { put("practice.json", """{"language":"python","kind":"code","title":5,"time_limit_seconds":10}""".toByteArray()) },
        "json-time-zero" to base().apply { put("practice.json", meta(timeLimit = 0).toByteArray()) },
        "json-time-46" to base().apply { put("practice.json", meta(timeLimit = 46).toByteArray()) },
        "json-time-300" to base().apply { put("practice.json", meta(timeLimit = 300).toByteArray()) },
        "json-time-missing-is-60" to base().apply { put("practice.json", meta(timeLimit = null).toByteArray()) },
        "json-time-string" to base().apply { put("practice.json", """{"language":"python","kind":"code","title":"t","time_limit_seconds":"10"}""".toByteArray()) },
        "json-time-fraction" to base().apply { put("practice.json", """{"language":"python","kind":"code","title":"t","time_limit_seconds":10.5}""".toByteArray()) },
        "json-time-negative" to base().apply { put("practice.json", meta(timeLimit = -1).toByteArray()) },
        "design-without-solution" to base().apply { put("practice.json", meta(kind = "design").toByteArray()); remove("solution/sum.py") },
        "other-file-at-root" to base().apply { put("notes.txt", "메모\n".toByteArray()) },
        "other-folder" to base().apply { put("extra/a.py", "x = 1\n".toByteArray()) },
        "readme-at-root" to base().apply { put("README.md", "# 설명\n".toByteArray()) },
        "tests-overlap-starter" to base().apply { put("tests/sum.py", "x = 1\n".toByteArray()) },
        "tests-overlap-solution" to base().apply { put("solution/test_sum.py", "x = 1\n".toByteArray()); put("starter/test_sum.py", "x = 1\n".toByteArray()) },
        "tests-overlap-solution-only" to base().apply { put("solution/conftest.py", "x = 1\n".toByteArray()) },
        "tests-folder-file-overlap" to base().apply { put("tests/sum.py/x.py", "x = 1\n".toByteArray()) },
        "tests-case-overlap" to base().apply { put("tests/Sum.py", "x = 1\n".toByteArray()) },
        "solution-misses-starter-path" to base().apply { put("starter/helper.py", "x = 1\n".toByteArray()) },
        "not-utf8-starter" to base().apply { put("starter/sum.py", byteArrayOf(0x64, 0xff.toByte(), 0xfe.toByte(), 0x0a)) },
        "not-utf8-problem-md" to base().apply { put("problem.md", byteArrayOf(0xc3.toByte(), 0x28)) },
        "not-utf8-tests" to base().apply { put("tests/test_sum.py", byteArrayOf(0xed.toByte(), 0xa0.toByte(), 0x80.toByte())) },
        "name-dot-start" to base().apply { put("starter/.env", "x\n".toByteArray()); put("solution/.env", "x\n".toByteArray()) },
        "name-space" to base().apply { put("tests/test a.py", "x\n".toByteArray()) },
        "name-korean" to base().apply { put("tests/테스트.py", "x\n".toByteArray()) },
        "name-backslash" to base().apply { put("tests/a\\b.py", "x\n".toByteArray()) },
        "file-too-large" to base().apply { put("tests/big.txt", ByteArray(262_145) { 'a'.code.toByte() }) },
        "too-many-files" to base().apply { (1..196).forEach { put("tests/t$it.txt", "x\n".toByteArray()) } },
        "total-too-large" to base().apply { (1..9).forEach { put("tests/big$it.txt", ByteArray(240_000) { 'a'.code.toByte() }) } },
    )

    private fun folderOf(index: Int, name: String) = "$MIXED_TOPIC/practice/${"%02d".format(index + 10)}-$name"

    private fun installBroken() {
        brokenProblems.forEachIndexed { index, (name, files) -> bed.source.putProblem(folderOf(index, name), files) }
        // 링크와 서브모듈(가짜 글 저장소의 항목 종류) — 실제 git 으로도 본다(PracticeSourceRealGitTest)
        bed.source.putProblem("$MIXED_TOPIC/practice/90-symlink", base())
        bed.source.put("$MIXED_TOPIC/practice/90-symlink/starter/link.py", "../../../../../etc/passwd".toByteArray(), TreeEntryKind.SYMLINK)
        bed.source.putProblem("$MIXED_TOPIC/practice/91-submodule", base())
        bed.source.put("$MIXED_TOPIC/practice/91-submodule/tests/vendor", ByteArray(0), TreeEntryKind.SUBMODULE)
    }

    private fun allBroken() = brokenProblems.mapIndexed { index, (name, _) -> folderOf(index, name) } +
        listOf("$MIXED_TOPIC/practice/90-symlink", "$MIXED_TOPIC/practice/91-submodule")

    @Test
    fun `준비 - 틀린 꼴의 기준인 맞는 문제는 맞는 꼴이다`() {
        bed.source.putProblem("$MIXED_TOPIC/practice/80-base", base())
        assertEquals(200, bed.problem("$MIXED_TOPIC/practice/80-base", owner = true).status)
    }

    @Test
    fun `틀린 꼴의 문제는 주인에게 422 problem_invalid 와 까닭이고 방문자에게 404 다`() {
        installBroken()
        allBroken().forEach { path ->
            val owner = bed.problem(path, owner = true)
            assertEquals(422, owner.status, "$path: ${owner.contentAsString}")
            assertEquals("problem_invalid", bed.errorCode(owner), path)
            assertTrue((bed.errorDetail(owner) as? String)?.isNotBlank() == true, "$path: 까닭이 없다")
            val visitor = bed.problem(path)
            assertEquals(404, visitor.status, "$path: ${visitor.contentAsString}")
            assertEquals("problem_not_found", bed.errorCode(visitor), path)
            assertFalse(owner.contentAsString.contains(PracticeFixtures.SOLUTION_MARK) || visitor.contentAsString.contains(PracticeFixtures.TESTS_MARK), path)
        }
    }

    @Test
    fun `틀린 꼴의 문제에는 제출할 수 없고 러너에 아무것도 가지 않는다`() {
        installBroken()
        allBroken().forEach { path ->
            val response = bed.submit(path = path)
            assertEquals(422, response.status, "$path: ${response.contentAsString}")
            assertEquals("problem_invalid", bed.errorCode(response), path)
        }
        assertEquals(0, bed.runner.calls.size)
        assertTrue(bed.records.submissions.isEmpty())
    }

    @Test
    fun `목록에서 틀린 꼴만 빠지고 맞는 문제는 그대로 나오며 빠진 것마다 로그에 경로가 남는다`() {
        installBroken()
        val response = bed.problems(MIXED_TOPIC)
        assertEquals(200, response.status, response.contentAsString)
        @Suppress("UNCHECKED_CAST")
        val listed = (bed.data(response)["problems"] as List<Map<String, Any?>>).map { it["path"] }
        assertEquals(listOf(MIXED_GOOD), listed, "틀린 꼴이 목록에 있거나 맞는 문제가 빠졌다")
        allBroken().forEach { path ->
            assertTrue(bed.logs.lines.any { it.contains(path) }, "목록에서 뺀 $path 의 까닭이 로그에 없다")
        }
    }

    @Test
    fun `이름의 규칙에 맞지 않는 문제 폴더는 목록에 없다`() {
        listOf("1-one", "001-three", "01-Upper", "01_under", "x1-name", "01-").forEach { name ->
            bed.source.putProblem("$MIXED_TOPIC/practice/$name", base())
        }
        @Suppress("UNCHECKED_CAST")
        val listed = (bed.data(bed.problems(MIXED_TOPIC))["problems"] as List<Map<String, Any?>>).map { it["path"] }
        assertEquals(listOf(MIXED_GOOD), listed)
    }

    @Test
    fun `practice 폴더 바로 아래의 파일은 문제가 아니다`() {
        bed.source.put("$MIXED_TOPIC/practice/README.md", "# 실습\n".toByteArray())
        @Suppress("UNCHECKED_CAST")
        val listed = (bed.data(bed.problems(MIXED_TOPIC))["problems"] as List<Map<String, Any?>>).map { it["path"] }
        assertEquals(listOf(MIXED_GOOD), listed)
    }

    @Test
    fun `경계 안의 값은 맞는 꼴이다`() {
        val cases = mapOf(
            "60-time-1" to base().apply { put("practice.json", meta(timeLimit = 1).toByteArray()) },
            "61-time-45" to base().apply { put("practice.json", meta(timeLimit = 45).toByteArray()) },
            "62-title-80" to base().apply { put("practice.json", meta(title = "가".repeat(80)).toByteArray()) },
            "63-file-256kb" to base().apply { put("tests/big.txt", ByteArray(262_144) { 'a'.code.toByte() }) },
            "64-files-200" to base().apply { (1..194).forEach { put("tests/t$it.txt", "x\n".toByteArray()) } },
            "65-code-without-solution" to base().apply { remove("solution/sum.py") },
            "66-solution-has-more" to base().apply { put("solution/helper.py", "x = 1\n".toByteArray()) },
            "67-design-with-solution" to base().apply { put("practice.json", meta(kind = "design").toByteArray()) },
            "69-empty-file" to base().apply { put("starter/empty.py", ByteArray(0)); put("solution/empty.py", ByteArray(0)) },
            "70-json-whitespace" to base().apply { put("practice.json", "\n  {\n\t\"language\" : \"python\" , \"kind\":\"code\",\"title\":\"t\",\"time_limit_seconds\":10 }  \n".toByteArray()) },
        )
        cases.forEach { (name, files) ->
            val path = "$MIXED_TOPIC/practice/$name"
            bed.source.putProblem(path, files)
            val response = bed.problem(path, owner = true)
            assertEquals(200, response.status, "$name: ${response.contentAsString}")
        }
        assertEquals("가".repeat(80), bed.data(bed.problem("$MIXED_TOPIC/practice/62-title-80", owner = true))["title"])
    }

    @Test
    fun `solution 이 없는 문제와 python 이 아닌 문제는 보이되 제출은 422 다`() {
        val noSolution = "$MIXED_TOPIC/practice/71-no-solution"
        bed.source.putProblem(noSolution, base().apply { remove("solution/sum.py") })
        val noSolutionResponse = bed.submit(path = noSolution)
        assertEquals(422, noSolutionResponse.status, noSolutionResponse.contentAsString)
        assertEquals("problem_invalid", bed.errorCode(noSolutionResponse))

        // 시험대의 설정은 python 하나 — 켜지 않은 언어의 온전한 문제
        val go = "$MIXED_TOPIC/practice/72-go"
        bed.source.putProblem(go, PracticeFixtures.goProblem())
        @Suppress("UNCHECKED_CAST")
        val listed = (bed.data(bed.problems(MIXED_TOPIC))["problems"] as List<Map<String, Any?>>).associate { it["path"] to it["language"] }
        assertEquals("go", listed[go], "python 이 아닌 문제가 목록에 없다: $listed")
        val goResponse = bed.submit(path = go)
        assertEquals(422, goResponse.status, goResponse.contentAsString)
        assertEquals("language_not_supported", bed.errorCode(goResponse))
        assertEquals(0, bed.runner.calls.size)
    }

    // 언어의 목록은 "모르는 언어"의 까닭에서 읽는다 — 새 언어를 목록에만 더하고 테스트 파일의 규칙을 빠뜨리면 빨강이 된다
    @Test
    fun `받아들이는 언어는 모두 테스트 파일의 규칙을 갖는다`() {
        val unknown = "$MIXED_TOPIC/practice/73-unknown-language"
        bed.source.putProblem(unknown, base().apply { put("practice.json", meta(language = "cobol").toByteArray()) })
        val detail = bed.errorDetail(bed.problem(unknown, owner = true)) as String
        val languages = detail.substringAfter("language 는 ").substringBefore(" 가운데 하나").split(" · ")
        assertTrue(languages.containsAll(listOf("python", "javascript", "typescript", "java", "kotlin", "go", "rust")), "까닭에서 언어의 목록을 읽지 못했다: $detail")

        languages.forEach { language ->
            val path = "$MIXED_TOPIC/practice/74-$language"
            bed.source.putProblem(path, base().apply {
                keys.removeIf { it.startsWith("tests/") }
                put("tests/notes.txt", "테스트가 아니다\n".toByteArray())
                put("practice.json", meta(language = language).toByteArray())
            })
            val response = bed.problem(path, owner = true)
            assertEquals(422, response.status, "$language: 테스트 파일이 없는 문제를 받았다 — ${response.contentAsString}")
            assertTrue((bed.errorDetail(response) as String).startsWith("$language 문제의 tests/ 아래에 "), "$language: 다른 까닭으로 틀렸다 — ${response.contentAsString}")
        }
    }
}
