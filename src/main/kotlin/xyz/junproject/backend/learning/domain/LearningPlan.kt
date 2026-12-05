package xyz.junproject.backend.learning.domain

import tools.jackson.databind.json.JsonMapper
import java.io.InputStream

/** 묶음 하나(Part) — [areas] 는 cs 아래 영역 폴더의 이름, 설정의 차례 그대로. [parallel] 이면 묶음 안의 경로를 함께 공부한다(Part 0) */
data class PlanGroup(val id: String, val title: String, val parallel: Boolean, val areas: List<String>)

/**
 * 학습 경로의 설정 — 리소스 `learning-paths.json`(커리큘럼 문서 §0.3 의 Part 0 ~ 7 을 옮긴 것).
 * cs 의 영역 폴더 하나가 경로 하나다. 설정에 없는 cs 폴더(옛 컬렉션)는 경로가 아니다.
 */
data class LearningPlan(val groups: List<PlanGroup>) {
    companion object {
        const val RESOURCE = "learning-paths.json"
        /** 경로는 모두 이 폴더 아래 — 경로의 id 는 `cs/<영역>` */
        const val ROOT = "cs"
        private val AREA_NAME = Regex("[a-z0-9][a-z0-9-]{0,99}")

        /** 설정을 읽는다 — 꼴이 틀리거나 같은 영역 · 같은 묶음 id 가 둘이면 뜰 때 실패한다(함께 배포되는 파일이라 고쳐서 다시 낸다) */
        @Suppress("UNCHECKED_CAST")
        fun read(input: InputStream): LearningPlan {
            val root = JsonMapper.builder().build().readValue(input, Map::class.java) as Map<String, Any?>
            val groups = (root["groups"] as List<Map<String, Any?>>).map { group ->
                PlanGroup(
                    id = group["id"] as String,
                    title = group["title"] as String,
                    parallel = group["parallel"] as Boolean,
                    areas = group["areas"] as List<String>,
                )
            }
            val areas = groups.flatMap { it.areas }
            require(areas.all(AREA_NAME::matches)) { "영역 이름의 꼴이 틀렸다: $areas" }
            require(areas.size == areas.toSet().size) { "같은 영역이 두 번 있다: $areas" }
            require(groups.size == groups.map { it.id }.toSet().size) { "같은 묶음 id 가 두 번 있다" }
            return LearningPlan(groups)
        }
    }

    fun pathIdOf(area: String) = "$ROOT/$area"
}
