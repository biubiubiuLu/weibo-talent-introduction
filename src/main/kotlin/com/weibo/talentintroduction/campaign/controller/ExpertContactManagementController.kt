package com.weibo.talentintroduction.campaign.controller

import com.weibo.talentintroduction.campaign.domain.ExpertContact
import com.weibo.talentintroduction.campaign.domain.ExpertContactStatusHistory
import com.weibo.talentintroduction.campaign.domain.MeetingSchedule
import com.weibo.talentintroduction.campaign.service.ExpertContactDetail
import com.weibo.talentintroduction.campaign.service.ExpertContactManagementService
import com.weibo.talentintroduction.campaign.service.ExpertIndexLevelOperationService
import com.weibo.talentintroduction.campaign.service.ExpertOperatorStatusService
import com.weibo.talentintroduction.campaign.service.ManualHandoffAssignCommand
import com.weibo.talentintroduction.campaign.service.ManualHandoffCompleteCommand
import com.weibo.talentintroduction.campaign.service.ManualHandoffCreateCommand
import com.weibo.talentintroduction.campaign.service.MeetingScheduleService
import com.weibo.talentintroduction.campaign.service.CreateMeetingCommand
import com.weibo.talentintroduction.campaign.service.UpdateMeetingCommand
import com.weibo.talentintroduction.campaign.service.ConfirmMeetingCommand
import com.weibo.talentintroduction.campaign.service.ExpertMaterialItem
import com.weibo.talentintroduction.campaign.service.ExpertMaterialRequestItem
import com.weibo.talentintroduction.campaign.service.ExpertMaterialService
import com.weibo.talentintroduction.document.domain.ExpertDocument
import com.weibo.talentintroduction.handoff.domain.ManualHandoff
import com.weibo.talentintroduction.mail.domain.MailAttachment
import com.weibo.talentintroduction.mail.domain.MailRecord
import com.weibo.talentintroduction.mail.service.ManualExpertMailService
import com.weibo.talentintroduction.mail.service.ManualMailOption
import com.weibo.talentintroduction.mail.service.ManualMailSendCommand
import com.weibo.talentintroduction.mail.service.ManualMailSendResult
import com.weibo.talentintroduction.mail.service.BatchMailSendResult
import com.weibo.talentintroduction.mail.service.MigrateCommand
import com.weibo.talentintroduction.mail.service.MigrateResult
import com.weibo.talentintroduction.mail.service.RebindCommand
import com.weibo.talentintroduction.mail.service.SenderAccountBindingService
import com.weibo.talentintroduction.campaign.service.AutoReplySummary
import com.weibo.talentintroduction.campaign.service.BulkAutoReplyResult
import com.weibo.talentintroduction.discovery.service.DiscoveryPersonQueryService
import com.weibo.talentintroduction.expert.domain.BoundRoleFilter
import com.weibo.talentintroduction.expert.service.ExpertIdNormalizer
import com.weibo.talentintroduction.expert.service.ExpertRoleBindingService
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.LocalDateTime

