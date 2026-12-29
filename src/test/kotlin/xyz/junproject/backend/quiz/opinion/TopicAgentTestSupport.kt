package xyz.junproject.backend.quiz.opinion

import io.mockk.every
import io.mockk.mockk
import jakarta.servlet.http.Cookie
import org.springframework.data.redis.core.ListOperations
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.ValueOperations
import org.springframework.data.redis.core.script.RedisScript
import org.springframework.data.redis.core.types.Expiration
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import tools.jackson.databind.json.JsonMapper
import xyz.junproject.backend.chat.usecase.ChatEvent
import xyz.junproject.backend.chat.usecase.ChatStreamPort
import xyz.junproject.backend.chat.usecase.EscalateFixtures
import xyz.junproject.backend.chat.usecase.EscalateResult
import xyz.junproject.backend.chat.usecase.FakeEscalate
import xyz.junproject.backend.chat.usecase.FakeVisitorQuota
import xyz.junproject.backend.chat.usecase.VisitorQuotaResult
import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.learning.SwitchableTree
import xyz.junproject.backend.owner.api.OwnerCookie
import xyz.junproject.backend.owner.usecase.OwnerJudge
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.progress.usecase.AnswerSubmission
import xyz.junproject.backend.progress.usecase.FakeProgressRecords
import xyz.junproject.backend.progress.usecase.Visitor
import xyz.junproject.backend.quiz.FakeNoteSource
import xyz.junproject.backend.quiz.MutableClock
import xyz.junproject.backend.shared.infra.RequestLog
import xyz.junproject.backend.study.usecase.RedisGradingQuota
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 주제 에이전트(⑩ S4 조각 3 · T5a — 채점 의견 · 진행을 아는 채팅)의 테스트가 함께 쓰는 가짜와 부르기.
 * 명세 `docs/cross-cutting/plans/2026-12-06/learning-path/requirement-spec.md` 의 "조각 3 의 계약" · "조각 3 — 설계 선검증의 반영".
 * 테스트는 앱의 문맥을 세우고 HTTP 로만 본다 — 새 기능의 타입에 기대지 않는다(구현보다 먼저 쓴 테스트).
 */

/**
 * 메모리의 Redis — 문자열 값 · 목록 · TTL 을 흉내 낸다. 여러 스레드에서 불러도 된다.
 * 받는 명령(구현은 이것만 쓴다 — 스크립트 · 파이프라인 · 트랜잭션 · `delete(key, DeleteSpec)` 은 받지 않는다):
 * - 값: `get` · `set`(만료 있음 · 없음) · `setIfAbsent`(만료 있음 · 없음 · [Expiration]) · `increment` · `decrement`(1 · 수) · `getAndDelete`
 * - 키: `delete`(하나 · 여럿) · `unlink` · `hasKey` · `expire`(Duration · 수+단위) · `getExpire` · `keys`(`*` 무늬)
 * - 목록(채팅의 대화 이력): `range` · `rightPush` · `rightPushAll` · `size` · `trim`(뒤의 n 개만 남기기)
 * 만료는 적어 두기만 하고 지우지 않는다(시계를 보지 않는다). 값 · 키에 쓴 명령은 [commands] 에 (명령, 키)로 남는다 — 목록 명령은 남기지 않는다.
 */
class InMemoryRedis {
    val values = ConcurrentHashMap<String, String>()
    val lists = ConcurrentHashMap<String, MutableList<String>>()
    val timeToLive = ConcurrentHashMap<String, Duration>()
    val commands: MutableList<Pair<String, String>> = Collections.synchronizedList(mutableListOf())

    fun clear() {
        values.clear(); lists.clear(); timeToLive.clear(); commands.clear()
    }

    private val lock = Any()

    private fun note(name: String, key: String) { commands += name to key }

    private fun add(key: String, delta: Long): Long = synchronized(lock) {
        val next = (values[key]?.toLong() ?: 0L) + delta
        values[key] = next.toString()
        next
    }

