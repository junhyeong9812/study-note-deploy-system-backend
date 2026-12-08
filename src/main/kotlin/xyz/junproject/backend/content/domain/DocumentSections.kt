package xyz.junproject.backend.content.domain

import java.security.MessageDigest

/**
 * 글의 절 하나 — [markdown] 은 머리 줄을 포함한 원문 그대로(절들의 [markdown] 을 차례로 이으면 글 전체).
 * [level]: 첫 `## ` 앞의 절(`intro`)은 1 · `## ` 는 2 · `### ` 는 3. [parentTitle]: `### ` 의 바로 위 `## ` 의 제목(없으면 null).
 */
data class DocumentSection(val id: String, val title: String, val parentTitle: String?, val level: Int, val markdown: String)

/**
 * 글 → 절의 목록(절 단위 학습 프로세스 조각 1 — 채팅과 `GET /api/doc/sections` 가 함께 쓴다).
 * 코드 울타리(``` · ~~~) 밖의 `## ` · `### ` 줄이 절의 머리다. `####` 이하는 나누지 않는다.
 * 첫 머리 앞에 글자가 있으면 그것이 절 `intro`(제목은 빈 글자 — 글 제목을 실으면 같은 이름의 `##` 와 제목으로 가를 수 없다) · 빈 글은 빈 목록.
 * 절의 식별자 = `sha256(부모 제목 + "\n" + 제목)` 의 앞 8자(16진 — `## ` 와 부모가 없는 `### ` 는 부모를 빈 글자로) ·
 * 같은 글 안에서 겹치면 뒤의 것부터 `-2` · `-3`. 제목이 바뀌면 식별자가 바뀐다(받아들인 한계).
 */
object DocumentSections {
    const val INTRO_ID = "intro"

    /** 울타리를 여는 줄 — 들여쓰기 0 ~ 3칸 뒤의 ``` 또는 ~~~ 셋 이상(뒤의 글은 info) */
    private val FENCE_OPENING = Regex("^ {0,3}(`{3,}|~{3,})(.*)$")

    private data class Head(val level: Int, val title: String, val start: Int)

    fun of(markdown: String): List<DocumentSection> {
        val heads = mutableListOf<Head>()
        var fence: String? = null
        var lineStart = 0
        while (lineStart < markdown.length) {
            val newline = markdown.indexOf('\n', lineStart)
            val lineEnd = if (newline < 0) markdown.length else newline + 1
            val line = markdown.substring(lineStart, lineEnd).trimEnd('\n', '\r')
            val openFence = fence
            if (openFence != null) {
                if (closesFence(line, openFence)) fence = null
            } else {
                val opening = openingFenceOf(line)
                if (opening != null) fence = opening else headOf(line, lineStart)?.let { heads += it }
            }
            lineStart = lineEnd
        }

        val sections = mutableListOf<DocumentSection>()
        val firstHeadStart = heads.firstOrNull()?.start ?: markdown.length
        if (firstHeadStart > 0) {
            sections += DocumentSection(INTRO_ID, "", null, 1, markdown.substring(0, firstHeadStart))
        }
        var currentParent: String? = null
        val seenIds = mutableMapOf<String, Int>()
        heads.forEachIndexed { index, head ->
            if (head.level == 2) currentParent = head.title
            val parentTitle = if (head.level == 3) currentParent else null
            val baseId = sha256Prefix(parentTitle.orEmpty() + "\n" + head.title)
            val seen = (seenIds[baseId] ?: 0) + 1
            seenIds[baseId] = seen
            val end = heads.getOrNull(index + 1)?.start ?: markdown.length
            sections += DocumentSection(if (seen == 1) baseId else "$baseId-$seen", head.title, parentTitle, head.level,
                markdown.substring(head.start, end))
        }
        return sections
    }

    /** 절의 본문 — 머리 줄을 뺀 글(`intro` 는 머리 줄이 없어 글 전체) */
    fun bodyOf(section: DocumentSection): String =
        if (section.level == 1) section.markdown else section.markdown.substringAfter('\n', "")

    private fun headOf(line: String, start: Int): Head? = when {
        line.startsWith("### ") -> Head(3, line.removePrefix("### ").trim(), start)
        line.startsWith("## ") -> Head(2, line.removePrefix("## ").trim(), start)
        else -> null
    }

    /**
     * 울타리를 여는 줄의 표지 — 백틱 울타리는 info 에 백틱이 없을 때만(CommonMark — "```code``` 은 인라인" 같은 줄은 울타리가 아니다).
     * 학습 콘텐츠의 읽기([xyz.junproject.backend.study.domain.StudyContentReader])도 이 판정을 쓴다
     */
    internal fun openingFenceOf(line: String): String? {
        val match = FENCE_OPENING.find(line) ?: return null
        val (marker, info) = match.destructured
        return if (marker[0] == '`' && info.contains('`')) null else marker
    }

    /** 여는 줄과 같은 글자로 같거나 더 긴 줄(들여쓰기 0 ~ 3칸 · 뒤의 빈칸만 허용)이 울타리를 닫는다 */
    internal fun closesFence(line: String, opening: String): Boolean {
        val content = line.trimStart(' ')
        if (line.length - content.length > 3) return false
        val marker = content.trimEnd()
        return marker.length >= opening.length && marker.all { it == opening[0] }
    }

    private fun sha256Prefix(text: String): String =
        java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))).take(8)
}
