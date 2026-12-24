package xyz.junproject.backend.practice.api

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import xyz.junproject.backend.practice.FakeRunnerServer
import xyz.junproject.backend.practice.FakeRunnerServer.Companion.recordedAnswer
import xyz.junproject.backend.practice.PracticeFixtures
import xyz.junproject.backend.practice.PracticeFixtures.BASE_TESTS
import xyz.junproject.backend.practice.PracticeFixtures.GO
import xyz.junproject.backend.practice.PracticeFixtures.HEAD
import xyz.junproject.backend.practice.PracticeFixtures.JAVA
import xyz.junproject.backend.practice.PracticeFixtures.JAVASCRIPT
import xyz.junproject.backend.practice.PracticeFixtures.JAVASCRIPT_TESTS
import xyz.junproject.backend.practice.PracticeFixtures.KOTLIN
import xyz.junproject.backend.practice.PracticeFixtures.LANGUAGES_TOPIC
import xyz.junproject.backend.practice.PracticeFixtures.RUST
import xyz.junproject.backend.practice.PracticeFixtures.SUM
import xyz.junproject.backend.practice.PracticeFixtures.TYPESCRIPT
import xyz.junproject.backend.practice.PracticeFixtures.TYPESCRIPT_TESTS
import xyz.junproject.backend.practice.PracticeTestBed

/**
 * 받는 언어(명세 ⑭ §26 "backend: 받는 언어를 집합으로(러너가 켠 언어와 맞춘다 — 설정)" · §28 설정):
 * - 설정 `RUNNER_LANGUAGES`(러너의 같은 이름의 설정과 같은 값 — 쉼표 목록 · 조각의 앞뒤 공백은 뗀다 · 없거나 비면 `python` 하나).
 * - 그 밖의 언어인 문제는 목록 · 문제 읽기에는 보이되 제출은 422 `language_not_supported`(러너를 부르지 않는다).
 * - 러너에 가는 몸의 `language` 는 문제의 `practice.json` 의 값 그대로(baseline · judge 모두).
 * - backend 는 받는데 러너가 켜지 않았으면 러너가 422 `invalid_input` · `bad_language` — 지금의 길(러너의 422 가 `rejected` 가 아니면 못 씀)대로
 *   503 `runner_unavailable` · 기록 · baseline 저장 없음(조용히 통과 · 실패로 적지 않는다).
 */
class PracticeLanguagesTest {
    private val beds = mutableListOf<PracticeTestBed>()
    @AfterEach fun close() = beds.forEach { it.close() }

    private fun newBed(runnerLanguages: String? = null) = PracticeTestBed(runnerLanguages = runnerLanguages).also { bed ->
        beds += bed
        bed.source.putProblem(JAVASCRIPT, PracticeFixtures.javascriptProblem())
        bed.source.putProblem(TYPESCRIPT, PracticeFixtures.typescriptProblem())
    }

    private val javascriptAnswer = listOf("mathutil.mjs" to "export function clamp(value, low, high) { return Math.min(Math.max(value, low), high); }\nexport function sumOfEvens(values) { return 0; }\n")
    private val typescriptAnswer = listOf("mathutil.ts" to "export function clamp(value: number, low: number, high: number): number { return value; }\nexport function sumOfEvens(values: number[]): number { return 0; }\n")

    /** baseline 에는 그 언어의 러너가 실제로 준 통과의 몸으로 답한다(judge 는 기본 — 기대 목록 전부 통과) */
    private fun answerBaselineWithRecorded(bed: PracticeTestBed) {
        bed.runner.reply = { call ->
            when {
                call.mode != "baseline" -> FakeRunnerServer.defaultReply(call)
                call.json["language"] == "javascript" -> FakeRunnerServer.Reply(200, recordedAnswer("javascript-passed"))
                call.json["language"] == "typescript" -> FakeRunnerServer.Reply(200, recordedAnswer("typescript-passed"))
                else -> FakeRunnerServer.defaultReply(call)
            }
        }
    }