    private fun putIfAbsent(key: String, value: String, expiry: Duration?): Boolean = synchronized(lock) {
        if (values.containsKey(key)) return false
        values[key] = value
        if (expiry != null) timeToLive[key] = expiry
        true
    }

    private fun put(key: String, value: String, expiry: Duration?) = synchronized(lock) {
        values[key] = value
        if (expiry != null) timeToLive[key] = expiry else timeToLive.remove(key)
    }

    private fun remove(key: String): Boolean = synchronized(lock) {
        timeToLive.remove(key)
        (values.remove(key) != null) or (lists.remove(key) != null)
    }

    private fun durationOf(expiration: Expiration): Duration? =
        if (expiration.isPersistent || expiration.isKeepTtl) null else Duration.ofMillis(expiration.expirationTimeInMilliseconds)

    private val valueDelegate = mockk<ValueOperations<String, String>>()
    val valueOperations: ValueOperations<String, String> = object : ValueOperations<String, String> by valueDelegate {
        override fun get(key: Any): String? { note("get", key.toString()); return values[key.toString()] }
        override fun set(key: String, value: String) { note("set", key); put(key, value, null) }
        override fun set(key: String, value: String, timeout: Long, unit: TimeUnit) { note("set", key); put(key, value, Duration.ofMillis(unit.toMillis(timeout))) }
        override fun set(key: String, value: String, timeout: Duration) { note("set", key); put(key, value, timeout) }
        override fun set(key: String, value: String, expiration: Expiration) { note("set", key); put(key, value, durationOf(expiration)) }
        override fun setIfAbsent(key: String, value: String): Boolean { note("setIfAbsent", key); return putIfAbsent(key, value, null) }
        override fun setIfAbsent(key: String, value: String, timeout: Long, unit: TimeUnit): Boolean {
            note("setIfAbsent", key); return putIfAbsent(key, value, Duration.ofMillis(unit.toMillis(timeout)))
        }
        override fun setIfAbsent(key: String, value: String, timeout: Duration): Boolean { note("setIfAbsent", key); return putIfAbsent(key, value, timeout) }
        override fun setIfAbsent(key: String, value: String, expiration: Expiration): Boolean { note("setIfAbsent", key); return putIfAbsent(key, value, durationOf(expiration)) }
        override fun increment(key: String): Long { note("increment", key); return add(key, 1) }
        override fun increment(key: String, delta: Long): Long { note("increment", key); return add(key, delta) }
        override fun decrement(key: String): Long { note("decrement", key); return add(key, -1) }
        override fun decrement(key: String, delta: Long): Long { note("decrement", key); return add(key, -delta) }
        override fun getAndDelete(key: String): String? { note("getAndDelete", key); return synchronized(lock) { timeToLive.remove(key); values.remove(key) } }
    }

    private val listDelegate = mockk<ListOperations<String, String>>()
    val listOperations: ListOperations<String, String> = object : ListOperations<String, String> by listDelegate {
        private fun listOf(key: String) = lists.computeIfAbsent(key) { Collections.synchronizedList(mutableListOf()) }
        override fun range(key: String, start: Long, end: Long): List<String> {
            val items = lists[key]?.toList() ?: return emptyList()
            if (items.isEmpty()) return emptyList()
            val from = (if (start < 0) items.size + start else start).coerceAtLeast(0).toInt()
            val to = (if (end < 0) items.size + end else end).coerceAtMost(items.size - 1L).toInt()
            return if (from > to) emptyList() else items.subList(from, to + 1)
        }
        override fun rightPush(key: String, value: String): Long { val list = listOf(key); list += value; return list.size.toLong() }
        override fun rightPushAll(key: String, vararg values: String): Long { val list = listOf(key); list.addAll(values); return list.size.toLong() }
        override fun rightPushAll(key: String, values: MutableCollection<String>): Long { val list = listOf(key); list.addAll(values); return list.size.toLong() }
        override fun size(key: String): Long = (lists[key]?.size ?: 0).toLong()
        /** 뒤에서 [start] 개만 남기는 꼴(`-n, -1`)만 받는다 */
        override fun trim(key: String, start: Long, end: Long) {
            require(start < 0 && end == -1L) { "trim $start $end" }
            lists[key]?.let { items -> while (items.size > -start) items.removeAt(0) }
        }
    }

