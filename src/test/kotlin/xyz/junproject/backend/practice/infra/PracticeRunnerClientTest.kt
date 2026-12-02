package xyz.junproject.backend.practice.infra

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tools.jackson.databind.ObjectMapper
import xyz.junproject.backend.practice.FakeRunnerServer
import xyz.junproject.backend.practice.FakeRunnerServer.Companion.verdict
import xyz.junproject.backend.practice.usecase.RunFile
import xyz.junproject.backend.practice.usecase.RunMode
import xyz.junproject.backend.practice.usecase.RunRefusal
import xyz.junproject.backend.practice.usecase.RunRequest
import xyz.junproject.backend.practice.usecase.RunResult
import xyz.junproject.backend.practice.usecase.RunStatus
import xyz.junproject.backend.practice.usecase.TestOutcome
import java.net.ServerSocket
import java.time.Duration
import java.time.Instant
import java.util.Base64

/**
 * backend 가 러너를 부르는 꼴(명세 §14 P1 의 계약 · §19 "러너를 부르는 꼴" · 러너 저장소 TESTING.md 의 "정한 것") — 실제 소켓의 가짜 러너로.
 * - `POST /runs` · 머리글 `X-Runner-Secret` · `X-Request-Id` · `X-Caller-Service: backend` · `Content-Length`(chunked 아님) · 파일은 표준 base64.
 * - 리다이렉트를 따르지 않는다 · 다시 보내지 않는다 · 설정이 비면 부르지 않는다 · 기한은 호출 전체의 절대 마감.
 * - 답의 표: 200 의 판정 다섯 · 422 `rejected` → 판정 / 429 `busy` · `limit_reached` → 바쁨 · 상한 / 그 밖(503 · 401 · 413 · 422 `invalid_input` ·
 *   계약 밖의 몸 · 연결 실패) → 못 씀 / 마감 → 시간 초과.
 */
class PracticeRunnerClientTest {
    private val secret = "RUNNER-SECRET-MARKER-0123456789"
    private val runners = mutableListOf<FakeRunnerServer>()
    @AfterEach fun close() = runners.forEach { it.close() }

    private fun runner(reply: (FakeRunnerServer.Call) -> FakeRunnerServer.Reply = FakeRunnerServer::defaultReply) =
        FakeRunnerServer().also { it.reply = reply; runners += it }

    private fun client(url: String, clientSecret: String = secret) = PracticeRunnerClient(url, clientSecret, ObjectMapper())

    private val bytes = byteArrayOf(0x61, 0x0d, 0x0a, 0x09, 0x00, 0xea.toByte(), 0xb0.toByte(), 0x80.toByte())   // "a\r\n\t\0가"
    private val judgeRequest = RunRequest(RunMode.JUDGE, "python", 10, listOf(RunFile("pkg/sum.py", bytes), RunFile("empty.py", ByteArray(0))),
        listOf(RunFile("test_sum.py", "def test_one():\n    pass\n".toByteArray())), listOf("test_sum::test_one"))
    private val baselineRequest = judgeRequest.copy(mode = RunMode.BASELINE, expectedTests = null)

    private fun soon(ms: Long = 5_000): Instant = Instant.now().plusMillis(ms)

    @Test
    fun `요청은 POST runs 에 머리글 넷과 길이가 있는 JSON 몸이고 파일은 base64 다`() {
        val fake = runner()
        val result = client(fake.url).run("req-practice-1", judgeRequest, soon())
        assertTrue(result is RunResult.Verdict, result.toString())
        val call = fake.calls.single()
        assertEquals("POST", call.method)
        assertEquals("/runs", call.path)
        assertEquals(listOf(secret), call.header("X-Runner-Secret"))
        assertEquals(listOf("req-practice-1"), call.header("X-Request-Id"))
        assertEquals(listOf("backend"), call.header("X-Caller-Service"))
        assertEquals(listOf(call.body.size.toString()), call.header("Content-Length"))
        assertNull(call.header("Transfer-Encoding"), "chunked 로 보냈다")
        assertTrue(call.header("Content-Type")?.single()?.startsWith("application/json") == true)
        assertEquals(setOf("mode", "language", "time_limit_seconds", "files", "tests", "expected_tests"), call.json.keys)
        assertEquals("judge", call.json["mode"])
        assertEquals("python", call.json["language"])
        assertEquals(10, call.json["time_limit_seconds"])
        assertEquals(listOf("test_sum::test_one"), call.expectedTests)
        @Suppress("UNCHECKED_CAST")
        val files = call.json["files"] as List<Map<String, Any?>>
        assertEquals(listOf("pkg/sum.py", "empty.py"), files.map { it["path"] }, "차례 그대로")
        assertEquals(Base64.getEncoder().encodeToString(bytes), files[0]["content_base64"], "표준 base64 가 아니다")
        assertEquals(setOf("path", "content_base64"), files[0].keys)
        assertTrue(bytes.contentEquals(call.decoded("files").getValue("pkg/sum.py")))
        assertEquals(0, call.decoded("files").getValue("empty.py").size)
    }

