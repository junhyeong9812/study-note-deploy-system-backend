package xyz.junproject.backend.practice.infra

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import xyz.junproject.backend.practice.PracticeFixtures
import xyz.junproject.backend.practice.PracticeTestBed
import xyz.junproject.backend.practice.usecase.PracticeSourcePort
import xyz.junproject.backend.practice.usecase.TreeEntry
import xyz.junproject.backend.practice.usecase.TreeEntryKind
import xyz.junproject.backend.shared.infra.GitRepository
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * 실습용 읽기를 실제 git 저장소로(명세 §19 "실습용 읽기" · §20 지적 4 · 5) — `GitRepository` 가 [PracticeSourcePort] 를 구현하고, 그 위의 실습 경로 전체를 HTTP 로 부른다.
 * - 바이트가 그대로다(CRLF · 끝 개행 없음 · 탭 · 한글 · 빈 파일) — 응답의 글과 러너에 간 base64 모두.
 * - 심볼릭 링크 · 서브모듈이 든 문제는 틀린 꼴(링크를 따라 읽지 않는다) · 상한(256KB · 200개 · 2MB)은 git 의 크기로.
 * - 판은 한 번 굳는다(요청 중에 HEAD 가 움직여도 한 판에서 읽고 그 판을 싣는다) · 객체는 트리 항목의 ID 로만 읽는다(경로 글자를 객체 지정자로 넘기지 않는다).
 * - `-` 로 시작하는 조각이 옵션으로 읽히지 않는다 · 숨긴 주제 아래는 저장소에 있어도 404.
 * git 이 PATH 에 없으면 건너뛴다(Docker 의 test 단계에는 git 이 있다).
 */
class PracticeSourceRealGitTest {
    @TempDir lateinit var temp: Path
    private val workDir by lazy { File(temp.toFile(), "work") }
    private val beds = mutableListOf<PracticeTestBed>()
    @AfterEach fun close() = beds.forEach { it.close() }

    private val topic = "cs/algorithm/01-sample"
    private val good = "$topic/practice/01-sum"
    private lateinit var first: String

