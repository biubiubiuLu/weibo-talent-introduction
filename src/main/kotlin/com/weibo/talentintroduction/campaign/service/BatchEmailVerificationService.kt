package com.weibo.talentintroduction.campaign.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.weibo.talentintroduction.campaign.domain.BatchOutcomeReasonCodes
import com.weibo.talentintroduction.campaign.domain.EmailVerificationAllowedStates
import com.weibo.talentintroduction.campaign.repository.BatchEmailVerificationDecision
import com.weibo.talentintroduction.campaign.repository.BatchEmailVerificationErrorCodes
import com.weibo.talentintroduction.campaign.repository.BatchEmailVerificationRepository
import com.weibo.talentintroduction.campaign.repository.BatchEmailVerificationSendStatus
import com.weibo.talentintroduction.campaign.repository.BatchEmailVerificationTagStatus
import com.weibo.talentintroduction.config.EmailVerificationProperties
import com.weibo.talentintroduction.expert.domain.ExpertIndexLevel
import com.weibo.talentintroduction.expert.service.ExpertIdNormalizer
import com.weibo.talentintroduction.expert.service.ExpertIndexWriterService
import com.weibo.talentintroduction.expert.service.ExpertSearchService
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale

/**
 * 发送前邮箱验证的**唯一**接入服务（子计划 01 T2：HTTP 验证 / 逐次执行上下文 / 标签与审计协调）。
 *
 * 关键不变量（子计划 01）：
 * - I-2 验证对象 = 最终收件地址：规范化（trim + lowercase(Locale.ROOT)，保留 `+tag`、不合并点号）后作验证键；
 *   HTTP 200 且返回 email 匹配时，deliverable/risky/unknown 按**本次快照允许集合**决定放行（`null` 集合 =
 *   旧请求三态全放行），只有 undeliverable 恒跳过；复用只复用供应商事实，决定每次按本次集合重算；
 *   unknown 是供应商明确结果，不等于 HTTP 超时（超时是 ERROR）。
 * - I-4 服务异常绝不当邮箱异常：249 最多四次物理请求；402/401/403/429/网络超时/5xx/非法 JSON 或 state/
 *   邮箱不匹配一律 ERROR + 受控错误码；不做自动重试（249 除外）；供应商故障绝不追加「邮箱异常」标签。
 * - I-5 仅 undeliverable 追加 tags 中的「邮箱异常」：用真实 `esDocId` 做 `_mget`，只在真实 ID、ORCID、
 *   当前邮箱三者都匹配的已存在副本上调用现有 addTag；无匹配/读取异常/任一应写层返回 false 记 FAILED；
 *   缺失真实文档 ID 记 FAILED/MISSING_DOC_ID，绝不用 ORCID 冒充 `_id`；deliverable 不自动清标签。
 * - I-6 审计先落库：先插 PENDING → 请求 → 写 PASS/SKIP/ERROR → 再允许发送；审计不可用抛
 *   [EmailVerificationAuditException]，调用方必须停止发送，绝不静默降级。
 * - I-7 成本边界：只验证实际走到门禁的目标；同一执行内同邮箱可内存复用（复用行 requestCount=0，
 *   沿原结果时间）；跨执行查一年内原始结果，服务异常不缓存；单邮箱连续 249 最多 4 次；相邻物理请求开始间隔 ≥100ms；无并发池。
 * - I-8 密钥安全：EMAILABLE_API_KEY 只从后端环境读取，仅作为 Bearer 头，不进 URL / 请求快照 /
 *   异常日志 / 数据库；只保存允许字段与受控错误码，不保存完整 HTTP 请求或响应。
 */
