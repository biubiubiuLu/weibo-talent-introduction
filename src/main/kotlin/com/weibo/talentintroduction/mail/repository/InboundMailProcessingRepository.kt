package com.weibo.talentintroduction.mail.repository

import com.weibo.talentintroduction.mail.domain.InboundMailProcessing
import org.springframework.data.jdbc.repository.query.Modifying
import org.springframework.data.jdbc.repository.query.Query
import org.springframework.data.repository.CrudRepository
import java.time.LocalDateTime

data class ReasonTypeCount(
    val reasonType: String,
    val count: Long
)

data class SenderAccountLastReceived(
    val senderAccountCode: String,
    val lastReceivedAt: LocalDateTime?
)

interface InboundMailProcessingRepository : CrudRepository<InboundMailProcessing, Long> {
    /**
     * 旧调用明确限定 INBOX；其他目录使用完整物理键查询，禁止按逻辑账号判重。
     */
    @Query("""
        SELECT * FROM inbound_mail_processing WHERE mailbox_owner_code = :mailboxOwnerCode
          AND uid_validity = :uidValidity AND imap_uid = :imapUid AND folder = 'INBOX'
    """)
    fun findByMailboxOwnerCodeAndUidValidityAndImapUid(
        mailboxOwnerCode: String,
        uidValidity: Long,
        imapUid: Long
    ): InboundMailProcessing?

    fun findByMailboxOwnerCodeAndFolderAndUidValidityAndImapUid(
        mailboxOwnerCode: String, folder: String, uidValidity: Long, imapUid: Long
    ): InboundMailProcessing?

    /** 同组跨目录/原邮箱与转发副本的内容判重；空 Message-ID 由调用方跳过。 */
    @Query("""
        SELECT * FROM inbound_mail_processing
         WHERE sender_account_code IN (:accountCodes) AND message_id IN (:messageIds)
           AND BINARY message_id IN (:messageIds)
           AND LOWER(from_email) = LOWER(:fromEmail)
         ORDER BY id LIMIT 1
    """)
    fun findReceivedCopy(accountCodes: List<String>, messageIds: List<String>, fromEmail: String): InboundMailProcessing?

    @Query("SELECT account_code FROM mail_sender_account WHERE account_code = :accountCode FOR UPDATE")
    fun lockReceivingGroup(accountCode: String): String?

    /**
     * I-3：组内历史空 owner 行（V134 之前）的严格指纹核验候选 —— 同一物理组的任意逻辑
     * 账号、`mailbox_owner_code IS NULL` 且同 UID 的行。调用方逐条核验（同 UID 且非空
     * Message-ID、From、秒级 receivedAt 全吻合才算已处理）；代际未知（0）不得回填。
     * [senderAccountCodes] 必须非空（组内至少含 owner），空集合会生成非法 `IN ()`。
     */
    @Query("""
        SELECT * FROM inbound_mail_processing
         WHERE mailbox_owner_code IS NULL
           AND folder = 'INBOX'
           AND sender_account_code IN (:senderAccountCodes)
           AND imap_uid = :imapUid
        ORDER BY id ASC
    """)
    fun findLegacyOwnerlessByGroupAndImapUid(
        senderAccountCodes: List<String>,
        imapUid: Long
    ): List<InboundMailProcessing>

    @Query("SELECT id FROM expert_contact WHERE id = :contactId AND archived_at IS NULL FOR UPDATE")
    fun lockPendingContact(contactId: Long): Long?

    /** A current read after the contact lock, not a repeatable-read snapshot. */
    @Query("""
        SELECT access_level FROM expert_mail_read_access
         WHERE expert_contact_id = :contactId AND username = 'user1' FOR UPDATE
    """)
    fun currentPendingAccessLevel(contactId: Long): String?

    @Modifying
    @Query("""
        UPDATE inbound_mail_processing
           SET process_status = 'PROCESSED', process_reason = :reason,
               reason_type = 'AUTO_RESPONSE', updated_at = :now
         WHERE id = :id AND process_status = 'MANUAL_REVIEW'
    """)
    fun reclassifyAutoResponse(id: Long, reason: String, now: LocalDateTime): Int

    @Modifying
    @Query("""
        UPDATE inbound_mail_processing
           SET expert_contact_id = :contactId, process_status = 'MANUAL_REVIEW',
               process_reason = 'MANUAL_BOUND', resolved_by = NULL,
               resolved_at = NULL, updated_at = :now
         WHERE id = :id AND expert_contact_id IS NULL
    """)
    fun bindPendingContact(id: Long, contactId: Long, now: LocalDateTime): Int

