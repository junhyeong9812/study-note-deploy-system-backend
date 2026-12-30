package xyz.junproject.backend.progress.usecase

import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.dao.DuplicateKeyException
import xyz.junproject.backend.progress.domain.AccountStatus
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.progress.domain.ReviewSchedule
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** 가짜 저장소의 읽음 표시 한 줄 — [markId] 는 넣은 차례(표의 mark_id) */
data class StoredReadingMark(val markId: Long, val visitorId: Long, val topicPath: String, val read: Boolean, val markedAt: Instant)

/** 가짜 저장소의 학습 시도 칸(표의 study_attempt) — 답 본문 · 채점은 [FakeProgressRecords.attempts] 의 그 시도 줄에 있다. [round] = learn · review(S4) */
data class StoredStudyAttempt(val kind: StudyAttemptKind, val ordinal: Int, val hintsUsed: Int, val studySha: String, val elementCount: Int?,
                              val submittedAt: Instant, val round: String = "learn")

/** 가짜 저장소의 복습 시도 칸(표의 review_attempt — S4) — [giveUpId] = 채점 대기 중 포기한 요청의 번호(고침 2 의 3) */
data class StoredReviewAttempt(val variant: Int?, val submittedAt: Instant, val giveUpId: UUID? = null)

/**
 * 메모리 저장소 — [ProgressRecords] 의 계약(같은 번호는 한 줄 · 첫 채점이 남음 · 남의 것은 null · 읽음 표시는 덧붙이기만 · 방문자를 지우면 그 표시도 ·
 * 의견은 시도마다 처음 것이 남고 방문자를 지우면 함께 사라짐 · 예측 · 대조는 방문자 · 주제 · 절마다 하나이고 방문자를 지우면 함께 사라짐 ·
 * 학습 흐름의 확정 전 시도는 시도를 읽는 길에서 빠지고 세는 길 · 시도 하나의 조회에는 보임 · 인출의 쓰기 묶음은 실패하면 통째로 되돌려짐)을 그대로 흉내 낸다.
 * [failing] 에 든 함수 이름은 DB 오류(DataAccessException)로 실패한다. 부른 것은 [calls] 에 남는다.
 */
class FakeProgressRecords : ProgressRecords {
    private companion object {
        const val LEARN = "learn"
        const val REVIEW = "review"
    }

    val failing = mutableSetOf<String>()
    /**
     * 참이면 모든 함수가 DB 오류로 실패한다 — 함수 이름에 기대지 않고 "DB 를 쓸 수 없음"을 만든다(단계 학습 S3a 의 테스트).
     * 새로 더하는 함수도 [call] 을 먼저 부른다(그래야 이 값과 [failing] 이 듣는다)
     */
    @Volatile var failingAll = false
    /** 동시에 온 요청들이 함께 적는다 */
    val calls: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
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

    // ── 계정의 세션 ──────────────────────────────────────────

    /** 토큰 해시마다의 세션 */
    val sessions = linkedMapOf<String, SessionVisitor>()
    /** 받은 합치기 — 넣은 차례 */
    val logins = mutableListOf<AccountLogin>()
    val deletedAccounts = mutableListOf<Long>()
    /** 계정 줄 — GitHub 번호마다. 가짜에서는 계정 번호가 GitHub 번호와 같다 */
    val accounts = linkedMapOf<Long, AccountRow>()

    /** 테스트 준비 — 이 상태의 계정 줄을 바로 넣는다 */
    fun putAccount(githubId: Long, status: AccountStatus, appliedAt: Instant, login: String? = "user-$githubId") =
        AccountRow(githubId, githubId, login, status, appliedAt, null, appliedAt).also { accounts[githubId] = it }

    override fun findSessionVisitor(tokenHash: String, now: Instant): SessionVisitor? {
        call("findSessionVisitor")
        return sessions[tokenHash]?.takeIf { it.expiresAt.isAfter(now) }?.let { session ->
            session.copy(status = accounts[session.githubId]?.status ?: session.status, visitor = visitorsByHash["account:${session.accountId}"] ?: session.visitor)
        }
    }

    override fun extendSession(tokenHash: String, expiresAt: Instant, onlyIfBefore: Instant): Int {
        call("extendSession")
        val session = sessions[tokenHash]?.takeIf { it.expiresAt.isBefore(onlyIfBefore) } ?: return 0
        sessions[tokenHash] = session.copy(expiresAt = expiresAt)
        return 1
    }

    override fun deleteSession(tokenHash: String): Boolean { call("deleteSession"); return sessions.remove(tokenHash) != null }

    override fun deleteExpiredSessions(now: Instant): Int {
        call("deleteExpiredSessions")
        val expired = sessions.filterValues { it.expiresAt.isBefore(now) }.keys
        expired.forEach { sessions.remove(it) }
        return expired.size
    }

