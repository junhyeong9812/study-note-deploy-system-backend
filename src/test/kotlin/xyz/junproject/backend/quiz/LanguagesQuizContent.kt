package xyz.junproject.backend.quiz

import xyz.junproject.backend.quiz.domain.QuizSplitResult
import xyz.junproject.backend.quiz.domain.QuizSplitter

/**
 * 언어 주제(`languages/`)의 테스트 자료와 주제 경로의 표 — 명세 study-note 저장소
 * `docs/cross-cutting/plans/2026-12-23/languages-in-path/requirement-spec.md` 의 L1, 설계 `…/learning-path-config/design-languages.md` 1절.
 *
 * "`languages` 의 거절이 `cs` 와 같다"를 직접 보려고 경로를 뿌리를 받는 꼴([RootedPath])로 적는다 — 같은 꼴에 뿌리만 바꿔 넣어 견준다.
 */
object LanguagesQuizContent {
    const val LANGUAGES = "languages"
    const val CS = "cs"

    /** 실제 글 저장소의 두 깊이 — `languages/<언어>/syntax/<주제>` 와 `languages/<언어>/<주제>` */
    const val DEEP_TOPIC = "languages/java/syntax/05-arrays"
    const val SHALLOW_TOPIC = "languages/web-api/05-documentfragment-and-template"
    /** 질문 글이 없고 README 만 있는 실제 편 */
    const val WITHOUT_QUESTIONS_TOPIC = "languages/python/basics"

    /** 같은 주제를 `cs` 아래에 둔 경로 */
    fun underCs(topic: String): String = CS + topic.removePrefix(LANGUAGES)

    /** 경로의 꼴 하나 — [at] 에 뿌리를 넣으면 경로가 된다 */
    class RootedPath(val what: String, val at: (root: String) -> String)

    /** 주제 경로가 아닌 꼴 — 퀴즈 · 단계 학습 · 복습 · 채팅이 모두 거절한다 */
    val REJECTED = listOf(
        RootedPath("뿌리만") { it },
        RootedPath("뿌리와 끝의 /") { "$it/" },
        RootedPath("마디 다섯") { "$it/java/syntax/a/b/c" },
        RootedPath("빈 마디") { "$it//java" },
        RootedPath("가운데의 빈 마디") { "$it/java//05-arrays" },
        RootedPath("끝의 /") { "$it/java/syntax/05-arrays/" },
        RootedPath("처음의 /") { "/$it/java/syntax/05-arrays" },
        RootedPath("처음의 ./") { "./$it/java/syntax/05-arrays" },
        RootedPath("뿌리 바로 뒤의 ..") { "$it/../docs/x" },
        RootedPath("가운데의 ..") { "$it/java/../../docs/x" },
        RootedPath("끝의 ..") { "$it/java/.." },
        RootedPath("마디 .") { "$it/./java" },
        RootedPath(".git") { "$it/.git/x" },
        RootedPath("숨김 폴더") { "$it/java/.hidden" },
        RootedPath("인코딩된 ..") { "$it/%2e%2e/docs" },
        RootedPath("인코딩된 / 와 ..") { "$it/..%2Fdocs" },
        RootedPath("인코딩된 구분자") { "$it%2Fjava" },
        RootedPath("마디 안의 인코딩된 구분자") { "$it/java%2F05-arrays" },
        RootedPath("두 번 인코딩된 ..") { "$it/%252e%252e/docs" },
        RootedPath("역슬래시 구분자") { "$it\\java\\05-arrays" },
        RootedPath("역슬래시와 ..") { "$it/java\\..\\..\\docs" },
        RootedPath("실습 폴더") { "$it/java/syntax/05-arrays/practice" },
        RootedPath("실습 폴더의 문제") { "$it/java/practice/01-x" },
        RootedPath("뿌리 바로 아래의 실습 폴더") { "$it/practice/x" },
        RootedPath("대문자로 시작하는 뿌리") { "${it.replaceFirstChar(Char::uppercase)}/java/syntax/05-arrays" },
        RootedPath("모두 대문자인 뿌리") { "${it.uppercase()}/java/syntax/05-arrays" },
        RootedPath("뿌리 뒤에 글자가 붙음") { "${it}x/java" },
        RootedPath("뿌리 뒤에 붙임표가 붙음") { "$it-old/java" },
        RootedPath("뿌리 앞에 글자가 붙음") { "x$it/java" },
        RootedPath("다른 폴더 아래의 뿌리") { "docs/$it/x" },
        RootedPath("앞의 공백") { " $it/java/syntax/05-arrays" },
        RootedPath("뒤의 공백") { "$it/java/syntax/05-arrays " },
        RootedPath("마디 안의 공백") { "$it/java/05 arrays" },
        RootedPath("끝의 줄바꿈") { "$it/java\n" },
        RootedPath("가운데의 줄바꿈") { "$it/java\nx" },
        RootedPath("끝의 캐리지 리턴") { "$it/java\r" },
        RootedPath("NUL") { "$it/java\u0000" },
        RootedPath("NUL 뒤의 글자") { "$it/java\u0000/05-arrays" },
        RootedPath("콜론(git 의 판과 경로의 구분자)") { "$it/java:x" },
        RootedPath("붙임표로 시작하는 마디") { "$it/-java" },
        RootedPath("밑줄로 시작하는 마디") { "$it/_java" },
        RootedPath("한글 마디") { "$it/java/언어-특성" },
        RootedPath("숫자 뒤의 한글") { "$it/java/01-탄생" },
        RootedPath("전각 글자") { "$it/ｊava" },
        RootedPath("전각 점") { "$it/．．/x" },
        RootedPath("전각 빗금") { "$it／java" },
        RootedPath("결합 문자") { "$it/a\u0301" },
        RootedPath("git 의 부모 표시 ^") { "$it/java^" },
        RootedPath("git 의 조상 표시 ~") { "$it/java~1" },
        RootedPath("git 의 이력 표시 @{") { "$it/java@{0}" },
        RootedPath("git 의 경로 무늬 *") { "$it/java*" },
        RootedPath("마디 101자") { "$it/" + "a".repeat(101) },
    )

