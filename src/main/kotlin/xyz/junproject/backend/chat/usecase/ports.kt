package xyz.junproject.backend.chat.usecase

/** 채팅 스트림 이벤트 — llm 대기열 계약(queued·start·token·error·done)을 그대로 옮긴 것 */
sealed interface ChatEvent {
    val name: String
    val payload: Map<String, Any>

    data class Queued(val position: Int) : ChatEvent {
        override val name = "queued"
        override val payload get() = mapOf("position" to position)
    }
    data object Start : ChatEvent {
        override val name = "start"
        override val payload = emptyMap<String, Any>()
    }
    data class Token(val text: String) : ChatEvent {
        override val name = "token"
        override val payload get() = mapOf("text" to text)
    }
    /** code: queue_full · queue_timeout · upstream (llm 발행) / llm_unreachable · internal (backend 발행) */
    data class Error(val code: String) : ChatEvent {
        override val name = "error"
        override val payload get() = mapOf("code" to code)
    }
    data object Done : ChatEvent {
        override val name = "done"
        override val payload = emptyMap<String, Any>()
    }
    /** 로컬 모델에 연결되지 못해 주인 · 한도 안의 방문자의 질문을 Claude 가 답한다 — 그 뒤의 token 이 Claude 의 답(명세 §20.3) */
    data object Escalated : ChatEvent {
        override val name = "escalated"
        override val payload = emptyMap<String, Any>()
    }
    /** Claude 의 답이 상한에서 잘렸다 — token 뒤 · done 앞에 잘렸을 때만(명세 §21-4) */
    data object Truncated : ChatEvent {
        override val name = "truncated"
        override val payload = emptyMap<String, Any>()
    }
}

/**
 * llm 서버에 연결 자체가 안 됨(꺼짐·네트워크) — 대기·혼잡과 구별해 화면에 알린다.
 * [neverConnected]: 그 질문의 **첫 시도가 연결 단계에서** 실패했다(연결 거부 · 연결 시간 초과 · 주소를 풀지 못함) — 자동 넘김의 조건(명세 §21-1).
 * 헤더 시간 초과 · 연결 직후 끊김 · 교체 중 다시 보낸 요청의 실패는 거짓(서버가 요청을 받았을 수 있다)
 */
class LlmUnreachable(cause: Throwable, val neverConnected: Boolean = false) : RuntimeException("llm unreachable: ${cause.message}", cause) {
    companion object {
        /** LLM 서버가 꺼짐이라 로컬을 시도하지 않았다 — 첫 시도의 연결 단계 실패와 같게(neverConnected 참) 다룬다([LocalRoute.SKIP_LOCAL]) */
        fun localNotTried(): LlmUnreachable = LlmUnreachable(IllegalStateException("llm server down — local model not tried"), neverConnected = true)
    }
}

/**
 * llm 의 `/health` 를 한 번 확인한다(구현: shared/infra/LlmHealthClient) — 시간 제한 안에 200 을 받으면 참.
 * 닿지 못함 · 시간 초과 · 200 이 아닌 답(503 `ollama_unreachable` · `model_missing` 등)은 거짓. 던지면 부르는 쪽이 실패로 센다
 */
interface LlmHealthPort {
    fun healthy(): Boolean
}

/** llm /chat 이벤트 스트림 (구현: shared/infra/LlmChatStreamClient).
 * 연결 실패는 LlmUnreachable, 그 밖의 실패는 Error 이벤트로 끝난다. onEvent가 던지면 스트림을 닫는다. */
interface ChatStreamPort {
    fun stream(requestId: String, messages: List<Map<String, String>>, onEvent: (ChatEvent) -> Unit)
}

/** Claude 가 답하지 않은 까닭(명세 §20.1) — 로그 · 응답에는 [word] */
enum class EscalateRefusal(val word: String) {
    BUSY("busy"), LIMIT_REACHED("limit_reached"), DISABLED("disabled"), TIMEOUT("timeout"), UNAVAILABLE("unavailable"), REJECTED("rejected"),
}

