package xyz.junproject.backend.learning.api

import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.CookieValue
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import xyz.junproject.backend.learning.usecase.LearningOutcome
import xyz.junproject.backend.learning.usecase.LearningPathService
import xyz.junproject.backend.learning.usecase.LearningRejection
import xyz.junproject.backend.learning.usecase.PathProgress
import xyz.junproject.backend.learning.usecase.TopicProgress
import xyz.junproject.backend.progress.api.VisitorCookie
import xyz.junproject.backend.shared.api.Envelope
import xyz.junproject.backend.shared.infra.RequestLog

/**
 * 학습 경로 `/api/learning/…`(⑩ S4 조각 1 · 1b). 모든 응답(거절 포함)에 `Cache-Control: no-store`.
 * 쿠키 `study_visitor` 는 읽기만 한다 — 어느 응답에도 `Set-Cookie` 가 없다. 글의 본문은 싣지 않는다(주제의 경로 · 이름 · 상태 · 수만)
 */
@RestController
@RequestMapping("/api/learning")
class LearningController(
    private val learningPathService: LearningPathService,
    private val requestLog: RequestLog,
) {
    private fun statusOf(reason: LearningRejection): HttpStatus = when (reason) {
        LearningRejection.INVALID_REQUEST -> HttpStatus.UNPROCESSABLE_ENTITY
        LearningRejection.NOT_FOUND -> HttpStatus.NOT_FOUND
        LearningRejection.CONTENT_UNAVAILABLE -> HttpStatus.SERVICE_UNAVAILABLE
    }

    private fun <T> respond(outcome: LearningOutcome<T>, body: (T) -> Map<String, Any?>): ResponseEntity<Map<String, Any?>> = when (outcome) {
        is LearningOutcome.Done -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Envelope.ok(body(outcome.value)))
        is LearningOutcome.Rejected -> ResponseEntity.status(statusOf(outcome.reason)).cacheControl(CacheControl.noStore())
            .body(Envelope.fail(outcome.reason.name.lowercase()))
    }

    private fun nextTopicJson(topic: TopicProgress?): Map<String, Any?>? = topic?.let { mapOf("topic" to it.topic, "name" to it.name) }

    private fun pathSummaryJson(path: PathProgress): Map<String, Any?> = mapOf(
        "id" to path.id, "name" to path.name, "topics_total" to path.topics.size,
        "topics_completed" to path.topicsCompleted, "topics_started" to path.topicsStarted,
        "next_topic" to nextTopicJson(path.nextTopic),
    )

    private fun topicJson(topic: TopicProgress): Map<String, Any?> = mapOf(
        "topic" to topic.topic, "name" to topic.name, "state" to topic.state.name.lowercase(),
        "questions_total" to topic.questionsTotal, "questions_answered" to topic.questionsAnswered, "questions_correct" to topic.questionsCorrect,
    )

    @GetMapping("/paths")
    fun paths(
        @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
        @RequestHeader("X-Request-Id", required = false) incomingId: String?,
    ): ResponseEntity<Map<String, Any?>> {
        val requestId = requestLog.acceptOrIssue(incomingId)
        return respond(learningPathService.paths(requestId, visitorToken)) { list ->
            mapOf(
                "progress" to list.progress.name.lowercase(), "content_sha" to list.contentSha,
                "resume" to list.resume?.let { resume -> mapOf("path_id" to resume.pathId, "topic" to resume.topic.topic, "name" to resume.topic.name) },
                "groups" to list.groups.map { group ->
                    mapOf("id" to group.id, "title" to group.title, "parallel" to group.parallel, "paths" to group.paths.map(::pathSummaryJson))
                },
            )
        }
    }

    @GetMapping("/path")
    fun path(
        @RequestParam(required = false) id: String?,
        @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
        @RequestHeader("X-Request-Id", required = false) incomingId: String?,
    ): ResponseEntity<Map<String, Any?>> {
        val requestId = requestLog.acceptOrIssue(incomingId)
        return respond(learningPathService.path(requestId, visitorToken, id)) { detail ->
            mapOf(
                "id" to detail.path.id, "name" to detail.path.name, "progress" to detail.progress.name.lowercase(), "content_sha" to detail.contentSha,
                "next_topic" to nextTopicJson(detail.path.nextTopic),
                "topics" to detail.path.topics.map(::topicJson),
            )
        }
    }

    @GetMapping("/history")
    fun history(
        @RequestParam(required = false) days: String?,
        @CookieValue(VisitorCookie.NAME, required = false) visitorToken: String?,
        @RequestHeader("X-Request-Id", required = false) incomingId: String?,
    ): ResponseEntity<Map<String, Any?>> {
        val requestId = requestLog.acceptOrIssue(incomingId)
        return respond(learningPathService.history(requestId, visitorToken, days)) { history ->
            mapOf(
                "progress" to history.progress.name.lowercase(), "today" to history.today.toString(), "visitor_label" to history.visitorLabel,
                "current_path" to history.currentPath?.let { path ->
                    mapOf("id" to path.id, "name" to path.name, "topics_total" to path.topics.size, "topics_completed" to path.topicsCompleted)
                },
                "days" to history.days.map { day ->
                    mapOf(
                        "date" to day.date.toString(), "answered" to day.answered, "correct" to day.correct,
                        "topics" to day.topics.map { mapOf("topic" to it.topic, "name" to it.name, "answered" to it.answered, "correct" to it.correct) },
                        "completed" to day.completed.map { mapOf("topic" to it.topic, "name" to it.name) },
                    )
                },
            )
        }
    }
}