    @Modifying
    @Query("""
        UPDATE inbound_mail_processing
           SET process_status = 'PROCESSED', process_reason = 'MANUAL_RESOLVED',
               reason_type = 'MANUAL_RESOLVED', resolved_by = :operator,
               resolved_at = :now, updated_at = :now
         WHERE id = :id AND (process_status = 'MANUAL_REVIEW'
             OR (process_status = 'PROCESSED' AND reason_type = 'AUTO_RESPONSE' AND resolved_at IS NULL))
    """)
    fun resolvePending(id: Long, operator: String, now: LocalDateTime): Int

    @Modifying
    @Query("""
        UPDATE inbound_mail_processing
           SET process_status = 'MANUAL_REVIEW',
               process_reason = 'MANUAL_REOPENED',
               reason_type = NULL,
               resolved_at = NULL,
               resolved_by = NULL,
               pending_owner_username = CASE
                   WHEN pending_owner_username = 'user1' AND NOT EXISTS (
                       SELECT 1 FROM expert_mail_read_access a
                        WHERE a.expert_contact_id = inbound_mail_processing.expert_contact_id
                          AND a.username = 'user1' AND a.access_level = 'FULL'
                   ) THEN 'admin' ELSE pending_owner_username END,
               updated_at = :now
         WHERE id = :id
           AND process_status = 'PROCESSED'
           AND process_reason = 'MANUAL_RESOLVED'
           AND reason_type = 'MANUAL_RESOLVED'
    """)
    fun reopenManualResolved(id: Long, now: LocalDateTime): Int

    @Modifying
    @Query("""
        UPDATE inbound_mail_processing
           SET process_status = 'MANUAL_REVIEW',
               process_reason = 'MANUAL_AUTO_RESPONSE_CORRECTED', reason_type = NULL,
               resolved_at = NULL, resolved_by = NULL,
               pending_owner_username = CASE
                   WHEN pending_owner_username = 'user1' AND NOT EXISTS (
                       SELECT 1 FROM expert_mail_read_access a
                        WHERE a.expert_contact_id = inbound_mail_processing.expert_contact_id
                          AND a.username = 'user1' AND a.access_level = 'FULL'
                   ) THEN 'admin' ELSE pending_owner_username END,
               updated_at = :now
         WHERE id = :id AND expert_contact_id = :contactId
           AND process_status = 'PROCESSED' AND reason_type = 'AUTO_RESPONSE'
           AND resolved_at IS NULL
    """)
    fun restoreAutoResponseToPending(id: Long, contactId: Long, now: LocalDateTime): Int

    /** Caller holds lockPendingContact; a narrow write cannot overwrite concurrent profile/status edits. */
    @Modifying
    @Query("UPDATE expert_contact SET needs_manual_attention = TRUE WHERE id = :contactId")
    fun flagPendingContactAttention(contactId: Long): Int

    fun findAllByProcessStatusOrderByReceivedAtDesc(processStatus: String): List<InboundMailProcessing>

    fun findAllByProcessStatusAndExpertContactIdIsNullOrderByReceivedAtDesc(processStatus: String): List<InboundMailProcessing>

    fun findAllByExpertContactIdIsNullAndProcessStatusOrderByReceivedAtDesc(
        processStatus: String
    ): List<InboundMailProcessing>

    fun countByProcessStatus(processStatus: String): Long

    fun findFirstByExpertContactIdAndProcessStatusOrderByReceivedAtDesc(
        expertContactId: Long,
        processStatus: String
    ): InboundMailProcessing?

    fun countByExpertContactIdAndProcessStatus(
        expertContactId: Long,
        processStatus: String
    ): Long

    fun findAllByExpertContactId(expertContactId: Long): List<InboundMailProcessing>

    @Query("""
        SELECT * FROM inbound_mail_processing
        WHERE process_status = 'MANUAL_REVIEW'
          AND NOT EXISTS (SELECT 1 FROM expert_contact archived
                          WHERE archived.id = inbound_mail_processing.expert_contact_id AND archived.archived_at IS NOT NULL)
          AND pending_owner_username = :actor
          AND EXISTS (SELECT 1 FROM mail_sender_account a
                       WHERE a.account_code = sender_account_code AND a.account_code <> 'SIMULATOR_NOOP')
          AND (:actor <> 'user1' OR EXISTS (
              SELECT 1 FROM expert_mail_read_access g WHERE g.username = :actor
                AND g.expert_contact_id = inbound_mail_processing.expert_contact_id AND g.access_level = 'FULL'))
          AND (:reasonType IS NULL OR reason_type = :reasonType)
          AND (:email IS NULL OR from_email LIKE CONCAT('%', :email, '%'))
          AND (:subject IS NULL OR subject LIKE CONCAT('%', :subject, '%'))
        ORDER BY received_at DESC, id DESC
        LIMIT :limit OFFSET :offset
    """)
    fun findManualReviewQueue(
        reasonType: String?,
        email: String?,
        subject: String?,
        limit: Int,
        offset: Int,
        actor: String = "admin"
    ): List<InboundMailProcessing>