    private fun assertNotSupported(bed: PracticeTestBed, path: String, files: List<Pair<String, String>>, what: String) {
        val callsBefore = bed.runner.calls.size
        val response = bed.submit(path = path, files = files)
        assertEquals(422, response.status, "$what: ${response.contentAsString}")
        assertEquals("language_not_supported", bed.errorCode(response), what)
        assertEquals(callsBefore, bed.runner.calls.size, "$what: 받지 않는 언어인데 러너를 불렀다")
    }

    // 지키는 줄: §26 "backend: 받는 언어를 집합으로 — 설정" · 계약 4 "러너에 보내는 요청의 language 는 문제의 언어 그대로"
    @Test
    fun `RUNNER_LANGUAGES 에 든 언어의 문제는 받고 러너에 그 언어 그대로 간다`() {
        val bed = newBed(runnerLanguages = "python,javascript,typescript")
        answerBaselineWithRecorded(bed)

        val javascript = bed.submit(path = JAVASCRIPT, files = javascriptAnswer)
        assertEquals(200, javascript.status, javascript.contentAsString)
        assertEquals("passed", bed.data(javascript)["status"])
        assertEquals(listOf("baseline", "judge"), bed.runner.modes())
        bed.runner.calls.forEach { call -> assertEquals("javascript", call.json["language"], "${call.mode}: 러너에 간 language") }
        assertEquals(setOf("mathutil.test.mjs"), bed.runner.calls[0].decoded("tests").keys, "baseline 의 tests 는 글 저장소의 tests/")
        assertEquals(setOf("mathutil.mjs"), bed.runner.calls[0].decoded("files").keys, "baseline 의 files 는 solution/")
        assertEquals(JAVASCRIPT_TESTS, bed.runner.calls[1].expectedTests, "judge 의 기대 목록은 baseline 의 이름")
        assertEquals(JAVASCRIPT_TESTS, bed.records.baselines[Triple(JAVASCRIPT, HEAD, "1")])

        val typescript = bed.submit(path = TYPESCRIPT, files = typescriptAnswer)
        assertEquals(200, typescript.status, typescript.contentAsString)
        assertEquals(listOf("baseline", "judge"), bed.runner.calls.drop(2).map { it.mode })
        bed.runner.calls.drop(2).forEach { call -> assertEquals("typescript", call.json["language"], "${call.mode}: 러너에 간 language") }
        assertEquals(TYPESCRIPT_TESTS, bed.runner.calls[3].expectedTests)

        // python 은 그대로
        val python = bed.submit()
        assertEquals(200, python.status, python.contentAsString)
        assertEquals(listOf("python", "python"), bed.runner.calls.drop(4).map { it.json["language"] })
        assertEquals(3, bed.records.submissions.size)
    }

