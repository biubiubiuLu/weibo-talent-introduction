package com.weibo.talentintroduction.auth.config

import com.weibo.talentintroduction.audit.controller.OperatorActionLogController
import com.weibo.talentintroduction.auth.controller.AuthController
import com.weibo.talentintroduction.campaign.controller.ExpertContactManagementController
import com.weibo.talentintroduction.campaign.controller.MeetingCalendarController
import com.weibo.talentintroduction.document.controller.ExpertDocumentAnalysisController
import com.weibo.talentintroduction.document.controller.ExpertDocumentBrowseController
import com.weibo.talentintroduction.document.controller.ExpertMaterialController
import com.weibo.talentintroduction.document.controller.ExpertMeetingRecordController
import com.weibo.talentintroduction.document.controller.ExpertMeetingVideoController
import com.weibo.talentintroduction.expert.controller.ExpertIndexController
import com.weibo.talentintroduction.expert.controller.ExpertManualProfileController
import com.weibo.talentintroduction.expert.controller.ExpertRoleController
import com.weibo.talentintroduction.expert.controller.ExpertSerialAndExportController
import com.weibo.talentintroduction.expert.controller.ExpertTemplateOverrideController
import com.weibo.talentintroduction.mail.controller.CalendarAttachmentController
import com.weibo.talentintroduction.mail.controller.ConversationTemplateController
import com.weibo.talentintroduction.mail.controller.DelayedManualReplyController
import com.weibo.talentintroduction.mail.controller.ExpertContactLocationController
import com.weibo.talentintroduction.mail.controller.ExpertContactNoteController
import com.weibo.talentintroduction.mail.controller.ExpertEmailAliasController
import com.weibo.talentintroduction.mail.controller.InboundMailSummaryController
import com.weibo.talentintroduction.mail.controller.MailAutomationController
import com.weibo.talentintroduction.mail.controller.MailReplyDraftController
import com.weibo.talentintroduction.mail.controller.MailReviewDraftController
import com.weibo.talentintroduction.mail.controller.MailSenderAccountController
import com.weibo.talentintroduction.mail.controller.MailboxAttachmentController
import com.weibo.talentintroduction.mail.controller.MailboxController
import com.weibo.talentintroduction.mail.controller.MailboxConversationController
import com.weibo.talentintroduction.mail.controller.MeetingConfirmationController
import com.weibo.talentintroduction.mail.controller.OutboundAttachmentController
import com.weibo.talentintroduction.mail.controller.ReplyIdentityController
import com.weibo.talentintroduction.mail.controller.TranslationController
import com.weibo.talentintroduction.mail.controller.UnmatchedInboundMailController
import com.weibo.talentintroduction.mail.service.ExpertMailPermissionGuard
import com.weibo.talentintroduction.rag.controller.RagFactAdminController
import com.weibo.talentintroduction.rag.controller.RagReplyController
import com.weibo.talentintroduction.reply.controller.ReplySnippetController
import com.weibo.talentintroduction.template.controller.MailComposeTemplateController
import org.springframework.web.method.HandlerMethod
import java.util.Locale

/**
 * 固定内置账号策略：
 * - `admin`：超管，全量权限。
 * - `fyl`：受限管理员，可查看全部专家，仅开放专家列表/收发件箱/会议日历三个 Tab；
 *   禁用导出/发现专家/回刷 ES/批量发送/全局自动回复/群消息以及普通人工发信；
 *   收发件箱可与超管共享更新草稿，并完全开放会议邀请与会议日历。
 * - `user1`：只读/授权账号，沿用既有邮箱受限宿主与逐专家授权守卫。
 *
 * 白名单按 `HandlerMethod.method.declaringClass + method.name + HTTP method` 精确匹配，
 * 绝不使用 URL 前缀放行（否则新映射会自动继承权限）。
 */
class MailReadAccessDeniedException(
    val code: String,
    override val message: String
) : RuntimeException(message)

object MailReadOnlyPolicy {

    /** 内置只读账号：只做精确匹配，不做大小写或前缀匹配。 */
    const val READER_USERNAME = "user1"

    /** 唯一超管账号：授权管理接口只接受该身份。 */
    const val ADMIN_USERNAME = "admin"

    /** 内置受限管理员账号：专家列表 + 收发件箱（仅更新草稿/发会议邀请）+ 会议日历。 */
    const val RESTRICTED_ADMIN_USERNAME = "fyl"

