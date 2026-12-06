package xyz.junproject.backend.learning.usecase

import xyz.junproject.backend.content.domain.PathGuard
import xyz.junproject.backend.content.domain.TreeBuilder
import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.learning.domain.LearningPlan
import xyz.junproject.backend.learning.domain.PlanGroup
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.progress.domain.ReviewSchedule
import xyz.junproject.backend.progress.usecase.QuestionAttempts
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.progress.usecase.VisitorRead
import xyz.junproject.backend.quiz.domain.QuizQuestion
import xyz.junproject.backend.quiz.domain.QuizSplitResult
import xyz.junproject.backend.quiz.domain.QuizSplitter
import xyz.junproject.backend.quiz.usecase.ProgressLoad
import xyz.junproject.backend.quiz.usecase.QuizService
import xyz.junproject.backend.shared.infra.RequestLog
import java.io.FileNotFoundException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** 학습 경로가 거절하는 까닭 — 컨트롤러가 응답의 상태와 code(이름의 소문자)로 옮긴다 */
enum class LearningRejection { INVALID_REQUEST, NOT_FOUND, CONTENT_UNAVAILABLE }

sealed interface LearningOutcome<out T> {
    data class Done<T>(val value: T) : LearningOutcome<T>
    data class Rejected(val reason: LearningRejection) : LearningOutcome<Nothing>
}

/** 주제의 상태 — 저장하지 않고 시도 · 채점에서 계산한다 */
enum class TopicState { COMPLETED, IN_PROGRESS, NOT_STARTED, NO_QUIZ }

/**
 * 주제 하나 — 경로 · 이름 · 상태 · 수만(글의 본문은 싣지 않는다). 퀴즈가 없으면 수는 모두 0. [name] 은 영역에서부터의 상대 경로
 * (영역 바로 아래의 주제는 폴더 이름). [completedAt] = 끝낸 시각 — 히스토리의 계산에서 completed 일 때만(경로 조회에서는 늘 null),
 * 지금 판의 질문마다 "가장 나중에 낸 채점된 시도"의 낸 시각 가운데 가장 늦은 것(응답에는 히스토리의 끝낸 날로만 나간다)
 */
