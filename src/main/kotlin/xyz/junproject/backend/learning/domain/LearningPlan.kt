package xyz.junproject.backend.learning.domain

import tools.jackson.databind.json.JsonMapper
import java.io.InputStream

/** 경로 하나 — 뿌리 폴더 [root] 아래의 영역 폴더 [area]. [title] 은 응답의 이름(없으면 영역의 이름) */
data class PlanPath(val root: String, val area: String, val title: String? = null) {
    /** 경로의 id — `<뿌리>/<영역>`(예 `cs/os` · `history/java`) */
    val id: String get() = "$root/$area"
}

/**
 * 묶음 하나(Part · 언어 하나 · 변천사 · Playground) — 경로는 [paths], 설정의 차례 그대로. 설정에는 둘 가운데 한 꼴로 적는다:
 * 뿌리 폴더 [root] 하나 아래 영역 폴더의 이름 [areas], 또는 뿌리가 다른 경로를 함께 담는 `paths`(언어의 문법 `languages/…` 와 훈련 `playground/…`).
 * [parallel] 이면 묶음 안의 경로를 함께 공부한다(Part 0 · 언어 · 변천사 · Playground). [section] 은 갈래(front 가 갈래의 제목을 나눈다)
 */
data class PlanGroup(
    val id: String,
    val title: String,
    val parallel: Boolean,
    val areas: List<String>,
    val root: String = LearningPlan.CS,
    val section: String = LearningPlan.CS,
    val paths: List<PlanPath> = areas.map { area -> PlanPath(root, area) },
)

/** 묶음 폴더의 자리 — cs 의 [area] 영역 바로 아래의 묶음 폴더 [folder] 안의 주제를 바로 아래의 주제 [after] 의 바로 뒤에 끼운다 */
data class PlanBundle(val area: String, val folder: String, val after: String) {
    val pathId: String get() = "${LearningPlan.CS}/$area"
}

