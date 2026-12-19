package com.weibo.talentintroduction.mail.repository

import com.weibo.talentintroduction.document.service.ExpertMaterialEligibility
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Repository
import com.weibo.talentintroduction.auth.config.MailReadOnlyPolicy
import com.weibo.talentintroduction.expert.service.ExpertRoleBindingService
import com.weibo.talentintroduction.mail.service.MailSenderAccountService
import com.weibo.talentintroduction.mail.service.MailboxHoldType
import com.weibo.talentintroduction.mail.service.MailboxProgressStatus
import java.sql.ResultSet
import java.time.LocalDateTime

/**
 * 专家会话查询（fast-p 07）专用 JDBC 仓库。
 *
 * 数据权威（I-1）：来信只取 linked inbound_mail_processing（排除未匹配与独立机器信；
 * 绝不再 UNION INBOUND mail_record 重复计数）；发件只取 OUTBOUND mail_record。
 * 事件时间 = processing.received_at / OUTBOUND 的 COALESCE(sent_at, created_at)；
 * 稳定排序键 (event_at, source_rank, id)，source_rank 1=MAIL_RECORD 2=INBOUND_PROCESSING。
 * 文本列沿既有 mailbox SQL 显式统一 utf8mb4_unicode_ci，避免 UNION 排序字符集冲突。
 *
 * summary / count / timeline 共用 UI union（[uiMessageUnionSql]），审核使用真实邮件 union。
 * 聚合在账号范围（accountCodes ∩ accountCode）全历史计算；方向/日期/主题/标签等
 * 消息级筛选只经 EXISTS 限定专家 membership，绝不影响聚合口径（I-2/I-4）。
 */
