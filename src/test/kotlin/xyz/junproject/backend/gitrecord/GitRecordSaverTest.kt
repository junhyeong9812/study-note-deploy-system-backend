package xyz.junproject.backend.gitrecord

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessResourceFailureException
import xyz.junproject.backend.gitrecord.FakeGitHubRepositories.Companion.LOGIN
import xyz.junproject.backend.gitrecord.FakeGitHubRepositories.Companion.OWNER_ID
import xyz.junproject.backend.gitrecord.FakeGitHubRepositories.Companion.REPOSITORY_ID
import xyz.junproject.backend.gitrecord.FakeGitHubRepositories.Entry
import xyz.junproject.backend.gitrecord.FakeGitHubRepositories.Reply
import xyz.junproject.backend.gitrecord.domain.TopicRecord
import xyz.junproject.backend.gitrecord.usecase.DueGitRecord
import xyz.junproject.backend.gitrecord.usecase.DueGitRecordClaim
import xyz.junproject.backend.gitrecord.usecase.GitRecordAccount
import xyz.junproject.backend.gitrecord.usecase.GitRecordClaim
import xyz.junproject.backend.gitrecord.usecase.GitRecordLink
import xyz.junproject.backend.gitrecord.usecase.GitRecordSaver
import xyz.junproject.backend.gitrecord.usecase.GitRecords
import xyz.junproject.backend.gitrecord.usecase.LinkRemoval
import xyz.junproject.backend.gitrecord.usecase.LinkWrite
import xyz.junproject.backend.gitrecord.usecase.NewGitRecordLink
import xyz.junproject.backend.gitrecord.usecase.SaveFailure
import xyz.junproject.backend.gitrecord.usecase.SavedRecord
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.progress.domain.AccountStatus
import xyz.junproject.backend.progress.usecase.AccountSessions
import xyz.junproject.backend.quiz.FakeNoteSource
import xyz.junproject.backend.quiz.MutableClock
import xyz.junproject.backend.study.usecase.StudyQuestionPort
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** 저장 하나 — 진짜 소켓 너머의 가짜 저장소에서 저장 전후를 견준다 */
class GitRecordSaverTest {
    private val logs = LogCapture()
    private val github = FakeGitHubRepositories()
    private val clock = MutableClock(Instant.parse("2026-12-24T03:00:00Z"))
    private val notes = FakeNoteSource()
    private val records = RecordsInMemory()
    private val pauses = mutableListOf<Duration>()
    private var questions = StudyQuestionPort { _, _, _ -> emptyList() }
    private val claim = GitRecordClaim(UUID.randomUUID(), 11, OWNER_ID, 21, FakeGitHubRepositories.INSTALLATION_ID, REPOSITORY_ID, private = true)
    private val file = "study-record/cs/os/process.md"

    @AfterEach fun close() { github.close(); logs.close() }

    /** 저장이 만지는 것만 있는 기록 */
    private class RecordsInMemory : GitRecords {
        var topics = listOf("cs/os/process")
        var readAt: Instant = Instant.parse("2026-12-20T00:00:00Z")
        var held = true
        /** 주제의 기록을 읽을 때마다 읽기 전에 부른다 — 몇 번째 읽기인지(1부터) */
        var onRead: (topic: String, reading: Int) -> Unit = { _, _ -> }
        private val readings = mutableMapOf<String, Int>()
        var onHolds: () -> Unit = {}
        val ends = mutableListOf<Any>()
        override fun topicsOf(visitorId: Long) = topics
        override fun recordOf(visitorId: Long, topic: String): TopicRecord {
            onRead(topic, readings.merge(topic, 1, Int::plus)!!)
            return TopicRecord(topic, readAt, emptyList(), emptyList(), emptyList(), emptyList())
        }
        fun forgetReadings() = readings.clear()
        override fun holds(claim: GitRecordClaim, permitted: List<AccountStatus>, now: Instant): Boolean { onHolds(); return held }
        override fun succeed(claim: GitRecordClaim, saved: SavedRecord, now: Instant, nextSaveAt: Instant) { ends += saved }
        override fun fail(claim: GitRecordClaim, failure: SaveFailure, soon: Instant, later: Instant) { ends += failure }
        override fun release(claim: GitRecordClaim) { ends += "released" }
        override fun accountOf(accountId: Long): GitRecordAccount = error("저장이 부르지 않는다")
        override fun linkOf(accountId: Long): GitRecordLink = error("저장이 부르지 않는다")
        override fun writeLink(accountId: Long, expected: UUID?, link: NewGitRecordLink, permitted: List<AccountStatus>, now: Instant): LinkWrite = error("저장이 부르지 않는다")
        override fun removeLink(accountId: Long, linkId: UUID): LinkRemoval = error("저장이 부르지 않는다")
        override fun claim(accountId: Long, linkId: UUID, claimId: UUID, permitted: List<AccountStatus>, now: Instant, until: Instant, attemptedBefore: Instant): GitRecordClaim = error("저장이 부르지 않는다")
        override fun dueLinks(now: Instant): List<DueGitRecord> = error("저장이 부르지 않는다")
        override fun claimDue(accountId: Long, linkId: UUID, claimId: UUID, permitted: List<AccountStatus>, now: Instant, until: Instant, later: Instant): DueGitRecordClaim = error("저장이 부르지 않는다")
    }

