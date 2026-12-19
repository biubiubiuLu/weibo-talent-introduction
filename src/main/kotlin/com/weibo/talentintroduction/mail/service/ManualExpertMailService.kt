package com.weibo.talentintroduction.mail.service

import com.weibo.talentintroduction.campaign.domain.ExpertContact
import com.weibo.talentintroduction.campaign.domain.OperatorStatus
import com.weibo.talentintroduction.campaign.domain.RecipientScope
import com.weibo.talentintroduction.campaign.repository.ExpertContactRepository
import com.weibo.talentintroduction.campaign.service.BatchRecipientSelectionService
import com.weibo.talentintroduction.campaign.service.ConversationStateService
import com.weibo.talentintroduction.campaign.service.DiscoveryPersonOutreachGuardService
import com.weibo.talentintroduction.campaign.service.ExpertOperatorStatusService
import com.weibo.talentintroduction.campaign.service.OutreachAttemptIdentity
import com.weibo.talentintroduction.campaign.service.OutreachClaimOutcome
import com.weibo.talentintroduction.campaign.service.OutreachGuardTicket
import com.weibo.talentintroduction.campaign.service.OutreachReserveOutcome
import com.weibo.talentintroduction.common.domain.ConversationStatus
import com.weibo.talentintroduction.discovery.service.DiscoveryPersonFeatureGate
import com.weibo.talentintroduction.mail.domain.MailRecord
import com.weibo.talentintroduction.mail.domain.MailRecordQaRule
import com.weibo.talentintroduction.mail.domain.MailSenderAccount
import com.weibo.talentintroduction.mail.domain.SmtpErrorCategory
import com.weibo.talentintroduction.mail.domain.TriggeredBy
import com.weibo.talentintroduction.mail.repository.MailRecordQaRuleRepository
import com.weibo.talentintroduction.mail.repository.MailRecordRepository
import com.weibo.talentintroduction.mail.repository.MailSenderAccountRepository
import com.weibo.talentintroduction.template.service.ComposeTemplateSnapshot
import com.weibo.talentintroduction.template.service.MailComposeTemplateService
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDateTime
import java.util.UUID

