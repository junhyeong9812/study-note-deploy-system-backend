package xyz.junproject.backend.gitrecord.infra

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import xyz.junproject.backend.gitrecord.domain.AttemptSource
import xyz.junproject.backend.gitrecord.domain.RecordedAttempt
import xyz.junproject.backend.gitrecord.domain.RecordedConnection
import xyz.junproject.backend.gitrecord.domain.RecordedContrast
import xyz.junproject.backend.gitrecord.domain.RecordedPrediction
import xyz.junproject.backend.gitrecord.domain.StudyRecordFile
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
import xyz.junproject.backend.progress.domain.AccountStatus
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.progress.infra.ProgressStore
import java.sql.ResultSet
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * 깃 저장의 연결 줄(`git_record` — 표는 `ProgressStore.SCHEMA` 에 있다)과 파일에 실을 기록의 읽기.
 * 처음 닿을 때 [ProgressStore] 의 표 만들기를 거친다(앱이 뜰 때 DB 가 없어 표가 아직 없을 수 있다 — 성공하기 전까지 호출마다 다시).
 * 문장마다 연결을 빌리고 돌려준다. 실패는 DataAccessException 그대로.
 */
class GitRecordStore(private val jdbc: JdbcTemplate) : GitRecords {
    private val schema = ProgressStore(jdbc)
    @Volatile private var schemaReady = false

    private fun <T> reach(work: (JdbcTemplate) -> T): T {
        if (!schemaReady) {
            schema.createSchema()
            schemaReady = true
        }
        return work(jdbc)
    }

    override fun accountOf(accountId: Long): GitRecordAccount? = reach { database ->
        database.query("SELECT id, github_id, github_login, status FROM account WHERE id = ?", RowMapper { row, _ ->
            GitRecordAccount(row.getLong("id"), row.getLong("github_id"), row.getString("github_login"), AccountStatus.of(row.getString("status"))!!)
        }, accountId).singleOrNull()
    }

    override fun linkOf(accountId: Long): GitRecordLink? = reach { database ->
        database.query("SELECT * FROM git_record WHERE account_id = ?", RowMapper { row, _ ->
            GitRecordLink(row.getObject("link_id", UUID::class.java), row.getLong("installation_id"), row.getLong("repository_id"), row.getString("repository_name"),
                row.getBoolean("is_private"), row.getString("state"), row.getString("reason"), instantOf(row, "claimed_until"), instantOf(row, "last_attempt_at"), instantOf(row, "last_success_at"),
                instantOf(row, "next_save_at")!!)
        }, accountId).singleOrNull()
    }

    override fun writeLink(accountId: Long, expected: UUID?, link: NewGitRecordLink, permitted: List<AccountStatus>, now: Instant): LinkWrite = reach { database ->
        val written = if (expected == null) {
            database.update(
                """
                $PERMITTED_ACCOUNT
                INSERT INTO git_record (account_id, link_id, installation_id, repository_id, repository_name, is_private, state, next_save_at)
                SELECT id, ?, ?, ?, ?, ?, 'linked', ? FROM permitted_account
                ON CONFLICT (account_id) DO NOTHING
                """.trimIndent(),
                accountId, words(permitted), link.linkId, link.installationId, link.repositoryId, link.repositoryName, link.private, timestamp(now))
        } else {
            // 같은 저장소로 다시 연결한 것이면 지난 저장의 표시를 남긴다 — 오른쪽의 칸은 바꾸기 전의 값이다
            database.update(
                """
                $PERMITTED_ACCOUNT
                UPDATE git_record g SET link_id = ?, installation_id = ?, repository_id = ?, repository_name = ?, is_private = ?, state = 'linked', reason = NULL,
                    failures = 0, next_save_at = ?, claim_id = NULL, claimed_until = NULL,
                    last_attempt_at = CASE WHEN g.repository_id = ? THEN g.last_attempt_at END,
                    last_success_at = CASE WHEN g.repository_id = ? THEN g.last_success_at END,
                    last_commit_sha = CASE WHEN g.repository_id = ? THEN g.last_commit_sha END
                FROM permitted_account WHERE g.account_id = permitted_account.id AND g.link_id = ?
                """.trimIndent(),
                accountId, words(permitted), link.linkId, link.installationId, link.repositoryId, link.repositoryName, link.private, timestamp(now),
                link.repositoryId, link.repositoryId, link.repositoryId, expected)
        }
        when {
            written == 1 -> LinkWrite.WRITTEN
            accountOf(accountId)?.status in permitted -> LinkWrite.LINK_CHANGED
            else -> LinkWrite.NOT_PERMITTED
        }
    }

