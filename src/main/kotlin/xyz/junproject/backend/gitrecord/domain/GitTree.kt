package xyz.junproject.backend.gitrecord.domain

import xyz.junproject.backend.quiz.usecase.QuizService
import java.security.MessageDigest
import java.util.HexFormat

/** 트리의 항목 하나 — [path] 는 읽은 트리에서의 경로 */
data class GitEntry(val path: String, val mode: String, val type: String, val sha: String) {
    val isFolder: Boolean get() = type == "tree"
    val isPlainFile: Boolean get() = type == "blob" && mode != SYMBOLIC_LINK

    private companion object {
        const val SYMBOLIC_LINK = "120000"
    }
}

/** 저장소에 올릴 파일 하나 — [path] 는 [FOLDER] 아래의 경로 */
class RecordFile(val path: String, val content: ByteArray) {
    /** git 이 이 내용의 파일에 매기는 번호 */
    val blobSha: String by lazy {
        val digest = MessageDigest.getInstance("SHA-1")
        digest.update("blob ${content.size}\u0000".toByteArray(Charsets.US_ASCII))
        HexFormat.of().formatHex(digest.digest(content))
    }

    companion object {
        /** 사이트가 쓰는 폴더 — 이 밖은 바꾸지 않는다 */
        const val FOLDER = "study-record"

        /** 주제의 파일 경로 — 저장된 주제 경로가 폴더를 벗어나거나 git 이 받지 않는 꼴이면 null */
        fun pathOf(topic: String): String? = "$topic.md".takeIf {
            QuizService.isTopicPath(topic) && topic.none { letter -> letter == '\\' || letter.isISOControl() } &&
                topic.split('/').none { piece -> piece.isEmpty() || piece == "." || piece == ".." || piece.equals(".git", ignoreCase = true) }
        }

        /** 쓸 자리나 그 앞 조각에 다른 종류의 것이 있는가 — [existing] 은 [FOLDER] 안의 지금 항목 */
        fun conflicts(files: List<RecordFile>, existing: Map<String, GitEntry>): Boolean = pathsConflict(files.map { it.path }, existing)

        /** [conflicts] 를 내용 없이 경로만으로 */
        fun pathsConflict(paths: List<String>, existing: Map<String, GitEntry>): Boolean {
            val targets = paths.toHashSet()
            return paths.any { path ->
                existing[path]?.isPlainFile == false || parentsOf(path).any { it in targets || existing[it]?.isFolder == false }
            }
        }

        private fun parentsOf(path: String): List<String> = path.indices.filter { path[it] == '/' }.map { path.substring(0, it) }
    }
}
