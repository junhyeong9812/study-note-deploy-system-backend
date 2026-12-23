package xyz.junproject.backend.study.domain

import tools.jackson.databind.json.JsonMapper
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.progress.domain.ReviewSchedule
import xyz.junproject.backend.progress.usecase.AttemptSummary
import xyz.junproject.backend.progress.usecase.StudyTopicRecords
import xyz.junproject.backend.quiz.domain.QuizQuestion
import xyz.junproject.backend.quiz.usecase.QuizService
import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat

/**
 * 주제를 끝낼 때의 보고(T6a)의 내용 — 기록에서 수 · 시각 · 식별자만 센다(학습자의 글도, 글 저장소의 글(절 제목 · 질문 · 정답)도 싣지 않는다).
 * 설계 study-note `docs/cross-cutting/plans/2026-12-06/learning-path/t6a-report-design.md` 3.4 · 5.2 · 5.3
 */
object TopicReports {
    /** metrics 의 꼴의 판 */
    const val METRICS_SCHEMA = 1
    private val json: JsonMapper = JsonMapper.builder().build()

    /** ②의 판 — 질문을 번호 차례로 `"<번호> <해시>\n"` 를 이은 UTF-8 의 sha256(소문자 16진 64자). 끝냄을 정하는 재료(번호 · 해시 · 수)와 같다 */
    fun questionVersion(questions: List<QuizQuestion>): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
            .digest(questions.sortedBy { it.number }.joinToString("") { "${it.number} ${it.hash}\n" }.toByteArray(Charsets.UTF_8)))

    /** 기록 시각들의 서로 다른 한국 날짜 수 */
    private fun activeDays(times: List<Instant>): Int = times.map(ReviewSchedule::dateOf).toSet().size

    /**
     * ① `study_done` — [sectionIds] = 그 판의 네 단계 절(차례대로) · [questions] = 절의 퀴즈 다음 통합의 퀴즈(절 id — 통합이면 null — 와 상태) ·
     * [records] = 넣은 뒤의 그 주제 학습 기록 · [completedAt] = 끝낸 쓰기의 시각. 그 판의 절 · 질문에 든 기록만 센다
     */
    fun studyDoneMetrics(sectionIds: List<String>, questions: List<Pair<String?, QuestionStatus>>, records: StudyTopicRecords, completedAt: Instant): String {
        val numbers = questions.map { it.second.number }.toSet()
        val questionRows = questions.map { (sectionId, status) ->
            val attempts = records.attempts.filter { it.questionNumber == status.number }
            linkedMapOf(
                "question" to QuestionName.nameOf(status.number),
                "section_id" to sectionId,
                // 포기의 시도는 틀림으로 채점되어 있다
                "first_grade" to attempts.firstOrNull { it.ordinal == 1 }?.grade?.name,
                "final_grade" to status.grade?.name,
                "attempts" to attempts.size,
                "hints" to records.hints.count { it.questionNumber == status.number },
                "gave_up" to status.gaveUp,
            )
        }
        val times = records.predictions.filter { it.sectionId in sectionIds }.map { it.submittedAt } +
            records.contrasts.filter { it.sectionId in sectionIds }.map { it.submittedAt } +
            records.hints.filter { it.questionNumber in numbers }.map { it.openedAt } +
            records.attempts.filter { it.questionNumber in numbers }.map { it.submittedAt } +
            records.connections.map { it.submittedAt }
        return json.writeValueAsString(linkedMapOf(
            "schema" to METRICS_SCHEMA,
            "questions_total" to questionRows.size,
            "questions_correct" to questionRows.count { it["final_grade"] == "CORRECT" },
            "first_try_correct" to questionRows.count { it["first_grade"] == "CORRECT" },
            "sections" to sectionIds.map { sectionId ->
                linkedMapOf("section_id" to sectionId, "verdict" to records.contrasts.firstOrNull { it.sectionId == sectionId }?.verdict?.name)
            },
            "questions" to questionRows,
            "connections" to records.connections.size,
            "started_at" to times.minOrNull()?.toString(),
            "completed_at" to completedAt.toString(),
            "active_days" to activeDays(times),
        ))
    }

    /**
     * ② `path_completed` — [questions] = 그 판의 질문 · [attempts] = 그 주제의 보이는 시도(낸 시각 차례 — [completedAt] 을 정한 그 한 벌) ·
     * [completedAt] = 학습 경로의 끝낸 시각. 지금 질문의 시도([QuizService.isCurrentAttempt]) 가운데 낸 시각이 [completedAt] 이하인 것만 센다(끝낸 뒤의 시도가 빠진다)
     */
    fun pathCompletedMetrics(questions: List<QuizQuestion>, attempts: List<AttemptSummary>, completedAt: Instant): String {
        val counted = attempts.filter { !it.submittedAt.isAfter(completedAt) }
        val byQuestion = questions.map { question -> question to counted.filter { QuizService.isCurrentAttempt(question, it.questionNumber, it.questionHash) } }
        val questionRows = byQuestion.map { (question, mine) ->
            val graded = mine.filter { it.grade != null }
            linkedMapOf(
                "question" to QuestionName.nameOf(question.number),
                "attempts" to mine.size,
                "graded" to graded.size,
                "first_grade" to graded.firstOrNull()?.grade?.name,
                "wrong" to graded.count { it.grade == Grade.WRONG },
                "partial" to graded.count { it.grade == Grade.PARTIAL },
            )
        }
        val times = byQuestion.flatMap { (_, mine) -> mine.map { it.submittedAt } }
        return json.writeValueAsString(linkedMapOf(
            "schema" to METRICS_SCHEMA,
            "questions_total" to questions.size,
            "first_try_correct" to questionRows.count { it["first_grade"] == "CORRECT" },
            "questions" to questionRows,
            "started_at" to times.minOrNull()?.toString(),
            "completed_at" to completedAt.toString(),
            "active_days" to activeDays(times),
        ))
    }
}