    override fun removeLink(accountId: Long, linkId: UUID): LinkRemoval = reach { database ->
        when {
            database.update("DELETE FROM git_record WHERE account_id = ? AND link_id = ?", accountId, linkId) == 1 -> LinkRemoval.REMOVED
            linkOf(accountId) == null -> LinkRemoval.NOT_LINKED
            else -> LinkRemoval.LINK_CHANGED
        }
    }

    override fun claim(accountId: Long, linkId: UUID, claimId: UUID, permitted: List<AccountStatus>, now: Instant, until: Instant, attemptedBefore: Instant): GitRecordClaim? = reach { database ->
        database.query(
            """
            $PERMITTED_ACCOUNT
            UPDATE git_record g SET claim_id = ?, claimed_until = ?, last_attempt_at = ?, next_save_at = ?
            FROM permitted_account WHERE g.account_id = permitted_account.id AND g.link_id = ?
                AND (g.claim_id IS NULL OR g.claimed_until <= ?) AND (g.last_attempt_at IS NULL OR g.last_attempt_at <= ?)
            RETURNING $CLAIMED
            """.trimIndent(),
            RowMapper { row, _ -> claimOf(row, claimId) },
            accountId, words(permitted), claimId, timestamp(until), timestamp(now), timestamp(until), linkId, timestamp(now), timestamp(attemptedBefore),
            ProgressStore.accountTokenHash(accountId)).singleOrNull()
    }

    private fun claimOf(row: ResultSet, claimId: UUID) = GitRecordClaim(claimId, row.getLong("account_id"), row.getLong("github_id"), row.getObject("visitor_id") as Long?,
        row.getLong("installation_id"), row.getLong("repository_id"), row.getBoolean("is_private"))

    override fun dueLinks(now: Instant): List<DueGitRecord> = reach { database ->
        database.query(
            """
            SELECT g.account_id, g.link_id, a.github_id, a.status FROM git_record g JOIN account a ON a.id = g.account_id
            WHERE $DUE ORDER BY g.next_save_at, g.account_id
            """.trimIndent(),
            RowMapper { row, _ ->
                DueGitRecord(row.getLong("account_id"), row.getLong("github_id"), AccountStatus.of(row.getString("status"))!!, row.getObject("link_id", UUID::class.java))
            },
            timestamp(now), timestamp(now))
    }

    /** `due` 가 줄을 잠그고 바꾸기 전의 차지를 읽는다 — `RETURNING` 은 바꾼 뒤의 값만 준다. 계정 줄을 먼저 잠그는 차례는 다른 문장과 같다 */
    override fun claimDue(accountId: Long, linkId: UUID, claimId: UUID, permitted: List<AccountStatus>, now: Instant, until: Instant, later: Instant): DueGitRecordClaim? = reach { database ->
        database.query(
            """
            $PERMITTED_ACCOUNT,
            due AS (SELECT g.account_id, g.claim_id IS NOT NULL AS interrupted FROM git_record g JOIN permitted_account ON permitted_account.id = g.account_id
                WHERE g.link_id = ? AND $DUE FOR UPDATE OF g)
            UPDATE git_record g SET claim_id = ?, claimed_until = ?, last_attempt_at = ?, failures = g.failures + CASE WHEN due.interrupted THEN 1 ELSE 0 END,
                next_save_at = CASE WHEN due.interrupted AND g.failures + 1 >= ? THEN ?::timestamptz ELSE ?::timestamptz END
            FROM due JOIN permitted_account ON permitted_account.id = due.account_id WHERE g.account_id = due.account_id
            RETURNING $CLAIMED, due.interrupted
            """.trimIndent(),
            RowMapper { row, _ -> DueGitRecordClaim(claimOf(row, claimId), row.getBoolean("interrupted")) },
            accountId, words(permitted), linkId, timestamp(now), timestamp(now), claimId, timestamp(until), timestamp(now),
            GitRecordSaver.FAILURES_BEFORE_WAIT, timestamp(later), timestamp(until), ProgressStore.accountTokenHash(accountId)).singleOrNull()
    }

    override fun topicsOf(visitorId: Long): List<String> = reach { database ->
        database.queryForList(
            """
            SELECT DISTINCT topic_path FROM (
                SELECT a.topic_path FROM quiz_attempt a LEFT JOIN quiz_grade g ON g.attempt_id = a.attempt_id ${ProgressStore.VISIBILITY_JOIN}
                    WHERE a.visitor_id = ? AND ${ProgressStore.VISIBLE}
                UNION ALL SELECT topic_path FROM (SELECT DISTINCT ON (topic_path) topic_path, is_read FROM reading_mark WHERE visitor_id = ?
                    ORDER BY topic_path, mark_id DESC) latest WHERE is_read
                UNION ALL SELECT topic_path FROM study_prediction WHERE visitor_id = ?
                UNION ALL SELECT topic_path FROM study_contrast WHERE visitor_id = ?
                UNION ALL SELECT topic_path FROM study_connection WHERE visitor_id = ?
            ) recorded
            """.trimIndent(),
            String::class.java, visitorId, visitorId, visitorId, visitorId, visitorId).filterNotNull()
    }

