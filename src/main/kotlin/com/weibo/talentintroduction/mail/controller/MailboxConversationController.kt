package com.weibo.talentintroduction.mail.controller

import com.fasterxml.jackson.annotation.JsonInclude
import com.weibo.talentintroduction.auth.config.AuthSessionKeys
import com.weibo.talentintroduction.auth.config.MailReadOnlyPolicy
import com.weibo.talentintroduction.common.controller.ApiErrorResponse
import com.weibo.talentintroduction.mail.service.ExpertFollowService
import com.weibo.talentintroduction.mail.service.ExpertRepliedDismissalService
import com.weibo.talentintroduction.mail.service.MailboxConversationService
import com.weibo.talentintroduction.mail.service.ExpertMailAccessLevel
import com.weibo.talentintroduction.mail.service.MailboxHoldType
import com.weibo.talentintroduction.mail.service.MailboxProgressStatus
import com.weibo.talentintroduction.mail.service.MailboxSuspensionConflictException
import com.weibo.talentintroduction.mail.service.MailboxSuspensionRequest
import com.weibo.talentintroduction.mail.service.MailboxSuspensionService
import com.weibo.talentintroduction.mail.service.PendingMailOperationService
import com.weibo.talentintroduction.mail.service.PendingMailSendResult
import com.weibo.talentintroduction.mail.service.TagView
import com.weibo.talentintroduction.mail.service.MailReplyDraftRef
import com.weibo.talentintroduction.mail.service.MailReplyDraftException
import com.weibo.talentintroduction.mail.service.DelayedManualReplyException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import javax.servlet.http.HttpServletRequest

// ---------------------------------------------------------------------------
// 会话 summary/timeline API DTO（fast-p 07；与 00 总计划 API 契约逐字对齐）
// ---------------------------------------------------------------------------

data class ConversationLatestMessageItem(
    val source: String,
    val id: Long,
    val direction: String,
    val subject: String?,
    val preview: String?,
    val time: String,
    val sendStatus: String?
)

data class ConversationLatestInboundItem(
    val processingId: Long,
    val accountCode: String,
    val messageId: String?,
    val receivedAt: String
)

/**
 * 会话 summary 项：只含聚合口径与最新消息投影，绝不携带全量正文；
 * latestInbound.processingId 是真实 inbound_mail_processing.id（供可信工作台），
 * 绝不从 mail_record 推算。
 * expertTags：本页该专家的 ES 画像标签（I-6）。null = 未取得有效画像结果
 * （无 ORCID/层级非法/画像缺失/该层 ES 查询异常，前端不得显示为空）；[] = 画像已读取
 * 且确实没有标签。与消息 timeline.tags（邮件标签）完全分离。
 */
data class ConversationItemResponse(
    val contactId: Long,
    val name: String?,
    val email: String,
    val orcid: String,
    /** expert_contact 无机构列（DB 无 institution 存储）；恒 null，UI 自专家资料流程补充。 */
    val institution: String?,
    val accountCodes: List<String>,
    val followed: Boolean,
    val receivedCount: Long,
    val sentCount: Long,
    val failedCount: Long,
    val pendingCount: Long,
    val waitingReply: Boolean,
    val latestMessage: ConversationLatestMessageItem?,
    val latestInbound: ConversationLatestInboundItem?,
    val materialCount: Long,
    val expertTags: List<String>? = null,
    /**
     * 01 (I-1/I-3)：当前登录用户对该专家的真实挂起状态。旧响应/旧调用兼容默认 false；
     * 未挂起行的 suspendReason 恒 null，suspensionPendingCount 仍是跨账号真实待处理数。
     */
    val suspended: Boolean = false,
    val suspendReason: String? = null,
    val suspensionPendingCount: Long = 0,
    /**
     * 01 (I-1/I-4)：当前登录用户对该专家的真实三态标记（DB 真值）。
     * `followed` 恒等于 `progressStatus == FOLLOWING`；未标记行 = NONE。
     * 新增字段放参数尾部并默认从 `followed` 派生，只为旧构造点兼容 —— 真实 SQL 路径
     * （MailboxConversationService）必须显式传入同一份读取结果，绝不二次查询。
     */
    val progressStatus: MailboxProgressStatus =
        if (followed) MailboxProgressStatus.FOLLOWING else MailboxProgressStatus.NONE,
    val reviewPendingCount: Long = 0,
    /** Current user1 grant, also when viewed by admin. Not an admin capability flag. */
    val accessLevel: ExpertMailAccessLevel = ExpertMailAccessLevel.NONE,
    val ownDrafts: List<ConversationOwnDraft> = emptyList(),
    val operatorStatus: String? = null,
    val currentIndexLevel: String? = null,
    val displayPendingCount: Long = 0,
    val displayPendingOwner: String? = null,
    val displaySuspended: Boolean = false,
    val displaySuspendReason: String? = null,
    val delayedPendingCount: Long = 0,
    val emails: List<String> = emptyList(),
    val holdType: MailboxHoldType? = if (suspended) MailboxHoldType.SUSPENDED else null,
    val awaitingReply: Boolean = holdType == MailboxHoldType.AWAITING_REPLY,
    val boundRoleCode: String? = null,
    val boundRoleName: String? = null
)