@RestController
@RequestMapping("/api/expert-contacts")
class ExpertContactManagementController(
    private val service: ExpertContactManagementService,
    private val manualExpertMailService: ManualExpertMailService,
    private val meetingScheduleService: MeetingScheduleService,
    private val expertOperatorStatusService: ExpertOperatorStatusService,
    private val expertIndexLevelOperationService: ExpertIndexLevelOperationService,
    private val senderAccountBindingService: SenderAccountBindingService,
    private val expertMaterialService: ExpertMaterialService,
    // 06：人物聚合分支的只读关系解析服务；默认 null 保持既有直接构造测试不变，分支内 requireNotNull 兜底。
    private val personQueryService: DiscoveryPersonQueryService? = null,
    private val expertRoleBindingService: ExpertRoleBindingService? = null,
    private val coverageService: com.weibo.talentintroduction.campaign.service.MaterialCoverageService? = null
) {
    @GetMapping
    fun listContacts(
        @RequestParam(required = false) campaignId: Long?,
        @RequestParam(required = false) status: String?,
        @RequestParam(required = false) operatorStatus: String?,
        @RequestParam(required = false) needsAttention: Boolean?,
        @RequestParam(required = false) replyMode: String?,
        @RequestParam(required = false) followUpMarked: Boolean?,
        // 06：可选人物聚合分支；默认 false 保持旧客户端契约逐字不变。
        @RequestParam(required = false, defaultValue = "false") groupDiscoveredPersons: Boolean = false,
        // 仅在 groupDiscoveredPersons=true 时于成员级生效的邮箱域名条件（旧分支不读该参数）。
        @RequestParam(required = false) emailDomain: String? = null,
        @RequestParam(required = false) boundRole: String? = null,
        @RequestParam(required = false) materialFilter: String? = null
    ): ExpertContactListResponse {
        val normalizedReplyMode = replyMode?.takeIf { it == "AUTO" || it == "MANUAL" }
        val coverage = materialFilter?.let { requireNotNull(coverageService).read(it) }
        val rawContacts = service.listContacts(
            campaignId, status, operatorStatus, needsAttention, normalizedReplyMode, followUpMarked
        ).filter { coverage?.accepts(it.id) != false }
        val roleFilter = ExpertRoleBindingService.parseFilter(boundRole)
        val allRoleMap = expertRoleBindingService
            ?.findByExpertKeys(rawContacts.map { it.orcidId })
            .orEmpty()
        val contacts = when (roleFilter) {
            BoundRoleFilter.All -> rawContacts
            BoundRoleFilter.Unassigned -> rawContacts.filter {
                allRoleMap[ExpertIdNormalizer.normalize(it.orcidId)] == null
            }
            is BoundRoleFilter.Role -> rawContacts.filter {
                allRoleMap[ExpertIdNormalizer.normalize(it.orcidId)]?.roleCode == roleFilter.roleCode
            }
        }
        if (!groupDiscoveredPersons) {
            return ExpertContactListResponse(
                contacts = contacts.map { c ->
                    val binding = allRoleMap[ExpertIdNormalizer.normalize(c.orcidId)]
                    c.toResponse(boundRoleCode = binding?.roleCode, boundRoleName = binding?.roleDisplayName)
                },
                totalCount = contacts.size.toLong(),
                materialCoverage = coverage?.page(contacts.mapNotNull { it.id }).orEmpty()
            )
        }

        // I-1/I-3：成员级完成既有状态/域名条件后按人物聚合。域名条件在此处以成员 expertEmail 判定，
        // 故非代表邮箱也能命中；聚合只读关系，不登记、不创建联系人。
        val domain = emailDomain?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val members = if (domain == null) {
            contacts
        } else {
            contacts.filter { it.expertEmail.substringAfter('@', "").lowercase() == domain }
        }
        // R-11：只有当前核验通过的关系才并入人物聚合。普通/核验失败的联系人保持 **原 contactId 单位**，
        // 绝不按 orcidId 合并两个不同 contactId 的联系人；分组顺序沿用原列表顺序（不再按 key 重排）。
        val relations = requirePersonQuery().resolveVerifiedPersonRelations(members.map { it.orcidId }.distinct())
        val grouped = members
            .groupBy { contact ->
                val personId = relations[contact.orcidId]?.personId
                if (personId != null) "person:$personId" else "contact:${contact.id ?: contact.orcidId}"
            }
            .map { (personKey, group) ->
                val representative = group.maxByOrNull { it.updatedAt ?: LocalDateTime.MIN } ?: group.first()
                GroupedContactPerson(
                    personId = relations[representative.orcidId]?.personId,
                    personKey = personKey,
                    representativeContactId = representative.id,
                    contactIds = group.mapNotNull { it.id },
                    memberCount = group.size,
                    needsReview = group.any { relations[it.orcidId]?.needsReview == true }
                )
            }
        return ExpertContactListResponse(
            contacts = members.map { c ->
                val binding = allRoleMap[ExpertIdNormalizer.normalize(c.orcidId)]
                c.toResponse(boundRoleCode = binding?.roleCode, boundRoleName = binding?.roleDisplayName)
            },
            totalCount = grouped.size.toLong(),
            groupDiscoveredPersons = true,
            groupedPersons = grouped,
            materialCoverage = coverage?.page(members.mapNotNull { it.id }).orEmpty()
        )
    }

    private fun requirePersonQuery(): DiscoveryPersonQueryService =
        requireNotNull(personQueryService) { "DiscoveryPersonQueryService 未注入" }

    @GetMapping("/{contactId}")
    fun getContactDetail(@PathVariable contactId: Long): ExpertContactDetailResponse =
        service.getContactDetail(contactId).toResponse()

    @PostMapping("/{contactId}/manual-handoff")
    fun createManualHandoff(
        @PathVariable contactId: Long,
        @RequestBody request: ManualHandoffCreateRequest
    ): ManualHandoffResponse =
        service.createManualHandoff(contactId, request.toCommand()).toResponse()

    @PostMapping("/{contactId}/manual-handoff/assign")
    fun assignManualHandoff(
        @PathVariable contactId: Long,
        @RequestBody request: ManualHandoffAssignRequest
    ): ManualHandoffResponse =
        service.assignHandoff(contactId, request.toCommand()).toResponse()

    @PostMapping("/{contactId}/manual-handoff/complete")
    fun completeManualHandoff(
        @PathVariable contactId: Long,
        @RequestBody request: ManualHandoffCompleteRequest
    ): ManualHandoffResponse =
        service.completeHandoff(contactId, request.toCommand()).toResponse()

    @PostMapping("/{contactId}/pause-auto-reply")
    fun pauseAutoReply(@PathVariable contactId: Long): ExpertContactResponse =
        service.pauseAutoReply(contactId).toResponse()

    @PostMapping("/{contactId}/resume-auto-reply")
    fun resumeAutoReply(@PathVariable contactId: Long): ExpertContactResponse =
        service.resumeAutoReply(contactId).toResponse()

    @PostMapping("/{contactId}/mark-follow-up")
    fun markFollowUp(@PathVariable contactId: Long): ExpertContactResponse =
        service.markFollowUp(contactId).toResponse()

    @DeleteMapping("/{contactId}/mark-follow-up")
    fun unmarkFollowUp(@PathVariable contactId: Long): ExpertContactResponse =
        service.unmarkFollowUp(contactId).toResponse()

    @GetMapping("/auto-reply/summary")
    fun getAutoReplySummary(): AutoReplySummary =
        service.getAutoReplySummary()

    @PostMapping("/auto-reply/bulk")
    fun bulkUpdateAutoReply(
        @RequestBody request: BulkAutoReplyRequest
    ): BulkAutoReplyResult {
        val operatorName = request.operatorName?.trim()
        require(!operatorName.isNullOrBlank()) { "operatorName is required" }
        return service.bulkUpdateAutoReply(request.enabled, operatorName)
    }

    @PostMapping("/{contactId}/promote-to-application")
    fun promoteToApplication(@PathVariable contactId: Long): ExpertContactResponse =
        expertIndexLevelOperationService.changeLevel(contactId, "APPLICATION", null, null).toResponse()

    @PostMapping("/{contactId}/promote-to-candidate")
    fun promoteToCandidate(@PathVariable contactId: Long): ExpertContactResponse =
        expertIndexLevelOperationService.changeLevel(contactId, "CANDIDATE", null, null).toResponse()

    @PostMapping("/{contactId}/demote-to-raw")
    fun demoteToRaw(@PathVariable contactId: Long): ExpertContactResponse =
        expertIndexLevelOperationService.changeLevel(contactId, "RAW", null, null).toResponse()

    @PostMapping("/{contactId}/switch-to-manual")
    fun switchToManual(
        @PathVariable contactId: Long,
        @RequestBody request: SwitchToManualRequest
    ): ExpertContactResponse =
        service.switchToManual(contactId, request.reason, request.note, request.operatorName).toResponse()

    @PostMapping("/{contactId}/switch-to-auto")
    fun switchToAuto(
        @PathVariable contactId: Long,
        @RequestBody request: SwitchToAutoRequest
    ): ExpertContactResponse =
        service.switchToAuto(contactId, request.note, request.operatorName).toResponse()

    @PostMapping("/{contactId}/operator-status")
    fun changeOperatorStatus(
        @PathVariable contactId: Long,
        @RequestBody request: ChangeOperatorStatusRequest
    ): ExpertContactResponse =
        expertOperatorStatusService.changeStatus(
            contactId, request.operatorStatus, request.operatorName, request.note
        ).toResponse()

    @PostMapping("/{contactId}/index-level")
    fun changeIndexLevel(
        @PathVariable contactId: Long,
        @RequestBody request: ChangeIndexLevelRequest
    ): ExpertContactResponse =
        expertIndexLevelOperationService.changeLevel(
            contactId, request.targetLevel, request.operatorName, request.note
        ).toResponse()

    @PostMapping("/{contactId}/sender-account")
    fun rebindSenderAccount(
        @PathVariable contactId: Long,
        @RequestBody request: RebindSenderAccountRequest
    ): ExpertContactResponse =
        senderAccountBindingService.rebind(contactId, request.toCommand()).toResponse()

    @PostMapping("/{contactId}/sender-account/clear-change-mark")
    fun clearSenderChangeMark(
        @PathVariable contactId: Long,
        @RequestBody request: ClearSenderChangeMarkRequest
    ): ExpertContactResponse =
        senderAccountBindingService
            .clearChangeMark(contactId, request.operatorName, request.note)
            .toResponse()

    @GetMapping("/mail-send-options")
    fun listMailSendOptions(): List<ManualMailOption> =
        manualExpertMailService.listSendOptions()

    @PostMapping("/{contactId}/manual-mail")
    fun sendManualMail(
        @PathVariable contactId: Long,
        @RequestBody request: ManualMailSendRequest
    ): ManualMailSendResult =
        manualExpertMailService.sendManualMail(contactId, request.toCommand())

    @PostMapping("/batch-mail")
    fun sendBatchMail(@RequestBody request: BatchMailSendRequest): BatchMailSendResult =
        manualExpertMailService.sendBatchMail(request.contactIds, request.toCommand())

    @PostMapping("/sender-account/migrate")
    fun migrateSenderAccount(@RequestBody request: MigrateSenderAccountRequest): MigrateResult =
        senderAccountBindingService.migrateAccount(request.toCommand())

    @PostMapping("/{contactId}/meeting-schedules")
    fun createMeetingSchedule(
        @PathVariable contactId: Long,
        @RequestBody request: CreateMeetingScheduleRequest
    ): MeetingScheduleResponse =
        meetingScheduleService.createManual(contactId, request.toCommand()).toResponse()

    @PutMapping("/{contactId}/meeting-schedules/{scheduleId}")
    fun updateMeetingSchedule(
        @PathVariable contactId: Long,
        @PathVariable scheduleId: Long,
        @RequestBody request: UpdateMeetingScheduleRequest
    ): MeetingScheduleResponse =
        meetingScheduleService.updateSchedule(contactId, scheduleId, request.toCommand()).toResponse()

    @PostMapping("/{contactId}/meeting-schedules/{scheduleId}/confirm-and-email")
    fun confirmMeetingAndEmail(
        @PathVariable contactId: Long,
        @PathVariable scheduleId: Long,
        @RequestBody request: ConfirmMeetingRequest
    ): MeetingScheduleResponse =
        meetingScheduleService.confirmMeetingAndEmail(contactId, scheduleId, request.toCommand()).toResponse()

    @PostMapping("/{contactId}/meeting-schedules/{scheduleId}/complete")
    fun completeMeeting(
        @PathVariable contactId: Long,
        @PathVariable scheduleId: Long
    ): MeetingScheduleResponse =
        meetingScheduleService.completeMeeting(contactId, scheduleId).toResponse()

    @PostMapping("/{contactId}/meeting-schedules/{scheduleId}/cancel")
    fun cancelMeeting(
        @PathVariable contactId: Long,
        @PathVariable scheduleId: Long
    ): MeetingScheduleResponse =
        meetingScheduleService.cancelMeeting(contactId, scheduleId).toResponse()

    // A1: GET /{contactId}/materials 旧 feed 映射退役（与 06 ExpertMaterialController 同路径歧义，启动即 Ambiguous mapping）；方法体保留以兼容未授权 campaign 单元测试直接调用，不参与路由
    fun listMaterials(@PathVariable contactId: Long): List<ExpertMaterialItem> =
        expertMaterialService.listMaterials(contactId)

    @PutMapping("/{contactId}/materials/{materialCode}")
    fun updateMaterialStatus(
        @PathVariable contactId: Long,
        @PathVariable materialCode: String,
        @RequestBody request: UpdateExpertMaterialStatusRequest
    ): List<ExpertMaterialItem> =
        expertMaterialService.updateStatus(contactId, materialCode, request.status)

    // 02 (I-4): 材料索取固定 5 项独立路由，与 06 占用的 GET /materials（上传文件分页）路径分离。
    @GetMapping("/{contactId}/material-coverage")
    fun materialCoverage(@PathVariable contactId: Long): Set<String> {
        expertMaterialService.listMaterialRequests(contactId)
        return requireNotNull(coverageService).read("ALL", contactId).entries[contactId].orEmpty()
    }

    @GetMapping("/{contactId}/material-requests")
    fun listMaterialRequests(@PathVariable contactId: Long): List<ExpertMaterialRequestItem> =
        expertMaterialService.listMaterialRequests(contactId)

    @PutMapping("/{contactId}/material-requests/{code}")
    fun updateMaterialRequestStatus(
        @PathVariable contactId: Long,
        @PathVariable code: String,
        @RequestBody request: UpdateExpertMaterialStatusRequest
    ): List<ExpertMaterialRequestItem> =
        expertMaterialService.updateMaterialRequestStatus(contactId, code, request.status)
}

