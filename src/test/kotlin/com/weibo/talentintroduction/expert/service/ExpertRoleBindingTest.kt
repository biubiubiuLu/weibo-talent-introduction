package com.weibo.talentintroduction.expert.service

import com.weibo.talentintroduction.audit.service.OperatorActionLogService
import com.weibo.talentintroduction.auth.config.AuthSessionKeys
import com.weibo.talentintroduction.auth.config.MailReadAccessDeniedException
import com.weibo.talentintroduction.auth.config.MailReadOnlyPolicy
import com.weibo.talentintroduction.campaign.controller.ExpertContactManagementController
import com.weibo.talentintroduction.campaign.domain.ExpertContact
import com.weibo.talentintroduction.campaign.domain.MeetingCalendarEvent
import com.weibo.talentintroduction.campaign.repository.ExpertContactRepository
import com.weibo.talentintroduction.campaign.repository.MeetingCalendarEventRepository
import com.weibo.talentintroduction.campaign.service.ExpertContactManagementService
import com.weibo.talentintroduction.campaign.service.ExpertIndexLevelOperationService
import com.weibo.talentintroduction.campaign.service.ExpertMaterialService
import com.weibo.talentintroduction.campaign.service.ExpertOperatorStatusService
import com.weibo.talentintroduction.campaign.service.MeetingCalendarService
import com.weibo.talentintroduction.campaign.service.MeetingScheduleService
import com.weibo.talentintroduction.discovery.service.DiscoveryPersonQueryService
import com.weibo.talentintroduction.discovery.service.PersonListEntry
import com.weibo.talentintroduction.discovery.service.PersonSearchResult
import com.weibo.talentintroduction.expert.controller.ExpertIndexController
import com.weibo.talentintroduction.expert.controller.ExpertRoleController
import com.weibo.talentintroduction.expert.controller.UpdateExpertRoleBindingRequest
import com.weibo.talentintroduction.expert.domain.BoundRoleFilter
import com.weibo.talentintroduction.expert.domain.ExpertIndexLevel
import com.weibo.talentintroduction.expert.domain.ExpertProfile
import com.weibo.talentintroduction.expert.domain.ExpertRoleBindingView
import com.weibo.talentintroduction.expert.domain.ExpertRoleOption
import com.weibo.talentintroduction.mail.service.IntroductionMailComposer
import com.weibo.talentintroduction.mail.service.ManualExpertMailService
import com.weibo.talentintroduction.mail.service.SenderAccountBindingService
import com.weibo.talentintroduction.task.service.TaskExecutionService
import com.weibo.talentintroduction.task.service.TaskProgressStore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.method.HandlerMethod
import java.time.Instant
import java.time.LocalDateTime

class ExpertRoleBindingTest {

    @Test
    fun `parseFilter handles blank ALL UNASSIGNED role and overlong`() {
        assertEquals(BoundRoleFilter.All, ExpertRoleBindingService.parseFilter(null))
        assertEquals(BoundRoleFilter.All, ExpertRoleBindingService.parseFilter("  "))
        assertEquals(BoundRoleFilter.All, ExpertRoleBindingService.parseFilter("all"))
        assertEquals(BoundRoleFilter.Unassigned, ExpertRoleBindingService.parseFilter("unassigned"))
        assertEquals(BoundRoleFilter.Role("fyl"), ExpertRoleBindingService.parseFilter(" fyl "))
        assertThrows(IllegalArgumentException::class.java) {
            ExpertRoleBindingService.parseFilter("a".repeat(65))
        }
    }

    @Test
    fun `expandEsOrcidVariants includes lowercase x for ORCID ending in X`() {
        val variants = ExpertRoleBindingService.expandEsOrcidVariants(
            listOf("0000-0001-2345-678x", "EMAIL-AbC@Test.com")
        )
        assertEquals(
            listOf("0000-0001-2345-678X", "0000-0001-2345-678x", "EMAIL-abc@test.com"),
            variants
        )
    }

    @Test
    fun `policy allows fyl to read role options and blocks fyl and user1 from binding`() {
        val service = mock(ExpertRoleBindingService::class.java)
        val controller = ExpertRoleController(service)
        val listHandler = HandlerMethod(controller, ExpertRoleController::class.java.getMethod("listRoles"))
        val bindHandler = HandlerMethod(
            controller,
            ExpertRoleController::class.java.getMethod(
                "updateBinding",
                javax.servlet.http.HttpServletRequest::class.java,
                UpdateExpertRoleBindingRequest::class.java
            )
        )

        assertTrue(MailReadOnlyPolicy.isRestrictedAdminAllowed(listHandler, "GET"))
        assertFalse(MailReadOnlyPolicy.isRestrictedAdminAllowed(bindHandler, "PUT"))
        assertFalse(MailReadOnlyPolicy.isReaderAllowed(listHandler, "GET"))
        assertFalse(MailReadOnlyPolicy.isReaderAllowed(bindHandler, "PUT"))

        val fylReq = MockHttpServletRequest().apply {
            session!!.setAttribute(AuthSessionKeys.USERNAME, MailReadOnlyPolicy.RESTRICTED_ADMIN_USERNAME)
        }
        assertThrows(MailReadAccessDeniedException::class.java) {
            controller.updateBinding(fylReq, UpdateExpertRoleBindingRequest("0000-0001-0000-0001", "fyl"))
        }
        verifyNoInteractions(service)
    }