    const val ROLE_SUPER_ADMIN = "SUPER_ADMIN"
    const val ROLE_RESTRICTED_ADMIN = "RESTRICTED_ADMIN"
    const val ROLE_MAIL_READER = "MAIL_READER"

    /** reader 访问非白名单业务接口的默认拒绝码。 */
    const val READ_ONLY_FORBIDDEN = "READ_ONLY_FORBIDDEN"

    /** 受限管理员访问非白名单或禁发接口的默认拒绝码。 */
    const val RESTRICTED_ADMIN_FORBIDDEN = "RESTRICTED_ADMIN_FORBIDDEN"

    /** 邮件详情失权码（02 的详情准入使用；本步只固定常量与 403 映射）。 */
    const val MAIL_READ_FORBIDDEN = "MAIL_READ_FORBIDDEN"

    /** 授权管理接口非 admin 的拒绝码。 */
    const val ADMIN_REQUIRED = "ADMIN_REQUIRED"

    private data class AllowedHandler(
        val httpMethod: String,
        val declaringClass: Class<*>,
        val methodName: String
    )

    private val READER_ALLOWED_HANDLERS = listOf(
        AllowedHandler("POST", RagReplyController::class.java, "compose"),
        AllowedHandler("GET", MailboxConversationController::class.java, "list"),
        AllowedHandler("GET", MailboxConversationController::class.java, "messages"),
        AllowedHandler("GET", MailboxConversationController::class.java, "access"),
        AllowedHandler("POST", ReplyIdentityController::class.java, "inspect"),
        AllowedHandler("GET", MailboxConversationController::class.java, "pendingBadge"),
        AllowedHandler("POST", MailReviewDraftController::class.java, "create"),
        AllowedHandler("GET", MailReviewDraftController::class.java, "list"),
        AllowedHandler("GET", MailReviewDraftController::class.java, "detail"),
        AllowedHandler("PUT", MailReviewDraftController::class.java, "save"),
        AllowedHandler("POST", MailReviewDraftController::class.java, "submit"),
        AllowedHandler("POST", MailReviewDraftController::class.java, "withdraw"),
        AllowedHandler("DELETE", MailReviewDraftController::class.java, "delete"),
        AllowedHandler("POST", MailReviewDraftController::class.java, "comment"),
        AllowedHandler("GET", MailReviewDraftController::class.java, "events"),
        AllowedHandler("GET", ExpertContactLocationController::class.java, "countries"),
        AllowedHandler("GET", InboundMailSummaryController::class.java, "tagOptions"),
        AllowedHandler("POST", InboundMailSummaryController::class.java, "addTag"),
        AllowedHandler("POST", InboundMailSummaryController::class.java, "autoApplyTags"),
        AllowedHandler("DELETE", InboundMailSummaryController::class.java, "deleteTag"),
        AllowedHandler("POST", ExpertIndexController::class.java, "addTag"),
        AllowedHandler("POST", ExpertIndexController::class.java, "removeTag"),
        AllowedHandler("GET", ExpertIndexController::class.java, "getExpertProfile"),
        AllowedHandler("GET", ExpertManualProfileController::class.java, "get"),
        AllowedHandler("PATCH", ExpertManualProfileController::class.java, "patch"),
        AllowedHandler("POST", MeetingCalendarController::class.java, "create"),
        AllowedHandler("GET", MailReplyDraftController::class.java, "target"),
        AllowedHandler("PUT", MailReplyDraftController::class.java, "save"),
        AllowedHandler("GET", MailReplyDraftController::class.java, "detail"),
        AllowedHandler("DELETE", MailReplyDraftController::class.java, "discard"),
        AllowedHandler("GET", MailReplyDraftController::class.java, "list"),
        AllowedHandler("GET", MailReplyDraftController::class.java, "summaries"),
        AllowedHandler("GET", MeetingConfirmationController::class.java, "timeZones"),
        AllowedHandler("POST", TranslationController::class.java, "translate"),
        AllowedHandler("POST", AuthController::class.java, "logout")
    )

