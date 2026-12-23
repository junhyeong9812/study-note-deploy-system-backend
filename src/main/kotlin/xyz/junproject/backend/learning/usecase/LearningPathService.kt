package xyz.junproject.backend.learning.usecase

import xyz.junproject.backend.content.domain.PathGuard
import xyz.junproject.backend.content.domain.TreeBuilder
import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.learning.domain.LearningPlan
import xyz.junproject.backend.learning.domain.PlanGroup
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.progress.domain.ReviewSchedule
import xyz.junproject.backend.progress.usecase.GradedQuestionAttempts
import xyz.junproject.backend.progress.usecase.QuestionAttempts
import xyz.junproject.backend.progress.usecase.ReadingMark
import xyz.junproject.backend.progress.usecase.ReadingOutcome
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.progress.usecase.TopicReport
import xyz.junproject.backend.progress.usecase.TopicReportKind
import xyz.junproject.backend.progress.usecase.TopicReportWrite
import xyz.junproject.backend.progress.usecase.VisitorRead
import xyz.junproject.backend.study.domain.TopicReports
import org.springframework.dao.DataAccessException
import xyz.junproject.backend.quiz.domain.QuizQuestion
import xyz.junproject.backend.quiz.domain.QuizSplitResult
import xyz.junproject.backend.quiz.domain.QuizSplitter
import xyz.junproject.backend.quiz.usecase.NewVisitorLimit
import xyz.junproject.backend.quiz.usecase.NotSavedReason
import xyz.junproject.backend.quiz.usecase.ProgressLoad
import xyz.junproject.backend.quiz.usecase.QuizService
import xyz.junproject.backend.shared.infra.RequestLog
import xyz.junproject.backend.study.usecase.StudyService
import java.io.FileNotFoundException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.UUID
import java.util.concurrent.TimeoutException

/** 학습 경로가 거절하는 까닭 — 컨트롤러가 응답의 상태와 code(이름의 소문자)로 옮긴다 */
enum class LearningRejection {
    INVALID_REQUEST, NOT_FOUND, CONTENT_UNAVAILABLE,
    /** 질문 글이 있는 주제에 읽음 표시 — 퀴즈로 끝낸다 */
    QUIZ_TOPIC,
    /** 방문자 하나의 하루 읽음 표시 상한에 닿음 */
    DAILY_LIMIT,
    /** 공부 기록 DB 를 쓰지 못함 */
    STORAGE_UNAVAILABLE,
}

sealed interface LearningOutcome<out T> {
    data class Done<T>(val value: T) : LearningOutcome<T>
    data class Rejected(val reason: LearningRejection) : LearningOutcome<Nothing>
}

/**
 * 주제의 상태 — 저장하지 않고 시도 · 채점 · 읽음 표시에서 계산한다. reading 주제는 completed | not_started,
 * quiz 주제는 completed | in_progress | not_started | no_quiz(질문 글은 있는데 퀴즈를 낼 수 없음 — 건너뛴다)
 */
enum class TopicState { COMPLETED, IN_PROGRESS, NOT_STARTED, NO_QUIZ }

/**
 * 주제의 종류 — 트리(와 트리를 만든 그 글 목록)만으로 가른다: 주제 폴더에 질문 글(doc_kind question)이 있으면 quiz, 없으면 reading(읽음 표시로 끝낸다).
 * 변천사 편은 질문 글이 숨겨져 트리에 없어 그 목록의 학습용 파일로 가른다([LearningPathService] 의 isQuizTopic)
 */
enum class TopicKind { QUIZ, READING }

/**
 * 주제 하나 — 경로 · 이름 · 종류 · 상태 · 수만(글의 본문은 싣지 않는다). 퀴즈가 없으면 수는 모두 0. [name] 은 영역에서부터의 상대 경로
 * (영역 바로 아래의 주제는 폴더 이름). [completedAt] = 끝낸 시각(completed 일 때만 — 응답에는 히스토리의 끝낸 날로만 나간다):
 * quiz 주제는 히스토리의 계산에서만(경로 조회에서는 null) 지금 판의 질문마다 "가장 나중에 낸 채점된 시도"의 낸 시각 가운데 가장 늦은 것,
 * reading 주제는 지금 "읽음"인 그 표시의 시각
 */
data class TopicProgress(
    val topic: String,
    val name: String,
    val kind: TopicKind,
    val state: TopicState,
    val questionsTotal: Int,
    val questionsAnswered: Int,
    val questionsCorrect: Int,
    val completedAt: Instant? = null,
)

data class PathProgress(val id: String, val name: String, val topics: List<TopicProgress>) {
    /** 첫 미완료 주제 — completed 도 no_quiz 도 아닌 첫 주제(no_quiz 는 조각 1 에서 건너뛴다). 모두 끝났으면 null */
    val nextTopic: TopicProgress? get() = topics.firstOrNull { it.state == TopicState.IN_PROGRESS || it.state == TopicState.NOT_STARTED }
    val topicsCompleted: Int get() = topics.count { it.state == TopicState.COMPLETED }
    /** in_progress + completed */
    val topicsStarted: Int get() = topics.count { it.state == TopicState.IN_PROGRESS || it.state == TopicState.COMPLETED }
}

data class GroupProgress(val id: String, val title: String, val parallel: Boolean, val section: String, val paths: List<PathProgress>)

/** 경로 안 주제 하나의 자리 — [pathId] 의 [position] 번째(1부터) / 전체 [total](그 경로의 주제 전부), 앞 · 다음 주제의 이름(없으면 null) */
data class TopicPlace(val pathId: String, val position: Int, val total: Int, val previous: String?, val next: String?)

/** 이어서 공부 — 그 경로의 다음 주제 */
data class Resume(val pathId: String, val topic: TopicProgress)

data class PathList(val progress: ProgressLoad, val contentSha: String, val resume: Resume?, val groups: List<GroupProgress>)

data class PathDetail(val progress: ProgressLoad, val contentSha: String, val path: PathProgress)

/** 그날 시도한 주제 하나 — [name] 은 주제 폴더의 이름(경로 밖의 주제도 싣는다) */
data class TopicDay(val topic: String, val name: String, val answered: Int, val correct: Int)

/** 한국 날짜 하루 — 낸 시도의 수 · 그 가운데 맞음의 수 · 그날 "읽음"으로 표시해 지금도 읽음인 주제의 수 · 시도한 주제 · 그날 끝낸 경로 안의 주제 */
data class HistoryDay(val date: LocalDate, val answered: Int, val correct: Int, val read: Int, val topics: List<TopicDay>, val completed: List<TopicProgress>)

/** 진행의 히스토리 — [currentPath] = 이어서 공부의 경로(없으면 null), [visitorLabel] = 방문자 표시(방문자의 기록을 읽었을 때만) */
data class LearningHistory(
    val progress: ProgressLoad,
    val today: LocalDate,
    val visitorLabel: String?,
    val currentPath: PathProgress?,
    val days: List<HistoryDay>,
)

/**
 * 보고 조회가 ②를 채웠나 — 응답에는 이름의 소문자. [SKIPPED] = 끝나 있는데 이번에 보고를 넣지 못한 주제를 남겼다(글 저장소 장애 · 계산 · 넣기의
 * 실패 — 다음 조회가 다시 한다). [DONE] = 후보를 고른 읽기(접은 기록)의 시점에 끝나 있던 주제 가운데 이번에 넣지 못한 것이 없다 —
 * 후보였으나 다시 읽은 한 벌에서 끝나 있지 않아 넣지 않은 주제는 빠진 보고로 치지 않는다. 그 시점 뒤에 끝난 주제는 [DONE] 이어도
 * 이번 응답에 없을 수 있고, 다음 조회가 채운다
 */