    val redis: StringRedisTemplate = mockk<StringRedisTemplate>(relaxed = true).also { template ->
        every { template.opsForValue() } returns valueOperations
        every { template.opsForList() } returns listOperations
        every { template.delete(any<String>()) } answers { note("delete", firstArg()); remove(firstArg()) }
        every { template.delete(any<Collection<String>>()) } answers {
            firstArg<Collection<String>>().count { key -> note("delete", key); remove(key) }.toLong()
        }
        every { template.unlink(any<String>()) } answers { note("unlink", firstArg()); remove(firstArg()) }
        every { template.hasKey(any()) } answers { note("hasKey", firstArg()); values.containsKey(firstArg<String>()) || lists.containsKey(firstArg<String>()) }
        // 한도의 스크립트 둘만 흉내 낸다(원자성은 실제 Redis 의 엔진 테스트가 본다). opsForValue 를 고장 내면 여기도 고장이다
        every { template.execute(any<RedisScript<Any>>(), any<List<String>>(), *anyVararg()) } answers {
            template.opsForValue()
            val counters = secondArg<List<String>>()
            val given = thirdArg<Array<*>>().map { it.toString().toLong() }
            fun countOf(key: String) = values[key]?.toLong() ?: 0L
            when (firstArg<RedisScript<*>>()) {
                RedisGradingQuota.USE_SCRIPT -> synchronized(lock) {
                    val reached = counters.indices.firstOrNull { countOf(counters[it]) >= given[it] }
                    if (reached == null) counters.forEach { key -> note("increment", key); add(key, 1); timeToLive[key] = Duration.ofSeconds(given.last()) }
                    if (reached == null) 0L else reached + 1L
                }
                RedisGradingQuota.GIVE_BACK_SCRIPT -> synchronized(lock) {
                    counters.filter { countOf(it) > 0 }.forEach { key -> note("decrement", key); add(key, -1) }
                    0L
                }
                else -> throw UnsupportedOperationException("모르는 스크립트")
            }
        }
        every { template.expire(any(), any<Duration>()) } answers {
            val key = firstArg<String>()
            if (!lists.containsKey(key)) note("expire", key)
            if (values.containsKey(key) || lists.containsKey(key)) { timeToLive[key] = secondArg(); true } else false
        }
        every { template.expire(any(), any<Long>(), any<TimeUnit>()) } answers {
            val key = firstArg<String>()
            if (!lists.containsKey(key)) note("expire", key)
            if (values.containsKey(key) || lists.containsKey(key)) { timeToLive[key] = Duration.ofMillis(thirdArg<TimeUnit>().toMillis(secondArg())); true } else false
        }
        every { template.getExpire(any()) } answers {
            val key = firstArg<String>()
            when {
                !values.containsKey(key) && !lists.containsKey(key) -> -2L
                else -> timeToLive[key]?.seconds ?: -1L
            }
        }
        every { template.getExpire(any(), any<TimeUnit>()) } answers {
            val key = firstArg<String>()
            when {
                !values.containsKey(key) && !lists.containsKey(key) -> -2L
                else -> timeToLive[key]?.let { secondArg<TimeUnit>().convert(it) } ?: -1L
            }
        }
        every { template.keys(any()) } answers {
            val pattern = Regex(firstArg<String>().split("*").joinToString(".*") { Regex.escape(it) })
            (values.keys + lists.keys).filter { pattern.matches(it) }.toSet()
        }
    }

    /** 값 · 키에 쓴 명령의 이름 — 목록(대화 이력)의 것은 없다 */
    fun commandNames(): List<String> = synchronized(commands) { commands.map { it.first } }
}

/**
 * 가짜 로컬 모델 — 부른 수와 받은 메시지를 남기고 [behave] 가 사건을 내거나 던진다. 기본은 [answering] 의 글.
 * [hold] 를 쓰면 부른 뒤 [release] 때까지 기다린다(만들어지는 중을 만든다).
 */
