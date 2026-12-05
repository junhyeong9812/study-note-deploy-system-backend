package xyz.junproject.backend.learning.usecase

import xyz.junproject.backend.content.domain.PathGuard
import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.learning.domain.LearningPlan
import xyz.junproject.backend.learning.domain.PlanGroup
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.progress.usecase.AttemptSummary
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.progress.usecase.VisitorRead
import xyz.junproject.backend.quiz.domain.QuizQuestion
import xyz.junproject.backend.quiz.domain.QuizSplitResult
import xyz.junproject.backend.quiz.domain.QuizSplitter
import xyz.junproject.backend.quiz.usecase.ProgressLoad
import xyz.junproject.backend.quiz.usecase.QuizService
import xyz.junproject.backend.shared.infra.RequestLog
import java.io.FileNotFoundException
import java.time.Duration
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

/** 주제 하나 — 경로 · 이름 · 상태 · 수만(글의 본문은 싣지 않는다). 퀴즈가 없으면 수는 모두 0 */
data class TopicProgress(
    val topic: String,
    val name: String,
    val state: TopicState,
    val questionsTotal: Int,
    val questionsAnswered: Int,
    val questionsCorrect: Int,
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

/**
 * 학습 경로와 진행의 조회(⑩ S4 조각 1) — `GET /api/learning/paths` · `GET /api/learning/path?id=`.
 * 경로 = 설정([LearningPlan])의 cs 영역 가운데 지금 판의 트리에 있는 것, 주제 = 영역 바로 아래의 주제 폴더(트리의 이름순).
 * 진행은 저장하지 않고 시도 · 채점에서 계산한다 — 기록은 [StudyProgressService] 로만 읽고 쓰지 않는다(방문자도 만들지 않는다).
 * 주제의 질문은 트리의 판(SHA)으로 읽어 그 판에 한 번만 계산한다 — 한 계산은 git 읽기를 [CONCURRENT_READS] 개까지 함께 띄운다.
 */
class LearningPathService(
    private val plan: LearningPlan,
    private val treeService: TreeService,
    private val notes: NoteSourcePort,
    private val progress: StudyProgressService,
    private val requestLog: RequestLog,
    /** 한 요청이 읽는 시도 줄 수의 상한 — 넘으면 최근 것부터(복습 목록과 같은 규칙) */
    private val attemptReadLimit: Int = ATTEMPT_READ_LIMIT,
    /** 판 하나의 계산을 기다리는 상한 — 넘으면 503 content_unavailable(계산은 이어 돌고 다음 요청이 그 결과를 쓴다) */
    private val computeWait: Duration = COMPUTE_WAIT,
) : AutoCloseable {
    companion object {
        /** 한 계산이 함께 띄우는 git 읽기의 수 */
        const val CONCURRENT_READS = 4
        const val ATTEMPT_READ_LIMIT = 5_000
        val COMPUTE_WAIT: Duration = Duration.ofSeconds(20)
        /** 경로 id 의 길이 상한 */
        const val ID_MAX_CHARS = 256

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

    /** 판 하나의 계산 — 주제 → 질문 목록(null 이면 퀴즈 없음). 같은 판의 계산이 돌고 있으면 뒤에 온 요청은 그 결과를 기다린다 */
    private class Calculation(val sha: String, val questions: CompletableFuture<Map<String, List<QuizQuestion>?>>)

    private val calculationLock = Any()

    /** 기억은 판 하나뿐 — 판이 바뀌면 통째로 바꾼다(옛 판이 메모리에 쌓이지 않는다). 실패한 계산은 기억하지 않는다 */
    @Volatile private var remembered: Calculation? = null

    /** 트리에 없는 영역의 WARN 을 남긴 판 — 판마다 한 번 */
    @Volatile private var warnedSha: String? = null

    /** 지금 판의 경로 — 묶음과 그 안의 (경로 id, 영역 이름, 주제 경로들). 경로가 하나도 남지 않은 묶음은 뺀다 */
    private class Layout(val sha: String, val groups: List<Pair<PlanGroup, List<AreaTopics>>>) {
        val topics: List<String> get() = groups.flatMap { (_, areas) -> areas.flatMap { it.topics } }
    }

    private class AreaTopics(val id: String, val name: String, val topics: List<String>)

    private fun layout(requestId: String): Layout {
        val cached = try {
            treeService.get(requestId)
        } catch (error: Exception) {
            throw ContentUnavailable(error)
        }
        val root = cached.tree.children.firstOrNull { it.name == LearningPlan.ROOT }
        val missing = mutableListOf<String>()
        val groups = plan.groups.map { group ->
            group to group.areas.mapNotNull { area ->
                val node = root?.children?.firstOrNull { it.name == area }
                if (node == null) {
                    missing += area
                    null
                } else {
                    AreaTopics(plan.pathIdOf(area), area, node.children.filter { it.isSubject }.map { it.path })
                }
            }
        }.filter { (_, areas) -> areas.isNotEmpty() }
        if (missing.isNotEmpty() && warnedSha != cached.commitSha) {
            warnedSha = cached.commitSha
            requestLog.log(requestId, "learning paths left out areas missing from tree sha=${cached.commitSha} areas=${missing.joinToString(",")}", "warning")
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

    private fun startCalculation(sha: String, topics: List<String>): Calculation {
        val reads = topics.map { topic -> CompletableFuture.supplyAsync({ topic to questionsAt(sha, topic) }, readers) }
        val all = CompletableFuture.allOf(*reads.toTypedArray()).thenApply { reads.associate { it.join() } }
        return Calculation(sha, all)
    }

    /**
     * 그 판의 주제별 질문 — 기억한 것이 있으면 그것, 같은 판의 계산이 돌고 있으면 그것을 기다리고, 없으면 새로 센다.
     * 기다림은 [computeWait] 까지. 실패 · 시간 초과는 [ContentUnavailable]
     */
    private fun questionsOf(layout: Layout): Map<String, List<QuizQuestion>?> {
        val calculation = try {
            synchronized(calculationLock) {
                remembered?.takeIf { it.sha == layout.sha && !it.questions.isCompletedExceptionally }
                    ?: startCalculation(layout.sha, layout.topics).also { remembered = it }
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

    /** 이 방문자의 시도 — 최근 [attemptReadLimit] 줄까지(한 줄 더 읽어 잘렸는지 안다). 잘려도 진행은 loaded 그대로, WARN 한 줄 */
    private fun attemptsOf(requestId: String, presentedToken: String?): Pair<ProgressLoad, List<AttemptSummary>> =
        when (val read = progress.recentAttempts(requestId, presentedToken, attemptReadLimit + 1)) {
            is VisitorRead.Read -> {
                // 잘려 빠지는 시도는 남은 것보다 모두 옛것이다 — 남은 것에서 고른 "가장 최근에 채점된 시도"는 실제로도 가장 최근이라
                // 잘림은 끝낸 주제를 끝내지 않은 것으로 볼 수는 있어도(덜 셈) 끝내지 않은 주제를 끝냈다고 하지는 않는다
                if (read.value.size > attemptReadLimit) {
                    requestLog.log(requestId, "learning paths attempts truncated limit=$attemptReadLimit", "warning")
                }
                ProgressLoad.LOADED to read.value.takeLast(attemptReadLimit)
            }
            VisitorRead.NoVisitor -> ProgressLoad.NONE to emptyList()
            VisitorRead.StorageUnavailable -> ProgressLoad.UNAVAILABLE to emptyList()
        }

    /**
     * 주제 하나의 상태 — 지금 판의 질문마다 지금 질문의 시도([QuizService.isCurrentAttempt] — 같은 번호 · 같은 해시)만 본다.
     * 답함 = 그 시도가 있음, 맞음 = 그 가운데 가장 최근에 채점된 시도가 맞음. completed = 모든 질문이 맞음, in_progress = 답한 질문이 있음
     */
    private fun topicProgress(topic: String, questions: List<QuizQuestion>?, topicAttempts: List<AttemptSummary>): TopicProgress {
        val name = topic.substringAfterLast('/')
        if (questions == null) return TopicProgress(topic, name, TopicState.NO_QUIZ, 0, 0, 0)
        var answered = 0
        var correct = 0
        questions.forEach { question ->
            val current = topicAttempts.filter { QuizService.isCurrentAttempt(question, it) }
            if (current.isNotEmpty()) answered += 1
            if (current.filter { it.grade != null }.maxByOrNull { it.submittedAt }?.grade == Grade.CORRECT) correct += 1
        }
        val state = when {
            questions.isNotEmpty() && correct == questions.size -> TopicState.COMPLETED
            answered > 0 -> TopicState.IN_PROGRESS
            else -> TopicState.NOT_STARTED
        }
        return TopicProgress(topic, name, state, questions.size, answered, correct)
    }

    private fun pathProgress(area: AreaTopics, questions: Map<String, List<QuizQuestion>?>, byTopic: Map<String, List<AttemptSummary>>) =
        PathProgress(area.id, area.name, area.topics.map { topic -> topicProgress(topic, questions[topic], byTopic[topic].orEmpty()) })

    /**
     * 이어서 공부 — 가장 최근에 시도한(옛 판의 시도여도) 주제가 속한 경로의 다음 주제. 그 경로가 다 끝났으면 설정의 차례에서 그 뒤로 가며
     * 다음 주제가 있는 첫 경로(병행 묶음 — Part 0 — 의 경로는 뒤따라가는 후보가 아니다). 경로 밖의 주제 · 끝까지 없음 · 기록 없음은 null
     */
    private fun resumeOf(groups: List<GroupProgress>, attempts: List<AttemptSummary>): Resume? {
        val latest = attempts.maxByOrNull { it.submittedAt } ?: return null
        val ordered = groups.flatMap { group -> group.paths.map { path -> group to path } }
        val start = ordered.indexOfFirst { (_, path) -> latest.topicPath.startsWith("${path.id}/") }
        if (start < 0) return null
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
            layout(requestId).let { layout -> layout to questionsOf(layout) }
        } catch (failure: ContentUnavailable) {
            return contentFailure(requestId, "paths", failure)
        }
        val (load, attempts) = attemptsOf(requestId, presentedToken)
        val byTopic = attempts.groupBy { it.topicPath }
        val groups = layout.groups.map { (group, areas) ->
            GroupProgress(group.id, group.title, group.parallel, areas.map { area -> pathProgress(area, questions, byTopic) })
        }
        val resume = resumeOf(groups, attempts)
        requestLog.log(requestId, "learning paths progress=${load.name.lowercase()} paths=${groups.sumOf { it.paths.size }} " +
            "topics=${layout.topics.size} resume=${resume?.pathId ?: "-"}")
        return LearningOutcome.Done(PathList(load, layout.sha, resume, groups))
    }

    /** 경로 하나 — 주제 목록과 주제마다의 상태 · 수. id 의 꼴이 틀리면 invalid_request, 지금의 경로가 아니면 not_found */
    fun path(requestId: String, presentedToken: String?, idValue: String?): LearningOutcome<PathDetail> {
        val id = idValue?.takeIf(::isWellFormedId) ?: run {
            requestLog.log(requestId, "learning path rejected(invalid_request) id", "warning")
            return LearningOutcome.Rejected(LearningRejection.INVALID_REQUEST)
        }
        val (layout, area) = try {
            layout(requestId).let { layout -> layout to layout.groups.flatMap { it.second }.firstOrNull { it.id == id } }
        } catch (failure: ContentUnavailable) {
            return contentFailure(requestId, "path", failure)
        }
        if (area == null) {
            requestLog.log(requestId, "learning path rejected(not_found) id=$id", "warning")
            return LearningOutcome.Rejected(LearningRejection.NOT_FOUND)
        }
        val questions = try {
            questionsOf(layout)
        } catch (failure: ContentUnavailable) {
            return contentFailure(requestId, "path", failure)
        }
        val (load, attempts) = attemptsOf(requestId, presentedToken)
        val path = pathProgress(area, questions, attempts.groupBy { it.topicPath })
        requestLog.log(requestId, "learning path id=$id progress=${load.name.lowercase()} topics=${path.topics.size}")
        return LearningOutcome.Done(PathDetail(load, layout.sha, path))
    }
}