@Service
class BatchEmailVerificationService @Autowired constructor(
    private val expertSearchService: ExpertSearchService,
    private val expertIndexWriterService: ExpertIndexWriterService,
    private val repository: BatchEmailVerificationRepository,
    private val verifyClient: EmailableVerifyClient,
    @Value("\${EMAILABLE_API_KEY:}") private val apiKey: String,
    private val properties: EmailVerificationProperties = EmailVerificationProperties()
) {
    constructor(
        expertSearchService: ExpertSearchService,
        expertIndexWriterService: ExpertIndexWriterService,
        repository: BatchEmailVerificationRepository,
        verifyClient: EmailableVerifyClient,
        apiKey: String
    ) : this(
        expertSearchService,
        expertIndexWriterService,
        repository,
        verifyClient,
        apiKey,
        EmailVerificationProperties()
    )

    private val log = LoggerFactory.getLogger(BatchEmailVerificationService::class.java)
    private val objectMapper = ObjectMapper()

    /**
     * I-1/I-8：开启执行的入口检查 —— 缺密钥或 test_ 密钥必须在任何业务写入前明确拒绝，
     * 绝不「开着验证但静默不发」。关闭开关时本方法不会被调用，因此无密钥依赖。
     */
    fun requireConfiguredApiKey() {
        val key = apiKey.trim()
        require(key.isNotEmpty()) { "未配置 EMAILABLE_API_KEY，无法开启发送前邮箱验证（发送前验证邮箱）" }
        require(!key.startsWith(TEST_KEY_PREFIX, ignoreCase = true)) {
            "EMAILABLE_API_KEY 是 $TEST_KEY_PREFIX 测试密钥，禁止用于真实发信"
        }
    }

    /** 一次执行的内存加速、域熔断、249 延迟复查配置与限速上下文；跨执行结果从持久化明细读取。 */
    fun beginExecution(executionId: Long, isCancelled: () -> Boolean): ExecutionVerificationContext =
        ExecutionVerificationContext(executionId, isCancelled, properties)

    /**
     * Read-only evidence for downstream batch filtering. Normalizes and de-duplicates once, then
     * queries bounded batches using the same Beijing-time snapshot for the complete call chain.
     */
    fun findKnownUndeliverableEmails(
        emails: Collection<String?>,
        now: LocalDateTime = verificationNow()
    ): Set<String> {
        val normalized = emails.asSequence()
            .map(::normalizeVerificationEmail)
            .filter(String::isNotEmpty)
            .distinct()
            .toList()
        if (normalized.isEmpty()) return emptySet()
        return normalized.chunked(BatchEmailVerificationRepository.MAX_HISTORY_EMAILS)
            .asSequence()
            .flatMap { batch ->
                RecipientStatisticsCancellation.checkActive()
                repository.findReusableByEmails(batch, now).asSequence()
            }
            .filter { it.providerState == STATE_UNDELIVERABLE }
            .map { it.email }
            .toSet()
    }

    /**
     * I-3（02）：**只读**历史解释入口 —— 对一组邮箱返回最近一条**有效原始**记录的供应商状态
     * （键为规范化邮箱）。复用 [findKnownUndeliverableEmails] 同一仓储查询的有效期、`request_count>0`、
     * 非复用原始记录、无错误码与 `checked_at/id` 排序，绝不发明第二套缓存有效性；不做任何写入、
     * 不调用供应商。无有效记录的邮箱不出现在返回值中（调用方据此标 AWAITING_VERIFICATION）。
     */
    fun readReusableProviderStates(
        emails: Collection<String?>,
        now: LocalDateTime = verificationNow()
    ): Map<String, String> {
        val normalized = emails.asSequence()
            .map(::normalizeVerificationEmail)
            .filter(String::isNotEmpty)
            .distinct()
            .toList()
        if (normalized.isEmpty()) return emptyMap()
        val states = LinkedHashMap<String, String>(normalized.size)
        normalized.chunked(BatchEmailVerificationRepository.MAX_HISTORY_EMAILS).forEach { batch ->
            RecipientStatisticsCancellation.checkActive()
            repository.findReusableByEmails(batch, now).forEach { row ->
                val state = row.providerState?.trim().orEmpty()
                if (state.isNotEmpty()) states.putIfAbsent(row.email, state)
            }
        }
        return states
    }

    /**
     * 验证一个目标：先落 PENDING 明细，再出结论，SKIP 追加标签并写标签结果。
     * 审计写入失败抛 [EmailVerificationAuditException]；调用方据此停止本次执行且不得发信。
     *
     * [allowedStates] 是本次执行的放行白名单（I-1/I-2）：`null` = 旧调用/旧请求的三态全放行。
     * 供应商事实（provider_state/provider_reason/checked_at）与放行决定彻底分离 —— 新请求、
     * 同执行内存复用、跨执行仓储复用都按**本次**集合重算 PASS/SKIP；`undeliverable` 恒为 SKIP。
     *
     * 当调用方在 [context] 上启用了同批次 249 延迟复查（[ExecutionVerificationContext.enableDeferredReverifySupport]）
     * 且配置 `deferredReverifyEnabled=true` 时，首次 HTTP 249 不原地阻塞重试，而是保持 DB 行为 `PENDING`
     * 并返回 [VerificationResult.DeferredPoll]，由调用方延后调用 [reverifyDeferred] 或收尾方法落定。
     */
    fun verify(
        context: ExecutionVerificationContext,
        target: EmailVerificationTarget,
        allowedStates: List<String>? = null
    ): VerificationResult {
        val normalizedEmail = normalizeVerificationEmail(target.email)
        val normalizedOrcid = ExpertIdNormalizer.normalize(target.orcidId)
        val normalizedTarget = target.copy(orcidId = normalizedOrcid)
        // I-2：本次执行的放行集合只在入口解析一次；非法值在此明确失败而不是静默放宽。
        val allowed = EmailVerificationAllowedStates.allowedFor(allowedStates)
        val rowId = audit("插入验证明细") {
            repository.insertPending(
                taskExecutionId = context.executionId,
                expertDocId = target.expertDocId,
                orcidId = normalizedOrcid,
                expertName = target.expertName,
                email = normalizedEmail,
                now = verificationNow()
            )
        }
        if (context.isCancelled()) return VerificationResult.Cancelled(rowId)

        val now = verificationNow()
        val reused = context.reuseOf(normalizedEmail)?.takeIf {
            it.checkedAt > now.minusYears(1) && it.checkedAt <= now
        } ?: audit("查询历史验证") {
            repository.findReusable(normalizedEmail, now)?.let {
                // 只复用供应商事实；原行与原检查时间保持不变，决定由本次集合重算。
                ReusedProviderResult(it.providerState, it.providerReason, requireNotNull(it.checkedAt), it.id)
            }
        }
        if (context.isCancelled()) return VerificationResult.Cancelled(rowId)
        if (reused != null) {
            val decision = requireNotNull(decisionForState(reused.providerState, allowed)) {
                "复用的供应商状态无法决策：${reused.providerState}"
            }
            audit("记录历史验证复用") {
                require(repository.recordReusedDecision(
                    rowId, reused.sourceRowId, decision, reused.providerState,
                    reused.providerReason, reused.checkedAt, verificationNow()
                ) == 1) { "复用验证结论未落库：id=$rowId" }
            }
            context.remember(normalizedEmail, reused)
            return conclude(
                context, normalizedTarget, normalizedEmail, rowId,
                decision, null, reused.providerState
            )
        }

        // 项 2：近期真实验证未完成/超时冷却保护（不消耗物理请求，且 request_count=0 不续命冷却期）。
        if (properties.incompleteCooldownHours > 0L) {
            val inCooldown = context.isEmailInCooldown(normalizedEmail) || audit("查询近期验证冷却") {
                repository.isInDeferredCooldown(
                    normalizedEmail,
                    now.minusHours(properties.incompleteCooldownHours),
                    now
                )
            }
            if (context.isCancelled()) return VerificationResult.Cancelled(rowId)
            if (inCooldown) {
                context.markEmailInCooldown(normalizedEmail)
                context.recordCooldownSkip()
                persistDecision(
                    rowId,
                    BatchEmailVerificationDecision.ERROR,
                    null,
                    null,
                    BatchEmailVerificationErrorCodes.COOLDOWN,
                    0,
                    verificationNow()
                )
                return VerificationResult.ServiceFailure(rowId, BatchEmailVerificationErrorCodes.COOLDOWN)
            }
        }

        // 项 5：同执行内非公共机构域名连续 INCOMPLETE/TIMEOUT 熔断，避免同校/同所几十个邮箱逐个撞 249。
        val domain = extractVerificationDomain(normalizedEmail)
        if (context.isDomainCircuitOpen(domain)) {
            context.recordDomainCircuitSkip()
            persistDecision(
                rowId,
                BatchEmailVerificationDecision.ERROR,
                null,
                null,
                BatchEmailVerificationErrorCodes.DOMAIN_DEFERRED,
                0,
                verificationNow()
            )
            return VerificationResult.ServiceFailure(rowId, BatchEmailVerificationErrorCodes.DOMAIN_DEFERRED)
        }

        // 项 1：启用同批次延迟复查时，首次收到 249 保持 DB 为 PENDING 并返回 DeferredPoll，不原地 sleep 阻塞。
        if (context.isDeferredReverifyActive()) {
            val firstOutcome = executeSingleAttempt(context, normalizedEmail, domain, attempt = 1, allowed)
                ?: return VerificationResult.Cancelled(rowId)
            if (firstOutcome.incomplete && properties.maxAttemptsPerEmail > 1) {
                val nowNanos = System.nanoTime()
                context.recordDeferredEnqueued()
                return VerificationResult.DeferredPoll(
                    rowId = rowId,
                    target = normalizedTarget,
                    normalizedEmail = normalizedEmail,
                    allowedStates = allowed,
                    attempt = 1,
                    first249Nanos = nowNanos,
                    nextReverifyAtNanos = nowNanos + properties.deferredReverifyDelayMs * NANOS_PER_MILLI
                )
            }
            return finalizeSingleOutcome(context, normalizedTarget, normalizedEmail, domain, rowId, firstOutcome)
        }

        val outcome = requestNewResult(context, normalizedEmail, domain, allowed)
            ?: return VerificationResult.Cancelled(rowId)
        return finalizeSingleOutcome(context, normalizedTarget, normalizedEmail, domain, rowId, outcome)
    }

    /**
     * 项 1：复查本批次延迟队列中的 249 条目（利用 Emailable 5 分钟内免费复查后台结果的机制）。
     *
     * - 仍为 249 且未达最大次数、未超窗口且未强制落定 → 返回更新后的 [VerificationResult.DeferredPoll]（DB 仍为 PENDING）。
     * - 拿到明确 200 结果、或达到上限/超窗口/其它错误 → 一次性将 DB 行从 `PENDING` 落定为 `PASS/SKIP/ERROR`（守住 I-6）。
     * - 等待期间或复查前取消 → 返回 [VerificationResult.Cancelled]。
     */
    fun reverifyDeferred(
        context: ExecutionVerificationContext,
        deferred: VerificationResult.DeferredPoll,
        forceFinalize: Boolean = false
    ): VerificationResult {
        if (context.isCancelled()) return VerificationResult.Cancelled(deferred.rowId)
        val normalizedEmail = deferred.normalizedEmail
        val domain = extractVerificationDomain(normalizedEmail)
        val now = verificationNow()

        // 若同执行内另一条记录已解出同邮箱结果，直接复用（保留本次物理请求计数，不额外发 HTTP）。
        val memoryReused = context.reuseOf(normalizedEmail)?.takeIf {
            it.checkedAt > now.minusYears(1) && it.checkedAt <= now
        }
        if (memoryReused != null) {
            val decision = requireNotNull(decisionForState(memoryReused.providerState, deferred.allowedStates)) {
                "复用的供应商状态无法决策：${memoryReused.providerState}"
            }
            persistDecision(
                deferred.rowId,
                decision,
                memoryReused.providerState,
                memoryReused.providerReason,
                null,
                deferred.attempt,
                now
            )
            context.recordDeferredResolved()
            return conclude(
                context, deferred.target, normalizedEmail, deferred.rowId,
                decision, null, memoryReused.providerState
            )
        }

        val nextAttempt = deferred.attempt + 1
        val outcome = executeSingleAttempt(context, normalizedEmail, domain, nextAttempt, deferred.allowedStates)
            ?: return VerificationResult.Cancelled(deferred.rowId)

        if (outcome.incomplete) {
            val nowNanos = System.nanoTime()
            val elapsedMs = (nowNanos - deferred.first249Nanos) / NANOS_PER_MILLI
            val canContinue = !forceFinalize &&
                nextAttempt < properties.maxAttemptsPerEmail &&
                elapsedMs + properties.deferredReverifyDelayMs <= properties.deferredReverifyWindowMs
            if (canContinue) {
                return deferred.copy(
                    attempt = nextAttempt,
                    nextReverifyAtNanos = nowNanos + properties.deferredReverifyDelayMs * NANOS_PER_MILLI
                )
            }
            val finalOutcome = outcome.copy(incomplete = false)
            context.recordDeferredExhausted()
            return finalizeSingleOutcome(context, deferred.target, normalizedEmail, domain, deferred.rowId, finalOutcome)
        }

        if (outcome.decision in REUSABLE_DECISIONS) {
            context.recordDeferredResolved()
        }
        return finalizeSingleOutcome(context, deferred.target, normalizedEmail, domain, deferred.rowId, outcome)
    }

    /**
     * 项 1：整次执行满额/队列满收尾 —— 把尚未复查完的 `PENDING` 行落定为 `INCOMPLETE + SKIPPED(DEFERRED)`，
     * 保留其真实 `requestCount`，避免遗留孤儿 `PENDING` 行。
     */
    fun finalizeDeferredIncomplete(
        context: ExecutionVerificationContext,
        deferred: VerificationResult.DeferredPoll
    ) {
        val domain = extractVerificationDomain(deferred.normalizedEmail)
        persistDecision(
            deferred.rowId,
            BatchEmailVerificationDecision.ERROR,
            null,
            null,
            BatchEmailVerificationErrorCodes.INCOMPLETE,
            deferred.attempt,
            verificationNow()
        )
        recordSend(
            deferred.rowId,
            BatchEmailVerificationSendStatus.SKIPPED,
            BatchOutcomeReasonCodes.EMAIL_VERIFICATION_DEFERRED
        )
        if (deferred.attempt >= 2) {
            context.recordDomainFailure(domain)
        }
        context.recordDeferredExhausted()
    }

    /** 输出本次执行的验证优化观测摘要（249 次数、延迟复查转正、冷却跳过、域熔断跳过）。 */
    fun logExecutionSummary(context: ExecutionVerificationContext) {
        val stats = context.snapshotStats()
        if (stats.http249Count > 0 || stats.cooldownSkips > 0 || stats.domainCircuitSkips > 0 || stats.deferredEnqueued > 0) {
            log.info(
                "Email verification summary executionId={}: http249={}, deferredEnqueued={}, deferredResolved={}, deferredExhausted={}, cooldownSkips={}, domainCircuitSkips={}, acceptAll={}",
                context.executionId,
                stats.http249Count,
                stats.deferredEnqueued,
                stats.deferredResolved,
                stats.deferredExhausted,
                stats.cooldownSkips,
                stats.domainCircuitSkips,
                properties.acceptAll
            )
        }
    }

    /**
     * I-6：SMTP 前的条件预占。必须恰好影响 1 行（PASS + NOT_SENT → SENDING）才允许发信；
     * false 表示重复目标或状态冲突，调用方必须停止并报告，不得继续发信。
     */
    fun markSending(rowId: Long): Boolean = audit("发送前预占 SENDING") {
        repository.markSending(rowId, verificationNow())
    }

    /**
     * I-6：写发送结果（SENT / FAILED / NOT_SENT）。只更新发送列，不覆盖验证结论。
     * 发送结果无法落库时抛 [EmailVerificationAuditException]：已发出的邮件保留原计数，
     * 本行留在 SENDING（对外「结果未确认」），禁止据此自动重发。
     */
    fun recordSend(rowId: Long, sendStatus: String, sendReason: String?) {
        audit("记录发送结果") {
            require(repository.recordSend(rowId, sendStatus, sendReason, verificationNow()) == 1) {
                "发送结果未落库（受影响 0 行）：id=$rowId"
            }
        }
    }

    private fun finalizeSingleOutcome(
        context: ExecutionVerificationContext,
        target: EmailVerificationTarget,
        normalizedEmail: String,
        domain: String,
        rowId: Long,
        outcome: ProviderOutcome
    ): VerificationResult {
        val checkedAt = verificationNow()
        persistDecision(
            rowId, outcome.decision, outcome.providerState, outcome.providerReason,
            outcome.errorCode, outcome.requestCount, checkedAt
        )
        if (outcome.decision in REUSABLE_DECISIONS) {
            context.recordDomainSuccess(domain)
            context.remember(
                normalizedEmail,
                ReusedProviderResult(outcome.providerState, outcome.providerReason, checkedAt, rowId)
            )
        } else if (outcome.errorCode == BatchEmailVerificationErrorCodes.INCOMPLETE ||
            outcome.errorCode == BatchEmailVerificationErrorCodes.TIMEOUT
        ) {
            context.recordDomainFailure(domain)
        }
        return conclude(
            context,
            target,
            normalizedEmail,
            rowId,
            outcome.decision,
            outcome.errorCode,
            outcome.providerState
        )
    }

    private fun conclude(
        context: ExecutionVerificationContext,
        target: EmailVerificationTarget,
        normalizedEmail: String,
        rowId: Long,
        decision: String,
        errorCode: String?,
        providerState: String?
    ): VerificationResult = when (decision) {
        BatchEmailVerificationDecision.PASS -> VerificationResult.Passed(rowId, normalizedEmail)
        BatchEmailVerificationDecision.SKIP -> if (providerState?.lowercase(Locale.ROOT) == STATE_UNDELIVERABLE) {
            // 标签处理是 undeliverable SKIP 的独立结果：先 PENDING（崩溃后可见未完成），
            // ES 处理完再写 APPLIED/FAILED。
            audit("记录标签待处理") {
                require(repository.recordTag(rowId, BatchEmailVerificationTagStatus.PENDING, null, verificationNow()) == 1) {
                    "标签待处理未落库（受影响 0 行）：id=$rowId"
                }
            }
            val tag = appendEmailAbnormalTag(target, normalizedEmail)
            audit("记录标签结果") {
                require(repository.recordTag(rowId, tag.status, tag.error, verificationNow()) == 1) {
                    "标签结果未落库（受影响 0 行）：id=$rowId"
                }
            }
            // SKIP 行不进 SMTP：send_status=SKIPPED + 跳过码（≠ 发送成功）。
            recordSend(rowId, BatchEmailVerificationSendStatus.SKIPPED, BatchOutcomeReasonCodes.EMAIL_VERIFICATION_REJECTED)
            VerificationResult.Rejected(rowId, tag.status)
        } else {
            // I-2/I-3：供应商结果是明确的，只是不在本次放行集合内 —— 只记策略跳过，
            // 绝不追加「邮箱异常」（该标签只属于 undeliverable），也不进 SMTP。
            recordSend(
                rowId, BatchEmailVerificationSendStatus.SKIPPED,
                BatchOutcomeReasonCodes.EMAIL_VERIFICATION_POLICY_SKIP
            )
            VerificationResult.PolicySkipped(rowId)
        }
        else -> VerificationResult.ServiceFailure(rowId, errorCode ?: BatchEmailVerificationErrorCodes.SERVICE_ERROR)
    }

    private fun persistDecision(
        rowId: Long,
        decision: String,
        providerState: String?,
        providerReason: String?,
        errorCode: String?,
        requestCount: Int,
        checkedAt: LocalDateTime
    ) {
        audit("写入验证结论") {
            require(repository.recordDecision(rowId, decision, providerState, providerReason, errorCode, requestCount, checkedAt, verificationNow()) == 1) {
                "验证结论未落库（受影响 0 行，疑似重复目标）：id=$rowId"
            }
        }
    }

    /**
     * 物理请求循环（未启用延迟复查队列时的同步模式）：
     * 249（供应商明确「未完成」）最多请求 [EmailVerificationProperties.maxAttemptsPerEmail] 次，
     * 按 [EmailVerificationProperties.syncRetryDelaysMs] 递增退避；其它失败不重试。
     * 返回 null 表示等待期间被取消（未验证者不标记）。requestCount 记物理请求次数。
     */
    private fun requestNewResult(
        context: ExecutionVerificationContext,
        normalizedEmail: String,
        domain: String,
        allowed: Set<String>
    ): ProviderOutcome? {
        var attempt = 0
        while (true) {
            attempt++
            val outcome = executeSingleAttempt(context, normalizedEmail, domain, attempt, allowed) ?: return null
            if (!outcome.incomplete || attempt >= properties.maxAttemptsPerEmail) {
                return outcome.copy(incomplete = false)
            }
            if (!context.awaitRetryDelay(properties.syncRetryDelayFor(attempt))) return null
        }
    }

    private fun executeSingleAttempt(
        context: ExecutionVerificationContext,
        normalizedEmail: String,
        domain: String,
        attempt: Int,
        allowed: Set<String>
    ): ProviderOutcome? {
        if (!context.beginPhysicalRequest()) return null
        val startedNanos = System.nanoTime()
        val response = try {
            verifyClient.postVerify(
                EmailableVerifyRequest(
                    normalizedEmail = normalizedEmail,
                    apiKey = apiKey.trim(),
                    acceptAll = properties.acceptAll,
                    timeoutSeconds = properties.timeoutSeconds
                )
            )
        } catch (e: HttpTimeoutException) {
            val elapsedMs = (System.nanoTime() - startedNanos) / NANOS_PER_MILLI
            log.warn("Email verification timed out for domain={} attempt={} elapsedMs={}: {}", domain, attempt, elapsedMs, e.message)
            return ProviderOutcome.failed(BatchEmailVerificationErrorCodes.TIMEOUT, attempt)
        } catch (e: IOException) {
            val elapsedMs = (System.nanoTime() - startedNanos) / NANOS_PER_MILLI
            log.warn("Email verification transport failure for domain={} attempt={} elapsedMs={}: {}", domain, attempt, elapsedMs, e.message)
            return ProviderOutcome.failed(BatchEmailVerificationErrorCodes.SERVICE_ERROR, attempt)
        }
        val elapsedMs = (System.nanoTime() - startedNanos) / NANOS_PER_MILLI
        if (response.statusCode == HTTP_INCOMPLETE) {
            context.recordHttp249()
            log.info(
                "Email verification HTTP 249 (incomplete) executionId={} domain={} attempt={}/{} elapsedMs={} acceptAll={}",
                context.executionId, domain, attempt, properties.maxAttemptsPerEmail, elapsedMs, properties.acceptAll
            )
        }
        return classifyResponse(response, normalizedEmail, attempt, allowed)
    }

    private fun classifyResponse(
        response: EmailableHttpResponse,
        normalizedEmail: String,
        requestCount: Int,
        allowed: Set<String>
    ): ProviderOutcome = when (response.statusCode) {
        HTTP_OK -> classifyBody(response.body, normalizedEmail, requestCount, allowed)
        HTTP_INCOMPLETE -> ProviderOutcome(
            decision = BatchEmailVerificationDecision.ERROR,
            errorCode = BatchEmailVerificationErrorCodes.INCOMPLETE,
            requestCount = requestCount,
            incomplete = requestCount < properties.maxAttemptsPerEmail
        )
        HTTP_UNAUTHORIZED, HTTP_FORBIDDEN -> ProviderOutcome.failed(BatchEmailVerificationErrorCodes.AUTH_ERROR, requestCount)
        HTTP_PAYMENT_REQUIRED -> ProviderOutcome.failed(BatchEmailVerificationErrorCodes.NO_CREDITS, requestCount)
        HTTP_TOO_MANY_REQUESTS -> ProviderOutcome.failed(BatchEmailVerificationErrorCodes.RATE_LIMITED, requestCount)
        in 400..499 -> ProviderOutcome.failed(BatchEmailVerificationErrorCodes.BAD_RESPONSE, requestCount)
        else -> ProviderOutcome.failed(BatchEmailVerificationErrorCodes.SERVICE_ERROR, requestCount)
    }

    /**
     * 200 响应必须同时给出可确认的 state、匹配的 email，才可能 PASS/SKIP；否则是受控 ERROR。
     * 只有走完这两项协议校验的明确结果才按本次放行集合决策 —— 坏响应即使带回 state 也不改判。
     */
    private fun classifyBody(
        body: String,
        normalizedEmail: String,
        requestCount: Int,
        allowed: Set<String>
    ): ProviderOutcome {
        val node = try {
            objectMapper.readTree(body)
        } catch (e: Exception) {
            log.warn("Email verification returned unparsable body for {}: {}", normalizedEmail, e.message)
            return ProviderOutcome.failed(BatchEmailVerificationErrorCodes.BAD_RESPONSE, requestCount)
        }
        if (node == null || !node.isObject) {
            return ProviderOutcome.failed(BatchEmailVerificationErrorCodes.BAD_RESPONSE, requestCount)
        }
        val state = node.path("state").textOrNull()
        val reason = node.path("reason").textOrNull()
        val returnedEmail = node.path("email").textOrNull()
        if (state == null) {
            return ProviderOutcome.failed(BatchEmailVerificationErrorCodes.BAD_RESPONSE, requestCount)
        }
        if (returnedEmail == null || normalizeVerificationEmail(returnedEmail) != normalizedEmail) {
            log.warn("Email verification response does not echo the requested address for {}", normalizedEmail)
            return ProviderOutcome.failed(BatchEmailVerificationErrorCodes.BAD_RESPONSE, requestCount, state, reason)
        }
        val decision = decisionForState(state, allowed)
            ?: return ProviderOutcome.failed(BatchEmailVerificationErrorCodes.BAD_RESPONSE, requestCount, state, reason)
        return ProviderOutcome(decision, null, requestCount, state, reason)
    }

    /**
     * I-2：供应商状态 → 本次放行决定。`undeliverable` 恒为 SKIP（永不放行）；其余三个明确结果
     * 命中本次集合才是 PASS，否则是策略 SKIP。未知协议值不是供应商明确结果（返回 null → 受控错误）。
     */
    private fun decisionForState(state: String?, allowed: Set<String>): String? =
        when (val normalized = state?.lowercase(Locale.ROOT)) {
            STATE_UNDELIVERABLE -> BatchEmailVerificationDecision.SKIP
            STATE_DELIVERABLE, STATE_RISKY, STATE_UNKNOWN ->
                if (normalized in allowed) BatchEmailVerificationDecision.PASS
                else BatchEmailVerificationDecision.SKIP
            else -> null
        }

    /**
     * I-5：只在 RAW/CANDIDATE/APPLICATION 中**已存在**且真实 ID、ORCID、当前邮箱三者都匹配的副本上
     * 追加「邮箱异常」。不创建缺失层、不按 ORCID 猜 `_id`、不因标签失败放行邮件（标签失败只记 FAILED）。
     */
    private fun appendEmailAbnormalTag(target: EmailVerificationTarget, normalizedEmail: String): TagOutcome {
        val docId = target.expertDocId?.trim().orEmpty()
        if (docId.isEmpty()) return TagOutcome(BatchEmailVerificationTagStatus.FAILED, "MISSING_DOC_ID")

        val matchedLevels = mutableListOf<ExpertIndexLevel>()
        try {
            for (level in ExpertIndexLevel.values()) {
                val document = expertSearchService.findByDocumentIds(level, listOf(docId)).firstOrNull() ?: continue
                if (document.esDocId != docId) continue
                if (ExpertIdNormalizer.normalize(document.orcidId) != target.orcidId) continue
                if (normalizeVerificationEmail(document.email) != normalizedEmail) continue
                matchedLevels += level
            }
        } catch (e: Exception) {
            log.warn("Failed to read expert copies for tagging docId={}: {}", docId, e.message)
            return TagOutcome(BatchEmailVerificationTagStatus.FAILED, "ES_READ_FAILED:${e.message.orEmpty().take(120)}")
        }
        if (matchedLevels.isEmpty()) return TagOutcome(BatchEmailVerificationTagStatus.FAILED, "NO_MATCHING_DOC")

        val failedLevels = matchedLevels.filterNot { level ->
            expertIndexWriterService.addTag(docId, EMAIL_ABNORMAL_TAG, level)
        }
        return if (failedLevels.isEmpty()) {
            TagOutcome(BatchEmailVerificationTagStatus.APPLIED, null)
        } else {
            TagOutcome(BatchEmailVerificationTagStatus.FAILED, "ES_WRITE_FAILED:" + failedLevels.joinToString(","))
        }
    }

    /** I-6：审计边界 —— 仓储异常/无法写入的一律转成 [EmailVerificationAuditException]，调用方必须停止发送。 */
    private fun <T> audit(step: String, block: () -> T): T = try {
        block()
    } catch (e: EmailVerificationAuditException) {
        throw e
    } catch (e: Exception) {
        throw EmailVerificationAuditException("$step 失败：${e.message.orEmpty().take(200)}", e)
    }

    private data class TagOutcome(val status: String, val error: String?)

    private data class ProviderOutcome(
        val decision: String,
        val errorCode: String?,
        val requestCount: Int,
        val providerState: String? = null,
        val providerReason: String? = null,
        val incomplete: Boolean = false
    ) {
        companion object {
            fun failed(
                errorCode: String,
                requestCount: Int,
                providerState: String? = null,
                providerReason: String? = null
            ) = ProviderOutcome(
                decision = BatchEmailVerificationDecision.ERROR,
                providerState = providerState,
                providerReason = providerReason,
                errorCode = errorCode,
                requestCount = requestCount
            )
        }
    }

    private fun com.fasterxml.jackson.databind.JsonNode.textOrNull(): String? =
        takeIf { it.isTextual }?.asText()?.trim()?.takeIf { it.isNotEmpty() }

    companion object {
        private const val NANOS_PER_MILLI = 1_000_000L

        /** tags 中的异常标签；只追加，不删除其它标签，也不自动清除。 */
        const val EMAIL_ABNORMAL_TAG = "邮箱异常"

        const val TEST_KEY_PREFIX = "test_"

        const val HTTP_OK = 200
        const val HTTP_INCOMPLETE = 249
        const val HTTP_UNAUTHORIZED = 401
        const val HTTP_FORBIDDEN = 403
        const val HTTP_PAYMENT_REQUIRED = 402
        const val HTTP_TOO_MANY_REQUESTS = 429

        const val STATE_DELIVERABLE = "deliverable"
        const val STATE_UNDELIVERABLE = "undeliverable"
        const val STATE_RISKY = "risky"
        const val STATE_UNKNOWN = "unknown"

        const val MAX_ATTEMPTS_PER_EMAIL = 4

        private val REUSABLE_DECISIONS = setOf(
            BatchEmailVerificationDecision.PASS,
            BatchEmailVerificationDecision.SKIP
        )
    }
}