    @Test
    fun `service rejects non-admin binding directly`() {
        val service = ExpertRoleBindingService(
            jdbcTemplate = mock(NamedParameterJdbcTemplate::class.java),
            transactionTemplate = mock(TransactionTemplate::class.java),
            expertContactRepository = mock(ExpertContactRepository::class.java),
            operatorActionLogService = mock(OperatorActionLogService::class.java)
        )
        assertThrows(MailReadAccessDeniedException::class.java) {
            service.bindRole("0000-0001-0000-0001", "fyl", "fyl")
        }
    }

    @Test
    fun `expert list filters by boundRole short-circuits empty and attaches boundRole fields`() {
        val personQuery = mock(DiscoveryPersonQueryService::class.java)
        val contactRepo = mock(ExpertContactRepository::class.java)
        val roleService = mock(ExpertRoleBindingService::class.java)
        val controller = ExpertIndexController(
            expertSearchService = mock(ExpertSearchService::class.java),
            expertContactRepository = contactRepo,
            expertIndexWriterService = mock(ExpertIndexWriterService::class.java),
            candidateOperatorStatusSyncService = mock(CandidateOperatorStatusSyncService::class.java),
            revalidationService = mock(ExpertRevalidationService::class.java),
            taskExecutionService = mock(TaskExecutionService::class.java),
            progressStore = mock(TaskProgressStore::class.java),
            eligibilityFilterService = mock(EligibilityFilterService::class.java),
            introductionMailComposer = mock(IntroductionMailComposer::class.java),
            jdbc = mock(NamedParameterJdbcTemplate::class.java),
            personQueryService = personQuery,
            expertRoleBindingService = roleService
        )

        `when`(roleService.findExpertKeysByRole("empty")).thenReturn(emptyList())
        val emptyResp = controller.listExperts(
            level = ExpertIndexLevel.CANDIDATE, size = 20, tag = null, sortBy = null, from = 0,
            operatorStatus = null, emailDomain = null, region = null, boundRole = "empty"
        )
        assertEquals(0L, emptyResp.totalHits)
        assertTrue(emptyResp.experts.isEmpty())
        verifyNoInteractions(personQuery)

        val profile = ExpertProfile(
            orcidId = "0000-0001-0000-000X",
            email = "alice@example.edu",
            givenNames = "Alice",
            familyNames = "Chen",
            country = "US",
            keyword = null,
            employment = "Professor",
            age = null,
            degree = "PhD",
            nationality = null
        )
        `when`(roleService.findExpertKeysByRole("fyl")).thenReturn(listOf("0000-0001-0000-000X"))
        `when`(
            personQuery.searchPersons(
                level = ExpertIndexLevel.CANDIDATE,
                size = 20,
                tag = null,
                sortBy = null,
                from = 0,
                operatorStatus = null,
                emailDomain = null,
                region = null,
                hIndexMin = null,
                citationCountMin = null,
                recentYears = null,
                hasField = null,
                discipline = null,
                expertTypes = emptyList(),
                includeOrcidIds = listOf("0000-0001-0000-000X", "0000-0001-0000-000x"),
                excludeOrcidIds = null
            )
        ).thenReturn(PersonSearchResult(listOf(PersonListEntry(profile, 1)), 1L))
        `when`(contactRepo.findByOrcidIdIn(listOf("0000-0001-0000-000X"))).thenReturn(emptyList())
        `when`(roleService.findByExpertKeys(listOf("0000-0001-0000-000X"))).thenReturn(
            mapOf("0000-0001-0000-000X" to ExpertRoleBindingView("0000-0001-0000-000X", "fyl", "fyl"))
        )

        val resp = controller.listExperts(
            level = ExpertIndexLevel.CANDIDATE, size = 20, tag = null, sortBy = null, from = 0,
            operatorStatus = null, emailDomain = null, region = null, boundRole = "fyl"
        )
        assertEquals(1L, resp.totalHits)
        assertEquals("fyl", resp.experts.single().boundRoleCode)
        assertEquals("fyl", resp.experts.single().boundRoleName)
    }