data class TopicProgress(
    val topic: String,
    val name: String,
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

data class GroupProgress(val id: String, val title: String, val parallel: Boolean, val paths: List<PathProgress>)

/** 이어서 공부 — 그 경로의 다음 주제 */
data class Resume(val pathId: String, val topic: TopicProgress)

data class PathList(val progress: ProgressLoad, val contentSha: String, val resume: Resume?, val groups: List<GroupProgress>)

data class PathDetail(val progress: ProgressLoad, val contentSha: String, val path: PathProgress)

/** 그날 시도한 주제 하나 — [name] 은 주제 폴더의 이름(경로 밖의 주제도 싣는다) */
data class TopicDay(val topic: String, val name: String, val answered: Int, val correct: Int)

/** 한국 날짜 하루 — 낸 시도의 수 · 그 가운데 맞음의 수 · 시도한 주제 · 그날 끝낸 경로 안의 주제 */
data class HistoryDay(val date: LocalDate, val answered: Int, val correct: Int, val topics: List<TopicDay>, val completed: List<TopicProgress>)

/** 진행의 히스토리 — [currentPath] = 이어서 공부의 경로(없으면 null), [visitorLabel] = 방문자 표시(방문자의 기록을 읽었을 때만) */
data class LearningHistory(
    val progress: ProgressLoad,
    val today: LocalDate,
    val visitorLabel: String?,
    val currentPath: PathProgress?,
    val days: List<HistoryDay>,
)

/**
 * 학습 경로와 진행의 조회(⑩ S4 조각 1 · 1b) — `GET /api/learning/paths` · `GET /api/learning/path?id=` · `GET /api/learning/history?days=`.
 * 경로 = 설정([LearningPlan])의 cs 영역 가운데 지금 판의 트리에 있는 것, 주제 = 영역 아래의 주제 폴더 — 묶음 폴더(아래에 폴더가 있는 폴더)는
 * 끝까지 펼쳐 그 안의 주제를 넣는다. 차례는 주제 경로 글자의 이름순.
 * 진행은 저장하지 않고 시도 · 채점에서 계산한다 — 기록은 [StudyProgressService] 로만 읽고 쓰지 않는다(방문자도 만들지 않는다).
 * 주제의 질문은 트리의 판(SHA)으로 읽어 그 판에 한 번만 계산한다 — 한 계산은 git 읽기를 [CONCURRENT_READS] 개까지 함께 띄운다.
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
) : AutoCloseable {
    companion object {
        /** 한 계산이 함께 띄우는 git 읽기의 수 */
        const val CONCURRENT_READS = 4
        /** 접은 줄은 푼 질문(주제 · 번호 · 해시)의 수라 글 저장소의 질문 수(약 6,600)에 묶인다 — 이것은 안전선이다 */
        const val QUESTION_READ_LIMIT = 50_000
        /** 거절한 id 를 로그에 남기는 길이 */
        const val LOGGED_ID_CHARS = 100
        val FAILURE_HOLD: Duration = Duration.ofSeconds(5)
        val COMPUTE_WAIT: Duration = Duration.ofSeconds(20)
        /** 경로 id 의 길이 상한 */
        const val ID_MAX_CHARS = 256
        /** 히스토리의 기간(오늘을 포함한 날 수) — 없으면 [HISTORY_DAYS_MAX] */
        const val HISTORY_DAYS_MIN = 1
        const val HISTORY_DAYS_MAX = 84
        private val HISTORY_DAYS_FORM = Regex("[0-9]{1,3}")

        /** 경로 id 의 꼴 — 폴더 경로로 보고 그 안의 글 경로로 [PathGuard] 의 검증을 거친다(`..` · `.` · 빈 마디 · `/` 로 시작 · `.git`) */
        fun isWellFormedId(value: String): Boolean =
            value.length <= ID_MAX_CHARS && value.none(Char::isISOControl) && PathGuard.isSafeMarkdownPath("$value/README.md")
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

    /** 트리에 없는 영역 · 끼울 자리가 없는 묶음의 WARN 을 남긴 판 — 판마다 한 번 */
    @Volatile private var warnedSha: String? = null

    /** 지금 판의 경로 — 묶음과 그 안의 (경로 id, 영역 이름, 주제들). 경로가 하나도 남지 않은 묶음은 뺀다 */
    private class Layout(val sha: String, val groups: List<Pair<PlanGroup, List<AreaTopics>>>) {
        val topics: List<String> get() = groups.flatMap { (_, areas) -> areas.flatMap { area -> area.topics.map { it.path } } }
    }

    /** 경로 안의 주제 하나 — [name] 은 영역에서부터의 상대 경로 */
    private class AreaTopic(val path: String, val name: String)

    private class AreaTopics(val id: String, val name: String, val topics: List<AreaTopic>)

    /**
     * 숨김(실습 폴더 · [PathGuard.isHidden])을 뺀 아래 폴더 — 트리의 입력이 거르지 못해도 실습 폴더는 주제도 묶음도 아니다.
     * 끝의 `/` 는 폴더 경로를 글 경로처럼 보게 한다(숨김의 판정은 마지막 조각을 파일 이름으로 떼어 낸다)
     */
    private fun visibleChildren(node: TreeBuilder.Node): List<TreeBuilder.Node> = node.children.filterNot { PathGuard.isHidden("${it.path}/") }

    /** 주제 = 글이 있고 (숨김을 뺀) 아래 폴더가 없는 폴더 */
    private fun isTopic(node: TreeBuilder.Node): Boolean = node.docs.isNotEmpty() && visibleChildren(node).isEmpty()

    /** 묶음 폴더 아래의 주제 — 끝까지 펼치고 주제 경로 글자의 이름순(트리를 차례로 밟으면 `a/x` 가 `a-b` 앞에 온다) */
    private fun topicsUnder(bundle: TreeBuilder.Node): List<String> {
        fun collect(node: TreeBuilder.Node): List<String> = visibleChildren(node).flatMap { child -> if (isTopic(child)) listOf(child.path) else collect(child) }
        return collect(bundle).sorted()
    }

    /**
     * 영역의 주제 — 바로 아래의 주제는 이름순, 설정([LearningPlan.bundlesAfter])에 자리가 적힌 묶음은 그 주제 바로 뒤에 묶음 안의 주제를 끼운다.
     * 설정에 없는 묶음과 가리키는 주제가 트리에 없는 묶음은 맨 뒤에 묶음 이름순(뒤의 것은 [misplaced] 에 적어 WARN 한다)
     */
    private fun areaTopics(area: TreeBuilder.Node, misplaced: MutableList<String>): List<AreaTopic> {
        val places = plan.bundlesAfter(area.name)
        val (direct, bundles) = visibleChildren(area).partition(::isTopic)
        val directNames = direct.map { it.name }.toSet()
        val inserted = mutableMapOf<String, MutableList<TreeBuilder.Node>>()
        val tail = mutableListOf<TreeBuilder.Node>()
        bundles.forEach { bundle ->
            val place = places[bundle.name]
            if (place != null && place in directNames) {
                inserted.getOrPut(place) { mutableListOf() } += bundle
            } else {
                if (place != null) misplaced += "${area.name}/${bundle.name}->$place"
                tail += bundle
            }
        }
        val paths = direct.flatMap { topic -> listOf(topic.path) + inserted[topic.name].orEmpty().flatMap(::topicsUnder) } + tail.flatMap(::topicsUnder)
        return paths.map { path -> AreaTopic(path, path.removePrefix("${area.path}/")) }
    }

    private fun layout(requestId: String): Layout {
        val cached = try {
            treeService.get(requestId)
        } catch (error: Exception) {
            throw ContentUnavailable(error)
        }
        val root = cached.tree.children.firstOrNull { it.name == LearningPlan.ROOT }
        val missing = mutableListOf<String>()
        val misplaced = mutableListOf<String>()
        val groups = plan.groups.map { group ->
            group to group.areas.mapNotNull { area ->
                val node = root?.children?.firstOrNull { it.name == area }
                if (node == null) {
                    missing += area
                    null
                } else {
                    AreaTopics(plan.pathIdOf(area), area, areaTopics(node, misplaced))
                }
            }
        }.filter { (_, areas) -> areas.isNotEmpty() }
        if ((missing.isNotEmpty() || misplaced.isNotEmpty()) && warnedSha != cached.commitSha) {
            warnedSha = cached.commitSha
            if (missing.isNotEmpty()) {
                requestLog.log(requestId, "learning paths left out areas missing from tree sha=${cached.commitSha} areas=${missing.joinToString(",")}", "warning")
            }
            if (misplaced.isNotEmpty()) {
                requestLog.log(requestId, "learning paths bundle put at the end — the topic it follows is missing sha=${cached.commitSha} " +
                    "bundles=${misplaced.joinToString(",")}", "warning")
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
        val questions = readAt(sha, "$topic/1-question.md") ?: return null
        return (QuizSplitter.split(questions, readAt(sha, "$topic/3-answer.md") ?: "") as? QuizSplitResult.Split)?.questions
    }

    private fun startCalculation(requestId: String, sha: String, topics: List<String>): Calculation {
        val calculation = Calculation(sha)
        val reads = topics.map { topic -> CompletableFuture.supplyAsync({ topic to questionsAt(sha, topic) }, readers) }
        // 실패를 쥐는 시각은 기다리는 요청이 실패를 보기 전에 적힌다(whenComplete 가 돌려준 것이 그 뒤에 끝난다)
        calculation.questions = CompletableFuture.allOf(*reads.toTypedArray()).thenApply { reads.associate { it.join() } }
            .whenComplete { _, failure ->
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
                remembered?.takeIf { usable(it, layout.sha) } ?: startCalculation(requestId, layout.sha, layout.topics).also { started ->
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

    /**
     * 이 방문자의 시도를 질문 하나(주제 · 번호 · 해시)로 접어 읽는다 — 줄 수가 시도의 수가 아니라 푼 질문의 수라 상한이 걸리지 않는다.
     * 그래도 [questionReadLimit] 을 넘으면(한 줄 더 읽어 안다) 진행을 숨긴다(unavailable · WARN) — 잘린 기록으로 틀린 진행을 보이지 않는다
     */
    private fun questionAttemptsOf(requestId: String, presentedToken: String?): Pair<ProgressLoad, List<QuestionAttempts>> =
        when (val read = progress.questionAttempts(requestId, presentedToken, questionReadLimit + 1)) {
            is VisitorRead.Read -> if (overQuestionReadLimit(requestId, "paths", read.value.size)) ProgressLoad.UNAVAILABLE to emptyList() else ProgressLoad.LOADED to read.value
            VisitorRead.NoVisitor -> ProgressLoad.NONE to emptyList()
            VisitorRead.StorageUnavailable -> ProgressLoad.UNAVAILABLE to emptyList()
        }

    private fun overQuestionReadLimit(requestId: String, action: String, rowCount: Int): Boolean {
        if (rowCount <= questionReadLimit) return false
        requestLog.log(requestId, "learning $action question attempts over limit=$questionReadLimit — progress hidden", "warning")
        return true
    }

    /**
     * 주제 하나의 상태 — 지금 판의 질문마다 지금 질문의 접은 줄([QuizService.isCurrentAttempt] — 같은 번호 · 같은 해시)만 본다.
     * 답함 = 그 줄이 있음, 맞음 = 그 줄의 마지막 채점(채점된 시도 가운데 가장 나중에 낸 것)이 맞음.
     * completed = 모든 질문이 맞음, in_progress = 답한 질문이 있음
     */
    private fun topicProgress(
        topic: AreaTopic,
        questions: List<QuizQuestion>?,
        topicRows: List<QuestionAttempts>,
        gradedSubmittedAt: Map<QuestionAttempts, Instant?>,
    ): TopicProgress {
        if (questions == null) return TopicProgress(topic.path, topic.name, TopicState.NO_QUIZ, 0, 0, 0)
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
        return TopicProgress(topic.path, topic.name, state, questions.size, answered, correct, latestCorrect.takeIf { state == TopicState.COMPLETED })
    }

    private fun pathProgress(
        area: AreaTopics,
        questions: Map<String, List<QuizQuestion>?>,
        byTopic: Map<String, List<QuestionAttempts>>,
        gradedSubmittedAt: Map<QuestionAttempts, Instant?> = emptyMap(),
    ) = PathProgress(area.id, area.name, area.topics.map { topic ->
        topicProgress(topic, questions[topic.path], byTopic[topic.path].orEmpty(), gradedSubmittedAt)
    })

    /** 경로의 진행 — [gradedSubmittedAt](접은 줄 → 마지막 채점된 시도의 낸 시각)을 주면 끝낸 시각도 센다 */
    private fun groupsOf(
        layout: Layout,
        questions: Map<String, List<QuizQuestion>?>,
        rows: List<QuestionAttempts>,
        gradedSubmittedAt: Map<QuestionAttempts, Instant?> = emptyMap(),
    ): List<GroupProgress> {
        val byTopic = rows.groupBy { it.topicPath }
        return layout.groups.map { (group, areas) ->
            GroupProgress(group.id, group.title, group.parallel, areas.map { area -> pathProgress(area, questions, byTopic, gradedSubmittedAt) })
        }
    }

    /**
     * 이어서 공부 — 경로 안의 주제(묶음 폴더 안의 주제 포함) 가운데 가장 최근에 시도한(옛 판의 시도여도) 주제가 속한 경로의 다음 주제.
     * 경로 밖(playground · 옛 컬렉션)의 시도는 건너뛴다. 그 경로가 다 끝났으면 설정의 차례에서 그 뒤로 가며 다음 주제가 있는 첫 경로
     * (병행 묶음 — Part 0 — 의 경로는 뒤따라가는 후보가 아니다). 경로 안의 기록이 없거나 뒤따를 미완료 경로가 없으면 null
     */
    private fun resumeOf(groups: List<GroupProgress>, rows: List<QuestionAttempts>): Resume? {
        val ordered = groups.flatMap { group -> group.paths.map { path -> group to path } }
        val pathOfTopic = ordered.flatMap { (_, path) -> path.topics.map { it.topic to path.id } }.toMap()
        val latest = rows.filter { it.topicPath in pathOfTopic }.maxByOrNull { it.lastSubmittedAt } ?: return null
        val start = ordered.indexOfFirst { (_, path) -> path.id == pathOfTopic.getValue(latest.topicPath) }
        ordered[start].second.let { path -> path.nextTopic?.let { return Resume(path.id, it) } }
        return ordered.drop(start + 1).firstNotNullOfOrNull { (group, path) ->
            path.nextTopic?.takeIf { !group.parallel }?.let { Resume(path.id, it) }
        }
    }

    private fun contentFailure(requestId: String, action: String, failure: ContentUnavailable): LearningOutcome.Rejected {
        requestLog.log(requestId, "learning $action content unavailable: ${failure.cause?.javaClass?.simpleName}", "error")
        return LearningOutcome.Rejected(LearningRejection.CONTENT_UNAVAILABLE)
    }

    /** 경로 목록 — 묶음(Part) → 경로의 수 · 다음 주제, 그리고 이어서 공부 */
    fun paths(requestId: String, presentedToken: String?): LearningOutcome<PathList> {
        val (layout, questions) = try {
            layout(requestId).let { layout -> layout to questionsOf(requestId, layout) }
        } catch (failure: ContentUnavailable) {
            return contentFailure(requestId, "paths", failure)
        }
        val (load, rows) = questionAttemptsOf(requestId, presentedToken)
        val groups = groupsOf(layout, questions, rows)
        val resume = resumeOf(groups, rows)
        requestLog.log(requestId, "learning paths progress=${load.name.lowercase()} paths=${groups.sumOf { it.paths.size }} " +
            "topics=${layout.topics.size} resume=${resume?.pathId ?: "-"}")
        return LearningOutcome.Done(PathList(load, layout.sha, resume, groups))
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
            // 꼴을 통과한 id(제어 문자 없음)라도 앞 [LOGGED_ID_CHARS] 자만 남긴다
            requestLog.log(requestId, "learning path rejected(not_found) id=${id.take(LOGGED_ID_CHARS)} length=${id.length}", "warning")
            return LearningOutcome.Rejected(LearningRejection.NOT_FOUND)
        }
        val questions = try {
            questionsOf(requestId, layout)
        } catch (failure: ContentUnavailable) {
            return contentFailure(requestId, "path", failure)
        }
        val (load, rows) = questionAttemptsOf(requestId, presentedToken)
        val path = pathProgress(area, questions, rows.groupBy { it.topicPath })
        requestLog.log(requestId, "learning path id=$id progress=${load.name.lowercase()} topics=${path.topics.size}")
        return LearningOutcome.Done(PathDetail(load, layout.sha, path))
    }

    /**
     * 진행의 히스토리 — 오늘(한국 날짜)을 포함한 [daysValue] 일(없으면 [HISTORY_DAYS_MAX])의 날짜별 낸 수 · 맞은 수 · 시도한 주제 · 그날 끝낸 경로 안의 주제,
     * 그리고 이어서 공부의 경로. [daysValue] 가 [HISTORY_DAYS_MIN] ~ [HISTORY_DAYS_MAX] 의 정수 글자가 아니면 invalid_request.
     * 방문자의 기록을 먼저 읽는다(식별은 한 번) — 방문자가 아니거나 기록을 읽지 못하면 글의 계산을 시작하지도 기다리지도 않는다.
     * 글의 계산이 실패하면 날짜별 수는 그대로 내고 끝낸 주제 · 지금의 경로는 비운다(WARN). 끝낸 날 = 지금 completed 인 주제의
     * [TopicProgress.completedAt] 의 한국 날짜 — 시도가 있는 날(기간 안)에만 실린다
     */
    fun history(requestId: String, presentedToken: String?, daysValue: String?): LearningOutcome<LearningHistory> {
        val days = if (daysValue == null) HISTORY_DAYS_MAX else daysValue.takeIf(HISTORY_DAYS_FORM::matches)?.toInt()?.takeIf { it in HISTORY_DAYS_MIN..HISTORY_DAYS_MAX }
        if (days == null) {
            requestLog.log(requestId, "learning history rejected(invalid_request) days length=${daysValue?.length}", "warning")
            return LearningOutcome.Rejected(LearningRejection.INVALID_REQUEST)
        }
        val today = ReviewSchedule.dateOf(clock.instant())
        val firstDay = today.minusDays(days - 1L)
        val read = progress.learningHistory(requestId, presentedToken, questionReadLimit + 1,
            firstDay.atStartOfDay(ReviewSchedule.ZONE).toInstant(), today.plusDays(1).atStartOfDay(ReviewSchedule.ZONE).toInstant())
        val records = (read as? VisitorRead.Read)?.value?.takeUnless { value -> overQuestionReadLimit(requestId, "history", value.questions.size) }
        if (records == null) {
            val load = if (read == VisitorRead.NoVisitor) ProgressLoad.NONE else ProgressLoad.UNAVAILABLE
            requestLog.log(requestId, "learning history progress=${load.name.lowercase()} days=$days")
            return LearningOutcome.Done(LearningHistory(load, today, null, null, emptyList()))
        }
        val content = try {
            layout(requestId).let { layout -> layout to questionsOf(requestId, layout) }
        } catch (failure: ContentUnavailable) {
            requestLog.log(requestId, "learning history content unavailable — days without completed topics: ${failure.cause?.javaClass?.simpleName}", "warning")
            null
        }
        val groups = content?.let { (layout, questions) ->
            groupsOf(layout, questions, records.questions.map { it.question }, records.questions.associate { it.question to it.lastGradedSubmittedAt })
        }
        val currentPath = groups?.let { resumeOf(it, records.questions.map { row -> row.question }) }
            ?.let { found -> groups.flatMap { it.paths }.first { it.id == found.pathId } }
        val completedByDay = groups.orEmpty().flatMap { group -> group.paths.flatMap { it.topics } }
            .filter { it.completedAt != null }
            .sortedBy { it.completedAt }
            .groupBy { ReviewSchedule.dateOf(it.completedAt!!) }
        val historyDays = records.days.groupBy { it.day }.toSortedMap(Comparator.reverseOrder()).map { (date, dayRows) ->
            HistoryDay(
                date = date,
                answered = dayRows.sumOf { it.answered },
                correct = dayRows.sumOf { it.correct },
                topics = dayRows.map { TopicDay(it.topicPath, it.topicPath.substringAfterLast('/'), it.answered, it.correct) }
                    .sortedWith(compareByDescending<TopicDay> { it.answered }.thenBy { it.topic }),
                completed = completedByDay[date].orEmpty(),
            )
        }
        requestLog.log(requestId, "learning history progress=loaded days=$days attempt_days=${historyDays.size} " +
            "completed=${historyDays.sumOf { it.completed.size }} current_path=${currentPath?.id ?: "-"} content=${if (content == null) "unavailable" else "loaded"}")
        return LearningOutcome.Done(LearningHistory(ProgressLoad.LOADED, today, records.visitorLabel, currentPath, historyDays))
    }
}