    private fun save(claim: GitRecordClaim = this.claim, callTimeout: Duration = Duration.ofSeconds(10)): Any {
        val before = records.ends.size
        GitRecordSaver(records, github.client(clock, callTimeout), notes, { head, topic, withNew -> questions.questionsAt(head, topic, withNew) }, AccountSessions(setOf(OWNER_ID)), clock,
            logs.requestLog, pauses::add).run("req-1", claim)
        assertEquals(before + 1, records.ends.size, "끝을 한 번 적는다")
        return records.ends.last()
    }

    private fun assertFails(failure: SaveFailure, what: String = failure.word) {
        val head = github.head
        assertEquals(failure, save(), what)
        assertEquals(head, github.head, "$what: 브랜치가 옮겨졌다")
        assertTrue(logs.lines.last { it.contains("git record") }.contains("git record save failed reason=${failure.word} stage="), what)
    }

    // ── 올리기 ───────────────────────────────────────────

    @Test
    fun `우리 폴더의 다른 파일만 커밋 하나로 올리고 밖과 이력은 그대로다`() {
        records.topics = listOf("cs/os/process", "cs/os/thread", "cs/.git/x")
        val before = github.push("README.md" to "내 글", "src/a.kt" to "코드", "study-record/memo.md" to "사용자의 메모", "study-record-2/x.md" to "밖")
        val saved = save() as SavedRecord
        val head = github.head!!
        assertEquals(listOf(2, 1, head), listOf(saved.topics, saved.skipped, saved.commitSha))
        val commit = github.commits.getValue(head)
        assertEquals(listOf(before), commit.parents)
        assertEquals("study record: 주제 2개", commit.message)
        assertEquals(mapOf("name" to LOGIN, "email" to "$OWNER_ID+$LOGIN@users.noreply.github.com"), commit.author)
        assertEquals(github.filesOf(before), github.filesOf(head) - setOf(file, "study-record/cs/os/thread.md"))
        assertTrue(github.textAt(head, file)!!.endsWith("\n- 읽음: 2026-12-20\n"))
        assertTrue(logs.lines.any { it.contains("git record saved account_id=11 topics=2 skipped=1") }, logs.lines.toString())
        assertEquals(github.writes.size - 1, pauses.size, "쓰기 요청 사이마다 쉰다")
    }

    @Test
    fun `같은 기록이면 날이 바뀌어도 쓰지 않고 바뀐 것만 다시 올린다`() {
        github.push("README.md" to "내 글")
        records.topics = listOf("cs/os/process", "cs/os/thread")
        save()
        val head = github.head
        val writes = github.writes.size
        clock.advance(Duration.ofDays(1))
        assertEquals(0, (save() as SavedRecord).topics)
        assertEquals(writes to head, github.writes.size to github.head)
        github.push(file to "사용자가 고친 것")
        assertEquals(1, (save() as SavedRecord).topics)
        assertTrue(github.textAt(github.head!!, file)!!.contains("읽음"))
    }

    /** 저장된 기록을 만든 뒤, 다음 저장의 두 번째 읽기에서 [topic] 의 기록이 처음 저장한 것으로 돌아오게 한다 */
    private fun changeThenRestore(topic: String) {
        val saved = records.readAt
        val changed = saved.plus(Duration.ofDays(1))
        records.forgetReadings()
        records.onRead = { read, reading -> records.readAt = if (read == topic && reading == 2) saved else changed }
    }