class ScriptedChatStream : ChatStreamPort {
    val calls = AtomicInteger()
    val messageLists: MutableList<List<Map<String, String>>> = Collections.synchronizedList(mutableListOf())
    @Volatile var behave: (messages: List<Map<String, String>>, onEvent: (ChatEvent) -> Unit) -> Unit = answering(DEFAULT_ANSWER)

    @Volatile private var gate: CountDownLatch? = null
    @Volatile var entered = CountDownLatch(1)
        private set

    /** 다음 부름부터 [release] 때까지 기다린다 — 기다림에 든 것은 [entered] 로 안다 */
    fun hold() {
        gate = CountDownLatch(1)
        entered = CountDownLatch(1)
    }

    fun release() {
        gate?.countDown()
        gate = null
    }

    fun reset() {
        release()
        calls.set(0)
        messageLists.clear()
        behave = answering(DEFAULT_ANSWER)
    }

    override fun stream(requestId: String, messages: List<Map<String, String>>, onEvent: (ChatEvent) -> Unit) {
        calls.incrementAndGet()
        messageLists += messages
        val waiting = gate
        if (waiting != null) {
            entered.countDown()
            waiting.await(30, TimeUnit.SECONDS)
        }
        behave(messages, onEvent)
    }

    companion object {
        const val DEFAULT_ANSWER = "OPINION-MARK 맞은 점: 핵심을 짚었다.\n빠진 점: 예가 없다.\n[권하는 채점: 맞음]"

        /** queued · start 뒤에 [text] 를 두 token 으로 나눠 내고 done */
        fun answering(text: String): (List<Map<String, String>>, (ChatEvent) -> Unit) -> Unit = { _, onEvent ->
            val middle = text.length / 2
            listOf(ChatEvent.Queued(1), ChatEvent.Start, ChatEvent.Token(text.substring(0, middle)), ChatEvent.Token(text.substring(middle)), ChatEvent.Done)
                .forEach(onEvent)
        }
    }
}

/** 판을 지정한 글 읽기를 경로마다 문에 걸 수 있는 글 저장소 — [blocked] 가 참인 경로는 [open] 때까지 기다린다. 나머지는 [inner] 그대로 */
class GateableNotes(val inner: FakeNoteSource) : NoteSourcePort by inner {
    @Volatile var blocked: ((String) -> Boolean)? = null
    @Volatile private var gate = CountDownLatch(0)

    fun close(paths: (String) -> Boolean) {
        gate = CountDownLatch(1)
        blocked = paths
    }

    fun open() {
        gate.countDown()
        blocked = null
    }

    override fun readFileAt(sha: String, path: String): String {
        if (blocked?.invoke(path) == true) gate.await(30, TimeUnit.SECONDS)
        return inner.readFileAt(sha, path)
    }
}

/** 한 문맥의 가짜들 — 테스트 클래스의 동반 객체가 하나를 쥐고 @Primary 빈으로 내놓는다 */
class TopicAgentFakes(val start: Instant) {
    val notes = FakeNoteSource()
    val gateableNotes = GateableNotes(notes)
    val records = FakeProgressRecords()
    val clock = MutableClock(start)
    val requestLog = RequestLog(mockk(relaxed = true))
    val tree = SwitchableTree(gateableNotes, requestLog)
    val redis = InMemoryRedis()
    val chatStream = ScriptedChatStream()
    val escalate = FakeEscalate()
    val visitorQuota = FakeVisitorQuota { VisitorQuotaResult.ALLOWED }
    /** 주인 판정 — 열쇠를 아는 판정(시계는 주인 표시를 만든 때 바로 뒤로 고정) */
    val ownerJudge = OwnerJudge(OWNER_SECRET, Clock.fixed(Instant.ofEpochMilli(1_764_000_000_000L).plusSeconds(60), ZoneOffset.UTC), requestLog)
    private var visitorCount = 0

