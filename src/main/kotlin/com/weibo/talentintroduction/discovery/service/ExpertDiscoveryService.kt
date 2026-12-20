package com.weibo.talentintroduction.discovery.service

import com.weibo.talentintroduction.campaign.service.ExpertContactArchiveGuard
import com.weibo.talentintroduction.discovery.domain.PaperReprocessFailure

import com.weibo.talentintroduction.expert.domain.DiscoveryIdentity
import com.fasterxml.jackson.databind.ObjectMapper
import com.weibo.talentintroduction.config.ElasticsearchProperties
import com.weibo.talentintroduction.config.EuropePmcProperties
import com.weibo.talentintroduction.config.ExpertDiscoveryProperties
import com.weibo.talentintroduction.config.FulltextRequestGate
import com.weibo.talentintroduction.config.OpenAlexBudgetDeferredException
import com.weibo.talentintroduction.config.OpenAlexProperties
import com.weibo.talentintroduction.config.PIPELINE_PAGE_SIZE
import com.weibo.talentintroduction.config.PolicyTimeSource
import com.weibo.talentintroduction.config.RequestKind
import com.weibo.talentintroduction.discovery.domain.AuthorEmail
import com.weibo.talentintroduction.discovery.domain.DiscoveryResult
import com.weibo.talentintroduction.discovery.domain.DiscoveryStats
import com.weibo.talentintroduction.discovery.domain.DiscoveryTerminalStatus
import com.weibo.talentintroduction.discovery.domain.EmailExtractionOutcome
import com.weibo.talentintroduction.discovery.domain.ExpertAcademicEnrichmentJob
import com.weibo.talentintroduction.discovery.domain.PaperMetadata
import com.weibo.talentintroduction.discovery.domain.PaperSearchCriteria
import com.weibo.talentintroduction.discovery.domain.PaperSearchResult
import com.weibo.talentintroduction.discovery.domain.SourceRequestFailure
import com.weibo.talentintroduction.discovery.domain.SourceRetryState
import com.weibo.talentintroduction.discovery.domain.SourceStats
import com.weibo.talentintroduction.discovery.domain.SourceUnit
import com.weibo.talentintroduction.discovery.domain.SubjectScopeCatalog
import com.weibo.talentintroduction.discovery.domain.VerificationState
import com.weibo.talentintroduction.expert.domain.ExpertIndexLevel
import com.weibo.talentintroduction.expert.domain.ExpertProfile
import com.weibo.talentintroduction.expert.domain.EligibilityResult
import com.weibo.talentintroduction.task.service.TaskExecutionSummaryProvider
import com.weibo.talentintroduction.task.service.TaskProgress
import com.weibo.talentintroduction.task.service.TaskProgressStore
import com.weibo.talentintroduction.expert.service.CandidateEligibilityService
import com.weibo.talentintroduction.expert.service.EmailValidationService
import com.weibo.talentintroduction.expert.service.ExpertIdGenerator
import com.weibo.talentintroduction.expert.service.ExpertIndexService
import com.weibo.talentintroduction.expert.service.ExpertIndexWriterService
import com.weibo.talentintroduction.expert.service.ExpertClassificationService
import com.weibo.talentintroduction.expert.service.ExpertSearchService
import com.weibo.talentintroduction.expert.service.ExpertRevalidationService
import com.weibo.talentintroduction.expert.service.PromotionOutcome
import com.weibo.talentintroduction.discovery.domain.DiscoverySourceCursor
import com.weibo.talentintroduction.discovery.domain.resolvedFulltextObtained
import com.weibo.talentintroduction.discovery.repository.DiscoverySourceCursorRepository
import com.weibo.talentintroduction.discovery.repository.ExpertAcademicEnrichmentJobRepository
import com.weibo.talentintroduction.discovery.repository.QueueIdentityQuality
import com.weibo.talentintroduction.discovery.repository.QueueItemUnit
import com.weibo.talentintroduction.discovery.sample.DiscoverySampleCapture
import com.weibo.talentintroduction.discovery.sample.DiscoverySampleContext
import com.weibo.talentintroduction.discovery.sample.DiscoverySampleEntry
import com.weibo.talentintroduction.discovery.archive.DiscoveryPaperArchiveCapture
import com.weibo.talentintroduction.discovery.archive.PaperArchiveBlockedException
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.http.HttpEntity
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.stereotype.Service
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.HttpStatusCodeException
import org.springframework.web.client.RestTemplate
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLProtocolException
import java.util.concurrent.ThreadLocalRandom
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

