package xyz.junproject.backend.content.api

import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*
import xyz.junproject.backend.shared.api.Envelope
import xyz.junproject.backend.shared.infra.RequestLog
import xyz.junproject.backend.indexing.domain.DocClassifier
import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.content.domain.DocumentSections

/** 콘텐츠 API — 문서 목록·원문. 렌더는 front 책임(설계: backend는 콘텐츠 JSON만). */
@RestController
@RequestMapping("/api")
class ContentController(
    private val git: NoteSourcePort,
    private val treeService: xyz.junproject.backend.content.usecase.TreeService,
    private val requestLog: RequestLog,
) {

    @GetMapping("/tree")
    fun tree(@RequestHeader("X-Request-Id", required = false) incomingId: String?):
            ResponseEntity<Map<String, Any?>> {
        val requestId = requestLog.acceptOrIssue(incomingId)
        val cached = treeService.get(requestId)
        return ResponseEntity.ok(Envelope.ok(mapOf(
            "commit_sha" to cached.commitSha, "tree" to cached.tree)))
    }

    @GetMapping("/docs")
    fun listDocs(@RequestHeader("X-Request-Id", required = false) incomingId: String?):
            ResponseEntity<Map<String, Any?>> {
        val requestId = requestLog.acceptOrIssue(incomingId)
        val docs = git.allMarkdown().map { path ->
            val meta = DocClassifier.classify(path)
            mapOf(
                "path" to meta.path, "topic" to meta.topic, "topic_path" to meta.topicPath,
                "subject" to meta.subject, "depth" to meta.depth,
                "doc_kind" to meta.docKind, "form" to meta.form,
            )
        }
        requestLog.log(requestId, "docs list ${docs.size}")
        return ResponseEntity.ok(Envelope.ok(mapOf("count" to docs.size, "docs" to docs)))
    }

    @GetMapping("/doc")
    fun getDoc(@RequestParam path: String,
               @RequestParam(required = false) at: String?,
               @RequestHeader("X-Request-Id", required = false) incomingId: String?):
            ResponseEntity<Map<String, Any?>> {
        val requestId = requestLog.acceptOrIssue(incomingId)
        return readDocument(requestId, path, at) { content ->
            val meta = DocClassifier.classify(path)
            requestLog.log(requestId, "doc ok $path ${content.length}chars${if (at != null) " at=$at" else ""}")
            ResponseEntity.ok(Envelope.ok(mapOf(
                "path" to meta.path, "topic" to meta.topic, "subject" to meta.subject,
                "doc_kind" to meta.docKind, "form" to meta.form, "markdown" to content,
                "at" to at,
            )))
        }
    }

    /** 글을 절로 나눠 준다 — 검증 · 숨김 · 없음 · `at` 은 `/doc` 과 같은 길([readDocument]). 로그에는 절의 수와 글자 수만(제목 · 글을 남기지 않는다) */
    @GetMapping("/doc/sections")
    fun getDocSections(@RequestParam path: String,
                       @RequestParam(required = false) at: String?,
                       @RequestHeader("X-Request-Id", required = false) incomingId: String?):
            ResponseEntity<Map<String, Any?>> {
        val requestId = requestLog.acceptOrIssue(incomingId)
        return readDocument(requestId, path, at) { content ->
            val sections = DocumentSections.of(content)
            requestLog.log(requestId, "doc sections ok $path ${sections.size} sections ${content.length}chars${if (at != null) " at=$at" else ""}")
            ResponseEntity.ok(Envelope.ok(mapOf(
                "path" to path, "at" to at,
                "sections" to sections.map { section ->
                    mapOf("id" to section.id, "title" to section.title, "parent_title" to section.parentTitle,
                        "level" to section.level, "markdown" to section.markdown)
                },
            )))
        }
    }

    /** 글 읽기의 길(`/doc` · `/doc/sections` 공통) — 경로의 검증 · 숨김(404) · `at` 의 꼴 · 없는 글(404)을 거른 뒤 [respond] 에 원문을 넘긴다 */
    private fun readDocument(requestId: String, path: String, at: String?,
                             respond: (String) -> ResponseEntity<Map<String, Any?>>): ResponseEntity<Map<String, Any?>> {
        if (!isSafe(path)) {
            requestLog.log(requestId, "doc rejected: unsafe path $path", "warning")
            return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY)
                .body(Envelope.fail("invalid_request", detail = "path must be a repo-relative .md"))
        }
        if (xyz.junproject.backend.content.domain.PathGuard.isHidden(path)) {   // 숨김(denylist · 실습 폴더)은 존재 은닉(404)
            requestLog.log(requestId, "doc hidden: $path", "warning")
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Envelope.fail("not_found"))
        }
        if (at != null && !at.matches(Regex("^[0-9a-f]{7,64}$"))) {   // 시점 조회 — hex만 (주입 차단)
            return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY)
                .body(Envelope.fail("invalid_request", detail = "at must be a commit sha"))
        }
        val content = try {
            if (at != null) git.readFileAt(at, path) else git.readFile(path)
        } catch (_: java.io.FileNotFoundException) {           // 부재만 404 — I/O 장애는 전역 500 봉투로
            requestLog.log(requestId, "doc not found: $path", "warning")
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Envelope.fail("not_found"))
        } catch (_: java.nio.file.NoSuchFileException) {
            requestLog.log(requestId, "doc not found: $path", "warning")
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Envelope.fail("not_found"))
        }
        return respond(content)
    }

    internal fun isSafe(path: String): Boolean =
        xyz.junproject.backend.content.domain.PathGuard.isSafeMarkdownPath(path)
}