    /** 입양(계정의 첫 로그인)과 다시 로그인만 흉내 낸다 — 두 기록을 합치는 뜻은 실제 PostgreSQL 의 엔진 테스트에서만 믿는다 */
    override fun mergeIntoAccount(login: AccountLogin, sessions: AccountSessions): AccountMergeResult? {
        call("mergeIntoAccount")
        val known = accounts[login.githubId]
        if (!sessions.permits(login.githubId, known?.status)) return null
        val account = known?.copy(githubLogin = login.githubLogin, lastLoginAt = login.now)
            ?: AccountRow(login.githubId, login.githubId, login.githubLogin, AccountStatus.PENDING, login.now, null, login.now)
        val accountHash = "account:${login.githubId}"
        val source = login.anonymousTokenHash?.let { visitorsByHash[it] }
        val target = visitorsByHash[accountHash]
        if (source != null && target != null) throw UnsupportedOperationException("두 기록을 합치는 일은 엔진 테스트에서 본다")
        accounts[login.githubId] = account
        logins += login
        login.anonymousTokenHash?.let { visitorsByHash.remove(it) }
        val owner = (target ?: source ?: Visitor(nextVisitorId++, login.today)).copy(lastVisitOn = login.today)
        visitorsByHash[accountHash] = owner
        login.previousSessionHash?.let { this.sessions.remove(it) }
        this.sessions[login.sessionHash] = SessionVisitor(owner, login.githubId, login.githubId, login.githubLogin, login.sessionExpiresAt, account.status)
        return AccountMergeResult(owner.id, adopted = source != null, emptyMap(), emptyMap())
    }

    override fun deleteAccountRecords(accountId: Long): Int {
        call("deleteAccountRecords")
        deletedAccounts += accountId
        val owner = visitorsByHash["account:$accountId"] ?: return 0
        sessions.entries.removeIf { it.value.accountId == accountId }
        return removeVisitor(owner.id)
    }

    private fun pendingCount(sessions: AccountSessions) =
        accounts.values.count { it.status == AccountStatus.PENDING && !sessions.allowedByConfiguration(it.githubId) }

    override fun applyForAccount(githubId: Long, githubLogin: String?, now: Instant, pendingLimit: Int, sessions: AccountSessions): AccountApplication {
        call("applyForAccount")
        accounts[githubId]?.let { known ->
            if (known.status == AccountStatus.PENDING) accounts[githubId] = known.copy(githubLogin = githubLogin ?: known.githubLogin)
            return AccountApplication.Known(known.status)
        }
        if (pendingCount(sessions) >= pendingLimit) return AccountApplication.NotReceived
        putAccount(githubId, AccountStatus.PENDING, now, githubLogin)
        return AccountApplication.Received(pendingCount(sessions))
    }

    private fun removeAccount(accountId: Long) {
        visitorsByHash["account:$accountId"]?.let { removeVisitor(it.id) }
        sessions.entries.removeIf { it.value.accountId == accountId }
        accounts.remove(accountId)
    }

    override fun withdrawAccount(accountId: Long, sessionHash: String): Boolean {
        call("withdrawAccount")
        if (sessions[sessionHash]?.accountId != accountId) return false
        removeAccount(accountId)
        return true
    }

    /** 차례는 흉내 내지 않는다 — 엔진 테스트에서 본다 */
    override fun listAccounts(limit: Int, sessions: AccountSessions): AccountListing {
        call("listAccounts")
        return AccountListing(accounts.values.take(limit), pendingCount(sessions), accounts.size > limit)
    }

    override fun changeAccountStatus(accountId: Long, to: AccountStatus, now: Instant, refusal: (AccountRow) -> AccountRefusal?): AccountEdit {
        call("changeAccountStatus")
        val account = accounts[accountId] ?: return AccountEdit.Refused(AccountRefusal.NOT_FOUND)
        refusal(account)?.let { return AccountEdit.Refused(it) }
        if (to == AccountStatus.SUSPENDED || to == AccountStatus.REJECTED) sessions.entries.removeIf { it.value.accountId == accountId }
        return AccountEdit.Done(account.copy(status = to, statusChangedAt = now).also { accounts[accountId] = it })
    }

    override fun deleteAccount(accountId: Long, refusal: (AccountRow) -> AccountRefusal?): AccountEdit {
        call("deleteAccount")
        val account = accounts[accountId] ?: return AccountEdit.Refused(AccountRefusal.NOT_FOUND)
        refusal(account)?.let { return AccountEdit.Refused(it) }
        removeAccount(accountId)
        return AccountEdit.Done(account)
    }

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

    /** 시도를 읽는 길의 줄 — 학습 흐름의 확정 전 시도(학습 시도이고 채점이 없음)와 채점 없는 복습 시도를 뺀다(저장소의 VISIBLE) */
    private fun visibleOf(visitorId: Long) =
        ownedBy(visitorId).filter { (it.attemptId !in studyAttempts && it.attemptId !in reviewAttempts) || it.grade != null }

