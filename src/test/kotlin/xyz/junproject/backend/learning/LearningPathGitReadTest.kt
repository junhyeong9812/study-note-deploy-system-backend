package xyz.junproject.backend.learning

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import tools.jackson.databind.json.JsonMapper
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.learning.api.LearningController
import xyz.junproject.backend.learning.domain.LearningPlan
import xyz.junproject.backend.learning.domain.PlanGroup
import xyz.junproject.backend.learning.usecase.LearningPathService
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.progress.usecase.AnswerSubmission
import xyz.junproject.backend.progress.usecase.FakeProgressRecords
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.quiz.MutableClock
import xyz.junproject.backend.quiz.domain.QuizSplitter
import xyz.junproject.backend.shared.infra.GitRepository
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * 학습 경로의 판 계산이 실제 git 저장소에서 글을 읽은 결과 — 읽는 방식(git 명령)에 기대지 않고 HTTP 의 답으로 본다.
 * 질문의 해시는 응답에 없으므로, 기대하는 글의 해시로 낸 시도가 "답함"으로 세이는지로 본다(번호 · 해시가 같은 시도만 세인다).
 * 장애는 실제 git 앞에 둔 셸 스크립트로 만든다. git 이 PATH 에 없으면 건너뛴다.
 */
class LearningPathGitReadTest {
    @TempDir lateinit var temp: Path

    private val repoDir by lazy { File(temp.toFile(), "repo") }
    private val now = Instant.parse("2026-12-23T01:00:00Z")
    private val clock = MutableClock(now)
    private val records = FakeProgressRecords()
    private val logs = LogCapture()
    private val json = JsonMapper.builder().build()
    private val services = mutableListOf<LearningPathService>()
    private val cookie = Cookie("study_visitor", "G".repeat(43))