data class ManualHandoffCreateRequest(
    val reason: String,
    val assignedTo: String?,
    val note: String?
) {
    fun toCommand(): ManualHandoffCreateCommand =
        ManualHandoffCreateCommand(reason = reason, assignedTo = assignedTo, note = note)
}

data class ManualHandoffAssignRequest(
    val assignedTo: String,
    val note: String?
) {
    fun toCommand(): ManualHandoffAssignCommand =
        ManualHandoffAssignCommand(assignedTo = assignedTo, note = note)
}

data class ManualHandoffCompleteRequest(
    val nextStatus: String?,
    val note: String?,
    val resumeAutoReply: Boolean? = null
) {
    fun toCommand(): ManualHandoffCompleteCommand =
        ManualHandoffCompleteCommand(nextStatus = nextStatus, note = note, resumeAutoReply = resumeAutoReply)
}

data class SwitchToManualRequest(
    val reason: String?,
    val note: String?,
    val operatorName: String? = null
)

data class SwitchToAutoRequest(
    val note: String?,
    val operatorName: String? = null
)

data class ChangeOperatorStatusRequest(
    val operatorStatus: String,
    val operatorName: String? = null,
    val note: String? = null
)

data class ChangeIndexLevelRequest(
    val targetLevel: String,
    val operatorName: String? = null,
    val note: String? = null
)

