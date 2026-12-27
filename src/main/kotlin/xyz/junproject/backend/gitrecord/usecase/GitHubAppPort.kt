package xyz.junproject.backend.gitrecord.usecase

import xyz.junproject.backend.gitrecord.domain.GitEntry
import xyz.junproject.backend.gitrecord.domain.RecordFile

/** 계정에 설치된 App — [contents] 는 그 권한의 낱말(`read` · `write`)이고 없으면 null */
data class GitHubInstallation(val id: Long, val accountId: Long, val suspended: Boolean, val contents: String?, val repositorySelection: String?)

data class GitHubRepository(
    val id: Long, val name: String, val ownerId: Long, val ownerLogin: String, val private: Boolean, val fork: Boolean,
    /** 보관했거나 GitHub 이 쓰지 못하게 막음 */
    val frozen: Boolean,
    val defaultBranch: String,
)

data class GitHubRepositories(val totalCount: Int, val repositories: List<GitHubRepository>)

/** 설치의 토큰 — 값이 로그에 실리지 않게 data class 로 두지 않는다. [repositoryIds] 는 응답에 목록이 없으면 null */
class InstallationToken(val value: String, val repositoryIds: List<Long>?, val permissions: Map<String, String>)

data class GitHubTree(val truncated: Boolean, val entries: List<GitEntry>)

data class CommitAuthor(val name: String, val email: String)

enum class GitHubFailure {
    /** 시간 초과 · 5xx · 읽을 수 없는 답 */
    UNAVAILABLE,
    RATE_LIMITED,
    /** App 의 JWT 가 401 */
    APP_UNAUTHORIZED,
    /** 그 밖의 4xx */
    REJECTED,
}

/** GitHub 호출의 실패 — GitHub 의 글이나 다른 예외를 싣지 않는다([message] 와 [cause] 가 늘 비어 있다). [status] 가 null 이면 답을 받지 못했다 */
class GitHubCallFailed(val failure: GitHubFailure, val status: Int?, val branchRule: Boolean = false) : RuntimeException(null, null, false, false)

/** GitHub App 의 호출 — 모두 실패하면 [GitHubCallFailed] 를 던지고, 스스로 되풀이하지 않는다 */
interface GitHubAppPort {
    /** 그 사용자의 설치 — 없으면 null */
    fun installationOf(login: String): GitHubInstallation?
    /** [repositoryId] 가 null 이면 설치의 모든 저장소에 닿는 토큰 */
    fun issueToken(installationId: Long, repositoryId: Long?, permissions: Map<String, String>): InstallationToken
    fun repositories(token: InstallationToken): GitHubRepositories
    /** 기본 브랜치의 끝 커밋 — 커밋이 없는 저장소면 null */
    fun headOf(token: InstallationToken, repository: GitHubRepository): String?
    /** 그 커밋의 루트 트리의 번호 */
    fun rootTreeOf(token: InstallationToken, repository: GitHubRepository, commit: String): String
    fun tree(token: InstallationToken, repository: GitHubRepository, sha: String, recursive: Boolean): GitHubTree
    /** [baseTree] 에 [files] 를 얹은 새 트리의 번호 */
    fun createTree(token: InstallationToken, repository: GitHubRepository, baseTree: String, files: List<RecordFile>): String
    fun createCommit(token: InstallationToken, repository: GitHubRepository, message: String, tree: String, parent: String, author: CommitAuthor): String
    /** 기본 브랜치를 [commit] 으로 옮긴다 — 앞으로 가는 것만 */
    fun moveBranch(token: InstallationToken, repository: GitHubRepository, commit: String)
    /** 빈 저장소의 첫 커밋 — [path] 의 파일 하나 */
    fun createFirstFile(token: InstallationToken, repository: GitHubRepository, path: String, content: String, message: String, author: CommitAuthor)
}
