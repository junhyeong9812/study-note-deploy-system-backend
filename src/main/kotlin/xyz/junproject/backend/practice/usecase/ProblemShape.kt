package xyz.junproject.backend.practice.usecase

import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import xyz.junproject.backend.practice.domain.PracticePath
import xyz.junproject.backend.practice.domain.PracticeProblem
import xyz.junproject.backend.practice.domain.ProblemFile
import xyz.junproject.backend.practice.domain.ProblemMeta
import xyz.junproject.backend.practice.domain.ProblemReading
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * 문제의 꼴(명세 ⑭ §10 전부 · §19 "문제의 꼴" · §20 지적 7) — 검사기가 병합 전에 잡지만 backend 는 믿지 않는다.
 * 차례: 항목의 종류(링크 · 서브모듈) → 수 · 크기(트리의 크기로 — 읽기 전에) → 이름 · 자리 · 필수 · 겹침 · 모범 답안이 시작 코드의 경로를 다 가짐
 * → 읽기(객체 ID 로만) → 엄격한 UTF-8 → `practice.json`. 링크는 읽지 않는다(숨김 글을 가리킬 수 있다).
 */
object ProblemShape {
    const val MAX_FILES = 200
    const val MAX_FILE_BYTES = 262_144L
    const val MAX_TOTAL_BYTES = 2_097_152L
    /** backend 가 한 요청으로 기다릴 수 있는 시간 상한(§19 — 검사기의 300초보다 좁다) */
    const val MAX_TIME_LIMIT_SECONDS = 45
    /** `time_limit_seconds` 가 없을 때의 값(§10) — 45초를 넘어 틀린 꼴이 된다 */
    private const val DEFAULT_TIME_LIMIT_SECONDS = 60
    private const val MAX_TITLE_CODE_POINTS = 80

    const val PROBLEM_MARKDOWN = "problem.md"
    const val PRACTICE_JSON = "practice.json"
    const val STARTER = "starter"
    const val TESTS = "tests"
    const val SOLUTION = "solution"

    private val LANGUAGES = setOf("python", "javascript", "typescript", "java", "kotlin", "go", "rust")
    private val KINDS = setOf("code", "design")
    private val META_FIELDS = setOf("language", "kind", "title", "time_limit_seconds")

    /** 같은 칸 두 번 · 값 뒤의 다른 글자(둘째 값 · 낱말)는 틀림(조용히 통과하지 않는다) — 값 뒤의 공백 · 줄바꿈만 받는다 */
    private val strictJson: JsonMapper = JsonMapper.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .build()
    /**
     * 언어마다 테스트 파일의 이름(마지막 조각) — `tests/` 아래 어느 깊이든 하나 이상(§10 "Python 의 기본" · §22 · §26 backend).
     * python = `test_*.py`(검사기와 같은 눈) · javascript = `*.test.{js,mjs,cjs}` · typescript = `*.test.{ts,mts,cts}`(Node 가 줍는 무늬)
     * · java = `.java` · kotlin = `.kt` 이고 확장자를 뗀 이름이 `Test` 로 시작하거나 `Test` · `Tests` 로 끝나는 것(JUnit 의 런처가 줍는 클래스 이름의 무늬 · 대소문자 그대로)
     * · go = `*_test.go`(이름만 본다 — `testdata/` 아래처럼 `go test` 가 건너뛰는 자리는 검사기가 잡는다. baseline 은 줍는 테스트가 하나도 없을 때만 드러낸다)
     * · rust = `*.rs`(이름만 본다 — cargo 가 줍는 자리(`tests/tests/<이름>.rs` · `tests/tests/<이름>/main.rs`)인지는 검사기가 본다. baseline 은 줍는 파일이 하나도 없을 때만 드러낸다).
     * [LANGUAGES] 의 언어는 모두 여기에 규칙이 있어야 한다 — 빠뜨리면 테스트 파일이 없는 문제가 목록에 보인다.
     */
    private val TEST_FILE_NAMES = mapOf(
        "python" to (Regex("test_[^/]*\\.py") to "test_*.py"),
        "javascript" to (Regex("[^/]+\\.test\\.(js|mjs|cjs)") to "*.test.js · *.test.mjs · *.test.cjs"),
        "typescript" to (Regex("[^/]+\\.test\\.(ts|mts|cts)") to "*.test.ts · *.test.mts · *.test.cts"),
        "java" to (Regex("(Test[^/]*|[^/]*Tests?)\\.java") to "Test*.java · *Test.java · *Tests.java"),
        "kotlin" to (Regex("(Test[^/]*|[^/]*Tests?)\\.kt") to "Test*.kt · *Test.kt · *Tests.kt"),
        "go" to (Regex("[^/]+_test\\.go") to "*_test.go"),
        "rust" to (Regex("[^/]+\\.rs") to "*.rs"),
    )