@Service
class ManualExpertMailService(
    private val expertContactRepository: ExpertContactRepository,
    private val mailRecordRepository: MailRecordRepository,
    private val mailRecordQaRuleRepository: MailRecordQaRuleRepository,
    private val mailSenderAccountService: MailSenderAccountService,
    private val mailSenderAccountRepository: MailSenderAccountRepository,
    private val mailDeliveryService: MailDeliveryService,
    private val mailComposeTemplateService: MailComposeTemplateService,
    private val mailContentService: MailContentService,
    private val conversationStateService: ConversationStateService,
    private val senderAccountBindingService: SenderAccountBindingService,
    private val expertOperatorStatusService: ExpertOperatorStatusService,
    private val personalizationGateService: PersonalizationGateService = PersonalizationGateService(),
    private val mailVariableService: MailVariableService? = null,
    /** 09 (I-1/I-2/I-3): 人物级首发原子门禁 —— 仅实际 INTRODUCTION 且 discovered 时启用。 */
    private val outreachGuardService: DiscoveryPersonOutreachGuardService? = null,
    /**
     * V-1（master I-8/发布段、04 开关）：人物能力总开关。默认关闭时必须保持本轮引入前的
     * 旧发送行为 —— 只有**已存在人物映射/保护**的目标才继续走 guard（保护不可被开关撤销）。
     */
    private val discoveryPersonFeatureGate: DiscoveryPersonFeatureGate = DiscoveryPersonFeatureGate()
) {
    fun listSendOptions(): List<ManualMailOption> {
        return mailComposeTemplateService.listEnabled()
            .filter { it.mailType != MeetingConfirmationDomain.MANUAL_MEETING_CONFIRMATION }
            .map { template ->
                ManualMailOption(
                    optionType = ManualMailOptionType.COMPOSE_TEMPLATE.name,
                    optionValue = template.id?.toString() ?: "",
                    optionName = template.templateName,
                    subject = template.subject,
                    description = "邮件模板",
                    templateCode = template.templateCode,
                    mailType = template.mailType
                )
            }
    }

    @Transactional
    fun sendManualMail(
        contactId: Long,
        command: ManualMailSendCommand,
        /**
         * I-5: 内部批量调用策略参数。默认 true 保持人工单发/旧调用逐字不变；
         * 材料提醒批量按其快照模板门禁开关显式传入。不是前端"跳过所有限制"开关。
         */
        enforcePersonalizationGate: Boolean = true
    ): ManualMailSendResult =
        sendManualMailInternal(contactId, command, enforcePersonalizationGate, templateSnapshot = null)

    /**
     * A3 (I-4): 材料提醒批量使用**本次内存模板内容快照**渲染 —— 运行中模板被改写不会与
     * 已冻结内容混用。除渲染来源外与 [sendManualMail] 完全同路径。
     */
    @Transactional
    fun sendManualMailFromSnapshot(
        contactId: Long,
        command: ManualMailSendCommand,
        enforcePersonalizationGate: Boolean,
        templateSnapshot: ComposeTemplateSnapshot
    ): ManualMailSendResult =
        sendManualMailInternal(contactId, command, enforcePersonalizationGate, templateSnapshot)

    private fun sendManualMailInternal(
        contactId: Long,
        command: ManualMailSendCommand,
        enforcePersonalizationGate: Boolean,
        templateSnapshot: ComposeTemplateSnapshot?
    ): ManualMailSendResult {
        val contact = expertContactRepository.findById(contactId)
            .orElseThrow { error("Expert contact not found: $contactId") }
        check(contact.archivedAt == null) { "专家已归档" }
        require(contact.expertEmail.isNotBlank()) { "Expert email is required" }

        val account = resolveAccount(contact, command.senderAccountCode)
        val composed = compose(contact, account, command, enforcePersonalizationGate, templateSnapshot)
        personalizationGateService.requireNoPlaceholderResidue(
            composed.mail.subject,
            composed.mail.text,
            composed.mail.body
        )

        // 09 (I-1/I-2/I-3): 仅对**实际** INTRODUCTION 且目标为 discovered 的介绍邮件启用人物级首发门禁；
        // 非 INTRODUCTION / 非 discovered / 无法解析画像时保持原路径逐字不变。
        val guardTicket = reserveAndClaimIntroductionGuard(contact, composed.mailType)

        val delivered = mailDeliveryService.send(account, composed.mail.copy(expertContactId = contact.id))
        if (guardTicket != null) {
            if (delivered.status == "SENT") {
                outreachGuardService?.markSent(guardTicket, delivered.messageId, null)
            } else if (delivered.smtpResponseCode != null &&
                delivered.errorCategory != SmtpErrorCategory.SUCCESS
            ) {
                // V-8（09 I-2）：SMTP 明确拒绝（4xx/5xx，非 SUCCESS 分类）→ 证明未接受，安全重试（绑定原地址）。
                outreachGuardService?.markSafeRetry(guardTicket)
            } else {
                // 250/SUCCESS（服务端已接受、之后连接中断）或无响应码（网络/认证等）→ 结果不明，不可自动重发。
                outreachGuardService?.markUnknown(guardTicket)
            }
        }
        val now = LocalDateTime.now()

        val saved = mailRecordRepository.save(
            MailRecord(
                expertContactId = contactId,
                direction = "OUTBOUND",
                mailType = composed.mailType,
                senderAccountCode = account.accountCode,
                triggeredBy = TriggeredBy.OPERATOR,
                sourceInboundId = command.sourceInboundId,
                messageId = delivered.messageId,
                inReplyTo = composed.mail.inReplyTo,
                subject = composed.mail.subject,
                body = composed.mail.body,
                matchedQaRuleId = composed.matchedQaRuleId,
                sendStatus = delivered.status,
                receivedAt = null,
                sentAt = now,
                createdAt = now,
                errorSummary = delivered.errorDetail?.take(1000),
                openTrackingId = delivered.openTrackingId.takeIf { delivered.status == "SENT" }
            )
        )

        if (composed.qaRuleIds.isNotEmpty()) {
            val mailRecordId = saved.id ?: error("Mail record id is required")
            composed.qaRuleIds.forEachIndexed { ordinal, qaRuleId ->
                mailRecordQaRuleRepository.save(
                    MailRecordQaRule(
                        mailRecordId = mailRecordId,
                        qaRuleId = qaRuleId,
                        ordinal = ordinal
                    )
                )
            }
        }

        mailSenderAccountRepository.save(account.copy(lastSentAt = now))

        val transitioned = conversationStateService.transition(
            contact = contact,
            toStatus = nextStatus(contact.currentStatus, composed.mailType),
            reason = "MANUAL_MAIL_${composed.mailType}",
            source = "MANUAL_MAIL",
            now = now
        ) {
            it.copy(
                lastMailAt = now,
            )
        }

        // I-3/I-4: 唯一自动写入口收敛 —— transition 之后调用（顺序不可颠倒），
        // 用 transition 返回值（已含最新 lastMailAt）；白名单外 mailType 零调用。
        operatorStatusFor(composed.mailType)?.let { target ->
            expertOperatorStatusService.updateAutomatically(
                transitioned,
                target,
                "MANUAL_MAIL_${composed.mailType}"
            )
        }

        return ManualMailSendResult(
            contactId = contactId,
            senderAccountCode = account.accountCode,
            mailType = composed.mailType,
            subject = composed.mail.subject,
            sendStatus = delivered.status,
            messageId = delivered.messageId
        )
    }

    /**
     * 09 (I-1/I-2/I-3): 详情手动发送的介绍邮件首发门禁。仅当 guard 已注入、实际 mailType=INTRODUCTION
     * 且目标适用（V-1：总开关开启，或该 docId 已登记到人物）时启用：占位 → 发送前 CAS SENDING。
     * 未获许可抛 IllegalStateException（外发事务回滚，绝不调用 SMTP）。
     * 已知人物画像不可读时 fail-closed —— 绝不退化为无 guard 的普通邮件；非人物 / 非 INTRODUCTION
     * 返回 null（保持原路径逐字不变）。
     */
    private fun reserveAndClaimIntroductionGuard(contact: ExpertContact, mailType: String): OutreachGuardTicket? {
        val guard = outreachGuardService ?: return null
        if (mailType != "INTRODUCTION") return null
        val recipient = contact.expertEmail
        val profile = mailVariableService?.resolveExpertProfileFor(contact)
        if (profile == null) {
            // 画像不可读：已知人物必须 fail-closed；未登记人物的普通联系人保持原路径。
            val docId = contact.orcidId.takeIf { it.isNotBlank() }
            if (docId != null && guard.isKnownPerson(docId)) {
                throw IllegalStateException("人物画像不可读，首发保护拒绝发送（contactId=${contact.id}）")
            }
            return null
        }
        if (!RecipientScope.isDiscoveryOutreach(profile)) return null
        val docId = BatchRecipientSelectionService.docIdOf(profile)
        // V-1：总开关关闭且该目标无人物映射/保护 → 逐字保持旧路径（不调 guard、不写 guard 状态）。
        if (!discoveryPersonFeatureGate.enabled && !guard.isKnownPerson(docId)) return null
        // V-26：本次发送对象就是自己的 contact 行（建行即固化绑定），历史复核不得把它当旧历史。
        val attempt = OutreachAttemptIdentity(contactId = contact.id)
        val ticket = when (val outcome = guard.reserveIntroduction(docId, recipient, profile, attempt)) {
            is OutreachReserveOutcome.Granted -> outcome.ticket
            is OutreachReserveOutcome.Denied -> throw IllegalStateException(
                "人物级首发保护拒绝发送：${outcome.code}（contactId=${contact.id}）"
            )
        }
        return when (val claim = guard.claimSending(ticket, profile, recipient, attempt)) {
            is OutreachClaimOutcome.Claimed -> ticket
            is OutreachClaimOutcome.Denied -> {
                // 未取得交付权 = 未调用 SMTP，证明未交付 → 允许原址安全重试，绝不留 RESERVED 占位。
                guard.markSafeRetry(ticket)
                throw IllegalStateException("首发交付权未取得：${claim.code}（contactId=${contact.id}）")
            }
        }
    }

    fun sendBatchMail(contactIds: List<Long>, command: ManualMailSendCommand): BatchMailSendResult {
        var success = 0
        var failed = 0
        val errors = mutableListOf<String>()
        contactIds.forEach { contactId ->
            try {
                sendManualMail(contactId, command)
                success += 1
            } catch (ex: Exception) {
                failed += 1
                errors.add("contactId=$contactId: ${ex.message ?: ex.javaClass.simpleName}")
            }
        }
        return BatchMailSendResult(
            total = contactIds.size,
            success = success,
            failed = failed,
            errors = errors
        )
    }

    private fun resolveAccount(contact: ExpertContact, requestedCode: String?): MailSenderAccount {
        val contactId = contact.id ?: error("Expert contact id is required")
        val requested = requestedCode?.takeIf { it.isNotBlank() }
        val bound = contact.boundSenderAccountCode?.takeIf { it.isNotBlank() }

        // I-3: 显式指定必须与绑定一致
        if (requested != null && bound != null && requested != bound) {
            throw IllegalArgumentException(
                "发件账号与专家绑定不一致：请求 $requested，绑定 $bound（contactId=$contactId）"
            )
        }
        // I-1: 有绑定一律走绑定解析（含 enabled 门禁）
        if (bound != null) {
            return senderAccountBindingService.resolveForSend(contact, manual = true)
        }
        // 无绑定兜底：显式 code 优先，否则选号；两者都要补写绑定（IP-1）
        val account = requested
            ?.let(mailSenderAccountService::getManualSendAccount)
            ?: mailSenderAccountService.selectAccountForManualSending()
        senderAccountBindingService.bindIfAbsent(contactId, account.accountCode, LocalDateTime.now())
        return account
    }

    private fun compose(
        contact: ExpertContact,
        account: MailSenderAccount,
        command: ManualMailSendCommand,
        enforcePersonalizationGate: Boolean,
        templateSnapshot: ComposeTemplateSnapshot?
    ): ManualComposedMail {
        val optionType = try {
            ManualMailOptionType.valueOf(command.optionType.uppercase())
        } catch (ex: IllegalArgumentException) {
            throw IllegalArgumentException("Unsupported manual mail option type: ${command.optionType}")
        }
        return when (optionType) {
            ManualMailOptionType.COMPOSE_TEMPLATE -> composeComposeTemplate(
                contact,
                account,
                command.optionValue.toLong(),
                command.allowSuppressed,
                command.sourceInboundId != null,
                enforcePersonalizationGate,
                templateSnapshot
            )
        }
    }

    private fun composeComposeTemplate(
        contact: ExpertContact,
        account: MailSenderAccount,
        templateId: Long,
        allowSuppressed: Boolean,
        hasSourceInbound: Boolean,
        enforcePersonalizationGate: Boolean,
        templateSnapshot: ComposeTemplateSnapshot?
    ): ManualComposedMail {
        val template = mailComposeTemplateService.getById(templateId)
        // 专用会议模板只经会议弹窗确认流程；普通单发列表已过滤，直接按 id
        // 提交必须在 SMTP 之前服务端拒绝（花括号正文不进通用变量渲染）。
        if (template.mailType == MeetingConfirmationDomain.MANUAL_MEETING_CONFIRMATION) {
            throw IllegalArgumentException("会议确认专用模板不能通过普通单发发送: $templateId")
        }
        require(template.enabled) { "Compose template is disabled: $templateId" }

        val variableService = mailVariableService
        val variables = if (variableService != null) {
            val expert = variableService.resolveExpertProfileFor(contact)
            variableService.buildVariables(
                account, expert, contact.expertEmail, previewFallbacks = false, contact = contact
            )
        } else {
            // Test-only fallback for the legacy 9-arg constructor (no MailVariableService
            // wired). Production always injects the bean via Spring; this branch mirrors
            // the pre-gate behavior so pre-existing tests keep their observable contract.
            senderVariables(account) + MailVariableService.EXPERT_KEYS.associateWith { "" }
        }
        val variantSeed = MailComposeTemplateService.variantSeedFor(contact.orcidId, contact.expertEmail)
        val rendered = if (templateSnapshot != null && templateSnapshot.templateId == templateId) {
            templateSnapshot.render(variables, variantSeed)
        } else {
            mailComposeTemplateService.render(templateId, variables, variantSeed)
        }
        require(rendered.body.isNotBlank()) {
            "邮件模板正文为空：所有内容块均不可用，请检查模板配置"
        }

        if (enforcePersonalizationGate) {
            val requiredKeys = (mailComposeTemplateService.effectiveRequiredKeys(templateId) ?: emptyList())
            val rawTexts = rendered.rawTexts.ifEmpty { listOf(template.subject) }
            val gate = personalizationGateService.evaluate(rawTexts, variables, requiredKeys)
            if (gate.blocked) {
                throw PersonalizationGateException(gate.missingKeys)
            }
        }

        val isMaterialReminder = (rendered.mailType ?: "COMPOSE_TEMPLATE") == "MATERIAL_REMINDER"
        val anchor = if (isMaterialReminder) {
            contact.id?.let { mailRecordRepository.findLatestInboundByExpertContactId(it) }
        } else null
        val anchorMessageId = anchor?.messageId
            ?.trim()
            ?.takeIf { it.isNotBlank() && it.length <= 255 }        // I-1 长度守卫
        val threadSubject = if (anchorMessageId != null) {
            buildReplySubject(anchor?.subject, rendered.subject)     // I-2
        } else rendered.subject
        val references = if (anchorMessageId != null) {
            listOfNotNull(anchor?.inReplyTo?.trim()?.takeIf { it.isNotBlank() }, anchorMessageId)
                .joinToString(" ")
        } else null

        val senderDomain = account.senderEmail.substringAfter("@")
        // I-1: rendered.body 是已完成变量替换的纯文本单源。text/plain 逐字使用它，
        // text/html 必须由 plainTextToHtml() 做一次安全转换（段落/换行/转义），
        // 禁止把纯文本直接标记为 HTML（renderHtmlForContact 只替换变量，不产生标签）。
        val html = mailContentService.plainTextToHtml(rendered.body, listOfNotNull(variables["unsubscribeUrl"]))
        return ManualComposedMail(
            mailType = rendered.mailType ?: "COMPOSE_TEMPLATE",
            mail = ComposedMail(
                to = contact.expertEmail,
                subject = threadSubject,                                                    // I-2
                body = html,
                html = true,
                text = rendered.body,
                messageId = "<reminder-${contact.id}-${UUID.randomUUID()}@$senderDomain>",   // I-3
                inReplyTo = anchorMessageId,                                                // I-1
                references = references,                                                     // I-1
                allowSuppressedRecipient = allowSuppressed,                                  // I-4
                isReply = hasSourceInbound || anchor != null
            ),
            matchedQaRuleId = rendered.qaRuleIds.firstOrNull(),
            qaRuleIds = rendered.qaRuleIds
        )
    }

    private fun buildReplySubject(anchorSubject: String?, fallback: String): String {
        val stripped = stripReplyPrefixes(anchorSubject?.trim().orEmpty())
        if (stripped.isBlank()) return fallback
        return ("Re: $stripped").take(255)
    }

    private fun stripReplyPrefixes(subject: String): String {
        var s = subject
        while (true) {
            val m = REPLY_PREFIX_REGEX.find(s) ?: break
            s = s.removeRange(m.range).trimStart()
        }
        return s.trim()
    }

    private fun nextStatus(currentStatus: String, mailType: String): ConversationStatus =
        when (mailType) {
            "INTRODUCTION" -> ConversationStatus.INTRO_SENT
            "MEETING_INVITATION" -> ConversationStatus.MEETING_SCHEDULING
            "MATERIAL_REMINDER" -> ConversationStatus.fromName(currentStatus)
            "COMPOSE_TEMPLATE" -> ConversationStatus.fromName(currentStatus)
            else -> ConversationStatus.fromName(currentStatus)
        }

    /** I-4: mailType → operatorStatus 白名单；白名单外返回 null（零调用，不动状态）。 */
    private fun operatorStatusFor(mailType: String): OperatorStatus? =
        when (mailType) {
            "INTRODUCTION" -> OperatorStatus.CONTACTED
            "MEETING_INVITATION" -> OperatorStatus.INVITED
            else -> null
        }

    private fun senderVariables(account: MailSenderAccount): Map<String, String> =
        mapOf(
            "senderEmail" to account.senderEmail,
            "senderName" to account.senderName,
            "senderTitle" to account.senderTitle.orEmpty(),
            "teamName" to account.teamName.orEmpty(),
            "countryName" to account.countryName.orEmpty()
        )

    companion object {
        private val REPLY_PREFIX_REGEX =
            Regex("""^\s*(re|答复|回复)\s*(\[\d+\])?\s*[:：]\s*""", RegexOption.IGNORE_CASE)
    }
}

enum class ManualMailOptionType {
    COMPOSE_TEMPLATE
}

data class ManualMailOption(
    val optionType: String,
    val optionValue: String,
    val optionName: String,
    val subject: String?,
    val description: String,
    val templateCode: String? = null,
    val mailType: String? = null
)

data class ManualMailSendCommand(
    val optionType: String,
    val optionValue: String,
    val senderAccountCode: String?,
    val sourceInboundId: Long? = null,
    val allowSuppressed: Boolean = false
)

data class ManualMailSendResult(
    val contactId: Long,
    val senderAccountCode: String,
    val mailType: String,
    val subject: String,
    val sendStatus: String,
    val messageId: String?
)

data class BatchMailSendResult(
    val total: Int,
    val success: Int,
    val failed: Int,
    val errors: List<String> = emptyList()
)

private data class ManualComposedMail(
    val mailType: String,
    val mail: ComposedMail,
    val matchedQaRuleId: Long?,
    val qaRuleIds: List<Long> = emptyList()
)
