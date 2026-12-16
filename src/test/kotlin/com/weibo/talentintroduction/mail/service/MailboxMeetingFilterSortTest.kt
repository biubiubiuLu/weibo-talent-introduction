package com.weibo.talentintroduction.mail.service

import com.weibo.talentintroduction.auth.config.AuthSessionKeys
import com.weibo.talentintroduction.campaign.repository.ExpertContactRepository
import com.weibo.talentintroduction.document.service.ExpertMaterialService
import com.weibo.talentintroduction.expert.service.ExpertSearchService
import com.weibo.talentintroduction.mail.controller.ConversationListResponse
import com.weibo.talentintroduction.mail.controller.ConversationProjection
import com.weibo.talentintroduction.mail.controller.MailboxConversationController
import com.weibo.talentintroduction.mail.domain.MailSenderAccount
import com.weibo.talentintroduction.mail.repository.MailRecordRepository
import com.weibo.talentintroduction.mail.repository.MailSenderAccountRepository
import com.weibo.talentintroduction.mail.repository.MailboxConversationRepository
import com.weibo.talentintroduction.mail.repository.MailboxConversationRepository.ConversationFilter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.ArgumentCaptor
import org.mockito.Mockito
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.mock.web.MockHttpServletRequest

class MailboxMeetingFilterSortTest {

    private fun <T> captureObj(captor: ArgumentCaptor<T>, fallback: T): T {
        captor.capture()
        return fallback
    }

    private fun <T> eqObj(value: T): T {
        Mockito.eq(value)
        return value
    }

    private fun <T> anyObj(fallback: T): T {
        Mockito.any<T>()
        return fallback
    }

    private fun capturePageSql(filter: ConversationFilter): String {
        val jdbc = Mockito.mock(NamedParameterJdbcTemplate::class.java)
        val sqlCaptor = ArgumentCaptor.forClass(String::class.java)
        val dummyMapper = RowMapper<MailboxConversationRepository.ConversationSummarySqlRow> { _, _ ->
            error("unused")
        }
        Mockito.`when`(
            jdbc.query(
                captureObj(sqlCaptor, ""),
                anyObj(MapSqlParameterSource()),
                anyObj(dummyMapper)
            )
        ).thenReturn(emptyList())

        val repo = MailboxConversationRepository(jdbc)
        repo.pageConversations(username = "admin", filter = filter, size = 20, offset = 0L)
        return sqlCaptor.value
    }

    @Test
    fun `HAS_MEETING with MEETING_TIME_DESC filters active calendar events and sorts by MAX starts_at_utc DESC without pendingFirst`() {
        val sql = capturePageSql(
            ConversationFilter(
                accountCodes = listOf("acc-1"),
                meetingFilter = "HAS_MEETING",
                sortBy = "MEETING_TIME_DESC"
            )
        )
        assertTrue(sql.contains("EXISTS (\n    SELECT 1 FROM meeting_calendar_event mce_filter") ||
            sql.contains("SELECT 1 FROM meeting_calendar_event mce_filter"))
        assertTrue(sql.contains("mce_filter.status = 'ACTIVE'"))
        assertFalse(sql.contains("NOT EXISTS (\n    SELECT 1 FROM meeting_calendar_event mce_filter"))
        assertTrue(sql.contains("SELECT MAX(mce_sort.starts_at_utc) FROM meeting_calendar_event mce_sort"))
        assertTrue(sql.contains("DESC, u.expert_contact_id DESC"))
        assertFalse(sql.contains("SUM(u.pending_flag) > 0"), "按会议时间排序时不应叠加 pendingFirst 置顶")
    }

    @Test
    fun `NO_MEETING with MEETING_TIME_ASC uses NOT EXISTS and sorts by MIN starts_at_utc ASC`() {
        val sql = capturePageSql(
            ConversationFilter(
                accountCodes = listOf("acc-1"),
                meetingFilter = "NO_MEETING",
                sortBy = "MEETING_TIME_ASC"
            )
        )
        assertTrue(sql.contains("NOT EXISTS ("))
        assertTrue(sql.contains("SELECT 1 FROM meeting_calendar_event mce_filter"))
        assertTrue(sql.contains("SELECT MIN(mce_sort.starts_at_utc) FROM meeting_calendar_event mce_sort"))
        assertTrue(sql.contains("ASC, u.expert_contact_id DESC"))
    }

    @Test
    fun `q search predicate matches expert_email_alias in addition to name and primary email`() {
        val sql = capturePageSql(
            ConversationFilter(
                accountCodes = listOf("acc-1"),
                q = "alias@example.edu"
            )
        )
        assertTrue(sql.contains("SELECT 1 FROM expert_email_alias eea_q"))
        assertTrue(sql.contains("eea_q.email LIKE CONCAT('%', :q, '%')"))
    }

