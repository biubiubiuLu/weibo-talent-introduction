package com.weibo.talentintroduction.expert.service

import com.weibo.talentintroduction.campaign.service.ExpertContactArchiveGuard
import com.weibo.talentintroduction.discovery.service.DiscoveryEsRetry

import com.weibo.talentintroduction.expert.domain.DiscoveryIdentity
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.weibo.talentintroduction.campaign.domain.ExpertContact
import com.weibo.talentintroduction.campaign.repository.ExpertContactRepository
import com.weibo.talentintroduction.config.ElasticsearchProperties
import com.weibo.talentintroduction.expert.domain.ExpertApplicationPromotion
import com.weibo.talentintroduction.expert.domain.ExpertClassification
import com.weibo.talentintroduction.expert.domain.ExpertIndexLevel
import com.weibo.talentintroduction.expert.domain.IdentityVerification
import com.weibo.talentintroduction.mail.domain.TriggeredBy
import com.weibo.talentintroduction.task.service.TaskExecutionSummaryProvider
import org.slf4j.LoggerFactory
import org.springframework.http.HttpEntity
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.web.client.HttpClientErrorException
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.client.RestTemplate
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Base64

@Service
class ExpertIndexWriterService(
    private val restTemplate: RestTemplate,
    private val properties: ElasticsearchProperties,
    private val expertIndexService: ExpertIndexService,
    private val objectMapper: ObjectMapper,
    private val expertPromotionAuditService: ExpertPromotionAuditService,
    private val expertContactRepository: ExpertContactRepository,
    private val archiveGuard: ExpertContactArchiveGuard? = null
) {
    private val log = LoggerFactory.getLogger(ExpertIndexWriterService::class.java)
    private val dateFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    companion object {
        /** 分类 bulk 单批上限（I2-2/Task 1）；实际批次大小由 backfill request.batchSize 控制。 */
        const val CLASSIFICATION_BULK_BATCH_CAP = 1000

        /** 失败样本保留上限：统计全部失败，但样本最多保留 100 条（I2-4）。 */
        const val CLASSIFICATION_FAILURE_SAMPLE_CAP = 100

        /** 04（I-2）：允许投影到候选的准入结论（人工批准、历史认可、自动通过）。 */
        val ADMITTED_DECISIONS = setOf("AUTO_PASSED", "MANUAL_APPROVED", "LEGACY_APPROVED")

        private const val DISCOVERY_TAG = "discovered"

        /** I-2：规范邮箱全量命中的单次查询上限；补证全集必须来自这里，不是去重时的 `size=1`。 */
        const val EMAIL_HIT_LIMIT = 100
    }

    fun markApplicationClosed(contact: ExpertContact) {
        if (!contact.applicationIndexed) return
        val applicationIndex = expertIndexService.indexName(ExpertIndexLevel.APPLICATION)
        val orcid = ExpertIdNormalizer.normalize(contact.orcidId)
        val now = LocalDateTime.now().format(dateFormatter)
        try {
            val updateDoc = mapOf(
                "doc" to mapOf(
                    "applicationStatus" to "CLOSED",
                    "currentConversationStatus" to contact.currentStatus,
                    "updatedAt" to now
                )
            )
            val updateUrl = "${properties.baseUrl}/$applicationIndex/_update/$orcid"
            restTemplate.exchange(
                updateUrl,
                HttpMethod.POST,
                HttpEntity(updateDoc, headers()),
                JsonNode::class.java
            )
        } catch (e: Exception) {
            log.warn("Failed to mark application closed for contact {} (orcid={})", contact.id, orcid, e)
        }
    }

    fun syncOperatorStatus(orcidId: String, operatorStatus: String): SingleSyncResult {
        // IP-3: operatorStatus must reach all three layers; follow the
        // ExpertDiscoveryService.updateExpertAcademicFields pattern — skip layers whose
        // document does not exist (HEAD check), then _update by doc id.
        val normalizedOrcidId = ExpertIdNormalizer.normalize(orcidId)
        val now = LocalDateTime.now().format(dateFormatter)
        var updated = 0L
        for (level in listOf(ExpertIndexLevel.RAW, ExpertIndexLevel.CANDIDATE, ExpertIndexLevel.APPLICATION)) {
            if (!documentExistsInIndex(level, normalizedOrcidId)) continue
            try {
                val index = expertIndexService.indexName(level)
                val body: Map<String, Any> = if (operatorStatus == "NOT_CONTACTED") {
                    mapOf(
                        "script" to mapOf(
                            "source" to "if (ctx._source.containsKey('operatorStatus')) { ctx._source.remove('operatorStatus'); ctx._source.updatedAt = params.updatedAt; }",
                            "params" to mapOf("updatedAt" to now)
                        )
                    )
                } else {
                    mapOf(
                        "doc" to mapOf(
                            "operatorStatus" to operatorStatus,
                            "updatedAt" to now
                        )
                    )
                }
                val updateUrl = "${properties.baseUrl}/$index/_update/$normalizedOrcidId"
                val resp = restTemplate.exchange(
                    updateUrl, HttpMethod.POST,
                    HttpEntity(body, headers()),
                    JsonNode::class.java
                ).body
                val result = resp?.path("result")?.asText("")
                if (result == "updated" || result == "noop") {
                    updated++
                }
            } catch (e: Exception) {
                log.warn("Failed to sync operatorStatus for orcid={} in index {}: {}", normalizedOrcidId, level, e.message, e)
                return SingleSyncResult(matched = updated, ok = false, error = e.message)
            }
        }
        if (updated == 0L) {
            log.warn("syncOperatorStatus matched 0 docs across raw/candidate/application for orcid={}", normalizedOrcidId)
        }
        return SingleSyncResult(matched = updated, ok = true)
    }

    fun syncOperatorStatusBatch(updates: List<Pair<String, String>>): BulkSyncResult {
        // IP-3: sync operatorStatus on all three layers (RAW/CANDIDATE/APPLICATION);
        // per layer resolve orcidId → _id and bulk-update, aggregating results.
        val overallResult = BulkSyncResult()
        if (updates.isEmpty()) return overallResult
        val now = LocalDateTime.now().format(dateFormatter)
        for (level in listOf(ExpertIndexLevel.RAW, ExpertIndexLevel.CANDIDATE, ExpertIndexLevel.APPLICATION)) {
            val index = expertIndexService.indexName(level)
            val batches = updates.chunked(500)
            for (batch in batches) {
                try {
                    // Resolve orcidId → _id mapping via terms query
                    val orcidIds = batch.map { ExpertIdNormalizer.normalize(it.first) }.distinct()
                    val idMapping = resolveOrcidToDocIds(index, orcidIds)

                    val bulkBody = batch.joinToString(separator = "\n", postfix = "\n") { (orcidId, operatorStatus) ->
                        val normalizedOrcidId = ExpertIdNormalizer.normalize(orcidId)
                        val docId = idMapping[normalizedOrcidId] ?: return@joinToString ""
                        val meta = mapOf("update" to mapOf("_id" to docId, "_index" to index))
                        val data = if (operatorStatus == "NOT_CONTACTED") {
                            mapOf(
                                "script" to mapOf(
                                    "source" to "if (ctx._source.containsKey('operatorStatus')) { ctx._source.remove('operatorStatus'); ctx._source.updatedAt = params.updatedAt; }",
                                    "params" to mapOf("updatedAt" to now)
                                )
                            )
                        } else {
                            mapOf(
                                "doc" to mapOf(
                                    "operatorStatus" to operatorStatus,
                                    "updatedAt" to now
                                ),
                                "doc_as_upsert" to false
                            )
                        }
                        "${objectMapper.writeValueAsString(meta)}\n${objectMapper.writeValueAsString(data)}"
                    }

                    // Count orcidIds not found in this layer as skipped
                    for ((orcidId, _) in batch) {
                        if (!idMapping.containsKey(ExpertIdNormalizer.normalize(orcidId))) {
                            overallResult.total++
                            overallResult.skipped++
                        }
                    }

                    if (bulkBody.isBlank()) {
                        log.debug("No _id mappings found for batch of {} orcidIds in index {}", batch.size, index)
                        continue
                    }

                    val bulkUrl = "${properties.baseUrl}/_bulk"
                    val bulkHeaders = HttpHeaders().apply {
                        contentType = MediaType.valueOf("application/x-ndjson")
                        set(HttpHeaders.AUTHORIZATION, basicAuthHeader())
                    }
                    val responseNode = restTemplate.exchange(
                        bulkUrl, HttpMethod.POST,
                        HttpEntity(bulkBody, bulkHeaders),
                        JsonNode::class.java
                    ).body
                    if (responseNode != null) {
                        val items = responseNode.path("items")
                        if (items.isArray) {
                            for (item in items) {
                                val updateNode = item.path("update")
                                val status = updateNode.path("status").asInt(200)
                                val docId = updateNode.path("_id").asText("")
                                overallResult.total++
                                if (status in 200..299) {
                                    overallResult.success++
                                } else if (status == 404) {
                                    overallResult.skipped++
                                } else {
                                    overallResult.failure++
                                    val errReason = updateNode.path("error").path("reason").asText("Unknown error")
                                    overallResult.errors.add("docId=$docId error: $errReason")
                                }
                            }
                        } else {
                            overallResult.total += batch.size
                            overallResult.failure += batch.size
                            overallResult.errors.add("Bulk response items path is not an array")
                        }
                    } else {
                        overallResult.total += batch.size
                        overallResult.failure += batch.size
                        overallResult.errors.add("Empty bulk response from ES")
                    }
                } catch (e: Exception) {
                    log.warn("Failed to batch sync operatorStatus for index {}: {}", index, e.message, e)
                    overallResult.total += batch.size
                    overallResult.failure += batch.size
                    overallResult.errors.add("Bulk request failed: ${e.message}")
                }
            }
        }
        return overallResult
    }

    /**
     * 分类批量局部更新的唯一写入口（I2-2，M-4）。
     *
     * 以调用方传入的 [level] 解析唯一目标 index（不跨三层循环，不做 ORCID→docId 二次查询）；
     * 每个 item 按 [ClassificationBulkItem.esDocId] 更新原索引 `_id`，NDJSON data 逐字结构为
     * `{"doc":{"expertClassification":{...}},"doc_as_upsert":false}` —— 只写分类对象，
     * 不写根级 `updatedAt`、不自动创建缺失文档（`doc_as_upsert=false`）、不使用 `_update_by_query`。
     *
     * 返回每项 updated/noop/failure 状态；统计全部失败但只保留最多 100 条失败样本。
     * 整批请求异常（ES 不可达 / bulk 被拒）时本批全部计 failure 并停止后续批次，
     * 通过 [ClassificationBulkResult.wholesaleError] 暴露，由调用方决定是否中止整个任务。
     */
    fun bulkUpdateExpertClassifications(
        level: ExpertIndexLevel,
        updates: List<ClassificationBulkItem>
    ): ClassificationBulkResult {
        val index = expertIndexService.indexName(level)
        val results = mutableListOf<ClassificationBulkItemResult>()
        val failureSamples = mutableListOf<String>()
        var anyMapperError = false
        var wholesaleError: String? = null

        for (batch in updates.chunked(CLASSIFICATION_BULK_BATCH_CAP)) {
            val bulkBody = batch.joinToString(separator = "\n", postfix = "\n") { item ->
                val meta = mapOf("update" to mapOf("_id" to item.esDocId, "_index" to index))
                val data = mapOf(
                    "doc" to mapOf("expertClassification" to classificationNode(item.classification)),
                    "doc_as_upsert" to false
                )
                "${objectMapper.writeValueAsString(meta)}\n${objectMapper.writeValueAsString(data)}"
            }
            try {
                val bulkUrl = "${properties.baseUrl}/_bulk"
                val bulkHeaders = HttpHeaders().apply {
                    contentType = MediaType.valueOf("application/x-ndjson")
                    set(HttpHeaders.AUTHORIZATION, basicAuthHeader())
                }
                val responseNode = restTemplate.exchange(
                    bulkUrl, HttpMethod.POST,
                    HttpEntity(bulkBody, bulkHeaders),
                    JsonNode::class.java
                ).body
                if (responseNode == null) {
                    batch.forEach { item ->
                        recordClassificationFailure(results, failureSamples, item.esDocId, "Empty bulk response from ES")
                    }
                    wholesaleError = "Empty bulk response from ES for index $index"
                    break
                }
                val items = responseNode.path("items")
                if (!items.isArray) {
                    batch.forEach { item ->
                        recordClassificationFailure(results, failureSamples, item.esDocId, "Bulk response items path is not an array")
                    }
                    wholesaleError = "Bulk response items path is not an array for index $index"
                    break
                }
                for ((item, itemNode) in batch.zip(items)) {
                    val updateNode = itemNode.path("update")
                    val status = updateNode.path("status").asInt(200)
                    val resultField = updateNode.path("result").asText("")
                    when {
                        status in 200..299 && resultField == "noop" ->
                            results += ClassificationBulkItemResult(item.esDocId, ClassificationBulkItemStatus.NOOP)

                        status in 200..299 ->
                            results += ClassificationBulkItemResult(item.esDocId, ClassificationBulkItemStatus.UPDATED)

                        else -> {
                            val errorType = updateNode.path("error").path("type").asText("")
                            val errReason = updateNode.path("error").path("reason").asText("Unknown error")
                            if (errorType == "mapper_parsing_exception") {
                                anyMapperError = true
                            }
                            recordClassificationFailure(results, failureSamples, item.esDocId, errReason)
                        }
                    }
                }
            } catch (e: Exception) {
                log.warn("Failed to bulk update expert classifications for index {}: {}", index, e.message, e)
                batch.forEach { item ->
                    recordClassificationFailure(results, failureSamples, item.esDocId, "Bulk request failed: ${e.message}")
                }
                wholesaleError = "Bulk request failed for index $index: ${e.message}"
                break
            }
        }

        val failures = results.count { it.status == ClassificationBulkItemStatus.FAILED }
        return ClassificationBulkResult(
            items = results,
            failureSamples = failureSamples,
            allFailedWithMapperError = results.isNotEmpty() && failures == results.size && anyMapperError,
            wholesaleError = wholesaleError
        )
    }

    /**
     * 前置 mapping 检查（I2-2 立即 FAILED 前提）：确认 [level] 索引已声明
     * `expertClassification.type`（keyword）。缺失/异常 → false，调用方应在扫描前停止。
     */
    fun checkExpertClassificationMapping(level: ExpertIndexLevel): Boolean {
        val index = expertIndexService.indexName(level)
        val url = "${properties.baseUrl}/$index/_mapping"
        return try {
            val response = restTemplate.exchange(
                url, HttpMethod.GET,
                HttpEntity(null, headers()),
                JsonNode::class.java
            ).body ?: return false
            var found = false
            response.fields().forEachRemaining { (_, indexNode) ->
                val type = indexNode.path("mappings")
                    .path("properties")
                    .path("expertClassification")
                    .path("properties")
                    .path("type")
                    .path("type")
                    .asText()
                if (type == "keyword") {
                    found = true
                }
            }
            found
        } catch (e: Exception) {
            log.warn("Failed to check expertClassification mapping for index {}", index, e)
            false
        }
    }

    fun classificationNode(classification: ExpertClassification): JsonNode =
        objectMapper.createObjectNode().apply {
            put("type", classification.type.name)
            put("productionScore", classification.productionScore)
            put("researchScore", classification.researchScore)
            putArray("positiveEvidence").apply { classification.positiveEvidence.forEach { add(it) } }
            putArray("negativeEvidence").apply { classification.negativeEvidence.forEach { add(it) } }
            put("version", classification.version)
            put("sourceFingerprint", classification.sourceFingerprint)
            put("classifiedAt", classification.classifiedAt.format(dateFormatter))
        }

    private fun recordClassificationFailure(
        results: MutableList<ClassificationBulkItemResult>,
        failureSamples: MutableList<String>,
        esDocId: String,
        reason: String
    ) {
        results += ClassificationBulkItemResult(esDocId, ClassificationBulkItemStatus.FAILED, reason)
        if (failureSamples.size < CLASSIFICATION_FAILURE_SAMPLE_CAP) {
            failureSamples.add("docId=$esDocId error: $reason")
        }
    }

    private fun resolveOrcidToDocIds(index: String, orcidIds: List<String>): Map<String, String> {
        if (orcidIds.isEmpty()) return emptyMap()
        val searchBody = mapOf(
            "size" to orcidIds.size,
            "_source" to listOf("orcidId"),
            "query" to mapOf("terms" to mapOf("orcidId" to orcidIds))
        )
        return try {
            val resp = restTemplate.exchange(
                "${properties.baseUrl}/$index/_search",
                HttpMethod.POST,
                HttpEntity(searchBody, headers()),
                JsonNode::class.java
            ).body
            val hits = resp?.path("hits")?.path("hits") ?: return emptyMap()
            val result = mutableMapOf<String, String>()
            for (hit in hits) {
                val hitOrcid = hit.path("_source").path("orcidId").asText(null) ?: continue
                val docId = hit.path("_id").asText(null) ?: continue
                result[hitOrcid] = docId
            }
            result
        } catch (e: Exception) {
            log.warn("Failed to resolve orcidId → _id mapping: {}", e.message)
            emptyMap()
        }
    }

    @org.springframework.transaction.annotation.Transactional
    fun promoteToApplication(
        orcid: String,
        contact: ExpertContact,
        firstReplyAt: Instant,
        sourceInboundId: Long? = null,
        triggeredBy: String = TriggeredBy.SYSTEM,
        operatorName: String? = null
    ): Boolean {
        if (archiveGuard?.lockIdentityIsActive(orcid) == false) return false
        val audit = expertPromotionAuditService.create(contact, orcid, sourceInboundId, triggeredBy, operatorName)
        val normalizedOrcid = ExpertIdNormalizer.normalize(orcid)
        val candidateIndex = expertIndexService.indexName(ExpertIndexLevel.CANDIDATE)
        val applicationIndex = expertIndexService.indexName(ExpertIndexLevel.APPLICATION)

        val getUrl = "${properties.baseUrl}/$candidateIndex/_doc/$normalizedOrcid"
        val candidateResponse = try {
            restTemplate.exchange(
                getUrl,
                HttpMethod.GET,
                HttpEntity(null, headers()),
                JsonNode::class.java
            ).body
        } catch (e: Exception) {
            expertPromotionAuditService.markFailed(audit, e.message ?: "Failed to read candidate index")
            return false
        }

        val source = candidateResponse?.path("_source") ?: run {
            expertPromotionAuditService.markFailed(audit, "Candidate index document has no _source")
            return false
        }

        val now = LocalDateTime.now().format(dateFormatter)
        val firstReplyStr = firstReplyAt
            .let { LocalDateTime.ofInstant(it, ZoneId.systemDefault()).format(dateFormatter) }

        val doc = objectMapper.createObjectNode().apply {
            source.fields().forEachRemaining { (key, value) ->
                val copy: JsonNode = value.deepCopy()
                replace(key, copy)
            }
            put("currentConversationStatus", contact.currentStatus)
            put("applicationStatus", "ACTIVE")
            put("autoReplyEnabled", contact.autoReplyEnabled)
            put("firstReplyAt", firstReplyStr)
            put("lastReplyAt", firstReplyStr)
            put("expertContactId", contact.id ?: -1)
            put("campaignId", contact.campaignId)
            put("promotionSource", "INBOUND_REPLY")
            put("applicationPromotedAt", now)
            put("updatedAt", now)
        }

        val putUrl = "${properties.baseUrl}/$applicationIndex/_doc/$normalizedOrcid" +
            if (source.path("identityVerification").isObject) "?op_type=create" else ""
        return try {
            restTemplate.exchange(
                putUrl,
                HttpMethod.PUT,
                HttpEntity(toStringMap(doc), headers()),
                JsonNode::class.java
            )
            val removedFromCandidate = removeFromCandidateIndex(normalizedOrcid)
            if (!removedFromCandidate) {
                expertPromotionAuditService.markFailed(audit, "Failed to remove candidate index document after application promotion")
                return false
            }
            expertPromotionAuditService.markSuccess(audit)
            true
        } catch (e: Exception) {
            expertPromotionAuditService.markFailed(audit, e.message ?: "Failed to write application index")
            throw e
        }
    }

    fun retryFailedPromotion(promotionId: Long): ExpertApplicationPromotion {
        val promotion = expertPromotionAuditService.requireById(promotionId)
        require(promotion.promotionStatus == "FAILED") { "Only FAILED promotions can be retried" }
        val contact = expertContactRepository.findById(promotion.expertContactId)
            .orElseThrow { error("Expert contact not found: ${promotion.expertContactId}") }
        val firstReplyAt = contact.firstReplyAt ?: LocalDateTime.now()
        promoteToApplication(
            orcid = promotion.orcidId,
            contact = contact,
            firstReplyAt = firstReplyAt.toInstant(ZoneId.systemDefault().rules.getOffset(firstReplyAt)),
            sourceInboundId = promotion.sourceInboundId,
            triggeredBy = promotion.triggeredBy,
            operatorName = promotion.operatorName
        )
        return expertPromotionAuditService
            .findLatestByContactAndStatus(promotion.expertContactId, "SUCCESS")
            ?: expertPromotionAuditService
                .findLatestByContactAndStatus(promotion.expertContactId, "FAILED")
            ?: promotion
    }

    fun syncApplicationStatus(contact: ExpertContact, intent: String? = null) {
        val applicationIndex = expertIndexService.indexName(ExpertIndexLevel.APPLICATION)
        val orcid = ExpertIdNormalizer.normalize(contact.orcidId)
        val now = LocalDateTime.now().format(dateFormatter)

        try {
            val updates = mutableMapOf(
                "currentConversationStatus" to contact.currentStatus,
                "autoReplyEnabled" to contact.autoReplyEnabled,
                "updatedAt" to now
            )
            if (intent != null) {
                updates["latestInboundIntent"] = intent
            }
            if (contact.lastReplyAt != null) {
                updates["lastReplyAt"] = contact.lastReplyAt.format(dateFormatter)
            }

            val updateDoc = mapOf("doc" to updates)

            val updateUrl = "${properties.baseUrl}/$applicationIndex/_update/$orcid"
            restTemplate.exchange(
                updateUrl,
                HttpMethod.POST,
                HttpEntity(updateDoc, headers()),
                JsonNode::class.java
            )
        } catch (e: Exception) {
            log.warn("Failed to sync application status for contact {} (orcid={})", contact.id, orcid, e)
        }
    }

    @org.springframework.transaction.annotation.Transactional
    fun promoteToCandidate(orcid: String, contact: ExpertContact): Boolean {
        if (archiveGuard?.lockIdentityIsActive(orcid) == false) return false
        val normalizedOrcid = ExpertIdNormalizer.normalize(orcid)
        val rawIndex = expertIndexService.indexName(ExpertIndexLevel.RAW)
        val candidateIndex = expertIndexService.indexName(ExpertIndexLevel.CANDIDATE)

        val getUrl = "${properties.baseUrl}/$rawIndex/_doc/$normalizedOrcid"
        val rawResponse = try {
            restTemplate.exchange(
                getUrl,
                HttpMethod.GET,
                HttpEntity(null, headers()),
                JsonNode::class.java
            ).body
        } catch (e: Exception) {
            log.warn("Failed to get raw expert profile from {} for orcid={}", rawIndex, orcid, e)
            return false
        }

        val source = rawResponse?.path("_source") ?: return false
        val now = LocalDateTime.now().format(dateFormatter)

        val doc = objectMapper.createObjectNode().apply {
            source.fields().forEachRemaining { (key, value) ->
                val copy: JsonNode = value.deepCopy()
                replace(key, copy)
            }
            put("candidateValidatedAt", now)
            put("updatedAt", now)
        }

        val putUrl = "${properties.baseUrl}/$candidateIndex/_doc/$normalizedOrcid" +
            if (source.path("identityVerification").isObject) "?op_type=create" else ""
        try {
            restTemplate.exchange(
                putUrl,
                HttpMethod.PUT,
                HttpEntity(toStringMap(doc), headers()),
                JsonNode::class.java
            )
            return true
        } catch (e: Exception) {
            log.warn("Failed to PUT candidate profile to {} for orcid={}", candidateIndex, orcid, e)
            return false
        }
    }

    fun removeFromCandidateIndex(esDocId: String): Boolean {
        val candidateIndex = expertIndexService.indexName(ExpertIndexLevel.CANDIDATE)
        val deleteUrl = "${properties.baseUrl}/$candidateIndex/_doc/$esDocId"
        return try {
            restTemplate.exchange(
                deleteUrl,
                HttpMethod.DELETE,
                HttpEntity(null, headers()),
                JsonNode::class.java
            )
            true
        } catch (e: HttpClientErrorException) {
            if (e.statusCode == HttpStatus.NOT_FOUND) {
                log.warn("Candidate doc not found for esDocId={}, DELETE returned 404", esDocId)
                false
            } else {
                log.warn("Failed to remove esDocId={} from candidate index (HTTP {}): {}", esDocId, e.statusCode, e.message)
                false
            }
        } catch (e: Exception) {
            log.warn("Failed to remove esDocId={} from candidate index", esDocId, e)
            false
        }
    }

    @org.springframework.transaction.annotation.Transactional
    fun indexToRaw(orcid: String, profile: Map<String, Any?>): Boolean {
        if (archiveGuard?.lockIdentityIsActive(orcid, profile["orcidId"]?.toString().orEmpty()) == false) return false
        val normalizedOrcid = ExpertIdNormalizer.normalize(orcid)
        val rawIndex = expertIndexService.indexName(ExpertIndexLevel.RAW)
        val putUrl = "${properties.baseUrl}/$rawIndex/_doc/$normalizedOrcid" +
            if (DiscoveryIdentity.isDiscoveryMap(profile)) "?op_type=create" else ""
        return try {
            val request = { restTemplate.exchange(putUrl, HttpMethod.PUT, HttpEntity(profile, headers()), JsonNode::class.java) }
            if (DiscoveryIdentity.isDiscoveryMap(profile)) DiscoveryEsRetry.execute("RAW_CREATE", request)
            else request()
            true
        } catch (e: Exception) {
            log.warn("Failed to index orcid={} to raw index", orcid, e)
            false
        }
    }

    fun documentExistsInIndex(indexLevel: ExpertIndexLevel, esDocId: String): Boolean {
        val index = expertIndexService.indexName(indexLevel)
        val headUrl = "${properties.baseUrl}/$index/_doc/$esDocId"
        return try {
            restTemplate.exchange(
                headUrl,
                HttpMethod.HEAD,
                HttpEntity(null, headers()),
                Void::class.java
            )
            true
        } catch (e: HttpClientErrorException) {
            if (e.statusCode == HttpStatus.NOT_FOUND) false else throw e
        }
    }

    fun addTag(docId: String, tag: String, level: ExpertIndexLevel): Boolean {
        val index = expertIndexService.indexName(level)
        val script = mapOf(
            "script" to mapOf(
                "source" to "if (ctx._source.tags == null) ctx._source.tags = []; if (!ctx._source.tags.contains(params.tag)) ctx._source.tags.add(params.tag)",
                "params" to mapOf("tag" to tag)
            )
        )
        val url = "${properties.baseUrl}/$index/_update/$docId"
        return try {
            restTemplate.exchange(url, HttpMethod.POST, HttpEntity(script, headers()), JsonNode::class.java)
            true
        } catch (e: Exception) {
            log.warn("Failed to add tag '{}' to {} in {}: {}", tag, docId, level, e.message)
            false
        }
    }

    fun removeTag(docId: String, tag: String, level: ExpertIndexLevel): Boolean {
        val index = expertIndexService.indexName(level)
        val script = mapOf(
            "script" to mapOf(
                "source" to "if (ctx._source.tags != null) ctx._source.tags.removeIf(t -> t == params.tag)",
                "params" to mapOf("tag" to tag)
            )
        )
        val url = "${properties.baseUrl}/$index/_update/$docId"
        return try {
            restTemplate.exchange(url, HttpMethod.POST, HttpEntity(script, headers()), JsonNode::class.java)
            true
        } catch (e: Exception) {
            log.warn("Failed to remove tag '{}' from {} in {}: {}", tag, docId, level, e.message)
            false
        }
    }

    fun readRawDocument(docId: String): Map<String, Any?>? {
        val rawIndex = expertIndexService.indexName(ExpertIndexLevel.RAW)
        val getUrl = "${properties.baseUrl}/$rawIndex/_doc/$docId"
        return try {
            val response = restTemplate.exchange(
                getUrl,
                HttpMethod.GET,
                HttpEntity(null, headers()),
                JsonNode::class.java
            ).body
            val source = response?.path("_source")
            if (source == null || source.isMissingNode) null
            else toStringMap(source)
        } catch (e: Exception) {
            log.warn("Failed to read raw document for esDocId={}", docId, e)
            null
        }
    }

    data class DiscoverySnapshot(val source: Map<String, Any?>, val seqNo: Long, val primaryTerm: Long)

    /** Provider evidence only, CAS against the exact email-bearing source; never creates a document. */
    fun writeEmailRoutingIfVersionMatches(level: ExpertIndexLevel, docId: String,
        snapshot: DiscoverySnapshot, routing: com.weibo.talentintroduction.expert.domain.EmailRouting): Boolean {
        require(com.weibo.talentintroduction.expert.domain.EmailRouting.domainOf(snapshot.source["email"] as? String) == routing.domain)
        val index = expertIndexService.indexName(level)
        val response = restTemplate.exchange(
            "${properties.baseUrl}/$index/_update/$docId?if_seq_no=${snapshot.seqNo}&if_primary_term=${snapshot.primaryTerm}&refresh=wait_for",
            HttpMethod.POST, HttpEntity(mapOf("doc" to mapOf(
                "emailRouting" to routing,
                "tags" to routing.withRoutingTag((snapshot.source["tags"] as? List<*>)?.filterIsInstance<String>().orEmpty())
            )), headers()), JsonNode::class.java
        ).body
        return response?.path("result")?.asText() in setOf("updated", "noop")
    }

    /** Country enrichment only: CAS, no upsert, no identity/qualification/operations writes. */
    fun writeDiscoveryCountryIfVersionMatches(level: ExpertIndexLevel, docId: String,
        snapshot: DiscoverySnapshot, country: String, institutionEvidence: String?): Boolean {
        require((snapshot.source["country"] as? String).isNullOrBlank())
        require(country.matches(Regex("[A-Z]{2}")))
        val patch = linkedMapOf<String, Any?>("country" to country)
        if (institutionEvidence != null) patch["institutionEvidence"] = institutionEvidence
        val index = expertIndexService.indexName(level)
        return try {
            val response = DiscoveryEsRetry.execute("COUNTRY_CAS") { restTemplate.exchange(
                "${properties.baseUrl}/$index/_update/$docId?if_seq_no=${snapshot.seqNo}&if_primary_term=${snapshot.primaryTerm}",
                HttpMethod.POST, HttpEntity(mapOf("doc" to patch), headers()), JsonNode::class.java) }.body
            response?.path("result")?.asText() == "updated"
        } catch (_: Exception) { false }
    }

    /** Unlike readRawDocument, a transport failure is never mistaken for missing RAW. */
    fun readDiscoveryDocument(level: ExpertIndexLevel, docId: String): DiscoverySnapshot? {
        val index = expertIndexService.indexName(level)
        val response = try {
            DiscoveryEsRetry.execute("DISCOVERY_GET") { restTemplate.exchange(
                "${properties.baseUrl}/$index/_doc/$docId", HttpMethod.GET,
                HttpEntity(null, headers()), JsonNode::class.java
            ) }.body ?: error("Empty ES GET response for $level/$docId")
        } catch (e: HttpClientErrorException) {
            if (e.statusCode == HttpStatus.NOT_FOUND) return null
            throw e
        }
        val source = response.path("_source")
        require(source.isObject && response.path("_seq_no").isIntegralNumber &&
            response.path("_primary_term").isIntegralNumber) { "Incomplete ES snapshot for $level/$docId" }
        return DiscoverySnapshot(toStringMap(source), response.path("_seq_no").asLong(), response.path("_primary_term").asLong())
    }

    /**
     * I-2：按规范邮箱查询三层**全量**命中（不是去重用的 `size=1`）。补证前必须据此确认
     * 「该邮箱只对应唯一业务 `_id`」：原 `size=1` 去重结果只能用于发现重复，不能作为修复全集。
     *
     * 传输/解析失败**抛出**，绝不返回空表 —— 调用方必须能区分「没有命中」与「查询失败」。
     */
    fun findDiscoveryHitsByEmail(email: String): List<DiscoveryEmailHit> {
        val levels = ExpertIndexLevel.values()
        val indices = levels.joinToString(",") { expertIndexService.indexName(it) }
        val levelByIndex = levels.associateBy { expertIndexService.indexName(it) }
        val query = mapOf(
            "query" to mapOf("term" to mapOf("email" to DiscoveryIdentity.normalizedEmail(email))),
            "size" to EMAIL_HIT_LIMIT,
            "_source" to listOf(
                "email", "givenNames", "familyNames", "identityVerification",
                "externalIds", "emailSource", "tags", "orcidId"
            )
        )
        val response = DiscoveryEsRetry.execute("IDENTITY_EMAIL_SEARCH") { restTemplate.exchange(
            "${properties.baseUrl}/$indices/_search?ignore_unavailable=true",
            HttpMethod.POST, HttpEntity(query, headers()), JsonNode::class.java
        ) }.body ?: error("Empty ES _search response for email lookup")
        // R-4（V-28）：唯一性用途的搜索必须确认**正常完整结束** —— timeout / failed shard / 缺必要结构
        // 一律不可用，绝不从一个可见 hit 推断「唯一 doc」后写 proof。
        if (response.isNull || response.isMissingNode) {
            throw IllegalStateException("ES email lookup returned no usable body")
        }
        if (response.path("timed_out").asBoolean(false)) {
            throw IllegalStateException("ES email lookup timed out")
        }
        val failedShards = response.path("_shards").path("failed").asInt(0)
        if (failedShards > 0) {
            throw IllegalStateException("ES email lookup had $failedShards failed shard(s)")
        }
        val hits = response.path("hits").path("hits")
        require(hits.isArray) { "Malformed ES _search response for email lookup" }
        return hits.map { hit ->
            val id = hit.path("_id").asText().takeIf { it.isNotBlank() }
                ?: error("ES email lookup hit without _id")
            val level = levelByIndex[hit.path("_index").asText()]
                ?: error("ES email lookup hit with unknown _index")
            val source = hit.path("_source")
            require(source.isObject) { "ES email lookup hit without _source" }
            DiscoveryEmailHit(id, level, toStringMap(source))
        }
    }

    private fun sameDiscoveryIdentity(raw: Map<String, Any?>, candidate: Map<String, Any?>): Boolean =
        listOf("orcidId", "email", "givenNames", "familyNames", "externalIds", "identityVerification")
            .all { raw[it] == candidate[it] }
    fun discoveryProfile(docId: String, source: Map<String, Any?>): com.weibo.talentintroduction.expert.domain.ExpertProfile {
        fun text(key: String) = source[key] as? String
        fun number(key: String) = (source[key] as? Number)?.toInt()
        fun strings(key: String) = (source[key] as? List<*>)?.filterIsInstance<String>()
        return com.weibo.talentintroduction.expert.domain.ExpertProfile(
            esDocId = docId, orcidId = text("orcidId").orEmpty(), email = text("email"),
            givenNames = text("givenNames"), familyNames = text("familyNames"), country = text("country"),
            keyword = text("keyword"), employment = text("employment"), age = number("age"),
            degree = text("degree"), nationality = text("nationality"), hIndex = number("hIndex"),
            citationCount = number("citationCount"), lastPublicationYear = number("lastPublicationYear"),
            researchFields = text("researchFields"), disciplineCategory = text("disciplineCategory"),
            institution = text("institution"), emailSource = text("emailSource"),
            emailVerifiedLevel = number("emailVerifiedLevel"), dataSource = text("dataSource"),
            externalIds = source["externalIds"]?.let { objectMapper.writeValueAsString(it) },
            worksCount = number("worksCount"), tags = strings("tags"), updatedAt = text("updatedAt"),
            recentWorkTitles = strings("recentWorkTitles"),
            patentTitles = strings("patentTitles"), enrichedAt = text("enrichedAt"),
            enrichmentSource = text("enrichmentSource"), institutionType = text("institutionType"),
            identityVerification = source["identityVerification"]?.let {
                DiscoveryIdentity.read(objectMapper.valueToTree(it))
            }, researchFieldIds = strings("researchFieldIds"),
            // 02（I-1/I-3）：完整 profile 读取必须带上发送门禁依赖的证据与资格键；
            // 旧文档没有这两个键 → null（不是合格），不在本方法做任何 ES 写。
            institutionEvidence = text("institutionEvidence"), filterResult = text("filterResult"),
            emailRouting = com.weibo.talentintroduction.expert.domain.EmailRouting.read(
                objectMapper.valueToTree(source["emailRouting"]), text("email")),
            disciplineProfile = com.weibo.talentintroduction.expert.domain.ExpertDisciplineProfile.read(
                source["disciplineProfile"]?.let { objectMapper.valueToTree(it) })
        )
    }


    /**
     * CAS both writes; an unchanged RAW identity and factual snapshot is a prerequisite to removing
     * a candidate replica. Missing RAW or ambiguous GET/UPDATE/DELETE is retryable, never success.
     */
    fun reconcileDiscoveryCandidate(
        docId: String, snapshot: DiscoverySnapshot, classification: ExpertClassification,
        reasons: List<String>, preserveApplication: Boolean = false
    ): Boolean {
        val rawIndex = expertIndexService.indexName(ExpertIndexLevel.RAW)
        val candidateIndex = expertIndexService.indexName(ExpertIndexLevel.CANDIDATE)
        val current = readDiscoveryDocument(ExpertIndexLevel.RAW, docId) ?: return false
        if (current != snapshot || !DiscoveryIdentity.isDiscoveryMap(current.source) ||
            !DiscoveryIdentity.allowedMap(current.source)) return false
        val candidate = if (preserveApplication) null else readDiscoveryDocument(ExpertIndexLevel.CANDIDATE, docId)
        if (candidate != null && !sameDiscoveryIdentity(current.source, candidate.source)) return false
        val qualification = mapOf(
            "filterResult" to if (reasons.isEmpty()) "PASSED" else "REJECTED",
            "filterRejectReason" to reasons.takeIf { it.isNotEmpty() }?.joinToString("; "),
            "expertClassification" to classificationNode(classification)
        )
        val update = restTemplate.exchange(
            "${properties.baseUrl}/$rawIndex/_update/$docId?if_seq_no=${snapshot.seqNo}&if_primary_term=${snapshot.primaryTerm}",
            HttpMethod.POST, HttpEntity(mapOf("doc" to qualification), headers()), JsonNode::class.java
        ).body ?: return false
        // A previous attempt may have patched RAW before candidate deletion failed.
        if (update.path("result").asText() !in setOf("updated", "noop")) return false
        val stableRaw = readDiscoveryDocument(ExpertIndexLevel.RAW, docId) ?: return false
        if (stableRaw.seqNo != update.path("_seq_no").asLong(-1) ||
            stableRaw.primaryTerm != update.path("_primary_term").asLong(-1) ||
            !sameDiscoveryIdentity(snapshot.source, stableRaw.source)) return false
        if (preserveApplication) return true
        if (reasons.isEmpty()) {
            if (candidate != null) return true // never overwrite operator-owned candidate fields
            val candidateDoc = stableRaw.source.toMutableMap().apply {
                put("candidateValidatedAt", LocalDateTime.now().format(dateFormatter))
                put("tags", ((this["tags"] as? List<*>)?.filterIsInstance<String>().orEmpty() + "auto_promoted").distinct())
            }
            return writeCandidateDocument(docId, candidateDoc)
        }
        if (candidate == null) return true
        return try {
            restTemplate.exchange(
                "${properties.baseUrl}/$candidateIndex/_doc/$docId?if_seq_no=${candidate.seqNo}&if_primary_term=${candidate.primaryTerm}",
                HttpMethod.DELETE, HttpEntity(null, headers()), JsonNode::class.java
            )
            true
        } catch (e: HttpClientErrorException) {
            if (e.statusCode == HttpStatus.NOT_FOUND) true else throw e
        }
    }

    /**
     * 04（I-2）：RAW-only 准入通过后的候选投影结果。区分「真的创建」「已存在/已进有效层（不覆盖）」
     * 「身份冲突（同一 `_id` 却是别人）」「未准入」「源缺失」「写入失败」；调用方据此把失败单独记
     * `CANDIDATE_SYNC_FAILED`，绝不把失败当成功。
     */
    enum class DiscoveryCandidateProjection {
        PROJECTED,
        ALREADY_PRESENT,
        APPLICATION_PRESENT,
        IDENTITY_CONFLICT,
        NOT_ADMITTED,
        SOURCE_MISSING,
        WRITE_FAILED
    }

    /**
     * 04（I-2）：人工批准与自动晋升共用的发现候选投影接缝。
     *
     * 以**真实 `_id`**（[docId]）和调用方手里的 RAW 源快照 [source] 执行 create：
     * 有效层已存在时不反向复制候选；候选已存在时不覆盖任何运营字段；`op_type=create` 的 409
     * 只有复读身份一致才算「已存在」，否则身份冲突。**绝不**写 `filterResult`/`identityVerification`/
     * 机构/国家来伪装自动通过 —— 正文逐字来自 RAW 源。
     */
    @org.springframework.transaction.annotation.Transactional
    fun projectDiscoveryCandidate(
        docId: String,
        source: Map<String, Any?>,
        decision: String
    ): DiscoveryCandidateProjection {
        if (archiveGuard?.lockIdentityIsActive(docId, source["orcidId"]?.toString().orEmpty()) == false) return DiscoveryCandidateProjection.NOT_ADMITTED
        if (docId.isBlank()) return DiscoveryCandidateProjection.SOURCE_MISSING
        if (decision !in ADMITTED_DECISIONS) return DiscoveryCandidateProjection.NOT_ADMITTED
        if (source.isEmpty()) return DiscoveryCandidateProjection.SOURCE_MISSING

        val alreadyApplied = try {
            DiscoveryEsRetry.execute("DISCOVERY_APPLICATION_EXISTS") { documentExistsInIndex(ExpertIndexLevel.APPLICATION, docId) }
        } catch (e: Exception) {
            log.warn("Failed to check APPLICATION existence for esDocId={} during projection", docId, e)
            return DiscoveryCandidateProjection.WRITE_FAILED
        }
        if (alreadyApplied) return DiscoveryCandidateProjection.APPLICATION_PRESENT

        val candidate = try {
            readDiscoveryDocument(ExpertIndexLevel.CANDIDATE, docId)
        } catch (e: Exception) {
            log.warn("Failed to read CANDIDATE for esDocId={} during projection", docId, e)
            return DiscoveryCandidateProjection.WRITE_FAILED
        }
        if (candidate != null) {
            return if (sameDiscoveryIdentity(source, candidate.source)) {
                DiscoveryCandidateProjection.ALREADY_PRESENT
            } else {
                DiscoveryCandidateProjection.IDENTITY_CONFLICT
            }
        }

        val now = LocalDateTime.now().format(dateFormatter)
        val candidateDoc = source.toMutableMap().apply {
            put("candidateValidatedAt", now)
            put("updatedAt", now)
            val existingTags = (get("tags") as? List<*>)?.filterIsInstance<String>().orEmpty()
            put("tags", (existingTags + DISCOVERY_TAG).distinct())
        }
        val candidateIndex = expertIndexService.indexName(ExpertIndexLevel.CANDIDATE)
        val putUrl = "${properties.baseUrl}/$candidateIndex/_doc/$docId?op_type=create"
        return try {
            DiscoveryEsRetry.execute("CANDIDATE_CREATE") {
                restTemplate.exchange(putUrl, HttpMethod.PUT, HttpEntity(candidateDoc, headers()), JsonNode::class.java)
            }
            DiscoveryCandidateProjection.PROJECTED
        } catch (e: HttpClientErrorException) {
            if (e.statusCode == HttpStatus.CONFLICT) {
                val raced = try {
                    readDiscoveryDocument(ExpertIndexLevel.CANDIDATE, docId)
                } catch (_: Exception) {
                    null
                }
                if (raced != null && sameDiscoveryIdentity(source, raced.source)) {
                    DiscoveryCandidateProjection.ALREADY_PRESENT
                } else {
                    DiscoveryCandidateProjection.IDENTITY_CONFLICT
                }
            } else {
                log.warn("Failed to project candidate for esDocId={} (HTTP {})", docId, e.statusCode)
                DiscoveryCandidateProjection.WRITE_FAILED
            }
        } catch (e: Exception) {
            log.warn("Failed to project candidate for esDocId={}", docId, e)
            DiscoveryCandidateProjection.WRITE_FAILED
        }
    }

    @org.springframework.transaction.annotation.Transactional
    fun writeCandidateDocument(docId: String, doc: Map<String, Any?>): Boolean {
        if (archiveGuard?.lockIdentityIsActive(docId, doc["orcidId"]?.toString().orEmpty()) == false) return false
        val candidateIndex = expertIndexService.indexName(ExpertIndexLevel.CANDIDATE)
        val putUrl = "${properties.baseUrl}/$candidateIndex/_doc/$docId" +
            if (doc["identityVerification"] != null) "?op_type=create" else ""
        return try {
            restTemplate.exchange(
                putUrl,
                HttpMethod.PUT,
                HttpEntity(doc, headers()),
                JsonNode::class.java
            )
            true
        } catch (e: Exception) {
            log.warn("Failed to write candidate document for esDocId={}", docId, e)
            false
        }
    }

    /**
     * I-2/I-3：只写 `identityVerification` 的条件补丁 —— 带 `if_seq_no/if_primary_term`，
     * 其他字段（运营状态、学术事实、姓名、邮箱、作者编号）逐字不动；缺层由调用方跳过，绝不创建。
     *
     * 409（版本被并发改动）单独回报，调用方**不得**用旧快照盲目重试（不自动覆盖另一人的并发改动）。
     */
    fun writeIdentityProofIfVersionMatches(
        level: ExpertIndexLevel,
        docId: String,
        seqNo: Long,
        primaryTerm: Long,
        proof: IdentityVerification
    ): IdentityProofWriteResult {
        val index = expertIndexService.indexName(level)
        val url = "${properties.baseUrl}/$index/_update/$docId?if_seq_no=$seqNo&if_primary_term=$primaryTerm"
        val body = mapOf("doc" to mapOf("identityVerification" to proof))
        return try {
            val response = DiscoveryEsRetry.execute("IDENTITY_PROOF_CAS") { restTemplate.exchange(
                url, HttpMethod.POST, HttpEntity(body, headers()), JsonNode::class.java
            ) }.body ?: return IdentityProofWriteResult.FAILED
            if (response.path("result").asText() == "updated") IdentityProofWriteResult.UPDATED
            else IdentityProofWriteResult.FAILED
        } catch (e: HttpClientErrorException) {
            when (e.statusCode) {
                HttpStatus.CONFLICT -> IdentityProofWriteResult.VERSION_CONFLICT
                HttpStatus.NOT_FOUND -> IdentityProofWriteResult.MISSING
                else -> {
                    log.warn("Failed to write identity proof for {} in {} (HTTP {})", docId, level, e.statusCode)
                    IdentityProofWriteResult.FAILED
                }
            }
        } catch (e: Exception) {
            log.warn("Failed to write identity proof for {} in {}", docId, level, e)
            IdentityProofWriteResult.FAILED
        }
    }

    /**
     * 02（I-2）：受限「填空姓名 + proof」条件补丁 —— 只补调用方确认**为空**的姓名字段
     * （`null` = 不写该字段，已填姓名逐字不覆盖），并写入身份凭证；带 `if_seq_no/if_primary_term`，
     * 邮箱/作者编号/学术/运营字段一律不动。缺层（404）与 409 语义与
     * [writeIdentityProofIfVersionMatches] 一致：绝不创建缺层，也绝不用旧快照盲目重试。
     */
    fun writeDiscoveryNameAndProofIfVersionMatches(
        level: ExpertIndexLevel,
        docId: String,
        seqNo: Long,
        primaryTerm: Long,
        givenNames: String?,
        familyNames: String?,
        proof: IdentityVerification
    ): IdentityProofWriteResult {
        val doc = linkedMapOf<String, Any?>("identityVerification" to proof)
        givenNames?.let { doc["givenNames"] = it }
        familyNames?.let { doc["familyNames"] = it }
        val index = expertIndexService.indexName(level)
        val url = "${properties.baseUrl}/$index/_update/$docId?if_seq_no=$seqNo&if_primary_term=$primaryTerm"
        return try {
            val response = DiscoveryEsRetry.execute("NAME_PROOF_CAS") { restTemplate.exchange(
                url, HttpMethod.POST, HttpEntity(mapOf("doc" to doc), headers()), JsonNode::class.java
            ) }.body ?: return IdentityProofWriteResult.FAILED
            if (response.path("result").asText() == "updated") IdentityProofWriteResult.UPDATED
            else IdentityProofWriteResult.FAILED
        } catch (e: HttpClientErrorException) {
            when (e.statusCode) {
                HttpStatus.CONFLICT -> IdentityProofWriteResult.VERSION_CONFLICT
                HttpStatus.NOT_FOUND -> IdentityProofWriteResult.MISSING
                else -> {
                    log.warn("Failed to write name/proof for {} in {} (HTTP {})", docId, level, e.statusCode)
                    IdentityProofWriteResult.FAILED
                }
            }
        } catch (e: Exception) {
            log.warn("Failed to write name/proof for {} in {}", docId, level, e)
            IdentityProofWriteResult.FAILED
        }
    }

    fun demoteToRaw(orcid: String, contact: ExpertContact): Boolean {
        val normalizedOrcid = ExpertIdNormalizer.normalize(orcid)
        val candidateIndex = expertIndexService.indexName(ExpertIndexLevel.CANDIDATE)
        val applicationIndex = expertIndexService.indexName(ExpertIndexLevel.APPLICATION)

        val deleteBody = mapOf("query" to mapOf("term" to mapOf("orcidId" to normalizedOrcid)))
        val deleteCandidateUrl = "${properties.baseUrl}/$candidateIndex/_delete_by_query"
        val deleteApplicationUrl = "${properties.baseUrl}/$applicationIndex/_delete_by_query"

        var deleted = 0L
        try {
            val resp = restTemplate.exchange(
                deleteCandidateUrl, HttpMethod.POST,
                HttpEntity(deleteBody, headers()),
                JsonNode::class.java
            ).body
            val candidateDeleted = resp?.path("deleted")?.asLong(0) ?: 0
            deleted += candidateDeleted
            if (candidateDeleted > 0) {
                log.info("Demoted orcid={}: {} docs deleted from candidate index", orcid, candidateDeleted)
            }
        } catch (e: Exception) {
            log.warn("Failed to delete orcid={} from candidate index via _delete_by_query", orcid, e)
        }

        try {
            val resp = restTemplate.exchange(
                deleteApplicationUrl, HttpMethod.POST,
                HttpEntity(deleteBody, headers()),
                JsonNode::class.java
            ).body
            val appDeleted = resp?.path("deleted")?.asLong(0) ?: 0
            deleted += appDeleted
            if (appDeleted > 0) {
                log.info("Demoted orcid={}: {} docs deleted from application index", orcid, appDeleted)
            }
        } catch (e: Exception) {
            log.warn("Failed to delete orcid={} from application index via _delete_by_query", orcid, e)
        }

        return deleted >= 1
    }

    private fun toStringMap(node: JsonNode): Map<String, Any?> {
        val result = linkedMapOf<String, Any?>()
        node.fields().forEachRemaining { (key, value) ->
            result[key] = toAny(value)
        }
        return result
    }

    private fun toAny(node: JsonNode): Any? = when {
        node.isNull -> null
        node.isBoolean -> node.asBoolean()
        node.isInt -> node.asInt()
        node.isLong -> node.asLong()
        node.isDouble -> node.asDouble()
        node.isTextual -> node.asText()
        node.isArray -> node.map { toAny(it) }
        node.isObject -> toStringMap(node)
        else -> node.asText()
    }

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

}