    @Test
    fun `baseline 은 expected_tests 칸을 보내지 않는다 - null 도 준 것이다`() {
        val fake = runner()
        client(fake.url).run("req-practice-2", baselineRequest, soon())
        val call = fake.calls.single()
        assertEquals("baseline", call.json["mode"])
        assertFalse(call.json.containsKey("expected_tests"), "baseline 에 expected_tests 칸이 있다: ${String(call.body)}")
    }

    @Test
    fun `200 의 판정은 러너의 칸을 그대로 옮긴다`() {
        val fake = runner { FakeRunnerServer.Reply(200, verdict(status = "failed", tests = listOf("t::a" to "passed", "t::b" to "failed", "t::c" to "error", "t::d" to "skipped"),
            reason = "", output = "끝 부분", truncated = true, durationSeconds = 3.25, overwritten = listOf("conftest.py"), runtime = "runsc")) }
        val result = client(fake.url).run("req-practice-3", judgeRequest, soon())
        assertEquals(RunResult.Verdict(RunStatus.FAILED, "", listOf(
            TestOutcome("t::a", "passed", "", 0.01), TestOutcome("t::b", "failed", "assert 1 == 2", 0.01),
            TestOutcome("t::c", "error", "assert 1 == 2", 0.01), TestOutcome("t::d", "skipped", "assert 1 == 2", 0.01),
        ), "끝 부분", true, 3.25, listOf("conftest.py"), emptyList(), "runsc"), result)
    }

    @Test
    fun `200 의 판정 다섯과 422 rejected 는 판정이다`() {
        listOf("passed", "failed", "incomplete", "timeout", "memory_exceeded").forEach { status ->
            val result = client(runner { FakeRunnerServer.Reply(200, verdict(status = status)) }.url).run("req-p", judgeRequest, soon())
            assertEquals(RunStatus.ofWire(status), (result as? RunResult.Verdict)?.status, "$status: $result")
        }
        val rejected = client(runner { FakeRunnerServer.Reply(422, """{"status":"rejected","rejected_paths":["conftest.py","pytest.py"]}""") }.url)
            .run("req-p", judgeRequest, soon())
        assertEquals(RunStatus.REJECTED, (rejected as? RunResult.Verdict)?.status, rejected.toString())
        assertEquals(listOf("conftest.py", "pytest.py"), (rejected as RunResult.Verdict).rejectedPaths)
        assertEquals(emptyList<TestOutcome>(), rejected.tests)
    }

    @Test
    fun `429 는 몸의 status 로 바쁨과 상한을 가르고 그 밖은 못 씀이다`() {
        assertEquals(RunResult.Refused(RunRefusal.BUSY), client(runner { FakeRunnerServer.Reply(429, """{"status":"busy"}""") }.url).run("r", judgeRequest, soon()))
        assertEquals(RunResult.Refused(RunRefusal.LIMIT_REACHED), client(runner { FakeRunnerServer.Reply(429, """{"status":"limit_reached"}""") }.url).run("r", judgeRequest, soon()))
        assertEquals(RunResult.Refused(RunRefusal.UNAVAILABLE), client(runner { FakeRunnerServer.Reply(429, "Too Many Requests") }.url).run("r", judgeRequest, soon()))
    }

