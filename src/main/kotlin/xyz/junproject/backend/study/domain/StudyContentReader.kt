package xyz.junproject.backend.study.domain

import xyz.junproject.backend.content.domain.DocumentSection
import xyz.junproject.backend.content.domain.DocumentSections
import xyz.junproject.backend.quiz.domain.QuizQuestion
import xyz.junproject.backend.quiz.domain.QuizSplitResult
import xyz.junproject.backend.quiz.domain.QuizSplitter

/**
 * `4-study.md` 의 글 + 같은 주제의 `1-question.md` · `2-summary.md` 의 글 → [StudyContentReading](구조 또는 꼴이 어긋남).
 * 순수 함수 — 예외를 던지지 않는다(꼴이 어긋나면 [StudyContentReading.Malformed]). 규칙은 명세 "조각 2 의 계약" · "고침 1" · "고침 2" — 한 글이 여러 규칙을 어기면 처음 만난 하나만.
 * 보는 차례: 빈 글 · H1 → `##` 의 이름 · 차례 · 빠짐 · 빈 `## 절` · 빈 `## 새 질문` → 줄의 꼴(꼴이 아닌 줄 · 질문의 이름 · 답 구분자) → 내용(질문 파일 · 절 · 질문의 자리 · 재료의 수 · 통합).
 * 코드 울타리는 [DocumentSections] 의 판정으로 가려 그 안의 `##` · `###` 를 머리로 보지 않지만, 울타리 줄과 그 안의 줄도 꼴을 본다(학습 글의 어느 자리에도 울타리의 꼴은 없다 —
 * 울타리 안에 글을 숨기지 못한다). H1 과 첫 `##` 사이에는 빈 줄만. 빈 불릿(`-` 뿐인 줄)은 건너뛴다(빈 불릿 · 링크 · 언어 태그는 검사기만 본다).
 * "비어 있다"는 유니코드 공백(NBSP · U+3000 포함 — Kotlin 의 `isBlank` · `trim`)으로 판정하고, 칸의 글은 앞뒤 공백을 뗀다.
 */
object StudyContentReader {
    private const val SECTIONS = "절"
    private const val NEW_QUESTIONS = "새 질문"
    private const val HINTS = "힌트"
    private const val ANSWER_ELEMENTS = "정답의 요소"
    private const val REPHRASED_QUESTIONS = "바꾼 질문"
    private const val INTEGRATION = "통합"

    /** `##` — 이것만, 이 차례로 */
    private val PART_NAMES = listOf(SECTIONS, NEW_QUESTIONS, HINTS, ANSWER_ELEMENTS, REPHRASED_QUESTIONS, INTEGRATION)
    private val OPTIONAL_PARTS = setOf(NEW_QUESTIONS)
    /** `###` 를 두지 않고 줄만 두는 `##` — 그 안의 `###` 줄은 꼴이 아닌 줄이다 */
    private val PARTS_WITHOUT_ITEMS = setOf(NEW_QUESTIONS, INTEGRATION)

    /** 질문의 이름 — 수는 ASCII `[1-9][0-9]*`(`Q0` · `Q01` · 전각 숫자는 이름 오류) */
    private val QUESTION_NAME = Regex("""[QN][1-9][0-9]*""")
    private val NEW_QUESTION_NAME = Regex("""N[1-9][0-9]*""")
    private val PRE_READING_LINE = Regex("""- 읽기 전 질문: (.*)""")
    private val QUIZ_LINE = Regex("""- 퀴즈: (.*)""")
    private val CONNECTING_LINE = Regex("""- 연결 쓰기: (.*)""")
    /** 새 질문 줄의 머리 — `- N<…>. ` 뒤가 [NEW_QUESTION_BODY] */
    private val NEW_QUESTION_LINE = Regex("""- (N[^\s.]*)\. (.*)""")
    /** `(<유형>) <질문>` — 유형과 질문은 비어 있지 않다(공백뿐도 빈 것) */
    private val NEW_QUESTION_BODY = Regex("""\(([^()]*)\) (.*)""")
    private val HINT_LINE = Regex("""(\d+)\. (.*)""")
    private val BULLET_LINE = Regex("""- (.*)""")
    private val EMPTY_BULLET = Regex("""\s*-\s*""")
    /** 바꾼 질문의 답 구분자 — 정확히 이것(대시는 U+2014 · 앞뒤 빈칸 하나씩) */
    private const val ANSWER_SEPARATOR = " — 답: "
    /**
     * 구분자가 아니면서 답을 붙이려 한 꼴 — 대시(U+2014 · U+2013 · `-`)나 여는 괄호 뒤(공백을 사이에 둘 수 있다)의 `답` 과 `:`(공백을 사이에 둘 수 있다).
     * 정확한 구분자 하나를 뗀 나머지에 이것이 있으면 답이 질문 글에 남는다(고침 2 의 6)
     */
    private val ANSWER_SEPARATOR_VARIANT = Regex("""[\u2014\u2013\-(][\s\u00A0\u3000]*답[\s\u00A0\u3000]*:""")

