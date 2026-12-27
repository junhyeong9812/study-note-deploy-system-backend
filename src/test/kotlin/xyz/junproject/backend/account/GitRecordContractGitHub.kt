package xyz.junproject.backend.account

import com.sun.net.httpserver.HttpExchange
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayOutputStream
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.time.Instant
import java.util.Base64
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/** git 의 객체 — SHA 는 진짜 git 과 같은 바이트로 낸다 */
object GitRecordContractObjects {
    fun sha(kind: String, body: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").run { update("$kind ${body.size}\u0000".toByteArray()); digest(body) })

    fun blobSha(text: String): String = sha("blob", text.toByteArray(Charsets.UTF_8))
}

/** 상태를 가진 저장소 하나 — 폴더 · 커밋 · 브랜치를 실제로 들고 있다 */
class GitRecordContractRepository(val id: Long, @Volatile var owner: String, @Volatile var ownerId: Long, @Volatile var name: String) {
    companion object {
        const val FILE = "100644"
        const val EXECUTABLE = "100755"
        const val LINK = "120000"
        const val SUBMODULE = "160000"
        const val FOLDER = "040000"
        private val clock = AtomicLong(1_760_000_000)
    }

    data class Entry(val mode: String, val sha: String)
    data class Commit(val sha: String, val tree: String, val parents: List<String>, val authorName: String, val authorEmail: String, val message: String)

    @Volatile var isPrivate = true
    @Volatile var fork = false
    @Volatile var archived = false
    @Volatile var disabled = false
    @Volatile var defaultBranch = "main"

    val blobs = ConcurrentHashMap<String, ByteArray>()
    /** 폴더의 SHA → 바로 아래의 이름과 항목 */
    val trees = ConcurrentHashMap<String, Map<String, Entry>>()
    val commits = ConcurrentHashMap<String, Commit>()
    val branches = ConcurrentHashMap<String, String>()

    val tip: String? get() = branches[defaultBranch]
    val isEmpty: Boolean get() = branches.isEmpty()

    fun storeBlob(bytes: ByteArray): String = GitRecordContractObjects.sha("blob", bytes).also { blobs[it] = bytes }

    private fun storeTree(entries: Map<String, Entry>): String {
        val body = ByteArrayOutputStream()
        // git 은 폴더의 이름 뒤에 `/` 가 있는 것으로 보고 바이트의 차례로 줄 세운다
        entries.entries.sortedWith { left, right -> compareNames(left, right) }.forEach { (name, entry) ->
            body.write("${entry.mode.trimStart('0')} $name\u0000".toByteArray(Charsets.UTF_8)); body.write(HexFormat.of().parseHex(entry.sha))
        }
        return GitRecordContractObjects.sha("tree", body.toByteArray()).also { trees[it] = entries.toMap() }
    }

    private fun compareNames(left: Map.Entry<String, Entry>, right: Map.Entry<String, Entry>): Int {
        fun bytes(each: Map.Entry<String, Entry>) = (each.key + if (each.value.mode == FOLDER) "/" else "").toByteArray(Charsets.UTF_8)
        return java.util.Arrays.compareUnsigned(bytes(left), bytes(right))
    }

    /** 경로 → 항목(폴더는 뺌) */
    fun leaves(tree: String, prefix: String = ""): Map<String, Entry> = buildMap {
        trees.getValue(tree).forEach { (name, entry) -> if (entry.mode == FOLDER) putAll(leaves(entry.sha, "$prefix$name/")) else put("$prefix$name", entry) }
    }

    fun treeOf(leaves: Map<String, Entry>): String {
        val direct = leaves.filterKeys { '/' !in it }.toMutableMap()
        leaves.filterKeys { '/' in it }.entries.groupBy { it.key.substringBefore('/') }.forEach { (folder, inside) ->
            direct[folder] = Entry(FOLDER, treeOf(inside.associate { it.key.substringAfter('/') to it.value }))
        }
        return storeTree(direct)
    }

    /** [base] 에 [changes] 를 얹는다 — null 은 지움. 파일의 자리에 폴더가 오면(또는 거꾸로) GitHub 처럼 있던 것이 밀려난다 */
    fun changedTree(base: String?, changes: Map<String, Entry?>): String {
        val leaves = (base?.let(::leaves) ?: emptyMap()).toMutableMap()
        changes.forEach { (path, entry) ->
            leaves.keys.removeIf { it == path || it.startsWith("$path/") || path.startsWith("$it/") }
            entry?.let { leaves[path] = it }
        }
        return treeOf(leaves)
    }

