package xyz.junproject.backend.practice.domain

import xyz.junproject.backend.content.domain.PathGuard
import java.util.Locale

/**
 * 실습 경로의 꼴(명세 ⑭ §19 "경로의 검사" · §20 지적 3 · 4) — 글 저장소에 닿기 전에 본다.
 * 조각 = `[A-Za-z0-9._-]+` 이고 `.` 으로 시작하지 않는다(`..` · `.git` · 빈 조각 · 판 지정자 · 글로브 · 공백이 모두 여기서 걸린다).
 */
object PracticePath {
    const val MAX_LENGTH = 400

    private val SEGMENT = Regex("[A-Za-z0-9._-]+")
    /** 문제 폴더의 이름 — 두 자리 번호 · 하이픈 · 소문자 · 숫자 · 하이픈 */
    private val PROBLEM_FOLDER = Regex("[0-9]{2}-[a-z0-9-]+")

    fun isSegment(segment: String): Boolean = SEGMENT.matches(segment) && !segment.startsWith(".")

    /** 문제 폴더 = `<주제 조각…>/practice/<NN-이름>` — `practice` 조각은 정확히 하나이고 끝에서 둘째 · 400자 이하 */
    fun isProblemPath(path: String): Boolean {
        if (path.length > MAX_LENGTH) return false
        val segments = path.split("/")
        if (segments.size < 3 || !segments.all(::isSegment)) return false
        if (segments.count { it == PathGuard.PRACTICE_FOLDER } != 1) return false
        return segments[segments.size - 2] == PathGuard.PRACTICE_FOLDER && PROBLEM_FOLDER.matches(segments.last())
    }

    /** 문제 목록의 주제 — 조각 하나 이상 · 400자 이하 · `practice` 조각 없음 */
    fun isTopic(topic: String): Boolean {
        if (topic.isEmpty() || topic.length > MAX_LENGTH) return false
        val segments = topic.split("/")
        return segments.all(::isSegment) && segments.none { it == PathGuard.PRACTICE_FOLDER }
    }

    /** 글 읽기 길이 숨기는 주제(첫 조각 `docs` · `templates`) 아래 — 실습 경로도 열지 않는다 */
    fun isUnderHiddenTopic(path: String): Boolean = path.substringBefore("/") in PathGuard.HIDDEN_TOP_LEVEL

    /**
     * 두 상대 경로가 한 실행 폴더에서 부딪히는가 — 같음 · 한쪽이 다른 쪽의 폴더 · 대소문자만 다름(대소문자를 가리지 않는 파일 시스템에서 한 자리).
     * 문제의 꼴(§10)과 제출 파일의 검사(러너 §14)가 같은 눈으로 본다
     */
    fun collides(first: String, second: String): Boolean {
        val left = first.lowercase(Locale.ROOT)
        val right = second.lowercase(Locale.ROOT)
        return left == right || left.startsWith("$right/") || right.startsWith("$left/")
    }
}