    private const val HINT_COUNT = 3
    private val ANSWER_ELEMENT_RANGE = 2..6
    private val REPHRASED_QUESTION_RANGE = 1..3
    private val CONNECTING_QUESTION_RANGE = 1..2

    fun read(studyMarkdown: String, questionMarkdown: String, summaryMarkdown: String): StudyContentReading {
        val study = normalizeLineEnds(studyMarkdown)
        if (study.isBlank()) return StudyContentReading.Malformed(StudyContentProblem.EMPTY, "빈 파일")
        return try {
            StudyContentReading.Read(readContent(study, questionMarkdown, normalizeLineEnds(summaryMarkdown)))
        } catch (rejection: Rejection) {
            StudyContentReading.Malformed(rejection.problem, rejection.reason)
        }
    }

    /** 처음 만난 어긋남 — [read] 안에서만 던지고 받는다(밖으로 나가지 않는다) */
    private class Rejection(val problem: StudyContentProblem, val reason: String) : RuntimeException(reason, null, false, false)

    private fun reject(problem: StudyContentProblem, reason: String): Nothing = throw Rejection(problem, reason)

    /** `##` 하나 — [lines] 는 첫 `###` 앞의 줄, [items] 는 `###` 마다 */
    private class Part(val name: String) {
        val lines = mutableListOf<String>()
        val items = mutableListOf<Item>()
    }

    private class Item(val title: String) {
        val lines = mutableListOf<String>()
    }

    /** 힌트 한 칸 — 적힌 번호와 글 */
    private class Hint(val number: String, val text: String)

    /** 질문의 재료 블록(힌트 · 정답의 요소 · 바꾼 질문) — 이름 → 줄들 */
    private class Materials(val hints: Map<String, List<Hint>>, val elements: Map<String, List<String>>,
                            val rephrased: Map<String, List<StudyRephrasedQuestion>>)

    /** 글을 나눈 것 — [introLines] 는 H1 과 첫 `##` 사이의 줄, [partNames] 는 나온 `##` 이름의 차례 */
    private class Layout(val introLines: List<String>, val parts: Map<String, Part>, val partNames: List<String>)

    /** 적은 절 하나의 줄을 읽은 것 — [quiz] 는 `- 퀴즈:` 줄의 이름들(줄이 없으면 null) */
    private class WrittenSection(val title: String, val preReadingQuestion: String?, val quiz: List<String>?)

