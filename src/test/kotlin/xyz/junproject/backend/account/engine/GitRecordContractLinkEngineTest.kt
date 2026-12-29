package xyz.junproject.backend.account.engine

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.mock.web.MockHttpServletResponse
import xyz.junproject.backend.account.GitRecordContractGitHub
import xyz.junproject.backend.account.GitRecordContractReading
import xyz.junproject.backend.account.GitRecordContractRepository
import xyz.junproject.backend.account.GitRecordContractSettings
import xyz.junproject.backend.account.SOME_LINK_ID
import xyz.junproject.backend.account.SignupApplication
import xyz.junproject.backend.account.SignupApplication.Companion.assertError
import xyz.junproject.backend.account.SignupApplication.Companion.assertNotStored
import xyz.junproject.backend.account.SignupApplication.Companion.bodyOf
import xyz.junproject.backend.account.SignupApplication.Companion.dataOf
import xyz.junproject.backend.account.VISITOR_COOKIE
import xyz.junproject.backend.account.gitRecord
import xyz.junproject.backend.account.gitRecordPost
import xyz.junproject.backend.account.GIT_RECORD_POSTS
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.progress.engine.EngineSupport
import java.time.Instant
import java.util.Base64

/** 저장소의 확인 · 연결 · 끊기(계약 3 · 3.1절 · I31 · I32 · I42) */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GitRecordContractLinkEngineTest {
    private val bed = GitRecordContractBed("git_record_contract_link")
    private val github get() = bed.github
    private lateinit var logs: LogCapture

    @AfterAll fun close() = bed.close()
    @BeforeEach fun clear() { bed.clear(); logs = LogCapture() }
    @AfterEach fun closeLogs() = logs.close()

    private fun refused(status: Int, code: String, response: MockHttpServletResponse, what: String = code) { assertError(status, code, response, what); assertNotStored(response, what) }
    @Suppress("UNCHECKED_CAST")
    private fun repositoryOf(response: MockHttpServletResponse) = dataOf(response, "check").also { assertEquals(setOf("repository"), it.keys) }["repository"] as Map<String, Any?>
    @Suppress("UNCHECKED_CAST")
    private fun linkOf(response: MockHttpServletResponse) = dataOf(response, "link").also { assertEquals(setOf("link"), it.keys) }["link"] as Map<String, Any?>

    @Test
    fun `확인은 저장소 하나를 보이고 목록만 읽는 토큰을 쓰며 아무 줄도 쓰지 않는다`() {
        val person = bed.person(7101)
        assertEquals(mapOf("available" to true, "install_url" to "https://github.com/apps/${GitRecordContractSettings.SLUG}/installations/new", "link" to null), person.view())
        assertNotStored(bed.application.gitRecord(person.cookie), "GET")
        assertEquals(0, github.received.size, "GET 이 GitHub 에 닿았다")
        val response = person.post("check")
        assertNotStored(response, "check")
        val shown = repositoryOf(response)
        assertEquals(setOf("id", "name", "private", "fork"), shown.keys)
        assertEquals(listOf<Any?>(person.repository.id, true, false), listOf((shown["id"] as Number).toLong(), shown["private"], shown["fork"]))
        assertTrue(GitRecordContractReading.isNameOf(shown["name"], person.login, person.repository.name), shown.toString())
        person.repository.isPrivate = false; person.repository.fork = true
        repositoryOf(person.post("check")).let { assertEquals(false to true, it["private"] to it["fork"]) }
        assertNull(person.row())
        val issued = github.received.filter { it.isTokenIssue }
        assertTrue(issued.isNotEmpty() && issued.all { it.json["permissions"] == mapOf("metadata" to "read") }, issued.map { it.body }.toString())
        assertEquals(emptyList<Any>(), github.writes)
        assertEquals(emptyList<String>(), github.unknown.toList())
    }

    @Test
    fun `App 의 증명과 머리글이 정한 꼴이다`() {
        val person = bed.person(7102)
        val asked = Instant.now().epochSecond
        repositoryOf(person.post("check"))
        val decoder = Base64.getUrlDecoder()
        github.received.filter { it.isInstallationLookup || it.isTokenIssue }.also { assertTrue(it.size >= 2) }.forEach { request ->
            val claims = GitRecordContractGitHub.objectOf(decoder.decode(request.authorization.split('.')[1]).toString(Charsets.UTF_8))
            assertEquals(GitRecordContractSettings.CLIENT_ID, claims["iss"])
            assertNotEquals(bed.settings["GITHUB_OAUTH_CLIENT_ID"], claims["iss"], "로그인의 client id 로 증명했다")
            val issued = (claims["iat"] as Number).toLong()
            assertTrue(issued - (asked - 60) in 0..10, "iat 는 지금 − 60초: ${issued - asked}")
            assertEquals(600L, (claims["exp"] as Number).toLong() - issued, "exp 는 지금 + 9분")
        }
        github.received.forEach { assertEquals("2026-03-10", it.headers["x-github-api-version"], it.toString()) }
        assertEquals(setOf("api.github.com"), github.hosts.toSet())
    }

    @Test
    fun `확인의 낱말은 정한 차례로 처음 걸린 것이고 연결도 같은 것을 다시 본다`() {
        val person = bed.person(7103)
        val installation = person.installation
        val repository = person.repository
        val another = GitRecordContractRepository(1, person.login, person.githubId, "another")
        fun word(status: Int, code: String) {
            listOf("check" to { person.post("check") }, "link" to { person.link() }).forEach { (name, ask) ->
                bed.forgetRequestCounts()
                refused(status, code, ask(), "$name $code")
            }
            assertNull(person.row(), code)
        }
        // 모든 것이 어긋난 데서 앞의 것부터 하나씩 고친다
        github.installations.clear()
        bed.database.jdbc.update("UPDATE account SET github_login = NULL WHERE id = ?", person.accountId)
        word(409, "account_mismatch")
        assertEquals(0, github.received.size, "이름이 없는데 GitHub 에 물었다")
        bed.database.jdbc.update("UPDATE account SET github_login = ? WHERE id = ?", person.login, person.accountId)
        word(409, "not_installed")
        github.installations += installation
        installation.accountId = 1; installation.suspended = true; installation.contents = "read"; installation.selection = "all"
        installation.repositories.clear(); repository.ownerId = 1; repository.archived = true
        word(409, "account_mismatch"); installation.accountId = person.githubId
        word(409, "installation_suspended"); installation.suspended = false
        word(409, "permission_missing"); installation.contents = null
        word(409, "permission_missing"); installation.contents = "write"
        word(409, "all_repositories"); installation.selection = "selected"
        word(409, "no_repository"); installation.repositories += listOf(repository, another)
        word(409, "too_many_repositories"); installation.repositories -= another
        word(409, "account_mismatch"); repository.ownerId = person.githubId
        word(409, "repository_archived"); repository.archived = false; repository.disabled = true
        word(409, "repository_archived"); repository.disabled = false
        bed.forgetRequestCounts()
        repositoryOf(person.post("check"))
        assertTrue(github.writes.isEmpty())
    }

    @Test
    fun `GitHub 의 장애는 503 이고 증명이 거절되면 잘못 설정된 것이라고 말하며 GitHub 의 글은 나오지 않는다`() {
        val person = bed.person(7104)
        val cases = linkedMapOf<String, Pair<GitRecordContractGitHub.Answer, String>>(
            "500" to (github.refusal(500, "x") to "github_unavailable"), "429" to (github.refusal(429, "x", mapOf("retry-after" to "60")) to "github_unavailable"),
            "한도 403" to (github.refusal(403, "API rate limit exceeded", mapOf("x-ratelimit-remaining" to "0")) to "github_unavailable"), "모르는 4xx" to (github.refusal(418, "x") to "github_unavailable"),
            "JSON 이 아님" to (github.answer(200, "<html>") to "github_unavailable"), "빈 객체" to (github.answer(200, "{}") to "github_unavailable"),
            "1MB 넘는 답" to (github.answer(200, """{"id":1,"pad":"${"x".repeat(1_100_000)}"}""") to "github_unavailable"),
            "옮겨 감" to (GitRecordContractGitHub.Answer(302, "{}", mapOf("Location" to "https://elsewhere.example/x")) to "github_unavailable"), "끊김" to (github.silence to "github_unavailable"),
        )
        val stages = linkedMapOf<String, (GitRecordContractGitHub.Request) -> Boolean>("설치" to { it.isInstallationLookup }, "토큰" to { it.isTokenIssue }, "목록" to { it.isRepositoryList })
        stages.forEach { (stage, matches) ->
            (cases + if (stage != "목록") mapOf("401" to (github.refusal(401, "x") to "git_record_misconfigured")) else emptyMap()).forEach { (what, expected) ->
                bed.forgetRequestCounts()
                github.before = { request -> expected.first.takeIf { matches(request) } }
                refused(503, expected.second, person.post("check"), "$stage $what")
            }
            bed.forgetRequestCounts()
            github.before = { request -> github.refusal(500, "x").takeIf { matches(request) } }
            refused(503, "github_unavailable", person.link(), "연결 $stage")
        }
        assertNull(person.row())
        assertFalse("elsewhere.example" in github.hosts, "리다이렉트를 따라갔다")
        assertTrue(logs.lines.none { GitRecordContractGitHub.MESSAGE_MARKER in it || GitRecordContractGitHub.TOKEN_MARKER in it || person.repository.name in it }, "로그에 GitHub 의 글 · 토큰 · 저장소 이름이 있다")
    }

    @Test
    fun `연결하면 줄을 쓰고 첫 저장이 이어지며 보이는 칸이 정한 것뿐이다`() {
        val person = bed.person(7105)
        person.attempt("2026-12-20 10:00", "답")
        val started = Instant.now().minusSeconds(1)
        val response = person.link()
        assertNotStored(response, "link")
        val link = linkOf(response)
        assertEquals(setOf("link_id", "repository_name", "private", "state", "reason", "saving", "last_success_at", "last_attempt_at", "next_manual_save_at", "settings_url", "overdue", "next_auto_save_at"), link.keys)
        assertEquals(listOf("linked", null, true, true, null), listOf("state", "reason", "private", "saving", "last_success_at").map { link[it] })
        assertEquals("https://github.com/settings/installations/${person.installation.id}", link["settings_url"])
        assertTrue(GitRecordContractReading.isNameOf(link["repository_name"], person.login, person.repository.name), link.toString())
        person.finish()
        val after = person.linkView()
        assertEquals(listOf("linked", null, false), listOf(after["state"], after["reason"], after["saving"]))
        val attempted = Instant.parse(after["last_attempt_at"] as String)
        assertTrue(attempted in started..Instant.now() && Instant.parse(after["last_success_at"] as String) >= attempted.minusSeconds(1), after.toString())
        assertTrue(after.filterKeys { it.endsWith("_at") }.values.all { (it as String).endsWith("Z") }, "UTC 가 아니다 $after")
        assertEquals(300L, java.time.Duration.between(attempted, Instant.parse(after["next_manual_save_at"] as String)).toSeconds())
        val row = person.row()!!
        assertEquals(listOf(person.installation.id, person.repository.id, true, 0), listOf(row["installation_id"], row["repository_id"], row["is_private"], row["failures"]))
        assertEquals(row["link_id"].toString(), link["link_id"])
        assertEquals(link["link_id"], after["link_id"])
        assertEquals(setOf("cs/os/process.md"), person.repository.recordFiles().keys)
        person.allowSave()
        assertNull(person.linkView()["next_manual_save_at"])
    }

    @Test
    fun `저장소가 바뀌었거나 공개인데 확인하지 않았으면 연결하지 않는다`() {
        val person = bed.person(7106)
        refused(409, "repository_changed", person.link(repositoryId = person.repository.id + 1))
        person.repository.isPrivate = false
        refused(409, "repository_public", person.link())
        assertNull(person.row())
        assertEquals(false, linkOf(person.link(publicConfirmed = true))["private"])
        person.finish()
        assertEquals(listOf("linked", null), person.row()!!.let { listOf(it["state"], it["reason"]) })
    }

    @Test
    fun `세션이 없거나 듣지 않으면 login_required 이고 GitHub 에 닿지 않는다`() {
        val person = bed.person(7107).linked()
        val suspended = bed.person(7108).also { bed.database.setStatus(it.githubId, "suspended") }
        val before = person.row()
        mapOf("없음" to null, "익명" to bed.database.anonymous(), "모르는 세션" to Cookie(VISITOR_COOKIE, VisitorToken.issueSession()), "정지된 사람" to suspended.cookie).forEach { (what, cookie) ->
            refused(401, "login_required", bed.application.gitRecord(cookie), "GET $what")
            GIT_RECORD_POSTS.keys.forEach { refused(401, "login_required", bed.application.gitRecordPost(it, cookie), "$it $what") }
        }
        assertEquals(before, person.row())
        assertEquals(0, github.received.size)
    }

    @Test
    fun `확인과 연결은 계정마다 합쳐서 분당 다섯 번이고 Redis 에 닿지 못하면 503 이다`() {
        val person = bed.person(7109)
        val other = bed.person(7110)
        val secondDevice = bed.application.browser().signIn(person.githubId)
        // 분의 경계를 넘지 않게 — 창은 시계의 분이다
        if (Instant.now().epochSecond % 60 > 45) Thread.sleep((61 - Instant.now().epochSecond % 60) * 1000)
        refused(409, "repository_changed", person.link(repositoryId = 1))
        repeat(2) { repositoryOf(person.post("check")) }
        repeat(2) { repositoryOf(bed.application.gitRecordPost("check", secondDevice)) }
        val asked = github.received.size
        refused(429, "too_many_requests", person.post("check"))
        refused(429, "too_many_requests", bed.application.gitRecordPost("link", secondDevice))
        assertEquals(asked, github.received.size, "한도를 넘은 요청이 GitHub 에 닿았다")
        repositoryOf(other.post("check"))
        assertEquals(200, bed.application.gitRecord(person.cookie).status)

        SignupApplication(bed.settings, "${EngineSupport.databaseUrl}?currentSchema=git_record_contract_link", EngineSupport.databaseUser, EngineSupport.databasePassword).use { withoutRedis ->
            val before = github.received.size
            refused(503, "storage_unavailable", other.post("check", withoutRedis), "Redis 없음 check")
            refused(503, "storage_unavailable", other.link(through = withoutRedis), "Redis 없음 link")
            assertEquals(before, github.received.size)
        }
    }

    @Test
    fun `확인하는 사이 끊거나 다른 창이 연결하거나 정지되면 연결 줄을 쓰지 않는다`() {
        val person = bed.person(7111).linked()
        // 끊은 연결이 되살아나지 않는다
        bed.afterFirst({ it.isRepositoryList }) { assertEquals(mapOf<String, Any?>("unlinked" to true), dataOf(person.unlink())) }
        refused(409, "link_changed", person.link(), "사이에 끊음")
        assertNull(person.row())
        // 줄이 없던 데서 다른 창이 먼저 연결했다
        bed.afterFirst({ it.isRepositoryList }) { linkOf(person.link()) }
        refused(409, "link_changed", person.link(), "사이에 다른 창이 연결함")
        person.finish()
        val linked = person.row()!!
        // 있던 줄을 다른 창이 다시 연결했다(번호는 같고 link_id 만 다르다)
        bed.forgetRequestCounts()
        bed.afterFirst({ it.isRepositoryList }) { linkOf(person.link()) }
        refused(409, "link_changed", person.link(), "사이에 다시 연결함")
        assertNotEquals(linked["link_id"], person.finish().row()!!["link_id"])

        val leaving = bed.person(7112)
        bed.afterFirst({ it.isRepositoryList }) { bed.database.setStatus(leaving.githubId, "suspended") }
        refused(401, "login_required", leaving.link(), "사이에 정지됨")
        assertNull(leaving.row())
    }

    @Test
    fun `같은 저장소로 다시 연결하면 마지막 저장이 남고 다른 저장소면 비운다`() {
        val person = bed.person(7113)
        person.attempt("2026-12-20 10:00", "답")
        person.linked()
        person.set("last_attempt_at = now() - interval '1 minute', state = 'stopped', reason = 'branch_protected', failures = 4")
        val before = person.row()!!
        assertNotNull(before["last_commit_sha"])
        val asked = Instant.now().minusSeconds(1)
        val link = linkOf(person.link())
        // 5분이 지나지 않아 첫 저장을 시작하지 못해도 연결은 성공이다
        assertEquals(listOf("linked", false), listOf(link["state"], link["saving"]), link.toString())
        val again = person.row()!!
        listOf("last_success_at", "last_commit_sha", "last_attempt_at").forEach { assertEquals(before[it], again[it], it) }
        assertNotEquals(before["link_id"], again["link_id"])
        assertTrue(person.instant("next_save_at")!! in asked..Instant.now().plusSeconds(1), "next_save_at 은 지금이다")
        bed.settle()
        assertEquals(emptyList<Any>(), github.writes)

        val replacement = GitRecordContractRepository(77, person.login, person.githubId, "REPLACEMENT-MARKER").also { it.push("a" to "b") }
        person.installation.repositories.let { it.clear(); it += replacement }
        bed.forgetRequestCounts()
        val replaced = linkOf(person.link(repositoryId = 77))
        assertEquals(listOf(null, true), listOf(replaced["last_success_at"], replaced["saving"]), replaced.toString())
        person.finish()
        assertEquals(77L, person.row()!!["repository_id"])
        assertEquals(setOf("cs/os/process.md"), replacement.recordFiles().keys)
        assertEquals(replacement.tip, person.row()!!["last_commit_sha"])
    }

    @Test
    fun `끊으면 줄만 지워지고 저장소와 기록은 그대로이며 다시 끊으면 false 다`() {
        val person = bed.person(7114)
        person.attempt("2026-12-20 10:00", "답")
        person.linked()
        val tip = person.repository.tip
        assertEquals(mapOf<String, Any?>("unlinked" to true), dataOf(person.unlink().also { assertNotStored(it, "unlink") }))
        assertNull(person.row())
        assertNull(person.view()["link"])
        assertEquals(mapOf<String, Any?>("unlinked" to false), dataOf(person.unlink()))
        refused(409, "not_linked", person.post("save"))
        assertEquals(0, github.received.size)
        assertEquals(tip, person.repository.tip)
        assertEquals(1, bed.database.count("SELECT count(*) FROM quiz_attempt WHERE visitor_id = ?", person.visitorId))
    }

    @Test
    fun `화면이 본 번호가 지금 연결의 것이 아니면 끊지 않고 link_changed 다`() {
        val person = bed.person(7120).linked()
        val other = bed.person(7121).linked()
        val seen = person.linkView()["link_id"]
        linkOf(person.link())
        person.finish()
        val current = person.row()!!
        assertNotEquals(seen.toString(), current["link_id"].toString())
        listOf("다시 연결하기 전의 번호" to seen, "다른 계정의 번호" to other.row()!!["link_id"], "없는 번호" to SOME_LINK_ID)
            .forEach { (what, linkId) -> refused(409, "link_changed", person.unlink(linkId), what) }
        assertEquals(current, person.row())

        // 견줌과 지움이 한 문장이다 — 줄이 잠긴 동안 다른 창이 다시 연결하고 끝났다
        val replaced = java.util.UUID.randomUUID()
        val asked = bed.database.whileHolding("SELECT 1 FROM git_record WHERE account_id = ${person.accountId} FOR UPDATE") { held ->
            bed.database.later { person.unlink(current["link_id"]) }.also {
                bed.database.rows.awaitBlocked()
                held.update("UPDATE git_record SET link_id = ? WHERE account_id = ?", replaced, person.accountId)
            }
        }
        refused(409, "link_changed", bed.database.resultOf(asked), "견주는 사이 다시 연결됨")
        assertEquals(replaced, person.row()!!["link_id"])
        assertEquals(mapOf<String, Any?>("unlinked" to true), dataOf(person.unlink(replaced)))
        assertNotNull(other.row())
    }

    @Test
    fun `줄을 쓴 뒤 첫 저장의 차지가 DB 오류로 실패해도 연결은 성공이다`() {
        val person = bed.person(7122)
        assertNull(person.view()["link"])
        bed.database.jdbc.execute("CREATE FUNCTION refuse_claim() RETURNS trigger LANGUAGE plpgsql AS \$\$ BEGIN RAISE EXCEPTION 'SQL-TEXT-MARKER'; END \$\$")
        bed.database.jdbc.execute("CREATE TRIGGER refuse_claim BEFORE UPDATE ON git_record FOR EACH ROW WHEN (NEW.claim_id IS NOT NULL) EXECUTE FUNCTION refuse_claim()")
        try {
            assertEquals(listOf<Any?>("linked", false), linkOf(person.link()).let { listOf(it["state"], it["saving"]) })
            assertTrue(person.instant("next_save_at")!! <= Instant.now(), "살핌이 곧 집을 수 있게 지금이어야 한다")
        } finally {
            bed.database.jdbc.execute("DROP TRIGGER refuse_claim ON git_record")
            bed.database.jdbc.execute("DROP FUNCTION refuse_claim()")
        }
        assertTrue(logs.lines.none { "SQL-TEXT-MARKER" in it }, "SQL 의 글이 로그에 있다")
        person.save()
        assertEquals("linked" to null, person.row()!!.let { it["state"] to it["reason"] })
    }

    @Test
    fun `내 기록 지우기는 연결을 남기고 탈퇴는 연결도 지운다`() {
        val person = bed.person(7115).linked()
        val other = bed.person(7116).linked()
        val deleted = bed.application.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/quiz/my-records").cookie(person.cookie))
        assertEquals(200, deleted.status, deleted.contentAsString)
        assertNotNull(person.row())
        person.cookie = bed.application.browser().signIn(person.githubId)
        assertNotNull(person.view()["link"])
        assertEquals(200, bed.application.withdraw(person.cookie).status)
        assertNull(person.row())
        assertNotNull(other.row())
    }

    @Test
    fun `표를 읽지 못하면 503 이다`() {
        val person = bed.person(7117).linked()
        bed.database.jdbc.execute("ALTER TABLE git_record RENAME TO git_record_away")
        try {
            refused(503, "storage_unavailable", bed.application.gitRecord(person.cookie), "GET")
            listOf("save", "unlink").forEach { refused(503, "storage_unavailable", person.post(it, body = GIT_RECORD_POSTS.getValue(it)), it) }
        } finally {
            bed.database.jdbc.execute("ALTER TABLE git_record_away RENAME TO git_record")
        }
        assertEquals("linked", person.linkView()["state"])
        assertTrue(logs.lines.none { "git_record_away" in it }, "SQL 의 글이 로그에 있다")
    }

    @Test
    fun `깃 저장의 열쇠가 틀려도 로그인과 학습은 그대로다`() {
        val broken = bed.database.application(bed.settings + ("GITHUB_APP_PRIVATE_KEY" to "broken"))
        val session = broken.browser(bed.database.anonymous()).signIn(7118.also { bed.database.account(it.toLong(), "approved") }.toLong())
        assertEquals(true to 1, broken.signedIn(session) to broken.attemptsSeenBy(session))
        assertEquals(mapOf<String, Any?>("available" to false, "install_url" to null, "link" to null), dataOf(broken.gitRecord(session)))
        GIT_RECORD_POSTS.keys.forEach { refused(404, "git_record_unavailable", broken.gitRecordPost(it, session), it) }
        assertEquals("pending", bodyOf(broken.browser().loginAs(7119)).let { (it["data"] as Map<*, *>)["result"] })
        assertEquals(200, broken.withdraw(session).status)
        assertEquals(0, github.received.size)
    }
}
