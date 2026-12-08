package xyz.junproject.backend.progress.usecase

import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.progress.domain.ReviewedAttempt
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

data class Visitor(val id: Long, val lastVisitOn: LocalDate)

/** 브라우저가 낸 답 — attemptId 는 브라우저가 시도마다 만든 고유 번호(같은 번호의 제출은 한 줄) */
data class AnswerSubmission(
    val attemptId: UUID,
    val topicPath: String,
    val questionNumber: Int,
    val answer: String,
    val contentSha: String,
    val questionHash: String,
)

/** 저장된 시도 + 그 채점(없으면 null) */
data class StoredAttempt(
    val attemptId: UUID,
    val topicPath: String,
    val questionNumber: Int,
    val answer: String,
    val contentSha: String,
    val questionHash: String,
    val submittedAt: Instant,
    val grade: Grade?,
    val gradedAt: Instant?,
)

/**
 * 상태 계산용 시도 한 줄 — 쓴 답의 본문은 싣지 않는다(명세 16). 본문은 질문 하나 단위로만 읽는다(03b).
 */
data class AttemptSummary(
    val attemptId: UUID,
    val topicPath: String,
    val questionNumber: Int,
    val contentSha: String,
    val questionHash: String,
    val submittedAt: Instant,
    val grade: Grade?,
    val gradedAt: Instant?,
) {
    /** 복습 단계 계산([xyz.junproject.backend.progress.domain.ReviewSchedule.progressOf])에 넘기는 꼴 */
    fun reviewed(): ReviewedAttempt = ReviewedAttempt(submittedAt, grade)
}

/**
 * 질문 하나(주제 · 번호 · 질문 해시)로 접은 시도 — 본문 없이. 학습 경로의 상태 계산이 쓴다(줄 수가 시도의 수가 아니라 푼 질문의 수에 묶인다).
 * [lastGrade] = 채점된 시도 가운데 가장 나중에 낸 것(낸 시각, 같으면 시도 번호의 차례 — 복습 계산과 같은 차례)의 등급, 채점된 시도가 없으면 null.
 * [lastSubmittedAt] = 그 묶음에서 가장 늦게 낸 시각
 */
data class QuestionAttempts(
    val topicPath: String,
    val questionNumber: Int,
    val questionHash: String,
    val attempts: Int,
    val lastGrade: Grade?,
    val lastSubmittedAt: Instant,
)

/**
 * [question] 과 그 마지막 채점([QuestionAttempts.lastGrade])을 고른 시도의 낸 시각 — 채점된 시도 가운데 가장 늦게 낸 시각이라
 * 뒤의 채점 전 시도는 옮기지 않는다([QuestionAttempts.lastSubmittedAt] 은 채점 전 시도까지 본다). 채점된 시도가 없으면 null. 히스토리의 끝낸 날이 쓴다
 */
data class GradedQuestionAttempts(val question: QuestionAttempts, val lastGradedSubmittedAt: Instant?)

/** 한국 날짜 하루 · 주제 하나에 낸 시도의 수 — [answered] = 낸 시도(채점 전 · 옛 판도), [correct] = 그 가운데 채점이 맞음인 것(낸 날에 센다) */
data class TopicDayAttempts(val day: LocalDate, val topicPath: String, val answered: Int, val correct: Int)

/** 지금 "읽음"인 주제 하나 — 그 주제의 가장 나중의 표시가 읽음이고 [markedAt] 은 그 표시의 시각 */
data class ReadingMark(val topicPath: String, val markedAt: Instant)

/** 읽음 표시를 넣은 결과 */
sealed interface ReadingMarkWrite {
    /** 새 줄을 넣음 — [markedAt] 은 넣은 표시의 시각 */
    data class Saved(val markedAt: Instant) : ReadingMarkWrite
    /** 가장 나중의 상태가 이미 그 상태 — 넣지 않음. [markedAt] 은 그 상태를 만든 표시의 시각(표시가 없는 "안 읽음"이면 null) */
    data class Unchanged(val markedAt: Instant?) : ReadingMarkWrite
    /** 그날의 표시가 상한에 닿음 — 넣지 않음 */
    data object DailyLimitReached : ReadingMarkWrite
}

/** 채점 의견을 쓴 모델 — 로컬 모델 · Claude(넘김). 표 · 응답에는 [word] */
enum class OpinionSource(val word: String) { LOCAL("local"), CLAUDE("claude") }