    private fun readContent(study: String, questionMarkdown: String, summary: String): StudyContent {
        // ── 큰 꼴 ──
        checkTitle(study)
        val layout = layoutOf(study)
        val parts = layout.parts
        var lastIndex = -1
        for (name in layout.partNames) {
            val index = PART_NAMES.indexOf(name)
            if (index < 0) reject(StudyContentProblem.UNKNOWN_PART, "모르는 절 `## $name` — ${PART_NAMES.joinToString(" · ")} 만 둔다")
            if (index <= lastIndex) reject(StudyContentProblem.PART_ORDER, "`## $name` 의 차례가 틀림 — ${PART_NAMES.joinToString(" · ")} 차례로 한 번씩")
            lastIndex = index
        }
        PART_NAMES.firstOrNull { name -> name !in parts && name !in OPTIONAL_PARTS }?.let { name ->
            reject(StudyContentProblem.MISSING_PART, "`## $name` 절이 없음")
        }
        if (parts.getValue(SECTIONS).items.isEmpty()) reject(StudyContentProblem.EMPTY_SECTION_PART, "`## $SECTIONS` 에 `###` 절이 하나도 없음")
        parts[NEW_QUESTIONS]?.let { part ->
            if (part.lines.all(::isEmptyLine)) reject(StudyContentProblem.EMPTY_NEW_QUESTION_PART, "`## $NEW_QUESTIONS` 에 목록이 없음 — 새 질문이 없으면 이 절을 쓰지 않는다")
        }

        // ── 줄의 꼴 ── (`##` 가 정해진 차례이므로 글의 차례대로 본다)
        layout.introLines.firstOrNull { line -> line.isNotBlank() }?.let { line -> unexpectedLine("H1 과 첫 `##` 사이(빈 줄만 둔다)", line) }
        val writtenSections = readSectionLines(parts.getValue(SECTIONS))
        val newQuestions = parts[NEW_QUESTIONS]?.let { part -> readNewQuestionLines(part) } ?: emptyMap()
        val materials = Materials(
            hints = readMaterialLines(parts.getValue(HINTS)) { _, line ->
                HINT_LINE.matchEntire(line)?.let { match -> nonBlank(match.groupValues[2])?.let { text -> Hint(match.groupValues[1], text) } }
            },
            elements = readMaterialLines(parts.getValue(ANSWER_ELEMENTS)) { _, line ->
                BULLET_LINE.matchEntire(line)?.let { match -> nonBlank(match.groupValues[1]) }
            },
            rephrased = readMaterialLines(parts.getValue(REPHRASED_QUESTIONS)) { where, line ->
                BULLET_LINE.matchEntire(line)?.let { match -> nonBlank(match.groupValues[1]) }?.let { text -> rephrasedQuestionOf(where, text) }
            },
        )
        val (connectingQuestions, integrationQuiz) = readIntegrationLines(parts.getValue(INTEGRATION))

        // ── 내용 ──
        val existing = when (val split = QuizSplitter.questionsOf(questionMarkdown)) {
            is QuizSplitResult.Unsplittable -> reject(StudyContentProblem.UNSPLITTABLE_QUESTIONS,
                "1-question.md 가 쪼개지지 않음 (${split.reason}${if (split.numbers.isEmpty()) "" else " ${split.numbers}"})")
            is QuizSplitResult.Split -> split.questions.associateBy { question -> "Q${question.number}" }
        }
        val resolvedSections = resolveSections(writtenSections, DocumentSections.of(summary))
        val placesByName = placeQuestions(writtenSections, integrationQuiz, existing, newQuestions)
        existing.keys.firstOrNull { name -> name !in placesByName }?.let { name ->
            reject(StudyContentProblem.UNASSIGNED_QUESTION, "`$name` 이 어느 절에도 통합에도 속하지 않음")
        }
        newQuestions.keys.firstOrNull { name -> name !in placesByName }?.let { name ->
            reject(StudyContentProblem.UNUSED_NEW_QUESTION, "`## 새 질문` 의 `$name` 이 어느 절에도 통합에도 쓰이지 않음")
        }
        listOf(HINTS to materials.hints.keys, ANSWER_ELEMENTS to materials.elements.keys, REPHRASED_QUESTIONS to materials.rephrased.keys)
            .forEach { (part, names) ->
                names.firstOrNull { name -> name !in placesByName }?.let { name ->
                    reject(StudyContentProblem.STRAY_QUESTION_BLOCK, "`## $part` 의 `### $name` 은 어느 절에도 통합에도 속하지 않는 질문의 블록")
                }
            }
        fun questionOf(name: String) = studyQuestionOf(name, existing, newQuestions, materials)
        val sections = writtenSections.zip(resolvedSections) { written, summarySection ->
            StudySection(summarySection.id, summarySection.title, summarySection.parentTitle,
                written.preReadingQuestion!!, written.quiz.orEmpty().map(::questionOf))
        }
        val integrationQuestions = integrationQuiz.orEmpty().map(::questionOf)

        if (connectingQuestions.isEmpty()) reject(StudyContentProblem.MISSING_CONNECTING_QUESTION, "`## 통합` 에 `- 연결 쓰기:` 가 없음")
        if (connectingQuestions.size !in CONNECTING_QUESTION_RANGE) {
            reject(StudyContentProblem.CONNECTING_QUESTION_COUNT, "`## 통합` 의 연결 쓰기가 ${connectingQuestions.size}줄 (한 줄 또는 두 줄)")
        }
        if (integrationQuestions.isEmpty()) reject(StudyContentProblem.MISSING_INTEGRATION_QUIZ, "`## 통합` 에 퀴즈가 없음 (질문 하나 이상)")
        return StudyContent(sections, StudyIntegration(connectingQuestions, integrationQuestions))
    }

