package xyz.junproject.backend.account

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.redis.core.StringRedisTemplate
import tools.jackson.databind.ObjectMapper
import xyz.junproject.backend.account.domain.AllowedGithubIds
import xyz.junproject.backend.account.domain.PendingLimit
import xyz.junproject.backend.account.infra.GitHubOAuthClient
import xyz.junproject.backend.account.infra.LoginStateConsumption
import xyz.junproject.backend.account.usecase.AccountAdminService
import xyz.junproject.backend.account.usecase.AccountLoginService
import xyz.junproject.backend.account.usecase.LoginSettings
import xyz.junproject.backend.owner.domain.OwnerMark
import xyz.junproject.backend.progress.usecase.AccountSessions
import xyz.junproject.backend.progress.usecase.ProgressRecords
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.shared.infra.RedisVisitorQuota
import xyz.junproject.backend.shared.infra.RequestLog
import java.net.URI
import java.net.URISyntaxException
import java.time.Clock

/**
 * 로그인 설정을 읽는 한 곳 — 다섯 값과 `CLAUDE_RUNNER_SECRET`(속도 제한이 주소를 해시하는 열쇠의 재료) 가운데 하나라도 비었거나 꼴이 틀리면
 * 로그인 기능 전체가 꺼지고, 세션 토큰도 모르는 토큰이 된다.
 * 뜰 때 켜졌는지 한 줄을 남긴다 — 다섯이 모두 비었으면(설정하지 않음) INFO, 일부만 있거나 꼴이 틀리면 WARN 에 그 환경 변수의 이름만(값은 싣지 않는다).
 * 가입 신청의 상한과 어드민의 비밀값도 여기서 읽는다 — 이 둘은 로그인을 끄지 않는다: 꼴이 틀리면 신청(상한 0)이나 어드민 쪽 API(모두 401)만 닫히고 WARN 에 이름만 남긴다.
 */
@Configuration
class AccountConfiguration(
    @Value("\${GITHUB_OAUTH_CLIENT_ID:}") private val clientId: String,
    @Value("\${GITHUB_OAUTH_CLIENT_SECRET:}") private val clientSecret: String,
    @Value("\${GITHUB_OAUTH_REDIRECT_URI:}") private val redirectUri: String,
    @Value("\${ACCOUNT_LOGIN_SECRET:}") private val loginSecret: String,
    @Value("\${ACCOUNT_ALLOWED_GITHUB_IDS:}") private val allowedGithubIds: String,
    @Value("\${CLAUDE_RUNNER_SECRET:}") runnerSecret: String,
    @Value("\${ACCOUNT_PENDING_LIMIT:}") private val pendingLimitValue: String,
    @Value("\${ACCOUNT_ADMIN_SECRET:}") private val adminSecret: String,
) {
    private val logger = LoggerFactory.getLogger(AccountConfiguration::class.java)
    /** 속도 제한이 주소를 해시하는 열쇠 — 방문자 한도의 계수와 같은 비밀값에서 가른다 */
    private val addressHashKey = RedisVisitorQuota.deriveHashKey(runnerSecret)
    private val pendingLimit: Int = readPendingLimit()
    private val settings: LoginSettings? = readSettings()

    init {
        if (adminSecret.isNotBlank() && !OwnerMark.usableSecret(adminSecret)) logger.warn("account admin: off(malformed=[ACCOUNT_ADMIN_SECRET])")
    }

    private fun readPendingLimit(): Int = PendingLimit.parse(pendingLimitValue) ?: PendingLimit.CLOSED.also {
        logger.warn("account applications: off(malformed=[ACCOUNT_PENDING_LIMIT])")
    }

    private fun readSettings(): LoginSettings? {
        val allowed = AllowedGithubIds.parse(allowedGithubIds)
        val values = listOf(
            Triple("GITHUB_OAUTH_CLIENT_ID", clientId, true),
            Triple("GITHUB_OAUTH_CLIENT_SECRET", clientSecret, true),
            Triple("GITHUB_OAUTH_REDIRECT_URI", redirectUri, usableRedirectUri(redirectUri)),
            Triple("ACCOUNT_LOGIN_SECRET", loginSecret, OwnerMark.usableSecret(loginSecret)),
            Triple("ACCOUNT_ALLOWED_GITHUB_IDS", allowedGithubIds, allowed != null),
        )
        // 러너의 비밀값은 다른 기능도 쓴다 — 그것만 있는 것은 로그인을 설정하지 않은 것이다
        if (values.all { (_, value, _) -> value.isBlank() }) {
            logger.info("account login: off(not configured)")
            return null
        }
        val missing = values.filter { (_, value, _) -> value.isBlank() }.map { (name, _, _) -> name } +
            listOfNotNull("CLAUDE_RUNNER_SECRET".takeIf { addressHashKey == null })
        val malformed = values.filter { (_, value, usable) -> value.isNotBlank() && !usable }.map { (name, _, _) -> name }
        if (allowed == null || missing.isNotEmpty() || malformed.isNotEmpty()) {
            logger.warn("account login: off(missing=$missing malformed=$malformed)")
            return null
        }
        logger.info("account login: on(allowed=${allowed.size})")
        return LoginSettings(clientId, redirectUri, loginSecret, allowed, pendingLimit)
    }

    /** GitHub 에 등록한 콜백 주소 — https 이고 조각(`#`)이 없다 */
    private fun usableRedirectUri(value: String): Boolean = try {
        value.startsWith("https://") && !value.contains('#') && URI(value).host != null
    } catch (_: URISyntaxException) {
        false
    }

    /** 방문자를 찾는 쪽([StudyProgressService])이 받는 값 — 기능이 꺼져 있으면 어떤 세션도 듣지 않는다 */
    @Bean
    fun accountSessions(): AccountSessions = settings?.sessions ?: AccountSessions.OFF

    @Bean
    fun accountLoginService(redis: StringRedisTemplate, objectMapper: ObjectMapper, progressRecords: ProgressRecords,
                            studyProgressService: StudyProgressService, requestLog: RequestLog): AccountLoginService {
        val clock = Clock.systemUTC()
        return AccountLoginService(settings, GitHubOAuthClient(clientId, clientSecret, redirectUri, objectMapper), LoginStateConsumption(redis, clock, addressHashKey),
            progressRecords, studyProgressService, clock, requestLog)
    }

    /** 로그인이 꺼져 있어도 허용 목록은 그대로 넘긴다 — 꺼진 동안 어드민이 주인의 계정을 지우지 못하게. 비었거나 꼴이 틀리면 누가 주인인지 모르므로 null 이다 */
    @Bean
    fun accountAdminService(progressRecords: ProgressRecords, requestLog: RequestLog) = AccountAdminService(adminSecret,
        AllowedGithubIds.parse(allowedGithubIds)?.takeIf { it.isNotEmpty() }?.let(::AccountSessions), pendingLimit, settings != null, progressRecords, Clock.systemUTC(), requestLog)
}