/**
 * 시도 하나의 채점 의견(⑩ S4 조각 3) — 모델이 쓴 참고 글이다(채점이 아니다 — 진행 · 끝냄은 [Grade] 의 채점만 본다).
 * [text] = 모델의 출력 전체(마지막의 채점 줄 포함), [suggestedGrade] = 마지막 줄이 정해진 꼴일 때만
 */
data class QuizOpinion(val attemptId: UUID, val text: String, val suggestedGrade: Grade?, val source: OpinionSource, val createdAt: Instant)

/** 대조의 갈래(단계 학습 S3a) — 표 · 응답에는 이름 그대로 */
enum class ContrastVerdict { SAME, SAME_DIRECTION, DIFFERENT }

/** 예측 한 줄(단계 학습 S3a) — [studySha] 는 그 요청이 읽은 글 저장소의 판(기록용) · [text] 는 학습자의 글(로그에 남기지 않는다) */
data class StudyPrediction(
    val predictionId: UUID,
    val topicPath: String,
    val sectionId: String,
    val studySha: String,
    val text: String,
    val submittedAt: Instant,
)

/** 대조 한 줄(단계 학습 S3a) — [explanation] 은 갈래가 [ContrastVerdict.DIFFERENT] 일 때만 있다 */
data class StudyContrast(
    val contrastId: UUID,
    val topicPath: String,
    val sectionId: String,
    val verdict: ContrastVerdict,
    val explanation: String?,
    val submittedAt: Instant,
)

/** 한 방문자 · 한 주제의 예측과 대조 — 절의 상태는 이것과 지금 판의 글로 계산한다 */
data class StudyTopicRecords(val predictions: List<StudyPrediction>, val contrasts: List<StudyContrast>) {
    companion object {
        val EMPTY = StudyTopicRecords(emptyList(), emptyList())
    }
}

/** 저장된 예측 · 대조의 갈래 — 새로 넣음 · 같은 번호의 재전송(처음 결과) · 이미 낸 절(다른 번호 — 처음 것이 그대로) */
enum class StudyWriteResult { SAVED, REPLAYED, ALREADY }

/**
 * 예측 · 대조를 넣은 결과 — 판정의 차례: 같은 번호 → 남의 번호 → 이미 낸 절 → 지금 상태가 아님 → 그날의 상한 → 넣기.
 * 같은 번호는 같은 방문자 · 같은 주제 · 같은 절일 때만 처음 결과(지금의 기록)이고, 다른 주제 · 절이면 남의 번호와 같게 [IdTaken](고침 2 의 2)
 */
sealed interface StudyWrite {
    /** [records] = 그 뒤의 그 주제 기록(같은 트랜잭션에서 읽은 것) */
    data class Stored(val records: StudyTopicRecords, val result: StudyWriteResult) : StudyWrite
    /** 그 번호를 다른 방문자가 이미 씀 — 아무것도 넣지 않는다 */
    data object IdTaken : StudyWrite
    /** 그 절이 지금 그 단계가 아님(예측은 PREDICT · 대조는 CONTRAST) — 넣지 않는다 */
    data object NotCurrent : StudyWrite
    data object DailyLimitReached : StudyWrite
}

/**
 * 방문자 · 시도 · 채점 · 읽음 표시의 저장소. DB 오류는 예외(스프링의 DataAccessException)로 던진다 — "없음"과 "확인 불가"를 가른다.
 * 시도와 채점 · 읽음 표시는 덧붙이기만 한다(어느 줄도 고치지 않는다 — 지워지는 것은 방문자의 삭제에 딸려서뿐).
 */