data class RebindSenderAccountRequest(
    val senderAccountCode: String,
    val operatorName: String? = null,
    val note: String? = null
) { fun toCommand() = RebindCommand(senderAccountCode, operatorName, note) }

data class ClearSenderChangeMarkRequest(
    val operatorName: String? = null,
    val note: String? = null
)

data class MigrateSenderAccountRequest(
    val fromAccountCode: String,
    val toAccountCode: String,
    val operatorName: String? = null,
    val reason: String? = null
) { fun toCommand() = MigrateCommand(fromAccountCode, toAccountCode, operatorName, reason) }

data class ManualMailSendRequest(
    val optionType: String,
    val optionValue: String,
    val senderAccountCode: String?,
    val sourceInboundId: Long? = null,
    val allowSuppressed: Boolean = false
) {
    fun toCommand(): ManualMailSendCommand =
        ManualMailSendCommand(
            optionType = optionType,
            optionValue = optionValue,
            senderAccountCode = senderAccountCode,
            sourceInboundId = sourceInboundId,
            allowSuppressed = allowSuppressed
        )
}

data class BatchMailSendRequest(
    val contactIds: List<Long>,
    val optionType: String,
    val optionValue: String,
    val senderAccountCode: String? = null
) {
    fun toCommand(): ManualMailSendCommand =
        ManualMailSendCommand(
            optionType = optionType,
            optionValue = optionValue,
            senderAccountCode = senderAccountCode,
            sourceInboundId = null
        )
}

