package xyz.junproject.backend.account.engine

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import xyz.junproject.backend.account.GitRecordContractGitHub
import xyz.junproject.backend.account.GitRecordContractRepository.Companion.LINK
import xyz.junproject.backend.account.GitRecordContractRepository.Companion.SUBMODULE
import xyz.junproject.backend.account.GitRecordContractRepository.Entry
import xyz.junproject.backend.account.GitRecordContractSettings
import xyz.junproject.backend.account.assertNoSecrets
import xyz.junproject.backend.account.engine.GitRecordContractBed.Companion.nextMorning
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.quiz.QuizContent
import java.time.Instant

/** 저장이 실패한 까닭의 낱말 · 상태 · 다음 때 · 로그(계약 6절 · I36 · I37) */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GitRecordContractFailureEngineTest {
    private companion object {
        const val ANSWER = "ANSWER-TEXT-MARKER"
        const val BRANCH = "BRANCH-NAME-MARKER"
    }

    private val bed = GitRecordContractBed("git_record_contract_failure")
    private val github get() = bed.github
    private lateinit var logs: LogCapture

    @AfterAll fun close() = bed.close()
    @BeforeEach fun clear() { bed.clear(); logs = LogCapture() }
    @AfterEach fun closeLogs() = logs.close()

    private fun person(githubId: Long) = bed.person(githubId).also { person ->
        person.repository.push("README.md" to "x", branch = BRANCH); person.repository.defaultBranch = BRANCH
        person.attempt("2026-12-20 10:00", ANSWER); person.prediction("2026-12-20 10:00", "s", ANSWER); person.linked()
        person.attempt("2026-12-21 10:00", "$ANSWER 둘째")
    }

    /** 그 까닭으로 실패하고, 사이트의 상태 · 화면 · 로그가 그것을 말하며 저장소는 그대로다 */
    private fun assertFailed(person: GitRecordContractBed.Person, reason: String, state: String, what: String, failures: Int = 1) {
        val before = person.row()!!
        val tips = person.repository.branches.toMap()
        val from = logs.lines.size
        person.save()
        val row = person.row()!!
        assertEquals(listOf(reason, state, failures), listOf(row["reason"], row["state"], row["failures"]), "$what — 모르는 요청 ${github.unknown} 가짜의 예외 ${github.failures}")
        listOf("last_success_at", "last_commit_sha", "repository_id", "link_id").forEach { assertEquals(before[it], row[it], "$what $it") }
        assertEquals(tips, person.repository.branches.toMap(), "$what: 브랜치가 움직였다")
        assertEquals(listOf(reason, state, false), person.linkView().let { listOf(it["reason"], it["state"], it["saving"]) }, "$what 화면")
        if (state == "linked") {
            val next = person.instant("next_save_at")!!
            val now = Instant.now()
            if (failures < 3) assertTrue(next in now.plusSeconds(3_500)..now.plusSeconds(3_601), "$what: 1시간 뒤가 아니다 $next")
            else assertTrue(next in listOf(nextMorning(now), nextMorning(now.minusSeconds(60))), "$what: 이튿날 05:00 KST 가 아니다 $next")
        }
        val said = logs.lines.drop(from).filter { "git record save failed" in it }
        assertEquals(1, said.size, "$what $said")
        assertTrue(Regex("git record save failed reason=$reason stage=[a-z_]+ status=([0-9]{3}|-)( |$)").containsMatchIn(said.single()), said.single())
        assertQuiet(person, what)
    }

    /** 토큰 · 열쇠 · JWT · 답 · 저장소와 브랜치의 이름 · GitHub 의 글이 로그에 없다 */
    private fun assertQuiet(person: GitRecordContractBed.Person, what: String) = assertNoSecrets(logs.lines, mapOf("토큰" to GitRecordContractGitHub.TOKEN_MARKER,
        "열쇠" to GitRecordContractSettings.PRIVATE_KEY.take(60), "JWT" to "eyJhbGci", "JWT(다른 차례)" to "eyJ0eXAi", "답" to ANSWER,
        "저장소 이름" to person.repository.name, "브랜치 이름" to BRANCH, "GitHub 의 글" to GitRecordContractGitHub.MESSAGE_MARKER, "세션" to person.cookie.value), what)

    private fun again(person: GitRecordContractBed.Person) {
        github.before = { null }; github.after = { _, answer -> answer }; github.tokenAnswer = {}; github.truncated = { _, _, _ -> false }
        person.set("last_attempt_at = now() - interval '6 minutes', failures = 0, state = 'linked', reason = NULL"); github.forget()
    }

    private fun answering(matches: (GitRecordContractGitHub.Request) -> Boolean, answer: () -> GitRecordContractGitHub.Answer) { github.before = { request -> if (matches(request)) answer() else null } }

    @Test
    fun `토큰을 받지 못한 까닭마다 낱말과 상태가 다르다`() {
        val person = person(7301)
        listOf(
            Triple(github.refusal(401, "x"), "app_misconfigured", "linked"), Triple(github.refusal(404, "Not Found"), "installation_gone", "stopped"),
            Triple(github.refusal(403, "This installation has been suspended"), "installation_gone", "stopped"), Triple(github.refusal(422, "x"), "repository_gone", "stopped"),
            Triple(github.refusal(500, "x"), "github_unavailable", "linked"), Triple(github.answer(201, "<html>"), "github_unavailable", "linked"), Triple(github.answer(201, "{}"), "github_unavailable", "linked"),
            Triple(github.silence, "github_unavailable", "linked"),
            Triple(github.refusal(429, "x"), "rate_limited", "linked"), Triple(github.refusal(403, "x", mapOf("retry-after" to "60")), "rate_limited", "linked"),
            Triple(github.refusal(403, "x", mapOf("x-ratelimit-remaining" to "0")), "rate_limited", "linked"), Triple(github.refusal(403, "You have exceeded a secondary RATE LIMIT"), "rate_limited", "linked"),
        ).forEach { (answer, reason, state) ->
            again(person)
            answering({ it.isTokenIssue }) { answer }
            assertFailed(person, reason, state, "토큰 ${answer.status} $reason")
            assertEquals(emptyList<Any>(), github.writes)
        }
        again(person)
        github.tokenAnswer = { it["permissions"] = mapOf("contents" to "read", "metadata" to "read") }
        assertFailed(person, "permission_missing", "stopped", "좁아진 권한")
        // 청하지 않은 저장소가 온 토큰으로는 아무것도 쓰지 않는다(낱말은 계약에 없다)
        again(person)
        github.tokenAnswer = { it["repositories"] = listOf(mapOf("id" to 1, "name" to "x", "full_name" to "x/x", "private" to true, "owner" to mapOf("id" to person.githubId, "login" to person.login))) }
        val tip = person.repository.tip
        person.save()
        assertNotNull(person.row()!!["reason"], "청한 것과 다른 저장소의 토큰을 받아들였다")
        assertEquals(tip to emptyList<Any>(), person.repository.tip to github.writes)
        // 까닭이 풀리면 다음 저장은 성공이다
        again(person)
        person.save()
        assertEquals(listOf("linked", null, 0), person.row()!!.let { listOf(it["state"], it["reason"], it["failures"]) })
        assertQuiet(person, "성공")
    }

    @Test
    fun `저장소가 빠지거나 주인이 바뀌거나 보관되면 repository_gone 이다`() {
        val person = person(7302)
        val repository = person.repository
        person.installation.repositories.clear()
        assertFailed(person, "repository_gone", "stopped", "설치에서 빠짐")
        person.installation.repositories += repository
        listOf<Pair<String, (Boolean) -> Unit>>("주인이 바뀜" to { on -> repository.ownerId = if (on) 1 else person.githubId }, "보관됨" to { on -> repository.archived = on }, "막힘" to { on -> repository.disabled = on })
            .forEach { (what, change) ->
                again(person); change(true)
                assertFailed(person, "repository_gone", "stopped", what)
                assertEquals(emptyList<Any>(), github.writes, what)
                change(false)
            }
        again(person)
        answering({ it.isRepositoryList }) { github.answer(200, mapOf("total_count" to 0, "repositories" to emptyList<Any>())) }
        assertFailed(person, "repository_gone", "stopped", "목록이 빔")
        // 올리는 도중에 보관됨
        again(person)
        bed.afterCommit { repository.archived = true }
        assertFailed(person, "repository_gone", "stopped", "도중에 보관됨")
        assertEquals(0, github.writes.count { it.isBranchMove })
    }

    @Test
    fun `브랜치가 그대로인 거절은 글로 가르고 모르는 거절은 세 번이면 멈춘다`() {
        val person = person(7303)
        listOf("Protected Branch update failed", "Repository rule violations found", "Commits must be SIGNED", "missing signature").forEach { message ->
            listOf(409, 422).forEach { status ->
                again(person)
                answering({ it.isBranchMove }) { github.refusal(status, message) }
                assertFailed(person, "branch_protected", "stopped", "$status $message")
            }
        }
        again(person)
        answering({ it.isBranchMove }) { github.refusal(422, "Validation Failed") }
        listOf("linked", "linked", "stopped").forEachIndexed { index, state ->
            person.allowSave(); github.forget()
            assertFailed(person, "rejected", state, "모르는 거절 ${index + 1}", failures = index + 1)
        }
        again(person)
        answering({ it.isTree }) { github.refusal(418, "x") }
        assertFailed(person, "rejected", "linked", "트리의 모르는 4xx")
    }

    @Test
    fun `장애는 세 번이어도 멈추지 않고 이튿날로 미룬다`() {
        val person = person(7304)
        answering({ it.isCommit }) { github.refusal(502, "x") }
        repeat(4) { index -> person.allowSave(); github.forget(); assertFailed(person, "github_unavailable", "linked", "장애 ${index + 1}", failures = index + 1) }
        again(person)
        answering({ it.isTree }) { github.refusal(403, "secondary rate limit") }
        assertFailed(person, "rate_limited", "linked", "쓰기의 한도")
    }

    @Test
    fun `멈춘 연결을 다시 눌러 잠깐의 장애로 실패해도 멈춘 까닭이 그대로다`() {
        val person = person(7310)
        fun state() = person.row()!!.let { it["state"] to it["reason"] }
        fun shown() = person.linkView().let { listOf(it["state"], it["reason"], it["saving"]) }
        person.repository.isPrivate = false
        assertFailed(person, "became_public", "stopped", "공개로 바뀜")
        listOf("장애" to github.refusal(503, "x"), "한도" to github.refusal(429, "x"), "App 의 증명" to github.refusal(401, "x")).forEach { (what, answer) ->
            answering({ it.isTokenIssue }) { answer }
            person.allowSave(); person.save()
            assertEquals("stopped" to "became_public", state(), what)
            assertEquals(listOf("stopped", "became_public", false), shown(), what)
        }
        // 모르는 거절도 "그대로"인 낱말이다
        answering({ it.isRepositoryList }) { github.refusal(418, "x") }
        person.allowSave(); person.save()
        assertEquals("stopped" to "became_public", state(), "모르는 4xx")
        // 서버가 도중에 꺼져 차지가 만료되어도
        person.set("claim_id = ?, claimed_until = now() - interval '1 second'", java.util.UUID.randomUUID())
        assertEquals(listOf("stopped", "became_public", false), shown(), "만료된 차지")
        // 멈추는 까닭이 새로 생기면 그것으로 바뀌고, 풀리면 성공으로 돌아온다
        answering({ it.isTokenIssue }) { github.refusal(404, "Not Found") }
        person.allowSave(); person.save()
        assertEquals("stopped" to "installation_gone", state(), "새로 멈춘 까닭")
        github.before = { null }
        person.repository.isPrivate = true; person.allowSave(); person.save()
        assertEquals("linked" to null, state())
    }

    @Test
    fun `노트나 DB 를 읽지 못하면 빈칸으로 올리지 않고 저장 전체가 실패한다`() {
        val person = person(7305)
        val notes = bed.application.notes
        notes.failingPaths += "${QuizContent.TOPIC}/1-question.md"
        // 앞서 읽은 판은 기억하고 있을 수 있다 — 새 판에서 읽게 한다
        notes.commit(QuizContent.NEWER_SHA, emptyMap())
        try {
            assertFailed(person, "content_unavailable", "linked", "글의 장애")
            assertEquals(emptyList<Any>(), github.writes)
            notes.failingPaths.clear(); notes.currentHeadFails = true; again(person)
            assertFailed(person, "content_unavailable", "linked", "판의 장애")
        } finally {
            notes.failingPaths.clear(); notes.currentHeadFails = false; notes.head = QuizContent.HEAD
        }
        again(person)
        bed.database.jdbc.execute("ALTER TABLE study_connection RENAME TO study_connection_away")
        try {
            assertFailed(person, "storage_unavailable", "linked", "DB 의 장애")
            assertEquals(emptyList<Any>(), github.writes)
        } finally {
            bed.database.jdbc.execute("ALTER TABLE study_connection_away RENAME TO study_connection")
        }
        assertTrue(logs.lines.none { "study_connection_away" in it || "relation \"study_connection\"" in it }, "SQL 의 글이 로그에 있다")
    }

    @Test
    fun `쓸 자리에 다른 것이 있으면 path_conflict 이고 쓰지 않을 자리의 링크는 상관없다`() {
        val person = person(7306)
        val repository = person.repository
        val clean = repository.tip!!
        val blob = repository.storeBlob("x".toByteArray())
        val file = Entry("100644", blob)
        val link = Entry(LINK, blob)
        val module = Entry(SUBMODULE, "a".repeat(40))
        linkedMapOf("폴더 자리의 파일" to ("study-record" to file), "폴더 자리의 링크" to ("study-record" to link), "폴더 자리의 하위 모듈" to ("study-record" to module),
            "앞 조각의 파일" to ("study-record/cs" to file), "앞 조각의 링크" to ("study-record/cs/os" to link), "앞 조각의 하위 모듈" to ("study-record/cs" to module),
            "파일 자리의 폴더" to ("study-record/cs/os/process.md/x" to file), "파일 자리의 링크" to ("study-record/cs/os/process.md" to link), "파일 자리의 하위 모듈" to ("study-record/cs/os/process.md" to module),
        ).forEach { (what, placed) ->
            again(person)
            repository.branches[BRANCH] = clean
            repository.pushEntries(mapOf(placed))
            assertFailed(person, "path_conflict", "stopped", what)
            assertEquals(emptyList<Any>(), github.writes, what)
        }
        again(person)
        repository.branches[BRANCH] = clean
        repository.pushEntries(mapOf("study-record/mine/link" to link, "study-record/cs/module" to module))
        person.save()
        assertEquals("linked" to null, person.row()!!.let { it["state"] to it["reason"] }, "쓰지 않을 자리의 링크")
        assertEquals(link to module, repository.entries().let { it["study-record/mine/link"] to it["study-record/cs/module"] })
    }

    @Test
    fun `잘린 트리는 견주지 않고 멈춘다`() {
        val person = person(7307)
        val root = person.repository.head().tree
        github.truncated = { _, tree, _ -> tree == root }
        assertFailed(person, "tree_too_large", "stopped", "루트가 잘림")
        assertEquals(emptyList<Any>(), github.writes)
        again(person)
        github.truncated = { _, tree, recursive -> recursive || tree != root }
        assertFailed(person, "tree_too_large", "stopped", "폴더가 잘림")
        assertEquals(emptyList<Any>(), github.writes)
    }

    @Test
    fun `답이 아닌 글만으로 1MB 를 넘거나 올릴 것의 합이 20MB 를 넘으면 too_large 다`() {
        val person = person(7308)
        person.connection("2026-12-20 10:00", 1, "a".repeat(1_000_001))
        assertFailed(person, "too_large", "stopped", "파일 하나")
        assertEquals(emptyList<Any>(), github.writes)
        bed.database.jdbc.update("DELETE FROM study_connection WHERE visitor_id = ?", person.visitorId)
        again(person)
        repeat(22) { person.attempt("2026-12-20 10:00", "a".repeat(990_000), topic = "cs/large/topic-$it", hash = QuizContent.UNKNOWN_HASH) }
        assertFailed(person, "too_large", "stopped", "합")
        assertEquals(0, github.writes.count { it.isCommit || it.isBranchMove })
    }

    @Test
    fun `GitHub 이 답하지 않으면 요청 하나를 10초에 끊고 장애로 끝낸다`() {
        val person = person(7309)
        answering({ it.isRepositoryList }) { Thread.sleep(13_000); github.silence }
        val started = Instant.now()
        assertFailed(person, "github_unavailable", "linked", "시간 초과")
        assertTrue(java.time.Duration.between(started, Instant.now()).toMillis() in 8_000..12_900, "요청 하나의 상한이 10초가 아니다")
    }
}