    // 지키는 줄: P7-2b "RUNNER_LANGUAGES 에 java · kotlin 이 든 설정에서 그 언어의 문제를 받는다" · 계약 4 "러너에 보내는 language 는 문제의 언어 그대로"
    // (받는 언어의 집합은 설정의 날것 값이라 이 줄은 지금도 초록일 수 있다 — 테스트 파일의 규칙이 들어온 뒤에도 맞는 꼴의 JVM 문제가 받아지는지를 지킨다)
    @Test
    fun `RUNNER_LANGUAGES 에 java kotlin 이 들면 그 언어의 문제를 받고 러너에 그 언어 그대로 가며 빠진 언어는 422 다`() {
        val bed = newBed(runnerLanguages = "python,java,kotlin")
        bed.source.putProblem(JAVA, PracticeFixtures.javaProblem())
        bed.source.putProblem(KOTLIN, PracticeFixtures.kotlinProblem())

        val java = bed.submit(path = JAVA, files = listOf("MathUtil.java" to "public class MathUtil {\n    public static int clamp(int value, int low, int high) { return value; }\n}\n"))
        assertEquals(200, java.status, java.contentAsString)
        assertEquals(listOf("baseline", "judge"), bed.runner.modes())
        bed.runner.calls.forEach { call -> assertEquals("java", call.json["language"], "${call.mode}: 러너에 간 language") }
        assertEquals(setOf("MathUtilTest.java"), bed.runner.calls[0].decoded("tests").keys, "baseline 의 tests 는 글 저장소의 tests/")
        assertEquals(setOf("MathUtil.java"), bed.runner.calls[0].decoded("files").keys, "baseline 의 files 는 solution/")
        assertEquals(20, bed.runner.calls[0].json["time_limit_seconds"], "러너에 간 time_limit_seconds 는 문제의 값 그대로")

        val kotlin = bed.submit(path = KOTLIN, files = listOf("MathUtil.kt" to "fun clamp(value: Int, low: Int, high: Int): Int = value\n"))
        assertEquals(200, kotlin.status, kotlin.contentAsString)
        assertEquals(listOf("baseline", "judge"), bed.runner.calls.drop(2).map { it.mode })
        bed.runner.calls.drop(2).forEach { call -> assertEquals("kotlin", call.json["language"], "${call.mode}: 러너에 간 language") }
        assertEquals(setOf("MathUtilTest.kt"), bed.runner.calls[2].decoded("tests").keys)
        assertEquals(40, bed.runner.calls[2].json["time_limit_seconds"])
        assertEquals(2, bed.records.submissions.size)

        // 목록에 없는 언어(javascript · typescript)는 그대로 422 — JVM 을 켠 것이 다른 언어를 켜지 않는다
        assertNotSupported(bed, JAVASCRIPT, javascriptAnswer, "javascript")
        assertNotSupported(bed, TYPESCRIPT, typescriptAnswer, "typescript")

        // java 만 켠 설정에서 kotlin 은 422 (두 언어가 러너의 이미지 하나를 쓰지만 backend 의 집합에서는 따로다)
        val javaOnly = newBed(runnerLanguages = "python,java")
        javaOnly.source.putProblem(KOTLIN, PracticeFixtures.kotlinProblem())
        assertNotSupported(javaOnly, KOTLIN, listOf("MathUtil.kt" to "fun clamp(value: Int, low: Int, high: Int): Int = value\n"), "kotlin (java 만 켬)")
    }

    private val goAnswer = "package mathutil\n\nfunc Clamp(value, low, high int) int { return value }\n"

    // 지키는 줄: Go 설계 5절 B2 "켠 Go 문제는 language: go 와 tests/go.mod 가 그대로 러너에 간다"
    @Test
    fun `RUNNER_LANGUAGES 에 go 가 들면 go 문제를 받고 language 와 tests 의 go mod 가 그대로 러너에 간다`() {
        val bed = newBed(runnerLanguages = "python,go")
        bed.source.putProblem(GO, PracticeFixtures.goProblem())

        val response = bed.submit(path = GO, files = listOf("mathutil.go" to goAnswer))
        assertEquals(200, response.status, response.contentAsString)
        assertEquals("passed", bed.data(response)["status"])
        assertEquals(listOf("baseline", "judge"), bed.runner.modes())
        bed.runner.calls.forEach { call ->
            assertEquals("go", call.json["language"], "${call.mode}: 러너에 간 language")
            assertEquals(30, call.json["time_limit_seconds"], "${call.mode}: 러너에 간 time_limit_seconds")
            val tests = call.decoded("tests")
            assertEquals(setOf("go.mod", "mathutil_test.go"), tests.keys, "${call.mode}: tests 는 글 저장소의 tests/")
            assertEquals("module mathutil\n\ngo 1.27\n", String(tests.getValue("go.mod")), "${call.mode}: go.mod 의 내용")
        }
        assertEquals(setOf("mathutil.go"), bed.runner.calls[0].decoded("files").keys, "baseline 의 files 는 solution/")
        assertEquals(goAnswer, String(bed.runner.calls[1].decoded("files").getValue("mathutil.go")), "judge 의 files 는 제출")

        // go 를 켜지 않은 설정에서는 422
        val withoutGo = newBed(runnerLanguages = "python,java,kotlin")
        withoutGo.source.putProblem(GO, PracticeFixtures.goProblem())
        assertNotSupported(withoutGo, GO, listOf("mathutil.go" to goAnswer), "go (켜지 않음)")
    }