data class ExpertContactDetailResponse(
    val contact: ExpertContactResponse,
    val mails: List<MailRecordResponse>,
    val attachments: List<MailAttachmentResponse>,
    val documents: List<ExpertDocumentResponse>,
    val latestHandoff: ManualHandoffResponse?,
    val statusHistory: List<ExpertContactStatusHistoryResponse>,
    val recommendedNextAction: String,
    val meetingSchedules: List<MeetingScheduleResponse>
)

data class CreateMeetingScheduleRequest(
    val expertAvailableText: String?,
    val expertTimezone: String?,
    val chinaTime: String?,
    val meetingTool: String?,
    val meetingLink: String?,
    val note: String?
) {
    fun toCommand(): CreateMeetingCommand =
        CreateMeetingCommand(
            expertAvailableText = expertAvailableText,
            expertTimezone = expertTimezone,
            chinaTime = chinaTime,
            meetingTool = meetingTool,
            meetingLink = meetingLink,
            note = note
        )
}

data class UpdateMeetingScheduleRequest(
    val expertAvailableText: String?,
    val expertTimezone: String?,
    val chinaTime: String?,
    val meetingTool: String?,
    val meetingLink: String?,
    val note: String?
) {
    fun toCommand(): UpdateMeetingCommand =
        UpdateMeetingCommand(
            expertAvailableText = expertAvailableText,
            expertTimezone = expertTimezone,
            chinaTime = chinaTime,
            meetingTool = meetingTool,
            meetingLink = meetingLink,
            note = note
        )
}

