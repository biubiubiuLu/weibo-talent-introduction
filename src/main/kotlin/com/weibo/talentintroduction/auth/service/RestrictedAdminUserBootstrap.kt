package com.weibo.talentintroduction.auth.service

import com.weibo.talentintroduction.auth.config.MailReadOnlyPolicy
import com.weibo.talentintroduction.auth.domain.AdminUser
import com.weibo.talentintroduction.auth.repository.AdminUserRepository
import org.slf4j.LoggerFactory
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Component
import java.time.LocalDateTime

/**
 * 首启补建内置受限管理员账号 `fyl`。
 * 与 [ReadOnlyUserBootstrap] 同款幂等语义：仅在账号不存在时 insert，已有记录不重置。
 */
@Component
@ConditionalOnProperty("talent-introduction.auth.enabled", havingValue = "true", matchIfMissing = true)
class RestrictedAdminUserBootstrap(
    private val adminUserRepository: AdminUserRepository,
    private val passwordEncoder: PasswordEncoder
) : ApplicationRunner {

    private val logger = LoggerFactory.getLogger(RestrictedAdminUserBootstrap::class.java)

    override fun run(args: ApplicationArguments?) {
        val existing = adminUserRepository.findByUsername(MailReadOnlyPolicy.RESTRICTED_ADMIN_USERNAME)
        if (existing != null) {
            logger.info("Restricted admin user already exists.")
            return
        }
        try {
            val now = LocalDateTime.now()
            adminUserRepository.save(
                AdminUser(
                    username = MailReadOnlyPolicy.RESTRICTED_ADMIN_USERNAME,
                    passwordHash = passwordEncoder.encode(INITIAL_PASSWORD),
                    mustChangePassword = false,
                    lastLoginAt = null,
                    createdAt = now,
                    updatedAt = now
                )
            )
            logger.info("Default restricted admin user created successfully.")
        } catch (e: Exception) {
            val doubleCheck = adminUserRepository.findByUsername(MailReadOnlyPolicy.RESTRICTED_ADMIN_USERNAME)
            if (doubleCheck != null) {
                logger.info("Restricted admin user already exists (inserted concurrently).")
            } else {
                throw e
            }
        }
    }

    companion object {
        private const val INITIAL_PASSWORD = "qffyl123"
    }
}