    /**
     * 답의 본문은 최근 것부터 파일의 상한을 채울 만큼만 읽는다 — 더 최근의 답만으로 상한을 넘으면 그 답은 어차피 파일에서 빠진다.
     * 크기는 파일에 실릴 때 지워지는 제어 문자를 뺀 것으로 잰다(원래의 크기로 재면 실릴 답을 빠뜨린다)
     */
    override fun recordOf(visitorId: Long, topic: String): TopicRecord = reach { database ->
        TopicRecord(
            topic = topic,
            readAt = database.query("SELECT is_read, marked_at FROM reading_mark WHERE visitor_id = ? AND topic_path = ? ORDER BY mark_id DESC LIMIT 1",
                RowMapper { row, _ -> instantOf(row, "marked_at").takeIf { row.getBoolean("is_read") } }, visitorId, topic).firstOrNull(),
            attempts = database.query(
                """
                SELECT a.attempt_id, a.question_number, a.question_hash, a.submitted_at,
                    CASE WHEN COALESCE(sum(octet_length(regexp_replace(a.answer, '[\u0001-\u001f\u007f-\u009f]', '', 'g'))) OVER (
                        ORDER BY a.submitted_at DESC, a.attempt_id ROWS BETWEEN UNBOUNDED PRECEDING AND 1 PRECEDING), 0) <= ? THEN a.answer END AS answer,
                    g.grade, ${ProgressStore.ASSISTED} AS assisted,
                    r.attempt_id IS NOT NULL AS reviewed, r.variant IS NOT NULL AS has_variant, s.attempt_id IS NOT NULL AS studied,
                    s.kind IS NOT DISTINCT FROM 'GIVE_UP' OR r.give_up_id IS NOT NULL AS gave_up
                FROM quiz_attempt a LEFT JOIN quiz_grade g ON g.attempt_id = a.attempt_id ${ProgressStore.VISIBILITY_JOIN}
                WHERE a.visitor_id = ? AND a.topic_path = ? AND ${ProgressStore.VISIBLE}
                """.trimIndent(),
                RowMapper { row, _ -> attemptOf(row) }, StudyRecordFile.MAX_BYTES, visitorId, topic),
            predictions = database.query("SELECT section_id, prediction, submitted_at FROM study_prediction WHERE visitor_id = ? AND topic_path = ?",
                RowMapper { row, _ -> RecordedPrediction(row.getString("section_id"), row.getString("prediction"), instantOf(row, "submitted_at")!!) }, visitorId, topic),
            contrasts = database.query("SELECT section_id, verdict, explanation, submitted_at FROM study_contrast WHERE visitor_id = ? AND topic_path = ?",
                RowMapper { row, _ -> RecordedContrast(row.getString("section_id"), row.getString("verdict"), row.getString("explanation"), instantOf(row, "submitted_at")!!) },
                visitorId, topic),
            connections = database.query("SELECT slot, text, submitted_at FROM study_connection WHERE visitor_id = ? AND topic_path = ?",
                RowMapper { row, _ -> RecordedConnection(row.getInt("slot"), row.getString("text"), instantOf(row, "submitted_at")!!) }, visitorId, topic),
        )
    }

    private fun attemptOf(row: ResultSet) = RecordedAttempt(
        attemptId = row.getObject("attempt_id", UUID::class.java),
        questionNumber = row.getInt("question_number"),
        questionHash = row.getString("question_hash"),
        answer = row.getString("answer"),
        submittedAt = instantOf(row, "submitted_at")!!,
        source = if (row.getBoolean("reviewed")) AttemptSource.REVIEW else if (row.getBoolean("studied")) AttemptSource.STUDY else AttemptSource.QUIZ,
        grade = row.getString("grade")?.let(Grade::valueOf),
        gaveUp = row.getBoolean("gave_up"),
        variant = row.getBoolean("has_variant"),
        assisted = row.getBoolean("assisted"),
    )

