package xyz.junproject.backend.account

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import xyz.junproject.backend.account.GitRecordContractRepository.Companion.FILE
import xyz.junproject.backend.account.GitRecordContractRepository.Entry
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.KeyPair
import java.security.Signature
import java.time.Duration
import java.time.Instant
import java.util.Base64

/** 깃 저장의 시험이 기대는 가짜 GitHub 자체의 시험 — SHA 는 진짜 `git` 으로 낸 값과 견준다. 앱은 띄우지 않는다 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GitRecordContractGitHubTest {
    private val keys = GitRecordContractSettings.APP_KEYS
    private val github = GitRecordContractGitHub(keys.public)
    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
    private lateinit var repository: GitRecordContractRepository
    private lateinit var installation: GitRecordContractInstallation

    @AfterAll fun close() { http.shutdownNow(); github.close() }

    @BeforeEach
    fun prepare() {
        github.reset()
        repository = GitRecordContractRepository(11, "octo", 7, "notes")
        installation = GitRecordContractInstallation(3, "octo", 7, repository).also { github.installations += it }
    }

    private fun jwt(signer: KeyPair = keys, issuer: String = GitRecordContractSettings.CLIENT_ID, issued: Long = -60, expires: Long = 540): String {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val now = Instant.now().epochSecond
        val body = listOf("""{"alg":"RS256","typ":"JWT"}""", """{"iss":"$issuer","iat":${now + issued},"exp":${now + expires}}""").joinToString(".") { encoder.encodeToString(it.toByteArray()) }
        return "$body.${encoder.encodeToString(Signature.getInstance("SHA256withRSA").run { initSign(signer.private); update(body.toByteArray()); sign() })}"
    }

    private fun call(method: String, path: String, token: String, body: Any? = null): Pair<Int, Map<String, Any?>> {
        val text = body?.let { GitRecordContractGitHub.json.writeValueAsString(it) }
        val request = HttpRequest.newBuilder(URI.create("https://api.github.com$path")).header("Authorization", "Bearer $token").header("User-Agent", "contract")
            .method(method, text?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody()).timeout(Duration.ofSeconds(5)).build()
        return http.send(request, HttpResponse.BodyHandlers.ofString()).let { it.statusCode() to GitRecordContractGitHub.objectOf(it.body()) }
    }

    private fun writeToken(): String = call("POST", "/app/installations/3/access_tokens", jwt(), mapOf("repository_ids" to listOf(11), "permissions" to mapOf("contents" to "write"))).second["token"] as String
    private fun entry(text: String) = Entry(FILE, repository.storeBlob(text.toByteArray()))

    @Test
    fun `파일과 폴더와 커밋의 SHA 가 진짜 git 과 같다`() {
        assertEquals("7a44627979a55254e1f25e2bdfcfd8b269868610", GitRecordContractObjects.blobSha("한글\n"))
        // `a.txt` 와 `a0` 사이에 폴더 `a` 가 놓이는 git 의 차례까지
        val tree = repository.treeOf(mapOf("a.txt" to entry("x"), "a/b" to entry("y"), "a0" to entry("z"), "study-record/cs/a.md" to entry("한글\n")))
        assertEquals("18343d135a19141d172e30a0acb1617f2894508c", tree)
        assertEquals("c398637b1405af1d96d073dcb589617f1494d27c", repository.storeCommit(tree, emptyList(), "user", "user@study.invalid", "첫 커밋", at = 1_760_000_000).sha)
    }

    @Test
    fun `JWT 의 서명 · 발급자 · 때가 틀리면 401 이다`() {
        assertEquals(200, call("GET", "/users/octo/installation", jwt()).first)
        listOf("다른 열쇠" to jwt(signer = GitRecordContractSettings.rsa(2048)), "로그인의 client id" to jwt(issuer = "client-id"), "지난 때" to jwt(issued = -700, expires = -1),
            "너무 긴 때" to jwt(expires = 700), "앞날의 발급" to jwt(issued = 60), "꼴이 아님" to "broken").forEach { (what, token) -> assertEquals(401, call("GET", "/users/octo/installation", token).first, what) }
        assertEquals(404, call("GET", "/users/nobody/installation", jwt()).first)
    }

    @Test
    fun `토큰은 청한 저장소와 권한 안에서만 듣는다`() {
        val other = GitRecordContractRepository(12, "octo", 7, "other").also { it.push("a" to "b"); installation.repositories += it }
        repository.push("a" to "b")
        val (status, issued) = call("POST", "/app/installations/3/access_tokens", jwt(), mapOf("repository_ids" to listOf(11), "permissions" to mapOf("contents" to "write")))
        assertEquals(201 to mapOf("contents" to "write", "metadata" to "read"), status to issued["permissions"])
        val token = issued["token"] as String
        assertEquals(1, call("GET", "/installation/repositories", token).second["total_count"])
        assertEquals(200 to 404, call("GET", "/repos/octo/notes/git/ref/heads/main", token).first to call("GET", "/repos/octo/${other.name}/git/ref/heads/main", token).first)
        val reading = call("POST", "/app/installations/3/access_tokens", jwt(), mapOf("permissions" to mapOf("metadata" to "read"))).second["token"] as String
        assertEquals(2, call("GET", "/installation/repositories", reading).second["total_count"])
        assertEquals(403, call("GET", "/repos/octo/notes/git/ref/heads/main", reading).first)
        assertEquals(401, call("GET", "/installation/repositories", "ghs_unknown").first)
        assertEquals(422, call("POST", "/app/installations/3/access_tokens", jwt(), mapOf("repository_ids" to listOf(99))).first)
        installation.suspended = true
        assertEquals(403, call("POST", "/app/installations/3/access_tokens", jwt(), emptyMap<String, Any>()).first)
        assertEquals(404, call("POST", "/app/installations/4/access_tokens", jwt(), emptyMap<String, Any>()).first)
    }

    @Test
    fun `바탕 위의 트리와 커밋과 앞으로만 가는 옮김이 다른 파일을 남긴다`() {
        repository.defaultBranch = "깃/기록 #1"
        val base = repository.push("README.md" to "안녕", "study-record/old.md" to "옛")
        val path = "/repos/octo/notes/git/ref/heads/%EA%B9%83/%EA%B8%B0%EB%A1%9D%20%231"
        val token = writeToken()
        assertEquals(base, (call("GET", path, token).second["object"] as Map<*, *>)["sha"])
        val tree = call("POST", "/repos/octo/notes/git/trees", token, mapOf("base_tree" to repository.head().tree,
            "tree" to listOf(mapOf("path" to "study-record/cs/a.md", "mode" to "100644", "type" to "blob", "content" to "한글\n")))).second["sha"] as String
        assertEquals(base, repository.tip, "트리를 올린 것만으로 브랜치가 움직였다")
        fun commit(parent: String) = call("POST", "/repos/octo/notes/git/commits", token, mapOf("message" to "m", "tree" to tree, "parents" to listOf(parent),
            "author" to mapOf("name" to "octo", "email" to "o@study.invalid"))).second["sha"] as String
        val mine = commit(base)
        val move = path.replace("/ref/", "/refs/")
        val pushed = repository.push("memo.md" to "사용자")
        assertEquals(422, call("PATCH", move, token, mapOf("sha" to mine, "force" to false)).first)
        assertEquals(pushed, repository.tip)
        assertEquals(200, call("PATCH", move, token, mapOf("sha" to commit(pushed), "force" to false)).first)
        assertEquals(mapOf("README.md" to "안녕", "study-record/old.md" to "옛", "study-record/cs/a.md" to "한글\n"), repository.entries().keys.associateWith { repository.text(it) })
        assertEquals(404, call("GET", "/repos/octo/notes/nothing", token).first)
        assertEquals(listOf("GET /repos/octo/notes/nothing"), github.unknown.toList())
    }

    @Test
    fun `트리의 읽기는 재귀와 잘림을 답하고 빈 저장소는 409 이며 첫 파일로 채워진다`() {
        val token = writeToken()
        listOf("GET" to "git/ref/heads/main", "GET" to "git/trees/main", "POST" to "git/trees").forEach { (method, rest) ->
            assertEquals(409, call(method, "/repos/octo/notes/$rest", token, if (method == "POST") mapOf("tree" to emptyList<Any>()) else null).first, rest) }
        assertEquals(201, call("PUT", "/repos/octo/notes/contents/study-record/README.md", token, mapOf("message" to "m", "content" to Base64.getEncoder().encodeToString("첫 글\n".toByteArray()))).first)
        assertEquals("첫 글\n", repository.text("study-record/README.md"))
        repository.pushEntries(mapOf("link" to Entry("120000", repository.storeBlob("x".toByteArray())), "module" to Entry("160000", "a".repeat(40))))
        fun listed(query: String) = (call("GET", "/repos/octo/notes/git/trees/${repository.head().tree}$query", token).second["tree"] as List<*>).map { it as Map<*, *> }
        assertEquals(listOf("link" to "blob", "module" to "commit", "study-record" to "tree"), listed("").map { it["path"] to it["type"] })
        assertEquals(listOf("link", "module", "study-record", "study-record/README.md"), listed("?recursive=1").map { it["path"] })
        github.truncated = { _, _, recursive -> recursive }
        assertEquals(false to true, call("GET", "/repos/octo/notes/git/trees/main", token).second["truncated"] to call("GET", "/repos/octo/notes/git/trees/main?recursive=1", token).second["truncated"])
    }

    @Test
    fun `끼어들기와 답하지 않기와 바깥 호스트의 막음이 듣는다`() {
        github.before = { request -> github.silence.takeIf { request.isInstallationLookup } }
        assertThrows<java.io.IOException> { call("GET", "/users/octo/installation", jwt()) }
        github.before = { github.refusal(500, "broken") }
        assertEquals(500, call("GET", "/users/octo/installation", jwt()).first)
        assertThrows<java.io.IOException> { http.send(HttpRequest.newBuilder(URI.create("https://elsewhere.example/")).build(), HttpResponse.BodyHandlers.ofString()) }
        assertTrue("elsewhere.example" in github.hosts && "api.github.com" in github.hosts, github.hosts.toString())
        assertTrue(github.failures.isEmpty(), github.failures.toString())
    }
}