    fun storeCommit(tree: String, parents: List<String>, authorName: String, authorEmail: String, message: String, at: Long = clock.incrementAndGet()): Commit {
        val body = "tree $tree\n" + parents.joinToString("") { "parent $it\n" } + "author $authorName <$authorEmail> $at +0000\ncommitter $authorName <$authorEmail> $at +0000\n\n$message"
        return Commit(GitRecordContractObjects.sha("commit", body.toByteArray(Charsets.UTF_8)), tree, parents, authorName, authorEmail, message).also { commits[it.sha] = it }
    }

    fun isAncestor(ancestor: String, of: String): Boolean = of == ancestor || commits[of]?.parents.orEmpty().any { isAncestor(ancestor, it) }

    // ── 사용자가 직접 하는 일 ────────────────────────────

    /** 사용자의 push 하나 — 경로 → 글(null 이면 지움) */
    fun push(vararg files: Pair<String, String?>, branch: String = defaultBranch): String =
        pushEntries(files.associate { (path, text) -> path to text?.let { Entry(FILE, storeBlob(it.toByteArray(Charsets.UTF_8))) } }, branch)

    fun pushEntries(changes: Map<String, Entry?>, branch: String = defaultBranch): String {
        val parent = branches[branch]
        val commit = storeCommit(changedTree(parent?.let { commits.getValue(it).tree }, changes), listOfNotNull(parent), "user", "user@study.invalid", "사용자의 커밋")
        branches[branch] = commit.sha
        return commit.sha
    }

    fun head(branch: String = defaultBranch): Commit = commits.getValue(branches.getValue(branch))
    fun entries(commit: String? = tip): Map<String, Entry> = commit?.let { leaves(commits.getValue(it).tree) } ?: emptyMap()
    fun text(path: String, commit: String? = tip): String? = entries(commit)[path]?.let { blobs[it.sha]?.toString(Charsets.UTF_8) }
    /** `study-record/` 안의 글 — 경로는 폴더 이름을 뺀 것 */
    fun recordFiles(): Map<String, String> = entries().filterKeys { it.startsWith("study-record/") }
        .entries.associate { (path, entry) -> path.removePrefix("study-record/") to (blobs[entry.sha]?.toString(Charsets.UTF_8) ?: entry.toString()) }
}

/** App 의 설치 하나 */
class GitRecordContractInstallation(val id: Long, @Volatile var login: String, @Volatile var accountId: Long, vararg repositories: GitRecordContractRepository) {
    val repositories = CopyOnWriteArrayList(repositories.toList())
    @Volatile var suspended = false
    @Volatile var contents: String? = "write"
    @Volatile var selection = "selected"
}

/**
 * 상태를 가진 가짜 GitHub — 계약 3.1 · 5절이 부르는 REST 의 부분. JWT 의 서명 · 때와 토큰의 범위를 실제로 본다. 받은 요청을 모두 남긴다.
 * 끝 커밋을 읽는 길은 셋(`git/ref` · `branches` · `commits`)을 모두 받는다 — 어느 것을 쓰는지는 계약에 없다.
 */
class GitRecordContractGitHub(private val appKey: PublicKey, private val clientId: String = GitRecordContractSettings.CLIENT_ID) : AutoCloseable {
    companion object {
        /** GitHub 이 준 글 — 로그와 응답 어디에도 나오면 안 된다 */
        const val MESSAGE_MARKER = "GITHUB-MESSAGE-MARKER"
        const val TOKEN_MARKER = "ghs_TOKEN-MARKER"
        val json: JsonMapper = JsonMapper.builder().build()
        @Suppress("UNCHECKED_CAST")
        fun objectOf(text: String): Map<String, Any?> = json.readValue(text, Map::class.java) as Map<String, Any?>
    }

