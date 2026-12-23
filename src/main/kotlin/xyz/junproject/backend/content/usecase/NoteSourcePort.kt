package xyz.junproject.backend.content.usecase

import xyz.junproject.backend.sync.usecase.HistoryState

/** 커밋 하나가 바꾼 글 하나의 구분 — 응답에는 소문자 이름(added · modified · deleted · renamed)으로 나간다 */
enum class ChangeKind { ADDED, MODIFIED, DELETED, RENAMED }

/** 바뀐 글 하나 — [from] 은 [ChangeKind.RENAMED] 일 때만 옛 경로(공개되는 경로일 때만) */
data class ChangedDoc(val path: String, val kind: ChangeKind, val from: String? = null)

/** 최근 변경의 커밋 하나 — 제목만(본문 · 글쓴이 · 메일은 싣지 않는다). [moreDocs] 는 상한을 넘어 뺀 글의 수 */
data class CommitChanges(val sha: String, val at: String, val title: String, val docs: List<ChangedDoc>, val moreDocs: Int)

/** 글 하나의 변경 하나 — [path] 는 그 판에서의 경로(이름이 바뀌었으면 옛 이름) */
data class DocRevision(val sha: String, val at: String, val title: String, val path: String)

/** 글 하나의 변경 목록 — 새것부터. [moreRevisions] 는 상한을 넘어 뺀 수 */
data class DocHistory(val revisions: List<DocRevision>, val moreRevisions: Int)

/** content가 필요로 하는 노트 소스 능력 — 구현은 shared/infra/GitRepository (DIP) */
interface NoteSourcePort {
    /** 공개되는 글의 목록 — 숨김([xyz.junproject.backend.content.domain.PathGuard.isHidden])을 뺀 것 */
    fun allMarkdown(): List<String>

    /**
     * 숨김으로 거르기 전의 글 목록 — 트리는 이 목록 하나에서 숨김을 빼 만들고, 학습 경로의 종류는 같은 목록의 학습용 파일로 가른다.
     * 숨기는 것이 없는 소스(테스트의 가짜)는 [allMarkdown] 이 곧 이 목록이다.
     * 위험: 숨김을 거르는 구현이 이것을 재정의하지 않으면 학습용 파일이 목록에 없어 변천사 편이 모두 말없이 reading 이 된다 — 그런 구현은 반드시 재정의한다
     */
    fun allMarkdownBeforeHiding(): List<String> = allMarkdown()
    fun currentHead(): String
    fun readFile(path: String): String
    fun readFileAt(sha: String, path: String): String   // 그 커밋 시점의 내용 (git show)

    /**
     * 그 판의 글 여럿을 한 번에 — 읽은 글만 [paths] 의 차례로 하나씩 [receive] 에 넘긴다(다 모으지 않는다). 글은 [readFileAt] 과 글자까지 같다.
     * 넘기지 않은 경로는 "없음"이 아니라 "여기서 읽지 않음"이다 — 부르는 쪽이 [readFileAt] 으로 읽어 없음과 장애를 가른다.
     * 한꺼번에 읽지 못하는 소스(테스트의 가짜)는 아무것도 넘기지 않는다. 장애 · 시간 초과는 던진다(그때까지 넘긴 글은 버린다)
     */
    fun readFilesAt(sha: String, paths: List<String>, receive: (path: String, content: String) -> Unit) {}

    /**
     * 최근 커밋 [scanLimit] 개를 새것부터 훑어, 공개되는 글을 하나라도 바꾼 커밋을 [commitLimit] 개까지(병합 커밋은 빼고).
     * 커밋마다 글은 [docLimit] 개까지. 빈 저장소는 빈 목록. git 의 장애 · 시간 초과는 IllegalStateException
     */
    fun recentChanges(commitLimit: Int, scanLimit: Int, docLimit: Int): List<CommitChanges>

    /**
     * 지금 판에 있는 글 [path] 의 변경 목록(이름 바뀜을 따라간다 — 공개되지 않는 경로에 있던 때의 판은 뺀다), [limit] 개까지.
     * 지금 판에 없는 글은 FileNotFoundException. git 의 장애 · 시간 초과 · 동시 읽기 상한 초과는 IllegalStateException
     */
    fun documentHistory(path: String, limit: Int): DocHistory

    /** 마지막 동기화가 알아낸 이력의 상태(git 을 띄우지 않는다) */
    fun historyState(): HistoryState
}
