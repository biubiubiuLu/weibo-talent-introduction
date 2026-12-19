package com.weibo.talentintroduction.campaign.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.weibo.talentintroduction.audit.domain.OperatorActionType
import com.weibo.talentintroduction.audit.service.OperatorActionLogService
import com.weibo.talentintroduction.expert.service.ExpertArchiveIndex
import com.weibo.talentintroduction.expert.service.ExpertIdNormalizer
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.server.ResponseStatusException
import java.time.LocalDateTime

data class ExpertArchiveConfirmation(val orcidId: String, val email: String)

data class ExpertArchiveImpact(
    val id: Long, val orcidId: String, val expertName: String?, val email: String,
    val archivedAt: LocalDateTime?, val phase: String?, val failureCode: String?,
    val aliases: List<String>, val mails: Long, val drafts: Long, val inFlight: Long
)

@Service
class ExpertContactArchiveService(
    private val jdbc: JdbcTemplate,
    private val index: ExpertArchiveIndex,
    private val mapper: ObjectMapper,
    private val audit: OperatorActionLogService,
    transactionManager: PlatformTransactionManager
) {
    private val tx = TransactionTemplate(transactionManager).apply {
        isolationLevel = org.springframework.transaction.TransactionDefinition.ISOLATION_REPEATABLE_READ
    }
    private val log = LoggerFactory.getLogger(javaClass)

    fun listArchived(beforeId: Long?): List<ExpertArchiveImpact> =
        jdbc.queryForList(
            "SELECT id FROM expert_contact WHERE archived_at IS NOT NULL AND id < ? ORDER BY id DESC LIMIT 50",
            Long::class.java, beforeId ?: Long.MAX_VALUE
        ).map(::impact)

    fun impact(id: Long): ExpertArchiveImpact = impact(readContact(id, lock = false))

    @Transactional
    fun archive(id: Long, confirmation: ExpertArchiveConfirmation, actor: String): ExpertArchiveImpact {
        val contact = readContact(id, lock = true)
        if (contact.orcidId != confirmation.orcidId || contact.email != confirmation.email) {
            conflict("专家身份或主邮箱已变更，请刷新后确认")
        }
        if (contact.archivedAt != null) return impact(contact)
        val sameIdentity = jdbc.queryForList(
            "SELECT id FROM expert_contact WHERE orcid_id=? AND id<>? AND archived_at IS NULL FOR UPDATE",
            Long::class.java, contact.orcidId, id
        )
        if (sameIdentity.isNotEmpty()) {
            conflict("该画像身份仍由其他活跃联系人使用，无法安全归档")
        }
        val before = impact(contact)
        if (before.inFlight > 0) conflict("该专家有待发、发送中或结果未知的邮件，请先取消待发邮件或核实投递结果")
        jdbc.update("UPDATE expert_contact SET archived_at=CURRENT_TIMESTAMP(3), updated_at=updated_at WHERE id=?", id)
        jdbc.update("UPDATE expert_email_alias SET released_at=CURRENT_TIMESTAMP(3) WHERE expert_contact_id=? AND released_at IS NULL", id)
        jdbc.update("""UPDATE delayed_manual_reply SET revision=revision+1, public_error_code='SOURCE_CHANGED',
            updated_at_ms=CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000 AS UNSIGNED)
            WHERE expert_contact_id=? AND status='FAILED'""", id)
        jdbc.update("""UPDATE mailbox_reply_draft SET version=version+1, updated_at=CURRENT_TIMESTAMP(3)
            WHERE expert_contact_id=? AND state='ACTIVE'""", id)
        jdbc.update("""UPDATE mailbox_review_draft SET version=version+1, updated_at=CURRENT_TIMESTAMP(3)
            WHERE expert_contact_id=? AND deleted_at IS NULL AND state IN ('DRAFT','RETURNED')""", id)
        jdbc.update("""UPDATE mailbox_review_draft d SET state='RETURNED', version=version+1,
            reviewed_by=NULL, reviewed_at=NULL, approved_context_token=NULL, send_request_id=NULL, send_attempt_id=NULL,
            return_reason='专家已归档，请恢复后再提交审核', updated_at=CURRENT_TIMESTAMP(3)
            WHERE expert_contact_id=? AND deleted_at IS NULL AND state IN ('SUBMITTED','APPROVED')
            AND NOT EXISTS (SELECT 1 FROM mail_send_attempt a WHERE a.id=d.send_attempt_id AND a.status='SENT')""", id)
        jdbc.update("""INSERT INTO expert_contact_archive(expert_contact_id,phase,next_attempt_at)
            VALUES (?, 'SNAPSHOT', CURRENT_TIMESTAMP(3)) ON DUPLICATE KEY UPDATE phase='SNAPSHOT',
            es_snapshots=NULL, failure_code=NULL, attempt_count=0, next_attempt_at=CURRENT_TIMESTAMP(3), restore_actor=NULL""", id)
        audit.record("EXPERT_CONTACT", id, OperatorActionType.ARCHIVE_EXPERT_CONTACT, expertContactId = id,
            before = mapOf("expertKey" to contact.orcidId, "email" to contact.email, "aliasCount" to before.aliases.size),
            after = mapOf("archived" to true), operatorName = actor)
        return impact(id)
    }

    @Transactional
    fun restore(id: Long, actor: String): ExpertArchiveImpact {
        val contact = readContact(id, lock = true)
        if (contact.archivedAt == null) return impact(contact)
        val job = readJob(id) ?: error("Missing expert archive job")
        if (job.phase !in setOf("ARCHIVED", "RESTORE")) conflict("画像仍在归档，请稍后重试")
        requireAddressesAvailable(contact)
        jdbc.update("""UPDATE expert_contact_archive SET phase='RESTORE', failure_code=NULL,
            attempt_count=0, restore_actor=?, next_attempt_at=CURRENT_TIMESTAMP(3) WHERE expert_contact_id=?""", actor, id)
        return impact(id)
    }

    @Transactional
    fun retry(id: Long): ExpertArchiveImpact {
        readContact(id, lock = true)
        jdbc.update("""UPDATE expert_contact_archive SET next_attempt_at=CURRENT_TIMESTAMP(3)
            WHERE expert_contact_id=? AND phase IN ('SNAPSHOT','DELETE','RESTORE')""", id)
        return impact(id)
    }

    @Scheduled(fixedDelay = 10000, initialDelay = 10000)
    fun synchronize() {
        val ids = jdbc.queryForList("""SELECT expert_contact_id FROM expert_contact_archive
            WHERE phase IN ('SNAPSHOT','DELETE','RESTORE') AND next_attempt_at<=CURRENT_TIMESTAMP(3)
            ORDER BY next_attempt_at, expert_contact_id LIMIT 5""", Long::class.java)
        ids.forEach(::synchronizeOne)
    }

    private fun synchronizeOne(id: Long) {
        tx.executeWithoutResult {
            val contact = readContact(id, lock = true)
            val job = readJob(id) ?: return@executeWithoutResult
            if (!job.due) return@executeWithoutResult
            try {
                when (job.phase) {
                    "SNAPSHOT" -> {
                        val snapshots = index.capture(id, contact.orcidId)
                        jdbc.update("UPDATE expert_contact_archive SET es_snapshots=? WHERE expert_contact_id=?",
                            mapper.writeValueAsString(snapshots), id)
                        advance(id, "DELETE")
                    }
                    "DELETE" -> {
                        index.remove(id, contact.orcidId, index.decode(requireNotNull(job.snapshots)))
                        advance(id, "ARCHIVED")
                    }
                    "RESTORE" -> {
                        requireAddressesAvailable(contact)
                        index.restore(index.decode(requireNotNull(job.snapshots)))
                        jdbc.update("UPDATE expert_email_alias SET released_at=NULL WHERE expert_contact_id=?", id)
                        jdbc.update("UPDATE expert_contact SET archived_at=NULL, updated_at=updated_at WHERE id=?", id)
                        audit.record("EXPERT_CONTACT", id, OperatorActionType.RESTORE_EXPERT_CONTACT, expertContactId = id,
                            after = mapOf("archived" to false, "expertKey" to contact.orcidId), operatorName = job.restoreActor)
                        advance(id, "RESTORED")
                    }
                }
            } catch (e: ExpertArchiveIndex.SyncFailure) {
                reschedule(id, job, e.code, e)
            } catch (e: RestoreAddressConflict) {
                reschedule(id, job, "ADDRESS_OCCUPIED", e)
            }
        }
    }

    private fun reschedule(id: Long, job: Job, code: String, error: Exception) {
        val minutes = 1L shl job.attempts.coerceIn(0, 6)
        log.warn("Expert archive sync failed for contact {} in {}: {}", id, job.phase, code, error)
        jdbc.update("""UPDATE expert_contact_archive SET failure_code=?, attempt_count=attempt_count+1,
            next_attempt_at=TIMESTAMPADD(MINUTE, ?, CURRENT_TIMESTAMP(3)) WHERE expert_contact_id=?""", code, minutes, id)
    }

    private fun advance(id: Long, phase: String) {
        jdbc.update("""UPDATE expert_contact_archive SET phase=?, failure_code=NULL, attempt_count=0,
            next_attempt_at=CURRENT_TIMESTAMP(3) WHERE expert_contact_id=?""", phase, id)
    }

    private fun requireAddressesAvailable(contact: Contact) {
        val savedAliasKeys = jdbc.queryForList(
            "SELECT normalized_email FROM expert_email_alias WHERE expert_contact_id=?", String::class.java, contact.id
        )
        val addresses = (savedAliasKeys + contact.email.trim().lowercase()).distinct().sorted()
        for (address in addresses) {
            val primary = jdbc.queryForList("SELECT id FROM expert_contact WHERE active_primary_email=? FOR UPDATE",
                Long::class.java, address)
            val alias = jdbc.queryForList("SELECT expert_contact_id FROM expert_email_alias WHERE active_normalized_email=? FOR UPDATE",
                Long::class.java, address)
            if ((primary + alias).any { it != contact.id }) {
                throw RestoreAddressConflict()
            }
        }
    }

    private fun aliases(id: Long): List<String> = jdbc.queryForList(
        "SELECT email FROM expert_email_alias WHERE expert_contact_id=? ORDER BY id", String::class.java, id)

    private fun impact(contact: Contact): ExpertArchiveImpact {
        val id = contact.id
        val job = readJob(id)
        return ExpertArchiveImpact(
            id, contact.orcidId, contact.name, contact.email, contact.archivedAt, job?.phase, job?.failureCode, aliases(id),
            count("SELECT COUNT(*) FROM mail_record WHERE expert_contact_id=?", id),
            count("SELECT COUNT(*) FROM mailbox_reply_draft WHERE expert_contact_id=? AND state='ACTIVE'", id) +
                count("SELECT COUNT(*) FROM mailbox_review_draft WHERE expert_contact_id=? AND deleted_at IS NULL", id),
            count("SELECT COUNT(*) FROM delayed_manual_reply WHERE expert_contact_id=? AND status IN ('WAITING','SENDING','UNKNOWN')", id) +
                count("""SELECT COUNT(*) FROM mail_send_attempt WHERE orcid_id IN (?,?)
                    AND status IN ('DELIVERY_IN_PROGRESS','DELIVERY_UNKNOWN')""", contact.orcidId, ExpertIdNormalizer.normalize(contact.orcidId))
        )
    }

    private fun readContact(id: Long, lock: Boolean): Contact = jdbc.query(
        "SELECT id, orcid_id, expert_name, expert_email, archived_at FROM expert_contact WHERE id=?" +
            if (lock) " FOR UPDATE" else "",
        { rs, _ -> Contact(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getTimestamp(5)?.toLocalDateTime()) }, id
    ).firstOrNull() ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "专家不存在")

    private fun readJob(id: Long): Job? = jdbc.query(
        """SELECT phase, es_snapshots, failure_code, next_attempt_at <= CURRENT_TIMESTAMP(3), attempt_count, restore_actor
            FROM expert_contact_archive WHERE expert_contact_id=?""",
        { rs, _ -> Job(rs.getString(1), rs.getString(2), rs.getString(3), rs.getBoolean(4),
            rs.getInt(5), rs.getString(6)) }, id
    ).firstOrNull()

    private fun count(sql: String, vararg args: Any): Long =
        requireNotNull(jdbc.queryForObject(sql, Long::class.java, *args))

    private fun conflict(message: String): Nothing = throw ResponseStatusException(HttpStatus.CONFLICT, message)

    private data class Contact(val id: Long, val orcidId: String, val name: String?, val email: String, val archivedAt: LocalDateTime?)
    private data class Job(val phase: String, val snapshots: String?, val failureCode: String?,
                           val due: Boolean, val attempts: Int, val restoreActor: String?)
    private class RestoreAddressConflict : ResponseStatusException(HttpStatus.CONFLICT, "原邮箱或别名已被其他联系人使用，恢复已暂停")
}
