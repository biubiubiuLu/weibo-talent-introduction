package com.weibo.talentintroduction.campaign.repository

import com.weibo.talentintroduction.campaign.domain.ExpertEmailAlias
import org.springframework.data.repository.CrudRepository
import org.springframework.data.jdbc.repository.query.Query

interface ExpertEmailAliasRepository : CrudRepository<ExpertEmailAlias, Long> {
    @Query("SELECT * FROM expert_email_alias WHERE expert_contact_id IN (:contactIds) ORDER BY created_at ASC, id ASC")
    fun findAllByContactIds(contactIds: Collection<Long>): List<ExpertEmailAlias>

    @Query("SELECT * FROM expert_email_alias WHERE active_normalized_email = :normalizedEmail")
    fun findByNormalizedEmail(normalizedEmail: String): ExpertEmailAlias?

    fun findAllByExpertContactIdOrderByCreatedAtAsc(expertContactId: Long): List<ExpertEmailAlias>

    @Query("SELECT EXISTS (SELECT 1 FROM expert_email_alias WHERE active_normalized_email = :normalizedEmail)")
    fun existsByNormalizedEmail(normalizedEmail: String): Boolean

    @Query("SELECT EXISTS (SELECT 1 FROM expert_email_alias WHERE expert_contact_id = :expertContactId AND active_normalized_email = :normalizedEmail)")
    fun existsByExpertContactIdAndNormalizedEmail(expertContactId: Long, normalizedEmail: String): Boolean
}
