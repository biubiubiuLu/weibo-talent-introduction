package com.weibo.talentintroduction.campaign.service

import com.weibo.talentintroduction.expert.service.ExpertIdNormalizer
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service

@Service
class ExpertContactArchiveGuard(private val jdbc: JdbcTemplate) {
    fun lockActive(contactId: Long): Boolean =
        jdbc.query("SELECT archived_at FROM expert_contact WHERE id=? FOR UPDATE",
            { row, _ -> row.getTimestamp(1) == null }, contactId).firstOrNull() == true

    fun requireActive(contactId: Long) {
        if (!lockActive(contactId)) throw ExpertContactArchivedException()
    }

    fun isIdentityArchived(vararg keys: String): Boolean = keys.filter(String::isNotBlank)
        .flatMap { listOf(it, ExpertIdNormalizer.normalize(it)) }.distinct().any { key ->
            jdbc.queryForList(
                "SELECT id FROM expert_contact WHERE orcid_id=? AND archived_at IS NOT NULL LIMIT 1",
                Long::class.java, key
            ).isNotEmpty()
        }

    fun lockIdentityIsActive(vararg keys: String): Boolean =
        keys.filter(String::isNotBlank).map(ExpertIdNormalizer::normalize).distinct().sorted().none { key ->
            jdbc.query("SELECT archived_at FROM expert_contact WHERE orcid_id=? FOR UPDATE",
                { row, _ -> row.getTimestamp(1) != null }, key).any { it }
        }

    fun archivedKeys(): Set<String> = jdbc.queryForList(
        "SELECT orcid_id FROM expert_contact WHERE archived_at IS NOT NULL", String::class.java
    ).flatMap { listOf(it, ExpertIdNormalizer.normalize(it)) }.toSet()
}

class ExpertContactArchivedException : IllegalStateException("专家已归档，不能继续当前操作")
