package com.weibo.talentintroduction.expert.controller

import com.weibo.talentintroduction.auth.config.AuthSessionKeys
import com.weibo.talentintroduction.auth.config.MailReadAccessDeniedException
import com.weibo.talentintroduction.auth.config.MailReadOnlyPolicy
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import javax.servlet.http.HttpServletRequest
import com.weibo.talentintroduction.campaign.repository.ExpertContactRepository
import com.weibo.talentintroduction.campaign.service.OperatorStatusReconcileService
import com.weibo.talentintroduction.discovery.service.DiscoveryPersonDetail
import com.weibo.talentintroduction.discovery.service.DiscoveryPersonQueryService
import com.weibo.talentintroduction.expert.domain.BoundRoleFilter
import com.weibo.talentintroduction.expert.domain.ExpertIndexLevel
import com.weibo.talentintroduction.expert.domain.ExpertProfile
import com.weibo.talentintroduction.expert.domain.PromotionScanResult
import com.weibo.talentintroduction.expert.domain.RevalidationResult
import com.weibo.talentintroduction.expert.service.EligibilityFilterService
import com.weibo.talentintroduction.expert.service.EligibilityFiltersResponse
import com.weibo.talentintroduction.expert.service.CandidateOperatorStatusSyncService
import com.weibo.talentintroduction.expert.service.ExpertIndexWriterService
import com.weibo.talentintroduction.expert.service.ExpertRevalidationService
import com.weibo.talentintroduction.expert.service.EmailDomainCount
import com.weibo.talentintroduction.expert.service.RegionCount
import com.weibo.talentintroduction.expert.service.TagCount
import com.weibo.talentintroduction.expert.service.ExpertIdNormalizer
import com.weibo.talentintroduction.expert.service.ExpertRoleBindingService
import com.weibo.talentintroduction.expert.service.ExpertSearchService
import com.weibo.talentintroduction.mail.service.IntroductionMailComposer
import com.weibo.talentintroduction.mail.service.TemplateVariableItem
import com.weibo.talentintroduction.task.service.TaskExecutionService
import com.weibo.talentintroduction.task.service.TaskProgress
import com.weibo.talentintroduction.task.service.TaskProgressStore
import com.weibo.talentintroduction.task.domain.TaskLaunchResponse
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Instant

