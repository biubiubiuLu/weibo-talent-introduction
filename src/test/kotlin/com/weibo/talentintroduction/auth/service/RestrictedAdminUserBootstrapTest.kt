package com.weibo.talentintroduction.auth.service

import com.weibo.talentintroduction.auth.config.MailReadOnlyPolicy
import com.weibo.talentintroduction.auth.domain.AdminUser
import com.weibo.talentintroduction.auth.repository.AdminUserRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import java.time.LocalDateTime

class RestrictedAdminUserBootstrapTest {

    private val repository = mock(AdminUserRepository::class.java)
    private val encoder = BCryptPasswordEncoder()
    private val bootstrap = RestrictedAdminUserBootstrap(repository, encoder)

    @Test
    fun `creates fyl user with qffyl123 and mustChangePassword false when absent`() {
        `when`(repository.findByUsername(MailReadOnlyPolicy.RESTRICTED_ADMIN_USERNAME)).thenReturn(null)
        `when`(repository.save(any(AdminUser::class.java))).thenAnswer { it.arguments[0] as AdminUser }

        bootstrap.run(null)

        val captor = ArgumentCaptor.forClass(AdminUser::class.java)
        verify(repository).save(captor.capture())
        val saved = captor.value
        assertEquals("fyl", saved.username)
        assertFalse(saved.mustChangePassword)
        assertTrue(encoder.matches("qffyl123", saved.passwordHash))
    }

    @Test
    fun `skips insert when fyl already exists`() {
        val now = LocalDateTime.now()
        `when`(repository.findByUsername("fyl")).thenReturn(
            AdminUser(1L, "fyl", "existing-hash", false, null, now, now)
        )

        bootstrap.run(null)

        verify(repository, never()).save(any(AdminUser::class.java))
    }
}