    @Test
    fun `service normalizes and validates meetingFilter and sortBy`() {
        val repo = Mockito.mock(MailboxConversationRepository::class.java)
        val senderRepo = Mockito.mock(MailSenderAccountRepository::class.java)
        val contactRepo = Mockito.mock(ExpertContactRepository::class.java)
        val materialService = Mockito.mock(ExpertMaterialService::class.java)
        val tagService = Mockito.mock(InboundMailTagService::class.java)
        val searchService = Mockito.mock(ExpertSearchService::class.java)
        val mailRecordRepo = Mockito.mock(MailRecordRepository::class.java)
        val readAccessService = Mockito.mock(ExpertMailReadAccessService::class.java)

        Mockito.`when`(
            senderRepo.findAllByAccountCodeNot(MailSenderAccountService.SIMULATOR_ACCOUNT_CODE)
        ).thenReturn(
            listOf(
                MailSenderAccount(
                    id = 1L,
                    accountCode = "acc-1",
                    senderEmail = "acc1@example.com",
                    senderName = "Acc 1",
                    senderTitle = null,
                    senderDisplayName = "Acc 1",
                    teamName = null,
                    countryName = null,
                    smtpHost = "smtp.example.com",
                    smtpPort = 465,
                    smtpUsername = "acc1@example.com",
                    smtpPassword = "secret",
                    imapHost = "imap.example.com",
                    imapPort = 993,
                    imapUsername = "acc1@example.com",
                    imapPassword = "secret",
                    enabled = true
                )
            )
        )
        val filterCaptor = ArgumentCaptor.forClass(ConversationFilter::class.java)
        Mockito.`when`(
            repo.countConversations(eqObj("admin"), captureObj(filterCaptor, ConversationFilter(emptyList())))
        ).thenReturn(0L)

        val service = MailboxConversationService(
            repository = repo,
            senderAccountRepository = senderRepo,
            expertContactRepository = contactRepo,
            expertMaterialService = materialService,
            inboundMailTagService = tagService,
            expertSearchService = searchService,
            mailRecordRepository = mailRecordRepo,
            readAccessService = readAccessService
        )

        service.listConversations(
            username = "admin",
            q = null,
            followed = false,
            repliedOnly = false,
            pendingOnly = false,
            waitingReply = false,
            accountCode = null,
            direction = null,
            startDate = null,
            endDate = null,
            subject = null,
            label = null,
            recipientEmail = null,
            keyword = null,
            page = 0,
            size = 20,
            projection = ConversationProjection.COUNT,
            meetingFilter = "has_meeting",
            sortBy = "meeting_time_asc"
        )

        assertEquals("HAS_MEETING", filterCaptor.value.meetingFilter)
        assertEquals("MEETING_TIME_ASC", filterCaptor.value.sortBy)

        assertThrows(IllegalArgumentException::class.java) {
            service.listConversations(
                username = "admin", q = null, followed = false, repliedOnly = false, pendingOnly = false,
                waitingReply = false, accountCode = null, direction = null, startDate = null, endDate = null,
                subject = null, label = null, recipientEmail = null, keyword = null, page = 0, size = 20,
                meetingFilter = "INVALID"
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            service.listConversations(
                username = "admin", q = null, followed = false, repliedOnly = false, pendingOnly = false,
                waitingReply = false, accountCode = null, direction = null, startDate = null, endDate = null,
                subject = null, label = null, recipientEmail = null, keyword = null, page = 0, size = 20,
                sortBy = "INVALID"
            )
        }
    }

    @Test
    fun `controller forwards meetingFilter and sortBy to service`() {
        val service = Mockito.mock(MailboxConversationService::class.java)
        Mockito.`when`(
            service.listConversations(
                username = "admin", q = null, followed = false, repliedOnly = false, pendingOnly = false,
                waitingReply = false, accountCode = null, direction = null, startDate = null, endDate = null,
                subject = null, label = null, recipientEmail = null, keyword = null, page = 0, size = 20,
                suspendedOnly = false, providedOnly = false, awaitingReplyOnly = false, reviewPendingOnly = false,
                expertScope = "ALL", accessLevel = "ALL", draftsOnly = false,
                projection = ConversationProjection.SUMMARY, staleFollowUpOnly = false,
                meetingFilter = "HAS_MEETING", sortBy = "MEETING_TIME_DESC"
            )
        ).thenReturn(ConversationListResponse(emptyList(), 2L, 0, 20))

        val controller = MailboxConversationController(
            conversationService = service,
            expertFollowService = Mockito.mock(ExpertFollowService::class.java),
            expertRepliedDismissalService = Mockito.mock(ExpertRepliedDismissalService::class.java),
            pendingMailOperationService = Mockito.mock(PendingMailOperationService::class.java),
            mailboxSuspensionService = Mockito.mock(MailboxSuspensionService::class.java)
        )
        val req = MockHttpServletRequest()
        req.session!!.setAttribute(AuthSessionKeys.USERNAME, "admin")

        val res = controller.list(
            request = req,
            page = 0,
            size = 20,
            q = null,
            followed = false,
            repliedOnly = false,
            pendingOnly = false,
            waitingReply = false,
            accountCode = null,
            direction = null,
            startDate = null,
            endDate = null,
            subject = null,
            label = null,
            recipientEmail = null,
            keyword = null,
            suspendedOnly = false,
            providedOnly = false,
            projection = ConversationProjection.SUMMARY,
            meetingFilter = "HAS_MEETING",
            sortBy = "MEETING_TIME_DESC"
        )
        assertEquals(2L, res.total)
    }
}