    /** 테스트마다 — 기록 · Redis · 모델 · 넘김 · 한도 · 시계를 처음으로(글은 그대로) */
    fun reset() {
        gateableNotes.open()
        tree.failing = false
        notes.currentHeadFails = false
        notes.failingPaths.clear()
        notes.failingAt.clear()
        records.failing.clear()
        records.failingAll = false
        records.visitorsByHash.clear()
        records.attempts.clear()
        records.attemptOwners.clear()
        records.calls.clear()
        records.touches.clear()
        redis.clear()
        chatStream.reset()
        escalate.calls.set(0)
        escalate.prompts.clear()
        escalate.deadlines.clear()
        escalate.answer = { EscalateResult.Answered(EscalateFixtures.ANSWER, false) }
        visitorQuota.calls.set(0)
        visitorQuota.addresses.clear()
        visitorQuota.answer = { VisitorQuotaResult.ALLOWED }
        clock.instant = start
    }

    /** 이미 있는 방문자 — 그 쿠키와 줄(가짜 저장소에 바로 넣는다 · 부른 것으로 세지 않는다) */
    fun knownVisitor(today: LocalDate = LocalDate.ofInstant(clock.instant, SEOUL)): Pair<Cookie, Visitor> {
        visitorCount += 1
        val token = "V".repeat(37) + "%06d".format(visitorCount)
        val visitor = records.createVisitor(VisitorToken.hash(token), today, clock.instant)
        records.calls.clear()
        return Cookie(VISITOR_COOKIE, token) to visitor
    }

    /** 시도 한 줄을 바로 넣는다(채점이 있으면 낸 시각 1분 뒤로) */
    fun putAttempt(
        visitor: Visitor, topic: String, number: Int, answer: String, contentSha: String, questionHash: String,
        submittedAt: Instant = clock.instant.minusSeconds(600), grade: Grade? = null, attemptId: UUID = UUID.randomUUID(),
    ): UUID {
        records.put(visitor.id, AnswerSubmission(attemptId, topic, number, answer, contentSha, questionHash), submittedAt)
        if (grade != null) records.putGrade(attemptId, grade, submittedAt.plusSeconds(60))
        return attemptId
    }

    companion object {
        val SEOUL: ZoneId = ZoneId.of("Asia/Seoul")
        const val VISITOR_COOKIE = "study_visitor"
        const val OWNER_SECRET = "0123456789abcdef0123456789abcdef"
        /** [OWNER_SECRET] 로 서명한 주인 표시(채팅의 넘김 테스트와 같은 값) */
        const val OWNER_MARK = "ow1.1764000000000.SsdDQjHHXxd2qHi5SeD58PoS0zumVJNEKlcZgUAgM54"
        const val ADDRESS_HEADER = "X-Visitor-Address"
        const val ADDRESS = "203.0.113.7"

        val ownerCookie: Cookie get() = Cookie(OwnerCookie.NAME, OWNER_MARK)

        /** 스프링 문맥의 공통 속성 — DB 는 아무도 듣지 않는 자리(공부 기록은 가짜 저장소) */
        const val DATABASE_URL = "study.db.url=jdbc:postgresql://127.0.0.1:1/study"
        const val DATABASE_USER = "study.db.user=study"
        const val DATABASE_PASSWORD = "study.db.password=unused"
        const val REDIS_HEALTH_OFF = "management.health.redis.enabled=false"
    }
}

/** SSE 사건 하나 — [data] 는 사건의 JSON 글 */
data class StreamEvent(val name: String, val data: String) {
    @Suppress("UNCHECKED_CAST")
    fun field(name: String): Any? = (SseReading.json.readValue(data, Map::class.java) as Map<String, Any?>)[name]
}

/** 응답 하나 — 스트림이면 [events] 가 차고, 스트림이 아니면(거절) [body] 가 JSON 봉투 */
data class StreamedResponse(val status: Int, val body: String, val events: List<StreamEvent>, val response: MockHttpServletResponse) {
    val streamed: Boolean get() = events.isNotEmpty()
    val tokens: String get() = events.filter { it.name == "token" }.joinToString("") { it.field("text") as String }
    val tokenCount: Int get() = events.count { it.name == "token" }
    fun has(name: String): Boolean = events.any { it.name == name }
    fun errorCodes(): List<Any?> = events.filter { it.name == "error" }.map { it.field("code") }