    // 지키는 줄: Go 설계 5절 B3 "제출의 루트 go.mod 는 러너에 가지 않고 덮인 경로로 기록된다"
    @Test
    fun `go 제출의 루트 go mod 는 러너에 보내지 않고 덮인 경로로 싣고 기록한다`() {
        val bed = newBed(runnerLanguages = "python,go")
        bed.source.putProblem(GO, PracticeFixtures.goProblem())

        val response = bed.submit(path = GO, files = listOf("mathutil.go" to goAnswer, "go.mod" to "module mine\n\ngo 1.20\n"))
        assertEquals(200, response.status, response.contentAsString)
        val judge = bed.runner.calls.single { it.mode == "judge" }
        assertEquals(setOf("mathutil.go"), judge.decoded("files").keys, "제출의 go.mod 를 러너에 보냈다")
        assertEquals("module mathutil\n\ngo 1.27\n", String(judge.decoded("tests").getValue("go.mod")), "go.mod 는 문제의 것")
        assertEquals(listOf("go.mod"), bed.data(response)["overwritten_paths"], "응답의 덮인 경로")
        assertEquals(listOf("go.mod"), bed.records.submissions.single().overwrittenPaths, "기록의 덮인 경로")
    }

    private val rustAnswer = "pub fn clamp(value: i32, _low: i32, _high: i32) -> i32 { value }\n"

    // 지키는 줄: Rust 설계 4.1 "python,rust 를 켠 시험" — 켠 Rust 문제는 language: rust 와 문제의 tests/ 가 그대로 러너에 간다
    @Test
    fun `RUNNER_LANGUAGES 에 rust 가 들면 rust 문제를 받고 language 와 tests 가 그대로 러너에 간다`() {
        val bed = newBed(runnerLanguages = "python,rust")
        val problem = PracticeFixtures.rustProblem()
        bed.source.putProblem(RUST, problem)

        val response = bed.submit(path = RUST, files = listOf("src/lib.rs" to rustAnswer))
        assertEquals(200, response.status, response.contentAsString)
        assertEquals(listOf("baseline", "judge"), bed.runner.modes())
        bed.runner.calls.forEach { call ->
            assertEquals("rust", call.json["language"], "${call.mode}: 러너에 간 language")
            val tests = call.decoded("tests")
            assertEquals(setOf("Cargo.toml", "Cargo.lock", "tests/mathutil.rs"), tests.keys, "${call.mode}: tests 는 글 저장소의 tests/")
            tests.forEach { (path, bytes) -> assertEquals(String(problem.getValue("tests/$path")), String(bytes), "${call.mode}: $path 의 내용") }
        }
        assertEquals(rustAnswer, String(bed.runner.calls[1].decoded("files").getValue("src/lib.rs")), "judge 의 files 는 제출")

        // rust 를 켜지 않은 설정에서는 422
        val withoutRust = newBed(runnerLanguages = "python,go")
        withoutRust.source.putProblem(RUST, problem)
        assertNotSupported(withoutRust, RUST, listOf("src/lib.rs" to rustAnswer), "rust (켜지 않음)")
    }

