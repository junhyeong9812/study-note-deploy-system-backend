package xyz.junproject.backend.learning.domain

import tools.jackson.databind.json.JsonMapper
import java.io.InputStream

/**
 * 묶음 하나(Part · 변천사 · Playground) — [areas] 는 뿌리 폴더 [root] 아래 영역 폴더의 이름, 설정의 차례 그대로.
 * [parallel] 이면 묶음 안의 경로를 함께 공부한다(Part 0 · 변천사 · Playground). [section] 은 갈래(front 가 갈래의 제목을 나눈다)
 */
data class PlanGroup(
    val id: String,
    val title: String,
    val parallel: Boolean,
    val areas: List<String>,
    val root: String = LearningPlan.CS,
    val section: String = LearningPlan.CS,
) {
    /** 경로의 id — `<뿌리>/<영역>`(예 `cs/os` · `history/java`) */
    fun pathIdOf(area: String) = "$root/$area"
}

/** 묶음 폴더의 자리 — cs 의 [area] 영역 바로 아래의 묶음 폴더 [folder] 안의 주제를 바로 아래의 주제 [after] 의 바로 뒤에 끼운다 */
data class PlanBundle(val area: String, val folder: String, val after: String) {
    val pathId: String get() = "${LearningPlan.CS}/$area"
}

/**
 * 학습 경로의 설정 — 리소스 `learning-paths.json`(커리큘럼 문서 §0.3 의 Part 0 ~ 7 + 변천사 · Playground).
 * 뿌리 폴더 아래 영역 폴더 하나가 경로 하나다. 설정에 없는 폴더(옛 컬렉션)는 경로가 아니다.
 * [bundles](선택 칸 `bundles`)는 묶음 폴더를 끼울 자리. [orders](선택 칸 `orders`)는 경로 id → 바로 아래 주제의 차례,
 * [bundleOrders](선택 칸 `bundle_orders`)는 경로 id → 자리가 적히지 않은 묶음 폴더의 차례 — 적히지 않은 것은 그 뒤에 이름순.
 */
