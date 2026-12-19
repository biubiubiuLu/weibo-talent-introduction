package com.weibo.talentintroduction.campaign.service

import com.weibo.talentintroduction.campaign.domain.ExpertContact
import com.weibo.talentintroduction.campaign.domain.MailSendAttemptStatus
import com.weibo.talentintroduction.campaign.domain.OperatorStatus
import com.weibo.talentintroduction.campaign.repository.MailSendAttemptRepository
import com.weibo.talentintroduction.common.domain.ConversationStatus
import com.weibo.talentintroduction.mail.domain.MailRecord
import com.weibo.talentintroduction.mail.repository.MailRecordRepository
import com.weibo.talentintroduction.mail.repository.MailSenderAccountRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDateTime

@Service
class ManualOutreachTxHelper(
    private val conversationStateService: ConversationStateService,
    private val mailRecordRepository: MailRecordRepository,
    private val mailSenderAccountRepository: MailSenderAccountRepository,
    private val mailSendAttemptRepository: MailSendAttemptRepository,
    private val expertOperatorStatusService: ExpertOperatorStatusService,
    /** 09: 首发保护联动（link SENT 于成功原事务）。可选 —— 省略时既有行为逐字不变。 */
    private val outreachGuardService: DiscoveryPersonOutreachGuardService? = null,
    private val archiveGuard: ExpertContactArchiveGuard? = null
) {
    /**
     * Atomically records a successful send: transition contact NEW→INTRO_SENT,
     * create SENT mail record, increment account counter, mark attempt SENT.
     *
     * 09（I-2）：成功事实必须与人物级交付权**同事务联动** —— [outreachGuardTicket] 非空时在同一
     * 事务内推进 SENT（CAS 失败不回滚已确认的交付事实，占位停在 SENDING）。交付权本身的持久化
     * （RESERVED/SENDING/UNKNOWN/SAFE_RETRY）由 guard 的独立事务负责，绝不并入本事务，
     * 故业务成功事务回滚不能撤销「已取得交付权」的事实。
     */
    @Transactional
    fun recordSuccess(
        contact: ExpertContact,
        accountCode: String,
        deliveredMessageId: String?,
        subject: String?,
        body: String?,
        attemptId: Long,
        taskExecutionId: Long? = null,
        openTrackingId: Long? = null,
        /** 09 (I-2): 介绍邮件首发占位凭据；非空时在同一事务内联动 guard SENT。 */
        outreachGuardTicket: OutreachGuardTicket? = null
    ) {
        val now = LocalDateTime.now()

        if (archiveGuard?.lockActive(requireNotNull(contact.id)) != false) {
            // 1. Transition contact state: NEW → INTRO_SENT
            val transitioned = conversationStateService.transition(
                contact = contact,
                toStatus = ConversationStatus.INTRO_SENT,
                reason = "MANUAL_BULK_OUTREACH",
                source = "MANUAL",
                now = now
            ) {
                it.copy(lastMailAt = now)
            }

            // 1b. I-3: operator_status 收敛到唯一自动写入口（transition 之后调用，
            // 用 transition 返回值；目标集按构造必为 NOT_CONTACTED，I-1 单调判断恒真）
            expertOperatorStatusService.updateAutomatically(
                transitioned,
                OperatorStatus.CONTACTED,
                "MANUAL_BULK_OUTREACH"
            )

        }
        // 2. Create mail record
        mailRecordRepository.save(
            MailRecord(
                expertContactId = contact.id ?: error("Contact ID is null"),
                direction = "OUTBOUND",
                mailType = "INTRODUCTION",
                senderAccountCode = accountCode,
                triggeredBy = "MANUAL",
                sourceInboundId = null,
                messageId = deliveredMessageId,
                inReplyTo = null,
                subject = subject,
                body = body,
                matchedQaRuleId = null,
                sendStatus = "SENT",
                receivedAt = null,
                sentAt = now,
                mailSendAttemptId = attemptId,
                createdAt = now,
                taskExecutionId = taskExecutionId,
                openTrackingId = openTrackingId
            )
        )

        // 3. Increment account daily counter
        mailSenderAccountRepository.incrementTodaySentCount(accountCode, now)

        // 4. Mark attempt as SENT
        val attempt = mailSendAttemptRepository.findById(attemptId).orElse(null)
        if (attempt != null) {
            mailSendAttemptRepository.save(attempt.copy(
                status = MailSendAttemptStatus.SENT,
                updatedAt = now
            ))
        }

        // 5. 09 (I-2): 在同一成功事务内联动人物级占位 SENT。CAS 失败不回滚已确认的交付事实 ——
        //    占位停在 SENDING（结果未核，不可重发）。
        if (outreachGuardTicket != null) {
            outreachGuardService?.markSent(outreachGuardTicket, deliveredMessageId, attemptId)
        }
    }

    /**
     * Records a failed send: create FAILED mail record, mark attempt FAILED.
     */
    @Transactional
    fun recordFailure(
        contactId: Long,
        accountCode: String,
        messageId: String?,
        errorSummary: String?,
        subject: String?,
        body: String?,
        attemptId: Long?,
        taskExecutionId: Long? = null
    ) {
        val now = LocalDateTime.now()

        mailRecordRepository.save(
            MailRecord(
                expertContactId = contactId,
                direction = "OUTBOUND",
                mailType = "INTRODUCTION",
                senderAccountCode = accountCode,
                triggeredBy = "MANUAL",
                sourceInboundId = null,
                messageId = messageId,
                inReplyTo = null,
                subject = subject,
                body = body,
                matchedQaRuleId = null,
                sendStatus = "FAILED",
                errorSummary = errorSummary?.take(1000),
                receivedAt = null,
                sentAt = null,
                mailSendAttemptId = attemptId,
                createdAt = now,
                taskExecutionId = taskExecutionId
            )
        )

        if (attemptId != null) {
            val attempt = mailSendAttemptRepository.findById(attemptId).orElse(null)
            if (attempt != null) {
                mailSendAttemptRepository.save(attempt.copy(
                    status = MailSendAttemptStatus.FAILED,
                    errorSummary = errorSummary?.take(1000),
                    updatedAt = now
                ))
            }
        }
    }
}
