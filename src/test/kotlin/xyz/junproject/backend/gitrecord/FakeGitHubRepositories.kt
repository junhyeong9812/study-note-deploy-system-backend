package xyz.junproject.backend.gitrecord

import com.sun.net.httpserver.HttpServer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import xyz.junproject.backend.gitrecord.domain.GitHubApp
import xyz.junproject.backend.gitrecord.infra.GitHubAppClient
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.RSAPrivateKey
import java.time.Clock
import java.time.Duration
import java.util.Base64
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 실제 소켓을 여는 가짜 GitHub — 저장소 하나의 파일 · 트리 · 커밋 · 브랜치를 실제로 들고 있어 저장 전후를 견줄 수 있다.
 * 토큰의 범위와 권한, `force` 없는 브랜치 옮김이 뒤로 가지 않는 것도 지킨다. [interfere] 로 어떤 요청이든 처리 앞에 끼어들거나 답을 바꾼다
 */
class FakeGitHubRepositories : AutoCloseable {
    companion object {
        const val LOGIN = "octo-owner"
        const val OWNER_ID = 4242L
        const val INSTALLATION_ID = 9001L
        const val REPOSITORY_ID = 7001L
        const val REPOSITORY_NAME = "NAME-MARKER-record"
        const val BRANCH = "main/BRANCH-MARKER"
        const val CLIENT_ID = "Iv1.record-app"
        const val SLUG = "study-note-record"
        private val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val privateKeyText: String = Base64.getEncoder().encodeToString(keys.private.encoded)
        val app = GitHubApp(CLIENT_ID, keys.private as RSAPrivateKey, SLUG)
        private val json = ObjectMapper()

        /** 우리 App 의 열쇠로 서명됐는가 */
        fun signedByApp(token: String): Boolean {
            val pieces = token.split('.')
            return pieces.size == 3 && Signature.getInstance("SHA256withRSA").run {
                initVerify(keys.public)
                update("${pieces[0]}.${pieces[1]}".toByteArray())
                verify(Base64.getUrlDecoder().decode(pieces[2]))
            }
        }
    }

    data class Received(val method: String, val path: String, val headers: Map<String, String>, val body: String) {
        val writes: Boolean get() = path.startsWith("/repos/") && method != "GET"
    }
    class Reply(val status: Int, val body: Any?, val headers: Map<String, String> = emptyMap())
    data class Entry(val mode: String, val type: String, val sha: String)
    data class Commit(val tree: String, val parents: List<String>, val message: String, val author: Map<String, String>)
    private class Scope(val repositoryIds: List<Long>?, val permissions: Map<String, String>)

    // ── 설치와 저장소 ─────────────────────────────────────
    @Volatile var installation: Map<String, Any?>? = mapOf("id" to INSTALLATION_ID, "account" to mapOf("id" to OWNER_ID, "login" to LOGIN), "suspended_at" to null,
        "permissions" to mapOf("contents" to "write", "metadata" to "read"), "repository_selection" to "selected")
    @Volatile var repository: Map<String, Any?> = mapOf("id" to REPOSITORY_ID, "name" to REPOSITORY_NAME, "owner" to mapOf("id" to OWNER_ID, "login" to LOGIN),
        "private" to true, "fork" to false, "archived" to false, "disabled" to false, "default_branch" to BRANCH)
    /** 설치가 닿는 다른 저장소의 수 */
    @Volatile var otherRepositories = 0

    // ── git ──────────────────────────────────────────────
    val blobs = ConcurrentHashMap<String, ByteArray>()
    val trees = ConcurrentHashMap<String, Map<String, Entry>>()
    val commits = ConcurrentHashMap<String, Commit>()
    val branches = ConcurrentHashMap<String, String>()

    val received = CopyOnWriteArrayList<Received>()
    val writes: List<Received> get() = received.filter { it.writes }
    @Volatile var interfere: (Received) -> Reply? = { null }
    private val scopes = ConcurrentHashMap<String, Scope>()
    private val issued = AtomicInteger()