    @Test
    fun `contact list filters by boundRole and UNASSIGNED`() {
        val mgmt = mock(ExpertContactManagementService::class.java)
        val roleService = mock(ExpertRoleBindingService::class.java)
        val controller = ExpertContactManagementController(
            service = mgmt,
            manualExpertMailService = mock(ManualExpertMailService::class.java),
            meetingScheduleService = mock(MeetingScheduleService::class.java),
            expertOperatorStatusService = mock(ExpertOperatorStatusService::class.java),
            expertIndexLevelOperationService = mock(ExpertIndexLevelOperationService::class.java),
            senderAccountBindingService = mock(SenderAccountBindingService::class.java),
            expertMaterialService = mock(ExpertMaterialService::class.java),
            expertRoleBindingService = roleService
        )
        val c1 = ExpertContact(id = 1L, campaignId = 1L, orcidId = "0000-0001-1111-1111", expertEmail = "a@x.edu", expertName = "A")
        val c2 = ExpertContact(id = 2L, campaignId = 1L, orcidId = "0000-0001-2222-2222", expertEmail = "b@x.edu", expertName = "B")
        `when`(mgmt.listContacts(null, null, null, null, null, null)).thenReturn(listOf(c1, c2))
        `when`(roleService.findByExpertKeys(listOf(c1.orcidId, c2.orcidId))).thenReturn(
            mapOf(c1.orcidId to ExpertRoleBindingView(c1.orcidId, "fyl", "fyl"))
        )

        val onlyFyl = controller.listContacts(null, null, null, null, null, null, boundRole = "fyl")
        assertEquals(listOf(1L), onlyFyl.contacts.map { it.id })
        assertEquals("fyl", onlyFyl.contacts.single().boundRoleCode)

        val unassigned = controller.listContacts(null, null, null, null, null, null, boundRole = "UNASSIGNED")
        assertEquals(listOf(2L), unassigned.contacts.map { it.id })
        assertNull(unassigned.contacts.single().boundRoleCode)
    }

    @Test
    fun `meeting calendar list forwards boundRole and binds cursor to boundRole`() {
        val repo = mock(MeetingCalendarEventRepository::class.java)
        val contactRepo = mock(ExpertContactRepository::class.java)
        val service = MeetingCalendarService(repo, contactRepo)
        val from = "2026-12-01T00:00:00Z"
        val to = "2026-12-31T00:00:00Z"
        val t1 = Instant.parse("2026-12-05T10:00:00Z")
        val t2 = Instant.parse("2026-12-06T10:00:00Z")
        val row1 = MeetingCalendarEventRepository.EventRow(
            event = MeetingCalendarEvent(1L, 10L, null, t1, t1.plusSeconds(1800), null, null, null, "ACTIVE", t1, t1),
            expertName = "Alice", expertEmail = "a@x.edu", boundRoleCode = "fyl", boundRoleName = "fyl"
        )
        val row2 = MeetingCalendarEventRepository.EventRow(
            event = MeetingCalendarEvent(2L, 11L, null, t2, t2.plusSeconds(1800), null, null, null, "ACTIVE", t2, t2),
            expertName = "Bob", expertEmail = "b@x.edu", boundRoleCode = "fyl", boundRoleName = "fyl"
        )
        `when`(
            repo.listByRole(
                fromUtc = LocalDateTime.of(2026, 12, 1, 0, 0),
                toUtc = LocalDateTime.of(2026, 12, 31, 0, 0),
                contactId = null,
                showCancelled = false,
                afterStartsAtUtc = null,
                afterId = null,
                limit = 2,
                boundRole = "fyl"
            )
        ).thenReturn(listOf(row1, row2))

        val page = service.list(from, to, null, false, 1, null, "fyl")
        assertEquals(1, page.items.size)
        assertEquals("fyl", page.items.single().boundRoleCode)
        assertTrue(!page.nextCursor.isNullOrBlank())

        assertThrows(IllegalArgumentException::class.java) {
            service.list(from, to, null, false, 1, page.nextCursor, "UNASSIGNED")
        }
        verify(repo).listByRole(
            fromUtc = LocalDateTime.of(2026, 12, 1, 0, 0),
            toUtc = LocalDateTime.of(2026, 12, 31, 0, 0),
            contactId = null,
            showCancelled = false,
            afterStartsAtUtc = null,
            afterId = null,
            limit = 2,
            boundRole = "fyl"
        )
    }

    @Test
    fun `controller listRoles returns enabled role options`() {
        val service = mock(ExpertRoleBindingService::class.java)
        `when`(service.listEnabledRoles()).thenReturn(listOf(ExpertRoleOption("fyl", "fyl")))
        val controller = ExpertRoleController(service)
        assertEquals(listOf(ExpertRoleOption("fyl", "fyl")), controller.listRoles())
    }
}