    @Query("""
        SELECT COUNT(*) FROM inbound_mail_processing
        WHERE process_status = 'MANUAL_REVIEW'
          AND NOT EXISTS (SELECT 1 FROM expert_contact archived
                          WHERE archived.id = inbound_mail_processing.expert_contact_id AND archived.archived_at IS NOT NULL)
          AND pending_owner_username = :actor
          AND EXISTS (SELECT 1 FROM mail_sender_account a
                       WHERE a.account_code = sender_account_code AND a.account_code <> 'SIMULATOR_NOOP')
          AND (:actor <> 'user1' OR EXISTS (
              SELECT 1 FROM expert_mail_read_access g WHERE g.username = :actor
                AND g.expert_contact_id = inbound_mail_processing.expert_contact_id AND g.access_level = 'FULL'))
          AND (:reasonType IS NULL OR reason_type = :reasonType)
          AND (:email IS NULL OR from_email LIKE CONCAT('%', :email, '%'))
          AND (:subject IS NULL OR subject LIKE CONCAT('%', :subject, '%'))
    """)
    fun countManualReviewQueue(
        reasonType: String?,
        email: String?,
        subject: String?,
        actor: String = "admin"
    ): Long

    /**
     * 收发件箱“待确认”队列：未关联专家的 MANUAL_REVIEW 来信及尚未确认的自动回复，
     * 账号范围由调用方传入（非模拟器集合），搜索/排序/分页全部在 SQL 完成。
     */
    @Query("""
        SELECT * FROM inbound_mail_processing
        WHERE ((process_status = 'MANUAL_REVIEW' AND expert_contact_id IS NULL)
               OR (process_status = 'PROCESSED' AND reason_type = 'AUTO_RESPONSE' AND resolved_at IS NULL))
          AND NOT EXISTS (SELECT 1 FROM expert_contact archived
                          WHERE archived.id = inbound_mail_processing.expert_contact_id AND archived.archived_at IS NOT NULL)
          AND pending_owner_username = :actor
          AND :actor <> 'user1'
          AND sender_account_code IN (:accountCodes)
          AND (:query IS NULL
               OR from_email LIKE CONCAT('%', :query, '%')
               OR subject LIKE CONCAT('%', :query, '%'))
        ORDER BY received_at DESC, id DESC
        LIMIT :limit OFFSET :offset
    """)
    fun findUnmatchedManualReviewQueue(
        accountCodes: List<String>,
        query: String?,
        limit: Int,
        offset: Int,
        actor: String = "admin"
    ): List<InboundMailProcessing>

    /** 同上 WHERE 的计数（I-8：过滤必须在 LIMIT/OFFSET 之前）。 */
    @Query("""
        SELECT COUNT(*) FROM inbound_mail_processing
        WHERE ((process_status = 'MANUAL_REVIEW' AND expert_contact_id IS NULL)
               OR (process_status = 'PROCESSED' AND reason_type = 'AUTO_RESPONSE' AND resolved_at IS NULL))
          AND NOT EXISTS (SELECT 1 FROM expert_contact archived
                          WHERE archived.id = inbound_mail_processing.expert_contact_id AND archived.archived_at IS NOT NULL)
          AND pending_owner_username = :actor
          AND :actor <> 'user1'
          AND sender_account_code IN (:accountCodes)
          AND (:query IS NULL
               OR from_email LIKE CONCAT('%', :query, '%')
               OR subject LIKE CONCAT('%', :query, '%'))
    """)
    fun countUnmatchedManualReviewQueue(accountCodes: List<String>, query: String?, actor: String = "admin"): Long

    @Query("""
        SELECT reason_type, COUNT(*) as count
        FROM inbound_mail_processing
        WHERE process_status = 'MANUAL_REVIEW' AND reason_type IS NOT NULL
        GROUP BY reason_type
    """)
    fun countGroupedByReasonType(): List<ReasonTypeCount>

    @Query("""
        SELECT COUNT(*) FROM inbound_mail_processing
        WHERE process_status = 'MANUAL_REVIEW'
          AND pending_owner_username = :actor
          AND (:actor <> 'user1' OR EXISTS (
              SELECT 1 FROM expert_mail_read_access g WHERE g.username = :actor
                AND g.expert_contact_id = inbound_mail_processing.expert_contact_id AND g.access_level = 'FULL'))
          AND sender_account_code IN (:accountCodes)
    """)
    fun countManualReviewByAccounts(accountCodes: List<String>, actor: String = "admin"): Long

