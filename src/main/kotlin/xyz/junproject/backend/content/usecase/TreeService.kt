package xyz.junproject.backend.content.usecase

import org.springframework.stereotype.Service
import xyz.junproject.backend.content.domain.PathGuard
import xyz.junproject.backend.content.domain.TreeBuilder
import xyz.junproject.backend.shared.infra.RequestLog

/**
 * 트리 캐시 — sync 성공 시 재생성(트리는 그때만 변한다), commit_sha 태깅.
 * 캐시가 비어 있으면(재시작 직후) 첫 요청 시 생성.
 */
@Service
class TreeService(private val git: NoteSourcePort, private val requestLog: RequestLog) {

    /**
     * [studyFiles] = 트리를 만든 그 글 목록(숨김으로 거르기 전) 가운데 학습용 파일([PathGuard.isStudyFile]) — 트리에는 없고,
     * 학습 경로가 변천사 편의 종류를 git 을 읽지 않고 가르는 재료다
     */
    data class CachedTree(val commitSha: String, val tree: TreeBuilder.Node, val studyFiles: Set<String> = emptySet())

    @Volatile private var cached: CachedTree? = null

    /** 글 목록 하나에서 트리(숨김을 뺀 것)와 학습용 파일을 함께 만든다 */
    private fun build(commitSha: String): CachedTree {
        val paths = git.allMarkdownBeforeHiding()
        return CachedTree(commitSha, TreeBuilder.build(paths.filterNot(PathGuard::isHidden)), paths.filter(PathGuard::isStudyFile).toSet())
    }

    fun rebuild(requestId: String, commitSha: String) {
        cached = build(commitSha)
        requestLog.log(requestId, "tree rebuilt sha=$commitSha")
    }

    /** 캐시 반환 — 없으면 현재 clone 기준으로 생성 (sha는 clone의 HEAD) */
    fun get(requestId: String): CachedTree {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val headSha = git.currentHead()
            return build(headSha).also {
                cached = it
                requestLog.log(requestId, "tree built lazily sha=$headSha")
            }
        }
    }
}