    private val RESTRICTED_ADMIN_ALLOWED_HANDLERS = listOf(
        // Auth
        AllowedHandler("POST", AuthController::class.java, "logout"),

        // 专家列表与详情（不含导出、发现/晋升/补采、回刷 ES、批量操作、人工发信）
        AllowedHandler("GET", ExpertIndexController::class.java, "listExperts"),
        AllowedHandler("GET", ExpertIndexController::class.java, "getEmailProviders"),
        AllowedHandler("GET", ExpertIndexController::class.java, "getRegions"),
        AllowedHandler("POST", ExpertIndexController::class.java, "addTag"),
        AllowedHandler("POST", ExpertIndexController::class.java, "removeTag"),
        AllowedHandler("GET", ExpertIndexController::class.java, "aggregateTags"),
        AllowedHandler("GET", ExpertIndexController::class.java, "getPerson"),
        AllowedHandler("GET", ExpertIndexController::class.java, "getTemplateVariables"),
        AllowedHandler("GET", ExpertIndexController::class.java, "getExpertProfile"),
        AllowedHandler("GET", ExpertRoleController::class.java, "listRoles"),
        AllowedHandler("GET", ExpertManualProfileController::class.java, "get"),
        AllowedHandler("PATCH", ExpertManualProfileController::class.java, "patch"),
        AllowedHandler("POST", ExpertSerialAndExportController::class.java, "batchQuerySerialNumbers"),
        AllowedHandler("GET", ExpertSerialAndExportController::class.java, "lookupSerialNumber"),
        AllowedHandler("PUT", ExpertSerialAndExportController::class.java, "updateSerialNumber"),
        AllowedHandler("GET", ExpertContactManagementController::class.java, "listContacts"),
        AllowedHandler("GET", ExpertContactManagementController::class.java, "getContactDetail"),
        AllowedHandler("POST", ExpertContactManagementController::class.java, "createManualHandoff"),
        AllowedHandler("POST", ExpertContactManagementController::class.java, "assignManualHandoff"),
        AllowedHandler("POST", ExpertContactManagementController::class.java, "completeManualHandoff"),
        AllowedHandler("POST", ExpertContactManagementController::class.java, "pauseAutoReply"),
        AllowedHandler("POST", ExpertContactManagementController::class.java, "resumeAutoReply"),
        AllowedHandler("POST", ExpertContactManagementController::class.java, "markFollowUp"),
        AllowedHandler("DELETE", ExpertContactManagementController::class.java, "unmarkFollowUp"),
        AllowedHandler("POST", ExpertContactManagementController::class.java, "promoteToApplication"),
        AllowedHandler("POST", ExpertContactManagementController::class.java, "promoteToCandidate"),
        AllowedHandler("POST", ExpertContactManagementController::class.java, "demoteToRaw"),
        AllowedHandler("POST", ExpertContactManagementController::class.java, "switchToManual"),
        AllowedHandler("POST", ExpertContactManagementController::class.java, "switchToAuto"),
        AllowedHandler("POST", ExpertContactManagementController::class.java, "changeOperatorStatus"),
        AllowedHandler("POST", ExpertContactManagementController::class.java, "changeIndexLevel"),
        AllowedHandler("POST", ExpertContactManagementController::class.java, "rebindSenderAccount"),
        AllowedHandler("POST", ExpertContactManagementController::class.java, "clearSenderChangeMark"),
        AllowedHandler("GET", ExpertContactManagementController::class.java, "listMailSendOptions"),
        AllowedHandler("POST", ExpertContactManagementController::class.java, "createMeetingSchedule"),
        AllowedHandler("PUT", ExpertContactManagementController::class.java, "updateMeetingSchedule"),
        AllowedHandler("POST", ExpertContactManagementController::class.java, "completeMeeting"),
        AllowedHandler("POST", ExpertContactManagementController::class.java, "cancelMeeting"),
        AllowedHandler("PUT", ExpertContactManagementController::class.java, "updateMaterialStatus"),
        AllowedHandler("GET", ExpertContactManagementController::class.java, "listMaterialRequests"),
        AllowedHandler("PUT", ExpertContactManagementController::class.java, "updateMaterialRequestStatus"),
        AllowedHandler("GET", ExpertContactNoteController::class.java, "get"),
        AllowedHandler("PUT", ExpertContactNoteController::class.java, "save"),
        AllowedHandler("GET", ExpertContactLocationController::class.java, "get"),
        AllowedHandler("PUT", ExpertContactLocationController::class.java, "save"),
        AllowedHandler("GET", ExpertContactLocationController::class.java, "timing"),
        AllowedHandler("GET", ExpertContactLocationController::class.java, "countries"),
        AllowedHandler("GET", ExpertMaterialController::class.java, "listMaterials"),
        AllowedHandler("POST", ExpertMaterialController::class.java, "requestTransfers"),
        AllowedHandler("POST", ExpertMaterialController::class.java, "uploadMaterial"),
        AllowedHandler("POST", ExpertMaterialController::class.java, "downloadZip"),
        AllowedHandler("POST", ExpertMaterialController::class.java, "reconcile"),
        AllowedHandler("PUT", ExpertMaterialController::class.java, "editFile"),
        AllowedHandler("DELETE", ExpertMaterialController::class.java, "deleteFile"),
        AllowedHandler("POST", ExpertMaterialController::class.java, "restoreFile"),
        AllowedHandler("POST", ExpertMaterialController::class.java, "parseFile"),
        AllowedHandler("GET", ExpertDocumentBrowseController::class.java, "listDocuments"),
        AllowedHandler("GET", ExpertDocumentBrowseController::class.java, "download"),
        AllowedHandler("GET", ExpertDocumentBrowseController::class.java, "preview"),
        AllowedHandler("POST", ExpertDocumentAnalysisController::class.java, "analyze"),
        AllowedHandler("GET", ExpertDocumentAnalysisController::class.java, "getResults"),
        AllowedHandler("PUT", ExpertDocumentAnalysisController::class.java, "updateField"),
        AllowedHandler("POST", ExpertDocumentAnalysisController::class.java, "addField"),
        AllowedHandler("DELETE", ExpertDocumentAnalysisController::class.java, "clearResults"),
        AllowedHandler("GET", ExpertMeetingRecordController::class.java, "list"),
        AllowedHandler("PUT", ExpertMeetingRecordController::class.java, "save"),
        AllowedHandler("POST", ExpertMeetingVideoController::class.java, "upload"),
        AllowedHandler("GET", ExpertMeetingVideoController::class.java, "list"),
        AllowedHandler("PATCH", ExpertMeetingVideoController::class.java, "rename"),
        AllowedHandler("GET", ExpertMeetingVideoController::class.java, "preview"),
        AllowedHandler("GET", ExpertMeetingVideoController::class.java, "download"),
        AllowedHandler("GET", OperatorActionLogController::class.java, "search"),
        AllowedHandler("GET", MailSenderAccountController::class.java, "listAccounts"),
        AllowedHandler("GET", MailSenderAccountController::class.java, "getAccount"),
        AllowedHandler("GET", MailComposeTemplateController::class.java, "list"),
        AllowedHandler("GET", MailComposeTemplateController::class.java, "gateFields"),
        AllowedHandler("GET", MailComposeTemplateController::class.java, "preview"),
        AllowedHandler("POST", MailComposeTemplateController::class.java, "previewDraft"),
        AllowedHandler("GET", ExpertTemplateOverrideController::class.java, "get"),
        AllowedHandler("GET", ExpertEmailAliasController::class.java, "listAliases"),
        AllowedHandler("POST", ExpertEmailAliasController::class.java, "addAlias"),
        AllowedHandler("DELETE", ExpertEmailAliasController::class.java, "deleteAlias"),

        // 收发件箱（不含批量发送、全局自动回复、群消息、普通人工发送/首次发信）
        AllowedHandler("GET", MailboxController::class.java, "list"),
        AllowedHandler("GET", MailboxController::class.java, "listByExpert"),
        AllowedHandler("GET", MailboxController::class.java, "detail"),
        AllowedHandler("GET", MailboxConversationController::class.java, "list"),
        AllowedHandler("GET", MailboxConversationController::class.java, "messages"),
        AllowedHandler("GET", MailboxConversationController::class.java, "access"),
        AllowedHandler("GET", MailboxConversationController::class.java, "pendingBadge"),
        AllowedHandler("PUT", MailboxConversationController::class.java, "follow"),
        AllowedHandler("DELETE", MailboxConversationController::class.java, "unfollow"),
        AllowedHandler("PUT", MailboxConversationController::class.java, "setProgressStatus"),
        AllowedHandler("PUT", MailboxConversationController::class.java, "dismissReplied"),
        AllowedHandler("GET", MailboxConversationController::class.java, "suspension"),
        AllowedHandler("PUT", MailboxConversationController::class.java, "suspend"),
        AllowedHandler("PATCH", MailboxConversationController::class.java, "updateSuspensionReason"),
        AllowedHandler("DELETE", MailboxConversationController::class.java, "resumeSuspension"),
        AllowedHandler("POST", MailAutomationController::class.java, "checkReplies"),
        AllowedHandler("GET", UnmatchedInboundMailController::class.java, "list"),
        AllowedHandler("GET", UnmatchedInboundMailController::class.java, "searchContacts"),
        AllowedHandler("POST", UnmatchedInboundMailController::class.java, "bindUnmatched"),
        AllowedHandler("POST", UnmatchedInboundMailController::class.java, "changeOperatorStatus"),
        AllowedHandler("POST", UnmatchedInboundMailController::class.java, "changeIndexLevel"),
        AllowedHandler("GET", UnmatchedInboundMailController::class.java, "getUnmatchedDetail"),
        AllowedHandler("POST", UnmatchedInboundMailController::class.java, "markResolved"),
        AllowedHandler("POST", UnmatchedInboundMailController::class.java, "cancelResolved"),
        AllowedHandler("POST", UnmatchedInboundMailController::class.java, "restoreAutoResponseToPending"),
        AllowedHandler("GET", UnmatchedInboundMailController::class.java, "previewAutoReply"),
        AllowedHandler("GET", UnmatchedInboundMailController::class.java, "suggestComposedReply"),
        AllowedHandler("POST", UnmatchedInboundMailController::class.java, "evaluateComposedReply"),
        AllowedHandler("POST", UnmatchedInboundMailController::class.java, "preflightEditedAiReply"),
        AllowedHandler("POST", UnmatchedInboundMailController::class.java, "polishComposedReply"),
        AllowedHandler("POST", UnmatchedInboundMailController::class.java, "aiReplyTurn"),
        AllowedHandler("POST", UnmatchedInboundMailController::class.java, "aiReplyTurnStream"),
        AllowedHandler("POST", UnmatchedInboundMailController::class.java, "cancelAiReplyGeneration"),
        // 会议邀请邮件复用此接口，控制器与服务层双闸门强制要求携带有效 meeting + previewAttachmentSha256
        AllowedHandler("POST", UnmatchedInboundMailController::class.java, "sendManualRichReply"),
        AllowedHandler("GET", MailboxAttachmentController::class.java, "listAttachments"),
        AllowedHandler("GET", MailboxAttachmentController::class.java, "download"),
        AllowedHandler("POST", OutboundAttachmentController::class.java, "upload"),
        AllowedHandler("GET", OutboundAttachmentController::class.java, "listBuiltin"),
        AllowedHandler("POST", OutboundAttachmentController::class.java, "addBuiltin"),
        AllowedHandler("GET", OutboundAttachmentController::class.java, "downloadDraft"),
        AllowedHandler("GET", OutboundAttachmentController::class.java, "downloadSentAttachment"),
        AllowedHandler("GET", CalendarAttachmentController::class.java, "download"),
        AllowedHandler("GET", ConversationTemplateController::class.java, "list"),
        AllowedHandler("POST", ConversationTemplateController::class.java, "preview"),
        AllowedHandler("GET", ReplySnippetController::class.java, "list"),
        AllowedHandler("POST", ReplyIdentityController::class.java, "inspect"),
        AllowedHandler("POST", ReplyIdentityController::class.java, "defaultsPreview"),
        AllowedHandler("GET", RagFactAdminController::class.java, "list"),
        AllowedHandler("POST", RagReplyController::class.java, "compose"),
        AllowedHandler("GET", InboundMailSummaryController::class.java, "tagOptions"),
        AllowedHandler("POST", InboundMailSummaryController::class.java, "addTag"),
        AllowedHandler("POST", InboundMailSummaryController::class.java, "autoApplyTags"),
        AllowedHandler("DELETE", InboundMailSummaryController::class.java, "deleteTag"),
        AllowedHandler("POST", TranslationController::class.java, "translate"),
        AllowedHandler("GET", MailReplyDraftController::class.java, "target"),
        AllowedHandler("PUT", MailReplyDraftController::class.java, "save"),
        AllowedHandler("GET", MailReplyDraftController::class.java, "detail"),
        AllowedHandler("DELETE", MailReplyDraftController::class.java, "discard"),
        AllowedHandler("GET", MailReplyDraftController::class.java, "list"),
        AllowedHandler("GET", MailReplyDraftController::class.java, "summaries"),
        AllowedHandler("GET", DelayedManualReplyController::class.java, "get"),
        AllowedHandler("GET", DelayedManualReplyController::class.java, "list"),
        AllowedHandler("GET", DelayedManualReplyController::class.java, "restore"),
        AllowedHandler("POST", DelayedManualReplyController::class.java, "cancel"),
        AllowedHandler("POST", DelayedManualReplyController::class.java, "retry"),

        // 会议日历与会议确认（完全开放）
        AllowedHandler("GET", MeetingCalendarController::class.java, "events"),
        AllowedHandler("GET", MeetingCalendarController::class.java, "event"),
        AllowedHandler("GET", MeetingCalendarController::class.java, "summaries"),
        AllowedHandler("POST", MeetingCalendarController::class.java, "create"),
        AllowedHandler("PUT", MeetingCalendarController::class.java, "update"),
        AllowedHandler("POST", MeetingCalendarController::class.java, "cancel"),
        AllowedHandler("GET", MeetingConfirmationController::class.java, "options"),
        AllowedHandler("GET", MeetingConfirmationController::class.java, "timeZones"),
        AllowedHandler("POST", MeetingConfirmationController::class.java, "preview")
    )