data class ConfirmMeetingRequest(
    val chinaTime: String,
    val meetingTool: String,
    val meetingLink: String,
    val note: String?
) {
    fun toCommand(): ConfirmMeetingCommand =
        ConfirmMeetingCommand(
            chinaTime = chinaTime,
            meetingTool = meetingTool,
            meetingLink = meetingLink,
            note = note
        )
}

data class MeetingScheduleResponse(
    val id: Long?,
    val expertContactId: Long,
    val sourceMailRecordId: Long?,
    val expertAvailableText: String?,
    val expertTimezone: String?,
    val chinaTime: String?,
    val meetingTool: String?,
    val meetingLink: String?,
    val meetingStatus: String,
    val note: String?,
    val createdAt: String?,
    val updatedAt: String?
)

data class ExpertContactListResponse(
    val contacts: List<ExpertContactResponse>,
    val totalCount: Long,
    // 06：默认 false 保持旧客户端契约；true 时 totalCount 为人数、groupedPersons 为分页/展示单元。
    val groupDiscoveredPersons: Boolean = false,
    val groupedPersons: List<GroupedContactPerson> = emptyList(),
    val materialCoverage: Map<Long, Set<String>> = emptyMap()
)

/**
 * 06（I-1）：按人物聚合后的联系人分组。
 *
 * R-11：[personId] 只在关系**当前核验通过**时非空；范围外或无有效关系的联系人保持原
 * `contactId` 单位（[personKey] = `contact:<contactId>`），两个同 orcidId 不同 contactId 的普通
 * 联系人绝不合并。已登记但核验失败的关系回退原单位并置 [needsReview]。
 */
