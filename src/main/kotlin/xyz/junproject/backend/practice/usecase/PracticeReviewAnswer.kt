package xyz.junproject.backend.practice.usecase

import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import kotlin.math.abs

/** 의견이 가리키는 곳 — [quote] 가 [file] 의 [line] 째 줄에 실제로 있다(공백은 보지 않는다) */
data class ReviewLocation(val file: String, val line: Int, val quote: String)

/** 잘한 점 — [location] 이 null 이면 가리킬 줄이 없다 */
data class ReviewPraise(val text: String, val location: ReviewLocation?)

/** 짚은 것 하나의 세 단계 — 볼 곳 → 까닭 → 고칠 방향 */
data class ReviewIssue(val look: String, val why: String, val direction: String, val location: ReviewLocation?)

/**
 * 확인을 마친 의견 — 글은 모두 제어 문자가 없는 한 줄이다. [dropped] 는 확인되지 않아 뺀 수.
 * [summary] · [next] 가 null 이면 비어 왔거나, 너무 길거나 떨어진 제출에 코드를 적어 뺀 것이다(뒤의 둘은 [dropped] 에 든다)
 */
data class PracticeReview(val summary: String?, val good: List<ReviewPraise>, val issues: List<ReviewIssue>, val next: String?, val dropped: Int) {
    /** 저장과 응답이 함께 쓰는 칸 — 위치가 없으면 `file` · `line` · `quote` 가 모두 null 이다 */
    fun fields(): Map<String, Any?> = linkedMapOf(
        "summary" to summary,
        "good" to good.map { linkedMapOf("text" to it.text) + locationFields(it.location) },
        "issues" to issues.map { linkedMapOf("look" to it.look, "why" to it.why, "direction" to it.direction) + locationFields(it.location) },
        "next" to next,
        "dropped" to dropped,
    )

    private fun locationFields(location: ReviewLocation?): Map<String, Any?> =
        linkedMapOf("file" to location?.file, "line" to location?.line, "quote" to location?.quote)
}

sealed interface ReviewReading {
    data class Accepted(val review: PracticeReview) : ReviewReading
    /** 쓸 수 없는 답 — 저장하지 않는다 */
    data class Unusable(val reason: Reason) : ReviewReading

    enum class Reason {
        /** 실행 자리가 뒤를 잘랐다 */
        TRUNCATED,
        /** 정한 꼴이 아니다 */
        MALFORMED,
        /** 의견이 모두 빠졌다 */
        ALL_DROPPED,
    }
}

/**
 * Claude 의 답을 읽는다 — 바깥의 꼴이 틀리면 고쳐 쓰지 않고 답 전체를 버리고, 항목 하나의 꼴이 틀리거나 제출에서 확인되지 않으면 그 항목만 뺀다.
 * 위치와 인용은 프롬프트에 보인 줄([ReviewMaterials.gradedFiles])과 견준다. 떨어진 제출에서는 코드 덩어리와 모범 답안의 줄이 든 글도 뺀다.
 * 결함을 찾는 문제([ReviewMaterials.stillHunting])에서는 위치를 모두 지우고, 파일의 이름이나 줄 번호가 든 글도 빼고, 막힌 곳은 처음 받은 하나만 남긴다.
 * 한계: 말로 풀어 쓴 정답(함수의 이름 · "25행" · "25 줄" 처럼 다르게 적은 자리 포함)과, 맞는 줄을 가리키는 틀린 까닭은 가려내지 못한다.
 */