enum class CompletionCheck { DONE, SKIPPED }

/** ②의 채우기 한 번 — [check] 와 이번에 넣은 줄의 수 */
data class CompletionFill(val check: CompletionCheck, val filled: Int)

/** 보고 조회의 한 쪽 — [completionCheck] 는 방문자의 기록을 읽었을 때만 · [nextOffset] 은 늘 요청할 수 있는 값(넘으면 null) */
data class ReportPage(val progress: ProgressLoad, val completionCheck: CompletionCheck?, val reports: List<TopicReport>, val nextOffset: Int?)

/** 읽음 표시를 낸 결과 — [markedAt] 은 지금 상태를 만든 표시의 시각(표시가 없거나 저장하지 않았으면 null), [cookieToken] 은 저장했을 때만 */
data class ReadingResult(val topic: String, val read: Boolean, val markedAt: Instant?, val cookieToken: String?, val notSavedReason: NotSavedReason?)

/**
 * 학습 경로와 진행(⑩ S4 조각 1 · 1b · 2) — `GET /api/learning/paths` · `GET /api/learning/path?id=` · `GET /api/learning/history?days=` ·
 * `POST /api/learning/reading`.
 * 경로 = 설정([LearningPlan])의 묶음마다 뿌리 폴더(cs · history · playground) 아래 영역 가운데 지금 판의 트리에 있는 것(id `<뿌리>/<영역>`),
 * 주제 = 영역 아래의 주제 폴더 — 묶음 폴더(아래에 폴더가 있는 폴더)는 끝까지 펼쳐 그 안의 주제를 넣는다. 차례는 설정의 차례(`orders` ·
 * `bundles` · `bundle_orders`) 다음에 이름순.
 * 조회는 저장하지 않고 시도 · 채점 · 읽음 표시에서 계산한다(방문자도 만들지 않는다). 기록은 [StudyProgressService] 로만 — 쓰는 것은 읽음 표시뿐.
 * quiz 주제의 질문은 트리의 판(SHA)으로 읽어 그 판에 한 번만 계산한다 — 한 계산은 글을 한꺼번에 읽고([NoteSourcePort.readFilesAt]),
 * 거기서 다 읽지 못한 주제만 하나씩 읽는다([CONCURRENT_READS] 개까지 함께).
 * reading 주제(질문 글이 없음)는 git 으로 읽지 않는다.
 */