    /** 첫 비어 있지 않은 줄 = `# <무엇> — 학습`(그 줄이 ` — 학습` 으로 끝나고 앞의 무엇이 비어 있지 않다 — 고침 2 의 1. 경로가 그 주제인지는 검사기만 본다) */
    private fun checkTitle(study: String) {
        val title = study.lineSequence().first { line -> line.isNotBlank() }.trimEnd()
        if (!title.startsWith("# ") || !title.endsWith(TITLE_END) || title.removePrefix("# ").removeSuffix(TITLE_END).isBlank()) {
            reject(StudyContentProblem.TITLE_FORM, "첫 줄이 `# <폴더 경로> — 학습` 꼴이 아님 (${title.take(60)})")
        }
    }

    private const val TITLE_END = " — 학습"

    /**
     * 글 → H1 과 첫 `##` 사이의 줄 + `##` 마다의 [Part](아는 이름만 — 모르는 이름의 몸은 버린다) + 나온 `##` 이름의 차례.
     * 머리의 판정은 [DocumentSections] 와 같다(울타리 밖의 `## ` · `### ` 로 시작하는 줄 · 제목은 앞뒤 공백을 뺀다). 울타리 줄과 그 안의 줄은 머리가 아닐 뿐
     * 버리지 않고 그 자리의 줄로 둔다 — 꼴을 본다(고침 2 의 9 · 예전에는 건너뛰어 울타리 안의 `## 가짜` 같은 글을 받았다)
     */
    private fun layoutOf(study: String): Layout {
        val introLines = mutableListOf<String>()
        val parts = linkedMapOf<String, Part>()
        val names = mutableListOf<String>()
        var titleSeen = false
        var current: Part? = null
        var fence: String? = null
        for (rawLine in study.split('\n')) {
            val line = rawLine.trimEnd()
            val openFence = fence
            val insideFence = when {
                openFence != null -> {
                    if (DocumentSections.closesFence(line, openFence)) fence = null
                    true
                }
                else -> {
                    fence = DocumentSections.openingFenceOf(line)
                    fence != null
                }
            }
            when {
                !insideFence && line.startsWith("## ") -> {
                    val name = line.removePrefix("## ").trim()
                    names += name
                    current = if (name in PART_NAMES && name !in parts) Part(name).also { parts[name] = it } else null
                }
                names.isEmpty() -> {   // 첫 비어 있지 않은 줄은 H1([checkTitle] 이 봤다) · 그 뒤는 H1 과 첫 `##` 사이
                    if (titleSeen || line.isBlank()) introLines += line else titleSeen = true
                }
                current == null -> Unit
                !insideFence && line.startsWith("### ") && current.name !in PARTS_WITHOUT_ITEMS -> current.items += Item(line.removePrefix("### ").trim())
                current.items.isNotEmpty() -> current.items.last().lines += line
                else -> current.lines += line
            }
        }
        return Layout(introLines, parts, names)
    }

    /** 앞뒤 공백(유니코드 공백 포함)을 뗀 글 — 공백뿐이면 null */
    private fun nonBlank(text: String): String? = text.trim().ifEmpty { null }

    /** 내용이 없는 줄 — 빈 줄과 빈 불릿(빈 불릿은 검사기만 본다) */
    private fun isEmptyLine(line: String) = line.isBlank() || EMPTY_BULLET.matches(line)

    private fun unexpectedLine(where: String, line: String): Nothing =
        reject(StudyContentProblem.UNEXPECTED_LINE, "$where: 꼴이 아닌 줄 `${line.trim().take(60)}`")

    /** `###` 를 두는 `##` 의 첫 `###` 앞에는 글을 두지 않는다 */
    private fun checkNoLinesBeforeItems(part: Part) {
        part.lines.firstOrNull { line -> !isEmptyLine(line) }?.let { line -> unexpectedLine("`## ${part.name}`", line) }
    }

