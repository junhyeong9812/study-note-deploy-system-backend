package xyz.junproject.backend.gitrecord.domain

import java.security.KeyFactory
import java.security.Signature
import java.security.interfaces.RSAPrivateKey
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Duration
import java.time.Instant
import java.util.Base64

/** 깃 저장이 쓰는 GitHub App — 로그인의 App 과 다를 수 있다. 값이 로그에 실리지 않게 data class 로 두지 않는다 */
class GitHubApp(private val clientId: String, private val privateKey: RSAPrivateKey, slug: String) {
    val installUrl = "https://github.com/apps/$slug/installations/new"

    /** App 으로 부를 때의 JWT(RS256) — 시계가 조금 앞선 서버도 받아들여지게 만든 때를 1분 앞으로 적는다 */
    fun token(now: Instant): String {
        val claims = """{"iat":${now.minus(CLOCK_SKEW).epochSecond},"exp":${now.plus(LIFETIME).epochSecond},"iss":"$clientId"}"""
        val signed = "${encode(HEADER.toByteArray())}.${encode(claims.toByteArray())}"
        val signature = Signature.getInstance("SHA256withRSA").run {
            initSign(privateKey)
            update(signed.toByteArray(Charsets.US_ASCII))
            sign()
        }
        return "$signed.${encode(signature)}"
    }

    companion object {
        private const val HEADER = """{"alg":"RS256","typ":"JWT"}"""
        private const val MIN_KEY_BITS = 2048
        private val CLOCK_SKEW: Duration = Duration.ofSeconds(60)
        /** GitHub 은 10분보다 긴 것을 거절한다 */
        private val LIFETIME: Duration = Duration.ofMinutes(9)
        private val CLIENT_ID = Regex("^[A-Za-z0-9._-]{1,100}$")
        private val SLUG = Regex("^[a-z0-9](?:[a-z0-9-]{0,98}[a-z0-9])?$")

        private fun encode(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

        fun usableClientId(value: String): Boolean = CLIENT_ID.matches(value)

        fun usableSlug(value: String): Boolean = SLUG.matches(value)

        /** PKCS#8 DER 의 한 줄 base64 — 풀리지 않거나 RSA 가 아니거나 짧으면 null. 예외의 글에는 키가 섞일 수 있어 버린다 */
        fun parsePrivateKey(value: String): RSAPrivateKey? = try {
            (KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(value))) as? RSAPrivateKey)
                ?.takeIf { it.modulus.bitLength() >= MIN_KEY_BITS }
        } catch (_: Exception) {
            null
        }
    }
}
