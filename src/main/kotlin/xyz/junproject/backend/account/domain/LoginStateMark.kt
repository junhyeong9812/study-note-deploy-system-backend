package xyz.junproject.backend.account.domain

import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** 로그인 흐름의 쿠키를 받지 않은 까닭 — 로그에는 [word] 만 싣는다 */
enum class LoginStateReason(val word: String) {
    NO_COOKIE("no_cookie"), MALFORMED("malformed"), BAD_SIGNATURE("bad_signature"), EXPIRED("expired"), MISMATCH("mismatch"),
}

/** 로그인 하나의 상태 — [state] 는 GitHub 을 거쳐 돌아와야 하는 값, [verifier] 는 PKCE 의 원문(이 쿠키 밖으로 나가는 것은 code 를 바꿀 때뿐) */
class LoginState(val createdAtMillis: Long, val state: String, val verifier: String, val returnTo: String)

sealed interface LoginStateVerdict {
    class Valid(val login: LoginState) : LoginStateVerdict
    data class Rejected(val reason: LoginStateReason) : LoginStateVerdict
}

/**
 * 로그인 흐름의 쿠키 값 — `ls1.<만든 시각 ms>.<state 43>.<verifier 43>.<돌아갈 주소의 base64url>.<서명 43>`.
 * 서명 = HMAC-SHA256(열쇠 = ACCOUNT_LOGIN_SECRET 의 UTF-8 바이트, 줄 = `study-login` LF 와 앞 다섯 칸을 LF 로 이은 것), base64url 채움 없음.
 * 주인 표시(OwnerMark)와 같은 꼴이지만 서명하는 줄이 달라 한쪽의 서명이 다른 쪽에서 통하지 않는다
 */
object LoginStateMark {
    const val VERSION = "ls1"
    const val PURPOSE = "study-login"
    val LIFETIME: Duration = Duration.ofSeconds(600)
    /** 만든 시각이 지금보다 이만큼까지 앞서도 받는다(두 자리의 시계 차) */
    val FUTURE_TOLERANCE: Duration = Duration.ofSeconds(60)

    private val VALUE_PATTERN = Regex("^ls1\\.([1-9][0-9]{0,15})\\.([A-Za-z0-9_-]{43})\\.([A-Za-z0-9_-]{43})\\.([A-Za-z0-9_-]+)\\.([A-Za-z0-9_-]{43})$")
    private const val HMAC_ALGORITHM = "HmacSHA256"

    private fun base64Url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun signature(secret: String, fields: List<String>): String {
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), HMAC_ALGORITHM))
        return base64Url(mac.doFinal((listOf(PURPOSE) + fields).joinToString("\n").toByteArray(Charsets.UTF_8)))
    }

    private fun constantTimeEquals(expected: String, presented: String): Boolean =
        MessageDigest.isEqual(expected.toByteArray(Charsets.UTF_8), presented.toByteArray(Charsets.UTF_8))

    /** PKCE(S256)의 challenge — verifier 의 SHA-256 을 base64url 43글자로 */
    fun challengeOf(verifier: String): String = base64Url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

    fun value(secret: String, login: LoginState): String {
        val fields = listOf(VERSION, login.createdAtMillis.toString(), login.state, login.verifier, base64Url(login.returnTo.toByteArray(Charsets.UTF_8)))
        return (fields + signature(secret, fields)).joinToString(".")
    }

    /**
     * 요청이 보낸 쿠키의 값들과 질의의 [presentedState] 로 판정한다. 차례: 쿠키 없음 → 둘 이상 · 꼴 → 서명 → 미래 시각 → 수명 → state.
     * 서명과 state 는 글자 전체를 상수 시간에 견준다
     */
    fun verify(cookieValues: List<String>, secret: String, presentedState: String?, now: Instant): LoginStateVerdict {
        if (cookieValues.isEmpty()) return LoginStateVerdict.Rejected(LoginStateReason.NO_COOKIE)
        val fields = cookieValues.singleOrNull()?.let(VALUE_PATTERN::matchEntire)?.groupValues?.drop(1)
            ?: return LoginStateVerdict.Rejected(LoginStateReason.MALFORMED)
        val (createdAtText, state, verifier, returnTo, presentedSignature) = fields
        if (!constantTimeEquals(signature(secret, listOf(VERSION) + fields.dropLast(1)), presentedSignature)) {
            return LoginStateVerdict.Rejected(LoginStateReason.BAD_SIGNATURE)
        }
        val createdAt = Instant.ofEpochMilli(createdAtText.toLong())
        if (createdAt.isAfter(now.plus(FUTURE_TOLERANCE))) return LoginStateVerdict.Rejected(LoginStateReason.MALFORMED)
        if (now.isAfter(createdAt.plus(LIFETIME))) return LoginStateVerdict.Rejected(LoginStateReason.EXPIRED)
        if (presentedState == null || !constantTimeEquals(state, presentedState)) return LoginStateVerdict.Rejected(LoginStateReason.MISMATCH)
        // 서명이 맞으므로 우리가 만든 값이다 — 그래도 나가는 주소라 한 번 더 상대 경로인지 본다
        val path = ReturnPath.of(String(Base64.getUrlDecoder().decode(returnTo), Charsets.UTF_8))
        return LoginStateVerdict.Valid(LoginState(createdAt.toEpochMilli(), state, verifier, path))
    }
}
