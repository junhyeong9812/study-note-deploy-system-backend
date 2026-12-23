package xyz.junproject.backend.history

import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.Assertions.assertEquals
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import tools.jackson.databind.json.JsonMapper
import xyz.junproject.backend.content.api.ContentController
import xyz.junproject.backend.content.api.HistoryController
import xyz.junproject.backend.content.domain.DocumentSections
import xyz.junproject.backend.content.usecase.HistoryService
import xyz.junproject.backend.content.usecase.TreeService
import xyz.junproject.backend.learning.api.LearningController
import xyz.junproject.backend.learning.domain.LearningPlan
import xyz.junproject.backend.learning.usecase.LearningPathService
import xyz.junproject.backend.progress.LogCapture
import xyz.junproject.backend.progress.domain.Grade
import xyz.junproject.backend.progress.domain.VisitorToken
import xyz.junproject.backend.progress.usecase.AnswerSubmission
import xyz.junproject.backend.progress.usecase.FakeProgressRecords
import xyz.junproject.backend.progress.usecase.StudyProgressService
import xyz.junproject.backend.progress.usecase.Visitor
import xyz.junproject.backend.quiz.FakeChatHistory
import xyz.junproject.backend.quiz.MutableClock
import xyz.junproject.backend.quiz.api.QuizController
import xyz.junproject.backend.quiz.domain.QuizSplitResult
import xyz.junproject.backend.quiz.domain.QuizSplitter
import xyz.junproject.backend.quiz.usecase.NewVisitorLimit
import xyz.junproject.backend.quiz.usecase.QuizService
import xyz.junproject.backend.shared.api.GlobalErrorHandler
import xyz.junproject.backend.shared.infra.GitRepository
import xyz.junproject.backend.study.FakeGrader
import xyz.junproject.backend.study.FakeGradingClaim
import xyz.junproject.backend.study.FakeGradingQuota
import xyz.junproject.backend.study.api.ReviewController
import xyz.junproject.backend.study.api.StudyController
import xyz.junproject.backend.study.usecase.StudyService
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * 변천사 편의 단계 학습(task 02 — 명세 study-note 저장소 `docs/cross-cutting/plans/2026-12-10/history-update/requirement-spec.md`
 * 「task 02 의 계약 (확정)」)의 테스트 자료.
 *
 * 편의 꼴(계약 "파일의 꼴"): 편의 폴더 `history/<갈래>/<편>/` 에 `post.md`(정리 글의 자리 — 바뀌지 않는다) 옆에 `1-question.md` · `3-answer.md` · `4-study.md` 가 함께.
 * 글마다 새면 안 되는 표지: 질문 [QUESTION_SECRET] · 정답 [ANSWER_SECRET] · 학습 콘텐츠 [STUDY_SECRET]. 정리 글(`post.md`)의 표지는 `POST-…-MARK`.
 */
object HistoryContent {
    const val QUESTION_SECRET = "HISTORY-QUESTION-SECRET"
    const val ANSWER_SECRET = "HISTORY-ANSWER-SECRET"
    const val STUDY_SECRET = "HISTORY-STUDY-SECRET"
    val SECRETS = listOf(QUESTION_SECRET, ANSWER_SECRET, STUDY_SECRET)

    /** 세 파일이 모두 있는 편 — quiz · 단계 학습이 열린다 */
    const val BIRTH = "history/rust/01-탄생-1.0"
    /** 질문 · 정답만 있고 학습 콘텐츠가 없는 편 — reading */
    const val EDITION = "history/rust/02-에디션"
    /** 정리 글(`post.md`)뿐인 편 — 콘텐츠가 없는 편 · reading */
    const val OWNERSHIP = "history/rust/03-소유권"
    /** 세 파일이 있는데 주제 경로의 판정 밖(세 마디 깊이) — reading + WARN */
    const val DEEP = "history/rust/04-깊이/05-묶음"
    /** 세 파일이 있는데 질문 글을 쪼갤 수 없는 편(질문 둘 · 정답 하나) — quiz + no_quiz */
    const val UNSPLITTABLE = "history/rust/06-쪼갤-수-없음"
    /** 질문 · 학습 콘텐츠만 있고 정답 글이 없는 편 — reading */
    const val NO_ANSWER = "history/rust/07-답-없음"
    const val RUST_PATH = "history/rust"