    class Request(val method: String, val segments: List<String>, val query: Map<String, String>, val headers: Map<String, String>, val body: String) {
        val nanoTime: Long = System.nanoTime()
        val json: Map<String, Any?> by lazy { objectOf(body) }
        val authorization: String get() = headers["authorization"].orEmpty().substringAfter(' ')
        /** `/repos/<주인>/<이름>` 을 뺀 나머지 */
        val rest: List<String> get() = if (segments.firstOrNull() == "repos") segments.drop(3) else emptyList()
        fun isTo(method: String, vararg start: String): Boolean = this.method == method && rest.take(start.size) == start.toList()
        val isRepositoryList: Boolean get() = method == "GET" && segments == listOf("installation", "repositories")
        val isTokenIssue: Boolean get() = method == "POST" && segments.firstOrNull() == "app" && segments.lastOrNull() == "access_tokens"
        val isWriteToken: Boolean get() = isTokenIssue && (json["permissions"] as? Map<*, *>)?.get("contents") == "write"
        val isInstallationLookup: Boolean get() = method == "GET" && segments.firstOrNull() == "users" && segments.lastOrNull() == "installation"
        val isTree get() = isTo("POST", "git", "trees")
        val isCommit get() = isTo("POST", "git", "commits")
        val isBranchMove get() = isTo("PATCH", "git", "refs")
        val isContents get() = isTo("PUT", "contents")
        /** 저장소를 바꾸려는 요청 */
        val isWrite: Boolean get() = method != "GET" && segments.firstOrNull() == "repos"
        override fun toString() = "$method /${segments.joinToString("/")}"
    }

    /** [body] 가 null 이면 답하지 않고 연결을 끊는다 */
    class Answer(val status: Int, val body: String?, val headers: Map<String, String> = emptyMap())

    fun answer(status: Int, body: Any): Answer = Answer(status, if (body is String) body else json.writeValueAsString(body))
    fun refusal(status: Int, message: String, headers: Map<String, String> = emptyMap()): Answer =
        Answer(status, json.writeValueAsString(mapOf("message" to "$message $MESSAGE_MARKER", "documentation_url" to "https://docs.github.com")), headers)
    val silence = Answer(0, null)

    private class Token(val installation: GitRecordContractInstallation, val repositoryIds: Set<Long>?, val permissions: Map<String, String>)

    val installations = CopyOnWriteArrayList<GitRecordContractInstallation>()
    val received = CopyOnWriteArrayList<Request>()
    /** 모르는 경로 — 가짜가 모자란지 구현이 다른 길을 쓰는지 가른다 */
    val unknown = CopyOnWriteArrayList<String>()
    val failures = CopyOnWriteArrayList<Throwable>()
    private val tokens = ConcurrentHashMap<String, Token>()
    /** 토큰으로 준 값 — 로그에서 찾을 것 */
    val issuedTokens: Set<String> get() = tokens.keys

    /** 처리하기 앞 — 답을 돌려주면 그 답으로 끝난다(상태는 바뀌지 않는다) */
    @Volatile var before: (Request) -> Answer? = { null }
    /** 처리한 뒤, 답을 보내기 앞 — 답을 바꿀 수 있다 */
    @Volatile var after: (Request, Answer) -> Answer = { _, answer -> answer }
    /** 잘린 것으로 답할 폴더 */
    @Volatile var truncated: (repository: GitRecordContractRepository, tree: String, recursive: Boolean) -> Boolean = { _, _, _ -> false }
    /** 토큰의 답에 실을 권한 · 저장소를 바꾼다 */
    @Volatile var tokenAnswer: (MutableMap<String, Any?>) -> Unit = {}

    private val connection = GitRecordContractConnection.open(::serve)
    val hosts: List<String> get() = connection.hosts
    val writes: List<Request> get() = received.filter { it.isWrite }

    fun reset() {
        installations.clear(); tokens.clear(); forget(); failures.clear(); unknown.clear()
        before = { null }; after = { _, answer -> answer }; truncated = { _, _, _ -> false }; tokenAnswer = {}
    }

    fun forget() = received.clear()

    override fun close() = connection.close()

    private fun decoded(text: String) = URLDecoder.decode(text.replace("+", "%2B"), Charsets.UTF_8)

