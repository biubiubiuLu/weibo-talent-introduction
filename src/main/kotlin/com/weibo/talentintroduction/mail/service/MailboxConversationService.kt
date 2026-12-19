package com.weibo.talentintroduction.mail.service

import com.weibo.talentintroduction.auth.config.MailReadAccessDeniedException
import com.weibo.talentintroduction.auth.config.MailReadOnlyPolicy
import com.weibo.talentintroduction.campaign.domain.ExpertContact
import com.weibo.talentintroduction.campaign.repository.ExpertContactRepository
import com.weibo.talentintroduction.document.service.ExpertMaterialService
import com.weibo.talentintroduction.expert.domain.BoundRoleFilter
import com.weibo.talentintroduction.expert.domain.ExpertIndexLevel
import com.weibo.talentintroduction.expert.domain.ExpertProfile
import com.weibo.talentintroduction.expert.service.ExpertIdNormalizer
import com.weibo.talentintroduction.expert.service.ExpertRoleBindingService
import com.weibo.talentintroduction.expert.service.ExpertSearchService
import com.weibo.talentintroduction.mail.controller.ConversationCalendarAttachment
import com.weibo.talentintroduction.mail.controller.ConversationItemResponse
import com.weibo.talentintroduction.mail.controller.ConversationLatestInboundItem
import com.weibo.talentintroduction.mail.controller.ConversationLatestMessageItem
import com.weibo.talentintroduction.mail.controller.ConversationProjection
import com.weibo.talentintroduction.mail.controller.ConversationListResponse
import com.weibo.talentintroduction.mail.controller.ConversationMessageItemResponse
import com.weibo.talentintroduction.mail.controller.ConversationMessageListResponse
import com.weibo.talentintroduction.mail.controller.ConversationOutboundAttachment
import com.weibo.talentintroduction.mail.domain.MailRecord
import com.weibo.talentintroduction.mail.repository.MailRecordRepository
import com.weibo.talentintroduction.mail.repository.MailboxConversationRepository
import com.weibo.talentintroduction.mail.repository.MailboxConversationRepository.ConversationFilter
import com.weibo.talentintroduction.mail.repository.MailboxConversationRepository.ConversationKeyset
import com.weibo.talentintroduction.mail.repository.MailboxConversationRepository.ConversationMessageSqlRow
import com.weibo.talentintroduction.mail.repository.MailboxConversationRepository.ConversationSummarySqlRow
import com.weibo.talentintroduction.mail.repository.MailSenderAccountRepository
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Base64

/**
 * 专家会话查询与关注的服务装配（fast-p 07）。GET 绝不调用 IMAP：
 * summary/timeline 全部来自 MySQL 归一化 UNION（I-1/I-4），仅当前专家 timeline
 * 才加载正文与附件元数据；附件元数据复用 06 的精确来源解析
 * （[ExpertMaterialService.resolveMessageAttachments]，与详情附件列表同一口径）。
 *
 * fast-p 01 追加：timeline 当前窗口邮件标签一次批量读取（I-3，复用
 * [InboundMailTagService.listTagsBatch]，仅真实 INBOUND_PROCESSING id）；summary 本页
 * 专家标签按 (level, orcidId) 批量投影（I-6，复用 [ExpertSearchService.searchByOrcidIds]，
 * 只读 ES 画像，不触发发现/补全/晋级）；主题 MIME 解码统一走 [MailSubjectDecoder]（I-4）。
 */
