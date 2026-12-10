package xyz.junproject.backend.content.domain

/**
 * repo 상대 .md 경로만 허용 — 트래버설·.git 차단 (content·chat 공용).
 * 마디 `.` 과 빈 마디(`//` · 처음 · 끝의 `/`)도 거절한다 — 파일 읽기 · git 이 경로를 정규화하면 `./docs/x.md` 가 숨김 폴더의 글을 가리킨다
 */
object PathGuard {
    fun isSafeMarkdownPath(path: String): Boolean =
        path.endsWith(".md") && !path.startsWith("/") && !path.startsWith("~") &&
        !path.split("/").any { it == ".." || it == "." || it.isEmpty() || it == ".git" } && path.isNotBlank()

    /** 위키에서 완전히 숨기는 최상위 폴더 (트리·색인·검색·챗봇·/doc 공통 denylist). */
    val HIDDEN_TOP_LEVEL = setOf("docs", "templates")

    /**
     * 숨김 — 최상위 세그먼트가 denylist 이거나 실습 경로([isPracticePath]) 또는 학습용 파일([isStudyFile])이다.
     * 루트 직속 파일(index.md 등)은 세그먼트=파일명이라 denylist 비대상.
     * 숨김을 거르는 모든 곳(트리 · 글 목록 · 문서 · 옛 판 · 이력 · 변경 목록 · 색인 · 채팅)이 이 한 판정을 쓴다.
     */
    fun isHidden(path: String): Boolean =
        path.substringBefore("/") in HIDDEN_TOP_LEVEL || isPracticePath(path) || isStudyFile(path)

    /** 학습 콘텐츠의 파일 이름 — 힌트 · 정답의 요소를 담아 글 읽기 길에서 숨긴다(절 단위 학습 프로세스 조각 2) */
    const val STUDY_CONTENT_FILENAME = "4-study.md"
    /** 질문 글 · 정답 글의 파일 이름 — 변천사 편에서는 글 읽기 길에서 숨긴다(퀴즈 · 단계 학습은 판에서 그대로 읽는다) */
    const val QUESTION_FILENAME = "1-question.md"
    const val ANSWER_FILENAME = "3-answer.md"
    /** 변천사의 뿌리 폴더 — 편의 읽는 화면은 `post.md` 하나이고, 옆의 질문 · 정답 · 학습 콘텐츠는 단계 학습에만 쓴다(변천사 갱신 task 02) */
    const val HISTORY_ROOT = "history"

    /** 학습 콘텐츠 경로 — 마지막 조각(파일 이름)이 [STUDY_CONTENT_FILENAME] 와 대소문자 무관하게 같다(폴더 깊이 무관 · 그 이름의 폴더 아래 글은 아니다) */
    fun isStudyContentPath(path: String): Boolean = path.substringAfterLast("/").equals(STUDY_CONTENT_FILENAME, ignoreCase = true)

    /** 변천사 아래 경로 — 첫 마디가 정확히 [HISTORY_ROOT](대소문자를 가린다) */
    fun isUnderHistory(path: String): Boolean = path.substringBefore("/", missingDelimiterValue = "") == HISTORY_ROOT

    /** 변천사의 질문 · 정답 글 — 첫 마디가 [HISTORY_ROOT] 이고 파일 이름이 [QUESTION_FILENAME] · [ANSWER_FILENAME] 와 대소문자 무관하게 같다(폴더 깊이 무관) */
    fun isHistoryQuizPath(path: String): Boolean {
        if (!isUnderHistory(path)) return false
        val name = path.substringAfterLast("/")
        return name.equals(QUESTION_FILENAME, ignoreCase = true) || name.equals(ANSWER_FILENAME, ignoreCase = true)
    }

    /**
     * 학습용 파일 — 학습 콘텐츠([isStudyContentPath])와 변천사의 질문 · 정답 글([isHistoryQuizPath]). 숨김의 일부이고, 증분 색인은 이 경로의 변경을
     * 지움으로 넘긴다(숨김이 뒤늦게 적용돼도 색인에 남은 글을 지운다 — 그 밖의 숨김은 변경 목록에서 빠진다)
     */
    fun isStudyFile(path: String): Boolean = isStudyContentPath(path) || isHistoryQuizPath(path)

    /** 실습 폴더의 이름 — 주제 폴더 안의 이 폴더 아래는 글 읽기 길에서 숨긴다 */
    const val PRACTICE_FOLDER = "practice"

    /**
     * 실습 경로 — 폴더 조각 가운데 둘째 이후의 것이 정확히 `practice` 인 경로(주제 폴더 안의 `practice/` 아래 · 명세 ⑭ §10 · §11 P3a).
     * 최상위 `practice/` 는 기존 글의 자리라 아니다. 파일 이름 `practice.md` 도 아니다
     */
    fun isPracticePath(path: String): Boolean = path.split("/").dropLast(1).drop(1).any { folder -> folder == PRACTICE_FOLDER }
}
