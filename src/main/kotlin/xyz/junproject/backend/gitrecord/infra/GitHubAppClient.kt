package xyz.junproject.backend.gitrecord.infra

import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import xyz.junproject.backend.gitrecord.domain.GitEntry
import xyz.junproject.backend.gitrecord.domain.GitHubApp
import xyz.junproject.backend.gitrecord.domain.RecordFile
import xyz.junproject.backend.gitrecord.usecase.CommitAuthor
import xyz.junproject.backend.gitrecord.usecase.GitHubAppPort
import xyz.junproject.backend.gitrecord.usecase.GitHubCallFailed
import xyz.junproject.backend.gitrecord.usecase.GitHubFailure
import xyz.junproject.backend.gitrecord.usecase.GitHubInstallation
import xyz.junproject.backend.gitrecord.usecase.GitHubRepositories
import xyz.junproject.backend.gitrecord.usecase.GitHubRepository
import xyz.junproject.backend.gitrecord.usecase.GitHubTree
import xyz.junproject.backend.gitrecord.usecase.InstallationToken
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpHeaders
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Duration
import java.util.Base64
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * GitHub App 의 호출 — 리다이렉트를 따르지 않고 · 되풀이하지 않고 · 호출마다 전체 [callTimeout] · 몸은 트리 [MAX_TREE_BYTES], 그 밖 [MAX_BODY_BYTES] 까지.
 * 실패는 [GitHubCallFailed] 의 정해진 낱말로만 알린다(GitHub 의 몸 · 예외의 글에는 값이 섞일 수 있다). 이 클래스는 로그를 남기지 않는다.
 */
