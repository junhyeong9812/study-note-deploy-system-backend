package xyz.junproject.backend.practice

import com.sun.net.httpserver.HttpServer
import jakarta.servlet.http.Cookie
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.json.JsonMapper
import xyz.junproject.backend.owner.api.OwnerCookie
import xyz.junproject.backend.owner.domain.OwnerMark
import xyz.junproject.backend.owner.usecase.OwnerJudge
import xyz.junproject.backend.practice.api.PracticeController
import xyz.junproject.backend.practice.infra.PracticeRunnerClient
import xyz.junproject.backend.practice.usecase.PracticeRecords
import xyz.junproject.backend.practice.usecase.PracticeService
import xyz.junproject.backend.practice.usecase.PracticeSourcePort
import xyz.junproject.backend.practice.usecase.PracticeSubmission
import xyz.junproject.backend.practice.usecase.PracticeSubmissionSummary
import xyz.junproject.backend.practice.usecase.StoredReview
import xyz.junproject.backend.practice.usecase.TreeEntry
import xyz.junproject.backend.practice.usecase.TreeEntryKind
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.quiz.MutableClock
import xyz.junproject.backend.shared.api.GlobalErrorHandler
import java.io.File
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.Collections
import java.util.UUID
import java.util.concurrent.Executors

/**
 * 실습 경로 테스트의 자료 — 작은 문제(맞는 꼴)와 그 꼴을 하나씩 틀리게 만드는 도구.
 * 글에는 표식이 있다: `PROBLEM-MARK`(problem.md) · `STARTER-MARK` · `TESTS-MARK`(테스트 코드) · `SOLUTION-MARK`(모범 답안) —
 * 응답 글 전체에서 테스트 · 모범 답안이 새는지 이 글자로 찾는다.
 */
object PracticeFixtures {
    const val HEAD = "1111111111111111111111111111111111111111"
    const val NEW_SHA = "4444444444444444444444444444444444444444"

    const val TOPIC = "cs/algorithm/01-sample"
    const val SUM = "$TOPIC/practice/01-sum"
    const val MAX = "$TOPIC/practice/02-max"
    /** 꼴이 틀린 문제들을 두는 주제 — 맞는 문제 하나(`01-good`)와 함께 */
    const val MIXED_TOPIC = "cs/algorithm/02-mixed"
    const val MIXED_GOOD = "$MIXED_TOPIC/practice/01-good"
    const val EMPTY_TOPIC = "cs/algorithm/03-empty"

    /** 기본 문제의 baseline 테스트 이름(가짜 러너가 baseline 에 답하는 이름) */
    val BASE_TESTS = listOf("test_sum::test_one", "test_sum::test_two")

    const val TESTS_MARK = "TESTS-MARK"
    const val SOLUTION_MARK = "SOLUTION-MARK"
    const val STARTER_MARK = "STARTER-MARK"
    const val PROBLEM_MARK = "PROBLEM-MARK"

    fun meta(language: String = "python", kind: String = "code", title: String = "두 수의 합", timeLimit: Int? = 10): String =
        buildString {
            append("{\"language\": \"$language\", \"kind\": \"$kind\", \"title\": ${JsonMapper.builder().build().writeValueAsString(title)}")
            if (timeLimit != null) append(", \"time_limit_seconds\": $timeLimit")
            append("}\n")
        }

    /** 맞는 꼴의 문제 하나(폴더 기준 상대 경로 → 바이트) */
    fun goodProblem(title: String = "두 수의 합", timeLimit: Int = 10): MutableMap<String, ByteArray> = linkedMapOf(
        "problem.md" to "# $title\n$PROBLEM_MARK 두 수를 더한다.\n".toByteArray(),
        "practice.json" to meta(title = title, timeLimit = timeLimit).toByteArray(),
        "starter/sum.py" to "def add(a, b):\n    raise NotImplementedError  # $STARTER_MARK\n".toByteArray(),
        "tests/test_sum.py" to "from sum import add\n\n\ndef test_one():  # $TESTS_MARK\n    assert add(1, 2) == 3\n\n\ndef test_two():\n    assert add(0, 0) == 0\n".toByteArray(),
        "tests/conftest.py" to "# $TESTS_MARK conftest\n".toByteArray(),
        "solution/sum.py" to "def add(a, b):\n    return a + b  # $SOLUTION_MARK\n".toByteArray(),
    )

