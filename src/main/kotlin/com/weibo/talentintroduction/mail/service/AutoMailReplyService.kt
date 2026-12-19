package com.weibo.talentintroduction.mail.service

import com.weibo.talentintroduction.campaign.domain.ExpertContact
import com.weibo.talentintroduction.campaign.domain.OperatorStatus
import com.weibo.talentintroduction.campaign.repository.ExpertContactRepository
import com.weibo.talentintroduction.campaign.service.ConversationStateService
import com.weibo.talentintroduction.campaign.service.ExpertEmailAliasService
import com.weibo.talentintroduction.campaign.service.ExpertOperatorStatusService
import com.weibo.talentintroduction.common.domain.ConversationStatus
import com.weibo.talentintroduction.document.service.ExpertMaterialEligibility
import com.weibo.talentintroduction.handoff.domain.ManualHandoff
import com.weibo.talentintroduction.handoff.repository.ManualHandoffRepository
import com.weibo.talentintroduction.mail.domain.InboundMailProcessing
import com.weibo.talentintroduction.mail.domain.InboundIntent
import com.weibo.talentintroduction.mail.domain.AutoReplyConfidenceLog
import com.weibo.talentintroduction.mail.domain.MailRecord
import com.weibo.talentintroduction.mail.domain.MailAttachmentTransfer
import com.weibo.talentintroduction.mail.domain.MailRecordQaRule
import com.weibo.talentintroduction.mail.domain.MailSenderAccount
import com.weibo.talentintroduction.mail.domain.TriggeredBy
import com.weibo.talentintroduction.mail.repository.InboundIntentRepository
import com.weibo.talentintroduction.mail.repository.InboundMailProcessingRepository
import com.weibo.talentintroduction.mail.repository.AutoReplyConfidenceLogRepository
import com.weibo.talentintroduction.mail.repository.MailRecordQaRuleRepository
import com.weibo.talentintroduction.mail.repository.MailRecordRepository
import com.weibo.talentintroduction.campaign.service.MeetingScheduleService
import com.weibo.talentintroduction.expert.service.ExpertIndexWriterService
import com.weibo.talentintroduction.template.service.MailComposeTemplateService
import com.weibo.talentintroduction.campaign.service.ExpertContactArchiveGuard
import org.slf4j.LoggerFactory
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.time.LocalDateTime

