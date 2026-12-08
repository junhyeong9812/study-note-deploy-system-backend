package xyz.junproject.backend.progress.usecase

import org.springframework.dao.DataAccessResourceFailureException
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.progress.domain.ReviewSchedule
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** 가짜 저장소의 읽음 표시 한 줄 — [markId] 는 넣은 차례(표의 mark_id) */
data class StoredReadingMark(val markId: Long, val visitorId: Long, val topicPath: String, val read: Boolean, val markedAt: Instant)

/**
 * 메모리 저장소 — [ProgressRecords] 의 계약(같은 번호는 한 줄 · 첫 채점이 남음 · 남의 것은 null · 읽음 표시는 덧붙이기만 · 방문자를 지우면 그 표시도 ·
 * 의견은 시도마다 처음 것이 남고 방문자를 지우면 함께 사라짐 · 예측 · 대조는 방문자 · 주제 · 절마다 하나이고 방문자를 지우면 함께 사라짐)을 그대로 흉내 낸다.
 * [failing] 에 든 함수 이름은 DB 오류(DataAccessException)로 실패한다. 부른 것은 [calls] 에 남는다.
 */
class FakeProgressRecords : ProgressRecords {
    val failing = mutableSetOf<String>()
    /**
     * 참이면 모든 함수가 DB 오류로 실패한다 — 함수 이름에 기대지 않고 "DB 를 쓸 수 없음"을 만든다(단계 학습 S3a 의 테스트).
     * 새로 더하는 함수도 [call] 을 먼저 부른다(그래야 이 값과 [failing] 이 듣는다)
     */
    @Volatile var failingAll = false
    val calls = mutableListOf<String>()
    val visitorsByHash = linkedMapOf<String, Visitor>()
    val attemptOwners = linkedMapOf<UUID, Long>()
    val attempts = linkedMapOf<UUID, StoredAttempt>()
    val touches = mutableListOf<Pair<Long, LocalDate>>()
    val purgeCutoffs = mutableListOf<LocalDate>()
    /** 읽음 표시 — 넣은 차례 */
    val readingMarks = mutableListOf<StoredReadingMark>()
    private var nextVisitorId = 1L
    private var nextMarkId = 1L

    private fun call(name: String) {
        calls += name
        if (failingAll || name in failing) throw DataAccessResourceFailureException("connection refused (fake)")
    }

    override fun createSchema() = call("createSchema")

    override fun findVisitor(tokenHash: String): Visitor? { call("findVisitor"); return visitorsByHash[tokenHash] }

    override fun createVisitor(tokenHash: String, today: LocalDate, now: Instant): Visitor {
        call("createVisitor")
        return Visitor(nextVisitorId++, today).also { visitorsByHash[tokenHash] = it }
    }

    override fun touchVisit(visitorId: Long, today: LocalDate) {
        call("touchVisit")
        touches += visitorId to today
        visitorsByHash.entries.first { it.value.id == visitorId }.let { it.setValue(it.value.copy(lastVisitOn = today)) }
    }

    override fun recordAttempt(visitorId: Long, submission: AnswerSubmission, submittedAt: Instant): StoredAttempt? {
        call("recordAttempt")
        attemptOwners[submission.attemptId]?.let { owner -> return if (owner == visitorId) attempts[submission.attemptId] else null }
        return put(visitorId, submission, submittedAt)
    }

    /** 테스트 준비 — 부른 것으로 세지 않고 바로 넣는다 */
    fun put(visitorId: Long, submission: AnswerSubmission, submittedAt: Instant): StoredAttempt {
        val stored = StoredAttempt(submission.attemptId, submission.topicPath, submission.questionNumber, submission.answer,
            submission.contentSha, submission.questionHash, submittedAt, null, null)
        attemptOwners[submission.attemptId] = visitorId
        attempts[submission.attemptId] = stored
        return stored
    }

    override fun findAttempt(visitorId: Long, attemptId: UUID): StoredAttempt? {
        call("findAttempt")
        return if (attemptOwners[attemptId] == visitorId) attempts[attemptId] else null
    }