    /** 실제 문제 둘(글 저장소 실습 가지의 사본 — `src/test/resources/practice/real/`) — 저장소 경로 → 바이트 */
    fun realProblems(): Map<String, ByteArray> {
        val root = File(requireNotNull(PracticeFixtures::class.java.getResource("/practice/real")) { "자료 practice/real 이 없다" }.toURI())
        return root.walkTopDown().filter { it.isFile }.associate { file -> file.relativeTo(root).invariantSeparatorsPath to file.readBytes() }
    }

    const val REAL_BINARY_SEARCH = "cs/algorithm/06-binary-search/practice/01-boundary-search"
    const val REAL_LRU = "cs/data-structure/10-lru-cache/practice/01-lru-cache"

    // ── 다른 언어의 문제(명세 ⑭ §26 · §28 — Node 의 `node:test`) — 기본 자료에는 넣지 않는다(테스트가 [LANGUAGES_TOPIC] 에 넣는다) ──

    const val LANGUAGES_TOPIC = "cs/algorithm/04-languages"
    const val JAVASCRIPT = "$LANGUAGES_TOPIC/practice/01-mathutil-js"
    const val TYPESCRIPT = "$LANGUAGES_TOPIC/practice/02-mathutil-ts"

    /** 러너의 실제 답(`runner-answers/javascript-passed.json` · `typescript-passed.json`)의 테스트 이름 — `<테스트 파일>::<describe>::<test>` */
    private val MATHUTIL_CASES = listOf("clamp::inside", "clamp::low", "clamp::high", "sumOfEvens::empty", "sumOfEvens::mixed", "sumOfEvens::negative")
    val JAVASCRIPT_TESTS = MATHUTIL_CASES.map { "mathutil.test.mjs::$it" }
    val TYPESCRIPT_TESTS = MATHUTIL_CASES.map { "mathutil.test.ts::$it" }

    private fun nodeTest(importPath: String) = """
        import { describe, test } from "node:test";
        import assert from "node:assert/strict";
        import { clamp, sumOfEvens } from "./$importPath";

        describe("clamp", () => {  // $TESTS_MARK
          test("inside", () => assert.equal(clamp(5, 0, 10), 5));
          test("low", () => assert.equal(clamp(-1, 0, 10), 0));
          test("high", () => assert.equal(clamp(11, 0, 10), 10));
        });
        describe("sumOfEvens", () => {
          test("empty", () => assert.equal(sumOfEvens([]), 0));
          test("mixed", () => assert.equal(sumOfEvens([1, 2, 3, 4]), 6));
          test("negative", () => assert.equal(sumOfEvens([-2, -3]), -2));
        });
    """.trimIndent() + "\n"

    /** 맞는 꼴의 javascript 문제 — `tests/mathutil.test.mjs`(Node 가 줍는 무늬) */
    fun javascriptProblem(): MutableMap<String, ByteArray> = linkedMapOf(
        "problem.md" to "# 수 다루기\n$PROBLEM_MARK clamp · sumOfEvens 를 만든다.\n".toByteArray(),
        "practice.json" to meta(language = "javascript", title = "수 다루기").toByteArray(),
        "starter/mathutil.mjs" to "export function clamp(value, low, high) { throw new Error(\"not implemented\"); }  // $STARTER_MARK\nexport function sumOfEvens(values) { throw new Error(\"not implemented\"); }\n".toByteArray(),
        "tests/mathutil.test.mjs" to nodeTest("mathutil.mjs").toByteArray(),
        "solution/mathutil.mjs" to "export function clamp(value, low, high) { return Math.min(Math.max(value, low), high); }  // $SOLUTION_MARK\nexport function sumOfEvens(values) { return values.filter((value) => value % 2 === 0).reduce((total, value) => total + value, 0); }\n".toByteArray(),
    )

    /** 맞는 꼴의 typescript 문제 — `tests/mathutil.test.ts` */
    fun typescriptProblem(): MutableMap<String, ByteArray> = linkedMapOf(
        "problem.md" to "# 수 다루기(TypeScript)\n$PROBLEM_MARK clamp · sumOfEvens 를 만든다.\n".toByteArray(),
        "practice.json" to meta(language = "typescript", title = "수 다루기(TypeScript)").toByteArray(),
        "starter/mathutil.ts" to "export function clamp(value: number, low: number, high: number): number { throw new Error(\"not implemented\"); }  // $STARTER_MARK\nexport function sumOfEvens(values: number[]): number { throw new Error(\"not implemented\"); }\n".toByteArray(),
        "tests/mathutil.test.ts" to nodeTest("mathutil.ts").toByteArray(),
        "solution/mathutil.ts" to "export function clamp(value: number, low: number, high: number): number { return Math.min(Math.max(value, low), high); }  // $SOLUTION_MARK\nexport function sumOfEvens(values: number[]): number { return values.filter((value) => value % 2 === 0).reduce((total, value) => total + value, 0); }\n".toByteArray(),
    )

