package com.weibo.talentintroduction.campaign.service

import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service

private val tags = mapOf(
    "护照" to "PASSPORT", "简历CV" to "CV", "学位证明" to "DEGREE", "工作证明" to "EMPLOYMENT",
    "专利" to "PATENTS", "专利材料" to "PATENTS", "荣誉证明" to "AWARDS",
    "论文" to "PUBLICATIONS", "会议报告" to "CONFERENCE", "项目经历" to "PROJECTS"
)
private val manual = mapOf(
    "REQ_DEGREES" to "DEGREE", "REQ_PATENTS" to "PATENTS", "REQ_AWARDS" to "AWARDS",
    "REQ_PUBLICATIONS" to "PUBLICATIONS", "REQ_PROJECTS" to "PROJECTS"
)
private val core = setOf("PASSPORT", "CV", "DEGREE", "EMPLOYMENT")
private val codes = tags.values.toSet()

// A missing-only filter includes contacts with no records, including ES profiles without a contact.
class MaterialCoverage(val entries: Map<Long, Set<String>>, query: String) {
    private val conditions = query.split(',').filter { it.isNotBlank() && it != "ALL" }
    init {
        require(conditions.all { it.removePrefix("-") in codes + setOf("CORE", "FULL", "ONLY_CV", "ANY") }) {
            "未知材料筛选条件"
        }
    }
    fun matches(items: Set<String>) = conditions.all { term ->
        val found = when (val key = term.removePrefix("-")) {
            "CORE" -> items.containsAll(core)
            "FULL" -> items.containsAll(codes)
            "ONLY_CV" -> items == setOf("CV")
            "ANY" -> items.isNotEmpty()
            else -> key in items
        }
        found != term.startsWith("-")
    }
    val exclude = matches(emptySet())
    val ids = entries.filterValues { matches(it) != exclude }.keys
    fun accepts(id: Long?) = (id in ids) != exclude
    fun page(ids: Collection<Long>) = ids.mapNotNull { id -> entries[id]?.let { id to it } }.toMap()
}

@Service
class MaterialCoverageService(private val jdbc: JdbcTemplate, private val mapper: ObjectMapper) {
    fun read(query: String, contactId: Long? = null): MaterialCoverage {
        val result = mutableMapOf<Long, MutableSet<String>>()
        val scope = if (contactId == null) "" else " AND ec.id = ?"
        val args = listOfNotNull(contactId).toTypedArray()
        val sql = """
            SELECT ec.id, f.tags_json, NULL AS manual_code FROM expert_material_file f
            JOIN mail_attachment a ON a.id=f.attachment_id
            JOIN expert_document d ON d.mail_attachment_id=a.id
            JOIN expert_contact ec ON ec.id=d.expert_contact_id
            WHERE ec.archived_at IS NULL AND f.deleted_at IS NULL AND f.tags_json <> '[]'
              AND a.storage_path IS NOT NULL AND a.storage_path <> '' $scope
            UNION ALL
            SELECT ec.id, NULL, s.material_code FROM expert_material_status s
            JOIN expert_contact ec ON ec.id=s.expert_contact_id
            WHERE ec.archived_at IS NULL AND s.material_status='PROVIDED' $scope
        """
        jdbc.query(sql, org.springframework.jdbc.core.RowCallbackHandler { rs ->
            val items = result.getOrPut(rs.getLong(1)) { mutableSetOf() }
            val code = rs.getString(3)
            if (code != null) {
                (manual[code] ?: code.takeIf { it in codes })?.let(items::add)
            } else {
                val labels = mapper.readTree(rs.getString(2)).map { it.asText() }
                if (labels.none { it in setOf("压缩包", "签名图片", "脱敏简历") }) {
                    labels.mapNotNullTo(items) { tags[it] }
                }
            }
        }, *args, *args)
        return MaterialCoverage(result, query)
    }

    fun orcids(ids: Set<Long>): List<String> = ids.chunked(500).flatMap { batch ->
        jdbc.queryForList("SELECT orcid_id FROM expert_contact WHERE id IN (${batch.joinToString { "?" }}) AND orcid_id IS NOT NULL",
            String::class.java, *batch.toTypedArray())
    }
}