    /** 요약에 도움을 받았는가를 싣는다(저장소의 ASSISTED — 학습 흐름의 시도만: 힌트를 씀 · 포기 · 둘째 시도) */
    private fun visibleSummaryOf(stored: StoredAttempt) = summaryOf(stored).copy(
        assisted = studyAttempts[stored.attemptId]?.takeIf { it.round == LEARN }
            ?.let { it.hintsUsed > 0 || it.kind == StudyAttemptKind.GIVE_UP || it.ordinal == 2 } ?: false)

    override fun attemptsOf(visitorId: Long): List<AttemptSummary> {
        call("attemptsOf")
        return visibleOf(visitorId).sortedBy { it.submittedAt }.map(::visibleSummaryOf)
    }

    /** 주제 단위 읽기의 인자(방문자 · 주제) — 읽는 시도가 그 주제의 것만인지 본다(명세 18.2) */
    val topicReads = mutableListOf<Pair<Long, String>>()
    /** 질문 하나 단위 읽기의 인자(방문자 · 주제 · 번호) */
    val questionReads = mutableListOf<Triple<Long, String, Int>>()
    /** 최근 시도 읽기가 받은 한도 */
    val recentReadLimits = mutableListOf<Int>()

    /** 저장소의 `ORDER BY submitted_at, attempt_id` — 같은 시각이면 시도 번호의 글자 차례(PostgreSQL 의 uuid 차례 — 바이트를 부호 없이 견준다) */
    private val submittedOrder = compareBy<StoredAttempt>({ it.submittedAt }, { it.attemptId.toString() })

    override fun attemptsOfTopic(visitorId: Long, topicPath: String): List<AttemptSummary> {
        call("attemptsOfTopic")
        topicReads += visitorId to topicPath
        return visibleOf(visitorId).filter { it.topicPath == topicPath }.sortedWith(submittedOrder).map(::visibleSummaryOf)
    }

    override fun attemptsOfQuestion(visitorId: Long, topicPath: String, questionNumber: Int): List<StoredAttempt> {
        call("attemptsOfQuestion")
        questionReads += Triple(visitorId, topicPath, questionNumber)
        return visibleOf(visitorId).filter { it.topicPath == topicPath && it.questionNumber == questionNumber }.sortedBy { it.submittedAt }.takeLast(QUESTION_ANSWERS)
    }

    /** 고른 시도 읽기가 받은 시도 번호들 — 진행 조각이 본문을 몇 개 읽는지 본다 */
    val answerReads = mutableListOf<List<UUID>>()

    override fun answersOf(visitorId: Long, attemptIds: Collection<UUID>): List<StoredAttempt> {
        call("answersOf")
        answerReads += attemptIds.toList()
        return visibleOf(visitorId).filter { it.attemptId in attemptIds }.sortedBy { it.submittedAt }
    }