@Repository
class MailboxConversationRepository(
    private val jdbcTemplate: NamedParameterJdbcTemplate
) {
    /**
     * Full real conversation fingerprint. Length-prefixed UTF-8 fields distinguish null,
     * empty strings and field boundaries; processing labels/status deliberately do not participate.
     */
    fun reviewContext(contactId: Long, accountCodes: List<String>): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val lengthPrefix = java.nio.ByteBuffer.allocate(4)
        fun feed(value: String?) {
            if (value == null) {
                digest.update(lengthPrefix.clear().putInt(-1).array())
            } else {
                val bytes = value.toByteArray(Charsets.UTF_8)
                digest.update(lengthPrefix.clear().putInt(bytes.size).array())
                digest.update(bytes)
            }
        }
        feed("mailbox-review-context-v1")
        feed(contactId.toString())
        if (accountCodes.isNotEmpty()) {
            val sql = """
                SELECT u.* FROM (${rawMailUnionSql(includeBody = true)}) u
                JOIN mail_sender_account a ON a.account_code=u.account_code
                WHERE u.expert_contact_id=:contactId AND a.account_code<>:simulator
                ORDER BY u.source_rank,u.id
            """.trimIndent()
            val p = MapSqlParameterSource().addValue("contactId", contactId)
                .addValue("accountCodes", accountCodes).addValue("accountCode", null)
                .addValue("simulator", MailSenderAccountService.SIMULATOR_ACCOUNT_CODE)
                .addValue("username", "")
            jdbcTemplate.query(sql, p, org.springframework.jdbc.core.RowCallbackHandler { rs ->
                feed(rs.getString("source"))
                feed(rs.getLong("id").toString())
                feed(rs.getString("account_code"))
                feed(rs.getString("direction"))
                feed(rs.getTimestamp("event_at")?.toLocalDateTime()?.toString())
                feed(rs.getString("message_id"))
                feed(rs.getString("in_reply_to"))
                feed(rs.getString("subject"))
                feed(rs.getString("body"))
                feed(rs.getString("cleaned_body"))
                feed(rs.getString("send_status"))
            })
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    // ------------------------------------------------------------------
    // 参数与投影
    // ------------------------------------------------------------------

    /** 会话 summary 的消息级筛选（均为可空白名单值；方向由 service/controller 白名单约束）。 */
    data class ConversationFilter(
        val accountCodes: List<String>,
        val accountCode: String? = null,
        val q: String? = null,
        val followed: Boolean = false,
        val repliedOnly: Boolean = false,
        val waitingReply: Boolean = false,
        val pendingOnly: Boolean = false,
        val direction: String? = null,
        val startTime: LocalDateTime? = null,
        val endTime: LocalDateTime? = null,
        val subject: String? = null,
        val label: String? = null,
        val recipientEmail: String? = null,
        val keyword: String? = null,
        /** 01 (I-4)：只看当前用户的挂起专家；默认 false 保持既有调用兼容。 */
        val suspendedOnly: Boolean = false,
        /** 01 (I-4)：只看当前用户的“已提供”专家；与 followed 同层 AND（同传得空集）。 */
        val providedOnly: Boolean = false,
        /** 只看当前用户的“待答复”专家；与 followed/providedOnly 同层 AND（同传得空集）。 */
        val awaitingReplyOnly: Boolean = false,
        val reviewPendingOnly: Boolean = false,
        val expertScope: String = "ALL",
        val accessLevel: String = "ALL",
        val draftsOnly: Boolean = false,
        /** 待追进：仅限当前用户跟进中、曾有真实回信、无待处理且未挂起、距最近一次真实回信超过 14 天。 */
        val staleFollowUpOnly: Boolean = false,
        val staleFollowUpCutoff: LocalDateTime? = null,
        val meetingFilter: String = "ALL",
        val sortBy: String = "DEFAULT",
        val boundRole: String = ExpertRoleBindingService.FILTER_ALL,
        val materialIds: Set<Long> = emptySet(),
        val materialExclude: Boolean = true
    )

    data class ConversationSummarySqlRow(
        val expertContactId: Long,
        val expertName: String?,
        val expertEmail: String,
        val orcidId: String,
        val receivedCount: Long,
        val sentCount: Long,
        val failedCount: Long,
        val pendingCount: Long,
        val latestEventAt: LocalDateTime,
        /**
         * 01 (I-1/I-4)：DB 真值三态（无行 = NONE）。`followed` 由同一次读取派生，
         * 绝不二次查询状态或布尔。
         */
        val progressStatus: MailboxProgressStatus,
        val delayedPendingCount: Long = 0
    ) {
        val followed: Boolean
            get() = progressStatus == MailboxProgressStatus.FOLLOWING
    }

    data class ConversationLatestMessageRow(
        val source: String,
        val id: Long,
        val direction: String,
        val accountCode: String?,
        val subject: String?,
        val preview: String?,
        val eventAt: LocalDateTime,
        val sendStatus: String?,
        val processStatus: String?
    )

    data class ConversationLatestInboundRow(
        val processingId: Long,
        val accountCode: String,
        val messageId: String?,
        val receivedAt: LocalDateTime
    )

    data class ConversationAccountCodesRow(
        val expertContactId: Long,
        val accountCodes: List<String>
    )

    data class ConversationMaterialCountRow(
        val expertContactId: Long,
        val materialCount: Long
    )

    /**
     * 当前页专家的真实挂起摘要（01/T3/I-1/I-3）。
     *
     * suspended/suspendReason 来自新表 `expert_mailbox_suspension` 的 (username, contactId)
     * 行存在性；suspensionPendingCount 是跨该专家所有真实账号的 MANUAL_REVIEW 聚合
     * （排除 SIMULATOR_NOOP 与不存在账号），与列表原 pendingCount（受账号筛选）语义分离。
     */
    data class ConversationSuspensionStateRow(
        val expertContactId: Long,
        val suspended: Boolean,
        val suspendReason: String?,
        val suspensionPendingCount: Long,
        val holdType: MailboxHoldType? = if (suspended) MailboxHoldType.SUSPENDED else null,
        val awaitingReply: Boolean = holdType == MailboxHoldType.AWAITING_REPLY
    )

    data class ConversationMessageSqlRow(
        val source: String,
        val id: Long,
        val expertContactId: Long,
        val direction: String,
        val accountCode: String?,
        val subject: String?,
        val body: String?,
        val cleanedBody: String?,
        val eventAt: LocalDateTime,
        val sendStatus: String?,
        val processStatus: String?,
        val messageId: String?,
        val inReplyTo: String?
    )

    /** timeline 游标键（keyset，(event_at, source_rank, id) 严格更旧）。 */
    data class ConversationKeyset(
        val beforeTime: LocalDateTime,
        val beforeSourceRank: Int,
        val beforeId: Long
    )

    class TimelinePage(
        val rows: List<ConversationMessageSqlRow>,
        val hasMore: Boolean
    )

    // ------------------------------------------------------------------
    // summary / count
    // ------------------------------------------------------------------

    /** 会话专家数（受全部筛选/关注/等待/待处理约束；专家级去重后再计数）。 */
    fun countConversations(username: String, filter: ConversationFilter): Long {
        val eligibility = membership(filter)
        if (eligibility.impossible) return 0L
        val sql = """
            SELECT COUNT(*) FROM (
                SELECT u.expert_contact_id AS expert_contact_id
                  FROM (${uiMessageUnionSql(includeBody = false)}) u
                  JOIN expert_contact ec ON ec.id = u.expert_contact_id
                 WHERE ${expertPredicates(username, filter, eligibility)}
                 GROUP BY u.expert_contact_id
                 ${havingClause(filter)}
            ) counted
        """.trimIndent()
        return jdbcTemplate.queryForObject(sql, params(username, filter), Long::class.java) ?: 0L
    }

    /** Page projection: one query for all contacts, without loading any draft content. */
    fun reviewPendingCountsByContacts(
        contactIds: List<Long>,
        accountCodes: List<String>,
        accountCode: String?
    ): Map<Long, Long> {
        if (contactIds.isEmpty() || accountCodes.isEmpty()) return emptyMap()
        val p = params("", ConversationFilter(accountCodes, accountCode))
            .addValue("contactIds", contactIds)
        return jdbcTemplate.query("""
            SELECT d.expert_contact_id, COUNT(*) AS pending_count
              FROM mailbox_review_draft d
              JOIN expert_contact ec ON ec.id = d.expert_contact_id
             WHERE d.expert_contact_id IN (:contactIds) AND ${reviewPendingPredicate()}
             GROUP BY d.expert_contact_id
        """.trimIndent(), p) { rs, _ -> rs.getLong("expert_contact_id") to rs.getLong("pending_count") }.toMap()
    }

    /** Draft count over the complete non-chip candidate scope, not merely the current page. */
    fun reviewPendingTotal(username: String, filter: ConversationFilter): Long {
        if (MailReadOnlyPolicy.isReader(username) || filter.accountCodes.isEmpty()) return 0L
        val scope = filter.copy(
            followed = false, providedOnly = false, awaitingReplyOnly = false, repliedOnly = false,
            pendingOnly = false, waitingReply = false, suspendedOnly = false,
            staleFollowUpOnly = false, staleFollowUpCutoff = null
        )
        val eligibility = membership(scope)
        if (eligibility.impossible) return 0L
        val sql = """
            SELECT COUNT(*) FROM mailbox_review_draft d
              JOIN (
                  SELECT DISTINCT u.expert_contact_id
                    FROM (${uiMessageUnionSql(includeBody = false)}) u
                    JOIN expert_contact ec ON ec.id = u.expert_contact_id
                   WHERE ${expertPredicates(username, scope, eligibility)}
              ) candidates ON candidates.expert_contact_id = d.expert_contact_id
             WHERE ${reviewPendingPredicate()}
        """.trimIndent()
        return jdbcTemplate.queryForObject(sql, params(username, scope), Long::class.java) ?: 0L
    }

    /** Admin toolbar units over all real conversations, independent of list filters/page. */
    fun filterCounts(accountCodes: List<String>): Pair<Long, Long> {
        if (accountCodes.isEmpty()) return 0L to 0L
        val scope = ConversationFilter(accountCodes)
        val writable = jdbcTemplate.queryForObject("""
            SELECT COUNT(DISTINCT u.expert_contact_id)
              FROM (${uiMessageUnionSql(includeBody = false)}) u
              JOIN expert_contact ec ON ec.id = u.expert_contact_id
             WHERE ec.archived_at IS NULL AND EXISTS (
                 SELECT 1 FROM expert_mail_read_access access_grant
                  WHERE access_grant.expert_contact_id = ec.id
                    AND access_grant.username = 'user1' AND access_grant.access_level = 'FULL')
        """.trimIndent(), params("", scope), Long::class.java) ?: 0L
        return writable to reviewPendingTotal("admin", scope)
    }

    /** Account existence, not automatic-send eligibility, determines review visibility. */
    private fun reviewPendingPredicate(): String = """
        d.state = 'SUBMITTED' AND d.deleted_at IS NULL
        AND d.account_code IN (:accountCodes)
        AND (:accountCode IS NULL OR d.account_code = :accountCode)
        AND EXISTS (
            SELECT 1 FROM mail_sender_account review_account
             WHERE review_account.account_code = d.account_code
               AND review_account.account_code <> '${MailSenderAccountService.SIMULATOR_ACCOUNT_CODE}')
    """.trimIndent()

    /**
     * 会话专家分页 summary（先 DB 聚合专家再分页）。每行只含聚合口径字段与最新事件
     * 时间，绝不含邮件正文；latestMessage/latestInbound/accountCodes/materialCount
     * 由调用方按本页 contact id 集合追加查询（[latestMessageByContacts] 等）。
     */
    fun pageConversations(
        username: String,
        filter: ConversationFilter,
        size: Int,
        offset: Long
    ): List<ConversationSummarySqlRow> {
        val eligibility = membership(filter)
        if (eligibility.impossible) return emptyList()
        val sql = """
            SELECT u.expert_contact_id AS expert_contact_id,
                   CONVERT(ec.expert_name USING utf8mb4) COLLATE utf8mb4_unicode_ci AS expert_name,
                   CONVERT(ec.expert_email USING utf8mb4) COLLATE utf8mb4_unicode_ci AS expert_email,
                   CONVERT(ec.orcid_id USING utf8mb4) COLLATE utf8mb4_unicode_ci AS orcid_id,
                   SUM(u.received_flag) AS received_count,
                   SUM(u.sent_flag) AS sent_count,
                   SUM(u.failed_flag) AS failed_count,
                   SUM(u.pending_flag) AS pending_count,
                   SUM(u.delayed_waiting_flag) AS delayed_pending_count,
                   MAX(u.event_at) AS latest_event_at,
                   COALESCE((
                       SELECT ef.progress_status FROM expert_follow ef
                        WHERE ef.username = :username
                          AND ef.expert_contact_id = u.expert_contact_id
                   ), 'NONE') AS progress_status
              FROM (${uiMessageUnionSql(includeBody = false)}) u
              JOIN expert_contact ec ON ec.id = u.expert_contact_id
             WHERE ${expertPredicates(username, filter, eligibility)}
             GROUP BY u.expert_contact_id, ec.expert_name, ec.expert_email, ec.orcid_id
             ${havingClause(filter)}
             ORDER BY ${orderByClause(filter)}
             LIMIT :size OFFSET :offset
        """.trimIndent()
        val p = params(username, filter)
        p.addValue("size", size)
        p.addValue("offset", offset)
        return jdbcTemplate.query(sql, p) { rs, _ -> rs.toSummaryRow() }
    }

    /**
     * EXPLAIN 诊断（只读、不执行主查询）：供 mysqlIt 集成测试对同一份 SQL 做计划
     * 健全性检查（G-1）。MySQL 支持 EXPLAIN 预编译语句，命名参数原样绑定。
     * 与 [pageConversations] 共用 [orderByClause]，保证诊断 SQL 与执行 SQL 的排序不漂移。
     */
    fun explainConversationsPage(
        username: String,
        filter: ConversationFilter,
        size: Int,
        offset: Long
    ): List<Map<String, Any>> {
        val eligibility = membership(filter)
        val sql = """
            SELECT u.expert_contact_id AS expert_contact_id,
                   CONVERT(ec.expert_name USING utf8mb4) COLLATE utf8mb4_unicode_ci AS expert_name,
                   CONVERT(ec.expert_email USING utf8mb4) COLLATE utf8mb4_unicode_ci AS expert_email,
                   CONVERT(ec.orcid_id USING utf8mb4) COLLATE utf8mb4_unicode_ci AS orcid_id,
                   SUM(u.received_flag) AS received_count,
                   SUM(u.sent_flag) AS sent_count,
                   SUM(u.failed_flag) AS failed_count,
                   SUM(u.pending_flag) AS pending_count,
                   MAX(u.event_at) AS latest_event_at,
                   COALESCE((
                       SELECT ef.progress_status FROM expert_follow ef
                        WHERE ef.username = :username
                          AND ef.expert_contact_id = u.expert_contact_id
                   ), 'NONE') AS progress_status
              FROM (${uiMessageUnionSql(includeBody = false)}) u
              JOIN expert_contact ec ON ec.id = u.expert_contact_id
             WHERE ${expertPredicates(username, filter, eligibility)}
             GROUP BY u.expert_contact_id, ec.expert_name, ec.expert_email, ec.orcid_id
             ${havingClause(filter)}
             ORDER BY ${orderByClause(filter)}
             LIMIT :size OFFSET :offset
        """.trimIndent()
        val p = params(username, filter)
        p.addValue("size", size)
        p.addValue("offset", offset)
        return jdbcTemplate.queryForList("EXPLAIN $sql", p)
    }

    /**
     * 分页前排序的唯一私有 order 片段（I-1），page 与 explain 共用。
     *
     * 排序键：`latest_reply_at = MAX(CASE WHEN u.source = 'INBOUND_PROCESSING' THEN u.event_at END)`
     * （纯本地 SQL 投影，无表字段、无新响应字段）。"全部" 视图（非关注/待处理/旧 waitingReply）：
     * 待处理>0 在前 → 最近来信为 NULL（无来信，仅有发件）置底 → 最近来信倒序 → contactId DESC 稳定。
     * 关注/待处理/旧 waitingReply 省略 pending 首项（只按最近来信倒序 + 稳定 id）。
     * 聚合先 GROUP BY 再排序 LIMIT；count 不受排序影响。
     */
    private fun orderByClause(filter: ConversationFilter): String {
        if (filter.sortBy == "MEETING_TIME_DESC" || filter.sortBy == "MEETING_TIME_ASC") {
            val aggregate = if (filter.sortBy == "MEETING_TIME_ASC") "MIN" else "MAX"
            val direction = if (filter.sortBy == "MEETING_TIME_ASC") "ASC" else "DESC"
            val meetingTime = "(SELECT $aggregate(mce_sort.starts_at_utc) FROM meeting_calendar_event mce_sort " +
                "WHERE mce_sort.expert_contact_id = u.expert_contact_id AND mce_sort.status = 'ACTIVE')"
            return listOf(
                "CASE WHEN $meetingTime IS NULL THEN 1 ELSE 0 END ASC",
                "$meetingTime $direction",
                "u.expert_contact_id DESC"
            ).joinToString(", ")
        }
        val latestReply = "MAX(CASE WHEN u.source = 'INBOUND_PROCESSING' THEN u.event_at END)"
        val plainOrder = listOf(
            "CASE WHEN $latestReply IS NULL THEN 1 ELSE 0 END ASC",
            "$latestReply DESC",
            "u.expert_contact_id DESC"
        )
        val pendingFirst = if (filter.followed || filter.repliedOnly || filter.pendingOnly ||
            filter.waitingReply || filter.suspendedOnly || filter.providedOnly ||
            filter.awaitingReplyOnly || filter.staleFollowUpOnly
        ) {
            emptyList()
        } else {
            listOf("CASE WHEN SUM(u.pending_flag) > 0 THEN 0 ELSE 1 END ASC")
        }
        return (pendingFirst + plainOrder).joinToString(", ")
    }

    // ------------------------------------------------------------------
    // summary 追加投影（本页 contact id 集合）
    // ------------------------------------------------------------------

    /** 每位专家的最近一条消息（双来源中 event 最大者；并列按 (source_rank, id) 稳定）。
     *  MySQL 5.7 兼容：同一账号范围/来源内 NOT EXISTS 反连接实现 groupwise max，
     *  禁 ROW_NUMBER/OVER（旧线上服务端解析窗口函数报 1064）。 */
    fun latestMessageByContacts(
        contactIds: List<Long>,
        accountCodes: List<String>,
        accountCode: String?
    ): Map<Long, ConversationLatestMessageRow> {
        if (contactIds.isEmpty()) return emptyMap()
        val sql = """
            SELECT u.expert_contact_id AS expert_contact_id,
                   u.source AS source,
                   u.id AS id,
                   u.direction AS direction,
                   u.account_code AS account_code,
                   u.subject AS subject,
                   u.preview AS preview,
                   u.event_at AS event_at,
                   u.send_status AS send_status,
                   u.process_status AS process_status
              FROM (${uiMessageUnionSql(includeBody = false)}) u
             WHERE u.expert_contact_id IN (:contactIds)
               AND NOT EXISTS (
                   SELECT 1
                     FROM (${uiMessageUnionSql(includeBody = false)}) newer
                    WHERE newer.expert_contact_id = u.expert_contact_id
                      AND (newer.event_at > u.event_at
                           OR (newer.event_at = u.event_at
                               AND newer.source_rank > u.source_rank)
                           OR (newer.event_at = u.event_at
                               AND newer.source_rank = u.source_rank
                               AND newer.id > u.id))
               )
        """.trimIndent()
        val p = MapSqlParameterSource()
            .addValue("contactIds", contactIds)
            .addValue("accountCodes", accountCodes)
            .addValue("accountCode", accountCode)
            .addValue("username", "")
        return jdbcTemplate.query(sql, p) { rs, _ ->
            rs.getLong("expert_contact_id") to rs.toLatestMessageRow()
        }.toMap()
    }

    /** 每位专家最近一封来信（真实 processing.id，绝不从 mail_record 推算）。
     *  MySQL 5.7 兼容：候选与反连接对手都限 INBOUND_PROCESSING，见 [latestMessageByContacts]。 */
    fun latestInboundByContacts(
        contactIds: List<Long>,
        accountCodes: List<String>,
        accountCode: String?
    ): Map<Long, ConversationLatestInboundRow> {
        if (contactIds.isEmpty()) return emptyMap()
        val sql = """
            SELECT u.expert_contact_id AS expert_contact_id,
                   u.id AS processing_id,
                   u.account_code AS account_code,
                   u.message_id AS message_id,
                   u.event_at AS received_at
              FROM (${uiMessageUnionSql(includeBody = false)}) u
             WHERE u.expert_contact_id IN (:contactIds)
               AND u.source = 'INBOUND_PROCESSING'
               AND NOT EXISTS (
                   SELECT 1
                     FROM (${uiMessageUnionSql(includeBody = false)}) newer
                    WHERE newer.expert_contact_id = u.expert_contact_id
                      AND newer.source = 'INBOUND_PROCESSING'
                      AND (newer.event_at > u.event_at
                           OR (newer.event_at = u.event_at
                               AND newer.source_rank > u.source_rank)
                           OR (newer.event_at = u.event_at
                               AND newer.source_rank = u.source_rank
                               AND newer.id > u.id))
               )
        """.trimIndent()
        val p = MapSqlParameterSource()
            .addValue("contactIds", contactIds)
            .addValue("accountCodes", accountCodes)
            .addValue("accountCode", accountCode)
            .addValue("username", "")
        return jdbcTemplate.query(sql, p) { rs, _ ->
            rs.getLong("expert_contact_id") to ConversationLatestInboundRow(
                processingId = rs.getLong("processing_id"),
                accountCode = rs.getString("account_code"),
                messageId = rs.getString("message_id"),
                receivedAt = rs.localDateTime("received_at")
            )
        }.toMap()
    }

    /** 每位专家在账号范围内出现过的发件账号（去重，排序稳定）。 */
    fun accountCodesByContacts(
        contactIds: List<Long>,
        accountCodes: List<String>,
        accountCode: String?
    ): Map<Long, List<String>> {
        if (contactIds.isEmpty()) return emptyMap()
        val sql = """
            SELECT u.expert_contact_id AS expert_contact_id,
                   GROUP_CONCAT(DISTINCT u.account_code ORDER BY u.account_code SEPARATOR ',') AS account_codes
              FROM (${uiMessageUnionSql(includeBody = false)}) u
             WHERE u.expert_contact_id IN (:contactIds)
             GROUP BY u.expert_contact_id
        """.trimIndent()
        val p = MapSqlParameterSource()
            .addValue("contactIds", contactIds)
            .addValue("accountCodes", accountCodes)
            .addValue("accountCode", accountCode)
            .addValue("username", "")
        return jdbcTemplate.query(sql, p) { rs, _ ->
            val codes = rs.getString("account_codes")
                ?.split(",")
                ?.filter { it.isNotBlank() }
                ?: emptyList()
            rs.getLong("expert_contact_id") to codes
        }.toMap()
    }

    /** 每位专家全体资料数（expert_document；不随账号范围/筛选变化）。 */
    fun materialCountByContacts(contactIds: List<Long>): Map<Long, Long> {
        if (contactIds.isEmpty()) return emptyMap()
        val sql = """
            SELECT d.expert_contact_id AS expert_contact_id, COUNT(*) AS material_count
              FROM expert_document d
              JOIN mail_attachment a ON a.id = d.mail_attachment_id
             WHERE d.expert_contact_id IN (:contactIds)
               AND ${ExpertMaterialEligibility.MATERIAL_SQL}
             GROUP BY d.expert_contact_id
        """.trimIndent()
        return jdbcTemplate.query(sql, MapSqlParameterSource("contactIds", contactIds)) { rs, _ ->
            rs.getLong("expert_contact_id") to rs.getLong("material_count")
        }.toMap()
    }

    /**
     * 当前页专家挂起摘要（01/T3/I-1/I-3）：一次批量读取，禁止逐专家 N+1 与窗口函数。
     *
     * 两条参数化查询各覆盖当前页真实 id 集合（空集合直接返回，绝不执行 `IN ()`）：
     * 1. `expert_mailbox_suspension` 当前用户行 → suspended/reason（行存在即挂起 I-1）；
     * 2. `inbound_mail_processing JOIN mail_sender_account` 的 MANUAL_REVIEW 分组聚合 →
     *    跨账号 pending（排除 SIMULATOR_NOOP，不带 enabled/账号/date I-3）。
     *
     * 未出现在任一结果中的 id 填默认 (false, null, 0)，因此新表无行时也返回真实跨账号
     * pending，绝不把未挂起当 0 展示为已挂起。
     */
    fun suspensionStatesByContacts(
        username: String,
        contactIds: List<Long>
    ): Map<Long, ConversationSuspensionStateRow> {
        if (contactIds.isEmpty()) return emptyMap()
        val states = contactIds.associateWith { id ->
            ConversationSuspensionStateRow(
                expertContactId = id,
                suspended = false,
                suspendReason = null,
                suspensionPendingCount = 0L
            )
        }.toMutableMap()

        val suspensionSql = """
            SELECT expert_contact_id AS expert_contact_id, reason AS reason, hold_type AS hold_type
              FROM expert_mailbox_suspension
             WHERE username = :username
               AND expert_contact_id IN (:contactIds)
        """.trimIndent()
        jdbcTemplate.query(
            suspensionSql,
            MapSqlParameterSource()
                .addValue("username", username)
                .addValue("contactIds", contactIds)
        ) { rs, _ ->
            val rawType = rs.getString("hold_type")
            val type = if (rawType.isNullOrBlank()) MailboxHoldType.SUSPENDED else MailboxHoldType.valueOf(rawType)
            Triple(rs.getLong("expert_contact_id"), rs.getString("reason"), type)
        }
            .forEach { (id, reason, type) ->
                states[id]?.let {
                    states[id] = it.copy(
                        suspended = type == MailboxHoldType.SUSPENDED,
                        suspendReason = reason,
                        holdType = type,
                        awaitingReply = type == MailboxHoldType.AWAITING_REPLY
                    )
                }
            }

        // 跨账号真实待处理：JOIN 排除不存在账号，显式排除模拟账号；不含 enabled / date / 账号范围。
        val pendingSql = """
            SELECT imp.expert_contact_id AS expert_contact_id, COUNT(*) AS pending_count
              FROM inbound_mail_processing imp
              JOIN mail_sender_account msa ON msa.account_code = imp.sender_account_code
             WHERE imp.expert_contact_id IN (:contactIds)
               AND imp.process_status = :manualReviewStatus
               AND imp.pending_owner_username = :username
               AND (:username <> 'user1' OR EXISTS (
                   SELECT 1 FROM expert_mail_read_access owner_access
                    WHERE owner_access.username = :username
                      AND owner_access.expert_contact_id = imp.expert_contact_id
                      AND owner_access.access_level = 'FULL'))
               AND msa.account_code <> :simulatorCode
             GROUP BY imp.expert_contact_id
        """.trimIndent()
        jdbcTemplate.query(
            pendingSql,
            MapSqlParameterSource()
                .addValue("contactIds", contactIds)
                .addValue("username", username)
                .addValue("manualReviewStatus", PROCESS_STATUS_MANUAL_REVIEW)
                .addValue("simulatorCode", MailSenderAccountService.SIMULATOR_ACCOUNT_CODE)
        ) { rs, _ -> rs.getLong("expert_contact_id") to rs.getLong("pending_count") }
            .forEach { (id, count) ->
                states[id]?.let { states[id] = it.copy(suspensionPendingCount = count) }
            }

        return states
    }

    // ------------------------------------------------------------------
    // 读取准入（02 I-2）
    // ------------------------------------------------------------------

    /**
     * 只读账号对单个专家的授权读取（每次请求一次 `expert_mail_read_access` 查询，无缓存）。
     *
     * 关系即状态：行存在即允许。grant 缺失与专家不存在**都**返回 false —— 调用方统一映射
     * 403 `MAIL_READ_FORBIDDEN`，绝不泄露专家是否存在。参数化 JDBC，username 只来自
     * session 身份；本查询不写任何表。
     */
    fun hasReadAccess(username: String, contactId: Long): Boolean {
        if (username.isBlank() || contactId <= 0L) return false
        val count = jdbcTemplate.queryForObject(
            """
            SELECT COUNT(*) FROM expert_mail_read_access
             WHERE username = :username AND expert_contact_id = :contactId
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("username", username)
                .addValue("contactId", contactId),
            Long::class.java
        ) ?: 0L
        return count > 0L
    }

    // ------------------------------------------------------------------
    // timeline（单专家消息）
    // ------------------------------------------------------------------
    /**
     * 单个专家的往来消息（默认取最新窗口；before 为空取最新 limit 条）。
     * keyset (event_at DESC, source_rank DESC, id DESC) 严格更旧；同时间戳不丢不重。
     * 返回行按 DESC 排列（新→旧），由 service 逆转为正序展示；hasMore = 还有更早消息。
     * 行包含完整 body/cleanedBody（仅当前专家 timeline 加载正文；summary 永不携带）。
     */
    fun timelineMessages(
        contactId: Long,
        filter: ConversationFilter,
        before: ConversationKeyset?,
        limit: Int
    ): TimelinePage {
        val sql = """
            SELECT u.expert_contact_id AS expert_contact_id,
                   u.source AS source,
                   u.id AS id,
                   u.direction AS direction,
                   u.account_code AS account_code,
                   u.subject AS subject,
                   u.body AS body,
                   u.cleaned_body AS cleaned_body,
                   u.event_at AS event_at,
                   u.send_status AS send_status,
                   u.process_status AS process_status,
                   u.message_id AS message_id,
                   u.in_reply_to AS in_reply_to
              FROM (${uiMessageUnionSql(includeBody = true)}) u
             WHERE u.expert_contact_id = :contactId
               AND (:beforeTime IS NULL
                    OR u.event_at < :beforeTime
                    OR (u.event_at = :beforeTime
                        AND (u.source_rank < :beforeSourceRank
                             OR (u.source_rank = :beforeSourceRank AND u.id < :beforeId))))
             ORDER BY u.event_at DESC, u.source_rank DESC, u.id DESC
             LIMIT :fetchLimit
        """.trimIndent()
        val p = params("", filter)
        p.addValue("contactId", contactId)
        p.addValue("beforeTime", before?.beforeTime)
        p.addValue("beforeSourceRank", before?.beforeSourceRank)
        p.addValue("beforeId", before?.beforeId)
        p.addValue("fetchLimit", limit + 1)
        val rows = jdbcTemplate.query(sql, p) { rs, _ -> rs.toMessageRow() }
        val hasMore = rows.size > limit
        return TimelinePage(rows = if (hasMore) rows.take(limit) else rows, hasMore = hasMore)
    }

    // ------------------------------------------------------------------
    // SQL 装配
    // ------------------------------------------------------------------

    /**
     * 归一化 UNION 基础：OUTBOUND mail_record UNION ALL linked inbound_mail_processing。
     * 两个分支的文本列显式 CONVERT + COLLATE utf8mb4_unicode_ci，避免 UNION 排序/物化
     * 时字符集冲突。includeBody 仅 timeline 需要（summary 永不读正文列）。
     * 注意：本 SQL 片段同时作为 count/summary/latest 系列/accountCodes/timeline 的数据基础，
     * 各列位置与别名必须保持一致。
     */
    private fun rawMailUnionSql(includeBody: Boolean): String {
        val outboundBody = if (includeBody) {
            """,
                   CONVERT(mr.body USING utf8mb4) COLLATE utf8mb4_unicode_ci AS body,
                   CONVERT(mr.cleaned_body USING utf8mb4) COLLATE utf8mb4_unicode_ci AS cleaned_body"""
        } else ""
        val inboundBody = if (includeBody) {
            """,
                   CONVERT(imp.body USING utf8mb4) COLLATE utf8mb4_unicode_ci AS body,
                   CONVERT(imp.cleaned_body USING utf8mb4) COLLATE utf8mb4_unicode_ci AS cleaned_body"""
        } else ""
        return """
            SELECT mr.expert_contact_id AS expert_contact_id,
                   1 AS source_rank,
                   CONVERT('MAIL_RECORD' USING utf8mb4) COLLATE utf8mb4_unicode_ci AS source,
                   mr.id AS id,
                   CONVERT('OUTBOUND' USING utf8mb4) COLLATE utf8mb4_unicode_ci AS direction,
                   CONVERT(mr.sender_account_code USING utf8mb4) COLLATE utf8mb4_unicode_ci AS account_code,
                   COALESCE(mr.sent_at, mr.created_at) AS event_at,
                   CONVERT(mr.send_status USING utf8mb4) COLLATE utf8mb4_unicode_ci AS send_status,
                   CONVERT(CAST(NULL AS CHAR) USING utf8mb4) COLLATE utf8mb4_unicode_ci AS process_status,
                   CONVERT(mr.subject USING utf8mb4) COLLATE utf8mb4_unicode_ci AS subject,
                   CONVERT(SUBSTRING(COALESCE(mr.cleaned_body, mr.body), 1, 200) USING utf8mb4) COLLATE utf8mb4_unicode_ci AS preview,
                   CONVERT(mr.message_id USING utf8mb4) COLLATE utf8mb4_unicode_ci AS message_id,
                   CONVERT(mr.in_reply_to USING utf8mb4) COLLATE utf8mb4_unicode_ci AS in_reply_to,
                   CASE WHEN mr.send_status = 'SENT' THEN 1 ELSE 0 END AS sent_flag,
                   CASE WHEN mr.send_status = 'FAILED' THEN 1 ELSE 0 END AS failed_flag,
                   0 AS received_flag,
                   0 AS pending_flag$outboundBody
              FROM mail_record mr
             WHERE mr.direction = 'OUTBOUND'
               AND mr.expert_contact_id IS NOT NULL
               AND mr.sender_account_code IN (:accountCodes)
               AND (:accountCode IS NULL OR mr.sender_account_code = :accountCode)
            UNION ALL
            SELECT imp.expert_contact_id AS expert_contact_id,
                   2 AS source_rank,
                   CONVERT('INBOUND_PROCESSING' USING utf8mb4) COLLATE utf8mb4_unicode_ci AS source,
                   imp.id AS id,
                   CONVERT('INBOUND' USING utf8mb4) COLLATE utf8mb4_unicode_ci AS direction,
                   CONVERT(imp.sender_account_code USING utf8mb4) COLLATE utf8mb4_unicode_ci AS account_code,
                   imp.received_at AS event_at,
                   CONVERT(CAST(NULL AS CHAR) USING utf8mb4) COLLATE utf8mb4_unicode_ci AS send_status,
                   CONVERT(imp.process_status USING utf8mb4) COLLATE utf8mb4_unicode_ci AS process_status,
                   CONVERT(imp.subject USING utf8mb4) COLLATE utf8mb4_unicode_ci AS subject,
                   CONVERT(SUBSTRING(COALESCE(imp.cleaned_body, imp.body), 1, 200) USING utf8mb4) COLLATE utf8mb4_unicode_ci AS preview,
                   CONVERT(imp.message_id USING utf8mb4) COLLATE utf8mb4_unicode_ci AS message_id,
                   CONVERT(imp.in_reply_to USING utf8mb4) COLLATE utf8mb4_unicode_ci AS in_reply_to,
                   0 AS sent_flag,
                   0 AS failed_flag,
                   1 AS received_flag,
                   CASE WHEN imp.process_status = 'MANUAL_REVIEW'
                             AND imp.pending_owner_username = :username
                             AND (:username <> 'user1' OR EXISTS (
                                 SELECT 1 FROM expert_mail_read_access owner_access
                                  WHERE owner_access.username = :username
                                    AND owner_access.expert_contact_id = imp.expert_contact_id
                                    AND owner_access.access_level = 'FULL'))
                        THEN 1 ELSE 0 END AS pending_flag$inboundBody
              FROM inbound_mail_processing imp
             WHERE imp.expert_contact_id IS NOT NULL
               AND imp.sender_account_code IN (:accountCodes)
               AND (:accountCode IS NULL OR imp.sender_account_code = :accountCode)
        """.trimIndent()
    }

    /** UI identity survives retries and success; real records remain available to reviewContext. */
    private fun uiMessageUnionSql(includeBody: Boolean): String {
        val body = if (includeBody) """,
            CONVERT(j.text_body USING utf8mb4) COLLATE utf8mb4_unicode_ci AS body,
            CONVERT(j.text_body USING utf8mb4) COLLATE utf8mb4_unicode_ci AS cleaned_body""" else ""
        return """
            SELECT r.*, 0 AS delayed_waiting_flag
              FROM (${rawMailUnionSql(includeBody)}) r
             WHERE r.source_rank <> 1 OR NOT EXISTS (
                 SELECT 1 FROM mail_record linked
                 JOIN delayed_manual_reply job ON job.send_attempt_id=linked.mail_send_attempt_id
                 WHERE linked.id=r.id)
            UNION ALL
            SELECT j.expert_contact_id, 3,
                   CONVERT('DELAYED_MANUAL_REPLY' USING utf8mb4) COLLATE utf8mb4_unicode_ci,
                   j.id,
                   CONVERT('OUTBOUND' USING utf8mb4) COLLATE utf8mb4_unicode_ci,
                   CONVERT(j.account_code USING utf8mb4) COLLATE utf8mb4_unicode_ci,
                   FROM_UNIXTIME(j.created_at_ms / 1000.0),
                   CONVERT(j.status USING utf8mb4) COLLATE utf8mb4_unicode_ci,
                   CONVERT(CAST(NULL AS CHAR) USING utf8mb4) COLLATE utf8mb4_unicode_ci,
                   CONVERT(j.subject USING utf8mb4) COLLATE utf8mb4_unicode_ci,
                   CONVERT(SUBSTRING(j.text_body,1,200) USING utf8mb4) COLLATE utf8mb4_unicode_ci,
                   CONVERT(mr.message_id USING utf8mb4) COLLATE utf8mb4_unicode_ci,
                   CONVERT(mr.in_reply_to USING utf8mb4) COLLATE utf8mb4_unicode_ci,
                   CASE WHEN j.status='SENT' THEN 1 ELSE 0 END,
                   CASE WHEN j.status IN ('FAILED','UNKNOWN') THEN 1 ELSE 0 END,
                   0, 0$body,
                   CASE WHEN j.status IN ('WAITING','SENDING') THEN 1 ELSE 0 END
              FROM delayed_manual_reply j
              LEFT JOIN mail_record mr ON mr.mail_send_attempt_id=j.send_attempt_id
             WHERE j.account_code IN (:accountCodes)
               AND (:accountCode IS NULL OR j.account_code=:accountCode)
        """.trimIndent()
    }

    /** 消息级筛选在聚合口径上完全不可满足的组合（label 只存在于 INBOUND 侧）。 */
    private class MembershipEligibility(
        val impossible: Boolean,
        val outboundClause: String?,
        val inboundClause: String?
    )

    private fun membership(filter: ConversationFilter): MembershipEligibility {
        val hasMessageFilter = filter.direction != null ||
            filter.startTime != null ||
            filter.endTime != null ||
            filter.subject != null ||
            filter.label != null ||
            filter.recipientEmail != null ||
            filter.keyword != null
        if (!hasMessageFilter) {
            return MembershipEligibility(impossible = false, outboundClause = null, inboundClause = null)
        }
        // label 只存在于 inbound 侧；direction=OUTBOUND + label 无任何消息可满足 → 空集。
        if (filter.direction == DIRECTION_OUTBOUND && filter.label != null) {
            return MembershipEligibility(impossible = true, outboundClause = null, inboundClause = null)
        }
        val outboundEligible = filter.label == null && filter.direction != DIRECTION_INBOUND
        val inboundEligible = filter.direction != DIRECTION_OUTBOUND
        // 关键词只出现在消息 EXISTS 内（subject OR cleaned_body OR body；NULL 列照 SQL 空值
        // 处理）；summary SELECT 永不取回正文。邮箱语义沿旧 mailbox 口径：出站匹配
        // expert_contact.expert_email（本专家所有出站共享的联系人邮箱，在出站 EXISTS 内恒等），
        // 入站匹配 inbound_mail_processing.from_email（别名）。recipientEmail/keyword 与
        // 方向/日期/主题/label 全部 AND 在**同一封消息**的 EXISTS 内（I-2/X3）。
        val outboundClause = if (outboundEligible) {
            """
            EXISTS (
                SELECT 1 FROM mail_record mro
                 WHERE mro.direction = 'OUTBOUND'
                   AND NOT EXISTS (SELECT 1 FROM delayed_manual_reply j WHERE j.send_attempt_id=mro.mail_send_attempt_id)
                   AND mro.expert_contact_id = u.expert_contact_id
                   AND mro.sender_account_code IN (:accountCodes)
                   AND (:accountCode IS NULL OR mro.sender_account_code = :accountCode)
                   AND (:startTime IS NULL OR COALESCE(mro.sent_at, mro.created_at) >= :startTime)
                   AND (:endTime IS NULL OR COALESCE(mro.sent_at, mro.created_at) < :endTime)
                   AND (:subject IS NULL OR mro.subject LIKE CONCAT('%', :subject, '%'))
                   AND (:recipientEmail IS NULL OR ec.expert_email LIKE CONCAT('%', :recipientEmail, '%'))
                   AND (:keyword IS NULL
                        OR mro.subject LIKE CONCAT('%', :keyword, '%')
                        OR mro.cleaned_body LIKE CONCAT('%', :keyword, '%')
                        OR mro.body LIKE CONCAT('%', :keyword, '%'))
            ) OR EXISTS (
                SELECT 1 FROM delayed_manual_reply j
                JOIN mail_send_attempt attempt ON attempt.id=j.send_attempt_id
                 WHERE j.expert_contact_id=u.expert_contact_id
                   AND j.account_code IN (:accountCodes)
                   AND (:accountCode IS NULL OR j.account_code=:accountCode)
                   AND (:startTime IS NULL OR FROM_UNIXTIME(j.created_at_ms / 1000.0)>=:startTime)
                   AND (:endTime IS NULL OR FROM_UNIXTIME(j.created_at_ms / 1000.0)<:endTime)
                   AND (:subject IS NULL OR j.subject LIKE CONCAT('%',:subject,'%'))
                   AND (:recipientEmail IS NULL OR attempt.recipient LIKE CONCAT('%',:recipientEmail,'%'))
                   AND (:keyword IS NULL OR j.subject LIKE CONCAT('%',:keyword,'%')
                        OR j.text_body LIKE CONCAT('%',:keyword,'%'))
            )
            """.trimIndent()
        } else null
        val inboundClause = if (inboundEligible) {
            """
            EXISTS (
                SELECT 1 FROM inbound_mail_processing impi
                 WHERE impi.expert_contact_id = u.expert_contact_id
                   AND impi.sender_account_code IN (:accountCodes)
                   AND (:accountCode IS NULL OR impi.sender_account_code = :accountCode)
                   AND (:startTime IS NULL OR impi.received_at >= :startTime)
                   AND (:endTime IS NULL OR impi.received_at < :endTime)
                   AND (:subject IS NULL OR impi.subject LIKE CONCAT('%', :subject, '%'))
                   AND (:recipientEmail IS NULL OR impi.from_email LIKE CONCAT('%', :recipientEmail, '%'))
                   AND (:keyword IS NULL
                        OR impi.subject LIKE CONCAT('%', :keyword, '%')
                        OR impi.cleaned_body LIKE CONCAT('%', :keyword, '%')
                        OR impi.body LIKE CONCAT('%', :keyword, '%'))
                   AND (:label IS NULL OR EXISTS (
                         SELECT 1 FROM inbound_mail_tag imt
                          WHERE imt.inbound_processing_id = impi.id
                            AND imt.label = :label))
            )
            """.trimIndent()
        } else null
        return MembershipEligibility(
            impossible = false,
            outboundClause = outboundClause,
            inboundClause = inboundClause
        )
    }

    /**
     * WHERE 片段：q（真实 expert_contact 姓名/邮箱）+ followed/providedOnly 三态过滤 +
     * 挂起归类 + 消息级 membership。
     * membership 为单消息合取语义：方向/日期/主题/标签须被同一封消息满足；label 只
     * join 其对应来源（inbound_mail_tag → processing），绝不因多标签产生重复行。
     * outbound/inbound 两个方向 EXISTS 是 OR 互补组：组外加整层括号后再与 q/followed
     * AND（X1），否则 SQL 优先级会让单个方向 EXISTS 绕过 q/followed。
     */
    // Shared by membership/count and per-page navigation. Ordinary drafts require FULL;
    // review drafts remain available only in the READ workflow. Never mix owners.
    private fun ownDraftRows(): String = """
        SELECT d.expert_contact_id, d.id,
               CONVERT('MANUAL' USING utf8mb4) COLLATE utf8mb4_unicode_ci AS kind,
               CONVERT(d.subject USING utf8mb4) COLLATE utf8mb4_unicode_ci AS subject,
               CONVERT(d.state USING utf8mb4) COLLATE utf8mb4_unicode_ci AS state, d.updated_at
          FROM mailbox_reply_draft d
          JOIN expert_mail_read_access a ON a.expert_contact_id=d.expert_contact_id AND a.username=:username
         WHERE d.username=:username AND d.state='ACTIVE' AND a.access_level='FULL'
           AND (d.target_kind='OUTBOUND' OR EXISTS (SELECT 1 FROM inbound_mail_processing source
                WHERE source.id=d.inbound_processing_id AND source.expert_contact_id=d.expert_contact_id
                  AND source.sender_account_code=d.account_scope))
        UNION ALL
        SELECT d.expert_contact_id, d.id,
               CONVERT('REVIEW' USING utf8mb4) COLLATE utf8mb4_unicode_ci AS kind,
               CONVERT(d.subject USING utf8mb4) COLLATE utf8mb4_unicode_ci AS subject,
               CONVERT(d.state USING utf8mb4) COLLATE utf8mb4_unicode_ci AS state, d.updated_at
          FROM mailbox_review_draft d
          JOIN expert_mail_read_access a ON a.expert_contact_id=d.expert_contact_id AND a.username=:username
         WHERE d.owner_username=:username AND d.deleted_at IS NULL AND a.access_level='READ'
    """.trimIndent()

    fun ownDraftsByContacts(username: String, contactIds: List<Long>): Map<Long, List<com.weibo.talentintroduction.mail.controller.ConversationOwnDraft>> {
        if (contactIds.isEmpty()) return emptyMap()
        return jdbcTemplate.query("SELECT * FROM (${ownDraftRows()}) drafts WHERE expert_contact_id IN (:contacts) ORDER BY updated_at DESC, id DESC",
            mapOf("username" to username, "contacts" to contactIds)) { rs, _ ->
            rs.getLong("expert_contact_id") to com.weibo.talentintroduction.mail.controller.ConversationOwnDraft(
                rs.getLong("id"), rs.getString("kind"), rs.getString("subject"), rs.getString("state"))
        }.groupBy({ it.first }, { it.second })
    }

    private fun expertPredicates(username: String, filter: ConversationFilter, eligibility: MembershipEligibility): String {
        val clauses = mutableListOf<String>()
        clauses += "ec.archived_at IS NULL"
        if (filter.materialIds.isNotEmpty()) {
            clauses += if (filter.materialExclude) "ec.id NOT IN (:materialIds)" else "ec.id IN (:materialIds)"
        } else if (!filter.materialExclude) clauses += "1=0"
        if (filter.accessLevel != "ALL") {
            clauses += "EXISTS (SELECT 1 FROM expert_mail_read_access a WHERE a.expert_contact_id=ec.id AND a.username='user1' AND a.access_level=:accessLevel)"
        }
        if (filter.boundRole == ExpertRoleBindingService.FILTER_UNASSIGNED) {
            clauses += """
                NOT EXISTS (
                    SELECT 1 FROM expert_role_binding rb_filter
                     WHERE rb_filter.expert_key = ec.orcid_id)
            """.trimIndent()
        } else if (filter.boundRole != ExpertRoleBindingService.FILTER_ALL) {
            clauses += """
                EXISTS (
                    SELECT 1 FROM expert_role_binding rb_filter
                     WHERE rb_filter.expert_key = ec.orcid_id
                       AND rb_filter.role_code = :boundRole)
            """.trimIndent()
        }
        if (filter.draftsOnly) {
            clauses += "EXISTS (SELECT 1 FROM (${ownDraftRows()}) own_draft WHERE own_draft.expert_contact_id=ec.id)"
        }
        clauses += """
            (:q IS NULL OR :q = ''
             OR ec.expert_name LIKE CONCAT('%', :q, '%')
             OR ec.expert_email LIKE CONCAT('%', :q, '%')
             OR EXISTS (
                 SELECT 1 FROM expert_email_alias eea_q
                  WHERE eea_q.expert_contact_id = ec.id AND eea_q.released_at IS NULL
                    AND eea_q.email LIKE CONCAT('%', :q, '%')))
        """.trimIndent()
        if (filter.meetingFilter == "HAS_MEETING") {
            clauses += """
                EXISTS (
                    SELECT 1 FROM meeting_calendar_event mce_filter
                     WHERE mce_filter.expert_contact_id = u.expert_contact_id
                       AND mce_filter.status = 'ACTIVE')
            """.trimIndent()
        } else if (filter.meetingFilter == "NO_MEETING") {
            clauses += """
                NOT EXISTS (
                    SELECT 1 FROM meeting_calendar_event mce_filter
                     WHERE mce_filter.expert_contact_id = u.expert_contact_id
                       AND mce_filter.status = 'ACTIVE')
            """.trimIndent()
        }
        if (filter.reviewPendingOnly || filter.expertScope == "PENDING_REVIEW") {
            clauses += """
                EXISTS (
                    SELECT 1 FROM mailbox_review_draft d
                     WHERE d.expert_contact_id = ec.id AND ${reviewPendingPredicate()})
            """.trimIndent()
        }
        if (filter.expertScope == "USER1_FULL") {
            clauses += """
                EXISTS (
                    SELECT 1 FROM expert_mail_read_access full_access
                     WHERE full_access.expert_contact_id = ec.id
                       AND full_access.username = 'user1' AND full_access.access_level = 'FULL')
            """.trimIndent()
        }
        clauses += """
            (:followed = 0 OR EXISTS (
                SELECT 1 FROM expert_follow eff
                 WHERE eff.username = :username
                   AND eff.expert_contact_id = u.expert_contact_id
                   AND eff.progress_status = 'FOLLOWING'))
        """.trimIndent()
        // 01 (I-4)：已提供与跟进中同层、互斥（同一行 progress_status 只能取一个值），
        // followed=true AND providedOnly=true 按 AND 得空集（不悄悄取其一）；参数化布尔
        // 开关，绝不被消息 OR 括号绕过。
        clauses += """
            (:providedOnly = 0 OR EXISTS (
                SELECT 1 FROM expert_follow ef_provided
                 WHERE ef_provided.username = :username
                   AND ef_provided.expert_contact_id = u.expert_contact_id
                   AND ef_provided.progress_status = 'PROVIDED'))
        """.trimIndent()
        // 01 (I-4)：挂起/待答复归类与关注/待处理同层，OR 组外再 AND（q/followed 不可被绕过）。
        // suspendedOnly=true 用 hold_type='SUSPENDED'；awaitingReplyOnly=true 用 hold_type='AWAITING_REPLY'；
        // 待处理/已回复/待追进用 NOT EXISTS（无当前用户挂起或待答复行）。
        // 同传相互冲突条件按 AND 得空集，不隐藏改写参数。
        if (filter.suspendedOnly) {
            clauses += """
                EXISTS (
                    SELECT 1 FROM expert_mailbox_suspension ems_suspended
                     WHERE ems_suspended.username = :username
                       AND ems_suspended.expert_contact_id = u.expert_contact_id
                       AND ems_suspended.hold_type = 'SUSPENDED')
            """.trimIndent()
        }
        if (filter.awaitingReplyOnly) {
            clauses += """
                EXISTS (
                    SELECT 1 FROM expert_mailbox_suspension ems_awaiting
                     WHERE ems_awaiting.username = :username
                       AND ems_awaiting.expert_contact_id = u.expert_contact_id
                       AND ems_awaiting.hold_type = 'AWAITING_REPLY')
            """.trimIndent()
        }
        if (filter.pendingOnly || filter.repliedOnly || filter.staleFollowUpOnly) {
            clauses += """
                NOT EXISTS (
                    SELECT 1 FROM expert_mailbox_suspension ems_not_suspended
                     WHERE ems_not_suspended.username = :username
                       AND ems_not_suspended.expert_contact_id = u.expert_contact_id)
            """.trimIndent()
        }
        if (filter.staleFollowUpOnly) {
            clauses += """
                EXISTS (
                    SELECT 1 FROM expert_follow ef_stale
                     WHERE ef_stale.username = :username
                       AND ef_stale.expert_contact_id = u.expert_contact_id
                       AND ef_stale.progress_status = 'FOLLOWING')
            """.trimIndent()
            clauses += """
                EXISTS (
                    SELECT 1 FROM inbound_mail_processing imp_stale_has
                     WHERE imp_stale_has.expert_contact_id = u.expert_contact_id
                       AND (imp_stale_has.reason_type IS NULL OR imp_stale_has.reason_type <> 'AUTO_RESPONSE'
                            OR imp_stale_has.resolved_at IS NOT NULL)
                       AND imp_stale_has.sender_account_code IN (:accountCodes)
                       AND (:accountCode IS NULL OR imp_stale_has.sender_account_code = :accountCode))
            """.trimIndent()
            clauses += """
                NOT EXISTS (
                    SELECT 1 FROM inbound_mail_processing imp_stale_recent
                     WHERE imp_stale_recent.expert_contact_id = u.expert_contact_id
                       AND (imp_stale_recent.reason_type IS NULL OR imp_stale_recent.reason_type <> 'AUTO_RESPONSE'
                            OR imp_stale_recent.resolved_at IS NOT NULL)
                       AND imp_stale_recent.sender_account_code IN (:accountCodes)
                       AND (:accountCode IS NULL OR imp_stale_recent.sender_account_code = :accountCode)
                       AND imp_stale_recent.received_at > :staleFollowUpCutoff)
            """.trimIndent()
        }
        if (filter.repliedOnly) {
            clauses += """
                NOT EXISTS (
                    SELECT 1 FROM expert_follow ef_replied
                     WHERE ef_replied.username = :username
                       AND ef_replied.expert_contact_id = u.expert_contact_id)
            """.trimIndent()
            clauses += """
                EXISTS (
                    SELECT 1 FROM mail_record mr_replied
                     WHERE mr_replied.expert_contact_id = u.expert_contact_id
                       AND mr_replied.direction = 'OUTBOUND'
                       AND mr_replied.send_status = 'SENT'
                       AND mr_replied.sender_account_code IN (:accountCodes)
                       AND (:accountCode IS NULL OR mr_replied.sender_account_code = :accountCode))
            """.trimIndent()
            clauses += """
                EXISTS (
                    SELECT 1 FROM inbound_mail_processing imp_replied
                     WHERE imp_replied.expert_contact_id = u.expert_contact_id
                       AND (imp_replied.reason_type IS NULL OR imp_replied.reason_type <> 'AUTO_RESPONSE'
                            OR imp_replied.resolved_at IS NOT NULL)
                       AND imp_replied.sender_account_code IN (:accountCodes)
                       AND (:accountCode IS NULL OR imp_replied.sender_account_code = :accountCode)
                       AND imp_replied.id > COALESCE((
                           SELECT erd.last_inbound_id FROM expert_replied_dismissal erd
                            WHERE erd.username = :username
                              AND erd.expert_contact_id = u.expert_contact_id
                       ), 0))
            """.trimIndent()
        }
        val membershipClauses = listOfNotNull(eligibility.outboundClause, eligibility.inboundClause)
        if (membershipClauses.isNotEmpty()) {
            clauses += "(\n${membershipClauses.joinToString("\n      OR ")}\n      )"
        }
        // 02 (I-1)：只读账号的成员过滤必须在所有 OR 条件之外（每条既有子句都已带括号），
        // 与 q/followed/provided/挂起/消息级 EXISTS 同层 AND。关系即状态：无 grant 行即
        // 不可见，空授权集自然得到 total=0/items=[]（绝不在应用层取全量后再过滤）。
        // `:username` 是固定绑定参数，绝不做字符串拼接。
        if (MailReadOnlyPolicy.isReader(username)) {
            clauses += """
                EXISTS (
                    SELECT 1 FROM expert_mail_read_access emra
                     WHERE emra.username = :username
                       AND emra.expert_contact_id = u.expert_contact_id)
            """.trimIndent()
        }
        return clauses.joinToString("\n   AND ")
    }

    private fun havingClause(filter: ConversationFilter): String {
        val conditions = mutableListOf<String>()
        if (filter.waitingReply) {
            // I-2：全历史账号范围 receivedCount=0 且 sentCount>0（FAILED 不计为 sent）。
            conditions += "SUM(u.received_flag) = 0 AND SUM(u.sent_flag) > 0"
        }
        if (filter.pendingOnly) {
            // 待处理谓词复用 processing 现有 MANUAL_REVIEW 谓词。
            conditions += "SUM(u.pending_flag) > 0"
        }
        if (filter.staleFollowUpOnly) {
            // 待追进排除存在待处理来信的会话。
            conditions += "SUM(u.pending_flag) = 0"
        }
        return if (conditions.isEmpty()) "" else "HAVING ${conditions.joinToString(" AND ")}"
    }

    private fun params(username: String, filter: ConversationFilter): MapSqlParameterSource =
        MapSqlParameterSource()
            .addValue("username", username)
            .addValue("accessLevel", filter.accessLevel)
            .addValue("boundRole", filter.boundRole)
            .addValue("materialIds", filter.materialIds)
            .addValue("accountCodes", filter.accountCodes)
            .addValue("accountCode", filter.accountCode)
            .addValue("q", filter.q?.takeIf { it.isNotBlank() })
            .addValue("followed", if (filter.followed) 1 else 0)
            .addValue("providedOnly", if (filter.providedOnly) 1 else 0)
            .addValue("startTime", filter.startTime)
            .addValue("endTime", filter.endTime)
            .addValue("subject", filter.subject?.takeIf { it.isNotBlank() })
            .addValue("label", filter.label?.takeIf { it.isNotBlank() })
            .addValue("recipientEmail", filter.recipientEmail?.takeIf { it.isNotBlank() })
            .addValue("keyword", filter.keyword?.takeIf { it.isNotBlank() })
            .addValue(
                "staleFollowUpCutoff",
                if (filter.staleFollowUpOnly) filter.staleFollowUpCutoff ?: LocalDateTime.now().minusDays(STALE_FOLLOW_UP_DAYS)
                else null
            )

    private fun ResultSet.toSummaryRow(): ConversationSummarySqlRow =
        ConversationSummarySqlRow(
            expertContactId = getLong("expert_contact_id"),
            expertName = getString("expert_name"),
            expertEmail = getString("expert_email"),
            orcidId = getString("orcid_id"),
            receivedCount = getLong("received_count"),
            sentCount = getLong("sent_count"),
            failedCount = getLong("failed_count"),
            pendingCount = getLong("pending_count"),
            latestEventAt = localDateTime("latest_event_at"),
            progressStatus = MailboxProgressStatus.valueOf(getString("progress_status")),
            delayedPendingCount = getLong("delayed_pending_count")
        )

    private fun ResultSet.toLatestMessageRow(): ConversationLatestMessageRow =
        ConversationLatestMessageRow(
            source = getString("source"),
            id = getLong("id"),
            direction = getString("direction"),
            accountCode = getString("account_code"),
            subject = getString("subject"),
            preview = getString("preview"),
            eventAt = localDateTime("event_at"),
            sendStatus = getString("send_status"),
            processStatus = getString("process_status")
        )

    private fun ResultSet.toMessageRow(): ConversationMessageSqlRow =
        ConversationMessageSqlRow(
            source = getString("source"),
            id = getLong("id"),
            expertContactId = getLong("expert_contact_id"),
            direction = getString("direction"),
            accountCode = getString("account_code"),
            subject = getString("subject"),
            body = getString("body"),
            cleanedBody = getString("cleaned_body"),
            eventAt = localDateTime("event_at"),
            sendStatus = getString("send_status"),
            processStatus = getString("process_status"),
            messageId = getString("message_id"),
            inReplyTo = getString("in_reply_to")
        )


    private fun ResultSet.localDateTime(column: String): LocalDateTime {
        val ts = getTimestamp(column) ?: error("column $column is null")
        return ts.toLocalDateTime()
    }

    data class ContactAnchorPresence(
        val hasSentOutbound: Boolean,
        val hasInbound: Boolean
    )

    data class InitialCandidateSqlRow(
        val contactId: Long,
        val expertName: String?,
        val expertEmail: String,
        val orcidId: String,
        val currentStatus: String,
        val boundSenderAccountCode: String?,
        val sentCount: Long,
        val receivedCount: Long,
        val currentIndexLevel: String? = null
    )

    fun contactAnchorPresence(contactId: Long, accountCodes: List<String>): ContactAnchorPresence {
        if (accountCodes.isEmpty()) return ContactAnchorPresence(false, false)
        val params = MapSqlParameterSource()
            .addValue("contactId", contactId)
            .addValue("accountCodes", accountCodes)
        val sql = """
            SELECT
                EXISTS (
                    SELECT 1 FROM mail_record mr
                     WHERE mr.expert_contact_id = :contactId
                       AND mr.direction = 'OUTBOUND'
                       AND mr.send_status = 'SENT'
                       AND mr.sender_account_code IN (:accountCodes)
                ) AS has_sent_outbound,
                EXISTS (
                    SELECT 1 FROM inbound_mail_processing imp
                     WHERE imp.expert_contact_id = :contactId
                       AND imp.sender_account_code IN (:accountCodes)
                ) AS has_inbound
        """.trimIndent()
        return jdbcTemplate.queryForObject(sql, params) { rs, _ ->
            ContactAnchorPresence(
                hasSentOutbound = rs.getInt("has_sent_outbound") > 0,
                hasInbound = rs.getInt("has_inbound") > 0
            )
        } ?: ContactAnchorPresence(false, false)
    }

    fun searchInitialCandidates(q: String?, accountCodes: List<String>, limit: Int): List<InitialCandidateSqlRow> {
        val trimmed = q?.trim().orEmpty()
        val numericId = trimmed.toLongOrNull()?.takeIf { it > 0 }
        val boundedLimit = limit.coerceIn(1, 50)
        val hasAccounts = accountCodes.isNotEmpty()
        val sentExpr = if (hasAccounts) {
            """(SELECT COUNT(*) FROM mail_record mr
                WHERE mr.expert_contact_id = ec.id
                  AND mr.direction = 'OUTBOUND'
                  AND mr.send_status = 'SENT'
                  AND mr.sender_account_code IN (:accountCodes))"""
        } else "0"
        val receivedExpr = if (hasAccounts) {
            """(SELECT COUNT(*) FROM inbound_mail_processing imp
                WHERE imp.expert_contact_id = ec.id
                  AND imp.sender_account_code IN (:accountCodes))"""
        } else "0"
        val params = MapSqlParameterSource()
            .addValue("q", trimmed)
            .addValue("numericId", numericId)
            .addValue("limit", boundedLimit)
        if (hasAccounts) params.addValue("accountCodes", accountCodes)
        val sql = """
            SELECT ec.id,
                   ec.expert_name,
                   ec.expert_email,
                   ec.orcid_id,
                   ec.current_status,
                   ec.current_index_level,
                   ec.bound_sender_account_code,
                   $sentExpr AS sent_count,
                   $receivedExpr AS received_count
              FROM expert_contact ec
             WHERE ec.expert_email IS NOT NULL
               AND TRIM(ec.expert_email) <> ''
               AND (
                   :q = ''
                   OR (:numericId IS NOT NULL AND ec.id = :numericId)
                   OR ec.expert_name LIKE CONCAT('%', :q, '%')
                   OR ec.expert_email LIKE CONCAT('%', :q, '%')
                   OR ec.orcid_id LIKE CONCAT('%', :q, '%')
               )
             ORDER BY (CASE WHEN $sentExpr = 0 AND $receivedExpr = 0 THEN 0 ELSE 1 END), ec.updated_at DESC, ec.id DESC
             LIMIT :limit
        """.trimIndent()
        return jdbcTemplate.query(sql, params) { rs, _ ->
            InitialCandidateSqlRow(
                contactId = rs.getLong("id"),
                expertName = rs.getString("expert_name"),
                expertEmail = rs.getString("expert_email"),
                orcidId = rs.getString("orcid_id"),
                currentStatus = rs.getString("current_status"),
                boundSenderAccountCode = rs.getString("bound_sender_account_code"),
                sentCount = rs.getLong("sent_count"),
                receivedCount = rs.getLong("received_count"),
                currentIndexLevel = rs.getString("current_index_level")
            )
        }
    }

    companion object {
        const val DIRECTION_INBOUND = "INBOUND"
        const val DIRECTION_OUTBOUND = "OUTBOUND"
        const val SOURCE_MAIL_RECORD = "MAIL_RECORD"
        const val SOURCE_INBOUND_PROCESSING = "INBOUND_PROCESSING"
        const val SOURCE_DELAYED_MANUAL_REPLY = "DELAYED_MANUAL_REPLY"

        /** 01 (I-3)：跨账号挂起摘要复用的待处理权威谓词。 */
        const val PROCESS_STATUS_MANUAL_REVIEW = "MANUAL_REVIEW"

        /** 待追进默认静默天数阈值（距专家最近一次真实回信）。 */
        const val STALE_FOLLOW_UP_DAYS = 14L
    }
}
