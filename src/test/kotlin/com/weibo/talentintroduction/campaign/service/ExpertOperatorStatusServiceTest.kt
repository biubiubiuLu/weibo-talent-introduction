package com.weibo.talentintroduction.campaign.service

import com.weibo.talentintroduction.audit.domain.OperatorActionLog
import com.weibo.talentintroduction.audit.domain.OperatorActionType
import com.weibo.talentintroduction.audit.service.OperatorActionLogService
import com.weibo.talentintroduction.campaign.domain.ExpertContact
import com.weibo.talentintroduction.campaign.domain.OperatorStatus
import com.weibo.talentintroduction.campaign.repository.ExpertContactRepository
import com.weibo.talentintroduction.common.domain.ConversationStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import com.weibo.talentintroduction.expert.service.ExpertIndexWriterService
import java.util.Optional
import org.mockito.ArgumentCaptor

class ExpertOperatorStatusServiceTest {
    private val expertContactRepository = Mockito.mock(ExpertContactRepository::class.java)
    private val operatorActionLogService = Mockito.mock(OperatorActionLogService::class.java)
    private val expertIndexWriterService = Mockito.mock(ExpertIndexWriterService::class.java)
    private val service = ExpertOperatorStatusService(expertContactRepository, operatorActionLogService, expertIndexWriterService)

    private fun contact(operatorStatus: String = "NOT_CONTACTED"): ExpertContact =
        ExpertContact(
            id = 1L,
            campaignId = 10L,
            orcidId = "0000-0001",
            expertEmail = "expert@example.com",
            expertName = "Expert",
            currentStatus = ConversationStatus.MANUAL_HANDOFF.name,
            manualHandoffRequired = true,
            operatorStatus = operatorStatus
        )

    @Test
    fun `changeStatus updates operatorStatus`() {
        Mockito.`when`(expertContactRepository.findById(1L)).thenReturn(Optional.of(contact("NOT_CONTACTED")))
        Mockito.`when`(expertContactRepository.save(Mockito.any(ExpertContact::class.java)))
            .thenAnswer { invocation -> invocation.arguments[0] as ExpertContact }

        val result = service.changeStatus(1L, "REPLIED", "admin", "manual verification")

        assertEquals("REPLIED", result.operatorStatus)
        Mockito.verify(expertIndexWriterService).syncOperatorStatus("0000-0001", "REPLIED")
    }

    @Test
    fun `changeStatus throws for invalid status`() {
        Mockito.`when`(expertContactRepository.findById(1L)).thenReturn(Optional.of(contact()))
        var caught = false
        try {
            service.changeStatus(1L, "INVALID_STATUS", null, null)
        } catch (e: IllegalStateException) {
            caught = true
        }
        assertTrue(caught)
    }

    @Test
    fun `updateAutomatically sets status when not COMPLETED`() {
        val c = contact("CONTACTED")
        Mockito.`when`(expertContactRepository.save(Mockito.any(ExpertContact::class.java)))
            .thenAnswer { invocation -> invocation.arguments[0] as ExpertContact }

        val result = service.updateAutomatically(c, OperatorStatus.REPLIED, "inbound reply")

        assertEquals("REPLIED", result.operatorStatus)
        Mockito.verify(expertIndexWriterService).syncOperatorStatus("0000-0001", "REPLIED")
    }

    @Test
    fun `updateAutomatically does not downgrade from COMPLETED`() {
        val c = contact("COMPLETED")

        val result = service.updateAutomatically(c, OperatorStatus.REPLIED, "should not downgrade")

        assertEquals("COMPLETED", result.operatorStatus)
        Mockito.verifyNoInteractions(expertContactRepository)
        Mockito.verifyNoInteractions(expertIndexWriterService)
    }

    @Test
    fun `updateAutomatically allows MATERIALS_RECEIVED after REPLIED`() {
        val c = contact("REPLIED")
        Mockito.`when`(expertContactRepository.save(Mockito.any(ExpertContact::class.java)))
            .thenAnswer { invocation -> invocation.arguments[0] as ExpertContact }

        val result = service.updateAutomatically(c, OperatorStatus.MATERIALS_RECEIVED, "materials arrived")

        assertEquals("MATERIALS_RECEIVED", result.operatorStatus)
        Mockito.verify(expertIndexWriterService).syncOperatorStatus("0000-0001", "MATERIALS_RECEIVED")
    }

    @Test
    fun `updateAutomatically does not downgrade REPLIED to CONTACTED`() {
        val c = contact("REPLIED")

        val result = service.updateAutomatically(c, OperatorStatus.CONTACTED, "manual outreach")

        assertEquals("REPLIED", result.operatorStatus)
        Mockito.verifyNoInteractions(expertContactRepository)
        Mockito.verifyNoInteractions(expertIndexWriterService)
    }

    @Test
    fun `updateAutomatically does not downgrade INVITED to CONTACTED`() {
        val c = contact("INVITED")

        val result = service.updateAutomatically(c, OperatorStatus.CONTACTED, "manual outreach")

        assertEquals("INVITED", result.operatorStatus)
        Mockito.verifyNoInteractions(expertContactRepository)
        Mockito.verifyNoInteractions(expertIndexWriterService)
    }

    @Test
    fun `updateAutomatically does not downgrade INVITED or COMPLETED to MATERIALS_RECEIVED`() {
        for (status in listOf("INVITED", "COMPLETED")) {
            val c = contact(status)

            val result = service.updateAutomatically(c, OperatorStatus.MATERIALS_RECEIVED, "MATERIAL_ATTACHED")

            assertEquals(status, result.operatorStatus)
        }
        Mockito.verifyNoInteractions(expertContactRepository)
        Mockito.verifyNoInteractions(expertIndexWriterService)
    }

