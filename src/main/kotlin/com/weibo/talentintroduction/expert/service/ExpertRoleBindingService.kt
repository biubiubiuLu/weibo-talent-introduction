package com.weibo.talentintroduction.expert.service

import com.weibo.talentintroduction.audit.domain.OperatorActionType
import com.weibo.talentintroduction.audit.service.OperatorActionLogService
import com.weibo.talentintroduction.auth.config.MailReadOnlyPolicy
import com.weibo.talentintroduction.campaign.repository.ExpertContactRepository
import com.weibo.talentintroduction.expert.domain.BoundRoleFilter
import com.weibo.talentintroduction.expert.domain.ExpertRoleBindingUpdateResult
import com.weibo.talentintroduction.expert.domain.ExpertRoleBindingView
import com.weibo.talentintroduction.expert.domain.ExpertRoleOption
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.sql.ResultSet
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit

@Service
class ExpertRoleBindingService(
    private val jdbcTemplate: NamedParameterJdbcTemplate,
    private val transactionTemplate: TransactionTemplate,
    private val expertContactRepository: ExpertContactRepository,
    private val operatorActionLogService: OperatorActionLogService
) {
    fun listEnabledRoles(): List<ExpertRoleOption> =
        jdbcTemplate.query(
            """
            SELECT role_code, display_name
              FROM expert_role
             WHERE enabled = 1
             ORDER BY sort_order ASC, role_code ASC
            """.trimIndent(),
            ROLE_OPTION_MAPPER
        )

    fun findByExpertKeys(rawIds: Collection<String>): Map<String, ExpertRoleBindingView> {
        val normalized = rawIds.mapNotNull { it.trim().takeIf(String::isNotEmpty)?.let(ExpertIdNormalizer::normalize) }
            .distinct()
        if (normalized.isEmpty()) return emptyMap()
        return jdbcTemplate.query(
            """
            SELECT b.expert_key, b.role_code, r.display_name
              FROM expert_role_binding b
              JOIN expert_role r ON r.role_code = b.role_code
             WHERE b.expert_key IN (:keys)
            """.trimIndent(),
            MapSqlParameterSource("keys", normalized),
            BINDING_VIEW_MAPPER
        ).associateBy { ExpertIdNormalizer.normalize(it.expertKey) }
    }

    fun findExpertKeysByRole(roleCode: String): List<String> {
        val normalizedRole = roleCode.trim()
        if (normalizedRole.isEmpty()) return emptyList()
        return jdbcTemplate.queryForList(
            "SELECT expert_key FROM expert_role_binding WHERE role_code = :roleCode",
            MapSqlParameterSource("roleCode", normalizedRole),
            String::class.java
        )
    }

    fun findAllBoundExpertKeys(): List<String> =
        jdbcTemplate.queryForList(
            "SELECT expert_key FROM expert_role_binding",
            MapSqlParameterSource(),
            String::class.java
        )

    fun bindRole(
        expertId: String,
        rawRoleCode: String?,
        actorUsername: String?
    ): ExpertRoleBindingUpdateResult {
        MailReadOnlyPolicy.requireAdmin(actorUsername)
        val actor = actorUsername!!.trim()
        val rawId = expertId.trim()
        require(rawId.isNotEmpty()) { "缺少专家标识" }
        val expertKey = ExpertIdNormalizer.normalize(rawId)
        require(expertKey.length <= 64) { "专家标识长度不能超过 64" }

        val lookupKeys = listOf(rawId, expertKey).distinct()
        val representativeContact = expertContactRepository.findByOrcidIdIn(lookupKeys)
            .maxByOrNull { it.updatedAt ?: LocalDateTime.MIN }
        val trimmedRole = rawRoleCode?.trim().orEmpty()
        val now = LocalDateTime.now(BEIJING).truncatedTo(ChronoUnit.MILLIS)

        return transactionTemplate.execute {
            val existing = lockExisting(expertKey)
            if (trimmedRole.isEmpty()) {
                if (existing != null) {
                    jdbcTemplate.update(
                        "DELETE FROM expert_role_binding WHERE expert_key = :expertKey",
                        MapSqlParameterSource("expertKey", expertKey)
                    )
                    operatorActionLogService.record(
                        targetType = "EXPERT_ROLE_BINDING",
                        targetId = representativeContact?.id ?: 0L,
                        actionType = OperatorActionType.BIND_EXPERT_ROLE,
                        expertContactId = representativeContact?.id,
                        before = mapOf("expertKey" to expertKey, "roleCode" to existing.roleCode),
                        after = mapOf("expertKey" to expertKey, "roleCode" to null),
                        operatorName = actor
                    )
                }
                return@execute ExpertRoleBindingUpdateResult(
                    expertKey = expertKey,
                    roleCode = null,
                    roleDisplayName = null,
                    cleared = true
                )
            }

            require(trimmedRole.length <= 64) { "角色编码长度不能超过 64" }
            val role = findEnabledRole(trimmedRole)
                ?: throw IllegalArgumentException("角色不存在或已停用: $trimmedRole")

            jdbcTemplate.update(
                """
                INSERT INTO expert_role_binding (expert_key, role_code, updated_by, updated_at)
                VALUES (:expertKey, :roleCode, :updatedBy, :updatedAt)
                ON DUPLICATE KEY UPDATE
                    role_code = VALUES(role_code),
                    updated_by = VALUES(updated_by),
                    updated_at = VALUES(updated_at)
                """.trimIndent(),
                MapSqlParameterSource()
                    .addValue("expertKey", expertKey)
                    .addValue("roleCode", role.roleCode)
                    .addValue("updatedBy", actor)
                    .addValue("updatedAt", now)
            )
            if (existing?.roleCode != role.roleCode) {
                operatorActionLogService.record(
                    targetType = "EXPERT_ROLE_BINDING",
                    targetId = representativeContact?.id ?: 0L,
                    actionType = OperatorActionType.BIND_EXPERT_ROLE,
                    expertContactId = representativeContact?.id,
                    before = mapOf("expertKey" to expertKey, "roleCode" to existing?.roleCode),
                    after = mapOf("expertKey" to expertKey, "roleCode" to role.roleCode),
                    operatorName = actor
                )
            }
            ExpertRoleBindingUpdateResult(
                expertKey = expertKey,
                roleCode = role.roleCode,
                roleDisplayName = role.displayName,
                cleared = false
            )
        } ?: error("事务执行失败")
    }

    private fun lockExisting(expertKey: String): ExpertRoleBindingView? =
        jdbcTemplate.query(
            """
            SELECT b.expert_key, b.role_code, r.display_name
              FROM expert_role_binding b
              JOIN expert_role r ON r.role_code = b.role_code
             WHERE b.expert_key = :expertKey
               FOR UPDATE
            """.trimIndent(),
            MapSqlParameterSource("expertKey", expertKey),
            BINDING_VIEW_MAPPER
        ).firstOrNull()

    private fun findEnabledRole(roleCode: String): ExpertRoleOption? =
        jdbcTemplate.query(
            """
            SELECT role_code, display_name
              FROM expert_role
             WHERE role_code = :roleCode AND enabled = 1
            """.trimIndent(),
            MapSqlParameterSource("roleCode", roleCode),
            ROLE_OPTION_MAPPER
        ).firstOrNull()

    companion object {
        private val BEIJING: ZoneId = ZoneId.of("Asia/Shanghai")
        const val FILTER_ALL = "ALL"
        const val FILTER_UNASSIGNED = "UNASSIGNED"

        fun parseFilter(raw: String?): BoundRoleFilter {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty() || trimmed.equals(FILTER_ALL, ignoreCase = true)) {
                return BoundRoleFilter.All
            }
            if (trimmed.equals(FILTER_UNASSIGNED, ignoreCase = true)) {
                return BoundRoleFilter.Unassigned
            }
            require(trimmed.length <= 64) { "boundRole 长度不能超过 64" }
            return BoundRoleFilter.Role(trimmed)
        }

        fun expandEsOrcidVariants(expertKeys: Collection<String>): List<String> {
            val result = LinkedHashSet<String>(expertKeys.size)
            expertKeys.forEach { raw ->
                val normalized = ExpertIdNormalizer.normalize(raw)
                if (normalized.isNotEmpty()) {
                    result.add(normalized)
                    if (!normalized.startsWith("EMAIL-") && normalized.endsWith("X")) {
                        result.add(normalized.dropLast(1) + "x")
                    }
                }
            }
            return result.toList()
        }

        private val ROLE_OPTION_MAPPER = RowMapper { rs: ResultSet, _: Int ->
            ExpertRoleOption(
                roleCode = rs.getString("role_code"),
                displayName = rs.getString("display_name")
            )
        }

        private val BINDING_VIEW_MAPPER = RowMapper { rs: ResultSet, _: Int ->
            ExpertRoleBindingView(
                expertKey = rs.getString("expert_key"),
                roleCode = rs.getString("role_code"),
                roleDisplayName = rs.getString("display_name")
            )
        }
    }
}
