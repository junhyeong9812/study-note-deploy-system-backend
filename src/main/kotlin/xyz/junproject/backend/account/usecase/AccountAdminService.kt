package xyz.junproject.backend.account.usecase

import org.springframework.dao.DataAccessException
import xyz.junproject.backend.owner.domain.OwnerMark
import xyz.junproject.backend.progress.domain.AccountStatus
import xyz.junproject.backend.progress.usecase.AccountEdit
import xyz.junproject.backend.progress.usecase.AccountListing
import xyz.junproject.backend.progress.usecase.AccountRefusal
import xyz.junproject.backend.progress.usecase.AccountRow
import xyz.junproject.backend.progress.usecase.AccountSessions
import xyz.junproject.backend.progress.usecase.ProgressRecords
import xyz.junproject.backend.shared.infra.RequestLog
import java.security.MessageDigest
import java.time.Clock

/**
 * 어드민이 가입 신청을 보고 바꾸는 일. [configured] = 설정의 허용 목록 — 로그인이 꺼져 있어도 목록에 든 계정은 여기서 바꾸거나 지우지 못한다.
 * null 이면 목록을 쓸 수 없는 것이다 — 누가 주인인지 모르므로 모든 계정을 목록에 든 것으로 보아 바꾸기와 지우기를 막는다.
 * 로그에는 계정 번호와 상태만 남긴다(이름 · 비밀값 · 예외의 글은 싣지 않는다).
 */
class AccountAdminService(
    private val adminSecret: String,
    private val configured: AccountSessions?,
    val pendingLimit: Int,
    val loginAvailable: Boolean,
    private val records: ProgressRecords,
    private val clock: Clock,
    private val requestLog: RequestLog,
) {
    companion object {
        const val LIST_LIMIT = 1_000
    }

    /** 비밀값이 맞는가 — 설정이 비었거나 짧으면 누구도 맞지 않는다. 상수 시간에 견준다 */
    fun authorizes(presentedSecret: String?): Boolean =
        OwnerMark.usableSecret(adminSecret) && presentedSecret != null &&
            MessageDigest.isEqual(adminSecret.toByteArray(Charsets.UTF_8), presentedSecret.toByteArray(Charsets.UTF_8))

    fun allowedByConfiguration(account: AccountRow): Boolean = configured?.allowedByConfiguration(account.githubId) ?: true

    /** 계정 목록 — DB 오류면 null */
    fun list(requestId: String): AccountListing? = reaching(requestId, "list") { records.listAccounts(LIST_LIMIT, configured ?: AccountSessions.OFF) }

    /** 상태를 [from] 에서 [to] 로 — DB 오류면 null */
    fun changeStatus(requestId: String, accountId: Long, from: AccountStatus, to: AccountStatus): AccountEdit? =
        reaching(requestId, "status change") {
            records.changeAccountStatus(accountId, to, clock.instant()) { account ->
                when {
                    allowedByConfiguration(account) -> AccountRefusal.ALLOWED_BY_CONFIGURATION
                    !from.canBecome(to) -> AccountRefusal.TRANSITION_NOT_ALLOWED
                    account.status != from -> AccountRefusal.STATUS_CHANGED
                    else -> null
                }
            }
        }?.also { edit ->
            when (edit) {
                is AccountEdit.Done -> requestLog.log(requestId, "account status changed account_id=$accountId from=${from.word} to=${to.word}")
                is AccountEdit.Refused -> logRefused(requestId, "status change", accountId, edit)
            }
        }

    /** 계정과 그 기록 · 세션을 지운다 — DB 오류면 null */
    fun delete(requestId: String, accountId: Long, from: AccountStatus): AccountEdit? =
        reaching(requestId, "delete") {
            records.deleteAccount(accountId) { account ->
                when {
                    allowedByConfiguration(account) -> AccountRefusal.ALLOWED_BY_CONFIGURATION
                    account.status != from -> AccountRefusal.STATUS_CHANGED
                    else -> null
                }
            }
        }?.also { edit ->
            when (edit) {
                is AccountEdit.Done -> requestLog.log(requestId, "account deleted account_id=$accountId by=admin")
                is AccountEdit.Refused -> logRefused(requestId, "delete", accountId, edit)
            }
        }

    private fun logRefused(requestId: String, action: String, accountId: Long, edit: AccountEdit.Refused) =
        requestLog.log(requestId, "account $action rejected(${edit.reason.word}) account_id=$accountId", "warning")

    private fun <T : Any> reaching(requestId: String, action: String, work: () -> T): T? = try {
        work()
    } catch (error: DataAccessException) {
        requestLog.log(requestId, "account $action failed: ${error.javaClass.simpleName}", "error")
        null
    }
}