    private fun serve(exchange: HttpExchange) {
        try {
            val uri = exchange.requestURI
            val request = Request(exchange.requestMethod, uri.rawPath.removePrefix("/").split('/').map(::decoded),
                uri.rawQuery.orEmpty().split('&').filter { it.isNotEmpty() }.associate { decoded(it.substringBefore('=')) to decoded(it.substringAfter('=', "")) },
                exchange.requestHeaders.entries.associate { it.key.lowercase() to it.value.joinToString() }, exchange.requestBody.readAllBytes().toString(Charsets.UTF_8))
            received += request
            val answer = before(request) ?: after(request, synchronized(this) { handle(request) })
            val body = answer.body?.toByteArray(Charsets.UTF_8) ?: return
            answer.headers.forEach { (name, value) -> exchange.responseHeaders.add(name, value) }
            exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
            exchange.sendResponseHeaders(answer.status, if (body.isEmpty()) -1 else body.size.toLong())
            if (body.isNotEmpty()) exchange.responseBody.write(body)
        } catch (_: java.io.IOException) {
            // 앱이 먼저 끊었다
        } catch (failure: Throwable) {
            failures += failure
        } finally {
            runCatching { exchange.close() }
        }
    }

    // ── 누구인가 ─────────────────────────────────────────

    private fun appRefusal(request: Request): Answer? {
        val parts = request.authorization.split('.')
        val refused = refusal(401, "A JSON web token could not be decoded")
        if (parts.size != 3) return refused
        return try {
            val decoder = Base64.getUrlDecoder()
            val header = objectOf(decoder.decode(parts[0]).toString(Charsets.UTF_8))
            val claims = objectOf(decoder.decode(parts[1]).toString(Charsets.UTF_8))
            val signed = Signature.getInstance("SHA256withRSA").run { initVerify(appKey); update("${parts[0]}.${parts[1]}".toByteArray()); verify(decoder.decode(parts[2])) }
            val now = Instant.now().epochSecond
            val issued = (claims["iat"] as Number).toLong()
            val expires = (claims["exp"] as Number).toLong()
            refused.takeUnless { signed && header["alg"] == "RS256" && claims["iss"] == clientId && issued <= now && expires > now && expires - now <= 600 }
        } catch (_: Exception) {
            refused
        }
    }

    // ── 답 ──────────────────────────────────────────────

    private fun described(repository: GitRecordContractRepository) = mapOf("id" to repository.id, "node_id" to "R_${repository.id}", "name" to repository.name,
        "full_name" to "${repository.owner}/${repository.name}", "private" to repository.isPrivate, "visibility" to if (repository.isPrivate) "private" else "public",
        "owner" to mapOf("login" to repository.owner, "id" to repository.ownerId, "type" to "User"), "fork" to repository.fork, "archived" to repository.archived,
        "disabled" to repository.disabled, "default_branch" to repository.defaultBranch)

    private fun described(installation: GitRecordContractInstallation) = mapOf("id" to installation.id, "account" to mapOf("login" to installation.login, "id" to installation.accountId, "type" to "User"),
        "repository_selection" to installation.selection, "permissions" to listOfNotNull(installation.contents?.let { "contents" to it }, "metadata" to "read").toMap(),
        "suspended_at" to if (installation.suspended) "2026-12-01T00:00:00Z" else null, "target_type" to "User")

    private fun handle(request: Request): Answer = when {
        request.headers["user-agent"].isNullOrBlank() -> refusal(403, "Request forbidden by administrative rules")
        request.isInstallationLookup -> appRefusal(request)
            ?: installations.firstOrNull { it.login.equals(request.segments[1], ignoreCase = true) }?.let { answer(200, described(it)) } ?: refusal(404, "Not Found")
        request.isTokenIssue -> appRefusal(request) ?: issueToken(request)
        else -> tokens[request.authorization]?.let { withToken(request, it) } ?: refusal(401, "Bad credentials")
    }

    private fun issueToken(request: Request): Answer {
        val installation = installations.firstOrNull { it.id.toString() == request.segments[2] } ?: return refusal(404, "Not Found")
        if (installation.suspended) return refusal(403, "This installation has been suspended")
        val asked = if (request.body.isBlank()) emptyMap() else request.json
        val ids = (asked["repository_ids"] as? List<*>)?.map { (it as Number).toLong() }?.toSet()
        if (ids != null && !installation.repositories.map { it.id }.containsAll(ids)) {
            return refusal(422, "There is at least one repository that does not exist or is not accessible to the parent installation.")
        }
        val held = listOfNotNull(installation.contents?.let { "contents" to it }, "metadata" to "read").toMap()
        @Suppress("UNCHECKED_CAST")
        val wanted = (asked["permissions"] as? Map<String, String>) ?: held
        if (wanted.any { (name, level) -> held[name] != level && !(held[name] == "write" && level == "read") }) {
            return refusal(422, "The permissions requested are not granted to this installation.")
        }
        // GitHub 은 metadata 읽기를 늘 함께 준다
        val granted = wanted + ("metadata" to "read")
        // 길고 점이 든 꼴 — 옛 길이나 꼴을 가정하면 깨진다
        val value = "$TOKEN_MARKER.${UUID.randomUUID()}.${"x".repeat(400)}"
        tokens[value] = Token(installation, ids, granted)
        val body = linkedMapOf<String, Any?>("token" to value, "expires_at" to Instant.now().plusSeconds(3600).toString(), "permissions" to granted, "repository_selection" to "selected")
        if (ids != null) body["repositories"] = installation.repositories.filter { it.id in ids }.map(::described)
        tokenAnswer(body)
        return answer(201, body)
    }

