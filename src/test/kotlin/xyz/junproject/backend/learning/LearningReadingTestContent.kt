package xyz.junproject.backend.learning

import xyz.junproject.backend.content.usecase.NoteSourcePort
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.quiz.FakeNoteSource
import xyz.junproject.backend.quiz.domain.QuizSplitResult
import xyz.junproject.backend.quiz.domain.QuizSplitter
import xyz.junproject.backend.shared.infra.RequestLog
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 읽음 표시의 테스트([LearningReadingApiTest] · [LearningReadingNewVisitorLimitTest])가 함께 쓰는 글 저장소의 자료와 가짜.
 * 경로는 실제 설정(리소스 `learning-paths.json`)을 따른다 — history/java 의 차례는 설정의 `orders`(jdk-1.0 → jdk-1.1 → java-5 → java-10 → 99-그-뒤)이고
 * 트리의 이름순(99-그-뒤 → java-10 → java-5 → jdk-1.0 → jdk-1.1)과 다르다.
 */
object LearningReadingTestContent {
    const val JDK_10 = "history/java/jdk-1.0"
    const val JDK_11 = "history/java/jdk-1.1"
    const val JAVA_5 = "history/java/java-5"
    const val JAVA_10 = "history/java/java-10"
    const val JAVA_AFTER = "history/java/99-그-뒤"
    /** history/java 의 주제 — 설정의 차례 */
    val JAVA_TOPICS = listOf(JDK_10, JDK_11, JAVA_5, JAVA_10, JAVA_AFTER)

    const val SPRING_FIRST = "history/spring/framework-1.x"
    const val SPRING_BOOT = "history/spring/boot-1.x"
    /** history/spring 의 주제 — 설정의 차례(framework-1.x 가 boot-1.x 보다 앞) */
    val SPRING_TOPICS = listOf(SPRING_FIRST, SPRING_BOOT)

    const val DATABASE_ERA = "history/database/01-관계형-시대"
    /** 묶음 폴더 안의 편(history/web/era 는 묶음 폴더) */
    const val WEB_BUNDLED = "history/web/era/01-a"

    const val PROCESS = "cs/os/01-process"
    /** cs 의 요약만 있는 주제 — reading */
    const val CS_READING = "cs/os/02-reading"
    /** 질문 글은 있는데 쪼갤 수 없는 주제 — quiz · no_quiz */
    const val BROKEN = "cs/os/03-broken"
    /** cs 의 마지막 경로(Part 7) */
    const val RAG = "cs/ai-engineering/01-rag"
    const val PLAYGROUND_GRID = "playground/css/grid/01-g"
    /** 설정에 없는 cs 폴더의 글 하나(질문 글 없음) */
    const val OLD_COLLECTION = "cs/foundations/01-old"

    val QUIZ_TOPICS = listOf(PROCESS, RAG, PLAYGROUND_GRID)
    val POST_TOPICS = JAVA_TOPICS + SPRING_TOPICS + listOf(DATABASE_ERA, WEB_BUNDLED, OLD_COLLECTION)

    fun questionsText(marker: String) = "# 질문\n\n## 질문\n\n1. QUESTION-MARK $marker 의 질문은?\n"
    fun answersText(marker: String) = "# 정답\n\n## 정답\n\n### 1. ANSWER-TITLE\n\nANSWER-MARK $marker 의 정답\n"

    /** 지금 판의 글 전부(경로 → 글) */
    fun contentFiles(): Map<String, String> {
        val files = linkedMapOf<String, String>()
        QUIZ_TOPICS.forEach { topic ->
            files["$topic/1-question.md"] = questionsText(topic)
            files["$topic/3-answer.md"] = answersText(topic)
        }
        POST_TOPICS.forEach { topic -> files["$topic/post.md"] = "# 편\n\nSUMMARY-MARK $topic\n" }
        files["history/java/README.md"] = "# java\n"
        files["$CS_READING/2-summary.md"] = "# 요약\n\nSUMMARY-MARK $CS_READING\n"
        files["$BROKEN/1-question.md"] = "# 질문\n\n## 질문\n\n1. 하나?\n2. 둘?\n"
        files["$BROKEN/3-answer.md"] = answersText(BROKEN)
        // 실습 폴더(주제 안의 practice/) · 숨김 최상위 폴더
        files["$PROCESS/practice/01-ex/problem.md"] = "# 문제\n"
        files["docs/notes/post.md"] = "# 숨김\n"
        files["templates/page/post.md"] = "# 숨김\n"
        return files
    }

    fun freshSha(): String = (UUID.randomUUID().toString() + UUID.randomUUID().toString()).replace("-", "").take(40)

    /** 그 판의 그 퀴즈 주제의 질문 1 의 해시 */
    fun hashOf(notes: FakeNoteSource, sha: String, topic: String): String =
        (QuizSplitter.split(notes.history.getValue(sha to "$topic/1-question.md"), notes.history.getValue(sha to "$topic/3-answer.md")) as QuizSplitResult.Split)
            .questions.single { it.number == 1 }.hash
}

/** 판을 지정한 글 읽기를 문에 걸 수 있는 글 저장소 — 나머지는 [FakeNoteSource] 그대로 */
class GatedReadingNotes(val inner: FakeNoteSource) : NoteSourcePort by inner {
    @Volatile var gate: CountDownLatch? = null

    override fun readFileAt(sha: String, path: String): String {
        gate?.await(30, TimeUnit.SECONDS)
        return inner.readFileAt(sha, path)
    }
}

/** 트리를 읽지 못하게 할 수 있는 트리 — [failing] 이면 [get] 이 던진다 */
class SwitchableTree(notes: NoteSourcePort, requestLog: RequestLog) : TreeService(notes, requestLog) {
    @Volatile var failing = false

    override fun get(requestId: String): CachedTree {
        if (failing) throw IllegalStateException("git unavailable (fake tree)")
        return super.get(requestId)
    }
}