    override fun recordGrade(visitorId: Long, attemptId: UUID, grade: Grade, gradedAt: Instant): StoredAttempt? {
        call("recordGrade")
        if (attemptOwners[attemptId] != visitorId) return null
        val stored = attempts.getValue(attemptId)
        if (stored.grade != null) return stored
        return stored.copy(grade = grade, gradedAt = gradedAt).also { attempts[attemptId] = it }
    }

    private fun ownedBy(visitorId: Long) = attempts.values.filter { attemptOwners[it.attemptId] == visitorId }

    override fun attemptsOf(visitorId: Long): List<AttemptSummary> {
        call("attemptsOf")
        return ownedBy(visitorId).sortedBy { it.submittedAt }.map(::summaryOf)
    }

    /** 주제 단위 읽기의 인자(방문자 · 주제) — 읽는 시도가 그 주제의 것만인지 본다(명세 18.2) */
    val topicReads = mutableListOf<Pair<Long, String>>()
    /** 질문 하나 단위 읽기의 인자(방문자 · 주제 · 번호) */
    val questionReads = mutableListOf<Triple<Long, String, Int>>()
    /** 최근 시도 읽기가 받은 한도 */
    val recentReadLimits = mutableListOf<Int>()

    override fun attemptsOfTopic(visitorId: Long, topicPath: String): List<AttemptSummary> {
        call("attemptsOfTopic")
        topicReads += visitorId to topicPath
        return ownedBy(visitorId).filter { it.topicPath == topicPath }.sortedBy { it.submittedAt }.map(::summaryOf)
    }

    override fun attemptsOfQuestion(visitorId: Long, topicPath: String, questionNumber: Int): List<StoredAttempt> {
        call("attemptsOfQuestion")
        questionReads += Triple(visitorId, topicPath, questionNumber)
        return ownedBy(visitorId).filter { it.topicPath == topicPath && it.questionNumber == questionNumber }.sortedBy { it.submittedAt }
    }

    /** 고른 시도 읽기가 받은 시도 번호들 — 진행 조각이 본문을 몇 개 읽는지 본다 */
    val answerReads = mutableListOf<List<UUID>>()

    override fun answersOf(visitorId: Long, attemptIds: Collection<UUID>): List<StoredAttempt> {
        call("answersOf")
        answerReads += attemptIds.toList()
        return ownedBy(visitorId).filter { it.attemptId in attemptIds }.sortedBy { it.submittedAt }
    }

    override fun recentAttemptsOf(visitorId: Long, limit: Int): List<AttemptSummary> {
        call("recentAttemptsOf")
        recentReadLimits += limit
        return ownedBy(visitorId).sortedBy { it.submittedAt }.takeLast(limit).map(::summaryOf)
    }

    override fun questionAttemptsOf(visitorId: Long, limit: Int): List<QuestionAttempts> {
        call("questionAttemptsOf")
        return foldQuestions(visitorId, limit).map { it.question }
    }

    override fun gradedQuestionAttemptsOf(visitorId: Long, limit: Int): List<GradedQuestionAttempts> {
        call("gradedQuestionAttemptsOf")
        return foldQuestions(visitorId, limit)
    }

    private fun foldQuestions(visitorId: Long, limit: Int): List<GradedQuestionAttempts> {
        // 같은 시각이면 시도 번호의 글자 차례(PostgreSQL 의 uuid 차례 — 바이트를 부호 없이 견준다)
        val order = compareBy<StoredAttempt>({ it.submittedAt }, { it.attemptId.toString() })
        return ownedBy(visitorId).groupBy { Triple(it.topicPath, it.questionNumber, it.questionHash) }.map { (key, group) ->
            val lastGraded = group.filter { it.grade != null }.maxWithOrNull(order)
            GradedQuestionAttempts(QuestionAttempts(key.first, key.second, key.third, group.size, lastGraded?.grade, group.maxOf { it.submittedAt }),
                lastGraded?.submittedAt)
        }.sortedWith(compareBy({ it.question.topicPath }, { it.question.questionNumber }, { it.question.questionHash })).take(limit)
    }