    // ── Java · Kotlin 의 문제(P7-2b — JUnit Jupiter · 러너의 런처가 클래스 경로를 훑어 이름의 무늬로 테스트 클래스를 줍는다) ──

    const val JAVA = "$LANGUAGES_TOPIC/practice/03-mathutil-java"
    const val KOTLIN = "$LANGUAGES_TOPIC/practice/04-mathutil-kotlin"

    /** 맞는 꼴의 java 문제 — `tests/MathUtilTest.java`(런처가 줍는 이름의 무늬 `*Test`) */
    fun javaProblem(): MutableMap<String, ByteArray> = linkedMapOf(
        "problem.md" to "# 수 다루기(Java)\n$PROBLEM_MARK clamp 를 만든다.\n".toByteArray(),
        "practice.json" to meta(language = "java", title = "수 다루기(Java)", timeLimit = 20).toByteArray(),
        "starter/MathUtil.java" to "public class MathUtil {  // $STARTER_MARK\n    public static int clamp(int value, int low, int high) { throw new UnsupportedOperationException(); }\n}\n".toByteArray(),
        "tests/MathUtilTest.java" to ("import org.junit.jupiter.api.Test;\nimport static org.junit.jupiter.api.Assertions.assertEquals;\n\n" +
            "class MathUtilTest {  // $TESTS_MARK\n    @Test void clampInside() { assertEquals(5, MathUtil.clamp(5, 0, 10)); }\n    @Test void clampLow() { assertEquals(0, MathUtil.clamp(-1, 0, 10)); }\n}\n").toByteArray(),
        "solution/MathUtil.java" to "public class MathUtil {  // $SOLUTION_MARK\n    public static int clamp(int value, int low, int high) { return Math.min(Math.max(value, low), high); }\n}\n".toByteArray(),
    )

    /** 맞는 꼴의 kotlin 문제 — `tests/MathUtilTest.kt` */
    fun kotlinProblem(): MutableMap<String, ByteArray> = linkedMapOf(
        "problem.md" to "# 수 다루기(Kotlin)\n$PROBLEM_MARK clamp 를 만든다.\n".toByteArray(),
        "practice.json" to meta(language = "kotlin", title = "수 다루기(Kotlin)", timeLimit = 40).toByteArray(),
        "starter/MathUtil.kt" to "fun clamp(value: Int, low: Int, high: Int): Int = TODO()  // $STARTER_MARK\n".toByteArray(),
        "tests/MathUtilTest.kt" to ("import org.junit.jupiter.api.Test\nimport kotlin.test.assertEquals\n\n" +
            "class MathUtilTest {  // $TESTS_MARK\n    @Test fun clampInside() = assertEquals(5, clamp(5, 0, 10))\n    @Test fun clampLow() = assertEquals(0, clamp(-1, 0, 10))\n}\n").toByteArray(),
        "solution/MathUtil.kt" to "fun clamp(value: Int, low: Int, high: Int): Int = value.coerceIn(low, high)  // $SOLUTION_MARK\n".toByteArray(),
    )

    // ── Go 의 문제(P7-5a — 표준 testing · 러너가 `go test ./...` 로 줍는다) ──

    const val GO = "$LANGUAGES_TOPIC/practice/05-mathutil-go"

    /** 맞는 꼴의 go 문제 — `tests/go.mod`(모듈 설정은 문제의 것) · `tests/mathutil_test.go` */
    fun goProblem(): MutableMap<String, ByteArray> = linkedMapOf(
        "problem.md" to "# 수 다루기(Go)\n$PROBLEM_MARK Clamp 를 만든다.\n".toByteArray(),
        "practice.json" to meta(language = "go", title = "수 다루기(Go)", timeLimit = 30).toByteArray(),
        "starter/mathutil.go" to "package mathutil\n\nfunc Clamp(value, low, high int) int { panic(\"TODO\") } // $STARTER_MARK\n".toByteArray(),
        "tests/go.mod" to "module mathutil\n\ngo 1.27\n".toByteArray(),
        "tests/mathutil_test.go" to ("package mathutil_test\n\nimport (\n\t\"testing\"\n\n\t\"mathutil\"\n)\n\n" +
            "func TestClampLow(t *testing.T) { // $TESTS_MARK\n\tif got := mathutil.Clamp(-1, 0, 10); got != 0 {\n\t\tt.Fatalf(\"Clamp(-1, 0, 10) = %d\", got)\n\t}\n}\n").toByteArray(),
        "solution/mathutil.go" to "package mathutil\n\nfunc Clamp(value, low, high int) int { return min(max(value, low), high) } // $SOLUTION_MARK\n".toByteArray(),
    )