/** I-2：规范邮箱全量命中里的一条 —— 真实业务 `_id` 及所在层与源快照。 */
data class DiscoveryEmailHit(
    val docId: String,
    val level: ExpertIndexLevel,
    val source: Map<String, Any?>
)

/** I-2/I-3：按版本条件仅写 proof 的结果；[VERSION_CONFLICT] 绝不允许用旧快照盲目重试。 */
sealed class IdentityProofWriteResult {
    object UPDATED : IdentityProofWriteResult()
    /** 目标层已不存在（404）—— 视为缺层，绝不创建。 */
    object MISSING : IdentityProofWriteResult()
    object VERSION_CONFLICT : IdentityProofWriteResult()
    object FAILED : IdentityProofWriteResult()
}

data class SingleSyncResult(
    val matched: Long,
    val ok: Boolean,
    val error: String? = null
)

data class BulkSyncResult(
    var total: Int = 0,
    var success: Int = 0,
    var failure: Int = 0,
    var skipped: Int = 0,
    val errors: MutableList<String> = mutableListOf()
) : TaskExecutionSummaryProvider {
    override val taskSuccessCount: Int get() = success
    override val taskFailureCount: Int get() = failure
    override val taskFinalStatus: String?
        get() = when {
            failure > 0 && success > 0 -> "PARTIAL_SUCCESS"
            failure > 0 -> "FAILED"
            else -> "SUCCESS"
        }
}