/** Owner-scoped navigation only; bodies are loaded through the existing guarded draft endpoints. */
data class ConversationOwnDraft(val id: Long, val kind: String, val subject: String, val state: String)

/**
 * 01 (T2/I-1/I-2)：显式三态写入请求体。`status` 用枚举：非法值与缺失 status 都由
 * 既有 `HttpMessageNotReadableException` → 400 机制拒绝，不新增异常处理器。
 * username 永不出现在请求体（身份只取 Session）。
 */
data class MailboxProgressRequest(
    val status: MailboxProgressStatus
)

/**
 * 会话级人工回信请求（无来信路径，T3/I-4/I-6）：携带前端生成并随草稿保存的 requestId
 * （attempt 短键来源）与可空 accountScope（只约束服务端锚点查询，不直接决定发件账号）；
 * 不接收 senderAccountCode、qaRuleIds、RAG 或 assembly 字段 —— 联系人与锚点校验全部在
 * service，避免前端成为权限边界。
 *
 * 跟进邮件（followup I-2）：`anchorMailRecordId` 只作提示，service 必须重新读取
 * `mail_record` 并验证（同联系人/OUTBOUND/SENT/真实账号/scope），非法一律 422；null
 * 保持既有「最近成功发件」语义。
 */
data class ConversationManualRichReplyRequest(
    val requestId: String,
    val accountScope: String? = null,
    val anchorMailRecordId: Long? = null,
    val subject: String,
    val htmlBody: String,
    val textBody: String? = null,
    val operatorName: String? = null,
    val safetyWarningConfirmed: Boolean = false,
    val strongConfirmationText: String? = null,
    /**
     * 06 (I-1/I-2)：通用附件 id（用户选择顺序，04 上传产物）。默认空 = 既有纯文本回复
     * 形态逐字不变；非空时服务端按 (专家 + 会话身份) 重读 04 元数据与原件，失败在 claim
     * 之前以 400/404/409/413 返回。同一 requestId 重提时附件语义必须与原记录一致。
     */
    val attachmentIds: List<String> = emptyList(),
    val draftRef: MailReplyDraftRef? = null,
    val delayExpectedRevision: Long? = null,
    @get:JsonInclude(JsonInclude.Include.NON_EMPTY)
    val cc: List<String> = emptyList()
)

/**
 * 会话首次发信请求（0 来信 0 发信的联系人）：必须显式选择已启用的非模拟发件账号，
 * 复用人工富文本发信管线（变量渲染/安全确认/退订抑制/通用附件/草稿/60s 延迟发送）。
 */
data class ConversationInitialRichMailRequest(
    val requestId: String,
    val senderAccountCode: String,
    val subject: String,
    val htmlBody: String,
    val textBody: String? = null,
    val operatorName: String? = null,
    val safetyWarningConfirmed: Boolean = false,
    val strongConfirmationText: String? = null,
    val attachmentIds: List<String> = emptyList(),
    val draftRef: MailReplyDraftRef? = null,
    val delayExpectedRevision: Long? = null,
    @get:JsonInclude(JsonInclude.Include.NON_EMPTY)
    val cc: List<String> = emptyList()
)