    // ── Rust 의 문제(P7-5b — cargo 의 통합 테스트 · 문제의 `tests/` 가 실행 폴더의 루트에 덮이므로 그 안의 `tests/` 가 cargo 의 자리다) ──

    const val RUST = "$LANGUAGES_TOPIC/practice/06-mathutil-rust"

    /** 맞는 꼴의 rust 문제 — `tests/Cargo.toml` · `tests/Cargo.lock`(빌드 설정은 문제의 것) · `tests/tests/mathutil.rs` */
    fun rustProblem(): MutableMap<String, ByteArray> = linkedMapOf(
        "problem.md" to "# 수 다루기(Rust)\n$PROBLEM_MARK clamp 를 만든다.\n".toByteArray(),
        "practice.json" to meta(language = "rust", title = "수 다루기(Rust)", timeLimit = 30).toByteArray(),
        "starter/src/lib.rs" to "pub fn clamp(_value: i32, _low: i32, _high: i32) -> i32 { todo!() } // $STARTER_MARK\n".toByteArray(),
        "tests/Cargo.toml" to ("[package]\nname = \"mathutil\"\nversion = \"0.0.0\"\nedition = \"2024\"\npublish = false\nbuild = false\nautobins = false\n\n" +
            "[lib]\ndoctest = false\n").toByteArray(),
        "tests/Cargo.lock" to "version = 4\n\n[[package]]\nname = \"mathutil\"\nversion = \"0.0.0\"\n".toByteArray(),
        "tests/tests/mathutil.rs" to "use mathutil::clamp;\n\n#[test]\nfn clamp_low() { // $TESTS_MARK\n    assert_eq!(clamp(-1, 0, 10), 0);\n}\n".toByteArray(),
        "solution/src/lib.rs" to "pub fn clamp(value: i32, low: i32, high: i32) -> i32 { value.max(low).min(high) } // $SOLUTION_MARK\n".toByteArray(),
    )
}

/**
 * 글 저장소의 가짜 — 판(commit)마다 경로 → 항목. 객체 ID 는 내용의 SHA-1(40자 16진).
 * 부른 것을 센다: [currentCommitCalls] · [listCalls](판 · 폴더) · [blobReads].
 * [afterCurrentCommit] 은 currentCommit() 이 값을 돌려준 직후에 한 번 돈다(요청 중에 HEAD 가 움직임).
 */
class FakePracticeSource : PracticeSourcePort {
    class Entry(val kind: TreeEntryKind, val bytes: ByteArray)

    var head: String = PracticeFixtures.HEAD
    /** currentCommit() 이 돌려줄 값을 바꾼다(꼴이 틀린 판) — null 이면 [head] */
    var reportedHead: String? = null
    val commits = linkedMapOf<String, MutableMap<String, Entry>>(PracticeFixtures.HEAD to linkedMapOf())
    private val blobs = Collections.synchronizedMap(linkedMapOf<String, ByteArray>())
    @Volatile var currentCommitCalls = 0
    val listCalls: MutableList<Pair<String, String>> = Collections.synchronizedList(mutableListOf())
    val blobReads: MutableList<String> = Collections.synchronizedList(mutableListOf())
    var afterCurrentCommit: (() -> Unit)? = null
    /** 참이면 모든 읽기가 장애(IllegalStateException) */
    @Volatile var failing = false

    val totalCalls: Int get() = currentCommitCalls + listCalls.size + blobReads.size