/** 分类 bulk 更新单项（I2-2）：只含 esDocId + 分类对象。 */
data class ClassificationBulkItem(
    val esDocId: String,
    val classification: ExpertClassification
)

enum class ClassificationBulkItemStatus { UPDATED, NOOP, FAILED }

/** 分类 bulk 单项结果（I2-4）：保留每项 updated/noop/failure 状态。 */
data class ClassificationBulkItemResult(
    val esDocId: String,
    val status: ClassificationBulkItemStatus,
    val error: String? = null
)

/**
 * 分类 bulk 汇总结果（I2-4/I2-6）。
 * 统计全部失败（[failure]），样本 [failureSamples] 最多 100 条；
 * [allFailedWithMapperError] 供调用方在首批全失败且均为 mapper_parsing_exception 时立即 FAILED；
 * [wholesaleError] 非空表示整批请求异常（ES 不可达/被拒），调用方应停止整个扫描任务。
 */
data class ClassificationBulkResult(
    val items: List<ClassificationBulkItemResult>,
    val failureSamples: List<String>,
    val allFailedWithMapperError: Boolean,
    val wholesaleError: String? = null
) {
    val updated: Int get() = items.count { it.status == ClassificationBulkItemStatus.UPDATED }
    val noop: Int get() = items.count { it.status == ClassificationBulkItemStatus.NOOP }
    val failure: Int get() = items.count { it.status == ClassificationBulkItemStatus.FAILED }
}
