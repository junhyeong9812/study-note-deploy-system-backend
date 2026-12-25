package xyz.junproject.backend.practice.infra

import org.springframework.dao.EmptyResultDataAccessException
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import xyz.junproject.backend.practice.usecase.PracticeRecords
import xyz.junproject.backend.practice.usecase.PracticeReview
import xyz.junproject.backend.practice.usecase.PracticeSubmission
import xyz.junproject.backend.practice.usecase.PracticeSubmissionSummary
import xyz.junproject.backend.practice.usecase.ReviewIssue
import xyz.junproject.backend.practice.usecase.ReviewLocation
import xyz.junproject.backend.practice.usecase.ReviewPraise
import xyz.junproject.backend.practice.usecase.RunStatus
import xyz.junproject.backend.practice.usecase.StoredReview
import xyz.junproject.backend.practice.usecase.SubmittedFile
import xyz.junproject.backend.practice.usecase.TestOutcome
import xyz.junproject.backend.progress.infra.ProgressStore
import java.sql.ResultSet
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * 풀이의 기록 — 표 `practice_submission` · `practice_baseline` · `practice_review`(진행 기록 DB · 표는 `ProgressStore.SCHEMA` 에 있다).
 * 처음 닿을 때 [ProgressStore] 의 표 만들기를 거친다(앱이 뜰 때 DB 가 없어 표가 아직 없을 수 있다 — 성공하기 전까지 호출마다 다시).
 * 실패는 DataAccessException 그대로(부르는 쪽이 503 · `recorded:false` 로 바꾼다). 순수 JDBC.
 */
class PracticeStore(private val jdbc: JdbcTemplate) : PracticeRecords {
    companion object {
        /** 문제마다 남기는 제출의 수(명세 §19 보존) */
        const val KEEP_PER_PROBLEM = 50

        private val json: JsonMapper = JsonMapper.builder().build()

        private fun timestamp(instant: Instant): OffsetDateTime = instant.atOffset(ZoneOffset.UTC)

        private fun strings(node: JsonNode): List<String> = node.values().map { it.stringValue() }

        private val submissionRow = RowMapper { row, _ ->
            PracticeSubmission(
                submissionId = row.getObject("submission_id", UUID::class.java),
                problemPath = row.getString("problem_path"),
                contentSha = row.getString("content_sha"),
                status = statusOf(row),
                reason = row.getString("reason"),
                tests = json.readTree(row.getString("tests")).values().map { test ->
                    TestOutcome(test.get("name").stringValue(), test.get("outcome").stringValue(),
                        test.get("message")?.takeUnless { it.isNull }?.stringValue(), test.get("duration_seconds").doubleValue())
                },
                output = row.getString("output"),
                outputTruncated = row.getBoolean("output_truncated"),
                overwrittenPaths = strings(json.readTree(row.getString("overwritten_paths"))),
                rejectedPaths = strings(json.readTree(row.getString("rejected_paths"))),
                files = json.readTree(row.getString("files")).values().map { file -> SubmittedFile(file.get("path").stringValue(), file.get("content").stringValue()) },
                durationMs = row.getLong("duration_ms"),
                runtime = row.getString("runtime"),
                submittedAt = row.getObject("submitted_at", OffsetDateTime::class.java).toInstant(),
            )
        }

        private val reviewRow = RowMapper { row, _ ->
            StoredReview(reviewOf(json.readTree(row.getString("review"))), row.getObject("created_at", OffsetDateTime::class.java).toInstant())
        }

        /** [PracticeReview.fields] 로 적은 것을 되돌린다 */
        private fun reviewOf(node: JsonNode) = PracticeReview(
            summary = textOrNull(node, "summary"),
            good = node.get("good").values().map { ReviewPraise(it.get("text").stringValue(), locationOf(it)) },
            issues = node.get("issues").values().map {
                ReviewIssue(it.get("look").stringValue(), it.get("why").stringValue(), it.get("direction").stringValue(), locationOf(it))
            },
            next = textOrNull(node, "next"),
            dropped = node.get("dropped").intValue(),
        )

        private fun locationOf(item: JsonNode): ReviewLocation? =
            textOrNull(item, "file")?.let { ReviewLocation(it, item.get("line").intValue(), item.get("quote").stringValue()) }

        private fun textOrNull(node: JsonNode, field: String): String? = node.get(field).takeUnless { it.isNull }?.stringValue()

        private fun statusOf(row: ResultSet): RunStatus =
            RunStatus.ofWire(row.getString("status")) ?: error("기록의 모르는 상태: ${row.getString("status")}")

        /** 그 문제의 최근 [KEEP_PER_PROBLEM] 개 밖을 지운다 — 새 제출을 넣은 같은 트랜잭션에서 */
        private val DELETE_BEYOND_KEPT = """
            DELETE FROM practice_submission WHERE problem_path = ? AND submission_id NOT IN (
                SELECT submission_id FROM practice_submission WHERE problem_path = ? ORDER BY submitted_at DESC, submission_id DESC LIMIT ?
            )""".trimIndent()
    }

    private val schema = ProgressStore(jdbc)
    @Volatile private var schemaReady = false

    private fun <T> reach(work: (JdbcTemplate) -> T): T {
        if (!schemaReady) {
            schema.createSchema()
            schemaReady = true
        }
        return work(jdbc)
    }

    override fun findBaseline(problemPath: String, contentSha: String, epoch: String): List<String>? = reach { database ->
        database.query("SELECT expected_tests FROM practice_baseline WHERE problem_path = ? AND content_sha = ? AND baseline_epoch = ?",
            RowMapper { row, _ -> strings(json.readTree(row.getString("expected_tests"))) }, problemPath, contentSha, epoch).singleOrNull()
    }