    @Test
    fun `다시 만드는 사이 저장소의 것과 같아진 파일은 올리지 않는다`() {
        github.push("README.md" to "내 글")
        save()
        val head = github.head
        val writes = github.writes.size
        changeThenRestore("cs/os/process")
        val saved = save() as SavedRecord
        assertEquals(listOf(0, 0, null), listOf(saved.topics, saved.skipped, saved.commitSha))
        assertEquals(writes to head, github.writes.size to github.head, "빈 커밋을 올렸다")
    }

    @Test
    fun `같아진 파일만 빠지고 바뀐 파일은 올라간다`() {
        records.topics = listOf("cs/os/process", "cs/os/thread")
        github.push("README.md" to "내 글")
        save()
        val before = github.filesOf(github.head!!)
        changeThenRestore("cs/os/process")
        assertEquals(1, (save() as SavedRecord).topics)
        val after = github.filesOf(github.head!!)
        assertEquals("study record: 주제 1개", github.commits.getValue(github.head!!).message)
        assertEquals(setOf("study-record/cs/os/thread.md"), after.keys.filterTo(mutableSetOf()) { after[it] != before[it] })
    }

    @Test
    fun `브랜치가 움직여 다시 할 때 앞서 만든 파일이 새 끝의 것과 같으면 올리지 않는다`() {
        github.push("README.md" to "내 글")
        records.onRead = { _, reading -> records.readAt = Instant.parse("2026-12-2${reading}T00:00:00Z") }
        var pushed: String? = null
        github.interfere = { request ->
            if (request.method == "PATCH" && pushed == null) {
                val ours = Regex("[0-9a-f]{40}").find(request.body)!!.value
                pushed = github.push(file to github.textAt(ours, file)!!)
            }
            null
        }
        val saved = save() as SavedRecord
        assertNotNull(pushed)
        assertEquals(0 to null, saved.topics to saved.commitSha)
        assertEquals(pushed, github.head, "빈 커밋을 올렸다")
    }

    @Test
    fun `쓰기 토큰은 연결한 저장소 하나와 contents 로 좁힌다`() {
        github.push("README.md" to "내 글")
        save()
        val asked = github.received.filter { it.path.endsWith("/access_tokens") }
        assertEquals(listOf("""{"repository_ids":[$REPOSITORY_ID],"permissions":{"contents":"write"}}"""), asked.map { it.body })
    }

    @Test
    fun `파일이 없으면 저장소에 닿지 않고 성공이다`() {
        records.topics = emptyList()
        assertEquals(SavedRecord(0, 0, null, null), save())
        assertEquals(SavedRecord(0, 0, null, null), save(claim.copy(visitorId = null)))
        assertEquals(0, github.received.size)
    }

    @Test
    fun `빈 저장소에는 폴더의 안내로 첫 커밋을 만들고 이어 간다`() {
        assertEquals(1, (save() as SavedRecord).topics)
        assertEquals(setOf("study-record/README.md", file), github.recordedPaths())
        val first = github.commits.getValue(github.commits.getValue(github.head!!).parents.single())
        assertEquals(emptyList<String>() to LOGIN, first.parents to first.author["name"])
        val readme = github.textAt(github.head!!, "study-record/README.md")
        clock.advance(Duration.ofDays(1))
        save()
        assertEquals(readme, github.textAt(github.head!!, "study-record/README.md"))
    }

    @Test
    fun `많은 파일은 백 개씩 나눠 한 커밋으로 올린다`() {
        github.push("README.md" to "내 글")
        records.topics = (1..205).map { "cs/os/topic-$it" }
        assertEquals(205, (save() as SavedRecord).topics)
        assertEquals(3, github.writes.count { it.path.endsWith("/git/trees") })
        assertEquals(205, github.recordedPaths().size)
        assertEquals(2, github.commits.size)
    }

    // ── 올리기 직전의 확인 ────────────────────────────────