data class GroupedContactPerson(
    val personId: String?,
    val personKey: String,
    val representativeContactId: Long?,
    val contactIds: List<Long>,
    val memberCount: Int,
    val needsReview: Boolean = false
)

data class ExpertContactResponse(
    val id: Long?,
    val campaignId: Long,
    val orcidId: String,
    val expertEmail: String,
    val expertName: String?,
    val currentStatus: String,
    val lastMailAt: String?,
    val lastReplyAt: String?,
    val manualHandoffRequired: Boolean,
    val closedReason: String?,
    val autoReplyEnabled: Boolean = true,
    val applicationIndexed: Boolean = false,
    val currentIndexLevel: String,
    val operatorStatus: String,
    val needsManualAttention: Boolean,
    val followUpMarked: Boolean = false,
    val followUpMarkedAt: String? = null,
    val latestManualReviewReasonType: String? = null,
    val updatedAt: String? = null,
    val boundSenderAccountCode: String? = null,
    val senderAccountChanged: Boolean = false,
    val boundRoleCode: String? = null,
    val boundRoleName: String? = null
)

data class MailRecordResponse(
    val id: Long?,
    val direction: String,
    val mailType: String,
    val messageId: String?,
    val inReplyTo: String?,
    val subject: String?,
    val body: String?,
    val cleanedBody: String?,
    val matchedQaRuleId: Long?,
    val sendStatus: String?,
    val receivedAt: String?,
    val sentAt: String?,
    val errorSummary: String? = null,
    val createdAt: String?
)

data class MailAttachmentResponse(
    val id: Long?,
    val mailRecordId: Long,
    val fileName: String,
    val contentType: String?,
    val fileSize: Long?,
    val storagePath: String?,
    val createdAt: String?
)

data class ExpertDocumentResponse(
    val id: Long?,
    val expertContactId: Long,
    val mailAttachmentId: Long,
    val documentType: String,
    val documentStatus: String,
    val reviewNote: String?,
    val createdAt: String?,
    val updatedAt: String?
)

data class ManualHandoffResponse(
    val id: Long?,
    val expertContactId: Long,
    val reason: String,
    val handoffStatus: String,
    val assignedTo: String?,
    val note: String?
)

data class ExpertContactStatusHistoryResponse(
    val id: Long?,
    val expertContactId: Long,
    val fromStatus: String?,
    val toStatus: String,
    val reason: String,
    val source: String,
    val createdAt: String?
)

private fun ExpertContactDetail.toResponse(): ExpertContactDetailResponse =
    ExpertContactDetailResponse(
        contact = contact.toResponse(latestManualReviewReasonType),
        mails = mails.map { it.toResponse() },
        attachments = attachments.map { it.toResponse() },
        documents = documents.map { it.toResponse() },
        latestHandoff = latestHandoff?.toResponse(),
        statusHistory = statusHistory.map { it.toResponse() },
        recommendedNextAction = recommendedNextAction,
        meetingSchedules = meetingSchedules.map { it.toResponse() }
    )

private fun MeetingSchedule.toResponse(): MeetingScheduleResponse =
    MeetingScheduleResponse(
        id = id,
        expertContactId = expertContactId,
        sourceMailRecordId = sourceMailRecordId,
        expertAvailableText = expertAvailableText,
        expertTimezone = expertTimezone,
        chinaTime = chinaTime,
        meetingTool = meetingTool,
        meetingLink = meetingLink,
        meetingStatus = meetingStatus,
        note = note,
        createdAt = createdAt?.toString(),
        updatedAt = updatedAt?.toString()
    )