data class LearningPlan(
    val groups: List<PlanGroup>,
    val bundles: List<PlanBundle> = emptyList(),
    val orders: Map<String, List<String>> = emptyMap(),
    val bundleOrders: Map<String, List<String>> = emptyMap(),
) {
    companion object {
        const val RESOURCE = "learning-paths.json"
        /** 뿌리 · 갈래를 적지 않은 묶음의 값 */
        const val CS = "cs"
        /** 받는 갈래 — front 가 갈래마다 제목을 둔다 */
        val SECTIONS = setOf("cs", "history", "playground")
        /** 영역 · 뿌리 폴더의 이름 */
        private val AREA_NAME = Regex("[a-z0-9][a-z0-9-]{0,99}")
        /** 묶음 폴더 · 주제 폴더의 이름 — 폴더 하나(`/` · `\` 없음, `.` · `..` 처럼 점으로 시작하지 않음) */
        private val FOLDER_NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,199}")
        /** 차례에 적는 이름 — 폴더 하나이되 한글 이름(`99-그-뒤` · `01-관계형-시대`)도 받는다(글자 · 숫자로 시작, 그 뒤 글자 · 숫자 · `.` `_` `-`) */
        private val ORDERED_NAME = Regex("[\\p{L}\\p{N}][\\p{L}\\p{N}._-]{0,199}")

        /**
         * 설정을 읽는다 — 꼴이 틀리거나 같은 경로 id · 같은 묶음 id 가 둘이거나 모르는 갈래 · 설정에 없는 경로를 가리키는 차례가 있으면
         * 뜰 때 실패한다(함께 배포되는 파일이라 고쳐서 다시 낸다). 트리에 없는 영역 · 이름은 여기서 보지 않는다(서비스가 빼고 WARN)
         */
        @Suppress("UNCHECKED_CAST")
        fun read(input: InputStream): LearningPlan {
            val root = JsonMapper.builder().build().readValue(input, Map::class.java) as Map<String, Any?>
            val groups = (root["groups"] as List<Map<String, Any?>>).map { group ->
                PlanGroup(
                    id = group["id"] as String,
                    title = group["title"] as String,
                    parallel = group["parallel"] as Boolean,
                    areas = group["areas"] as List<String>,
                    root = group["root"] as String? ?: CS,
                    section = group["section"] as String? ?: CS,
                )
            }
            require(groups.all { AREA_NAME.matches(it.root) }) { "뿌리 폴더 이름의 꼴이 틀렸다: ${groups.map { it.root }}" }
            require(groups.all { it.section in SECTIONS }) { "모르는 갈래가 있다: ${groups.map { it.section }}" }
            val areas = groups.flatMap { it.areas }
            require(areas.all(AREA_NAME::matches)) { "영역 이름의 꼴이 틀렸다: $areas" }
            val pathIds = groups.flatMap { group -> group.areas.map(group::pathIdOf) }
            require(pathIds.size == pathIds.toSet().size) { "같은 경로가 두 번 있다: $pathIds" }
            require(groups.size == groups.map { it.id }.toSet().size) { "같은 묶음 id 가 두 번 있다" }
            val bundles = (root["bundles"] as List<Map<String, Any?>>? ?: emptyList()).map { bundle ->
                PlanBundle(area = bundle["area"] as String, folder = bundle["folder"] as String, after = bundle["after"] as String)
            }
            require(bundles.all { it.pathId in pathIds }) { "묶음의 영역이 설정에 없다: ${bundles.map { it.area }}" }
            require(bundles.all { FOLDER_NAME.matches(it.folder) && FOLDER_NAME.matches(it.after) }) { "묶음 · 주제 폴더 이름의 꼴이 틀렸다" }
            require(bundles.size == bundles.map { it.pathId to it.folder }.toSet().size) { "같은 묶음이 두 번 있다" }
            val orders = readOrders(root["orders"] as List<Map<String, Any?>>?, "topics", pathIds)
            val bundleOrders = readOrders(root["bundle_orders"] as List<Map<String, Any?>>?, "folders", pathIds)
            return LearningPlan(groups, bundles, orders, bundleOrders)
        }

        /** 차례의 목록 `[{"path", "<names>": [...]}]` → 경로 id → 이름들. 같은 경로가 둘 · 한 목록 안의 같은 이름 · 설정에 없는 경로 · 이름의 꼴이면 실패 */
        @Suppress("UNCHECKED_CAST")
        private fun readOrders(entries: List<Map<String, Any?>>?, namesField: String, pathIds: List<String>): Map<String, List<String>> {
            val read = entries.orEmpty().map { entry -> (entry["path"] as String) to (entry[namesField] as List<String>) }
            require(read.size == read.map { it.first }.toSet().size) { "차례($namesField)에 같은 경로가 두 번 있다: ${read.map { it.first }}" }
            read.forEach { (path, names) ->
                require(path in pathIds) { "차례($namesField)가 설정에 없는 경로를 가리킨다: $path" }
                require(names.all(ORDERED_NAME::matches)) { "차례($namesField)의 이름의 꼴이 틀렸다: $path" }
                require(names.size == names.toSet().size) { "차례($namesField)의 한 목록에 같은 이름이 두 번 있다: $path" }
            }
            return read.toMap()
        }
    }

    /** cs 영역의 묶음 폴더 → 끼울 자리(바로 아래의 주제 폴더 이름) */
    fun bundlesAfter(area: String): Map<String, String> = bundlesAt("$CS/$area")

    /** 그 경로의 묶음 폴더 → 끼울 자리 */
    fun bundlesAt(pathId: String): Map<String, String> = bundles.filter { it.pathId == pathId }.associate { it.folder to it.after }
}