/**
 * 학습 경로의 설정 — 리소스 `learning-paths.json`(커리큘럼 문서 §0.3 의 Part 0 ~ 7 + 언어 · 변천사 · Playground).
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
        /** 받는 갈래 — front 가 갈래마다 제목을 둔다. 갈래의 이름은 뿌리 폴더의 이름이라 묶음의 `paths` 가 받는 뿌리도 이 목록이다 */
        val SECTIONS = setOf("cs", "languages", "history", "playground")
        /** 영역 · 뿌리 폴더의 이름 */
        private val AREA_NAME = Regex("[a-z0-9][a-z0-9-]{0,99}")
        /** 묶음 폴더 · 주제 폴더의 이름 — 폴더 하나(`/` · `\` 없음, `.` · `..` 처럼 점으로 시작하지 않음) */
        private val FOLDER_NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,199}")
        /** 차례에 적는 이름 — 폴더 하나이되 한글 이름(`99-그-뒤` · `01-관계형-시대`)도 받는다(글자 · 숫자로 시작, 그 뒤 글자 · 숫자 · `.` `_` `-`) */
        private val ORDERED_NAME = Regex("[\\p{L}\\p{N}][\\p{L}\\p{N}._-]{0,199}")

        /** 칸마다 받는 이름 — 이 밖의 칸은 뜰 때 실패(철자가 틀린 칸이 조용히 무시되지 않게) */
        private val TOP_FIELDS = setOf("groups", "bundles", "orders", "bundle_orders")
        private val GROUP_FIELDS = setOf("id", "title", "parallel", "root", "section", "areas", "paths")
        private val PATH_FIELDS = setOf("path", "title")
        private val BUNDLE_FIELDS = setOf("area", "folder", "after")
        private val ORDER_FIELDS = setOf("path", "topics")
        private val BUNDLE_ORDER_FIELDS = setOf("path", "folders")

        /**
         * 설정을 읽는다 — 모르는 칸 · 빠진 칸 · 꼴이 틀린 값(어느 항목인지 말한다 — 예 `orders[1].topics[0]`), 같은 경로 id · 같은 묶음 id,
         * 모르는 갈래, `areas` 와 `paths` 가 둘 다 있거나 둘 다 없는 묶음, 설정에 없는 경로를 가리키는 차례가 있으면 뜰 때 실패한다(함께 배포되는 파일이라 고쳐서 다시 낸다).
         * 트리에 없는 영역 · 이름은 여기서 보지 않는다(서비스가 빼고 WARN)
         */
        fun read(input: InputStream): LearningPlan {
            val root = objectAt(JsonMapper.builder().build().readValue(input, Any::class.java), "(설정)", TOP_FIELDS)
            val groups = listAt(root, "groups", "").mapIndexed { index, item ->
                val where = "groups[$index]"
                val group = objectAt(item, where, GROUP_FIELDS)
                val id = stringAt(group, "id", where)
                val title = stringAt(group, "title", where)
                val parallel = group["parallel"] as? Boolean ?: throw IllegalArgumentException("$where.parallel 은 참거짓이어야 한다")
                val section = if ("section" in group) stringAt(group, "section", where) else CS
                require(("areas" in group) != ("paths" in group)) { "$where 에는 areas 와 paths 가운데 하나만 있어야 한다" }
                if ("paths" in group) {
                    require("root" !in group) { "$where.root 는 areas 와만 쓴다(paths 는 경로마다 뿌리를 적는다)" }
                    PlanGroup(id, title, parallel, areas = emptyList(), section = section, paths = readPaths(group, where))
                } else {
                    PlanGroup(id, title, parallel, stringsAt(group, "areas", where), if ("root" in group) stringAt(group, "root", where) else CS, section)
                }
            }
            require(groups.all { AREA_NAME.matches(it.root) }) { "뿌리 폴더 이름의 꼴이 틀렸다: ${groups.map { it.root }}" }
            require(groups.all { it.section in SECTIONS }) { "모르는 갈래가 있다: ${groups.map { it.section }}" }
            val areas = groups.flatMap { it.areas }
            require(areas.all(AREA_NAME::matches)) { "영역 이름의 꼴이 틀렸다: $areas" }
            val pathIds = groups.flatMap { group -> group.paths.map { it.id } }
            require(pathIds.size == pathIds.toSet().size) { "같은 경로가 두 번 있다: $pathIds" }
            require(groups.size == groups.map { it.id }.toSet().size) { "같은 묶음 id 가 두 번 있다: ${groups.map { it.id }}" }
            val bundles = optionalListAt(root, "bundles").mapIndexed { index, item ->
                val where = "bundles[$index]"
                val bundle = objectAt(item, where, BUNDLE_FIELDS)
                PlanBundle(area = stringAt(bundle, "area", where), folder = stringAt(bundle, "folder", where), after = stringAt(bundle, "after", where))
            }
            require(bundles.all { it.pathId in pathIds }) { "묶음의 영역이 설정에 없다: ${bundles.map { it.area }}" }
            require(bundles.all { FOLDER_NAME.matches(it.folder) && FOLDER_NAME.matches(it.after) }) { "묶음 · 주제 폴더 이름의 꼴이 틀렸다" }
            require(bundles.size == bundles.map { it.pathId to it.folder }.toSet().size) { "같은 묶음이 두 번 있다" }
            val orders = readOrders(root, "orders", "topics", ORDER_FIELDS, pathIds)
            val bundleOrders = readOrders(root, "bundle_orders", "folders", BUNDLE_ORDER_FIELDS, pathIds)
            return LearningPlan(groups, bundles, orders, bundleOrders)
        }

        /** 묶음의 경로 목록 `[{"path": "<뿌리>/<영역>", "title"?}]` — 빈 목록 · 마디가 둘이 아니거나 폴더 이름의 꼴이 틀린 경로 · [SECTIONS] 에 없는 뿌리 · 빈 이름이면 실패 */
        private fun readPaths(group: Map<String, Any?>, groupWhere: String): List<PlanPath> =
            listAt(group, "paths", groupWhere).also { require(it.isNotEmpty()) { "$groupWhere.paths 가 비었다(묶음 ${group["id"]})" } }.mapIndexed { index, item ->
                val where = "$groupWhere.paths[$index]"
                val entry = objectAt(item, where, PATH_FIELDS)
                val folders = stringAt(entry, "path", where).split("/")
                require(folders.size == 2 && folders.all(AREA_NAME::matches)) { "$where.path 의 꼴이 틀렸다(<뿌리>/<영역>): ${entry["path"]}" }
                require(folders[0] in SECTIONS) { "$where.path 의 뿌리를 모른다($SECTIONS 가운데 하나): ${entry["path"]}" }
                val title = if ("title" in entry) stringAt(entry, "title", where) else null
                require(title == null || title.isNotBlank()) { "$where.title 이 비었다" }
                PlanPath(folders[0], folders[1], title)
            }

        /** 차례의 목록 `[{"path", "<names>": [...]}]` → 경로 id → 이름들. 같은 경로가 둘 · 한 목록 안의 같은 이름 · 설정에 없는 경로 · 이름의 꼴이면 실패 */
        private fun readOrders(root: Map<String, Any?>, field: String, namesField: String, fields: Set<String>, pathIds: List<String>): Map<String, List<String>> {
            val read = optionalListAt(root, field).mapIndexed { index, item ->
                val where = "$field[$index]"
                val entry = objectAt(item, where, fields)
                val path = stringAt(entry, "path", where)
                val names = stringsAt(entry, namesField, where)
                require(path in pathIds) { "$where.path 가 설정에 없는 경로를 가리킨다: $path" }
                names.forEachIndexed { position, name -> require(ORDERED_NAME.matches(name)) { "$where.$namesField[$position] 의 꼴이 틀렸다(폴더 하나)" } }
                require(names.size == names.toSet().size) { "$where.$namesField 에 같은 이름이 두 번 있다" }
                path to names
            }
            require(read.size == read.map { it.first }.toSet().size) { "$field 에 같은 경로가 두 번 있다: ${read.map { it.first }}" }
            return read.toMap()
        }

        @Suppress("UNCHECKED_CAST")
        private fun objectAt(value: Any?, where: String, fields: Set<String>): Map<String, Any?> {
            val map = value as? Map<String, Any?> ?: throw IllegalArgumentException("$where 는 객체여야 한다")
            map.keys.firstOrNull { it !in fields }?.let { throw IllegalArgumentException("$where 에 모르는 칸이 있다: $it") }
            return map
        }

        private fun stringAt(map: Map<String, Any?>, field: String, where: String): String =
            map[field] as? String ?: throw IllegalArgumentException("$where.$field 는 글자여야 한다")

        private fun listAt(map: Map<String, Any?>, field: String, where: String): List<Any?> =
            map[field] as? List<Any?> ?: throw IllegalArgumentException("${if (where.isEmpty()) field else "$where.$field"} 는 배열이어야 한다")

        private fun optionalListAt(map: Map<String, Any?>, field: String): List<Any?> = if (field in map) listAt(map, field, "") else emptyList()

        private fun stringsAt(map: Map<String, Any?>, field: String, where: String): List<String> =
            listAt(map, field, where).mapIndexed { index, item -> item as? String ?: throw IllegalArgumentException("$where.$field[$index] 는 글자여야 한다") }
    }

    /** cs 영역의 묶음 폴더 → 끼울 자리(바로 아래의 주제 폴더 이름) */
    fun bundlesAfter(area: String): Map<String, String> = bundlesAt("$CS/$area")

    /** 그 경로의 묶음 폴더 → 끼울 자리 */
    fun bundlesAt(pathId: String): Map<String, String> = bundles.filter { it.pathId == pathId }.associate { it.folder to it.after }
}