    /** 글 파일의 이름으로 끝나는 경로 — 퀴즈의 판정은 받고(폴더의 이름일 수 있다) 단계 학습의 판정은 거절한다. `cs` 의 지금 성질이다 */
    val ENDS_WITH_FILE_NAME = listOf(
        RootedPath("README.md") { "$it/README.md" },
        RootedPath("정리 글") { "$it/java/syntax/05-arrays/2-summary.md" },
        RootedPath("대문자 확장자") { "$it/java/X.MD" },
    )

    /** 실제 언어 글의 꼴(05-arrays 를 줄임)을 퀴즈의 번호 줄(`N. 제목`)로 적은 것 — 질문 하나에 코드와 작은 물음 여럿이 든다 */
    val QUESTIONS = """
        # java/syntax/05 — 배열 — 질문

        ## 질문

        <!-- 유형: (왜) / (예측) / (경계) / (연결) -->

        1. LANG-QUESTION-1 배열은 무엇의 인스턴스인가 (예측)

        ```java
        int[] a = new int[3];
        System.out.println(a.getClass().getName());
        ```

        - 출력은 무엇인가?
        - `a.length` 는 필드인가 메서드인가?

        2. LANG-QUESTION-2 공변성의 검사는 누가 언제 하는가 (왜)

        - 저장할 때 검사하는 JVM 명령은 무엇인가?
        - 제네릭은 왜 같은 선택을 하지 않았나?
    """.trimIndent() + "\n"

    val ANSWERS = """
        # java/syntax/05 — 배열 — 정답

        ## 정답

        ### 1. LANG-ANSWER-TITLE-1 배열은 Object 의 하위

        LANG-ANSWER-MARK-1 `[I` 가 찍히고 length 는 필드다.

        ### 2. LANG-ANSWER-TITLE-2 저장할 때

        LANG-ANSWER-MARK-2 aastore 가 검사한다.
    """.trimIndent() + "\n"

    /** 정답 글에만 있는 표식 — 답을 내기 전의 응답에 보이면 정답이 샌 것 */
    val ANSWER_MARKERS = listOf("LANG-ANSWER-MARK", "LANG-ANSWER-TITLE")

    val split: QuizSplitResult.Split get() = QuizSplitter.split(QUESTIONS, ANSWERS) as QuizSplitResult.Split

    fun hashOf(number: Int): String = split.questions.single { it.number == number }.hash

    /** [topic] 에 주제의 네 글을 지금 판에 둔다 — 거절될 경로에도 두어, 거절이 "파일이 없어서"가 아님을 본다 */
    fun install(notes: FakeNoteSource, topic: String, questions: String = QUESTIONS) = installFiles(notes, mapOf(
        "$topic/1-question.md" to questions, "$topic/2-summary.md" to "# 요약\n", "$topic/3-answer.md" to ANSWERS, "$topic/metadata.md" to "# metadata\n"))

    fun installFiles(notes: FakeNoteSource, files: Map<String, String>) {
        files.forEach { (path, text) -> notes.history[notes.head to path] = text }
        notes.current.putAll(files)
    }
}