    fun isReader(username: String?): Boolean = username == READER_USERNAME

    fun isAdmin(username: String?): Boolean = username == ADMIN_USERNAME

    fun isRestrictedAdmin(username: String?): Boolean = username == RESTRICTED_ADMIN_USERNAME

    fun isAllowedLoginUsername(username: String?): Boolean =
        isAdmin(username) || isRestrictedAdmin(username) || isReader(username)

    /** 超管与受限管理员共用管理工作区（草稿、附件、收发件箱跟进/待处理/待答复/挂起）；user1 独立隔离。 */
    fun isSharedAdminWorkspace(username: String?): Boolean =
        isAdmin(username) || isRestrictedAdmin(username)

    fun workspaceOwnerOf(username: String?): String =
        if (isRestrictedAdmin(username)) ADMIN_USERNAME else username.orEmpty()

    fun roleOf(username: String?): String? = when {
        isAdmin(username) -> ROLE_SUPER_ADMIN
        isRestrictedAdmin(username) -> ROLE_RESTRICTED_ADMIN
        isReader(username) -> ROLE_MAIL_READER
        else -> null
    }

    /**
     * 授权管理接口的唯一身份闸门：非精确 admin（含匿名/reader/受限管理员/其他测试身份）一律
     * 抛出 [ADMIN_REQUIRED] 的权限异常，由 [com.weibo.talentintroduction.common.controller.GlobalExceptionHandler]
     * 固定映射为 403，不落 500。
     */
    fun requireAdmin(actorUsername: String?) {
        if (!isAdmin(actorUsername)) {
            throw MailReadAccessDeniedException(ADMIN_REQUIRED, "仅管理员可管理邮件查看授权")
        }
    }

