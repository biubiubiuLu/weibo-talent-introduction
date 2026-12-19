package com.weibo.talentintroduction.campaign.repository

import com.weibo.talentintroduction.campaign.domain.ExpertContact
import org.springframework.data.jdbc.repository.query.Modifying
import org.springframework.data.jdbc.repository.query.Query
import org.springframework.data.repository.CrudRepository
import java.time.LocalDateTime
import org.springframework.data.jdbc.core.convert.EntityRowMapper
import org.springframework.data.jdbc.core.convert.JdbcConverter
import org.springframework.data.relational.core.mapping.RelationalMappingContext
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcOperations
import java.sql.Types

interface ExpertContactRepository : CrudRepository<ExpertContact, Long>, ExpertContactRetryCursor {
    fun existsByCampaignIdAndOrcidId(campaignId: Long, orcidId: String): Boolean
    fun existsByOrcidId(orcidId: String): Boolean
    @Query("SELECT * FROM expert_contact WHERE archived_at IS NULL AND current_status = :currentStatus")
    fun findAllByCurrentStatus(currentStatus: String): List<ExpertContact>
    fun findByCampaignIdAndOrcidId(campaignId: Long, orcidId: String): ExpertContact?

    @Query("SELECT * FROM expert_contact WHERE active_primary_email = LOWER(TRIM(:expertEmail)) ORDER BY updated_at DESC, id DESC LIMIT 1")
    fun findFirstByExpertEmailOrderByUpdatedAtDesc(expertEmail: String): ExpertContact?

    @Query("SELECT * FROM expert_contact WHERE archived_at IS NULL AND orcid_id = :orcidId ORDER BY updated_at DESC, id DESC LIMIT 1")
    fun findFirstByOrcidIdOrderByUpdatedAtDesc(orcidId: String): ExpertContact?

    @Query("SELECT * FROM expert_contact WHERE archived_at IS NULL AND orcid_id IN (:orcidIds)")
    fun findByOrcidIdIn(orcidIds: List<String>): List<ExpertContact>

    @Query("SELECT * FROM expert_contact WHERE archived_at IS NULL ORDER BY updated_at DESC")
    fun findAllByOrderByUpdatedAtDesc(): List<ExpertContact>

    @Query("SELECT * FROM expert_contact WHERE archived_at IS NULL AND current_status = :currentStatus ORDER BY updated_at DESC")
    fun findAllByCurrentStatusOrderByUpdatedAtDesc(currentStatus: String): List<ExpertContact>

    @Query("SELECT * FROM expert_contact WHERE archived_at IS NULL AND campaign_id = :campaignId ORDER BY updated_at DESC")
    fun findAllByCampaignIdOrderByUpdatedAtDesc(campaignId: Long): List<ExpertContact>

    @Query("SELECT * FROM expert_contact WHERE archived_at IS NULL AND campaign_id = :campaignId AND current_status = :currentStatus ORDER BY updated_at DESC")
    fun findAllByCampaignIdAndCurrentStatusOrderByUpdatedAtDesc(
        campaignId: Long,
        currentStatus: String
    ): List<ExpertContact>

    @Query("SELECT MAX(id) FROM expert_contact WHERE archived_at IS NULL AND campaign_id = :campaignId")
    fun findNewRetryUpperId(campaignId: Long): Long?

    @Query("""SELECT * FROM expert_contact WHERE archived_at IS NULL AND (LOCATE(LOWER(:expertName), LOWER(expert_name)) > 0 OR LOCATE(LOWER(:expertEmail), LOWER(expert_email)) > 0) ORDER BY updated_at DESC""")
    fun findAllByExpertNameContainingIgnoreCaseOrExpertEmailContainingIgnoreCaseOrderByUpdatedAtDesc(
        expertName: String,
        expertEmail: String
    ): List<ExpertContact>

    @Query("""SELECT * FROM expert_contact WHERE archived_at IS NULL AND (LOCATE(LOWER(:orcidId), LOWER(orcid_id)) > 0 OR LOCATE(LOWER(:expertName), LOWER(expert_name)) > 0 OR LOCATE(LOWER(:expertEmail), LOWER(expert_email)) > 0) ORDER BY updated_at DESC""")
    fun findAllByOrcidIdContainingIgnoreCaseOrExpertNameContainingIgnoreCaseOrExpertEmailContainingIgnoreCaseOrderByUpdatedAtDesc(
        orcidId: String,
        expertName: String,
        expertEmail: String
    ): List<ExpertContact>

    @Query("""
        SELECT * FROM expert_contact
        WHERE archived_at IS NULL
          AND (:campaignId IS NULL OR campaign_id = :campaignId)
          AND (:status IS NULL OR current_status = :status)
          AND (:operatorStatus IS NULL OR operator_status = :operatorStatus)
          AND (:needsAttention IS NULL OR needs_manual_attention = :needsAttention)
          AND (:replyMode IS NULL
               OR (:replyMode = 'MANUAL' AND (auto_reply_enabled = false OR current_status = 'MANUAL_HANDOFF'))
               OR (:replyMode = 'AUTO'   AND auto_reply_enabled = true AND current_status <> 'MANUAL_HANDOFF'))
          AND (:followUpMarked IS NULL OR follow_up_marked = :followUpMarked)
        ORDER BY
          CASE WHEN :followUpMarked = true THEN follow_up_marked_at END DESC,
          updated_at DESC
    """)
    fun findFilteredContacts(
        campaignId: Long?,
        status: String?,
        operatorStatus: String?,
        needsAttention: Boolean?,
        replyMode: String? = null,
        followUpMarked: Boolean? = null
    ): List<ExpertContact>