data class ExternalContactCreateRequest(
    val email: String,
    val name: String? = null
)

data class ConversationInitialAccountItem(
    val accountCode: String,
    val senderEmail: String,
    val senderName: String
)

data class ConversationInitialOptionsResponse(
    val accounts: List<ConversationInitialAccountItem>
)

data class ConversationInitialCandidateItem(
    val contactId: Long,
    val name: String?,
    val email: String,
    val orcid: String,
    val currentStatus: String,
    val boundSenderAccountCode: String?,
    val sentCount: Long,
    val receivedCount: Long,
    val currentIndexLevel: String? = null
)

data class ConversationInitialCandidatesResponse(
    val items: List<ConversationInitialCandidateItem>
)

enum class ConversationProjection { FULL, SUMMARY, COUNT, TAGS, COUNTS }

data class ConversationListResponse(
    val items: List<ConversationItemResponse>,
    val total: Long,
    val page: Int,
    val size: Int,
    val reviewPendingTotal: Long = 0,
    @get:com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    val filterCounts: ConversationFilterCounts? = null,
    val serverNowMs: Long = System.currentTimeMillis(),
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val expertTagsByContact: Map<Long, List<String>?>? = null,
    val materialCoverage: Map<Long, Set<String>> = emptyMap()
)

data class ConversationFilterCounts(
    val user1FullExpertCount: Long,
    val pendingReviewDraftCount: Long
)

data class ConversationMessageItemResponse(
    val source: String,
    val id: Long,
    val contactId: Long,
    val direction: String,
    val accountCode: String?,
    val subject: String?,
    val body: String?,
    val cleanedBody: String?,
    val eventAt: String,
    val sendStatus: String?,
    val processStatus: String?,
    val attachmentCount: Int,
    val firstAttachmentNames: List<String>,
    val messageId: String?,
    val inReplyTo: String?,
    /**
     * 当前窗口真实邮件标签（I-3）：只有 INBOUND_PROCESSING 消息填充（[TagView] 直出，
     * child 02 不再逐封请求 /thread）；OUTBOUND 恒为空数组——绝不按 source_inbound_id
     * 或数值巧合映射。
     */
    val tags: List<TagView> = emptyList(),
    /** 03 (I-4)：单独日历附件元数据；末尾可空默认 null 保持既有构造点不变。 */
    val calendarAttachment: ConversationCalendarAttachment? = null,
    /**
     * 06 (I-3)：该已发消息真实存档的人工通用附件（05 快照）。默认空数组 = 非
     * `MAIL_RECORD + OUTBOUND + MANUAL_RICH_REPLY + SENT` 行、无附件或快照损坏；
     * 与 03 的 calendarAttachment、入站材料口径的 attachmentCount/firstAttachmentNames
     * 三者互相独立，绝不混用。
     */
    val outboundAttachments: List<ConversationOutboundAttachment> = emptyList(),
    val delayedReply: com.weibo.talentintroduction.mail.service.DelayedManualReplyView? = null,
    /** Attachment presence; READ receives display metadata but no identifiers or download URLs. */
    val hasAttachments: Boolean = false,
    @get:JsonInclude(JsonInclude.Include.NON_EMPTY)
    val ccRecipients: List<String> = emptyList()
)

data class ConversationMessageListResponse(
    val items: List<ConversationMessageItemResponse>,
    val nextBefore: String?,
    val hasMore: Boolean,
    val accessLevel: ExpertMailAccessLevel = ExpertMailAccessLevel.NONE,
    val serverNowMs: Long = System.currentTimeMillis(),
    val boundSenderAccountCode: String? = null,
    val hasSentOutbound: Boolean = false,
    val hasInbound: Boolean = false,
    val currentIndexLevel: String? = null,
    val boundRoleCode: String? = null,
    val boundRoleName: String? = null
)

/**
 * 03 (I-4)：单独日历附件元数据（独立于专家材料的 attachmentCount/firstAttachmentNames）。
 * 只可能出现在 MAIL_RECORD+OUTBOUND+SENT 行；downloadUrl 指向 GET calendar-attachment
 * （原件字节与预览/SMTP 相同，child 04 不重新渲染）。READ 省略 downloadUrl；旧行/非 SENT/损坏快照恒为 null。
 */