class GitHubAppClient(
    private val app: GitHubApp,
    private val objectMapper: ObjectMapper,
    private val clock: Clock,
    private val apiBaseUrl: String = "https://api.github.com",
    private val connectTimeout: Duration = Duration.ofSeconds(3),
    private val callTimeout: Duration = Duration.ofSeconds(10),
) : GitHubAppPort {
    override fun installationOf(login: String): GitHubInstallation? {
        val answer = try {
            asApp("GET", "/users/${encoded(login)}/installation")
        } catch (failed: GitHubCallFailed) {
            if (failed.status == 404) return null
            throw failed
        }
        return GitHubInstallation(
            id = answer.number(answer.json, "id"),
            accountId = answer.number(answer.json.path("account"), "id"),
            suspended = !answer.json.path("suspended_at").let { it.isMissingNode || it.isNull },
            contents = textOrNull(answer.json.path("permissions"), "contents"),
            repositorySelection = textOrNull(answer.json, "repository_selection"),
        )
    }

    override fun issueToken(installationId: Long, repositoryId: Long?, permissions: Map<String, String>): InstallationToken {
        val answer = asApp("POST", "/app/installations/$installationId/access_tokens", buildMap {
            repositoryId?.let { put("repository_ids", listOf(it)) }
            put("permissions", permissions)
        })
        // 머리글에 실을 수 없는 글자가 있으면 JDK 의 예외 글에 토큰이 실린다 — 싣기 전에 본다
        val token = answer.text(answer.json, "token").takeIf(HEADER_SAFE::matches) ?: throw answer.unreadable()
        val granted = answer.json.path("permissions").takeIf { it.isObject } ?: throw answer.unreadable()
        return InstallationToken(token,
            repositoryIds = answer.json.path("repositories").takeIf { it.isArray }?.values()?.map { answer.number(it, "id") },
            permissions = granted.propertyNames().associateWith { answer.text(granted, it) })
    }

    override fun repositories(token: InstallationToken): GitHubRepositories {
        val answer = call("GET", "/installation/repositories", token)
        val listed = answer.json.path("repositories").takeIf { it.isArray } ?: throw answer.unreadable()
        return GitHubRepositories(answer.number(answer.json, "total_count").toInt(), listed.values().map { repository ->
            GitHubRepository(
                id = answer.number(repository, "id"),
                name = answer.text(repository, "name"),
                ownerId = answer.number(repository.path("owner"), "id"),
                ownerLogin = answer.text(repository.path("owner"), "login"),
                private = answer.flag(repository, "private"),
                fork = answer.flag(repository, "fork"),
                frozen = answer.flag(repository, "archived") || repository.path("disabled").let { it.isBoolean && it.booleanValue() },
                defaultBranch = answer.text(repository, "default_branch"),
            )
        })
    }

    override fun headOf(token: InstallationToken, repository: GitHubRepository): String? {
        val answer = try {
            call("GET", "${pathOf(repository)}/git/ref/heads/${branchPath(repository)}", token)
        } catch (failed: GitHubCallFailed) {
            if (failed.status == 409) return null
            throw failed
        }
        return answer.sha(answer.json.path("object"))
    }

    override fun rootTreeOf(token: InstallationToken, repository: GitHubRepository, commit: String): String {
        val answer = call("GET", "${pathOf(repository)}/git/commits/$commit", token)
        return answer.sha(answer.json.path("tree"))
    }

    override fun tree(token: InstallationToken, repository: GitHubRepository, sha: String, recursive: Boolean): GitHubTree {
        val answer = call("GET", "${pathOf(repository)}/git/trees/$sha" + (if (recursive) "?recursive=1" else ""), token, maxBytes = MAX_TREE_BYTES)
        val entries = answer.json.path("tree").takeIf { it.isArray } ?: throw answer.unreadable()
        return GitHubTree(answer.flag(answer.json, "truncated"), entries.values().map { entry ->
            GitEntry(answer.text(entry, "path"), answer.text(entry, "mode"), answer.text(entry, "type"), answer.sha(entry))
        })
    }

    override fun createTree(token: InstallationToken, repository: GitHubRepository, baseTree: String, files: List<RecordFile>): String {
        val answer = call("POST", "${pathOf(repository)}/git/trees", token, mapOf("base_tree" to baseTree, "tree" to files.map { file ->
            mapOf("path" to "${RecordFile.FOLDER}/${file.path}", "mode" to "100644", "type" to "blob", "content" to file.content.toString(Charsets.UTF_8))
        }))
        return answer.sha(answer.json)
    }

    override fun createCommit(token: InstallationToken, repository: GitHubRepository, message: String, tree: String, parent: String, author: CommitAuthor): String {
        val answer = call("POST", "${pathOf(repository)}/git/commits", token,
            mapOf("message" to message, "tree" to tree, "parents" to listOf(parent), "author" to fieldsOf(author)))
        return answer.sha(answer.json)
    }

    override fun moveBranch(token: InstallationToken, repository: GitHubRepository, commit: String) {
        call("PATCH", "${pathOf(repository)}/git/refs/heads/${branchPath(repository)}", token, mapOf("sha" to commit, "force" to false))
    }

    override fun createFirstFile(token: InstallationToken, repository: GitHubRepository, path: String, content: String, message: String, author: CommitAuthor) {
        call("PUT", "${pathOf(repository)}/contents/${path.split('/').joinToString("/", transform = ::encoded)}", token,
            mapOf("message" to message, "content" to Base64.getEncoder().encodeToString(content.toByteArray(Charsets.UTF_8)), "author" to fieldsOf(author)))
    }

    private fun fieldsOf(author: CommitAuthor) = mapOf("name" to author.name, "email" to author.email)

    private fun pathOf(repository: GitHubRepository) = "/repos/${encoded(repository.ownerLogin)}/${encoded(repository.name)}"

    private fun branchPath(repository: GitHubRepository) = repository.defaultBranch.split('/').joinToString("/", transform = ::encoded)

    /** 주소의 한 조각 — 폼의 인코딩은 빈칸을 `+` 로 바꾸므로 고친다 */
    private fun encoded(piece: String): String = URLEncoder.encode(piece, Charsets.UTF_8).replace("+", "%20")

    private fun asApp(method: String, path: String, body: Any? = null): Answer = try {
        send(method, path, app.token(clock.instant()), body, MAX_BODY_BYTES)
    } catch (failed: GitHubCallFailed) {
        if (failed.status == 401) throw GitHubCallFailed(GitHubFailure.APP_UNAUTHORIZED, 401)
        throw failed
    }

    private fun call(method: String, path: String, token: InstallationToken, body: Any? = null, maxBytes: Int = MAX_BODY_BYTES): Answer =
        send(method, path, token.value, body, maxBytes)

    /** 성공한 답 — 있어야 할 칸이 없거나 꼴이 다르면 읽을 수 없는 답이다 */
    private class Answer(val status: Int, val json: JsonNode) {
        fun unreadable() = GitHubCallFailed(GitHubFailure.UNAVAILABLE, status)
        fun text(node: JsonNode, field: String): String = textOrNull(node, field) ?: throw unreadable()
        fun number(node: JsonNode, field: String): Long =
            node.path(field).takeIf { it.isIntegralNumber && it.canConvertToLong() }?.longValue() ?: throw unreadable()
        fun flag(node: JsonNode, field: String): Boolean = node.path(field).takeIf { it.isBoolean }?.booleanValue() ?: throw unreadable()
        /** 주소에 다시 실리므로 꼴까지 본다 */
        fun sha(node: JsonNode): String = text(node, "sha").takeIf(SHA::matches) ?: throw unreadable()
    }

    private class Received(val status: Int, val headers: HttpHeaders, val body: ByteArray)

    private fun send(method: String, path: String, bearer: String, body: Any?, maxBytes: Int): Answer {
        val publisher = body?.let { HttpRequest.BodyPublishers.ofByteArray(objectMapper.writeValueAsBytes(it)) } ?: HttpRequest.BodyPublishers.noBody()
        val request = HttpRequest.newBuilder(URI.create(apiBaseUrl + path))
            .header("Authorization", "Bearer $bearer")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", API_VERSION)
            .header("User-Agent", USER_AGENT)
            .apply { if (body != null) header("Content-Type", "application/json") }
            .method(method, publisher)
            .build()
        val received = receive(request, maxBytes) ?: throw GitHubCallFailed(GitHubFailure.UNAVAILABLE, null)
        val json = try { objectMapper.readTree(received.body)?.takeIf { it.isObject } } catch (_: Exception) { null }
        if (received.status in 200..299 && json != null) return Answer(received.status, json)
        throw failureOf(received, textOrNull(json, "message").orEmpty())
    }

    private fun failureOf(received: Received, message: String): GitHubCallFailed {
        val limited = received.status == 429 || (received.status == 403 && (received.headers.firstValue("retry-after").isPresent ||
            received.headers.firstValue("x-ratelimit-remaining").orElse("") == "0" || message.contains("rate limit", ignoreCase = true)))
        val failure = when {
            limited -> GitHubFailure.RATE_LIMITED
            received.status in 400..499 -> GitHubFailure.REJECTED
            else -> GitHubFailure.UNAVAILABLE
        }
        return GitHubCallFailed(failure, received.status, branchRule = BRANCH_RULE_WORDS.any { message.contains(it, ignoreCase = true) })
    }

    /** 한 번 부른다 — 머리글이 온 뒤 몸에서 멈춰도 [callTimeout] 에 끝난다. 답을 다 받지 못했거나 몸이 너무 크면 null. 끝나면 어떤 경우든 연결을 닫는다 */
    private fun receive(request: HttpRequest, maxBytes: Int): Received? {
        val client = HttpClient.newBuilder()
            .connectTimeout(connectTimeout)
            .followRedirects(HttpClient.Redirect.NEVER)   // 토큰이 다른 곳으로 가지 않게
            .version(HttpClient.Version.HTTP_1_1)
            .build()
        return try {
            client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream()).thenApply { response ->
                val body = response.body().use { it.readNBytes(maxBytes + 1) }
                if (body.size > maxBytes) null else Received(response.statusCode(), response.headers(), body)
            }.get(callTimeout.toNanos(), TimeUnit.NANOSECONDS)
        } catch (_: TimeoutException) {
            null
        } catch (_: ExecutionException) {
            null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } finally {
            client.shutdownNow()
        }
    }

    private companion object {
        const val API_VERSION = "2026-03-10"
        /** GitHub API 는 User-Agent 가 없는 요청을 거절한다 */
        const val USER_AGENT = "study-note-backend"
        const val MAX_BODY_BYTES = 1024 * 1024
        const val MAX_TREE_BYTES = 8 * 1024 * 1024
        val HEADER_SAFE = Regex("^[!-~]+$")
        val SHA = Regex("^(?:[0-9a-f]{40}|[0-9a-f]{64})$")
        val BRANCH_RULE_WORDS = listOf("protected branch", "rule violation", "signed", "signature")

        fun textOrNull(node: JsonNode?, field: String): String? = node?.path(field)?.takeIf { it.isString }?.stringValue()
    }
}