    private fun defect(word: String, detail: String) = ProblemReading.Defective(word, detail)

    /** [entries] 는 문제 폴더 기준 상대 경로의 항목(같은 판), [readBlob] 은 객체 ID 로 읽는다 */
    fun read(path: String, contentSha: String, entries: List<TreeEntry>, readBlob: (String) -> ByteArray): ProblemReading {
        entries.firstOrNull { it.kind != TreeEntryKind.FILE }?.let { return defect("link_or_submodule", "링크 · 서브모듈은 받지 않는다: ${it.path}") }
        if (entries.size > MAX_FILES) return defect("too_many_files", "파일이 ${entries.size}개 — ${MAX_FILES}개까지")
        entries.firstOrNull { (it.size ?: 0L) > MAX_FILE_BYTES }?.let { return defect("file_too_large", "${it.path} 가 ${MAX_FILE_BYTES}바이트를 넘는다") }
        val total = entries.sumOf { it.size ?: 0L }
        if (total > MAX_TOTAL_BYTES) return defect("total_too_large", "합이 ${total}바이트 — ${MAX_TOTAL_BYTES}바이트까지")

        entries.firstOrNull { entry -> !entry.path.split("/").all(PracticePath::isSegment) }
            ?.let { return defect("bad_name", "경로 조각은 [A-Za-z0-9._-] 이고 . 으로 시작하지 않는다: ${it.path}") }
        val groups = mapOf(STARTER to mutableListOf<TreeEntry>(), TESTS to mutableListOf(), SOLUTION to mutableListOf())
        for (entry in entries) {
            if (entry.path == PROBLEM_MARKDOWN || entry.path == PRACTICE_JSON) continue
            val group = groups[entry.path.substringBefore("/")]?.takeIf { entry.path.contains('/') }
                ?: return defect("unexpected_entry", "맨 위에는 problem.md · practice.json · starter/ · tests/ · solution/ 만: ${entry.path}")
            group += entry
        }
        if (entries.none { it.path == PROBLEM_MARKDOWN }) return defect("missing_problem_md", "problem.md 가 없다")
        if (entries.none { it.path == PRACTICE_JSON }) return defect("missing_practice_json", "practice.json 이 없다")
        val starter = groups.getValue(STARTER).map { it.copy(path = it.path.removePrefix("$STARTER/")) }
        val tests = groups.getValue(TESTS).map { it.copy(path = it.path.removePrefix("$TESTS/")) }
        val solution = groups.getValue(SOLUTION).map { it.copy(path = it.path.removePrefix("$SOLUTION/")) }
        if (starter.isEmpty()) return defect("missing_starter", "starter/ 에 파일이 없다")
        if (tests.isEmpty()) return defect("missing_tests", "tests/ 에 파일이 없다")

        listOf(STARTER to starter, TESTS to tests, SOLUTION to solution).forEach { (name, group) ->
            caseConflictIn(group)?.let { (first, second) -> return defect("case_conflict", "$name/ 안에서 대소문자만 다른 경로: $first · $second") }
        }
        listOf(STARTER to starter, SOLUTION to solution).forEach { (name, group) ->
            tests.firstNotNullOfOrNull { test -> group.firstOrNull { PracticePath.collides(it.path, test.path) }?.let { test.path to it.path } }
                ?.let { (test, other) -> return defect("tests_overlap", "tests/$test 가 $name/$other 와 겹친다(덮어쓰기의 자리)") }
        }
        if (solution.isNotEmpty()) {
            val solutionPaths = solution.map { it.path }.toSet()
            starter.firstOrNull { it.path !in solutionPaths }
                ?.let { return defect("solution_incomplete", "solution/ 에 starter/${it.path} 가 없다") }
        }

        val bytesOf = entries.associate { entry -> entry.path to readBlob(entry.objectId) }
        bytesOf.entries.firstOrNull { !isStrictUtf8(it.value) }?.let { return defect("not_utf8", "UTF-8 이 아니다: ${it.key}") }
        val meta = try {
            parseMeta(bytesOf.getValue(PRACTICE_JSON))
        } catch (invalid: IllegalArgumentException) {
            return defect("bad_practice_json", "practice.json: ${invalid.message}")
        }
        if (meta.kind == "design" && solution.isEmpty()) return defect("design_without_solution", "설계 문제(kind design)에는 solution/ 이 있어야 한다")
        TEST_FILE_NAMES[meta.language]?.let { (name, shown) ->
            if (tests.none { name.matches(it.path.substringAfterLast('/')) }) {
                return defect("no_${meta.language}_test_file", "${meta.language} 문제의 tests/ 아래에 $shown 가 없다")
            }
        }

        fun files(group: List<TreeEntry>, prefix: String) =
            group.sortedBy { it.path }.map { ProblemFile(it.path, bytesOf.getValue("$prefix/${it.path}")) }
        return ProblemReading.Valid(PracticeProblem(
            path, contentSha, meta, String(bytesOf.getValue(PROBLEM_MARKDOWN), Charsets.UTF_8),
            files(starter, STARTER), files(tests, TESTS), files(solution, SOLUTION),
        ))
    }

