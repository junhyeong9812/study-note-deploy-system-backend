package xyz.junproject.backend.learning.domain

import tools.jackson.databind.json.JsonMapper
import java.io.InputStream

/** 묶음 하나(Part) — [areas] 는 cs 아래 영역 폴더의 이름, 설정의 차례 그대로. [parallel] 이면 묶음 안의 경로를 함께 공부한다(Part 0) */
data class PlanGroup(val id: String, val title: String, val parallel: Boolean, val areas: List<String>)

/** 묶음 폴더의 자리 — [area] 영역 바로 아래의 묶음 폴더 [folder] 안의 주제를 바로 아래의 주제 [after] 의 바로 뒤에 끼운다 */
data class PlanBundle(val area: String, val folder: String, val after: String)

/**
 * 학습 경로의 설정 — 리소스 `learning-paths.json`(커리큘럼 문서 §0.3 의 Part 0 ~ 7 을 옮긴 것).
 * cs 의 영역 폴더 하나가 경로 하나다. 설정에 없는 cs 폴더(옛 컬렉션)는 경로가 아니다.
 * [bundles](선택 칸 `bundles`)는 묶음 폴더를 끼울 자리 — 적히지 않은 묶음은 경로의 맨 뒤에 묶음 이름순으로 붙는다.
 */
data class LearningPlan(val groups: List<PlanGroup>, val bundles: List<PlanBundle> = emptyList()) {
    companion object {
        const val RESOURCE = "learning-paths.json"
        /** 경로는 모두 이 폴더 아래 — 경로의 id 는 `cs/<영역>` */
        const val ROOT = "cs"
        private val AREA_NAME = Regex("[a-z0-9][a-z0-9-]{0,99}")
        /** 묶음 폴더 · 주제 폴더의 이름 — 폴더 하나(`/` · `\` 없음, `.` · `..` 처럼 점으로 시작하지 않음) */
        private val FOLDER_NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,199}")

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
            val bundles = (root["bundles"] as List<Map<String, Any?>>? ?: emptyList()).map { bundle ->
                PlanBundle(area = bundle["area"] as String, folder = bundle["folder"] as String, after = bundle["after"] as String)
            }
            require(bundles.all { it.area in areas }) { "묶음의 영역이 설정에 없다: ${bundles.map { it.area }}" }
            require(bundles.all { FOLDER_NAME.matches(it.folder) && FOLDER_NAME.matches(it.after) }) { "묶음 · 주제 폴더 이름의 꼴이 틀렸다" }
            require(bundles.size == bundles.map { it.area to it.folder }.toSet().size) { "같은 묶음이 두 번 있다" }
            return LearningPlan(groups, bundles)
        }
    }

    fun pathIdOf(area: String) = "$ROOT/$area"

    /** 그 영역의 묶음 폴더 → 끼울 자리(바로 아래의 주제 폴더 이름) */
    fun bundlesAfter(area: String): Map<String, String> = bundles.filter { it.area == area }.associate { it.folder to it.after }
}
