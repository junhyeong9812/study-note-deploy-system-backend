package xyz.junproject.backend.gitrecord.usecase

import org.springframework.dao.DataAccessException
import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.gitrecord.domain.RecordFile
import xyz.junproject.backend.gitrecord.domain.StudyRecordFile
import xyz.junproject.backend.progress.domain.ReviewSchedule
import xyz.junproject.backend.progress.usecase.AccountSessions
import xyz.junproject.backend.shared.infra.RequestLog
import xyz.junproject.backend.study.usecase.StudyQuestionPort
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * 차지한 저장 하나를 끝까지 한다 — 기록을 파일로 만들어 저장소의 `study-record/` 에 커밋 하나로 올린다. 같은 내용이면 쓰지 않는다.
 * 어떻게 끝나도 차지를 푼다(DB 에 닿지 못하면 차지의 기한이 푼다). GitHub 을 부르는 동안 DB 연결을 쥐지 않는다.
 * 로그에는 정해진 낱말과 수만 — 토큰 · 답 · 저장소와 브랜치의 이름 · 예외의 글은 싣지 않는다
 * 주제를 하나씩 만들어 번호와 크기만 남기고, 저장소의 것과 다른 파일만 다시 만들어 쥔다 — 메모리에 있는 내용은 올릴 것(많아야 [MAX_UPLOAD_BYTES])과 주제 하나다
 * 단순화: 바뀐 것이 없어도 그 사람의 기록을 모두 다시 만들어 본다, 저장 한 번이 1분을 넘기 시작하면 바뀐 주제만 고른다
 */