    /** cs 의 단계 학습 주제(질문 · 정리 · 정답 · 학습 콘텐츠) */
    const val CS_STUDY = "cs/os/01-process"
    /** cs 의 요약만 있는 주제 — reading */
    const val CS_READING = "cs/os/02-reading"
    /** cs 의 학습 콘텐츠가 없는 퀴즈 주제 */
    const val CS_QUIZ = "cs/os/03-thread"
    const val CS_PATH = "cs/os"

    /** 편의 정리 글 — 절은 머리말(차례 0) · ALPHA(1) · BRAVO(2) · 출처(3) */
    fun post(topic: String): String = """
        # 편 $topic POST-INTRO-MARK

        머리말 POST-INTRO-BODY-MARK $topic

        ## 1. 시대적 배경 POST-ALPHA-MARK

        POST-ALPHA-BODY-MARK 새 언어가 필요했던 까닭

        ## 2. 1.0 으로 가는 길 POST-BRAVO-MARK

        POST-BRAVO-BODY-MARK 안정성의 약속

        ## 출처 POST-SOURCE-MARK

        - POST-SOURCE-BODY-MARK 1차 출처
    """.trimIndent() + "\n"

    const val ALPHA_TITLE = "1. 시대적 배경 POST-ALPHA-MARK"
    const val BRAVO_TITLE = "2. 1.0 으로 가는 길 POST-BRAVO-MARK"

    /** 질문 둘 */
    fun questions(topic: String): String =
        "# $topic — 질문\n\n## 질문\n\n1. $QUESTION_SECRET-1 Rust 는 왜 소유권을 골랐는가?\n2. $QUESTION_SECRET-2 1.0 의 안정성 약속은 무엇을 바꿨는가?\n"

    fun answers(topic: String): String =
        "# $topic — 정답\n\n## 정답\n\n### 1. 소유권\n\n$ANSWER_SECRET-1 메모리 안전을 GC 없이.\n\n### 2. 안정성\n\n$ANSWER_SECRET-2 판을 올려도 깨지지 않는다.\n"

    /** 정답이 하나뿐 — 질문 둘과 쪼갤 수 없다 */
    fun oneAnswer(topic: String): String = "# $topic — 정답\n\n## 정답\n\n### 1. 소유권\n\n$ANSWER_SECRET-1 하나뿐인 정답.\n"

    /** 질문마다 요소의 수 */
    val ELEMENT_COUNTS = mapOf(1 to 2, 2 to 2)

    /** 학습 콘텐츠 — ALPHA 의 퀴즈 Q1 · BRAVO 는 대조까지 · 통합은 연결 쓰기 하나 + Q2(cs 의 꼴 그대로 · 절의 이름은 `post.md` 의 절에서) */
    fun study(topic: String): String =
        "# $topic — 학습\n\n## 절\n\n" +
            "### $ALPHA_TITLE\n- 읽기 전 질문: PRE-ALPHA-MARK 새 언어가 필요하다면 무엇부터 정하겠는가?\n- 퀴즈: Q1\n\n" +
            "### $BRAVO_TITLE\n- 읽기 전 질문: PRE-BRAVO-MARK 안정성을 약속하려면 무엇을 포기하겠는가?\n\n" +
            "## 힌트\n\n" + listOf(1, 2).joinToString("\n") { number -> "### Q$number\n" + (1..3).joinToString("") { "$it. $STUDY_SECRET 힌트 Q$number-$it\n" } } +
            "\n## 정답의 요소\n\n" + listOf(1, 2).joinToString("\n") { number ->
                "### Q$number\n" + (1..ELEMENT_COUNTS.getValue(number)).joinToString("") { "- $STUDY_SECRET 요소 Q$number-$it 의 주장이다.\n" }
            } +
            "\n## 바꾼 질문\n\n" + listOf(1, 2).joinToString("\n") { "### Q$it\n- $STUDY_SECRET 바꾼 질문 Q$it\n" } +
            "\n## 통합\n\n- 연결 쓰기: 두 절을 이어 설명하라.\n- 퀴즈: Q2\n"

