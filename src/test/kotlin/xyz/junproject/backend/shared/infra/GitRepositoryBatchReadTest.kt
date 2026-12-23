package xyz.junproject.backend.shared.infra

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.function.ThrowingSupplier
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream

/**
 * 글 여럿을 한 번에 읽기(`readFilesAt` — `git cat-file --batch`). 넘긴 글은 [GitRepository.readFileAt] 과 글자까지 같고, 넘기지 않은 경로는 하나씩 읽게 둔다.
 * 실제 git(임시 저장소)으로 답의 꼴을, 가짜 git(셸 스크립트)으로 끊김 · 모르는 꼴 · 시간 제한 · 남는 프로세스를 본다.
 */
class GitRepositoryBatchReadTest {
    @TempDir lateinit var temp: Path

    private val repoDir by lazy { File(temp.toFile(), "repo").also { it.mkdirs() } }
    private val fakeSha = "1111111111111111111111111111111111111111"

    // ── 실제 git ──

    private fun realGit(vararg arguments: String): String {
        val builder = ProcessBuilder("git", *arguments).directory(repoDir).redirectErrorStream(true)
        builder.environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
        builder.environment()["GIT_CONFIG_NOSYSTEM"] = "1"
        val process = builder.start()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "git 이 끝나지 않았다")
        assertEquals(0, process.exitValue(), "준비의 git 이 실패했다(${arguments.joinToString(" ")}): $output")
        return output.trim()
    }

    /** [files] 를 담은 커밋 하나 — 그 판의 SHA */
    private fun commit(files: Map<String, ByteArray>): String {
        assumeTrue(try { ProcessBuilder("git", "--version").start().waitFor() == 0 } catch (_: Exception) { false }, "git 이 PATH 에 없다")
        realGit("init", "-q", "-b", "main")
        realGit("config", "core.autocrlf", "false")
        files.forEach { (path, bytes) -> File(repoDir, path).also { it.parentFile.mkdirs() }.writeBytes(bytes) }
        realGit("add", "-A")
        realGit("-c", "user.name=tester", "-c", "user.email=tester@example.invalid", "commit", "-q", "-m", "content")
        return realGit("rev-parse", "HEAD")
    }

    private fun GitRepository.received(sha: String, paths: List<String>): List<Pair<String, String>> =
        mutableListOf<Pair<String, String>>().also { received -> readFilesAt(sha, paths) { path, content -> received += path to content } }

    private fun repository(gitCommand: String = "git", requestTimeout: Duration = Duration.ofSeconds(30), batchTimeout: Duration = GitRepository.BATCH_TIMEOUT) =
        GitRepository(repoDir, gitCommand, requestTimeout, batchTimeout = batchTimeout)

    @Test
    fun `넘긴 글은 하나씩 읽은 글과 글자까지 같고 물은 차례대로다`() {
        val contents = linkedMapOf(
            "cs/언어-특성/1-question.md" to "한글 글\n둘째 줄\n".toByteArray(),
            "cs/a b/빈 칸 blob 12.md" to "빈칸이 든 경로\n".toByteArray(),
            "cs/empty.md" to ByteArray(0),
            "cs/only-newline.md" to "\n".toByteArray(),
            "cs/no-final-newline.md" to "끝에 줄바꿈이 없다".toByteArray(),
            "cs/crlf.md" to "첫 줄\r\n둘째 줄\r셋째 줄\r\n".toByteArray(),
            "cs/looks-like-head.md" to "$fakeSha blob 3\nabc\n$fakeSha missing\n".toByteArray(),
            "cs/binary.md" to ByteArray(70_000) { index -> (index * 31).toByte() },
            "cs/large.md" to "큰 글 abc\n".repeat(200_000).toByteArray(),
            "cs/z.md" to "마지막\n".toByteArray(),
        )
        val sha = commit(contents)
        val git = repository()
        val received = git.received(sha, contents.keys.toList())

        assertEquals(contents.keys.toList(), received.map { it.first })
        received.forEach { (path, content) -> assertTrue(git.readFileAt(sha, path) == content, "하나씩 읽은 글과 다르다: $path") }
        assertEquals("한글 글\n둘째 줄\n", received.first().second)
        assertEquals("", received.single { it.first == "cs/empty.md" }.second)
        assertEquals("첫 줄\n둘째 줄\n셋째 줄\n", received.single { it.first == "cs/crlf.md" }.second)
    }

    @Test
    fun `없는 글과 폴더와 제어 글자가 든 경로는 넘기지 않고 그 뒤의 글은 제 글로 넘긴다`() {
        val sha = commit(mapOf("cs/a.md" to "A\n".toByteArray(), "cs/folder.md/x.md" to "X\n".toByteArray(), "cs/line\nbreak.md" to "N\n".toByteArray(), "cs/z.md" to "Z\n".toByteArray()))
        val received = repository().received(sha, listOf("cs/none.md", "cs/a.md", "cs/folder.md", "cs/line\nbreak.md", "cs/none 이름 blob 3.md", "cs/z.md"))
        assertEquals(listOf("cs/a.md" to "A\n", "cs/z.md" to "Z\n"), received)
    }

    @Test
    fun `판이 커밋이 아니면(폴더의 tree) 하나도 넘기지 않는다`() {
        val sha = commit(mapOf("docs/secret.md" to "SECRET\n".toByteArray()))
        val docsTree = realGit("rev-parse", "$sha:docs")
        assertEquals(emptyList<Any>(), repository().received(docsTree, listOf("secret.md")))
        assertEquals(emptyList<Any>(), repository().received(fakeSha, listOf("docs/secret.md")))
    }

    @Test
    fun `물음과 답이 모두 파이프보다 커도 서로 기다리지 않는다`() {
        val path = "cs/" + "long-folder-name-".repeat(6) + "/a.md"
        val content = "가나다라 abc\n".repeat(500)
        val sha = commit(mapOf(path to content.toByteArray()))
        var count = 0
        assertTimeoutPreemptively(Duration.ofSeconds(60)) {
            repository().readFilesAt(sha, List(4_000) { path }) { _, received -> if (received == content) count++ }
        }
        assertEquals(4_000, count)
    }

    @Test
    fun `내용이 머리의 크기보다 짧은 객체는 git 이 0 으로 끝나도 잘린 글로 넘기지 않고 장애다`() {
        val sha = commit(mapOf("cs/a.md" to "A\n".toByteArray(), "cs/b.md" to "글의 한 줄\n".repeat(50).toByteArray(), "cs/z.md" to "Z\n".toByteArray()))
        val blob = realGit("rev-parse", "$sha:cs/b.md")
        val objectFile = File(repoDir, ".git/objects/${blob.take(2)}/${blob.drop(2)}")
        val whole = InflaterInputStream(objectFile.inputStream()).use { it.readAllBytes() }
        assertTrue(objectFile.delete(), "준비: 객체 파일을 지우지 못했다")
        DeflaterOutputStream(objectFile.outputStream()).use { it.write(whole, 0, whole.size / 2) }

        val received = mutableListOf<String>()
        assertThrows(IllegalStateException::class.java) { repository().readFilesAt(sha, listOf("cs/a.md", "cs/b.md", "cs/z.md")) { path, _ -> received += path } }
        assertEquals(listOf("cs/a.md"), received)
    }

    // ── 가짜 git ──

    private fun fakeGit(body: String): String {
        val script = File(temp.toFile(), "git")
        script.writeText("#!/bin/sh\n$body\n")
        script.setExecutable(true)
        return script.absolutePath
    }

    /** 지금 도는 이 테스트의 가짜 git — 명령줄에 이 테스트의 임시 폴더가 든 자손(끝난 좀비는 명령줄이 없다). 셸이 무엇을 적었는지에 기대지 않는다 */
    private fun runningGits(): List<String> =
        ProcessHandle.current().descendants().toList().mapNotNull { it.info().commandLine().orElse(null) }.filter { it.contains(temp.toString()) }

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (!condition()) { check(System.nanoTime() < deadline) { "$what: ${runningGits()}" }; Thread.sleep(20) }
    }

    private fun assertNoneLeft() = waitUntil("git 프로세스가 남았다") { runningGits().isEmpty() }

    private fun failureOf(body: String, timeout: Duration = Duration.ofSeconds(30)): Throwable {
        val git = repository(fakeGit(body), timeout)
        val failure = assertTimeoutPreemptively(Duration.ofSeconds(60), ThrowingSupplier {
            assertThrows(Throwable::class.java, { git.readFilesAt(fakeSha, listOf("cs/a.md", "cs/b.md")) { _, _ -> } }, body)
        })
        assertNoneLeft()
        return failure
    }

    @Test
    fun `답이 끊기거나 꼴이 다르거나 실패로 끝나면 없음이 아니라 장애다`() {
        val good = "printf '$fakeSha blob 1\\nA\\n$fakeSha blob 1\\nB\\n'"
        listOf(
            "exit 0",
            "echo 'fatal: not a git repository' >&2; exit 128",
            "printf '$fakeSha blob 1\\nA\\n'",
            "printf '$fakeSha blob 100\\nA\\n'",
            "printf '$fakeSha blob 1\\nAAAA\\n$fakeSha blob 1\\nB\\n'",
            "printf 'what is this\\n'; sleep 100",
            "$good; printf 'more\\n'",
            "$good; exit 3",
            "printf '$fakeSha blob 1\\nA\\n'; kill -9 \$\$",
        ).forEach { body ->
            val failure = failureOf(body)
            assertTrue(failure is IllegalStateException, "[$body] → $failure")
            assertFalse(failure.message.orEmpty().contains("timeout"), "[$body] → $failure")
        }
        assertTrue(failureOf("echo 'fatal: not a git repository' >&2; exit 128").message!!.contains("not a git repository"))
        assertDoesNotThrow { repository(fakeGit(good)).readFilesAt(fakeSha, listOf("cs/a.md", "cs/b.md")) { _, _ -> } }
    }

    @Test
    fun `다음 글이 시간 제한 안에 오지 않으면 종료 신호를 무시하는 git 도 끊고 장애다`() {
        val failure = failureOf("trap '' TERM; printf '$fakeSha blob 1\\nA\\n'; while :; do sleep 0.1; done", timeout = Duration.ofSeconds(2))
        assertTrue(failure is IllegalStateException && failure.message!!.contains("git timeout(2000ms)"), failure.toString())
        assertFalse(failure is FileNotFoundException)
    }

    @Test
    fun `시간 제한은 글 하나의 것이다 - 모두 합쳐 제한을 넘어도 글이 이어 오면 끝까지 읽는다`() {
        // 간격 0.25초 · 글 하나의 제한 5초(20배) · 모두 합치면 6초
        val git = repository(fakeGit("for number in \$(seq 24); do sleep 0.25; printf '$fakeSha blob 1\\nA\\n'; done"), Duration.ofSeconds(5))
        val started = System.nanoTime()
        assertEquals(24, git.received(fakeSha, List(24) { "cs/$it.md" }).size)
        assertTrue(Duration.ofNanos(System.nanoTime() - started) > Duration.ofSeconds(5), "준비: 합이 글 하나의 제한을 넘지 않았다")
    }

    @Test
    fun `글마다 제한 안에 답해도 모두 합쳐 전체의 상한을 넘으면 끊고 장애다`() {
        // 0.1초마다 답 하나 · 글 하나의 제한 30초 · 물은 것 1,000개(다 읽으면 100초) · 전체의 상한 3초
        val git = repository(fakeGit("while :; do printf '$fakeSha blob 1\\nA\\n'; sleep 0.1; done"), batchTimeout = Duration.ofSeconds(3))
        val failure = assertTimeoutPreemptively(Duration.ofSeconds(60), ThrowingSupplier {
            assertThrows(IllegalStateException::class.java) { git.readFilesAt(fakeSha, List(1_000) { "cs/$it.md" }) { _, _ -> } }
        })
        assertTrue(failure.message!!.contains("git timeout(전체 3000ms)"), failure.toString())
        assertNoneLeft()
    }

    @Test
    fun `전체의 기본 상한은 60초다`() {
        assertEquals(Duration.ofSeconds(60), GitRepository.BATCH_TIMEOUT)
    }

    @Test
    fun `받은 글을 쓰는 시간은 글 하나의 제한에 들지 않는다`() {
        val git = repository(fakeGit("printf '$fakeSha blob 1\\nA\\n$fakeSha blob 1\\nB\\n'"), Duration.ofSeconds(5))
        val received = mutableListOf<String>()
        git.readFilesAt(fakeSha, listOf("cs/a.md", "cs/b.md")) { path, _ ->
            if (received.isEmpty()) Thread.sleep(7_000)
            received += path
        }
        assertEquals(listOf("cs/a.md", "cs/b.md"), received)
    }

    @Test
    fun `기다리는 스레드가 중단되면 git 을 남기지 않고 끝낸다`() {
        val git = repository(fakeGit("while :; do sleep 0.1; done"), Duration.ofSeconds(60))
        var failure: Throwable? = null
        val waiting = Thread { failure = runCatching { git.readFilesAt(fakeSha, listOf("cs/a.md")) { _, _ -> } }.exceptionOrNull() }.also { it.start() }
        waitUntil("가짜 git 이 불리지 않았다") { runningGits().isNotEmpty() }
        waiting.interrupt()
        waiting.join(30_000)
        assertFalse(waiting.isAlive, "중단해도 돌아오지 않았다")
        assertTrue(failure is InterruptedException, failure.toString())
        assertNoneLeft()
    }
}