@RestController
@RequestMapping("/api/experts")
class ExpertIndexController(
    private val expertSearchService: ExpertSearchService,
    private val expertContactRepository: ExpertContactRepository,
    private val expertIndexWriterService: ExpertIndexWriterService,
    private val candidateOperatorStatusSyncService: CandidateOperatorStatusSyncService,
    private val revalidationService: ExpertRevalidationService,
    private val taskExecutionService: TaskExecutionService,
    private val progressStore: TaskProgressStore,
    private val eligibilityFilterService: EligibilityFilterService,
    private val introductionMailComposer: IntroductionMailComposer,
    private val jdbc: NamedParameterJdbcTemplate,
    // 尾部可空默认参数（照 ManualExpertMailService.mailVariableService 先例）：
    // 生产由 Spring 注入 @Service bean；既有 ExpertIndexControllerTest 以 9 个位置参数直接构造，
    // 加默认值后无需改动该未授权测试文件。端点内 requireNotNull 兜底（生产必非空）。
    private val operatorStatusReconcileService: OperatorStatusReconcileService? = null,
    // 06：人物口径只读查询服务（列表/计数/聚合与人物详情）。尾部可空默认，端点内 requireNotNull 兜底。
    private val personQueryService: DiscoveryPersonQueryService? = null,
    private val expertRoleBindingService: ExpertRoleBindingService? = null,
    private val coverageService: com.weibo.talentintroduction.campaign.service.MaterialCoverageService? = null
) {
    @GetMapping
    fun listExperts(
        @RequestParam(defaultValue = "CANDIDATE") level: ExpertIndexLevel,
        @RequestParam(defaultValue = "50") size: Int,
        @RequestParam(required = false) tag: String?,
        @RequestParam(required = false) sortBy: String?,
        @RequestParam(defaultValue = "0") from: Int,
        @RequestParam(required = false) operatorStatus: String?,
        @RequestParam(required = false) emailDomain: String?,
        @RequestParam(required = false) region: String?,
        @RequestParam(required = false) hIndexMin: Int? = null,
        @RequestParam(required = false) citationCountMin: Int? = null,
        @RequestParam(required = false) recentYears: Int? = null,
        @RequestParam(required = false) hasField: List<String>? = null,
        @RequestParam(required = false) discipline: String? = null,
        @RequestParam(required = false) expertType: List<String>? = null,
        @RequestParam(required = false) boundRole: String? = null,
        @RequestParam(required = false) materialFilter: String? = null
    ): ExpertListResponse {
        val roleFilter = ExpertRoleBindingService.parseFilter(boundRole)
        val coverage = materialFilter?.let { requireNotNull(coverageService).read(it) }
        var includeOrcidIds = when (roleFilter) {
            is BoundRoleFilter.Role -> {
                val keys = expertRoleBindingService?.findExpertKeysByRole(roleFilter.roleCode).orEmpty()
                if (keys.isEmpty()) return ExpertListResponse(emptyList(), 0L)
                ExpertRoleBindingService.expandEsOrcidVariants(keys)
            }
            else -> null
        }
        var excludeOrcidIds = when (roleFilter) {
            is BoundRoleFilter.Unassigned -> {
                val keys = expertRoleBindingService?.findAllBoundExpertKeys().orEmpty()
                ExpertRoleBindingService.expandEsOrcidVariants(keys)
            }
            else -> null
        }
        if (coverage != null && coverage.ids.isNotEmpty()) {
            val keys = ExpertRoleBindingService.expandEsOrcidVariants(requireNotNull(coverageService).orcids(coverage.ids))
            if (coverage.exclude) excludeOrcidIds = excludeOrcidIds.orEmpty() + keys
            else includeOrcidIds = includeOrcidIds?.intersect(keys.toSet())?.toList() ?: keys
        } else if (coverage?.exclude == false) return ExpertListResponse(emptyList(), 0L)
        val result = requirePersonQuery().searchPersons(
            level = level,
            size = size,
            tag = tag,
            sortBy = sortBy,
            from = from,
            operatorStatus = operatorStatus,
            emailDomain = emailDomain,
            region = region,
            hIndexMin = hIndexMin,
            citationCountMin = citationCountMin,
            recentYears = recentYears,
            hasField = hasField,
            discipline = discipline,
            expertTypes = expertType.orEmpty(),
            includeOrcidIds = includeOrcidIds,
            excludeOrcidIds = excludeOrcidIds
        )
        val orcidIds = result.experts.map { it.profile.orcidId }.filter { it.isNotBlank() }
        val contactMap = if (orcidIds.isEmpty()) emptyMap() else expertContactRepository
            .findByOrcidIdIn(orcidIds)
            .groupBy { ExpertIdNormalizer.normalize(it.orcidId) }
            .mapValues { (_, contacts) -> contacts.maxByOrNull { it.updatedAt ?: java.time.LocalDateTime.MIN } }
        val roleMap = if (orcidIds.isEmpty()) emptyMap() else expertRoleBindingService?.findByExpertKeys(orcidIds).orEmpty()

        val experts = result.experts.map { entry ->
            val expert = entry.profile
            val normalizedKey = ExpertIdNormalizer.normalize(expert.orcidId)
            val contact = contactMap[normalizedKey]
            val roleBinding = roleMap[normalizedKey]
            ExpertIndexResponse.from(
                expert = expert,
                level = level,
                contactId = contact?.id,
                contactStatus = contact?.currentStatus,
                needsManualAttention = contact?.needsManualAttention ?: false,
                autoReplyEnabled = contact?.autoReplyEnabled ?: true,
                boundSenderAccountCode = contact?.boundSenderAccountCode,
                senderAccountChanged = contact?.senderAccountChanged ?: false,
                operatorStatus = contact?.operatorStatus ?: expert.operatorStatus ?: "NOT_CONTACTED",
                memberCount = entry.memberCount,
                boundRoleCode = roleBinding?.roleCode,
                boundRoleName = roleBinding?.roleDisplayName
            )
        }
        return ExpertListResponse(experts = experts, totalHits = result.totalHits,
            materialCoverage = coverage?.page(experts.mapNotNull { it.contactId }).orEmpty())
    }

    @PostMapping("/reindex-applications")
    fun reindexApplications(
        @RequestParam(defaultValue = "100") limit: Int
    ): ReindexResult {
        require(limit in 1..1000) { "limit must be between 1 and 1000" }
        val contacts = expertContactRepository
            .findAllByOrderByUpdatedAtDesc()
            .filter { !it.applicationIndexed && it.firstReplyAt != null }
            .take(limit)
        var success = 0
        var failure = 0
        contacts.forEach { contact ->
            val firstReply = contact.firstReplyAt ?: return@forEach
            val ok = expertIndexWriterService.promoteToApplication(
                orcid = contact.orcidId,
                contact = contact,
                firstReplyAt = firstReply.toInstant(java.time.ZoneId.systemDefault().rules.getOffset(firstReply))
            )
            if (ok) {
                expertContactRepository.save(contact.copy(applicationIndexed = true, currentIndexLevel = "APPLICATION"))
                success += 1
            } else {
                failure += 1
            }
        }
        return ReindexResult(total = contacts.size, success = success, failure = failure)
    }

    @PostMapping("/revalidate-candidates")
    fun revalidateCandidates(): ResponseEntity<Any> {
        val (started, token) = progressStore.tryStartWithToken("EXPERT_REVALIDATION", TaskProgress(
            taskType = "EXPERT_REVALIDATION", status = "RUNNING",
            batchNumber = 0, processedCount = 0, totalCount = 0, message = "初始化中..."
        ))
        if (!started) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(mapOf("message" to "任务正在执行中，请等待完成"))
        }
        var executionId: Long? = null
        try {
            val (savedExecution, result) = taskExecutionService.runAndRecordWithResult(
                "EXPERT_REVALIDATION", "MANUAL", "revalidate-candidates",
                onStarted = { id ->
                    executionId = id
                    progressStore.bindExecutionId("EXPERT_REVALIDATION", token, id)
                }
            ) {
                revalidationService.revalidateCandidates()
            }
            return ResponseEntity.ok(TaskLaunchResponse(savedExecution.id!!, result))
        } catch (ex: Exception) {
            progressStore.update("EXPERT_REVALIDATION", TaskProgress(
                taskType = "EXPERT_REVALIDATION", status = "FAILED",
                batchNumber = 0, processedCount = 0, totalCount = 0,
                message = ex.message ?: "初始化失败"
            ), executionId)
            throw ex
        } finally {
            val execId = executionId
            if (execId != null) {
                progressStore.clearExecutionContext("EXPERT_REVALIDATION", execId)
            } else {
                progressStore.clearExecutionContext("EXPERT_REVALIDATION", token)
            }
        }
    }

    @PostMapping("/promote-eligible-raw")
    fun promoteEligibleRaw(): ResponseEntity<Any> {
        val (started, token) = progressStore.tryStartWithToken("RAW_PROMOTION_SCAN", TaskProgress(
            taskType = "RAW_PROMOTION_SCAN", status = "RUNNING",
            batchNumber = 0, processedCount = 0, totalCount = 0, message = "初始化中..."
        ))
        if (!started) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(mapOf("message" to "任务正在执行中，请等待完成"))
        }
        var executionId: Long? = null
        try {
            val (savedExecution, result) = taskExecutionService.runAndRecordWithResult(
                "RAW_PROMOTION_SCAN", "MANUAL", "promote-eligible-raw",
                onStarted = { id ->
                    executionId = id
                    progressStore.bindExecutionId("RAW_PROMOTION_SCAN", token, id)
                }
            ) {
                revalidationService.promoteEligibleRawExperts()
            }
            return ResponseEntity.ok(TaskLaunchResponse(savedExecution.id!!, result))
        } catch (ex: Exception) {
            progressStore.update("RAW_PROMOTION_SCAN", TaskProgress(
                taskType = "RAW_PROMOTION_SCAN", status = "FAILED",
                batchNumber = 0, processedCount = 0, totalCount = 0,
                message = ex.message ?: "初始化失败"
            ), executionId)
            throw ex
        } finally {
            val execId = executionId
            if (execId != null) {
                progressStore.clearExecutionContext("RAW_PROMOTION_SCAN", execId)
            } else {
                progressStore.clearExecutionContext("RAW_PROMOTION_SCAN", token)
            }
        }
    }

    @PostMapping("/backfill-operator-status")
    fun backfillOperatorStatus(): ResponseEntity<Any> {
        return try {
            val (_, result) = taskExecutionService.runAndRecordWithResult(
                "CANDIDATE_OPERATOR_STATUS_SYNC",
                "MANUAL",
                "backfill-operator-status"
            ) {
                candidateOperatorStatusSyncService.reconcileAll()
            }
            ResponseEntity.ok(BackfillResult(
                total = result.total,
                success = result.success,
                failure = result.failure,
                skipped = result.skipped
            ))
        } catch (ex: IllegalStateException) {
            ResponseEntity.badRequest().body(mapOf("message" to (ex.message ?: "同步失败")))
        }
    }

    @PostMapping("/reconcile-operator-status")
    fun reconcileOperatorStatus(): ResponseEntity<Any> {
        return try {
            val (_, result) = taskExecutionService.runAndRecordWithResult(
                "OPERATOR_STATUS_RECONCILE",
                "MANUAL",
                "reconcile-operator-status"
            ) {
                requireNotNull(operatorStatusReconcileService) { "OperatorStatusReconcileService 未注入" }.reconcile()
            }
            ResponseEntity.ok(result)
        } catch (ex: IllegalStateException) {
            ResponseEntity.badRequest().body(mapOf("message" to (ex.message ?: "对账失败")))
        }
    }

    @GetMapping("/eligibility-filters")
    fun getEligibilityFilters(): ResponseEntity<EligibilityFiltersResponse> {
        return ResponseEntity.ok(eligibilityFilterService.getAll())
    }

    @PutMapping("/eligibility-filters")
    fun updateEligibilityFilters(@RequestBody updates: Map<String, String>): ResponseEntity<EligibilityFiltersResponse> {
        updates.forEach { (key, value) -> eligibilityFilterService.update(key, value) }
        return ResponseEntity.ok(eligibilityFilterService.getAll())
    }

    @GetMapping("/email-providers")
    fun getEmailProviders(
        @RequestParam(defaultValue = "CANDIDATE") level: ExpertIndexLevel,
        @RequestParam(required = false) tag: String? = null,
        @RequestParam(required = false) operatorStatus: String? = null,
        @RequestParam(required = false) region: String? = null
    ): List<EmailDomainCount> {
        return requirePersonQuery().aggregateEmailDomainsPersons(level, tag, operatorStatus, region)
    }

    @GetMapping("/regions")
    fun getRegions(
        @RequestParam(defaultValue = "CANDIDATE") level: ExpertIndexLevel,
        @RequestParam(required = false) tag: String? = null,
        @RequestParam(required = false) operatorStatus: String? = null,
        @RequestParam(required = false) emailDomain: String? = null
    ): List<RegionCount> {
        return requirePersonQuery().aggregateRegionsPersons(level, tag, operatorStatus, emailDomain)
    }

    @PostMapping("/tags/add")
    fun addTag(@RequestBody request: ExpertTagMutationRequest, servletRequest: HttpServletRequest): TagMutationResult {
        requireFullExpert(servletRequest, request.orcidId, request.level)
        require(request.orcidId.isNotBlank()) { "orcidId is required" }
        require(request.tag.isNotBlank()) { "tag is required" }
        val profile = expertSearchService.findByOrcidId(request.orcidId, request.level)
            ?: return TagMutationResult(success = false, message = "Expert not found: ${request.orcidId}")
        val docId = profile.esDocId ?: request.orcidId
        val ok = expertIndexWriterService.addTag(docId, request.tag.trim(), request.level)
        return TagMutationResult(
            success = ok,
            message = if (ok) null else "Failed to add tag"
        )
    }

    @PostMapping("/tags/remove")
    fun removeTag(@RequestBody request: ExpertTagMutationRequest, servletRequest: HttpServletRequest): TagMutationResult {
        requireFullExpert(servletRequest, request.orcidId, request.level)
        require(request.orcidId.isNotBlank()) { "orcidId is required" }
        require(request.tag.isNotBlank()) { "tag is required" }
        val profile = expertSearchService.findByOrcidId(request.orcidId, request.level)
            ?: return TagMutationResult(success = false, message = "Expert not found: ${request.orcidId}")
        val docId = profile.esDocId ?: request.orcidId
        val ok = expertIndexWriterService.removeTag(docId, request.tag.trim(), request.level)
        return TagMutationResult(
            success = ok,
            message = if (ok) null else "Failed to remove tag"
        )
    }

    @GetMapping("/tags/aggregation")
    fun aggregateTags(
        @RequestParam(defaultValue = "CANDIDATE") level: ExpertIndexLevel,
        @RequestParam(required = false) operatorStatus: String? = null,
        @RequestParam(required = false) emailDomain: String? = null,
        @RequestParam(required = false) region: String? = null
    ): List<TagCount> {
        return requirePersonQuery().aggregateTagsPersons(level, operatorStatus, emailDomain, region)
    }

    /**
     * 06（I-2/I-3）：只读人物详情。原 docId 输入直接定位到人物并标出原邮箱；无关系时按独立
     * 档案返回。GET 不登记、不修复、不创建联系人；缺失的 docId 返回 404。
     */
    @GetMapping("/person")
    fun getPerson(
        @RequestParam docId: String,
        @RequestParam(defaultValue = "CANDIDATE") level: ExpertIndexLevel
    ): DiscoveryPersonDetail {
        require(docId.isNotBlank()) { "docId is required" }
        return requirePersonQuery().personDetail(docId, level)
            ?: throw org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.NOT_FOUND,
                "Person not found for docId: $docId"
            )
    }

    @GetMapping("/template-variables")
    fun getTemplateVariables(
        @RequestParam orcidId: String,
        @RequestParam(defaultValue = "CANDIDATE") level: ExpertIndexLevel,
        @RequestParam(required = false) accountCode: String?
    ): List<TemplateVariableItem> {
        require(orcidId.isNotBlank()) { "orcidId is required" }
        val expert = expertSearchService.findByOrcidId(orcidId, level)
            ?: throw org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.NOT_FOUND,
                "Expert not found: $orcidId"
            )
        return introductionMailComposer.buildTemplateVariables(expert, accountCode)
    }

    @GetMapping("/profile")
    fun getExpertProfile(
        @RequestParam orcidId: String,
        @RequestParam(defaultValue = "CANDIDATE") level: ExpertIndexLevel,
        servletRequest: HttpServletRequest
    ): ExpertProfileTagsResponse {
        requireFullExpert(servletRequest, orcidId, level)
        require(orcidId.isNotBlank()) { "orcidId is required" }
        val profile = expertSearchService.findByOrcidId(orcidId, level)
        return ExpertProfileTagsResponse(
            orcidId = orcidId,
            found = profile != null,
            tags = profile?.tags.orEmpty()
        )
    }

    // 06：人物口径查询服务仅在注入缺失（既有直接构造测试）时为 null；生产必非空。
    private fun requirePersonQuery(): DiscoveryPersonQueryService =
        requireNotNull(personQueryService) { "DiscoveryPersonQueryService 未注入" }
    private fun requireFullExpert(request: HttpServletRequest, expertId: String, level: ExpertIndexLevel) {
        val username = request.getSession(false)?.getAttribute(AuthSessionKeys.USERNAME) as? String
        if (!MailReadOnlyPolicy.isReader(username)) return
        val key = ExpertIdNormalizer.normalize(expertId)
        val identities = jdbc.queryForList(
            """SELECT c.orcid_id FROM expert_contact c
               JOIN expert_mail_read_access a ON a.expert_contact_id = c.id
               WHERE a.username = :username AND a.access_level = 'FULL' AND c.current_index_level = :level
                 AND UPPER(TRIM(c.orcid_id)) = UPPER(:key)""",
            mapOf("username" to username, "level" to level.name, "key" to key), String::class.java
        )
        if (key.isEmpty() || identities.none { ExpertIdNormalizer.normalize(it) == key }) {
            throw MailReadAccessDeniedException("MAIL_WRITE_FORBIDDEN", "无权操作该专家的资料或标签")
        }
    }
}

