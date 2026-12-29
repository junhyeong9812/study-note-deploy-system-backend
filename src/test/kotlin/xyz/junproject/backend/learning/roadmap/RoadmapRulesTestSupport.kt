package xyz.junproject.backend.learning.roadmap

import com.sun.net.httpserver.HttpServer
import jakarta.servlet.http.Cookie
import org.springframework.dao.DataAccessResourceFailureException
import tools.jackson.databind.json.JsonMapper
import xyz.junproject.backend.learning.SwitchableTree
import xyz.junproject.backend.learning.report.ReportFixture
import xyz.junproject.backend.learning.report.ReportWorld
import xyz.junproject.backend.progress.AccountLoginSupport
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.progress.usecase.AnswerSubmission
import xyz.junproject.backend.progress.usecase.ProgressRecords
import xyz.junproject.backend.progress.usecase.StudyProgressService
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.time.Instant
import java.time.LocalDate
import java.util.Collections
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/*
 * 로드맵 에이전트의 규칙 시험(설계 study-note `docs/cross-cutting/plans/2026-12-24/roadmap-agent/design.md` 의 I1 ~ I13 · 5.2 · 5.4)이 함께 쓰는 것.
 * 앱이 조립한 그대로(RoadmapConfiguration · ClaudeRunnerClient)를 부르고, 실행 자리만 소켓을 여는 가짜로 둔다 — HTTP 의 입구와 실행 자리가 받은 것으로만 본다.
 */

/** 소켓을 여는 가짜 실행 자리 — 받은 요청을 남기고 [respond] 의 (상태, 몸)을 돌려준다 */
class StubRunner : AutoCloseable {
    data class Received(val path: String, val secret: String?, val body: Map<String, Any?>) {
        val purpose get() = body["purpose"]
        val prompt get() = body["prompt"] as String
    }

    private val json = JsonMapper.builder().build()
    val received: MutableList<Received> = Collections.synchronizedList(mutableListOf())
    @Volatile var respond: (Received) -> Pair<Int, String> = { answered("답\n[추천: 없음]") }
    private val threads = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 16).also { server ->
        server.executor = threads
        server.createContext("/") { exchange ->
            exchange.use {
                @Suppress("UNCHECKED_CAST")
                val request = Received(it.requestURI.path, it.requestHeaders.getFirst("X-Claude-Runner-Secret"),
                    json.readValue(it.requestBody.readAllBytes(), Map::class.java) as Map<String, Any?>)
                received += request
                val (status, body) = respond(request)
                val bytes = body.toByteArray(Charsets.UTF_8)
                it.responseHeaders.add("Content-Type", "application/json")
                it.sendResponseHeaders(status, bytes.size.toLong())
                it.responseBody.write(bytes)
            }
        }
        server.start()
    }
    val url get() = "http://127.0.0.1:${server.address.port}"

    /** 로드맵 용도로 받은 것 */
    fun roadmap(): List<Received> = synchronized(received) { received.filter { it.purpose == "roadmap" } }

    fun answered(text: String, truncated: Boolean = false): Pair<Int, String> = 200 to json.writeValueAsString(mapOf("success" to true, "data" to mapOf(
        "text" to text, "purpose" to "roadmap", "request_id" to "r", "duration_ms" to 12, "usage" to null, "truncated" to truncated)))

    fun refused(status: Int, code: String): Pair<Int, String> = status to """{"success":false,"error":{"code":"$code"}}"""

    override fun close() {
        server.stop(0)
        threads.shutdownNow()
    }

    companion object {
        const val SECRET = "0123456789abcdef0123456789abcdef-stub"
    }
}

/** 기록 저장소의 모든 부름을 지나는 자리 — 부른 뒤에 일을 끼우고([afterCall]) 이름으로 장애를 낸다([failing]) */
class RecordsProbe(private val inner: ProgressRecords) {
    val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val failing: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
    /** (이름, 이번 준비 뒤로 몇 번째 부름인가 — 1 부터) */
    @Volatile var afterCall: ((String, Int) -> Unit)? = null