    /** 테스트 준비 — 그 시도에 채점을 바로 붙인다(부른 것으로 세지 않는다) */
    fun putGrade(attemptId: UUID, grade: Grade, gradedAt: Instant) {
        attempts[attemptId] = attempts.getValue(attemptId).copy(grade = grade, gradedAt = gradedAt)
    }

    override fun topicDayAttemptsOf(visitorId: Long, from: Instant, until: Instant): List<TopicDayAttempts> {
        call("topicDayAttemptsOf")
        return ownedBy(visitorId).filter { !it.submittedAt.isBefore(from) && it.submittedAt.isBefore(until) }
            .groupBy { ReviewSchedule.dateOf(it.submittedAt) to it.topicPath }
            .map { (key, group) -> TopicDayAttempts(key.first, key.second, group.size, group.count { it.grade == Grade.CORRECT }) }
            .sortedWith(compareByDescending<TopicDayAttempts> { it.day }.thenBy { it.topicPath })
    }

    override fun countAttemptsBetween(visitorId: Long, from: Instant, until: Instant): Int {
        call("countAttemptsBetween")
        return ownedBy(visitorId).count { !it.submittedAt.isBefore(from) && it.submittedAt.isBefore(until) }
    }

    override fun countAttempts(visitorId: Long): Int { call("countAttempts"); return ownedBy(visitorId).size }

    override fun deleteVisitor(visitorId: Long): Int {
        call("deleteVisitor")
        val owned = ownedBy(visitorId)
        owned.forEach { attempts.remove(it.attemptId); attemptOwners.remove(it.attemptId); opinions.remove(it.attemptId) }
        synchronized(readingMarks) { readingMarks.removeIf { it.visitorId == visitorId } }
        removeStudyRecordsOf(visitorId)
        visitorsByHash.entries.removeIf { it.value.id == visitorId }
        return owned.size
    }

    override fun recordFirstAttempt(tokenHash: String, today: LocalDate, submission: AnswerSubmission, submittedAt: Instant): StoredAttempt? {
        call("recordFirstAttempt")
        if (attemptOwners.containsKey(submission.attemptId)) return null      // 한 묶음 — 방문자도 남기지 않는다
        val visitor = Visitor(nextVisitorId++, today).also { visitorsByHash[tokenHash] = it }
        return put(visitor.id, submission, submittedAt)
    }

    /** 몇 번째 묶음(1부터)에서 DB 오류로 실패할지 — null 이면 실패하지 않는다 */
    var purgeFailAtBatch: Int? = null

    /** 보관 삭제의 묶음마다 받은 한도 */
    val purgeLimits = mutableListOf<Int>()

    override fun deleteVisitorsLastVisitedBefore(cutoff: LocalDate, limit: Int): Int {
        call("deleteVisitorsLastVisitedBefore")
        purgeCutoffs += cutoff
        purgeLimits += limit
        if (purgeFailAtBatch == purgeLimits.size) throw DataAccessResourceFailureException("connection lost mid purge (fake)")
        val expired = visitorsByHash.values.filter { it.lastVisitOn.isBefore(cutoff) }.take(limit)
        expired.forEach { visitor ->
            ownedBy(visitor.id).forEach { attempts.remove(it.attemptId); attemptOwners.remove(it.attemptId); opinions.remove(it.attemptId) }
            synchronized(readingMarks) { readingMarks.removeIf { it.visitorId == visitor.id } }
            removeStudyRecordsOf(visitor.id)
            visitorsByHash.entries.removeIf { it.value.id == visitor.id }
        }
        return expired.size
    }

    override fun countVisitorsLastVisitedBefore(cutoff: LocalDate): Int {
        call("countVisitorsLastVisitedBefore")
        return visitorsByHash.values.count { it.lastVisitOn.isBefore(cutoff) }
    }