    override fun recentAttemptsOf(visitorId: Long, limit: Int, existingQuestionsOnly: Boolean): List<AttemptSummary> {
        call("recentAttemptsOf")
        recentReadLimits += limit
        // 저장소의 SQL 과 같게 — 새 질문의 줄(음수 번호)은 창을 세기 전에 뺀다
        return visibleOf(visitorId).filter { !existingQuestionsOnly || it.questionNumber > 0 }.sortedBy { it.submittedAt }.takeLast(limit).map(::visibleSummaryOf)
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
        return visibleOf(visitorId).groupBy { Triple(it.topicPath, it.questionNumber, it.questionHash) }.map { (key, group) ->
            val lastGraded = group.filter { it.grade != null }.maxWithOrNull(submittedOrder)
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
        return visibleOf(visitorId).filter { !it.submittedAt.isBefore(from) && it.submittedAt.isBefore(until) }
            .groupBy { ReviewSchedule.dateOf(it.submittedAt) to it.topicPath }
            .map { (key, group) -> TopicDayAttempts(key.first, key.second, group.size, group.count { it.grade == Grade.CORRECT }) }
            .sortedWith(compareByDescending<TopicDayAttempts> { it.day }.thenBy { it.topicPath })
    }

    override fun countAttemptsBetween(visitorId: Long, from: Instant, until: Instant): Int {
        call("countAttemptsBetween")
        return ownedBy(visitorId).count { !it.submittedAt.isBefore(from) && it.submittedAt.isBefore(until) }
    }

    override fun countAttempts(visitorId: Long): Int { call("countAttempts"); return ownedBy(visitorId).size }

    override fun hasStudyRecord(visitorId: Long): Boolean {
        call("hasStudyRecord")
        return synchronized(studyPredictions) {
            listOf(studyPredictions, studyContrasts, studyHints, studyConnections).any { rows -> rows.any { it.first == visitorId } }
        }
    }

    override fun deleteVisitor(visitorId: Long): Int {
        call("deleteVisitor")
        if (visitorsByHash.none { (hash, visitor) -> visitor.id == visitorId && !hash.startsWith("account:") }) {
            throw DataAccessResourceFailureException("visitor gone (fake)")
        }
        return removeVisitor(visitorId)
    }

    private fun removeVisitor(visitorId: Long): Int {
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
        val expired = inactiveVisitors(cutoff).take(limit)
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
        return inactiveVisitors(cutoff).size
    }

    /** 계정의 기록 주인은 들지 않는다 */
    private fun inactiveVisitors(cutoff: LocalDate) =
        visitorsByHash.filterKeys { !it.startsWith("account:") }.values.filter { it.lastVisitOn.isBefore(cutoff) }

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

    /** 저장소의 읽기와 같은 차례 — 시도는 낸 시각 · 차례 · 번호, 힌트는 질문 · 칸, 요소 확인은 시도 · 쪽 · 번호, 연결은 칸 */
    private fun studyRecordsLocked(visitorId: Long, topicPath: String) = StudyTopicRecords(
        studyPredictions.filter { it.first == visitorId && it.second.topicPath == topicPath }.map { it.second },
        studyContrasts.filter { it.first == visitorId && it.second.topicPath == topicPath }.map { it.second },
        studyHints.filter { it.first == visitorId && it.second.topicPath == topicPath }.map { it.second }
            .sortedWith(compareBy({ it.questionNumber }, { it.slot })),
        studyAttempts.filter { (id, study) -> study.round == LEARN && attemptOwners[id] == visitorId && attempts[id]?.topicPath == topicPath }.keys
            .map(::studyRecordOf)
            .sortedWith(compareBy({ it.submittedAt }, { it.ordinal }, { it.attemptId.toString() })),
        studyChecks.filter { attemptOwners[it.attemptId] == visitorId && attempts[it.attemptId]?.topicPath == topicPath }
            .sortedWith(compareBy({ it.attemptId.toString() }, { it.source.word }, { it.elementNo })),
        studyConnections.filter { it.first == visitorId && it.second.topicPath == topicPath }.map { it.second }.sortedBy { it.slot },
    )

    /** 방문자의 학습 기록 · 보고를 지운다 — 시도 줄을 먼저 지운 뒤 부른다(시도가 없는 학습 시도 · 그 요소 확인은 저장소의 CASCADE 처럼 함께 사라진다) */
    private fun removeStudyRecordsOf(visitorId: Long) = synchronized(studyPredictions) {
        topicReports.removeIf { it.first == visitorId }
        studyPredictions.removeIf { it.first == visitorId }
        studyContrasts.removeIf { it.first == visitorId }
        studyHints.removeIf { it.first == visitorId }
        studyConnections.removeIf { it.first == visitorId }
        studyAttempts.keys.removeIf { it !in attempts }
        reviewAttempts.keys.removeIf { it !in attempts }
        studyChecks.removeIf { it.attemptId !in studyAttempts }
    }

    override fun studyRecordsOf(visitorId: Long, topicPath: String): StudyTopicRecords {
        call("studyRecordsOf")
        return synchronized(studyPredictions) { studyRecordsLocked(visitorId, topicPath) }
    }

    /** 줄의 (번호, 주제, 절, 낸 시각) — 예측 · 대조가 같은 차례의 판정을 함께 쓴다 */
    private class StudyRowKey(val id: UUID, val topicPath: String, val sectionId: String, val submittedAt: Instant)

    /** 저장소의 묶음과 같은 차례 — 같은 번호 → 남의 번호 → 이미 낸 절 → 지금 상태 → 그날의 수 → 넣기 */
    private fun <T> recordStudy(visitorId: Long, rows: MutableList<Pair<Long, T>>, row: T, keyOf: (T) -> StudyRowKey,
                                isCurrent: (StudyTopicRecords) -> Boolean, dayStart: Instant, dayEnd: Instant, dailyLimit: Int,
                                onSaved: (StudyTopicRecords, StudyTopicRecords, (TopicReport) -> TopicReportWrite) -> Unit = { _, _, _ -> }): StudyWrite =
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
            val after = studyRecordsLocked(visitorId, key.topicPath)
            val reportCount = topicReports.size
            try {
                onSaved(records, after) { report -> insertReportLocked(visitorId, report) }
            } catch (failure: Throwable) {
                // 저장소의 묶음처럼 통째로 되돌린다 — 넣은 줄과 고리가 넣은 보고
                rows.removeAt(rows.lastIndex)
                while (topicReports.size > reportCount) topicReports.removeAt(topicReports.lastIndex)
                throw failure
            }
            StudyWrite.Stored(after, StudyWriteResult.SAVED)
        }