    /** 한 무리 안에서 대소문자만 다른(또는 그것으로 폴더 · 파일이 겹치는) 두 경로 — git 트리에는 같은 경로가 둘일 수 없다 */
    private fun caseConflictIn(group: List<TreeEntry>): Pair<String, String>? {
        for (index in group.indices) for (other in index + 1 until group.size) {
            if (PracticePath.collides(group[index].path, group[other].path)) return group[index].path to group[other].path
        }
        return null
    }

    fun isStrictUtf8(bytes: ByteArray): Boolean = try {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes))
        true
    } catch (_: CharacterCodingException) {
        false
    }

    /** `practice.json` → [ProblemMeta] — 틀리면 그 까닭의 글을 실은 IllegalArgumentException */
    private fun parseMeta(bytes: ByteArray): ProblemMeta {
        val root: JsonNode = try {
            strictJson.readTree(bytes)
        } catch (_: JacksonException) {
            throw IllegalArgumentException("JSON 이 아니거나 같은 칸이 두 번이다")
        }
        require(root.isObject) { "JSON 객체가 아니다" }
        root.propertyNames().firstOrNull { it !in META_FIELDS }?.let { throw IllegalArgumentException("모르는 칸 $it") }
        val language = root.get("language")?.takeIf { it.isString }?.stringValue()
        require(language != null && language in LANGUAGES) { "language 는 ${LANGUAGES.joinToString(" · ")} 가운데 하나" }
        val kind = root.get("kind")?.takeIf { it.isString }?.stringValue()
        require(kind != null && kind in KINDS) { "kind 는 code · design 가운데 하나" }
        val title = root.get("title")?.takeIf { it.isString }?.stringValue()
        require(title != null && title.codePointCount(0, title.length) in 1..MAX_TITLE_CODE_POINTS && title.none(Char::isISOControl)) {
            "title 은 제어 문자 없는 1~${MAX_TITLE_CODE_POINTS}자의 글자"
        }
        val timeNode = root.get("time_limit_seconds")
        val timeLimit = when {
            timeNode == null -> DEFAULT_TIME_LIMIT_SECONDS
            timeNode.isIntegralNumber && timeNode.canConvertToInt() -> timeNode.intValue()
            else -> throw IllegalArgumentException("time_limit_seconds 는 정수")
        }
        require(timeLimit in 1..MAX_TIME_LIMIT_SECONDS) {
            "time_limit_seconds 는 1~${MAX_TIME_LIMIT_SECONDS}(없으면 ${DEFAULT_TIME_LIMIT_SECONDS}) — 지금 $timeLimit"
        }
        return ProblemMeta(language, kind, title, timeLimit)
    }
}