interface ProgressRecords {
    /** 표 만들기 — 여러 번 · 두 자리가 동시에 돌아도 안전하다 */
    fun createSchema()
    fun findVisitor(tokenHash: String): Visitor?
    /**
     * 방문자 줄만 만든다 — 서비스는 부르지 않는다(첫 답은 [recordFirstAttempt] 가 방문자와 시도를 한 묶음으로 넣는다).
     * 방문자 줄만 따로 만들면 "첫 답에서만 발급 · 첫 답은 한 묶음"을 벗어난다. 테스트의 준비 단계가 쓴다.
     */
    fun createVisitor(tokenHash: String, today: LocalDate, now: Instant): Visitor
    fun touchVisit(visitorId: Long, today: LocalDate)
    /** 같은 attemptId 가 이미 이 방문자의 것이면 그 줄을 그대로 돌려준다. 다른 방문자의 것이면 null */
    fun recordAttempt(visitorId: Long, submission: AnswerSubmission, submittedAt: Instant): StoredAttempt?
    /** 이 방문자의 그 시도(채점 포함) — 없거나 남의 것이면 null. 하루 상한에 닿은 뒤의 재전송을 알아보는 데 쓴다 */
    fun findAttempt(visitorId: Long, attemptId: UUID): StoredAttempt?
    /** 이 방문자의 시도가 아니면 null. 이미 채점했으면 첫 채점을 그대로 둔 채 돌려준다 */
    fun recordGrade(visitorId: Long, attemptId: UUID, grade: Grade, gradedAt: Instant): StoredAttempt?
    /** 낸 시각 오름차순 — 답 본문 없이(본문 칸을 읽지 않는다, 명세 16) */
    fun attemptsOf(visitorId: Long): List<AttemptSummary>
    /**
     * 이 방문자의 그 주제 시도만(명세 18.2 — 주제 조건의 질의와 색인, 방문자의 모든 시도를 화면마다 읽지 않는다).
     * 낸 시각 오름차순 — 답 본문 없이(명세 16). 질문 목록의 상태 계산이 쓴다.
     */
    fun attemptsOfTopic(visitorId: Long, topicPath: String): List<AttemptSummary>
    /** 이 방문자의 그 질문 하나의 시도 — 답 본문 포함(쓴 답의 본문은 질문 하나 단위로만 읽는다, 명세 16). 낸 시각 오름차순 */
    fun attemptsOfQuestion(visitorId: Long, topicPath: String, questionNumber: Int): List<StoredAttempt>
    /** 이 방문자의 고른 시도들 — 답 본문 포함 · 한 번의 조회(진행을 아는 채팅의 "내 답" — 고른 것만 읽는다). 남의 시도 번호는 빠진다 */
    fun answersOf(visitorId: Long, attemptIds: Collection<UUID>): List<StoredAttempt>
    /**
     * 이 방문자의 가장 최근 시도 [limit] 줄까지(명세 18.2 — 복습 목록의 읽는 줄 수 상한, 넘으면 최근 것부터).
     * 돌려주는 차례는 낸 시각 오름차순 — 답 본문 없이.
     */
    fun recentAttemptsOf(visitorId: Long, limit: Int): List<AttemptSummary>
    /**
     * 이 방문자의 시도를 (주제, 질문 번호, 질문 해시)마다 한 줄로 접어 [limit] 줄까지([QuestionAttempts]) — 주제 · 번호 · 해시의 차례.
     * 답 본문 칸을 읽지 않는다(명세 16)
     */
    fun questionAttemptsOf(visitorId: Long, limit: Int): List<QuestionAttempts>
    /** [questionAttemptsOf] 와 같은 줄 · 같은 차례에 마지막 채점된 시도의 낸 시각을 더한 것([GradedQuestionAttempts]) */
    fun gradedQuestionAttemptsOf(visitorId: Long, limit: Int): List<GradedQuestionAttempts>
    /**
     * [from, until) 사이에 낸 이 방문자의 시도를 (한국 날짜, 주제)마다 한 줄로 접어 센다([TopicDayAttempts]) — 날짜의 최근 차례, 같은 날은 주제의 차례.
     * 답 본문 칸을 읽지 않는다(명세 16)
     */
    fun topicDayAttemptsOf(visitorId: Long, from: Instant, until: Instant): List<TopicDayAttempts>
    /** [from, until) 사이에 낸 시도의 수 */
    fun countAttemptsBetween(visitorId: Long, from: Instant, until: Instant): Int
    fun countAttempts(visitorId: Long): Int
    /** 방문자 줄과 그 시도 · 채점을 지운다 — 지운 시도의 수 */
    fun deleteVisitor(visitorId: Long): Int
    /**
     * 첫 답(쿠키 없음 · 모르는 토큰) — 방문자 줄과 시도를 한 트랜잭션으로 넣는다(명세 15). 시도 번호가 이미 다른 방문자의 것이면
     * 아무것도 남기지 않고 null. DB 오류면 아무것도 남기지 않고 DataAccessException.
     */
    fun recordFirstAttempt(tokenHash: String, today: LocalDate, submission: AnswerSubmission, submittedAt: Instant): StoredAttempt?
    /** 마지막 방문이 cutoff 보다 앞선(cutoff 당일은 남는다) 방문자를 [limit] 명까지 그 기록과 함께 지운다 — 지운 방문자의 수(명세 15: 묶음) */
    fun deleteVisitorsLastVisitedBefore(cutoff: LocalDate, limit: Int): Int
    /** 마지막 방문이 cutoff 보다 앞선 방문자의 수 — 보관 삭제가 총량 상한에서 멈췄을 때 남은 수 */
    fun countVisitorsLastVisitedBefore(cutoff: LocalDate): Int
    /**
     * 읽음 표시를 덧붙인다 — 한 트랜잭션 안에서 방문자 줄을 잠그고(같은 방문자의 쓰기가 한 줄로 선다) 그 주제의 가장 나중의 상태(표시 번호의 차례)가
     * 이미 [read] 면 넣지 않고([ReadingMarkWrite.Unchanged] — 표시가 없으면 "안 읽음"), [dayStart, dayEnd) 의 표시가 [dailyLimit] 에 닿았으면
     * 넣지 않고([ReadingMarkWrite.DailyLimitReached]), 아니면 넣는다. 방문자 줄이 없으면(그 사이 지워짐) DataAccessException
     */
    fun recordReadingMark(visitorId: Long, topicPath: String, read: Boolean, markedAt: Instant, dayStart: Instant, dayEnd: Instant, dailyLimit: Int): ReadingMarkWrite
    /**
     * 첫 읽음(쿠키 없음 · 모르는 토큰) — 방문자 줄과 "읽음" 표시 하나를 한 트랜잭션으로 넣고 저장된 표시의 시각을 돌려준다.
     * DB 오류면 아무것도 남기지 않고 DataAccessException
     */
    fun recordFirstReadingMark(tokenHash: String, today: LocalDate, topicPath: String, markedAt: Instant): Instant
    /** 이 방문자의 지금 "읽음"인 주제들(주제마다 가장 나중의 표시가 읽음인 것 — 그 표시의 시각과) — 주제 경로의 차례 */
    fun readingMarksOf(visitorId: Long): List<ReadingMark>
    /**
     * 채점 의견을 한 번 넣는다 — 그 시도에 이미 의견이 있으면 넣지 않고(처음 것이 남는다 · 고치지 않는다) 거짓.
     * 시도가 없으면(그 사이 지워짐) DataAccessException. 시도의 소유는 부르는 쪽이 이미 본 것이다
     */
    fun recordOpinion(opinion: QuizOpinion): Boolean
    /** 시도 번호들의 의견 — 한 번의 조회. 의견이 없는 시도는 빠진다. 시도의 소유는 부르는 쪽이 이미 본 번호만 넘긴다 */
    fun opinionsOf(attemptIds: Collection<UUID>): List<QuizOpinion>
    /** 이 방문자의 그 주제 예측 · 대조(단계 학습 S3a) — 낸 시각의 차례 */
    fun studyRecordsOf(visitorId: Long, topicPath: String): StudyTopicRecords
    /**
     * 예측을 덧붙인다(단계 학습 S3a) — 한 트랜잭션 안에서 방문자 줄을 잠그고(같은 방문자의 예측 · 대조가 한 줄로 선다) [StudyWrite] 의 차례로 판정한다.
     * [isCurrent] 는 잠금 아래에서 읽은 그 주제의 기록으로 "그 절이 지금 PREDICT 인가"를 답한다. 그날 = [dayStart, dayEnd) 의 예측 수가 [dailyLimit] 에 닿으면 넣지 않는다.
     * 방문자 줄이 없으면(그 사이 지워짐) DataAccessException
     */
    fun recordPrediction(visitorId: Long, prediction: StudyPrediction, isCurrent: (StudyTopicRecords) -> Boolean,
                         dayStart: Instant, dayEnd: Instant, dailyLimit: Int): StudyWrite
    /**
     * 첫 예측(쿠키 없음 · 모르는 토큰) — 방문자 줄과 예측을 한 트랜잭션으로 넣고 그 주제의 기록을 돌려준다.
     * 예측 번호가 이미 다른 방문자의 것이면 아무것도 남기지 않고 null. DB 오류면 아무것도 남기지 않고 DataAccessException
     */
    fun recordFirstPrediction(tokenHash: String, today: LocalDate, prediction: StudyPrediction): StudyTopicRecords?
    /** 대조를 덧붙인다 — [recordPrediction] 과 같은 묶음 · 같은 차례([isCurrent] 는 "그 절이 지금 CONTRAST 인가" · 상한은 그날의 대조 수) */
    fun recordContrast(visitorId: Long, contrast: StudyContrast, isCurrent: (StudyTopicRecords) -> Boolean,
                       dayStart: Instant, dayEnd: Instant, dailyLimit: Int): StudyWrite
}