@Service
class MailboxConversationService(
    private val repository: MailboxConversationRepository,
    private val senderAccountRepository: MailSenderAccountRepository,
    private val expertContactRepository: ExpertContactRepository,
    private val expertMaterialService: ExpertMaterialService,
    private val inboundMailTagService: InboundMailTagService,
    private val expertSearchService: ExpertSearchService,
    // 03 (T2/I-3/I-4): 会话时间线单独日历附件元数据 —— 按 MAIL_RECORD OUTBOUND SENT
    // id 集合批量读一次存档快照。
    private val mailRecordRepository: MailRecordRepository,
    private val readAccessService: ExpertMailReadAccessService,
    private val delayedRepository: com.weibo.talentintroduction.mail.repository.DelayedManualReplyRepository? = null,
    private val replyDraftRepository: com.weibo.talentintroduction.mail.repository.MailReplyDraftRepository? = null,
    private val reviewDraftRepository: com.weibo.talentintroduction.mail.repository.MailReviewDraftRepository? = null,
    private val outboundAttachmentService: OutboundAttachmentService? = null,
    private val manualReplyAttempts: ManualReplySendAttemptService? = null,
    private val emailAliases: com.weibo.talentintroduction.campaign.repository.ExpertEmailAliasRepository? = null,
    private val expertRoleBindingService: ExpertRoleBindingService? = null,
    private val coverageService: com.weibo.talentintroduction.campaign.service.MaterialCoverageService? = null
) {
    fun currentAccess(contactId: Long, username: String?): ExpertMailAccessLevel {
        require(contactId > 0)
        val level = readAccessService.accessLevel(contactId)
        if (MailReadOnlyPolicy.isReader(username) && !level.canRead)
            throw MailReadAccessDeniedException(MailReadOnlyPolicy.MAIL_READ_FORBIDDEN, "暂无权限查看该专家邮件")
        return level
    }

    private val log = LoggerFactory.getLogger(MailboxConversationService::class.java)
    companion object {
        const val DEFAULT_PAGE_SIZE = 20
        const val MAX_PAGE_SIZE = 100
        const val DEFAULT_MESSAGE_LIMIT = 50
        const val MAX_MESSAGE_LIMIT = 100
        const val MAX_TEXT_FILTER_LENGTH = 255
        const val FIRST_ATTACHMENT_NAME_LIMIT = 3

        /** 03 (I-3/I-4)：日历附件只在 SENT 出站行暴露（mail_record.send_status 值）。 */
        const val SEND_STATUS_SENT = "SENT"

        /** 会话消息级下载端点前缀（03 日历附件与 06 通用附件共用同一 `/api/mail/conversations` 前缀）。 */
        const val CONVERSATION_API_BASE = "/api/mail/conversations"

        /** 06 (I-3)：通用附件快照只投影人工富文本回复（05 的四个 finalize 分支之一）。 */
        const val MANUAL_RICH_REPLY_MAIL_TYPE = "MANUAL_RICH_REPLY"

        /** 专家层级白名单：只在合法层级查询 ES 画像（I-6，禁止跨层猜测回退）。 */
        private val LEVEL_NAMES = ExpertIndexLevel.values().map { it.name }.toSet()

        private val ISO = DateTimeFormatter.ISO_LOCAL_DATE_TIME
        private val DATE = DateTimeFormatter.ISO_LOCAL_DATE
        private val CURSOR_SEPARATOR = "\u001F"
        private val SOURCE_RANK_OF = mapOf(
            MailboxConversationRepository.SOURCE_MAIL_RECORD to 1,
            MailboxConversationRepository.SOURCE_INBOUND_PROCESSING to 2,
            MailboxConversationRepository.SOURCE_DELAYED_MANUAL_REPLY to 3
        )
        private val RANK_SOURCE_OF = SOURCE_RANK_OF.entries.associate { (k, v) -> v to k }
    }

    // ------------------------------------------------------------------
    // summary 列表
    // ------------------------------------------------------------------

    fun listConversations(
        username: String?,
        q: String?,
        followed: Boolean,
        repliedOnly: Boolean,
        pendingOnly: Boolean,
        waitingReply: Boolean,
        accountCode: String?,
        direction: String?,
        startDate: LocalDate?,
        endDate: LocalDate?,
        subject: String?,
        label: String?,
        recipientEmail: String?,
        keyword: String?,
        page: Int,
        size: Int,
        /** 01 (T3/I-4)：只看当前用户挂起专家；默认 false 保持既有调用兼容。 */
        suspendedOnly: Boolean = false,
        /** 01 (T3/I-4)：只看当前用户已提供专家；默认 false 保持既有调用兼容。 */
        providedOnly: Boolean = false,
        awaitingReplyOnly: Boolean = false,
        reviewPendingOnly: Boolean = false,
        expertScope: String = "ALL",
        accessLevel: String = "ALL",
        draftsOnly: Boolean = false,
        projection: ConversationProjection = ConversationProjection.FULL,
        staleFollowUpOnly: Boolean = false,
        meetingFilter: String = "ALL",
        sortBy: String = "DEFAULT",
        boundRole: String? = null,
        materialFilter: String? = null
    ): ConversationListResponse {
        val reader = MailReadOnlyPolicy.isReader(username)
        require(accessLevel in setOf("ALL", "READ", "FULL")) { "非法 accessLevel" }
        require(expertScope in setOf("ALL", "USER1_FULL", "PENDING_REVIEW")) { "非法 expertScope" }
        val normalizedMeetingFilter = meetingFilter.trim().uppercase().ifEmpty { "ALL" }
        require(normalizedMeetingFilter in setOf("ALL", "HAS_MEETING", "NO_MEETING")) { "非法 meetingFilter" }
        val normalizedSortBy = sortBy.trim().uppercase().ifEmpty { "DEFAULT" }
        require(normalizedSortBy in setOf("DEFAULT", "MEETING_TIME_DESC", "MEETING_TIME_ASC")) { "非法 sortBy" }
        val normalizedBoundRole = when (val parsedRole = ExpertRoleBindingService.parseFilter(boundRole)) {
            BoundRoleFilter.All -> ExpertRoleBindingService.FILTER_ALL
            BoundRoleFilter.Unassigned -> ExpertRoleBindingService.FILTER_UNASSIGNED
            is BoundRoleFilter.Role -> parsedRole.roleCode
        }
        if (expertScope != "ALL") MailReadOnlyPolicy.requireAdmin(username)
        if (reader && reviewPendingOnly) {
            throw MailReadAccessDeniedException(
                MailReadOnlyPolicy.MAIL_READ_FORBIDDEN, "无权查看待审核草稿"
            )
        }
        validateDirection(direction)
        validateTextFilter("q", q)
        validateTextFilter("subject", subject)
        validateTextFilter("label", label)
        if (startDate != null && endDate != null && startDate.isAfter(endDate)) {
            throw IllegalArgumentException("startDate 不能晚于 endDate")
        }
        // 新筛选：trim 空白后为空 → null；长度校验在 trim 之后（超长 400）。
        val recipientEmailFilter = recipientEmail?.trim()?.takeIf { it.isNotEmpty() }
        val keywordFilter = keyword?.trim()?.takeIf { it.isNotEmpty() }
        validateTextFilter("recipientEmail", recipientEmailFilter)
        validateTextFilter("keyword", keywordFilter)
        val activeCodes = activeAccountCodes()
        val includeCounts = projection == ConversationProjection.FULL || projection == ConversationProjection.COUNTS
        val filterCounts = if (includeCounts && MailReadOnlyPolicy.isSharedAdminWorkspace(username)) {
            val counts = repository.filterCounts(activeCodes)
            com.weibo.talentintroduction.mail.controller.ConversationFilterCounts(counts.first, counts.second)
        } else null
        if (activeCodes.isEmpty() || (accountCode != null && accountCode !in activeCodes)) {
            return ConversationListResponse(emptyList(), 0, page.coerceAtLeast(0), size.coerceIn(1, MAX_PAGE_SIZE),
                filterCounts = filterCounts)
        }
        val pageIndex = page.coerceAtLeast(0)
        val pageSize = size.coerceIn(1, MAX_PAGE_SIZE)
        val coverage = if (reader) null else materialFilter?.let { requireNotNull(coverageService).read(it) }
        val filter = ConversationFilter(
            accountCodes = activeCodes,
            accountCode = accountCode,
            q = q,
            followed = followed,
            repliedOnly = repliedOnly,
            waitingReply = waitingReply,
            pendingOnly = pendingOnly,
            direction = direction,
            startTime = startDate?.atStartOfDay(),
            endTime = endDate?.plusDays(1)?.atStartOfDay(),
            subject = subject,
            label = label,
            recipientEmail = recipientEmailFilter,
            keyword = keywordFilter,
            suspendedOnly = suspendedOnly,
            providedOnly = providedOnly,
            awaitingReplyOnly = awaitingReplyOnly,
            reviewPendingOnly = reviewPendingOnly,
            expertScope = expertScope,
            accessLevel = accessLevel,
            draftsOnly = draftsOnly,
            staleFollowUpOnly = staleFollowUpOnly,
            staleFollowUpCutoff = if (staleFollowUpOnly) LocalDateTime.now().minusDays(MailboxConversationRepository.STALE_FOLLOW_UP_DAYS) else null,
            meetingFilter = normalizedMeetingFilter,
            sortBy = normalizedSortBy,
            boundRole = normalizedBoundRole,
            materialIds = coverage?.ids.orEmpty(), materialExclude = coverage?.exclude ?: true
        )
        val sessionUser = MailReadOnlyPolicy.workspaceOwnerOf(username)
        // Toolbar counts ignore mutually exclusive chips, including an empty chip result/page.
        val reviewPendingTotal = if (reader || !includeCounts) 0L else repository.reviewPendingTotal(sessionUser, filter)
        if (projection == ConversationProjection.COUNTS) {
            return ConversationListResponse(emptyList(), 0, pageIndex, pageSize, reviewPendingTotal, filterCounts)
        }
        // TAGS uses the same authorized/filter-scoped page, without unrelated summary projections.
        if (projection == ConversationProjection.TAGS) {
            val rows = repository.pageConversations(sessionUser, filter, pageSize, pageIndex.toLong() * pageSize)
            return ConversationListResponse(emptyList(), 0, pageIndex, pageSize,
                expertTagsByContact = currentPageExpertTags(rows))
        }
        val total = repository.countConversations(sessionUser, filter)
        if (total == 0L || projection == ConversationProjection.COUNT) {
            return ConversationListResponse(emptyList(), total, pageIndex, pageSize, reviewPendingTotal, filterCounts)
        }
        val offset = pageIndex.toLong() * pageSize
        val rows = repository.pageConversations(sessionUser, filter, pageSize, offset)
        if (rows.isEmpty()) {
            return ConversationListResponse(emptyList(), total, pageIndex, pageSize, reviewPendingTotal, filterCounts)
        }
        val contactIds = rows.map { it.expertContactId }
        val aliasesByContact = emailAliases?.findAllByContactIds(contactIds).orEmpty().groupBy { it.expertContactId }
        val accessLevels = readAccessService.accessLevels(contactIds)
        val ownDrafts = if (reader) repository.ownDraftsByContacts(sessionUser, contactIds).orEmpty() else emptyMap()
        val latestMessages = repository.latestMessageByContacts(contactIds, activeCodes, accountCode)
        val latestInbounds = repository.latestInboundByContacts(contactIds, activeCodes, accountCode)
        val accountCodesByContact = repository.accountCodesByContacts(contactIds, activeCodes, accountCode)
        val materialCounts = repository.materialCountByContacts(contactIds)
        val expertTagsByContact = if (projection == ConversationProjection.FULL) currentPageExpertTags(rows) else emptyMap()
        // 01 (T3/I-3)：本页挂起摘要一次批量读取；新表无行也拿到真实跨账号 pending。
        val suspensionStates = repository.suspensionStatesByContacts(sessionUser, contactIds)
        val reviewPendingCounts = if (reader) emptyMap() else
            repository.reviewPendingCountsByContacts(contactIds, activeCodes, accountCode)
        val boundRolesByKey = if (reader) emptyMap() else
            expertRoleBindingService?.findByExpertKeys(rows.map { it.orcidId }).orEmpty()

        val sharedContacts = if (reader) expertContactRepository.findAllById(contactIds).associateBy { it.id } else emptyMap()
        val adminStates = if (reader) repository.suspensionStatesByContacts("admin", contactIds) else emptyMap()
        val items = rows.map { row ->
            val displayOwner = if (reader && accessLevels[row.expertContactId] != ExpertMailAccessLevel.FULL) "admin" else sessionUser
            val displayState = if (displayOwner == "admin" && reader) adminStates[row.expertContactId] else suspensionStates[row.expertContactId]
            ConversationItemResponse(
                contactId = row.expertContactId,
                name = row.expertName,
                email = row.expertEmail,
                emails = (listOf(row.expertEmail) + aliasesByContact[row.expertContactId].orEmpty().map { it.email })
                    .map { it.trim().lowercase() }.filter { it.isNotBlank() }.distinct(),
                orcid = row.orcidId,
                // expert_contact 无机构列（MySQL 无 institution 存储），此处恒 null，
                // 由前端从专家资料（ES 画像）展示；不伪造 DB 事实。
                institution = null,
                accountCodes = accountCodesByContact[row.expertContactId].orEmpty(),
                followed = row.followed,
                receivedCount = row.receivedCount,
                sentCount = row.sentCount,
                failedCount = row.failedCount,
                pendingCount = row.pendingCount,
                waitingReply = row.receivedCount == 0L && row.sentCount > 0L,
                latestMessage = latestMessages[row.expertContactId]?.let { m ->
                    ConversationLatestMessageItem(
                        source = m.source,
                        id = m.id,
                        direction = m.direction,
                        // 读兼容解码：历史行可能是编码 subject（旧库不 UPDATE，I-4）。
                        subject = MailSubjectDecoder.decode(m.subject),
                        preview = m.preview,
                        time = m.eventAt.format(ISO),
                        sendStatus = m.sendStatus
                    )
                },
                latestInbound = latestInbounds[row.expertContactId]?.let { i ->
                    ConversationLatestInboundItem(
                        processingId = i.processingId,
                        accountCode = i.accountCode,
                        messageId = i.messageId,
                        receivedAt = i.receivedAt.format(ISO)
                    )
                },
                materialCount = materialCounts[row.expertContactId] ?: 0L,
                expertTags = expertTagsByContact[row.expertContactId],
                // 01 (I-1/I-3)：逐项填真实值；未挂起行也带真实跨账号 pending 计数。
                suspended = suspensionStates[row.expertContactId]?.suspended ?: false,
                suspendReason = suspensionStates[row.expertContactId]?.suspendReason,
                suspensionPendingCount = suspensionStates[row.expertContactId]?.suspensionPendingCount ?: 0L,
                // 01 (I-1/I-4)：一次读取的 DB 真值；followed 由同一状态派生。
                progressStatus = row.progressStatus,
                delayedPendingCount = row.delayedPendingCount,
                operatorStatus = sharedContacts[row.expertContactId]?.operatorStatus,
                currentIndexLevel = sharedContacts[row.expertContactId]?.currentIndexLevel,
                displayPendingCount = displayState?.suspensionPendingCount ?: 0L,
                displayPendingOwner = displayOwner,
                displaySuspended = displayState?.suspended ?: false,
                displaySuspendReason = displayState?.suspendReason,
                reviewPendingCount = reviewPendingCounts[row.expertContactId] ?: 0L,
                accessLevel = accessLevels.getValue(row.expertContactId),
                ownDrafts = ownDrafts[row.expertContactId].orEmpty(),
                holdType = suspensionStates[row.expertContactId]?.holdType,
                awaitingReply = suspensionStates[row.expertContactId]?.awaitingReply ?: false,
                boundRoleCode = boundRolesByKey[ExpertIdNormalizer.normalize(row.orcidId)]?.roleCode,
                boundRoleName = boundRolesByKey[ExpertIdNormalizer.normalize(row.orcidId)]?.roleDisplayName
            )
        }
        return ConversationListResponse(items, total, pageIndex, pageSize, reviewPendingTotal, filterCounts,
            materialCoverage = coverage?.page(items.map { it.contactId }).orEmpty())
    }

    // ------------------------------------------------------------------
    // 单专家 timeline
    // ------------------------------------------------------------------

    fun listMessages(
        contactId: Long,
        accountCode: String?,
        beforeCursor: String?,
        limit: Int,
        /**
         * 02 (I-2/I-4)：会话身份，只由 HTTP Controller 从 session 显式传入；默认 null 保持
         * 既有内部调用/测试兼容（null 非 reader → 管理员语义）。admission 在 Service 内，
         * 不新增绕行 HTTP 入口。
         */
        username: String? = null
    ): ConversationMessageListResponse {
        // Read the current grant once before contact/body/tag/attachment reads. No cached
        // capability from the list or an earlier page can authorize this request.
        val reader = MailReadOnlyPolicy.isReader(username)
        val accessLevel = readAccessService.accessLevel(contactId)
        if (reader && !accessLevel.canRead) {
            throw MailReadAccessDeniedException(
                MailReadOnlyPolicy.MAIL_READ_FORBIDDEN, "无权查看该专家的邮件"
            )
        }
        val displayOnlyAttachments = reader && accessLevel != ExpertMailAccessLevel.FULL
        val contact = expertContactRepository.findById(contactId)
            .orElseThrow { NoSuchElementException("Expert contact not found: $contactId") }
        val activeCodes = activeAccountCodes()
        val presence = if (reader) null else repository.contactAnchorPresence(contactId, activeCodes)
        val boundSenderAccountCode = if (reader) null else contact.boundSenderAccountCode
        val boundRole = if (reader) null else expertRoleBindingService
            ?.findByExpertKeys(listOf(contact.orcidId))
            ?.get(ExpertIdNormalizer.normalize(contact.orcidId))
        val pageLimit = limit.coerceIn(1, MAX_MESSAGE_LIMIT)
        if (activeCodes.isEmpty() || (accountCode != null && accountCode !in activeCodes)) {
            return ConversationMessageListResponse(
                emptyList(), null, false, accessLevel,
                boundSenderAccountCode = boundSenderAccountCode,
                hasSentOutbound = presence?.hasSentOutbound ?: false,
                hasInbound = presence?.hasInbound ?: false,
                currentIndexLevel = if (reader) null else contact.currentIndexLevel,
                boundRoleCode = boundRole?.roleCode,
                boundRoleName = boundRole?.roleDisplayName
            )
        }
        val before = decodeKeyset(beforeCursor, contactId, accountCode)
        val filter = ConversationFilter(accountCodes = activeCodes, accountCode = accountCode)
        val page = repository.timelineMessages(contactId, filter, before, pageLimit)
        val delayedIds = page.rows.filter { it.source == MailboxConversationRepository.SOURCE_DELAYED_MANUAL_REPLY }.map { it.id }
        val scopedCodes = accountCode?.let { listOf(it) } ?: activeCodes
        val nowMs = delayedRepository?.currentTimeMs() ?: System.currentTimeMillis()
        val delayed = delayedPage(contactId, scopedCodes, activeCodes, delayedIds,
            username ?: MailReadOnlyPolicy.ADMIN_USERNAME, displayOnlyAttachments, nowMs)

        // I-3：只把当前窗口的真实 INBOUND_PROCESSING id 交出去批量读一次标签；窗口内
        // 无来信（纯 OUTBOUND / 更早页）不发请求。绝不用 source_inbound_id / 数值巧合
        // 给 OUTBOUND 行映射标签。
        val processingIds = page.rows
            .filter { it.source == MailboxConversationRepository.SOURCE_INBOUND_PROCESSING }
            .map { it.id }
        val tagsByProcessingId = if (processingIds.isEmpty()) {
            emptyMap()
        } else {
            inboundMailTagService.listTagsBatch(processingIds)
        }

        // 03 (I-3/I-4)：只对当前窗口的 MAIL_RECORD+OUTBOUND+SENT 行按 id 集合批量读一次
        // 存档快照（findAllById 恰好一次；窗口无此类行不发请求）。INBOUND 行即使与
        // outbound 数值 id 相同也绝不读 outbound 快照（避免 source 碰撞串附件）。
        // READ sees display metadata only; use the same validated snapshots as FULL.
        val outboundSentRows = page.rows.filter {
            it.source == MailboxConversationRepository.SOURCE_MAIL_RECORD &&
                it.direction == MailboxConversationRepository.DIRECTION_OUTBOUND &&
                it.sendStatus == SEND_STATUS_SENT
        }
        val sentIds = outboundSentRows.map { it.id } + delayed.values.mapNotNull { it.view.sentMailRecordId }
        val mailRecordRowsById = if (sentIds.isEmpty()) {
            emptyMap()
        } else {
            mailRecordRepository.findAllById(sentIds.distinct())
                .asSequence()
                .filter {
                    it.id != null &&
                        it.direction == MailboxConversationRepository.DIRECTION_OUTBOUND &&
                        it.sendStatus == SEND_STATUS_SENT
                }
                .associateBy { requireNotNull(it.id) }
        }

        // 行按 DESC（新→旧）返回；正序呈现最新窗口。
        val items = page.rows.asReversed().map { row ->
            val job = delayed[row.id].takeIf { row.source == MailboxConversationRepository.SOURCE_DELAYED_MANUAL_REPLY }
            val attachmentRow = job?.view?.sentMailRecordId?.let {
                row.copy(source = MailboxConversationRepository.SOURCE_MAIL_RECORD, id = it)
            } ?: row
            // Source/snapshot validation stays shared; READ strips download capability below.
            val attachments = if (row.source == MailboxConversationRepository.SOURCE_DELAYED_MANUAL_REPLY) {
                emptyList()
            } else {
                expertMaterialService.resolveMessageAttachments(row.source, row.id)
            }
            val calendarAttachment = calendarAttachmentOf(attachmentRow, mailRecordRowsById[attachmentRow.id])
            val outboundAttachments = if (job != null && job.view.status != DelayedManualReplyStatus.SENT) job.attachments
                else outboundAttachmentsOf(attachmentRow, mailRecordRowsById[attachmentRow.id])
            ConversationMessageItemResponse(
                source = row.source,
                id = row.id,
                contactId = row.expertContactId,
                direction = row.direction,
                accountCode = row.accountCode,
                // 读兼容解码：历史行可能是编码 subject（旧库不 UPDATE，I-4）；新收信已在
                // 头读取时解码落库，普通文本二次解码是幂等 no-op。
                subject = MailSubjectDecoder.decode(row.subject),
                body = row.body,
                cleanedBody = row.cleanedBody,
                eventAt = row.eventAt.format(ISO),
                sendStatus = row.sendStatus,
                processStatus = row.processStatus,
                attachmentCount = attachments.size,
                firstAttachmentNames = attachments.take(FIRST_ATTACHMENT_NAME_LIMIT).mapNotNull { it.fileName },
                messageId = row.messageId,
                inReplyTo = row.inReplyTo,
                tags = if (row.source == MailboxConversationRepository.SOURCE_INBOUND_PROCESSING) {
                    tagsByProcessingId[row.id].orEmpty()
                } else {
                    emptyList()
                },
                calendarAttachment = if (displayOnlyAttachments) calendarAttachment?.copy(downloadUrl = "") else calendarAttachment,
                // 06 (I-3)：同一批 findAllById 结果投影通用附件快照（零额外查询、不读磁盘）。
                outboundAttachments = if (displayOnlyAttachments) outboundAttachments.map { it.copy(id = "", downloadUrl = "") } else outboundAttachments,
                delayedReply = job?.view,
                hasAttachments = attachments.isNotEmpty() || calendarAttachment != null || outboundAttachments.isNotEmpty(),
                ccRecipients = if (job != null && job.view.status != DelayedManualReplyStatus.SENT) job.ccRecipients
                    else CcRecipientsCodec.parseOrEmpty(mailRecordRowsById[attachmentRow.id]?.ccRecipients)
            )
        }
        val nextBefore = if (page.hasMore) {
            // items 为正序；本窗口最旧的一条 = 边界（更早页 = 严格早于该键）。
            val boundary = items.firstOrNull()
            if (boundary != null) {
                encodeCursor(
                    contactId = contactId,
                    accountCode = accountCode,
                    item = boundary
                )
            } else null
        } else null
        return ConversationMessageListResponse(
            items = items,
            nextBefore = nextBefore,
            hasMore = page.hasMore,
            accessLevel = accessLevel,
            serverNowMs = nowMs,
            boundSenderAccountCode = boundSenderAccountCode,
            hasSentOutbound = presence?.hasSentOutbound ?: false,
            hasInbound = presence?.hasInbound ?: false,
            currentIndexLevel = if (reader) null else contact.currentIndexLevel,
            boundRoleCode = boundRole?.roleCode,
            boundRoleName = boundRole?.roleDisplayName
        )
    }

    private data class DelayedPageItem(
        val view: DelayedManualReplyView,
        val attachments: List<ConversationOutboundAttachment>,
        val ccRecipients: List<String> = emptyList()
    )

    /** Private evidence is loaded once per page, never through per-job lifecycle/worker calls. */
    private fun delayedPage(contactId: Long, accounts: List<String>, allAccounts: List<String>,
                            ids: List<Long>, actor: String, readOnly: Boolean, now: Long): Map<Long, DelayedPageItem> {
        if (ids.isEmpty()) return emptyMap()
        val jobs = requireNotNull(delayedRepository).pageRows(contactId, accounts, ids, !readOnly)
        val sent = delayedRepository.pageSentRecordIds(contactId, accounts, ids)
        val context = if (!readOnly && jobs.any { it.originKind == DelayedManualReplyOriginKind.REVIEW })
            repository.reviewContext(contactId, allAccounts) else null
        val evidence = if (readOnly) emptyMap() else delayedRepository.pageEvidence(contactId, accounts, ids, context)
        val files = if (readOnly) emptyMap() else delayedRepository.pageAttachments(contactId, accounts, ids)
        val drafts = if (readOnly) emptyMap() else requireNotNull(replyDraftRepository)
            .findForDelayedPage(contactId, accounts, ids).associateBy { it.id }
        val reviews = if (readOnly) emptyMap() else requireNotNull(reviewDraftRepository)
            .findForDelayedPage(contactId, accounts, ids).associateBy { it.id }
        return jobs.associate { job ->
            val allowed = !readOnly && (actor == "admin" || actor == job.actorUsername) &&
                (job.originKind != DelayedManualReplyOriginKind.REVIEW || actor == "admin")
            val snapshot = if (allowed) DelayedManualReplySnapshotCodec.decodeOrNull(job.snapshotJson) else null
            val metadata = if (snapshot == null) emptyList() else runCatching {
                val expected = snapshot.payload.outboundAttachments
                require(expected.size <= MAX_FILES && expected.map { it.id }.distinct().size == expected.size)
                val ordered = expected.map { value ->
                    requireNotNull(files[value.id]).also {
                        require(it.expertContactId == contactId &&
                            (it.createdBy == job.actorUsername ||
                                (MailReadOnlyPolicy.isSharedAdminWorkspace(it.createdBy) &&
                                    MailReadOnlyPolicy.isSharedAdminWorkspace(job.actorUsername))))
                        require(it.fileName == value.filename && it.contentType == value.contentType &&
                            it.byteLength == value.byteLength && it.sha256 == value.sha256)
                    }
                }
                require(ordered.sumOf { it.byteLength } <= MAX_TOTAL_BYTES)
                ordered
            }.getOrDefault(emptyList())
            val error = DelayedReplyPublicError.ofOrInvalid(job.publicErrorCode)
            val candidate = allowed && snapshot != null &&
                (job.status == DelayedManualReplyStatus.WAITING ||
                    job.status == DelayedManualReplyStatus.FAILED && error?.retryableAfterRevalidation == true)
            val valid = candidate && runCatching {
                val frozen = requireNotNull(snapshot)
                require(metadata.size == frozen.payload.outboundAttachments.size)
                metadata.forEachIndexed { index, attachment ->
                    require(requireNotNull(outboundAttachmentService).readVerifiedFile(attachment).snapshot ==
                        frozen.payload.outboundAttachments[index])
                }
                validateDelayedSource(job, frozen, requireNotNull(evidence[job.id]),
                    drafts[job.originId], reviews[job.originId], context)
            }.isSuccess
            val state = evidence[job.id]?.get("attempt_status")
            val view = DelayedManualReplyView(job.id, job.revision, job.status, job.createdAtMs, job.dueAtMs,
                now, job.originKind, job.originId, job.originVersion,
                canCancel = valid && job.status == DelayedManualReplyStatus.WAITING &&
                    state in setOf("PREPARED", "FAILED_SAFE_TO_RETRY") && error == null && now < job.dueAtMs,
                canRetry = valid && job.status == DelayedManualReplyStatus.FAILED && state == "FAILED_SAFE_TO_RETRY",
                publicErrorCode = error?.code, publicErrorMessage = error?.message, sentMailRecordId = sent[job.id])
            val attachments = if (!allowed || job.status == DelayedManualReplyStatus.SENT) emptyList() else metadata.map {
                ConversationOutboundAttachment(it.id, it.fileName, it.contentType, it.byteLength,
                    "$CONVERSATION_API_BASE/$contactId/outbound-attachments/${it.id}/download")
            }
            job.id to DelayedPageItem(view, attachments, snapshot?.payload?.cc.orEmpty())
        }
    }

    /** Same current source/fingerprint predicates as 04, evaluated over bounded read-only batches. */
    private fun validateDelayedSource(job: DelayedManualReplyRow, snapshot: DelayedManualReplySnapshot,
                                      facts: Map<String, Any?>, draft: MailReplyDraftRow?,
                                      review: MailReviewDraftRow?, context: String?) {
        fun number(key: String) = (facts[key] as? Number)?.toLong()
        fun flag(key: String) = facts[key] == true || number(key) == 1L
        val p = snapshot.payload
        val source = snapshot.source
        require(p.contactId == job.expertContactId && p.accountCode == job.accountCode)
        require(MailReadOnlyPolicy.isAllowedLoginUsername(job.actorUsername) && flag("actor_exists"))
        require(MailReadOnlyPolicy.isSharedAdminWorkspace(job.actorUsername) || flag("actor_full"))
        require(flag("account_enabled") && job.accountCode != MailSenderAccountService.SIMULATOR_ACCOUNT_CODE)
        require(facts["contact_orcid"] == p.orcidId &&
            (facts["contact_email"] as? String)?.trim()?.lowercase() == p.normalizedRecipient)
        require(!flag("suppressed"))
        require(facts["recipient"] == p.normalizedRecipient && facts["attempt_account"] == job.accountCode &&
            !(facts["attempt_message_id"] as? String).isNullOrBlank())
        p.calendarAttachment?.let {
            val hash = java.security.MessageDigest.getInstance("SHA-256").digest(it.icsText.toByteArray(Charsets.UTF_8))
                .joinToString("") { byte -> "%02x".format(byte) }
            require(hash == it.sha256)
        }
        p.inboundProcessingId?.let {
            require(number("inbound_id") == it && number("inbound_contact") == p.contactId &&
                facts["inbound_account"] == p.accountCode && facts["inbound_message"] == p.inReplyTo)
            require((facts["inbound_message"] as? String)?.takeIf(String::isNotBlank) == source.sourceMessageId)
            require(source.smtpInReplyTo == null && source.smtpReferences == null)
        }
        source.anchorMailRecordId?.let {
            require(number("anchor_id") == it && number("anchor_contact") == p.contactId &&
                facts["anchor_account"] == p.accountCode && facts["anchor_direction"] == "OUTBOUND" &&
                facts["anchor_status"] == "SENT")
            val raw = facts["anchor_message"] as? String
            val message = raw?.trim()?.takeIf { value -> value.isNotBlank() && value.length <= 255 }
            val refs = message?.let { value ->
                listOfNotNull((facts["anchor_reply"] as? String)?.trim()?.takeIf(String::isNotBlank), value).joinToString(" ")
            }
            require(message == p.inReplyTo && message == source.smtpInReplyTo && refs == source.smtpReferences &&
                raw?.takeIf(String::isNotBlank) == source.sourceMessageId)
        }
        when (val restore = snapshot.restore) {
            is DelayedLegacyRestore -> require(job.originKind == DelayedManualReplyOriginKind.LEGACY &&
                job.originId == null && job.originVersion == null)
            is DelayedDraftRestore -> {
                val row = requireNotNull(draft)
                require(job.originKind == DelayedManualReplyOriginKind.DRAFT && job.originId == restore.draftId &&
                    job.originVersion == restore.draftVersion &&
                    MailReadOnlyPolicy.workspaceOwnerOf(job.actorUsername) == restore.owner)
                require(row.username == restore.owner && row.target == MailReplyDraftTarget(restore.contactId,
                    MailReplyDraftKind.valueOf(restore.targetKind), restore.processingId, restore.accountScope))
                require(row.state == MailReplyDraftState.ACTIVE &&
                    row.subject.orEmpty() == restore.subject && row.html.orEmpty() == restore.html &&
                    row.text.orEmpty() == restore.text && row.contextJson.orEmpty() == restore.contextJson)
                MailReplyDraftContextCodec.parse(requireNotNull(row.contextJson))
            }
            is DelayedReviewRestore -> {
                val row = requireNotNull(review)
                require(job.originKind == DelayedManualReplyOriginKind.REVIEW && job.originId == restore.reviewId &&
                    job.originVersion == restore.version && job.actorUsername == restore.actor && restore.actor == "admin")
                require(flag("review_owner_read") && row.deletedAt == null && row.state == MailReviewDraftState.APPROVED)
                require(row.version == restore.version && row.subject == restore.subject && row.html == restore.html &&
                    row.text == restore.text && row.contactId == restore.contactId && row.accountCode == restore.accountCode &&
                    row.targetKind == restore.targetKind && row.targetId == restore.targetId &&
                    row.sendRequestId == restore.sendRequestId && row.approvedContextToken == restore.approvedContextToken)
                require(if (row.targetKind == "INBOUND") row.targetId == number("inbound_id")
                    else row.targetKind == "OUTBOUND" && row.targetId == number("anchor_id"))
                if (row.approvedContextToken != context) {
                    val json = requireNotNull(facts["confirmation_payload"] as? String)
                    val mapper = com.fasterxml.jackson.module.kotlin.jacksonObjectMapper()
                    val token = mapper.factory.createParser(json).use {
                        it.enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                        val node = mapper.readTree<com.fasterxml.jackson.databind.JsonNode>(it)
                        require(it.nextToken() == null)
                        node.get("contextToken")?.asText()
                    }
                    require(context != null && token == context)
                }
            }
        }
        val payload = ManualReplySendAttemptService.SendPayload(
            orcidId = p.orcidId, contactId = p.contactId, inboundProcessingId = p.inboundProcessingId,
            accountCode = p.accountCode, normalizedRecipient = p.normalizedRecipient, subject = p.subject,
            finalText = p.finalText, finalHtml = p.finalHtml, inReplyTo = p.inReplyTo,
            canonicalQaRuleIds = p.canonicalQaRuleIds, primaryRuleId = p.primaryRuleId,
            sourceAnchor = p.sourceAnchor, idempotencyRequestId = p.idempotencyRequestId,
            calendarAttachment = p.calendarAttachment, outboundAttachments = p.outboundAttachments
        )
        if (snapshot.restore is DelayedReviewRestore) payload.reviewSendRef =
            MailReviewSendRef(requireNotNull(review), job.actorUsername, null)
        require(requireNotNull(manualReplyAttempts).computeFingerprint(payload).fullHex == facts["fingerprint"])
    }

    // ------------------------------------------------------------------
    // 本页专家标签投影（I-6/X8）
    // ------------------------------------------------------------------

    /**
     * 当前 SQL 页的专家标签：contactId → 标签列表或 null。
     *
     * - null = 未取得有效画像结果（本页无该 contact / 无 ORCID / 层级非法 / 画像缺失 /
     *   该层 ES 查询异常）——绝不伪称 []，绝不跨层猜测；[] = 画像已读取且无标签。
     * - 只对当前页 id 调一次 findAllById（不查全库、不逐人 findByOrcidId）；按层级分组后
     *   每层至多一次 searchByOrcidIds（全页 ≤3 次）；页为空/无合法 (level, orcid) 零调用。
     * - 结果按 (level, orcidId) 回填原 SQL 行序（绝不用 ES 返回顺序替代 SQL 顺序）；
     *   tags trim/去空/去重并保持 ES 顺序，服务端不截断。只读 ES 画像（复用既有
     *   _source 投影），不触发发现/补全/晋级；某层异常仅该层降级为 null，不影响其它层、
     *   SQL 排序、分页与整页响应。
     */
    private fun currentPageExpertTags(rows: List<ConversationSummarySqlRow>): Map<Long, List<String>?> {
        if (rows.isEmpty()) return emptyMap()
        val contacts = expertContactRepository.findAllById(rows.map { it.expertContactId })
            .associateBy { requireNotNull(it.id) }
        val profilesByLevelAndOrcid = mutableMapOf<Pair<String, String>, ExpertProfile>()
        for ((levelName, orcidIds) in levelOrcidIdsOf(contacts)) {
            try {
                val level = ExpertIndexLevel.valueOf(levelName)
                for (profile in expertSearchService.searchByOrcidIds(orcidIds, level)) {
                    if (profile.orcidId.isNotBlank()) {
                        profilesByLevelAndOrcid[levelName to profile.orcidId] = profile
                    }
                }
            } catch (e: Exception) {
                log.warn(
                    "Expert tag lookup failed for level {} ({} orcidIds); expertTags=null for this level",
                    levelName, orcidIds.size, e
                )
            }
        }
        return rows.associate { row ->
            val contact = contacts[row.expertContactId]
            val tags = when {
                contact == null -> null
                contact.currentIndexLevel !in LEVEL_NAMES -> null
                contact.orcidId.isBlank() -> null
                else -> {
                    val profile = profilesByLevelAndOrcid[contact.currentIndexLevel to contact.orcidId]
                    if (profile == null) {
                        null
                    } else {
                        profile.tags
                            ?.map { it.trim() }
                            ?.filter { it.isNotEmpty() }
                            ?.distinct()
                            ?: emptyList()
                    }
                }
            }
            row.expertContactId to tags
        }
    }

    /** 按合法层级分组去重本页 ORCID（空白或非法层级不进入任何 ES 查询）。 */
    private fun levelOrcidIdsOf(contacts: Map<Long, ExpertContact>): Map<String, List<String>> {
        val grouped = mutableMapOf<String, MutableList<String>>()
        for (contact in contacts.values) {
            if (contact.currentIndexLevel in LEVEL_NAMES && contact.orcidId.isNotBlank()) {
                grouped.getOrPut(contact.currentIndexLevel) { mutableListOf() }.add(contact.orcidId)
            }
        }
        return grouped.mapValues { (_, orcids) -> orcids.distinct() }
    }

    // ------------------------------------------------------------------
    // 游标（(time, source, id) 编码/校验；绑定 contact/account scope）
    // ------------------------------------------------------------------

    /**
     * 03 (I-3/I-4)：单条时间线行的日历附件元数据。只在 MAIL_RECORD+OUTBOUND+SENT 行上
     * 按存档快照解析（01 CalendarAttachmentCodec 校验）；归属（contact/账号）一致且
     * 快照合法才附加，其余（旧行 null / 损坏 JSON / 跨专家账号）一律 null —— 与下载
     * 端点同一 parseOrNull，绝不从配置/当前模板重新生成。
     */
    private fun calendarAttachmentOf(
        row: ConversationMessageSqlRow,
        record: MailRecord?
    ): ConversationCalendarAttachment? {
        // I-3/I-4: 只对真实 MAIL_RECORD 行附加 —— INBOUND 行即使与 outbound 数值 id 相同
        // 也绝不读 outbound 快照（source 碰撞防护与下载端同款显式归属检查）。
        if (row.source != MailboxConversationRepository.SOURCE_MAIL_RECORD ||
            record == null ||
            record.expertContactId != row.expertContactId ||
            record.senderAccountCode != row.accountCode
        ) {
            return null
        }
        val snapshot = CalendarAttachmentCodec.parseOrNull(record.calendarAttachmentJson) ?: return null
        val id = requireNotNull(record.id)
        return ConversationCalendarAttachment(
            filename = snapshot.filename,
            byteLength = snapshot.icsText.toByteArray(Charsets.UTF_8).size,
            downloadUrl = "$CONVERSATION_API_BASE/${row.expertContactId}/messages/$id/calendar-attachment"
        )
    }

    /**
     * 06 (I-3)：该已发出站行的人工通用附件投影。
     *
     * - 只认 `MAIL_RECORD + OUTBOUND + MANUAL_RICH_REPLY + SENT`（行来源/方向/状态已由
     *   窗口批量查询过滤，这里再显式要求 MANUAL_RICH_REPLY、同专家、同账号）；
     * - 快照用 04 codec 的**展示语义**解析：NULL/空白与损坏都归为 null → 该行空列表，
     *   绝不让整页 500；非空白却解析失败时留一条不含正文/磁盘路径的诊断；
     * - downloadUrl 由服务端按消息归属固定路径拼接（client 不得自行构造）；
     * - 只读内存中的批量结果，不额外查询、不读磁盘/IMAP。
     */
    private fun outboundAttachmentsOf(
        row: ConversationMessageSqlRow,
        record: MailRecord?
    ): List<ConversationOutboundAttachment> {
        if (row.source != MailboxConversationRepository.SOURCE_MAIL_RECORD ||
            record == null ||
            record.expertContactId != row.expertContactId ||
            record.senderAccountCode != row.accountCode ||
            record.mailType != MANUAL_RICH_REPLY_MAIL_TYPE ||
            record.sendStatus != SEND_STATUS_SENT
        ) {
            return emptyList()
        }
        val json = record.outboundAttachmentsJson
        if (json.isNullOrBlank()) {
            return emptyList()
        }
        val snapshots = OutboundAttachmentSnapshotCodec.parseOrNull(json)
        if (snapshots == null) {
            // 诊断不含正文/路径/用户名，也不改变页面上其它行。
            log.warn(
                "Corrupt outbound attachment snapshot on mail record {} (contact {})",
                record.id,
                row.expertContactId
            )
            return emptyList()
        }
        val recordId = requireNotNull(record.id)
        return snapshots.map { snapshot ->
            ConversationOutboundAttachment(
                id = snapshot.id,
                filename = snapshot.filename,
                contentType = snapshot.contentType,
                byteLength = snapshot.byteLength,
                downloadUrl = "$CONVERSATION_API_BASE/${row.expertContactId}/messages/" +
                    "$recordId/outbound-attachments/${snapshot.id}/download"
            )
        }
    }

    private fun encodeCursor(contactId: Long, accountCode: String?, item: ConversationMessageItemResponse): String {
        val sourceRank = SOURCE_RANK_OF[item.source]
            ?: throw IllegalStateException("Unknown message source for cursor: ${item.source}")
        // scope = 本次请求的 contact + accountCode（不是消息自己的账号）：
        // 同一 scope 翻页才能复用；跨专家/换账号过滤一律拒绝。
        val payload = listOf(
            contactId.toString(),
            accountCode.orEmpty(),
            item.eventAt,
            item.source,
            item.id.toString(),
            sourceRank.toString()
        ).joinToString(CURSOR_SEPARATOR)
        return Base64.getUrlEncoder().withoutPadding()
            .encodeToString(payload.toByteArray(Charsets.UTF_8))
    }

    private fun decodeKeyset(cursor: String?, contactId: Long, accountCode: String?): ConversationKeyset? {
        if (cursor.isNullOrBlank()) return null
        val decoded = runCatching {
            String(Base64.getUrlDecoder().decode(cursor), Charsets.UTF_8)
        }.getOrElse { throw IllegalArgumentException("无效的游标") }
        val parts = decoded.split(CURSOR_SEPARATOR)
        if (parts.size != 6) throw IllegalArgumentException("无效的游标")
        val cursorContactId = parts[0].toLongOrNull()
            ?: throw IllegalArgumentException("无效的游标")
        val cursorAccountCode = parts[1].ifEmpty { null }
        val cursorTime = runCatching { LocalDateTime.parse(parts[2], ISO) }
            .getOrElse { throw IllegalArgumentException("无效的游标") }
        val cursorSource = parts[3]
        val cursorId = parts[4].toLongOrNull()
            ?: throw IllegalArgumentException("无效的游标")
        val cursorRank = parts[5].toIntOrNull()
            ?: throw IllegalArgumentException("无效的游标")
        if (cursorContactId != contactId) throw IllegalArgumentException("无效的游标")
        if (cursorAccountCode != accountCode) throw IllegalArgumentException("无效的游标")
        if (SOURCE_RANK_OF[cursorSource] != cursorRank || cursorRank !in RANK_SOURCE_OF) {
            throw IllegalArgumentException("无效的游标")
        }
        return ConversationKeyset(
            beforeTime = cursorTime,
            beforeSourceRank = cursorRank,
            beforeId = cursorId
        )
    }

    // ------------------------------------------------------------------
    // 公共参数工具
    // ------------------------------------------------------------------

    /** 解析 yyyy-MM-dd 日期（含 end 当天的开区间语义由调用方处理）。 */
    fun parseDate(value: String?, paramName: String): LocalDate? {
        if (value.isNullOrBlank()) return null
        return try {
            LocalDate.parse(value.trim(), DATE)
        } catch (e: DateTimeParseException) {
            throw IllegalArgumentException("$paramName 必须是 yyyy-MM-dd 日期")
        }
    }

    private fun validateDirection(direction: String?) {
        if (direction != null && direction != MailboxConversationRepository.DIRECTION_INBOUND &&
            direction != MailboxConversationRepository.DIRECTION_OUTBOUND
        ) {
            throw IllegalArgumentException("direction 只能是 INBOUND 或 OUTBOUND")
        }
    }

    private fun validateTextFilter(name: String, value: String?) {
        if (value != null && value.length > MAX_TEXT_FILTER_LENGTH) {
            throw IllegalArgumentException("$name 过长（最多 $MAX_TEXT_FILTER_LENGTH 字符）")
        }
    }

    /** 活跃发件账号（排除模拟器），与 MailboxService 同一口径。 */
    fun activeAccountCodes(): List<String> =
        senderAccountRepository.findAllByAccountCodeNot(MailSenderAccountService.SIMULATOR_ACCOUNT_CODE)
            .map { it.accountCode }

    /** 首次发信可选账号：仅返回已启用且非模拟器的发件账号。 */
    fun listInitialOptions(username: String?): com.weibo.talentintroduction.mail.controller.ConversationInitialOptionsResponse {
        MailReadOnlyPolicy.requireAdmin(username)
        val accounts = senderAccountRepository
            .findAllByAccountCodeNot(MailSenderAccountService.SIMULATOR_ACCOUNT_CODE)
            .filter { it.enabled }
            .sortedBy { it.accountCode }
            .map {
                com.weibo.talentintroduction.mail.controller.ConversationInitialAccountItem(
                    accountCode = it.accountCode,
                    senderEmail = it.senderEmail,
                    senderName = it.senderName
                )
            }
        return com.weibo.talentintroduction.mail.controller.ConversationInitialOptionsResponse(accounts)
    }

    /** 管理员在收发件箱“新建发信”时检索联系人（含 0 消息联系人，按 0 消息优先）。 */
    fun searchInitialCandidates(
        username: String?,
        q: String?,
        limit: Int
    ): com.weibo.talentintroduction.mail.controller.ConversationInitialCandidatesResponse {
        MailReadOnlyPolicy.requireAdmin(username)
        validateTextFilter("q", q)
        val rows = repository.searchInitialCandidates(q, activeAccountCodes(), limit)
        return com.weibo.talentintroduction.mail.controller.ConversationInitialCandidatesResponse(
            items = rows.map { row ->
                com.weibo.talentintroduction.mail.controller.ConversationInitialCandidateItem(
                    contactId = row.contactId,
                    name = row.expertName,
                    email = row.expertEmail,
                    orcid = row.orcidId,
                    currentStatus = row.currentStatus,
                    boundSenderAccountCode = row.boundSenderAccountCode,
                    sentCount = row.sentCount,
                    receivedCount = row.receivedCount,
                    currentIndexLevel = row.currentIndexLevel
                )
            }
        )
    }
}