    /** `- 퀴즈:` 줄의 값 → 이름들(`, ` 로 나눈다 — 검사기와 같다). 이름이 `Q<번호>` · `N<수>` 꼴이 아니면 어긋남 */
    private fun quizNamesOf(where: String, value: String): List<String> =
        value.trim().split(", ").onEach { name ->
            if (!QUESTION_NAME.matches(name)) {
                reject(StudyContentProblem.QUESTION_NAME_FORM, "$where: 퀴즈 칸 `$name` 의 이름이 `Q<번호>` · `N<수>` 꼴이 아님")
            }
        }

    private fun readSectionLines(part: Part): List<WrittenSection> {
        checkNoLinesBeforeItems(part)
        return part.items.map { item ->
            val where = "절 `${item.title}`"
            var preReading: String? = null
            var quiz: List<String>? = null
            for (line in item.lines) {
                if (isEmptyLine(line)) continue
                val preReadingMatch = PRE_READING_LINE.matchEntire(line)
                val quizMatch = QUIZ_LINE.matchEntire(line)
                when {
                    preReadingMatch != null && preReading == null ->
                        preReading = nonBlank(preReadingMatch.groupValues[1]) ?: unexpectedLine(where, line)   // 유니코드 공백뿐인 칸
                    quizMatch != null && quiz == null -> quiz = quizNamesOf(where, quizMatch.groupValues[1])
                    else -> unexpectedLine(where, line)   // 둘째 읽기 전 질문 · 둘째 퀴즈 줄 포함
                }
            }
            WrittenSection(item.title, preReading, quiz)
        }
    }

    /** `## 새 질문` — 이름 → 질문의 글(불릿 `- ` 를 뺀 줄). 줄은 `- N<수>. (<유형>) <질문>` — 유형 · 질문이 비어 있으면 꼴이 아닌 줄 */
    private fun readNewQuestionLines(part: Part): Map<String, String> {
        val where = "`## $NEW_QUESTIONS`"
        val definitions = linkedMapOf<String, String>()
        for (line in part.lines) {
            if (isEmptyLine(line)) continue
            val match = NEW_QUESTION_LINE.matchEntire(line) ?: unexpectedLine(where, line)
            val name = match.groupValues[1]
            if (!NEW_QUESTION_NAME.matches(name)) {
                reject(StudyContentProblem.QUESTION_NAME_FORM, "$where: `$name` 의 이름이 `N<수>` 꼴이 아님")
            }
            val body = NEW_QUESTION_BODY.matchEntire(match.groupValues[2]) ?: unexpectedLine(where, line)
            if (body.groupValues[1].isBlank() || body.groupValues[2].isBlank()) unexpectedLine(where, line)
            if (name in definitions) unexpectedLine("$where 에 `$name` 을 두 번 적음", line)
            definitions[name] = line.removePrefix("- ")
        }
        return definitions
    }

    /** 힌트 · 정답의 요소 · 바꾼 질문 — 블록의 이름 → 그 블록의 줄을 [parse] 로 읽은 것(파일의 차례 · null 이면 꼴이 아닌 줄) */
    private fun <T> readMaterialLines(part: Part, parse: (where: String, line: String) -> T?): Map<String, List<T>> {
        checkNoLinesBeforeItems(part)
        val blocks = linkedMapOf<String, List<T>>()
        for (item in part.items) {
            if (!QUESTION_NAME.matches(item.title)) {
                reject(StudyContentProblem.QUESTION_NAME_FORM,
                    "`## ${part.name}` 의 `### ${item.title.take(40)}` 이 질문의 이름(`Q<번호>` · `N<수>`)이 아님")
            }
            val where = "`## ${part.name}` 의 `### ${item.title}`"
            if (item.title in blocks) unexpectedLine("$where 을 두 번 적음", "### ${item.title}")
            blocks[item.title] = item.lines.filterNot(::isEmptyLine).map { line -> parse(where, line) ?: unexpectedLine(where, line) }
        }
        return blocks
    }