    @Test
    fun `러너의 오류와 계약 밖의 몸은 못 씀이다 - 조용히 통과로 보지 않는다`() {
        val replies = mapOf(
            "503 runner_error" to FakeRunnerServer.Reply(503, """{"status":"runner_error","reason":"no_image"}"""),
            "401" to FakeRunnerServer.Reply(401, """{"status":"unauthorized"}"""),
            "413" to FakeRunnerServer.Reply(413, """{"status":"too_large"}"""),
            "400" to FakeRunnerServer.Reply(400, """{"status":"invalid_input","reason":"bad_body"}"""),
            "422 invalid_input" to FakeRunnerServer.Reply(422, """{"status":"invalid_input","reason":"bad_path"}"""),
            "422 의 모르는 몸" to FakeRunnerServer.Reply(422, """{"status":"passed"}"""),
            "500" to FakeRunnerServer.Reply(500, """{"status":"passed"}"""),
            "418" to FakeRunnerServer.Reply(418, verdict()),
            "JSON 아님" to FakeRunnerServer.Reply(200, "<html>ok</html>"),
            "빈 몸" to FakeRunnerServer.Reply(200, ""),
            "배열" to FakeRunnerServer.Reply(200, "[]"),
            "모르는 상태" to FakeRunnerServer.Reply(200, verdict(status = "ok")),
            "200 의 rejected" to FakeRunnerServer.Reply(200, verdict(status = "rejected")),
            "200 의 runner_error" to FakeRunnerServer.Reply(200, """{"status":"runner_error"}"""),
            "status 가 글자 아님" to FakeRunnerServer.Reply(200, """{"status":1,"tests":[]}"""),
            "tests 가 배열 아님" to FakeRunnerServer.Reply(200, verdict().replace("\"tests\":[", "\"tests\":{\"x\":[").replace("],\"output\"", "]},\"output\"")),
            "tests 의 name 없음" to FakeRunnerServer.Reply(200, verdict().replace("\"name\":", "\"title\":")),
            "tests 칸 없음" to FakeRunnerServer.Reply(200, """{"status":"passed","output":"","output_truncated":false,"duration_seconds":1,"overwritten_paths":[],"runtime":"runc"}"""),
        )
        replies.forEach { (what, reply) ->
            val result = client(runner { reply }.url).run("req-p", judgeRequest, soon())
            assertEquals(RunResult.Refused(RunRefusal.UNAVAILABLE), result, what)
        }
    }

    @Test
    fun `연결하지 못하면 못 씀이다`() {
        val closed = ServerSocket(0).use { it.localPort }
        assertEquals(RunResult.Refused(RunRefusal.UNAVAILABLE), client("http://127.0.0.1:$closed").run("r", judgeRequest, soon()))
    }

    @Test
    fun `주소나 비밀값이 비면 부르지 않고 못 씀이다`() {
        val fake = runner()
        listOf(client("", secret), client("  ", secret), client(fake.url, ""), client(fake.url, "   ")).forEach { unconfigured ->
            assertFalse(unconfigured.available)
            assertEquals(RunResult.Refused(RunRefusal.UNAVAILABLE), unconfigured.run("r", judgeRequest, soon()))
        }
        assertEquals(0, fake.calls.size)
        assertTrue(client(fake.url).available)
    }

    @Test
    fun `리다이렉트를 따르지 않고 비밀값이 다른 곳으로 가지 않는다`() {
        val elsewhere = runner()
        val redirecting = runner { FakeRunnerServer.Reply(307, "", location = "${elsewhere.url}/runs") }
        assertEquals(RunResult.Refused(RunRefusal.UNAVAILABLE), client(redirecting.url).run("r", judgeRequest, soon()))
        assertEquals(0, elsewhere.calls.size, "리다이렉트를 따라갔다")
        assertEquals(1, redirecting.calls.size)
    }

    @Test
    fun `실패해도 다시 보내지 않는다`() {
        listOf(
            FakeRunnerServer.Reply(503, """{"status":"runner_error"}"""), FakeRunnerServer.Reply(429, """{"status":"busy"}"""),
            FakeRunnerServer.Reply(500, ""), FakeRunnerServer.Reply(200, "{"),
        ).forEach { reply ->
            val fake = runner { reply }
            client(fake.url).run("r", judgeRequest, soon())
            assertEquals(1, fake.calls.size, "러너를 두 번 이상 불렀다(${reply.status})")
        }
    }

    @Test
    fun `마감이 지나면 기다리지 않고 시간 초과이고 이미 지났으면 부르지 않는다`() {
        val slow = runner { call -> Thread.sleep(10_000); FakeRunnerServer.defaultReply(call) }
        val started = System.nanoTime()
        assertEquals(RunResult.Refused(RunRefusal.TIMEOUT), client(slow.url).run("r", judgeRequest, Instant.now().plusMillis(400)))
        val took = Duration.ofNanos(System.nanoTime() - started).toMillis()
        assertTrue(took in 350..2_000, "마감에서 끊지 않았다: ${took}ms")

        val fake = runner()
        assertEquals(RunResult.Refused(RunRefusal.TIMEOUT), client(fake.url).run("r", judgeRequest, Instant.now().minusSeconds(1)))
        assertEquals(0, fake.calls.size)
    }

    @Test
    fun `주소 끝의 빗금이 있어도 runs 로 간다`() {
        val fake = runner()
        client("${fake.url}/").run("r", judgeRequest, soon())
        assertEquals("/runs", fake.calls.single().path)
    }
}