/** Claude 를 부른 결과 — 예외가 아니라 값(프롬프트 · 답 · 상대의 몸이 예외의 글로 새지 않게 — 명세 §21-5 · 7) */
sealed interface EscalateResult {
    data class Answered(val text: String, val truncated: Boolean) : EscalateResult
    /** [code]: 상대가 준 오류 코드(있으면 — 로그의 `code=`) */
    /** [status]: 상대가 답한 HTTP 상태 코드 — 실행 자리의 "못 씀"(unavailable)에만(로그의 `status=` · 연결하지 못했으면 없다) */
    data class Refused(val reason: EscalateRefusal, val code: String? = null, val status: Int? = null) : EscalateResult
}

/**
 * 에스컬레이션 — Claude 실행 자리(`ClaudeRunnerClient`). 주입되는 구현은 하나(명세 §21-5).
 * [available]: 부를 곳이 설정돼 있다(단추가 부를 수 있다). [autoEscalation]: 자동 넘김을 할 수 있다 — 실행 자리에서는 [available] 과 같다
 * (단추만 되고 자동 넘김은 안 되는 구현은 지금 없다 — 두 속성을 따로 읽는 곳이 여럿이라 남겨 둔다).
 * [ask]: [deadline](절대 시각)까지 연결 · 머리글 · 몸을 다 받지 못하면 취소하고 TIMEOUT. 재시도 없음.
 * 기다리는 동안 스레드가 끊기면(interrupt) 결과로 삼키지 않고 InterruptedException 을 던진다
 */
interface EscalatePort {
    val available: Boolean
    val autoEscalation: Boolean
    fun ask(requestId: String, prompt: String, deadline: java.time.Instant): EscalateResult
}

/**
 * 대화 이력(Redis `chat:{session}:{문서 경로}`)을 세션 단위로 보고 지운다 — 내 기록 지우기(명세 12 · 18).
 * sessionId 는 부르는 쪽이 꼴(`chat_session` 의 UUID 꼴)을 확인한 값이다. Redis 오류는 DataAccessException 으로 던진다.
 */
interface ChatHistoryPort {
    /** 그 세션의 대화 이력이 하나라도 있나 */
    fun hasHistory(sessionId: String): Boolean
    /** 그 세션의 대화 이력을 모두 지운다 — 다른 세션의 것은 건드리지 않는다 */
    fun deleteHistory(sessionId: String)
}

/**
 * 진행을 아는 채팅(⑩ S4 조각 3 · T5a-2) — 그 글 · 그 방문자의 `[학습자의 진행]` 조각. 붙일 것이 없으면(쿠키 없음 · 모르는 방문자 · 퀴즈 주제의 정리 글이 아님 ·
 * 진행을 읽지 못함) null — 그때 채팅의 프롬프트는 지금과 글자까지 같다. [visitorToken] 은 `study_visitor` 쿠키의 값 그대로(꼴은 받는 쪽이 본다)
 */
interface LearnerProgressPort {
    fun fragmentFor(requestId: String, visitorToken: String, docPath: String): String?

    companion object {
        /** 진행을 모르는 곳 — 늘 null. 진행을 받지 않고 만든 [ChatService] 의 기본 */
        val NONE: LearnerProgressPort = object : LearnerProgressPort {
            override fun fragmentFor(requestId: String, visitorToken: String, docPath: String): String? = null
        }
    }
}