    /** `## 통합` — (연결 쓰기들, 퀴즈의 이름들 — 줄이 없으면 null) */
    private fun readIntegrationLines(part: Part): Pair<List<String>, List<String>?> {
        val where = "`## $INTEGRATION`"
        val connecting = mutableListOf<String>()
        var quiz: List<String>? = null
        for (line in part.lines) {
            if (isEmptyLine(line)) continue
            val connectingMatch = CONNECTING_LINE.matchEntire(line)
            val quizMatch = QUIZ_LINE.matchEntire(line)
            when {
                connectingMatch != null -> connecting += nonBlank(connectingMatch.groupValues[1]) ?: unexpectedLine(where, line)   // 유니코드 공백뿐인 칸
                quizMatch != null && quiz == null -> quiz = quizNamesOf(where, quizMatch.groupValues[1])
                else -> unexpectedLine(where, line)   // 둘째 퀴즈 줄 포함
            }
        }
        return connecting to quiz
    }

    /**
     * 적은 절마다 정리 글의 절(고침 2 의 8) — 제목만 적으면: 그 제목의 `##` 가 있으면 그 `##`(하나여야 한다) · 없으면 그 제목의 `###`(하나여야 한다).
     * 그 제목이 없으면 `<부모 ## 제목> > <제목>` 으로 그 부모 아래의 `###` 를 찾는다(하나여야 한다 — 같은 부모 아래 같은 제목 둘은 적을 수 없다).
     * 본문이 빈 절 · 같은 절 두 번 · 읽기 전 질문 없음도 여기서 본다(절마다 이 차례로)
     */
    private fun resolveSections(written: List<WrittenSection>, summarySections: List<DocumentSection>): List<DocumentSection> {
        val headed = summarySections.filter { section -> section.level >= 2 }
        val chosen = mutableListOf<DocumentSection>()
        for (section in written) {
            val where = "절 `${section.title}`"
            val sameTitle = headed.filter { candidate -> candidate.title == section.title }
                .let { matches -> matches.filter { candidate -> candidate.level == 2 }.ifEmpty { matches } }
            val summarySection = when {
                sameTitle.size == 1 -> sameTitle.single()
                sameTitle.size > 1 -> reject(StudyContentProblem.AMBIGUOUS_SECTION_TITLE,
                    "$where: 2-summary.md 에 같은 제목이 둘 이상 — `<부모 ## 제목> > ${section.title}` 으로 부모를 적는다")
                else -> {
                    val parent = section.title.substringBefore(" > ", "")
                    val title = section.title.substringAfter(" > ", "")
                    val underParent = headed.filter { candidate -> title.isNotEmpty() && candidate.parentTitle == parent && candidate.title == title }
                    when (underParent.size) {
                        0 -> reject(StudyContentProblem.UNKNOWN_SECTION_TITLE, "$where: 2-summary.md 의 `##` · `###` 제목에 없음")
                        1 -> underParent.single()
                        else -> reject(StudyContentProblem.AMBIGUOUS_SECTION_TITLE, "$where: 2-summary.md 의 같은 부모 아래에 같은 제목이 둘 이상")
                    }
                }
            }
            if (DocumentSections.bodyOf(summarySection).isBlank()) {
                reject(StudyContentProblem.EMPTY_SECTION, "$where: 2-summary.md 에서 제목만 있고 본문이 없는 절 — 적을 수 없다")
            }
            if (chosen.any { earlier -> earlier.id == summarySection.id }) reject(StudyContentProblem.DUPLICATE_SECTION, "$where: 같은 절을 두 번 적음")
            if (section.preReadingQuestion == null) reject(StudyContentProblem.MISSING_PRE_READING_QUESTION, "$where: 읽기 전 질문이 없음")
            chosen += summarySection
        }
        return chosen
    }

    /** 퀴즈 줄들(적은 절의 차례 → 통합)의 이름마다 그 자리 — 한 줄에 둘 · 없는 질문 · 두 곳을 본다(이름마다 이 차례로) */
    private fun placeQuestions(written: List<WrittenSection>, integrationQuiz: List<String>?, existing: Map<String, QuizQuestion>,
                               newQuestions: Map<String, String>): Map<String, String> {
        val placesByName = mutableMapOf<String, String>()
        val quizLines = written.mapNotNull { section -> section.quiz?.let { names -> "절 `${section.title}`" to names } } +
            listOfNotNull(integrationQuiz?.let { names -> INTEGRATION to names })
        for ((place, names) in quizLines) {
            val inLine = mutableSetOf<String>()
            for (name in names) {
                if (!inLine.add(name)) reject(StudyContentProblem.REPEATED_QUESTION_IN_LINE, "$place: 퀴즈 줄에 `$name` 을 두 번 적음")
                if (name.startsWith("Q") && name !in existing) {
                    reject(StudyContentProblem.UNKNOWN_QUESTION_NUMBER, "$place: `$name` 은 1-question.md 에 없는 번호")
                }
                if (name.startsWith("N") && name !in newQuestions) {
                    reject(StudyContentProblem.UNDEFINED_NEW_QUESTION, "$place: `$name` 의 정의가 `## 새 질문` 에 없음")
                }
                placesByName[name]?.let { earlier -> reject(StudyContentProblem.QUESTION_IN_TWO_PLACES, "`$name` 이 여러 곳에 속함 ($earlier · $place)") }
                placesByName[name] = place
            }
        }
        return placesByName
    }