    // 지키는 줄: Rust 설계 2.4 "빌드 설정은 문제의 것이다" · "첫 조각이 tests 인 파일은 테스트와 같은 경로여도 (러너가) 거절한다"
    // → backend 가 문제와 같은 경로를 빼고 보내야 이어 쓴 제출이 거절되지 않는다. 문제에 없는 tests/ 의 파일은 그대로 보내 러너가 판정한다.
    @Test
    fun `rust 제출의 Cargo toml Cargo lock 과 문제에 있는 tests 의 파일은 빼고 보내고 덮인 경로로 싣고 기록한다`() {
        val bed = newBed(runnerLanguages = "python,rust")
        val problem = PracticeFixtures.rustProblem()
        bed.source.putProblem(RUST, problem)

        val response = bed.submit(path = RUST, files = listOf(
            "src/lib.rs" to rustAnswer,
            "Cargo.toml" to "[package]\nname = \"mine\"\n",
            "Cargo.lock" to "version = 3\n",
            "tests/mathutil.rs" to "#[test]\nfn clamp_low() {}\n",
            "tests/mine.rs" to "#[test]\nfn mine() {}\n",
        ))
        assertEquals(200, response.status, response.contentAsString)
        val judge = bed.runner.calls.single { it.mode == "judge" }
        assertEquals(setOf("src/lib.rs", "tests/mine.rs"), judge.decoded("files").keys, "문제와 같은 경로를 보냈거나 다른 파일을 뺐다")
        val overwritten = listOf("Cargo.lock", "Cargo.toml", "tests/mathutil.rs")
        overwritten.forEach { path ->
            assertEquals(String(problem.getValue("tests/$path")), String(judge.decoded("tests").getValue(path)), "$path 는 문제의 것")
        }
        assertEquals(overwritten, bed.data(response)["overwritten_paths"], "응답의 덮인 경로")
        assertEquals(overwritten, bed.records.submissions.single().overwrittenPaths, "기록의 덮인 경로")
    }

    // 지키는 줄: §28 "RUNNER_LANGUAGES … 조각의 앞뒤 공백은 뗀다"(러너와 같은 읽기) · 계약 1 "그 밖의 언어인 문제는 목록 · 문제 읽기에는 보이되 제출은 422"
    @Test
    fun `조각의 앞뒤 공백은 떼고 목록에 없는 언어의 문제는 보이되 제출은 422 language_not_supported 다`() {
        val bed = newBed(runnerLanguages = " python , javascript ")
        answerBaselineWithRecorded(bed)
        val javascript = bed.submit(path = JAVASCRIPT, files = javascriptAnswer)
        assertEquals(200, javascript.status, javascript.contentAsString)
        assertEquals(200, bed.submit().status)

        // typescript 는 받지 않는다 — 목록 · 문제 읽기(주인 · 방문자)에는 그대로 보인다
        @Suppress("UNCHECKED_CAST")
        val listed = (bed.data(bed.problems(LANGUAGES_TOPIC))["problems"] as List<Map<String, Any?>>).associate { it["path"] to it["language"] }
        assertEquals(mapOf(JAVASCRIPT to "javascript", TYPESCRIPT to "typescript"), listed)
        assertEquals(200, bed.problem(TYPESCRIPT, owner = true).status)
        assertEquals(200, bed.problem(TYPESCRIPT).status)
        assertNotSupported(bed, TYPESCRIPT, typescriptAnswer, "typescript")
    }

    // 지키는 줄: §28 "RUNNER_LANGUAGES 가 없거나 비면 python 하나"
    @Test
    fun `RUNNER_LANGUAGES 가 비었거나 공백뿐이면 python 하나다`() {
        listOf("", "   ").forEach { value ->
            val bed = newBed(runnerLanguages = value)
            assertEquals(200, bed.submit().status, "'$value': python 을 받지 않았다")
            assertNotSupported(bed, JAVASCRIPT, javascriptAnswer, "'$value' javascript")
            assertNotSupported(bed, TYPESCRIPT, typescriptAnswer, "'$value' typescript")
        }
    }