    @Query("""
        SELECT reason_type, COUNT(*) as count
        FROM inbound_mail_processing
        WHERE process_status = 'MANUAL_REVIEW' AND reason_type IS NOT NULL
          AND pending_owner_username = :actor
          AND (:actor <> 'user1' OR EXISTS (
              SELECT 1 FROM expert_mail_read_access g WHERE g.username = :actor
                AND g.expert_contact_id = inbound_mail_processing.expert_contact_id AND g.access_level = 'FULL'))
          AND sender_account_code IN (:accountCodes)
        GROUP BY reason_type
    """)
    fun countGroupedByReasonTypeForAccounts(accountCodes: List<String>, actor: String = "admin"): List<ReasonTypeCount>

    @Query(
        """
        SELECT COUNT(*) FROM inbound_mail_processing
        WHERE process_status = 'MANUAL_REVIEW'
          AND received_at >= :from AND received_at < :to
        """
    )
    fun countManualReviewBetween(from: LocalDateTime, to: LocalDateTime): Long

    @Query(
        """
        SELECT COUNT(*) FROM inbound_mail_processing
        WHERE process_status = 'MANUAL_REVIEW' AND reason_type = 'UNMATCHED_CONTACT'
          AND received_at >= :from AND received_at < :to
        """
    )
    fun countUnmatchedBetween(from: LocalDateTime, to: LocalDateTime): Long

    @Query(
        """
        SELECT * FROM inbound_mail_processing
        WHERE received_at >= :from AND received_at < :to
          AND (:processStatus IS NULL OR process_status = :processStatus)
          AND (:reasonType IS NULL OR reason_type = :reasonType)
        ORDER BY received_at DESC
        LIMIT :limit OFFSET :offset
        """
    )
    fun listInboundActivity(
        from: LocalDateTime,
        to: LocalDateTime,
        processStatus: String?,
        reasonType: String?,
        limit: Int,
        offset: Int
    ): List<InboundMailProcessing>

    @Query(
        """
        SELECT COUNT(*) FROM inbound_mail_processing
        WHERE received_at >= :from AND received_at < :to
          AND (:processStatus IS NULL OR process_status = :processStatus)
          AND (:reasonType IS NULL OR reason_type = :reasonType)
        """
    )
    fun countInboundActivity(
        from: LocalDateTime,
        to: LocalDateTime,
        processStatus: String?,
        reasonType: String?
    ): Long

    @Query(
        """
        SELECT sender_account_code, MAX(received_at) AS last_received_at
          FROM inbound_mail_processing
         WHERE sender_account_code IS NOT NULL AND sender_account_code <> ''
         GROUP BY sender_account_code
        """
    )
    fun findLastReceivedAtPerAccount(): List<SenderAccountLastReceived>

    @Query(
        """
        SELECT * FROM inbound_mail_processing
        ORDER BY received_at ASC, id ASC
        LIMIT :limit OFFSET :offset
        """
    )
    fun findAllPagedOrderByReceivedAtAsc(limit: Int, offset: Int): List<InboundMailProcessing>

    @Query("SELECT COUNT(*) FROM inbound_mail_processing")
    fun countAll(): Long

    @Query(
        """
        SELECT p.* FROM inbound_mail_processing p
        WHERE p.received_at >= :from AND p.received_at < :to
          AND p.expert_contact_id IS NOT NULL
          AND (:qaRuleId IS NULL OR EXISTS (
                SELECT 1 FROM inbound_mail_tag t
                WHERE t.inbound_processing_id = p.id AND t.qa_rule_id = :qaRuleId))
          AND (:label IS NULL OR EXISTS (
                SELECT 1 FROM inbound_mail_tag t2
                WHERE t2.inbound_processing_id = p.id
                  AND t2.tag_type = 'CUSTOM'
                  AND t2.label = :label))
        ORDER BY p.received_at DESC
        LIMIT :limit OFFSET :offset
        """
    )
    fun listInboundSummary(
        from: LocalDateTime,
        to: LocalDateTime,
        qaRuleId: Long?,
        label: String?,
        limit: Int,
        offset: Int
    ): List<InboundMailProcessing>

    @Query(
        """
        SELECT COUNT(*) FROM inbound_mail_processing p
        WHERE p.received_at >= :from AND p.received_at < :to
          AND p.expert_contact_id IS NOT NULL
          AND (:qaRuleId IS NULL OR EXISTS (
                SELECT 1 FROM inbound_mail_tag t
                WHERE t.inbound_processing_id = p.id AND t.qa_rule_id = :qaRuleId))
          AND (:label IS NULL OR EXISTS (
                SELECT 1 FROM inbound_mail_tag t2
                WHERE t2.inbound_processing_id = p.id
                  AND t2.tag_type = 'CUSTOM'
                  AND t2.label = :label))
        """
    )
    fun countInboundSummary(
        from: LocalDateTime,
        to: LocalDateTime,
        qaRuleId: Long?,
        label: String?
    ): Long
}