private fun ExpertContact.toResponse(
    latestManualReviewReasonType: String? = null,
    boundRoleCode: String? = null,
    boundRoleName: String? = null
): ExpertContactResponse =
    ExpertContactResponse(
        id = id,
        campaignId = campaignId,
        orcidId = orcidId,
        expertEmail = expertEmail,
        expertName = expertName,
        currentStatus = currentStatus,
        lastMailAt = lastMailAt?.toString(),
        lastReplyAt = lastReplyAt?.toString(),
        manualHandoffRequired = manualHandoffRequired,
        closedReason = closedReason,
        autoReplyEnabled = autoReplyEnabled,
        applicationIndexed = applicationIndexed,
        currentIndexLevel = currentIndexLevel,
        operatorStatus = operatorStatus,
        needsManualAttention = needsManualAttention,
        followUpMarked = followUpMarked,
        followUpMarkedAt = followUpMarkedAt?.toString(),
        latestManualReviewReasonType = latestManualReviewReasonType,
        updatedAt = updatedAt?.toString(),
        boundSenderAccountCode = boundSenderAccountCode,
        senderAccountChanged = senderAccountChanged,
        boundRoleCode = boundRoleCode,
        boundRoleName = boundRoleName
    )

private fun MailRecord.toResponse(): MailRecordResponse =
    MailRecordResponse(
        id = id,
        direction = direction,
        mailType = mailType,
        messageId = messageId,
        inReplyTo = inReplyTo,
        subject = subject,
        body = body,
        cleanedBody = cleanedBody,
        matchedQaRuleId = matchedQaRuleId,
        sendStatus = sendStatus,
        receivedAt = receivedAt?.toString(),
        sentAt = sentAt?.toString(),
        errorSummary = sanitizeErrorSummary(errorSummary),
        createdAt = createdAt?.toString()
    )

private fun sanitizeErrorSummary(summary: String?): String? {
    if (summary == null) return null
    val truncated = if (summary.length > 200) summary.take(200) + "..." else summary
    return truncated
        .replace(Regex("(?i)password=[^&\\s,;]+"), "password=******")
        .replace(Regex("(?i)api-key=[^&\\s,;]+"), "api-key=******")
        .replace(Regex("[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}"), "[EMAIL]")
}

private fun MailAttachment.toResponse(): MailAttachmentResponse =
    MailAttachmentResponse(
        id = id,
        mailRecordId = requireNotNull(mailRecordId) { "Matched mail attachment must have mail_record_id" },
        fileName = fileName,
        contentType = contentType,
        fileSize = fileSize,
        storagePath = storagePath,
        createdAt = createdAt?.toString()
    )

private fun ExpertDocument.toResponse(): ExpertDocumentResponse =
    ExpertDocumentResponse(
        id = id,
        expertContactId = expertContactId,
        mailAttachmentId = mailAttachmentId,
        documentType = documentType,
        documentStatus = documentStatus,
        reviewNote = reviewNote,
        createdAt = createdAt?.toString(),
        updatedAt = updatedAt?.toString()
    )

private fun ManualHandoff.toResponse(): ManualHandoffResponse =
    ManualHandoffResponse(
        id = id,
        expertContactId = expertContactId,
        reason = reason,
        handoffStatus = handoffStatus,
        assignedTo = assignedTo,
        note = note
    )

private fun ExpertContactStatusHistory.toResponse(): ExpertContactStatusHistoryResponse =
    ExpertContactStatusHistoryResponse(
        id = id,
        expertContactId = expertContactId,
        fromStatus = fromStatus,
        toStatus = toStatus,
        reason = reason,
        source = source,
        createdAt = createdAt?.toString()
    )

data class BulkAutoReplyRequest(
    val enabled: Boolean,
    val operatorName: String? = null
)

data class UpdateExpertMaterialStatusRequest(
    val status: String
)