    override fun holds(claim: GitRecordClaim, permitted: List<AccountStatus>, now: Instant): Boolean = reach { database ->
        database.queryForObject(
            """
            SELECT EXISTS (SELECT 1 FROM git_record g JOIN account a ON a.id = g.account_id
                WHERE g.account_id = ? AND g.claim_id = ? AND g.claimed_until > ? AND g.repository_id = ? AND a.status = ANY (string_to_array(?, ','))
                    AND (SELECT v.id FROM study_visitor v WHERE v.token_hash = ?) IS NOT DISTINCT FROM ?::bigint)
            """.trimIndent(),
            Boolean::class.java, claim.accountId, claim.claimId, timestamp(now), claim.repositoryId, words(permitted), ProgressStore.accountTokenHash(claim.accountId),
            claim.visitorId)!!
    }

    override fun succeed(claim: GitRecordClaim, saved: SavedRecord, now: Instant, nextSaveAt: Instant) {
        reach { database ->
            database.update(
                """
                UPDATE git_record SET state = 'linked', reason = NULL, failures = 0, last_success_at = ?, next_save_at = ?, claim_id = NULL, claimed_until = NULL,
                    last_commit_sha = COALESCE(?, last_commit_sha), repository_name = COALESCE(?, repository_name), is_private = COALESCE(?, is_private)
                WHERE account_id = ? AND claim_id = ?
                """.trimIndent(),
                timestamp(now), timestamp(nextSaveAt), saved.commitSha, saved.repository?.name, saved.repository?.private, claim.accountId, claim.claimId)
        }
    }

    /**
     * 이미 멈춘 연결의 까닭은 새로 멈추는 낱말로만 바뀐다 — 화면이 멈춘 까닭(공개로 바뀜 등)을 잃지 않게.
     * 모르는 거절(`rejected`)은 연달아 [GitRecordSaver.FAILURES_BEFORE_WAIT] 번이면 멈춘다
     * 단순화: 바로 앞의 까닭과 연달아 실패한 수만 본다(그보다 앞의 까닭은 남지 않는다), 다른 까닭 뒤에 두 번 만에 멈추는 것이 문제가 되면 까닭마다 센다
     */
    override fun fail(claim: GitRecordClaim, failure: SaveFailure, soon: Instant, later: Instant) {
        reach { database ->
            database.update(
                """
                UPDATE git_record SET failures = failures + 1, reason = CASE WHEN state = 'stopped' AND NOT ? THEN reason ELSE ? END, claim_id = NULL, claimed_until = NULL,
                    next_save_at = CASE WHEN failures + 1 >= ? THEN ?::timestamptz ELSE ?::timestamptz END,
                    state = CASE WHEN ? OR (? AND reason = ? AND failures + 1 >= ?) THEN 'stopped' ELSE state END
                WHERE account_id = ? AND claim_id = ?
                """.trimIndent(),
                failure.stops, failure.word, GitRecordSaver.FAILURES_BEFORE_WAIT, timestamp(later), timestamp(soon),
                failure.stops, failure == SaveFailure.REJECTED, SaveFailure.REJECTED.word, GitRecordSaver.FAILURES_BEFORE_WAIT, claim.accountId, claim.claimId)
        }
    }

    override fun release(claim: GitRecordClaim) {
        reach { database -> database.update("UPDATE git_record SET claim_id = NULL, claimed_until = NULL WHERE account_id = ? AND claim_id = ?", claim.accountId, claim.claimId) }
    }

    private companion object {
        /** 지금 허용되는 계정의 줄 — 이 문장이 끝날 때까지 상태가 바뀌거나 지워지지 않게 붙든다 */
        const val PERMITTED_ACCOUNT = "WITH permitted_account AS (SELECT id, github_id FROM account WHERE id = ? AND status = ANY (string_to_array(?, ',')) FOR SHARE)"

        /** 자동 저장의 때가 된 연결 `g` — 지금의 시각을 두 번 받는다 */
        const val DUE = "g.state = 'linked' AND g.next_save_at <= ? AND (g.claim_id IS NULL OR g.claimed_until <= ?)"

        /** 차지한 줄에서 저장이 쥘 것 — 기록 주인의 토큰 해시를 하나 받는다 */
        const val CLAIMED = "g.account_id, g.installation_id, g.repository_id, g.is_private, permitted_account.github_id, (SELECT v.id FROM study_visitor v WHERE v.token_hash = ?) AS visitor_id"

        fun words(statuses: List<AccountStatus>): String = statuses.joinToString(",") { it.word }

        fun timestamp(instant: Instant): OffsetDateTime = instant.atOffset(ZoneOffset.UTC)

        fun instantOf(row: ResultSet, column: String): Instant? = row.getObject(column, OffsetDateTime::class.java)?.toInstant()
    }
}