    private fun realGit(vararg arguments: String): String {
        val builder = ProcessBuilder("git", *arguments).directory(workDir).redirectErrorStream(true)
        builder.environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
        builder.environment()["GIT_CONFIG_NOSYSTEM"] = "1"
        builder.environment()["LC_ALL"] = "C"
        val process = builder.start()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "준비의 git 이 끝나지 않았다: ${arguments.joinToString(" ")}")
        assertEquals(0, process.exitValue(), "준비의 git 이 실패했다(${arguments.joinToString(" ")}): $output")
        return output.trim()
    }

    private fun write(path: String, bytes: ByteArray) {
        val file = File(workDir, path)
        file.parentFile.mkdirs()
        file.writeBytes(bytes)
    }

    private fun writeProblem(folder: String, files: Map<String, ByteArray>) = files.forEach { (path, bytes) -> write("$folder/$path", bytes) }

    private fun commit(message: String): String {
        realGit("add", "-A")
        realGit("-c", "user.name=tester", "-c", "user.email=tester@example.invalid", "commit", "-q", "--allow-empty", "-m", message)
        return realGit("rev-parse", "HEAD")
    }

    private fun git() = GitRepository(workDir, "git", requestTimeout = Duration.ofSeconds(10), syncTimeout = Duration.ofSeconds(30))

    private fun bed(port: PracticeSourcePort = git()) = PracticeTestBed(sourcePort = port).also { beds += it }

    /** 바이트가 까다로운 파일들 */
    private val trickyFiles: Map<String, ByteArray> = linkedMapOf(
        "crlf.py" to "a = 1\r\nb = 2\r\n".toByteArray(),
        "no_newline.py" to "x = 1".toByteArray(),
        "tab.py" to "def f():\n\treturn '\t'\n".toByteArray(),
        "korean.py" to "# 한글 주석 — 따옴표 \" 역슬래시 \\\n".toByteArray(),
        "empty.py" to ByteArray(0),
        "lone_cr.py" to "a\rb\n\n\n".toByteArray(),
    )

    @BeforeEach
    fun createRepository() {
        val gitWorks = try { ProcessBuilder("git", "--version").start().waitFor() == 0 } catch (_: Exception) { false }
        assumeTrue(gitWorks, "git 이 PATH 에 없다")
        workDir.mkdirs()
        realGit("init", "-q", "-b", "main")
        realGit("config", "core.autocrlf", "false")
        write("$topic/1-question.md", "# 질문\n".toByteArray())
        write("docs/plan.md", "# 계획\nHIDDEN-PLAN\n".toByteArray())
        writeProblem(good, PracticeFixtures.goodProblem().apply {
            trickyFiles.forEach { (name, bytes) -> put("starter/$name", bytes); put("solution/$name", bytes); put("tests/t_$name", bytes) }
        })
        first = commit("problems")
    }

    @Suppress("UNCHECKED_CAST")
    private fun files(list: Any?): Map<String, String> = (list as List<Map<String, Any?>>).associate { it["path"] as String to it["content"] as String }

    @Test
    fun `지금 판은 전체 커밋 SHA 이고 트리 항목은 폴더 기준 경로와 종류와 크기를 갖는다`() {
        val git = git()
        assertEquals(first, git.currentCommit())
        assertTrue(Regex("^[0-9a-f]{40}$").matches(git.currentCommit()))
        val entries = git.listTree(first, good).associateBy { it.path }
        assertEquals(TreeEntryKind.FILE, entries.getValue("starter/sum.py").kind)
        assertEquals(PracticeFixtures.goodProblem().getValue("starter/sum.py").size.toLong(), entries.getValue("starter/sum.py").size)
        assertEquals(0L, entries.getValue("starter/empty.py").size)
        assertTrue(entries.keys.none { it.startsWith("/") || it.startsWith(good) }, entries.keys.toString())
        assertTrue(entries.values.all { Regex("^[0-9a-f]{40}$").matches(it.objectId) })
        assertTrue(trickyFiles.getValue("crlf.py").contentEquals(git.readBlob(entries.getValue("starter/crlf.py").objectId)))
    }

    @Test
    fun `없는 폴더와 파일인 경로는 빈 목록이다`() {
        val git = git()
        assertEquals(emptyList<TreeEntry>(), git.listTree(first, "$topic/practice/09-none"))
        assertEquals(emptyList<TreeEntry>(), git.listTree(first, "$good/problem.md"))
        assertEquals(emptyList<TreeEntry>(), git.listTree(first, "$topic/practice/01-su"), "이름의 앞부분만 같은 폴더를 읽었다")
    }

    @Test
    fun `판과 객체 ID 는 40자 16진만 받는다 - 경로 글자를 객체 지정자로 넘기지 않는다`() {
        val git = git()
        listOf("HEAD", "HEAD:docs/plan.md", "main", first.take(39), first.uppercase(), "$first:docs/plan.md", "--all", "").forEach { bad ->
            val read = runCatching { git.readBlob(bad) }
            assertTrue(read.isFailure, "readBlob($bad) 가 읽었다: ${read.getOrNull()?.let { String(it) }}")
            assertTrue(read.exceptionOrNull() is IllegalArgumentException, "readBlob($bad): ${read.exceptionOrNull()}")
            val list = runCatching { git.listTree(bad, good) }
            assertTrue(list.exceptionOrNull() is IllegalArgumentException, "listTree($bad): ${list.exceptionOrNull()} ${list.getOrNull()}")
        }
    }

    @Test
    fun `바이트가 그대로 응답과 러너에 간다`() {
        val bed = bed()
        val response = bed.problem(good, owner = true)
        assertEquals(200, response.status, response.contentAsString)
        val data = bed.data(response)
        val starter = files(data["starter"])
        val tests = files(data["tests"])
        trickyFiles.forEach { (name, bytes) ->
            assertEquals(String(bytes, Charsets.UTF_8), starter[name], "starter/$name")
            assertEquals(String(bytes, Charsets.UTF_8), tests["t_$name"], "tests/t_$name")
        }
        assertEquals(first, data["content_sha"])

        assertEquals(200, bed.submit(path = good).status)
        val baseline = bed.runner.calls.first()
        trickyFiles.forEach { (name, bytes) ->
            assertTrue(bytes.contentEquals(baseline.decoded("files").getValue(name)), "baseline 의 solution/$name 바이트가 바뀌었다")
            assertTrue(bytes.contentEquals(baseline.decoded("tests").getValue("t_$name")), "baseline 의 tests/t_$name 바이트가 바뀌었다")
        }
    }

    @Test
    fun `심볼릭 링크가 든 문제는 틀린 꼴이고 링크를 따라 읽지 않는다`() {
        val linked = "$topic/practice/02-linked"
        writeProblem(linked, PracticeFixtures.goodProblem())
        // cs/algorithm/01-sample/practice/02-linked/starter/plan.md → 저장소 루트의 docs/plan.md(숨김 글)
        Files.createSymbolicLink(File(workDir, "$linked/starter/plan.md").toPath(), File("../../../../../../docs/plan.md").toPath())
        Files.createSymbolicLink(File(workDir, "$linked/solution/plan.md").toPath(), File("../../../../../../docs/plan.md").toPath())
        assertTrue(File(workDir, "$linked/starter/plan.md").readText().contains("HIDDEN-PLAN"), "준비: 링크가 숨김 글을 가리키지 않는다")
        commit("symlink")
        assertEquals(TreeEntryKind.SYMLINK, git().listTree(realGit("rev-parse", "HEAD"), linked).single { it.path == "starter/plan.md" }.kind)

        val bed = bed()
        val owner = bed.problem(linked, owner = true)
        assertEquals(422, owner.status, owner.contentAsString)
        assertEquals("problem_invalid", bed.errorCode(owner))
        assertEquals(404, bed.problem(linked).status)
        assertFalse(owner.contentAsString.contains("HIDDEN-PLAN"))
        @Suppress("UNCHECKED_CAST")
        val listed = (bed.data(bed.problems(topic))["problems"] as List<Map<String, Any?>>).map { it["path"] }
        assertEquals(listOf(good), listed, "링크가 든 문제가 목록에 있거나 맞는 문제가 빠졌다")
        assertEquals(422, bed.submit(path = linked).status)
        assertEquals(0, bed.runner.calls.size)
    }

    @Test
    fun `서브모듈이 든 문제는 틀린 꼴이다`() {
        val withSubmodule = "$topic/practice/03-submodule"
        writeProblem(withSubmodule, PracticeFixtures.goodProblem())
        realGit("add", "-A")
        realGit("update-index", "--add", "--cacheinfo", "160000,$first,$withSubmodule/tests/vendor")
        realGit("-c", "user.name=tester", "-c", "user.email=tester@example.invalid", "commit", "-q", "-m", "submodule")
        val head = realGit("rev-parse", "HEAD")
        val entry = git().listTree(head, withSubmodule).single { it.path == "tests/vendor" }
        assertEquals(TreeEntryKind.SUBMODULE, entry.kind)

        val bed = bed()
        val owner = bed.problem(withSubmodule, owner = true)
        assertEquals(422, owner.status, owner.contentAsString)
        assertEquals("problem_invalid", bed.errorCode(owner))
        assertEquals(404, bed.problem(withSubmodule).status)
    }

    @Test
    fun `상한은 git 의 크기로 본다 - 256KB 200개 2MB`() {
        val cases = mapOf(
            "04-file-at-limit" to (PracticeFixtures.goodProblem().apply { put("tests/big.txt", ByteArray(262_144) { 'a'.code.toByte() }) } to 200),
            "05-file-over" to (PracticeFixtures.goodProblem().apply { put("tests/big.txt", ByteArray(262_145) { 'a'.code.toByte() }) } to 422),
            "06-files-201" to (PracticeFixtures.goodProblem().apply { (1..195).forEach { put("tests/t$it.txt", "$it\n".toByteArray()) } } to 422),
            "07-total-over" to (PracticeFixtures.goodProblem().apply { (1..9).forEach { n -> put("tests/big$n.txt", ByteArray(240_000) { ('a'.code + n).toByte() }) } } to 422),
        )
        cases.forEach { (name, problem) -> writeProblem("$topic/practice/$name", problem.first) }
        commit("limits")
        val bed = bed()
        cases.forEach { (name, problem) ->
            val response = bed.problem("$topic/practice/$name", owner = true)
            assertEquals(problem.second, response.status, "$name: ${response.contentAsString.take(200)}")
        }
    }

    @Test
    fun `요청 중에 HEAD 가 움직여도 한 판에서 읽고 그 판을 싣는다`() {
        val git = git()
        val moving = object : PracticeSourcePort by git {
            var moved = false
            override fun currentCommit(): String {
                val value = git.currentCommit()
                if (!moved) {
                    moved = true
                    write("$good/starter/sum.py", "NEW-STARTER\n".toByteArray())
                    write("$good/problem.md", "NEW-PROBLEM\n".toByteArray())
                    commit("moved")
                }
                return value
            }
        }
        val bed = bed(moving)
        val response = bed.problem(good)
        assertEquals(200, response.status, response.contentAsString)
        assertEquals(first, bed.data(response)["content_sha"])
        assertFalse(response.contentAsString.contains("NEW-STARTER") || response.contentAsString.contains("NEW-PROBLEM"), "움직인 뒤의 판을 섞어 읽었다")
        assertNotEquals(first, realGit("rev-parse", "HEAD"), "준비: HEAD 가 움직이지 않았다")
    }

    @Test
    fun `하이픈으로 시작하는 조각은 옵션으로 읽히지 않는다`() {
        val dashTopic = "--all"
        val dashProblem = "$dashTopic/practice/01-dash"
        val innerProblem = "cs/-c/practice/01-dash"
        writeProblem(dashProblem, PracticeFixtures.goodProblem(title = "하이픈 주제"))
        writeProblem(innerProblem, PracticeFixtures.goodProblem(title = "하이픈 조각"))
        commit("dash")
        val bed = bed()
        val response = bed.problem(dashProblem)
        assertEquals(200, response.status, response.contentAsString)
        assertEquals("하이픈 주제", bed.data(response)["title"])
        assertEquals(200, bed.problem(innerProblem).status)
        @Suppress("UNCHECKED_CAST")
        val listed = (bed.data(bed.problems(dashTopic))["problems"] as List<Map<String, Any?>>).map { it["path"] }
        assertEquals(listOf(dashProblem), listed)
        val missing = bed.problem("--version/practice/01-dash")
        assertEquals(404, missing.status, "없는 문제가 장애로 보였다(옵션으로 읽혔다): ${missing.contentAsString}")
    }

    @Test
    fun `숨긴 주제 아래의 문제는 저장소에 있어도 404 이고 문제 폴더가 아닌 경로도 404 다`() {
        writeProblem("docs/practice/01-sum", PracticeFixtures.goodProblem())
        writeProblem("templates/x/practice/01-sum", PracticeFixtures.goodProblem())
        write("$topic/practice/08-file", "파일\n".toByteArray())
        commit("hidden")
        val bed = bed()
        listOf("docs/practice/01-sum", "templates/x/practice/01-sum", "$topic/practice/08-file", "$topic/practice/09-none").forEach { path ->
            val response = bed.problem(path, owner = true)
            assertEquals(404, response.status, "$path: ${response.contentAsString}")
            assertEquals("problem_not_found", bed.errorCode(response))
        }
    }

    @Test
    fun `실제 문제 둘을 45초로 고친 사본이 실제 git 에서 바이트 그대로 baseline 에 간다`() {
        val real = PracticeFixtures.realProblems()
        real.forEach { (path, bytes) -> write(path, bytes) }
        listOf(PracticeFixtures.REAL_BINARY_SEARCH, PracticeFixtures.REAL_LRU).forEach { problem ->
            val json = String(real.getValue("$problem/practice.json")).replace(Regex("\"time_limit_seconds\": *[0-9]+"), "\"time_limit_seconds\": 45")
            write("$problem/practice.json", json.toByteArray())
        }
        commit("real problems")
        listOf(PracticeFixtures.REAL_BINARY_SEARCH, PracticeFixtures.REAL_LRU).forEach { problem ->
            val bed = bed()
            val response = bed.submit(path = problem, files = emptyList())
            assertEquals(200, response.status, "$problem: ${response.contentAsString}")
            val baseline = bed.runner.calls.first()
            assertEquals(45, baseline.json["time_limit_seconds"])
            val expectedSolution = real.filterKeys { it.startsWith("$problem/solution/") }.mapKeys { it.key.removePrefix("$problem/solution/") }
            val expectedTests = real.filterKeys { it.startsWith("$problem/tests/") }.mapKeys { it.key.removePrefix("$problem/tests/") }
            assertEquals(expectedSolution.keys, baseline.decoded("files").keys)
            assertEquals(expectedTests.keys, baseline.decoded("tests").keys)
            expectedSolution.forEach { (path, bytes) -> assertTrue(bytes.contentEquals(baseline.decoded("files").getValue(path)), "$problem solution/$path") }
            expectedTests.forEach { (path, bytes) -> assertTrue(bytes.contentEquals(baseline.decoded("tests").getValue(path)), "$problem tests/$path") }
        }
    }
}