    /** 같은 열쇠는 처음 것을 둔다(같은 판 · 같은 러너의 판이면 같은 목록) */
    override fun saveBaseline(problemPath: String, contentSha: String, epoch: String, expectedTests: List<String>, createdAt: Instant) {
        reach { database ->
            database.update(
                """
                INSERT INTO practice_baseline (problem_path, content_sha, baseline_epoch, expected_tests, created_at) VALUES (?, ?, ?, ?::jsonb, ?)
                ON CONFLICT (problem_path, content_sha, baseline_epoch) DO NOTHING
                """.trimIndent(),
                problemPath, contentSha, epoch, json.writeValueAsString(expectedTests), timestamp(createdAt))
        }
    }

    /** 넣기와 "그 문제의 최근 50개 밖" 지우기를 한 트랜잭션으로 — 어느 쪽이 실패해도 둘 다 되돌린다 */
    override fun recordSubmission(submission: PracticeSubmission) {
        reach { database ->
            database.execute(ConnectionCallback { connection ->
                val autoCommit = connection.autoCommit
                connection.autoCommit = false
                try {
                    connection.prepareStatement(
                        """
                        INSERT INTO practice_submission (submission_id, problem_path, content_sha, status, reason, tests, output, output_truncated,
                            overwritten_paths, rejected_paths, files, duration_ms, runtime, submitted_at)
                        VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?::jsonb, ?::jsonb, ?::jsonb, ?, ?, ?)
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setObject(1, submission.submissionId)
                        statement.setString(2, submission.problemPath)
                        statement.setString(3, submission.contentSha)
                        statement.setString(4, submission.status.wire)
                        statement.setString(5, submission.reason)
                        statement.setString(6, json.writeValueAsString(submission.tests.map { test ->
                            linkedMapOf("name" to test.name, "outcome" to test.outcome, "message" to test.message, "duration_seconds" to test.durationSeconds)
                        }))
                        statement.setString(7, submission.output)
                        statement.setBoolean(8, submission.outputTruncated)
                        statement.setString(9, json.writeValueAsString(submission.overwrittenPaths))
                        statement.setString(10, json.writeValueAsString(submission.rejectedPaths))
                        statement.setString(11, json.writeValueAsString(submission.files.map { file -> linkedMapOf("path" to file.path, "content" to file.content) }))
                        statement.setLong(12, submission.durationMs)
                        statement.setString(13, submission.runtime)
                        statement.setObject(14, timestamp(submission.submittedAt))
                        statement.executeUpdate()
                    }
                    connection.prepareStatement(DELETE_BEYOND_KEPT).use { statement ->
                        statement.setString(1, submission.problemPath)
                        statement.setString(2, submission.problemPath)
                        statement.setInt(3, KEEP_PER_PROBLEM)
                        statement.executeUpdate()
                    }
                    connection.commit()
                } catch (failure: Throwable) {
                    runCatching { connection.rollback() }
                    throw failure
                } finally {
                    connection.autoCommit = autoCommit
                }
            })
        }
    }

    /** 최근 것부터 — 파일 · 메시지를 읽지 않고 통과 수 · 전체 수만 DB 에서 센다 */
    override fun submissionsOf(problemPath: String): List<PracticeSubmissionSummary> = reach { database ->
        database.query(
            """
            SELECT submission_id, submitted_at, status, duration_ms, jsonb_array_length(tests) AS total_count,
                (SELECT count(*) FROM jsonb_array_elements(tests) AS test WHERE test ->> 'outcome' = 'passed') AS passed_count
            FROM practice_submission WHERE problem_path = ? ORDER BY submitted_at DESC, submission_id DESC
            """.trimIndent(),
            RowMapper { row, _ ->
                PracticeSubmissionSummary(row.getObject("submission_id", UUID::class.java), row.getObject("submitted_at", OffsetDateTime::class.java).toInstant(),
                    statusOf(row), row.getInt("passed_count"), row.getInt("total_count"), row.getLong("duration_ms"))
            },
            problemPath)
    }

    override fun findSubmission(submissionId: UUID): PracticeSubmission? = reach { database ->
        database.query("SELECT * FROM practice_submission WHERE submission_id = ?", submissionRow, submissionId).singleOrNull()
    }

    override fun hasSubmission(problemPath: String): Boolean = reach { database ->
        database.queryForObject("SELECT EXISTS (SELECT 1 FROM practice_submission WHERE problem_path = ?)", Boolean::class.java, problemPath)!!
    }

    override fun findReview(submissionId: UUID): StoredReview? = reach { database -> storedReview(database, submissionId) }

    /** 넣지 못한 것이 먼저 저장된 것 때문이면 그것을 돌려준다. 그 사이 제출이 지워져 다시 읽을 것이 없으면 저장하지 못한 것이다 */
    override fun saveReview(submissionId: UUID, review: StoredReview): StoredReview = reach { database ->
        database.update("INSERT INTO practice_review (submission_id, review, created_at) VALUES (?, ?::jsonb, ?) ON CONFLICT (submission_id) DO NOTHING",
            submissionId, json.writeValueAsString(review.review.fields()), timestamp(review.createdAt))
        storedReview(database, submissionId) ?: throw EmptyResultDataAccessException(1)
    }

    private fun storedReview(database: JdbcTemplate, submissionId: UUID): StoredReview? =
        database.query("SELECT review, created_at FROM practice_review WHERE submission_id = ?", reviewRow, submissionId).singleOrNull()
}