    @Modifying
    @Query("UPDATE expert_contact SET country = :country WHERE id = :id")
    fun updateCountryById(id: Long, country: String?): Int

    @Modifying
    @Query("""
        UPDATE expert_contact
           SET bound_sender_account_code = :accountCode,
               sender_account_bound_at = :boundAt
         WHERE id = :id
    """)
    fun updateBindingById(id: Long, accountCode: String?, boundAt: LocalDateTime?): Int

    @Modifying
    @Query("""
        UPDATE expert_contact
           SET bound_sender_account_code = :accountCode,
               sender_account_bound_at = :changedAt,
               sender_account_changed = true,
               sender_account_changed_at = :changedAt
         WHERE id = :id
    """)
    fun rebindSenderAccountById(id: Long, accountCode: String, changedAt: LocalDateTime): Int

    @Modifying
    @Query("""
        UPDATE expert_contact
           SET bound_sender_account_code = :toAccountCode,
               sender_account_bound_at = :migratedAt
         WHERE archived_at IS NULL AND bound_sender_account_code = :fromAccountCode
    """)
    fun migrateBindingByAccount(
        fromAccountCode: String,
        toAccountCode: String,
        migratedAt: LocalDateTime
    ): Int

    @Modifying
    @Query("""
        UPDATE expert_contact
           SET sender_account_changed = false,
               sender_account_changed_at = NULL
         WHERE id = :id
    """)
    fun clearSenderChangeMarkById(id: Long): Int

    @Query("SELECT id FROM expert_contact WHERE id = :id FOR UPDATE")
    fun lockByIdForUpdate(id: Long): Long?

    @Modifying
    @Query("""
        UPDATE expert_contact
           SET current_index_level = :currentIndexLevel,
               application_indexed = :applicationIndexed
         WHERE id = :id
    """)
    fun updateIndexLevelById(id: Long, currentIndexLevel: String, applicationIndexed: Boolean): Int

    @Query("SELECT * FROM expert_contact WHERE archived_at IS NULL AND bound_sender_account_code = :boundSenderAccountCode")
    fun findAllByBoundSenderAccountCode(boundSenderAccountCode: String): List<ExpertContact>

    @Query("""
        SELECT bound_sender_account_code AS account_code, COUNT(*) AS bound_count
          FROM expert_contact
         WHERE archived_at IS NULL AND bound_sender_account_code IS NOT NULL
           AND bound_sender_account_code <> ''
           AND bound_sender_account_code <> 'SIMULATOR_NOOP'
         GROUP BY bound_sender_account_code
    """)
    fun countBindingsByAccount(): List<AccountBindingCount>

    @Query("""
        SELECT bound_sender_account_code AS account_code,
               COALESCE(LOWER(TRIM(country)), '') AS distribution_key,
               COUNT(*) AS bound_count
          FROM expert_contact
         WHERE archived_at IS NULL AND bound_sender_account_code IS NOT NULL
           AND bound_sender_account_code <> ''
           AND bound_sender_account_code <> 'SIMULATOR_NOOP'
         GROUP BY bound_sender_account_code, COALESCE(LOWER(TRIM(country)), '')
    """)
    fun countBindingsByAccountAndCountry(): List<AccountCountryBindingCount>
}

data class AccountBindingCount(val accountCode: String, val boundCount: Long)

data class AccountCountryBindingCount(
    val accountCode: String,
    val distributionKey: String?,
    val boundCount: Long
)

/** Custom read fragment validates the bound before issuing any SQL. */
interface ExpertContactRetryCursor {
    fun findNewRetryPage(
        campaignId: Long,
        upperId: Long,
        afterUpdatedAt: LocalDateTime?,
        afterId: Long?,
        limit: Int
    ): List<ExpertContact>
}

class ExpertContactRetryCursorImpl(
    private val jdbc: NamedParameterJdbcOperations,
    mappingContext: RelationalMappingContext,
    converter: JdbcConverter
) : ExpertContactRetryCursor {
    @Suppress("UNCHECKED_CAST")
    private val rowMapper = EntityRowMapper(
        mappingContext.getRequiredPersistentEntity(ExpertContact::class.java)
            as org.springframework.data.relational.core.mapping.RelationalPersistentEntity<ExpertContact>,
        converter
    )

    override fun findNewRetryPage(
        campaignId: Long, upperId: Long, afterUpdatedAt: LocalDateTime?, afterId: Long?, limit: Int
    ): List<ExpertContact> {
        require(limit in 1..500) { "limit must be between 1 and 500" }
        require((afterUpdatedAt == null) == (afterId == null)) { "Both retry cursor values must be supplied together" }
        val params = MapSqlParameterSource()
            .addValue("campaignId", campaignId)
            .addValue("upperId", upperId)
            .addValue("afterUpdatedAt", afterUpdatedAt, Types.TIMESTAMP)
            .addValue("afterId", afterId, Types.BIGINT)
            .addValue("limit", limit)
        return jdbc.query("""
            SELECT * FROM expert_contact
             WHERE archived_at IS NULL AND campaign_id = :campaignId AND current_status = 'NEW' AND id <= :upperId
               AND (:afterUpdatedAt IS NULL OR updated_at < :afterUpdatedAt
                    OR (updated_at = :afterUpdatedAt AND id < :afterId))
             ORDER BY updated_at DESC, id DESC
             LIMIT :limit
        """.trimIndent(), params, rowMapper)
    }
}
