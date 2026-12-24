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
 * [summary] · [next] 가 null 이면 떨어진 제출에 코드를 적어 그 글을 뺀 것이다([dropped] 에 든다)
 */
data class PracticeReview(val summary: String?, val good: List<ReviewPraise>, val issues: List<ReviewIssue>, val next: String?, val dropped: Int)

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
 * Claude 의 답을 읽는다 — 꼴이 틀리면 고쳐 쓰지 않고 버리고, 꼴이 맞으면 제출에서 확인되지 않는 의견을 뺀다.
 * 위치와 인용은 프롬프트에 보인 줄([ReviewMaterials.gradedFiles])과 견준다. 떨어진 제출에서는 코드 덩어리와 모범 답안의 줄이 든 글도 뺀다.
 * 한계: 말로 풀어 쓴 정답과, 맞는 줄을 가리키는 틀린 까닭은 가려내지 못한다.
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
        val PRAISE_FIELDS = LOCATION_FIELDS + "text"
        val ISSUE_FIELDS = LOCATION_FIELDS + setOf("look", "why", "direction")

        /** 답을 바깥에서 한 겹 싼 코드 울타리 — 앞뒤에 다른 글이 있으면 맞지 않는다 */
        val OUTER_CODE_FENCE = Regex("```(?:json)?\\s(.*)```", RegexOption.DOT_MATCHES_ALL)
        const val CODE_FENCE = "```"
        val LINE_BREAK = Regex("\\R")
        /** 지울 글자 — 줄바꿈과 탭은 빈칸으로 바꾸므로 남긴다 */
        val REMOVED = Regex("[\\p{Cc}\\p{Cf}\\p{Cs}&&[^\\t\\n\\u000B\\f\\r\\u0085]]")

        val strictJson: JsonMapper = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build()
    }

    /** 정한 꼴이 아님 — 이 클래스 안에서만 던지고 [read] 가 결과로 옮긴다 */
    private class Malformed : RuntimeException(null, null, false, false)

    /** 꼴은 맞지만 아직 제출과 견주지 않은 위치 */
    private class ClaimedLocation(val file: String, val line: Int, val quote: String)

    fun read(answer: String, truncated: Boolean): ReviewReading {
        if (truncated) return ReviewReading.Unusable(ReviewReading.Reason.TRUNCATED)
        val review = try {
            reviewOf(objectOf(answer))
        } catch (_: Malformed) {
            return ReviewReading.Unusable(ReviewReading.Reason.MALFORMED)
        }
        if (review.good.isEmpty() && review.issues.isEmpty() && review.dropped > 0) return ReviewReading.Unusable(ReviewReading.Reason.ALL_DROPPED)
        return ReviewReading.Accepted(review)
    }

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
        requireFields(root, ANSWER_FIELDS)
        val summary = textOf(root, "summary")
        val next = textOf(root, "next")
        val good = itemsOf(root, "good").map { item ->
            requireFields(item, PRAISE_FIELDS)
            textOf(item, "text") to claimedLocationOf(item)
        }
        val issues = itemsOf(root, "issues").map { item ->
            requireFields(item, ISSUE_FIELDS)
            Triple(textOf(item, "look"), textOf(item, "why"), textOf(item, "direction")) to claimedLocationOf(item)
        }
        // 여기까지 꼴 — 하나라도 틀리면 답 전체를 버렸다. 아래부터는 하나씩 뺀다
        val shownSummary = summary.takeUnless(::givesAnswerAway)
        val shownNext = next.takeUnless(::givesAnswerAway)
        val shownGood = good.mapNotNull { (text, claimed) ->
            if (givesAnswerAway(text)) return@mapNotNull null
            ReviewPraise(oneLine(text), claimed?.let { confirmed(it) ?: return@mapNotNull null })
        }
        val shownIssues = issues.mapNotNull { (steps, claimed) ->
            if (steps.toList().any(::givesAnswerAway)) return@mapNotNull null
            ReviewIssue(oneLine(steps.first), oneLine(steps.second), oneLine(steps.third), claimed?.let { confirmed(it) ?: return@mapNotNull null })
        }
        val dropped = good.size - shownGood.size + issues.size - shownIssues.size + listOf(shownSummary, shownNext).count { it == null }
        return PracticeReview(shownSummary?.let(::oneLine), shownGood, shownIssues, shownNext?.let(::oneLine), dropped)
    }

    // ── 꼴 ───────────────────────────────────────────────

    private fun requireFields(node: JsonNode, fields: Set<String>) {
        if (!node.isObject || node.propertyNames().toSet() != fields) throw Malformed()
    }

    private fun itemsOf(root: JsonNode, field: String): List<JsonNode> {
        val node = root.get(field)
        if (!node.isArray || node.size() > MAX_ITEMS) throw Malformed()
        return node.values().toList()
    }

    /** 보이지 않는 글자를 지운 글 — 줄바꿈은 아직 남긴다([givesAnswerAway] 가 본다) */
    private fun textOf(node: JsonNode, field: String): String {
        val value = node.get(field).takeIf { it.isString } ?: throw Malformed()
        val text = REMOVED.replace(value.stringValue(), "").trim()
        if (text.isEmpty() || ReviewText.codePointsOf(text) > TEXT_CODE_POINTS) throw Malformed()
        return text
    }

    private fun claimedLocationOf(item: JsonNode): ClaimedLocation? {
        val (file, line, quote) = listOf("file", "line", "quote").map(item::get)
        if (file.isNull && line.isNull && quote.isNull) return null
        if (!file.isString || !line.isIntegralNumber || !quote.isString) throw Malformed()
        val quoted = quote.stringValue().trim()
        if (quoted.isEmpty() || ReviewText.codePointsOf(quoted) > QUOTE_CODE_POINTS) throw Malformed()
        // 정수의 범위를 넘는 줄은 어느 파일에도 없는 줄이다
        return ClaimedLocation(file.stringValue(), if (line.canConvertToInt()) line.intValue() else 0, quoted)
    }

    // ── 확인 ─────────────────────────────────────────────

    /** 제출에 실제로 있는 위치 — 줄 번호는 인용이 있는 줄로 맞춘다. 확인되지 않으면 null */
    private fun confirmed(claimed: ClaimedLocation): ReviewLocation? {
        val lines = materials.gradedFiles[claimed.file] ?: return null
        if (claimed.line !in 1..lines.size) return null
        val quote = ReviewText.visible(claimed.quote)
        val compactQuote = ReviewText.compact(quote)
        val found = lines.indices.filter { compactQuote in ReviewText.compact(lines[it]) }.map { it + 1 }
        val line = found.filter { abs(it - claimed.line) <= LINE_TOLERANCE }.minByOrNull { abs(it - claimed.line) }
            ?: found.singleOrNull() ?: return null
        return ReviewLocation(claimed.file, line, oneLine(quote))
    }

    /** 떨어진 제출에 고친 코드를 주는 글인가 — 코드 울타리 · 여러 줄 · 모범 답안의 줄 */
    private fun givesAnswerAway(text: String): Boolean {
        if (materials.passed) return false
        if (CODE_FENCE in text || LINE_BREAK.containsMatchIn(text)) return true
        val compactText = ReviewText.compact(text)
        return solutionLines.any { it in compactText }
    }

    /** 모범 답안에만 있는 긴 줄 — 제출 · 시작 코드 · 문제 글 · 테스트에 이미 있는 줄은 드러나는 것이 없다 */
    private val solutionLines: List<String> by lazy {
        val problem = materials.problem
        val known = (materials.submission.files.map { it.content } + (problem.starter + problem.tests).map { it.text } + problem.problemMarkdown).map(ReviewText::compact)
        problem.solution.flatMap { file -> file.text.lines() }.map(ReviewText::compact).distinct()
            .filter { line -> ReviewText.codePointsOf(line) > SOLUTION_LINE_CODE_POINTS && known.none { line in it } }
    }

    private fun oneLine(text: String): String = text.replace(LINE_BREAK, " ").replace('\t', ' ')
}