    private fun objectIdOf(kind: TreeEntryKind, bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-1").digest(kind.name.toByteArray() + bytes).joinToString("") { "%02x".format(it) }

    fun put(path: String, bytes: ByteArray, kind: TreeEntryKind = TreeEntryKind.FILE, commit: String = head) {
        commits.getOrPut(commit) { linkedMapOf() }[path] = Entry(kind, bytes)
    }

    fun putProblem(folder: String, files: Map<String, ByteArray>, commit: String = head) =
        files.forEach { (path, bytes) -> put("$folder/$path", bytes, commit = commit) }

    fun removeProblem(folder: String, commit: String = head) { commits[commit]?.keys?.removeIf { it.startsWith("$folder/") } }

    /** 새 판 — 지금 판의 항목에 [changes](경로 → 새 내용, null 이면 지움)를 얹고 HEAD 를 옮긴다 */
    fun commit(sha: String, changes: Map<String, ByteArray?>) {
        val files = LinkedHashMap(commits.getValue(head))
        changes.forEach { (path, bytes) -> if (bytes == null) files.remove(path) else files[path] = Entry(TreeEntryKind.FILE, bytes) }
        commits[sha] = files
        head = sha
    }

    override fun currentCommit(): String {
        currentCommitCalls++
        if (failing) throw IllegalStateException("git timeout (fake): rev-parse")
        val value = reportedHead ?: head
        afterCurrentCommit?.let { hook -> afterCurrentCommit = null; hook() }
        return value
    }

    override fun listTree(commit: String, folder: String): List<TreeEntry> {
        listCalls += commit to folder
        if (failing) throw IllegalStateException("git timeout (fake): ls-tree")
        require(Regex("^[0-9a-f]{40}$").matches(commit)) { "판의 꼴이 틀렸다: $commit" }
        val files = commits[commit] ?: throw IllegalStateException("모르는 판(fake): $commit")
        return files.filterKeys { it.startsWith("$folder/") }.map { (path, entry) ->
            val id = objectIdOf(entry.kind, entry.bytes)
            blobs[id] = entry.bytes
            TreeEntry(path.removePrefix("$folder/"), entry.kind, id, if (entry.kind == TreeEntryKind.SUBMODULE) null else entry.bytes.size.toLong())
        }
    }

    override fun readBlob(objectId: String): ByteArray {
        blobReads += objectId
        if (failing) throw IllegalStateException("git timeout (fake): cat-file")
        require(Regex("^[0-9a-f]{40}$").matches(objectId)) { "객체 ID 의 꼴이 틀렸다" }
        return blobs[objectId]?.copyOf() ?: throw IllegalStateException("모르는 객체(fake): $objectId")
    }
}

/**
 * 기록의 가짜 — [failing] 에 든 함수 이름은 DataAccessException(DB 장애), [exploding] 에 든 이름은 IllegalStateException(그 밖의 예외)으로 실패한다.
 * 부른 함수의 이름은 [calls] 에 남는다. 보존(50개)은 엔진 테스트가 실제 저장소로 본다 — 이 가짜는 지우지 않는다.
 */
class FakePracticeRecords : PracticeRecords {
    val baselines: MutableMap<Triple<String, String, String>, List<String>> = Collections.synchronizedMap(linkedMapOf())
    val submissions: MutableList<PracticeSubmission> = Collections.synchronizedList(mutableListOf())
    val reviews: MutableMap<UUID, StoredReview> = Collections.synchronizedMap(linkedMapOf())
    val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val failing: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
    val exploding: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())

    private fun call(name: String) {
        calls += name
        if (name in failing) throw DataAccessResourceFailureException("study db down (fake): $name")
        if (name in exploding) throw IllegalStateException("unexpected (fake): $name")
    }

    override fun findBaseline(problemPath: String, contentSha: String, epoch: String): List<String>? {
        call("findBaseline"); return baselines[Triple(problemPath, contentSha, epoch)]
    }

    override fun saveBaseline(problemPath: String, contentSha: String, epoch: String, expectedTests: List<String>, createdAt: Instant) {
        call("saveBaseline"); baselines[Triple(problemPath, contentSha, epoch)] = expectedTests.toList()
    }

    override fun recordSubmission(submission: PracticeSubmission) { call("recordSubmission"); submissions += submission }

    override fun submissionsOf(problemPath: String): List<PracticeSubmissionSummary> {
        call("submissionsOf")
        return submissions.filter { it.problemPath == problemPath }.sortedByDescending { it.submittedAt }.map { s ->
            PracticeSubmissionSummary(s.submissionId, s.submittedAt, s.status, s.tests.count { it.outcome == "passed" }, s.tests.size, s.durationMs)
        }
    }

    override fun findSubmission(submissionId: UUID): PracticeSubmission? { call("findSubmission"); return submissions.firstOrNull { it.submissionId == submissionId } }

    override fun hasSubmission(problemPath: String): Boolean { call("hasSubmission"); return submissions.any { it.problemPath == problemPath } }