    val records: ProgressRecords = Proxy.newProxyInstance(ProgressRecords::class.java.classLoader, arrayOf(ProgressRecords::class.java)) { _, method, arguments ->
        if (method.name in failing) throw DataAccessResourceFailureException("connection refused (fake)")
        val result = try {
            method.invoke(inner, *(arguments ?: emptyArray()))
        } catch (failure: InvocationTargetException) {
            throw failure.targetException
        }
        calls += method.name
        afterCall?.invoke(method.name, calls.size)
        result
    } as ProgressRecords

    fun reset() {
        calls.clear()
        failing.clear()
        afterCall = null
    }
}

/** 저장소의 방문자 하나 */
data class Learner(val cookie: Cookie, val id: Long) {
    val tokenHash: String get() = VisitorToken.hash(cookie.value)
}

/** 한 시험 클래스의 자료 — 글 · 시계 · 로그 · HTTP 부르기는 [ReportWorld] 의 것, 기록은 [stored](메모리 또는 실제 PostgreSQL) */
class RoadmapBed(val helper: ReportWorld, val stored: ProgressRecords) : AutoCloseable {
    val probe = RecordsProbe(stored)
    val runner = StubRunner()
    val progress by lazy { StudyProgressService(probe.records, helper.clock, helper.logs.requestLog, accountSessions = AccountLoginSupport.SESSIONS) }
    val tree by lazy { SwitchableTree(helper.notes, helper.logs.requestLog) }

    /** 로그인하지 않은 방문자 */
    fun anonymous(lastVisitOn: LocalDate = helper.today()): Learner {
        val token = "M" + (UUID.randomUUID().toString() + UUID.randomUUID().toString()).replace("-", "").take(42)
        val created = stored.createVisitor(VisitorToken.hash(token), lastVisitOn, helper.clock.instant())
        return Learner(Cookie(ReportWorld.VISITOR_COOKIE, token), created.id)
    }

    /** 로그인한 사람 — [owner] 가 거짓이면 승인된 가입자 */
    fun visitor(lastVisitOn: LocalDate = helper.today(), owner: Boolean = true): Learner {
        val anonymous = anonymous(lastVisitOn)
        return Learner(AccountLoginSupport.logIn(stored, anonymous.cookie, helper.clock.instant(), owner, lastVisitOn), anonymous.id)
    }

    fun attempt(learner: Learner, topic: String, number: Int, grade: Grade?, at: Instant): UUID {
        val attemptId = UUID.randomUUID()
        val hash = ReportFixture.questionsAt(helper.notes, helper.notes.head, topic).single { it.number == number }.hash
        stored.recordAttempt(learner.id, AnswerSubmission(attemptId, topic, number, "${ReportFixture.LEARNER_MARK} 위키 답 $topic $number", helper.notes.head, hash), at)!!
        if (grade != null) stored.recordGrade(learner.id, attemptId, grade, at.plusSeconds(60))
        return attemptId
    }

    /** 그 주제의 질문을 모두 맞음으로 */
    fun complete(learner: Learner, topic: String, at: Instant) =
        ReportFixture.questionsAt(helper.notes, helper.notes.head, topic).forEachIndexed { index, question ->
            attempt(learner, topic, question.number, Grade.CORRECT, at.plusSeconds(60L * index))
        }

    /** 요청을 처리하는 스레드와 다른 스레드에서 끝까지 돌린다 — 요청 안에 다른 요청을 끼울 때 */
    fun aside(work: () -> Unit) {
        val executor = Executors.newSingleThreadExecutor()
        try { executor.submit(work).get(30, TimeUnit.SECONDS) } finally { executor.shutdownNow() }
    }

    override fun close() {
        runner.close()
        helper.logs.close()
    }
}