    // 지키는 줄: 계약 1 "받는 언어의 집합" — python 도 집합의 한 원소다(러너가 python 을 켜지 않은 설정과 맞춘다)
    @Test
    fun `python 을 목록에 넣지 않으면 python 문제도 422 language_not_supported 다`() {
        val bed = newBed(runnerLanguages = "javascript,typescript")
        assertNotSupported(bed, SUM, listOf("sum.py" to "def add(a, b):\n    return a + b\n"), "python")
        answerBaselineWithRecorded(bed)
        assertEquals(200, bed.submit(path = TYPESCRIPT, files = typescriptAnswer).status)
    }

    // 지키는 줄: §28 "없으면 python 하나" — 설정이 없는 앱(지금의 생성자)은 지금 그대로 python 만 받는다(지금도 초록)
    @Test
    fun `설정을 주지 않은 서비스는 python 하나만 받는다`() {
        val bed = newBed()
        assertNotSupported(bed, JAVASCRIPT, javascriptAnswer, "javascript")
        assertNotSupported(bed, TYPESCRIPT, typescriptAnswer, "typescript")
        assertEquals(200, bed.submit().status)
        assertEquals(listOf("python", "python"), bed.runner.calls.map { it.json["language"] })
    }

    // 지키는 줄: 계약 1 "backend 는 받는데 러너가 켜지 않았으면 러너가 422 bad_language — 지금의 길대로(조용히 삼키지 않는다)".
    // python 으로 본다(지금도 초록 — 러너의 422 invalid_input 은 rejected 가 아니라 못 씀).
    @Test
    fun `러너가 그 언어를 켜지 않아 422 bad_language 로 답하면 503 runner_unavailable 이고 기록 저장하지 않는다`() {
        val badLanguage = FakeRunnerServer.Reply(422, """{"status":"invalid_input","reason":"bad_language"}""")
        val bed = newBed()
        bed.runner.reply = { badLanguage }
        val atBaseline = bed.submit()
        assertEquals(503, atBaseline.status, atBaseline.contentAsString)
        assertEquals("runner_unavailable", bed.errorCode(atBaseline))
        assertEquals(listOf("baseline"), bed.runner.modes(), "baseline 이 못 쓴 답인데 judge 를 불렀다")
        assertTrue(bed.records.baselines.isEmpty(), "못 쓴 답의 baseline 을 저장했다")

        bed.records.baselines[Triple(SUM, HEAD, "1")] = BASE_TESTS
        val atJudge = bed.submit()
        assertEquals(503, atJudge.status, atJudge.contentAsString)
        assertEquals("runner_unavailable", bed.errorCode(atJudge))
        assertTrue(bed.records.submissions.isEmpty(), "못 쓴 답을 기록했다: ${bed.records.submissions.map { it.status }}")
        assertFalse(atJudge.contentAsString.contains("problem_broken"), "러너의 설정 어긋남을 문제의 탈로 보았다")
    }

    // 지키는 줄: 같은 줄 — backend 가 받는 javascript 를 러너가 켜지 않은 경우(운영의 어긋남)
    @Test
    fun `backend 가 받는 javascript 를 러너가 켜지 않았으면 503 runner_unavailable 이고 기록 저장하지 않는다`() {
        val bed = newBed(runnerLanguages = "python,javascript")
        bed.runner.reply = { FakeRunnerServer.Reply(422, """{"status":"invalid_input","reason":"bad_language"}""") }
        val response = bed.submit(path = JAVASCRIPT, files = javascriptAnswer)
        assertEquals(503, response.status, response.contentAsString)
        assertEquals("runner_unavailable", bed.errorCode(response))
        assertEquals(listOf("baseline"), bed.runner.modes())
        assertEquals("javascript", bed.runner.calls.single().json["language"])
        assertTrue(bed.records.baselines.isEmpty() && bed.records.submissions.isEmpty())
    }
}