    private fun withToken(request: Request, token: Token): Answer {
        val reachable = token.installation.repositories.filter { token.repositoryIds == null || it.id in token.repositoryIds }
        if (request.isRepositoryList) return answer(200, mapOf("total_count" to reachable.size, "repository_selection" to token.installation.selection, "repositories" to reachable.map(::described)))
        if (request.segments.firstOrNull() != "repos" || request.segments.size < 3) return unknownRequest(request)
        val repository = reachable.firstOrNull { it.owner == request.segments[1] && it.name == request.segments[2] } ?: return refusal(404, "Not Found")
        if (request.rest.isEmpty()) return answer(200, described(repository))
        val contents = token.permissions["contents"]
        if (contents == null || (request.method != "GET" && contents != "write")) return refusal(403, "Resource not accessible by integration")
        if (request.method != "GET" && repository.archived) return refusal(403, "Repository was archived so is read-only.")
        return inRepository(request, repository)
    }

    private fun unknownRequest(request: Request): Answer { unknown += request.toString(); return refusal(404, "Not Found") }

    private fun inRepository(request: Request, repository: GitRecordContractRepository): Answer {
        val rest = request.rest
        val empty = refusal(409, "Git Repository is empty.")
        fun commitJson(commit: GitRecordContractRepository.Commit) = mapOf("sha" to commit.sha, "tree" to mapOf("sha" to commit.tree), "message" to commit.message,
            "author" to mapOf("name" to commit.authorName, "email" to commit.authorEmail), "parents" to commit.parents.map { mapOf("sha" to it) })
        fun wrapped(sha: String) = repository.commits.getValue(sha).let { mapOf("sha" to sha, "commit" to commitJson(it), "parents" to it.parents.map { parent -> mapOf("sha" to parent) }) }
        fun reference(branch: String, sha: String) = mapOf("ref" to "refs/heads/$branch", "object" to mapOf("type" to "commit", "sha" to sha))
        return when {
            request.isTo("GET", "git", "ref", "heads") -> if (repository.isEmpty) empty else rest.drop(3).joinToString("/")
                .let { branch -> repository.branches[branch]?.let { answer(200, reference(branch, it)) } } ?: refusal(404, "Not Found")
            request.isTo("GET", "branches") -> rest.drop(1).joinToString("/")
                .let { branch -> repository.branches[branch]?.let { answer(200, mapOf("name" to branch, "commit" to wrapped(it), "protected" to false)) } } ?: refusal(404, "Branch not found")
            request.isTo("GET", "commits") -> if (repository.isEmpty) empty else rest.drop(1).joinToString("/").removePrefix("heads/")
                .let { name -> (repository.branches[name] ?: name.takeIf(repository.commits::containsKey))?.let { answer(200, wrapped(it)) } } ?: refusal(422, "No commit found for SHA")
            request.isTo("GET", "git", "commits") -> repository.commits[rest.last()]?.let { answer(200, commitJson(it)) } ?: if (repository.isEmpty) empty else refusal(404, "Not Found")
            request.isTo("GET", "git", "trees") -> if (repository.isEmpty) empty else readTree(repository, rest.drop(2).joinToString("/"), "recursive" in request.query)
            request.isTree -> if (repository.isEmpty) empty else writeTree(repository, request.json)
            request.isCommit -> if (repository.isEmpty) empty else writeCommit(repository, request.json)?.let { answer(201, commitJson(it)) } ?: refusal(422, "Tree SHA does not exist")
            request.isTo("PATCH", "git", "refs", "heads") -> {
                val branch = rest.drop(3).joinToString("/")
                val current = repository.branches[branch]
                val next = request.json["sha"] as? String
                when {
                    current == null -> refusal(422, "Reference does not exist")
                    next == null || !repository.commits.containsKey(next) -> refusal(422, "Object does not exist")
                    request.json["force"] != true && !repository.isAncestor(current, next) -> refusal(422, "Update is not a fast forward")
                    else -> { repository.branches[branch] = next; answer(200, reference(branch, next)) }
                }
            }
            request.isContents -> putContents(repository, rest.drop(1).joinToString("/"), request.json)
            else -> unknownRequest(request)
        }
    }