data class ConversationCalendarAttachment(
    val filename: String,
    val byteLength: Int,
    @get:JsonInclude(JsonInclude.Include.NON_EMPTY)
    val downloadUrl: String
)

/**
 * 06 (I-3/I-4)：已发消息的人工通用附件元数据（来自 05 存档快照，只读）。
 *
 * 只可能出现在 `MAIL_RECORD + OUTBOUND + MANUAL_RICH_REPLY + SENT` 行；downloadUrl 由
 * 服务端按固定路径构建（消息归属下载端点），客户端不得自行拼接、也不得拿任意上传 id
 * 当已发附件下载。READ 省略 id 和 downloadUrl，保留展示字段。列表顺序 = 当时发送的选择顺序。
 */
data class ConversationOutboundAttachment(
    @get:JsonInclude(JsonInclude.Include.NON_EMPTY)
    val id: String,
    val filename: String,
    val contentType: String,
    val byteLength: Long,
    @get:JsonInclude(JsonInclude.Include.NON_EMPTY)
    val downloadUrl: String
)

/**
 * 专家会话查询与关注（fast-p 07）。身份沿现有 Session（AUTH_USERNAME）：
 * 关注只属于当前登录用户（I-3），body 永不携带 username；PUT 置 true / DELETE 置
 * false 均幂等。GET 仅读 MySQL（summary 先 DB 聚合专家再分页；timeline 只加载当前
 * 专家），绝不调用 IMAP。未登录由 AuthInterceptor 拦截（所有 /api/ 路径），此处对缺登录的
 * 关注写入再作 401 防御（auth 关闭的测试/非生产上下文亦不静默放行）。
 */