    /** 편 하나의 파일 — [question] · [answer] · [study] 가 거짓이면 그 파일을 두지 않는다 */
    fun episode(topic: String, question: Boolean = true, answer: Boolean = true, study: Boolean = true, answers: String = answers(topic)): Map<String, String> =
        buildMap {
            put("$topic/post.md", post(topic))
            if (question) put("$topic/1-question.md", questions(topic))
            if (answer) put("$topic/3-answer.md", answers)
            if (study) put("$topic/4-study.md", study(topic))
        }

    /** 변천사의 정리 글만(학습 콘텐츠가 붙기 전의 판) */
    fun historyPostsOnly(): Map<String, String> = linkedMapOf(
        "history/README.md" to "# 변천사\n",
        "$RUST_PATH/README.md" to "# rust\n",
    ) + listOf(BIRTH, EDITION, OWNERSHIP, DEEP, UNSPLITTABLE, NO_ANSWER).associate { "$it/post.md" to post(it) }

    /** 변천사의 학습 콘텐츠를 붙인 판 — 편마다 위의 갈래 */
    fun historyWithStudy(): Map<String, String> = historyPostsOnly() +
        episode(BIRTH) +
        episode(EDITION, study = false) +
        episode(DEEP) +
        episode(UNSPLITTABLE, answers = oneAnswer(UNSPLITTABLE)) +
        episode(NO_ANSWER, answer = false)

    // ── cs ─────────────────────────────────────────────

    fun csSummary(topic: String): String = post(topic).replace("POST-", "CS-")
    fun csQuestions(topic: String): String = questions(topic).replace(QUESTION_SECRET, "CS-QUESTION")
    fun csAnswers(topic: String): String = answers(topic).replace(ANSWER_SECRET, "CS-ANSWER")
    fun csStudy(topic: String): String = study(topic).replace("POST-", "CS-").replace(STUDY_SECRET, "CS-STUDY")

    fun csFiles(): Map<String, String> = linkedMapOf(
        "$CS_STUDY/1-question.md" to csQuestions(CS_STUDY), "$CS_STUDY/2-summary.md" to csSummary(CS_STUDY),
        "$CS_STUDY/3-answer.md" to csAnswers(CS_STUDY), "$CS_STUDY/4-study.md" to csStudy(CS_STUDY),
        "$CS_READING/2-summary.md" to csSummary(CS_READING),
        "$CS_QUIZ/1-question.md" to csQuestions(CS_QUIZ), "$CS_QUIZ/2-summary.md" to csSummary(CS_QUIZ), "$CS_QUIZ/3-answer.md" to csAnswers(CS_QUIZ),
    )

    /** 두 판의 견줌에 쓰는 판 — 앞(학습 콘텐츠가 붙기 전) · 뒤(붙은 뒤) */
    fun before(): Map<String, String> = csFiles() + historyPostsOnly()
    fun after(): Map<String, String> = csFiles() + historyWithStudy()

    /** 그 질문의 해시(퀴즈 API 와 같은 값) */
    fun hashOf(questions: String, answers: String, number: Int): String =
        (QuizSplitter.split(questions, answers) as QuizSplitResult.Split).questions.single { it.number == number }.hash
}

/**
 * 실제 [GitRepository] 위의 시험대 — 테스트 이미지에 git 이 없어(실제 git 테스트는 건너뛰어진다) 작업 트리를 보고 답하는 가짜 git 셸 스크립트를 쓴다
 * (`StudyContentHiddenTest` 와 같은 꼴). 숨김을 거르는 자리 · 트리의 입력 · 판을 지정한 읽기가 모두 실제 코드다.
 * 가짜 git: `ls-files` = 작업 트리의 `.md` 전부(숨김으로 거르기 전) · `show <판>:<경로>` · `cat-file --batch`(표준 입력의 줄마다) = 그 파일 · `ls-tree` = 있으면 그 파일 · `rev-parse` = [HEAD] ·
 * `log` = [recentFile](HEAD) 또는 경로를 더한 커밋 하나 · `diff` = [diffFile]. [breakGit] 뒤에는 모든 명령이 실패한다(git 의 장애).
 * 실제 서비스들([QuizService] · [StudyService] · [LearningPathService] · [TreeService])과 컨트롤러를 가짜 기록 저장소([FakeProgressRecords]) 위에 세운다.
 */
