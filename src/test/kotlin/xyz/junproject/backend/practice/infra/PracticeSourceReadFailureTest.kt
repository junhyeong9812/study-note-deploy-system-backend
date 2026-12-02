package xyz.junproject.backend.practice.infra

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.function.ThrowingSupplier
import org.junit.jupiter.api.io.TempDir
import xyz.junproject.backend.practice.PracticeFixtures
import xyz.junproject.backend.practice.PracticeTestBed
import xyz.junproject.backend.practice.usecase.PracticeSourcePort
import xyz.junproject.backend.practice.usecase.TreeEntry
import xyz.junproject.backend.shared.infra.GitRepository
import java.io.File
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * 실습용 읽기의 실패를 드러낸다(명세 §21 "출력을 읽는 쪽이 기한 안에 끝나지 않거나 예외로 끝나면 빈 파일이 아니라 실패다 · 프로세스와 읽기에 같은 마감 하나").
 * - 실제 git: 없는 객체 ID · 없는 판 → 빈 바이트 · 빈 목록이 아니라 IllegalStateException(포트의 계약 — TESTING-practice.md "포트의 의미") ·
 *   길에서는 503 `content_unavailable`(빈 파일을 싣지 않는다).
 * - 가짜 git(셸 스크립트 — `GitRepositoryTimeoutTest` 의 꼴): 일부를 쓰고 실패로 끝남 → 실패 · 프로세스는 끝났지만 그 아래 프로세스가 출력을 쥐고 있어
 *   읽기가 끝나지 않음 → 기한 안에 실패(10초 안 — 기한은 5초 이하).
 */
class PracticeSourceReadFailureTest {
    @TempDir lateinit var temp: Path
    private val beds = mutableListOf<PracticeTestBed>()
    @AfterEach fun close() = beds.forEach { it.close() }

    private val good = "cs/algorithm/01-sample/practice/01-sum"
    private val missingId = "0123456789abcdef0123456789abcdef01234567"

    // ── 실제 git ──

    private fun realRepository(): Pair<File, String> {
        val gitWorks = try { ProcessBuilder("git", "--version").start().waitFor() == 0 } catch (_: Exception) { false }
        assumeTrue(gitWorks, "git 이 PATH 에 없다")
        val workDir = File(temp.toFile(), "work").also { it.mkdirs() }
        fun realGit(vararg arguments: String): String {
            val builder = ProcessBuilder("git", *arguments).directory(workDir).redirectErrorStream(true)
            builder.environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
            builder.environment()["GIT_CONFIG_NOSYSTEM"] = "1"
            val process = builder.start()
            val output = process.inputStream.bufferedReader().readText()
            assertTrue(process.waitFor(30, TimeUnit.SECONDS))
            assertEquals(0, process.exitValue(), "준비의 git 이 실패했다: $output")
            return output.trim()
        }
        realGit("init", "-q", "-b", "main")
        PracticeFixtures.goodProblem().forEach { (path, bytes) -> File(workDir, "$good/$path").apply { parentFile.mkdirs(); writeBytes(bytes) } }
        realGit("add", "-A")
        realGit("-c", "user.name=tester", "-c", "user.email=tester@example.invalid", "commit", "-q", "-m", "problems")
        return workDir to realGit("rev-parse", "HEAD")
    }

    private fun realGit(workDir: File) = GitRepository(workDir, "git", requestTimeout = Duration.ofSeconds(10), syncTimeout = Duration.ofSeconds(30))

    // 지키는 줄: §21 "실습용 읽기의 실패를 드러낸다 — 예외로 끝나면 빈 파일이 아니라 실패다"
    @Test
    fun `실제 git 에서 없는 객체 ID 와 없는 판은 빈 것이 아니라 IllegalStateException 이다`() {
        val (workDir, head) = realRepository()
        val git = realGit(workDir)
        assertTrue(git.listTree(head, good).isNotEmpty(), "준비: 맞는 판에서 문제를 읽지 못했다")

        val blob = runCatching { git.readBlob(missingId) }
        assertTrue(blob.isFailure, "없는 객체를 읽었다: ${blob.getOrNull()?.size}바이트")
        assertTrue(blob.exceptionOrNull() is IllegalStateException, "없는 객체: ${blob.exceptionOrNull()}")

        val tree = runCatching { git.listTree(missingId, good) }
        assertTrue(tree.isFailure, "없는 판에서 목록을 얻었다: ${tree.getOrNull()}")
        assertTrue(tree.exceptionOrNull() is IllegalStateException, "없는 판: ${tree.exceptionOrNull()}")
    }

    // 지키는 줄: §21 같은 줄 — 읽기의 실패가 길에서 빈 파일로 보이지 않는다(503 content_unavailable — TESTING-practice.md 오류의 표)
    @Test
    fun `트리 항목의 객체를 읽지 못하면 문제를 빈 파일로 싣지 않고 503 content_unavailable 이다`() {
        val (workDir, _) = realRepository()
        val git = realGit(workDir)
        // 트리 항목 하나(starter/sum.py)의 객체 ID 가 저장소에 없는 것 — 나머지는 실제 git 그대로
        val broken = object : PracticeSourcePort by git {
            override fun listTree(commit: String, folder: String): List<TreeEntry> =
                git.listTree(commit, folder).map { if (it.path == "starter/sum.py") it.copy(objectId = missingId) else it }
        }
        val bed = PracticeTestBed(sourcePort = broken).also { beds += it }
        listOf(true, false).forEach { owner ->
            val response = bed.problem(good, owner = owner)
            assertEquals(503, response.status, "owner=$owner: ${response.contentAsString}")
            assertEquals("content_unavailable", bed.errorCode(response))
        }
    }

