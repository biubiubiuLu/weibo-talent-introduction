package com.weibo.talentintroduction.auth.config

import com.fasterxml.jackson.databind.ObjectMapper
import com.weibo.talentintroduction.auth.domain.AdminUser
import com.weibo.talentintroduction.auth.service.AuthService
import com.weibo.talentintroduction.campaign.controller.ExpertContactManagementController
import com.weibo.talentintroduction.campaign.controller.MeetingCalendarController
import com.weibo.talentintroduction.expert.controller.ExpertIndexController
import com.weibo.talentintroduction.expert.controller.ExpertSerialAndExportController
import com.weibo.talentintroduction.expert.controller.ExpertTemplateOverrideController
import com.weibo.talentintroduction.mail.controller.BatchSendConfigController
import com.weibo.talentintroduction.mail.controller.ExpertEmailAliasController
import com.weibo.talentintroduction.mail.controller.ExpertInboundNotificationController
import com.weibo.talentintroduction.mail.controller.MailAutomationController
import com.weibo.talentintroduction.mail.controller.MailReplyDraftController
import com.weibo.talentintroduction.mail.controller.MailboxConversationController
import com.weibo.talentintroduction.mail.controller.MeetingConfirmationController
import com.weibo.talentintroduction.mail.controller.UnmatchedInboundMailController
import com.weibo.talentintroduction.mail.service.ExpertMailPermissionGuard
import com.weibo.talentintroduction.monitoring.controller.MailMonitoringController
import com.weibo.talentintroduction.rag.controller.RagFactAdminController
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.web.method.HandlerMethod
import java.time.LocalDateTime

class RestrictedAdminPolicyTest {

    private val authService = mock(AuthService::class.java)
    private val guard = mock(ExpertMailPermissionGuard::class.java)
    private val interceptor = AuthInterceptor(authService, ObjectMapper(), guard)

    private fun fylUser(): AdminUser {
        val now = LocalDateTime.now()
        return AdminUser(2L, "fyl", "hash", false, null, now, now)
    }

    private fun handler(clazz: Class<*>, methodName: String): HandlerMethod {
        val method = clazz.declaredMethods.first { it.name == methodName }
        return HandlerMethod(mock(clazz), method)
    }

    private fun check(verb: String, clazz: Class<*>, methodName: String): Pair<Boolean, Int> {
        `when`(authService.findUser("fyl")).thenReturn(fylUser())
        val req = MockHttpServletRequest(verb, "/api/test")
        req.getSession(true)!!.setAttribute(AuthSessionKeys.USERNAME, "fyl")
        val res = MockHttpServletResponse()
        val allowed = interceptor.preHandle(req, res, handler(clazz, methodName))
        return allowed to res.status
    }

    @Test
    fun `fyl can access contacts, mailbox drafts, check-replies, and meeting calendar & confirmation`() {
        assertTrue(check("GET", ExpertIndexController::class.java, "listExperts").first)
        assertTrue(check("GET", ExpertContactManagementController::class.java, "getContactDetail").first)
        assertTrue(check("GET", MailboxConversationController::class.java, "list").first)
        assertTrue(check("PUT", MailReplyDraftController::class.java, "save").first)
        assertTrue(check("POST", MailAutomationController::class.java, "checkReplies").first)
        assertTrue(check("GET", MeetingCalendarController::class.java, "events").first)
        assertTrue(check("POST", MeetingCalendarController::class.java, "create").first)
        assertTrue(check("POST", MeetingConfirmationController::class.java, "preview").first)
        assertTrue(check("POST", UnmatchedInboundMailController::class.java, "sendManualRichReply").first)
        assertTrue(check("GET", UnmatchedInboundMailController::class.java, "list").first)
        assertTrue(check("GET", UnmatchedInboundMailController::class.java, "searchContacts").first)
        assertTrue(check("POST", UnmatchedInboundMailController::class.java, "bindUnmatched").first)
        assertTrue(check("GET", ExpertEmailAliasController::class.java, "listAliases").first)
        assertTrue(check("GET", RagFactAdminController::class.java, "list").first)
        assertTrue(check("GET", ExpertTemplateOverrideController::class.java, "get").first)
    }

    @Test
    fun `fyl is denied export, discovery, ES backfill, bulk send, auto-reply bulk, group push, manual send, and other tabs`() {
        val deniedCases = listOf(
            Triple("POST", ExpertSerialAndExportController::class.java, "exportExcel"),
            Triple("POST", ExpertSerialAndExportController::class.java, "exportDesensitizedCv"),
            Triple("POST", ExpertIndexController::class.java, "backfillOperatorStatus"),
            Triple("POST", ExpertIndexController::class.java, "promoteEligibleRaw"),
            Triple("POST", ExpertContactManagementController::class.java, "bulkUpdateAutoReply"),
            Triple("POST", ExpertContactManagementController::class.java, "sendManualMail"),
            Triple("POST", MailboxConversationController::class.java, "conversationManualRichReply"),
            Triple("POST", MailboxConversationController::class.java, "conversationInitialRichMail"),
            Triple("PUT", ExpertInboundNotificationController::class.java, "updateSettings"),
            Triple("POST", BatchSendConfigController::class.java, "startManualExecution"),
            Triple("GET", MailMonitoringController::class.java, "overview")
        )
        for ((verb, clazz, methodName) in deniedCases) {
            val method = clazz.declaredMethods.firstOrNull { it.name == methodName } ?: continue
            `when`(authService.findUser("fyl")).thenReturn(fylUser())
            val req = MockHttpServletRequest(verb, "/api/test")
            req.getSession(true)!!.setAttribute(AuthSessionKeys.USERNAME, "fyl")
            val res = MockHttpServletResponse()
            val allowed = interceptor.preHandle(req, res, HandlerMethod(mock(clazz), method))
            assertFalse(allowed, "Expected $verb ${clazz.simpleName}#$methodName to be denied for fyl")
            assertEquals(403, res.status)
            assertTrue(res.contentAsString.contains(MailReadOnlyPolicy.RESTRICTED_ADMIN_FORBIDDEN))
        }
    }
}
