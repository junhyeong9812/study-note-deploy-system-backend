package xyz.junproject.backend.account.engine

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import xyz.junproject.backend.account.GitRecordContractGitHub
import xyz.junproject.backend.account.GitRecordContractRepository
import xyz.junproject.backend.account.GitRecordContractRepository.Companion.EXECUTABLE
import xyz.junproject.backend.account.GitRecordContractRepository.Companion.LINK
import xyz.junproject.backend.account.GitRecordContractRepository.Companion.SUBMODULE
import xyz.junproject.backend.account.GitRecordContractRepository.Entry
import xyz.junproject.backend.account.SignupApplication.Companion.assertError
import xyz.junproject.backend.account.engine.GitRecordContractBed.Companion.OTHER_TOPIC
import xyz.junproject.backend.account.engine.GitRecordContractBed.Companion.TOPIC
import xyz.junproject.backend.account.engine.GitRecordContractBed.Companion.nextMorning
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.quiz.QuizContent
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** 한 번의 저장(계약 5절 · I32 ~ I35 · I39 · I40) — 저장 앞뒤의 트리와 받은 요청을 견준다 */
@Tag("engine")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GitRecordContractSaveEngineTest {
    private val bed = GitRecordContractBed("git_record_contract_save")
    private val github get() = bed.github
    private lateinit var logs: LogCapture

    @AfterAll fun close() = bed.close()
    @BeforeEach fun clear() { bed.clear(); logs = LogCapture() }
    @AfterEach fun closeLogs() = logs.close()

    private fun outside(repository: GitRecordContractRepository) = repository.entries().filterKeys { !it.startsWith("study-record/") }
    private fun recorded(githubId: Long) = bed.person(githubId).also { it.attempt("2026-12-20 10:00", "처음 답") }
    private fun changed(person: GitRecordContractBed.Person) = person.attempt("2026-12-21 10:00", "새 답")
    private fun assertState(person: GitRecordContractBed.Person, state: String, reason: String?, what: String = "") =
        assertEquals(listOf(state, reason), person.row()!!.let { listOf(it["state"], it["reason"]) }, "$what 모르는 요청 ${github.unknown}")

    @Test
    fun `저장은 폴더 밖을 남기고 커밋 하나를 앞으로만 옮기며 저자는 그 사용자다`() {
        val person = recorded(7201)
        person.repository.pushEntries(mapOf("run.sh" to Entry(EXECUTABLE, person.repository.storeBlob("x".toByteArray())), "link" to Entry(LINK, person.repository.storeBlob("docs".toByteArray())),
            "module" to Entry(SUBMODULE, "a".repeat(40)), "study-records/비슷한 이름.md" to Entry("100644", person.repository.storeBlob("y".toByteArray()))))
        person.repository.push("study-record/내 메모.md" to "사용자가 둔 파일", "study-record/cs/os/process.md" to "사용자가 고친 글")
        person.attempt("2026-12-20 10:00", "둘째 주제", topic = OTHER_TOPIC)
        // 주인의 이름은 저장할 때 GitHub 이 준 것을 쓴다
        person.repository.owner = "renamed-7201"
        val before = person.repository.tip!!
        val others = outside(person.repository)
        val memo = person.repository.entries().getValue("study-record/내 메모.md")
        person.linked()

        val commit = person.repository.head()
        assertEquals(listOf(before), commit.parents)
        assertEquals(listOf("study record: 주제 2개", "renamed-7201", "7201+renamed-7201@users.noreply.github.com"), listOf(commit.message, commit.authorName, commit.authorEmail))
        assertEquals(others, outside(person.repository))
        assertEquals(memo, person.repository.entries()["study-record/내 메모.md"])
        assertEquals(setOf("내 메모.md", "cs/os/process.md", "cs/net/tcp.md"), person.repository.recordFiles().keys)
        assertTrue(person.repository.text("study-record/cs/os/process.md")!!.contains("> 처음 답"), "사용자가 고친 글을 덮지 않았다")
        assertEquals(commit.sha, person.row()!!["last_commit_sha"])
        val morning = person.instant("next_save_at")!!
        assertTrue(morning in listOf(nextMorning(Instant.now()), nextMorning(Instant.now().minusSeconds(60))), "이튿날 05:00 KST 가 아니다: $morning")
        assertTrue(logs.lines.any { "git record saved account_id=${person.accountId} topics=2 skipped=0" in it }, logs.lines.filter { "git record" in it }.toString())
    }

    @Test
    fun `쓰기 토큰은 연결한 저장소 하나와 내용 쓰기로 좁히고 요청의 몸이 정한 꼴이다`() {
        val person = recorded(7202).linked()
        // 설치에 저장소를 더 넣어도 닿지 않는다
        person.installation.repositories += GitRecordContractRepository(1, person.login, person.githubId, "another").also { it.push("a" to "b") }
        changed(person)
        val root = person.repository.head().tree
        person.save()
        assertState(person, "linked", null)
        val issued = github.received.filter { it.isTokenIssue }
        assertEquals(listOf<Any?>(mapOf("repository_ids" to listOf(person.repository.id.toInt()), "permissions" to mapOf("contents" to "write"))), issued.map { it.json })
        val tree = github.writes.single { it.isTree }.json
        assertEquals(root, tree["base_tree"], "바탕이 끝 커밋의 루트 트리가 아니다")
        val item = (tree["tree"] as List<*>).single() as Map<*, *>
        assertEquals(listOf<Any?>("study-record/cs/os/process.md", "100644", "blob"), listOf(item["path"], item["mode"], item["type"]))
        assertEquals(false, github.writes.single { it.isBranchMove }.json["force"])
        assertEquals("study record: 주제 1개", person.repository.head().message)
        github.received.forEach { assertEquals("2026-03-10", it.headers["x-github-api-version"], it.toString()) }
        // 쓰기 요청 사이는 1초
        github.writes.zipWithNext { left, right -> assertTrue(right.nanoTime - left.nanoTime >= 950_000_000, "$left → $right ${(right.nanoTime - left.nanoTime) / 1_000_000}ms") }
    }

    @Test
    fun `기록이 그대로면 두 번째 저장은 쓰기 요청도 커밋도 없이 성공이다`() {
        val person = recorded(7203).linked()
        val tip = person.repository.tip
        val success = person.instant("last_success_at")!!
        person.save()
        assertEquals(emptyList<Any>(), github.writes)
        assertEquals(tip, person.repository.tip)
        assertTrue(person.instant("last_success_at")!! > success)
        assertEquals(tip, person.row()!!["last_commit_sha"])
        assertTrue(logs.lines.any { "git record saved account_id=${person.accountId} topics=0 skipped=0" in it }, logs.lines.filter { "git record" in it }.toString())
        // 사이트에서 기록이 없어져도 이미 올라간 파일은 남는다
        bed.database.jdbc.update("DELETE FROM quiz_attempt WHERE visitor_id = ?", person.visitorId)
        person.reading("2026-12-20 10:00", topic = OTHER_TOPIC); person.allowSave(); person.save()
        assertEquals(setOf("cs/os/process.md", "cs/net/tcp.md"), person.repository.recordFiles().keys)
    }

    @Test
    fun `만들 파일이 없으면 저장소를 바꾸지 않고 성공이다 — 빈 저장소도 비어 있다`() {
        val person = bed.person(7204)
        val empty = GitRecordContractRepository(72_040, person.login, person.githubId, "empty")
        person.installation.repositories.let { it.clear(); it += empty }
        assertEquals(200, person.link(repositoryId = empty.id).status)
        person.finish()
        assertState(person, "linked", null)
        assertNotNull(person.instant("last_success_at"))
        assertTrue(empty.isEmpty && github.writes.isEmpty(), github.writes.toString())
    }

    @Test
    fun `빈 저장소는 README 로 시작하고 그 뒤에는 README 를 고치지 않는다`() {
        val person = recorded(7205)
        val empty = GitRecordContractRepository(72_050, person.login, person.githubId, "empty")
        person.installation.repositories.let { it.clear(); it += empty }
        assertEquals(200, person.link(repositoryId = empty.id).status)
        person.finish()
        assertState(person, "linked", null)
        assertEquals(setOf("README.md", "cs/os/process.md"), empty.recordFiles().keys)
        assertEquals(2, empty.recordFiles().getValue("README.md").lines().count { it.isNotBlank() }, empty.recordFiles()["README.md"])
        val last = empty.head()
        val first = empty.commits.getValue(last.parents.single())
        listOf(first, last).forEach { assertEquals(person.login to "7205+${person.login}@users.noreply.github.com", it.authorName to it.authorEmail) }
        assertEquals(emptyList<String>(), first.parents)
        assertEquals(1, github.writes.count { it.isContents })
        empty.push("study-record/README.md" to "사용자가 고침")
        person.allowSave(); changed(person); person.save()
        assertState(person, "linked", null)
        assertEquals("사용자가 고침", empty.recordFiles()["README.md"])
    }

    @Test
    fun `빈 저장소의 첫 커밋도 공개로 바뀌었거나 그 사이 끊었으면 만들지 않는다`() {
        listOf<Pair<String, (GitRecordContractBed.Person, GitRecordContractRepository) -> Unit>>(
            "공개" to { _, repository -> repository.isPrivate = false }, "끊음" to { person, _ -> assertEquals(200, person.unlink().status) },
        ).forEachIndexed { index, (what, interfere) ->
            val person = recorded(7206L + index)
            val empty = GitRecordContractRepository(72_060L + index, person.login, person.githubId, "empty")
            person.installation.repositories.let { it.clear(); it += empty }
            // 비었다고 답하는 순간(409)에 바뀐다
            var changedOnce = false
            github.after = { _, answer -> if (answer.status == 409 && !changedOnce) { changedOnce = true; interfere(person, empty) }; answer }
            assertEquals(200, person.link(repositoryId = empty.id).status)
            person.finish(); bed.settle()
            assertTrue(changedOnce, "준비: 빈 저장소의 409 를 보지 못했다")
            assertTrue(empty.isEmpty, "$what: 첫 커밋을 만들었다 ${github.writes}")
            if (what == "공개") assertState(person, "stopped", "became_public") else assertNull(person.row())
        }
    }

    @Test
    fun `여럿을 올리면 요청 하나에 100개까지 담고 커밋은 하나다`() {
        val person = bed.person(7210)
        repeat(101) { person.reading("2026-12-20 10:00", topic = "cs/many/topic-$it") }
        val before = person.repository.tip
        val others = outside(person.repository)
        assertEquals(200, person.link().status); person.finish()
        assertState(person, "linked", null)
        val trees = github.writes.filter { it.isTree }
        assertEquals(listOf(1, 100), trees.map { (it.json["tree"] as List<*>).size }.sorted())
        assertTrue(trees.all { it.json["base_tree"] != null })
        assertEquals(listOf(before), person.repository.head().parents)
        assertEquals("study record: 주제 101개", person.repository.head().message)
        assertEquals(101, person.repository.recordFiles().size)
        assertEquals(others, outside(person.repository))
    }

    @Test
    fun `요청 하나는 1MB 까지이고 큰 파일은 혼자 실린다`() {
        val person = bed.person(7211)
        listOf(600_000, 600_000, 300_000, 999_000).forEachIndexed { index, size -> person.attempt("2026-12-20 10:00", "a".repeat(size), topic = "cs/large/topic-$index", hash = QuizContent.UNKNOWN_HASH) }
        assertEquals(200, person.link().status); person.finish()
        assertState(person, "linked", null)
        github.writes.filter { it.isTree }.forEach { request ->
            val sizes = (request.json["tree"] as List<*>).map { ((it as Map<*, *>)["content"] as String).toByteArray().size }
            assertTrue(sizes.size == 1 || sizes.sum() <= 1_048_576, sizes.toString())
        }
        assertEquals(4, person.repository.recordFiles().size)
    }

    @Test
    fun `기본 브랜치의 이름에 빗금과 특수 글자가 있어도 그 브랜치에만 쓴다`() {
        val person = recorded(7212)
        person.repository.push("other" to "x", branch = "study")
        val untouched = person.repository.branches.toMap()
        person.repository.push("README.md" to "x", branch = "깃/기록 #1%")
        person.repository.defaultBranch = "깃/기록 #1%"
        person.linked()
        assertEquals(untouched, person.repository.branches - "깃/기록 #1%")
        assertEquals(setOf("cs/os/process.md"), person.repository.recordFiles().keys)
    }

    @Test
    fun `폴더에 사용자의 파일이 많아 트리의 답이 1MB 를 넘어도 저장된다`() {
        val person = recorded(7213)
        val blob = person.repository.storeBlob("x".toByteArray())
        person.repository.pushEntries((1..6_000).associate { "study-record/mine/note-$it.md" to Entry("100644", blob) })
        person.linked()
        assertEquals(6_001, person.repository.recordFiles().size)
    }

    // ── 도중의 push ──────────────────────────────────────

    @Test
    fun `옮기는 순간 사용자가 push 했으면 그 위에서 다시 하고 두 번 거푸면 branch_moved 다`() {
        val person = recorded(7214).linked()
        changed(person)
        var pushes = 1
        var number = 0
        github.before = { request -> if (request.isBranchMove && number < pushes) person.repository.push("docs/push-${++number}.md" to "사용자"); null }
        person.save()
        assertState(person, "linked", null)
        assertEquals("사용자", person.repository.text("docs/push-1.md"))
        assertTrue(person.repository.recordFiles().values.single().contains("> 새 답"))
        assertEquals("사용자의 커밋", person.repository.commits.getValue(person.repository.head().parents.single()).message)

        pushes = 3; person.allowSave(); person.attempt("2026-12-22 10:00", "셋째 답"); github.forget()
        person.save()
        assertState(person, "linked", "branch_moved")
        assertEquals(3, number)
        assertEquals("사용자의 커밋", person.repository.head().message, "사용자의 커밋 위에 억지로 올렸다")
        assertEquals("메모\n", person.repository.text("docs/memo.md"))
    }

    @Test
    fun `커밋을 만든 뒤 끝 커밋이나 기본 브랜치가 달라졌으면 새 끝에서 다시 한다`() {
        val person = recorded(7215).linked()
        changed(person)
        bed.afterCommit { person.repository.push("docs/late.md" to "늦은 push", "study-record/cs/os/process.md" to "사용자가 고침") }
        person.save()
        assertState(person, "linked", null, "끝 커밋")
        assertEquals("늦은 push", person.repository.text("docs/late.md"))
        assertTrue(person.repository.recordFiles().values.single().contains("> 새 답"))

        person.repository.push("README.md" to "다른 가지", branch = "next")
        val main = person.repository.branches.getValue("main")
        person.allowSave(); person.attempt("2026-12-22 10:00", "셋째 답")
        bed.afterCommit { person.repository.defaultBranch = "next" }
        person.save()
        assertState(person, "linked", null, "기본 브랜치")
        assertEquals(main, person.repository.branches["main"], "기본이 아니게 된 브랜치를 옮겼다")
        assertEquals("다른 가지", person.repository.text("README.md"))
        assertTrue(person.repository.recordFiles().values.single().contains("> 셋째 답"))
    }

    @Test
    fun `옮긴 답을 받지 못했으면 끝 커밋을 다시 읽어 내 커밋이면 성공이고 아니면 장애다`() {
        val person = recorded(7216).linked()
        changed(person)
        github.after = { request, answer -> if (request.isBranchMove) github.silence else answer }
        person.save()
        assertState(person, "linked", null)
        assertEquals(person.repository.tip, person.row()!!["last_commit_sha"])
        assertEquals(1, github.writes.count { it.isBranchMove }, "쓰기 요청을 되풀이했다")

        github.after = { _, answer -> answer }
        github.before = { request -> github.silence.takeIf { request.isBranchMove } }
        val tip = person.repository.tip
        person.allowSave(); person.attempt("2026-12-22 10:00", "셋째 답"); github.forget(); person.save()
        assertState(person, "linked", "github_unavailable")
        assertEquals(tip, person.repository.tip)
        assertEquals(1, github.writes.count { it.isBranchMove }, "쓰기 요청을 되풀이했다")
    }

    // ── 직전의 재확인 ────────────────────────────────────

    @Test
    fun `옮기기 직전의 재확인보다 먼저 끝난 일이 있으면 브랜치는 그대로다`() {
        var githubId = 7220L
        val interferences = linkedMapOf<String, (GitRecordContractBed.Person) -> Unit>(
            "끊기" to { person -> assertEquals(200, person.unlink().status) },
            "탈퇴" to { person -> assertEquals(200, bed.application.withdraw(person.cookie).status) },
            "정지" to { person -> assertEquals(200, bed.application.changeStatus(person.accountId, "approved", "suspended").status) },
            "기록 지우기" to { person -> assertEquals(200, bed.application.perform(delete("/api/quiz/my-records").cookie(person.cookie)).status) },
            // 지운 뒤 다시 풀면 같은 계정에 새 기록 주인이 생긴다 — 줄이 있는지만 보면 지운 답이 올라간다
            "지우고 다시 풂" to { person ->
                assertEquals(200, bed.application.perform(delete("/api/quiz/my-records").cookie(person.cookie)).status)
                bed.database.jdbc.update("INSERT INTO study_visitor (token_hash, account_id, last_visit_on, created_at) VALUES (?, ?, current_date, now())", "account:${person.accountId}", person.accountId)
            },
            "다시 연결" to { person -> assertEquals(200, person.link().status) },
            "차지를 빼앗김" to { person -> person.set("claim_id = ?, claimed_until = now() + interval '1 second'", UUID.randomUUID()) },
        )
        // 커밋을 만든 답의 직전 · GitHub 의 마지막 재확인(두 번째 읽기) 도중 — DB 의 재확인이 마지막이므로 둘 다 걸려야 한다
        interferences.forEach { (what, interfere) -> listOf(0, 2).forEach { ordinal ->
            val name = "$what · 커밋 뒤 읽기 $ordinal"
            val person = recorded(githubId++).linked()
            changed(person)
            person.set("reason = 'github_unavailable'")
            val before = person.row()!!
            val tip = person.repository.tip
            var interfered = false
            bed.afterCommit(ordinal) { interfered = true; interfere(person) }
            person.startSave()
            bed.await("$name 의 끼어듦") { interfered }
            bed.settle()
            assertEquals(tip, person.repository.tip, "$name: 브랜치가 움직였다")
            assertEquals(0, github.writes.count { it.isBranchMove }, "$name: 옮기려 했다")
            val after = person.row()
            when (what) {
                "끊기", "탈퇴" -> assertNull(after, name)
                "정지", "기록 지우기", "지우고 다시 풂" -> {
                    assertNull(after!!["claim_id"], "$name: 차지를 풀지 않았다")
                    listOf("reason", "state", "last_success_at", "last_commit_sha").forEach { assertEquals(before[it], after[it], "$name: $it") }
                }
                "다시 연결" -> { assertNotEquals(before["link_id"], after!!["link_id"], name); assertEquals(before["last_success_at"], after["last_success_at"], name) }
                else -> { assertNotNull(after!!["claim_id"], "$name: 남의 차지를 풀었다"); assertEquals(before["last_success_at"], after["last_success_at"], name) }
            }
            if (what == "차지를 빼앗김") person.set("claim_id = NULL, claimed_until = NULL")
            github.after = { _, answer -> answer }
            bed.forgetRequestCounts()
        } }
    }

    @Test
    fun `비공개로 연결한 저장소가 공개로 바뀌면 다시 연결할 때까지 올리지 않는다`() {
        val person = recorded(7250).linked()
        changed(person)
        val tip = person.repository.tip
        // 올리는 도중에 바뀜
        bed.afterCommit { person.repository.isPrivate = false }
        person.save()
        assertState(person, "stopped", "became_public", "도중")
        assertEquals(0, github.writes.count { it.isBranchMove })
        // 처음부터 공개인 채로 다시 누름 — 쓰기 요청도 없다
        github.after = { _, answer -> answer }; github.forget(); person.allowSave(); person.save()
        assertState(person, "stopped", "became_public", "다시 누름")
        assertEquals(emptyList<Any>(), github.writes)
        assertEquals(tip, person.repository.tip)
        assertEquals("stopped" to "became_public", person.linkView().let { it["state"] to it["reason"] })
        // 공개를 확인하고 다시 연결하면 올린다
        person.allowSave()
        assertError(409, "repository_public", person.link())
        assertEquals(200, person.link(publicConfirmed = true).status)
        person.finish()
        assertState(person, "linked", null, "다시 연결")
        assertNotEquals(tip, person.repository.tip)
    }

    // ── 차지 ─────────────────────────────────────────────

    @Test
    fun `두 자리가 함께 눌러도 하나만 차지하고 저장 중에는 saving 이라고 답한다`() {
        val green = bed.anotherApplication()
        val person = recorded(7251).linked()
        changed(person)
        bed.Held().use { held ->
            val asked = bed.database.whileHolding("SELECT 1 FROM git_record WHERE account_id = ${person.accountId} FOR UPDATE") {
                listOf(bed.application, green).map { seat -> bed.database.later { person.post("save", seat) } }.also { bed.database.rows.awaitBlocked(2) }
            }.map { bed.database.resultOf(it) }
            assertEquals(listOf(202, 409), asked.map { it.status }.sorted(), asked.map { it.contentAsString }.toString())
            assertError(409, "saving", asked.single { it.status == 409 })
            held.awaitArrived(1)
            listOf(bed.application, green).forEach { assertEquals(true, person.linkView(it)["saving"]); assertError(409, "saving", person.post("save", it)) }
            val attempted = person.instant("last_attempt_at")!!
            assertEquals(Duration.ofMinutes(15), Duration.between(attempted, person.instant("claimed_until")))
            assertEquals(person.instant("claimed_until"), person.instant("next_save_at"))
            // 5분이 지났어도 살아 있는 차지는 빼앗기지 않는다
            val claim = person.row()!!["claim_id"]
            person.allowSave()
            listOf(bed.application, green).forEach { assertError(409, "saving", person.post("save", it)) }
            assertEquals(claim, person.row()!!["claim_id"])
            person.set("last_attempt_at = ?", Timestamp.from(attempted))
            assertEquals(1, held.count)
        }
        person.finish()
        assertState(person, "linked", null)
        assertEquals(1, github.writes.count { it.isCommit })
        // 5분 안에는 다시 누를 수 없다
        assertError(429, "too_soon", person.post("save", green))
        person.set("last_attempt_at = now() - interval '4 minutes 50 seconds'"); assertError(429, "too_soon", person.post("save"))
        person.set("last_attempt_at = now() - interval '5 minutes 1 second'"); assertEquals(202, person.post("save").status)
        person.finish()
    }

    @Test
    fun `한 자리의 동시 저장은 둘이고 다 차면 busy 이며 그때의 연결은 성공이다`() {
        val people = listOf(7252L, 7253L, 7254L).map { recorded(it).linked() }
        val newcomer = recorded(7255)
        bed.Held().use { held ->
            people.take(2).forEach { it.startSave() }
            held.awaitArrived(2)
            val before = people[2].row()
            assertError(503, "busy", people[2].post("save"))
            assertEquals(before, people[2].row(), "차지하지 않아야 한다")
            val linked = newcomer.link()
            assertEquals(200, linked.status, linked.contentAsString)
            assertEquals(false, newcomer.linkView()["saving"])
            assertTrue(newcomer.instant("next_save_at")!! <= Instant.now(), "살핌이 곧 집을 수 있게 지금이어야 한다")
            assertEquals(2, held.count)
        }
        people.take(2).forEach { it.finish() }
        people[2].save()
        assertState(people[2], "linked", null)
    }

    @Test
    fun `기한이 지난 차지는 interrupted 로 보이고 다시 누를 수 있다`() {
        val person = recorded(7256).linked()
        person.set("claim_id = ?, claimed_until = now() - interval '1 second'", UUID.randomUUID())
        assertEquals(listOf(false, "interrupted", "linked"), person.linkView().let { listOf(it["saving"], it["reason"], it["state"]) })
        person.save()
        assertEquals(listOf(false, null), person.linkView().let { listOf(it["saving"], it["reason"]) })
    }

    @Test
    fun `멈춘 연결도 누를 수 있고 성공하면 linked 로 돌아온다`() {
        val person = recorded(7257).linked()
        person.set("state = 'stopped', reason = 'branch_protected', failures = 3")
        person.save()
        assertState(person, "linked", null)
        assertEquals(0, person.row()!!["failures"])
    }
}