internal class PracticeReviewAnswer(private val materials: ReviewMaterials) {
    private companion object {
        const val MAX_ITEMS = 3
        const val TEXT_CODE_POINTS = 300
        const val QUOTE_CODE_POINTS = 120
        /** 인용이 적힌 줄에서 이만큼 떨어진 줄까지는 줄 번호를 잘못 센 것으로 본다 */
        const val LINE_TOLERANCE = 2
        /** 공백을 뺀 길이가 이보다 긴 모범 답안의 줄만 거른다 — 짧은 줄은 누구나 같게 쓴다 */
        const val SOLUTION_LINE_CODE_POINTS = 20

        val ANSWER_FIELDS = setOf("summary", "good", "issues", "next")
        val LOCATION_FIELDS = setOf("file", "line", "quote")
        val PRAISE_FIELDS = setOf("text")
        val ISSUE_FIELDS = setOf("look", "why", "direction")

        /** 답을 바깥에서 한 겹 싼 코드 울타리 — 앞뒤에 다른 글이 있으면 맞지 않는다 */
        val OUTER_CODE_FENCE = Regex("```(?:json)?\\s(.*)```", RegexOption.DOT_MATCHES_ALL)
        val CODE_FENCES = listOf("```", "~~~")
        /** 줄 번호 — `12줄` · `12째 줄` · `12번째 줄` · `line 12`. 숫자와 띄어 쓴 `줄` 은 보지 않는다(`요구사항 6 줄 나누기`) */
        val LINE_NUMBER = Regex("\\d\\s*번?째\\s*줄|\\d줄|\\blines?\\s*\\d", RegexOption.IGNORE_CASE)
        val LINE_BREAK = Regex("\\R")
        /** 지울 글자 — 줄바꿈과 탭은 빈칸으로 바꾸므로 남긴다 */
        val REMOVED = Regex("[\\p{Cc}\\p{Cf}\\p{Cs}&&[^\\t\\n\\u000B\\f\\r\\u0085]]")

        /** 줄 끝의 주석이 시작하는 곳 — 글자열 안의 같은 글자도 맞지만, 그때는 견줄 꼴이 하나 느는 것뿐이다 */
        val PYTHON_COMMENT = Regex("\\s#")
        val SLASH_COMMENT = Regex("\\s(//|/\\*)")
        /** 말로 옮기며 떼기 쉬운 줄 끝의 부호 */
        val LINE_END_MARKS = charArrayOf(';', '{', ':', ',')
        /** 말로 옮기며 떼기 쉬운 줄 앞의 `}` 와 제어 · 선언 낱말 — 실제 문제의 모범 답안에서 긴 줄의 앞에 나오는 것 */
        val LINE_START_WORDS = Regex("^\\s*\\}?\\s*(?:(?:if|for|while|return|raise|throw|except|with|del|import|from|use|export|public|private|internal|pub|static|final|readonly|override|operator|class|struct|type|def|fun|func|function|fn|val|var|let|const|mut|new)(?=[\\s(])\\s*)*")
        /** 앞의 낱말을 떼면 이름(과 빈 괄호)만 남는 줄 — 이름은 적어도 된다 */
        val NAME_ONLY = Regex("\\s*[\\w.:]+(?:\\(\\))?[;{:,\\s]*")
        val QUOTATION_MARKS = Regex("[\"'`]")

        val strictJson: JsonMapper = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build()
    }

    /** 바깥의 꼴이 정한 것이 아님 — 이 클래스 안에서만 던지고 [read] 가 결과로 옮긴다 */
    private class Malformed : RuntimeException(null, null, false, false)

    fun read(answer: String, truncated: Boolean): ReviewReading {
        if (truncated) return ReviewReading.Unusable(ReviewReading.Reason.TRUNCATED)
        val review = try {
            reviewOf(objectOf(answer))
        } catch (_: Malformed) {
            return ReviewReading.Unusable(ReviewReading.Reason.MALFORMED)
        }
        if (review.good.isEmpty() && review.issues.isEmpty()) {
            if (review.dropped > 0) return ReviewReading.Unusable(ReviewReading.Reason.ALL_DROPPED)
            // 글이 하나도 없는 답은 보일 것이 없다
            if (review.summary == null && review.next == null) return ReviewReading.Unusable(ReviewReading.Reason.MALFORMED)
        }
        return ReviewReading.Accepted(review)
    }

    // ── 바깥의 꼴 ─────────────────────────────────────────

    private fun objectOf(answer: String): JsonNode {
        val whole = answer.trim()
        val json = OUTER_CODE_FENCE.matchEntire(whole)?.groupValues?.get(1) ?: whole
        return try {
            strictJson.readTree(json)
        } catch (_: JacksonException) {
            throw Malformed()
        }
    }

    private fun reviewOf(root: JsonNode): PracticeReview {
        if (!root.isObject || root.propertyNames().toSet() != ANSWER_FIELDS) throw Malformed()
        val summary = outerTextOf(root, "summary")
        val next = outerTextOf(root, "next")
        val goodItems = itemsOf(root, "good")
        val issueItems = itemsOf(root, "issues").let { if (materials.stillHunting) upToFirstAccepted(it) else it }
        val shownSummary = summary?.let(::shownText)
        val shownNext = next?.let(::shownText)
        val good = goodItems.take(MAX_ITEMS).mapNotNull(::praiseOf)
        val issues = issueItems.take(MAX_ITEMS).mapNotNull(::issueOf)
        val droppedTexts = listOf(summary to shownSummary, next to shownNext).count { (written, shown) -> written != null && shown == null }
        return PracticeReview(shownSummary, good, issues, shownNext, goodItems.size - good.size + issueItems.size - issues.size + droppedTexts)
    }