@Service
class AutoMailReplyService(
    private val mailSenderAccountService: MailSenderAccountService,
    private val mailReceiveService: MailReceiveService,
    private val mailDeliveryService: MailDeliveryService,
    private val expertContactRepository: ExpertContactRepository,
    private val mailRecordRepository: MailRecordRepository,
    private val mailRecordQaRuleRepository: MailRecordQaRuleRepository,
    private val inboundMailProcessingRepository: InboundMailProcessingRepository,
    private val inboundIntentRepository: InboundIntentRepository,
    private val manualHandoffRepository: ManualHandoffRepository,
    private val mailAttachmentService: MailAttachmentService,
    private val mailBodyCleaner: MailBodyCleaner,
    private val inboundIntentClassifier: InboundIntentClassifier,
    private val mailComposeTemplateService: MailComposeTemplateService,
    private val groundedAutoReplyDecisionService: GroundedAutoReplyDecisionService,
    private val conversationStateService: ConversationStateService,
    private val meetingScheduleService: MeetingScheduleService,
    private val expertEmailAliasService: ExpertEmailAliasService,
    private val expertIndexWriterService: ExpertIndexWriterService,
    private val automaticApplicationPromotionService: AutomaticApplicationPromotionService,
    private val expertOperatorStatusService: ExpertOperatorStatusService,
    private val bounceDetector: BounceDetector,
    private val bounceCollectionService: BounceCollectionService,
    private val bounceRateMonitorService: BounceRateMonitorService,
    private val emailSuppressionService: EmailSuppressionService,
    private val selfCheckProbeDetector: SelfCheckProbeDetector,
    private val dmarcReportDetector: DmarcReportDetector,
    private val dmarcReportIngestService: DmarcReportIngestService,
    private val mailContentService: MailContentService,
    private val mailInboxCursorService: MailInboxCursorService,
    private val autoReplySettingService: AutoReplySettingService,
    private val inboundMailTagService: InboundMailTagService,
    private val mailVariableService: MailVariableService,
    private val autoReplyConfidenceLogRepository: AutoReplyConfidenceLogRepository,
    /** 附件传输登记服务（04：最终 bridge 完整性由 [MailAttachmentService.bridgeInboundProcessing]
     *  在确认点核验；本依赖按计划纳入构造，供 05 机器报告登记复用，不另加范围外参数）。 */
    private val attachmentTransferService: AttachmentTransferService,
    /** 单信处理事务边界：实际执行主体（含全部现有 DB 写）显式包裹，覆盖同类与外部调用。 */
    private val transactionTemplate: TransactionTemplate,
    /** I-1/I-2/I-7：首封自动回复判断（只读锁/查询；本服务在事务末尾负责唯一写入）。 */
    private val inboundAutoResponseDetector: InboundAutoResponseDetector,
    private val archiveGuard: ExpertContactArchiveGuard? = null
) {
    private val log = LoggerFactory.getLogger(AutoMailReplyService::class.java)
    private val duplicateInboundWindowMinutes = 30L
    private var inboundNotificationService: ExpertInboundNotificationService? = null

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    fun setInboundNotificationService(service: ExpertInboundNotificationService) {
        inboundNotificationService = service
    }

    @javax.annotation.PostConstruct
    fun requireInboundNotificationService() {
        checkNotNull(inboundNotificationService) { "Expert inbound notification service is required" }
    }

    /**
     * 单信处理入口（I-2）：**所有**非退信/非 DMARC 来信（含收件人无法唯一判定者）都必须
     * 经此进入业务写链，人工兜底行也只能在这里创建。
     *
     * 物理与业务分离（I-1）：入参 `account` 可以是物理 owner（批量/定时轮询）或 alias
     * 逻辑账号（单账号控制器/队列/UID 回填）；IMAP、`markSeen`、物理判重一律使用解析后的
     * owner，业务归属（`sender_account_code`）由 I-2 收件人路由唯一决定。
     *
     * 事务与确认（I-3/I-4）：物理键判重在业务事务之前，事务内只做实际执行主体（同类
     * receiveAndAutoReply/processByUids 与外部调用一律生效）；事务成功提交后才在单一
     * 确认点 markSeen/纳入游标成功集（skipImapAck 仍生效）。事务失败/异常时邮件保持未读、
     * 不推进游标，重试收敛；已确认物理 UID 重复到达走 DUPLICATE_IMAP_UID，绝不重跑自动
     * 回复。
     *
     * 已知历史边界（仅记录，不由本计划消除）：SMTP 发送是事务内副作用——网络发送
     * 成功但后续 DB 失败回滚时存在已发未记风险，沿用人工核对流程。
     */
    fun processSingle(
        account: MailSenderAccount,
        received: ReceivedMail,
        skipImapAck: Boolean = false,
        notifyGroups: Boolean = false
    ): SinglePipelineResult {
        val owner = mailSenderAccountService.resolveInboundOwner(account)
        val source = if (received.sourceAccountCode == account.accountCode) account else owner
        require(received.sourceAccountCode == null || received.sourceAccountCode == source.accountCode) {
            "Received mail source does not match the receiving account"
        }
        // I-3/I-4：外链材料只在这里并入业务资料写链（MIME 之后，保持稳定顺序），
        // self-check/bounce/DMARC 位于调用前，仍只读真实 MIME attachments。
        val businessMail = received.copy(
            attachments = (received.attachments + received.linkedMaterials).filter {
                ExpertMaterialEligibility.isMaterial(it.fileName, it.contentType)
            },
            linkedMaterials = emptyList(),
            recoveryOnly = received.recoveryOnly || received.folder != "INBOX" || source.accountCode != owner.accountCode)
        // I-1：新接收必须携带真实 UIDVALIDITY（0 仅历史未知）。未知远端 source
        // fail-closed——不落 processing、不 markSeen，绝不反写 0/猜测代际。
        require(businessMail.uidValidity > 0) {
            "Inbound receipt for account=${owner.accountCode} uid=${businessMail.imapUid} carries no positive UIDVALIDITY; refusing to record an unknown remote source"
        }
        // I-2：物理组成员（owner + 直接别名账号）是收件人路由、历史指纹核验与同组探针识别的
        // 共同口径，此处只查一次后传入核心写链。
        val groupMembers = groupMembersOf(owner)
        // I-3/I-4（03）：同物理组自检探针在业务事务与任何业务写入之前统一拦截——不落
        // `inbound_mail_processing`/`mail_record`/意图/标签/附件/专家状态，只在允许确认时
        // `markSeen(owner, uid)`；批量入口据返回结果把该 UID 纳入成功集以推进 owner 游标，
        // 失败或无正数 UIDVALIDITY 时绝不确认、绝不推进游标。
        if (selfCheckProbeDetector.isSelfCheckProbe(businessMail.from, businessMail.subject, groupMembers)) {
            if (!skipImapAck) acknowledge(source, businessMail)
            log.debug(
                "Ignored self-check probe: owner={} uid={}",
                owner.accountCode,
                businessMail.imapUid
            )
            return SinglePipelineResult(
                outcome = SinglePipelineOutcome.SELF_CHECK_IGNORED,
                recorded = false,
                reason = "SELF_CHECK_IGNORED"
            )
        }
        // I-3：入业务事务前先查物理键（V134 唯一键是并发兜底）；已确认物理 UID 重复到达
        // 只 markSeen，绝不重跑自动回复。
        if (physicalInboundRowExists(source, businessMail)) {
            if (!skipImapAck) acknowledge(source, businessMail)
            return SinglePipelineResult.duplicate(businessMail.imapUid)
        }
        val result = try {
            transactionTemplate.execute {
                // Serialize the physical group, including unmatched senders and upstream copies.
                inboundMailProcessingRepository.lockReceivingGroup(owner.accountCode)
                if (physicalInboundRowExists(source, businessMail)) {
                    return@execute SinglePipelineResult.duplicate(businessMail.imapUid)
                }
                val messageIds = businessMail.messageId?.trim()?.takeIf { it.isNotEmpty() }
                    ?.let { MessageIdNormalizer.candidatesFor(it) }
                if (!messageIds.isNullOrEmpty() && inboundMailProcessingRepository.findReceivedCopy(
                        groupMembers.map { it.accountCode }, messageIds, businessMail.from.trim()) != null) {
                    return@execute SinglePipelineResult(outcome = SinglePipelineOutcome.DUPLICATE_INBOUND_MESSAGE,
                        recorded = false, reason = "DUPLICATE_INBOUND_MESSAGE")
                }
                // I-4/I-7：本调用局部资格上下文（不用服务字段/ThreadLocal）；回调在
                // processSingleCore 通过原安全/首发检查、且本封尚未写入时取得首封快照。
                var firstReplyReason: String? = null
                val processed = processSingleCore(owner, businessMail, groupMembers) { contactId, accountCode ->
                    firstReplyReason = inboundAutoResponseDetector.evaluateFirstReply(
                        contactId,
                        accountCode,
                        businessMail
                    )
                }
                // I-3/I-4：原业务流程已完整执行；仅在本封新创建且仍为 MANUAL_REVIEW 时
                // 于同一事务末尾调整待处理归类，绝不提前 return 绕过晋级/发送/附件/通知。
                val classified = reclassifyFirstReplyAutoResponse(source, businessMail, firstReplyReason, processed)
                if (notifyGroups && !skipImapAck && classified.expertContactId != null &&
                    owner.accountCode != "SIMULATOR_NOOP" && account.accountCode != "SIMULATOR_NOOP" &&
                    classified.outcome != SinglePipelineOutcome.AUTO_RESPONSE_PENDING_EXCLUDED &&
                    classified.outcome != SinglePipelineOutcome.DUPLICATE_IMAP_UID &&
                    classified.outcome != SinglePipelineOutcome.DUPLICATE_INBOUND_MESSAGE) {
                    checkNotNull(inboundNotificationService) { "Expert inbound notification service is required" }
                        .enqueueBestEffort(source.accountCode, businessMail.uidValidity, businessMail.imapUid, businessMail.folder)
                }
                classified
            }
        } catch (e: DataIntegrityViolationException) {
            // I-3：唯一键异常只在确实存在同一物理键时视为并发重复，其余异常向外抛。
            if (physicalInboundRowExists(source, businessMail)) {
                if (!skipImapAck) acknowledge(source, businessMail)
                return SinglePipelineResult.duplicate(businessMail.imapUid)
            }
            throw e
        } ?: error(
            "processSingle transaction produced no result: account=${owner.accountCode} uid=${businessMail.imapUid}"
        )
        if (!skipImapAck) acknowledge(source, businessMail)
        return result
    }

    /** I-3：物理键存在性（事务外判重与并发唯一冲突复核共用同一判据）。 */
    private fun physicalInboundRowExists(owner: MailSenderAccount, received: ReceivedMail): Boolean =
        findPhysicalRow(owner, received) != null

    private fun findPhysicalRow(owner: MailSenderAccount, received: ReceivedMail): InboundMailProcessing? =
        if (received.folder == "INBOX") inboundMailProcessingRepository.findByMailboxOwnerCodeAndUidValidityAndImapUid(
            owner.accountCode, received.uidValidity, received.imapUid)
        else inboundMailProcessingRepository.findByMailboxOwnerCodeAndFolderAndUidValidityAndImapUid(
            owner.accountCode, received.folder, received.uidValidity, received.imapUid)

    private fun acknowledge(account: MailSenderAccount, received: ReceivedMail) {
        if (received.folder == "INBOX") mailReceiveService.markSeen(account, received.imapUid)
        else mailReceiveService.markSeen(account, received.imapUid, received.folder)
    }

    /**
     * I-3/I-4：仅把本封**新创建**、仍为 MANUAL_REVIEW 的 processing 行改为
     * PROCESSED/AUTO_RESPONSE；resolved_* 保持原值（新行为 null），其余字段不动。
     * 原已 PROCESSED、未落行、资格未命中或内容/物理重复一律原样返回。
     */
    private fun reclassifyFirstReplyAutoResponse(
        owner: MailSenderAccount,
        received: ReceivedMail,
        reason: String?,
        result: SinglePipelineResult
    ): SinglePipelineResult {
        if (reason == null) return result
        if (result.outcome == SinglePipelineOutcome.DUPLICATE_IMAP_UID ||
            result.outcome == SinglePipelineOutcome.DUPLICATE_INBOUND_MESSAGE
        ) {
            return result
        }
        // 物理键在本事务前已判重为空，因此同键行只可能是本封新行；仍以当前读确认状态。
        val created = findPhysicalRow(owner, received) ?: return result
        if (created.processStatus != "MANUAL_REVIEW") return result
        check(inboundMailProcessingRepository.reclassifyAutoResponse(
            checkNotNull(created.id), reason, LocalDateTime.now()
        ) == 1) { "Inbound auto-response changed concurrently" }
        return result.copy(
            outcome = SinglePipelineOutcome.AUTO_RESPONSE_PENDING_EXCLUDED,
            reason = reason
        )
    }

    /** I-2：物理组成员（owner + 直接别名账号）——收件人路由、历史指纹核验与同组探针识别的共同口径。 */
    private fun groupMembersOf(owner: MailSenderAccount): List<MailSenderAccount> =
        mailSenderAccountService.listAccounts()
            .filter { (it.inboundMailboxCode ?: it.accountCode) == owner.accountCode }
            .ifEmpty { listOf(owner) }

    private fun processSingleCore(
        owner: MailSenderAccount,
        received: ReceivedMail,
        groupMembers: List<MailSenderAccount>,
        onEligibleFirstReply: (contactId: Long, accountCode: String) -> Unit
    ): SinglePipelineResult {
        // 历史 0 代际行（V134 之前，组内任意逻辑账号且 mailbox_owner_code IS NULL）：仅当
        // 同 UID 且非空 Message-ID、from、秒级 receivedAt 全部吻合才认领同一代际（视为已
        // 处理）；否则转人工 LEGACY_UID_UNVERIFIABLE，绝不回填当前代际。
        var legacyUidUnverifiable = false
        val legacySameUid = if (received.folder == "INBOX" && (received.sourceAccountCode == null || received.sourceAccountCode == owner.accountCode))
            inboundMailProcessingRepository.findLegacyOwnerlessByGroupAndImapUid(
            groupMembers.map { it.accountCode },
            received.imapUid
        ) else emptyList()
        for (legacy in legacySameUid) {
            if (legacy.uidValidity != 0L) {
                continue
            }
            if (sameMessageGeneration(legacy, received)) {
                return SinglePipelineResult.duplicate(received.imapUid)
            }
            legacyUidUnverifiable = true
        }

        // I-2：先唯一判定逻辑收件账号；不能唯一判定时只入人工待核（RECIPIENT_UNRESOLVED），
        // 绝不自动发信、改专家状态或冒充其它账号。
        val routing = resolveRecipientRouting(owner, received, groupMembers)
        if (routing is RecipientRouting.Unresolved) {
            return unresolvedRecipientReview(owner, received)
        }
        val account = (routing as RecipientRouting.Resolved).account
        val accountCode = account.accountCode

        val contact = (expertEmailAliasService.findContactByEmailOrAlias(received.from)
            ?: resolveExternalCcReplyContact(received))
            ?.takeIf { candidate -> candidate.archivedAt == null && candidate.id?.let { archiveGuard?.lockActive(it) } != false }
        // I-7：已匹配专家即先锁定既有 contact 行（只锁不改），必须早于本封任何写入；
        // 未匹配路径不取锁。该锁只串行同一专家的事务，不改变原分支结果。
        contact?.id?.let { inboundAutoResponseDetector.lockContact(it) }
        if (received.recoveryOnly) {
            return reviewManualOnly(account, received, contact?.id, "RECOVERED_MAIL",
                SinglePipelineOutcome.RECOVERED_MAIL)
        }
        // I-4：正文被有界截断（03 元数据模式）→ 一律人工 BODY_TRUNCATED，禁自动回复。
        if (received.bodyTruncated) {
            return reviewManualOnly(
                account = account,
                received = received,
                expertContactId = contact?.id,
                reason = "BODY_TRUNCATED",
                outcome = SinglePipelineOutcome.BODY_TRUNCATED
            )
        }
        // I-1：历史 0 代际行且同 UID 信息不足核验 → 转人工 LEGACY_UID_UNVERIFIABLE：
        // 不盲目吞信/自动回复，不把未知远端 source 写回旧行。
        if (legacyUidUnverifiable) {
            return reviewManualOnly(
                account = account,
                received = received,
                expertContactId = contact?.id,
                reason = "LEGACY_UID_UNVERIFIABLE",
                outcome = SinglePipelineOutcome.LEGACY_UID_UNVERIFIABLE
            )
        }
        if (contact == null) {
            val cleanedBody = mailBodyCleaner.clean(received.body)
            val inboundProcessing = confirmManualReviewWithBody(
                account = account,
                received = received,
                expertContactId = null,
                reason = "CONTACT_NOT_FOUND",
                reasonType = "UNMATCHED_CONTACT",
                cleanedBody = cleanedBody,
                bridgeMetadata = false
            )
            val inboundProcessingId = inboundProcessing.id ?: error("Inbound mail processing id is required")
            registerProcessingOwnerMaterials(inboundProcessingId, received, expertContactId = null)
            return SinglePipelineResult(
                outcome = SinglePipelineOutcome.UNMATCHED_CONTACT,
                recorded = false,
                reason = "CONTACT_NOT_FOUND"
            )
        }
        val contactId = contact.id ?: error("Expert contact id is required")
        if (!hasIntroductionInquiry(contactId)) {
            val processing = confirmManualReview(
                account = account,
                received = received,
                expertContactId = contactId,
                reason = "INTRODUCTION_NOT_SENT",
                reasonType = "UNCLEAR_INTENT",
                bridgeMetadata = false
            )
            val processingId = processing.id ?: error("Inbound mail processing id is required")
            registerProcessingOwnerMaterials(processingId, received, expertContactId = contactId)
            return SinglePipelineResult(
                outcome = SinglePipelineOutcome.INTRODUCTION_NOT_SENT,
                recorded = false,
                expertContactId = contactId,
                reason = "INTRODUCTION_NOT_SENT"
            )
        }

        // I-1/I-7：已通过原安全/首发检查，且本封尚未写入 processing/mail_record，
        // 此刻取得首封资格快照；非首封时 detector 立即返回 null，不解析后续规则。
        onEligibleFirstReply(contactId, accountCode)

        if (!autoReplySettingService.isGlobalEnabled()) {
            val cleanedBody = mailBodyCleaner.clean(received.body)
            val inboundRecord = saveMailRecord(account, contactId, received, cleanedBody)
            val inboundMailRecordId = inboundRecord.id ?: error("Inbound mail record id is required")
            mailAttachmentService.saveInboundAttachments(
                expertContactId = contactId,
                mailRecordId = inboundMailRecordId,
                attachments = received.attachments
            )
            applyPromotionAndStatus(
                contact = contact,
                receivedAt = received.receivedAt,
                inboundMailRecordId = inboundMailRecordId,
                attachmentCount = received.attachments.size
            )
            val classifiedIntent = inboundIntentClassifier.classify(cleanedBody, received.subject)
            val intent = effectiveIntent(classifiedIntent, received.attachments)
            inboundIntentRepository.save(
                InboundIntent(
                    mailRecordId = inboundMailRecordId,
                    expertContactId = contactId,
                    intentCode = intent.intentCode.name,
                    confidence = intent.confidence,
                    matchedKeywords = intent.matchedKeywords.joinToString(",").ifBlank { null },
                    autoAction = intent.autoAction.name,
                    createdAt = LocalDateTime.now()
                )
            )
            captureUnsubscribeIfPresent(received.from, received.subject, cleanedBody)
            confirmProcessed(
                account = account,
                received = received,
                expertContactId = contactId,
                status = "MANUAL_REVIEW",
                reason = "GLOBAL_AUTO_REPLY_DISABLED",
                reasonType = "GLOBAL_AUTO_REPLY_DISABLED",
                cleanedBody = cleanedBody
            )
            return SinglePipelineResult(
                outcome = SinglePipelineOutcome.GLOBAL_AUTO_REPLY_DISABLED,
                recorded = true,
                expertContactId = contactId,
                inboundMailRecordId = inboundMailRecordId,
                intentCode = intent.intentCode,
                autoAction = intent.autoAction,
                matchedKeywords = intent.matchedKeywords,
                newStatus = contact.currentStatus,
                previousStatus = contact.currentStatus,
                reason = "GLOBAL_AUTO_REPLY_DISABLED"
            )
        }

        if (!contact.autoReplyEnabled ||
            contact.currentStatus == ConversationStatus.MANUAL_HANDOFF.name
        ) {
            val reason = when {
                !contact.autoReplyEnabled -> "AUTO_REPLY_DISABLED"
                else -> "MANUAL_HANDOFF_STATUS"
            }
            val cleanedBody = mailBodyCleaner.clean(received.body)
            val inboundRecord = saveMailRecord(account, contactId, received, cleanedBody)
            val inboundMailRecordId = inboundRecord.id ?: error("Inbound mail record id is required")
            mailAttachmentService.saveInboundAttachments(
                expertContactId = contactId,
                mailRecordId = inboundMailRecordId,
                attachments = received.attachments
            )
            val disabledContact = applyPromotionAndStatus(
                contact = contact,
                receivedAt = received.receivedAt,
                inboundMailRecordId = inboundMailRecordId,
                attachmentCount = received.attachments.size
            )
            val classifiedIntent = inboundIntentClassifier.classify(cleanedBody, received.subject)
            val intent = effectiveIntent(classifiedIntent, received.attachments)
            inboundIntentRepository.save(
                InboundIntent(
                    mailRecordId = inboundMailRecordId,
                    expertContactId = contactId,
                    intentCode = intent.intentCode.name,
                    confidence = intent.confidence,
                    matchedKeywords = intent.matchedKeywords.joinToString(",").ifBlank { null },
                    autoAction = intent.autoAction.name,
                    createdAt = LocalDateTime.now()
                )
            )
            captureUnsubscribeIfPresent(received.from, received.subject, cleanedBody)
            if (disabledContact.currentStatus == ConversationStatus.MANUAL_HANDOFF.name) {
                if (!disabledContact.needsManualAttention) {
                    expertContactRepository.save(disabledContact.copy(needsManualAttention = true))
                }
                createManualHandoffIfAbsent(contactId, reason, "Auto-reply skipped: contact already in MANUAL_HANDOFF")
                confirmProcessed(account, received, contactId, "MANUAL_REVIEW", reason, "UNCLEAR_INTENT")
            } else {
                markManualReview(
                    contact = disabledContact,
                    received = received,
                    status = ConversationStatus.MANUAL_HANDOFF,
                    reason = reason,
                    note = "Auto-reply skipped: $reason. Status: ${disabledContact.currentStatus}"
                )
                confirmProcessed(account, received, contactId, "MANUAL_REVIEW", reason, "UNCLEAR_INTENT")
            }
            return SinglePipelineResult(
                outcome = if (!contact.autoReplyEnabled) SinglePipelineOutcome.AUTO_REPLY_DISABLED
                          else SinglePipelineOutcome.MANUAL_HANDOFF_STATUS,
                recorded = true,
                expertContactId = contactId,
                inboundMailRecordId = inboundMailRecordId,
                intentCode = intent.intentCode,
                autoAction = intent.autoAction,
                matchedKeywords = intent.matchedKeywords,
                newStatus = ConversationStatus.MANUAL_HANDOFF.name,
                previousStatus = disabledContact.currentStatus,
                reason = reason
            )
        }

        val cleanedBody = mailBodyCleaner.clean(received.body)
        val duplicateInbound = mailRecordRepository.findRecentDuplicateInbound(
            expertContactId = contactId,
            senderAccountCode = account.accountCode,
            subject = received.subject,
            cleanedBody = cleanedBody,
            since = received.receivedAt.minusMinutes(duplicateInboundWindowMinutes),
            receivedAt = received.receivedAt
        )
        if (duplicateInbound != null) {
            val inboundRecord = saveMailRecord(account, contactId, received, cleanedBody)
            val inboundMailRecordId = inboundRecord.id ?: error("Inbound mail record id is required")
            mailAttachmentService.saveInboundAttachments(
                expertContactId = contactId,
                mailRecordId = inboundMailRecordId,
                attachments = received.attachments
            )
            confirmProcessed(
                account = account,
                received = received,
                expertContactId = contactId,
                status = "PROCESSED",
                reason = "DUPLICATE_INBOUND_MESSAGE",
                reasonType = "DUPLICATE_INBOUND_MESSAGE",
                cleanedBody = cleanedBody
            )
            return SinglePipelineResult(
                outcome = SinglePipelineOutcome.DUPLICATE_INBOUND_MESSAGE,
                recorded = true,
                expertContactId = contactId,
                inboundMailRecordId = inboundMailRecordId,
                reason = "DUPLICATE_INBOUND_MESSAGE"
            )
        }
        val inboundMailRecord = mailRecordRepository.save(
            MailRecord(
                expertContactId = contactId,
                direction = "INBOUND",
                mailType = "REPLY",
                senderAccountCode = account.accountCode,
                triggeredBy = null,
                sourceInboundId = null,
                messageId = received.messageId,
                inReplyTo = received.inReplyTo,
                subject = received.subject,
                body = received.body,
                cleanedBody = cleanedBody,
                matchedQaRuleId = null,
                sendStatus = null,
                receivedAt = received.receivedAt,
                sentAt = null,
                createdAt = LocalDateTime.now()
            )
        )
        val inboundMailRecordId = inboundMailRecord.id ?: error("Inbound mail record id is required")

        val savedDocuments = mailAttachmentService.saveInboundAttachments(
            expertContactId = contactId,
            mailRecordId = inboundMailRecordId,
            attachments = received.attachments
        )
        val effectiveContact = applyPromotionAndStatus(
            contact = contact,
            receivedAt = received.receivedAt,
            inboundMailRecordId = inboundMailRecordId,
            attachmentCount = savedDocuments.size
        )
        val classifiedIntent = inboundIntentClassifier.classify(cleanedBody, received.subject)
        val intent = effectiveIntent(classifiedIntent, received.attachments)
        inboundIntentRepository.save(
            InboundIntent(
                mailRecordId = inboundMailRecordId,
                expertContactId = contactId,
                intentCode = intent.intentCode.name,
                confidence = intent.confidence,
                matchedKeywords = intent.matchedKeywords.joinToString(",").ifBlank { null },
                autoAction = intent.autoAction.name,
                createdAt = LocalDateTime.now()
            )
        )
        captureUnsubscribeIfPresent(received.from, received.subject, cleanedBody)

        if (intent.intentCode == InboundIntentCode.MEETING_TIME_PROVIDED || intent.intentCode == InboundIntentCode.MEETING_REQUESTED) {
            meetingScheduleService.extractAndCreate(contactId, inboundMailRecord)
        }

        if (!account.enabled) {
            markManualReview(
                contact = effectiveContact,
                received = received,
                status = ConversationStatus.MANUAL_HANDOFF,
                reason = "ACCOUNT_AUTO_SEND_DISABLED",
                note = "Auto-send disabled for account ${account.accountCode}"
            )
            confirmManualReviewWithBody(
                account = account,
                received = received,
                expertContactId = contactId,
                reason = "ACCOUNT_AUTO_SEND_DISABLED",
                reasonType = "UNCLEAR_INTENT",
                cleanedBody = cleanedBody,
            )
            return SinglePipelineResult(
                outcome = SinglePipelineOutcome.MANUAL_REVIEW_BY_INTENT,
                recorded = true,
                expertContactId = contactId,
                inboundMailRecordId = inboundMailRecordId,
                intentCode = intent.intentCode,
                autoAction = intent.autoAction,
                matchedKeywords = intent.matchedKeywords,
                newStatus = ConversationStatus.MANUAL_HANDOFF.name,
                previousStatus = contact.currentStatus,
                reason = "ACCOUNT_AUTO_SEND_DISABLED"
            )
        }

        when (intent.autoAction) {
            AutoIntentAction.MANUAL_REVIEW -> {
                val reason = manualReviewReason(intent.intentCode)
                markManualReview(
                    contact = effectiveContact,
                    received = received,
                    status = manualReviewStatus(intent.intentCode),
                    reason = reason,
                    note = manualReviewNote(received, cleanedBody, intent, savedDocuments.size)
                )
                confirmManualReviewWithBody(
                    account = account,
                    received = received,
                    expertContactId = contactId,
                    reason = reason,
                    reasonType = "UNCLEAR_INTENT",
                    cleanedBody = cleanedBody
                )
                return SinglePipelineResult(
                    outcome = SinglePipelineOutcome.MANUAL_REVIEW_BY_INTENT,
                    recorded = true,
                    expertContactId = contactId,
                    inboundMailRecordId = inboundMailRecordId,
                    intentCode = intent.intentCode,
                    autoAction = intent.autoAction,
                    matchedKeywords = intent.matchedKeywords,
                    newStatus = ConversationStatus.MANUAL_HANDOFF.name,
                    previousStatus = contact.currentStatus,
                    reason = reason
                )
            }

            AutoIntentAction.CLOSE -> {
                markManualReview(
                    contact = effectiveContact,
                    received = received,
                    status = ConversationStatus.MANUAL_HANDOFF,
                    reason = "INTENT_${intent.intentCode.name}",
                    note = manualReviewNote(received, cleanedBody, intent, savedDocuments.size)
                )
                val reasonType = if (intent.intentCode == InboundIntentCode.NOT_INTERESTED)
                    "NOT_INTERESTED" else "UNCLEAR_INTENT"
                confirmManualReviewWithBody(
                    account = account,
                    received = received,
                    expertContactId = contactId,
                    reason = "INTENT_${intent.intentCode.name}",
                    reasonType = reasonType,
                    cleanedBody = cleanedBody
                )
                return SinglePipelineResult(
                    outcome = SinglePipelineOutcome.CLOSED_BY_INTENT,
                    recorded = true,
                    expertContactId = contactId,
                    inboundMailRecordId = inboundMailRecordId,
                    intentCode = intent.intentCode,
                    autoAction = intent.autoAction,
                    matchedKeywords = intent.matchedKeywords,
                    newStatus = ConversationStatus.MANUAL_HANDOFF.name,
                    previousStatus = contact.currentStatus,
                    reason = "INTENT_${intent.intentCode.name}"
                )
            }

            AutoIntentAction.SEND_MEETING_INVITATION -> {
                if (hasMeetingInvitation(contactId)) {
                    markManualReview(
                        contact = effectiveContact,
                        received = received,
                        status = ConversationStatus.MEETING_SCHEDULING,
                        reason = "CONFIRM_MEETING",
                        note = manualReviewNote(received, cleanedBody, intent, savedDocuments.size)
                    )
                    confirmManualReviewWithBody(
                        account = account,
                        received = received,
                        expertContactId = contactId,
                        reason = "MEETING_INVITATION_ALREADY_SENT",
                        reasonType = "UNCLEAR_INTENT",
                        cleanedBody = cleanedBody
                    )
                    return SinglePipelineResult(
                        outcome = SinglePipelineOutcome.MEETING_ALREADY_SENT,
                        recorded = true,
                        expertContactId = contactId,
                        inboundMailRecordId = inboundMailRecordId,
                        intentCode = intent.intentCode,
                        autoAction = intent.autoAction,
                        matchedKeywords = intent.matchedKeywords,
                        newStatus = ConversationStatus.MEETING_SCHEDULING.name,
                        previousStatus = contact.currentStatus,
                        reason = "MEETING_INVITATION_ALREADY_SENT"
                    )
                }

                if (blockedByUnsubscribe(effectiveContact, received, received.from, "MEETING_INVITATION")) {
                    confirmManualReviewWithBody(
                        account = account,
                        received = received,
                        expertContactId = contactId,
                        reason = "RECIPIENT_UNSUBSCRIBED",
                        reasonType = "RECIPIENT_UNSUBSCRIBED",
                        cleanedBody = cleanedBody
                    )
                    return SinglePipelineResult(
                        outcome = SinglePipelineOutcome.MANUAL_REVIEW_BY_INTENT,
                        recorded = true,
                        expertContactId = contactId,
                        inboundMailRecordId = inboundMailRecordId,
                        intentCode = intent.intentCode,
                        autoAction = intent.autoAction,
                        matchedKeywords = intent.matchedKeywords,
                        newStatus = ConversationStatus.MANUAL_HANDOFF.name,
                        previousStatus = contact.currentStatus,
                        reason = "RECIPIENT_UNSUBSCRIBED"
                    )
                }

                val meetingRecord = sendMeetingInvitation(account, effectiveContact, contactId, received, inboundMailRecordId)
                val meetingContact = conversationStateService.transition(
                    contact = effectiveContact,
                    toStatus = ConversationStatus.MEETING_SCHEDULING,
                    reason = "MEETING_INVITATION_SENT",
                    source = "AUTO_REPLY"
                ) {
                    it.copy(
                        lastReplyAt = received.receivedAt,
                        lastMailAt = LocalDateTime.now()
                    )
                }
                if (meetingContact.applicationIndexed) {
                    expertIndexWriterService.syncApplicationStatus(meetingContact, "MEETING_INVITATION_SENT")
                }
                expertOperatorStatusService.updateAutomatically(meetingContact, OperatorStatus.INVITED, "MEETING_INVITATION_SENT")
                confirmProcessed(account, received, contactId, "PROCESSED", "AUTO_MEETING_INVITED", "AUTO_MEETING_INVITED")
                return SinglePipelineResult(
                    outcome = SinglePipelineOutcome.MEETING_INVITED,
                    recorded = true,
                    expertContactId = contactId,
                    inboundMailRecordId = inboundMailRecordId,
                    outboundMailRecordId = meetingRecord.id,
                    intentCode = intent.intentCode,
                    autoAction = intent.autoAction,
                    matchedKeywords = intent.matchedKeywords,
                    newStatus = ConversationStatus.MEETING_SCHEDULING.name,
                    previousStatus = contact.currentStatus,
                    replySendStatus = meetingRecord.sendStatus,
                    reason = "MEETING_INVITATION_SENT"
                )
            }

            AutoIntentAction.QA -> Unit
        }

        val decision = groundedAutoReplyDecisionService.decide(
            inboundText = cleanedBody,
            inboundSubject = received.subject,
            contact = effectiveContact,
            currentInboundMessageId = received.messageId
        )
        decision.confidence?.let { score ->
            runCatching {
                autoReplyConfidenceLogRepository.save(
                    AutoReplyConfidenceLog(
                        expertContactId = contactId,
                        inboundMailRecordId = inboundMailRecordId,
                        senderAccountCode = account.accountCode,
                        inboundMessageId = received.messageId,
                        crs = score.crs,
                        coverageScore = score.coverageScore,
                        evidenceScore = score.evidenceScore,
                        consistencyScore = score.consistencyScore,
                        historyScore = score.historyScore,
                        requestCount = score.requestCount,
                        unsupportedCount = score.unsupportedCount,
                        partialCount = score.partialCount,
                        verifiedRuleCount = score.verifiedRuleCount,
                        warningCount = score.warningCount,
                        draftReadiness = decision.draftReadiness.name,
                        generationState = decision.generationState.name,
                        decisionReason = decision.reason,
                        readyToSend = decision.readyToSend,
                        tier = "SHADOW",
                        createdAt = LocalDateTime.now()
                    )
                )
            }.onFailure { log.warn("Failed to persist auto-reply confidence log: {}", it.message) }
        }
        if (!decision.readyToSend) {
            val manualReason = decision.reason
            markManualReview(
                contact = effectiveContact,
                received = received,
                status = ConversationStatus.MANUAL_HANDOFF,
                reason = manualReason,
                note = "Subject: ${received.subject.orEmpty()}\n\n${cleanedBody.take(1200)}"
            )
            confirmManualReviewWithBody(
                account = account,
                received = received,
                expertContactId = contactId,
                reason = manualReason,
                reasonType = manualReason,
                cleanedBody = cleanedBody,
            )
            return SinglePipelineResult(
                outcome = SinglePipelineOutcome.QA_NO_MATCH,
                recorded = true,
                expertContactId = contactId,
                inboundMailRecordId = inboundMailRecordId,
                intentCode = intent.intentCode,
                autoAction = intent.autoAction,
                matchedKeywords = intent.matchedKeywords,
                newStatus = ConversationStatus.MANUAL_HANDOFF.name,
                previousStatus = contact.currentStatus,
                reason = manualReason
            )
        }

        if (blockedByUnsubscribe(effectiveContact, received, received.from, "QA")) {
            confirmManualReviewWithBody(
                account = account,
                received = received,
                expertContactId = contactId,
                reason = "RECIPIENT_UNSUBSCRIBED",
                reasonType = "RECIPIENT_UNSUBSCRIBED",
                cleanedBody = cleanedBody,
            )
            return SinglePipelineResult(
                outcome = SinglePipelineOutcome.MANUAL_REVIEW_BY_INTENT,
                recorded = true,
                expertContactId = contactId,
                inboundMailRecordId = inboundMailRecordId,
                intentCode = intent.intentCode,
                autoAction = intent.autoAction,
                matchedKeywords = intent.matchedKeywords,
                newStatus = ConversationStatus.MANUAL_HANDOFF.name,
                previousStatus = contact.currentStatus,
                reason = "RECIPIENT_UNSUBSCRIBED"
            )
        }

        val plainBody = mailVariableService.renderForContact(
            requireNotNull(decision.rawDraftText) { "Grounded auto reply draft text is required" },
            account,
            contact
        )
        val reply = ComposedMail(
            to = received.from,
            subject = decision.subject,
            body = mailContentService.plainTextToHtml(plainBody),
            html = true,
            text = plainBody,
            messageId = OutboundMessageIdFactory.newId("auto-reply", contactId.toString(), account.senderEmail),
            isReply = true
        )
        val delivered = mailDeliveryService.send(account, reply.copy(expertContactId = contactId))
        val now = LocalDateTime.now()

        val outboundRecord = mailRecordRepository.save(
            MailRecord(
                expertContactId = contactId,
                direction = "OUTBOUND",
                mailType = "QA_REPLY",
                senderAccountCode = account.accountCode,
                triggeredBy = TriggeredBy.SYSTEM,
                sourceInboundId = inboundMailRecordId,
                messageId = delivered.messageId,
                inReplyTo = received.messageId,
                subject = reply.subject,
                body = plainBody,
                cleanedBody = null,
                matchedQaRuleId = decision.qaRuleIds.firstOrNull(),
                sendStatus = delivered.status,
                receivedAt = null,
                sentAt = now,
                createdAt = now
            )
        )

        val outboundRecordId = outboundRecord.id ?: error("Outbound mail record id is required")
        decision.qaRuleIds.forEachIndexed { ordinal, qaRuleId ->
            mailRecordQaRuleRepository.save(
                MailRecordQaRule(
                    mailRecordId = outboundRecordId,
                    qaRuleId = qaRuleId,
                    ordinal = ordinal
                )
            )
        }

        val qaContact = conversationStateService.transition(
            contact = effectiveContact,
            toStatus = ConversationStatus.QA_AUTO_REPLIED,
            reason = "QA_AUTO_REPLIED",
            source = "AUTO_REPLY",
            now = now
        ) {
            it.copy(
                lastReplyAt = received.receivedAt,
                lastMailAt = now
            )
        }
        if (qaContact.applicationIndexed) {
            expertIndexWriterService.syncApplicationStatus(qaContact, "QA_AUTO_REPLIED")
        }
        confirmProcessed(account, received, contactId, "PROCESSED", "QA_AUTO_REPLIED", "AUTO_QA_REPLIED")
        return SinglePipelineResult(
            outcome = SinglePipelineOutcome.QA_REPLIED,
            recorded = true,
            expertContactId = contactId,
            inboundMailRecordId = inboundMailRecordId,
            outboundMailRecordId = outboundRecord.id,
            intentCode = intent.intentCode,
            autoAction = intent.autoAction,
            matchedKeywords = intent.matchedKeywords,
            newStatus = ConversationStatus.QA_AUTO_REPLIED.name,
            previousStatus = contact.currentStatus,
            replySendStatus = delivered.status,
            reason = "QA_AUTO_REPLIED"
        )
    }

    /**
     * 单账号检查（05）：可选 [onPhase] 报告接收/处理阶段（READING_METADATA /
     * PROCESSING_MAIL，供 Batch/Controller 发布账号进度）；[isCancelled] 只在
     * 安全边界（每封邮件处理前）停止后续邮件，绝不中断已开始的业务/SMTP 事务
     * （不把邮件发送回滚当作可用取消方案）。接收窗口预算由 [ImapMailReceiveService]
     * 按账号执行，本方法不把 120s 称为含 LLM/SMTP 的整任务 SLA。
     *
     * I-1：入参可以是 alias 逻辑账号；IMAP 抓取、`markSeen`、`mail_inbox_cursor`
     * 一律使用解析后的物理 owner，逻辑账号只由 I-2 收件人路由决定（业务归属）。
     */
    fun receiveAndAutoReply(
        accountCode: String,
        maxMessages: Int,
        onPhase: ((String) -> Unit)? = null,
        isCancelled: (() -> Boolean)? = null
    ): AutoMailReplyBatchResult {
        val owner = mailSenderAccountService.getAutoReceiveAccount(accountCode)
        val group = groupMembersOf(owner)
        val sources = (listOf(owner) + group.filter { it.accountCode != owner.accountCode &&
            it.imapHost.isNotBlank() && it.imapUsername.isNotBlank() && it.imapPassword.isNotBlank() })
            .distinctBy { Triple(it.imapHost.lowercase(), it.imapPort, it.imapUsername) }
        val results = mutableListOf<AutoMailReplyBatchResult>()
        val failures = mutableListOf<String>()
        for (source in sources) {
            if (isCancelled?.invoke() == true) break
            val folders = try {
                mailReceiveService.listReceiveFolders(source).ifEmpty { listOf("INBOX") }
            } catch (e: Exception) {
                failures.add("${source.accountCode}:LIST")
                log.warn("Could not list receiving folders for {}", source.accountCode, e)
                listOf("INBOX") // Still service the known inbox if folder discovery fails.
            }
            for (folder in folders.distinct()) {
                if (isCancelled?.invoke() == true) break
                try {
                    results.add(receiveFolder(source, folder, maxMessages,
                        folder != "INBOX" || source.accountCode != owner.accountCode, onPhase, isCancelled))
                } catch (e: Exception) {
                    failures.add("${source.accountCode}:$folder")
                    log.warn("Receiving failed for account={} folder={}", source.accountCode, folder, e)
                }
            }
        }
        if (failures.isNotEmpty()) error("Some receiving folders failed; will retry: ${failures.joinToString()}")
        return AutoMailReplyBatchResult(results.sumOf { it.fetched }, results.sumOf { it.recorded },
            results.sumOf { it.replied }, results.sumOf { it.manualReview }, results.sumOf { it.meetingInvitations },
            results.flatMap { it.repliedExperts })
    }

    private fun receiveFolder(
        account: MailSenderAccount,
        folder: String,
        maxMessages: Int,
        recoveryOnly: Boolean,
        onPhase: ((String) -> Unit)?,
        isCancelled: (() -> Boolean)?
    ): AutoMailReplyBatchResult {
        val stored = mailInboxCursorService.get(account.accountCode, folder)
        onPhase?.invoke(AccountAutoMailReplyPhases.READING_METADATA)
        if (stored.uidValidity == null && !recoveryOnly) {
            val position = mailReceiveService.currentInboxPosition(account)
            mailInboxCursorService.initializeIfAbsent(account.accountCode, position)
            log.info("Initialized inbox cursor without importing history: account={} uidValidity={} lastUid={}",
                account.accountCode, position.uidValidity, position.lastUid)
            return AutoMailReplyBatchResult(fetched = 0, recorded = 0, replied = 0, manualReview = 0)
        }
        fun fetchAfter(uid: Long) = if (folder == "INBOX") mailReceiveService.fetchInboundSince(account, uid, maxMessages)
            else mailReceiveService.fetchInboundSince(account, uid, maxMessages, folder)
        var fetch = fetchAfter(stored.lastUid)
        require(fetch.uidValidity > 0) { "No positive UIDVALIDITY for receiving folder" }
        var start = mailInboxCursorService.resolveStart(stored, fetch.uidValidity)
        if (start == 0L && stored.lastUid > 0L) {
            onPhase?.invoke(AccountAutoMailReplyPhases.READING_METADATA)
            fetch = fetchAfter(0)
            require(fetch.uidValidity > 0) { "No positive UIDVALIDITY for receiving folder" }
        }

        var recorded = 0
        var replied = 0
        var manualReview = 0
        var meetingInvitations = 0
        var failedMessages = 0
        val repliedExperts = mutableListOf<RepliedExpertInfo>()
        val handledUids = mutableSetOf<Long>()
        val fetchedUids = fetch.mails.map { it.imapUid }

        onPhase?.invoke(AccountAutoMailReplyPhases.PROCESSING_MAIL)
        val ownAddresses = (mailSenderAccountService.listAccounts() + account).map { it.senderEmail.lowercase() }.toSet()
        for (fetchedMail in fetch.mails) {
            val mail = fetchedMail.copy(folder = folder,
                sourceAccountCode = if (account.inboundMailboxCode != null) account.accountCode else fetchedMail.sourceAccountCode,
                recoveryOnly = recoveryOnly)
            // I-2：取消只在安全边界（本封邮件尚未开始处理）停止后续邮件；不中断进行中的事务。
            if (isCancelled?.invoke() == true) {
                log.info("Auto reply cancelled at a safe boundary for account {}", account.accountCode)
                break
            }
            try {
                if (mail.from.trim().lowercase() in ownAddresses) {
                    acknowledge(account, mail)
                    handledUids.add(mail.imapUid)
                    continue
                }
                val bounceSignal = bounceDetector.detect(mail.from, mail.subject, mail.body)
                if (bounceSignal != null) {
                    bounceCollectionService.ingest(
                        signal = bounceSignal,
                        senderAccountCode = account.accountCode,
                        bounceMessageId = mail.messageId,
                        from = mail.from,
                        subject = mail.subject,
                        receivedAt = mail.receivedAt
                    )
                    acknowledge(account, mail)
                    log.debug("Ingested bounce during auto-reply poll: uid={}", mail.imapUid)
                    handledUids.add(mail.imapUid)
                    continue
                }
                if (dmarcReportDetector.isDmarcAggregateReport(mail.from, mail.subject, mail.attachments)) {
                    // I-3（metadata 模式）：content=null 的附件不能交给原 ingest（无字节可解压，
                    // parse-null 会被静默跳过 = 丢报表）。改经 02 队列登记 SYSTEM 的 DMARC 获取请求
                    // （purpose=DMARC、无 attachmentId、无专家附件/文档），不在检查线程等待下载/解析；
                    // 每个源索引行持久化且明确入队后才确认该 UID。legacy 模式保持原内联 ingest。
                    val attachments = mail.attachments
                    if (attachments.isNotEmpty() && attachments.all { it.content == null }) {
                        queueDmarcTransfers(account, mail, attachments)
                    } else {
                        try {
                            dmarcReportIngestService.ingest(attachments)
                        } catch (e: Exception) {
                            log.warn("DMARC parse failed uid={}", mail.imapUid, e)
                        }
                    }
                    acknowledge(account, mail)
                    handledUids.add(mail.imapUid)
                    continue
                }
                val r = processSingle(account, mail, skipImapAck = false, notifyGroups = true)
                handledUids.add(mail.imapUid)
                if (r.recorded) {
                    recorded++
                    repliedExperts.add(
                        RepliedExpertInfo(
                            expertContactId = r.expertContactId,
                            expertEmail = mail.from,
                            expertName = r.expertContactId
                                ?.let(expertContactRepository::findById)
                                ?.map { it.expertName }
                                ?.orElse(null),
                            outcome = r.outcome.name
                        )
                    )
                }
                if (r.outcome == SinglePipelineOutcome.QA_REPLIED) replied++
                if (r.outcome == SinglePipelineOutcome.MEETING_INVITED) meetingInvitations++
                if (r.outcome in MANUAL_REVIEW_OUTCOMES) manualReview++
            } catch (e: Exception) {
                failedMessages++
                log.error(
                    "Failed to process inbound mail uid={} account={}",
                    mail.imapUid,
                    account.accountCode,
                    e
                )
            }
        }

        mailInboxCursorService.advance(
            accountCode = account.accountCode,
            currentUidValidity = fetch.uidValidity,
            fetchedUids = fetchedUids,
            handledUids = handledUids,
            oldStart = start,
            folder = folder
        )

        val bounceResult = if (folder == "INBOX" && !recoveryOnly)
            bounceCollectionService.collectBounces(account, start, fetch.uidValidity)
            else BounceCollectionResult(collected = 0, skippedDuplicate = 0)
        if (bounceResult.collected > 0) {
            log.info(
                "Collected {} bounces for account {} after auto-reply",
                bounceResult.collected,
                account.accountCode
            )
        }
        // I-2（03）：一次物理抓取后对组内每个逻辑账号各做一次硬退信率检查——共享邮箱里
        // 别名自己发出的信退到 owner 收件箱，别名的高退信率也必须报警，不能只查 owner。
        groupMembersOf(account).map { it.accountCode }.distinct().forEach { memberCode ->
            bounceRateMonitorService.checkAndWarn(memberCode)
        }

        if (failedMessages > 0) error("$failedMessages inbound messages failed; cursor retained before first failure")

        return AutoMailReplyBatchResult(
            fetched = fetch.mails.size,
            recorded = recorded,
            replied = replied,
            manualReview = manualReview,
            meetingInvitations = meetingInvitations,
            repliedExperts = repliedExperts
        )
    }

    /**
     * UID 回填（I-4）：alias 逻辑账号先解析为物理 owner 再登录 IMAP 取信，绝不使用
     * alias 自己的旧游标；每封信仍经 [processSingle] 的唯一入口（含收件人路由）。
     */
    fun processByUids(accountCode: String, uids: List<Long>): List<SinglePipelineResult> {
        val account = mailSenderAccountService.getAutoReceiveAccount(accountCode)
        val mailsByUid = mailReceiveService.fetchByUids(account, uids).associateBy { it.imapUid }
        return uids.map { uid ->
            val mail = mailsByUid[uid]
                ?: return@map SinglePipelineResult(
                    outcome = SinglePipelineOutcome.UNMATCHED_CONTACT,
                    recorded = false,
                    reason = "UID_NOT_FOUND:$uid"
                )
            processSingle(account, mail, skipImapAck = false, notifyGroups = false)
        }
    }

    /**
     * I-3（metadata 模式 DMARC）：把报表附件逐件登记为 purpose=DMARC 的源索引行并
     * 由 SYSTEM 请求入队（02 队列），不在检查线程等待下载/解析。任何一步失败都会
     * 抛出让调用方不确认该 UID（不 markSeen、游标不推进），下次检查重试收敛；
     * 已入队/已 STORED 的重复登记幂等返回，不新建任务。
     */
    private fun queueDmarcTransfers(
        account: MailSenderAccount,
        received: ReceivedMail,
        attachments: List<ReceivedMailAttachment>
    ) {
        for (attachment in attachments) {
            val source = attachment.source
                ?: error(
                    "metadata-mode DMARC attachment must carry a remote source descriptor " +
                        "(file=${attachment.fileName})"
                )
            val registration = attachmentTransferService.register(
                AttachmentTransferService.RegisterTransferRequest(
                    purpose = MailAttachmentTransfer.PURPOSE_DMARC,
                    accountCode = account.accountCode,
                    folder = source.folder,
                    uidValidity = source.uidValidity,
                    imapUid = source.uid,
                    partPath = source.partPath,
                    messageId = source.messageId,
                    fileName = attachment.fileName,
                    contentType = attachment.contentType,
                    encodedSize = source.encodedSize,
                    disposition = source.disposition
                )
            )
            val transferId = registration.transfer.id
                ?: error("registered DMARC transfer has no id")
            val queued = attachmentTransferService.enqueueTransferByIds(
                listOf(transferId),
                AttachmentTransferService.SYSTEM_REQUESTER
            )
            val item = queued.items.singleOrNull()
                ?: error("DMARC transfer enqueue produced no item for transferId=$transferId")
            if (item.errorCode != null) {
                error(
                    "DMARC transfer could not be queued for uid=${received.imapUid} " +
                        "part=${source.partPath}: ${item.errorCode}"
                )
            }
            log.info(
                "Queued DMARC report transfer id={} uid={} part={} file={}",
                transferId,
                received.imapUid,
                source.partPath,
                attachment.fileName
            )
        }
    }

    private fun saveMailRecord(
        account: MailSenderAccount,
        contactId: Long,
        received: ReceivedMail,
        cleanedBody: String
    ): MailRecord = mailRecordRepository.save(
        MailRecord(
            expertContactId = contactId,
            direction = "INBOUND",
            mailType = "REPLY",
            senderAccountCode = account.accountCode,
            triggeredBy = null,
            sourceInboundId = null,
            messageId = received.messageId,
            inReplyTo = received.inReplyTo,
            subject = received.subject,
            body = received.body,
            cleanedBody = cleanedBody,
            matchedQaRuleId = null,
            sendStatus = null,
            receivedAt = received.receivedAt,
            sentAt = null,
            createdAt = LocalDateTime.now()
        )
    )

    private fun applyPromotionAndStatus(
        contact: ExpertContact,
        receivedAt: LocalDateTime,
        inboundMailRecordId: Long,
        attachmentCount: Int
    ): ExpertContact {
        var promoted = contact
        promoted = automaticApplicationPromotionService.promoteByMaterialIfNeeded(
            promoted, receivedAt, inboundMailRecordId, attachmentCount
        )
        promoted = automaticApplicationPromotionService.promoteByReplyCountIfNeeded(
            promoted, receivedAt, inboundMailRecordId
        )
        return expertOperatorStatusService.updateAutomatically(promoted, OperatorStatus.REPLIED, "REPLY_RECEIVED")
    }

    private fun hasIntroductionInquiry(contactId: Long): Boolean =
        mailRecordRepository.existsByExpertContactIdAndDirectionAndMailType(
            expertContactId = contactId,
            direction = "OUTBOUND",
            mailType = "INTRODUCTION"
        )

    private fun hasMeetingInvitation(contactId: Long): Boolean =
        mailRecordRepository.existsByExpertContactIdAndDirectionAndMailType(
            expertContactId = contactId,
            direction = "OUTBOUND",
            mailType = "MEETING_INVITATION"
        )

    private fun blockedByUnsubscribe(
        contact: ExpertContact,
        received: ReceivedMail,
        recipient: String,
        scene: String
    ): Boolean {
        if (!emailSuppressionService.isSuppressed(recipient)) return false
        log.info("Recipient {} unsubscribed, skip auto send ({})", recipient, scene)
        markManualReview(
            contact = contact,
            received = received,
            status = ConversationStatus.MANUAL_HANDOFF,
            reason = "RECIPIENT_UNSUBSCRIBED",
            note = "Auto send skipped: recipient unsubscribed ($scene)"
        )
        return true
    }

    private fun captureUnsubscribeIfPresent(senderEmail: String, subject: String?, cleanedBody: String?) {
        val source = emailSuppressionService.detectUnsubscribeSource(subject, cleanedBody) ?: return
        emailSuppressionService.suppress(
            senderEmail,
            source,
            if (source == SuppressionSource.MAILTO) "mailto unsubscribe" else "inbound reply unsubscribe"
        )
    }

    private fun markManualReview(
        contact: ExpertContact,
        received: ReceivedMail,
        status: ConversationStatus,
        reason: String,
        note: String?
    ) {
        val contactId = contact.id ?: error("Expert contact id is required")
        createManualHandoffIfAbsent(contactId, reason, note)
        val updated = conversationStateService.transition(
            contact = contact,
            toStatus = status,
            reason = reason,
            source = "AUTO_REPLY"
        ) {
            it.copy(
                lastReplyAt = received.receivedAt,
                manualHandoffRequired = true,
                autoReplyEnabled = false,
                needsManualAttention = true
            )
        }
        if (updated.applicationIndexed) {
            expertIndexWriterService.syncApplicationStatus(updated, reason)
        }
    }

    private fun createManualHandoffIfAbsent(contactId: Long, reason: String, note: String?) {
        val existing = manualHandoffRepository
            .findFirstByExpertContactIdAndReasonAndHandoffStatusOrderByUpdatedAtDesc(contactId, reason, "PENDING")
        if (existing != null) {
            return
        }

        val now = LocalDateTime.now()
        manualHandoffRepository.save(
            ManualHandoff(
                expertContactId = contactId,
                reason = reason,
                handoffStatus = "PENDING",
                assignedTo = null,
                note = note?.take(2000),
                createdAt = now,
                updatedAt = now
            )
        )
    }

    private fun manualReviewStatus(@Suppress("UNUSED_PARAMETER") intentCode: InboundIntentCode): ConversationStatus =
        ConversationStatus.MANUAL_HANDOFF

    private fun manualReviewReason(intentCode: InboundIntentCode): String =
        when (intentCode) {
            InboundIntentCode.MEETING_TIME_PROVIDED,
            InboundIntentCode.MEETING_REQUESTED -> "CONFIRM_MEETING"

            InboundIntentCode.CV_ATTACHED,
            InboundIntentCode.DOCS_ATTACHED,
            InboundIntentCode.PASSPORT_UPDATED -> "REVIEW_DOCUMENT"

            InboundIntentCode.ASK_FUNDING,
            InboundIntentCode.ASK_CONFIDENTIALITY -> "HANDLE_RISKY_QUESTION"

            else -> "REVIEW_INBOUND_INTENT_${intentCode.name}"
        }

    private fun manualReviewNote(
        received: ReceivedMail,
        cleanedBody: String,
        intent: InboundIntentClassification,
        savedDocumentCount: Int
    ): String =
        listOf(
            "Intent: ${intent.intentCode.name}",
            "Confidence: ${intent.confidence}",
            "Matched keywords: ${intent.matchedKeywords.joinToString(",").ifBlank { "-" }}",
            "Saved documents: $savedDocumentCount",
            "Subject: ${received.subject.orEmpty()}",
            "",
            cleanedBody
        ).joinToString("\n").take(2000)

    private fun effectiveIntent(
        classified: InboundIntentClassification,
        attachments: List<ReceivedMailAttachment>
    ): InboundIntentClassification {
        if (attachments.isEmpty() || classified.intentCode != InboundIntentCode.UNKNOWN) {
            return classified
        }
        val attachmentIntent = mailAttachmentService.inferPrimaryIntentFromAttachments(attachments)
            ?: return classified
        return InboundIntentClassification(
            intentCode = attachmentIntent,
            confidence = 80,
            matchedKeywords = attachments.map { it.fileName },
            autoAction = AutoIntentAction.MANUAL_REVIEW
        )
    }

    private fun sendMeetingInvitation(
        account: MailSenderAccount,
        contact: ExpertContact,
        contactId: Long,
        received: ReceivedMail,
        sourceInboundId: Long
    ): MailRecord {
        val variantSeed = MailComposeTemplateService.variantSeedFor(contact.orcidId, contact.expertEmail)
        val rendered = mailComposeTemplateService.renderByCode(
            templateCode = "MEETING_INVITATION",
            variables = mailVariableService.buildVariables(account, mailVariableService.resolveExpertProfileFor(contact), contact.expertEmail, contact = contact) + mailTemplateVariables(account),
            variantSeed = variantSeed
        )
        val mail = ComposedMail(
            to = received.from,
            subject = rendered.subject.ifBlank { "Re: ${received.subject.orEmpty()}".trim() },
            body = rendered.body,
            messageId = OutboundMessageIdFactory.newId("meeting-invitation", contact.orcidId, account.senderEmail),
            isReply = true
        )
        val delivered = mailDeliveryService.send(account, mail.copy(expertContactId = contactId))
        val now = LocalDateTime.now()
        val saved = mailRecordRepository.save(
            MailRecord(
                expertContactId = contactId,
                direction = "OUTBOUND",
                mailType = "MEETING_INVITATION",
                senderAccountCode = account.accountCode,
                triggeredBy = TriggeredBy.SYSTEM,
                sourceInboundId = sourceInboundId,
                messageId = delivered.messageId,
                inReplyTo = received.messageId,
                subject = mail.subject,
                body = mail.body,
                cleanedBody = null,
                matchedQaRuleId = null,
                sendStatus = delivered.status,
                receivedAt = null,
                sentAt = now,
                createdAt = now
            )
        )
        return saved
    }

    private fun mailTemplateVariables(account: MailSenderAccount): Map<String, String> =
        mapOf(
            "senderEmail" to account.senderEmail,
            "senderName" to account.senderName,
            "senderTitle" to account.senderTitle.orEmpty(),
            "teamName" to account.teamName.orEmpty(),
            "countryName" to account.countryName.orEmpty(),
            "senderDisplayName" to account.senderDisplayName.orEmpty()
        )

    /**
     * 确认入口：事务内保存 processing 行（markSeen 不在本方法内——由 processSingle
     * 在事务成功提交后的单一确认点执行）。bridgeMetadata=true（已匹配分支）时在
     * 同一事务内把本信已登记的 metadata 附件 transfer 行桥接 processing.id（I-2：
     * 缺任一 metadata 附件登记即抛错，本信不能被确认；旧 content 附件由旧路径落库、
     * 由 MailAttachmentService.bridgeInboundProcessing 跳过，不要求 transfer 行）；
     * 未匹配/无首信/来源存疑分支先 false 建行，附件随后以 processing 为 owner
     * 直接登记。
     */
    private fun confirmManualReview(
        account: MailSenderAccount,
        received: ReceivedMail,
        expertContactId: Long?,
        reason: String,
        reasonType: String? = "UNCLEAR_INTENT",
        bridgeMetadata: Boolean = true
    ): InboundMailProcessing =
        confirmProcessed(account, received, expertContactId, "MANUAL_REVIEW", reason, reasonType, bridgeMetadata)

    private fun confirmManualReviewWithBody(
        account: MailSenderAccount,
        received: ReceivedMail,
        expertContactId: Long?,
        reason: String,
        reasonType: String?,
        cleanedBody: String,
        bridgeMetadata: Boolean = true
    ): InboundMailProcessing {
        val now = LocalDateTime.now()
        val saved = inboundMailProcessingRepository.save(
            InboundMailProcessing(
                senderAccountCode = account.accountCode,
                // 真实抓取来源优先；兼容旧 INBOX 调用才回退到逻辑账号的转发组主邮箱。
                mailboxOwnerCode = received.sourceAccountCode ?: mailSenderAccountService.resolveInboundOwner(account).accountCode,
                folder = received.folder,
                uidValidity = received.uidValidity,
                imapUid = received.imapUid,
                messageId = received.messageId,
                inReplyTo = received.inReplyTo,
                fromEmail = received.from,
                subject = received.subject,
                body = received.body,
                cleanedBody = cleanedBody,
                receivedAt = received.receivedAt,
                processStatus = "MANUAL_REVIEW",
                processReason = reason,
                reasonType = reasonType,
                expertContactId = expertContactId,
                pendingOwnerUsername = allocatePendingOwner(expertContactId),
                createdAt = now,
                updatedAt = now
            )
        )
        applyAutoTags(saved, cleanedBody, received.body)
        val savedId = saved.id ?: error("Inbound mail processing id is required")
        if (bridgeMetadata) {
            mailAttachmentService.bridgeInboundProcessing(savedId, received.attachments)
        }
        return saved
    }

    private fun applyAutoTags(
        saved: InboundMailProcessing,
        cleanedBody: String?,
        fallbackBody: String?
    ) {
        runCatching {
            val tagBody = cleanedBody ?: saved.body ?: fallbackBody
            if (!tagBody.isNullOrBlank()) {
                saved.id?.let { inboundMailTagService.autoApplyQaTags(it, tagBody) }
            }
        }.onFailure { log.warn("auto tag failed for inbound ${saved.id}", it) }
    }

    private fun confirmProcessed(
        account: MailSenderAccount,
        received: ReceivedMail,
        expertContactId: Long?,
        status: String,
        reason: String,
        reasonType: String? = null,
        bridgeMetadata: Boolean = true,
        body: String? = null,
        cleanedBody: String? = null
    ): InboundMailProcessing {
        val now = LocalDateTime.now()
        val saved = inboundMailProcessingRepository.save(
            InboundMailProcessing(
                senderAccountCode = account.accountCode,
                // I-3：同 confirmManualReviewWithBody —— 新行必须带物理 owner 键。
                mailboxOwnerCode = received.sourceAccountCode ?: mailSenderAccountService.resolveInboundOwner(account).accountCode,
                folder = received.folder,
                uidValidity = received.uidValidity,
                imapUid = received.imapUid,
                messageId = received.messageId,
                inReplyTo = received.inReplyTo,
                fromEmail = received.from,
                subject = received.subject,
                body = body ?: received.body,
                cleanedBody = cleanedBody,
                receivedAt = received.receivedAt,
                processStatus = status,
                processReason = reason,
                reasonType = reasonType,
                expertContactId = expertContactId,
                pendingOwnerUsername = allocatePendingOwner(expertContactId),
                createdAt = now,
                updatedAt = now
            )
        )
        applyAutoTags(saved, cleanedBody, body ?: received.body)
        val savedId = saved.id ?: error("Inbound mail processing id is required")
        if (bridgeMetadata) {
            mailAttachmentService.bridgeInboundProcessing(savedId, received.attachments)
        }
        return saved
    }

    /** processSingleCore already holds this contact lock before either sink or any other write. */
    private fun allocatePendingOwner(contactId: Long?): String {
        if (contactId == null) return "admin"
        return if (inboundMailProcessingRepository.currentPendingAccessLevel(contactId) == "FULL") {
            "user1"
        } else {
            "admin"
        }
    }

    // ------------------------------------------------------------------
    // 04 新增路由辅助
    // ------------------------------------------------------------------

    /** I-2 路由结果：唯一逻辑账号，或不可判定的显式人工兜底。 */
    private sealed interface RecipientRouting {
        data class Resolved(val account: MailSenderAccount) : RecipientRouting
        object Unresolved : RecipientRouting
    }

    /**
     * I-2：共享组内按原始顶层 `To`/`Cc` 精确匹配（大小写无关）组成员 `sender_email`，
     * 恰好命中一个成员即用它；命中 0 个或多个时，仅当 `In-Reply-To` 唯一命中本组一条
     * `direction='OUTBOUND'` 记录时按其 `sender_account_code` 路由；仍不能唯一判定
     * （BCC、缺头、错误头、重复地址冲突）即 [RecipientRouting.Unresolved]。
     * 组内只有 owner 一个成员时直接沿用独立账号旧路由。
     */
    private fun resolveRecipientRouting(
        owner: MailSenderAccount,
        received: ReceivedMail,
        groupMembers: List<MailSenderAccount>
    ): RecipientRouting {
        if (groupMembers.size <= 1) {
            return RecipientRouting.Resolved(owner)
        }
        val matched = groupMembers.filter { member ->
            val memberEmail = member.senderEmail.trim()
            memberEmail.isNotEmpty() &&
                received.recipientAddresses.any { it.equals(memberEmail, ignoreCase = true) }
        }
        if (matched.size == 1) {
            return RecipientRouting.Resolved(matched.single())
        }
        val inReplyTo = received.inReplyTo?.trim()?.takeIf { it.isNotEmpty() }
            ?: return RecipientRouting.Unresolved
        val memberCodes = groupMembers.map { it.accountCode }.toSet()
        // 只读候选：OUTBOUND-only、返回列表；0 条或多条都不能唯一归属（绝不取第一条）。
        val candidates = MessageIdNormalizer.candidatesFor(inReplyTo)
            .flatMap { mailRecordRepository.findOutboundCandidatesByMessageId(it) }
            .distinctBy { it.id }
            .filter { record -> record.senderAccountCode?.let { it in memberCodes } == true }
        if (candidates.size != 1) {
            return RecipientRouting.Unresolved
        }
        val logicalCode = candidates.single().senderAccountCode
        val logical = groupMembers.firstOrNull { it.accountCode == logicalCode }
            ?: return RecipientRouting.Unresolved
        return RecipientRouting.Resolved(logical)
    }

    /**
     * 外部非专家直连会话的 Cc 回信归属：当发件人未命中主邮箱/别名时，若 In-Reply-To 唯一命中
     * 一封外部会话出站邮件且发件人在该邮件的 cc_recipients 中，归集到原外部会话（因 autoReplyEnabled=false，
     * 恒进人工待处理，绝不触发自动回复，也不影响学术专家线程）。
     */
    private fun resolveExternalCcReplyContact(received: ReceivedMail): ExpertContact? {
        val from = received.from.trim().lowercase()
        val inReplyTo = received.inReplyTo?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (from.isEmpty()) return null
        val matched = MessageIdNormalizer.candidatesFor(inReplyTo)
            .flatMap { mailRecordRepository.findOutboundCandidatesByMessageId(it) }
            .distinctBy { it.id }
            .filter { from in CcRecipientsCodec.parseOrEmpty(it.ccRecipients) }
        val contactIds = matched.map { it.expertContactId }.distinct()
        if (contactIds.size != 1) return null
        val candidate = expertContactRepository.findById(contactIds.single()).orElse(null) ?: return null
        return candidate.takeIf { ExternalMailContactService.isExternalContact(it) }
    }

    /**
     * I-2：收件人无法唯一判定 —— 以 owner 归属只建一条 `MANUAL_REVIEW/RECIPIENT_UNRESOLVED`
     * （含 processing-owner 附件登记），零 SMTP、零专家状态迁移、不挂任何专家。
     */
    private fun unresolvedRecipientReview(
        owner: MailSenderAccount,
        received: ReceivedMail
    ): SinglePipelineResult {
        val cleanedBody = mailBodyCleaner.clean(received.body)
        val processing = confirmManualReviewWithBody(
            account = owner,
            received = received,
            expertContactId = null,
            reason = RECIPIENT_UNRESOLVED_REASON,
            reasonType = RECIPIENT_UNRESOLVED_REASON,
            cleanedBody = cleanedBody,
            bridgeMetadata = false
        )
        val processingId = processing.id ?: error("Inbound mail processing id is required")
        registerProcessingOwnerMaterials(processingId, received, expertContactId = null)
        return SinglePipelineResult(
            outcome = SinglePipelineOutcome.RECIPIENT_UNRESOLVED,
            recorded = true,
            reason = RECIPIENT_UNRESOLVED_REASON
        )
    }

    /** 人工专属路由（正文截断/历史 0 代际无法核验）：建 processing 后以 processing
     *  owner 登记附件（已知专家同时建 ExpertDocument）；不触发自动回复/状态迁移。 */
    private fun reviewManualOnly(
        account: MailSenderAccount,
        received: ReceivedMail,
        expertContactId: Long?,
        reason: String,
        outcome: SinglePipelineOutcome
    ): SinglePipelineResult {
        val cleanedBody = mailBodyCleaner.clean(received.body)
        val processing = confirmManualReviewWithBody(
            account = account,
            received = received,
            expertContactId = expertContactId,
            reason = reason,
            reasonType = null,
            cleanedBody = cleanedBody,
            bridgeMetadata = false
        )
        val processingId = processing.id ?: error("Inbound mail processing id is required")
        registerProcessingOwnerMaterials(processingId, received, expertContactId)
        return SinglePipelineResult(
            outcome = outcome,
            recorded = true,
            expertContactId = expertContactId,
            reason = reason
        )
    }

    /** processing-owner 附件登记（metadata 直接建 transfer 行并携带本 processing id）。 */
    private fun registerProcessingOwnerMaterials(
        inboundProcessingId: Long,
        received: ReceivedMail,
        expertContactId: Long?
    ) {
        mailAttachmentService.saveUnmatchedAttachments(
            inboundProcessingId = inboundProcessingId,
            attachments = received.attachments,
            expertContactId = expertContactId
        )
    }

    /**
     * I-1 代际认领：仅当旧行非空 Message-ID 且与来信相同、from 相同、receivedAt
     * 秒级相同，才认为同 account/uid 的历史 0 代际行覆盖当前来信。
     */
    private fun sameMessageGeneration(
        legacy: InboundMailProcessing,
        received: ReceivedMail
    ): Boolean {
        val legacyMessageId = legacy.messageId
        if (legacyMessageId == null || received.messageId == null || legacyMessageId != received.messageId) {
            return false
        }
        if (legacy.fromEmail != received.from) {
            return false
        }
        val second = java.time.temporal.ChronoUnit.SECONDS
        return legacy.receivedAt.truncatedTo(second) == received.receivedAt.truncatedTo(second)
    }
}

