package xyz.junproject.backend.chat.usecase

import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.stereotype.Service
import tools.jackson.databind.ObjectMapper
import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.shared.infra.RequestLog
import java.time.Duration

/**
 * 채팅 오케스트레이션 (chat-design):
 * 대화 상태의 정본 = Redis(chat:{session}:{path}, TTL 7일) · 문서의 정본 = git(경로만 받음)
 * 컨텍스트 = 문서 원문(system — 함께 보는 글이 있으면 그 다음에) + 최근 이력 N턴 + 새 질문
 */
@Service
class ChatService(
    private val source: NoteSourcePort,
    private val chatStream: ChatStreamPort,
    private val escalate: EscalatePort,
    private val redis: StringRedisTemplate,
    private val requestLog: RequestLog,
    private val objectMapper: ObjectMapper,
    /** 넘김의 마감(요청을 받은 때부터 170초) · 단추의 기한(135초)을 재는 시계 — 테스트가 바꾼다 */
    private val clock: java.time.Clock,
    /** 방문자 한도의 계수 — 주지 않으면 늘 닫는다(방문자를 넘기지 않는다) */
    private val visitorQuota: VisitorQuotaPort = VisitorQuotaPort.CLOSED,
    /** 진행을 아는 채팅의 조각 — 주지 않으면 늘 없다(지금의 프롬프트 그대로) */
    private val learnerProgress: LearnerProgressPort = LearnerProgressPort.NONE,
) {
    @org.springframework.beans.factory.annotation.Autowired
    constructor(source: NoteSourcePort, chatStream: ChatStreamPort, escalate: EscalatePort, redis: StringRedisTemplate,
                requestLog: RequestLog, objectMapper: ObjectMapper, visitorQuota: VisitorQuotaPort, learnerProgress: LearnerProgressPort) :
        this(source, chatStream, escalate, redis, requestLog, objectMapper, java.time.Clock.systemUTC(), visitorQuota, learnerProgress)

    constructor(source: NoteSourcePort, chatStream: ChatStreamPort, escalate: EscalatePort, redis: StringRedisTemplate,
                requestLog: RequestLog, objectMapper: ObjectMapper) :
        this(source, chatStream, escalate, redis, requestLog, objectMapper, java.time.Clock.systemUTC())

    companion object {
        const val HISTORY_TURNS = 10          // 모델에 싣는 최근 항목 수 [구현 검증]
        const val DOC_CONTEXT_CHARS = 12_000  // 문서 컨텍스트 상한(함께 보는 글이 있으면 두 글의 합) [구현 검증]
        val TTL: Duration = Duration.ofDays(7)
        /** 자동 넘김의 마감 — 요청을 받은 때부터(명세 §20.3) */
        val AUTO_ESCALATION_DEADLINE: Duration = Duration.ofSeconds(170)
        /** 마감까지 이보다 적게 남았으면 넘기지 않는다 */
        val AUTO_ESCALATION_MINIMUM: Duration = Duration.ofSeconds(20)
        /** 단추의 기한(명세 §20.4) */
        val BUTTON_DEADLINE: Duration = Duration.ofSeconds(135)
        /** 프롬프트에 싣는 문서의 상한 · 프롬프트 전체의 상한(실행 자리의 상한 — 명세 §20.2 · §21-6) */
        const val PROMPT_DOCUMENT_CHARS = 40_000
        const val PROMPT_CHARS = 60_000
        /** 문서를 잘랐을 때 붙이는 한 줄 */
        const val DOCUMENT_CUT_NOTICE = "…(문서가 길어 앞부분만 실었다)"
        /** 프롬프트의 첫 줄 */
        const val PROMPT_LEAD = "다음 공부 노트 문서에 대한 질문에 정확하고 간결하게 한국어로 답해줘."
        /** 이력에서 Claude 의 답을 가르는 값 */
        const val CLAUDE_SOURCE = "claude"

        /** 대화 이력의 키 `chat:{session}:{문서 경로}` — 키 꼴은 여기 한 곳(이력 지우기의 [historyKeyPattern] 도 이것을 쓴다) */
        private const val HISTORY_KEY_PREFIX = "chat:"
        /** `chat_session` 값의 꼴(UUID 의 글자) — 꼴이 틀린 값은 세션으로 쓰지 않는다 */
        private val SESSION_ID = Regex("^[0-9a-f-]{36}$")

        fun isSessionId(value: String): Boolean = SESSION_ID.matches(value)

        /**
         * 주 글 · 함께 보는 글의 글자 몫 — 합은 [limit] 이하. 각자 절반을 몫으로 받고, 한쪽이 몫보다 짧으면 남는 만큼 다른 쪽이 쓴다.
         * 함께 보는 글이 없으면([companionLength] 0) 주 글이 [limit] 를 다 쓴다. 돌려주는 것 = (주 글의 몫, 함께 보는 글의 몫)
         */
        fun documentShares(mainLength: Int, companionLength: Int, limit: Int): Pair<Int, Int> {
            val companionShare = minOf(companionLength, maxOf(limit - limit / 2, limit - mainLength))
            return minOf(mainLength, limit - companionShare) to companionShare
        }

        fun historyKey(sessionId: String, docPath: String) = "$HISTORY_KEY_PREFIX$sessionId:$docPath"

        /** 그 세션의 이력 키 전부를 찾는 SCAN 패턴 — 꼴이 맞는 세션만 받는다(꼴의 글자에는 패턴 글자 `*` `?` `[` 가 없다) */
        fun historyKeyPattern(sessionId: String): String {
            require(isSessionId(sessionId)) { "not a chat session id" }
            return "$HISTORY_KEY_PREFIX$sessionId:*"
        }
    }

    private fun key(sessionId: String, docPath: String) = historyKey(sessionId, docPath)

    /** 이력의 항목 — [source] 는 Claude 의 답에만 `"claude"`(로컬의 답 · 질문 · 옛 항목에는 칸이 없다) */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    data class ChatMessage(val role: String, val content: String, val source: String? = null)

    fun history(sessionId: String, docPath: String): List<ChatMessage> =
        redis.opsForList().range(key(sessionId, docPath), 0, -1).orEmpty()
            .map { objectMapper.readValue(it, ChatMessage::class.java) }

    /** 질문 · 답 두 줄을 한 명령(RPUSH 에 두 값)으로 — 질문만 남는 일이 없게(명세 §21-8) */
    private fun appendExchange(sessionId: String, docPath: String, question: ChatMessage, answer: ChatMessage) {
        val redisKey = key(sessionId, docPath)
        redis.opsForList().rightPushAll(redisKey, objectMapper.writeValueAsString(question), objectMapper.writeValueAsString(answer))
        redis.expire(redisKey, TTL)           // 대화가 이어지는 동안 수명 연장
    }

    /** 함께 보는 글 — 읽지 못하면 warning 한 줄을 남기고 null(빼고 주 글만으로 답한다) */
    private fun readCompanion(requestId: String, companionDocPath: String): String? = try {
        source.readFile(companionDocPath)
    } catch (error: Exception) {
        requestLog.log(requestId, "chat companion document left out: unreadable (${error.javaClass.simpleName})", "warning")
        null
    }

    /**
     * 진행 조각 — 방문자 쿠키가 없으면 묻지 않는다. 만들다 실패하면(어느 예외든) WARN 한 줄과 null(조각 없이 답한다 — 채팅을 실패로 만들지 않는다)
     */
    private fun learnerProgressOf(requestId: String, visitorToken: String?, docPath: String): String? {
        if (visitorToken == null) return null
        return try {
            learnerProgress.fragmentFor(requestId, visitorToken, docPath)
        } catch (error: Exception) {
            requestLog.log(requestId, "chat learner progress left out: ${error.javaClass.simpleName}", "warning")
            null
        }
    }

    /** 글(들) 뒤에 붙는 진행 조각의 자리 — 없으면 빈 글자(지금의 꼴 그대로) */
    private fun progressPartOf(progressFragment: String?): String = if (progressFragment == null) "" else "\n\n$progressFragment"

    /** 진행 조각이 있으면 그 몫(빈 줄 포함)만큼 글의 몫이 준다 — 글 + 조각의 합이 [DOC_CONTEXT_CHARS] 이하(system 메시지가 지금보다 길어지지 않는다) */
    private fun buildMessages(requestId: String, docPath: String, companionDocPath: String?,
                              historyItems: List<ChatMessage>, question: String, progressFragment: String? = null): List<Map<String, String>> {
        val document = try { source.readFile(docPath) } catch (_: Exception) { "" }
        val companion = companionDocPath?.let { readCompanion(requestId, it) }
        val progressPart = progressPartOf(progressFragment)
        val (documentShare, companionShare) = documentShares(document.length, companion?.length ?: 0, DOC_CONTEXT_CHARS - progressPart.length)
        val companionPart = if (companion == null) "" else "\n\n[문서: $companionDocPath]\n${companion.take(companionShare)}"
        val system = "너는 공부 노트 위키의 문서 도우미다. 아래 문서를 근거로 한국어로 답한다. " +
            "문서에 없는 내용은 추측하지 말고 문서에 없다고 말한다.\n\n[문서: $docPath]\n${document.take(documentShare)}$companionPart$progressPart"
        return buildList {
            add(mapOf("role" to "system", "content" to system))
            historyItems.takeLast(HISTORY_TURNS).forEach {
                add(mapOf("role" to it.role, "content" to it.content))
            }
            add(mapOf("role" to "user", "content" to question))
        }
    }

    /**
     * 스트리밍 응답 — llm 이벤트를 onEvent로 그대로 흘린다.
     * 이력은 답변이 정상 완료(Done)된 경우에만 남긴다 — 대기 중 이탈·오류는 기록하지 않는다.
     *
     * [owner]: 컨트롤러가 스트림 전에 판정한 주인 여부. [receivedAt]: 요청을 받은 시각(넘김의 마감은 여기서 170초).
     * [visitorAddress]: 방문자 주소([xyz.junproject.backend.chat.domain.VisitorAddress.normalize] 를 거친 값 — 여기서 다시 정규화하지 않는다) · 모르면 null.
     * 로컬 모델의 첫 시도가 연결 단계에서 실패했고([LlmUnreachable.neverConnected]) 자동 넘김을 할 수 있고 20초 이상 남았으며
     * 주인이거나 한도 안의 방문자면 Claude 로 넘긴다 — escalated → token → (truncated) → done, 거절이면 error(claude_*). 그 밖에는 LlmUnreachable 을 그대로 던진다.
     * [companionDocPath]: 함께 보는 글(컨트롤러가 검증한 값 · `docPath` 와 같으면 null 로 받는다) — 프롬프트에만 싣고 이력의 키는 [docPath] 그대로.
     * [visitorToken]: `study_visitor` 쿠키의 값(없으면 null) — 진행 조각에만 쓴다(이력의 키 · 요청의 꼴은 그대로)
     */
    fun chat(requestId: String, sessionId: String, docPath: String, question: String,
             owner: Boolean = false, receivedAt: java.time.Instant? = null,
             visitorAddress: String? = null, companionDocPath: String? = null, visitorToken: String? = null,
             onEvent: (ChatEvent) -> Unit) {
        val progressFragment = learnerProgressOf(requestId, visitorToken, docPath)
        val messages = buildMessages(requestId, docPath, companionDocPath, history(sessionId, docPath), question, progressFragment)
        val answer = StringBuilder()
        var completed = false
        var failure: String? = null
        try {
            try {
                chatStream.stream(requestId, messages) { event ->
                    when (event) {
                        is ChatEvent.Token -> answer.append(event.text)
                        is ChatEvent.Done -> completed = true
                        is ChatEvent.Error -> failure = event.code
                        is ChatEvent.Queued, is ChatEvent.Start -> Unit   // 대기 로그는 대기열 소유자(llm)가 남긴다
                        is ChatEvent.Escalated, is ChatEvent.Truncated -> Unit   // 로컬 모델은 내지 않는다(Claude 로 넘길 때 backend 가 낸다)
                    }
                    onEvent(event)
                }
            } catch (unreachable: LlmUnreachable) {
                val deadline = (receivedAt ?: clock.instant()).plus(AUTO_ESCALATION_DEADLINE)
                if (!canAutoEscalate(unreachable, deadline)) throw unreachable
                // 주인은 계수를 묻지 않는다 · 방문자는 센 뒤에 부른다(명세 불변식 2)
                if (!owner && !visitorQuotaAllows(requestId, visitorAddress)) throw unreachable
                escalateInStream(requestId, sessionId, docPath, companionDocPath, question, deadline, progressFragment, onEvent)
                return
            }
        } finally {
            // 완료 기준은 llm의 done — 마지막 전달이 실패(브라우저 이탈)해도 완성된 답은 남긴다
            if (completed) {
                appendExchange(sessionId, docPath, ChatMessage("user", question), ChatMessage("assistant", answer.toString()))
                requestLog.log(requestId, "chat ok $docPath question=${question.length}chars answer=${answer.length}chars")
            }
        }
        if (!completed) {
            requestLog.log(requestId, "chat ended without answer: ${failure ?: "no terminal event"}", "warning")
        }
    }

    /** 주인 · 방문자 공통의 넘김 조건 셋 — 첫 시도의 연결 단계 실패 · 자동 넘김을 할 수 있는 곳(실행 자리) · 마감까지 20초 이상 */
    private fun canAutoEscalate(unreachable: LlmUnreachable, deadline: java.time.Instant): Boolean =
        unreachable.neverConnected && escalate.autoEscalation &&
            Duration.between(clock.instant(), deadline) >= AUTO_ESCALATION_MINIMUM

    /**
     * 방문자의 한도 — 주소를 모르면 묻지 않고 닫는다. 계수가 던지면 닫는다(예외의 글은 남기지 않는다 — 주소가 섞일 수 있다).
     * 로그는 `visitor escalation: <낱말>` 한 줄뿐(주소 · 해시를 싣지 않는다 — 명세 불변식 7). 참이면 이미 센 것이다(되돌리지 않는다)
     */
    private fun visitorQuotaAllows(requestId: String, visitorAddress: String?): Boolean {
        val word = if (visitorAddress == null) "no_address" else try {
            visitorQuota.tryUse(visitorAddress).word
        } catch (_: Exception) {
            VisitorQuotaResult.COUNTER_UNAVAILABLE.word
        }
        // 계수가 답하지 못해 닫은 것만 warning — 운영에서 묻히지 않게(다른 낱말은 info)
        requestLog.log(requestId, "visitor escalation: $word", if (word == VisitorQuotaResult.COUNTER_UNAVAILABLE.word) "warning" else "info")
        return word == VisitorQuotaResult.ALLOWED.word
    }

    /** 자동 넘김 — escalated → token → (truncated) → done, 거절이면 escalated → error(claude_*). Claude 의 답은 이력을 먼저 쓰고 보낸다 */
    private fun escalateInStream(requestId: String, sessionId: String, docPath: String, companionDocPath: String?, question: String,
                                 deadline: java.time.Instant, progressFragment: String?, onEvent: (ChatEvent) -> Unit) {
        onEvent(ChatEvent.Escalated)
        when (val result = askClaude(requestId, sessionId, docPath, companionDocPath, question, deadline, auto = true, progressFragment)) {
            is EscalateResult.Answered -> {
                onEvent(ChatEvent.Token(result.text))
                if (result.truncated) onEvent(ChatEvent.Truncated)
                onEvent(ChatEvent.Done)
            }
            is EscalateResult.Refused -> onEvent(ChatEvent.Error(streamCodeOf(result.reason)))
        }
    }

    /**
     * 단추 — 주인 판정 · 검증은 컨트롤러가 한 뒤. 기한 135초. 답이면 이력 두 줄(Claude 의 답에 source). 부를 곳이 없으면 IllegalStateException.
     * [visitorToken]: `study_visitor` 쿠키의 값 — 진행 조각에만 쓴다
     */
    fun escalateAnswer(requestId: String, sessionId: String, docPath: String, question: String,
                       companionDocPath: String? = null, visitorToken: String? = null): EscalateResult {
        check(escalate.available) { "claude escalation unavailable" }
        val progressFragment = learnerProgressOf(requestId, visitorToken, docPath)
        return askClaude(requestId, sessionId, docPath, companionDocPath, question, clock.instant().plus(BUTTON_DEADLINE), auto = false, progressFragment)
    }

    /**
     * 다른 경로(채점 의견)의 자동 넘김 — 채팅의 자동 넘김과 같은 판정(첫 시도의 연결 단계 실패 · 자동 넘김을 할 수 있는 곳 · [receivedAt] 부터의 마감에
     * 20초 이상 남음 · 주인이거나 한도 안의 방문자 — 주소를 모르면 넘기지 않는다. [owner] 는 앞의 셋을 지난 뒤에만 묻는다)과 같은 방문자 한도의 계수(채팅과 함께 센다 · 되돌리지 않는다).
     * 넘기지 않으면 null. 넘기면 Claude 의 결과 — 채팅의 이력에는 쓰지 않는다. 프롬프트는 부르는 쪽의 것(상한을 넘거나 UTF-8 로 바꿀 수 없으면 부르지 않고 rejected).
     * 기다리는 동안 끊기면(InterruptedException) 그대로 올린다
     */
    fun escalateElsewhere(requestId: String, unreachable: LlmUnreachable, prompt: String, owner: () -> Boolean,
                          receivedAt: java.time.Instant, visitorAddress: String?): EscalateResult? {
        val deadline = receivedAt.plus(AUTO_ESCALATION_DEADLINE)
        if (!canAutoEscalate(unreachable, deadline)) return null
        if (!owner() && !visitorQuotaAllows(requestId, visitorAddress)) return null
        val cleanPrompt = encodable(prompt)
        if (cleanPrompt.length > PROMPT_CHARS || !strictlyEncodable(cleanPrompt)) {
            requestLog.log(requestId, "claude not run: prompt over $PROMPT_CHARS chars or not encodable auto=true", "error")
            return EscalateResult.Refused(EscalateRefusal.REJECTED)
        }
        val startedAt = clock.instant()
        val result = escalate.ask(requestId, cleanPrompt, deadline)
        logRun(requestId, result, auto = true, Duration.between(startedAt, clock.instant()).toMillis())
        return result
    }

    /**
     * Claude 를 한 번 부른다(단추 · 자동 넘김 공통). 문서를 읽지 못하면 부르지 않고 unavailable(함께 보는 글은 읽지 못하면 빼고 부른다) · 프롬프트가 상한을 넘으면 부르지 않고 rejected.
     * 답이면 질문 · 답(source=claude)을 이력에 쓴 뒤 돌려준다. 기다리는 동안 끊기면(InterruptedException) 그대로 올린다 — 이력을 쓰지 않는다
     */
    private fun askClaude(requestId: String, sessionId: String, docPath: String, companionDocPath: String?, question: String,
                          deadline: java.time.Instant, auto: Boolean, progressFragment: String? = null): EscalateResult {
        val document = try {
            source.readFile(docPath)
        } catch (_: Exception) {
            requestLog.log(requestId, "claude not run: document unreadable auto=$auto", "warning")
            return EscalateResult.Refused(EscalateRefusal.UNAVAILABLE)
        }
        val companion = companionDocPath?.let { readCompanion(requestId, it) }
        val prompt = promptOf(docPath, document, companionDocPath, companion, history(sessionId, docPath), question, progressFragment) ?: run {
            requestLog.log(requestId, "claude not run: prompt over $PROMPT_CHARS chars or not encodable auto=$auto", "error")
            return EscalateResult.Refused(EscalateRefusal.REJECTED)
        }
        val startedAt = clock.instant()
        val result = try {
            escalate.ask(requestId, prompt, deadline)
        } catch (gone: InterruptedException) {
            // 기다리다 끊겼다 — 실행 자리의 한도는 쓰였을 수 있다(사용량을 맞춰 볼 때 빠지지 않게 한 줄). 이력은 쓰지 않는다
            requestLog.log(requestId, "claude run: result=abandoned auto=$auto duration_ms=${Duration.between(startedAt, clock.instant()).toMillis()}", "warning")
            throw gone
        }
        val durationMillis = Duration.between(startedAt, clock.instant()).toMillis()
        if (result is EscalateResult.Answered) {
            appendExchange(sessionId, docPath, ChatMessage("user", question), ChatMessage("assistant", result.text, CLAUDE_SOURCE))
        }
        logRun(requestId, result, auto, durationMillis)
        return result
    }

    /**
     * 프롬프트 — 안내 · `[문서: 경로]` · 문서 · (`[문서: 함께 보는 글의 경로]` · 함께 보는 글) · (진행 조각) · `[이전 대화]` · 이력 · `[질문]` · 질문.
     * 글을 뺀 나머지를 먼저 만들고 글의 몫을 정한다: min([PROMPT_DOCUMENT_CHARS], [PROMPT_CHARS] − 나머지 − 글마다의 자름 표시) − 진행 조각의 몫 —
     * 함께 보는 글이 있으면 이 몫을 [documentShares] 로 나눈다(합이 이 몫 이하). 나머지만으로 넘치면 null(부르지 않는다).
     * 실행 자리는 UTF-8 로 바꿀 수 없는 프롬프트를 거절한다 — 원래 글의 홀로 선 서로게이트는 U+FFFD 로 바꾸고, 자르는 끝은 짝 글자의 가운데를 피한다
     */
    private fun promptOf(docPath: String, document: String, companionDocPath: String?, companion: String?,
                         historyItems: List<ChatMessage>, question: String, progressFragment: String? = null): String? {
        val historyText = historyItems.takeLast(HISTORY_TURNS)
            .joinToString("\n") { "${encodable(it.role)}: ${takeWhole(encodable(it.content), 500)}" }
        val head = "$PROMPT_LEAD\n[문서: ${encodable(docPath)}]\n"
        val companionHead = if (companion == null) "" else "\n\n[문서: ${encodable(companionDocPath.orEmpty())}]\n"
        val tail = "\n\n[이전 대화]\n$historyText\n\n[질문]\n${encodable(question)}"
        val cutLine = "\n$DOCUMENT_CUT_NOTICE"
        val cutLines = if (companion == null) cutLine.length else cutLine.length * 2
        val progressPart = progressPartOf(progressFragment?.let { encodable(it) })
        val documentsShare = minOf(PROMPT_DOCUMENT_CHARS, PROMPT_CHARS - head.length - companionHead.length - tail.length - cutLines) - progressPart.length
        if (documentsShare < 0) return null
        val cleanDocument = encodable(document)
        val cleanCompanion = companion?.let { encodable(it) }.orEmpty()
        val (documentShare, companionShare) = documentShares(cleanDocument.length, cleanCompanion.length, documentsShare)
        fun partOf(text: String, share: Int) = if (text.length <= share) text else takeWhole(text, share) + cutLine
        val companionPart = if (companion == null) "" else companionHead + partOf(cleanCompanion, companionShare)
        return (head + partOf(cleanDocument, documentShare) + companionPart + progressPart + tail).takeIf { it.length <= PROMPT_CHARS && strictlyEncodable(it) }
    }

    /** 홀로 선 서로게이트(짝이 없는 반쪽)를 U+FFFD 로 — 그대로 실으면 UTF-8 로 바꿀 수 없다 */
    private fun encodable(text: String): String {
        if (text.none { Character.isSurrogate(it) }) return text
        val builder = StringBuilder(text.length)
        var index = 0
        while (index < text.length) {
            val character = text[index]
            if (Character.isHighSurrogate(character) && index + 1 < text.length && Character.isLowSurrogate(text[index + 1])) {
                builder.append(character).append(text[index + 1])
                index += 2
                continue
            }
            builder.append(if (Character.isSurrogate(character)) '\uFFFD' else character)
            index++
        }
        return builder.toString()
    }

    /** 앞에서 [limit] 글자(UTF-16)까지 — 끝이 짝 글자의 앞쪽 반이면 한 글자 덜(짝을 가르지 않는다) */
    private fun takeWhole(text: String, limit: Int): String {
        if (text.length <= limit) return text
        val end = if (limit > 0 && Character.isHighSurrogate(text[limit - 1])) limit - 1 else limit
        return text.substring(0, end)
    }

    /** 엄격하게 UTF-8 로 바꿀 수 있는가 — 방어선(위의 둘이 맞으면 언제나 참) */
    private fun strictlyEncodable(text: String): Boolean = try {
        Charsets.UTF_8.newEncoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            .encode(java.nio.CharBuffer.wrap(text))
        true
    } catch (_: java.nio.charset.CharacterCodingException) {
        false
    }

    /** `claude run: result=<낱말> auto=<참거짓> duration_ms=<수>`(+ truncated=true · code=) — 답은 info · rejected 는 error · 그 밖의 거절은 warning */
    private fun logRun(requestId: String, result: EscalateResult, auto: Boolean, durationMillis: Long) {
        when (result) {
            is EscalateResult.Answered ->
                requestLog.log(requestId, "claude run: result=answered auto=$auto duration_ms=$durationMillis" + if (result.truncated) " truncated=true" else "")
            is EscalateResult.Refused -> {
                // 덧붙이기만 한다 — 앞의 글자(`claude run: result=<낱말>`)를 알림 규칙이 찾는다
                val status = result.status?.let { " status=$it" } ?: ""
                val code = result.code?.let { " code=$it" } ?: ""
                val level = if (result.reason == EscalateRefusal.REJECTED) "error" else "warning"
                requestLog.log(requestId, "claude run: result=${result.reason.word} auto=$auto duration_ms=$durationMillis$status$code", level)
            }
        }
    }

    /** 자동 넘김의 오류 코드 — rejected 도 화면에는 claude_unavailable */
    private fun streamCodeOf(reason: EscalateRefusal): String = when (reason) {
        EscalateRefusal.BUSY -> "claude_busy"
        EscalateRefusal.LIMIT_REACHED -> "claude_limit"
        EscalateRefusal.DISABLED -> "claude_disabled"
        EscalateRefusal.TIMEOUT -> "claude_timeout"
        EscalateRefusal.UNAVAILABLE, EscalateRefusal.REJECTED -> "claude_unavailable"
    }
}
