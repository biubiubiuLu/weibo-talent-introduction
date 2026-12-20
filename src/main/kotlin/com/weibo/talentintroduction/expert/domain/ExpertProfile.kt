package com.weibo.talentintroduction.expert.domain

data class ExpertProfile(
    val esDocId: String? = null,
    val orcidId: String,
    val email: String?,
    val givenNames: String?,
    val familyNames: String?,
    val country: String?,
    val keyword: String?,
    val employment: String?,
    val age: Int? = null,
    val degree: String? = null,
    val nationality: String? = null,
    val hIndex: Int? = null,
    val citationCount: Int? = null,
    val lastPublicationYear: Int? = null,
    val researchFields: String? = null,
    val disciplineCategory: String? = null,
    val institution: String? = null,
    val emailSource: String? = null,
    val emailVerifiedLevel: Int? = null,
    val dataSource: String? = null,
    val externalIds: String? = null,
    val worksCount: Int? = null,
    val tags: List<String>? = null,
    val updatedAt: String? = null,
    val operatorStatus: String? = null,
    val recentWorkTitles: List<String>? = null,
    val patentTitles: List<String>? = null,
    val enrichedAt: String? = null,
    val enrichmentSource: String? = null,
    val expertClassification: ExpertClassification? = null,
    /**
     * 机构类型（OpenAlex 枚举）。两条写入路径语义不同，不得假设与 [institution] 同源：
     * - works 路径（发现时）：该专家被发现的那篇论文上的署名机构的类型，与 institution / employment 同源。
     * - authors 路径（enrichment 时）：该作者的当前已知机构（last_known_institutions[0]）的类型，
     *   与 institution 很可能不是同一个机构（institution 永远停留在发现时的论文署名机构）。
     */
    val institutionType: String? = null,
    val identityVerification: IdentityVerification? = null,
    val researchFieldIds: List<String>? = null,
    /**
     * 02（I-1/I-3）：机构来源证据 token（`JATS:<64位小写SHA256>` / `OPENALEX:<...>` / `ORCID:<...>`）。
     * 签发与验签的唯一入口是 [DiscoveryIdentity.institutionEvidence] / [DiscoveryIdentity.validInstitutionEvidence]；
     * 旧文档没有这个键 → null（**不是**合格，缺字段绝不等于通过）。
     */
    val institutionEvidence: String? = null,
    /**
     * 02（I-3）：ES `filterResult` keyword 的读取投影。发送门禁要求新发现档案为 `PASSED`；
     * 旧文档没有这个键 → null，不默认合格。
     */
    val filterResult: String? = null,
    val emailRouting: EmailRouting? = null,
    val disciplineProfile: ExpertDisciplineProfile? = null
) {
    val displayName: String
        get() = listOfNotNull(givenNames, familyNames)
            .joinToString(" ")
            .ifBlank { orcidId }
}

/**
 * 专家结构化学科权重画像（ES 单顶层对象 `disciplineProfile`，`dynamic: false`）。
 *
 * 所有 ES 读入口共用 [read]，缺失或非法值严格 fail-closed 降级为 null；
 * 不参与身份哈希或核验 `factFingerprint`。
 */
data class ExpertDisciplineProfile(
    val primaryFieldId: String? = null,
    val primarySubfieldId: String? = null,
    val targetFieldShare: Double? = null,
    val medicineShare: Double? = null,
    val researchSubfieldIds: List<String>? = null,
    val arxivPrimaryCategory: String? = null
) {
    fun toEsMap(): Map<String, Any> = linkedMapOf<String, Any>().apply {
        primaryFieldId?.takeIf { it.isNotBlank() }?.let { put("primaryFieldId", it) }
        primarySubfieldId?.takeIf { it.isNotBlank() }?.let { put("primarySubfieldId", it) }
        targetFieldShare?.takeIf { it.isFinite() && it in 0.0..1.0 }?.let { put("targetFieldShare", it) }
        medicineShare?.takeIf { it.isFinite() && it in 0.0..1.0 }?.let { put("medicineShare", it) }
        researchSubfieldIds?.takeIf { it.isNotEmpty() }?.let { put("researchSubfieldIds", it) }
        arxivPrimaryCategory?.takeIf { it.isNotBlank() }?.let { put("arxivPrimaryCategory", it) }
    }

    companion object {
        private val NUMERIC_ID = Regex("[0-9]+")

        private fun normalizeNumericId(raw: String?): String? {
            val trimmed = raw?.trim()?.takeIf { NUMERIC_ID.matches(it) } ?: return null
            return trimmed.trimStart('0').ifEmpty { "0" }
        }

        private fun readShare(node: com.fasterxml.jackson.databind.JsonNode): Double? {
            if (!node.isNumber) return null
            val value = node.asDouble()
            return value.takeIf { it.isFinite() && it in 0.0..1.0 }
        }

        fun read(node: com.fasterxml.jackson.databind.JsonNode?): ExpertDisciplineProfile? {
            if (node == null || node.isMissingNode || node.isNull || !node.isObject) return null
            val primaryFieldId = node.path("primaryFieldId").takeIf { it.isTextual }?.asText()?.let(::normalizeNumericId)
            val primarySubfieldId = node.path("primarySubfieldId").takeIf { it.isTextual }?.asText()?.let(::normalizeNumericId)
            val targetFieldShare = readShare(node.path("targetFieldShare"))
            val medicineShare = readShare(node.path("medicineShare"))
            val subfieldsNode = node.path("researchSubfieldIds")
            val researchSubfieldIds = if (subfieldsNode.isArray) {
                subfieldsNode.mapNotNull { it.takeIf { item -> item.isTextual }?.asText()?.let(::normalizeNumericId) }
                    .distinct()
                    .sortedWith(compareBy<String> { it.length }.thenBy { it })
                    .takeIf { it.isNotEmpty() }
            } else {
                null
            }
            val arxivPrimaryCategory = node.path("arxivPrimaryCategory").takeIf { it.isTextual }?.asText()?.trim()
                ?.takeIf { it.isNotEmpty() && it.length <= 64 }
            if (primaryFieldId == null && primarySubfieldId == null && targetFieldShare == null &&
                medicineShare == null && researchSubfieldIds == null && arxivPrimaryCategory == null
            ) {
                return null
            }
            return ExpertDisciplineProfile(
                primaryFieldId = primaryFieldId,
                primarySubfieldId = primarySubfieldId,
                targetFieldShare = targetFieldShare,
                medicineShare = medicineShare,
                researchSubfieldIds = researchSubfieldIds,
                arxivPrimaryCategory = arxivPrimaryCategory
            )
        }
    }
}