class HistoryGitBed(root: File, files: Map<String, String>, start: Instant = NOW) : AutoCloseable {
    companion object {
        /** 한국 시각 2026-12-10 10:00 */
        val NOW: Instant = Instant.parse("2026-12-10T01:00:00Z")
        val TODAY: LocalDate = LocalDate.of(2026, 12, 10)
        const val HEAD = "1234567890abcdef1234567890abcdef12345678"
        const val VISITOR_COOKIE = "study_visitor"
        val json: JsonMapper = JsonMapper.builder().build()
        val plan: LearningPlan = checkNotNull(LearningPlan::class.java.classLoader.getResourceAsStream(LearningPlan.RESOURCE)).use(LearningPlan::read)
    }

    val repoDir = File(root, "repo")
    val recentFile = File(root, "recent.out")
    val diffFile = File(root, "diff.out")
    private val brokenFlag = File(root, "git-broken")
    val clock = MutableClock(start)
    val logs = LogCapture()
    val requestLog get() = logs.requestLog

    init {
        repoDir.mkdirs()
        recentFile.writeText("")
        diffFile.writeText("")
        files.forEach { (path, text) -> write(path, text) }
    }

    val git = GitRepository(repoDir, fakeGit(File(root, "git")), requestTimeout = Duration.ofSeconds(10), syncTimeout = Duration.ofSeconds(30))
    val records = FakeProgressRecords()
    val progress = StudyProgressService(records, clock, logs.requestLog)
    val tree = TreeService(git, logs.requestLog)
    val learning = LearningPathService(plan, tree, git, progress, logs.requestLog, clock = clock)
    val newVisitorLimit = NewVisitorLimit(clock)
    val quiz = QuizService(git, progress, FakeChatHistory(), clock, logs.requestLog, newVisitorLimit = newVisitorLimit)
    val study = StudyService(git, progress, clock, logs.requestLog, newVisitorLimit, FakeGrader(), FakeGradingQuota(), FakeGradingClaim())

    val mockMvc: MockMvc = MockMvcBuilders.standaloneSetup(
        ContentController(git, tree, logs.requestLog),
        HistoryController(HistoryService(git, logs.requestLog), logs.requestLog),
        QuizController(quiz, logs.requestLog),
        StudyController(study, logs.requestLog),
        ReviewController(study, logs.requestLog),
        LearningController(learning, logs.requestLog),
    ).setControllerAdvice(GlobalErrorHandler(logs.requestLog)).build()

    override fun close() {
        learning.close()
        logs.close()
    }

    fun write(path: String, text: String) {
        val file = File(repoDir, path)
        file.parentFile.mkdirs()
        file.writeText(text)
    }

    /** 이 뒤로 가짜 git 의 모든 명령이 장애(종료 코드 128 · "없음"이 아닌 문구) */
    fun breakGit() { brokenFlag.writeText("broken") }

    private fun fakeGit(script: File): String {
        script.writeText("""
            #!/bin/sh
            if [ -f '${brokenFlag.absolutePath}' ]; then echo 'error: fake git is broken (test)'; exit 128; fi
            command=''
            last=''
            for argument in "${'$'}@"; do
              last="${'$'}argument"
              if [ -z "${'$'}command" ]; then
                case "${'$'}argument" in ls-files|diff|log|show|rev-parse|ls-tree|cat-file) command="${'$'}argument" ;; esac
              fi
            done
            case "${'$'}command" in
              ls-files) find . -name '*.md' -type f | sed 's|^\./||' | sort ;;
              diff) cat '${diffFile.absolutePath}' ;;
              log)
                if [ "${'$'}last" = "HEAD" ]; then cat '${recentFile.absolutePath}'
                else printf '\036%s\000%s\000%s\000A\000%s\000' "$HEAD" '2026-12-10T09:00:00+09:00' 'add' "${'$'}last"; fi ;;
              rev-parse) echo $HEAD ;;
              ls-tree) if [ -f "${'$'}last" ]; then printf '100644 blob 0123456789012345678901234567890123456789\t%s\000' "${'$'}last"; fi ;;
              show)
                path="${'$'}{last#*:}"
                if [ -f "${'$'}path" ]; then cat "${'$'}path"; else echo "fatal: path '${'$'}path' does not exist in '$HEAD'"; exit 128; fi ;;
              cat-file)
                while IFS= read -r line; do
                  path="${'$'}{line#*:}"
                  if [ -f "${'$'}path" ]; then echo "0123456789012345678901234567890123456789 blob ${'$'}((${'$'}(wc -c < "${'$'}path")))"; cat "${'$'}path"; echo
                  else echo "${'$'}line missing"; fi
                done ;;
              *) exit 0 ;;
            esac
        """.trimIndent() + "\n")
        script.setExecutable(true)
        return script.absolutePath
    }