@RestController
@RequestMapping("/api/mail/mailbox/conversations")
class MailboxConversationController(
    private val conversationService: MailboxConversationService,
    private val expertFollowService: ExpertFollowService,
    private val expertRepliedDismissalService: ExpertRepliedDismissalService,
    private val pendingMailOperationService: PendingMailOperationService,
    // Independent suspension service; level projection does not change its behavior.
    private val mailboxSuspensionService: MailboxSuspensionService,
    private val externalMailContactService: com.weibo.talentintroduction.mail.service.ExternalMailContactService? = null
) {
    @GetMapping("/{contactId}/access")
    fun access(request: HttpServletRequest, @PathVariable contactId: Long): Any =
        mapOf("accessLevel" to conversationService.currentAccess(contactId, sessionUsername(request)))

    @GetMapping
    fun list(
        request: HttpServletRequest,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "20") size: Int,
        @RequestParam(required = false) q: String?,
        @RequestParam(defaultValue = "false") followed: Boolean,
        @RequestParam(defaultValue = "false") repliedOnly: Boolean,
        @RequestParam(defaultValue = "false") pendingOnly: Boolean,
        @RequestParam(defaultValue = "false") waitingReply: Boolean,
        @RequestParam(required = false) accountCode: String?,
        @RequestParam(required = false) direction: String?,
        @RequestParam(required = false) startDate: String?,
        @RequestParam(required = false) endDate: String?,
        @RequestParam(required = false) subject: String?,
        @RequestParam(required = false) label: String?,
        @RequestParam(required = false) recipientEmail: String?,
        @RequestParam(required = false) keyword: String?,
        @RequestParam(defaultValue = "false") suspendedOnly: Boolean,
        /** 01 (T3/I-4)：只看已提供三态标记的专家；默认 false 保持既有调用兼容。 */
        @RequestParam(defaultValue = "false") providedOnly: Boolean,
        @RequestParam(defaultValue = "false") awaitingReplyOnly: Boolean = false,
        @RequestParam(defaultValue = "false") reviewPendingOnly: Boolean = false,
        @RequestParam(defaultValue = "ALL") expertScope: String = "ALL",
        @RequestParam(defaultValue = "ALL") accessLevel: String = "ALL",
        @RequestParam(defaultValue = "false") draftsOnly: Boolean = false,
        @RequestParam(defaultValue = "FULL") projection: ConversationProjection = ConversationProjection.FULL,
        @RequestParam(defaultValue = "false") staleFollowUpOnly: Boolean = false,
        @RequestParam(defaultValue = "ALL") meetingFilter: String = "ALL",
        @RequestParam(defaultValue = "DEFAULT") sortBy: String = "DEFAULT",
        @RequestParam(required = false) boundRole: String? = null,
        @RequestParam(required = false) materialFilter: String? = null
    ): ConversationListResponse = conversationService.listConversations(
        username = sessionUsername(request),
        q = q,
        followed = followed,
        repliedOnly = repliedOnly,
        pendingOnly = pendingOnly,
        waitingReply = waitingReply,
        accountCode = accountCode,
        direction = direction,
        startDate = conversationService.parseDate(startDate, "startDate"),
        endDate = conversationService.parseDate(endDate, "endDate"),
        subject = subject,
        label = label,
        recipientEmail = recipientEmail,
        keyword = keyword,
        page = page,
        size = size,
        suspendedOnly = suspendedOnly,
        providedOnly = providedOnly,
        awaitingReplyOnly = awaitingReplyOnly,
        reviewPendingOnly = reviewPendingOnly,
        expertScope = expertScope,
        accessLevel = accessLevel,
        draftsOnly = draftsOnly,
        projection = projection,
        staleFollowUpOnly = staleFollowUpOnly,
        meetingFilter = meetingFilter,
        sortBy = sortBy,
        boundRole = boundRole,
        materialFilter = materialFilter
    )

    @GetMapping("/{contactId}/messages")
    fun messages(
        // 02 (I-2)：身份只取 Session，绝不从 query/body 读取；Service 内部据此做准入。
        request: HttpServletRequest,
        @PathVariable contactId: Long,
        @RequestParam(defaultValue = "50") limit: Int,
        @RequestParam(required = false) before: String?,
        @RequestParam(required = false) accountCode: String?
    ): ConversationMessageListResponse = conversationService.listMessages(
        contactId = contactId,
        accountCode = accountCode,
        beforeCursor = before,
        limit = limit,
        username = sessionUsername(request)
    )

    @PutMapping("/{contactId}/follow")
    fun follow(
        request: HttpServletRequest,
        @PathVariable contactId: Long
    ): ResponseEntity<Any> {
        val username = sessionUsername(request)
            ?: return unauthorized()
        return ResponseEntity.ok(expertFollowService.setFollowed(MailReadOnlyPolicy.workspaceOwnerOf(username), contactId, true))
    }

    // ------------------------------------------------------------------
    // 01 (T2/I-1/I-2/I-3)：显式三态标记 PUT。身份只取 Session（body 不含 username）；
    // 空白用户名 401、未知专家 404、非法/缺失 status 由枚举绑定 400，失败不写表。
    // 200 回包逐字 { contactId, progressStatus, followed }（主计划接口契约，child 02 消费）。
    // ------------------------------------------------------------------

    @PutMapping("/{contactId}/progress-status")
    fun setProgressStatus(
        request: HttpServletRequest,
        @PathVariable contactId: Long,
        @RequestBody body: MailboxProgressRequest
    ): ResponseEntity<Any> {
        val username = sessionUsername(request)
        if (username == null || username.isBlank()) {
            return unauthorized()
        }
        return ResponseEntity.ok(
            expertFollowService.setProgressStatus(MailReadOnlyPolicy.workspaceOwnerOf(username), contactId, body.status)
        )
    }

    @PutMapping("/{contactId}/replied-dismissal")
    fun dismissReplied(
        request: HttpServletRequest,
        @PathVariable contactId: Long
    ): ResponseEntity<Any> {
        val username = sessionUsername(request) ?: return unauthorized()
        return ResponseEntity.ok(expertRepliedDismissalService.dismiss(MailReadOnlyPolicy.workspaceOwnerOf(username), contactId))
    }

    // ------------------------------------------------------------------
    // 01 (T2/I-1/I-2/I-5)：显式挂起/取消。身份只取 Session（username 永不来自 body/query）；
    // 不存在 404、无未处理不能新挂起 409、非法输入 400、未登录 401。状态对象固定
    // { contactId, suspended, suspendReason, suspensionPendingCount, followed }（child 02 消费）。
    // ------------------------------------------------------------------

    @GetMapping("/pending-badge")
    fun pendingBadge(request: HttpServletRequest): ResponseEntity<Any> {
        val username = sessionUsername(request) ?: return unauthorized()
        return ResponseEntity.ok(mailboxSuspensionService.pendingBadge(MailReadOnlyPolicy.workspaceOwnerOf(username)))
    }

    @PatchMapping("/{contactId}/suspension/reason")
    fun updateSuspensionReason(
        request: HttpServletRequest,
        @PathVariable contactId: Long,
        @RequestBody body: MailboxSuspensionRequest
    ): ResponseEntity<Any> {
        val username = sessionUsername(request) ?: return unauthorized()
        return try {
            ResponseEntity.ok(mailboxSuspensionService.updateReason(MailReadOnlyPolicy.workspaceOwnerOf(username), contactId, body.reason))
        } catch (ex: MailboxSuspensionConflictException) {
            ResponseEntity.status(HttpStatus.CONFLICT)
                .body<Any>(ApiErrorResponse("CONFLICT", ex.message ?: "无法更新原因", HttpStatus.CONFLICT.reasonPhrase))
        }
    }

    @GetMapping("/{contactId}/suspension")
    fun suspension(
        request: HttpServletRequest,
        @PathVariable contactId: Long
    ): ResponseEntity<Any> {
        val username = sessionUsername(request) ?: return unauthorized()
        return ResponseEntity.ok(mailboxSuspensionService.get(MailReadOnlyPolicy.workspaceOwnerOf(username), contactId))
    }

    @PutMapping("/{contactId}/suspension")
    fun suspend(
        request: HttpServletRequest,
        @PathVariable contactId: Long,
        // 缺省 body（或 reason 缺省）按 null；username 不在此 DTO。
        @RequestBody(required = false) body: MailboxSuspensionRequest? = null
    ): ResponseEntity<Any> {
        val username = sessionUsername(request) ?: return unauthorized()
        return try {
            ResponseEntity.ok(
                mailboxSuspensionService.suspend(
                    username = MailReadOnlyPolicy.workspaceOwnerOf(username),
                    contactId = contactId,
                    rawReason = body?.reason,
                    holdType = body?.holdType ?: MailboxHoldType.SUSPENDED
                )
            )
        } catch (ex: MailboxSuspensionConflictException) {
            // GlobalExceptionHandler 的 Exception handler 会把 ResponseStatusException 吞成
            // 500，因此冲突在边界显式映射为 409（统一 ApiErrorResponse 形状）。
            ResponseEntity.status(HttpStatus.CONFLICT)
                .body<Any>(ApiErrorResponse("CONFLICT", ex.message ?: "无法挂起", HttpStatus.CONFLICT.reasonPhrase))
        }
    }

    @DeleteMapping("/{contactId}/suspension")
    fun resumeSuspension(
        request: HttpServletRequest,
        @PathVariable contactId: Long
    ): ResponseEntity<Any> {
        val username = sessionUsername(request) ?: return unauthorized()
        return ResponseEntity.ok(mailboxSuspensionService.resume(MailReadOnlyPolicy.workspaceOwnerOf(username), contactId))
    }

    // ------------------------------------------------------------------
    // 会话级人工回信（无来信路径，T3）：自由 subject/body 外发到最近真实 SENT 出站锚点。
    // 只用窄 DTO 转发；联系人/锚点/账号/安全校验全部在 service（I-6），controller 不
    // 引入前端可选的账号/QA/RAG 字段。Auth 由 AuthInterceptor 统一拦截（/api/**）。
    // ------------------------------------------------------------------

    @PostMapping("/{contactId}/manual-rich-reply")
    fun conversationManualRichReply(
        @PathVariable contactId: Long,
        @RequestBody body: ConversationManualRichReplyRequest,
        // 06 (I-1)：通用附件身份只取会话（AuthInterceptor 保证生产必已登录）；无附件请求
        // 完全不依赖它，直接调用（测试/内部）可省略。
        servletRequest: HttpServletRequest? = null
    ): PendingMailSendResult = pendingMailOperationService.sendConversationManualRichReply(
        contactId = contactId,
        requestId = body.requestId,
        accountScope = body.accountScope,
        anchorMailRecordId = body.anchorMailRecordId,
        subject = body.subject,
        htmlBody = body.htmlBody,
        textBody = body.textBody,
        operatorName = body.operatorName,
        safetyWarningConfirmed = body.safetyWarningConfirmed,
        strongConfirmationText = body.strongConfirmationText,
        // 06 (I-1/I-2)：附件 id 与会话身份；identity 绝不取请求体 operatorName。
        attachmentIds = body.attachmentIds,
        authenticatedUsername = servletRequest?.let { sessionUsername(it) },
        draftRef = body.draftRef,
        delayExpectedRevision = body.delayExpectedRevision,
        cc = body.cc
    )

    @GetMapping("/initial-options")
    fun initialOptions(request: HttpServletRequest): ConversationInitialOptionsResponse =
        conversationService.listInitialOptions(sessionUsername(request))

    @GetMapping("/initial-candidates")
    fun initialCandidates(
        request: HttpServletRequest,
        @RequestParam(required = false) q: String?,
        @RequestParam(defaultValue = "20") limit: Int
    ): ConversationInitialCandidatesResponse =
        conversationService.searchInitialCandidates(sessionUsername(request), q, limit)

    @PostMapping("/external-contacts")
    fun createExternalContact(
        request: HttpServletRequest,
        @RequestBody body: ExternalContactCreateRequest
    ): ConversationInitialCandidateItem =
        requireNotNull(externalMailContactService) { "External contact service is not wired" }
            .findOrCreateExternalContact(sessionUsername(request), body.email, body.name)

    @PostMapping("/{contactId}/initial-rich-mail")
    fun conversationInitialRichMail(
        @PathVariable contactId: Long,
        @RequestBody body: ConversationInitialRichMailRequest,
        servletRequest: HttpServletRequest? = null
    ): PendingMailSendResult = pendingMailOperationService.sendConversationInitialRichMail(
        contactId = contactId,
        requestId = body.requestId,
        senderAccountCode = body.senderAccountCode,
        subject = body.subject,
        htmlBody = body.htmlBody,
        textBody = body.textBody,
        operatorName = body.operatorName,
        safetyWarningConfirmed = body.safetyWarningConfirmed,
        strongConfirmationText = body.strongConfirmationText,
        attachmentIds = body.attachmentIds,
        authenticatedUsername = servletRequest?.let { sessionUsername(it) },
        draftRef = body.draftRef,
        delayExpectedRevision = body.delayExpectedRevision,
        cc = body.cc
    )

    @ExceptionHandler(MailReplyDraftException::class)
    fun draftError(ex: MailReplyDraftException): ResponseEntity<Any> = ResponseEntity.status(ex.status).body(
        mapOf("code" to ex.code,"message" to ex.message,"currentVersion" to ex.currentVersion,"currentState" to ex.currentState))

    @ExceptionHandler(DelayedManualReplyException::class)
    fun delayedError(ex: DelayedManualReplyException): ResponseEntity<Any> = ResponseEntity.status(ex.status).body(
        mapOf("code" to ex.code, "message" to ex.message))

    @DeleteMapping("/{contactId}/follow")
    fun unfollow(
        request: HttpServletRequest,
        @PathVariable contactId: Long
    ): ResponseEntity<Any> {
        val username = sessionUsername(request)
            ?: return unauthorized()
        return ResponseEntity.ok(expertFollowService.setFollowed(MailReadOnlyPolicy.workspaceOwnerOf(username), contactId, false))
    }

    private fun sessionUsername(request: HttpServletRequest): String? =
        request.getSession(false)
            ?.getAttribute(AuthSessionKeys.USERNAME) as? String

    private fun unauthorized(): ResponseEntity<Any> = ResponseEntity
        .status(HttpStatus.UNAUTHORIZED)
        .body<Any>(ApiErrorResponse("UNAUTHORIZED", "未登录", null))
}