    /**
     * reader 是否可访问该 handler。非 `HandlerMethod`（如静态资源）默认拒绝；
     * `OPTIONS` 保持原拦截器的直接放行语义。
     */
    fun isReaderAllowed(handler: Any?, httpMethod: String?): Boolean {
        if ("OPTIONS".equals(httpMethod, ignoreCase = true)) {
            return true
        }
        val handlerMethod = handler as? HandlerMethod ?: return false
        val verb = httpMethod?.uppercase(Locale.ROOT) ?: return false
        val method = handlerMethod.method
        return ExpertMailPermissionGuard.isResourceHandler(handler, verb) || READER_ALLOWED_HANDLERS.any { allowed ->
            allowed.httpMethod == verb &&
                allowed.declaringClass == method.declaringClass &&
                allowed.methodName == method.name
        }
    }

    /**
     * 受限管理员（fyl）是否可访问该 handler。非 `HandlerMethod` 默认拒绝；`OPTIONS` 放行。
     */
    fun isRestrictedAdminAllowed(handler: Any?, httpMethod: String?): Boolean {
        if ("OPTIONS".equals(httpMethod, ignoreCase = true)) {
            return true
        }
        val handlerMethod = handler as? HandlerMethod ?: return false
        val verb = httpMethod?.uppercase(Locale.ROOT) ?: return false
        val method = handlerMethod.method
        return RESTRICTED_ADMIN_ALLOWED_HANDLERS.any { allowed ->
            allowed.httpMethod == verb &&
                allowed.declaringClass == method.declaringClass &&
                allowed.methodName == method.name
        }
    }
}