/** I-2：收件人无法唯一判定时的人工兜底原因（process_reason / reason_type 同值）。 */
private const val RECIPIENT_UNRESOLVED_REASON = "RECIPIENT_UNRESOLVED"

enum class SinglePipelineOutcome {
    RECOVERED_MAIL,
    DUPLICATE_IMAP_UID,
    DUPLICATE_INBOUND_MESSAGE,
    UNMATCHED_CONTACT,
    INTRODUCTION_NOT_SENT,
    GLOBAL_AUTO_REPLY_DISABLED,
    AUTO_REPLY_DISABLED,
    MANUAL_HANDOFF_STATUS,
    QA_REPLIED,
    QA_NO_MATCH,
    MEETING_INVITED,
    MEETING_ALREADY_SENT,
    MANUAL_REVIEW_BY_INTENT,
    CLOSED_BY_INTENT,
    /** 历史 0 代际行且同 UID 无法核验 → MANUAL_REVIEW/LEGACY_UID_UNVERIFIABLE。 */
    LEGACY_UID_UNVERIFIABLE,
    /** 正文被有界截断（03）→ MANUAL_REVIEW/BODY_TRUNCATED，禁自动回复。 */
    BODY_TRUNCATED,
    /** I-2：收件人无法唯一判定 → 仅一条 MANUAL_REVIEW/RECIPIENT_UNRESOLVED（owner 归属）。 */
    RECIPIENT_UNRESOLVED,
    /** I-3/I-4（03）：同物理组自检探针在业务事务前被忽略，不落任何业务表。 */
    SELF_CHECK_IGNORED,
    /**
     * I-1/I-3/I-4：首封资格成立且命中自动回复规则的来信已由 MANUAL_REVIEW 调为
     * PROCESSED/AUTO_RESPONSE；刻意不属于 [MANUAL_REVIEW_OUTCOMES]（批量待处理计数）。
     */
    AUTO_RESPONSE_PENDING_EXCLUDED
}