    override fun recordPrediction(visitorId: Long, prediction: StudyPrediction, isCurrent: (StudyTopicRecords) -> Boolean,
                                  dayStart: Instant, dayEnd: Instant, dailyLimit: Int): StudyWrite {
        call("recordPrediction")
        return recordStudy(visitorId, studyPredictions, prediction, { StudyRowKey(it.predictionId, it.topicPath, it.sectionId, it.submittedAt) },
            isCurrent, dayStart, dayEnd, dailyLimit)
    }

    override fun recordContrast(visitorId: Long, contrast: StudyContrast, isCurrent: (StudyTopicRecords) -> Boolean,
                                dayStart: Instant, dayEnd: Instant, dailyLimit: Int,
                                onSaved: (StudyTopicRecords, StudyTopicRecords, (TopicReport) -> TopicReportWrite) -> Unit): StudyWrite {
        call("recordContrast")
        return recordStudy(visitorId, studyContrasts, contrast, { StudyRowKey(it.contrastId, it.topicPath, it.sectionId, it.submittedAt) },
            isCurrent, dayStart, dayEnd, dailyLimit, onSaved)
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

    // ── 인출(S3b)의 기록 — 학습 시도 · 힌트 · 요소 확인 · 연결 쓰기 ─────────────────

    /** 학습 시도의 칸 — 시도 번호 → 칸. 시도 줄([attempts])이 지워지면 함께 사라진다 */
    val studyAttempts = linkedMapOf<UUID, StoredStudyAttempt>()
    /** 복습 시도의 칸(S4) — 시도 번호 → 칸. 시도 줄이 지워지면 함께 사라진다 */
    val reviewAttempts = linkedMapOf<UUID, StoredReviewAttempt>()
    val studyHints = mutableListOf<Pair<Long, StudyHint>>()
    val studyChecks = mutableListOf<StudyElementCheck>()
    val studyConnections = mutableListOf<Pair<Long, StudyConnection>>()

    private fun studyRecordOf(attemptId: UUID): StudyAttemptRecord {
        val stored = attempts.getValue(attemptId)
        val study = studyAttempts.getValue(attemptId)
        return StudyAttemptRecord(attemptId, stored.topicPath, stored.questionNumber, stored.answer, study.kind, study.ordinal, study.hintsUsed,
            study.studySha, study.elementCount, study.submittedAt, stored.grade, stored.gradedAt)
    }

    override fun studyAttemptOf(visitorId: Long, attemptId: UUID): StudyAttemptRecord? {
        call("studyAttemptOf")
        return synchronized(studyPredictions) {
            if (attemptOwners[attemptId] == visitorId && studyAttempts[attemptId]?.round == LEARN) studyRecordOf(attemptId) else null
        }
    }

    /** 저장소의 readReviewRecords 와 같은 고르기 · 차례(낸 시각 · 번호) */
    private fun reviewRecordsLocked(visitorId: Long, dayStart: Instant, dayEnd: Instant): ReviewRecords {
        val owned = reviewAttempts.filter { (id, _) -> attemptOwners[id] == visitorId && id in attempts }.map { (id, review) ->
            val stored = attempts.getValue(id)
            val study = studyAttempts[id]
            ReviewAttemptRecord(id, stored.topicPath, stored.questionNumber, stored.questionHash, stored.answer, stored.contentSha, review.variant,
                review.submittedAt, stored.grade, stored.gradedAt, study != null, study?.elementCount, review.giveUpId)
        }
        fun within(at: Instant?) = at != null && !at.isBefore(dayStart) && at.isBefore(dayEnd)
        val picked = owned.filter { within(it.submittedAt) || it.grade == null || within(it.gradedAt) }
            .sortedWith(compareBy({ it.submittedAt }, { it.attemptId.toString() }))
        val ids = picked.map { it.attemptId }.toSet()
        return ReviewRecords(picked, studyChecks.filter { it.attemptId in ids }.sortedWith(compareBy({ it.attemptId.toString() }, { it.source.word }, { it.elementNo })),
            owned.filter { it.grade != null }.groupingBy { it.key }.eachCount())
    }

    /** 저장소의 isStudyFlowAttempt — 학습 시도(round 와 상관없이) 또는 복습 시도 */
    override fun isStudyFlowAttempt(visitorId: Long, attemptId: UUID): Boolean {
        call("isStudyFlowAttempt")
        return synchronized(studyPredictions) { attemptOwners[attemptId] == visitorId && (attemptId in studyAttempts || attemptId in reviewAttempts) }
    }

    override fun reviewRecordsOf(visitorId: Long, dayStart: Instant, dayEnd: Instant): ReviewRecords {
        call("reviewRecordsOf")
        return synchronized(studyPredictions) { reviewRecordsLocked(visitorId, dayStart, dayEnd) }
    }

    /**
     * 잠금 밖에서 읽은 것과 잠금 사이에 다른 쓰기(위키 채점 등)를 끼워 넣는다(S4 고침 2 의 4: 잠금 안에서 다시 판정).
     * [interleaveBeforeStudyLock] 뒤 [inStudyLock] 을 센다 — [lockOrdinal] 번째 잠금을 쥐기 직전에 [work] 를 한 번 부른다.
     * 한 요청이 잠금을 여러 번 쥐면(재전송 확인 · 쓰기) 쓰기의 잠금 = 그 요청의 마지막 잠금이다 — 몇 번인지는 [studyLockCount] 로 미리 센다
     */
    private var lockCountdown = 0
    @Volatile private var interleaved: (() -> Unit)? = null
    /** 지금까지 [inStudyLock] 을 부른 수 */
    val studyLockCount: Int get() = calls.count { it == "inStudyLock" }

    fun interleaveBeforeStudyLock(lockOrdinal: Int, work: () -> Unit) {
        require(lockOrdinal >= 1)
        synchronized(this) { lockCountdown = lockOrdinal; interleaved = work }
    }

    private fun interleaveIfDue() {
        val work = synchronized(this) {
            if (interleaved == null) null else if (--lockCountdown == 0) interleaved.also { interleaved = null } else null
        }
        work?.invoke()
    }

    /** 방문자 줄 잠금 대신 [studyPredictions] 의 잠금 하나(S3a 의 쓰기와 같은 줄에 선다). [work] 가 실패하면 그 묶음에서 넣은 것을 모두 되돌린다 */
    override fun <T> inStudyLock(visitorId: Long, topicPath: String, work: (StudyRetrieveSession) -> T): T {
        call("inStudyLock")
        interleaveIfDue()
        return synchronized(studyPredictions) {
            if (visitorsByHash.values.none { it.id == visitorId }) throw DataAccessResourceFailureException("visitor gone (fake)")
            val session = FakeStudySession(visitorId, topicPath)
            try {
                work(session)
            } catch (failure: Throwable) {
                session.rollback()
                throw failure
            }
        }
    }

    // ── 주제를 끝낼 때의 보고(T6a) — (방문자 번호, 보고). [studyPredictions] 의 잠금 아래에서만 만진다 ─────────────────

    val topicReports = mutableListOf<Pair<Long, TopicReport>>()

    /** 참이면 보고 넣기가 DB 오류가 아닌 예외(IllegalStateException)를 던진다 — 결과로 돌려주지 않는다 */
    @Volatile var reportInsertThrows = false

    /**
     * 참이면 묶음(인출의 쓰기 묶음) 안의 보고 넣기가 DataAccessResourceFailureException 을 던진다 — 저장소가 savepoint 를 만들거나
     * 되돌리지 못한 경우(묶음을 이어 쓸 수 없다)의 흉내. 묶음 밖의 넣기(②)는 듣지 않는다
     */
    @Volatile var sessionReportInsertFailsStorage = false

    /**
     * 표 `topic_report` 처럼 — 같은 (방문자, 주제, 종류, 판)은 한 줄(EXISTS) · 방문자 줄이 없으면 FK 위반(VISITOR_GONE).
     * [failing] 에 `insertTopicReport` 가 들면 넣기만 실패한다 — 던지지 않고 FAILED. [reportInsertThrows] 면 던진다. [failingAll] 은 [call] 로 듣는다
     */
    private fun insertReportLocked(visitorId: Long, report: TopicReport): TopicReportWrite {
        if (reportInsertThrows) {
            calls += "insertTopicReport"
            throw IllegalStateException("report insert failure (fake)")
        }
        if (!failingAll && "insertTopicReport" in failing) {
            calls += "insertTopicReport"
            return TopicReportWrite.Failed("DataAccessResourceFailureException")
        }
        call("insertTopicReport")
        if (visitorsByHash.values.none { it.id == visitorId }) return TopicReportWrite.VisitorGone
        val taken = topicReports.any { (owner, row) ->
            owner == visitorId && row.topicPath == report.topicPath && row.kind == report.kind && row.version == report.version
        }
        if (taken) return TopicReportWrite.Exists
        topicReports += visitorId to report
        return TopicReportWrite.Saved
    }

    override fun insertTopicReport(visitorId: Long, report: TopicReport): TopicReportWrite =
        synchronized(studyPredictions) { insertReportLocked(visitorId, report) }

    override fun pathReportKeysOf(visitorId: Long): Set<Pair<String, String>> {
        call("pathReportKeysOf")
        return synchronized(studyPredictions) {
            topicReports.filter { (owner, row) -> owner == visitorId && row.kind == TopicReportKind.PATH_COMPLETED }
                .map { it.second.topicPath to it.second.version }.toSet()
        }
    }

    /** 저장소의 차례 — `created_at` 내림차순, 같으면 `report_id` 내림차순(글자 차례) */
    override fun topicReportsOf(visitorId: Long, limit: Int, offset: Int): List<TopicReport> {
        call("topicReportsOf")
        return synchronized(studyPredictions) {
            topicReports.filter { it.first == visitorId }.map { it.second }
                .sortedWith(compareByDescending<TopicReport> { it.createdAt }.thenByDescending { it.reportId.toString() })
                .drop(offset).take(limit)
        }
    }

    /** [inStudyLock] 의 읽기 · 넣기 — 표의 키(같은 번호 · 같은 칸)를 어기면 DuplicateKeyException, 없는 시도에 붙이면 DataIntegrityViolationException */
    private inner class FakeStudySession(private val visitorId: Long, private val topicPath: String) : StudyRetrieveSession {
        private val undo = mutableListOf<() -> Unit>()

        fun rollback() = undo.asReversed().forEach { it() }

        override fun records(): StudyTopicRecords = studyRecordsLocked(visitorId, topicPath)

        override fun attemptOwner(attemptId: UUID): StudyRowOwner? {
            val owner = attemptOwners[attemptId] ?: return null
            val stored = attempts.getValue(attemptId)
            return StudyRowOwner(owner, stored.topicPath, stored.questionNumber, studyAttempts[attemptId]?.round == LEARN, attemptId in reviewAttempts)
        }

        override fun hintOwner(hintId: UUID): StudyRowOwner? =
            studyHints.firstOrNull { it.second.hintId == hintId }?.let { (owner, hint) -> StudyRowOwner(owner, hint.topicPath, hint.questionNumber) }

        override fun connectionOwner(connectionId: UUID): StudyRowOwner? =
            studyConnections.firstOrNull { it.second.connectionId == connectionId }?.let { (owner, row) -> StudyRowOwner(owner, row.topicPath, null) }

        /** 저장소의 DAILY_COUNTS — 시도는 위키 · 학습 · 확정 전 모두, 확정은 그날 채점이 붙은 답의 학습 시도(포기는 아니다) */
        override fun count(what: StudyDailyCount, dayStart: Instant, dayEnd: Instant): Int {
            fun within(at: Instant?) = at != null && !at.isBefore(dayStart) && at.isBefore(dayEnd)
            return when (what) {
                StudyDailyCount.HINTS -> studyHints.count { it.first == visitorId && within(it.second.openedAt) }
                StudyDailyCount.ATTEMPTS -> ownedBy(visitorId).count { within(it.submittedAt) }
                StudyDailyCount.CONFIRMATIONS -> ownedBy(visitorId).count {
                    studyAttempts[it.attemptId]?.kind == StudyAttemptKind.ANSWER && it.grade != null && within(it.gradedAt)
                }
                StudyDailyCount.CONNECTIONS -> studyConnections.count { it.first == visitorId && within(it.second.submittedAt) }
            }
        }

        override fun insertHint(hint: StudyHint) {
            if (studyHints.any { (owner, row) -> row.hintId == hint.hintId ||
                    (owner == visitorId && row.topicPath == hint.topicPath && row.questionNumber == hint.questionNumber && row.slot == hint.slot) }) {
                throw DuplicateKeyException("study_hint key taken (fake)")
            }
            val row = visitorId to hint
            studyHints += row
            undo += { studyHints.remove(row) }
        }

        /** 시도 줄 + 학습 시도 칸(판은 그 시도의 글 판) + 채점이 있으면 채점(낸 시각에) */
        override fun insertAttempt(attempt: NewStudyAttempt) {
            val submission = attempt.submission
            if (attemptOwners.containsKey(submission.attemptId)) throw DuplicateKeyException("quiz_attempt key taken (fake)")
            put(visitorId, submission, attempt.submittedAt)
            undo += { attempts.remove(submission.attemptId); attemptOwners.remove(submission.attemptId) }
            studyAttempts[submission.attemptId] = StoredStudyAttempt(attempt.kind, attempt.ordinal, attempt.hintsUsed, submission.contentSha,
                attempt.elementCount, attempt.submittedAt)
            undo += { studyAttempts.remove(submission.attemptId) }
            attempt.grade?.let { grade -> insertGrade(submission.attemptId, grade, attempt.submittedAt) }
        }

        override fun reviewRecords(dayStart: Instant, dayEnd: Instant): ReviewRecords = reviewRecordsLocked(visitorId, dayStart, dayEnd)

        /** 대기 시도에 틀림 + 포기 번호(표의 give_up_id — UNIQUE) */
        override fun giveUpReviewAttempt(attemptId: UUID, giveUpId: UUID, gradedAt: Instant) {
            if (reviewAttempts.values.any { it.giveUpId == giveUpId }) throw DuplicateKeyException("review_attempt give_up_id taken (fake)")
            val review = reviewAttempts[attemptId] ?: throw DataIntegrityViolationException("review_attempt missing for the give up (fake)")
            insertGrade(attemptId, Grade.WRONG, gradedAt)
            reviewAttempts[attemptId] = review.copy(giveUpId = giveUpId)
            undo += { reviewAttempts[attemptId]?.let { reviewAttempts[attemptId] = it.copy(giveUpId = null) } }
        }

        override fun reviewGiveUpOwner(giveUpId: UUID): StudyRowOwner? =
            reviewAttempts.entries.firstOrNull { it.value.giveUpId == giveUpId }?.let { (attemptId, _) ->
                val stored = attempts.getValue(attemptId)
                StudyRowOwner(attemptOwners.getValue(attemptId), stored.topicPath, stored.questionNumber, study = false, review = true)
            }

        override fun questionAttempts(topicPath: String, questionNumber: Int): List<AttemptSummary> =
            visibleOf(visitorId).filter { it.topicPath == topicPath && it.questionNumber == questionNumber }.sortedBy { it.submittedAt }.map(::visibleSummaryOf)

        /** 시도 줄 + 복습 칸(+ 단계 주제면 round review 의 학습 시도 칸) + 채점이 있으면 채점(낸 시각에) */
        override fun insertReviewAttempt(attempt: NewReviewAttempt) {
            val submission = attempt.submission
            if (attemptOwners.containsKey(submission.attemptId)) throw DuplicateKeyException("quiz_attempt key taken (fake)")
            put(visitorId, submission, attempt.submittedAt)
            undo += { attempts.remove(submission.attemptId); attemptOwners.remove(submission.attemptId) }
            if (attempt.giveUpId != null && reviewAttempts.values.any { it.giveUpId == attempt.giveUpId }) throw DuplicateKeyException("review_attempt give_up_id taken (fake)")
            reviewAttempts[submission.attemptId] = StoredReviewAttempt(attempt.variant, attempt.submittedAt, attempt.giveUpId)
            undo += { reviewAttempts.remove(submission.attemptId) }
            attempt.elementCount?.let { elementCount ->
                studyAttempts[submission.attemptId] = StoredStudyAttempt(if (attempt.grade == null) StudyAttemptKind.ANSWER else StudyAttemptKind.GIVE_UP,
                    1, 0, submission.contentSha, elementCount, attempt.submittedAt, REVIEW)
                undo += { studyAttempts.remove(submission.attemptId) }
            }
            attempt.grade?.let { grade -> insertGrade(submission.attemptId, grade, attempt.submittedAt) }
        }

        override fun insertChecks(checks: List<StudyElementCheck>): Int = checks.count { check ->
            if (check.attemptId !in studyAttempts) throw DataIntegrityViolationException("study_attempt missing for the check (fake)")
            val taken = studyChecks.any { it.attemptId == check.attemptId && it.source == check.source && it.elementNo == check.elementNo }
            if (!taken) {
                studyChecks += check
                undo += { studyChecks.remove(check) }
            }
            !taken
        }

        override fun insertGrade(attemptId: UUID, grade: Grade, gradedAt: Instant) {
            val stored = attempts[attemptId] ?: throw DataIntegrityViolationException("quiz_attempt missing for the grade (fake)")
            if (stored.grade != null) throw DuplicateKeyException("quiz_grade key taken (fake)")
            attempts[attemptId] = stored.copy(grade = grade, gradedAt = gradedAt)
            undo += { attempts[attemptId]?.let { attempts[attemptId] = it.copy(grade = null, gradedAt = null) } }
        }

        /** 묶음 안의 보고 넣기 — 표의 UNIQUE 처럼 같은 키는 EXISTS · [failing] 의 `insertTopicReport` 면 던지지 않고 FAILED(savepoint 의 되돌림처럼 묶음은 산다) */
        override fun insertTopicReport(report: TopicReport): TopicReportWrite {
            if (sessionReportInsertFailsStorage) {
                calls += "insertTopicReport"
                throw DataAccessResourceFailureException("report savepoint could not be set (fake)")
            }
            val written = insertReportLocked(visitorId, report)
            if (written == TopicReportWrite.Saved) undo += { topicReports.removeIf { it.second.reportId == report.reportId } }
            return written
        }

        override fun insertConnections(connections: List<StudyConnection>) = connections.forEach { connection ->
            if (studyConnections.any { (owner, row) -> row.connectionId == connection.connectionId ||
                    (owner == visitorId && row.topicPath == connection.topicPath && row.slot == connection.slot) }) {
                throw DuplicateKeyException("study_connection key taken (fake)")
            }
            val row = visitorId to connection
            studyConnections += row
            undo += { studyConnections.remove(row) }
        }
    }
}

/** 저장된 시도에서 본문을 뺀 상태 계산용 줄 — 테스트가 기대값을 만들 때 쓴다 */
fun summaryOf(stored: StoredAttempt) = AttemptSummary(stored.attemptId, stored.topicPath, stored.questionNumber, stored.contentSha,
    stored.questionHash, stored.submittedAt, stored.grade, stored.gradedAt)