    /** 처음 받을 수 있는 막힌 곳까지 — 그 뒤의 것은 뺀 수에도 세지 않는다(뺀 수가 몇 군데인지를 말해 준다). 받을 것이 없으면 모두 */
    private fun upToFirstAccepted(items: List<JsonNode>): List<JsonNode> =
        items.take(MAX_ITEMS).indexOfFirst { issueOf(it) != null }.let { if (it < 0) items else items.take(it + 1) }

    private fun itemsOf(root: JsonNode, field: String): List<JsonNode> =
        root.get(field).takeIf { it.isArray }?.values()?.toList() ?: throw Malformed()

    /** 요약과 다음 할 일의 글 — `null` 이거나 비었으면 null */
    private fun outerTextOf(root: JsonNode, field: String): String? {
        val node = root.get(field)
        if (node.isNull) return null
        if (!node.isString) throw Malformed()
        return withoutHidden(node.stringValue()).ifEmpty { null }
    }

    // ── 항목 하나 — 꼴이 틀리거나 확인되지 않으면 null ────

    private fun praiseOf(item: JsonNode): ReviewPraise? {
        if (!hasFields(item, PRAISE_FIELDS)) return null
        val text = itemTextOf(item, "text") ?: return null
        return if (hasNoLocation(item)) ReviewPraise(text, null) else ReviewPraise(text, locationOf(item) ?: return null)
    }

    private fun issueOf(item: JsonNode): ReviewIssue? {
        if (!hasFields(item, ISSUE_FIELDS)) return null
        val look = itemTextOf(item, "look") ?: return null
        val why = itemTextOf(item, "why") ?: return null
        val direction = itemTextOf(item, "direction") ?: return null
        return if (hasNoLocation(item)) ReviewIssue(look, why, direction, null) else ReviewIssue(look, why, direction, locationOf(item) ?: return null)
    }

    /** [texts] 가 모두 있고, 위치의 세 칸이 모두 있거나 모두 없다. 그 밖의 칸은 읽지 않는다 — 버리되 뺀 수에 세지 않는다 */
    private fun hasFields(item: JsonNode, texts: Set<String>): Boolean {
        val fields = if (item.isObject) item.propertyNames().toSet() else return false
        return fields.containsAll(texts) && (fields intersect LOCATION_FIELDS).size in setOf(0, LOCATION_FIELDS.size)
    }

    private fun itemTextOf(item: JsonNode, field: String): String? =
        item.get(field).takeIf { it.isString }?.let { withoutHidden(it.stringValue()) }?.takeIf { it.isNotEmpty() }?.let(::shownText)

    /** 결함을 찾는 문제에서는 적힌 위치를 보지 않고 버린다 */
    private fun hasNoLocation(item: JsonNode): Boolean = materials.stillHunting || LOCATION_FIELDS.all { field -> item.get(field)?.isNull ?: true }

    /** 보이지 않는 글자를 지운 글 — 줄바꿈은 아직 남긴다([givesAnswerAway] 가 본다) */
    private fun withoutHidden(text: String): String = REMOVED.replace(text, "").trim()

    /** 화면에 낼 한 줄 — 너무 길거나 답을 주는 글이면 null */
    private fun shownText(text: String): String? =
        if (ReviewText.codePointsOf(text) > TEXT_CODE_POINTS || givesAnswerAway(text)) null else oneLine(text)

    /** 제출에 실제로 있는 위치 — 줄 번호는 인용이 있는 줄로 맞춘다 */
    private fun locationOf(item: JsonNode): ReviewLocation? {
        val (file, line, quote) = listOf("file", "line", "quote").map(item::get)
        if (!file.isString || !line.isIntegralNumber || !line.canConvertToInt() || !quote.isString) return null
        val quoted = quote.stringValue().trim()
        if (quoted.isEmpty() || ReviewText.codePointsOf(quoted) > QUOTE_CODE_POINTS) return null
        val lines = materials.gradedFiles[file.stringValue()] ?: return null
        if (line.intValue() !in 1..lines.size) return null
        val visibleQuote = ReviewText.visible(quoted)
        return ReviewLocation(file.stringValue(), quotedLine(lines, ReviewText.compact(visibleQuote), line.intValue()) ?: return null, oneLine(visibleQuote))
    }