    /** 잠금(DB 의 방문자 줄 잠금 대신 이 목록 하나) 아래에서 가장 나중의 상태 → 그날의 건수 → 넣기 */
    override fun recordReadingMark(
        visitorId: Long, topicPath: String, read: Boolean, markedAt: Instant, dayStart: Instant, dayEnd: Instant, dailyLimit: Int,
    ): ReadingMarkWrite {
        call("recordReadingMark")
        synchronized(readingMarks) {
            if (visitorsByHash.values.none { it.id == visitorId }) throw DataAccessResourceFailureException("visitor gone (fake)")
            val latest = readingMarks.filter { it.visitorId == visitorId && it.topicPath == topicPath }.maxByOrNull { it.markId }
            if ((latest?.read ?: false) == read) return ReadingMarkWrite.Unchanged(latest?.markedAt)
            if (readingMarks.count { it.visitorId == visitorId && !it.markedAt.isBefore(dayStart) && it.markedAt.isBefore(dayEnd) } >= dailyLimit) {
                return ReadingMarkWrite.DailyLimitReached
            }
            readingMarks += StoredReadingMark(nextMarkId++, visitorId, topicPath, read, markedAt)
            return ReadingMarkWrite.Saved(markedAt)
        }
    }

    override fun recordFirstReadingMark(tokenHash: String, today: LocalDate, topicPath: String, markedAt: Instant): Instant {
        call("recordFirstReadingMark")
        synchronized(readingMarks) {
            val visitor = Visitor(nextVisitorId++, today).also { visitorsByHash[tokenHash] = it }
            readingMarks += StoredReadingMark(nextMarkId++, visitor.id, topicPath, true, markedAt)
        }
        return markedAt
    }

    override fun readingMarksOf(visitorId: Long): List<ReadingMark> {
        call("readingMarksOf")
        return synchronized(readingMarks) {
            readingMarks.filter { it.visitorId == visitorId }.groupBy { it.topicPath }.values.map { marks -> marks.maxBy { it.markId } }
                .filter { it.read }.map { ReadingMark(it.topicPath, it.markedAt) }.sortedBy { it.topicPath }
        }
    }

    /** 채점 의견 — 시도 번호 → 의견(처음 넣은 것이 남는다). 의견은 모델을 부르는 스레드가 넣어 스레드에 안전한 표로 둔다 */
    val opinions = java.util.concurrent.ConcurrentHashMap<UUID, QuizOpinion>()

    override fun recordOpinion(opinion: QuizOpinion): Boolean {
        call("recordOpinion")
        if (!attempts.containsKey(opinion.attemptId)) throw DataAccessResourceFailureException("attempt gone before the opinion (fake)")
        return opinions.putIfAbsent(opinion.attemptId, opinion) == null
    }

    override fun opinionsOf(attemptIds: Collection<UUID>): List<QuizOpinion> {
        call("opinionsOf")
        return attemptIds.mapNotNull { opinions[it] }
    }

    // ── 단계 학습(S3a)의 예측 · 대조 — 넣은 차례 · (방문자 번호, 줄) ─────────────────

    /** 예측 · 대조 — 이 목록 하나의 잠금이 DB 의 방문자 줄 잠금을 대신한다(같은 차례로 판정한다) */
    val studyPredictions = mutableListOf<Pair<Long, StudyPrediction>>()
    val studyContrasts = mutableListOf<Pair<Long, StudyContrast>>()

    private fun studyRecordsLocked(visitorId: Long, topicPath: String) = StudyTopicRecords(
        studyPredictions.filter { it.first == visitorId && it.second.topicPath == topicPath }.map { it.second },
        studyContrasts.filter { it.first == visitorId && it.second.topicPath == topicPath }.map { it.second },
    )

    private fun removeStudyRecordsOf(visitorId: Long) = synchronized(studyPredictions) {
        studyPredictions.removeIf { it.first == visitorId }
        studyContrasts.removeIf { it.first == visitorId }
    }

    override fun studyRecordsOf(visitorId: Long, topicPath: String): StudyTopicRecords {
        call("studyRecordsOf")
        return synchronized(studyPredictions) { studyRecordsLocked(visitorId, topicPath) }
    }