/** I-2：验证键 = 最终收件地址的规范化形式（trim + lowercase(Locale.ROOT)；不删 `+tag`、不合并点号）。 */
fun normalizeVerificationEmail(email: String?): String = email?.trim()?.lowercase(Locale.ROOT) ?: ""

/** 提取规范化邮箱的域名部分（`@` 后小写字符串）；无合法域名时返回空串。 */
fun extractVerificationDomain(normalizedEmail: String): String {
    val at = normalizedEmail.lastIndexOf('@')
    if (at <= 0 || at >= normalizedEmail.length - 1) return ""
    return normalizedEmail.substring(at + 1).trim().lowercase(Locale.ROOT)
}

/** 待验证目标：真实文档 ID 可缺失，ORCID 与邮箱必须来自当前发送快照。 */
data class EmailVerificationTarget(
    val expertDocId: String?,
    val orcidId: String,
    val expertName: String?,
    val email: String
)

/** 单个目标的验证结论；列表顺序即引擎的处理顺序。 */
sealed class VerificationResult {
    /** 通过：只有放行目标会带到这里，行内决策已是 PASS。 */
    data class Passed(val rowId: Long, val normalizedEmail: String) : VerificationResult()

    /** 明确非通过（undeliverable）：行内决策已是 SKIP，邮件不发，标签结果为 [tagStatus]。 */
    data class Rejected(val rowId: Long, val tagStatus: String) : VerificationResult()