    /**
     * 인용이 있는 줄 — 위에서부터 처음 맞는 단계로 정하고, 어디에도 없으면 null.
     *
     * | 단계 | 찾는 곳 | 견주는 것 | 후보가 여럿이면 |
     * |---|---|---|---|
     * | 1 | 적은 줄의 두 줄 안 | 줄 전체 | 가까운 쪽 |
     * | 2 | 적은 줄의 두 줄 안 | 줄의 일부 | 가까운 쪽 |
     * | 3 | 파일 전체 | 줄 전체 | 다음 단계로 |
     * | 4 | 파일 전체 | 줄의 일부 | 없음 |
     */
    private fun quotedLine(lines: List<String>, compactQuote: String, writtenLine: Int): Int? {
        val compactLines = lines.map(ReviewText::compact)
        val whole = compactLines.indices.filter { compactLines[it] == compactQuote }.map { it + 1 }
        val part = compactLines.indices.filter { compactQuote in compactLines[it] }.map { it + 1 }
        fun nearest(found: List<Int>) = found.minByOrNull { abs(it - writtenLine) }?.takeIf { abs(it - writtenLine) <= LINE_TOLERANCE }
        return nearest(whole) ?: nearest(part) ?: whole.singleOrNull() ?: part.singleOrNull()
    }

    // ── 답을 주는 글 ──────────────────────────────────────

    /** 떨어진 제출에 고친 코드를 주는 글인가 — 코드 울타리 · 여러 줄 · 모범 답안의 줄, 결함을 찾는 문제에서는 결함의 자리도 */
    private fun givesAnswerAway(text: String): Boolean {
        if (materials.passed) return false
        if (CODE_FENCES.any { it in text } || LINE_BREAK.containsMatchIn(text)) return true
        if (materials.stillHunting && saysWhere(text)) return true
        val compactText = comparable(text)
        return solutionLines.any { it in compactText }
    }

    /** 제출한 파일의 이름이나 줄 번호가 있는가 — 경로에도 마지막 이름이 들어 있다 */
    private fun saysWhere(text: String): Boolean =
        LINE_NUMBER.containsMatchIn(text) || materials.submission.files.any { text.contains(it.path.substringAfterLast('/'), ignoreCase = true) }

    /** 모범 답안에만 있는 긴 줄 — 제출 · 시작 코드 · 문제 글 · 테스트에 이미 있는 줄은 드러나는 것이 없다 */
    private val solutionLines: List<String> by lazy {
        val problem = materials.problem
        val known = (materials.submission.files.map { it.content } + (problem.starter + problem.tests).map { it.text } + problem.problemMarkdown).map(::comparable)
        problem.solution.flatMap { file -> file.text.lines() }.flatMap(::formsOf).distinct()
            .filter { line -> known.none { line in it } }
    }

    /**
     * 모범 답안의 한 줄이 글에 옮겨지는 꼴 — 그대로와 줄 끝의 주석을 뗀 것, 저마다 앞의 `}` 와 제어 · 선언 낱말을 뗀 것, 저마다 끝의 부호까지 뗀 것.
     * 짧은지는 낱말과 부호를 떼기 전에 잰다(`:` 하나로 21자인 줄이 부호를 떼면 풀리지 않게). 주석을 떼어 짧아진 코드는 짧은 줄이다.
     * 한계: 이름을 바꾸거나 식을 고쳐 쓴 꼴은 막지 않는다
     */
    private fun formsOf(line: String): List<String> {
        val comment = if (materials.problem.meta.language == "python") PYTHON_COMMENT else SLASH_COMMENT
        val withoutComment = comment.findAll(line).map { line.substring(0, it.range.first) }
        return (sequenceOf(line) + withoutComment).filter { ReviewText.codePointsOf(ReviewText.compact(it)) > SOLUTION_LINE_CODE_POINTS }
            .flatMap { sequenceOf(it, LINE_START_WORDS.replaceFirst(it, "").takeUnless(NAME_ONLY::matches)) }.filterNotNull().map(::comparable)
            .flatMap { sequenceOf(it, it.trimEnd(*LINE_END_MARKS)) }.filter { it.isNotEmpty() }.toList()
    }

    /** 모범 답안과 견주는 꼴 — 공백을 지우고 따옴표의 종류를 하나로 */
    private fun comparable(text: String): String = QUOTATION_MARKS.replace(ReviewText.compact(text), "'")

    private fun oneLine(text: String): String = text.replace(LINE_BREAK, " ").replace('\t', ' ')
}