    @Test
    fun `올리기 직전에 연결이나 허용이 달라졌으면 올리지 않고 차지만 푼다`() {
        val before = github.push("README.md" to "내 글")
        records.held = false
        records.onHolds = { assertTrue(github.writes.any { it.path.endsWith("/git/commits") }, "커밋을 만든 뒤에 본다") }
        assertEquals("released", save())
        assertEquals(before, github.head)
        assertTrue(github.writes.none { it.method == "PATCH" })
        records.onHolds = {}
        github.branches.clear()
        assertEquals("released", save())
        assertNull(github.head, "빈 저장소에도 만들지 않는다")
        records.topics = emptyList()
        assertEquals("released", save(), "올릴 것이 없어도 성공으로 적지 않는다")
    }

    @Test
    fun `비공개로 연결한 저장소가 공개가 되면 저장 도중이라도 올리지 않는다`() {
        github.push("README.md" to "내 글")
        github.repository += "private" to false
        assertFails(SaveFailure.BECAME_PUBLIC)
        assertEquals(0, github.writes.size)
        assertTrue(save(claim.copy(private = false)) is SavedRecord, "공개로 연결했으면 올린다")

        github.repository += "private" to true
        records.readAt = Instant.parse("2026-12-21T00:00:00Z")
        github.interfere = { request -> if (request.path.endsWith("/git/commits") && request.method == "POST") github.repository += "private" to false; null }
        assertFails(SaveFailure.BECAME_PUBLIC, "커밋을 만드는 사이 공개로")
        github.repository += "private" to true
        github.interfere = { request -> if (request.method == "GET" && request.path.contains("/git/ref/")) github.repository += "private" to false; null }
        github.branches.clear()
        assertFails(SaveFailure.BECAME_PUBLIC, "빈 저장소가 공개로")
    }

    @Test
    fun `도중에 보관되거나 저장소가 다른 것이 되면 멈춘다`() {
        github.push("README.md" to "내 글")
        listOf("archived" to true, "disabled" to true, "id" to REPOSITORY_ID + 5, "owner" to mapOf("id" to 5, "login" to LOGIN)).forEach { change ->
            val original = github.repository
            github.interfere = { request -> if (request.path.endsWith("/git/commits") && request.method == "POST") github.repository = original + change; null }
            assertFails(SaveFailure.REPOSITORY_GONE, "$change")
            github.repository = original
        }
    }

    // ── 브랜치 ───────────────────────────────────────────

    /** [times] 번까지, 그 요청이 올 때마다 사용자가 먼저 올린다 */
    private fun pushDuring(times: Int, matches: (FakeGitHubRepositories.Received) -> Boolean) {
        var pushed = 0
        github.interfere = { request -> if (matches(request) && pushed < times) github.push("mine-${++pushed}.md" to "사용자의 푸시"); null }
    }

    @Test
    fun `도중의 푸시는 덮지 않고 새 끝에서 한 번만 다시 한다`() {
        listOf<Pair<String, (FakeGitHubRepositories.Received) -> Boolean>>(
            "확인하기 전" to { it.method == "POST" && it.path.endsWith("/git/commits") }, "옮기는 순간" to { it.method == "PATCH" },
        ).forEach { (what, moment) ->
            github.branches.clear()
            github.push("README.md" to "내 글")
            pushDuring(1, moment)
            assertEquals(1, (save() as SavedRecord).topics, what)
            assertTrue(github.filesOf(github.head!!).keys.containsAll(setOf("mine-1.md", file)), what)
            assertEquals("사용자의 커밋", github.commits.getValue(github.commits.getValue(github.head!!).parents.single()).message, what)

            github.branches.clear()
            github.push("README.md" to "내 글")
            pushDuring(2, moment)
            assertEquals(SaveFailure.BRANCH_MOVED, save(), what)
            assertEquals("사용자의 커밋", github.commits.getValue(github.head!!).message, what)
        }
        assertTrue(github.writes.filter { it.method == "PATCH" }.all { it.body.contains("\"force\":false") })
    }

    @Test
    fun `기본 브랜치가 바뀌면 새 브랜치에서 다시 한다`() {
        github.push("README.md" to "내 글")
        val before = github.head
        github.push("other.md" to "다른 브랜치", branch = "trunk")
        github.interfere = { request -> if (request.path.endsWith("/git/commits") && request.method == "POST") github.repository += "default_branch" to "trunk"; null }
        assertEquals(1, (save() as SavedRecord).topics)
        assertEquals(before, github.head)
        assertTrue(file in github.filesOf(github.branches.getValue("trunk")))
    }