    // ── 부르기 ──────────────────────────────────────────

    fun perform(builder: MockHttpServletRequestBuilder): MockHttpServletResponse = mockMvc.perform(builder).andReturn().response

    private fun MockHttpServletRequestBuilder.withCookies(cookies: Array<out Cookie>) = apply { if (cookies.isNotEmpty()) cookie(*cookies) }

    fun get(path: String, vararg params: Pair<String, String>, cookies: Array<out Cookie> = emptyArray()): MockHttpServletResponse =
        perform(MockMvcRequestBuilders.get(path).apply { params.forEach { (name, value) -> param(name, value) } }.withCookies(cookies))

    fun post(path: String, body: Map<String, Any?>, vararg cookies: Cookie): MockHttpServletResponse =
        perform(MockMvcRequestBuilders.post(path).contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(body).toByteArray(Charsets.UTF_8)).withCookies(cookies))

    fun studyTopic(topic: String, vararg cookies: Cookie) = get("/api/study/topic", "topic" to topic, cookies = cookies)
    fun quizQuestions(topic: String, vararg cookies: Cookie) = get("/api/quiz/questions", "topic" to topic, cookies = cookies)
    fun learningPath(id: String, vararg cookies: Cookie) = get("/api/learning/path", "id" to id, cookies = cookies)
    fun learningPaths(vararg cookies: Cookie) = get("/api/learning/paths", cookies = cookies)
    fun learningHistory(vararg cookies: Cookie) = get("/api/learning/history", "days" to "84", cookies = cookies)
    fun reviewToday(vararg cookies: Cookie) = get("/api/review/today", cookies = cookies)
    fun quizReview(vararg cookies: Cookie) = get("/api/quiz/review", cookies = cookies)
    fun reading(topic: String, read: Boolean, vararg cookies: Cookie) = post("/api/learning/reading", linkedMapOf("topic" to topic, "read" to read), *cookies)

    fun predict(topic: String, sectionId: String, vararg cookies: Cookie, predictionId: UUID = UUID.randomUUID()) =
        post("/api/study/predictions", linkedMapOf("prediction_id" to predictionId.toString(), "topic" to topic, "section_id" to sectionId,
            "prediction" to "PREDICTION-TEXT-MARK 둘로 나눠 한쪽만 기계를 만지게 하겠다"), *cookies)

    fun contrast(topic: String, sectionId: String, vararg cookies: Cookie, contrastId: UUID = UUID.randomUUID()) =
        post("/api/study/contrasts", linkedMapOf("contrast_id" to contrastId.toString(), "topic" to topic, "section_id" to sectionId,
            "verdict" to "SAME", "explanation" to null), *cookies)

    fun answer(topic: String, question: String, attemptId: UUID, vararg cookies: Cookie) =
        post("/api/study/answers", linkedMapOf("attempt_id" to attemptId.toString(), "topic" to topic, "question" to question,
            "answer" to "LEARNER-ANSWER-MARK 메모리 안전을 GC 없이 지키려고"), *cookies)

    fun confirm(attemptId: UUID, elements: List<Boolean>, vararg cookies: Cookie) =
        post("/api/study/confirmations", linkedMapOf("attempt_id" to attemptId.toString(), "elements" to elements), *cookies)

    fun connect(topic: String, texts: List<String>, vararg cookies: Cookie, connectionId: UUID = UUID.randomUUID()) =
        post("/api/study/connections", linkedMapOf("connection_id" to connectionId.toString(), "topic" to topic, "texts" to texts), *cookies)

    // ── 준비 ────────────────────────────────────────────

    /** 이미 있는 방문자 — 그 쿠키와 줄(저장소에 바로 만든다) */
    fun knownVisitor(token: String = "H".repeat(37) + "%06d".format(records.visitorsByHash.size + 1)): Pair<Cookie, Visitor> {
        val visitor = records.createVisitor(VisitorToken.hash(token), TODAY, clock.instant())
        records.calls.clear()
        return Cookie(VISITOR_COOKIE, token) to visitor
    }

    /** 시도 한 줄을 바로 넣는다(채점이 있으면 낸 시각 1분 뒤) — 지금 판의 질문 해시 */
    fun putAttempt(visitor: Visitor, topic: String, number: Int, submittedAt: Instant, grade: Grade?, attemptId: UUID = UUID.randomUUID()): UUID {
        val questions = File(repoDir, "$topic/1-question.md").readText()
        val answers = File(repoDir, "$topic/3-answer.md").readText()
        records.put(visitor.id, AnswerSubmission(attemptId, topic, number, "심어 둔 답 $number", HEAD, HistoryContent.hashOf(questions, answers, number)), submittedAt)
        if (grade != null) records.putGrade(attemptId, grade, submittedAt.plusSeconds(60))
        return attemptId
    }

    /** "다 읽음" 표시를 저장소에 바로 넣는다(그 주제가 지금 quiz 여도 — 옛 표시) */
    fun putReadingMark(visitor: Visitor, topic: String, markedAt: Instant) {
        val dayStart = markedAt.minus(Duration.ofDays(1))
        records.recordReadingMark(visitor.id, topic, true, markedAt, dayStart, markedAt.plus(Duration.ofDays(1)), 1_000)
    }

    /** 정리 글의 차례 [order] 의 절 id(`post.md` 를 나눈 것) */
    fun sectionIdOf(topic: String, order: Int, summaryFile: String = "post.md"): String =
        DocumentSections.of(File(repoDir, "$topic/$summaryFile").readText())[order].id

    // ── 응답 읽기 ──────────────────────────────────────

    fun text(response: MockHttpServletResponse): String = response.getContentAsString(Charsets.UTF_8)

    @Suppress("UNCHECKED_CAST")
    fun body(response: MockHttpServletResponse): Map<String, Any?> = json.readValue(text(response), Map::class.java) as Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    fun data(response: MockHttpServletResponse): Map<String, Any?> {
        assertEquals(200, response.status, "200 이 아니다: ${text(response)}")
        return body(response)["data"] as Map<String, Any?>
    }

    @Suppress("UNCHECKED_CAST")
    fun errorCode(response: MockHttpServletResponse): Any? = (body(response)["error"] as Map<String, Any?>?)?.get("code")

    /** 학습 경로 하나의 주제(topic → 그 주제의 칸) */
    @Suppress("UNCHECKED_CAST")
    fun topicsOf(pathData: Map<String, Any?>): Map<String, Map<String, Any?>> =
        (pathData["topics"] as List<Map<String, Any?>>).associateBy { it["topic"] as String }

    /** 트리의 모든 폴더의 docs 의 경로 */
    @Suppress("UNCHECKED_CAST")
    fun treePaths(node: Map<String, Any?>): List<String> =
        (node["docs"] as List<Map<String, Any?>>).map { it["path"] as String } +
            (node["children"] as List<Map<String, Any?>>).flatMap { child -> treePaths(child) }

    /** 트리에서 그 경로의 폴더(없으면 null) */
    @Suppress("UNCHECKED_CAST")
    fun treeNode(node: Map<String, Any?>, path: String): Map<String, Any?>? {
        if (node["path"] == path) return node
        return (node["children"] as List<Map<String, Any?>>).firstNotNullOfOrNull { child -> treeNode(child, path) }
    }

    @Suppress("UNCHECKED_CAST")
    fun tree(): Map<String, Any?> = data(get("/api/tree"))["tree"] as Map<String, Any?>
}