    @Test
    fun `changeStatus locks row and preserves manual right to downgrade from INVITED`() {
        Mockito.`when`(expertContactRepository.findById(1L)).thenReturn(Optional.of(contact("INVITED")))
        Mockito.`when`(expertContactRepository.save(Mockito.any(ExpertContact::class.java)))
            .thenAnswer { invocation -> invocation.arguments[0] as ExpertContact }

        val result = service.changeStatus(1L, "MATERIALS_RECEIVED", "admin", "manual override")

        assertEquals("MATERIALS_RECEIVED", result.operatorStatus)
        Mockito.verify(expertContactRepository).lockByIdForUpdate(1L)
        Mockito.verify(expertIndexWriterService).syncOperatorStatus("0000-0001", "MATERIALS_RECEIVED")
    }

    @Test
    fun `updateAutomatically never overwrites EMAIL_INVALID for any enum target`() {
        for (target in OperatorStatus.entries) {
            val c = contact("EMAIL_INVALID")

            val result = service.updateAutomatically(c, target, "manual outreach")

            assertEquals("EMAIL_INVALID", result.operatorStatus)
        }
        Mockito.verifyNoInteractions(expertContactRepository)
        Mockito.verifyNoInteractions(expertIndexWriterService)
    }

    @Test
    fun `updateAutomatically advances NOT_CONTACTED to CONTACTED and syncs ES once`() {
        val c = contact("NOT_CONTACTED")
        Mockito.`when`(expertContactRepository.save(Mockito.any(ExpertContact::class.java)))
            .thenAnswer { invocation -> invocation.arguments[0] as ExpertContact }

        val result = service.updateAutomatically(c, OperatorStatus.CONTACTED, "manual outreach")

        assertEquals("CONTACTED", result.operatorStatus)
        Mockito.verify(expertContactRepository).save(Mockito.any(ExpertContact::class.java))
        Mockito.verify(expertIndexWriterService).syncOperatorStatus("0000-0001", "CONTACTED")
    }

    @Test
    fun `markEmailInvalid writes both MySQL and ES for CONTACTED`() {
        val c = contact("CONTACTED")
        Mockito.`when`(expertContactRepository.save(Mockito.any(ExpertContact::class.java)))
            .thenAnswer { invocation -> invocation.arguments[0] as ExpertContact }

        val result = service.markEmailInvalid(c, "HARD_BOUNCE")

        assertEquals(ExpertOperatorStatusService.EMAIL_INVALID, result.operatorStatus)
        val captor = ArgumentCaptor.forClass(ExpertContact::class.java)
        Mockito.verify(expertContactRepository).save(captor.capture())
        assertEquals(ExpertOperatorStatusService.EMAIL_INVALID, captor.value.operatorStatus)
        Mockito.verify(expertIndexWriterService).syncOperatorStatus("0000-0001", ExpertOperatorStatusService.EMAIL_INVALID)
    }

    @Test
    fun `markEmailInvalid does not downgrade REPLIED`() {
        val c = contact("REPLIED")

        val result = service.markEmailInvalid(c, "HARD_BOUNCE")

        assertEquals("REPLIED", result.operatorStatus)
        Mockito.verifyNoInteractions(expertContactRepository)
        Mockito.verifyNoInteractions(expertIndexWriterService)
        org.junit.jupiter.api.Assertions.assertSame(c, result)
    }

    @Test
    fun `markEmailInvalid does not downgrade MATERIALS_RECEIVED`() {
        val c = contact("MATERIALS_RECEIVED")

        val result = service.markEmailInvalid(c, "HARD_BOUNCE")

        assertEquals("MATERIALS_RECEIVED", result.operatorStatus)
        Mockito.verifyNoInteractions(expertContactRepository)
        Mockito.verifyNoInteractions(expertIndexWriterService)
        org.junit.jupiter.api.Assertions.assertSame(c, result)
    }

    @Test
    fun `markEmailInvalid does not downgrade INVITED`() {
        val c = contact("INVITED")

        val result = service.markEmailInvalid(c, "HARD_BOUNCE")

        assertEquals("INVITED", result.operatorStatus)
        Mockito.verifyNoInteractions(expertContactRepository)
        Mockito.verifyNoInteractions(expertIndexWriterService)
        org.junit.jupiter.api.Assertions.assertSame(c, result)
    }

    @Test
    fun `markEmailInvalid never writes CHANGE_OPERATOR_STATUS audit`() {
        val c = contact("CONTACTED")
        Mockito.`when`(expertContactRepository.save(Mockito.any(ExpertContact::class.java)))
            .thenAnswer { invocation -> invocation.arguments[0] as ExpertContact }

        service.markEmailInvalid(c, "HARD_BOUNCE")

        Mockito.verifyNoInteractions(operatorActionLogService)
    }

    @Test
    fun `markEmailInvalid is idempotent when already EMAIL_INVALID`() {
        val c = contact("EMAIL_INVALID")

        val result = service.markEmailInvalid(c, "HARD_BOUNCE")

        org.junit.jupiter.api.Assertions.assertSame(c, result)
        Mockito.verifyNoInteractions(expertContactRepository)
        Mockito.verifyNoInteractions(expertIndexWriterService)
        Mockito.verifyNoInteractions(operatorActionLogService)
    }
}