    @Test
    fun `끝이 그대로인데 거절되면 글로 보호 규칙을 가른다`() {
        github.push("README.md" to "내 글")
        listOf("Protected branch update failed", "Repository rule violations found", "Commits must have verified signatures", "must be SIGNED").forEach { message ->
            github.interfere = { if (it.method == "PATCH") Reply(422, mapOf("message" to message)) else null }
            assertFails(SaveFailure.BRANCH_PROTECTED, message)
        }
        github.interfere = { if (it.method == "PATCH") Reply(409, mapOf("message" to "Something else")) else null }
        assertFails(SaveFailure.REJECTED)
        github.interfere = { if (it.method == "PATCH") Reply(403, mapOf("message" to "Something else")) else null }
        assertFails(SaveFailure.REJECTED)
    }

    @Test
    fun `옮긴 답을 받지 못하면 끝 커밋을 다시 읽어 가른다`() {
        github.push("README.md" to "내 글")
        github.interfere = { request ->
            if (request.method == "PATCH") {
                github.branches[FakeGitHubRepositories.BRANCH] = Regex("[0-9a-f]{40}").find(request.body)!!.value
                Reply(502, "")
            } else null
        }
        val landed = save() as SavedRecord
        assertEquals(github.head, landed.commitSha)
        assertEquals(1, landed.topics)
        records.readAt = Instant.parse("2026-12-21T00:00:00Z")
        github.interfere = { if (it.method == "PATCH") Reply(502, "") else null }
        assertFails(SaveFailure.GITHUB_UNAVAILABLE)
        assertEquals(2, github.writes.count { it.method == "PATCH" }, "되풀이하지 않는다")
    }

    // ── 실패의 갈래 ──────────────────────────────────────

    @Test
    fun `토큰 요청의 답마다 정한 낱말이다`() {
        github.push("README.md" to "내 글")
        val granted = mapOf("contents" to "write", "metadata" to "read")
        val linked = listOf(mapOf("id" to REPOSITORY_ID))
        val cases = listOf(
            Reply(401, mapOf("message" to "x")) to SaveFailure.APP_MISCONFIGURED, Reply(404, mapOf("message" to "x")) to SaveFailure.INSTALLATION_GONE,
            Reply(403, mapOf("message" to "This installation has been suspended")) to SaveFailure.INSTALLATION_GONE, Reply(422, mapOf("message" to "x")) to SaveFailure.REPOSITORY_GONE,
            Reply(403, mapOf("message" to "You have exceeded a secondary rate limit")) to SaveFailure.RATE_LIMITED, Reply(403, "", mapOf("retry-after" to "60")) to SaveFailure.RATE_LIMITED,
            Reply(403, "", mapOf("x-ratelimit-remaining" to "0")) to SaveFailure.RATE_LIMITED, Reply(429, "") to SaveFailure.RATE_LIMITED,
            Reply(500, "") to SaveFailure.GITHUB_UNAVAILABLE, Reply(302, "", mapOf("location" to "/elsewhere")) to SaveFailure.GITHUB_UNAVAILABLE,
            Reply(201, "not json") to SaveFailure.GITHUB_UNAVAILABLE, Reply(418, "") to SaveFailure.REJECTED,
            Reply(201, mapOf("token" to "t", "permissions" to mapOf("contents" to "read"), "repositories" to linked)) to SaveFailure.PERMISSION_MISSING,
            Reply(201, mapOf("token" to "t", "permissions" to granted, "repositories" to linked + mapOf("id" to 8))) to SaveFailure.REPOSITORY_GONE,
            Reply(201, mapOf("token" to "t", "permissions" to granted)) to SaveFailure.REPOSITORY_GONE,
            Reply(201, mapOf("token" to "t", "permissions" to granted + ("issues" to "write"), "repositories" to linked)) to SaveFailure.GITHUB_UNAVAILABLE,
            Reply(201, mapOf("token" to "TOKEN-MARKER\nx", "permissions" to granted, "repositories" to linked)) to SaveFailure.GITHUB_UNAVAILABLE,
        )
        cases.forEach { (reply, failure) ->
            github.interfere = { if (it.path.endsWith("/access_tokens")) reply else null }
            assertFails(failure, "${reply.status} ${reply.body}")
        }
        assertEquals(0, github.writes.size)
        assertTrue(github.received.none { it.path == "/elsewhere" })
    }

