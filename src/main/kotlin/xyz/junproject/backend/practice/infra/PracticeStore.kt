package xyz.junproject.backend.practice.infra

import org.springframework.jdbc.core.JdbcTemplate
import xyz.junproject.backend.practice.usecase.PracticeRecords
import xyz.junproject.backend.practice.usecase.PracticeSubmission
import xyz.junproject.backend.practice.usecase.PracticeSubmissionSummary
import java.time.Instant
import java.util.UUID

/**
 * 풀이의 기록 — 표 `practice_submission` · `practice_baseline`(진행 기록 DB · 표는 `ProgressStore.SCHEMA` 에 덧붙인다). 뼈대(계약 = TESTING-practice.md).
 */
class PracticeStore(private val jdbc: JdbcTemplate) : PracticeRecords {
    companion object {
        /** 문제마다 남기는 제출의 수(명세 §19 보존) */
        const val KEEP_PER_PROBLEM = 50
    }

    override fun findBaseline(problemPath: String, contentSha: String, epoch: String): List<String>? = TODO("P3")
    override fun saveBaseline(problemPath: String, contentSha: String, epoch: String, expectedTests: List<String>, createdAt: Instant): Unit = TODO("P3")
    override fun recordSubmission(submission: PracticeSubmission): Unit = TODO("P3")
    override fun submissionsOf(problemPath: String): List<PracticeSubmissionSummary> = TODO("P3")
    override fun findSubmission(submissionId: UUID): PracticeSubmission? = TODO("P3")
    override fun hasSubmission(problemPath: String): Boolean = TODO("P3")
}