    @Suppress("UNCHECKED_CAST")
    fun errorCode(): Any? = runCatching { ((SseReading.json.readValue(body, Map::class.java) as Map<String, Any?>)["error"] as Map<String, Any?>?)?.get("code") }.getOrNull()
}

object SseReading {
    val json: JsonMapper = JsonMapper.builder().build()

    fun parse(body: String): List<StreamEvent> = body.split("\n\n").mapNotNull { block ->
        val lines = block.lines()
        val name = lines.firstOrNull { it.startsWith("event:") }?.removePrefix("event:")?.trim() ?: return@mapNotNull null
        val data = lines.filter { it.startsWith("data:") }.joinToString("\n") { it.removePrefix("data:") }
        StreamEvent(name, data)
    }

    /** 스트림이 끝났나 — done 또는 error 사건이 왔다 */
    fun finished(body: String): Boolean = body.contains("event:done") || body.contains("event:error")

    /** 요청을 보내고 스트림이면 끝(done · error)까지 기다린다 — 스트림이 아니면 그대로 */
    fun send(mockMvc: MockMvc, builder: MockHttpServletRequestBuilder, waitMillis: Long = 10_000): StreamedResponse =
        await(mockMvc.perform(builder).andReturn(), waitMillis)

    /** 보내기만 한다(스트림이 막혀 있어도 돌아온다) */
    fun start(mockMvc: MockMvc, builder: MockHttpServletRequestBuilder): MvcResult = mockMvc.perform(builder).andReturn()

    fun await(result: MvcResult, waitMillis: Long = 10_000): StreamedResponse {
        if (result.request.isAsyncStarted) {
            val deadline = System.currentTimeMillis() + waitMillis
            while (System.currentTimeMillis() < deadline && !finished(result.response.getContentAsString(Charsets.UTF_8))) Thread.sleep(5)
        }
        val body = result.response.getContentAsString(Charsets.UTF_8)
        return StreamedResponse(result.response.status, body, parse(body), result.response)
    }

    /** `POST /api/quiz/opinions` — 본문은 [body](JSON 글 그대로) */
    fun opinionRequest(body: String, vararg cookies: Cookie): MockHttpServletRequestBuilder =
        MockMvcRequestBuilders.post("/api/quiz/opinions").contentType(MediaType.APPLICATION_JSON).accept(MediaType.TEXT_EVENT_STREAM)
            .content(body.toByteArray(Charsets.UTF_8)).apply { if (cookies.isNotEmpty()) cookie(*cookies) }

    fun opinionRequest(attemptId: UUID, vararg cookies: Cookie): MockHttpServletRequestBuilder =
        opinionRequest("""{"attempt_id":"$attemptId"}""", *cookies)

    /** `POST /api/chat`(SSE) */
    fun chatRequest(docPath: String, question: String, vararg cookies: Cookie, companionDocPath: String? = null): MockHttpServletRequestBuilder {
        val body = linkedMapOf<String, Any?>("doc_path" to docPath, "question" to question)
        if (companionDocPath != null) body["companion_doc_path"] = companionDocPath
        return MockMvcRequestBuilders.post("/api/chat").contentType(MediaType.APPLICATION_JSON).accept(MediaType.TEXT_EVENT_STREAM)
            .content(json.writeValueAsString(body).toByteArray(Charsets.UTF_8)).apply { if (cookies.isNotEmpty()) cookie(*cookies) }
    }

    /** JSON 응답의 봉투 */
    @Suppress("UNCHECKED_CAST")
    fun envelope(response: MockHttpServletResponse): Map<String, Any?> = json.readValue(response.getContentAsString(Charsets.UTF_8), Map::class.java) as Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    fun data(response: MockHttpServletResponse): Map<String, Any?> {
        check(response.status == 200) { "${response.status} ${response.getContentAsString(Charsets.UTF_8)}" }
        return envelope(response)["data"] as Map<String, Any?>
    }
}