    /**
     * I-2/I-3：供应商给出明确结果，但不在本次放行集合内（未选中的 deliverable/risky/unknown）。
     * 行内已是 `decision=SKIP` + `send_status=SKIPPED` + `EMAIL_VERIFICATION_POLICY_SKIP`；
     * 不打「邮箱异常」标签、不建/绑 contact、不进 SMTP。
     */
    data class PolicySkipped(val rowId: Long) : VerificationResult()

    /**
     * 项 1：HTTP 249 延后复查状态 —— DB 行仍保持 `decision=PENDING`，不原地阻塞后续专家，
     * 由调用方在 [nextReverifyAtNanos] 到达后通过 `reverifyDeferred` 复查并一次性落定。
     */
    data class DeferredPoll(
        val rowId: Long,
        val target: EmailVerificationTarget,
        val normalizedEmail: String,
        val allowedStates: Set<String>,
        val attempt: Int,
        val first249Nanos: Long,
        val nextReverifyAtNanos: Long
    ) : VerificationResult()

    /** 服务故障：行内决策已是 ERROR + [errorCode]，调用方按单目标暂缓或全局停止处理且不追加「邮箱异常」。 */
    data class ServiceFailure(val rowId: Long, val errorCode: String) : VerificationResult()

    /** 等待中取消：未验证者不标记；[rowId] 为已插入的明细行（可为空）。 */
    data class Cancelled(val rowId: Long?) : VerificationResult()
}