data class ExpertListResponse(
    val experts: List<ExpertIndexResponse>,
    val totalHits: Long,
    val materialCoverage: Map<Long, Set<String>> = emptyMap()
)

data class ReindexResult(
    val total: Int,
    val success: Int,
    val failure: Int
)

data class BackfillResult(
    val total: Int,
    val success: Int,
    val failure: Int,
    val skipped: Int
)

data class ExpertTagMutationRequest(
    val orcidId: String,
    val tag: String,
    val level: ExpertIndexLevel = ExpertIndexLevel.CANDIDATE
)

data class TagMutationResult(
    val success: Boolean,
    val message: String? = null
)

data class ExpertProfileTagsResponse(
    val orcidId: String,
    val found: Boolean,
    val tags: List<String> = emptyList()
)

data class ExpertIndexResponse(
    val indexLevel: String,
    val indexLevelName: String,
    val orcidId: String,
    val email: String?,
    val displayName: String,
    val country: String?,
    val keyword: String?,
    val employment: String?,
    val age: Int?,
    val degree: String?,
    val nationality: String?,
    val operatorStatus: String?,
    val contactId: Long?,
    val contactStatus: String?,
    // A13：该人物成员数（discovered 行 = 该人全部命中邮箱成员数；非 discovered 行 = 1）。
    val memberCount: Int = 1,
    val needsManualAttention: Boolean = false,
    val autoReplyEnabled: Boolean = true,
    val boundSenderAccountCode: String? = null,
    val senderAccountChanged: Boolean = false,
    val tags: List<String> = emptyList(),
    val updatedAt: String? = null,
    val hIndex: Int? = null,
    val citationCount: Int? = null,
    val lastPublicationYear: Int? = null,
    val researchFields: String? = null,
    val disciplineCategory: String? = null,
    val institution: String? = null,
    val worksCount: Int? = null,
    val enrichedAt: String? = null,
    val expertType: String? = null,
    val expertProductionScore: Int? = null,
    val expertResearchScore: Int? = null,
    val boundRoleCode: String? = null,
    val boundRoleName: String? = null
) {
    companion object {
        fun from(
            expert: ExpertProfile,
            level: ExpertIndexLevel,
            contactId: Long?,
            contactStatus: String?,
            needsManualAttention: Boolean = false,
            autoReplyEnabled: Boolean = true,
            boundSenderAccountCode: String? = null,
            senderAccountChanged: Boolean = false,
            operatorStatus: String? = null,
            memberCount: Int = 1,
            boundRoleCode: String? = null,
            boundRoleName: String? = null
        ): ExpertIndexResponse =
            ExpertIndexResponse(
                indexLevel = level.name,
                indexLevelName = when (level) {
                    ExpertIndexLevel.RAW -> "原始"
                    ExpertIndexLevel.CANDIDATE -> "筛选"
                    ExpertIndexLevel.APPLICATION -> "有效"
                },
                orcidId = expert.orcidId,
                email = expert.email,
                displayName = expert.displayName,
                country = expert.country,
                keyword = expert.keyword,
                employment = expert.employment,
                age = expert.age,
                degree = expert.degree,
                nationality = expert.nationality,
                operatorStatus = operatorStatus ?: expert.operatorStatus ?: "NOT_CONTACTED",
                contactId = contactId,
                contactStatus = contactStatus,
                memberCount = memberCount,
                needsManualAttention = needsManualAttention,
                autoReplyEnabled = autoReplyEnabled,
                boundSenderAccountCode = boundSenderAccountCode,
                senderAccountChanged = senderAccountChanged,
                tags = expert.tags.orEmpty(),
                updatedAt = expert.updatedAt,
                hIndex = expert.hIndex,
                citationCount = expert.citationCount,
                lastPublicationYear = expert.lastPublicationYear,
                researchFields = expert.researchFields,
                disciplineCategory = expert.disciplineCategory,
                institution = expert.institution,
                worksCount = expert.worksCount,
                enrichedAt = expert.enrichedAt,
                expertType = expert.expertClassification?.type?.name,
                expertProductionScore = expert.expertClassification?.productionScore,
                expertResearchScore = expert.expertClassification?.researchScore,
                boundRoleCode = boundRoleCode,
                boundRoleName = boundRoleName
            )
    }
}