class GitRecordSaver(
    private val records: GitRecords,
    private val github: GitHubAppPort,
    private val notes: NoteSourcePort,
    private val questions: StudyQuestionPort,
    private val sessions: AccountSessions,
    private val clock: Clock,
    private val requestLog: RequestLog,
    private val pause: (Duration) -> Unit = { Thread.sleep(it) },
) {
    fun run(requestId: String, claim: GitRecordClaim) {
        val attempt = Attempt(claim)
        val outcome = try {
            Outcome.Ended(attempt.save())
        } catch (failed: SaveFailed) {
            Outcome.Failed(failed.failure, failed.status)
        } catch (failed: GitHubCallFailed) {
            Outcome.Failed(failureOf(failed), failed.status)
        } catch (_: DataAccessException) {
            Outcome.Failed(SaveFailure.STORAGE_UNAVAILABLE, null)
        } catch (_: Throwable) {
            Outcome.Failed(SaveFailure.INTERNAL, null)
        }
        try {
            finish(requestId, claim, outcome, attempt.stage)
        } catch (_: Exception) {
            logFailure(requestId, SaveFailure.STORAGE_UNAVAILABLE, "finish", null)
        }
    }

    private sealed interface Outcome {
        /** [saved] 가 null 이면 올리기 직전에 연결 · 허용 · 기록이 달라져 그만두었다 */
        class Ended(val saved: SavedRecord?) : Outcome
        class Failed(val failure: SaveFailure, val status: Int?) : Outcome
    }

    private fun finish(requestId: String, claim: GitRecordClaim, outcome: Outcome, stage: String) {
        val now = clock.instant()
        when (outcome) {
            is Outcome.Failed -> {
                logFailure(requestId, outcome.failure, stage, outcome.status)
                records.fail(claim, outcome.failure, soon = now.plus(RETRY_AFTER), later = nextMorning(now))
            }
            is Outcome.Ended -> if (outcome.saved == null) {
                requestLog.log(requestId, "git record save dropped account_id=${claim.accountId}")
                records.release(claim)
            } else {
                records.succeed(claim, outcome.saved, now, nextMorning(now))
                requestLog.log(requestId, "git record saved account_id=${claim.accountId} topics=${outcome.saved.topics} skipped=${outcome.saved.skipped}")
            }
        }
    }

    private fun logFailure(requestId: String, failure: SaveFailure, stage: String, status: Int?) =
        requestLog.log(requestId, "git record save failed reason=${failure.word} stage=$stage status=${status ?: "-"}", "warning")

    private fun failureOf(failed: GitHubCallFailed): SaveFailure = when (failed.failure) {
        GitHubFailure.UNAVAILABLE -> SaveFailure.GITHUB_UNAVAILABLE
        GitHubFailure.RATE_LIMITED -> SaveFailure.RATE_LIMITED
        GitHubFailure.APP_UNAUTHORIZED -> SaveFailure.APP_MISCONFIGURED
        GitHubFailure.REJECTED -> SaveFailure.REJECTED
    }

    private class SaveFailed(val failure: SaveFailure, val status: Int? = null) : RuntimeException(null, null, false, false)

    /** 올릴 파일의 번호와 크기 — 내용은 쥐지 않는다 */
    private class BuiltFile(val topic: String, val path: String, val blobSha: String, val bytes: Long)

    /** 저장소의 것과 다른 파일 — [storedSha] 는 지금 저장소에 있는 것의 번호(없으면 null) */
    private class ChangedFile(val file: BuiltFile, val storedSha: String?)

    private inner class Attempt(private val claim: GitRecordClaim) {
        private val deadline: Instant = clock.instant().plus(TIME_LIMIT)
        private var wroteBefore = false
        private lateinit var contentHead: String
        var stage = "content"
            private set

        private fun enter(next: String) {
            stage = next
            if (!clock.instant().isBefore(deadline)) throw SaveFailed(SaveFailure.TIMED_OUT)
        }

        /** 쓰기 요청 사이를 띄운다 — 마지막 확인과 쓰기 사이에 끼지 않게 확인보다 먼저 부른다 */
        private fun paceWrite() {
            if (wroteBefore) pause(BETWEEN_WRITES)
            wroteBefore = true
        }

        private fun stillHeld(): Boolean {
            enter("confirm")
            return records.holds(claim, sessions.permittedStatuses(claim.githubId), clock.instant())
        }

        /** 저장한 결과 — 그만두었으면 null */
        fun save(): SavedRecord? {
            contentHead = readingContent { notes.currentHead().trim() }
            enter("records")
            val topics = claim.visitorId?.let(records::topicsOf).orEmpty()
            val paths = topics.associateWith(RecordFile::pathOf)
            val skipped = paths.values.count { it == null }
            val files = paths.mapNotNull { (topic, path) ->
                path?.let { fileOf(topic, it) }?.let { BuiltFile(topic, it.path, it.blobSha, it.content.size.toLong()) }
            }.sortedBy { it.path }
            if (files.isEmpty()) return if (stillHeld()) SavedRecord(0, skipped, null, null) else null
            val token = issueToken()
            return upload(token, files, skipped)
        }

        private fun <T> readingContent(read: () -> T): T = try {
            read()
        } catch (_: Exception) {
            throw SaveFailed(SaveFailure.CONTENT_UNAVAILABLE)
        }

        private fun fileOf(topic: String, path: String): RecordFile? {
            enter("records")
            val record = records.recordOf(claim.visitorId!!, topic)
            if (record.isEmpty) return null
            enter("content")
            val asked = if (record.attempts.isEmpty()) emptyList() else readingContent {
                questions.questionsAt(contentHead, topic, withNew = record.attempts.any { it.questionNumber < 0 })
            }
            return RecordFile(path, StudyRecordFile.render(record, asked) ?: throw SaveFailed(SaveFailure.TOO_LARGE))
        }

        /** 연결한 저장소 하나의 `contents` 쓰기로 좁힌 토큰 — 받은 것이 청한 것보다 넓거나 다르면 쓰지 않는다 */
        private fun issueToken(): InstallationToken {
            enter("token")
            val token = try {
                github.issueToken(claim.installationId, claim.repositoryId, mapOf("contents" to "write"))
            } catch (failed: GitHubCallFailed) {
                if (failed.failure != GitHubFailure.REJECTED) throw failed
                throw when (failed.status) {
                    403, 404 -> SaveFailed(SaveFailure.INSTALLATION_GONE, failed.status)
                    422 -> SaveFailed(SaveFailure.REPOSITORY_GONE, failed.status)
                    else -> failed
                }
            }
            if (token.permissions["contents"] != "write") throw SaveFailed(SaveFailure.PERMISSION_MISSING)
            // `metadata` 읽기는 청하지 않아도 늘 함께 온다
            if ((token.permissions - "contents").any { (name, level) -> name != "metadata" || level != "read" }) throw SaveFailed(SaveFailure.GITHUB_UNAVAILABLE)
            if (token.repositoryIds != listOf(claim.repositoryId)) throw SaveFailed(SaveFailure.REPOSITORY_GONE)
            return token
        }

        private fun linkedRepository(token: InstallationToken): GitHubRepository {
            enter("repository")
            val repository = github.repositories(token).repositories.singleOrNull()
            if (repository == null || repository.id != claim.repositoryId || repository.ownerId != claim.githubId || repository.frozen) {
                throw SaveFailed(SaveFailure.REPOSITORY_GONE)
            }
            if (claim.private && !repository.private) throw SaveFailed(SaveFailure.BECAME_PUBLIC)
            return repository
        }

        private fun upload(token: InstallationToken, files: List<BuiltFile>, skipped: Int): SavedRecord? {
            var repository = linkedRepository(token)
            var movedOnce = false
            var firstFileMade = false
            var changed = emptyList<RecordFile>()
            while (true) {
                enter("branch")
                val head = github.headOf(token, repository)
                val moved: Boolean
                if (head == null) {
                    if (firstFileMade) throw SaveFailed(SaveFailure.GITHUB_UNAVAILABLE)
                    repository = linkedRepository(token)
                    if (!stillHeld()) return null
                    firstFileMade = true
                    moved = !createFirstFile(token, repository)
                } else {
                    enter("tree")
                    val rootTree = github.rootTreeOf(token, repository, head)
                    changed = contentsOf(changedFiles(token, repository, rootTree, files), held = changed)
                    if (changed.isEmpty()) return if (stillHeld()) SavedRecord(0, skipped, repository, null) else null
                    val commit = commit(token, repository, rootTree, head, changed)
                    paceWrite()
                    val latest = linkedRepository(token)
                    enter("branch")
                    val untouched = latest.defaultBranch == repository.defaultBranch && github.headOf(token, latest) == head
                    repository = latest
                    if (untouched) {
                        if (!stillHeld()) return null
                        if (moveBranch(token, repository, head, commit)) return SavedRecord(changed.size, skipped, repository, commit)
                    }
                    moved = true
                }
                if (moved) {
                    if (movedOnce) throw SaveFailed(SaveFailure.BRANCH_MOVED)
                    movedOnce = true
                }
            }
        }

        /** 지금 저장소의 것과 다른 파일 — 우리 폴더의 자리에 다른 것이 있으면 멈춘다 */
        private fun changedFiles(token: InstallationToken, repository: GitHubRepository, rootTree: String, files: List<BuiltFile>): List<ChangedFile> {
            val root = github.tree(token, repository, rootTree, recursive = false)
            if (root.truncated) throw SaveFailed(SaveFailure.TREE_TOO_LARGE)
            val folder = root.entries.firstOrNull { it.path == RecordFile.FOLDER }
            if (folder != null && !folder.isFolder) throw SaveFailed(SaveFailure.PATH_CONFLICT)
            val existing = if (folder == null) emptyMap() else {
                enter("tree")
                val tree = github.tree(token, repository, folder.sha, recursive = true)
                if (tree.truncated) throw SaveFailed(SaveFailure.TREE_TOO_LARGE)
                tree.entries.associateBy { it.path }
            }
            if (RecordFile.pathsConflict(files.map { it.path }, existing)) throw SaveFailed(SaveFailure.PATH_CONFLICT)
            val changed = files.map { ChangedFile(it, existing[it.path]?.sha) }.filter { it.storedSha != it.file.blobSha }
            if (changed.sumOf { it.file.bytes } > MAX_UPLOAD_BYTES) throw SaveFailed(SaveFailure.TOO_LARGE)
            return changed
        }

        /**
         * 바뀐 파일의 내용을 다시 만든다 — 다시 할 때는 앞서 만든 [held] 를 쓴다. 그 사이 기록이 늘어 상한을 넘으면 그 순간 멈춘다.
         * 그 사이 기록이 없어진 주제와, 올릴 내용이 저장소의 것과 다시 같아진 파일은 빠진다(앞서 만든 것도 견준다 — 빈 커밋을 올리지 않는다)
         */
        private fun contentsOf(changed: List<ChangedFile>, held: List<RecordFile>): List<RecordFile> {
            val heldByPath = held.associateBy { it.path }
            var bytes = 0L
            return changed.mapNotNull { different ->
                val file = different.file
                (heldByPath[file.path] ?: fileOf(file.topic, file.path))?.takeIf { it.blobSha != different.storedSha }?.also {
                    bytes += it.content.size
                    if (bytes > MAX_UPLOAD_BYTES) throw SaveFailed(SaveFailure.TOO_LARGE)
                }
            }
        }

        private fun commit(token: InstallationToken, repository: GitHubRepository, rootTree: String, head: String, changed: List<RecordFile>): String {
            val tree = batchesOf(changed).fold(rootTree) { base, batch ->
                paceWrite()
                enter("tree")
                github.createTree(token, repository, base, batch)
            }
            paceWrite()
            enter("commit")
            return github.createCommit(token, repository, "study record: 주제 ${changed.size}개", tree, head, authorOf(repository))
        }

        private fun batchesOf(files: List<RecordFile>): List<List<RecordFile>> {
            val batches = mutableListOf<MutableList<RecordFile>>()
            var bytes = 0
            files.forEach { file ->
                if (batches.isEmpty() || batches.last().size == BATCH_FILES || bytes + file.content.size > BATCH_BYTES) {
                    batches += mutableListOf<RecordFile>()
                    bytes = 0
                }
                batches.last() += file
                bytes += file.content.size
            }
            return batches
        }

        /** 진짜 메일 주소를 묻지 않는다 — GitHub 이 계정마다 주는 주소로 적는다 */
        private fun authorOf(repository: GitHubRepository) =
            CommitAuthor(repository.ownerLogin, "${claim.githubId}+${repository.ownerLogin}@users.noreply.github.com")

        /** 브랜치를 옮겼는가 — 그 사이 다른 커밋이 먼저 들어왔으면 false. 답을 받지 못했으면 끝 커밋을 다시 읽어 가른다 */
        private fun moveBranch(token: InstallationToken, repository: GitHubRepository, head: String, commit: String): Boolean {
            stage = "update"
            try {
                github.moveBranch(token, repository, commit)
                return true
            } catch (failed: GitHubCallFailed) {
                val refused = isRefused(failed)
                if (!refused && failed.failure != GitHubFailure.UNAVAILABLE) throw failed
                val current = github.headOf(token, repository)
                if (current == commit) return true
                if (!refused) throw failed
                if (current != head) return false
                throw refusalOf(failed)
            }
        }

        /** 빈 저장소에 첫 커밋을 만들었는가 — 그 사이 다른 커밋이 먼저 들어왔으면 false */
        private fun createFirstFile(token: InstallationToken, repository: GitHubRepository): Boolean {
            paceWrite()
            stage = "first_commit"
            try {
                github.createFirstFile(token, repository, "${RecordFile.FOLDER}/README.md", README, "study record: 폴더 만들기", authorOf(repository))
                return true
            } catch (failed: GitHubCallFailed) {
                if (!isRefused(failed)) throw failed
                if (github.headOf(token, repository) != null) return false
                throw refusalOf(failed)
            }
        }

        private fun isRefused(failed: GitHubCallFailed) = failed.failure == GitHubFailure.REJECTED && (failed.status == 409 || failed.status == 422)

        private fun refusalOf(failed: GitHubCallFailed) =
            SaveFailed(if (failed.branchRule) SaveFailure.BRANCH_PROTECTED else SaveFailure.REJECTED, failed.status)
    }

    companion object {
        /** 이만큼 연달아 실패하면 한 시간마다가 아니라 하루에 한 번만 다시 한다 */
        const val FAILURES_BEFORE_WAIT = 3
        /** 저장 하나의 기한 — 차지의 기한보다 짧아야 다른 저장과 겹치지 않는다 */
        val TIME_LIMIT: Duration = Duration.ofMinutes(10)
        private val RETRY_AFTER: Duration = Duration.ofHours(1)
        private val BETWEEN_WRITES: Duration = Duration.ofSeconds(1)
        private const val MORNING_HOUR = 5
        private const val BATCH_FILES = 100
        private const val BATCH_BYTES = 1_000_000
        private const val MAX_UPLOAD_BYTES = 20_000_000L
        private const val README = "이 폴더에는 학습 사이트가 내 학습 기록을 저장합니다.\n여기서 고친 파일은 다음 저장 때 덮어쓰므로 메모는 이 폴더 밖에 두세요.\n"

        /** 이튿날 05:00(한국 시간) */
        fun nextMorning(now: Instant): Instant = ReviewSchedule.dateOf(now).plusDays(1).atTime(MORNING_HOUR, 0).atZone(ReviewSchedule.ZONE).toInstant()
    }
}
