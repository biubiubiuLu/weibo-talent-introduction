package com.weibo.talentintroduction.expert.service

import com.weibo.talentintroduction.campaign.service.ExpertContactArchiveGuard
import com.weibo.talentintroduction.expert.domain.DiscoveryIdentity
import com.fasterxml.jackson.databind.JsonNode
import com.weibo.talentintroduction.config.ElasticsearchProperties
import com.weibo.talentintroduction.expert.domain.CountryContinentMapping
import com.weibo.talentintroduction.expert.domain.ExpertClassification
import com.weibo.talentintroduction.expert.domain.ExpertIndexLevel
import com.weibo.talentintroduction.expert.domain.ExpertProfile
import com.weibo.talentintroduction.expert.domain.ExpertType
import org.slf4j.LoggerFactory
import org.springframework.http.HttpEntity
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.stereotype.Service
import org.springframework.web.client.RestTemplate
import org.springframework.http.client.SimpleClientHttpRequestFactory
import java.net.Proxy
import java.nio.charset.StandardCharsets
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledThreadPoolExecutor
import javax.annotation.PreDestroy

@Service
class ExpertSearchService(
    private val restTemplate: RestTemplate,
    private val properties: ElasticsearchProperties,
    private val expertIndexService: ExpertIndexService,
    private val archiveGuard: ExpertContactArchiveGuard? = null
) {
    private fun activeSearch(body: Map<String, Any>): Map<String, Any> {
        val query = body["query"] ?: return body
        val keys = archiveGuard?.archivedKeys().orEmpty()
        if (keys.isEmpty()) return body
        val exclusions = keys.chunked(1000).flatMap { chunk ->
            listOf(mapOf("ids" to mapOf("values" to chunk)), mapOf("terms" to mapOf("orcidId" to chunk)))
        }
        return body + ("query" to mapOf("bool" to mapOf("must" to listOf(query), "must_not" to exclusions)))
    }

    private fun visibleProfiles(profiles: List<ExpertProfile>): List<ExpertProfile> {
        val archivedKeys = archiveGuard?.archivedKeys().orEmpty()
        return profiles.filterNot { it.orcidId in archivedKeys || it.esDocId in archivedKeys }
    }

    private val log = LoggerFactory.getLogger(ExpertSearchService::class.java)
    private val activeCandidateCursors = ConcurrentHashMap.newKeySet<ExpertSearchCursor>()
    private val candidateCursorLifecycle = Any()
    private var candidateCursorsDestroyed = false
    private val candidateCursorScheduler = ScheduledThreadPoolExecutor(1) { runnable ->
        Thread(runnable, "expert-candidate-pit-renewal").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }

    // A private client preserves configured wire converters/interceptors without changing global HTTP timeouts.
    private val candidateCursorClient: RestTemplate by lazy {
        RestTemplate(SimpleClientHttpRequestFactory().apply {
            setProxy(Proxy.NO_PROXY)
            setConnectTimeout(3_000)
            setReadTimeout(20_000)
        }).apply {
            messageConverters = restTemplate.messageConverters.toList()
            interceptors = restTemplate.interceptors.toList()
            errorHandler = restTemplate.errorHandler
            uriTemplateHandler = restTemplate.uriTemplateHandler
        }
    }
    companion object {
        val ALLOWED_HAS_FIELDS = setOf("employment", "degree", "institution", "researchFields", "patentTitles", "recentWorkTitles")

        /**
         * R-10：单次 `_search` 读页上限（与各 `require(size in 1..MAX_SEARCH_PAGE_SIZE)` 同值）。
         * 需要读取更长前缀的调用方必须按该上限分页，**不能**把 `from + size` 当作单页 size。
         */
        const val MAX_SEARCH_PAGE_SIZE = 1000

        private val CLASSIFIED_AT_TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        private val CLASSIFIED_AT_DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd")

        /**
         * Fields whose ES mapping type is `keyword`, so an empty-string term can
         * reliably exclude documents holding blank values. `text` fields are not
         * listed here: `term ""` against them matches tokenized content and may
         * wrongly exclude documents that have values (I-12).
         */
        val BLANK_EXCLUDABLE_FIELDS = setOf(
            "researchFields", "recentWorkTitles", "patentTitles", "degree", "country"
        )

        /**
         * Existence filter for a hasField-style query. For `keyword` fields the
         * `exists` check is combined with `must_not term ""` so blank values do
         * not count as present; for `text` fields a bare `exists` is used (I-9).
         */
        fun fieldPresenceFilter(field: String): Map<String, Any> =
            if (field in BLANK_EXCLUDABLE_FIELDS) {
                mapOf(
                    "bool" to mapOf(
                        "must" to listOf(mapOf("exists" to mapOf("field" to field))),
                        "must_not" to listOf(mapOf("term" to mapOf(field to "")))
                    )
                )
            } else {
                mapOf("exists" to mapOf("field" to field))
            }

        /**
         * I4a-2: 门禁字段之间是 AND —— 每个字段产出一个独立 filter，由调用方平铺进
         * bool.filter。空集合返回空列表（I4a-1）。
         * 调用方必须已把字段裁剪到 [ALLOWED_HAS_FIELDS] 之内（I4a-3）；此处仍保留
         * require 作为兜底，越界即 fail-fast，不静默忽略。
         */
        fun fieldPresenceFilters(fields: List<String>): List<Map<String, Any>> =
            fields.distinct().map {
                require(it in ALLOWED_HAS_FIELDS) { "Invalid gate ES field: $it" }
                fieldPresenceFilter(it)
            }

        val ALLOWED_DISCIPLINES = setOf("STEM", "HUMANITIES", "UNCLASSIFIED")

        fun disciplineFilter(discipline: String): Map<String, Any> {
            require(discipline in ALLOWED_DISCIPLINES) { "Invalid discipline: $discipline" }
            return when (discipline) {
                "UNCLASSIFIED" -> mapOf(
                    "bool" to mapOf(
                        "must_not" to listOf(mapOf("exists" to mapOf("field" to "disciplineCategory")))
                    )
                )
                else -> mapOf("term" to mapOf("disciplineCategory" to discipline))
            }
        }

        /**
         * I1-1: 研发类型筛选取值白名单 —— 唯一权威声明处。
         * 从 [ExpertType] 枚举派生（禁止手写六值名单，M-2）；`UNCLASSIFIED` 是字面量，
         * 语义为 `expertClassification.type` 字段**不存在**（见 [expertTypePredicate]）。
         */
        val ALLOWED_EXPERT_TYPES: Set<String> =
            ExpertType.values().map { it.name }.toSet() + "UNCLASSIFIED"

        /**
         * I1-2/I1-3: N 个研发类型取 OR，产出**单个** bool.should + minimum_should_match:1
         * 的 filter 项；空集合返回 null（I1-2，调用方不得追加，禁止产出
         * `should: [] + minimum_should_match: 1`）。逐字照 [operatorStatusesFilter] 的
         * map/trim/filter/distinct 结构。
         */
        fun expertTypesFilter(types: List<String>): Map<String, Any>? {
            val values = types.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            if (values.isEmpty()) return null
            values.forEach { require(it in ALLOWED_EXPERT_TYPES) { "Invalid expert type: $it" } }
            return mapOf(
                "bool" to mapOf(
                    "should" to values.map { expertTypePredicate(it) },
                    "minimum_should_match" to 1
                )
            )
        }

        /**
         * I4-2: 发信目标的 fail-closed 表达 —— 类型集合为空时追加它，命中恒为 0。
         * 只允许用在 INTRODUCTION 的发信目标查询上；列表页等"空 = 不限"的调用点禁止使用。
         */
        val MATCH_NONE_FILTER: Map<String, Any> = mapOf(
            "bool" to mapOf("must_not" to listOf(mapOf("match_all" to emptyMap<String, Any>())))
        )

        /**
         * I1-1: 单个研发类型的**纯谓词** —— 只判定类型本身，不得在分支内混入
         * `exists email` 之类的 AND 语义条件，否则其余 should 分支会绕过它
         * （K-batch-multi-value-filter-seams）。`UNCLASSIFIED` = `expertClassification.type`
         * 字段不存在（must_not exists），不是某个字符串 term。
         */
        private fun expertTypePredicate(type: String): Map<String, Any> =
            if (type == "UNCLASSIFIED") {
                mapOf(
                    "bool" to mapOf(
                        "must_not" to listOf(mapOf("exists" to mapOf("field" to "expertClassification.type")))
                    )
                )
            } else {
                mapOf("term" to mapOf("expertClassification.type" to type))
            }

        fun regionFilter(region: String): Map<String, Any> {
            if (region == CountryContinentMapping.REGION_OTHER) {
                val knownValues = CountryContinentMapping.allKnownEsTermValues().toList()
                return mapOf(
                    "bool" to mapOf(
                        "should" to listOf(
                            mapOf(
                                "bool" to mapOf(
                                    "must" to listOf(mapOf("exists" to mapOf("field" to "country"))),
                                    "must_not" to listOf(mapOf("terms" to mapOf("country" to knownValues)))
                                )
                            ),
                            mapOf(
                                "bool" to mapOf(
                                    "must" to listOf(mapOf("exists" to mapOf("field" to "nationality"))),
                                    "must_not" to listOf(mapOf("terms" to mapOf("nationality" to knownValues)))
                                )
                            )
                        ),
                        "minimum_should_match" to 1
                    )
                )
            }

            val countryValues = CountryContinentMapping.countriesForRegion(region).toList()
            return mapOf(
                "bool" to mapOf(
                    "should" to listOf(
                        mapOf("terms" to mapOf("country" to countryValues)),
                        mapOf("terms" to mapOf("nationality" to countryValues))
                    ),
                    "minimum_should_match" to 1
                )
            )
        }

        /** 多选地区：并集（should + minimum_should_match 1）。空列表返回 null 表示不限制。 */
        fun regionsFilter(regions: List<String>): Map<String, Any>? {
            if (regions.isEmpty()) return null
            regions.forEach { require(it in CountryContinentMapping.allRegions()) { "Invalid region: $it" } }
            if (regions.size == 1) return regionFilter(regions.first())
            return mapOf(
                "bool" to mapOf(
                    "should" to regions.map { regionFilter(it) },
                    "minimum_should_match" to 1
                )
            )
        }

        /**
         * I2a-3: N 个邮箱域取 OR，产出**单个** filter 项；空集合返回 null（I2a-2，
         * 调用方不得追加）。照 [regionsFilter] 的 should + minimum_should_match 范式。
         */
        fun emailDomainsFilter(emailDomains: List<String>): Map<String, Any>? {
            val domains = emailDomains.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            if (domains.isEmpty()) return null
            return mapOf(
                "bool" to mapOf(
                    "should" to domains.map {
                        mapOf("wildcard" to mapOf("email" to mapOf("value" to "*@$it")))
                    },
                    "minimum_should_match" to 1
                )
            )
        }

        /**
         * 多域版 [notContactedWithEmailFilters]。**旧单值重载保持原样不动**（N2a-2）——
         * 专家列表等路径仍在用它。
         */
        fun notContactedWithEmailDomainsFilters(
            emailDomains: List<String> = emptyList(),
            discipline: String? = null
        ): List<Map<String, Any>> {
            val filters = mutableListOf<Map<String, Any>>(
                mapOf("exists" to mapOf("field" to "email")),
                mapOf("bool" to mapOf(
                    "must_not" to listOf(
                        mapOf("exists" to mapOf("field" to "operatorStatus")),
                        mapOf("term" to mapOf("operatorStatus" to "EMAIL_INVALID"))
                    )
                ))
            )
            emailDomainsFilter(emailDomains)?.let { filters.add(it) }
            if (!discipline.isNullOrBlank()) {
                filters.add(disciplineFilter(discipline))
            }
            return filters
        }

        fun notContactedWithEmailFilters(
            emailDomain: String? = null,
            discipline: String? = null
        ): List<Map<String, Any>> {
            val filters = mutableListOf<Map<String, Any>>(
                mapOf("exists" to mapOf("field" to "email")),
                mapOf("bool" to mapOf(
                    "must_not" to listOf(
                        mapOf("exists" to mapOf("field" to "operatorStatus")),
                        mapOf("term" to mapOf("operatorStatus" to "EMAIL_INVALID"))
                    )
                ))
            )
            if (!emailDomain.isNullOrBlank()) {
                filters.add(mapOf("wildcard" to mapOf("email" to mapOf("value" to "*@$emailDomain"))))
            }
            if (!discipline.isNullOrBlank()) {
                filters.add(disciplineFilter(discipline))
            }
            return filters
        }

        /**
         * I-3: NOT_CONTACTED 语义唯一 —— 复用 [notContactedWithEmailFilters] 的 must_not exists
         * 表达（= ES 文档无 operatorStatus 字段），其余状态走 term。两处活体旁路
         * （buildEsFiltersForLevel / matchesExpert）共用此实现，
         * 禁止在别处另写 `term operatorStatus=NOT_CONTACTED`。
         */
        fun operatorStatusFilter(status: String): List<Map<String, Any>> {
            if (status == "NOT_CONTACTED") {
                return notContactedWithEmailFilters(null)
            }
            return listOf(mapOf("term" to mapOf("operatorStatus" to status)))
        }

        /**
         * I3a-2: 单个状态的**纯谓词** —— 只判定状态本身，不夹带 exists email /
         * EMAIL_INVALID 排除等 AND 语义条件，因此可安全放进 bool.should 分支。
         *
         * NOT_CONTACTED = ES 文档无 operatorStatus 字段（I3a-1）。与
         * [notContactedWithEmailFilters] 的 `must_not [exists, term EMAIL_INVALID]` 逻辑等价：
         * `term operatorStatus=EMAIL_INVALID` 蕴含 `exists operatorStatus`，
         * 故 NOT(exists) AND NOT(term) ≡ NOT(exists)。
         */
        fun operatorStatusPredicate(status: String): Map<String, Any> =
            if (status == "NOT_CONTACTED") {
                mapOf("bool" to mapOf(
                    "must_not" to listOf(mapOf("exists" to mapOf("field" to "operatorStatus")))
                ))
            } else {
                mapOf("term" to mapOf("operatorStatus" to status))
            }

        /**
         * I3a-3: N 个状态取 OR，产出**单个** filter 项；空集合返回 null（调用方不得追加）。
         * 照 [regionsFilter] / [emailDomainsFilter] 的 should + minimum_should_match 范式。
         */
        fun operatorStatusesFilter(statuses: List<String>): Map<String, Any>? {
            val values = statuses.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            if (values.isEmpty()) return null
            return mapOf(
                "bool" to mapOf(
                    "should" to values.map { operatorStatusPredicate(it) },
                    "minimum_should_match" to 1
                )
            )
        }
    }

    fun searchExperts(
        size: Int,
        level: ExpertIndexLevel,
        tag: String? = null,
        sortBy: String? = null,
        from: Int = 0,
        operatorStatus: String? = null,
        emailDomain: String? = null,
        region: String? = null,
        hIndexMin: Int? = null,
        citationCountMin: Int? = null,
        recentYears: Int? = null,
        hasField: List<String>? = null,
        discipline: String? = null,
        expertTypes: List<String> = emptyList()
    ): ExpertSearchResult {
        require(size in 1..1000) { "size must be between 1 and 1000" }
        require(from >= 0) { "from must be >= 0" }

        val filters = buildExpertFilters(
            tag, operatorStatus, emailDomain, region, hIndexMin, citationCountMin, recentYears, hasField, discipline, expertTypes
        )

        val query = if (filters.isEmpty()) {
            mapOf("match_all" to emptyMap<String, Any>())
        } else {
            mapOf("bool" to mapOf("filter" to filters))
        }

        val sort = if (sortBy == "updatedAt") {
            listOf(dateSort("updatedAt"))
        } else {
            sortFields(level)
        }

        val requestBody = mapOf(
            "from" to from,
            "size" to size,
            // ES 默认 track_total_hits=10000，超过 1 万条时 total 固定为 10000（relation=gte）；
            // 这里需要精确总数用于前端分页
            "track_total_hits" to true,
            "_source" to sourceFields(),
            "query" to query,
            "sort" to sort
        )

        val response = restTemplate.exchange(
            "${properties.baseUrl}/${expertIndexService.indexName(level)}/_search",
            HttpMethod.POST,
            HttpEntity(activeSearch(requestBody), headers()),
            JsonNode::class.java
        ).body ?: return ExpertSearchResult(emptyList(), 0L)

        val totalHits = response.path("hits").path("total").path("value").asLong(0L)
        val experts = response.path("hits")
            .path("hits")
            .map { hit -> toExpertProfile(hit) }
        return ExpertSearchResult(experts = experts, totalHits = totalHits)
    }

    fun searchExpertsWithEmail(
        size: Int,
        level: ExpertIndexLevel = ExpertIndexLevel.CANDIDATE
    ): ExpertSearchResult {
        require(size in 1..1000) { "size must be between 1 and 1000" }

        val requestBody = mapOf(
            "size" to size,
            "_source" to sourceFields(),
            "query" to mapOf(
                "bool" to mapOf(
                    "filter" to listOf(
                        mapOf("exists" to mapOf("field" to "email"))
                    )
                )
            ),
            "sort" to sortFields(level)
        )

        val response = restTemplate.exchange(
            "${properties.baseUrl}/${expertIndexService.indexName(level)}/_search",
            HttpMethod.POST,
            HttpEntity(activeSearch(requestBody), headers()),
            JsonNode::class.java
        ).body ?: return ExpertSearchResult(emptyList(), 0L)

        val totalHits = response.path("hits").path("total").path("value").asLong(0L)
        val experts = response.path("hits")
            .path("hits")
            .map { hit -> toExpertProfile(hit) }
        return ExpertSearchResult(experts = experts, totalHits = totalHits)
    }

    fun scrollExperts(
        level: ExpertIndexLevel,
        batchSize: Int = 500,
        handler: (List<ExpertProfile>) -> Boolean
    ) {
        scrollExperts(level, batchSize) { batch, _, _ -> handler(batch) }
    }

    fun scrollExperts(
        level: ExpertIndexLevel,
        batchSize: Int = 500,
        handler: (batch: List<ExpertProfile>, batchNumber: Int, totalHits: Long) -> Boolean
    ) {
        val index = expertIndexService.indexName(level)
        var scrollId: String? = null

        try {
            val initialUrl = "${properties.baseUrl}/$index/_search?scroll=5m"
            val requestBody = mapOf(
                "size" to batchSize,
                "_source" to sourceFields(),
                "query" to mapOf("match_all" to emptyMap<String, Any>()),
                "sort" to listOf(mapOf("_doc" to "asc"))
            )
            var response = restTemplate.exchange(
                initialUrl,
                HttpMethod.POST,
                HttpEntity(activeSearch(requestBody), headers()),
                JsonNode::class.java
            ).body ?: return

            scrollId = response.path("_scroll_id").asText()
            val totalHits = response.path("hits").path("total").path("value").asLong(0)
            var batchNumber = 0

            do {
                val hits = response.path("hits").path("hits")
                if (hits.isEmpty) break

                batchNumber++
                val experts = hits.map { hit -> toExpertProfile(hit) }
                val shouldContinue = handler(experts, batchNumber, totalHits)
                if (!shouldContinue) break
                if (hits.size() < batchSize) break

                response = restTemplate.exchange(
                    "${properties.baseUrl}/_search/scroll",
                    HttpMethod.POST,
                    HttpEntity(mapOf("scroll" to "5m", "scroll_id" to scrollId), headers()),
                    JsonNode::class.java
                ).body ?: break

                scrollId = response.path("_scroll_id").asText()
            } while (true)
        } finally {
            if (scrollId != null) {
                try {
                    restTemplate.exchange(
                        "${properties.baseUrl}/_search/scroll",
                        HttpMethod.DELETE,
                        HttpEntity(mapOf("scroll_id" to scrollId), headers()),
                        JsonNode::class.java
                    )
                } catch (_: Exception) {}
            }
        }
    }

    private fun toExpertProfile(hit: JsonNode): ExpertProfile {
        val source = hit.path("_source").takeUnless(JsonNode::isMissingNode) ?: hit
        val esDocId = hit.path("_id").asText(null)
        return ExpertProfile(
            esDocId = esDocId,
            orcidId = source.nullableText("orcidId")
                ?: source.nullableText("orcid")
                ?: source.nullableText("id")
                ?: "",
            email = source.nullableText("email"),
            givenNames = source.nullableText("givenNames"),
            familyNames = source.nullableText("familyNames"),
            country = source.nullableText("country"),
            keyword = source.nullableText("keyword"),
            employment = source.nullableText("employment"),
            age = source.path("age").let { if (it.isInt) it.asInt() else null },
            degree = source.nullableText("degree"),
            nationality = source.nullableText("nationality"),
            hIndex = source.path("hIndex").let { if (it.isInt) it.asInt() else null },
            citationCount = source.path("citationCount").let { if (it.isInt) it.asInt() else null },
            lastPublicationYear = source.path("lastPublicationYear").let { if (it.isInt) it.asInt() else null },
            researchFields = source.nullableText("researchFields"),
            disciplineCategory = source.nullableText("disciplineCategory"),
            institution = source.nullableText("institution"),
            institutionType = source.nullableText("institutionType")?.takeIf { it.isNotBlank() },
            emailSource = source.nullableText("emailSource"),
            emailVerifiedLevel = source.path("emailVerifiedLevel").let { if (it.isInt) it.asInt() else null },
            dataSource = source.nullableText("dataSource"),
            externalIds = source.path("externalIds").let { if (it.isObject) it.toString() else null },
            worksCount = source.path("worksCount").let { if (it.isInt) it.asInt() else null },
            tags = source.path("tags").takeIf { it.isArray }
                ?.map { it.asText() }
                ?.filter { it.isNotBlank() },
            updatedAt = source.nullableText("updatedAt"),
            operatorStatus = source.nullableText("operatorStatus"),
            recentWorkTitles = source.path("recentWorkTitles").takeIf { it.isArray }
                ?.map { it.asText() }?.filter { it.isNotBlank() },
            patentTitles = source.path("patentTitles").takeIf { it.isArray }
                ?.map { it.asText() }?.filter { it.isNotBlank() },
            enrichedAt = source.nullableText("enrichedAt"),
            enrichmentSource = source.nullableText("enrichmentSource"),
            expertClassification = parseExpertClassification(source.path("expertClassification")),
            identityVerification = DiscoveryIdentity.read(source.path("identityVerification")),
            researchFieldIds = stringArrayOrNull(source, "researchFieldIds"),
            // 02（I-3）：发送模型必须读到证据与资格；旧文档没有这两个键 → null，不默认合格。
            institutionEvidence = source.nullableText("institutionEvidence"),
            filterResult = source.nullableText("filterResult"),
            emailRouting = com.weibo.talentintroduction.expert.domain.EmailRouting.read(source.path("emailRouting"), source.nullableText("email")),
            disciplineProfile = com.weibo.talentintroduction.expert.domain.ExpertDisciplineProfile.read(source.path("disciplineProfile"))
        )
    }

    /**
     * 显式解析 ES 中的 `expertClassification` 对象（I1-5）。缺失/null → null；
     * 未知 `type` 记录 warn 并将整个对象视为 null（fail closed，绝不悄悄映射为 UNKNOWN）。
     * `sendable` 不读自 ES：领域 getter 恒由 type 派生，ES 中不可信的 sendable 值无法覆盖。
     */
    private fun parseExpertClassification(node: JsonNode): ExpertClassification? {
        if (node.isMissingNode || node.isNull) return null
        val typeName = node.nullableText("type") ?: return null
        val type = try {
            ExpertType.valueOf(typeName)
        } catch (e: IllegalArgumentException) {
            log.warn(
                "Unknown expertClassification type '{}'; treating whole classification as null (fail closed)",
                typeName
            )
            return null
        }
        val productionScore = node.path("productionScore").takeIf { it.isIntegralNumber }?.asInt() ?: return null
        val researchScore = node.path("researchScore").takeIf { it.isIntegralNumber }?.asInt() ?: return null
        val positiveEvidence = stringArrayOrNull(node, "positiveEvidence") ?: return null
        val negativeEvidence = stringArrayOrNull(node, "negativeEvidence") ?: return null
        val version = node.nullableText("version") ?: return null
        val sourceFingerprint = node.nullableText("sourceFingerprint") ?: return null
        val classifiedAt = parseClassifiedAt(node.path("classifiedAt")) ?: return null
        return ExpertClassification(
            type = type,
            productionScore = productionScore,
            researchScore = researchScore,
            positiveEvidence = positiveEvidence,
            negativeEvidence = negativeEvidence,
            version = version,
            sourceFingerprint = sourceFingerprint,
            classifiedAt = classifiedAt
        )
    }

    private fun stringArrayOrNull(node: JsonNode, field: String): List<String>? {
        val array = node.path(field)
        if (array.isMissingNode || array.isNull) return null
        if (!array.isArray) return null
        if (!array.all(JsonNode::isTextual)) return null
        return array.map { it.asText() }
    }

    /** 支持 mapping 的三种格式，以及历史 Jackson LocalDateTime 的 5/6/7 项整数数组。 */
    private fun parseClassifiedAt(node: JsonNode): LocalDateTime? {
        if (node.isMissingNode || node.isNull) return null
        if (node.isIntegralNumber) {
            return try {
                LocalDateTime.ofInstant(Instant.ofEpochMilli(node.asLong()), ZoneId.systemDefault())
            } catch (e: DateTimeException) {
                null
            }
        }
        if (node.isArray) {
            if (node.size() !in 5..7 || !node.all { it.isIntegralNumber && it.canConvertToInt() }) return null
            return try {
                LocalDateTime.of(
                    node[0].intValue(), node[1].intValue(), node[2].intValue(),
                    node[3].intValue(), node[4].intValue(),
                    if (node.size() >= 6) node[5].intValue() else 0,
                    if (node.size() == 7) node[6].intValue() else 0
                )
            } catch (e: DateTimeException) {
                null
            }
        }
        if (!node.isTextual) return null
        val raw = node.asText()
        return try {
            LocalDateTime.parse(raw, CLASSIFIED_AT_TIME_FORMATTER)
        } catch (e: DateTimeParseException) {
            try {
                LocalDate.parse(raw, CLASSIFIED_AT_DATE_FORMATTER).atStartOfDay()
            } catch (e2: DateTimeParseException) {
                null
            }
        }
    }

    private fun JsonNode.nullableText(field: String): String? {
        val node = path(field)
        return if (node.isMissingNode || node.isNull) null else node.asText()
    }

    private fun sourceFields(): List<String> =
        listOf(
            "orcidId", "orcid", "id",
            "email", "givenNames", "familyNames",
            "country", "keyword", "employment",
            "age", "degree", "nationality",
            "hIndex", "citationCount", "lastPublicationYear",
            "researchFields", "researchFieldIds", "disciplineProfile", "disciplineCategory", "institution", "institutionType",
            "filterResult", "institutionEvidence",
            "emailSource", "emailVerifiedLevel", "emailRouting",
            "dataSource", "externalIds", "worksCount", "identityVerification",
            "tags",
            "updatedAt",
            "operatorStatus",
            "recentWorkTitles", "patentTitles", "enrichedAt", "enrichmentSource",
            "expertClassification"
        )

    private fun sortFields(level: ExpertIndexLevel): List<Map<String, Any>> =
        when (level) {
            ExpertIndexLevel.CANDIDATE ->
                listOf(dateSort("candidateValidatedAt"))

            ExpertIndexLevel.APPLICATION ->
                listOf(dateSort("applicationPromotedAt"), dateSort("lastReplyAt"))

            ExpertIndexLevel.RAW ->
                listOf(mapOf("_doc" to mapOf("order" to "asc")))
        }

    private fun dateSort(field: String): Map<String, Any> =
        mapOf(
            field to mapOf(
                "order" to "desc",
                "missing" to "_last",
                "unmapped_type" to "date"
            )
        )

    private fun headers(): HttpHeaders =
        HttpHeaders().apply {
            contentType = MediaType.APPLICATION_JSON
            set(HttpHeaders.AUTHORIZATION, basicAuthHeader())
        }

    private fun basicAuthHeader(): String {
        val raw = "${properties.username}:${properties.password}"
        val encoded = Base64.getEncoder().encodeToString(raw.toByteArray(StandardCharsets.UTF_8))
        return "Basic $encoded"
    }

    fun searchByOrcidIds(
        orcidIds: List<String>,
        level: ExpertIndexLevel = ExpertIndexLevel.CANDIDATE
    ): List<ExpertProfile> {
        if (orcidIds.isEmpty()) return emptyList()
        val index = expertIndexService.indexName(level)
        val requestBody = mapOf(
            "size" to orcidIds.size,
            "_source" to sourceFields(),
            "query" to mapOf(
                "terms" to mapOf(
                    "orcidId" to orcidIds
                )
            )
        )
        val response = restTemplate.exchange(
            "${properties.baseUrl}/$index/_search",
            HttpMethod.POST,
            HttpEntity(activeSearch(requestBody), headers()),
            JsonNode::class.java
        ).body ?: return emptyList()

        return response.path("hits")
            .path("hits")
            .map { hit -> toExpertProfile(hit) }
    }

    fun searchExpertsFiltered(
        level: ExpertIndexLevel,
        filters: List<Map<String, Any>>,
        from: Int,
        size: Int
    ): List<ExpertProfile> {
        require(size in 1..1000) { "size must be between 1 and 1000" }
        require(from >= 0) { "from must be >= 0" }

        val query = if (filters.isEmpty()) {
            mapOf("match_all" to emptyMap<String, Any>())
        } else {
            mapOf("bool" to mapOf("filter" to filters))
        }

        val requestBody = mapOf(
            "from" to from,
            "size" to size,
            "_source" to sourceFields(),
            "query" to query,
            "sort" to sortFields(level)
        )

        val response = restTemplate.exchange(
            "${properties.baseUrl}/${expertIndexService.indexName(level)}/_search",
            HttpMethod.POST,
            HttpEntity(activeSearch(requestBody), headers()),
            JsonNode::class.java
        ).body ?: return emptyList()

        return response.path("hits")
            .path("hits")
            .map { hit -> toExpertProfile(hit) }
    }

    fun openCandidateCursor(
        level: ExpertIndexLevel,
        filters: List<Map<String, Any>> = emptyList(),
        pageSize: Int = 500
    ): ExpertSearchCursor = openCandidateCursor(listOf(level), mapOf(level to filters), pageSize)

    /** Freeze the caller's layer order and query; open only the layer currently being consumed. */
    fun openCandidateCursor(
        levels: List<ExpertIndexLevel>,
        filtersByLevel: Map<ExpertIndexLevel, List<Map<String, Any>>> = emptyMap(),
        pageSize: Int = 500
    ): ExpertSearchCursor = synchronized(candidateCursorLifecycle) {
        check(!candidateCursorsDestroyed) { "Candidate cursor factory is closed" }
        // Deep-copy nested filter maps with the same configured JSON converter used on the wire.
        val mapper = candidateCursorClient.messageConverters
            .filterIsInstance<org.springframework.http.converter.json.MappingJackson2HttpMessageConverter>()
            .first().objectMapper
        val frozenBodies = levels.associateWith { level ->
            val filters = filtersByLevel[level].orEmpty()
            val body = mapOf(
                "_source" to sourceFields(),
                "query" to if (filters.isEmpty()) mapOf("match_all" to emptyMap<String, Any>())
                    else mapOf("bool" to mapOf("filter" to filters)),
                "sort" to (sortFields(level) + mapOf("_shard_doc" to mapOf("order" to "asc")))
            )
            @Suppress("UNCHECKED_CAST")
            (mapper.convertValue(body, Map::class.java) as Map<String, Any>)
        }
        ExpertSearchCursor(
            levels, pageSize, expertIndexService::indexName, { frozenBodies.getValue(it) },
            { path, method, body ->
                candidateCursorClient.exchange(
                    "${properties.baseUrl}$path", method, HttpEntity(body?.let(::activeSearch), headers()), JsonNode::class.java
                ).body ?: throw ExpertSearchUnavailableException("Missing candidate cursor response")
            },
            ::toExpertProfile, candidateCursorScheduler, activeCandidateCursors::remove
        ).also { activeCandidateCursors.add(it) }
    }

    @PreDestroy
    fun closeCandidateCursors() = synchronized(candidateCursorLifecycle) {
        candidateCursorsDestroyed = true
        try {
            activeCandidateCursors.toList().forEach { cursor ->
                try { cursor.close() } catch (ex: Exception) {
                    log.warn("Failed to close candidate PIT during shutdown", ex)
                }
            }
        } finally {
            candidateCursorScheduler.shutdownNow()
        }
    }

    fun countExperts(
        level: ExpertIndexLevel,
        filters: List<Map<String, Any>> = emptyList()
    ): Long = countExpertsResponse(level, filters)?.path("count")?.asLong(0L) ?: 0L

    /**
     * R-8（**人物查询专用**调用边界）：与 [countExperts] 完全同一请求，但只在**完整**响应上
     * 发布精确计数 —— 缺响应体/超时/失败分片一律 [ExpertSearchUnavailableException]（明确查询不可用），
     * 绝不把不完整响应退成合法 0 或某个精确数（`count=123,failed=1` 不得返回 123）。
     *
     * 既有 [countExperts] 的非人物调用方（发现面板、批量首发预估）保持原响应/错误合同不变。
     */
    fun countExpertsComplete(
        level: ExpertIndexLevel,
        filters: List<Map<String, Any>> = emptyList()
    ): Long {
        val body = requireCompleteResponse(countExpertsResponse(level, filters))
        // 缺/畸形 count 同样不表示 0：一律明确查询不可用。
        if (!body.path("count").isNumber) {
            throw ExpertSearchUnavailableException("ES 计数响应缺少 count 字段，查询结果不可用")
        }
        return body.path("count").asLong(0L)
    }

    private fun countExpertsResponse(
        level: ExpertIndexLevel,
        filters: List<Map<String, Any>>
    ): JsonNode? {
        val query = if (filters.isEmpty()) {
            mapOf("match_all" to emptyMap<String, Any>())
        } else {
            mapOf("bool" to mapOf("filter" to filters))
        }
        val requestBody = mapOf("query" to query)
        val index = expertIndexService.indexName(level)
        return restTemplate.exchange(
            "${properties.baseUrl}/$index/_count",
            HttpMethod.POST,
            HttpEntity(activeSearch(requestBody), headers()),
            JsonNode::class.java
        ).body
    }

    fun scrollExpertsFiltered(
        level: ExpertIndexLevel,
        filters: List<Map<String, Any>>,
        batchSize: Int = 500,
        handler: (List<ExpertProfile>) -> Boolean
    ) {
        val index = expertIndexService.indexName(level)
        var scrollId: String? = null

        try {
            val initialUrl = "${properties.baseUrl}/$index/_search?scroll=5m"
            val query = if (filters.isEmpty()) {
                mapOf("match_all" to emptyMap<String, Any>())
            } else {
                mapOf("bool" to mapOf("filter" to filters))
            }
            val requestBody = mapOf(
                "size" to batchSize,
                "_source" to sourceFields(),
                "query" to query,
                "sort" to listOf(mapOf("_doc" to "asc"))
            )
            var response = restTemplate.exchange(
                initialUrl,
                HttpMethod.POST,
                HttpEntity(activeSearch(requestBody), headers()),
                JsonNode::class.java
            ).body ?: return

            scrollId = response.path("_scroll_id").asText()
            val totalHits = response.path("hits").path("total").path("value").asLong(0)
            var batchNumber = 0

            do {
                val hits = response.path("hits").path("hits")
                if (hits.isEmpty) break

                batchNumber++
                val experts = hits.map { hit -> toExpertProfile(hit) }
                val shouldContinue = handler(experts)
                if (!shouldContinue) break
                if (hits.size() < batchSize) break

                response = restTemplate.exchange(
                    "${properties.baseUrl}/_search/scroll",
                    HttpMethod.POST,
                    HttpEntity(mapOf("scroll" to "5m", "scroll_id" to scrollId), headers()),
                    JsonNode::class.java
                ).body ?: break

                scrollId = response.path("_scroll_id").asText()
            } while (true)
        } finally {
            if (scrollId != null) {
                try {
                    restTemplate.exchange(
                        "${properties.baseUrl}/_search/scroll",
                        HttpMethod.DELETE,
                        HttpEntity(mapOf("scroll_id" to scrollId), headers()),
                        JsonNode::class.java
                    )
                } catch (_: Exception) {}
            }
        }
    }

    fun searchAfterExpertsFiltered(
        level: ExpertIndexLevel,
        filters: List<Map<String, Any>>,
        batchSize: Int = 500,
        handler: (List<ExpertProfile>) -> Boolean
    ) {
        val index = expertIndexService.indexName(level)
        var searchAfter: String? = null

        while (true) {
            val query = if (filters.isEmpty()) {
                mapOf("match_all" to emptyMap<String, Any>())
            } else {
                mapOf("bool" to mapOf("filter" to filters))
            }
            val requestBody = mutableMapOf<String, Any>(
                "size" to batchSize,
                "_source" to sourceFields(),
                "query" to query,
                "sort" to listOf(mapOf("orcidId" to "asc"))
            )
            if (searchAfter != null) {
                requestBody["search_after"] = listOf(searchAfter)
            }

            val response = restTemplate.exchange(
                "${properties.baseUrl}/$index/_search",
                HttpMethod.POST,
                HttpEntity(activeSearch(requestBody), headers()),
                JsonNode::class.java
            ).body ?: break

            val hits = response.path("hits").path("hits")
            if (hits.isEmpty) break

            val experts = hits.map { hit -> toExpertProfile(hit) }
            if (!handler(experts)) break
            if (hits.size() < batchSize) break

            searchAfter = hits[hits.size() - 1].path("sort").get(0).asText()
        }
    }

    fun findByOrcidId(orcidId: String, level: ExpertIndexLevel): ExpertProfile? {
        require(orcidId.isNotBlank()) { "orcidId must not be blank" }

        val requestBody = mapOf(
            "size" to 1,
            "_source" to sourceFields(),
            "query" to mapOf("term" to mapOf("orcidId" to orcidId))
        )

        val response = restTemplate.exchange(
            "${properties.baseUrl}/${expertIndexService.indexName(level)}/_search",
            HttpMethod.POST,
            HttpEntity(activeSearch(requestBody), headers()),
            JsonNode::class.java
        ).body ?: return null

        val hits = response.path("hits").path("hits")
        if (!hits.isArray || hits.isEmpty) {
            return null
        }
        return visibleProfiles(listOf(toExpertProfile(hits[0]))).firstOrNull()
    }

    /**
     * R-3（V-5）：人物调用链的**严格批读边界** —— 响应不完整/缺必要结构即抛
     * [ExpertSearchUnavailableException]，绝不把读取失败伪装成「合法缺档」；`found=false` 仍是合法缺档。
     * 既有 [findByDocumentIds] 的非人物调用合同保持不变。
     */
    fun findByDocumentIdsStrict(level: ExpertIndexLevel, ids: List<String>): List<ExpertProfile> {
        val documentIds = ids.filter { it.isNotBlank() }.distinct()
        if (documentIds.isEmpty()) return emptyList()

        val index = expertIndexService.indexName(level)
        val requestBody = mapOf(
            "docs" to documentIds.map { mapOf("_index" to index, "_id" to it, "_source" to sourceFields()) }
        )
        val response = restTemplate.exchange(
            "${properties.baseUrl}/_mget",
            HttpMethod.POST,
            HttpEntity(activeSearch(requestBody), headers()),
            JsonNode::class.java
        ).body
        requireCompleteResponse(response)
        val docs = response!!.path("docs")
        if (!docs.isArray) {
            throw ExpertSearchUnavailableException("ES _mget 响应缺少 docs 数组，批量读取不可用")
        }
        // R-2（V-5/V-13）：逐项完整性 —— 条目 error、缺 found、重复/错 _id、found=true 却缺 _source
        // 或响应漏掉请求中的 id 一律明确不可用；只有 found=false 才允许当作合法不存在。
        val expectedIds = documentIds.toSet()
        val seen = mutableSetOf<String>()
        val profiles = mutableListOf<ExpertProfile>()
        for (item in docs) {
            if (item.has("error")) {
                throw ExpertSearchUnavailableException("ES _mget 条目返回错误，批量读取不可用")
            }
            if (!item.has("found")) {
                throw ExpertSearchUnavailableException("ES _mget 条目缺少 found 字段，批量读取不可用")
            }
            val id = item.path("_id").asText()
            if (id.isBlank() || id !in expectedIds || !seen.add(id)) {
                throw ExpertSearchUnavailableException("ES _mget 条目 _id 缺失/重复/不在请求集内，批量读取不可用")
            }
            if (item.path("found").asBoolean(false)) {
                if (!item.path("_source").isObject) {
                    throw ExpertSearchUnavailableException("ES _mget found=true 条目缺少 _source，批量读取不可用")
                }
                profiles += toExpertProfile(item)
            }
        }
        if (seen != expectedIds) {
            throw ExpertSearchUnavailableException("ES _mget 响应缺少请求中的条目，批量读取不可用")
        }
        return visibleProfiles(profiles)
    }

    /**
     * I-1/I-3：按真实 `_id` 批量读取（`_mget`），结果复用 [toExpertProfile]，因此与列表/详情读到同一批字段。
     * `orcidId` 只是文档里的一个字段：搜索式 `findByOrcidId` 不能保证命中真实文档，定位一律以 `_id` 为准。
     * 未命中的 id（`found=false`）不产出条目，也不补空对象；入参为空时不发请求。
     */
    fun findByDocumentIds(level: ExpertIndexLevel, ids: List<String>): List<ExpertProfile> {
        val documentIds = ids.filter { it.isNotBlank() }.distinct()
        if (documentIds.isEmpty()) return emptyList()

        val index = expertIndexService.indexName(level)
        val requestBody = mapOf(
            "docs" to documentIds.map { mapOf("_index" to index, "_id" to it, "_source" to sourceFields()) }
        )

        val response = restTemplate.exchange(
            "${properties.baseUrl}/_mget",
            HttpMethod.POST,
            HttpEntity(activeSearch(requestBody), headers()),
            JsonNode::class.java
        ).body ?: return emptyList()

        return visibleProfiles(response.path("docs")
            .filter { it.path("found").asBoolean(false) }
            .map { toExpertProfile(it) })
    }

    fun countByFieldPresence(
        level: ExpertIndexLevel,
        fields: List<String>,
        mode: FieldPresenceMode
    ): Long {
        if (fields.isEmpty()) {
            return countExperts(level, emptyList())
        }
        return countExperts(level, buildFieldPresenceFilters(fields, mode))
    }

    fun findRandomByFieldPresence(
        level: ExpertIndexLevel,
        fields: List<String>,
        mode: FieldPresenceMode
    ): ExpertProfile? {
        val innerQuery = buildFieldPresenceQuery(fields, mode)
        val requestBody = mapOf(
            "size" to 20,
            "_source" to sourceFields(),
            "query" to mapOf(
                "function_score" to mapOf(
                    "query" to innerQuery,
                    "random_score" to emptyMap<String, Any>()
                )
            )
        )

        val response = restTemplate.exchange(
            "${properties.baseUrl}/${expertIndexService.indexName(level)}/_search",
            HttpMethod.POST,
            HttpEntity(activeSearch(requestBody), headers()),
            JsonNode::class.java
        ).body ?: return null

        val experts = response.path("hits")
            .path("hits")
            .map { hit -> toExpertProfile(hit) }
        if (experts.isEmpty()) {
            return null
        }
        if (mode == FieldPresenceMode.SATISFY_ALL && fields.isNotEmpty()) {
            val candidates = experts.filter { profile ->
                fields.all { field -> profile.hasNonBlankEsField(field) }
            }
            return candidates.randomOrNull()
        }
        return experts.random()
    }

    private fun buildFieldPresenceQuery(fields: List<String>, mode: FieldPresenceMode): Map<String, Any> =
        if (fields.isEmpty()) {
            mapOf("match_all" to emptyMap<String, Any>())
        } else if (mode == FieldPresenceMode.MISSING_ANY) {
            val bool = buildFieldPresenceFilters(fields, mode).single()["bool"] as Map<String, Any>
            mapOf("bool" to bool)
        } else {
            mapOf("bool" to mapOf("filter" to buildFieldPresenceFilters(fields, mode)))
        }

    private fun buildFieldPresenceFilters(fields: List<String>, mode: FieldPresenceMode): List<Map<String, Any>> =
        when (mode) {
            FieldPresenceMode.SATISFY_ALL -> fields.map { field ->
                fieldPresenceFilter(field)
            }
            FieldPresenceMode.MISSING_ANY -> listOf(
                mapOf(
                    "bool" to mapOf(
                        "should" to fields.map { field ->
                            mapOf(
                                "bool" to mapOf(
                                    "must_not" to listOf(mapOf("exists" to mapOf("field" to field)))
                                )
                            )
                        },
                        "minimum_should_match" to 1
                    )
                )
            )
        }

    private fun ExpertProfile.hasNonBlankEsField(esField: String): Boolean =
        when (esField) {
            "familyNames" -> !familyNames.isNullOrBlank()
            "institution" -> !institution.isNullOrBlank()
            "keyword" -> !keyword.isNullOrBlank()
            "employment" -> !employment.isNullOrBlank()
            "researchFields" -> !researchFields.isNullOrBlank()
            "country" -> !country.isNullOrBlank()
            "degree" -> !degree.isNullOrBlank()
            "hIndex" -> hIndex != null
            "worksCount" -> worksCount != null
            "lastPublicationYear" -> lastPublicationYear != null
            "recentWorkTitles" -> !recentWorkTitles.isNullOrEmpty()
            "patentTitles" -> !patentTitles.isNullOrEmpty()
            else -> true
        }

    fun aggregateTags(
        level: ExpertIndexLevel,
        operatorStatus: String? = null,
        emailDomain: String? = null,
        region: String? = null
    ): List<TagCount> {
        val filters = buildExpertFilters(tag = null, operatorStatus, emailDomain, region)
        val query = if (filters.isEmpty()) {
            mapOf("match_all" to emptyMap<String, Any>())
        } else {
            mapOf("bool" to mapOf("filter" to filters))
        }

        val requestBody = mapOf(
            "size" to 0,
            "query" to query,
            "aggs" to mapOf(
                "tags" to mapOf(
                    "terms" to mapOf(
                        "field" to "tags",
                        "size" to 100
                    )
                )
            )
        )

        val response = restTemplate.exchange(
            "${properties.baseUrl}/${expertIndexService.indexName(level)}/_search",
            HttpMethod.POST,
            HttpEntity(activeSearch(requestBody), headers()),
            JsonNode::class.java
        ).body ?: return emptyList()

        val buckets = response.path("aggregations")
            .path("tags")
            .path("buckets")

        return buckets.map { bucket ->
            TagCount(
                tag = bucket.path("key").asText(),
                count = bucket.path("doc_count").asLong()
            )
        }
    }

    fun aggregateRegions(
        level: ExpertIndexLevel,
        tag: String? = null,
        operatorStatus: String? = null,
        emailDomain: String? = null
    ): List<RegionCount> {
        val filters = buildExpertFilters(tag, operatorStatus, emailDomain, region = null)
        val query = if (filters.isEmpty()) {
            mapOf("match_all" to emptyMap<String, Any>())
        } else {
            mapOf("bool" to mapOf("filter" to filters))
        }

        val requestBody = mapOf(
            "size" to 0,
            "query" to query,
            "aggs" to mapOf(
                "countries" to mapOf(
                    "terms" to mapOf(
                        "field" to "country",
                        "size" to 500
                    )
                )
            )
        )

        val response = restTemplate.exchange(
            "${properties.baseUrl}/${expertIndexService.indexName(level)}/_search",
            HttpMethod.POST,
            HttpEntity(activeSearch(requestBody), headers()),
            JsonNode::class.java
        ).body ?: return emptyRegionCounts()

        val buckets = response.path("aggregations")
            .path("countries")
            .path("buckets")

        val regionCounts = mutableMapOf<String, Long>()
        buckets.forEach { bucket ->
            val key = bucket.path("key").asText()
            val count = bucket.path("doc_count").asLong()
            val mappedRegion = CountryContinentMapping.toRegion(key)
            regionCounts[mappedRegion] = regionCounts.getOrDefault(mappedRegion, 0L) + count
        }

        return CountryContinentMapping.allRegions().map { regionName ->
            RegionCount(region = regionName, count = regionCounts.getOrDefault(regionName, 0L))
        }
    }

    private fun emptyRegionCounts(): List<RegionCount> =
        CountryContinentMapping.allRegions().map { RegionCount(it, 0L) }

    private fun buildExpertFilters(
        tag: String?,
        operatorStatus: String?,
        emailDomain: String?,
        region: String?,
        hIndexMin: Int? = null,
        citationCountMin: Int? = null,
        recentYears: Int? = null,
        hasField: List<String>? = null,
        discipline: String? = null,
        expertTypes: List<String> = emptyList()
    ): MutableList<Map<String, Any>> {
        val filters = mutableListOf<Map<String, Any>>()

        if (!tag.isNullOrBlank()) {
            filters.add(mapOf("term" to mapOf("tags" to tag)))
        }

        if (!operatorStatus.isNullOrBlank()) {
            when (operatorStatus) {
                "NOT_CONTACTED" -> {
                    filters.addAll(notContactedWithEmailFilters(null))
                }
                else -> {
                    filters.add(mapOf("term" to mapOf("operatorStatus" to operatorStatus)))
                }
            }
        }

        if (!emailDomain.isNullOrBlank()) {
            filters.add(mapOf("wildcard" to mapOf("email" to mapOf("value" to "*@$emailDomain"))))
        }

        if (!region.isNullOrBlank()) {
            filters.add(regionFilter(region))
        }

        hIndexMin?.let { filters.add(mapOf("range" to mapOf("hIndex" to mapOf("gte" to it)))) }
        citationCountMin?.let { filters.add(mapOf("range" to mapOf("citationCount" to mapOf("gte" to it)))) }
        recentYears?.let {
            val cutoff = java.time.Year.now().value - it
            filters.add(mapOf("range" to mapOf("lastPublicationYear" to mapOf("gte" to cutoff))))
        }
        hasField?.forEach { field ->
            require(field in ALLOWED_HAS_FIELDS) { "Invalid hasField: $field" }
            filters.add(fieldPresenceFilter(field))
        }

        if (!discipline.isNullOrBlank()) {
            filters.add(disciplineFilter(discipline))
        }

        expertTypesFilter(expertTypes)?.let { filters.add(it) }

        return filters
    }

    fun aggregateEmailDomains(
        level: ExpertIndexLevel,
        tag: String? = null,
        operatorStatus: String? = null,
        region: String? = null
    ): List<EmailDomainCount> {
        val filters = buildExpertFilters(tag, operatorStatus, emailDomain = null, region)
        filters.add(mapOf("exists" to mapOf("field" to "email")))
        val requestBody = mapOf(
            "size" to 0,
            "query" to mapOf("bool" to mapOf("filter" to filters)),
            "aggs" to mapOf(
                "email_domains" to mapOf(
                    "terms" to mapOf(
                        "field" to "email",
                        "size" to 10000,
                        "script" to mapOf(
                            "source" to "doc['email'].value.substring(doc['email'].value.indexOf('@') + 1)"
                        )
                    )
                )
            )
        )

        val response = restTemplate.exchange(
            "${properties.baseUrl}/${expertIndexService.indexName(level)}/_search",
            HttpMethod.POST,
            HttpEntity(activeSearch(requestBody), headers()),
            JsonNode::class.java
        ).body ?: return emptyList()

        val buckets = response.path("aggregations")
            .path("email_domains")
            .path("buckets")

        return buckets.map { bucket ->
            EmailDomainCount(
                domain = bucket.path("key").asText(),
                count = bucket.path("doc_count").asLong()
            )
        }
    }
    /**
     * I2-4: 旧首发链路专用 —— filter 只有两项：exists email 与研发类型集合。
     * 不得追加任何其他条件（主计划 M-1：唯一收口点）。
     * 调用方保证 expertTypes 非空（I2-2），故这里不处理空集合。
     * 03（I-3）：支持 `from` 显式分页起点，默认 0 —— 既有调用行为逐字不变；旧首发据此在被过滤页后继续取页。
     */
    fun searchExpertsByTypesWithEmail(
        size: Int,
        level: ExpertIndexLevel = ExpertIndexLevel.CANDIDATE,
        expertTypes: List<String>,
        from: Int = 0
    ): ExpertSearchResult {
        require(size in 1..1000) { "size must be between 1 and 1000" }
        require(from >= 0) { "from must be >= 0" }
        val typesFilter = expertTypesFilter(expertTypes)
            ?: throw IllegalArgumentException("expertTypes must not be empty")

        val requestBody = mapOf(
            "from" to from,
            "size" to size,
            "_source" to sourceFields(),
            "query" to mapOf(
                "bool" to mapOf(
                    "filter" to listOf(
                        mapOf("exists" to mapOf("field" to "email")),
                        typesFilter
                    )
                )
            ),
            "sort" to sortFields(level)
        )

        val response = restTemplate.exchange(
            "${properties.baseUrl}/${expertIndexService.indexName(level)}/_search",
            HttpMethod.POST,
            HttpEntity(activeSearch(requestBody), headers()),
            JsonNode::class.java
        ).body ?: return ExpertSearchResult(emptyList(), 0L)

        val totalHits = response.path("hits").path("total").path("value").asLong(0L)
        val experts = response.path("hits")
            .path("hits")
            .map { hit -> toExpertProfile(hit) }
        return ExpertSearchResult(experts = experts, totalHits = totalHits)
    }

    // ── 06：人物口径查询的分区读取（只读；不改变任何既有低层方法的行为/单位）────────────

    /**
     * 06：复用原筛选构造的唯一公开入口。`DiscoveryPersonQueryService` 用它把一次混合查询
     * 拆成 discovered / 其他两个分区，保证「整套条件由同一成员满足」沿用同一套 filter，
     * 不在别处重写筛选语义。
     */
    fun expertFilters(
        tag: String?,
        operatorStatus: String?,
        emailDomain: String?,
        region: String?,
        hIndexMin: Int? = null,
        citationCountMin: Int? = null,
        recentYears: Int? = null,
        hasField: List<String>? = null,
        discipline: String? = null,
        expertTypes: List<String> = emptyList()
    ): List<Map<String, Any>> =
        buildExpertFilters(
            tag, operatorStatus, emailDomain, region,
            hIndexMin, citationCountMin, recentYears, hasField, discipline, expertTypes
        )

    fun orcidFilterClauses(
        includeOrcidIds: List<String>? = null,
        excludeOrcidIds: List<String>? = null
    ): List<Map<String, Any>> {
        val clauses = mutableListOf<Map<String, Any>>()
        if (includeOrcidIds != null) {
            clauses.add(mapOf("terms" to mapOf("orcidId" to includeOrcidIds)))
        }
        if (!excludeOrcidIds.isNullOrEmpty()) {
            clauses.add(
                mapOf(
                    "bool" to mapOf(
                        "must_not" to listOf(
                            mapOf("terms" to mapOf("orcidId" to excludeOrcidIds))
                        )
                    )
                )
            )
        }
        return clauses
    }

    /**
     * 06：按显示排序读取前缀，并保留 ES 排序键 [ExpertHitWithSort.sort]，供跨分区归并使用。
     * 既有 [searchExpertsFiltered] 的返回/行为不变。
     */
    fun searchExpertsWithSort(
        level: ExpertIndexLevel,
        filters: List<Map<String, Any>>,
        from: Int,
        size: Int,
        sortBy: String? = null
    ): List<ExpertHitWithSort> {
        require(size in 1..1000) { "size must be between 1 and 1000" }
        require(from >= 0) { "from must be >= 0" }

        val query = if (filters.isEmpty()) {
            mapOf("match_all" to emptyMap<String, Any>())
        } else {
            mapOf("bool" to mapOf("filter" to filters))
        }
        val requestBody = mapOf(
            "from" to from,
            "size" to size,
            "_source" to sourceFields(),
            "query" to query,
            "sort" to displaySort(level, sortBy)
        )
        val response = restTemplate.exchange(
            "${properties.baseUrl}/${expertIndexService.indexName(level)}/_search",
            HttpMethod.POST,
            HttpEntity(activeSearch(requestBody), headers()),
            JsonNode::class.java
        ).body
        // R-10/V-13：超时/失败分片/缺 body/缺 hits 结构都不是「完整结果」，绝不返回空页冒充精确结果。
        val body = requireCompleteHitsResponse(response)

        return body.path("hits").path("hits").map { hit ->
            ExpertHitWithSort(toExpertProfile(hit), sortTokens(hit))
        }
    }

    /**
     * 06：按显示排序流式读取**完整**匹配集，并保留 ES 排序键；scroll 在 finally 关闭。
     * 既有 [scrollExpertsFiltered]（`_doc` 序、无排序键）保持不动。
     */
    fun scrollExpertsFilteredWithSort(
        level: ExpertIndexLevel,
        filters: List<Map<String, Any>>,
        batchSize: Int = 500,
        sortBy: String? = null,
        handler: (List<ExpertHitWithSort>) -> Boolean
    ) {
        val index = expertIndexService.indexName(level)
        var scrollId: String? = null
        try {
            val query = if (filters.isEmpty()) {
                mapOf("match_all" to emptyMap<String, Any>())
            } else {
                mapOf("bool" to mapOf("filter" to filters))
            }
            val requestBody = mapOf(
                "size" to batchSize,
                "_source" to sourceFields(),
                "query" to query,
                "sort" to displaySort(level, sortBy)
            )
            val initial = restTemplate.exchange(
                "${properties.baseUrl}/$index/_search?scroll=5m",
                HttpMethod.POST,
                HttpEntity(activeSearch(requestBody), headers()),
                JsonNode::class.java
            ).body
            // R-10：先记住 scroll_id，任何完整性失败都要在 finally 里关闭游标。
            scrollId = initial?.path("_scroll_id")?.asText()?.takeIf { it.isNotBlank() } ?: scrollId
            var response = requireCompleteHitsResponse(initial)
            do {
                val hits = response.path("hits").path("hits")
                if (hits.isEmpty) break

                val batch = hits.map { hit -> ExpertHitWithSort(toExpertProfile(hit), sortTokens(hit)) }
                if (!handler(batch)) break
                if (hits.size() < batchSize) break

                val next = restTemplate.exchange(
                    "${properties.baseUrl}/_search/scroll",
                    HttpMethod.POST,
                    HttpEntity(mapOf("scroll" to "5m", "scroll_id" to scrollId), headers()),
                    JsonNode::class.java
                ).body
                val nextScrollId = next?.path("_scroll_id")?.asText()?.takeIf { it.isNotBlank() }
                if (nextScrollId != null) scrollId = nextScrollId
                // R-10/V-13：缺 body / 超时 / 失败分片 / 缺 hits 结构 → 明确不可用；缺 scroll_id 且仍有下一页 → 遍历无法完整继续。
                val validated = requireCompleteHitsResponse(next)
                if (nextScrollId == null && validated.path("hits").path("hits").size() >= batchSize) {
                    throw ExpertSearchUnavailableException(
                        "ES scroll 未返回 scroll_id，遍历无法完整继续，查询结果不可用"
                    )
                }
                response = validated
            } while (true)
        } finally {
            if (scrollId != null) {
                try {
                    restTemplate.exchange(
                        "${properties.baseUrl}/_search/scroll",
                        HttpMethod.DELETE,
                        HttpEntity(mapOf("scroll_id" to scrollId), headers()),
                        JsonNode::class.java
                    )
                } catch (_: Exception) {}
            }
        }
    }

    /**
     * 06：在给定原始筛选上做一次 terms 聚合（只读）。`script` 为空时按 keyword 字段聚合；
     * 非空时用于邮箱域名等派生键。既有 [aggregateTags]/[aggregateRegions]/[aggregateEmailDomains]
     * 保持不变；本方法只服务人物口径的「其他」分区桶计数。
     */
    fun aggregateTerms(
        level: ExpertIndexLevel,
        filters: List<Map<String, Any>>,
        field: String,
        size: Int,
        script: Map<String, Any>? = null
    ): List<Pair<String, Long>> {
        val query = if (filters.isEmpty()) {
            mapOf("match_all" to emptyMap<String, Any>())
        } else {
            mapOf("bool" to mapOf("filter" to filters))
        }
        val terms = mutableMapOf<String, Any>("field" to field, "size" to size)
        if (script != null) terms["script"] = script
        val requestBody = mapOf(
            "size" to 0,
            "query" to query,
            "aggs" to mapOf("bucket" to mapOf("terms" to terms))
        )
        val response = restTemplate.exchange(
            "${properties.baseUrl}/${expertIndexService.indexName(level)}/_search",
            HttpMethod.POST,
            HttpEntity(activeSearch(requestBody), headers()),
            JsonNode::class.java
        ).body
        // R-10：聚合桶同样只在完整响应上发布；超时/失败分片/缺 body 全部明确失败。
        val body = requireCompleteResponse(response)

        // R-5（V-13）：人物查询消费的聚合必须带必要桶结构；缺 aggregations/bucket/buckets 或桶缺
        // key/doc_count 一律明确不可用，绝不退成「合法空桶/零人」。合法空数组仍返回空。
        val buckets = body.path("aggregations").path("bucket").path("buckets")
        if (!buckets.isArray) {
            throw ExpertSearchUnavailableException("ES 聚合响应缺少必要的 buckets 结构，聚合结果不可用")
        }
        return buckets.map { bucket ->
            if (!bucket.has("key") || !bucket.has("doc_count")) {
                throw ExpertSearchUnavailableException("ES 聚合桶缺少 key/doc_count，聚合结果不可用")
            }
            bucket.path("key").asText() to bucket.path("doc_count").asLong()
        }
    }

    /**
     * R-10：ES 响应完整性闸门。`timed_out`、`_shards.failed > 0`、缺 body/null 都表示
     * 本次遍历不完整 —— 一律抛 [ExpertSearchUnavailableException]（可重试的明确「查询不可用」），
     * 绝不把部分结果当成精确结果发布。`_shards` 缺失按 0 处理（既有测试替身与 `_count`
     * 型响应不带该字段）。
     */
    private fun requireCompleteResponse(response: JsonNode?): JsonNode {
        if (response == null || response.isNull || response.isMissingNode) {
            throw ExpertSearchUnavailableException("ES 查询未返回响应体，查询结果不可用")
        }
        if (response.path("timed_out").asBoolean(false)) {
            throw ExpertSearchUnavailableException("ES 查询超时（timed_out=true），查询结果不可用")
        }
        val failedShards = response.path("_shards").path("failed").asInt(0)
        if (failedShards > 0) {
            throw ExpertSearchUnavailableException(
                "ES 分片失败（_shards.failed=$failedShards），查询结果不可用"
            )
        }
        return response
    }

    /**
     * R-10/V-13：搜索/滚动响应除完整性外，还须带**结构完整**的 `hits` —— `hits` 为对象且
     * `hits.hits` 为数组。缺 `hits`、缺 `hits.hits` 或类型不对都不表示「0 条」：一律明确
     * [ExpertSearchUnavailableException]，绝不把缺失结构读成空页，也不让滚动当成完整遍历结束。
     */
    private fun requireCompleteHitsResponse(response: JsonNode?): JsonNode {
        val body = requireCompleteResponse(response)
        val hits = body.path("hits")
        if (!hits.isObject || !hits.path("hits").isArray) {
            throw ExpertSearchUnavailableException("ES 响应缺少完整的 hits 结构，查询结果不可用")
        }
        return body
    }

    private fun displaySort(level: ExpertIndexLevel, sortBy: String?): List<Map<String, Any>> =
        if (sortBy == "updatedAt") listOf(dateSort("updatedAt")) else sortFields(level)

    private fun sortTokens(hit: JsonNode): List<Any?> {
        val sort = hit.path("sort")
        if (!sort.isArray) return emptyList()
        return sort.map { node ->
            when {
                node.isIntegralNumber -> node.asLong()
                node.isNumber -> node.asDouble()
                node.isNull -> null
                else -> node.asText()
            }
        }
    }
}

/** 06：命中文档及其 ES 排序键（跨分区归并与人物代表成员选择的只读投影）。 */
data class ExpertHitWithSort(val profile: ExpertProfile, val sort: List<Any?>)

/**
 * R-10：ES 查询结果不完整（超时/失败分片/缺 body/遍历无法继续）时的明确「查询不可用」失败。
 * 继承 [IllegalStateException]，与既有全局异常处理（`DiscoveryPersonQueryUnavailableException`）
 * 同口径：绝不据此返回部分数或近似数。调用方（人物只读查询等）直接向上传播。
 */
class ExpertSearchUnavailableException(message: String) : IllegalStateException(message)

data class ExpertSearchResult(
    val experts: List<ExpertProfile>,
    val totalHits: Long
)

data class EmailDomainCount(
    val domain: String,
    val count: Long
)

data class RegionCount(
    val region: String,
    val count: Long
)

data class TagCount(
    val tag: String,
    val count: Long
)

enum class FieldPresenceMode {
    SATISFY_ALL,
    MISSING_ANY
}