    override fun findReview(submissionId: UUID): StoredReview? { call("findReview"); return reviews[submissionId] }

    override fun saveReview(submissionId: UUID, review: StoredReview): StoredReview {
        call("saveReview")
        if (submissions.none { it.submissionId == submissionId }) throw DataIntegrityViolationException("no submission (fake)")
        return reviews.putIfAbsent(submissionId, review) ?: review
    }
}

/**
 * 가짜 러너 — 실제 소켓의 JDK `HttpServer`. 받은 요청(머리글 · 몸 그대로)을 [calls] 에 남기고 [reply] 로 답한다.
 * 기본 답: baseline → `passed` 와 [PracticeFixtures.BASE_TESTS] · judge → `passed` 와 기대 목록의 이름 전부.
 */
class FakeRunnerServer : AutoCloseable {
    private val json = JsonMapper.builder().build()

    inner class Call(val method: String, val path: String, val headers: Map<String, List<String>>, val body: ByteArray) {
        @Suppress("UNCHECKED_CAST")
        val json: Map<String, Any?> by lazy { this@FakeRunnerServer.json.readValue(body, Map::class.java) as Map<String, Any?> }
        val mode: String? get() = json["mode"] as? String
        fun header(name: String): List<String>? = headers[name.lowercase()]

        /** `files` · `tests` 를 풀어 경로 → 바이트 */
        @Suppress("UNCHECKED_CAST")
        fun decoded(key: String): Map<String, ByteArray> = (json[key] as List<Map<String, Any?>>).associate { file ->
            file["path"] as String to Base64.getDecoder().decode(file["content_base64"] as String)
        }

        @Suppress("UNCHECKED_CAST")
        val expectedTests: List<String>? get() = json["expected_tests"] as List<String>?
    }

    /** [chunked] 가 참이면 길이 없이(chunked) 64KiB 씩 여러 덩이로 보낸다 — 응답 몸의 상한을 덩이마다 보는지(§22) */
    class Reply(val status: Int, val body: String, val location: String? = null, val chunked: Boolean = false)

    val calls: MutableList<Call> = Collections.synchronizedList(mutableListOf())
    @Volatile var reply: (Call) -> Reply = ::defaultReply

    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 16).also { server ->
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/") { exchange ->
            try {
                val headers = exchange.requestHeaders.entries.associate { it.key.lowercase() to it.value.toList() }
                val call = Call(exchange.requestMethod, exchange.requestURI.path, headers, exchange.requestBody.readAllBytes())
                calls += call
                val answer = reply(call)
                answer.location?.let { exchange.responseHeaders.add("Location", it) }
                val bytes = answer.body.toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "application/json")
                if (answer.chunked) {
                    exchange.sendResponseHeaders(answer.status, 0)
                    for (offset in bytes.indices step 64 * 1024) { exchange.responseBody.write(bytes, offset, minOf(64 * 1024, bytes.size - offset)); exchange.responseBody.flush() }
                } else {
                    exchange.sendResponseHeaders(answer.status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
                    if (bytes.isNotEmpty()) exchange.responseBody.write(bytes)
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { exchange.close() }
            }
        }
        server.start()
    }

    val url: String get() = "http://127.0.0.1:${server.address.port}"

    fun modes(): List<String?> = synchronized(calls) { calls.map { it.mode } }

    override fun close() = server.stop(0)

    companion object {
        private val writer = JsonMapper.builder().build()

        /** 러너의 200 몸 — [tests] 는 이름 → outcome */
        fun verdict(
            status: String = "passed",
            tests: List<Pair<String, String>> = PracticeFixtures.BASE_TESTS.map { it to "passed" },
            reason: String = "",
            output: String = "2 passed",
            truncated: Boolean = false,
            durationSeconds: Double = 1.5,
            overwritten: List<String> = emptyList(),
            runtime: String = "runc",
        ): String = writer.writeValueAsString(linkedMapOf(
            "status" to status, "reason" to reason,
            "tests" to tests.map { (name, outcome) ->
                linkedMapOf("name" to name, "outcome" to outcome, "message" to if (outcome == "passed") "" else "assert 1 == 2", "duration_seconds" to 0.01)
            },
            "output" to output, "output_truncated" to truncated, "duration_seconds" to durationSeconds,
            "overwritten_paths" to overwritten, "runtime" to runtime, "notice" to "같은 프로세스 안의 조작은 막지 못한다",
        ))

        /**
         * 러너가 실제로 준 200 의 몸(`src/test/resources/practice/runner-answers/<이름>.json` — P7-1 리뷰 2차의 실측 · Node 26 · 러너의 상한 그대로):
         * `javascript-passed` · `typescript-passed`(이름 = [PracticeFixtures.JAVASCRIPT_TESTS] · [PracticeFixtures.TYPESCRIPT_TESTS]) ·
         * `typescript-build-failed`(`incomplete` · `build_failed` · 출력에 `TS2322`) · `javascript-tool-failed`(`incomplete` · `tool_failed`) ·
         * `javascript-syntax-error`(`incomplete` · `missing_tests` — 테스트 하나의 메시지는 `test failed` 뿐이고 까닭은 출력에 있다)
         * `rust-passed` · `rust-failed` · `rust-error` · `rust-build-failed` · `rust-timeout`(상한 1초) · `rust-rejected`(422 의 몸)
         */
        fun recordedAnswer(name: String): String =
            String(requireNotNull(FakeRunnerServer::class.java.getResourceAsStream("/practice/runner-answers/$name.json")) { "자료 runner-answers/$name.json 이 없다" }.readAllBytes(), Charsets.UTF_8)

        fun defaultReply(call: FakeRunnerServer.Call): Reply = when (call.mode) {
            "baseline" -> Reply(200, verdict())
            else -> Reply(200, verdict(tests = (call.expectedTests ?: emptyList()).map { it to "passed" }))
        }
    }
}