    // ── 가짜 git ──

    private val sha = "4444444444444444444444444444444444444444"

    /** `case "$*"` 의 [branches] 를 하는 가짜 git — 그 밖은 아무것도 쓰지 않고 0 으로 끝난다 */
    private fun fakeGitRepository(vararg branches: String): GitRepository {
        val repoDir = File(temp.toFile(), "fake-repo").also { File(it, ".git").mkdirs() }
        val script = File(temp.toFile(), "git")
        script.writeText("#!/bin/sh\ncase \"\$*\" in\n" + branches.joinToString("\n") + "\n  \"rev-parse HEAD\") echo $sha;;\nesac\n")
        script.setExecutable(true)
        return GitRepository(repoDir, script.absolutePath, requestTimeout = Duration.ofMillis(500), syncTimeout = Duration.ofSeconds(2),
            terminationGrace = Duration.ofMillis(200))
    }

    private fun <T> failsWithin(seconds: Long, what: String, block: () -> T): Throwable? {
        val started = System.nanoTime()
        val result = assertTimeoutPreemptively(Duration.ofSeconds(seconds), ThrowingSupplier { runCatching(block) }, "$what: 기한 안에 끝나지 않았다")
        val took = Duration.ofNanos(System.nanoTime() - started).toMillis()
        assertTrue(result.isFailure, "$what: 실패가 아니라 값이다(${took}ms): ${result.getOrNull()}")
        return result.exceptionOrNull()
    }

    // 지키는 줄: §21 "예외로 끝나면 빈 파일이 아니라 실패다"
    @Test
    fun `git 이 일부를 쓰고 실패로 끝나면 읽기는 IllegalStateException 이다`() {
        val git = fakeGitRepository(
            "  *cat-file*) printf 'partial'; echo 'fatal: broken' >&2; exit 128;;",
            "  *ls-tree*) echo 'fatal: broken' >&2; exit 128;;",
        )
        val blob = failsWithin(10, "cat-file") { git.readBlob(missingId) }
        assertTrue(blob is IllegalStateException, "cat-file: $blob")
        val tree = failsWithin(10, "ls-tree") { git.listTree(sha, good) }
        assertTrue(tree is IllegalStateException, "ls-tree: $tree")
    }

    // 지키는 줄: §21 "출력을 읽는 쪽이 기한 안에 끝나지 않으면 실패다 · 프로세스와 읽기에 같은 마감 하나"
    @Test
    fun `git 은 끝났는데 출력을 쥔 자식이 남아 읽기가 끝나지 않으면 기한 안에 IllegalStateException 이다`() {
        val git = fakeGitRepository(
            "  *cat-file*) printf 'partial'; (sleep 15) & exit 0;;",
            "  *ls-tree*) (sleep 15) & exit 0;;",
        )
        val blob = failsWithin(10, "cat-file") { git.readBlob(missingId) }
        assertTrue(blob is IllegalStateException, "cat-file: $blob")
        val tree = failsWithin(10, "ls-tree") { git.listTree(sha, good) }
        assertTrue(tree is IllegalStateException, "ls-tree: $tree")
    }

    // ── git 을 시작하지 못함(§22) ──

    // 지키는 줄: §22 "git 을 시작하지 못하면 503 — 없는 실행 파일 · 없는 저장소 폴더로 실습용 읽기를 부르면 IllegalStateException(길에서는 503 content_unavailable — 500 이 아니다)"
    @Test
    fun `git 을 시작하지 못하면 실습용 읽기는 IllegalStateException 이고 길은 503 content_unavailable 이다`() {
        val existingDir = File(temp.toFile(), "exists").also { File(it, ".git").mkdirs() }
        val repositories = linkedMapOf(
            "없는 실행 파일" to GitRepository(existingDir, File(temp.toFile(), "no-such-git").absolutePath, requestTimeout = Duration.ofSeconds(2)),
            "없는 저장소 폴더" to GitRepository(File(temp.toFile(), "no-such-repo"), "git", requestTimeout = Duration.ofSeconds(2)),
        )
        repositories.forEach { (what, git) ->
            listOf<Pair<String, () -> Any>>(
                "currentCommit" to { git.currentCommit() },
                "listTree" to { git.listTree(sha, good) },
                "readBlob" to { git.readBlob(missingId) },
            ).forEach { (call, block) ->
                val failure = failsWithin(10, "$what $call") { block() }
                assertTrue(failure is IllegalStateException, "$what $call: $failure")
            }
            val bed = PracticeTestBed(sourcePort = git).also { beds += it }
            listOf(bed.problem(good), bed.problems("cs/algorithm/01-sample"), bed.problem(good, owner = true)).forEach { response ->
                assertEquals(503, response.status, "$what: ${response.contentAsString}")
                assertEquals("content_unavailable", bed.errorCode(response), what)
            }
        }
    }
}