class LearningPathService(
    private val plan: LearningPlan,
    private val treeService: TreeService,
    private val notes: NoteSourcePort,
    private val progress: StudyProgressService,
    private val requestLog: RequestLog,
    /** 실패를 쥐는 시간을 재는 시계 · 히스토리의 오늘 — 앱은 설정이 넘긴다, 테스트가 바꾼다 */
    private val clock: Clock = Clock.systemUTC(),
    /** 계산이 실패하면 그 실패를 이만큼 쥔다(그동안의 요청은 글을 다시 읽지 않고 503 — 변경 이력 API 와 같은 꼴) */
    private val failureHold: Duration = FAILURE_HOLD,
    /** 판 하나의 계산을 기다리는 상한 — 넘으면 503 content_unavailable(계산은 이어 돌고 다음 요청이 그 결과를 쓴다) */
    private val computeWait: Duration = COMPUTE_WAIT,
    /** 질문 하나로 접은 시도의 줄 수 상한 — 넘으면 진행을 숨긴다(unavailable — 틀린 진행을 보이지 않는다) */
    private val questionReadLimit: Int = QUESTION_READ_LIMIT,
    /** 새 방문자의 분당 상한 — 앱은 퀴즈의 첫 답과 함께 쓰는 하나를 넘긴다(설정) */
    private val newVisitorLimit: NewVisitorLimit = NewVisitorLimit(Clock.systemUTC()),
    /** 그 판의 주제에 단계 학습 콘텐츠가 있나(보고 ②의 경계) — 앱은 StudyService 를 넘긴다(설정) */
    private val studyContentKind: StudyContentKindPort = StudyContentKindPort.UNAVAILABLE,
) : AutoCloseable {
    companion object {
        /** 글을 하나씩 읽을 때 한 계산이 함께 띄우는 git 읽기의 수 */
        const val CONCURRENT_READS = 4
        /** 접은 줄은 푼 질문(주제 · 번호 · 해시)의 수라 글 저장소의 질문 수(약 6,600)에 묶인다 — 이것은 안전선이다 */
        const val QUESTION_READ_LIMIT = 50_000
        /** 거절한 id 를 로그에 남기는 길이 */
        const val LOGGED_ID_CHARS = 100
        val FAILURE_HOLD: Duration = Duration.ofSeconds(5)
        val COMPUTE_WAIT: Duration = Duration.ofSeconds(20)
        /** 경로 id 의 길이 상한 */
        const val ID_MAX_CHARS = 256
        /** 질문 글의 doc_kind(트리) — 이 글이 있는 주제가 quiz */
        const val QUESTION_DOC_KIND = "question"
        /** 변천사 편이 quiz 가 되는 학습용 파일 — 셋이 모두 있어야 한다(하나라도 없으면 reading) */
        val HISTORY_QUIZ_FILES = listOf(PathGuard.QUESTION_FILENAME, PathGuard.ANSWER_FILENAME, PathGuard.STUDY_CONTENT_FILENAME)
        /** 히스토리의 기간(오늘을 포함한 날 수) — 없으면 [HISTORY_DAYS_MAX] */
        const val HISTORY_DAYS_MIN = 1
        const val HISTORY_DAYS_MAX = 84
        private val HISTORY_DAYS_FORM = Regex("[0-9]{1,3}")
        /** 보고 조회의 쪽 — `limit` 1 ~ 50(기본 20) · `offset` 0 ~ 10,000(기본 0) */
        const val REPORT_LIMIT_DEFAULT = 20
        const val REPORT_LIMIT_MAX = 50
        const val REPORT_OFFSET_MAX = 10_000
        private val REPORT_PAGE_FORM = Regex("[0-9]{1,5}")

        /** 경로 id 의 꼴 — 폴더 경로로 보고 그 안의 글 경로로 [PathGuard] 의 검증을 거친다(`..` · `.` · 빈 마디 · `/` 로 시작 · `.git`) */
        fun isWellFormedId(value: String): Boolean =
            value.length <= ID_MAX_CHARS && value.none(Char::isISOControl) && PathGuard.isSafeMarkdownPath("$value/README.md")

        /**
         * 로그에 넣는 사용자 글자 — 앞 [LOGGED_ID_CHARS] 자만, 제어 글자와 줄 · 문단 구분(U+2028 · U+2029 · 그 밖의 Zl · Zp)은 `?` 로
         * (꼴의 검사를 지난 값이라도 로그의 한 줄을 여러 줄로 보이게 하지 못하게)
         */
        fun loggable(value: String): String = value.take(LOGGED_ID_CHARS).map { character ->
            val type = Character.getType(character).toByte()
            if (character.isISOControl() || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR) '?' else character
        }.joinToString("")

        /** 읽음 표시의 주제 경로의 꼴 — 경로 id 의 꼴에 역슬래시도 뺀다(폴더 이름에 없는 글자 · 다른 구분자로 읽힐 수 있다) */
        fun isWellFormedTopic(value: String): Boolean = isWellFormedId(value) && '\\' !in value
    }

    /** 주제 글을 읽는 스레드 — 앱이 닫힐 때 [close] 로 내린다 */
    private val readers = Executors.newFixedThreadPool(CONCURRENT_READS) { task -> Thread(task, "learning-read").apply { isDaemon = true } }

    override fun close() {
        readers.shutdownNow()
    }

    /** 내용 저장소(git)를 읽지 못함 — "없음"과 다르다. 503 content_unavailable 로 답한다 */
    private class ContentUnavailable(cause: Throwable?) : RuntimeException(cause)

    /**
     * 판 하나의 계산 — 주제 → 질문 목록(null 이면 퀴즈 없음). 같은 판의 계산이 돌고 있으면 뒤에 온 요청은 그 결과를 기다린다.
     * 실패하면 [heldUntil] 까지 그 실패를 쥔다
     */
    private class Calculation(val sha: String) {
        lateinit var questions: CompletableFuture<Map<String, List<QuizQuestion>?>>
        @Volatile var heldUntil: Instant? = null
    }

    private val calculationLock = Any()

    /**
     * 기억은 판 하나뿐 — 판이 바뀌면 통째로 바꾼다(옛 판이 메모리에 쌓이지 않는다). 실패한 계산은 [failureHold] 동안만 쥐고 그 뒤에 다시 센다.
     * 지금 트리의 판이 아닌 판(동기화 직전에 트리를 읽은 요청)의 계산은 기억하지 않는다 — 새 판의 기억을 밀어내지 않게
     */
    @Volatile private var remembered: Calculation? = null

    /** 트리에 없는 영역 · 끼울 자리가 없는 묶음 · 트리에 없는 차례의 이름의 WARN 을 남긴 판 — 판마다 한 번 */
    @Volatile private var warnedSha: String? = null

    /** 지금 판의 경로 — 묶음과 그 안의 (경로 id, 영역 이름, 주제들). 경로가 하나도 남지 않은 묶음은 뺀다 */
    private class Layout(val sha: String, val groups: List<Pair<PlanGroup, List<AreaTopics>>>) {
        val topics: List<AreaTopic> get() = groups.flatMap { (_, areas) -> areas.flatMap { area -> area.topics } }
        /** 질문을 읽어 셀 주제 — quiz 주제만(reading 주제는 git 으로 읽지 않는다) */
        val quizTopics: List<String> get() = topics.filter { it.quiz }.map { it.path }
        /** 지금 판의 경로 안 reading 주제 — 읽음 표시는 이 주제의 것만 쓴다 */
        val readingTopics: Set<String> by lazy { topics.filterNot { it.quiz }.map { it.path }.toSet() }

        /**
         * 쓰이는 읽음 표시 — 지금 판의 경로 안 reading 주제의 것만(선검증 4항: 퀴즈가 생긴 주제 · 경로에서 빠진 주제의 옛 "읽음"은
         * 히스토리 · 끝낸 주제 · 이어서 공부에 쓰지 않는다. 표시는 지우지 않는다)
         */
        fun usedMarks(marks: List<ReadingMark>): List<ReadingMark> = marks.filter { it.topicPath in readingTopics }
    }

    /** 경로 안의 주제 하나 — [name] 은 영역에서부터의 상대 경로, [quiz] = 종류([isQuizTopic] — 종류를 쓰는 모든 곳이 이 값을 쓴다) */
    private class AreaTopic(val path: String, val name: String, val quiz: Boolean)

    private class AreaTopics(val id: String, val name: String, val topics: List<AreaTopic>)

    /**
     * 숨김(실습 폴더 · [PathGuard.isHidden])을 뺀 아래 폴더 — 트리의 입력이 거르지 못해도 실습 폴더는 주제도 묶음도 아니다.
     * 끝의 `/` 는 폴더 경로를 글 경로처럼 보게 한다(숨김의 판정은 마지막 조각을 파일 이름으로 떼어 낸다)
     */
    private fun visibleChildren(node: TreeBuilder.Node): List<TreeBuilder.Node> = node.children.filterNot { PathGuard.isHidden("${it.path}/") }

    /** 주제 = 글이 있고 (숨김을 뺀) 아래 폴더가 없는 폴더 */
    private fun isTopic(node: TreeBuilder.Node): Boolean = node.docs.isNotEmpty() && visibleChildren(node).isEmpty()

    /**
     * 주제의 종류를 가르는 한 곳 — 경로 목록 · 경로 하나 · 히스토리 · 읽음 쓰기 · 채팅의 주제 자리가 모두 이 판정으로 만든 [AreaTopic.quiz] 를 쓴다.
     * 트리를 만든 그 글 목록만 본다(요청마다 git 을 읽지 않는다). 변천사 편은 그 목록의 학습용 파일([studyFiles]) 가운데 [HISTORY_QUIZ_FILES] 가
     * 모두 있고 단계 학습의 주제 경로([StudyService.isTopicPath])이면 quiz — 셋이 있는데 주제 경로 밖이면 끝낼 길이 없으니 reading 으로 두고
     * [outsideTopicPath] 에 적는다(WARN). 그 밖의 주제는 주제 폴더에 질문 글(doc_kind question)이 있으면 quiz
     */
    private fun isQuizTopic(topic: TreeBuilder.Node, studyFiles: Set<String>, outsideTopicPath: MutableList<String>): Boolean {
        if (!PathGuard.isUnderHistory(topic.path)) return topic.docs.any { it.docKind == QUESTION_DOC_KIND }
        if (!HISTORY_QUIZ_FILES.all { file -> "${topic.path}/$file" in studyFiles }) return false
        if (StudyService.isTopicPath(topic.path)) return true
        outsideTopicPath += topic.path
        return false
    }

    /** 묶음 폴더 아래의 주제 — 끝까지 펼치고 주제 경로 글자의 이름순(트리를 차례로 밟으면 `a/x` 가 `a-b` 앞에 온다) */
    private fun topicsUnder(bundle: TreeBuilder.Node): List<TreeBuilder.Node> {
        fun collect(node: TreeBuilder.Node): List<TreeBuilder.Node> = visibleChildren(node).flatMap { child -> if (isTopic(child)) listOf(child) else collect(child) }
        return collect(bundle).sortedBy { it.path }
    }

    /**
     * 설정의 차례 [order] 에 적힌 폴더가 그 차례로 먼저, 적히지 않은 폴더는 그 뒤에 [folders] 의 차례(트리의 이름순) 그대로.
     * 적혔는데 [present] 에 없는 이름은 [unordered] 에 적어 WARN 한다
     */
    private fun ordered(
        pathId: String, folders: List<TreeBuilder.Node>, order: List<String>?, present: Set<String>, unordered: MutableList<String>,
    ): List<TreeBuilder.Node> {
        if (order == null) return folders
        order.filter { it !in present }.forEach { name -> unordered += "$pathId/$name" }
        val byName = folders.associateBy { it.name }
        val listed = order.mapNotNull(byName::get)
        val listedNames = listed.map { it.name }.toSet()
        return listed + folders.filter { it.name !in listedNames }
    }

    /**
     * 영역의 주제 — 바로 아래의 주제는 설정의 `orders` 다음에 이름순, 설정([LearningPlan.bundlesAt])에 자리가 적힌 묶음은 그 주제 바로 뒤에
     * 묶음 안의 주제를 끼운다. 자리가 적히지 않은 묶음과 가리키는 주제가 트리에 없는 묶음은 맨 뒤에 `bundle_orders` 다음에 묶음 이름순
     * (가리키는 주제가 없는 것은 [misplaced] 에, 차례에 적혔는데 트리에 없는 이름은 [unordered] 에 적어 WARN 한다)
     */
    private fun areaTopics(
        pathId: String, area: TreeBuilder.Node, studyFiles: Set<String>,
        misplaced: MutableList<String>, unordered: MutableList<String>, outsideTopicPath: MutableList<String>,
    ): List<AreaTopic> {
        val places = plan.bundlesAt(pathId)
        val (direct, bundles) = visibleChildren(area).partition(::isTopic)
        val directNames = direct.map { it.name }.toSet()
        val inserted = mutableMapOf<String, MutableList<TreeBuilder.Node>>()
        val tail = mutableListOf<TreeBuilder.Node>()
        bundles.forEach { bundle ->
            val place = places[bundle.name]
            if (place != null && place in directNames) {
                inserted.getOrPut(place) { mutableListOf() } += bundle
            } else {
                if (place != null) misplaced += "$pathId/${bundle.name}->$place"
                tail += bundle
            }
        }
        val directOrdered = ordered(pathId, direct, plan.orders[pathId], directNames, unordered)
        val tailOrdered = ordered(pathId, tail, plan.bundleOrders[pathId], bundles.map { it.name }.toSet(), unordered)
        val topics = directOrdered.flatMap { topic -> listOf(topic) + inserted[topic.name].orEmpty().flatMap(::topicsUnder) } + tailOrdered.flatMap(::topicsUnder)
        return topics.map { topic -> AreaTopic(topic.path, topic.path.removePrefix("${area.path}/"), isQuizTopic(topic, studyFiles, outsideTopicPath)) }
    }

    private fun layout(requestId: String): Layout {
        val cached = try {
            treeService.get(requestId)
        } catch (error: Exception) {
            throw ContentUnavailable(error)
        }
        val missing = mutableListOf<String>()
        val misplaced = mutableListOf<String>()
        val unordered = mutableListOf<String>()
        val outsideTopicPath = mutableListOf<String>()
        val groups = plan.groups.map { group ->
            val root = cached.tree.children.firstOrNull { it.name == group.root }
            group to group.areas.mapNotNull { area ->
                val pathId = group.pathIdOf(area)
                val node = root?.children?.firstOrNull { it.name == area }
                if (node == null) {
                    missing += pathId
                    null
                } else {
                    AreaTopics(pathId, area, areaTopics(pathId, node, cached.studyFiles, misplaced, unordered, outsideTopicPath))
                }
            }
        }.filter { (_, areas) -> areas.isNotEmpty() }
        if ((missing.isNotEmpty() || misplaced.isNotEmpty() || unordered.isNotEmpty() || outsideTopicPath.isNotEmpty()) && warnedSha != cached.commitSha) {
            warnedSha = cached.commitSha
            if (missing.isNotEmpty()) {
                requestLog.log(requestId, "learning paths left out areas missing from tree sha=${cached.commitSha} areas=${missing.joinToString(",")}", "warning")
            }
            if (misplaced.isNotEmpty()) {
                requestLog.log(requestId, "learning paths bundle put at the end — the topic it follows is missing sha=${cached.commitSha} " +
                    "bundles=${misplaced.joinToString(",")}", "warning")
            }
            if (unordered.isNotEmpty()) {
                requestLog.log(requestId, "learning paths order names missing from tree — ignored sha=${cached.commitSha} " +
                    "names=${unordered.joinToString(",")}", "warning")
            }
            if (outsideTopicPath.isNotEmpty()) {
                requestLog.log(requestId, "learning paths history topics with study files outside the topic path — kept as reading sha=${cached.commitSha} " +
                    "topics=${outsideTopicPath.joinToString(",")}", "warning")
            }
        }
        return Layout(cached.commitSha, groups)
    }

    /** 판을 지정한 읽기 — 그 판에 그 파일이 없으면 null, 그 밖의 실패는 그대로 던진다(계산의 실패) */
    private fun readAt(sha: String, path: String): String? =
        try {
            notes.readFileAt(sha, path)
        } catch (_: FileNotFoundException) {
            null
        }

    /** 그 판의 그 주제의 질문 — 질문 파일이 없거나 쪼갤 수 없으면 null(퀴즈 없음) */
    private fun questionsAt(sha: String, topic: String): List<QuizQuestion>? {
        val questions = readAt(sha, questionPath(topic)) ?: return null
        return split(questions, readAt(sha, answerPath(topic)) ?: "")
    }

    private fun questionPath(topic: String) = "$topic/1-question.md"
    private fun answerPath(topic: String) = "$topic/3-answer.md"

    private fun split(questions: String, answers: String): List<QuizQuestion>? =
        (QuizSplitter.split(questions, answers) as? QuizSplitResult.Split)?.questions

    /**
     * 한꺼번에 읽은 주제의 질문 — 질문 글과 정답 글을 둘 다 받은 주제만 담는다(하나라도 받지 못한 주제는 [questionsAt] 이 읽어 없음과 장애를 가른다).
     * 글은 받는 대로 쪼개고 버린다 — 모든 주제의 글을 함께 쥐지 않는다
     */
    private fun questionsInBatch(sha: String, topics: List<String>): Map<String, List<QuizQuestion>?> {
        val topicOfAnswer = topics.associateBy(::answerPath)
        val found = mutableMapOf<String, List<QuizQuestion>?>()
        var received: Pair<String, String>? = null     // 바로 앞에 받은 글 — 정답 글의 앞은 그 주제의 질문 글이다(받았으면)
        notes.readFilesAt(sha, topics.flatMap { topic -> listOf(questionPath(topic), answerPath(topic)) }) { path, content ->
            val topic = topicOfAnswer[path]
            val questions = received
            if (topic != null && questions?.first == questionPath(topic)) found[topic] = split(questions.second, content)
            received = path to content
        }
        return found
    }

    private fun startCalculation(requestId: String, sha: String, topics: List<String>): Calculation {
        val calculation = Calculation(sha)
        val calculated = CompletableFuture.supplyAsync({ questionsInBatch(sha, topics) }, readers).thenCompose { batch ->
            val reads = topics.filterNot(batch::containsKey).map { topic -> CompletableFuture.supplyAsync({ topic to questionsAt(sha, topic) }, readers) }
            CompletableFuture.allOf(*reads.toTypedArray()).thenApply { batch + reads.associate { it.join() } }
        }
        // 실패를 쥐는 시각은 기다리는 요청이 실패를 보기 전에 적힌다(whenComplete 가 돌려준 것이 그 뒤에 끝난다)
        calculation.questions = calculated.whenComplete { _, failure ->
            if (failure != null) {
                calculation.heldUntil = clock.instant().plus(failureHold)
                val cause = (failure.cause ?: failure).javaClass.simpleName
                requestLog.log(requestId, "learning questions calculation failed sha=$sha (held ${failureHold.toMillis()}ms): $cause", "warning")
            }
        }
        return calculation
    }

    /** 기억한 계산을 쓸 수 있나 — 같은 판이고, 돌고 있거나 성공했거나 실패를 쥐는 동안 */
    private fun usable(calculation: Calculation?, sha: String): Boolean {
        if (calculation == null || calculation.sha != sha) return false
        if (!calculation.questions.isCompletedExceptionally) return true
        return calculation.heldUntil?.let { clock.instant().isBefore(it) } ?: true
    }

    /**
     * 그 판의 주제별 질문 — 기억한 것이 있으면 그것, 같은 판의 계산이 돌고 있으면 그것을 기다리고, 없으면 새로 센다.
     * 기다림은 [computeWait] 까지. 실패 · 시간 초과는 [ContentUnavailable]
     */
    private fun questionsOf(requestId: String, layout: Layout): Map<String, List<QuizQuestion>?> {
        val calculation = try {
            // 지금 트리의 판 — 잠금 밖에서 읽는다(트리가 비어 있으면 git 을 띄운다)
            val currentSha = treeService.get(requestId).commitSha
            synchronized(calculationLock) {
                remembered?.takeIf { usable(it, layout.sha) } ?: startCalculation(requestId, layout.sha, layout.quizTopics).also { started ->
                    if (layout.sha == currentSha) remembered = started
                }
            }
        } catch (error: Exception) {
            throw ContentUnavailable(error)     // 앱이 닫히는 중(읽기 스레드를 받지 않음)
        }
        return try {
            calculation.questions.get(computeWait.toMillis(), TimeUnit.MILLISECONDS)
        } catch (error: ExecutionException) {
            throw ContentUnavailable(error.cause)
        } catch (error: TimeoutException) {
            throw ContentUnavailable(error)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw ContentUnavailable(error)
        }
    }

    /** 방문자의 기록 — 시도(질문 하나로 접은 것)와 지금 "읽음"인 주제 */
    private class VisitorProgress(val load: ProgressLoad, val rows: List<QuestionAttempts>, val readingMarks: List<ReadingMark>) {
        val readAt: Map<String, Instant> get() = readingMarks.associate { it.topicPath to it.markedAt }
    }

    /**
     * 이 방문자의 시도를 질문 하나(주제 · 번호 · 해시)로 접어 읽고 지금 "읽음"인 주제를 읽는다 — 줄 수가 시도의 수가 아니라 푼 질문의 수라 상한이 걸리지 않는다.
     * 그래도 [questionReadLimit] 을 넘으면(한 줄 더 읽어 안다) 진행을 숨긴다(unavailable · WARN) — 잘린 기록으로 틀린 진행을 보이지 않는다
     */
    private fun visitorProgressOf(requestId: String, presentedToken: String?): VisitorProgress =
        when (val read = progress.learningRecords(requestId, presentedToken, questionReadLimit + 1)) {
            is VisitorRead.Read -> if (overQuestionReadLimit(requestId, "paths", read.value.questions.size)) VisitorProgress(ProgressLoad.UNAVAILABLE, emptyList(), emptyList())
                else VisitorProgress(ProgressLoad.LOADED, read.value.questions, read.value.readingMarks)
            VisitorRead.NoVisitor -> VisitorProgress(ProgressLoad.NONE, emptyList(), emptyList())
            VisitorRead.StorageUnavailable -> VisitorProgress(ProgressLoad.UNAVAILABLE, emptyList(), emptyList())
        }

    private fun overQuestionReadLimit(requestId: String, action: String, rowCount: Int): Boolean {
        if (rowCount <= questionReadLimit) return false
        requestLog.log(requestId, "learning $action question attempts over limit=$questionReadLimit — progress hidden", "warning")
        return true
    }

    /**
     * 주제 하나의 상태 — reading 주제는 지금 "읽음"이면([readAt] — 그 표시의 시각) completed, 아니면 not_started(늘 지금 판의 종류로 계산한다 —
     * 읽음으로 끝낸 주제에 질문 글이 생기면 퀴즈로 끝내야 한다). quiz 주제는 지금 판의 질문마다 지금 질문의 접은 줄
     * ([QuizService.isCurrentAttempt] — 같은 번호 · 같은 해시)만 본다. 답함 = 그 줄이 있음, 맞음 = 그 줄의 마지막 채점(채점된 시도 가운데
     * 가장 나중에 낸 것)이 맞음. completed = 모든 질문이 맞음, in_progress = 답한 질문이 있음
     */
    private fun topicProgress(
        topic: AreaTopic,
        questions: List<QuizQuestion>?,
        topicRows: List<QuestionAttempts>,
        gradedSubmittedAt: Map<QuestionAttempts, Instant?>,
        readAt: Instant?,
    ): TopicProgress {
        if (!topic.quiz) {
            val state = if (readAt != null) TopicState.COMPLETED else TopicState.NOT_STARTED
            return TopicProgress(topic.path, topic.name, TopicKind.READING, state, 0, 0, 0, readAt)
        }
        if (questions == null) return TopicProgress(topic.path, topic.name, TopicKind.QUIZ, TopicState.NO_QUIZ, 0, 0, 0)
        var answered = 0
        var correct = 0
        var latestCorrect: Instant? = null
        questions.forEach { question ->
            val row = topicRows.firstOrNull { QuizService.isCurrentAttempt(question, it.questionNumber, it.questionHash) } ?: return@forEach
            answered += 1
            if (row.lastGrade == Grade.CORRECT) {
                correct += 1
                gradedSubmittedAt[row]?.let { submittedAt -> if (latestCorrect?.isAfter(submittedAt) != true) latestCorrect = submittedAt }
            }
        }
        val state = when {
            questions.isNotEmpty() && correct == questions.size -> TopicState.COMPLETED
            answered > 0 -> TopicState.IN_PROGRESS
            else -> TopicState.NOT_STARTED
        }
        return TopicProgress(topic.path, topic.name, TopicKind.QUIZ, state, questions.size, answered, correct, latestCorrect.takeIf { state == TopicState.COMPLETED })
    }

    private fun pathProgress(
        area: AreaTopics,
        questions: Map<String, List<QuizQuestion>?>,
        byTopic: Map<String, List<QuestionAttempts>>,
        readAt: Map<String, Instant>,
        gradedSubmittedAt: Map<QuestionAttempts, Instant?> = emptyMap(),
    ) = PathProgress(area.id, area.name, area.topics.map { topic ->
        topicProgress(topic, questions[topic.path], byTopic[topic.path].orEmpty(), gradedSubmittedAt, readAt[topic.path])
    })

    /** 경로의 진행 — [gradedSubmittedAt](접은 줄 → 마지막 채점된 시도의 낸 시각)을 주면 quiz 주제의 끝낸 시각도 센다 */
    private fun groupsOf(
        layout: Layout,
        questions: Map<String, List<QuizQuestion>?>,
        rows: List<QuestionAttempts>,
        readAt: Map<String, Instant>,
        gradedSubmittedAt: Map<QuestionAttempts, Instant?> = emptyMap(),
    ): List<GroupProgress> {
        val byTopic = rows.groupBy { it.topicPath }
        return layout.groups.map { (group, areas) ->
            GroupProgress(group.id, group.title, group.parallel, group.section, areas.map { area -> pathProgress(area, questions, byTopic, readAt, gradedSubmittedAt) })
        }
    }

    /**
     * 이어서 공부 — 경로 안의 주제(묶음 폴더 안의 주제 포함)의 가장 최근 활동(시도 — 옛 판의 시도여도 — 또는 지금 "읽음"인 표시. 취소는 활동이 아니다)이
     * 속한 경로의 다음 주제. 경로 밖(옛 컬렉션)의 활동은 건너뛴다. 그 경로가 다 끝났으면 같은 갈래(section) 안에서 설정의 차례로 그 뒤로 가며
     * 다음 주제가 있는 첫 경로 — 병행 묶음의 경로는 뒤따라가는 후보가 아니되, 지금 경로가 그 묶음 안이면 그 묶음의 뒤 경로는 후보다.
     * 경로 안의 활동이 없거나 뒤따를 미완료 경로가 없으면 null
     */
    private fun resumeOf(groups: List<GroupProgress>, rows: List<QuestionAttempts>, readingMarks: List<ReadingMark>): Resume? {
        val ordered = groups.flatMap { group -> group.paths.map { path -> group to path } }
        val pathOfTopic = ordered.flatMap { (_, path) -> path.topics.map { it.topic to path.id } }.toMap()
        val latestAttempt = rows.filter { it.topicPath in pathOfTopic }.maxByOrNull { it.lastSubmittedAt }?.let { it.topicPath to it.lastSubmittedAt }
        val latestMark = readingMarks.filter { it.topicPath in pathOfTopic }.maxByOrNull { it.markedAt }?.let { it.topicPath to it.markedAt }
        val latest = listOfNotNull(latestAttempt, latestMark).maxByOrNull { it.second } ?: return null
        val start = ordered.indexOfFirst { (_, path) -> path.id == pathOfTopic.getValue(latest.first) }
        val (startGroup, startPath) = ordered[start]
        startPath.nextTopic?.let { return Resume(startPath.id, it) }
        return ordered.drop(start + 1).firstNotNullOfOrNull { (group, path) ->
            path.nextTopic?.takeIf { group.section == startGroup.section && (!group.parallel || group.id == startGroup.id) }?.let { Resume(path.id, it) }
        }
    }

    private fun contentFailure(requestId: String, action: String, failure: ContentUnavailable): LearningOutcome.Rejected {
        requestLog.log(requestId, "learning $action content unavailable: ${failure.cause?.javaClass?.simpleName}", "error")
        return LearningOutcome.Rejected(LearningRejection.CONTENT_UNAVAILABLE)
    }

    /**
     * 경로 안 quiz 주제 하나의 자리(⑩ S4 조각 3 — 진행을 아는 채팅) — 트리의 배치만 본다(판의 질문 수 계산을 부르지도 기다리지도 않는다 · git 을 읽지 않는다).
     * 경로 안의 quiz 주제가 아니면 null, 트리를 읽지 못하면 WARN 한 줄과 null
     */
    fun quizTopicPlace(requestId: String, topic: String): TopicPlace? {
        val areas = try {
            layout(requestId).groups.flatMap { it.second }
        } catch (failure: ContentUnavailable) {
            requestLog.log(requestId, "learning topic place tree unavailable: ${failure.cause?.javaClass?.simpleName}", "warning")
            return null
        }
        areas.forEach { area ->
            val index = area.topics.indexOfFirst { it.path == topic }
            if (index >= 0) {
                if (!area.topics[index].quiz) return null
                return TopicPlace(area.id, index + 1, area.topics.size, area.topics.getOrNull(index - 1)?.name, area.topics.getOrNull(index + 1)?.name)
            }
        }
        return null
    }

    /** 경로 목록 — 묶음(Part) → 경로의 수 · 다음 주제, 그리고 이어서 공부 */
    fun paths(requestId: String, presentedToken: String?): LearningOutcome<PathList> {
        val (layout, questions) = try {
            layout(requestId).let { layout -> layout to questionsOf(requestId, layout) }
        } catch (failure: ContentUnavailable) {
            return contentFailure(requestId, "paths", failure)
        }
        val visitor = visitorProgressOf(requestId, presentedToken)
        val groups = groupsOf(layout, questions, visitor.rows, visitor.readAt)
        val resume = resumeOf(groups, visitor.rows, layout.usedMarks(visitor.readingMarks))
        requestLog.log(requestId, "learning paths progress=${visitor.load.name.lowercase()} paths=${groups.sumOf { it.paths.size }} " +
            "topics=${layout.topics.size} resume=${resume?.pathId ?: "-"}")
        return LearningOutcome.Done(PathList(visitor.load, layout.sha, resume, groups))
    }

    /** 경로 하나 — 주제 목록과 주제마다의 상태 · 수. id 의 꼴이 틀리면 invalid_request, 지금의 경로가 아니면 not_found */
    fun path(requestId: String, presentedToken: String?, idValue: String?): LearningOutcome<PathDetail> {
        val id = idValue?.takeIf(::isWellFormedId) ?: run {
            requestLog.log(requestId, "learning path rejected(invalid_request) id length=${idValue?.length}", "warning")
            return LearningOutcome.Rejected(LearningRejection.INVALID_REQUEST)
        }
        val (layout, area) = try {
            layout(requestId).let { layout -> layout to layout.groups.flatMap { it.second }.firstOrNull { it.id == id } }
        } catch (failure: ContentUnavailable) {
            return contentFailure(requestId, "path", failure)
        }
        if (area == null) {
            // 꼴을 통과한 id 라도 줄 구분 글자를 바꾸고 앞 [LOGGED_ID_CHARS] 자만 남긴다([loggable])
            requestLog.log(requestId, "learning path rejected(not_found) id=${loggable(id)} length=${id.length}", "warning")
            return LearningOutcome.Rejected(LearningRejection.NOT_FOUND)
        }
        val questions = try {
            questionsOf(requestId, layout)
        } catch (failure: ContentUnavailable) {
            return contentFailure(requestId, "path", failure)
        }
        val visitor = visitorProgressOf(requestId, presentedToken)
        val path = pathProgress(area, questions, visitor.rows.groupBy { it.topicPath }, visitor.readAt)
        requestLog.log(requestId, "learning path id=$id progress=${visitor.load.name.lowercase()} topics=${path.topics.size}")
        return LearningOutcome.Done(PathDetail(visitor.load, layout.sha, path))
    }

    /**
     * 진행의 히스토리 — 오늘(한국 날짜)을 포함한 [daysValue] 일(없으면 [HISTORY_DAYS_MAX])의 날짜별 낸 수 · 맞은 수 · 읽음 수 · 시도한 주제 ·
     * 그날 끝낸 경로 안의 주제, 그리고 이어서 공부의 경로. [daysValue] 가 [HISTORY_DAYS_MIN] ~ [HISTORY_DAYS_MAX] 의 정수 글자가 아니면 invalid_request.
     * 방문자의 기록을 먼저 읽는다(식별은 한 번) — 방문자가 아니거나 기록을 읽지 못하면 글의 계산을 시작하지도 기다리지도 않는다.
     * 글의 계산이 실패하면 날짜별 수는 그대로 내고 끝낸 주제 · 지금의 경로는 비운다(WARN). 읽음 수 = 지금 "읽음"인 주제를 그 표시의 한국 날짜에
     * 한 번만 센다. 날은 시도 또는 그런 표시가 있는 날(기간 안). 끝낸 날 = 지금 completed 인 주제의 [TopicProgress.completedAt] 의 한국 날짜 —
     * 실리는 날에만 실린다
     */
    fun history(requestId: String, presentedToken: String?, daysValue: String?): LearningOutcome<LearningHistory> {
        val days = if (daysValue == null) HISTORY_DAYS_MAX else daysValue.takeIf(HISTORY_DAYS_FORM::matches)?.toInt()?.takeIf { it in HISTORY_DAYS_MIN..HISTORY_DAYS_MAX }
        if (days == null) {
            requestLog.log(requestId, "learning history rejected(invalid_request) days length=${daysValue?.length}", "warning")
            return LearningOutcome.Rejected(LearningRejection.INVALID_REQUEST)
        }
        val today = ReviewSchedule.dateOf(clock.instant())
        val firstDay = today.minusDays(days - 1L)
        val from = firstDay.atStartOfDay(ReviewSchedule.ZONE).toInstant()
        val until = today.plusDays(1).atStartOfDay(ReviewSchedule.ZONE).toInstant()
        val read = progress.learningHistory(requestId, presentedToken, questionReadLimit + 1, from, until)
        val records = (read as? VisitorRead.Read)?.value?.takeUnless { value -> overQuestionReadLimit(requestId, "history", value.questions.size) }
        if (records == null) {
            val load = if (read == VisitorRead.NoVisitor) ProgressLoad.NONE else ProgressLoad.UNAVAILABLE
            requestLog.log(requestId, "learning history progress=${load.name.lowercase()} days=$days")
            return LearningOutcome.Done(LearningHistory(load, today, null, null, emptyList()))
        }
        val layout = try {
            layout(requestId)
        } catch (failure: ContentUnavailable) {
            requestLog.log(requestId, "learning history tree unavailable — days without completed topics and reading marks: ${failure.cause?.javaClass?.simpleName}", "warning")
            null
        }
        val content = layout?.let {
            try {
                layout to questionsOf(requestId, layout)
            } catch (failure: ContentUnavailable) {
                requestLog.log(requestId, "learning history content unavailable — days without completed topics: ${failure.cause?.javaClass?.simpleName}", "warning")
                null
            }
        }
        // 트리를 읽지 못하면 어느 표시가 지금 판의 reading 주제의 것인지 몰라 읽음을 세지 않는다
        val readingMarks = layout?.usedMarks(records.readingMarks).orEmpty()
        val readAt = readingMarks.associate { it.topicPath to it.markedAt }
        val groups = content?.let { (layout, questions) ->
            groupsOf(layout, questions, records.questions.map { it.question }, readAt, records.questions.associate { it.question to it.lastGradedSubmittedAt })
        }
        val currentPath = groups?.let { resumeOf(it, records.questions.map { row -> row.question }, readingMarks) }
            ?.let { found -> groups.flatMap { it.paths }.first { it.id == found.pathId } }
        val completedByDay = groups.orEmpty().flatMap { group -> group.paths.flatMap { it.topics } }
            .filter { it.completedAt != null }
            .sortedBy { it.completedAt }
            .groupBy { ReviewSchedule.dateOf(it.completedAt!!) }
        val attemptsByDay = records.days.groupBy { it.day }
        val readByDay = readingMarks.filter { !it.markedAt.isBefore(from) && it.markedAt.isBefore(until) }.groupBy { ReviewSchedule.dateOf(it.markedAt) }
        val historyDays = (attemptsByDay.keys + readByDay.keys).sortedDescending().map { date ->
            val dayRows = attemptsByDay[date].orEmpty()
            HistoryDay(
                date = date,
                answered = dayRows.sumOf { it.answered },
                correct = dayRows.sumOf { it.correct },
                read = readByDay[date].orEmpty().size,
                topics = dayRows.map { TopicDay(it.topicPath, it.topicPath.substringAfterLast('/'), it.answered, it.correct) }
                    .sortedWith(compareByDescending<TopicDay> { it.answered }.thenBy { it.topic }),
                completed = completedByDay[date].orEmpty(),
            )
        }
        requestLog.log(requestId, "learning history progress=loaded days=$days history_days=${historyDays.size} " +
            "completed=${historyDays.sumOf { it.completed.size }} current_path=${currentPath?.id ?: "-"} content=${if (content == null) "unavailable" else "loaded"}")
        return LearningOutcome.Done(LearningHistory(ProgressLoad.LOADED, today, records.visitorLabel, currentPath, historyDays))
    }

    // ── 주제를 끝낼 때의 보고(T6a) ─────────────────────────

    /** 쪽 칸의 값 — 없으면 [default], 숫자 글자가 아니거나 [range] 밖이면 null */
    private fun pageValueOf(value: String?, default: Int, range: IntRange): Int? =
        if (value == null) default else value.takeIf(REPORT_PAGE_FORM::matches)?.toInt()?.takeIf { it in range }

    /**
     * 보고 조회(`GET /api/learning/reports`) — 차례: 쪽 칸의 꼴(틀리면 invalid_request — 기록 · 글을 읽기 전) → 식별(쿠키 없음 · 모르는 토큰은
     * `none` · 방문자를 만들지 않는다) → ②의 채우기([fillCompletionReports]) → 목록(`created_at` 내림차순 · [limit] + 1 줄을 읽어 남으면 다음 쪽).
     * 기록을 읽지 못하면 `unavailable` 과 빈 목록. 로그에는 수만
     */
    fun reports(requestId: String, presentedToken: String?, limitValue: String?, offsetValue: String?): LearningOutcome<ReportPage> {
        val limit = pageValueOf(limitValue, REPORT_LIMIT_DEFAULT, 1..REPORT_LIMIT_MAX)
        val offset = pageValueOf(offsetValue, 0, 0..REPORT_OFFSET_MAX)
        if (limit == null || offset == null) {
            requestLog.log(requestId, "learning reports rejected(invalid_request) limit length=${limitValue?.length} offset length=${offsetValue?.length}", "warning")
            return LearningOutcome.Rejected(LearningRejection.INVALID_REQUEST)
        }
        val read = progress.visitorReports(requestId, presentedToken) { visitorId, visitorLabel ->
            val fill = fillCompletionReports(requestId, visitorId, visitorLabel)
            fill to progress.topicReportsOf(visitorId, limit + 1, offset)
        }
        val page = when (read) {
            is VisitorRead.Read -> {
                val (fill, rows) = read.value
                val nextOffset = (offset + limit).takeIf { rows.size > limit && it <= REPORT_OFFSET_MAX }
                ReportPage(ProgressLoad.LOADED, fill.check, rows.take(limit), nextOffset).also {
                    requestLog.log(requestId, "learning reports progress=loaded check=${fill.check.name.lowercase()} filled=${fill.filled} " +
                        "count=${it.reports.size} offset=$offset")
                }
            }
            VisitorRead.NoVisitor -> ReportPage(ProgressLoad.NONE, null, emptyList(), null)
            VisitorRead.StorageUnavailable -> ReportPage(ProgressLoad.UNAVAILABLE, null, emptyList(), null)
        }
        if (page.progress != ProgressLoad.LOADED) {
            requestLog.log(requestId, "learning reports progress=${page.progress.name.lowercase()} check=- filled=0 count=0 offset=$offset")
        }
        return LearningOutcome.Done(page)
    }

    /**
     * ②의 채우기 — 단계 학습 콘텐츠가 없는 경로의 퀴즈 주제 가운데 지금 끝나 있는데 그 판의 보고가 없는 것을 넣는다(`path_completed`).
     * 후보는 학습 경로의 계산([groupsOf] → [topicProgress] — 저장소가 접은 기록)으로 고르고, 넣을지는 후보마다 그 주제의 시도를 한 번 읽어
     * 그 한 벌에서 다시 판정한다 — 같은 [topicProgress] 에 메모리 접기([GradedQuestionAttempts.foldOf])를 넘겨 끝냄 · 끝낸 시각을 정하고 보고의 수치도
     * 같은 한 벌에서 센다(그 사이에 기록이 바뀌어도 끝냄과 수치가 서로 맞는다). 한 벌에서 끝냄이 아니면 넣지 않는다. 판정의 head 는 트리의 판([Layout.sha]) 하나 — 질문 · 학습 콘텐츠의 종류 ·
     * 보고의 `content_sha` 가 모두 그 판의 것이다. 되풀이해도 결과가 같다(이미 있는 키는 건너뛰고, 저장소의 UNIQUE 가 한 줄을 지킨다).
     * 보고를 읽는 다른 길(로드맵 — T6b)도 읽기 전에 이것을 부른다. 기록 읽기의 DB 오류(DataAccessException)는 던진다 — 부르는 쪽이 장애로.
     * 그 밖의 실패(글 저장소 장애 · 계산 · 넣기)는 로그와 [CompletionCheck.SKIPPED] 로 — 던지지 않는다. [visitorLabel] 은 실패 로그의 방문자 표지
     */
    fun fillCompletionReports(requestId: String, visitorId: Long, visitorLabel: String): CompletionFill {
        val (layout, questions) = try {
            layout(requestId).let { layout -> layout to questionsOf(requestId, layout) }
        } catch (_: ContentUnavailable) {
            return fillSkipped(requestId, "content_unavailable", 0)
        }
        val rows = progress.gradedQuestionAttemptsOf(visitorId, questionReadLimit + 1)
        if (rows.size > questionReadLimit) return fillSkipped(requestId, "over_limit", 0)
        val completed = try {
            groupsOf(layout, questions, rows.map { it.question }, emptyMap(), rows.associate { it.question to it.lastGradedSubmittedAt })
                .flatMap { group -> group.paths.flatMap { it.topics } }
                .filter { it.kind == TopicKind.QUIZ && it.state == TopicState.COMPLETED && it.completedAt != null }
                .distinctBy { it.topic }
        } catch (error: Exception) {
            requestLog.log(requestId, "study report failed kind=${TopicReportKind.PATH_COMPLETED.word} topic=- version=- visitor=$visitorLabel " +
                "stage=compute: ${error.javaClass.simpleName}", "error")
            return CompletionFill(CompletionCheck.SKIPPED, 0)
        }
        if (completed.isEmpty()) return CompletionFill(CompletionCheck.DONE, 0)
        val existing = progress.pathReportKeysOf(visitorId)
        var filled = 0
        var skipped = false
        for (topic in completed) {
            val topicQuestions = questions[topic.topic] ?: continue       // 끝난 quiz 주제에는 늘 있다
            val version = TopicReports.questionVersion(topicQuestions)
            if ((topic.topic to version) in existing) continue
            // 단계 학습의 주제 경로가 아니면 단계 학습이 있을 수 없다 — ②
            val kind = if (!StudyService.isTopicPath(topic.topic)) StudyContentKind.NONE else try {
                studyContentKind.kindAt(layout.sha, topic.topic)
            } catch (_: Exception) {
                return fillSkipped(requestId, "content_unavailable", filled)
            }
            if (kind == StudyContentKind.AVAILABLE) continue                // ①의 몫(I9)
            val subject = "kind=${TopicReportKind.PATH_COMPLETED.word} topic=${topic.topic} version=$version"
            val failed = "study report failed $subject visitor=$visitorLabel"
            val report = try {
                // 그 주제의 시도를 한 번 읽어 그 한 벌에서 끝냄 · 끝낸 시각과 수치를 함께 센다 — 위의 접은 기록은 후보를 고를 뿐이다.
                // 끝냄은 학습 경로와 같은 판정([topicProgress])에 저장소의 접기와 같은 규칙의 메모리 접기([GradedQuestionAttempts.foldOf])를 넘긴다
                val attempts = progress.topicAttemptsOf(visitorId, topic.topic)
                val folded = GradedQuestionAttempts.foldOf(attempts)
                val judged = topicProgress(AreaTopic(topic.topic, topic.name, quiz = true), topicQuestions, folded.map { it.question },
                    folded.associate { it.question to it.lastGradedSubmittedAt }, null)
                val completedAt = judged.completedAt?.takeIf { judged.state == TopicState.COMPLETED }
                if (completedAt == null) {
                    // 후보였으나 읽은 한 벌에서는 끝나 있지 않다 — 빠진 보고가 아니다(completion_check 는 done 그대로 · 다음 조회가 다시 본다)
                    requestLog.log(requestId, "study report skipped reason=not_completed topic=${topic.topic}")
                    continue
                }
                TopicReport(UUID.randomUUID(), topic.topic, TopicReportKind.PATH_COMPLETED, version, layout.sha,
                    TopicReports.pathCompletedMetrics(topicQuestions, attempts, completedAt), clock.instant())
            } catch (error: DataAccessException) {
                throw error
            } catch (error: Exception) {
                requestLog.log(requestId, "$failed stage=compute: ${error.javaClass.simpleName}", "error")
                skipped = true
                continue
            }
            val written = try {
                progress.insertTopicReport(visitorId, report)
            } catch (error: Exception) {
                TopicReportWrite.Failed(error.javaClass.simpleName)
            }
            when (written) {
                TopicReportWrite.Saved -> {
                    filled += 1
                    requestLog.log(requestId, "study report saved $subject")
                }
                TopicReportWrite.Exists -> requestLog.log(requestId, "study report exists $subject")
                TopicReportWrite.VisitorGone -> requestLog.log(requestId, "study report skipped reason=visitor_gone topic=${topic.topic}", "warning")
                is TopicReportWrite.Failed -> {
                    requestLog.log(requestId, "$failed stage=insert: ${written.failure}", "error")
                    skipped = true
                }
            }
        }
        return CompletionFill(if (skipped) CompletionCheck.SKIPPED else CompletionCheck.DONE, filled)
    }

    private fun fillSkipped(requestId: String, reason: String, filled: Int): CompletionFill {
        requestLog.log(requestId, "learning reports fill skipped reason=$reason", "warning")
        return CompletionFill(CompletionCheck.SKIPPED, filled)
    }

    /**
     * 읽음 표시(`POST /api/learning/reading`) — [topicValue] 가 지금 판의 어느 경로의 reading 주제일 때만 [StudyProgressService.markReading] 에 넘긴다.
     * 차례: 꼴(틀리면 invalid_request — [read] 가 없어도) → 트리(읽지 못하면 content_unavailable) → 경로의 주제인가(아니면 not_found) →
     * quiz 주제인가([isQuizTopic] — 있으면 quiz_topic · 판의 질문 수 계산을 기다리지 않는다) → 저장. 거절은 기록 저장소에 닿지 않는다(방문자를 만들지 않는다).
     * 새 방문자는 퀴즈의 첫 답과 같은 분당 상한([newVisitorLimit])을 함께 쓴다 — 넘으면 저장하지 않고 not_saved_reason 으로 답한다(퀴즈의 첫 답과 같은 꼴)
     */
    fun markReading(requestId: String, presentedToken: String?, topicValue: String?, read: Boolean?): LearningOutcome<ReadingResult> {
        val topic = topicValue?.takeIf(::isWellFormedTopic)
        if (topic == null || read == null) {
            requestLog.log(requestId, "learning reading rejected(invalid_request) topic length=${topicValue?.length} read=${read ?: "-"}", "warning")
            return LearningOutcome.Rejected(LearningRejection.INVALID_REQUEST)
        }
        val found = try {
            layout(requestId).topics.firstOrNull { it.path == topic }
        } catch (failure: ContentUnavailable) {
            return contentFailure(requestId, "reading", failure)
        }
        if (found == null) {
            requestLog.log(requestId, "learning reading rejected(not_found) topic=${loggable(topic)} length=${topic.length}", "warning")
            return LearningOutcome.Rejected(LearningRejection.NOT_FOUND)
        }
        if (found.quiz) {
            requestLog.log(requestId, "learning reading rejected(quiz_topic) topic=${loggable(topic)}", "warning")
            return LearningOutcome.Rejected(LearningRejection.QUIZ_TOPIC)
        }
        val (admitNewVisitor, releaseNewVisitor) = newVisitorLimit.forRequest()
        return when (val outcome = progress.markReading(requestId, presentedToken, topic, read, admitNewVisitor, releaseNewVisitor)) {
            is ReadingOutcome.Saved -> LearningOutcome.Done(ReadingResult(topic, outcome.read, outcome.markedAt, outcome.cookieToken, null))
            is ReadingOutcome.Unchanged -> LearningOutcome.Done(ReadingResult(topic, outcome.read, outcome.markedAt, null, null))
            ReadingOutcome.NewVisitorRateLimited -> LearningOutcome.Done(ReadingResult(topic, read, null, null, NotSavedReason.NEW_VISITOR_RATE_LIMITED))
            ReadingOutcome.DailyLimitReached -> LearningOutcome.Rejected(LearningRejection.DAILY_LIMIT)
            ReadingOutcome.StorageUnavailable -> LearningOutcome.Rejected(LearningRejection.STORAGE_UNAVAILABLE)
        }
    }
}