    /** 속한 질문 하나 — 글과 해시(기존 질문은 퀴즈가 쪼갠 그대로) + 재료(수 · 힌트 번호를 본다) */
    private fun studyQuestionOf(name: String, existing: Map<String, QuizQuestion>, newQuestions: Map<String, String>,
                                materials: Materials): StudyQuestion {
        val hints = materials.hints[name].orEmpty()
        if (hints.size != HINT_COUNT) reject(StudyContentProblem.HINT_COUNT, "`$name` 의 힌트 ${hints.size}칸 (${HINT_COUNT}칸)")
        val hintNumbers = hints.map { hint -> hint.number }
        if (hintNumbers != (1..HINT_COUNT).map(Int::toString)) {
            reject(StudyContentProblem.HINT_NUMBERING, "`$name` 의 힌트 번호가 $hintNumbers (`1.` ~ `3.` 차례로)")
        }
        val elements = materials.elements[name].orEmpty()
        if (elements.size !in ANSWER_ELEMENT_RANGE) {
            reject(StudyContentProblem.ANSWER_ELEMENT_COUNT, "`$name` 의 정답의 요소 ${elements.size}줄 (2줄 ~ 6줄)")
        }
        val rephrased = materials.rephrased[name].orEmpty()
        if (rephrased.size !in REPHRASED_QUESTION_RANGE) {
            reject(StudyContentProblem.REPHRASED_QUESTION_COUNT, "`$name` 의 바꾼 질문 ${rephrased.size}줄 (1줄 ~ 3줄)")
        }
        val hintTexts = hints.map { hint -> hint.text }
        val rephrasedQuestions = rephrased
        val question = existing[name]
            ?: return newQuestions.getValue(name).let { text ->
                StudyQuestion(StudyQuestionReference.New(name), text, QuizSplitter.questionHash(text), hintTexts, elements, rephrasedQuestions)
            }
        return StudyQuestion(StudyQuestionReference.Existing(question.number), question.text, question.hash, hintTexts, elements, rephrasedQuestions)
    }

    /**
     * 바꾼 질문 한 줄(불릿 뒤의 글) — 첫 [ANSWER_SEPARATOR] 뒤가 답(없으면 null). 답이 비었거나, 구분자를 뗀 나머지에 [ANSWER_SEPARATOR_VARIANT] 가 있으면
     * [StudyContentProblem.ANSWER_SEPARATOR_FORM] · 질문의 글이 비면 null(꼴이 아닌 줄)
     */
    private fun rephrasedQuestionOf(where: String, text: String): StudyRephrasedQuestion? {
        val separator = text.indexOf(ANSWER_SEPARATOR)
        val question = if (separator < 0) text else text.substring(0, separator).trim()
        val answer = if (separator < 0) null else text.substring(separator + ANSWER_SEPARATOR.length).trim()
        if (answer != null && answer.isEmpty()) reject(StudyContentProblem.ANSWER_SEPARATOR_FORM, "$where: 답의 구분자 ` — 답: ` 뒤가 비어 있음")
        if (ANSWER_SEPARATOR_VARIANT.containsMatchIn(question) || (answer != null && ANSWER_SEPARATOR_VARIANT.containsMatchIn(answer))) {
            reject(StudyContentProblem.ANSWER_SEPARATOR_FORM, "$where: 답의 구분자는 정확히 ` — 답: <글>` — 꼴이 다른 구분자 `${text.take(60)}`")
        }
        if (question.isEmpty()) return null
        return StudyRephrasedQuestion(question, answer)
    }

    private fun normalizeLineEnds(markdown: String): String = markdown.replace("\r\n", "\n").replace('\r', '\n')
}