/**
 * 复用的**供应商事实**（不含放行决定）：内存与跨执行复用都只用它，决定由本次快照集合重算。
 * sourceRowId 始终指实际调用供应商的原始明细。
 */
internal data class ReusedProviderResult(
    val providerState: String?,
    val providerReason: String?,
    val checkedAt: LocalDateTime,
    val sourceRowId: Long
)

/** 单次执行的邮箱验证运行统计快照（供收尾观测日志与单测断言）。 */
data class ExecutionVerificationStats(
    val http249Count: Int,
    val deferredEnqueued: Int,
    val deferredResolved: Int,
    val deferredExhausted: Int,
    val cooldownSkips: Int,
    val domainCircuitSkips: Int
)

/**
 * 一次执行的验证上下文（I-7）：同邮箱复用表、冷却内存缓存、非公共域连续失败熔断、
 * 延迟复查支持开关与相邻物理请求 100ms 间隔。
 * 可取消等待：取消检查由引擎注入，等待期间按片轮询，取消后立即返回而不是把请求发出去。
 */
class ExecutionVerificationContext internal constructor(
    val executionId: Long,
    private val cancelled: () -> Boolean,
    private val properties: EmailVerificationProperties = EmailVerificationProperties()
) {
    private val reuseByEmail = mutableMapOf<String, ReusedProviderResult>()
    private val cooldownEmails = mutableSetOf<String>()
    private val domainConsecutiveFailures = mutableMapOf<String, Int>()
    private var lastPhysicalRequestNanos = 0L
    private var deferredReverifySupported = false

    private var http249Count = 0
    private var deferredEnqueued = 0
    private var deferredResolved = 0
    private var deferredExhausted = 0
    private var cooldownSkips = 0
    private var domainCircuitSkips = 0

    fun isCancelled(): Boolean = cancelled()

    /** 由支持处理 [VerificationResult.DeferredPoll] 队列的调用方（如批量发送主循环）显式开启。 */
    fun enableDeferredReverifySupport() {
        deferredReverifySupported = true
    }

    fun isDeferredReverifyActive(): Boolean = properties.deferredReverifyEnabled && deferredReverifySupported

    fun deferredReverifyMaxQueueSize(): Int = properties.deferredReverifyMaxQueueSize

    /** 可取消地等待到指定纳秒时刻；返回 false 表示等待期间被取消或线程中断。 */
    fun awaitUntilNanos(deadlineNanos: Long): Boolean = awaitUntil(deadlineNanos)

    fun snapshotStats(): ExecutionVerificationStats = ExecutionVerificationStats(
        http249Count = http249Count,
        deferredEnqueued = deferredEnqueued,
        deferredResolved = deferredResolved,
        deferredExhausted = deferredExhausted,
        cooldownSkips = cooldownSkips,
        domainCircuitSkips = domainCircuitSkips
    )

    internal fun reuseOf(normalizedEmail: String): ReusedProviderResult? = reuseByEmail[normalizedEmail]

    internal fun remember(normalizedEmail: String, result: ReusedProviderResult) {
        reuseByEmail[normalizedEmail] = result
    }

    internal fun isEmailInCooldown(normalizedEmail: String): Boolean = normalizedEmail in cooldownEmails

    internal fun markEmailInCooldown(normalizedEmail: String) {
        cooldownEmails += normalizedEmail
    }

    internal fun isDomainCircuitOpen(domain: String): Boolean {
        val threshold = properties.domainFailureCircuitThreshold
        if (threshold <= 0 || domain.isEmpty() || domain in PUBLIC_MAIL_DOMAINS) return false
        return (domainConsecutiveFailures[domain] ?: 0) >= threshold
    }

    internal fun recordDomainFailure(domain: String) {
        if (properties.domainFailureCircuitThreshold <= 0 || domain.isEmpty() || domain in PUBLIC_MAIL_DOMAINS) return
        domainConsecutiveFailures[domain] = (domainConsecutiveFailures[domain] ?: 0) + 1
    }

    internal fun recordDomainSuccess(domain: String) {
        if (domain.isNotEmpty()) {
            domainConsecutiveFailures.remove(domain)
        }
    }

    internal fun recordHttp249() { http249Count++ }
    internal fun recordDeferredEnqueued() { deferredEnqueued++ }
    internal fun recordDeferredResolved() { deferredResolved++ }
    internal fun recordDeferredExhausted() { deferredExhausted++ }
    internal fun recordCooldownSkip() { cooldownSkips++ }
    internal fun recordDomainCircuitSkip() { domainCircuitSkips++ }

    /** 相邻物理请求开始间隔 ≥100ms；返回 false 表示等待期间被取消。 */
    internal fun beginPhysicalRequest(): Boolean {
        if (!awaitUntil(lastPhysicalRequestNanos + MIN_REQUEST_SPACING_NANOS)) return false
        lastPhysicalRequestNanos = System.nanoTime()
        return true
    }

    /** 249 同步重试前的退避间隔；返回 false 表示等待期间被取消。 */
    internal fun awaitRetryDelay(delayMillis: Long = RETRY_DELAY_MILLIS): Boolean =
        if (delayMillis <= 0L) !isCancelled() else awaitUntil(System.nanoTime() + delayMillis * NANOS_PER_MILLI)

    private fun awaitUntil(deadlineNanos: Long): Boolean {
        while (true) {
            if (isCancelled()) return false
            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos <= 0) return true
            // 向上取整，保证实际等待不少于约定间隔；上限 50ms 是为了能在等待中响应取消。
            val sleepMillis = minOf((remainingNanos + NANOS_PER_MILLI - 1) / NANOS_PER_MILLI, CANCEL_POLL_MILLIS)
            try {
                Thread.sleep(sleepMillis)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
    }

    companion object {
        private const val NANOS_PER_MILLI = 1_000_000L
        private const val CANCEL_POLL_MILLIS = 50L

        /** I-7：相邻物理请求开始间隔至少 100ms（无并发池时的成本/速率保护）。 */
        const val MIN_REQUEST_SPACING_MILLIS = 100L

        /** I-4：249 默认首次同步重试间隔 2000ms。 */
        const val RETRY_DELAY_MILLIS = 2_000L

        private const val MIN_REQUEST_SPACING_NANOS = MIN_REQUEST_SPACING_MILLIS * NANOS_PER_MILLI

        /** 公共大邮局白名单：不进入本批次同域连续失败熔断，避免偶发抖动误伤大量正常专家。 */
        val PUBLIC_MAIL_DOMAINS: Set<String> = setOf(
            "gmail.com", "googlemail.com",
            "outlook.com", "hotmail.com", "live.com", "msn.com",
            "yahoo.com", "yahoo.co.uk", "yahoo.co.jp", "ymail.com",
            "icloud.com", "me.com", "mac.com",
            "qq.com", "foxmail.com", "163.com", "126.com", "sina.com", "aliyun.com",
            "proton.me", "protonmail.com", "aol.com", "gmx.com", "gmx.de", "web.de", "mail.ru", "yandex.ru"
        )
    }
}

/** HTTP 测试接缝：单次物理请求；网络/超时异常原样抛出，由服务按受控码分类。 */
interface EmailableVerifyClient {
    fun postVerify(request: EmailableVerifyRequest): EmailableHttpResponse
}

/** 单次请求的全部输入；[apiKey] 只允许进 Authorization 头（I-8）。 */
data class EmailableVerifyRequest(
    val normalizedEmail: String,
    val apiKey: String,
    val acceptAll: Boolean = false,
    val timeoutSeconds: Int = 10
)

/** 单次响应：状态码 + 原始正文（正文只用于解析受控字段，不落库、不整体进日志）。 */
data class EmailableHttpResponse(
    val statusCode: Int,
    val body: String
)

/**
 * I-8：目标地址与鉴权头构造的唯一位置 —— 固定 `https://api.emailable.com/v1/verify`，
 * 邮箱按 RFC 3986 百分号编码（`+` 不会变成空格），密钥只进 Authorization。
 * 目标地址不可由前端或配置改写，故这里是常量而非配置项。
 */
object EmailableRequestFactory {
    const val BASE_URL = "https://api.emailable.com"
    const val VERIFY_PATH = "/v1/verify"
    const val PARAM_SMTP = "smtp=true"

    fun verifyUri(
        normalizedEmail: String,
        acceptAll: Boolean = false,
        timeoutSeconds: Int = 10
    ): URI =
        URI.create(
            "$BASE_URL$VERIFY_PATH?email=${percentEncode(normalizedEmail)}&$PARAM_SMTP&accept_all=$acceptAll&timeout=$timeoutSeconds"
        )

    fun authorizationHeader(apiKey: String): String = "Bearer $apiKey"

    /** 只保留 RFC 3986 unreserved 字符，其余按 UTF-8 字节百分号编码。 */
    internal fun percentEncode(value: String): String = buildString {
        for (byte in value.toByteArray(StandardCharsets.UTF_8)) {
            val code = byte.toInt() and 0xFF
            val char = code.toChar()
            if (char in 'A'..'Z' || char in 'a'..'z' || char in '0'..'9' || char == '-' || char == '.' || char == '_' || char == '~') {
                append(char)
            } else {
                append('%')
                append(HEX_DIGITS[code shr 4])
                append(HEX_DIGITS[code and 0x0F])
            }
        }
    }

    private const val HEX_DIGITS = "0123456789ABCDEF"
}

/** 生产 HTTP 客户端：JDK11 HttpClient，连接超时 5s、单请求超时 25s，禁止重定向。 */
@Component
class EmailableHttpVerifyClient : EmailableVerifyClient {
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofMillis(CONNECT_TIMEOUT_MILLIS))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    override fun postVerify(request: EmailableVerifyRequest): EmailableHttpResponse {
        val httpRequest = HttpRequest.newBuilder()
            .uri(EmailableRequestFactory.verifyUri(request.normalizedEmail, request.acceptAll, request.timeoutSeconds))
            .timeout(Duration.ofMillis(REQUEST_TIMEOUT_MILLIS))
            .header("Authorization", EmailableRequestFactory.authorizationHeader(request.apiKey))
            .header("Accept", "application/json")
            .GET()
            .build()
        val response = try {
            httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofString())
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("email verification request interrupted", e)
        }
        return EmailableHttpResponse(response.statusCode(), response.body().orEmpty())
    }

    companion object {
        const val CONNECT_TIMEOUT_MILLIS = 5_000L
        const val REQUEST_TIMEOUT_MILLIS = 25_000L
    }
}

/**
 * I-6：审计不可用（仓储失败、无法写入的输入）必须显式让调用方停止发送。
 * 继承 IllegalStateException：业务异常按项目约定映射，不会被误当 SMTP 故障统计。
 */
class EmailVerificationAuditException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

private fun verificationNow(): LocalDateTime = LocalDateTime.now(ZoneId.of("Asia/Shanghai"))