    private fun readTree(repository: GitRecordContractRepository, name: String, recursive: Boolean): Answer {
        val sha = name.takeIf(repository.trees::containsKey) ?: (repository.branches[name] ?: name).let { repository.commits[it]?.tree } ?: return refusal(404, "Not Found")
        fun listed(tree: String, prefix: String): List<Map<String, Any?>> = repository.trees.getValue(tree).entries.sortedBy { it.key }.flatMap { (child, entry) ->
            val type = when (entry.mode) { GitRecordContractRepository.FOLDER -> "tree"; GitRecordContractRepository.SUBMODULE -> "commit"; else -> "blob" }
            val own = mapOf("path" to "$prefix$child", "mode" to entry.mode, "type" to type, "sha" to entry.sha, "url" to "https://api.github.com/repos/${repository.owner}/${repository.name}/git/${type}s/${entry.sha}") +
                if (type == "blob") mapOf("size" to (repository.blobs[entry.sha]?.size ?: 0)) else emptyMap()
            listOf(own) + if (recursive && type == "tree") listed(entry.sha, "$prefix$child/") else emptyList()
        }
        return answer(200, mapOf("sha" to sha, "tree" to listed(sha, ""), "truncated" to truncated(repository, sha, recursive)))
    }

    private fun writeTree(repository: GitRecordContractRepository, body: Map<String, Any?>): Answer {
        val base = body["base_tree"] as String?
        if (base != null && !repository.trees.containsKey(base) && !repository.commits.containsKey(base)) return refusal(422, "base_tree is not a valid tree oid")
        val changes = (body["tree"] as List<*>).map { it as Map<*, *> }.associate { item ->
            val content = item["content"] as String?
            val sha = content?.let { repository.storeBlob(it.toByteArray(Charsets.UTF_8)) } ?: item["sha"] as String?
            item["path"] as String to sha?.let { GitRecordContractRepository.Entry(item["mode"] as String, it) }
        }
        val sha = repository.changedTree(base?.let { repository.commits[it]?.tree ?: it }, changes)
        return answer(201, mapOf("sha" to sha, "truncated" to false, "tree" to emptyList<Any>()))
    }

    private fun writeCommit(repository: GitRecordContractRepository, body: Map<String, Any?>): GitRecordContractRepository.Commit? {
        val tree = (body["tree"] as String).takeIf(repository.trees::containsKey) ?: return null
        val author = body["author"] as Map<*, *>?
        return repository.storeCommit(tree, (body["parents"] as List<*>?).orEmpty().map { it as String }, author?.get("name") as String? ?: "bot[bot]",
            author?.get("email") as String? ?: "bot@github.invalid", body["message"] as String)
    }

    private fun putContents(repository: GitRecordContractRepository, path: String, body: Map<String, Any?>): Answer {
        val branch = body["branch"] as String? ?: repository.defaultBranch
        val parent = repository.branches[branch]
        if (parent != null && path in repository.entries(parent) && body["sha"] == null) return refusal(422, "Invalid request. \"sha\" wasn't supplied.")
        val blob = repository.storeBlob(Base64.getMimeDecoder().decode(body["content"] as String))
        val tree = repository.changedTree(parent?.let { repository.commits.getValue(it).tree }, mapOf(path to GitRecordContractRepository.Entry(GitRecordContractRepository.FILE, blob)))
        val author = (body["author"] ?: body["committer"]) as Map<*, *>?
        val commit = repository.storeCommit(tree, listOfNotNull(parent), author?.get("name") as String? ?: "bot[bot]", author?.get("email") as String? ?: "bot@github.invalid", body["message"] as String)
        repository.branches[branch] = commit.sha
        return answer(201, mapOf("content" to mapOf("path" to path, "sha" to blob), "commit" to mapOf("sha" to commit.sha, "tree" to mapOf("sha" to tree))))
    }
}