@Service
class ExpertDiscoveryService(
    private val europePmc: EuropePmcDataSource,
    private val openAlexProvider: ObjectProvider<OpenAlexDataSource>,
    private val crossrefProvider: ObjectProvider<CrossrefDataSource>,
    private val arxivProvider: ObjectProvider<ArxivDataSource>,
    private val pmcOaProvider: ObjectProvider<PmcOaDataSource>,
    private val orcidProvider: ObjectProvider<OrcidDataSource>,
    private val coreProvider: ObjectProvider<CoreDataSource>,
    private val emailValidationService: EmailValidationService,
    private val eligibilityService: CandidateEligibilityService,
    private val expertIndexWriterService: ExpertIndexWriterService,
    private val expertIndexService: ExpertIndexService,
    private val revalidationService: ExpertRevalidationService,
    private val expertSearchService: ExpertSearchService,
    private val expertClassificationService: ExpertClassificationService,
    private val restTemplate: RestTemplate,
    private val esProperties: ElasticsearchProperties,
    private val discoveryProperties: ExpertDiscoveryProperties,
    private val openAlexProperties: OpenAlexProperties,
    private val objectMapper: ObjectMapper,
    private val progressStore: TaskProgressStore,
    private val cursorRepository: DiscoverySourceCursorRepository,
    /**
     * I-1（08）：补全任务的唯一入队入口（07 的存储）；发现只在 RAW 写成功后经它幂等入队，
     * 也由本 service 的批次核心领取到期任务。c8 不直接读写任务表。
     */
    private val enrichmentJobService: ExpertAcademicEnrichmentJobService,
    /**
     * R-3（V-3）：只给 [hasDueEnrichmentJobs] 的**只读**到期探针用 —— 不改任何列、不写进度日志。
     * 任务生命周期仍只经 [enrichmentJobService]（领取/终态/CAS）写入。
     */
    private val enrichmentJobRepository: ExpertAcademicEnrichmentJobRepository,
    @Qualifier("discoveryFetchExecutor")
    private val discoveryFetchExecutor: Executor,
    private val europePmcProperties: EuropePmcProperties,
    /**
     * I-1：可注入的时间/等待接缝。deadline 比较、延迟恢复的安排时刻与实际等待必须共用同一 clock，
     * 否则「计划 30 秒后回访」在测试里无法证明。生产使用 [PolicyTimeSource.SYSTEM]（默认值），
     * 既有构造调用逐字兼容。
     */
    private val timeSource: PolicyTimeSource = PolicyTimeSource.SYSTEM,
    /**
     * 04（I-1/I-2）：RAW 落库成功后的统一准入与候选投影接缝。为空（历史单测/未装配）时
     * 不伪造结论、不晋升，按 [ADMISSION_SERVICE_UNAVAILABLE] 计入过滤；生产恒由 Spring 注入。
     */
    private val discoveryReviewService: DiscoveryReviewService? = null,
    /**
     * 01（I-1/I-2/I-3）：重复命中的同身份补证协调器。为空（历史单测/未装配）时保持原行为：
     * 只按匹配 `_id` 补建补全任务，不写 proof；生产恒由 Spring 注入。
     */
    private val identityRepairService: DiscoveryIdentityRepairService? = null,
    /**
     * 05（I-1/I-2/I-3）：发现事实持久化后的统一人物登记刷新接缝。为空（历史单测/未装配）时保持
     * 原行为：只写 ES 事实、不建立人物关系；生产恒由 Spring 注入。
     */
    private val personRegistrationService: DiscoveryPersonRegistrationService? = null,
    private val verificationRegistration: DiscoveryVerificationRegistrationService? = null,
    private val sampleCapture: DiscoverySampleCapture? = null,
    private val archiveCapture: DiscoveryPaperArchiveCapture? = null,
    private val archiveGuard: ExpertContactArchiveGuard? = null
) {
    private val log = LoggerFactory.getLogger(ExpertDiscoveryService::class.java)
    private val dateFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    /** I-5：运营端展示用的时区（计划重试时间按北京时间显示，存储仍是 ISO-8601 UTC）。 */
    private val displayZone = ZoneId.of("Asia/Shanghai")

    /**
     * I-4（08）：最近一批自动/待补批次补全的逐源计数（入队/成功/待补/未匹配）。
     * 只是 `/enrich/stats` 的进程内观测值，任务生命周期的唯一事实仍是 expert_academic_enrichment_job。
     */
    private val lastEnrichmentBatch = java.util.concurrent.atomic.AtomicReference<AutoEnrichmentBatchResult?>(null)

    /**
     * 游标会在两次运行之间失效（例如 ES/搜索服务端 scroll context）因而不得持久化的来源。
     *
     * DP-4：CORE 已不在此集合内 —— c4 通过 [DiscoveryCheckpointCodec] 为它持久化稳定的 offset
     * envelope。该扩展点保留为显式接缝，且必须保持 CORE 不被重新加入。
     */
    private val nonPersistableCursorSources: Set<String> = emptySet()

    /**
     * I-2: 只读本次查询条件对应的 v2 key。旧条件写下的历史行（裸 source_name）不会被挪用，
     * 继续留在表中作备份；行存在但值不是本版本 envelope 时同样按「无检查点」处理。
     */
    private fun loadSourceCheckpoint(sourceName: String, criteria: PaperSearchCriteria): SourceCheckpoint {
        if (sourceName in nonPersistableCursorSources) return SourceCheckpoint.EMPTY
        val key = DiscoveryCheckpointCodec.sourceKey(sourceName, criteria)
        val stored = try {
            cursorRepository.findBySourceName(key)?.cursorValue
        } catch (e: Exception) {
            log.warn("Failed to load checkpoint for {} ({}): {}", sourceName, key, e.message)
            return SourceCheckpoint.EMPTY
        }
        if (stored == null) return SourceCheckpoint.EMPTY
        val decoded = DiscoveryCheckpointCodec.decode(stored)
        if (decoded == null) {
            log.warn(
                "[{}] 检查点 {} 的值不是 {} envelope，按无检查点处理（旧值保留作备份）",
                sourceName, key, DiscoveryCheckpointCodec.QUERY_VERSION
            )
            return SourceCheckpoint.EMPTY
        }
        return decoded
    }

    /**
     * I-1/I-2: 在安全边界写入检查点。[papersDelta] 是本次调用新增的处理量，累计进
     * `papers_processed_total`（该列只是计数，绝不用于反推恢复位置）。
     */
    private fun persistSourceCheckpoint(
        sourceName: String,
        criteria: PaperSearchCriteria,
        resumeCursor: String?,
        exhausted: Boolean,
        papersDelta: Int
    ) {
        if (sourceName in nonPersistableCursorSources) return
        val key = DiscoveryCheckpointCodec.sourceKey(sourceName, criteria)
        val cursorValue = DiscoveryCheckpointCodec.encode(resumeCursor, exhausted)
        try {
            val now = LocalDateTime.now()
            val existing = cursorRepository.findBySourceName(key)
            val entity = if (existing != null) {
                existing.copy(
                    cursorValue = cursorValue,
                    papersProcessedTotal = existing.papersProcessedTotal + papersDelta,
                    lastRunAt = now,
                    updatedAt = now
                )
            } else {
                DiscoverySourceCursor(
                    sourceName = key,
                    cursorValue = cursorValue,
                    papersProcessedTotal = papersDelta.toLong(),
                    lastRunAt = now,
                    updatedAt = now
                )
            }
            cursorRepository.save(entity)
            log.info(
                "[{}] 检查点已保存: key={}, state={}, cursor={}, 本次新增处理 {}",
                sourceName, key, if (exhausted) CheckpointState.EXHAUSTED else CheckpointState.ACTIVE,
                resumeCursor?.take(30) ?: "null", papersDelta
            )
        } catch (e: Exception) {
            log.warn("Failed to save checkpoint for {} ({}): {}", sourceName, key, e.message)
        }
    }

    private fun recordTerminalSourceFailure(sourceStats: SourceStats, reason: String) {
        sourceStats.failureReasons.merge(reason, 1) { a, b -> a + b }
        sourceStats.sourceFailureCount++
    }

    /**
     * I-1（08）：去重结果必须携带**匹配文档的真实 `_id`** —— 重放/重复发现时要按它补建缺失的补全任务
     * （[DedupResult.Exists]），绝不用新论文派生的邮箱/姓名/主键去改写已入库专家身份。
     * [DedupResult.Exists.docId] 只在索引响应里确实带回 `_id` 时非空；读不到时只统计重复、不补建任务。
     */
    private sealed class DedupResult {
        /** RAW 已有该身份：`docId` = 匹配文档的真实 `_id`。 */
        data class Exists(val docId: String?, val source: com.fasterxml.jackson.databind.JsonNode? = null) : DedupResult()

        object NotFound : DedupResult()
        data class Error(val retryable: Boolean) : DedupResult()
    }

    private fun snapshotErrors(stats: DiscoveryStats): List<String> {
        return stats.errors.asSequence().map { it.take(500) }.take(100).toList()
    }

    private fun snapshotFailureReasons(sourceStats: SourceStats): Map<String, Int> {
        return sourceStats.failureReasons.entries.sortedByDescending { it.value }.take(20)
            .associate { it.key to it.value }
    }

    private fun snapshotFilterReasons(sourceStats: SourceStats): Map<String, Int> {
        return sourceStats.filterReasons.entries.sortedByDescending { it.value }.take(20)
            .associate { it.key to it.value }
    }

    private fun snapshotRejectReasons(sourceStats: SourceStats): Map<String, Int> {
        val snapshot = HashMap(sourceStats.failureReasons)
        sourceStats.filterReasons.forEach { (reason, count) -> snapshot[reason] = count }
        if (sourceStats.emailsRejected > 0) snapshot["EMAIL_INVALID"] = sourceStats.emailsRejected
        if (sourceStats.duplicates > 0) snapshot["DUPLICATE"] = sourceStats.duplicates
        if (sourceStats.dedupErrors > 0) snapshot["DEDUP_ERROR"] = sourceStats.dedupErrors
        if (sourceStats.rawWriteFailed > 0) snapshot["RAW_WRITE_FAILED"] = sourceStats.rawWriteFailed
        return snapshot
    }

    private fun computeBatchRejectReasons(before: Map<String, Int>, after: Map<String, Int>): Map<String, Int>? {
        val delta = mutableMapOf<String, Int>()
        for ((key, afterCount) in after) {
            val diff = afterCount - before.getOrDefault(key, 0)
            if (diff > 0) delta[key] = diff
        }
        return delta.ifEmpty { null }
    }

    private fun buildBySourceDetails(stats: DiscoveryStats): Map<String, Any> {
        val bySource = mutableMapOf<String, Any>()
        stats.bySource.forEach { (name, ss) ->
            bySource[name] = mapOf(
                "extractionMethod" to ss.extractionMethod,
                "papersSearched" to ss.papersSearched,
                "papersSkippedNoId" to ss.papersSkippedNoId,
                "fulltextAttempted" to ss.fulltextAttempted,
                "fulltextObtained" to ss.fulltextObtained,
                "pdfDownloadFailed" to ss.pdfDownloadFailed,
                "pdfParseFailed" to ss.pdfParseFailed,
                "noEmailInFulltext" to ss.noEmailInFulltext,
                "authorsExtracted" to ss.authorsExtracted,
                "emailsValid" to ss.emailsValid,
                "emailsRejected" to ss.emailsRejected,
                "duplicates" to ss.duplicates,
                "dedupErrors" to ss.dedupErrors,
                "lastFailure" to ss.lastFailure,
                "indexed" to ss.indexed,
                "rawWriteFailed" to ss.rawWriteFailed,
                "promoted" to ss.promoted,
                "promotionFailed" to ss.promotionFailed,
                "filtered" to ss.filtered,
                "filterReasons" to snapshotFilterReasons(ss),
                "failureReasons" to snapshotFailureReasons(ss),
                "elapsedMs" to ss.elapsedMs,
                "apiRequests" to ss.apiRequests,
                "pendingWork" to ss.pendingWork,
                "sourceFailureCount" to ss.sourceFailureCount,
                "stopReason" to (ss.stopReason ?: ""),
                "runBudget" to ss.runBudget,
                "unit" to ss.unit.name,
                // I-5：唯一的重试观察对象（等待中的轮次/计划时间/原因），随 details_json/result_summary 序列化。
                "retry" to (ss.retry?.let { retry ->
                    mapOf(
                        "round" to retry.round,
                        "maxRounds" to retry.maxRounds,
                        "nextRetryAt" to retry.nextRetryAt,
                        "reason" to retry.reason
                    )
                } ?: emptyMap<String, Any?>())
            )
        }
        return bySource
    }

    private fun buildSummaryText(stats: DiscoveryStats, totalElapsed: Long, terminalStatus: String): String {
        val sourceSummaries = stats.bySource.map { (name, ss) ->
            "$name 收录 ${ss.indexed}/晋升 ${ss.promoted}"
        }.joinToString(", ")
        // I-4: 源终止失败与按专家计的失败分开说明，不把重试或整源失败算成失败专家数。
        val sourceFailureSegment = if (stats.sourceFailures > 0) {
            " | 源终止失败 ${stats.sourceFailures}/${stats.attemptedSources} 个来源(不计入专家失败)"
        } else {
            ""
        }
        val retrySegment = retryWaitSegment(stats)
        val headline = if (terminalStatus == SUMMARY_STATUS_RUNNING) {
            "发现任务进行中"
        } else {
            "发现任务完成[$terminalStatus]: 总耗时 ${totalElapsed}ms"
        }
        return "$headline | 各平台: $sourceSummaries | " +
            "合计: ${processedCountsSegment(stats)}, 收录 ${stats.indexed}, 晋升 ${stats.promoted}" +
            "$sourceFailureSegment$retrySegment"
    }

    /**
     * I-5：仍在等待延迟恢复的来源必须在 summaryText 里看得见（「不是穷尽，也不是失败」）。
     * 真正开始/取消/超时/结束时 [SourceRetryState.nextRetryAt] 被清空，这一段自然消失。
     */
    private fun retryWaitSegment(stats: DiscoveryStats): String {
        val waiting = stats.bySource.mapNotNull { (name, sourceStats) ->
            val retry = sourceStats.retry ?: return@mapNotNull null
            val nextRetryAt = retry.nextRetryAt ?: return@mapNotNull null
            "$name 等待恢复 ${retry.round}/${retry.maxRounds}（原因 ${retry.reason}），" +
                "计划重试时间 ${displayTime(nextRetryAt)}（北京时间）"
        }
        return if (waiting.isEmpty()) "" else " | 待恢复: ${waiting.joinToString("; ")}"
    }

    /** I-5: 存储用 ISO-8601 UTC，展示转运营端时区（北京时间）。 */
    private fun displayTime(isoUtc: String): String =
        Instant.parse(isoUtc).atZone(displayZone).format(dateFormatter)

    /**
     * c9（I-1）：`papersSearched` 对 ORCID 的历史语义是「记录数」，不能与论文混称。这里按
     * [SourceUnit] 把两者分列；没有 ORCID 记录时输出与改动前逐字相同。
     */
    private fun processedCountsSegment(stats: DiscoveryStats): String {
        val paperTotal = stats.bySource.values.filter { it.unit == SourceUnit.PAPER }.sumOf { it.papersSearched }
        val recordTotal = stats.bySource.values.filter { it.unit == SourceUnit.RECORD }.sumOf { it.papersSearched }
        return if (recordTotal > 0) "论文 $paperTotal, ORCID 记录 $recordTotal" else "论文 $paperTotal"
    }

    private fun buildProgressDetails(stats: DiscoveryStats, sourceName: String? = null, method: String? = null): Map<String, Any> {
        val details = mutableMapOf<String, Any>(
            "indexed" to stats.indexed,
            "promoted" to stats.promoted,
            "bySource" to buildBySourceDetails(stats)
        )
        if (sourceName != null) details["currentSource"] = sourceName
        if (method != null) details["currentMethod"] = method
        // I-5：运行中的详情同样带 summaryText —— 等待提示必须随进度一起（并经晋升读投影）保留下来。
        // 终态更新会在其后覆盖为带真实终态与耗时的版本，不覆盖论文/收录/晋升信息。
        details["summaryText"] = buildSummaryText(stats, 0L, SUMMARY_STATUS_RUNNING)
        DiscoveryTrafficMeter.currentSession()?.let { details["traffic"] = it.snapshot() }
        return details
    }

    private fun resolveEnabledSources(criteria: PaperSearchCriteria): List<AcademicDataSource> {
        val sources = mutableListOf<AcademicDataSource>()
        fun add(provider: () -> AcademicDataSource?, name: String) {
            val src = provider()
            // I4-3: 学科范围排除是「本次不参与」的运行时过滤 —— 六行注册全部保留，
            // 其他 scope 或手动指定 sources 时仍可使用被排除源。
            if (src != null && (criteria.sources.isEmpty() || criteria.sources.contains(name))
                && name !in SubjectScopeCatalog.excludedSources(criteria.subjectScope)) {
                sources.add(src)
            }
        }
        // I4-4: EuropePmcDataSource 是七源中唯一无 @ConditionalOnProperty 的（裸 @Service），
        // 故必须在此显式读 enabled，否则 EUROPE_PMC_ENABLED=false 对定时发现（sources 为空）无效。
        if (europePmcProperties.enabled) add({ europePmc }, europePmc.sourceName)
        add({ pmcOaProvider.getIfAvailable() }, "PMC_OA")
        add({ openAlexProvider.getIfAvailable() }, "OPENALEX")
        add({ crossrefProvider.getIfAvailable() }, "CROSSREF")
        add({ coreProvider.getIfAvailable() }, "CORE")
        add({ arxivProvider.getIfAvailable() }, "ARXIV")
        return sources
    }

    /** Execution identity is supplied by the task owner, never by the mutable progress slot. */
    fun discover(
        criteria: PaperSearchCriteria,
        triggeredBy: String,
        executionId: Long?,
        includeRawScan: Boolean = discoveryProperties.includeRawScan
    ): DiscoveryResult {
        try {
            ensureArchiveCapacity(executionId, resolveEnabledSources(criteria).map { it.sourceName })
        } catch (e: PaperArchiveBlockedException) {
            val cancelled = e.code == "ARCHIVE_CLEANUP_CANCELLED"
            progressStore.update("EXPERT_DISCOVERY", TaskProgress("EXPERT_DISCOVERY",
                if (cancelled) "CANCELLED" else "FAILED", 0, 0, 0, e.message,
                details = progressStore.peek("EXPERT_DISCOVERY")?.takeIf { it.executionId == executionId }?.details), executionId)
            if (cancelled) return DiscoveryResult(triggeredBy, DiscoveryStats(), wasCancelled = true, summaryText = "原文清理已取消，本页未消费")
            throw e
        }
        val deadline = timeSource.now().plus(discoveryProperties.timeBudget)
        return DiscoveryEsRetry.withContext(timeSource, { requestStop(deadline) != null }) {
            discoverWithEsRetry(criteria, triggeredBy, executionId, includeRawScan, deadline)
        }
    }

    fun ensureArchiveCapacity(executionId: Long?, sources: Collection<String>, checkContinue: () -> Unit = {}) {
        archiveCapture?.ensureCapacity(executionId, sources, checkContinue)
    }

    private fun discoverWithEsRetry(
        criteria: PaperSearchCriteria, triggeredBy: String, executionId: Long?,
        includeRawScan: Boolean, deadline: Instant
    ): DiscoveryResult {
        val stats = DiscoveryStats()
        val trafficSession = DiscoveryTrafficMeter.newSession()
        val execId = executionId
        val sources = resolveEnabledSources(criteria)
        // I-1（09）：启动校验 —— 全局 cap 必须覆盖各启用来源的基础份额，否则直接报配置错误，
        // 不静默饿死后来源，也不把 0 当成无限量。
        validateRunQuota(sources, criteria)
        // I-3（09）：运行级 deadline。请求前与每页内检查，到点按 TIME_BUDGET 停止并保留进入页的检查点。
        val startTime = System.currentTimeMillis()
        // I-3: 结果与进度共用的终态；仅在正常路径赋值（异常路径由 catch 记录 FAILED 后重抛）。
        var terminalStatusOfRun = DiscoveryTerminalStatus.SUCCESS

        log.info("发现任务启动: 启用平台=${sources.map { it.sourceName }}, 关键词=${criteria.keywords}, " +
            "年份=${criteria.publicationYearFrom}-${criteria.publicationYearTo}, " +
            "全局限额: 论文 ${discoveryProperties.maxPapersPerRun} / 作者 ${discoveryProperties.maxAuthorsPerRun}, " +
            "时间预算 ${discoveryProperties.timeBudget}")
        val verification = verificationRegistration?.begin(execId, criteria) ?: DiscoveryVerificationExecution(execId)

        try {
            progressStore.update("EXPERT_DISCOVERY", TaskProgress(
                taskType = "EXPERT_DISCOVERY", status = "RUNNING",
                batchNumber = 0, processedCount = 0, totalCount = 0,
                message = "正在加载数据源配置..."
            ), execId)

            if (includeRawScan) {
                progressStore.update("EXPERT_DISCOVERY", TaskProgress(
                    taskType = "EXPERT_DISCOVERY", status = "RUNNING",
                    batchNumber = 0, processedCount = 0, totalCount = 0,
                    message = "正在扫描 RAW 索引并晋升..."
                ), execId)
                log.info("开始执行 RAW 晋升扫描与邮箱补全...")
                runRawScan()
            }

            // I-1：本轮内存中的待恢复项（不落库、不起后台线程）；跨重启的续跑仍走既有持久化检查点。
            val deferredRecoveries = LinkedHashMap<String, DeferredSourceRecovery>()

            for ((index, source) in sources.withIndex()) {
                if (progressStore.isCancelled("EXPERT_DISCOVERY")) break
                stats.refreshGlobalCounts()
                if (stats.totalAuthors >= discoveryProperties.maxAuthorsPerRun) break
                if (papersUsedForGlobalCap(stats) >= discoveryProperties.maxPapersPerRun) break

                // I-2: 先给每个后来源留一页基础份额，再按来源顺序分配本源的运行额度；
                // 已穷尽/失效来源没用掉的份额自然留在全局剩余里给后来源复用。
                val runQuota = allocateSourceQuota(sources, index, criteria.pageSize, papersUsedForGlobalCap(stats))
                val outcome = DiscoveryTrafficMeter.measure(
                    trafficSession, source.sourceName, DiscoveryTrafficMeter.Category.METADATA
                ) { discoverFromSource(source, criteria, stats, runQuota, deadline, verification) }
                log.info("[{}] 本次运行结束: stopReason={}, exhausted={}, resumeCursor={}",
                    source.sourceName, outcome.stopReason, outcome.exhausted,
                    outcome.resumeCursor?.take(50) ?: "null")
                // I-1：先让各来源（含 ORCID）处理一页，再按到期时间轮转续页与失败恢复。
                outcome.retry?.let { pending ->
                    val deferred = DeferredSourceRecovery(source.sourceName, pending) { resume ->
                        discoverFromSource(source, criteria, stats, runQuota, deadline, verification, resume)
                    }
                    deferredRecoveries[source.sourceName] = deferred
                    stats.refreshGlobalCounts()
                    if (pending.reason != "PAGE_CONTINUATION")
                        writeRetryEvent(stats, deferred, retryWaitMessage(deferred), execId)
                }
            }

            DiscoveryTrafficMeter.measure(trafficSession, "ORCID", DiscoveryTrafficMeter.Category.METADATA) {
                discoverFromOrcid(criteria, stats, deadline, verification)?.retry?.let { pending ->
                    val deferred = DeferredSourceRecovery("ORCID", pending) { resume ->
                        requireNotNull(discoverFromOrcid(criteria, stats, deadline, verification, resume))
                    }
                    deferredRecoveries["ORCID"] = deferred
                    if (pending.reason != "PAGE_CONTINUATION")
                        writeRetryEvent(stats, deferred, retryWaitMessage(deferred), execId)
                }
            }
            // I-1/I-2：其他来源已经耗过的等待时间就是等待时间，回访时不重复睡；这里也可能因取消/超时
            // 而一个请求都不发（保留游标并给真实停止原因）。
            consumeDeferredRecoveries(deferredRecoveries, criteria, stats, deadline, trafficSession, execId, verification)
            // I-5：本轮结束时清空「仍待执行」的计划时间；轮次与原因保留用于审计。
            clearRetryWait(stats)
            stats.refreshGlobalCounts()

            val totalElapsed = System.currentTimeMillis() - startTime
            val wasCancelled = progressStore.isCancelled("EXPERT_DISCOVERY")
            // I-3: 结果与进度共用同一个终态决策函数。
            terminalStatusOfRun = DiscoveryTerminalStatus.decide(
                cancelled = wasCancelled,
                attemptedSources = stats.attemptedSources,
                failedSources = stats.failedSources,
                pendingWork = stats.pendingSources > 0
            )
            val details = buildProgressDetails(stats).toMutableMap()
            details["traffic"] = trafficSession.snapshot()
            details["terminalStatus"] = terminalStatusOfRun
            details["summaryText"] = buildSummaryText(stats, totalElapsed, terminalStatusOfRun)

            if (wasCancelled) {
                log.info("发现任务取消: 论文=${stats.totalPapers}, 收录=${stats.indexed}, 晋升=${stats.promoted}")
                progressStore.update("EXPERT_DISCOVERY", TaskProgress(
                    taskType = "EXPERT_DISCOVERY",
                    status = DiscoveryTerminalStatus.toProgressStatus(terminalStatusOfRun),
                    batchNumber = -1, processedCount = stats.totalPapers.toLong(),
                    totalCount = stats.totalPapers.toLong(),
                    message = buildProgressMessage(terminalStatusOfRun, stats),
                    details = details, errors = snapshotErrors(stats)
                ), execId)
                return DiscoveryResult(triggeredBy, stats, wasCancelled = true,
                    summaryText = details["summaryText"] as String, traffic = trafficSession.snapshot())
            }

            val totalValidEmails = stats.bySource.values.sumOf { it.emailsValid }
            val sourceSummaries = stats.bySource.map { (name, ss) -> "$name 收录 ${ss.indexed}/晋升 ${ss.promoted}" }.joinToString(", ")
            log.info("发现任务完成[$terminalStatusOfRun]: 总耗时 ${totalElapsed}ms | 各平台: $sourceSummaries | " +
                "合计: 论文 ${stats.totalPapers}, 作者候选 ${stats.totalAuthors}, " +
                "邮箱有效 $totalValidEmails (无效 ${stats.emailRejected}), 收录 ${stats.indexed}, 晋升 ${stats.promoted}, " +
                "源终止失败 ${stats.sourceFailures}, 待续跑来源 ${stats.pendingSources}")
            trafficSession.snapshot().let { traffic ->
                log.info("发现任务下载量: 总计={} 字节, 元数据={} 字节, 全文={} 字节, 额外排空={} 字节, 超限下载={} 次/{} 字节, 来源={}, 站点={}",
                    traffic.totalBytes, traffic.metadataBytes, traffic.fulltextBytes,
                    traffic.discardedBytes, traffic.oversizedDownloads, traffic.oversizedBytes,
                    traffic.bySource, traffic.byHost)
            }

            progressStore.update("EXPERT_DISCOVERY", TaskProgress(
                taskType = "EXPERT_DISCOVERY",
                status = DiscoveryTerminalStatus.toProgressStatus(terminalStatusOfRun),
                batchNumber = -1, processedCount = stats.totalPapers.toLong(),
                totalCount = stats.totalPapers.toLong(),
                message = buildProgressMessage(terminalStatusOfRun, stats),
                details = details, errors = snapshotErrors(stats)
            ), execId)
        } catch (e: Exception) {
            if (e is PaperArchiveBlockedException && e.code == "ARCHIVE_CLEANUP_CANCELLED") {
                terminalStatusOfRun = DiscoveryTerminalStatus.CANCELLED
                clearRetryWait(stats)
                progressStore.update("EXPERT_DISCOVERY", TaskProgress("EXPERT_DISCOVERY", "CANCELLED", -1,
                    stats.totalPapers.toLong(), 0, "原文清理已取消，本页未消费",
                    details = progressStore.peek("EXPERT_DISCOVERY")?.takeIf { it.executionId == execId }?.details), execId)
            } else {
                stats.refreshGlobalCounts()
                // I-5：异常结束同样清空「仍待执行」的计划时间，避免页面一直显示已过期的等待。
                clearRetryWait(stats)
                val totalElapsed = System.currentTimeMillis() - startTime
                val details = buildProgressDetails(stats).toMutableMap()
                details["traffic"] = trafficSession.snapshot()
                details["summaryText"] = buildSummaryText(stats, totalElapsed, DiscoveryTerminalStatus.FAILED)
                progressStore.update("EXPERT_DISCOVERY", TaskProgress(
                    taskType = "EXPERT_DISCOVERY", status = "FAILED",
                    batchNumber = -1, processedCount = stats.totalPapers.toLong(), totalCount = 0,
                    message = "失败: ${e.message}",
                    details = details, errors = snapshotErrors(stats)
                ), execId)
                throw e
            }
        } finally {
            verificationRegistration?.closeInput(verification)
        }
        stats.refreshGlobalCounts()
        val finalElapsed = System.currentTimeMillis() - startTime
        return DiscoveryResult(
            triggeredBy, stats,
            wasCancelled = terminalStatusOfRun == DiscoveryTerminalStatus.CANCELLED,
            summaryText = buildSummaryText(stats, finalElapsed, terminalStatusOfRun),
            traffic = trafficSession.snapshot()
        )
    }

    /** I-3/I-4: 面向操作端的终态说明，源失败单独说明，不与专家级失败混在一起。 */
    private fun buildProgressMessage(terminalStatus: String, stats: DiscoveryStats): String {
        val sourceFailureSegment = if (stats.sourceFailures > 0) {
            "，源终止失败 ${stats.sourceFailures}/${stats.attemptedSources} 个来源"
        } else ""
        val pendingSegment = if (stats.pendingSources > 0) {
            "，待续跑来源 ${stats.pendingSources}"
        } else ""
        // c9（I-1）：论文与 ORCID 记录分列，不把记录数混称论文。
        val counts = processedCountsSegment(stats)
        return when (terminalStatus) {
            DiscoveryTerminalStatus.CANCELLED ->
                "已取消: $counts, 收录 ${stats.indexed}, 晋升 ${stats.promoted}"
            DiscoveryTerminalStatus.FAILED ->
                "失败: 全源搜索失败$sourceFailureSegment, $counts, 收录 ${stats.indexed}"
            DiscoveryTerminalStatus.PARTIAL_SUCCESS ->
                "部分成功: $counts, 收录 ${stats.indexed}, 晋升 ${stats.promoted}" +
                    sourceFailureSegment + pendingSegment
            else ->
                "完成: $counts, 收录 ${stats.indexed}, 晋升 ${stats.promoted}"
        }
    }

    /**
     * c9（I-1）：启动校验。三类错误都必须在**动手之前**以清晰配置错误暴露，而不是静默饿死后来源
     * 或把 0 解释成无限量：
     * 1. 全局论文上限 / 作者防护上限 / 时间预算必须为正数；
     * 2. 来源上限不得为负；
     * 3. 全局论文上限必须覆盖各启用来源的基础份额（每源至少一页，`min(pageSize, cap)`）。
     */
    private fun validateRunQuota(sources: List<AcademicDataSource>, criteria: PaperSearchCriteria) {
        val globalCap = discoveryProperties.maxPapersPerRun
        val authorCap = discoveryProperties.maxAuthorsPerRun
        val timeBudget = discoveryProperties.timeBudget
        require(globalCap > 0) {
            "深度发现配置错误：全局论文上限（EXPERT_DISCOVERY_MAX_PAPERS）必须为正数，当前为 $globalCap。" +
                "0 表示配置错误而不是无限量。"
        }
        require(authorCap > 0) {
            "深度发现配置错误：作者防护上限（EXPERT_DISCOVERY_MAX_AUTHORS）必须为正数，当前为 $authorCap。" +
                "0 表示配置错误而不是无限量。"
        }
        require(!timeBudget.isZero && !timeBudget.isNegative) {
            "深度发现配置错误：单次运行的时间预算（EXPERT_DISCOVERY_TIME_BUDGET）必须为正数，当前为 $timeBudget。" +
                "0 表示配置错误而不是无限量。"
        }
        val negative = sources.filter { it.maxPapersPerSource < 0 }
        require(negative.isEmpty()) {
            "深度发现配置错误：来源上限不得为负：" +
                negative.joinToString(", ") { "${it.sourceName}=${it.maxPapersPerSource}" }
        }
        val pageSize = pageSizeOf(criteria)
        val baseShares = sources.sumOf { minOf(pageSize, it.maxPapersPerSource) }
        require(globalCap >= baseShares) {
            "深度发现配置错误：全局论文上限 $globalCap 小于各启用来源的基础份额合计 $baseShares" +
                "（每源至少一页 $pageSize：${sources.joinToString(", ") { "${it.sourceName}=${minOf(pageSize, it.maxPapersPerSource)}" }}）。" +
                "请提高 EXPERT_DISCOVERY_MAX_PAPERS 或减少本次选择的来源。"
        }
    }

    /**
     * c9（I-2）：本源本次运行的额度 = `min(本源上限, 全局剩余 - 后来源保留份额)`。
     * 后来源保留份额只保底一页（`min(pageSize, cap)`），因此前来源有剩余额度时后来源在本源上限内
     * 仍可用掉它；反过来任何来源都不可能吃掉后来源的保底份额。返回值可能为 0（本源上限为 0），
     * 调用方按 0 额度运行 —— 绝不解释成无限量。
     */
    private fun allocateSourceQuota(
        sources: List<AcademicDataSource>,
        index: Int,
        pageSize: Int,
        papersUsed: Int
    ): Int {
        val page = pageSize.coerceAtLeast(1)
        val sourceCap = sources[index].maxPapersPerSource.coerceAtLeast(0)
        val globalRemaining = (discoveryProperties.maxPapersPerRun - papersUsed).coerceAtLeast(0)
        val reserveForLater = sources.drop(index + 1)
            .sumOf { minOf(page, it.maxPapersPerSource.coerceAtLeast(0)) }
        val available = (globalRemaining - reserveForLater).coerceAtLeast(0)
        return minOf(sourceCap, available)
    }

    private fun pageSizeOf(criteria: PaperSearchCriteria): Int = criteria.pageSize.coerceAtLeast(1)

    /**
     * c9（I-1）：计入全局论文上限的只有论文源。ORCID 走独立的记录限额与作者防护，
     * 不参与论文额度分配（避免它的记录数挤占论文份额）。
     */
    private fun papersUsedForGlobalCap(stats: DiscoveryStats): Int =
        stats.bySource.values.filter { it.unit == SourceUnit.PAPER }.sumOf { it.papersSearched }

    /** c9（I-3）：运行级时间预算是否已到点（与延迟恢复共用同一 clock，保证测试可驱动）。 */
    private fun timeBudgetReached(deadline: Instant): Boolean = !timeSource.now().isBefore(deadline)

    /**
     * I-1: 单来源运行。每一完整消费页后立即持久化 next cursor；首请求失败、部分页、取消与预算停止
     * 都保留进入该页的 cursor；异常与额度延期绝不产出 `exhausted = true`。
     *
     * c9（I-1/I-2）：[runQuota] 是本次运行分给本源的额度（已含后来源保留份额），它可能小于本源自身上限 ——
     * 此时到界按全局 cap 命名，而不是谎称本源上限用尽。
     * c9（I-3）：[deadline] 到点即按 `TIME_BUDGET` 停在进入页，不推进未消费的半页。
     */
    private class DedupPageContext(val deadline: Instant, val batchNumber: Int) {
        val pending = mutableListOf<() -> ConsumeOutcomeResult>()
        var permanentFailure = false
    }

    /** Retain only the failed author, never a downloader or a successfully consumed page. */
    private fun deferConsumption(context: DedupPageContext?, stats: SourceStats, dedupFailed: Boolean = false,
                                 retry: () -> ConsumeOutcomeResult) {
        if (context == null) return
        var outstandingDedup = dedupFailed
        context.pending += {
            // The caller replaces an unresolved lookup; other failure counters remain attempt history.
            if (outstandingDedup) stats.dedupErrors--
            val result = retry()
            result.also { outstandingDedup = it.dedupFailed }
        }
    }

    private fun pendingConsumption(context: DedupPageContext, sourceStats: SourceStats): () -> String? = {
        var stop: String? = null
        val iterator = context.pending.iterator()
        while (iterator.hasNext()) {
            val interrupted = requestStop(context.deadline)
            if (interrupted != null) { stop = interrupted; break }
            // One broken author must not prevent the remaining cached authors from recovering.
            val result = iterator.next().invoke()
            val failure = when {
                result.dedupFailed -> DiscoveryStopReason.DEDUP_INCOMPLETE
                result.rawWriteFailed -> DiscoveryStopReason.RAW_WRITE_INCOMPLETE
                result.enqueueFailed -> DiscoveryStopReason.ENQUEUE_INCOMPLETE
                result.identityRepairFailed -> DiscoveryStopReason.IDENTITY_REPAIR_INCOMPLETE
                result.registrationFailed -> DiscoveryStopReason.PERSON_REGISTRATION_INCOMPLETE
                else -> null
            }
            if (failure == null) iterator.remove()
            else if (stop == null) stop = failure
        }
        stop
    }

    private fun deferredConsumption(
        resume: SourceRetryPending, sourceStats: SourceStats, criteria: PaperSearchCriteria
    ): SourceRunOutcome? {
        val consume = resume.consumePending ?: return null
        val stop = consume()
        if (stop == null) {
            persistSourceCheckpoint(sourceStats.sourceName, criteria, resume.consumedNextCursor,
                resume.consumedNextCursor == null, 0)
            return null
        }
        val retry = if (resume.retryAllowed?.invoke() != false && stop in setOf(DiscoveryStopReason.DEDUP_INCOMPLETE, DiscoveryStopReason.RAW_WRITE_INCOMPLETE,
                DiscoveryStopReason.ENQUEUE_INCOMPLETE, DiscoveryStopReason.IDENTITY_REPAIR_INCOMPLETE,
                DiscoveryStopReason.PERSON_REGISTRATION_INCOMPLETE) &&
            (stop != DiscoveryStopReason.DEDUP_INCOMPLETE || sourceStats.lastFailure?.retryable == true)) {
            planDeferredRecovery(resume.round, if (stop == DiscoveryStopReason.DEDUP_INCOMPLETE)
                "DEDUP_" + failureReasonCode(sourceStats) else "CONSUME_" + stop, resume.resumeCursor,
                sourceStats.papersSearched, resume.batchBaseline)?.copy(consumePending = consume,
                    consumedNextCursor = resume.consumedNextCursor, retryAllowed = resume.retryAllowed)
        } else null
        sourceStats.stopReason = if (retry == null) stop else DiscoveryStopReason.RETRY_WAIT
        sourceStats.pendingWork = true
        sourceStats.retry = retry?.let { SourceRetryState(it.round, it.maxRounds, it.nextRetryAt.toString(), it.reason) }
            ?: sourceStats.retry?.copy(nextRetryAt = null)
        return SourceRunOutcome(resume.resumeCursor, false, sourceStats.stopReason!!, retry)
    }

    private fun discoverFromSource(
        source: AcademicDataSource,
        criteria: PaperSearchCriteria,
        stats: DiscoveryStats,
        runQuota: Int,
        deadline: Instant,
        verification: DiscoveryVerificationExecution,
        /** I-1/I-3：同轮延迟恢复的入口上下文；null = 首次进入本源（既有行为逐字保持）。 */
        resume: SourceRetryPending? = null
    ): SourceRunOutcome {
        val sourceStats = stats.getOrCreateSourceStats(source.sourceName, source.emailExtractionMethod)
        val sourceStartTime = System.currentTimeMillis()
        val execId = verification.executionId
        val sourceLimit = runQuota.coerceAtLeast(0)
        // 运行额度小于本源上限 = 本次是全局 cap 在约束本源，停止原因必须按全局 cap 命名。
        val quotaBoundByGlobalCap = sourceLimit < source.maxPapersPerSource
        sourceStats.runBudget = sourceLimit

        if (resume?.consumePending != null) {
            deferredConsumption(resume, sourceStats, criteria)?.let { return it }
            if (resume.consumedNextCursor == null) {
                sourceStats.pendingWork = false
                sourceStats.stopReason = DiscoveryStopReason.EXHAUSTED
                return SourceRunOutcome(null, true, DiscoveryStopReason.EXHAUSTED)
            }
        }
        val checkpoint = loadSourceCheckpoint(source.sourceName, criteria)
        // I-2: 检查点是游标权威；EXHAUSTED 表示本次扫描周期从头重开，
        // 调用方显式给出的 cursor 只在本次运行起点生效（保持既有入口行为）。
        // 恢复回访用本轮内存里的确切页入口（[SourceRetryPending.resumeCursor]），不依赖再查库成功；
        // 其中的 null 是合法的「第一页」，绝不用检查点里的旧值替代。
        val enteringCursor: String? = if (resume != null) {
            if (resume.consumePending != null) resume.consumedNextCursor else resume.resumeCursor
        } else if (checkpoint.exhausted) {
            criteria.cursor
        } else {
            checkpoint.cursor ?: criteria.cursor
        }
        if (resume == null && enteringCursor != null) {
            log.info("[{}] 从上次检查点继续: {}", source.sourceName, enteringCursor.take(50))
        } else if (resume == null && checkpoint.exhausted) {
            log.info("[{}] 上次已穷尽，本次扫描周期从头重开", source.sourceName)
        }

        if (resume != null) {
            log.info(
                "[{}] 延迟恢复回访 组 {}/{}: 原因={}, 入口游标={}, 已处理基线={}/{}",
                source.sourceName, resume.round, resume.maxRounds, resume.reason,
                enteringCursor?.take(50) ?: "null", resume.processedBaseline, sourceLimit
            )
        } else {
            log.info(
                "[{}] 开始: 方式={}, 本源限额={}, 本次运行额度={}, 全局剩余={}",
                source.sourceName, source.emailExtractionMethod, source.maxPapersPerSource, sourceLimit,
                (discoveryProperties.maxPapersPerRun - papersUsedForGlobalCap(stats)).coerceAtLeast(0)
            )
        }

        val runCriteria = if (enteringCursor != null) criteria.copy(cursor = enteringCursor) else criteria
        var cursor: String? = enteringCursor
        // I-1: 可安全续跑的位置。进入某页失败时保持该页入口值，绝不用 null 覆盖已有进度。
        var resumeCursor: String? = enteringCursor
        // I-3: 恢复片段从上一片段的累计量起步 —— 既不重新获得完整额度，也不重复累计论文
        // （页面入口停止意味着此前处理量都已落盘，故两个基线同一个值）。
        var persistedPapers = resume?.processedBaseline ?: 0
        var batchNumber = resume?.batchBaseline ?: 0
        var sourcePapersProcessed = resume?.processedBaseline ?: 0
        var consecutiveFailures = 0
        var openAlexPageAttempts = 0
        var circuitBreakerTripped = false
        var exhausted = false
        var stopReason = DiscoveryStopReason.EXHAUSTED
        // I-1: 已安排的延迟恢复组数（跨片段累计，不因成功一页而重置）。
        var recoveryGroupsScheduled = resume?.round ?: 0
        var retryPending: SourceRetryPending? = null

        /** 在页边界（或运行结束时）落盘检查点；delta 保证 papers_processed_total 不重复计数。 */
        fun persistCheckpoint(nextCursor: String?, reason: String, pageExhausted: Boolean) {
            val delta = sourceStats.papersSearched - persistedPapers
            persistSourceCheckpoint(source.sourceName, criteria, nextCursor, pageExhausted, delta)
            persistedPapers = sourceStats.papersSearched
            resumeCursor = nextCursor
            exhausted = pageExhausted
            stopReason = reason
        }

        while (true) {
            if (progressStore.isCancelled("EXPERT_DISCOVERY")) {
                log.info("[{}] 已取消, 当前批次={}", source.sourceName, batchNumber)
                stopReason = DiscoveryStopReason.CANCELLED
                break
            }
            stats.refreshGlobalCounts()
            if (papersUsedForGlobalCap(stats) >= discoveryProperties.maxPapersPerRun) {
                stopReason = DiscoveryStopReason.GLOBAL_PAPER_LIMIT
                break
            }
            if (stats.totalAuthors >= discoveryProperties.maxAuthorsPerRun) {
                stopReason = DiscoveryStopReason.GLOBAL_AUTHOR_LIMIT
                break
            }
            if (sourcePapersProcessed >= sourceLimit) {
                stopReason = if (quotaBoundByGlobalCap) {
                    DiscoveryStopReason.GLOBAL_PAPER_LIMIT
                } else {
                    DiscoveryStopReason.SOURCE_LIMIT
                }
                break
            }
            // c9（I-3）：HTTP 请求前的 deadline 检查 —— 到点绝不发下一次请求。
            if (timeBudgetReached(deadline)) {
                log.info("[{}] 时间预算到点，停止并发起无请求，保留进入页游标 {}", source.sourceName, resumeCursor?.take(50) ?: "null")
                stopReason = DiscoveryStopReason.TIME_BUDGET
                break
            }

            ensureArchiveCapacity(execId, listOf(source.sourceName))
            if (supportsSearchRecovery(source)) openAlexPageAttempts++
            sourceStats.apiRequests++

            var batch: PaperSearchResult? = null
            var corePage: CoreDataSource.CoreSearchPage? = null
            val searchStarted = timeSource.now()
            try {
                if (source is CoreDataSource) {
                    // I-1/I-4: CORE 走 offset 分片协议；分片触达供应商窗口必须显式记录，不能当成穷尽。
                    corePage = source.searchCorePage(runCriteria.copy(cursor = cursor))
                    batch = corePage?.result
                } else {
                    batch = source.searchPapers(runCriteria.copy(cursor = cursor))
                }
            } catch (e: OpenAlexBudgetDeferredException) {
                // 额度延期不是搜索失败：保留进入该页的 cursor，也绝不置 exhausted。
                log.warn("[{}] 额度延期至 {}，保留进入该页的游标 {}", source.sourceName, e.resetAt,
                    resumeCursor?.take(50) ?: "null")
                stopReason = DiscoveryStopReason.BUDGET_DEFERRED
                break
            } catch (e: HttpStatusCodeException) {
                val code = e.statusCode.value()
                if (source is OpenAlexDataSource && code == 429) {
                    // OpenAlex already records response cooling in its request policy; don't wait for Retry-After.
                    stopReason = DiscoveryStopReason.BUDGET_DEFERRED
                    break
                }
                val retryableOpenAlex = supportsSearchRecovery(source) && (code in OPENALEX_RETRYABLE_HTTP_STATUS || code == 429)
                recordRequestFailure(sourceStats, "SEARCH", e, searchStarted, batchNumber + 1, openAlexPageAttempts.coerceAtLeast(1), retryableOpenAlex)
                if (retryableOpenAlex && openAlexPageAttempts < OPENALEX_MAX_PAGE_ATTEMPTS) {
                    log.warn("[{}] 同页重试 {}/{}，异常类型={}", source.sourceName, openAlexPageAttempts,
                        OPENALEX_MAX_PAGE_ATTEMPTS, e.javaClass.simpleName)
                    val waitStop = waitForOpenAlexRetry(openAlexPageAttempts, deadline)
                    if (waitStop != null) {
                        stopReason = waitStop
                        break
                    }
                    continue
                }
                if (retryableOpenAlex) {
                    // I-1：短尝试用尽 —— 不立刻判来源失败，先安排有限延迟恢复（恢复组也有限）。
                    val deferred = planDeferredRecovery(
                        groupsScheduled = recoveryGroupsScheduled,
                        reason = retryReasonCode(e),
                        resumeCursor = resumeCursor,
                        processedBaseline = sourceStats.papersSearched,
                        batchBaseline = batchNumber
                    )
                    if (deferred != null) {
                        recoveryGroupsScheduled = deferred.round
                        retryPending = deferred
                        stopReason = DiscoveryStopReason.RETRY_WAIT
                        log.warn("[{}] 同页短尝试用尽，等待恢复 {}/{}（原因 {}，计划 {}）",
                            source.sourceName, deferred.round, deferred.maxRounds, deferred.reason,
                            deferred.nextRetryAt)
                        break
                    }
                }
                if (!supportsSearchRecovery(source) && (code == 429 || code == 503)) {
                    consecutiveFailures++
                    sourceStats.failureReasons.merge("RATE_LIMITED", 1) { a, b -> a + b }
                    if (consecutiveFailures >= 5) {
                        circuitBreakerTripped = true
                        recordTerminalSourceFailure(sourceStats, "CIRCUIT_BREAKER")
                        log.warn("[{}] 连续 5 次限流/不可用，熔断", source.sourceName)
                        stopReason = DiscoveryStopReason.CIRCUIT_BREAKER
                        break
                    }
                    Thread.sleep(1000)
                    continue
                }
                recordTerminalSourceFailure(sourceStats, "SEARCH_FAILED")
                log.error("[{}] 搜索失败: attempt={}/{}, 异常类型={}", source.sourceName,
                    if (supportsSearchRecovery(source)) openAlexPageAttempts else 1,
                    if (supportsSearchRecovery(source)) OPENALEX_MAX_PAGE_ATTEMPTS else 1,
                    e.javaClass.simpleName)
                stopReason = DiscoveryStopReason.SEARCH_FAILED
                break
            } catch (e: Exception) {
                val retryableSearchFailure = supportsSearchRecovery(source) && isRetryableOpenAlexFailure(e)
                recordRequestFailure(sourceStats, "SEARCH", e, searchStarted, batchNumber + 1, openAlexPageAttempts.coerceAtLeast(1), retryableSearchFailure)
                if (retryableSearchFailure && openAlexPageAttempts < OPENALEX_MAX_PAGE_ATTEMPTS) {
                    log.warn("[{}] 同页重试 {}/{}，异常类型={}", source.sourceName, openAlexPageAttempts,
                        OPENALEX_MAX_PAGE_ATTEMPTS, e.javaClass.simpleName)
                    val waitStop = waitForOpenAlexRetry(openAlexPageAttempts, deadline)
                    if (waitStop != null) {
                        stopReason = waitStop
                        break
                    }
                    continue
                }
                if (retryableSearchFailure) {
                    // I-1：短尝试用尽 —— 先按有限间隔安排恢复组；证书/协议/反序列化错误已在
                    // [isRetryableOpenAlexFailure] 里被排除，绝不进入这里。
                    val deferred = planDeferredRecovery(
                        groupsScheduled = recoveryGroupsScheduled,
                        reason = retryReasonCode(e),
                        resumeCursor = resumeCursor,
                        processedBaseline = sourceStats.papersSearched,
                        batchBaseline = batchNumber
                    )
                    if (deferred != null) {
                        recoveryGroupsScheduled = deferred.round
                        retryPending = deferred
                        stopReason = DiscoveryStopReason.RETRY_WAIT
                        log.warn("[{}] 同页短尝试用尽，等待恢复 {}/{}（原因 {}，计划 {}）",
                            source.sourceName, deferred.round, deferred.maxRounds, deferred.reason,
                            deferred.nextRetryAt)
                        break
                    }
                }
                recordTerminalSourceFailure(sourceStats, "SEARCH_FAILED")
                log.error("[{}] 搜索失败: attempt={}/{}, 异常类型={}", source.sourceName,
                    if (supportsSearchRecovery(source)) openAlexPageAttempts else 1,
                    if (supportsSearchRecovery(source)) OPENALEX_MAX_PAGE_ATTEMPTS else 1,
                    e.javaClass.simpleName)
                stopReason = DiscoveryStopReason.SEARCH_FAILED
                break
            }

            openAlexPageAttempts = 0
            consecutiveFailures = 0

            if (corePage?.windowLimit == true) {
                // I-4: 分片窗口边界是一次显式事件（不是失败、也不是穷尽）。游标已切到下一分片，
                // 未覆盖尾部只记录不冒充覆盖；该分片不再发出任何 offset 请求。
                sourceStats.failureReasons.merge(DiscoveryStopReason.WINDOW_LIMIT, 1) { a, b -> a + b }
                log.warn("[{}] 分片触达供应商窗口，未覆盖尾部 {} 条（已切下一分片）",
                    source.sourceName, corePage.uncoveredTail)
            }

            if (batch == null || batch.papers.isEmpty()) {
                val next = batch?.nextCursor
                if (next == null) {
                    // V-2: 无记录且无 nextCursor 才判穷尽。
                    stopReason = DiscoveryStopReason.EXHAUSTED
                    exhausted = true
                    break
                }
                // V-2: 过滤后空页只要还有 nextCursor 就继续翻页。
                cursor = next
                persistCheckpoint(next, DiscoveryStopReason.EMPTY_PAGE, false)
                retryPending = pageContinuation(recoveryGroupsScheduled, next, sourceStats.papersSearched, batchNumber)
                break
            }
            batchNumber++

            val papersBefore = sourceStats.papersSearched
            val indexedBefore = sourceStats.indexed
            val rawWriteFailedBefore = sourceStats.rawWriteFailed
            val enqueueFailedBefore = sourceStats.failureReasons[ENRICHMENT_ENQUEUE_FAILED] ?: 0
            val dedupErrorsBefore = sourceStats.dedupErrors
            val rejectReasonsBefore = snapshotRejectReasons(sourceStats)

            var limitReached = false
            // c9（I-3）：页内到点单独标记 —— 半页按「进入该页」落盘，且停止原因必须是 TIME_BUDGET。
            var timeBudgetExpired = false
            // c9（I-3）：到界的哪个约束自己命名（全局论文上限 / 作者防护 / 本源额度）。
            var limitReason: String? = null
            var consumedInBatch = 0
            // 01（I-3）：本页是否有补证未完成（部分/失败）；有则本页不推进、不记成功。
            var identityRepairFailedInPage = false
            // 05（I-3）：本页是否有可重试登记失败（STALE/FAILED）；有则本页不推进、不记成功。
            var personRegistrationFailedInPage = false

            val sampleContext = execId?.takeIf { it > 0 }?.let {
                DiscoverySampleContext(it, source.sourceName, DiscoverySampleEntry.SYNC, batchNumber, null)
            }
            val extractions = parallelExtractOutcomes(batch.papers, source, sampleContext)
            val dedupContext = DedupPageContext(deadline, batchNumber)
            for ((paper, extraction) in extractions) {
                if (consumedInBatch % 10 == 0 && progressStore.isCancelled("EXPERT_DISCOVERY")) { limitReached = true; break }
                if (timeBudgetReached(deadline)) { timeBudgetExpired = true; break }
                stats.refreshGlobalCounts()
                if (papersUsedForGlobalCap(stats) >= discoveryProperties.maxPapersPerRun) {
                    limitReached = true; limitReason = DiscoveryStopReason.GLOBAL_PAPER_LIMIT; break
                }
                if (stats.totalAuthors >= discoveryProperties.maxAuthorsPerRun) {
                    limitReached = true; limitReason = DiscoveryStopReason.GLOBAL_AUTHOR_LIMIT; break
                }
                if (sourcePapersProcessed >= sourceLimit) {
                    limitReached = true
                    limitReason = if (quotaBoundByGlobalCap) {
                        DiscoveryStopReason.GLOBAL_PAPER_LIMIT
                    } else {
                        DiscoveryStopReason.SOURCE_LIMIT
                    }
                    break
                }
                sourceStats.papersSearched++
                sourcePapersProcessed++
                consumedInBatch++
                consumeOutcome(paper, extraction, source, stats, sourceStats, verification,
                    envelopeForPaper(source.sourceName, paper, Int.MAX_VALUE).itemKey, dedupContext).let {
                    if (it.identityRepairFailed) identityRepairFailedInPage = true
                    if (it.registrationFailed) personRegistrationFailedInPage = true
                }
            }

            val rawWriteFailedInPage = sourceStats.rawWriteFailed - rawWriteFailedBefore
            val enqueueFailedInPage = (sourceStats.failureReasons[ENRICHMENT_ENQUEUE_FAILED] ?: 0) - enqueueFailedBefore
            // I-1: dedup lookup failures also make this page incomplete and replayable.
            val dedupErrorsInPage = sourceStats.dedupErrors - dedupErrorsBefore
            if (rawWriteFailedInPage > 0) {
                log.warn("[{}] 批次 {} 内有 {} 篇 RAW 写入失败，保留进入该页的 cursor 以便重放",
                    source.sourceName, batchNumber, rawWriteFailedInPage)
            }
            if (enqueueFailedInPage > 0) {
                log.warn("[{}] 批次 {} 内有 {} 条补全任务入队失败，保留进入该页的 cursor 以便重放补建",
                    source.sourceName, batchNumber, enqueueFailedInPage)
            }
            if (!limitReached && !timeBudgetExpired && rawWriteFailedInPage == 0 &&
                enqueueFailedInPage == 0 && dedupErrorsInPage == 0 && !identityRepairFailedInPage &&
                !personRegistrationFailedInPage) {
                val nextCursor = batch.nextCursor
                // 没有下一页即穷尽；完整消费的页在进入下一页前立即落盘。
                persistCheckpoint(
                    nextCursor,
                    if (nextCursor == null) DiscoveryStopReason.EXHAUSTED else DiscoveryStopReason.PAGE_CONSUMED,
                    nextCursor == null
                )
            }

            val batchProcessed = sourceStats.papersSearched - papersBefore
            val batchPassed = sourceStats.indexed - indexedBefore
            val batchRejected = batchProcessed - batchPassed
            val batchRejectReasons = computeBatchRejectReasons(
                rejectReasonsBefore,
                snapshotRejectReasons(sourceStats)
            )

            log.info("[{}] 批次 {}: 论文 +{} (累计 {}/{}), 获全文 {}, 抽到邮箱 {}, 有效 {}, 重复 {}, 收录 {}, 晋升 {}, 累计下载 {} 字节",
                source.sourceName, batchNumber, batchProcessed,
                sourceStats.papersSearched, sourceLimit,
                sourceStats.fulltextObtained, sourceStats.authorsExtracted,
                sourceStats.emailsValid, sourceStats.duplicates,
                sourceStats.indexed, sourceStats.promoted,
                DiscoveryTrafficMeter.currentSession()?.snapshot()?.totalBytes ?: 0)

            stats.refreshGlobalCounts()
            val persistedBatchNumber = stats.nextBatchSeq()
            progressStore.update("EXPERT_DISCOVERY", TaskProgress(
                taskType = "EXPERT_DISCOVERY", status = "RUNNING",
                batchNumber = persistedBatchNumber,
                processedCount = stats.totalPapers.toLong(),
                totalCount = discoveryProperties.maxPapersPerRun.toLong(),
                message = "[${source.sourceName}] 批次 $batchNumber: 论文 ${sourceStats.papersSearched}/$sourceLimit, 收录 ${sourceStats.indexed}, 晋升 ${sourceStats.promoted}",
                details = buildProgressDetails(stats, source.sourceName, source.emailExtractionMethod),
                errors = snapshotErrors(stats),
                batchProcessed = batchProcessed,
                batchPassed = batchPassed,
                batchRejected = batchRejected.coerceAtLeast(0),
                batchRejectReasons = batchRejectReasons
            ), execId)

            if (progressStore.isCancelled("EXPERT_DISCOVERY")) {
                stopReason = DiscoveryStopReason.CANCELLED
                break
            }
            if (!limitReached && !timeBudgetExpired && !dedupContext.permanentFailure && dedupContext.pending.isNotEmpty()) {
                retryPending = planDeferredRecovery(recoveryGroupsScheduled,
                    if (dedupErrorsInPage > 0) "DEDUP_" + failureReasonCode(sourceStats) else "CONSUME_INCOMPLETE",
                    resumeCursor, sourceStats.papersSearched, batchNumber)?.copy(
                        consumePending = pendingConsumption(dedupContext, sourceStats), consumedNextCursor = batch.nextCursor,
                        retryAllowed = { !dedupContext.permanentFailure })
                if (retryPending != null) { stopReason = DiscoveryStopReason.RETRY_WAIT; break }
            }
            if (rawWriteFailedInPage > 0) {
                stopReason = DiscoveryStopReason.RAW_WRITE_INCOMPLETE
                break
            }
            if (enqueueFailedInPage > 0) {
                stopReason = DiscoveryStopReason.ENQUEUE_INCOMPLETE
                break
            }
            if (dedupErrorsInPage > 0) {
                val aborted = requestStop(deadline)
                if (aborted != null) { stopReason = aborted; break }
                stopReason = DiscoveryStopReason.DEDUP_INCOMPLETE
                break
            }
            if (identityRepairFailedInPage) {
                stopReason = DiscoveryStopReason.IDENTITY_REPAIR_INCOMPLETE
                break
            }
            if (personRegistrationFailedInPage) {
                stopReason = DiscoveryStopReason.PERSON_REGISTRATION_INCOMPLETE
                break
            }
            if (limitReached || circuitBreakerTripped || timeBudgetExpired) {
                stopReason = when {
                    circuitBreakerTripped -> DiscoveryStopReason.CIRCUIT_BREAKER
                    timeBudgetExpired -> DiscoveryStopReason.TIME_BUDGET
                    limitReason != null -> limitReason!!
                    else -> DiscoveryStopReason.PAGE_PARTIAL
                }
                break
            }
            if (exhausted) break
            cursor = batch.nextCursor
            retryPending = pageContinuation(recoveryGroupsScheduled, cursor, sourceStats.papersSearched, batchNumber)
            break
        }

        val elapsed = System.currentTimeMillis() - sourceStartTime
        // I-3: 累加真实来源运行片段，不覆盖首段（恢复回访是同一来源的后续片段）。
        sourceStats.elapsedMs += elapsed
        // I-1: 运行结束时落盘终止状态；失败/部分页/取消都停在 resumeCursor（进入该页的位置）。
        persistCheckpoint(resumeCursor, stopReason, exhausted)
        sourceStats.pendingWork = !exhausted
        sourceStats.stopReason = stopReason
        // I-5: 唯一的重试观察对象。真正开始/取消/超时/结束时只清空 nextRetryAt，保留轮次与脱敏原因
        // 用于审计；只有本轮新安排的恢复项才覆盖轮次与计划时间。无恢复历史的来源不产生观察对象。
        sourceStats.retry = retryPending?.takeUnless { it.reason == "PAGE_CONTINUATION" }?.let { pending ->
            SourceRetryState(
                round = pending.round,
                maxRounds = pending.maxRounds,
                nextRetryAt = pending.nextRetryAt.toString(),
                reason = pending.reason
            )
        } ?: sourceStats.retry?.copy(nextRetryAt = null)

        log.info("[{}] 完成: 耗时 ${elapsed}ms, API请求 ${sourceStats.apiRequests} 次 | " +
            "漏斗: 搜索 ${sourceStats.papersSearched} → 尝试全文 ${sourceStats.fulltextAttempted} → 获全文 ${sourceStats.fulltextObtained}" +
            " (PDF下载失败 ${sourceStats.pdfDownloadFailed}, 解析失败 ${sourceStats.pdfParseFailed})" +
            " → 抽到邮箱 ${sourceStats.authorsExtracted} (无邮箱 ${sourceStats.noEmailInFulltext})" +
            " → 有效 ${sourceStats.emailsValid} (无效 ${sourceStats.emailsRejected})" +
            " → 去重后 ${sourceStats.indexed} (重复 ${sourceStats.duplicates})" +
            " → 收录L3 ${sourceStats.indexed} → 晋升L2 ${sourceStats.promoted}" +
            " (过滤（含身份未确认） ${sourceStats.filtered}, 过滤原因 ${sourceStats.filterReasons})" +
            (if (sourceStats.failureReasons.isNotEmpty()) ", 失败原因 ${sourceStats.failureReasons}" else ""),
            source.sourceName)

        return SourceRunOutcome(resumeCursor, exhausted, stopReason, retry = retryPending)
    }

    /**
     * I-1/I-3：本轮内存中的延迟恢复项。恢复不创建新的 [DiscoveryStats]、executionId 或 deadline，
     * 因此这里只保存重新进入同一来源所需的最小上下文：本轮固定的 runBudget（绝不重新分配）与
     * 待恢复信息（页入口游标、已处理基线、恢复组轮次/计划时刻/脱敏原因）。
     */
    private class DeferredSourceRecovery(
        val sourceName: String,
        var pending: SourceRetryPending,
        val resume: (SourceRetryPending) -> SourceRunOutcome
    )

    /**
     * I-1/I-2/I-7：消费本轮待恢复项。只有所有来源（含 ORCID）都停稳后才进入这里，因此长等待不会
     * 饿死其他来源。每轮先等到该组的计划时刻（≤100ms 片段，取消优先于时间与额度），再按同一页
     * 入口回访；未到期不发任何请求，到界则保留游标、清等待时间并给真实停止原因。
     */
    private fun consumeDeferredRecoveries(
        deferred: LinkedHashMap<String, DeferredSourceRecovery>,
        criteria: PaperSearchCriteria,
        stats: DiscoveryStats,
        deadline: Instant,
        trafficSession: DiscoveryTrafficMeter.Session,
        execId: Long?,
        verification: DiscoveryVerificationExecution
    ) {
        if (deferred.isEmpty()) return
        while (deferred.isNotEmpty()) {
            // Each recovery has its own due time; don't wait on a later one ahead of ready work.
            val waiting = listOf(deferred.values.minByOrNull { it.pending.nextRetryAt }!!)
            for (item in waiting) {
                // Each source was scheduled at a different time; never borrow an earlier source's delay.
                val waitStop = awaitRetryAt(item.pending.nextRetryAt, deadline)
                if (waitStop != null) {
                    deferred.values.forEach { stopDeferredRecovery(it, waitStop, stats) }
                    return
                }
                stats.refreshGlobalCounts()
                val blocked = when {
                    progressStore.isCancelled("EXPERT_DISCOVERY") -> DiscoveryStopReason.CANCELLED
                    timeBudgetReached(deadline) -> DiscoveryStopReason.TIME_BUDGET
                    item.sourceName != "ORCID" && item.pending.consumePending == null &&
                        papersUsedForGlobalCap(stats) >= discoveryProperties.maxPapersPerRun -> DiscoveryStopReason.GLOBAL_PAPER_LIMIT
                    item.pending.consumePending == null && stats.totalAuthors >= discoveryProperties.maxAuthorsPerRun -> DiscoveryStopReason.GLOBAL_AUTHOR_LIMIT
                    else -> null
                }
                if (blocked != null) {
                    stopDeferredRecovery(item, blocked, stats)
                    deferred.remove(item.sourceName)
                    log.info("[{}] 恢复回访未开始: 停止原因={}, 保留游标 {}",
                        item.sourceName, blocked, item.pending.resumeCursor?.take(50) ?: "null")
                    continue
                }
                val recovering = item.pending.reason != "PAGE_CONTINUATION"
                if (recovering) beginRetryAttempt(stats, item, execId)
                val outcome = DiscoveryTrafficMeter.measure(
                    trafficSession, item.sourceName, DiscoveryTrafficMeter.Category.METADATA
                ) {
                    item.resume(item.pending)
                }
                log.info("[{}] 恢复回访结束: stopReason={}, exhausted={}, resumeCursor={}",
                    item.sourceName, outcome.stopReason, outcome.exhausted,
                    outcome.resumeCursor?.take(50) ?: "null")
                stats.refreshGlobalCounts()
                val next = outcome.retry
                if (next == null) {
                    deferred.remove(item.sourceName)
                    if (recovering) writeRetryEvent(stats, item,
                        "[${item.sourceName}] 恢复结束: 停止原因 ${outcome.stopReason}", execId)
                } else {
                    item.pending = next
                    // Reinsert after existing ready work to give equal-time continuations fair turns.
                    deferred.remove(item.sourceName)
                    deferred[item.sourceName] = item
                    if (next.reason != "PAGE_CONTINUATION") writeRetryEvent(stats, item, retryWaitMessage(item), execId)
                }
            }
        }
    }

    /**
     * I-7：等到 [target]（检查粒度 ≤100ms，可中断）。返回非 null 表示等待被取消/时间预算打断，
     * 调用方必须停止一切恢复请求；取消优先于时间。绝不一次睡满整个退避。
     */
    private fun awaitRetryAt(target: Instant, deadline: Instant): String? {
        while (timeSource.now().isBefore(target)) {
            if (progressStore.isCancelled("EXPERT_DISCOVERY")) return DiscoveryStopReason.CANCELLED
            if (timeBudgetReached(deadline)) return DiscoveryStopReason.TIME_BUDGET
            val remaining = Duration.between(timeSource.now(), target).toMillis().coerceAtLeast(1L)
            try {
                timeSource.sleep(minOf(remaining, RETRY_WAIT_SLICE_MS))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return DiscoveryStopReason.CANCELLED
            }
        }
        return when {
            progressStore.isCancelled("EXPERT_DISCOVERY") -> DiscoveryStopReason.CANCELLED
            timeBudgetReached(deadline) -> DiscoveryStopReason.TIME_BUDGET
            else -> null
        }
    }

    /**
     * I-5：开始一次真正的恢复回访 —— 清空 nextRetryAt（保留轮次/原因），并写一次带
     * expectedExecutionId 的进度事件（等待期间不按 100ms 落日志）。
     */
    private fun beginRetryAttempt(stats: DiscoveryStats, item: DeferredSourceRecovery, execId: Long?) {
        val sourceStats = stats.bySource[item.sourceName]
        val retry = sourceStats?.retry
        if (sourceStats != null && retry != null) sourceStats.retry = retry.copy(nextRetryAt = null)
        writeRetryEvent(stats, item, "[${item.sourceName}] 开始恢复回访 " +
            "${item.pending.round}/${item.pending.maxRounds}（原因 ${item.pending.reason}）", execId)
    }

    /**
     * I-4/I-5：到界时保留「未穷尽、可续跑」，清空计划时间并给真实停止原因；
     * 不因先前的短暂失败记 SEARCH_FAILED，也不新增 sourceFailureCount。
     */
    private fun stopDeferredRecovery(item: DeferredSourceRecovery, reason: String, stats: DiscoveryStats) {
        val sourceStats = stats.bySource[item.sourceName] ?: return
        sourceStats.stopReason = reason
        sourceStats.pendingWork = true
        val retry = sourceStats.retry
        if (retry != null) sourceStats.retry = retry.copy(nextRetryAt = null)
    }

    /** I-5：运行结束（正常或异常）时清空所有「仍待执行」的计划时间，避免页面一直显示已过期的等待。 */
    private fun clearRetryWait(stats: DiscoveryStats) {
        stats.bySource.values.forEach { sourceStats ->
            val retry = sourceStats.retry ?: return@forEach
            if (retry.nextRetryAt != null) sourceStats.retry = retry.copy(nextRetryAt = null)
        }
    }

    /**
     * I-5：写一次重试事件（安排等待 / 回访开始 / 恢复结束）。用 [RETRY_EVENT_BATCH_NUMBER] 作为
     * 非批次日志号：`batchOnly=true` 只聚合 batchNumber>0 的日志，因此既有按批聚合规则逐字不变。
     */
    private fun writeRetryEvent(
        stats: DiscoveryStats,
        item: DeferredSourceRecovery,
        message: String,
        execId: Long?
    ) {
        progressStore.update("EXPERT_DISCOVERY", TaskProgress(
            taskType = "EXPERT_DISCOVERY", status = "RUNNING",
            batchNumber = RETRY_EVENT_BATCH_NUMBER,
            processedCount = stats.totalPapers.toLong(),
            totalCount = discoveryProperties.maxPapersPerRun.toLong(),
            message = message,
            details = buildProgressDetails(stats, item.sourceName, stats.bySource[item.sourceName]?.extractionMethod ?: ""),
            errors = snapshotErrors(stats)
        ), execId)
    }

    /** I-5：等待恢复的运营端文案（轮次、计划重试时间按北京时间显示）。 */
    private fun retryWaitMessage(item: DeferredSourceRecovery): String {
        val pending = item.pending
        val stage = when {
            pending.reason.startsWith("DEDUP_") -> "查重"
            pending.reason.startsWith("CONSUME_") -> "登记/写入"
            else -> "搜索"
        }
        return "[${item.sourceName}] $stage${retryReasonLabel(pending.reason.removePrefix("DEDUP_"))}，等待恢复 " +
            "${pending.round}/${pending.maxRounds}，计划重试时间 ${displayTime(pending.nextRetryAt.toString())}" +
            "（北京时间）；先处理其他来源"
    }

    private fun retryReasonLabel(reason: String): String = when {
        reason == "TIMEOUT" -> "超时"
        reason.startsWith("HTTP_") -> "服务不可用（$reason）"
        else -> "连接中断"
    }

    /** 正常续页立即可运行，不消耗失败恢复额度。 */
    private fun pageContinuation(round: Int, cursor: String?, processed: Int, batch: Int) = SourceRetryPending(
        round, discoveryProperties.openAlexSearchRecoveryDelays.size, timeSource.now(),
        "PAGE_CONTINUATION", cursor, processed, batch)

    /** 短尝试耗尽后安排有限恢复；成功翻页不重置本轮已消耗的恢复组数。 */
    private fun planDeferredRecovery(
        groupsScheduled: Int,
        reason: String,
        resumeCursor: String?,
        processedBaseline: Int,
        batchBaseline: Int
    ): SourceRetryPending? {
        val delays = discoveryProperties.openAlexSearchRecoveryDelays
        if (groupsScheduled >= delays.size) return null
        val round = groupsScheduled + 1
        return SourceRetryPending(
            round = round,
            maxRounds = delays.size,
            nextRetryAt = timeSource.now().plus(delays[round - 1]),
            reason = reason,
            resumeCursor = resumeCursor,
            processedBaseline = processedBaseline,
            batchBaseline = batchBaseline
        )
    }

    /**
     * I-1：恢复原因只允许脱敏码，绝不携带 URL、查询串或密钥。调用方已确认错误在可重试白名单内
     * （或属于 500/502/503/504）。
     */
    private fun retryReasonCode(error: Throwable?): String {
        if (error is HttpStatusCodeException) return "HTTP_${error.statusCode.value()}"
        val causes = generateSequence(error) { it.cause }.toList()
        if (causes.any { it is SSLHandshakeException }) return "REMOTE_TLS_HANDSHAKE"
        if (causes.any { it is SocketTimeoutException || it.javaClass.simpleName == "ConnectTimeoutException" }) {
            return "TIMEOUT"
        }
        return "NETWORK_IO"
    }

    /**
     * I-1/I-2: ORCID 分页只在完整消费一页后推进游标；部分页、取消与失败保留进入该页的 offset。
     * 推进量由 [OrcidDataSource.searchOrcidPage] 按原始返回条数算出，因此「一整页都没有公开邮箱」
     * 也会前进而不是原地打转；只有所有主题分片遍历完（`nextCursor == null`）才判穷尽，
     * EXHAUSTED 允许下一个扫描周期重开并靠去重避免重复收录。
     */
    private fun discoverFromOrcid(criteria: PaperSearchCriteria, stats: DiscoveryStats, deadline: Instant,
                                  verification: DiscoveryVerificationExecution,
                                  resume: SourceRetryPending? = null): SourceRunOutcome? {
        val orcid = orcidProvider.getIfAvailable() ?: return null
        if (criteria.sources.isNotEmpty() && !criteria.sources.contains(orcid.sourceName)) return null

        val sourceStats = stats.getOrCreateSourceStats(orcid.sourceName, "API_FIELD")
        val execId = verification.executionId
        val sourceStartTime = System.currentTimeMillis()

        if (resume?.consumePending != null) {
            deferredConsumption(resume, sourceStats, criteria)?.let { return it }
            if (resume.consumedNextCursor == null) {
                sourceStats.pendingWork = false
                sourceStats.stopReason = DiscoveryStopReason.EXHAUSTED
                return SourceRunOutcome(null, true, DiscoveryStopReason.EXHAUSTED)
            }
        }
        val checkpoint = loadSourceCheckpoint(orcid.sourceName, criteria)
        val enteringCursor: String? = if (resume != null) {
            if (resume.consumePending != null) resume.consumedNextCursor else resume.resumeCursor
        } else if (checkpoint.exhausted) {
            criteria.cursor
        } else {
            checkpoint.cursor ?: criteria.cursor
        }
        if (enteringCursor != null) {
            log.info("[{}] 从上次检查点继续: offset={}", orcid.sourceName, enteringCursor)
        } else if (checkpoint.exhausted) {
            log.info("[{}] 上次已穷尽，本次扫描周期从头重开", orcid.sourceName)
        }

        log.info("[{}] 开始: 方式=API_FIELD", orcid.sourceName)

        val orcidLimit = orcid.maxRecordsPerRun
        // c9（I-2）：ORCID 的计量单位是「记录」，限额独立于论文全局 cap，只受作者总数防护约束。
        sourceStats.unit = SourceUnit.RECORD
        sourceStats.runBudget = orcidLimit
        var cursor: String? = enteringCursor ?: "0"
        var resumeCursor: String? = enteringCursor
        var persistedRecords = resume?.processedBaseline ?: 0
        var batchNumber = resume?.batchBaseline ?: 0
        var recordsProcessed = resume?.processedBaseline ?: 0
        var exhausted = false
        var stopReason = DiscoveryStopReason.EXHAUSTED
        var retryPending: SourceRetryPending? = null
        var searchAttempts = 0
        val recoveryGroupsScheduled = resume?.round ?: 0

        fun persistCheckpoint(nextOffset: String?, reason: String, pageExhausted: Boolean) {
            val delta = sourceStats.papersSearched - persistedRecords
            persistSourceCheckpoint(orcid.sourceName, criteria, nextOffset, pageExhausted, delta)
            persistedRecords = sourceStats.papersSearched
            resumeCursor = nextOffset
            exhausted = pageExhausted
            stopReason = reason
        }

        while (true) {
            if (progressStore.isCancelled("EXPERT_DISCOVERY")) {
                log.info("[{}] 已取消", orcid.sourceName)
                stopReason = DiscoveryStopReason.CANCELLED
                break
            }
            stats.refreshGlobalCounts()
            if (stats.totalAuthors >= discoveryProperties.maxAuthorsPerRun) {
                stopReason = DiscoveryStopReason.GLOBAL_AUTHOR_LIMIT
                break
            }
            if (recordsProcessed >= orcidLimit) {
                stopReason = DiscoveryStopReason.SOURCE_LIMIT
                break
            }
            // c9（I-3）：请求前 deadline 检查 —— 时间预算到点绝不发下一次 ORCID 请求。
            if (timeBudgetReached(deadline)) {
                log.info("[{}] 时间预算到点，保留进入页 offset {}", orcid.sourceName, resumeCursor ?: "null")
                stopReason = DiscoveryStopReason.TIME_BUDGET
                break
            }

            sourceStats.apiRequests++

            val searchStarted = timeSource.now()
            searchAttempts++
            val page = try {
                orcid.searchOrcidPage(criteria.copy(cursor = cursor))
            } catch (e: Exception) {
                val retryable = if (e is HttpStatusCodeException)
                    e.statusCode.value() in OPENALEX_RETRYABLE_HTTP_STATUS || e.statusCode.value() == 429
                    else isRetryableOpenAlexFailure(e)
                recordRequestFailure(sourceStats, "SEARCH", e, searchStarted, batchNumber + 1, searchAttempts, retryable)
                if (retryable && searchAttempts < OPENALEX_MAX_PAGE_ATTEMPTS) {
                    val stopped = waitForOpenAlexRetry(searchAttempts, deadline)
                    if (stopped != null) { stopReason = stopped; break }
                    continue
                }
                retryPending = if (retryable) planDeferredRecovery(recoveryGroupsScheduled, retryReasonCode(e),
                    resumeCursor, sourceStats.papersSearched, batchNumber) else null
                if (retryPending != null) stopReason = DiscoveryStopReason.RETRY_WAIT
                else {
                    recordTerminalSourceFailure(sourceStats, "SEARCH_FAILED")
                    stopReason = DiscoveryStopReason.SEARCH_FAILED
                }
                break
            }
            searchAttempts = 0
            val records = page.records
            if (records.isEmpty()) {
                val next = page.nextCursor
                if (next == null) {
                    // I-2/V-2: 只有「原始返回为 0 且没有下一分片」才算穷尽；
                    // 一整页都没有公开邮箱时 nextCursor 仍会前进，必须继续翻页而不是停在原地。
                    stopReason = DiscoveryStopReason.EXHAUSTED
                    exhausted = true
                    break
                }
                // I-2: 无公开邮箱的整页按原始条数推进 offset/分片后继续。
                cursor = next
                persistCheckpoint(next, DiscoveryStopReason.EMPTY_PAGE, false)
                retryPending = pageContinuation(recoveryGroupsScheduled, next, sourceStats.papersSearched, batchNumber)
                break
            }
            batchNumber++
            val indexedBefore = sourceStats.indexed
            val recordsProcessedBeforeBatch = recordsProcessed
            val rawWriteFailedBefore = sourceStats.rawWriteFailed
            val enqueueFailedBefore = sourceStats.failureReasons[ENRICHMENT_ENQUEUE_FAILED] ?: 0
            val dedupErrorsBefore = sourceStats.dedupErrors
            val rejectReasonsBefore = snapshotRejectReasons(sourceStats)

            // c9（I-3）：页内到点单独标记 —— 部分页按「进入该页」落盘，停止原因按 TIME_BUDGET 命名。
            var timeBudgetExpired = false
            var limitReason: String? = null
            // 01（I-3）：本页是否有补证未完成（部分/失败）；有则本页不推进、不记成功。
            var identityRepairFailedInPage = false
            // 05（I-3）：本页是否有可重试登记失败（STALE/FAILED）；有则本页不推进、不记成功。
            var personRegistrationFailedInPage = false
            val dedupContext = DedupPageContext(deadline, batchNumber)
            for (record in records) {
                if (progressStore.isCancelled("EXPERT_DISCOVERY")) break
                if (recordsProcessed >= orcidLimit) {
                    limitReason = DiscoveryStopReason.SOURCE_LIMIT
                    break
                }
                if (timeBudgetReached(deadline)) { timeBudgetExpired = true; break }
                stats.refreshGlobalCounts()
                if (stats.totalAuthors >= discoveryProperties.maxAuthorsPerRun) {
                    limitReason = DiscoveryStopReason.GLOBAL_AUTHOR_LIMIT
                    break
                }
                sourceStats.papersSearched++
                sourceStats.fulltextObtained++
                recordsProcessed++

                val authorEmails = orcid.orcidRecordToAuthorEmails(record)

                for (authorEmail in authorEmails) {
                    stats.refreshGlobalCounts()
                    if (stats.totalAuthors >= discoveryProperties.maxAuthorsPerRun) {
                        limitReason = DiscoveryStopReason.GLOBAL_AUTHOR_LIMIT
                        break
                    }
                    sourceStats.authorsExtracted++

                    val identityReject = identityRejection(authorEmail)
                    if (identityReject != null) {
                        sourceStats.filterReasons.merge(identityReject, 1) { a, b -> a + b }
                        sourceStats.filtered++
                        continue
                    }
                    val emailResult = emailValidationService.validate(authorEmail.email)
                    if (!emailResult.valid) { sourceStats.emailsRejected++; continue }
                    sourceStats.emailsValid++

                    val authorEnqueueBefore = sourceStats.failureReasons[ENRICHMENT_ENQUEUE_FAILED] ?: 0
                    fun deferAuthor(dedupFailed: Boolean = false) {
                        var afterRaw: (() -> ConsumeOutcomeResult)? = null
                        deferConsumption(dedupContext, sourceStats, dedupFailed) {
                            afterRaw?.invoke() ?: consumeOutcomeInternal(listOf(authorEmail), null, null, true, 0, orcid.sourceName,
                                stats, sourceStats, verification, record.orcidId, orcidIdentityFactory(record),
                                dedupContext, countEvidence = false, countAuthor = false, resumeAfterRaw = { afterRaw = it })
                        }
                    }

                    // I-1（08）：与论文路径对称 —— 重复命中只按匹配文档真实 `_id` 补建缺失任务。
                    val duplicate = when (val emailDedup = existsInRawIndexByEmail(authorEmail.email, sourceStats, deadline, batchNumber)) {
                        is DedupResult.Exists -> emailDedup
                        is DedupResult.Error -> {
                            sourceStats.dedupErrors++
                            if (emailDedup.retryable) deferAuthor(dedupFailed = true)
                            else dedupContext.permanentFailure = true
                            continue
                        }
                        DedupResult.NotFound -> null
                    }
                    if (duplicate != null) {
                        sourceStats.duplicates++
                        val disposition = recordIdentityDuplicate(duplicate, authorEmail, sourceStats, orcid.sourceName, execId,
                            record.orcidId)
                        if (disposition.retryable) identityRepairFailedInPage = true
                        if (disposition.person?.retryable == true) personRegistrationFailedInPage = true
                        if (disposition.retryable || disposition.person?.retryable == true ||
                            (sourceStats.failureReasons[ENRICHMENT_ENQUEUE_FAILED] ?: 0) > authorEnqueueBefore) deferAuthor()
                        continue
                    }

                    val profile = buildOrcidProfile(record, authorEmail, emailResult.level)
                    val esDocId = ExpertIdGenerator.generate(null, DiscoveryIdentity.normalizedEmail(authorEmail.email))
                    if (archiveGuard?.isIdentityArchived(esDocId) == true) {
                        sourceStats.filterReasons.merge("EXPERT_ARCHIVED", 1, Int::plus)
                        sourceStats.filtered++
                        continue
                    }
                    val registration = try {
                        verificationRegistration?.reserve(verification, esDocId, profile, orcid.sourceName, record.orcidId)
                            ?: DiscoveryRegistration()
                    } catch (e: DiscoveryRegistrationException) {
                        sourceStats.failureReasons.merge("VERIFICATION_REGISTRATION_FAILED", 1, Int::plus)
                        personRegistrationFailedInPage = true
                        deferAuthor()
                        continue
                    }
                    if (registration.protected) continue
                    // I-2: eligibility, RAW and admission all consume the profile frozen by registration.
                    val finalProfile = registration.preparedProfile ?: profile
                    val eligibility = eligibilityService.evaluateEligibility(finalProfile)
                    val filterResult = if (eligibility.eligible) "PASSED" else "REJECTED"
                    val rejectReasons = if (eligibility.eligible) emptyList() else eligibility.rejectReasons
                    val profileMap = toIndexMap(finalProfile, null, esDocId, filterResult, rejectReasons)
                    val (written, forbiddenExhausted) = DiscoveryEsRetry.captureForbiddenExhaustion {
                        expertIndexWriterService.indexToRaw(esDocId, profileMap)
                    }
                    if (!written) {
                        sourceStats.rawWriteFailed++
                        if (forbiddenExhausted) dedupContext.permanentFailure = true else deferAuthor()
                        continue
                    }
                    sourceStats.indexed++
                    val afterRaw = afterRawConsumption(esDocId, finalProfile, eligibility, profileMap,
                        registration, orcid.sourceName, verification, sourceStats)
                    val followup = afterRaw()
                    if (followup.identityRepairFailed || followup.registrationFailed) personRegistrationFailedInPage = true
                    if (followup.enqueueFailed || followup.identityRepairFailed || followup.registrationFailed)
                        deferConsumption(dedupContext, sourceStats, retry = afterRaw)
                }
                if (limitReason != null) break
            }

            val batchProcessed = recordsProcessed - recordsProcessedBeforeBatch
            val batchPassed = sourceStats.indexed - indexedBefore
            val batchRejected = batchProcessed - batchPassed
            val batchRejectReasons = computeBatchRejectReasons(
                rejectReasonsBefore,
                snapshotRejectReasons(sourceStats)
            )

            stats.refreshGlobalCounts()
            val persistedBatchNumber = stats.nextBatchSeq()
            progressStore.update("EXPERT_DISCOVERY", TaskProgress(
                taskType = "EXPERT_DISCOVERY", status = "RUNNING",
                batchNumber = persistedBatchNumber,
                processedCount = recordsProcessed.toLong(),
                totalCount = orcidLimit.toLong(),
                message = "[${orcid.sourceName}] 批次 $batchNumber: 记录 $recordsProcessed/$orcidLimit, 收录 ${sourceStats.indexed}, 晋升 ${sourceStats.promoted}",
                details = buildProgressDetails(stats, orcid.sourceName, "API_FIELD"),
                errors = snapshotErrors(stats),
                batchProcessed = batchProcessed,
                batchPassed = batchPassed,
                batchRejected = batchRejected.coerceAtLeast(0),
                batchRejectReasons = batchRejectReasons
            ), execId)

            val pageFullyConsumed = recordsProcessed - recordsProcessedBeforeBatch == records.size
            val rawWriteFailedInPage = sourceStats.rawWriteFailed - rawWriteFailedBefore
            val enqueueFailedInPage = (sourceStats.failureReasons[ENRICHMENT_ENQUEUE_FAILED] ?: 0) - enqueueFailedBefore
            val dedupErrorsInPage = sourceStats.dedupErrors - dedupErrorsBefore
            if (rawWriteFailedInPage > 0) {
                log.warn("[{}] 批次 {} 内有 {} 条记录 RAW 写入失败，保留进入该页的 offset 以便重放",
                    orcid.sourceName, batchNumber, rawWriteFailedInPage)
            }
            if (enqueueFailedInPage > 0) {
                log.warn("[{}] 批次 {} 内有 {} 条补全任务入队失败，保留进入该页的 offset 以便重放补建",
                    orcid.sourceName, batchNumber, enqueueFailedInPage)
            }
            if (pageFullyConsumed && limitReason == null && !timeBudgetExpired && requestStop(deadline) == null &&
                !dedupContext.permanentFailure && dedupContext.pending.isNotEmpty()) {
                retryPending = planDeferredRecovery(recoveryGroupsScheduled,
                    if (dedupErrorsInPage > 0) "DEDUP_" + failureReasonCode(sourceStats) else "CONSUME_INCOMPLETE",
                    resumeCursor, sourceStats.papersSearched, batchNumber)?.copy(
                        consumePending = pendingConsumption(dedupContext, sourceStats), consumedNextCursor = page.nextCursor,
                        retryAllowed = { !dedupContext.permanentFailure })
                if (retryPending != null) {
                    stopReason = DiscoveryStopReason.RETRY_WAIT
                    break
                }
            }
            if (pageFullyConsumed && limitReason == null && !timeBudgetExpired && rawWriteFailedInPage == 0 &&
                enqueueFailedInPage == 0 && dedupErrorsInPage == 0 && !identityRepairFailedInPage &&
                !personRegistrationFailedInPage) {
                // I-2: 推进量由数据源按原始返回条数算好（不受邮箱过滤影响），这里只搬运它的游标。
                cursor = page.nextCursor
                persistCheckpoint(
                    cursor,
                    if (cursor == null) DiscoveryStopReason.EXHAUSTED else DiscoveryStopReason.PAGE_CONSUMED,
                    cursor == null
                )
                if (exhausted) break
                retryPending = pageContinuation(recoveryGroupsScheduled, cursor, sourceStats.papersSearched, batchNumber)
                break
            } else {
                // I-1: partial, interrupted, or failed pages retain their entering offset.
                persistCheckpoint(
                    resumeCursor,
                    when {
                        progressStore.isCancelled("EXPERT_DISCOVERY") -> DiscoveryStopReason.CANCELLED
                        rawWriteFailedInPage > 0 -> DiscoveryStopReason.RAW_WRITE_INCOMPLETE
                        enqueueFailedInPage > 0 -> DiscoveryStopReason.ENQUEUE_INCOMPLETE
                        requestStop(deadline) != null -> requestStop(deadline)!!
                        dedupErrorsInPage > 0 -> DiscoveryStopReason.DEDUP_INCOMPLETE
                        identityRepairFailedInPage -> DiscoveryStopReason.IDENTITY_REPAIR_INCOMPLETE
                        personRegistrationFailedInPage -> DiscoveryStopReason.PERSON_REGISTRATION_INCOMPLETE
                        timeBudgetExpired -> DiscoveryStopReason.TIME_BUDGET
                        limitReason != null -> limitReason!!
                        else -> DiscoveryStopReason.PAGE_PARTIAL
                    },
                    false
                )
                break
            }
        }

        val elapsed = System.currentTimeMillis() - sourceStartTime
        sourceStats.elapsedMs += elapsed
        persistCheckpoint(resumeCursor, stopReason, exhausted)
        sourceStats.pendingWork = !exhausted
        sourceStats.stopReason = stopReason
        sourceStats.retry = retryPending?.takeUnless { it.reason == "PAGE_CONTINUATION" }
            ?.let { SourceRetryState(it.round, it.maxRounds, it.nextRetryAt.toString(), it.reason) }
            ?: sourceStats.retry?.copy(nextRetryAt = null)

        log.info("[{}] 完成: 耗时 ${elapsed}ms | " +
            "漏斗: 记录 ${recordsProcessed} → 邮箱 ${sourceStats.authorsExtracted}" +
            " → 有效 ${sourceStats.emailsValid} (无效 ${sourceStats.emailsRejected})" +
            " → 去重后 ${sourceStats.indexed} (重复 ${sourceStats.duplicates})" +
            " → 收录L3 ${sourceStats.indexed} → 晋升L2 ${sourceStats.promoted}" +
            " (过滤（含身份未确认） ${sourceStats.filtered}, 过滤原因 ${sourceStats.filterReasons})" +
            (if (sourceStats.failureReasons.isNotEmpty()) ", 失败原因 ${sourceStats.failureReasons}" else ""),
            orcid.sourceName)

        return SourceRunOutcome(resumeCursor, exhausted, stopReason, retryPending)
    }

    /** I-1/I-2（01b）：ORCID 的 `institution-name` 只表达来源关联，不证明当前雇主/职位，也不是国籍证据。 */
    private fun buildOrcidProfile(record: OrcidDataSource.OrcidRecord, authorEmail: AuthorEmail, emailVerifiedLevel: Int): ExpertProfile {
        return ExpertProfile(
            orcidId = record.orcidId,
            email = DiscoveryIdentity.normalizedEmail(authorEmail.email),
            givenNames = record.givenNames,
            familyNames = record.familyNames,
            country = null,
            keyword = null, employment = null,
            institution = record.institutionName, lastPublicationYear = null,
            emailSource = "ORCID_PUBLIC", emailVerifiedLevel = emailVerifiedLevel, dataSource = "ORCID",
            externalIds = objectMapper.writeValueAsString(mapOf("orcid" to authorEmail.orcidId)),
            identityVerification = proofFor(authorEmail)
        // 02（I-1/I-2）：ORCID 证据只能基于 01b 的「唯一机构」判定（机构为 null 时本函数原样返回）。
        ).withInstitutionEvidence(DiscoveryIdentity.EVIDENCE_SOURCE_ORCID)
    }

    private data class PaperExtraction(
        val outcome: EmailExtractionOutcome?,
        val extractionError: String?
    )

    private fun extractOutcome(
        paper: PaperMetadata,
        source: AcademicDataSource,
        sampleContext: DiscoverySampleContext?
    ): PaperExtraction {
        return try {
            val outcome = capturePaper(paper, source, sampleContext,
                envelopeForPaper(source.sourceName, paper, Int.MAX_VALUE).itemKey)
            PaperExtraction(outcome, null)
        } catch (e: Exception) {
            if (e is PaperArchiveBlockedException) throw e
            PaperExtraction(null, e.message ?: e.javaClass.simpleName)
        }
    }

    private fun capturePaper(paper: PaperMetadata, source: AcademicDataSource,
                             context: DiscoverySampleContext?, paperKey: String): EmailExtractionOutcome {
        val extract = {
            if (source.sourceName == "OPENALEX" && context?.valid() == true && sampleCapture != null) {
                sampleCapture.capture(context, paper) { source.extractAuthorEmails(paper) }
            } else source.extractAuthorEmails(paper)
        }
        return archiveCapture?.capture(context, paperKey, paper, extract) ?: extract()
    }

    /** I-7（c2）：RAW 晋升扫描 + 邮箱补全的**唯一**入口（旧 `discover(includeRawScan=true)` 与队列窗口共用同一门禁）。 */
    fun runRawScan(backfillLimit: Int = 100) {
        try {
            revalidationService.promoteEligibleRawExperts()
        } catch (e: Exception) {
            log.warn("Failed to run RAW promotion scan during discovery", e)
        }
        try {
            backfillRawEmailsAndPromote(backfillLimit)
        } catch (e: Exception) {
            log.warn("Failed to run RAW email backfill during discovery", e)
        }
    }

    /** I-4（c2）：消费一条工作时**唯一**的身份构造差异点 —— 论文走 [buildProfile]+论文主键，
     * ORCID 记录走 [buildOrcidProfile]+ORCID 主键。门禁（邮箱校验/身份去重/资格/RAW 写/晋升/补全入队）
     * 只有一份实现，论文路径与队列路径共用，绝不复制。
     */
    private fun interface ConsumeIdentityFactory {
        fun create(authorEmail: AuthorEmail, emailVerifiedLevel: Int): ConsumeIdentity
    }

    private data class ConsumeIdentity(
        val profile: ExpertProfile,
        val esDocId: String,
        /** `toIndexMap` 的论文上下文；ORCID 记录为 null（与旧 ORCID 路径逐字一致）。 */
        val paper: PaperMetadata?
    )

    private fun paperIdentityFactory(paper: PaperMetadata): ConsumeIdentityFactory =
        ConsumeIdentityFactory { authorEmail, emailVerifiedLevel ->
            ConsumeIdentity(
                profile = buildProfile(paper, authorEmail, emailVerifiedLevel),
                esDocId = ExpertIdGenerator.generate(null, DiscoveryIdentity.normalizedEmail(authorEmail.email)),
                paper = paper
            )
        }

    private fun orcidIdentityFactory(record: OrcidDataSource.OrcidRecord): ConsumeIdentityFactory =
        ConsumeIdentityFactory { authorEmail, emailVerifiedLevel ->
            ConsumeIdentity(
                profile = buildOrcidProfile(record, authorEmail, emailVerifiedLevel),
                esDocId = ExpertIdGenerator.generate(null, DiscoveryIdentity.normalizedEmail(authorEmail.email)),
                paper = null
            )
        }

    private fun parallelExtractOutcomes(
        papers: List<PaperMetadata>,
        source: AcademicDataSource,
        sampleContext: DiscoverySampleContext?
    ): List<Pair<PaperMetadata, PaperExtraction>> {
        if (papers.isEmpty()) return emptyList()
        val trafficSession = DiscoveryTrafficMeter.currentSession()
        fun extract(paper: PaperMetadata): PaperExtraction = if (trafficSession == null) {
            extractOutcome(paper, source, sampleContext)
        } else {
            DiscoveryTrafficMeter.measure(trafficSession, source.sourceName, DiscoveryTrafficMeter.Category.FULLTEXT) {
                extractOutcome(paper, source, sampleContext)
            }
        }
        if (discoveryProperties.fetchConcurrency <= 1) {
            return papers.map { it to extract(it) }
        }
        val futures = papers.map { paper ->
            paper to CompletableFuture.supplyAsync({ extract(paper) }, discoveryFetchExecutor)
        }
        var firstFailure: Throwable? = null
        val results = mutableListOf<Pair<PaperMetadata, PaperExtraction>>()
        futures.forEach { (paper, future) ->
            try { results.add(paper to future.join()) }
            catch (e: java.util.concurrent.CompletionException) {
                val cause = e.cause ?: e
                if (firstFailure == null || (cause is PaperArchiveBlockedException && firstFailure !is PaperArchiveBlockedException)) firstFailure = cause
            }
        }
        firstFailure?.let { throw it }
        return results
    }

    private fun consumeOutcome(
        paper: PaperMetadata,
        extraction: PaperExtraction,
        source: AcademicDataSource,
        stats: DiscoveryStats,
        sourceStats: SourceStats,
        verification: DiscoveryVerificationExecution,
        sourceItemKey: String,
        dedupContext: DedupPageContext? = null
    ): ConsumeOutcomeResult {
        if (extraction.extractionError != null) {
            stats.errors += "[${source.sourceName}] 提取失败: ${extraction.extractionError}"
            sourceStats.failureReasons.merge("EXTRACTION_EXCEPTION", 1) { a, b -> a + b }
            return ConsumeOutcomeResult(extractionFailed = true, failureReasons = mapOf("EXTRACTION_EXCEPTION" to 1))
        }
        val outcome = extraction.outcome!!
        return consumeOutcomeInternal(
            authorEmails = outcome.emails,
            failureReason = outcome.failureReason,
            downloadFailureCategory = outcome.downloadFailureCategory,
            contentObtained = outcome.resolvedFulltextObtained(),
            httpRequests = outcome.httpRequests,
            sourceName = source.sourceName,
            stats = stats,
            sourceStats = sourceStats,
            verification = verification,
            sourceItemKey = sourceItemKey,
            identityFactory = paperIdentityFactory(paper),
            dedupContext = dedupContext
        )
    }

    internal var paperReprocessAfterEffect: (String) -> Unit = {}
    /** Retained-body backfill only; the normal consumer still owns validation, dedup and every write. */
    internal fun consumeArchivedPaper(paper: PaperMetadata, authorEmails: List<AuthorEmail>, sourceName: String,
        originalPaperKey: String, newExecutionContext: DiscoveryVerificationExecution): ConsumeOutcomeResult {
        val archived = requireNotNull(newExecutionContext.archivedPaper) { "ARCHIVED_CONTEXT_REQUIRED" }
        require(newExecutionContext.executionId != null && newExecutionContext.run != null)
        require(newExecutionContext.executionId != archived.source.sourceExecutionId)
        require(sourceName == paper.source && sourceName == archived.source.sourceName &&
            originalPaperKey == archived.source.sourceItemKey)
        // The permit has a private constructor and is minted only by the production body parser.
        archived.parsed.requireMatches(paper, authorEmails, archived.source)
        if (archived.parent != null) requireNotNull(verificationRegistration) { "VERIFICATION_UNAVAILABLE" }
        val stats = DiscoveryStats()
        return consumeOutcomeInternal(authorEmails, null, null, true, 0, sourceName, stats,
            stats.getOrCreateSourceStats(sourceName, "ARCHIVE_REUSE"), newExecutionContext, originalPaperKey,
            paperIdentityFactory(paper))
    }

    /**
     * I-4：消费（写入/晋升/补全入队）的唯一门禁实现，旧流程与队列共同调用。
     *
     * 返回值把旧流程里被吞掉的**可重试写失败**显式表达出来（RAW 写失败、补全入队失败、去重查询失败），
     * 队列据此不把 job 置为成功；旧流程 [consumeOutcome] 忽略返回值，统计语义逐字不变。
     */
    private fun consumeOutcomeInternal(
        authorEmails: List<AuthorEmail>,
        failureReason: String?,
        downloadFailureCategory: String?,
        contentObtained: Boolean,
        httpRequests: Int,
        sourceName: String,
        stats: DiscoveryStats,
        sourceStats: SourceStats,
        verification: DiscoveryVerificationExecution,
        sourceItemKey: String,
        identityFactory: ConsumeIdentityFactory,
        dedupContext: DedupPageContext? = null,
        countEvidence: Boolean = true,
        countAuthor: Boolean = true,
        resumeAfterRaw: ((() -> ConsumeOutcomeResult) -> Unit)? = null
    ): ConsumeOutcomeResult {
        val executionId = verification.executionId
        if (countEvidence) sourceStats.fulltextAttempted++
        if (countEvidence) sourceStats.apiRequests += httpRequests

        if (failureReason != null) {
            sourceStats.failureReasons.merge(failureReason, 1) { a, b -> a + b }
            if (failureReason == "PDF_DOWNLOAD_FAILED") sourceStats.pdfDownloadFailed++
            if (failureReason == "PDF_PARSE_FAILED") sourceStats.pdfParseFailed++
        }
        // c10（I-3）：下载失败按低基数类别分桶（HTTP_403/404/429/5XX/4XX、TLS_ERROR、TIMEOUT、
        // INVALID_CONTENT、NETWORK_ERROR），随 failureReasons 进入任务 details_json。
        downloadFailureCategory?.let { category ->
            sourceStats.failureReasons.merge(category, 1) { a, b -> a + b }
        }

        if (authorEmails.isEmpty()) {
            if (failureReason == "NO_PMC_ID" || failureReason == "NO_DOI") {
                sourceStats.papersSkippedNoId++
            } else if (contentObtained) {
                // PDF/XML 取到内容但没有邮箱：内容获取成功、无邮箱单列。HTML 也计入这里，
                // 但取到的 HTML 不保证就是论文全文，故以 NO_EMAIL_IN_HTML 单列原因保留区分度。
                sourceStats.noEmailInFulltext++
                sourceStats.fulltextObtained++
            } else {
                // PDF_DOWNLOAD_FAILED, PDF_PARSE_FAILED, NO_FULLTEXT, 超时/超限等 —— fulltext not obtained
            }
            return ConsumeOutcomeResult(
                fulltextAttempted = true,
                fulltextObtained = contentObtained,
                noEligibleEmail = true,
                failureReasons = snapshotFailureReasons(sourceStats)
            )
        }

        if (countEvidence) sourceStats.fulltextObtained++

        var emailsValid = 0
        var indexed = 0
        var duplicates = 0
        var promoted = 0
        var rawWriteFailed = false
        var enqueueFailed = false
        var dedupFailed = false
        var identityRepairFailed = false
        var verificationFailed = false
        val personCounts = PersonRegistrationCounts()
        val enqueueFailedBefore = sourceStats.failureReasons[ENRICHMENT_ENQUEUE_FAILED] ?: 0

        for (authorEmail in authorEmails) {
            verificationRegistration?.requirePaperPermission(verification)
            stats.refreshGlobalCounts()
            if (countAuthor && stats.totalAuthors >= discoveryProperties.maxAuthorsPerRun) break
            if (countAuthor) sourceStats.authorsExtracted++

            val identityReject = identityRejection(authorEmail)
            if (identityReject != null) {
                sourceStats.filterReasons.merge(identityReject, 1) { a, b -> a + b }
                sourceStats.filtered++
                continue
            }
            val emailResult = emailValidationService.validate(authorEmail.email)
            if (!emailResult.valid) { sourceStats.emailsRejected++; continue }
            if (countAuthor) sourceStats.emailsValid++
            emailsValid++

            val authorEnqueueBefore = sourceStats.failureReasons[ENRICHMENT_ENQUEUE_FAILED] ?: 0
            fun deferAuthor(dedupFailed: Boolean = false) {
                var afterRaw: (() -> ConsumeOutcomeResult)? = null
                if (countAuthor) deferConsumption(dedupContext, sourceStats, dedupFailed) {
                    afterRaw?.invoke() ?: consumeOutcomeInternal(listOf(authorEmail), null, null, true, 0, sourceName,
                        stats, sourceStats, verification, sourceItemKey, identityFactory, dedupContext,
                        countEvidence = false, countAuthor = false, resumeAfterRaw = { afterRaw = it })
                }
            }

            // I-1（08）：重复命中时只按匹配文档的真实 `_id` 补建缺失任务，不重写整份专家、不算新增。
            val duplicate = when (val emailDedup = existsInRawIndexByEmail(authorEmail.email, sourceStats, dedupContext?.deadline, dedupContext?.batchNumber ?: 0)) {
                is DedupResult.Exists -> emailDedup
                is DedupResult.Error -> {
                    sourceStats.dedupErrors++
                    dedupFailed = true
                    if (emailDedup.retryable) deferAuthor(dedupFailed = true)
                    else dedupContext?.permanentFailure = true
                    continue
                }
                DedupResult.NotFound -> null
            }
            var ownedRegistration: DiscoveryRegistration? = null
            if (duplicate != null) {
                if (countAuthor) sourceStats.duplicates++
                duplicates++
                if (verification.archivedPaper?.parent != null) {
                    // Crash recovery is not the generic duplicate repair path. A foreign RAW is never adopted.
                    ownedRegistration = duplicate.docId?.let {
                        verificationRegistration?.ownedPaperRegistration(verification, it, authorEmail)
                    }
                    if (ownedRegistration == null) {
                        sourceStats.failureReasons.merge("PAPER_REPROCESS_FOREIGN_DUPLICATE", 1, Int::plus)
                        continue
                    }
                } else {
                    val disposition = recordIdentityDuplicate(duplicate, authorEmail, sourceStats, sourceName, executionId, sourceItemKey)
                    if (disposition.retryable) identityRepairFailed = true
                    personCounts.fold(disposition.person)
                    if (disposition.retryable || disposition.person?.retryable == true ||
                        (sourceStats.failureReasons[ENRICHMENT_ENQUEUE_FAILED] ?: 0) > authorEnqueueBefore) deferAuthor()
                    continue
                }
            }

            val identity = identityFactory.create(authorEmail, emailResult.level)
            if (archiveGuard?.isIdentityArchived(identity.esDocId, identity.profile.orcidId) == true) {
                sourceStats.filterReasons.merge("EXPERT_ARCHIVED", 1, Int::plus)
                sourceStats.filtered++
                continue
            }
            val registration = try {
                verificationRegistration?.requirePaperPermission(verification)
                ownedRegistration ?: verificationRegistration?.reserve(verification, identity.esDocId, identity.profile, sourceName, sourceItemKey,
                    identity.paper)
                    ?: DiscoveryRegistration()
            } catch (e: DiscoveryRegistrationException) {
                sourceStats.failureReasons.merge("VERIFICATION_REGISTRATION_FAILED", 1, Int::plus)
                verificationFailed = true
                deferAuthor()
                continue
            }
            if (registration.protected) {
                registration.conflictReason?.let { sourceStats.failureReasons.merge(it, 1, Int::plus) }
                continue
            }
            verificationRegistration?.recordPaperEffect(verification, registration, identity.esDocId, "RESERVED")
            // I-2: eligibility, RAW and admission all consume the profile frozen by registration.
            val finalProfile = registration.preparedProfile ?: identity.profile
            val eligibility = eligibilityService.evaluateEligibility(finalProfile)
            val filterResult = if (eligibility.eligible) "PASSED" else "REJECTED"
            val rejectReasons = if (eligibility.eligible) emptyList() else eligibility.rejectReasons
            val profileMap = toIndexMap(finalProfile, identity.paper, identity.esDocId, filterResult, rejectReasons)
            if (ownedRegistration == null) {
                verificationRegistration?.requirePaperPermission(verification)
                val (written, forbiddenExhausted) = DiscoveryEsRetry.captureForbiddenExhaustion {
                    expertIndexWriterService.indexToRaw(identity.esDocId, profileMap)
                }
                if (!written) {
                    sourceStats.rawWriteFailed++
                    rawWriteFailed = true
                    if (forbiddenExhausted) dedupContext?.permanentFailure = true else deferAuthor()
                    continue
                }
                sourceStats.indexed++
                indexed++
                if (verification.archivedPaper?.parent != null) paperReprocessAfterEffect("AFTER_RAW")
                verificationRegistration?.recordPaperEffect(verification, registration, identity.esDocId, "RAW")
            }
            val afterRaw = afterRawConsumption(identity.esDocId, finalProfile, eligibility, profileMap,
                registration, sourceName, verification, sourceStats)
            val followup = afterRaw()
            promoted += followup.promoted
            personCounts.created += followup.personCreated
            personCounts.attached += followup.personAttached
            personCounts.needsReview += followup.personNeedsReview
            personCounts.scopeConflict += followup.personScopeConflict
            personCounts.failed = personCounts.failed || followup.registrationFailed
            verificationFailed = verificationFailed || followup.identityRepairFailed
            if (followup.enqueueFailed || followup.identityRepairFailed || followup.registrationFailed) {
                if (countAuthor) deferConsumption(dedupContext, sourceStats, retry = afterRaw)
                else resumeAfterRaw?.invoke(afterRaw)
            }
        }

        enqueueFailed = (sourceStats.failureReasons[ENRICHMENT_ENQUEUE_FAILED] ?: 0) > enqueueFailedBefore
        return ConsumeOutcomeResult(
            fulltextAttempted = true,
            fulltextObtained = true,
            noEligibleEmail = false,
            emailsValid = emailsValid,
            indexedExperts = indexed,
            duplicateExperts = duplicates,
            promoted = promoted,
            rawWriteFailed = rawWriteFailed,
            enqueueFailed = enqueueFailed,
            dedupFailed = dedupFailed,
            identityRepairFailed = identityRepairFailed || verificationFailed,
            personCreated = personCounts.created,
            personAttached = personCounts.attached,
            personNeedsReview = personCounts.needsReview,
            personScopeConflict = personCounts.scopeConflict,
            registrationFailed = personCounts.failed,
            failureReasons = snapshotRejectReasons(sourceStats)
        )
    }


    /**
     * The RAW create has already succeeded. Keep each downstream acknowledgement in this closure:
     * retries never search for the expert again (ES search can lag GET), recreate RAW, or recount authors.
     * Durable paper-reprocess receipts remain the authority when a later execution reconstructs this closure.
     */
    private fun afterRawConsumption(docId: String, profile: ExpertProfile, eligibility: EligibilityResult,
        profileMap: Map<String, Any?>, registration: DiscoveryRegistration, sourceName: String,
        verification: DiscoveryVerificationExecution, stats: SourceStats): () -> ConsumeOutcomeResult {
        val paper = verification.archivedPaper
        val effects = paper?.takeIf { it.parent != null }?.target?.result?.path("effects")
        var enqueued = effects?.path("ENRICHMENT_ENQUEUED")?.asBoolean() == true
        var activated = effects?.path("ACTIVATED")?.asBoolean() == true
        var admissionAttempted = false
        val personReceipt = paper?.target?.result?.path("personRegistration")
        val personRetryable = if (personReceipt?.has("retryable") == true) personReceipt.path("retryable").asBoolean()
            else paper?.target?.result?.path("consumeOutcome")?.path("registrationFailed")?.asBoolean() == true
        var personComplete = effects?.path("PERSON_ATTEMPTED")?.asBoolean() == true && !personRetryable
        return attempt@{
            verificationRegistration?.requirePaperPermission(verification)
            if (!enqueued) {
                val before = stats.failureReasons[ENRICHMENT_ENQUEUE_FAILED] ?: 0
                enqueueEnrichmentJob(docId, sourceName, verification.executionId, stats)
                if ((stats.failureReasons[ENRICHMENT_ENQUEUE_FAILED] ?: 0) == before) {
                    verificationRegistration?.recordPaperEffect(verification, registration, docId, "ENRICHMENT_ENQUEUED")
                    enqueued = true
                }
            }
            if (!activated) {
                try {
                    verificationRegistration?.requirePaperPermission(verification)
                    if (registration.item == null || registration.item.state == VerificationState.RESERVED)
                        verificationRegistration?.activate(registration)
                    verificationRegistration?.recordPaperEffect(verification, registration, docId, "ACTIVATED")
                    if (paper?.parent != null) paperReprocessAfterEffect("AFTER_ACTIVATE")
                    activated = true
                } catch (e: DiscoveryRegistrationException) {
                    stats.failureReasons.merge("VERIFICATION_REGISTRATION_FAILED", 1, Int::plus)
                    return@attempt ConsumeOutcomeResult(enqueueFailed = !enqueued, identityRepairFailed = true,
                        failureReasons = snapshotRejectReasons(stats))
                }
            }
            var promoted = 0
            if (!admissionAttempted) {
                if (registration.item == null && admitDiscoveryExpert(docId, profile, eligibility, profileMap, stats) ==
                    AdmissionDisposition.PROMOTED) promoted = 1
                admissionAttempted = true
            }
            val counts = PersonRegistrationCounts()
            if (!personComplete) {
                verificationRegistration?.requirePaperPermission(verification)
                val result = registerPerson(sourceName, docId, stats)
                counts.fold(result)
                verificationRegistration?.recordPaperEffect(verification, registration, docId, "PERSON_ATTEMPTED", result)
                if (paper?.parent != null) paperReprocessAfterEffect("AFTER_PERSON")
                personComplete = result?.retryable != true
            }
            ConsumeOutcomeResult(promoted = promoted, enqueueFailed = !enqueued,
                personCreated = counts.created, personAttached = counts.attached,
                personNeedsReview = counts.needsReview, personScopeConflict = counts.scopeConflict,
                registrationFailed = !personComplete, failureReasons = snapshotRejectReasons(stats))
        }
    }

    // ------------------------------------------------------------------
    // c2（I-1/I-2/I-4/I-6）：持久化队列的采集 / 抽取 / 消费接缝
    //
    // 这三个方法把「取一页」「抽一条」「消费一条」变成可以分开调用、分开持久化的接缝：
    // 取数与处理因此彻底解耦（R-1），而门禁（邮箱校验 / 身份去重 / 资格 / RAW 写 / 晋升 /
    // 补全入队）仍然只有 [consumeOutcomeInternal] 一份实现。
    // ------------------------------------------------------------------

    /**
     * I-1/I-6：本查询下**实际参与**的来源名（已启用 + 未被学科范围排除）。
     * 队列 API 只接受这里返回过的名字，绝不接受任意 source 字符串。
     */
    fun queueSourceNames(criteria: PaperSearchCriteria): List<String> {
        val normalized = queueCriteria(criteria)
        return resolveEnabledSources(normalized).map { it.sourceName } + orcidQueueSourceNames(normalized)
    }

    /**
     * I-1/I-6：ORCID **不在** [resolveEnabledSources] 的论文来源注册表里（它走独立的分页协议），
     * 因此队列必须显式按同一套规则纳入它：显式指定来源时必须被点名，且不得被学科范围排除。
     */
    private fun orcidQueueSourceNames(criteria: PaperSearchCriteria): List<String> {
        val orcid = orcidProvider.getIfAvailable() ?: return emptyList()
        if (criteria.sources.isNotEmpty() && !criteria.sources.contains(orcid.sourceName)) return emptyList()
        if (orcid.sourceName in SubjectScopeCatalog.excludedSources(criteria.subjectScope)) return emptyList()
        return listOf(orcid.sourceName)
    }

    /** I-1/I-6：来源名是否是**已校验**的 ORCID（它不在论文来源注册表里，协议也不同）。 */
    private fun isQueueOrcidSource(criteria: PaperSearchCriteria, sourceName: String): Boolean =
        orcidQueueSourceNames(queueCriteria(criteria)).contains(sourceName)

    /**
     * I-1：队列查询的**唯一**规范化入口 —— 固定 `scope=RND_TARGET`（与旧定时运行同一学科范围）、
     * 清空临时游标。所有 hash / 取数 / 抽取 / 消费都从这里出发，因此 stream 身份与实际查询永不脱节。
     */
    private fun queueCriteria(criteria: PaperSearchCriteria): PaperSearchCriteria =
        criteria.copy(subjectScope = SubjectScopeCatalog.RND_TARGET, cursor = null)

    /**
     * I-1：某一来源的规范化 query_hash —— 覆盖关键词、机构、国家排除、年份、OA、scope、页大小
     * 与**本源自己的名字**，与其他 sources 的排列/省略方式无关（sources 恒归一为 `[sourceName]`）。
     * 同一个来源在不同书写顺序/是否显式列出的条件下得到同一个 hash，因此 stream 身份稳定。
     */
    fun queueQueryHash(sourceName: String, criteria: PaperSearchCriteria): String {
        require(sourceName.isNotBlank()) { "队列来源名不得为空" }
        val canonical = DiscoveryCheckpointCodec.sourceCanonicalCriteria(sourceName,
            queueCriteria(criteria).copy(sources = listOf(sourceName))
        )
        return sha256Hex(canonical)
    }

    /**
     * I-1：旧 v2 消费游标只用于**首次种子**，且只在完整条件可确认匹配时给出。
     *
     * 候选是恰好两种旧书写方式：显式单源（`sources=[source]`）与旧定时运行的「全部启用来源」
     * （`sources=[]`）—— 数据源的查询构造不读 `criteria.sources`，所以这两种书写对**本源**等价。
     *
     * - 两条都找不到 → null（无法确认 → 从头保守重放）；
     * - 任一条是 `EXHAUSTED`（没有游标）→ null：不能把「旧流程已翻到底」当成新流的穷尽，
     *   否则会静默漏采；
     * - 两条都存在且游标不同 → null：**禁止挑最大游标**，从头保守重放；
     * - 结论唯一时才返回该游标。
     */
    fun queueLegacySeedCursor(sourceName: String, criteria: PaperSearchCriteria): String? {
        if (sourceName.isBlank()) return null
        val normalized = queueCriteria(criteria)
        val forms = listOf(
            normalized.copy(sources = listOf(sourceName)),
            normalized.copy(sources = emptyList())
        )
        val checkpoints = forms.mapNotNull { form ->
            val key = DiscoveryCheckpointCodec.sourceKey(sourceName, form)
            val stored = try {
                cursorRepository.findBySourceName(key)?.cursorValue
            } catch (e: Exception) {
                log.warn("[{}] 读取旧检查点 {} 失败: {}", sourceName, key, e.message)
                null
            } ?: return@mapNotNull null
            DiscoveryCheckpointCodec.decode(stored) ?: return@mapNotNull null
        }
        if (checkpoints.isEmpty()) return null
        if (checkpoints.any { it.exhausted }) return null
        val cursors = checkpoints.map { it.cursor }.distinct()
        if (cursors.size != 1) return null
        return cursors.first()
    }

    /**
     * I-1/I-2/I-6：队列的**单页**采集。每轮每源只取一页（[PIPELINE_PAGE_SIZE] 篇 / 100 条记录），
     * 不使用 `maxPapersPerSource`/`maxPapersPerRun` 的当日上限（那是旧单次模式的语义）。
     *
     * 额度延期（OpenAlex）以 [QueuedSourcePage.deferredUntil] 表达，绝不是失败、也绝不置穷尽；
     * 取数异常以 [QueuedSourcePage.errorReason] 表达，调用方按来源级错误安排下次尝试。
     */
    fun collectQueuePage(
        sourceName: String,
        criteria: PaperSearchCriteria,
        cursor: String?,
        metadataMaxBytes: Int
    ): QueuedSourcePage {
        val orcidSource = if (isQueueOrcidSource(criteria, sourceName)) orcidProvider.getIfAvailable() else null
        val paperSource = if (orcidSource == null) {
            resolveEnabledSources(queueCriteria(criteria)).firstOrNull { it.sourceName == sourceName }
        } else {
            null
        }
        if (orcidSource == null && paperSource == null) {
            return QueuedSourcePage(
                sourceName = sourceName, unit = QueueItemUnit.PAPER, items = emptyList(),
                nextCursor = cursor, exhausted = false, errorReason = QUEUE_SOURCE_NOT_ENABLED
            )
        }
        val unit = if (orcidSource != null) QueueItemUnit.RECORD else QueueItemUnit.PAPER
        val pageCriteria = queueCriteria(criteria).copy(cursor = cursor, pageSize = PIPELINE_PAGE_SIZE)
        return try {
            when {
                orcidSource != null -> {
                    val page = orcidSource.searchOrcidPage(pageCriteria)
                    QueuedSourcePage(
                        sourceName = sourceName, unit = unit,
                        items = page.records.map { record ->
                            envelopeForOrcid(sourceName, record, metadataMaxBytes)
                        },
                        nextCursor = page.nextCursor,
                        exhausted = page.nextCursor == null
                    )
                }
                paperSource is CoreDataSource -> {
                    val page = paperSource.searchCorePage(pageCriteria)
                    QueuedSourcePage(
                        sourceName = sourceName, unit = unit,
                        items = page.result.papers.map { paper ->
                            envelopeForPaper(sourceName, paper, metadataMaxBytes)
                        },
                        nextCursor = page.result.nextCursor,
                        exhausted = page.result.nextCursor == null,
                        windowLimit = page.windowLimit
                    )
                }
                else -> {
                    val page = requireNotNull(paperSource).searchPapers(pageCriteria)
                    QueuedSourcePage(
                        sourceName = sourceName, unit = unit,
                        items = page.papers.map { paper -> envelopeForPaper(sourceName, paper, metadataMaxBytes) },
                        nextCursor = page.nextCursor,
                        exhausted = page.nextCursor == null
                    )
                }
            }
        } catch (e: OpenAlexBudgetDeferredException) {
            log.warn("[{}] 队列采集额度延期至 {}：{}", sourceName, e.retryAt, e.reason)
            QueuedSourcePage(
                sourceName = sourceName, unit = unit, items = emptyList(),
                nextCursor = cursor, exhausted = false,
                deferredUntil = e.retryAt, deferredReason = e.reason.name
            )
        } catch (e: Exception) {
            log.warn("[{}] 队列采集单页失败: {}", sourceName, e.message)
            QueuedSourcePage(
                sourceName = sourceName, unit = unit, items = emptyList(),
                nextCursor = cursor, exhausted = false, errorReason = QUEUE_SEARCH_FAILED
            )
        }
    }

    /**
     * I-4/I-6：在**队列提取作用域**内抽取一条工作。
     *
     * - 作用域由本方法进入/退出（finally），因此每目标域的并发许可只对本队列提取生效；
     * - 域名许可不可得 → [QueuedItemExtraction.HostBusy]（外层延期，不消耗 attempts）；
     * - 适配器抛异常 → [QueuedItemExtraction.Failed]（可重试，受 5 次上限约束）；
     * - 抽取成功（含「确实没有邮箱」）→ [QueuedItemExtraction.Extracted]，结果**可持久化**，
     *   后续重试直接消费、不再下载；
     * - 结果超过 `extractionMaxBytes` → [QueuedItemExtraction.TooLarge]（FAILED/EXTRACTION_TOO_LARGE）。
     */
    fun extractQueuedItem(
        envelope: QueuedItemEnvelope,
        criteria: PaperSearchCriteria,
        perHostConcurrency: Int,
        extractionMaxBytes: Int,
        sampleContext: DiscoverySampleContext? = null
    ): QueuedItemExtraction {
        if (envelope.payloadVersion != QUEUED_PAYLOAD_VERSION_V1) {
            return QueuedItemExtraction.Failed(QUEUE_UNKNOWN_PAYLOAD_VERSION, retryable = false)
        }
        val orcidSource = if (isQueueOrcidSource(criteria, envelope.sourceName)) {
            orcidProvider.getIfAvailable()
        } else {
            null
        }
        val paperSource = if (orcidSource == null) {
            resolveEnabledSources(queueCriteria(criteria)).firstOrNull { it.sourceName == envelope.sourceName }
        } else {
            null
        }
        if (orcidSource == null && paperSource == null) {
            return QueuedItemExtraction.Failed(QUEUE_SOURCE_NOT_ENABLED, retryable = false)
        }
        val deadline = Instant.now().plusMillis(FulltextRequestGate.PAPER_DEADLINE_MS)
        return FulltextRequestGate.inQueueExtractionScope(perHostConcurrency, deadline) {
            try {
                val outcome = when (envelope.unit) {
                    QueueItemUnit.RECORD -> {
                        val orcid = orcidSource
                            ?: return@inQueueExtractionScope QueuedItemExtraction.Failed(
                                QUEUE_SOURCE_NOT_ENABLED, retryable = false
                            )
                        EmailExtractionOutcome(
                            emails = orcid.orcidRecordToAuthorEmails(readOrcidRecord(envelope.payloadJson)),
                            methodUsed = "API_FIELD"
                        )
                    }
                    else -> {
                        val source = requireNotNull(paperSource)
                        val paper = readPaper(envelope.payloadJson)
                        capturePaper(paper, source, sampleContext, envelope.itemKey)
                    }
                }
                if (FulltextRequestGate.hostBusyInScope()) {
                    QueuedItemExtraction.HostBusy
                } else {
                    val json = objectMapper.writeValueAsString(outcome.copy(identityRuleVersion = DiscoveryIdentity.EXTRACTION_VERSION))
                    if (utf8Bytes(json) > extractionMaxBytes) {
                        QueuedItemExtraction.TooLarge
                    } else {
                        QueuedItemExtraction.Extracted(
                            extractionJson = json,
                            emailsEmpty = outcome.emails.isEmpty(),
                            httpRequests = outcome.httpRequests,
                            contentObtained = outcome.resolvedFulltextObtained(),
                            failureReason = outcome.failureReason
                        )
                    }
                }
            } catch (e: FulltextRequestGate.HostBusyException) {
                QueuedItemExtraction.HostBusy
            } catch (e: Exception) {
                if (e is PaperArchiveBlockedException) throw e
                QueuedItemExtraction.Failed(e.message ?: e.javaClass.simpleName, retryable = true)
            }
        }
    }

    /**
     * I-4：幂等消费已保存的抽取结果 —— 专家写入仍走原来的门禁与补全入队，
     * 只有必要写入全部成功（或明确「无合格邮箱」）才返回 `succeeded = true`。
     *
     * 计数与门禁使用的 `stats` 是**每次调用的临时对象**：它是门禁的输入（作者防护等），
     * 不是队列的权威计数（I-8 的计数在 pipeline/stream 行上按终态 CAS 累加）。
     */
    fun consumeQueuedItem(
        envelope: QueuedItemEnvelope,
        extractionJson: String,
        verification: DiscoveryVerificationExecution
    ): QueuedItemConsumption = DiscoveryEsRetry.withContext(timeSource, {
        verificationRegistration?.requirePaperPermission(verification)
        verification.executionId?.let { progressStore.isCancelled("EXPERT_DISCOVERY", it) } == true
    }) { consumeQueuedItemWithEsRetry(envelope, extractionJson, verification) }

    private fun consumeQueuedItemWithEsRetry(
        envelope: QueuedItemEnvelope,
        extractionJson: String,
        verification: DiscoveryVerificationExecution
    ): QueuedItemConsumption {
        if (envelope.payloadVersion != QUEUED_PAYLOAD_VERSION_V1) {
            return QueuedItemConsumption(unrecoverableReason = QUEUE_UNKNOWN_PAYLOAD_VERSION)
        }
        val extraction = try {
            objectMapper.readValue(extractionJson, EmailExtractionOutcome::class.java)
        } catch (e: Exception) {
            return QueuedItemConsumption(unrecoverableReason = QUEUE_EXTRACTION_UNREADABLE)
        }
        if (extraction.identityRuleVersion != DiscoveryIdentity.EXTRACTION_VERSION) {
            return QueuedItemConsumption(unrecoverableReason = "IDENTITY_EXTRACTION_VERSION_UNSUPPORTED")
        }
        val identityFactory = try {
            when (envelope.unit) {
                QueueItemUnit.RECORD -> orcidIdentityFactory(readOrcidRecord(envelope.payloadJson))
                else -> paperIdentityFactory(readPaper(envelope.payloadJson))
            }
        } catch (e: Exception) {
            return QueuedItemConsumption(unrecoverableReason = QUEUE_PAYLOAD_UNREADABLE)
        }
        val stats = DiscoveryStats()
        val sourceStats = stats.getOrCreateSourceStats(envelope.sourceName, "PIPELINE")
        val result = consumeOutcomeInternal(
            authorEmails = extraction.emails,
            failureReason = extraction.failureReason,
            downloadFailureCategory = extraction.downloadFailureCategory,
            contentObtained = extraction.resolvedFulltextObtained(),
            httpRequests = extraction.httpRequests,
            sourceName = envelope.sourceName,
            stats = stats,
            sourceStats = sourceStats,
            verification = verification,
            sourceItemKey = envelope.itemKey,
            identityFactory = identityFactory
        )
        return QueuedItemConsumption(
            indexedExperts = result.indexedExperts,
            duplicateExperts = result.duplicateExperts,
            promoted = result.promoted,
            emailsValid = result.emailsValid,
            rawWriteFailed = result.rawWriteFailed,
            enqueueFailed = result.enqueueFailed,
            dedupFailed = result.dedupFailed,
            identityRepairFailed = result.identityRepairFailed,
            personCreated = result.personCreated,
            personAttached = result.personAttached,
            personNeedsReview = result.personNeedsReview,
            personScopeConflict = result.personScopeConflict,
            registrationFailed = result.registrationFailed,
            failureReasons = result.failureReasons
        )
    }

    /** I-2：论文条目的身份 + 版本化负载（全文只在**没有可重取地址**时才进负载）。 */
    private fun envelopeForPaper(
        sourceName: String,
        paper: PaperMetadata,
        metadataMaxBytes: Int
    ): QueuedItemEnvelope {
        val publiclyDownloadable = !paper.downloadUrl.isNullOrBlank() || paper.candidateDownloadUrls.isNotEmpty()
        val embeddedFullText = if (publiclyDownloadable) null else paper.fullText
        val stored = paper.copy(fullText = embeddedFullText)
        val payloadJson = objectMapper.writeValueAsString(stored)
        val bytes = utf8Bytes(payloadJson)
        val (itemKey, quality) = paperIdentity(paper, payloadJson)
        return QueuedItemEnvelope(
            sourceName = sourceName,
            itemKey = itemKey,
            identityQuality = quality,
            unit = QueueItemUnit.PAPER,
            payloadVersion = QUEUED_PAYLOAD_VERSION_V1,
            payloadJson = payloadJson,
            payloadBytes = bytes,
            publiclyDownloadable = publiclyDownloadable || !embeddedFullText.isNullOrBlank(),
            rejectReason = if (bytes > metadataMaxBytes) QUEUE_PAYLOAD_TOO_LARGE else null
        )
    }

    /** I-2：ORCID 条目的身份 + 版本化负载；键就是完整 ORCID，不做哈希。 */
    private fun envelopeForOrcid(
        sourceName: String,
        record: OrcidDataSource.OrcidRecord,
        metadataMaxBytes: Int
    ): QueuedItemEnvelope {
        val payloadJson = objectMapper.writeValueAsString(record)
        val bytes = utf8Bytes(payloadJson)
        val orcid = record.orcidId.trim()
        return QueuedItemEnvelope(
            sourceName = sourceName,
            itemKey = orcid.ifBlank { "RECORD:${sha256Hex(payloadJson)}" },
            identityQuality = if (orcid.isBlank()) QueueIdentityQuality.PAYLOAD_HASH else QueueIdentityQuality.ORCID,
            unit = QueueItemUnit.RECORD,
            payloadVersion = QUEUED_PAYLOAD_VERSION_V1,
            payloadJson = payloadJson,
            payloadBytes = bytes,
            publiclyDownloadable = true,
            rejectReason = when {
                orcid.isBlank() -> QUEUE_UNIDENTIFIABLE
                bytes > metadataMaxBytes -> QUEUE_PAYLOAD_TOO_LARGE
                else -> null
            }
        )
    }

    /**
     * I-2：论文工作身份 —— 优先「类型前缀 + 规范化标识的 SHA-256」（DOI/PMCID/PMID），
     * 没有可靠标识时退化为**规范序列化元数据**的 SHA-256 并标记 `PAYLOAD_HASH`。
     * 绝不用标题做模糊合并（标题相似的两篇不同论文必须两条）。
     */
    private fun paperIdentity(paper: PaperMetadata, payloadJson: String): Pair<String, String> {
        normalizedDoi(paper.doi)?.let {
            return "${QueueIdentityQuality.DOI}:${sha256Hex(it)}" to QueueIdentityQuality.DOI
        }
        normalizedPmcid(paper.pmcId)?.let {
            return "${QueueIdentityQuality.PMCID}:${sha256Hex(it)}" to QueueIdentityQuality.PMCID
        }
        normalizedPmid(paper.pmid)?.let {
            return "${QueueIdentityQuality.PMID}:${sha256Hex(it)}" to QueueIdentityQuality.PMID
        }
        return "${QueueIdentityQuality.PAYLOAD_HASH}:${sha256Hex(payloadJson)}" to QueueIdentityQuality.PAYLOAD_HASH
    }

    private fun normalizedDoi(raw: String?): String? {
        val value = raw?.trim()?.lowercase(Locale.ROOT) ?: return null
        if (value.isEmpty()) return null
        return value
            .removePrefix("https://doi.org/")
            .removePrefix("http://doi.org/")
            .removePrefix("https://dx.doi.org/")
            .removePrefix("doi:")
            .trim()
            .ifEmpty { null }
    }

    private fun normalizedPmcid(raw: String?): String? {
        val value = raw?.trim()?.uppercase(Locale.ROOT) ?: return null
        if (value.isEmpty()) return null
        return if (value.startsWith("PMC")) value else "PMC$value"
    }

    private fun normalizedPmid(raw: String?): String? {
        val digits = raw?.trim()?.filter { it.isDigit() } ?: return null
        return digits.ifEmpty { null }
    }

    private fun readPaper(payloadJson: String): PaperMetadata =
        objectMapper.readValue(payloadJson, PaperMetadata::class.java)

    private fun readOrcidRecord(payloadJson: String): OrcidDataSource.OrcidRecord =
        objectMapper.readValue(payloadJson, OrcidDataSource.OrcidRecord::class.java)

    private fun sha256Hex(value: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        val builder = StringBuilder(digest.size * 2)
        for (byte in digest) {
            builder.append(HEX_DIGITS[(byte.toInt() shr 4) and 0x0F])
            builder.append(HEX_DIGITS[byte.toInt() and 0x0F])
        }
        return builder.toString()
    }

    private fun utf8Bytes(value: String): Long = value.toByteArray(Charsets.UTF_8).size.toLong()

    // ------------------------------------------------------------------
    // I-1（08）：RAW 先落地再入队
    // ------------------------------------------------------------------

    /**
     * 新增专家（RAW 已落库）的补全入队。数据库错误**不吞掉**：计入
     * [ENRICHMENT_ENQUEUE_FAILED]，让当前页按 [DiscoveryStopReason.ENQUEUE_INCOMPLETE] 保留重放
     * （重放时该专家已是重复命中，会由 [ensureEnrichmentJob] 补建缺失任务），
     * 既不假装任务已建、也不推进检查点。
     */
    private fun enqueueEnrichmentJob(docId: String, sourceName: String, executionId: Long?, sourceStats: SourceStats) {
        try {
            enrichmentJobService.enqueue(docId, sourceName, executionId)
        } catch (e: Exception) {
            log.warn("Failed to enqueue academic enrichment job for {} (source={}): {}", docId, sourceName, e.message)
            sourceStats.failureReasons.merge(ENRICHMENT_ENQUEUE_FAILED, 1) { a, b -> a + b }
        }
    }

    /**
     * 重放/重复发现的补建入口：只幂等入队（07 的存储按 `UNIQUE(expert_doc_id)` 合并，
     * 可靠身份变更时重开 `UNMATCHED`），绝不重新写整份专家文档。
     */
    private fun ensureEnrichmentJob(docId: String, sourceName: String, executionId: Long?, sourceStats: SourceStats) {
        enqueueEnrichmentJob(docId, sourceName, executionId, sourceStats)
    }

    private fun identityRejection(author: AuthorEmail): String? = when {
        author.givenNames.isNullOrBlank() || author.familyNames.isNullOrBlank() -> "IDENTITY_UNRESOLVED"
        else -> null
    }

    private fun proofFor(author: AuthorEmail) = author.identityEvidence?.takeIf { identityRejection(author) == null && DiscoveryIdentity.validEvidence(it) }?.let {
        DiscoveryIdentity.verified(author.email, author.givenNames, author.familyNames, it, author.orcidId, author.openAlexAuthorId)
    }

    /**
     * 01/05（I-1/I-2/I-3）：重复命中的处置。[DuplicateDisposition.retryable] 为 true 表示本轮必须
     * 保留可重试错误（部分/失败补证或可重试登记失败），消费入口据此不推进当前页、不把 job 记成功。
     * [DuplicateDisposition.person] 是本出口触发的人物登记刷新结果（未触发时为 null）。
     * 仍只计 duplicate、不计 indexed。
     */
    private fun recordIdentityDuplicate(existing: DedupResult.Exists, incoming: AuthorEmail, stats: SourceStats,
        sourceName: String, executionId: Long?, sourceItemKey: String): DuplicateDisposition {
        if (existing.docId != null) {
            try {
                verificationRegistration?.recoverDuplicate(existing.docId, sourceName, sourceItemKey)
            } catch (e: DiscoveryRegistrationException) {
                stats.failureReasons.merge("VERIFICATION_REGISTRATION_FAILED", 1, Int::plus)
                return DuplicateDisposition(retryable = true, person = null)
            }
        }
        val source = existing.source
        val proof = source?.let { DiscoveryIdentity.read(it.path("identityVerification")) }
        val externalIds = source?.path("externalIds")?.let {
            if (it.isTextual) try { objectMapper.readTree(it.asText()) } catch (_: Exception) { null } else it
        }
        fun conflictingId(stored: String?, incomingId: String?) =
            !stored.isNullOrBlank() && !incomingId.isNullOrBlank() && stored != incomingId
        val mismatch = source != null && (source.path("givenNames").asText(null) != incoming.givenNames ||
            source.path("familyNames").asText(null) != incoming.familyNames ||
            DiscoveryIdentity.normalizedEmail(source.path("email").asText(null)) != DiscoveryIdentity.normalizedEmail(incoming.email) ||
            (proof?.orcid != null && incoming.orcidId != null && proof.orcid != incoming.orcidId) ||
            (proof?.openAlexAuthorId != null && incoming.openAlexAuthorId != null && proof.openAlexAuthorId != incoming.openAlexAuthorId) ||
            conflictingId(externalIds?.path("orcid")?.asText(null), incoming.orcidId) ||
            conflictingId(externalIds?.path("openAlexAuthorId")?.asText(null), incoming.openAlexAuthorId))
        // A matching retry can recover a missing job without rewriting the profile. The enrichment
        // worker independently requires bound author IDs; no proof means no academic author query.
        if (mismatch || source == null || !DiscoveryIdentity.isDiscoverySource(source)) {
            stats.failureReasons.merge(if (mismatch) "IDENTITY_EXISTING_CONFLICT" else "IDENTITY_EXISTING_UNVERIFIED", 1) { a, b -> a + b }
            return DuplicateDisposition(retryable = false, person = null)
        }
        val docId = existing.docId
        // 01（I-1）：只有带完整姓名与有效证据的合法 incoming 才进入补证；否则沿用原入队行为。
        val repair = if (docId != null && proofFor(incoming) != null) {
            identityRepairService?.repairDuplicateIdentity(docId, incoming)
        } else {
            null
        }
        if (repair != null && docId != null) {
            stats.failureReasons.merge("IDENTITY_REPAIR_${repair.outcome.name}", 1) { a, b -> a + b }
            return when (repair.outcome) {
                // 补证成功或本就已有 proof：入队并沿用既有准入/重验接缝；登记由补证内统一刷新。
                IdentityRepairOutcome.REPAIRED, IdentityRepairOutcome.ALREADY_VERIFIED -> {
                    ensureEnrichmentJob(docId, sourceName, executionId, stats)
                    DuplicateDisposition(retryable = false, person = repair.personRegistration)
                }
                // 缺姓名/冲突：独立原因、零写入，交给 02 定向恢复；不补建学术任务、不登记关系。
                IdentityRepairOutcome.MISSING_NAME_NEEDS_RECOVERY, IdentityRepairOutcome.CONFLICT ->
                    DuplicateDisposition(retryable = false, person = null)
                // 部分/整体失败：保留可重试错误，绝不推进为修复成功，也不先行入队/登记。
                IdentityRepairOutcome.PARTIAL, IdentityRepairOutcome.FAILED ->
                    DuplicateDisposition(retryable = true, person = null)
            }
        }
        // 05（I-1）：无补证可走的重复命中（已有可信 discovered 事实但 incoming 无凭证）——仍按当前
        // 持久化事实登记一次，确保重复出口归人；登记失败按可重试语义传播。
        if (docId == null) return DuplicateDisposition(retryable = false, person = null)
        ensureEnrichmentJob(docId, sourceName, executionId, stats)
        val person = registerPerson(sourceName, docId, stats)
        return DuplicateDisposition(retryable = person?.retryable == true, person = person)
    }

    /** 05（I-1/I-3）：重复出口的处置结果（补证可重试标记 + 人物登记刷新结果）。 */
    private data class DuplicateDisposition(val retryable: Boolean, val person: DiscoveryPersonRefreshResult?)

    /**
     * 05（I-1/I-3）：一次消费/一页内的人物登记计数口径（新增人物、追加邮箱、需复核、范围冲突、登记失败）。
     * 单位相互独立：新增人物 ≠ 追加邮箱 ≠ 重复事实；[failed] 表示存在可重试登记失败。
     */
    private class PersonRegistrationCounts {
        var created = 0
        var attached = 0
        var needsReview = 0
        var scopeConflict = 0
        var failed = false

        fun fold(result: DiscoveryPersonRefreshResult?) {
            when (result?.status) {
                DiscoveryPersonRefreshStatus.CREATED -> created++
                DiscoveryPersonRefreshStatus.ATTACHED -> attached++
                DiscoveryPersonRefreshStatus.NEEDS_REVIEW -> needsReview++
                DiscoveryPersonRefreshStatus.SCOPE_CONFLICT -> scopeConflict++
                DiscoveryPersonRefreshStatus.STALE, DiscoveryPersonRefreshStatus.FAILED -> failed = true
                else -> {}
            }
        }
    }

    /**
     * 05（I-1/I-3）：统一人物登记调用点。接缝为空时直接返回 null（历史行为）。异常按可重试失败
     * 处理；需复核/范围冲突/登记失败原因进入 failureReasons 供页面传播，绝不吞掉可重试信号。
     */
    private fun registerPerson(source: String, docId: String, stats: SourceStats): DiscoveryPersonRefreshResult? {
        val registrar = personRegistrationService ?: return null
        val result = try {
            registrar.refresh(source, docId)
        } catch (e: Exception) {
            log.warn("人物登记刷新异常 docId={}: {}", docId, e.message)
            DiscoveryPersonRefreshResult(DiscoveryPersonRefreshStatus.FAILED, "REGISTRATION_EXCEPTION")
        }
        when (result.status) {
            DiscoveryPersonRefreshStatus.NEEDS_REVIEW ->
                stats.failureReasons.merge("PERSON_NEEDS_REVIEW", 1) { a, b -> a + b }
            DiscoveryPersonRefreshStatus.SCOPE_CONFLICT ->
                stats.failureReasons.merge("PERSON_SCOPE_CONFLICT", 1) { a, b -> a + b }
            DiscoveryPersonRefreshStatus.STALE, DiscoveryPersonRefreshStatus.FAILED ->
                stats.failureReasons.merge("PERSON_REGISTRATION_FAILED", 1) { a, b -> a + b }
            else -> {}
        }
        return result
    }

    private fun buildProfile(paper: PaperMetadata, authorEmail: AuthorEmail, emailVerifiedLevel: Int): ExpertProfile {
        val arxivPrimaryCategory = if (paper.source.equals("ARXIV", ignoreCase = true)) {
            paper.primaryCategory?.trim()?.takeIf { it.isNotEmpty() && it.length <= 64 }
        } else {
            null
        }
        return ExpertProfile(
            orcidId = authorEmail.orcidId ?: "",
            email = DiscoveryIdentity.normalizedEmail(authorEmail.email),
            givenNames = authorEmail.givenNames, familyNames = authorEmail.familyNames,
            // I-1/I-2：机构与国籍只来自与该作者唯一绑定的结构机构；原文署名只是提取线索，
            // 既不回填展示字段，也不按逗号末段猜国籍、更不是当前任职。
            country = authorEmail.institutionCountry,
            keyword = null, employment = null, institution = authorEmail.institutionName,
            lastPublicationYear = paper.pubYear, emailSource = "PAPER_FULLTEXT",
            emailVerifiedLevel = emailVerifiedLevel, dataSource = paper.source,
            externalIds = buildExternalIds(paper, authorEmail),
            institutionType = authorEmail.institutionType,
            identityVerification = proofFor(authorEmail),
            disciplineProfile = arxivPrimaryCategory?.let {
                com.weibo.talentintroduction.expert.domain.ExpertDisciplineProfile(arxivPrimaryCategory = it)
            }
        // 02（I-1/I-2）：证据在原始 AuthorEmail 尚在场时签发；toIndexMap 只负责写入，不重算。
        ).withInstitutionEvidence(authorEmail.institutionSource)
    }

    /**
     * 02（I-1/I-2）：机构来源证据的唯一签发调用点。来源种类只认 01 的内部 `institutionSource`
     * （JATS/OPENALEX）或 ORCID 路径的显式 `ORCID`；其它来源（SBIR/CORE/旧 `dataSource`）一律不签发。
     * 不满足签发条件时**原样返回**（不写这个键，绝不写 false/UNVERIFIED）。
     */
    private fun ExpertProfile.withInstitutionEvidence(source: String?): ExpertProfile {
        val evidence = source?.let { DiscoveryIdentity.institutionEvidence(this, it) } ?: return this
        return copy(institutionEvidence = evidence)
    }

    private fun toIndexMap(profile: ExpertProfile, paper: PaperMetadata?, esDocId: String,
                           filterResult: String, rejectReasons: List<String>): Map<String, Any?> {
        val now = LocalDateTime.now().format(dateFormatter)
        val doc = mutableMapOf<String, Any?>(
            "orcidId" to esDocId, "email" to profile.email,
            "givenNames" to profile.givenNames, "familyNames" to profile.familyNames,
            "country" to profile.country, "keyword" to profile.keyword,
            "employment" to profile.employment, "institution" to profile.institution,
            "institutionType" to profile.institutionType,
            "lastPublicationYear" to profile.lastPublicationYear,
            "emailSource" to profile.emailSource, "emailVerifiedLevel" to profile.emailVerifiedLevel,
            "dataSource" to profile.dataSource,
            "identityVerification" to profile.identityVerification,
            "externalIds" to profile.externalIds?.let { objectMapper.readValue(it, Map::class.java) },
            "discoveredAt" to now, "updatedAt" to now,
            "filterResult" to filterResult,
            "expertClassification" to expertIndexWriterService.classificationNode(expertClassificationService.classify(profile)),
            "filterRejectReason" to rejectReasons.takeIf { it.isNotEmpty() }?.joinToString("; "),
            "tags" to listOf("discovered")
        )
        // 02（I-1）：无证据就不写这个键 —— 绝不写 null / false / UNVERIFIED。
        profile.institutionEvidence?.let { doc["institutionEvidence"] = it }
        profile.disciplineProfile?.toEsMap()?.takeIf { it.isNotEmpty() }?.let { doc["disciplineProfile"] = it }
        // Routing is independent enrichment, after the admission snapshot has been frozen.
        emailValidationService.identifyRouting(profile.email)?.let {
            doc["emailRouting"] = it
            doc["tags"] = it.withRoutingTag(listOf("discovered"))
        }
        return doc
    }

    /** 04（I-1/I-2）：RAW 落库成功后一次准入的处置结果。 */
    private enum class AdmissionDisposition { PROMOTED, PROMOTION_FAILED, FILTERED }

    /**
     * 04（I-1/I-2）：两个发现收录分支在 RAW 成功之后的**统一准入**。
     *
     * 由 01 的 [DiscoveryAdmissionPolicy]（经 [DiscoveryReviewService.recordAutomatic]）持久
     * `AUTO_PASSED`/`NEEDS_REVIEW`/`LEGACY_APPROVED` 并决定晋升；人工结论优先。准入通过后经共享
     * 投影方法按真实 `_id` create 候选（已存在/已进有效层不覆盖）。投影失败计入
     * [SourceStats.promotionFailed]，绝不伪装成功。
     */
    private fun admitDiscoveryExpert(
        docId: String,
        profile: ExpertProfile,
        eligibility: EligibilityResult,
        rawSource: Map<String, Any?>,
        sourceStats: SourceStats
    ): AdmissionDisposition {
        val review = discoveryReviewService
        if (review == null) {
            sourceStats.filtered++
            sourceStats.filterReasons.merge(ADMISSION_SERVICE_UNAVAILABLE, 1) { a, b -> a + b }
            return AdmissionDisposition.FILTERED
        }
        val admission = review.recordAutomatic(docId, profile, eligibility)
        if (!admission.admitted) {
            sourceStats.filtered++
            val reasons = admission.reasons.map { it.code }.ifEmpty { eligibility.rejectReasons }
            for (reason in reasons) sourceStats.filterReasons.merge(reason, 1) { a, b -> a + b }
            return AdmissionDisposition.FILTERED
        }
        val sync = review.projectApprovedCandidate(docId, rawSource, admission.decision)
        return if (sync.ok) {
            sourceStats.promoted++
            AdmissionDisposition.PROMOTED
        } else {
            sourceStats.promotionFailed++
            AdmissionDisposition.PROMOTION_FAILED
        }
    }

    fun getEnrichmentStats(): EnrichmentStats {
        val cutoff = LocalDateTime.now().minusDays(30).format(dateFormatter)
        val total = expertSearchService.countExperts(ExpertIndexLevel.CANDIDATE)
        val pending = expertSearchService.countExperts(ExpertIndexLevel.CANDIDATE, buildEnrichmentFilters(cutoff))
        val enrichedRecently = expertSearchService.countExperts(
            ExpertIndexLevel.CANDIDATE,
            listOf(mapOf("range" to mapOf("enrichedAt" to mapOf("gte" to cutoff))))
        )
        val institutionTypePending = expertSearchService.countExperts(
            ExpertIndexLevel.CANDIDATE, buildInstitutionTypeBackfillFilters()
        )
        val lastPublicationYearPending = expertSearchService.countExperts(
            ExpertIndexLevel.CANDIDATE, buildLastPublicationYearBackfillFilters()
        )
        return EnrichmentStats(
            pending, enrichedRecently, total, institutionTypePending, lastPublicationYearPending,
            autoEnrichment = lastEnrichmentBatch.get()
        )
    }

    private fun buildEnrichmentFilters(cutoff: String): List<Map<String, Any>> {
        return listOf(
            mapOf(
                "bool" to mapOf(
                    "should" to listOf(
                        mapOf("bool" to mapOf("must_not" to listOf(mapOf("exists" to mapOf("field" to "enrichedAt"))))),
                        mapOf("range" to mapOf("enrichedAt" to mapOf("lt" to cutoff))),
                        mapOf(
                            "bool" to mapOf(
                                "must" to listOf(
                                    mapOf("exists" to mapOf("field" to "enrichedAt")),
                                    mapOf("exists" to mapOf("field" to "researchFields"))
                                ),
                                "must_not" to listOf(
                                    mapOf("exists" to mapOf("field" to "disciplineCategory"))
                                )
                            )
                        )
                    ),
                    "minimum_should_match" to 1,
                    "must_not" to listOf(
                        mapOf("prefix" to mapOf("orcidId" to "EMAIL-"))
                    )
                )
            )
        )
    }

    /** I5a2-1/I5a2-3：补采只针对 OpenAlex 认得（有 enrichedAt）且尚无 institutionType 的人。 */
    private fun buildInstitutionTypeBackfillFilters(): List<Map<String, Any>> = listOf(
        mapOf("bool" to mapOf(
            "must" to listOf(mapOf("exists" to mapOf("field" to "enrichedAt"))),
            "must_not" to listOf(
                mapOf("exists" to mapOf("field" to "institutionType")),
                mapOf("prefix" to mapOf("orcidId" to "EMAIL-"))
            )
        ))
    )

    /** I1-5：只针对 OpenAlex 认得（有 enrichedAt）且尚无发表年份的人。 */
    private fun buildLastPublicationYearBackfillFilters(): List<Map<String, Any>> = listOf(
        mapOf("bool" to mapOf(
            "must" to listOf(mapOf("exists" to mapOf("field" to "enrichedAt"))),
            "must_not" to listOf(
                mapOf("exists" to mapOf("field" to "lastPublicationYear")),
                mapOf("prefix" to mapOf("orcidId" to "EMAIL-"))
            )
        ))
    )

    /** Plan 05 (I-1)：存量深度发现候选 disciplineProfile 回填；不得排除 EMAIL-* 主键。 */
    private fun buildDisciplineProfileBackfillFilters(): List<Map<String, Any>> = listOf(
        mapOf("bool" to mapOf(
            "must" to listOf(mapOf("exists" to mapOf("field" to "identityVerification.status"))),
            "must_not" to listOf(
                mapOf("exists" to mapOf("field" to "disciplineProfile.primaryFieldId"))
            )
        ))
    )

    private fun sleepInterruptible(taskType: String, ms: Long): Boolean {
        if (ms <= 0) return progressStore.isCancelled(taskType)
        var remaining = ms
        while (remaining > 0) {
            if (progressStore.isCancelled(taskType)) return true
            val slice = minOf(remaining, 1000L)
            Thread.sleep(slice)
            remaining -= slice
        }
        return progressStore.isCancelled(taskType)
    }
    private fun supportsSearchRecovery(source: AcademicDataSource) =
        source is OpenAlexDataSource || source is CrossrefDataSource || source is ArxivDataSource ||
            source is CoreDataSource

    private fun requestStop(deadline: Instant): String? = when {
        progressStore.isCancelled("EXPERT_DISCOVERY") || Thread.currentThread().isInterrupted -> DiscoveryStopReason.CANCELLED
        timeBudgetReached(deadline) -> DiscoveryStopReason.TIME_BUDGET
        else -> null
    }

    private fun failureReasonCode(stats: SourceStats): String = stats.lastFailure?.let {
        it.httpStatus?.let { code -> "HTTP_$code" } ?: if (it.exceptionType.contains("Timeout")) "TIMEOUT" else "NETWORK_IO"
    } ?: "NETWORK_IO"

    private fun recordRequestFailure(stats: SourceStats, stage: String, error: Throwable, started: Instant,
        batchNumber: Int, attempt: Int, retryable: Boolean) {
        val causes = generateSequence(error) { it.cause }.take(16).toList()
        val failure = SourceRequestFailure(stage, causes.last().javaClass.simpleName.take(80),
            (error as? HttpStatusCodeException)?.statusCode?.value(),
            Duration.between(started, timeSource.now()).toMillis().coerceAtLeast(0), batchNumber, attempt, retryable)
        stats.lastFailure = failure
        log.warn("[{}] request_failed stage={} exceptionType={} httpStatus={} elapsedMs={} batch={} attempt={} retryable={}",
            stats.sourceName, failure.stage, failure.exceptionType, failure.httpStatus, failure.elapsedMs,
            failure.batchNumber, failure.attempt, failure.retryable)
    }

    private fun waitForOpenAlexRetry(attempt: Int, deadline: Instant): String? {
        var remaining = attempt * 1000L + ThreadLocalRandom.current().nextLong(201L)
        while (remaining > 0L) {
            if (progressStore.isCancelled("EXPERT_DISCOVERY")) return DiscoveryStopReason.CANCELLED
            if (timeBudgetReached(deadline)) return DiscoveryStopReason.TIME_BUDGET
            val slice = minOf(remaining, RETRY_WAIT_SLICE_MS)
            try {
                // I-1：短等待与延迟恢复共用同一等待接缝（生产=Thread.sleep，测试=fake clock）。
                timeSource.sleep(slice)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return DiscoveryStopReason.CANCELLED
            }
            remaining -= slice
        }
        return when {
            progressStore.isCancelled("EXPERT_DISCOVERY") -> DiscoveryStopReason.CANCELLED
            timeBudgetReached(deadline) -> DiscoveryStopReason.TIME_BUDGET
            else -> null
        }
    }

    private fun isRetryableOpenAlexFailure(error: Throwable): Boolean {
        val causes = generateSequence(error) { it.cause }.toList()
        if (causes.any {
                it is CertificateException || it is SSLPeerUnverifiedException || it is SSLProtocolException ||
                    it is com.fasterxml.jackson.core.JsonProcessingException ||
                    it is org.springframework.http.converter.HttpMessageNotReadableException
            }) return false
        val handshake = causes.filterIsInstance<SSLHandshakeException>().firstOrNull()
        if (handshake != null) {
            return handshake.message?.lowercase(Locale.ROOT)?.contains("remote host terminated the handshake") == true
        }
        return causes.any { cause ->
            when (cause) {
                is SocketTimeoutException, is ConnectException, is EOFException -> true
                is SocketException -> cause.message?.lowercase(Locale.ROOT)?.let {
                    it.contains("reset") || it.contains("aborted") || it.contains("broken pipe")
                } == true
                is IOException -> cause.javaClass.simpleName == "ConnectTimeoutException" ||
                    cause.message?.lowercase(Locale.ROOT)?.let {
                        it.contains("connection reset") || it.contains("unexpected end of file") ||
                            it.contains("connection closed")
                    } == true
                else -> false
            }
        }
    }

    private fun computeEnrichmentBackoffMs(consecutiveRateLimits: Int, retryAfterMs: Long?): Long {
        val exponential = 2000L * (1L shl (consecutiveRateLimits - 1).coerceAtMost(20))
        return (retryAfterMs ?: exponential).coerceAtMost(openAlexProperties.enrichmentMaxBackoffMs)
    }

    fun enrichExistingExperts(scope: EnrichmentScope = EnrichmentScope.DEFAULT): EnrichmentResult {
        // I-3/I-4（08）：新增的人工待补重试入口；旧三种 scope 的过滤条件与语义完全不变。
        if (scope == EnrichmentScope.DISCOVERY_PENDING) return enrichDiscoveryPendingJobs()

        val taskType = EXPERT_ENRICHMENT_TASK_TYPE
        val execId = progressStore.getCurrentExecutionId(taskType)
        val cutoff = LocalDateTime.now().minusDays(30).format(dateFormatter)
        val filters = when (scope) {
            EnrichmentScope.DEFAULT -> buildEnrichmentFilters(cutoff)
            EnrichmentScope.INSTITUTION_TYPE_BACKFILL -> buildInstitutionTypeBackfillFilters()
            EnrichmentScope.LAST_PUBLICATION_YEAR_BACKFILL -> buildLastPublicationYearBackfillFilters()
            EnrichmentScope.DISCIPLINE_PROFILE_BACKFILL -> buildDisciplineProfileBackfillFilters()
            // DISCOVERY_PENDING 不走 CANDIDATE 过滤扫描（已在上方提前返回），这里只是穷尽性占位。
            EnrichmentScope.DISCOVERY_PENDING -> emptyList()
        }
        val pendingCount = expertSearchService.countExperts(ExpertIndexLevel.CANDIDATE, filters)
        val rateLimitMode = openAlexProperties.enrichmentRateLimitMode.uppercase(Locale.ROOT)
        progressStore.update(taskType, TaskProgress(
            taskType = taskType, status = "RUNNING",
            batchNumber = 0, processedCount = 0, totalCount = pendingCount, message = "初始化中..."
        ), execId)

        val openAlex = openAlexProvider.getIfAvailable()
        if (openAlex == null) {
            progressStore.update(taskType, TaskProgress(
                taskType = taskType, status = "COMPLETED",
                batchNumber = -1, processedCount = 0, totalCount = pendingCount,
                message = "OpenAlex 未启用，跳过补充"
            ), execId)
            return EnrichmentResult(0, 0)
        }

        var enriched = 0
        var failed = 0
        var scanned = 0
        var rateLimitWaits = 0
        val failureReasons = mutableMapOf<String, Int>()
        var consecutiveRateLimits = 0
        var circuitBreakerTripped = false
        // I-5：额度延期是与限流/失败都不同的停止原因，单独记录、单独终态。
        var budgetDeferred = false

        try {
            var batchNumber = 0
            expertSearchService.searchAfterExpertsFiltered(ExpertIndexLevel.CANDIDATE, filters) { batch ->
                if (circuitBreakerTripped || budgetDeferred || progressStore.isCancelled(taskType)) {
                    log.info("Enrichment task cancelled, budget deferred or circuit breaker tripped at batch {}", batchNumber)
                    return@searchAfterExpertsFiltered false
                }
                batchNumber++
                val enrichedBefore = enriched
                val failedBefore = failed
                val failureReasonsBefore = HashMap(failureReasons)
                scanned += batch.size

                for (chunk in batch.chunked(enrichmentBatchSize())) {
                    if (circuitBreakerTripped || budgetDeferred || progressStore.isCancelled(taskType)) break

                    // 只重试真正可重试（限流）的身份：已成功写过的层不会被再次触碰。
                    var retryChunk = chunk

                    while (retryChunk.isNotEmpty()) {
                        if (circuitBreakerTripped || budgetDeferred || progressStore.isCancelled(taskType)) break

                        if (openAlexProperties.enrichmentDelayMs > 0) {
                            if (sleepInterruptible(taskType, openAlexProperties.enrichmentDelayMs)) break
                        }

                        val outcomes = enrichProfiles(retryChunk, RequestKind.HISTORY_ENRICHMENT)
                        val retryable = mutableListOf<ExpertProfile>()
                        var firstRetryAfterMs: Long? = null

                        for (profile in retryChunk) {
                            val outcome = outcomes[enrichmentDocId(profile)] ?: ProfileEnrichmentOutcome.NotFound
                            val layers = when (outcome) {
                                is ProfileEnrichmentOutcome.Success -> outcome.layers
                                is ProfileEnrichmentOutcome.Partial -> outcome.layers
                                else -> null
                            }
                            if (layers != null) {
                                // I-2：只要有现存层写入失败就不能算成功；RAW-only 成功必须算成功。
                                when {
                                    layers.hasFailedLayer() -> {
                                        failed++
                                        failureReasons.merge("ES_UPDATE_FAILED", 1) { a, b -> a + b }
                                    }
                                    layers.updatedAnyLayer() -> enriched++
                                    else -> {
                                        failed++
                                        failureReasons.merge("NO_TARGET_LAYER", 1) { a, b -> a + b }
                                    }
                                }
                                continue
                            }
                            when (outcome) {
                                is ProfileEnrichmentOutcome.NotFound -> {
                                    failed++
                                    failureReasons.merge("ORCID_NOT_IN_OPENALEX", 1) { a, b -> a + b }
                                }
                                is ProfileEnrichmentOutcome.NoId -> {
                                    failed++
                                    failureReasons.merge("NO_TRUSTED_IDENTITY", 1) { a, b -> a + b }
                                }
                                is ProfileEnrichmentOutcome.AmbiguousIdentity -> {
                                    // I-3：身份歧义是「本次没能唯一确定是谁」，不计成功、不改动任何学术字段。
                                    failed++
                                    failureReasons.merge("AUTHOR_IDENTITY_AMBIGUOUS", 1) { a, b -> a + b }
                                }
                                is ProfileEnrichmentOutcome.RetryableError -> {
                                    if (outcome.rateLimited) {
                                        retryable += profile
                                        if (firstRetryAfterMs == null) firstRetryAfterMs = outcome.retryAfterMs
                                    } else {
                                        failed++
                                        failureReasons.merge("OPENALEX_API_ERROR", 1) { a, b -> a + b }
                                    }
                                }
                                is ProfileEnrichmentOutcome.Deferred -> budgetDeferred = true
                                // Success/Partial 已在上面的 layers 分支处理。
                                else -> Unit
                            }
                        }

                        // 额度延期：剩余身份一律标 Deferred，不当作失败、也不再打接口。
                        if (budgetDeferred) break
                        if (retryable.isEmpty()) {
                            consecutiveRateLimits = 0
                            break
                        }

                        consecutiveRateLimits++
                        rateLimitWaits++
                        if (rateLimitMode == "ABORT" && consecutiveRateLimits >= 5) {
                            failureReasons["CIRCUIT_BREAKER"] = 1
                            circuitBreakerTripped = true
                            log.warn("Enrichment: 连续 {} 次限流，熔断退出 (ABORT 模式)", consecutiveRateLimits)
                            break
                        }

                        val backoffMs = computeEnrichmentBackoffMs(consecutiveRateLimits, firstRetryAfterMs)
                        val processed = enriched + failed
                        log.info("Enrichment: 限流退避 {}ms (第 {} 次)", backoffMs, consecutiveRateLimits)
                        progressStore.update(taskType, TaskProgress(
                            taskType = taskType, status = "RUNNING",
                            batchNumber = batchNumber,
                            processedCount = processed.toLong(),
                            totalCount = pendingCount,
                            message = "限流退避中 ${backoffMs / 1000}s（第 $rateLimitWaits 次），已处理 $processed/$pendingCount，成功 $enriched，失败 $failed",
                            details = mapOf(
                                "enriched" to enriched,
                                "failed" to failed,
                                "scanned" to scanned,
                                "failureReasons" to HashMap(failureReasons),
                                "rateLimitWaits" to rateLimitWaits,
                                "currentBackoffMs" to backoffMs,
                                "mode" to rateLimitMode
                            )
                        ), execId)

                        if (sleepInterruptible(taskType, backoffMs)) break
                        retryChunk = retryable
                    }
                }

                val processed = enriched + failed
                val batchPassed = enriched - enrichedBefore
                val batchRejected = failed - failedBefore
                progressStore.update(taskType, TaskProgress(
                    taskType = taskType, status = "RUNNING",
                    batchNumber = batchNumber,
                    processedCount = processed.toLong(),
                    totalCount = pendingCount,
                    message = "批次 $batchNumber: 已处理 $processed/$pendingCount, 成功 $enriched, 失败 $failed",
                    details = mapOf(
                        "enriched" to enriched,
                        "failed" to failed,
                        "scanned" to scanned,
                        "failureReasons" to HashMap(failureReasons),
                        "rateLimitWaits" to rateLimitWaits,
                        "mode" to rateLimitMode
                    ),
                    batchProcessed = batch.size,
                    batchPassed = batchPassed.coerceAtLeast(0),
                    batchRejected = batchRejected.coerceAtLeast(0),
                    batchRejectReasons = computeBatchRejectReasons(failureReasonsBefore, failureReasons)
                ), execId)
                !progressStore.isCancelled(taskType) && !circuitBreakerTripped && !budgetDeferred
            }

            if (progressStore.isCancelled(taskType)) {
                val processed = enriched + failed
                log.info("Enrichment cancelled: enriched={}, failed={}, scanned={}", enriched, failed, scanned)
                progressStore.update(taskType, TaskProgress(
                    taskType = taskType, status = "CANCELLED",
                    batchNumber = -1, processedCount = processed.toLong(), totalCount = pendingCount,
                    message = "已暂停: 成功 $enriched, 失败 $failed",
                    details = mapOf(
                        "enriched" to enriched,
                        "failed" to failed,
                        "scanned" to scanned,
                        "failureReasons" to HashMap(failureReasons),
                        "rateLimitWaits" to rateLimitWaits,
                        "mode" to rateLimitMode
                    )
                ), execId)
                return EnrichmentResult(enriched, failed, HashMap(failureReasons), wasCancelled = true)
            }

            if (budgetDeferred) {
                val processed = enriched + failed
                failureReasons["BUDGET_DEFERRED"] = 1
                log.info(
                    "Enrichment stopped by OpenAlex daily budget: enriched={}, failed={}, scanned={}",
                    enriched, failed, scanned
                )
                progressStore.update(taskType, TaskProgress(
                    taskType = taskType, status = "PARTIAL_SUCCESS",
                    batchNumber = -1, processedCount = processed.toLong(), totalCount = pendingCount,
                    message = "OpenAlex 日额度延期，本轮暂停（剩余专家可续跑）: 成功 $enriched, 失败 $failed",
                    details = mapOf(
                        "enriched" to enriched,
                        "failed" to failed,
                        "scanned" to scanned,
                        "failureReasons" to HashMap(failureReasons),
                        "rateLimitWaits" to rateLimitWaits,
                        "mode" to rateLimitMode,
                        "budgetDeferred" to true
                    )
                ), execId)
                return EnrichmentResult(enriched, failed, HashMap(failureReasons), budgetDeferred = true)
            }

            if (circuitBreakerTripped) {
                val processed = enriched + failed
                log.warn(
                    "Enrichment circuit breaker tripped: enriched={}, failed={}, scanned={}, failureReasons={}",
                    enriched, failed, scanned, failureReasons
                )
                progressStore.update(taskType, TaskProgress(
                    taskType = taskType, status = "FAILED",
                    batchNumber = -1, processedCount = processed.toLong(), totalCount = pendingCount,
                    message = "连续限流熔断退出 (ABORT 模式): 成功 $enriched, 失败 $failed",
                    details = mapOf(
                        "enriched" to enriched,
                        "failed" to failed,
                        "scanned" to scanned,
                        "failureReasons" to HashMap(failureReasons),
                        "rateLimitWaits" to rateLimitWaits,
                        "mode" to rateLimitMode
                    )
                ), execId)
                return EnrichmentResult(
                    enriched, failed, HashMap(failureReasons), circuitBreakerTripped = true
                )
            }

            val processed = enriched + failed
            progressStore.update(taskType, TaskProgress(
                taskType = taskType, status = "COMPLETED",
                batchNumber = -1, processedCount = processed.toLong(), totalCount = pendingCount,
                message = "完成: 成功 $enriched, 失败 $failed",
                details = mapOf(
                    "enriched" to enriched,
                    "failed" to failed,
                    "scanned" to scanned,
                    "failureReasons" to HashMap(failureReasons),
                    "rateLimitWaits" to rateLimitWaits,
                    "mode" to rateLimitMode
                )
            ), execId)
        } catch (e: Exception) {
            progressStore.update(taskType, TaskProgress(
                taskType = taskType, status = "FAILED",
                batchNumber = -1, processedCount = (enriched + failed).toLong(), totalCount = pendingCount,
                message = "失败: ${e.message}",
                details = mapOf(
                    "enriched" to enriched,
                    "failed" to failed,
                    "failureReasons" to HashMap(failureReasons),
                    "rateLimitWaits" to rateLimitWaits,
                    "mode" to rateLimitMode
                )
            ), execId)
            throw e
        }
        log.info("Enrichment complete: enriched={}, failed={}, scanned={}, failureReasons={}", enriched, failed, scanned, failureReasons)
        return EnrichmentResult(enriched, failed, HashMap(failureReasons))
    }

    // ------------------------------------------------------------------
    // I-2/I-3/I-4（08）：补全队列的批次核心（worker 与人工 DISCOVERY_PENDING 共用同一实现）
    // ------------------------------------------------------------------

    /**
     * I-3/I-4（08）：人工 DISCOVERY_PENDING —— 显式重试自动补全队列（PENDING、到点的 RETRY_WAIT、
     * 租约已过期的 RUNNING）。复用与 worker 相同的「领取 + 批次核心」（06 核心补全 + 逐人终态 +
     * RAW-only 定向复评），请求口径按人工历史回填取 [RequestKind.HISTORY_ENRICHMENT]；
     * 不触碰旧三种 scope 的过滤条件，也不会伪造成功/失败计数。
     */
    private fun enrichDiscoveryPendingJobs(): EnrichmentResult {
        val taskType = EXPERT_ENRICHMENT_TASK_TYPE
        val jobs = claimDueEnrichmentJobs(discoveryProperties.autoEnrichmentBatchSize)
        if (jobs.isEmpty()) {
            val reason = if (openAlexProvider.getIfAvailable() == null) "OpenAlex 未启用" else "没有到期任务"
            progressStore.update(taskType, TaskProgress(
                taskType = taskType, status = "COMPLETED", batchNumber = -1,
                processedCount = 0, totalCount = 0, message = "待补重试：$reason，本轮未领取任何任务"
            ), progressStore.getCurrentExecutionId(taskType))
            return EnrichmentResult(0, 0)
        }
        val batch = processClaimedEnrichmentJobBatch(jobs, RequestKind.HISTORY_ENRICHMENT, taskType)
        val failureReasons = LinkedHashMap<String, Int>()
        if (batch.unmatched > 0) failureReasons["ENRICHMENT_UNMATCHED"] = batch.unmatched
        if (batch.pending > 0) failureReasons["ENRICHMENT_RETRY_WAIT"] = batch.pending
        if (batch.failed > 0) failureReasons["ENRICHMENT_FAILED"] = batch.failed
        return EnrichmentResult(
            enriched = batch.succeeded,
            failed = batch.failed + batch.unmatched,
            failureReasons = failureReasons,
            wasCancelled = batch.cancelled,
            budgetDeferred = batch.budgetDeferred
        )
    }

    /**
     * R-3（V-3）：只读的「有没有到期任务」探针 —— 不领取、不改任何列、不写进度日志。
     *
     * worker 每 30 秒检查一次；如果空转也先拿任务锁（`tryStartWithToken` 会落一条
     * `execution_id` 为负的孤儿进度行），清理内存后就会留下一次「中断/失败」的假生命周期证据。
     * 用本探针在拿锁前短路，空转不再产生任何任务记录/进度行。
     *
     * 到期判定谓词与 [claimDueEnrichmentJobs] 完全一致（同一份 `findDueCandidates`），只读一次；
     * 真正的领取仍在拿锁后按同一谓词重新求值，所以这里只决定「要不要开始」，
     * 不影响互斥、尾批、租约恢复与崩溃后重领。
     */
    fun hasDueEnrichmentJobs(): Boolean {
        if (openAlexProvider.getIfAvailable() == null) return false
        return try {
            enrichmentJobRepository.findDueCandidates(1, LocalDateTime.now()).isNotEmpty()
        } catch (e: Exception) {
            // 探针失败按「有活」处理：宁可多拿一次锁空跑一批，也不能让到期任务被探针饿死。
            log.warn("补全到期探针失败，按存在到期任务处理: {}", e.message)
            true
        }
    }

    /**
     * I-2（08）：领取至多 [limit] 条**到期**任务（硬上界 [MAX_ENRICHMENT_IDENTITIES_PER_BATCH]：
     * 100 只是一批，不是每日总量），不处理、不写任务终态。不足上限也照常返回，尾批不等待。
     *
     * OpenAlex 未启用时一条都不领（保持任务原状态、不消耗重试预算），也绝不写进度日志 ——
     * worker 每 30 秒检查一次，空闲/未启用的一次检查不应在任务记录与进度日志里留下噪音。
     */
    fun claimDueEnrichmentJobs(limit: Int): List<ExpertAcademicEnrichmentJob> {
        if (openAlexProvider.getIfAvailable() == null) {
            log.info("OpenAlex 未启用，本轮不领取补全任务")
            return emptyList()
        }
        // I-2：到期判定与租约写入用同一套朴素本地时钟（与 07 的 next_attempt_at 口径一致）。
        return enrichmentJobService.claimDue(
            limit.coerceIn(1, MAX_ENRICHMENT_IDENTITIES_PER_BATCH),
            LocalDateTime.now()
        )
    }

    /**
     * I-2/I-3/I-4（08）：处理一批已领取的补全任务 —— 复用 06 的 [enrichProfiles] 按真实 `_id` 补全、
     * 逐人经 07 的 CAS 写终态，并对**成功且 RAW-only** 的专家做定向复评；批次逐源计数写进既有进度 details。
     *
     * - 跨进程互斥靠 07 的租约（完成必须匹配 token，旧 token 不写任何列）；进程内互斥由调用方
     *   （worker / 人工入口）用 [TaskProgressStore.tryStartWithToken] 的同一把锁保证。
     * - RAW 文档整体读不到（索引/Mapping/ES 异常）时不写任何任务终态：任务保持 `RUNNING`，
     *   租约到期后可重领，基础设施故障不烧掉任务的重试预算。
     * - 逐个任务完成前检查取消，取消后剩余任务保持租约未完成（保存未完成状态）。
     * - [taskType] 只决定进度日志归属；`task_execution` 记录由调用方按自己的 triggerType 写入。
     */
    fun processClaimedEnrichmentJobBatch(
        jobs: List<ExpertAcademicEnrichmentJob>,
        requestKind: RequestKind,
        taskType: String = EXPERT_ENRICHMENT_TASK_TYPE
    ): AutoEnrichmentBatchResult {
        val claimed = jobs.filter { it.id != null && it.leaseToken != null }
        if (claimed.isEmpty()) return AutoEnrichmentBatchResult()

        val profiles = expertSearchService.findByDocumentIds(ExpertIndexLevel.RAW, claimed.map { it.expertDocId })
        if (profiles.isEmpty()) {
            throw IllegalStateException(
                "RAW 文档读取失败：${claimed.size} 条补全任务无法定位专家文档，本轮不写任务终态"
            )
        }
        val profilesByDocId = profiles.associateBy { enrichmentDocId(it) }
        val work = claimed.map { job -> job to profilesByDocId[job.expertDocId] }
        val outcomes = enrichProfiles(work.mapNotNull { (_, profile) -> profile }, requestKind)

        val counters = BatchCounters()
        val bySource = LinkedHashMap<String, SourceBucket>()
        var deferredUntil: String? = null
        var cancelled = false

        for ((job, profile) in work) {
            if (progressStore.isCancelled(taskType)) {
                log.info("补全批次已取消，剩余 {} 条任务保持租约未完成", work.size - counters.enqueued)
                cancelled = true
                break
            }
            val bucket = bySource.getOrPut(job.source) { SourceBucket() }
            bucket.enqueued++
            counters.enqueued++
            // 文档读不到（ES 查无此 `_id`）：算可重试失败，绝不伪造成功；故障尝试用尽后由 07 记为 FAILED。
            val initial = profile?.let { outcomes[enrichmentDocId(it)] } ?: ProfileEnrichmentOutcome.RetryableError()
            val outcome = if (initial is ProfileEnrichmentOutcome.Success && isRawOnly(initial.layers) &&
                profile != null && !DiscoveryIdentity.isDiscovery(profile)) {
                counters.revalidated++
                if (revalidateRawOnlySuccess(job.expertDocId)) counters.promoted++
                initial
            } else initial
            if (initial is ProfileEnrichmentOutcome.Success && profile != null &&
                DiscoveryIdentity.isDiscovery(profile)) {
                counters.revalidated++
                if (initial.promoted && outcome is ProfileEnrichmentOutcome.Success) counters.promoted++
            }
            if (outcome is ProfileEnrichmentOutcome.Deferred && deferredUntil == null) {
                deferredUntil = outcome.resetAt.toString()
            }
            if (!enrichmentJobService.complete(job.id!!, job.leaseToken!!, outcome)) {
                // 租约已被其他 worker 拿走或行不再是 RUNNING：不写任何列，也不计入结果桶。
                log.warn("补全任务 {} 未写终态：租约已失效或行已非 RUNNING", job.expertDocId)
                counters.claimLost++
                continue
            }
            when (classifyBatchOutcome(outcome, job.attempts)) {
                BatchOutcomeBucket.SUCCEEDED -> { counters.succeeded++; bucket.succeeded++ }
                BatchOutcomeBucket.PENDING -> { counters.pending++; bucket.pending++ }
                BatchOutcomeBucket.UNMATCHED -> { counters.unmatched++; bucket.unmatched++ }
                BatchOutcomeBucket.FAILED -> { counters.failed++; bucket.failed++ }
            }
        }

        val result = AutoEnrichmentBatchResult(
            claimed = counters.enqueued,
            succeeded = counters.succeeded,
            pending = counters.pending,
            unmatched = counters.unmatched,
            failed = counters.failed,
            claimLost = counters.claimLost,
            revalidated = counters.revalidated,
            promoted = counters.promoted,
            bySource = bySource.mapValues { (_, bucket) -> bucket.toCounts() },
            budgetDeferred = deferredUntil != null,
            deferredUntil = deferredUntil,
            cancelled = cancelled
        )
        recordEnrichmentBatch(taskType, result)
        return result
    }

    /**
     * Legacy non-discovery RAW-only promotion after enrichment. Discovery records instead use
     * targeted revalidation inside enrichProfiles, before their job may become SUCCEEDED.
     */
    private fun isRawOnly(layers: LayerUpdateResult): Boolean =
        layers.updatedAnyLayer() &&
            layers.candidate == LayerUpdateStatus.ABSENT &&
            layers.application == LayerUpdateStatus.ABSENT

    /**
     * Legacy RAW-only revalidation retains its historical best-effort semantics.
     * Discovery revalidation errors are retryable outcomes and cannot report success.
     */
    private fun revalidateRawOnlySuccess(docId: String): Boolean = try {
        revalidationService.revalidateEnrichedRaw(docId) == PromotionOutcome.Promoted
    } catch (e: Exception) {
        log.warn("补全后定向复评失败 {}: {}", docId, e.message)
        false
    }

    /** I-4（08）：把一批的逐源计数写进既有进度 details（不加列、不改前端），并留存供 `/enrich/stats` 读取。 */
    private fun recordEnrichmentBatch(taskType: String, result: AutoEnrichmentBatchResult) {
        lastEnrichmentBatch.set(result)
        progressStore.update(taskType, TaskProgress(
            taskType = taskType,
            status = if (result.cancelled) "CANCELLED" else "COMPLETED",
            batchNumber = -1,
            processedCount = (result.succeeded + result.pending + result.unmatched + result.failed).toLong(),
            totalCount = result.claimed.toLong(),
            message = buildEnrichmentBatchMessage(result),
            details = result.toDetails()
        ), progressStore.getCurrentExecutionId(taskType))
    }

    private fun buildEnrichmentBatchMessage(result: AutoEnrichmentBatchResult): String {
        val deferred = result.deferredUntil?.let { "，额度延期至 $it" } ?: ""
        return "补全批次: 领取 ${result.claimed}, 成功 ${result.succeeded}, 待补 ${result.pending}, " +
            "未匹配 ${result.unmatched}, 失败 ${result.failed}$deferred"
    }

    /**
     * I-4（08）：把 06 的逐人结果投射成批次结果桶，口径与 07 的状态机一致：
     * `Success → SUCCEEDED`；`NotFound`/`NoId → UNMATCHED`；`Partial` 与网络/5xx 故障各消耗一次故障尝试，
     * 达到 [ExpertAcademicEnrichmentJobService.MAX_FAILURE_ATTEMPTS] 即为 `FAILED`，否则 `PENDING`（待重试）；
     * 额度延期与限流不消耗故障尝试。这里只做计数投射，状态本身由 07 写入。
     */
    private fun classifyBatchOutcome(outcome: ProfileEnrichmentOutcome, currentAttempts: Int): BatchOutcomeBucket =
        when (outcome) {
            is ProfileEnrichmentOutcome.Success -> BatchOutcomeBucket.SUCCEEDED
            is ProfileEnrichmentOutcome.Deferred -> BatchOutcomeBucket.PENDING
            ProfileEnrichmentOutcome.NotFound, ProfileEnrichmentOutcome.NoId -> BatchOutcomeBucket.UNMATCHED
            // I-3：身份歧义与「查无此人」同属未匹配 —— 不写事实、不计成功、也不消耗故障尝试。
            ProfileEnrichmentOutcome.AmbiguousIdentity -> BatchOutcomeBucket.UNMATCHED
            is ProfileEnrichmentOutcome.Partial ->
                if (exhaustsFailureBudget(currentAttempts)) BatchOutcomeBucket.FAILED else BatchOutcomeBucket.PENDING
            is ProfileEnrichmentOutcome.RetryableError -> when {
                outcome.rateLimited -> BatchOutcomeBucket.PENDING
                exhaustsFailureBudget(currentAttempts) -> BatchOutcomeBucket.FAILED
                else -> BatchOutcomeBucket.PENDING
            }
        }

    /** 07 的故障尝试上限对齐：本次完成会把故障尝试 +1，达到上限即 `FAILED`。 */
    private fun exhaustsFailureBudget(currentAttempts: Int): Boolean =
        currentAttempts + 1 >= ExpertAcademicEnrichmentJobService.MAX_FAILURE_ATTEMPTS

    /** 批次内累加器（只在本方法的作用域内使用，不进任何持久化契约）。 */
    private class BatchCounters {
        var enqueued = 0
        var succeeded = 0
        var pending = 0
        var unmatched = 0
        var failed = 0
        var claimLost = 0
        var revalidated = 0
        var promoted = 0
    }

    private class SourceBucket {
        var enqueued = 0
        var succeeded = 0
        var pending = 0
        var unmatched = 0
        var failed = 0

        fun toCounts() = AutoEnrichmentSourceCounts(enqueued, succeeded, pending, unmatched, failed)
    }

    private enum class BatchOutcomeBucket { SUCCEEDED, PENDING, UNMATCHED, FAILED }

    /**
     * I-2：学术字段的唯一写入点。按真实 `_id` 对每个已存在层做局部 `_update`：404 跳过、非 404 失败可按层重试；
     * 只写非 null 事实（null 绝不覆盖已有值）并重算分类；不触碰姓名/邮箱/署名机构/运营状态，
     * 也绝不创建缺失层（尤其不创建 APPLICATION）。返回逐层结果而不是单一布尔。
     */
    private fun updateExpertAcademicFields(profile: ExpertProfile, enrichment: AuthorEnrichment): LayerUpdateResult {
        val docId = enrichmentDocId(profile)
        val now = LocalDateTime.now().format(dateFormatter)
        val doc = mutableMapOf<String, Any?>(
            // V-1/I-3：补全只写学术事实与 enrichedAt，不推进根级 `updatedAt`（那是发现/运营写入的语义）。
            "enrichedAt" to now,
            "enrichmentSource" to "OPENALEX"
        )
        // I-2：null 事实不写入（否则 _update 会用 null 擦掉已有指标）。
        enrichment.hIndex?.let { doc["hIndex"] = it }
        enrichment.citationCount?.let { doc["citationCount"] = it }
        enrichment.worksCount?.let { doc["worksCount"] = it }
        enrichment.topics?.takeIf { it.isNotEmpty() }?.let { doc["researchFields"] = it.joinToString(", ") }
        enrichment.researchFieldIds?.let { doc["researchFieldIds"] = it }
        val mergedDisciplineProfile = mergeDisciplineProfile(profile.disciplineProfile, enrichment.disciplineProfile)
        mergedDisciplineProfile?.toEsMap()?.takeIf { it.isNotEmpty() }?.let { doc["disciplineProfile"] = it }
        enrichment.recentWorkTitles?.takeIf { it.isNotEmpty() }?.let { doc["recentWorkTitles"] = it }
        enrichment.patentTitles?.takeIf { it.isNotEmpty() }?.let { doc["patentTitles"] = it }
        enrichment.disciplineCategory?.let { doc["disciplineCategory"] = it }
        // I-3：`enrichment.institutionType` 取自作者 `last_known_institutions[0]`，与文档里显示的
        // 机构（论文 authorship / ORCID 的 institution-name）**不是同一个来源机构对象** ——
        // 绝不跨源覆盖展示机构的类型，因此这个键根本不出现在补全写入体里。
        // I1-3: null 时不写入该键，避免覆盖发现时的真实值；I1-4: 非 null 时无条件覆盖。
        enrichment.lastPublicationYear?.let { doc["lastPublicationYear"] = it }
        val enrichedProfile = profile.copy(
            hIndex = enrichment.hIndex ?: profile.hIndex,
            citationCount = enrichment.citationCount ?: profile.citationCount,
            worksCount = enrichment.worksCount ?: profile.worksCount,
            researchFields = enrichment.topics?.takeIf { it.isNotEmpty() }?.joinToString(", ")
                ?: profile.researchFields,
            researchFieldIds = enrichment.researchFieldIds ?: profile.researchFieldIds,
            disciplineProfile = mergedDisciplineProfile ?: profile.disciplineProfile,
            recentWorkTitles = enrichment.recentWorkTitles?.takeIf { it.isNotEmpty() }
                ?: profile.recentWorkTitles,
            patentTitles = enrichment.patentTitles?.takeIf { it.isNotEmpty() } ?: profile.patentTitles,
            disciplineCategory = enrichment.disciplineCategory ?: profile.disciplineCategory,
            lastPublicationYear = enrichment.lastPublicationYear ?: profile.lastPublicationYear
        )
        doc["expertClassification"] = expertIndexWriterService.classificationNode(expertClassificationService.classify(enrichedProfile))
        val updateBody: Map<String, Any> = if (DiscoveryIdentity.isDiscovery(profile)) {
            mapOf("script" to mapOf("lang" to "painless", "source" to
                "if (ctx._source.identityVerification != params.identity || ctx._source.email != params.email || ctx._source.givenNames != params.given || ctx._source.familyNames != params.family || ctx._source.externalIds != params.externalIds) { ctx.op = 'none'; } else { for (entry in params.doc.entrySet()) { ctx._source[entry.getKey()] = entry.getValue(); } }",
                "params" to mapOf("identity" to profile.identityVerification, "email" to profile.email,
                    "given" to profile.givenNames, "family" to profile.familyNames,
                    "externalIds" to profile.externalIds?.let { objectMapper.readValue(it, Map::class.java) }, "doc" to doc)))
        } else mapOf("doc" to doc)
        return LayerUpdateResult(
            raw = updateAcademicFieldsInLayer(ExpertIndexLevel.RAW, docId, updateBody),
            candidate = updateAcademicFieldsInLayer(ExpertIndexLevel.CANDIDATE, docId, updateBody),
            application = updateAcademicFieldsInLayer(ExpertIndexLevel.APPLICATION, docId, updateBody)
        )
    }

    /**
     * I-2：单层局部更新。HEAD 404 = 该层本来就没有这份文档（跳过，绝不创建）；其余 HEAD 失败与
     * `_update` 失败都标 [LayerUpdateStatus.FAILED] 以便按层重试（成功层在重试时不会被再次破坏）。
     */
    private fun updateAcademicFieldsInLayer(
        level: ExpertIndexLevel,
        docId: String,
        updateBody: Map<String, Any?>
    ): LayerUpdateStatus {
        val index = expertIndexService.indexName(level)
        try {
            restTemplate.exchange(
                "${esProperties.baseUrl}/$index/_doc/$docId", HttpMethod.HEAD, HttpEntity(null, esHeaders()),
                Void::class.java
            )
        } catch (e: HttpClientErrorException) {
            if (e.statusCode == HttpStatus.NOT_FOUND) return LayerUpdateStatus.ABSENT
            log.warn("Failed to check academic field target for {} in index {}: {}", docId, level, e.message)
            return LayerUpdateStatus.FAILED
        } catch (e: Exception) {
            log.warn("Failed to check academic field target for {} in index {}: {}", docId, level, e.message)
            return LayerUpdateStatus.FAILED
        }
        return try {
            val response = restTemplate.exchange(
                "${esProperties.baseUrl}/$index/_update/$docId", HttpMethod.POST,
                HttpEntity(updateBody, esHeaders()), com.fasterxml.jackson.databind.JsonNode::class.java
            )
            if (response.body?.path("result")?.asText() == "noop") LayerUpdateStatus.FAILED else LayerUpdateStatus.UPDATED
        } catch (e: Exception) {
            log.warn("Failed to update academic fields for {} in index {}: {}", docId, level, e.message)
            LayerUpdateStatus.FAILED
        }
    }

    private fun mergeDisciplineProfile(
        existing: com.weibo.talentintroduction.expert.domain.ExpertDisciplineProfile?,
        incoming: com.weibo.talentintroduction.expert.domain.ExpertDisciplineProfile?
    ): com.weibo.talentintroduction.expert.domain.ExpertDisciplineProfile? {
        if (incoming == null) return existing
        if (existing == null) return incoming
        return com.weibo.talentintroduction.expert.domain.ExpertDisciplineProfile(
            primaryFieldId = incoming.primaryFieldId ?: existing.primaryFieldId,
            primarySubfieldId = incoming.primarySubfieldId ?: existing.primarySubfieldId,
            targetFieldShare = incoming.targetFieldShare ?: existing.targetFieldShare,
            medicineShare = incoming.medicineShare ?: existing.medicineShare,
            researchSubfieldIds = incoming.researchSubfieldIds ?: existing.researchSubfieldIds,
            arxivPrimaryCategory = incoming.arxivPrimaryCategory ?: existing.arxivPrimaryCategory
        )
    }

    /** I-1：定位文档一律用真实 `_id`；缺失时退回既有口径 `orcidId`，API ID 绝不参与定位。 */
    private fun enrichmentDocId(profile: ExpertProfile): String = profile.esDocId ?: profile.orcidId

    /** I-1：每批最多 100 个不同身份（OpenAlex 的 OR 过滤上限），配置更小时按配置。 */
    private fun enrichmentBatchSize(): Int =
        openAlexProperties.enrichmentBatchSize.coerceIn(1, MAX_ENRICHMENT_IDENTITIES_PER_BATCH)

    /**
     * I-1：可信作者身份只来自 `externalIds.openAlexAuthorId`，并且只接受 `A` + 数字的规范形状。
     * 任何其他形状（含 `EMAIL-*`、W 前缀、空串）都当作「没有作者 ID」，绝不参与查询或文档定位。
     */
    private fun trustedOpenAlexAuthorId(profile: ExpertProfile): String? {
        if (DiscoveryIdentity.isDiscovery(profile)) {
            return if (DiscoveryIdentity.allowed(profile)) normalizeOpenAlexAuthorId(profile.identityVerification?.openAlexAuthorId) else null
        }
        val externalIds = profile.externalIds ?: return null
        val parsed = try {
            objectMapper.readValue(externalIds, Map::class.java)
        } catch (e: Exception) {
            return null
        }
        return normalizeOpenAlexAuthorId(parsed["openAlexAuthorId"] as? String)
    }

    /** I-1：有效 ORCID = 非空且不是 `EMAIL-*` 主键；`EMAIL-*` 绝不能作为 `filter=orcid:` 的值。 */
    private fun trustedOrcid(profile: ExpertProfile): String? {
        if (DiscoveryIdentity.isDiscovery(profile)) {
            return profile.identityVerification?.orcid?.takeIf {
                DiscoveryIdentity.allowed(profile) && it.matches(Regex("\\d{4}-\\d{4}-\\d{4}-\\d{3}[0-9X]"))
            }
        }
        return profile.orcidId.trim().takeIf { it.isNotEmpty() && !it.startsWith(EMAIL_PRIMARY_KEY_PREFIX) }
    }

    /**
     * I-1/I-3：定向补全共享核心 —— 同一批量核心处理原始库/候选库/申请库中的指定专家。
     * - 每批最多 [MAX_ENRICHMENT_IDENTITIES_PER_BATCH] 个不同身份；先用可信 `externalIds.openAlexAuthorId`，
     *   缺失时用有效 ORCID；两者都没有 = [ProfileEnrichmentOutcome.NoId]，不发作者查询；
     * - `EMAIL-*` 主键绝不当 ORCID 传出去，API ID/ORCID 也绝不替代真实 `_id` 定位文档；
     * - 结果以真实 `esDocId` 为键，逐人一个结果；
     * - 同一 ORCID 在完整响应里对应多个作者 ID 时是 [ProfileEnrichmentOutcome.AmbiguousIdentity]：
     *   该身份分组的全部文档都不写学术事实、不触发再核验、也不请求标题（I-3）；
     * - 额度延期是 [ProfileEnrichmentOutcome.Deferred]（未发请求、不消耗尝试次数），限流/网络失败才是
     *   [ProfileEnrichmentOutcome.RetryableError]；
     * - 基础事实写入成功、但开关控制的最近论文/专利标题子请求失败时是 [ProfileEnrichmentOutcome.Partial]。
     */
    @JvmOverloads
    fun enrichProfiles(
        profiles: List<ExpertProfile>,
        requestKind: RequestKind = RequestKind.HISTORY_ENRICHMENT
    ): Map<String, ProfileEnrichmentOutcome> {
        val outcomes = LinkedHashMap<String, ProfileEnrichmentOutcome>()
        if (profiles.isEmpty()) return outcomes

        val openAlex = openAlexProvider.getIfAvailable()
        if (openAlex == null) {
            // 未启用 OpenAlex：本次无法补全，可等启用后重试（绝不是「查无此人」或「已完成」）。
            profiles.forEach { outcomes[enrichmentDocId(it)] = ProfileEnrichmentOutcome.RetryableError() }
            return outcomes
        }

        val byAuthorId = LinkedHashMap<String, MutableList<ExpertProfile>>()
        val byOrcid = LinkedHashMap<String, MutableList<ExpertProfile>>()
        for (profile in profiles) {
            val authorId = trustedOpenAlexAuthorId(profile)
            val orcid = trustedOrcid(profile)
            when {
                authorId != null -> byAuthorId.getOrPut(authorId) { mutableListOf() }.add(profile)
                orcid != null -> byOrcid.getOrPut(orcid) { mutableListOf() }.add(profile)
                else -> outcomes[enrichmentDocId(profile)] = ProfileEnrichmentOutcome.NoId
            }
        }

        var deferredResetAt = enrichIdentityGroups(byAuthorId, outcomes, requestKind) { ids, kind ->
            openAlex.batchEnrichByAuthorIds(ids, kind)
        }
        if (deferredResetAt == null) {
            deferredResetAt = enrichIdentityGroups(byOrcid, outcomes, requestKind) { ids, kind ->
                openAlex.batchEnrichByOrcids(ids, kind)
            }
        }
        if (deferredResetAt != null) {
            // I-5：额度耗尽后不再发请求，本轮没得出结论的身份一律标 Deferred（可续跑、不算失败）。
            for (profile in profiles) {
                val docId = enrichmentDocId(profile)
                if (!outcomes.containsKey(docId)) outcomes[docId] = ProfileEnrichmentOutcome.Deferred(deferredResetAt)
            }
        }
        return outcomes
    }

    /**
     * 按身份分批查询并写回。[groups] 的键是不同身份，值是该身份对应的全部文档。
     * 返回非 null 表示额度已耗尽：调用方停止后续查询并把剩余身份标 Deferred。
     */
    private fun enrichIdentityGroups(
        groups: Map<String, MutableList<ExpertProfile>>,
        outcomes: MutableMap<String, ProfileEnrichmentOutcome>,
        requestKind: RequestKind,
        query: (List<String>, RequestKind) -> Map<String, EnrichmentOutcome>
    ): Instant? {
        for (chunk in groups.keys.toList().chunked(enrichmentBatchSize())) {
            val lookup = try {
                query(chunk, requestKind)
            } catch (e: OpenAlexBudgetDeferredException) {
                log.info("OpenAlex budget deferred until {}: {} identities not attempted", e.resetAt, chunk.size)
                return e.resetAt
            }
            for (identity in chunk) {
                val profiles = groups[identity].orEmpty()
                when (val found = lookup[identity] ?: EnrichmentOutcome.NotFound) {
                    is EnrichmentOutcome.Success -> {
                        for (profile in profiles) {
                            val layers = updateExpertAcademicFields(profile, found.data)
                            val docId = enrichmentDocId(profile)
                            if (layers.hasFailedLayer() || found.titlesFailed) {
                                outcomes[docId] = ProfileEnrichmentOutcome.Partial(layers, recentWorksFailed = found.titlesFailed)
                            } else if (DiscoveryIdentity.isDiscovery(profile)) {
                                val result = try {
                                    revalidationService.revalidateDiscovery(docId)
                                } catch (e: Exception) {
                                    log.warn("Discovery admission retry required for {}: {}", docId, e.message)
                                    PromotionOutcome.WriteFailed
                                }
                                outcomes[docId] = when (result) {
                                    PromotionOutcome.Promoted -> ProfileEnrichmentOutcome.Success(layers, promoted = true)
                                    PromotionOutcome.AlreadyPresent, is PromotionOutcome.Rejected ->
                                        ProfileEnrichmentOutcome.Success(layers)
                                    else -> ProfileEnrichmentOutcome.RetryableError()
                                }
                            } else outcomes[docId] = ProfileEnrichmentOutcome.Success(layers)
                        }
                    }
                    is EnrichmentOutcome.NotFound ->
                        profiles.forEach { outcomes[enrichmentDocId(it)] = ProfileEnrichmentOutcome.NotFound }
                    is EnrichmentOutcome.AmbiguousIdentity ->
                        // I-3：同一 ORCID 对应多个作者 —— 该分组的**全部**文档都不写学术事实、不触发再核验，
                        // 也不请求最近论文/标题（跳过 updateExpertAcademicFields 与 revalidationService）。
                        profiles.forEach {
                            outcomes[enrichmentDocId(it)] = ProfileEnrichmentOutcome.AmbiguousIdentity
                        }
                    is EnrichmentOutcome.ApiError ->
                        profiles.forEach {
                            outcomes[enrichmentDocId(it)] = ProfileEnrichmentOutcome.RetryableError()
                        }
                    is EnrichmentOutcome.RateLimited ->
                        profiles.forEach {
                            outcomes[enrichmentDocId(it)] = ProfileEnrichmentOutcome.RetryableError(
                                retryAfterMs = found.retryAfterMs, rateLimited = true
                            )
                        }
                }
            }
        }
        return null
    }

    /** I-1（08）：ORCID 就是该文档的真实 `_id`（HEAD 已按它命中），补建任务直接用这个值。 */
    private fun existsInRawIndexByOrcid(orcid: String): DedupResult {
        val url = "${esProperties.baseUrl}/${expertIndexService.indexName(ExpertIndexLevel.RAW)}/_doc/$orcid"
        return try {
            DiscoveryEsRetry.execute("RAW_EXISTS") {
                restTemplate.exchange(url, HttpMethod.HEAD, HttpEntity(null, esHeaders()), Void::class.java)
            }
            DedupResult.Exists(orcid)
        } catch (e: HttpClientErrorException) {
            if (e.statusCode == HttpStatus.NOT_FOUND) DedupResult.NotFound else DedupResult.Error(false)
        } catch (e: Exception) { DedupResult.Error(false) }
    }

    /**
     * I-1（08）：命中时取回匹配文档的真实 `_id`（`size=1` + 不取 `_source`，命中判据仍是 `total`）。
     * 只做去重读取，绝不按新论文的身份改写已入库文档；`_id` 读不到时按 [DedupResult.Exists.docId] 为空处理。
     */
    private fun existsInRawIndexByEmail(email: String, sourceStats: SourceStats, deadline: Instant?, batchNumber: Int): DedupResult {
        val indices = ExpertIndexLevel.values().joinToString(",") { expertIndexService.indexName(it) }
        val url = "${esProperties.baseUrl}/$indices/_search?ignore_unavailable=true"
        val query = mapOf(
            "query" to mapOf("term" to mapOf("email" to DiscoveryIdentity.normalizedEmail(email))),
            "size" to 1,
            "_source" to listOf("email", "givenNames", "familyNames", "identityVerification", "externalIds", "emailSource", "tags")
        )
        // A single loop owns the request budget: 403 gets three retries; existing transient
        // failures retain their three-attempt policy. Never wrap this loop in another retry.
        var sawForbidden = false
        for (attempt in 1..4) {
            if (deadline != null && requestStop(deadline) != null) return DedupResult.Error(false)
            val started = timeSource.now()
            try {
            val response = restTemplate.exchange(url, HttpMethod.POST, HttpEntity(query, esHeaders()),
                com.fasterxml.jackson.databind.JsonNode::class.java).body
            val hits = response?.path("hits")
            val total = hits?.path("total")?.path("value")?.asInt(0) ?: 0
            if (attempt > 1) log.info("event=DISCOVERY_ES_RETRY_RECOVERED operation=DEDUP attempts={}", attempt)
            return if (total > 0) {
                DedupResult.Exists(hits?.path("hits")?.firstOrNull()?.path("_id")?.asText()?.takeIf { it.isNotBlank() }, hits?.path("hits")?.firstOrNull()?.path("_source"))
            } else {
                DedupResult.NotFound
            }
            } catch (e: Exception) {
                if (e is HttpClientErrorException && e.statusCode == HttpStatus.NOT_FOUND) return DedupResult.NotFound
                val forbidden = DiscoveryEsRetry.isForbidden(e)
                sawForbidden = sawForbidden || forbidden
                val transientFailure = (e is HttpStatusCodeException && (e.statusCode.value() == 429 || e.statusCode.value() in 500..599)) ||
                    isRetryableOpenAlexFailure(e)
                // A later 5xx must not restart a fresh deferred retry budget after a 403 episode.
                val retryable = if (forbidden) attempt < 4 else
                    transientFailure && (!sawForbidden || attempt < OPENALEX_MAX_PAGE_ATTEMPTS)
                recordRequestFailure(sourceStats, "DEDUP", e, started, batchNumber, attempt, retryable)
                if (forbidden) {
                    PaperReprocessFailure.log("DISCOVERY_ES_FORBIDDEN_DEDUP", e)
                    if (attempt == 4) {
                        log.warn("event=DISCOVERY_ES_RETRY_EXHAUSTED operation=DEDUP attempts=4 status=403")
                        return DedupResult.Error(false)
                    }
                    try {
                        DiscoveryEsRetry.waitAfterForbidden("DEDUP", attempt, timeSource) {
                            requestStop(deadline ?: Instant.MAX) != null
                        }
                    } catch (_: DiscoveryEsRetryStoppedException) { return DedupResult.Error(false) }
                    continue
                }
                if (!retryable || attempt >= OPENALEX_MAX_PAGE_ATTEMPTS) return DedupResult.Error(retryable)
                val stop = waitForOpenAlexRetry(attempt, deadline ?: Instant.MAX)
                if (stop != null) return DedupResult.Error(false)
            }
        }
        return DedupResult.Error(false)
    }

    private fun buildExternalIds(paper: PaperMetadata, authorEmail: AuthorEmail): String? {
        val ids = mutableMapOf<String, String>()
        paper.pmcId?.let { ids["pmcId"] = it }
        paper.doi?.let { ids["doi"] = it }
        paper.pmid?.let { ids["pmid"] = it }
        authorEmail.orcidId?.let { ids["orcid"] = it }
        // I-1/I-3: 作者 ID 只是 externalIds 的一个子键（合并写入，不覆盖其他导入 ID），
        // 也绝不参与 ES _id：无 ORCID 的专家主键仍是 EMAIL-*。
        normalizeOpenAlexAuthorId(authorEmail.openAlexAuthorId)?.let { ids["openAlexAuthorId"] = it }
        return if (ids.isEmpty()) null else objectMapper.writeValueAsString(ids)
    }

    private fun esHeaders(): HttpHeaders = HttpHeaders().apply {
        contentType = MediaType.APPLICATION_JSON
        val raw = "${esProperties.username}:${esProperties.password}"
        set(HttpHeaders.AUTHORIZATION, "Basic ${Base64.getEncoder().encodeToString(raw.toByteArray(Charsets.UTF_8))}")
    }

    private fun tryGetEmailFromOrcid(orcidId: String): List<String> {
        val orcid = orcidProvider.getIfAvailable() ?: return emptyList()
        try {
            val criteria = PaperSearchCriteria(
                keywords = listOf("orcid:$orcidId"),
                pageSize = 5
            )
            val records = orcid.searchOrcidRecords(criteria)
            val normalizedTarget = orcidId.removePrefix("https://orcid.org/").trim()
            val matched = records.firstOrNull {
                it.orcidId?.removePrefix("https://orcid.org/")?.trim().equals(normalizedTarget, ignoreCase = true)
            }
            return matched?.emails.orEmpty()
        } catch (e: Exception) {
            log.warn("Failed to get email from ORCID for ID {}: {}", orcidId, e.message)
            return emptyList()
        }
    }

    private fun updateRawDocumentEmail(orcidId: String, email: String): Boolean {
        val rawIndex = expertIndexService.indexName(ExpertIndexLevel.RAW)
        val now = LocalDateTime.now().format(dateFormatter)
        val updateBody = mapOf(
            "doc" to mapOf(
                "email" to email,
                "updatedAt" to now
            )
        )
        val updateUrl = "${esProperties.baseUrl}/$rawIndex/_update/$orcidId"
        return try {
            restTemplate.exchange(updateUrl, HttpMethod.POST, HttpEntity(updateBody, esHeaders()),
                com.fasterxml.jackson.databind.JsonNode::class.java)
            true
        } catch (e: Exception) {
            log.warn("Failed to update email for {} in RAW index: {}", orcidId, e.message)
            false
        }
    }

    private fun promoteRawToCandidateWithEmail(profile: ExpertProfile): Boolean {
        if (archiveGuard?.isIdentityArchived(profile.esDocId.orEmpty(), profile.orcidId) == true) return false
        val candidateIndex = expertIndexService.indexName(ExpertIndexLevel.CANDIDATE)
        try {
            restTemplate.exchange(
                "${esProperties.baseUrl}/$candidateIndex/_doc/${profile.orcidId}",
                HttpMethod.HEAD,
                HttpEntity(null, esHeaders()),
                Void::class.java
            )
            log.debug("CANDIDATE already exists for {}, skip promotion", profile.orcidId)
            return false
        } catch (e: HttpClientErrorException) {
            if (e.statusCode != HttpStatus.NOT_FOUND) {
                log.warn("Failed to check CANDIDATE existence for {}: {}", profile.orcidId, e.message)
                return false
            }
        } catch (e: Exception) {
            log.warn("Failed to check CANDIDATE existence for {}: {}", profile.orcidId, e.message)
            return false
        }

        val rawIndex = expertIndexService.indexName(ExpertIndexLevel.RAW)
        val getUrl = "${esProperties.baseUrl}/$rawIndex/_doc/${profile.orcidId}"
        val rawDoc = try {
            val response = restTemplate.exchange(getUrl, HttpMethod.GET, HttpEntity(null, esHeaders()),
                com.fasterxml.jackson.databind.JsonNode::class.java).body
            val source = response?.path("_source")
            if (source != null && !source.isMissingNode) {
                objectMapper.convertValue(source, Map::class.java) as? Map<String, Any?>
            } else null
        } catch (e: Exception) {
            log.warn("Failed to read raw document for promotion: {}", e.message)
            null
        }         ?: return false

        val now = LocalDateTime.now().format(dateFormatter)
        val candidateDoc = rawDoc.toMutableMap().apply {
            put("candidateValidatedAt", now)
            put("updatedAt", now)
            val existingTags = (get("tags") as? List<*>)?.filterIsInstance<String>() ?: emptyList()
            put("tags", (existingTags + "auto_promoted").distinct())
        }
        return expertIndexWriterService.writeCandidateDocument(profile.orcidId, candidateDoc)
    }

    private fun backfillRawEmailsAndPromote(limit: Int = 100) {
        var attemptedCount = 0
        var promotedCount = 0
        expertSearchService.scrollExperts(ExpertIndexLevel.RAW) { batch, batchNumber, totalHits ->
            if (progressStore.isCancelled("EXPERT_DISCOVERY")) return@scrollExperts false
            if (attemptedCount >= limit) return@scrollExperts false

            for (profile in batch) {
                if (DiscoveryIdentity.isDiscovery(profile)) continue
                if (attemptedCount >= limit) break
                if (progressStore.isCancelled("EXPERT_DISCOVERY")) break

                if (profile.email.isNullOrBlank()) {
                    val tempProfile = profile.copy(email = "temp@weibo.com")
                    if (eligibilityService.evaluateEligibility(tempProfile).eligible) {
                        val orcidId = profile.orcidId
                        if (!orcidId.startsWith(EMAIL_PRIMARY_KEY_PREFIX) && orcidId.isNotBlank()) {
                            attemptedCount++
                            val emails = tryGetEmailFromOrcid(orcidId)
                            if (progressStore.isCancelled("EXPERT_DISCOVERY")) break
                            if (emails.isNotEmpty()) {
                                val validEmail = emails.firstOrNull { emailValidationService.validate(it).valid }
                                if (validEmail != null && !progressStore.isCancelled("EXPERT_DISCOVERY")) {
                                    if (updateRawDocumentEmail(orcidId, validEmail)) {
                                        if (progressStore.isCancelled("EXPERT_DISCOVERY")) break
                                        if (promoteRawToCandidateWithEmail(profile.copy(email = validEmail))) {
                                            promotedCount++
                                            log.info("Successfully backfilled email {} for ORCID {} and promoted to CANDIDATE", validEmail, orcidId)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            log.info("RAW email backfill batch {}: attempted={}, promoted={}, totalHits={}", batchNumber, attemptedCount, promotedCount, totalHits)
            attemptedCount < limit
        }
    }
}

// ---------------------------------------------------------------------------
// c2（I-1/I-2/I-4）：持久化队列的对外契约类型
// ---------------------------------------------------------------------------

/** I-2：负载版本。未知版本**不得消费**（形成可观测失败，绝不按旧/新语义猜测）。 */
const val QUEUED_PAYLOAD_VERSION_V1: Int = 1

/** I-2/I-5：不可作为正常工作消费的负载原因（形成轻量可观测 FAILED 诊断，绝不静默丢弃）。 */
const val QUEUE_PAYLOAD_TOO_LARGE: String = "PAYLOAD_TOO_LARGE"

/** I-2：无可靠身份（例如没有 ORCID 的 ORCID 记录）。 */
const val QUEUE_UNIDENTIFIABLE: String = "UNIDENTIFIABLE"

/** I-6：来源名不在本次启用集合内（拒绝把任意 source 字符串当数据源）。 */
const val QUEUE_SOURCE_NOT_ENABLED: String = "SOURCE_NOT_ENABLED"

/** I-1/I-6：来源级取数失败（下一次尝试重放同一页，游标不推进）。 */
const val QUEUE_SEARCH_FAILED: String = "SEARCH_FAILED"

/** I-2：负载版本未知。 */
const val QUEUE_UNKNOWN_PAYLOAD_VERSION: String = "UNKNOWN_PAYLOAD_VERSION"

/** I-4：抽取结果无法反序列化。 */
const val QUEUE_EXTRACTION_UNREADABLE: String = "EXTRACTION_UNREADABLE"

/** I-2：元数据负载无法反序列化。 */
const val QUEUE_PAYLOAD_UNREADABLE: String = "PAYLOAD_UNREADABLE"

/** I-5：抽取结果超过 `extraction-max-bytes`。 */
const val QUEUE_EXTRACTION_TOO_LARGE: String = "EXTRACTION_TOO_LARGE"

private val HEX_DIGITS = "0123456789abcdef".toCharArray()

/**
 * I-2：一条队列工作的**完整信封**（身份 + 版本 + 序列化负载 + 字节数 + 可见性）。
 *
 * [payloadJson] 就是 `payload_version=1` 的序列化契约（PAPER = `PaperMetadata`，RECORD = ORCID 记录）；
 * [itemKey] 是队列唯一键的第二段（`UNIQUE(stream_id, item_key)`），[identityQuality] 说明它是怎么来的。
 */
data class QueuedItemEnvelope(
    val sourceName: String,
    val itemKey: String,
    val identityQuality: String,
    /** `PAPER` / `RECORD`（[QueueItemUnit]）。 */
    val unit: String,
    val payloadVersion: Int,
    val payloadJson: String,
    val payloadBytes: Long,
    /** I-6：可公开下载（有可重取地址或不需要下载）→ 消费者在来源内优先处理。 */
    val publiclyDownloadable: Boolean,
    /** I-2/I-5：非空即本条不能作为正常工作消费，形成轻量 FAILED 诊断。 */
    val rejectReason: String? = null
)

/**
 * I-1/I-6：一次**单页**采集的结果。
 *
 * - [nextCursor] 是下一页要用的游标；[exhausted] 只在把来源翻到底时为 true；
 * - [deferredUntil]/[deferredReason]：额度延期（不是失败，也不是穷尽）；
 * - [errorReason]：来源级取数失败（调用方按来源安排下次尝试，游标保持进入值）；
 * - [windowLimit]：CORE 分片触达供应商 offset 窗口（已切下一分片，未覆盖尾部只记录）。
 */
data class QueuedSourcePage(
    val sourceName: String,
    val unit: String,
    val items: List<QueuedItemEnvelope>,
    val nextCursor: String?,
    val exhausted: Boolean,
    val deferredUntil: Instant? = null,
    val deferredReason: String? = null,
    val errorReason: String? = null,
    val windowLimit: Boolean = false
)

/**
 * I-4/I-6：一条工作的抽取结果。
 *
 * - [Extracted] 的 `extractionJson` **须通过身份规则版本门禁**：后续尝试直接消费、不再下载（I-4）；
 * - [HostBusy] 只延期、绝不消耗 attempts（I-6）；
 * - [Failed] 是适配器抛出的真实异常：可重试的受 5 次上限与退避约束，不可重试的直接 FAILED；
 * - [TooLarge] 形成 FAILED/EXTRACTION_TOO_LARGE 诊断，绝不写截断专家。
 */
sealed class QueuedItemExtraction {
    data class Extracted(
        val extractionJson: String,
        val emailsEmpty: Boolean,
        val httpRequests: Int,
        val contentObtained: Boolean,
        val failureReason: String?
    ) : QueuedItemExtraction()

    object HostBusy : QueuedItemExtraction()

    data class Failed(val reason: String, val retryable: Boolean) : QueuedItemExtraction()

    object TooLarge : QueuedItemExtraction()
}

/**
 * I-4：消费已保存抽取结果的结果。
 *
 * [succeeded] 为 true 只表示「必要写入全部成功，或明确判定没有可收录邮箱」——
 * 后者可以 `SUCCEEDED` 但新增 0（原始 0 与「写失败」必须可区分）。
 */
data class QueuedItemConsumption(
    val indexedExperts: Int = 0,
    val duplicateExperts: Int = 0,
    val promoted: Int = 0,
    val emailsValid: Int = 0,
    val rawWriteFailed: Boolean = false,
    val enqueueFailed: Boolean = false,
    val dedupFailed: Boolean = false,
    /**
     * 01（I-3）：重复发现的同身份补证部分/整体失败 —— 仅内存返回值，不落库。
     * 为 true 时 [succeeded] 必为 false，队列必须按可重试错误保留该 job。
     */
    val identityRepairFailed: Boolean = false,
    /**
     * 05（I-2/I-3）：本页/本次消费有可重试的人物登记失败（STALE/FAILED）。为 true 时 [succeeded]
     * 必为 false，队列必须按可重试错误保留该 job（不无限重试，超限转 FAILED）。
     */
    val registrationFailed: Boolean = false,
    /** 05（I-3）：单位相互独立的登记计数（新增人物 / 追加邮箱 / 需复核 / 范围冲突）。 */
    val personCreated: Int = 0,
    val personAttached: Int = 0,
    val personNeedsReview: Int = 0,
    val personScopeConflict: Int = 0,
    val failureReasons: Map<String, Int> = emptyMap(),
    /** 不可恢复的消费失败（未知版本 / 负载不可读）—— job 直接 FAILED 并给出原因。 */
    val unrecoverableReason: String? = null
) {
    val succeeded: Boolean
        get() = unrecoverableReason == null && !rawWriteFailed && !enqueueFailed && !dedupFailed &&
            !identityRepairFailed && !registrationFailed
}

/**
 * I-4（c2）：`consumeOutcome` 的显式结果 —— 队列据它决定 job 终态；旧流程忽略返回值，
 * 统计语义逐字不变（改动的只是「吞掉的写失败」现在有返回值可观察）。
 */
data class ConsumeOutcomeResult(
    val extractionFailed: Boolean = false,
    val fulltextAttempted: Boolean = false,
    val fulltextObtained: Boolean = false,
    val noEligibleEmail: Boolean = false,
    val emailsValid: Int = 0,
    val indexedExperts: Int = 0,
    val duplicateExperts: Int = 0,
    val promoted: Int = 0,
    val rawWriteFailed: Boolean = false,
    val enqueueFailed: Boolean = false,
    val dedupFailed: Boolean = false,
    /** 01（I-3）：本页/本次消费有补证部分/整体失败；仅内存返回值，不落库。 */
    val identityRepairFailed: Boolean = false,
    /**
     * 05（I-2/I-3）：本页/本次消费有可重试的人物登记失败；仅内存返回值，不落库。
     * 为 true 时消费入口必须保留可重试错误、不推进当前页。
     */
    val registrationFailed: Boolean = false,
    /** 05（I-3）：单位相互独立的登记计数（新增人物 / 追加邮箱 / 需复核 / 范围冲突）。 */
    val personCreated: Int = 0,
    val personAttached: Int = 0,
    val personNeedsReview: Int = 0,
    val personScopeConflict: Int = 0,
    val failureReasons: Map<String, Int> = emptyMap()
)

/**
 * I-1: 单来源一次运行的结果。[resumeCursor] 是可以安全续跑的游标（首请求失败/部分页/取消/预算停止
 * 时保持进入该页的值）；[exhausted] 只在把来源翻到底时为 true；[stopReason] 见 [DiscoveryStopReason]。
 *
 * c4 的 CORE/ORCID 分页继续使用本类型，异常分支只允许产出 failed/deferred 结果，绝不产出
 * `exhausted = true`。新增的 [retry] 默认 null，CORE/ORCID 与「不进入恢复」的路径逐字兼容。
 */
data class SourceRunOutcome(
    val resumeCursor: String?,
    val exhausted: Boolean,
    val stopReason: String,
    /** I-1: 非空表示本来源已安排一次有限延迟恢复，调用方必须回访同一页入口（而不是记终止失败）。 */
    val retry: SourceRetryPending? = null
)

/**
 * I-1/I-3：短尝试用尽后的待恢复信息，同时也是下一次回访的完整入口上下文。
 *
 * - [reason] 只允许脱敏码（`REMOTE_TLS_HANDSHAKE`/`TIMEOUT`/`NETWORK_IO`/`HTTP_5xx`），不含 URL 或密钥；
 * - [resumeCursor] 是本轮内存中的确切页入口（null 是合法的「第一页」）；
 * - [processedBaseline] 是页面入口停止时已处理（且已提交）的数量，回访时从这里起步 ——
 *   既不重新获得完整额度，也不会把已计过的论文再加一遍。
 */
data class SourceRetryPending(
    val round: Int,
    val maxRounds: Int,
    val nextRetryAt: Instant,
    val reason: String,
    val resumeCursor: String?,
    val processedBaseline: Int,
    /** Source-local completed/consumed batch baseline; a failed search has not entered its next batch yet. */
    val batchBaseline: Int = 0,
    @get:com.fasterxml.jackson.annotation.JsonIgnore val consumePending: (() -> String?)? = null,
    val consumedNextCursor: String? = null,
    @get:com.fasterxml.jackson.annotation.JsonIgnore val retryAllowed: (() -> Boolean)? = null
)

/** I-1: 单来源运行的停止原因，与主方案「每种约束各自给原因」对齐。 */
object DiscoveryStopReason {
    const val EXHAUSTED = "EXHAUSTED"
    const val SEARCH_FAILED = "SEARCH_FAILED"
    const val BUDGET_DEFERRED = "BUDGET_DEFERRED"
    const val CIRCUIT_BREAKER = "CIRCUIT_BREAKER"
    const val CANCELLED = "CANCELLED"
    const val DEDUP_INCOMPLETE = "DEDUP_INCOMPLETE"
    const val GLOBAL_PAPER_LIMIT = "GLOBAL_PAPER_LIMIT"
    const val GLOBAL_AUTHOR_LIMIT = "GLOBAL_AUTHOR_LIMIT"
    const val SOURCE_LIMIT = "SOURCE_LIMIT"
    const val PAGE_PARTIAL = "PAGE_PARTIAL"
    const val PAGE_CONSUMED = "PAGE_CONSUMED"
    const val EMPTY_PAGE = "EMPTY_PAGE"
    const val RAW_WRITE_INCOMPLETE = "RAW_WRITE_INCOMPLETE"

    /**
     * I-1（08）：页内 RAW 已落库但补全任务入队未完成（数据库错误）。与 [RAW_WRITE_INCOMPLETE] 一样
     * 保留进入该页的游标以便重放补建，但原因单独给：两者是不同的持久化缺口。
     */
    const val ENQUEUE_INCOMPLETE = "ENQUEUE_INCOMPLETE"

    /**
     * 01（I-3）：页内重复发现补证部分/整体失败。与 [RAW_WRITE_INCOMPLETE]/[ENQUEUE_INCOMPLETE]
     * 一样保留进入该页的游标以便重放：补证未完成的页不推进、不记成功。
     */
    const val IDENTITY_REPAIR_INCOMPLETE = "IDENTITY_REPAIR_INCOMPLETE"

    /**
     * 05（I-3）：页内存在可重试的人物登记失败（STALE/FAILED）。与 [IDENTITY_REPAIR_INCOMPLETE]
     * 一样保留进入该页的游标以便重放：登记未完成的页不推进、不记成功。
     */
    const val PERSON_REGISTRATION_INCOMPLETE = "PERSON_REGISTRATION_INCOMPLETE"

    /**
     * I-4: 分片触达供应商分页窗口（CORE offset 9000 / ORCID start 9999）。这是「该分片停止」，
     * 既不是搜索失败也不是穷尽：游标切到下一分片，未覆盖尾部只在日志与 failureReasons 里记录。
     */
    const val WINDOW_LIMIT = "WINDOW_LIMIT"

    /**
     * I-3（09）：单次发现的运行级时间预算到点。与额度延期/熔断一样保留进入该页的检查点，
     * 不把未消费的半页当成已消费，也绝不置 `exhausted`。
     */
    const val TIME_BUDGET = "TIME_BUDGET"

    /**
     * I-4：来源正在等待有限延迟恢复 —— 这是**运行中**状态，不是终态错误：不新增 task_execution 状态，
     * 等待期间 `sourceFailureCount=0`、`pendingWork=true`、`exhausted=false`。真正用尽所有尝试才会记
     * 一次 [SEARCH_FAILED]；恢复成功则按实际停止原因覆盖本值。
     */
    const val RETRY_WAIT = "RETRY_WAIT"
}

/**
 * 人工补全 scope（08 追加 [DISCOVERY_PENDING]，Plan 05 追加 [DISCIPLINE_PROFILE_BACKFILL]）：
 * - [DEFAULT] / [INSTITUTION_TYPE_BACKFILL] / [LAST_PUBLICATION_YEAR_BACKFILL]：既有历史回填口径，语义不变；
 * - [DISCIPLINE_PROFILE_BACKFILL]：存量深度发现候选（含 `EMAIL-*`）补采 `disciplineProfile` 并触发受保护重验；
 * - [DISCOVERY_PENDING]：显式重试自动补全队列里到期/待重试的任务（PENDING、到点的 RETRY_WAIT、
 *   租约已过期的 RUNNING），与 worker 走同一批次核心。
 */
enum class EnrichmentScope {
    DEFAULT,
    INSTITUTION_TYPE_BACKFILL,
    LAST_PUBLICATION_YEAR_BACKFILL,
    DISCIPLINE_PROFILE_BACKFILL,
    DISCOVERY_PENDING
}

/** I-1：无 ORCID 的专家主键前缀 —— 它不是 ORCID，绝不能作为 `filter=orcid:` 的值传给 OpenAlex。 */
private const val EMAIL_PRIMARY_KEY_PREFIX = "EMAIL-"

/** I-1：OpenAlex 的 `filter=...|...` 每批最多 100 个不同身份。 */
private const val MAX_ENRICHMENT_IDENTITIES_PER_BATCH = 100

private const val OPENALEX_MAX_PAGE_ATTEMPTS = 3
private val OPENALEX_RETRYABLE_HTTP_STATUS = setOf(500, 502, 503, 504)

/** I-1/I-7：短等待与延迟恢复等待的检查粒度（≤100ms，取消/超时必须在下一片内被观察到）。 */
private const val RETRY_WAIT_SLICE_MS = 100L

/**
 * I-5：重试事件（安排等待 / 回访开始 / 恢复结束）用的非批次日志号。
 * `batchOnly=true` 只聚合 `batchNumber > 0` 的日志，因此既有按批聚合规则逐字不变。
 */
private const val RETRY_EVENT_BATCH_NUMBER = 0

/** I-5：运行中详情里 summaryText 的占位终态（不是 task_execution 状态）。 */
private const val SUMMARY_STATUS_RUNNING = "RUNNING"

/** I-1（08）：补全入队的失败原因码（与 [DiscoveryStopReason.ENQUEUE_INCOMPLETE] 配对）。 */
private const val ENRICHMENT_ENQUEUE_FAILED = "ENRICHMENT_ENQUEUE_FAILED"

/** 04（I-1）：准入接缝未装配（仅历史单测/未接线）—— 不伪造结论、不晋升，按此原因计入过滤。 */
private const val ADMISSION_SERVICE_UNAVAILABLE = "ADMISSION_SERVICE_UNAVAILABLE"

/** I-4（08）：补全任务的任务类型（worker 与人工入口共用同一把互斥锁）。 */
const val EXPERT_ENRICHMENT_TASK_TYPE = "EXPERT_ENRICHMENT"

/** I-2：单层学术字段写入结果。 */
enum class LayerUpdateStatus {
    /** 文档存在且局部 `_update` 成功。 */
    UPDATED,
    /** HEAD 404：该层本来就没有这份文档，按计划跳过（绝不创建）。 */
    ABSENT,
    /** HEAD 非 404 失败或 `_update` 失败：该层可重试。 */
    FAILED
}

/**
 * I-2：三层局部更新的逐层结果。c7 直接把本类型存进 `result_json`，三个字段名即持久化契约。
 * 判定一律用方法，避免序列化出派生键。
 */
data class LayerUpdateResult(
    val raw: LayerUpdateStatus,
    val candidate: LayerUpdateStatus,
    val application: LayerUpdateStatus
) {
    /** 至少有一层真实写成功（RAW-only 补全同样算成功）。 */
    fun updatedAnyLayer(): Boolean =
        raw == LayerUpdateStatus.UPDATED ||
            candidate == LayerUpdateStatus.UPDATED ||
            application == LayerUpdateStatus.UPDATED

    /** 存在「该层本来存在但没写成功」的层：整体只能算部分完成，可按层重试。 */
    fun hasFailedLayer(): Boolean =
        raw == LayerUpdateStatus.FAILED ||
            candidate == LayerUpdateStatus.FAILED ||
            application == LayerUpdateStatus.FAILED
}

/**
 * 定向补全的逐人结果（跨子计划契约：变体名与语义固定，c7 依此持久化任务状态）。
 * 结果按真实 `esDocId` 为键；`NoId` 与 `NotFound` 都不得伪造成 `Success`。
 */
sealed class ProfileEnrichmentOutcome {
    /** 学术事实已按真实 `_id` 局部写入全部现存层。 */
    data class Success(val layers: LayerUpdateResult, val promoted: Boolean = false) : ProfileEnrichmentOutcome()

    /**
     * 基础事实已拿到，但仍有未完成部分：
     * [layers].[LayerUpdateResult.hasFailedLayer] 表示某现存层没写成功（可按层重试）；
     * [recentWorksFailed] 表示开关控制的最近论文/专利标题子请求失败（可单独重试，空结果不算失败）。
     */
    data class Partial(val layers: LayerUpdateResult, val recentWorksFailed: Boolean) : ProfileEnrichmentOutcome()

    /** OpenAlex 日额度延期：[resetAt] 是额度实际重置时刻；未发请求，重试不消耗故障尝试次数。 */
    data class Deferred(val resetAt: Instant) : ProfileEnrichmentOutcome()

    /** OpenAlex 明确查无此身份（有 A ID/ORCID 但作者不存在）。 */
    object NotFound : ProfileEnrichmentOutcome()

    /** 无可靠身份（既无 A ID 也无有效 ORCID）：绝不发作者查询。 */
    object NoId : ProfileEnrichmentOutcome()

    /**
     * I-3：同一 ORCID 在 OpenAlex 完整响应里对应多个不同作者 ID，本次无法唯一选择作者。
     * 语义只表示「本次没有唯一身份」：不写任何学术事实、不触发再资格核验、不请求最近论文/标题，
     * 也不清空既有字段；队列侧按未匹配处理（复用 `UNMATCHED` + `AUTHOR_IDENTITY_AMBIGUOUS`）。
     */
    object AmbiguousIdentity : ProfileEnrichmentOutcome()

    /** 可重试的失败。[rateLimited] = true 是供应商限流（旧人工入口按 WAIT/ABORT 语义退避重试）。 */
    data class RetryableError(
        val retryAfterMs: Long? = null,
        val rateLimited: Boolean = false
    ) : ProfileEnrichmentOutcome()
}

/**
 * I-4（08）：单个来源在本批次补全里的计数。四个结果桶与 07 的任务终态同口径
 * （成功 / 待重试 / 未匹配 / 失败），`enqueued` 是本批为该来源领取处理的任务数。
 * 这是进度 details 与 `/enrich/stats` 的展示口径，不是任务生命周期的唯一事实（那是任务表本身）。
 */
data class AutoEnrichmentSourceCounts(
    val enqueued: Int = 0,
    val succeeded: Int = 0,
    val pending: Int = 0,
    val unmatched: Int = 0,
    val failed: Int = 0
)

/**
 * I-2/I-4（08）：一批补全的结果 —— 领取了多少、逐源成功/待补/未匹配/失败多少，以及额度延期与取消。
 * worker 用它写自己的 EXPERT_ENRICHMENT 任务记录（逐源计数放在既有 details/result_summary JSON 里），
 * `/enrich/stats` 用它展示最近一批；发现成功数与本结果完全无关（不叠加）。
 */
data class AutoEnrichmentBatchResult(
    /** 本批实际交给补全核心的任务数（= 各来源 `enqueued` 之和）。 */
    val claimed: Int = 0,
    val succeeded: Int = 0,
    /** 到点待重试（含额度延期、限流、可重试故障）的任务数。 */
    val pending: Int = 0,
    val unmatched: Int = 0,
    val failed: Int = 0,
    /** 完成时租约已失效/行不再是 RUNNING 的任务数（不写任何列）。 */
    val claimLost: Int = 0,
    /** 达到 06 定向复评条件（成功且 RAW-only）的专家数与其候选晋升数。 */
    val revalidated: Int = 0,
    val promoted: Int = 0,
    val bySource: Map<String, AutoEnrichmentSourceCounts> = emptyMap(),
    /** OpenAlex 日额度延期：本批没有继续重试，其余来源的发现/补全不受影响。 */
    val budgetDeferred: Boolean = false,
    val deferredUntil: String? = null,
    val cancelled: Boolean = false
) : TaskExecutionSummaryProvider {
    override val taskSuccessCount: Int get() = succeeded

    /** 未匹配（无可靠身份/查无作者）与故障失败都算本批未完成的任务。 */
    override val taskFailureCount: Int get() = failed + unmatched

    override val taskFinalStatus: String?
        get() = when {
            cancelled -> "CANCELLED"
            budgetDeferred || pending > 0 -> "PARTIAL_SUCCESS"
            else -> null
        }

    /** I-4：逐源入队/成功/待补/未匹配/失败 —— 只进既有 details/result_summary JSON，不加列也不改前端。 */
    fun toDetails(): Map<String, Any> {
        val details = LinkedHashMap<String, Any>()
        details["claimed"] = claimed
        details["succeeded"] = succeeded
        details["pending"] = pending
        details["unmatched"] = unmatched
        details["failed"] = failed
        details["revalidated"] = revalidated
        details["promoted"] = promoted
        details["budgetDeferred"] = budgetDeferred
        if (claimLost > 0) details["claimLost"] = claimLost
        deferredUntil?.let { details["deferredUntil"] = it }
        details["bySource"] = bySource.mapValues { (_, counts) ->
            mapOf(
                "enqueued" to counts.enqueued,
                "succeeded" to counts.succeeded,
                "pending" to counts.pending,
                "unmatched" to counts.unmatched,
                "failed" to counts.failed
            )
        }
        return details
    }
}

data class EnrichmentStats(
    val pending: Long,
    val enrichedLast30d: Long,
    val total: Long,
    val institutionTypePending: Long,
    val lastPublicationYearPending: Long,
    /**
     * I-4（08）：最近一批自动/待补补全的逐源计数（进程内观测值，重启即空）；
     * 历史任务的详情始终是当时快照，不会被后续补全改写。
     */
    val autoEnrichment: AutoEnrichmentBatchResult? = null
)

data class EnrichmentResult(
    val enriched: Int,
    val failed: Int,
    val failureReasons: Map<String, Int> = emptyMap(),
    val wasCancelled: Boolean = false,
    val circuitBreakerTripped: Boolean = false,
    /** I-5：OpenAlex 日额度延期导致本轮提前停止 —— 不是失败，剩余工作可续跑。 */
    val budgetDeferred: Boolean = false
) : TaskExecutionSummaryProvider {
    override val taskSuccessCount: Int get() = enriched
    override val taskFailureCount: Int get() = failed
    override val taskFinalStatus: String?
        get() = when {
            wasCancelled -> "CANCELLED"
            circuitBreakerTripped -> "FAILED"
            budgetDeferred -> "PARTIAL_SUCCESS"
            else -> null
        }
}