/**
 * 실습 경로를 HTTP 로 부르는 시험대 — 실제 [PracticeController] · [PracticeService] · [PracticeRunnerClient] 위에
 * 가짜 글 저장소([FakePracticeSource]) · 가짜 러너([FakeRunnerServer] — 실제 소켓) · 가짜 기록([FakePracticeRecords]).
 * 시계는 [clock](앞으로 넘길 수 있다 — 주인 판정 · 마감 · 시각이 모두 이 시계를 본다).
 */
class PracticeTestBed(
    val records: FakePracticeRecords = FakePracticeRecords(),
    baselineEpoch: String = "1",
    /** null 이면 가짜 러너의 주소. 빈 글이면 "설정 없음" */
    runnerUrl: String? = null,
    runnerSecret: String = RUNNER_SECRET,
    val source: FakePracticeSource = FakePracticeSource().also(::installDefault),
    /** 가짜 대신 쓸 글 저장소(실제 git 의 `GitRepository`) — 주면 [source] 는 쓰이지 않는다 */
    sourcePort: PracticeSourcePort? = null,
    /**
     * 설정 `RUNNER_LANGUAGES` 의 날것 값(받는 언어 — 명세 ⑭ §26 backend). null 이면 그 인자를 주지 않는다(설정이 없는 앱과 같다).
     * 서비스의 생성자 인자 `runnerLanguages: String` 으로 넘긴다 — 이름으로 찾아 부른다(그 인자가 아직 없어도 다른 테스트가 컴파일되게 · 없으면 단언의 실패).
     */
    runnerLanguages: String? = null,
) : AutoCloseable {
    companion object {
        val NOW: Instant = Instant.parse("2026-12-02T03:00:00Z")
        const val OWNER_SECRET = "0123456789abcdef0123456789abcdef"
        const val RUNNER_SECRET = "RUNNER-SECRET-MARKER-0123456789"
        val json: JsonMapper = JsonMapper.builder().build()

        /** 기본 자료: 주제 하나에 맞는 문제 둘 · 섞인 주제에 맞는 문제 하나 */
        fun installDefault(source: FakePracticeSource) {
            source.putProblem(PracticeFixtures.SUM, PracticeFixtures.goodProblem())
            source.putProblem(PracticeFixtures.MAX, PracticeFixtures.goodProblem(title = "가장 큰 수", timeLimit = 20))
            source.putProblem(PracticeFixtures.MIXED_GOOD, PracticeFixtures.goodProblem(title = "섞인 주제의 맞는 문제"))
            source.put("${PracticeFixtures.TOPIC}/1-question.md", "# 질문\n".toByteArray())
        }
    }

    val clock = MutableClock(NOW)
    val logs = LogCapture()
    val runner = FakeRunnerServer()
    val ownerMade: Long = NOW.minusSeconds(3600).toEpochMilli()
    val client = PracticeRunnerClient(runnerUrl ?: runner.url, runnerSecret, ObjectMapper(), clock)
    val service = if (runnerLanguages == null) PracticeService(sourcePort ?: source, client, records, clock, logs.requestLog, baselineEpoch)
        else serviceWithLanguages(mapOf("source" to (sourcePort ?: source), "runner" to client, "records" to records, "clock" to clock,
            "requestLog" to logs.requestLog, "baselineEpoch" to baselineEpoch, "runnerLanguages" to runnerLanguages))

    /** [arguments] 의 이름으로 생성자를 부른다 — `runnerLanguages` 인자가 있는 생성자가 없으면 AssertionError(빨강의 까닭이 보이게) */
    private fun serviceWithLanguages(arguments: Map<String, Any>): PracticeService {
        val constructor = PracticeService::class.constructors.firstOrNull { candidate -> candidate.parameters.any { it.name == "runnerLanguages" } }
            ?: run {
                close()
                throw AssertionError("PracticeService 에 받는 언어의 자리가 없다 — 생성자 인자 runnerLanguages: String(설정 RUNNER_LANGUAGES 의 날것 값)")
            }
        val missing = constructor.parameters.filter { !it.isOptional && it.name !in arguments }
        if (missing.isNotEmpty()) {
            close()
            throw AssertionError("PracticeService 생성자에 이 시험대가 모르는 인자가 있다: ${missing.map { it.name }}")
        }
        return constructor.callBy(constructor.parameters.filter { it.name in arguments }.associateWith { arguments.getValue(it.name!!) })
    }
    val mockMvc: MockMvc = MockMvcBuilders
        .standaloneSetup(PracticeController(service, logs.requestLog, OwnerJudge(OWNER_SECRET, clock, logs.requestLog)))
        .setControllerAdvice(GlobalErrorHandler(logs.requestLog)).build()

    override fun close() {
        runner.close()
        logs.close()
    }

    fun ownerCookie() = Cookie(OwnerCookie.NAME, OwnerMark.value(OWNER_SECRET, ownerMade))

    fun perform(builder: MockHttpServletRequestBuilder, owner: Boolean): MockHttpServletResponse =
        mockMvc.perform(if (owner) builder.cookie(ownerCookie()) else builder).andReturn().response

    fun problems(topic: String, owner: Boolean = false) = perform(MockMvcRequestBuilders.get("/api/practice/problems").param("topic", topic), owner)
    fun problem(path: String, owner: Boolean = false) = perform(MockMvcRequestBuilders.get("/api/practice/problem").param("path", path), owner)
    fun solution(path: String, owner: Boolean = true) = perform(MockMvcRequestBuilders.get("/api/practice/solution").param("path", path), owner)
    fun submissions(path: String, owner: Boolean = true) = perform(MockMvcRequestBuilders.get("/api/practice/submissions").param("path", path), owner)
    fun submission(id: String, owner: Boolean = true) = perform(MockMvcRequestBuilders.get("/api/practice/submissions/$id"), owner)

    fun submitRaw(body: ByteArray, owner: Boolean = true, customize: (MockHttpServletRequestBuilder) -> MockHttpServletRequestBuilder = { it }) =
        perform(customize(MockMvcRequestBuilders.post("/api/practice/submissions").contentType(MediaType.APPLICATION_JSON).content(body)), owner)

    fun submitBody(path: String, files: List<Pair<String, String>>, extra: Map<String, Any?> = emptyMap()): ByteArray =
        json.writeValueAsBytes(linkedMapOf<String, Any?>("path" to path, "files" to files.map { (p, c) -> linkedMapOf("path" to p, "content" to c) }) + extra)

    /** 기본 문제에 정답 풀이를 낸다 */
    fun submit(
        path: String = PracticeFixtures.SUM,
        files: List<Pair<String, String>> = listOf("sum.py" to "def add(a, b):\n    return a + b\n"),
        owner: Boolean = true,
        extra: Map<String, Any?> = emptyMap(),
    ) = submitRaw(submitBody(path, files, extra), owner)

    fun body(response: MockHttpServletResponse): Map<String, Any?> {
        @Suppress("UNCHECKED_CAST")
        return json.readValue(response.contentAsString, Map::class.java) as Map<String, Any?>
    }

    @Suppress("UNCHECKED_CAST")
    fun data(response: MockHttpServletResponse): Map<String, Any?> = body(response)["data"] as Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    fun errorCode(response: MockHttpServletResponse): Any? = (body(response)["error"] as Map<String, Any?>?)?.get("code")

    @Suppress("UNCHECKED_CAST")
    fun errorDetail(response: MockHttpServletResponse): Any? = (body(response)["error"] as Map<String, Any?>?)?.get("detail")
}