    private fun git(vararg arguments: String): String {
        val builder = ProcessBuilder("git", *arguments).directory(repoDir).redirectErrorStream(true)
        builder.environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
        builder.environment()["GIT_CONFIG_NOSYSTEM"] = "1"
        val process = builder.start()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "git 이 끝나지 않았다: ${arguments.joinToString(" ")}")
        assertEquals(0, process.exitValue(), "준비의 git 이 실패했다(${arguments.joinToString(" ")}): $output")
        return output.trim()
    }

    private fun write(path: String, bytes: ByteArray) {
        val file = File(repoDir, path)
        file.parentFile.mkdirs()
        file.writeBytes(bytes)
    }

    private fun write(path: String, text: String) = write(path, text.toByteArray())

    private fun commit(): String {
        git("add", "-A")
        git("-c", "user.name=tester", "-c", "user.email=tester@example.invalid", "commit", "-q", "-m", "content")
        return git("rev-parse", "HEAD")
    }

    private fun questions(vararg texts: String) = "# 질문\n\n## 질문\n\n" + texts.withIndex().joinToString("\n") { (index, text) -> "${index + 1}. $text" } + "\n"
    private fun answers(count: Int) = "# 정답\n\n## 정답\n\n" + (1..count).joinToString("\n\n") { "### $it. 정답\n\n정답 $it" } + "\n"

    @BeforeEach
    fun createRepository() {
        val gitWorks = try { ProcessBuilder("git", "--version").start().waitFor() == 0 } catch (_: Exception) { false }
        assumeTrue(gitWorks, "git 이 PATH 에 없다")
        repoDir.mkdirs()
        git("init", "-q", "-b", "main")
        git("config", "core.autocrlf", "false")
        records.createVisitor(VisitorToken.hash(cookie.value), LocalDate.of(2026, 12, 23), now)
    }

    @AfterEach
    fun close() {
        services.forEach { it.close() }
        logs.close()
    }

    /** 지금 판의 트리를 만들어 둔 앱 — 그 뒤의 git 은 판 계산의 읽기뿐이다 */
    private fun mockMvc(gitCommand: String = "git", requestTimeout: Duration = Duration.ofSeconds(30)): MockMvc {
        val repository = GitRepository(repoDir, gitCommand, requestTimeout = requestTimeout)
        val plan = LearningPlan(listOf(PlanGroup("part", "Part", false, listOf("os"))))
        val tree = TreeService(repository, logs.requestLog).also { it.get("git-read-test") }
        val service = LearningPathService(plan, tree, repository, StudyProgressService(records, clock, logs.requestLog), logs.requestLog, clock = clock)
            .also { services += it }
        return MockMvcBuilders.standaloneSetup(LearningController(service, logs.requestLog)).build()
    }

    private fun MockMvc.os(): MockHttpServletResponse =
        perform(MockMvcRequestBuilders.get("/api/learning/path").param("id", "cs/os").cookie(cookie)).andReturn().response

    /** 주제 이름 → (상태, 질문 수, 답한 수) */
    @Suppress("UNCHECKED_CAST")
    private fun topicsOf(response: MockHttpServletResponse): Map<String, Triple<Any?, Any?, Any?>> {
        assertEquals(200, response.status, response.contentAsString)
        val data = (json.readValue(response.contentAsByteArray, Map::class.java) as Map<String, Any?>)["data"] as Map<String, Any?>
        return (data["topics"] as List<Map<String, Any?>>).associate { it["name"] as String to Triple(it["state"], it["questions_total"], it["questions_answered"]) }
    }

    /** 이 글([texts] — 번호 줄부터의 글)의 해시로 답을 낸다 */
    private fun answer(topic: String, vararg texts: String) = texts.forEachIndexed { index, text ->
        val visitor = records.visitorsByHash.getValue(VisitorToken.hash(cookie.value))
        val hash = QuizSplitter.questionHash("${index + 1}. $text")
        records.put(visitor.id, AnswerSubmission(UUID.randomUUID(), "cs/os/$topic", index + 1, "답", "a".repeat(40), hash), now)
    }

    @Test
    fun `글의 꼴이 달라도 주제마다 제 글의 번호와 해시로 세고 쪼갤 수 없는 주제는 no_quiz 다`() {
        val large = "큰 글 " + "가나다라마바사 abc ".repeat(20_000)      // 약 520KB — 바이트와 글자 수가 다르다
        fun quiz(topic: String, vararg texts: String) {
            write("cs/os/$topic/1-question.md", questions(*texts))
            write("cs/os/$topic/3-answer.md", answers(texts.size))
            answer(topic, *texts)
        }
        quiz("01-plain", "무엇인가?", "왜인가?")
        quiz("02-언어-특성", "한글 경로의 질문은?")
        quiz("03-large", large, "큰 글 뒤의 질문은?")
        quiz("04 빈 칸 blob 12", "이름에 빈칸이 있는 질문은?")
        quiz("05-line\nbreak", "줄바꿈이 든 이름")               // git 이 따옴표로 감싸 내므로 트리의 이 영역에 없다
        write("cs/os/06-crlf/1-question.md", questions("첫 줄\n   둘째 줄").replace("\n", "\r\n"))
        write("cs/os/06-crlf/3-answer.md", answers(1).replace("\n", "\r\n"))
        answer("06-crlf", "첫 줄\n   둘째 줄")
        write("cs/os/07-no-final-newline/1-question.md", questions("끝에 줄바꿈이 없는 글은?").trimEnd())
        write("cs/os/07-no-final-newline/3-answer.md", answers(1).trimEnd())
        answer("07-no-final-newline", "끝에 줄바꿈이 없는 글은?")
        write("cs/os/08-broken-utf8/1-question.md", "## 질문\n\n1. 깨진 ".toByteArray() + byteArrayOf(0xFF.toByte(), 0xEA.toByte(), 0xB0.toByte(), 0) + " 글자\n".toByteArray())
        write("cs/os/08-broken-utf8/3-answer.md", answers(1))
        answer("08-broken-utf8", "깨진 \uFFFD\uFFFD\u0000 글자")
        write("cs/os/10-no-answer/1-question.md", questions("정답 글이 없다"))
        write("cs/os/11-empty-question/1-question.md", "")
        write("cs/os/11-empty-question/3-answer.md", answers(1))
        write("cs/os/12-empty-answer/1-question.md", questions("정답 글이 비었다"))
        write("cs/os/12-empty-answer/3-answer.md", "")
        write("cs/os/13-answer-folder/1-question.md", questions("정답의 자리가 폴더다"))
        write("cs/os/13-answer-folder/3-answer.md/note.txt", answers(1))
        write("cs/os/14-answer-link/1-question.md", questions("정답이 심볼릭 링크다"))
        Files.createSymbolicLink(File(repoDir, "cs/os/14-answer-link/3-answer.md").toPath(), Path.of("../01-plain/3-answer.md"))
        quiz("15-last", "맨 뒤의 질문은?")
        write("cs/os/16-reading/2-summary.md", "# 정리\n")
        commit()

        val noQuiz = Triple("no_quiz", 0, 0)
        assertEquals(linkedMapOf(
            "01-plain" to Triple("in_progress", 2, 2),
            "02-언어-특성" to Triple("in_progress", 1, 1),
            "03-large" to Triple("in_progress", 2, 2),
            "04 빈 칸 blob 12" to Triple("in_progress", 1, 1),
            "06-crlf" to Triple("in_progress", 1, 1),
            "07-no-final-newline" to Triple("in_progress", 1, 1),
            "08-broken-utf8" to Triple("in_progress", 1, 1),
            "10-no-answer" to noQuiz,
            "11-empty-question" to noQuiz,
            "12-empty-answer" to noQuiz,
            "13-answer-folder" to noQuiz,
            "14-answer-link" to noQuiz,
            "15-last" to Triple("in_progress", 1, 1),
            "16-reading" to Triple("not_started", 0, 0),
        ), topicsOf(mockMvc().os()))
    }

    @Test
    fun `트리를 만든 뒤 저장소의 판이 바뀌어도 그 트리의 판으로 읽는다`() {
        write("cs/os/01-changed/1-question.md", questions("옛 질문은?"))
        write("cs/os/01-changed/3-answer.md", answers(1))
        write("cs/os/02-removed/1-question.md", questions("지워질 질문은?"))
        write("cs/os/02-removed/3-answer.md", answers(1))
        commit()
        answer("01-changed", "옛 질문은?")
        val mvc = mockMvc()
        write("cs/os/01-changed/1-question.md", questions("새 질문은?", "더한 질문은?"))
        write("cs/os/01-changed/3-answer.md", answers(2))
        File(repoDir, "cs/os/02-removed").deleteRecursively()
        commit()

        assertEquals(mapOf("01-changed" to Triple("in_progress", 1, 1), "02-removed" to Triple("not_started", 1, 0)), topicsOf(mvc.os()))
    }

    @Test
    fun `글의 객체가 깨져 읽을 수 없으면 없는 글로 세지 않고 503 이다`() {
        write("cs/os/01-plain/1-question.md", questions("무엇인가?"))
        write("cs/os/01-plain/3-answer.md", answers(1))
        commit()
        val answerObject = git("rev-parse", "HEAD:cs/os/01-plain/3-answer.md")
        val mvc = mockMvc()
        assertTrue(File(repoDir, ".git/objects/${answerObject.take(2)}/${answerObject.drop(2)}").delete(), "준비: 객체 파일을 지우지 못했다")

        assertEquals(503, mvc.os().status)
        assertCalculationFailed("IllegalStateException")
    }

    private fun assertCalculationFailed(cause: String) {
        val failures = logs.lines.filter { it.contains("learning questions calculation failed") }
        assertEquals(1, failures.size, logs.lines.toString())
        assertTrue(failures.single().startsWith("WARN") && failures.single().contains("(held 5000ms): $cause"), failures.toString())
    }

    /** 트리를 만든 뒤의 git 을 [failure](셸 — null 이면 실행 파일이 없음)로 바꾼다 — 503 · WARN 한 줄 · 쥐는 동안 git 을 부르지 않음 · 5초 뒤 다시 계산 */
    private fun assertFailsThenRecovers(failure: String?, cause: String, requestTimeout: Duration = Duration.ofSeconds(30)) {
        write("cs/os/01-plain/1-question.md", questions("무엇인가?"))
        write("cs/os/01-plain/3-answer.md", answers(1))
        commit()
        val script = File(temp.toFile(), "git-command")
        val calls = File(temp.toFile(), "calls.log")
        fun behave(body: String) {
            script.writeText("#!/bin/sh\n$body\n")
            script.setExecutable(true)
        }
        behave("exec git \"\$@\"")
        val mvc = mockMvc(script.absolutePath, requestTimeout = requestTimeout)
        if (failure == null) check(script.delete()) else behave("echo \"\$\$\" >> '${calls.absolutePath}'\n$failure")

        val response = mvc.os()
        assertEquals(503, response.status, response.contentAsString)
        assertTrue(response.contentAsString.contains("content_unavailable"), response.contentAsString)
        assertCalculationFailed(cause)
        val pids = if (calls.exists()) calls.readLines() else emptyList()
        assertEquals(failure != null, pids.isNotEmpty(), "바꾼 git 이 불리지 않았다")
        pids.forEach { pid -> assertTrue(endsSoon(pid), "git 프로세스가 남았다: $pid") }

        clock.advance(Duration.ofSeconds(4))
        assertEquals(503, mvc.os().status)
        assertEquals(pids, if (calls.exists()) calls.readLines() else emptyList(), "실패를 쥐는 동안 git 을 다시 불렀다")

        behave("exec git \"\$@\"")
        clock.advance(Duration.ofSeconds(1))
        assertEquals(mapOf("01-plain" to Triple("not_started", 1, 0)), topicsOf(mvc.os()))
    }

    /** `/proc/<pid>` 가 없거나 좀비면 끝난 것 — 신호가 닿을 때까지 30초까지 기다린다 */
    private fun endsSoon(pid: String): Boolean {
        repeat(600) {
            val state = try { File("/proc/$pid/stat").readText().substringAfterLast(")").trim().firstOrNull() } catch (_: Exception) { null }
            if (state == null || state == 'Z') return true
            Thread.sleep(50)
        }
        return false
    }

    @Test
    fun `git 이 오류로 끝나면 503 이고 5초 뒤에 다시 계산한다`() = assertFailsThenRecovers("echo 'fatal: broken' >&2; exit 128", "IllegalStateException")

    @Test
    fun `git 이 죽으면 503 이고 5초 뒤에 다시 계산한다`() = assertFailsThenRecovers("kill -9 \$\$", "IllegalStateException")

    @Test
    fun `git 이 답하지 않으면 시간 제한에 끊어 503 이고 남는 프로세스가 없다`() =
        // 제한은 가짜 git 의 셸이 뜨고(pid 를 적고) 되살린 실제 git 이 답하기에 넉넉하고, 요청의 기다림(20초)보다 짧게
        assertFailsThenRecovers("trap '' TERM; while :; do sleep 0.1; done", "IllegalStateException", requestTimeout = Duration.ofSeconds(10))

    @Test
    fun `git 을 시작하지 못하면 503 이고 5초 뒤에 다시 계산한다`() = assertFailsThenRecovers(null, "IOException")
}