/**
 * 학습 채팅(단계 학습 S3a)이 싣는 것 — 그 방문자에게 열린 절만.
 * [openSections]: 정리 글을 한 번 나눈 절의 목록을 열린 범위로 거른 것(정리 글의 차례 그대로 · 이은 글을 다시 나누지 않는다) — null 이면 정리 글을 읽지 못함(문서 없이).
 * [preReadingQuestion]: 지금 예측할 절(PREDICT)의 읽기 전 질문(없으면 null) · [predictions]: 열린 절 id → 그 방문자의 예측(학습자의 글)
 * [historyKey]: 기록 자리의 꼬리 `{판}/{방문자}`(고침 3 의 1 — 판 = 정리 글 + 학습 콘텐츠의 sha256 앞 8자 · 방문자 = 상태를 계산한 방문자의 번호 또는 `anon`) —
 *   null 이면 판이 없거나 물러선 상태(기록을 싣지도 쓰지도 않는다)
 */
data class StudyChatView(
    val openSections: List<xyz.junproject.backend.content.domain.DocumentSection>?,
    val preReadingQuestion: String?,
    val predictions: Map<String, String>,
    val historyKey: String? = null,
) {
    /** 열린 절만 이은 글 — 정리 글을 읽지 못했으면 null */
    val document: String? get() = openSections?.joinToString("") { it.markdown }

    companion object {
        /** 문서 없이 — 정리 글을 읽지 못함 · 학습 채팅의 재료를 만들다 실패함(닫는 쪽) */
        val NO_DOCUMENT = StudyChatView(null, null, emptyMap())
    }
}

/**
 * 학습 채팅의 재료 — 주제 [topic](꼴은 부르는 쪽이 본 값)과 `study_visitor` 쿠키의 값([visitorToken] — 없으면 null)으로 그 방문자에게 열린 절을 구한다.
 * 닫는 쪽으로 실패한다: 학습 콘텐츠를 읽지 못함 · 꼴 어긋남 · DB 를 쓸 수 없음 · 방문자를 모름이면 처음부터 열린 절만 · 정리 글을 읽지 못하면 [StudyChatView.NO_DOCUMENT].
 * 방문자를 만들지 않는다
 */
interface StudyChatPort {
    fun viewFor(requestId: String, visitorToken: String?, topic: String): StudyChatView

    companion object {
        /** 학습 콘텐츠를 모르는 곳 — 늘 문서 없이 · 기록 없음. 받지 않고 만든 [ChatService] 의 기본 */
        val NONE: StudyChatPort = object : StudyChatPort {
            override fun viewFor(requestId: String, visitorToken: String?, topic: String): StudyChatView = StudyChatView.NO_DOCUMENT
        }
    }
}

/** 방문자 한도의 계수가 답한 것 — 로그에는 [word](`visitor escalation: <word>` — 명세 불변식 7) */
enum class VisitorQuotaResult(val word: String) {
    ALLOWED("allowed"), PER_ADDRESS_LIMIT("per_address_limit"), TOTAL_LIMIT("total_limit"), COUNTER_UNAVAILABLE("counter_unavailable"),
}

/**
 * 방문자 한도의 계수(명세 불변식 2~6) — "이 주소로 한 번 쓰겠다"를 묻는다. 답이 [VisitorQuotaResult.ALLOWED] 면 이미 센 것이다(되돌리지 않는다).
 * [visitorAddress] 는 [xyz.junproject.backend.chat.domain.VisitorAddress.normalize] 를 거친 값이다.
 * 계수 저장소의 실패는 던지지 않고 [VisitorQuotaResult.COUNTER_UNAVAILABLE] 로 답한다(그래도 던지면 부르는 쪽이 닫는다).
 * 계약: TESTING-visitor-escalation.md
 */
interface VisitorQuotaPort {
    fun tryUse(visitorAddress: String): VisitorQuotaResult

    companion object {
        /** 계수가 없는 곳 — 늘 닫는다(방문자를 넘기지 않는다). 계수를 받지 않고 만든 [ChatService] 의 기본 */
        val CLOSED: VisitorQuotaPort = object : VisitorQuotaPort {
            override fun tryUse(visitorAddress: String): VisitorQuotaResult = VisitorQuotaResult.COUNTER_UNAVAILABLE
        }
    }
}