data class SinglePipelineResult(
    val outcome: SinglePipelineOutcome,
    val recorded: Boolean = false,
    val expertContactId: Long? = null,
    val inboundMailRecordId: Long? = null,
    val outboundMailRecordId: Long? = null,
    val intentCode: InboundIntentCode? = null,
    val autoAction: AutoIntentAction? = null,
    val matchedKeywords: List<String> = emptyList(),
    val newStatus: String? = null,
    val previousStatus: String? = null,
    val manualHandoffId: Long? = null,
    val meetingScheduleId: Long? = null,
    val reason: String? = null,
    val replySendStatus: String? = null
) {
    companion object {
        fun duplicate(imapUid: Long) = SinglePipelineResult(
            outcome = SinglePipelineOutcome.DUPLICATE_IMAP_UID,
            recorded = false, expertContactId = null, inboundMailRecordId = null,
            outboundMailRecordId = null, intentCode = null, autoAction = null,
            matchedKeywords = emptyList(), newStatus = null, previousStatus = null,
            manualHandoffId = null, meetingScheduleId = null,
            reason = "DUPLICATE_IMAP_UID:$imapUid", replySendStatus = null
        )
    }
}

val MANUAL_REVIEW_OUTCOMES = setOf(
    SinglePipelineOutcome.RECOVERED_MAIL,
    SinglePipelineOutcome.UNMATCHED_CONTACT,
    SinglePipelineOutcome.INTRODUCTION_NOT_SENT,
    SinglePipelineOutcome.GLOBAL_AUTO_REPLY_DISABLED,
    SinglePipelineOutcome.AUTO_REPLY_DISABLED,
    SinglePipelineOutcome.MANUAL_HANDOFF_STATUS,
    SinglePipelineOutcome.MANUAL_REVIEW_BY_INTENT,
    SinglePipelineOutcome.QA_NO_MATCH,
    SinglePipelineOutcome.CLOSED_BY_INTENT,
    SinglePipelineOutcome.MEETING_ALREADY_SENT,
    SinglePipelineOutcome.LEGACY_UID_UNVERIFIABLE,
    SinglePipelineOutcome.BODY_TRUNCATED,
    SinglePipelineOutcome.RECIPIENT_UNRESOLVED
)

data class RepliedExpertInfo(
    val expertContactId: Long?,
    val expertEmail: String?,
    val expertName: String?,
    val outcome: String
)

data class AutoMailReplyBatchResult(
    val fetched: Int,
    val recorded: Int,
    val replied: Int,
    val manualReview: Int,
    val meetingInvitations: Int = 0,
    val repliedExperts: List<RepliedExpertInfo> = emptyList()
)