    private val threads = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 64).also { server ->
        server.executor = threads
        server.createContext("/") { exchange ->
            val request = Received(exchange.requestMethod, exchange.requestURI.rawPath + (exchange.requestURI.rawQuery?.let { "?$it" } ?: ""),
                exchange.requestHeaders.entries.associate { it.key.lowercase() to it.value.joinToString() }, exchange.requestBody.readAllBytes().toString(Charsets.UTF_8))
            received += request
            try {
                val reply = interfere(request) ?: answer(request)
                val bytes = (reply.body as? String ?: json.writeValueAsString(reply.body)).toByteArray()
                reply.headers.forEach { (name, value) -> exchange.responseHeaders.add(name, value) }
                exchange.sendResponseHeaders(reply.status, bytes.size.toLong())
                exchange.responseBody.write(bytes)
            } catch (_: Exception) {
            } finally {
                runCatching { exchange.close() }
            }
        }
        server.start()
    }
    private val url = "http://127.0.0.1:${server.address.port}"

    fun client(clock: Clock = Clock.systemUTC(), callTimeout: Duration = Duration.ofSeconds(10)) =
        GitHubAppClient(app, ObjectMapper(), clock, url, callTimeout = callTimeout)

    // ── 시험이 만지는 것 ──────────────────────────────────

    /** 사용자가 직접 올린 커밋 — [files] 는 경로 → 글(null 이면 지운다) */
    fun push(vararg files: Pair<String, String?>, branch: String = BRANCH): String {
        val parent = branches[branch]
        val all = parent?.let { filesOf(it).toMutableMap() } ?: mutableMapOf()
        files.forEach { (path, text) -> if (text == null) all.remove(path) else all[path] = Entry("100644", "blob", storeBlob(text.toByteArray())) }
        return commitEntries(all, parent, branch)
    }

    fun commitEntries(entries: Map<String, Entry>, parent: String? = branches[BRANCH], branch: String = BRANCH): String {
        val commit = storeCommit(Commit(treeOf(entries), listOfNotNull(parent), "사용자의 커밋", mapOf("name" to "사용자")))
        branches[branch] = commit
        return commit
    }

    val head: String? get() = branches[BRANCH]
    /** 그 커밋의 파일 — 경로 → 항목 */
    fun filesOf(commit: String): Map<String, Entry> = flatten(commits.getValue(commit).tree, "")
    fun textAt(commit: String, path: String): String? = filesOf(commit)[path]?.let { blobs.getValue(it.sha).toString(Charsets.UTF_8) }
    fun recordedPaths(): Set<String> = head?.let { commit -> filesOf(commit).keys.filterTo(sortedSetOf()) { it.startsWith("study-record/") } } ?: emptySet()

    // ── 요청 ─────────────────────────────────────────────

    private fun answer(request: Received): Reply {
        if (request.headers["user-agent"].isNullOrBlank() || request.headers["x-github-api-version"] != "2026-03-10") return Reply(400, mapOf("message" to "header"))
        val bearer = request.headers["authorization"].orEmpty().removePrefix("Bearer ")
        val path = request.path.substringBefore('?')
        val body = if (request.body.isEmpty()) null else json.readTree(request.body)
        if (path == "/users/$LOGIN/installation" || path.startsWith("/app/installations/")) {
            if (!signedByApp(bearer)) return Reply(401, mapOf("message" to "A JSON web token could not be decoded"))
            return if (path.startsWith("/app")) issue(path, body!!) else installation?.let { Reply(200, it) } ?: notFound()
        }
        val scope = scopes[bearer] ?: return Reply(401, mapOf("message" to "Bad credentials"))
        if (path == "/installation/repositories") {
            val listed = listOf(repository) + (1..otherRepositories).map { repository + ("id" to REPOSITORY_ID + it) }.filter { scope.repositoryIds == null || it["id"] in scope.repositoryIds }
            return Reply(200, mapOf("total_count" to listed.size, "repositories" to listed))
        }
        val inside = "/repos/$LOGIN/${repository["name"]}/"
        if (!path.startsWith(inside)) return notFound()
        if (scope.permissions["contents"] !in if (request.method == "GET") setOf("read", "write") else setOf("write")) return Reply(403, mapOf("message" to "Resource not accessible by integration"))
        return git(request, path.removePrefix(inside), body)
    }

    private fun issue(path: String, body: JsonNode): Reply {
        if (path != "/app/installations/$INSTALLATION_ID/access_tokens" || installation == null) return notFound()
        val ids = body.path("repository_ids").takeIf { it.isArray }?.values()?.map { it.longValue() }
        if (ids != null && ids.any { it != repository["id"] }) return Reply(422, mapOf("message" to "There is at least one repository that does not exist"))
        val permissions = body.path("permissions").let { asked -> asked.propertyNames().associateWith { asked.path(it).stringValue() } } + ("metadata" to "read")
        val token = "TOKEN-MARKER-${issued.incrementAndGet()}"
        scopes[token] = Scope(ids, permissions)
        return Reply(201, buildMap { put("token", token); put("permissions", permissions); if (ids != null) put("repositories", listOf(repository)) })
    }

    private fun notFound() = Reply(404, mapOf("message" to "Not Found"))
    private fun empty() = Reply(409, mapOf("message" to "Git Repository is empty."))

    private fun git(request: Received, path: String, body: JsonNode?): Reply {
        if (path.startsWith("contents/")) return createFile(path.removePrefix("contents/"), body!!)
        if (branches.isEmpty()) return empty()
        return when {
            path.startsWith("git/ref/heads/") -> branches[decoded(path.removePrefix("git/ref/heads/"))]?.let { Reply(200, mapOf("object" to mapOf("sha" to it))) } ?: notFound()
            path.startsWith("git/commits/") -> commits[path.removePrefix("git/commits/")]?.let { Reply(200, mapOf("tree" to mapOf("sha" to it.tree))) } ?: notFound()
            path.startsWith("git/trees/") -> readTree(path.removePrefix("git/trees/"), request.path.endsWith("?recursive=1"))
            path == "git/trees" -> createTree(body!!)
            path == "git/commits" -> Reply(201, mapOf("sha" to storeCommit(Commit(body!!.path("tree").stringValue(), body.path("parents").values().map { it.stringValue() },
                body.path("message").stringValue(), authorOf(body)))))
            path.startsWith("git/refs/heads/") && request.method == "PATCH" -> move(decoded(path.removePrefix("git/refs/heads/")), body!!)
            else -> notFound()
        }
    }

    private fun decoded(value: String) = URLDecoder.decode(value, Charsets.UTF_8)
    private fun authorOf(body: JsonNode) = mapOf("name" to body.path("author").path("name").stringValue(), "email" to body.path("author").path("email").stringValue())

    private fun readTree(sha: String, recursive: Boolean): Reply {
        val tree = trees[sha] ?: return notFound()
        val entries = if (recursive) flatten(sha, "", withFolders = true) else tree
        return Reply(200, mapOf("sha" to sha, "truncated" to false, "tree" to entries.map { (path, entry) -> mapOf("path" to path, "mode" to entry.mode, "type" to entry.type, "sha" to entry.sha) }))
    }

    private fun createTree(body: JsonNode): Reply {
        val all = flatten(body.path("base_tree").stringValue(), "").toMutableMap()
        body.path("tree").values().forEach { file ->
            all[file.path("path").stringValue()] = Entry(file.path("mode").stringValue(), "blob", storeBlob(file.path("content").stringValue().toByteArray()))
        }
        return Reply(201, mapOf("sha" to treeOf(all)))
    }

    private fun move(branch: String, body: JsonNode): Reply {
        val current = branches[branch] ?: return Reply(422, mapOf("message" to "Reference does not exist"))
        val next = body.path("sha").stringValue()
        if (!body.path("force").booleanValue() && !descends(next, current)) return Reply(422, mapOf("message" to "Update is not a fast forward"))
        branches[branch] = next
        return Reply(200, mapOf("object" to mapOf("sha" to next)))
    }

    private fun descends(from: String, ancestor: String): Boolean = from == ancestor || commits.getValue(from).parents.any { descends(it, ancestor) }

    private fun createFile(path: String, body: JsonNode): Reply {
        val branch = repository["default_branch"] as String
        val parent = branches[branch]
        val all = parent?.let { filesOf(it).toMutableMap() } ?: mutableMapOf()
        if (path in all) return Reply(422, mapOf("message" to "\"sha\" wasn't supplied."))
        all[path] = Entry("100644", "blob", storeBlob(Base64.getDecoder().decode(body.path("content").stringValue())))
        branches[branch] = storeCommit(Commit(treeOf(all), listOfNotNull(parent), body.path("message").stringValue(), authorOf(body)))
        return Reply(201, mapOf("commit" to mapOf("sha" to branches[branch])))
    }

    // ── 저장 ─────────────────────────────────────────────

    private fun hashOf(kind: String, content: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").run { update("$kind ${content.size}\u0000".toByteArray()); digest(content) })

    fun storeBlob(content: ByteArray): String = hashOf("blob", content).also { blobs[it] = content }
    private fun storeCommit(commit: Commit): String = hashOf("commit", "$commit${commits.size}".toByteArray()).also { commits[it] = commit }

    /** 경로 → 항목에서 폴더마다의 트리를 만든다 */
    private fun treeOf(files: Map<String, Entry>): String {
        val direct = files.filterKeys { '/' !in it }
        val folders = files.filterKeys { '/' in it }.entries.groupBy({ it.key.substringBefore('/') }, { it.key.substringAfter('/') to it.value })
        val tree = (direct + folders.mapValues { (_, inside) -> Entry("040000", "tree", treeOf(inside.toMap())) }).toSortedMap()
        return hashOf("tree", tree.toString().toByteArray()).also { trees[it] = tree }
    }

    private fun flatten(tree: String, prefix: String, withFolders: Boolean = false): Map<String, Entry> = buildMap {
        trees.getValue(tree).forEach { (name, entry) ->
            if (entry.type != "tree" || withFolders) put(prefix + name, entry)
            if (entry.type == "tree") putAll(flatten(entry.sha, "$prefix$name/", withFolders))
        }
    }

    override fun close() {
        server.stop(0)
        threads.shutdownNow()
    }
}