    @Test
    fun `답이 늦거나 너무 크면 끊는다`() {
        github.push("README.md" to "내 글")
        github.interfere = { if (it.path == "/installation/repositories") { Thread.sleep(1_500); null } else null }
        val started = System.nanoTime()
        assertEquals(SaveFailure.GITHUB_UNAVAILABLE, save(callTimeout = Duration.ofMillis(300)))
        assertTrue(Duration.ofNanos(System.nanoTime() - started) < Duration.ofMillis(1_400))
        github.interfere = { if (it.path == "/installation/repositories") Reply(200, mapOf("total_count" to 1, "x" to "x".repeat(1024 * 1024))) else null }
        assertFails(SaveFailure.GITHUB_UNAVAILABLE)
    }

    @Test
    fun `우리 폴더의 자리에 다른 것이 있으면 멈춘다`() {
        val blob = github.storeBlob("x".toByteArray())
        listOf(mapOf("study-record" to Entry("100644", "blob", blob)), mapOf("study-record" to Entry("120000", "blob", blob)), mapOf("study-record" to Entry("160000", "commit", blob)),
            mapOf("$file/x" to Entry("100644", "blob", blob)), mapOf("study-record/cs" to Entry("120000", "blob", blob)), mapOf(file to Entry("160000", "commit", blob)),
        ).forEach { entries ->
            github.branches.clear()
            github.commitEntries(entries)
            assertFails(SaveFailure.PATH_CONFLICT, entries.toString())
        }
        assertEquals(0, github.writes.size)
    }

    @Test
    fun `잘린 트리로는 견주지 않는다`() {
        github.push("study-record/memo.md" to "x")
        listOf(false, true).forEach { recursive ->
            github.interfere = { if (it.method == "GET" && it.path.contains("/git/trees/") && it.path.endsWith("recursive=1") == recursive) Reply(200, mapOf("truncated" to true, "tree" to
                listOf(mapOf("path" to "study-record", "mode" to "040000", "type" to "tree", "sha" to "a".repeat(40))))) else null }
            assertFails(SaveFailure.TREE_TOO_LARGE)
        }
    }

    @Test
    fun `노트와 DB 의 장애와 모르는 예외와 기한도 끝을 적는다`() {
        github.push("README.md" to "내 글")
        notes.currentHeadFails = true
        assertFails(SaveFailure.CONTENT_UNAVAILABLE)
        notes.currentHeadFails = false
        records.onHolds = { throw DataAccessResourceFailureException("ANSWER-MARKER") }
        assertFails(SaveFailure.STORAGE_UNAVAILABLE)
        records.onHolds = { throw OutOfMemoryError("ANSWER-MARKER") }
        assertFails(SaveFailure.INTERNAL)
        records.onHolds = {}
        github.interfere = { if (it.path.contains("/git/trees")) clock.advance(Duration.ofMinutes(6)); null }
        assertFails(SaveFailure.TIMED_OUT)
        assertTrue(logs.lines.none { it.contains("ANSWER-MARKER") })
    }

    @Test
    fun `어떤 요청이 어떻게 실패해도 값과 이름은 로그에 없다`() {
        github.push("README.md" to "내 글")
        listOf(401, 403, 404, 409, 422, 500).forEach { status ->
            (0..12).forEach { failing ->
                var seen = 0
                github.interfere = { if (seen++ == failing) Reply(status, mapOf("message" to "GITHUB-MARKER ${FakeGitHubRepositories.REPOSITORY_NAME}")) else null }
                records.readAt = records.readAt.plus(Duration.ofDays(1))
                save()
            }
        }
        val recorded = logs.lines.filter { it.contains("git record") }
        assertTrue(recorded.count { it.contains("save failed reason=") } > 40, "실패가 실제로 났다")
        recorded.forEach { line ->
            assertTrue(Regex(".*:git record (saved account_id=11 topics=\\d+ skipped=0|save failed reason=[a-z_]+ stage=[a-z_]+ status=(\\d+|-))").matches(line), line)
        }
        listOf("MARKER", LOGIN, "eyJ", FakeGitHubRepositories.privateKeyText).forEach { secret -> assertTrue(logs.lines.none { it.contains(secret) }, secret) }
    }
}