    /** 줄의 (번호, 주제, 절, 낸 시각) — 예측 · 대조가 같은 차례의 판정을 함께 쓴다 */
    private class StudyRowKey(val id: UUID, val topicPath: String, val sectionId: String, val submittedAt: Instant)

    /** 저장소의 묶음과 같은 차례 — 같은 번호 → 남의 번호 → 이미 낸 절 → 지금 상태 → 그날의 수 → 넣기 */
    private fun <T> recordStudy(visitorId: Long, rows: MutableList<Pair<Long, T>>, row: T, keyOf: (T) -> StudyRowKey,
                                isCurrent: (StudyTopicRecords) -> Boolean, dayStart: Instant, dayEnd: Instant, dailyLimit: Int): StudyWrite =
        synchronized(studyPredictions) {
            if (visitorsByHash.values.none { it.id == visitorId }) throw DataAccessResourceFailureException("visitor gone (fake)")
            val key = keyOf(row)
            rows.firstOrNull { keyOf(it.second).id == key.id }?.let { (owner, row) ->
                val same = owner == visitorId && keyOf(row).topicPath == key.topicPath && keyOf(row).sectionId == key.sectionId
                return if (same) StudyWrite.Stored(studyRecordsLocked(visitorId, key.topicPath), StudyWriteResult.REPLAYED) else StudyWrite.IdTaken
            }
            val records = studyRecordsLocked(visitorId, key.topicPath)
            val mine = rows.filter { it.first == visitorId }.map { keyOf(it.second) }
            if (mine.any { it.topicPath == key.topicPath && it.sectionId == key.sectionId }) return StudyWrite.Stored(records, StudyWriteResult.ALREADY)
            if (!isCurrent(records)) return StudyWrite.NotCurrent
            if (mine.count { !it.submittedAt.isBefore(dayStart) && it.submittedAt.isBefore(dayEnd) } >= dailyLimit) return StudyWrite.DailyLimitReached
            rows += visitorId to row
            StudyWrite.Stored(studyRecordsLocked(visitorId, key.topicPath), StudyWriteResult.SAVED)
        }

    override fun recordPrediction(visitorId: Long, prediction: StudyPrediction, isCurrent: (StudyTopicRecords) -> Boolean,
                                  dayStart: Instant, dayEnd: Instant, dailyLimit: Int): StudyWrite {
        call("recordPrediction")
        return recordStudy(visitorId, studyPredictions, prediction, { StudyRowKey(it.predictionId, it.topicPath, it.sectionId, it.submittedAt) },
            isCurrent, dayStart, dayEnd, dailyLimit)
    }

    override fun recordContrast(visitorId: Long, contrast: StudyContrast, isCurrent: (StudyTopicRecords) -> Boolean,
                                dayStart: Instant, dayEnd: Instant, dailyLimit: Int): StudyWrite {
        call("recordContrast")
        return recordStudy(visitorId, studyContrasts, contrast, { StudyRowKey(it.contrastId, it.topicPath, it.sectionId, it.submittedAt) },
            isCurrent, dayStart, dayEnd, dailyLimit)
    }

    override fun recordFirstPrediction(tokenHash: String, today: LocalDate, prediction: StudyPrediction): StudyTopicRecords? {
        call("recordFirstPrediction")
        return synchronized(studyPredictions) {
            if (studyPredictions.any { it.second.predictionId == prediction.predictionId }) return null     // 한 묶음 — 방문자도 남기지 않는다
            val visitor = Visitor(nextVisitorId++, today).also { visitorsByHash[tokenHash] = it }
            studyPredictions += visitor.id to prediction
            studyRecordsLocked(visitor.id, prediction.topicPath)
        }
    }
}

/** 저장된 시도에서 본문을 뺀 상태 계산용 줄 — 테스트가 기대값을 만들 때 쓴다 */
fun summaryOf(stored: StoredAttempt) = AttemptSummary(stored.attemptId, stored.topicPath, stored.questionNumber, stored.contentSha,
    stored.questionHash, stored.submittedAt, stored.grade, stored.gradedAt)
