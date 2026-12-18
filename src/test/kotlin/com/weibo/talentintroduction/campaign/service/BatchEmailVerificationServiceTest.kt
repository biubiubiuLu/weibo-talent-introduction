package com.weibo.talentintroduction.campaign.service

import com.weibo.talentintroduction.campaign.domain.BatchOutcomeReasonCodes
import com.weibo.talentintroduction.campaign.repository.BatchEmailVerificationRow
import com.weibo.talentintroduction.campaign.repository.BatchEmailVerificationDecision
import com.weibo.talentintroduction.campaign.repository.BatchEmailVerificationErrorCodes
import com.weibo.talentintroduction.campaign.repository.BatchEmailVerificationRepository
import com.weibo.talentintroduction.campaign.repository.BatchEmailVerificationSendStatus
import com.weibo.talentintroduction.campaign.repository.BatchEmailVerificationTagStatus
import com.weibo.talentintroduction.config.EmailVerificationProperties
import com.weibo.talentintroduction.expert.domain.ExpertIndexLevel
import com.weibo.talentintroduction.expert.domain.ExpertProfile
import com.weibo.talentintroduction.expert.service.ExpertIndexWriterService
import com.weibo.talentintroduction.expert.service.ExpertSearchService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentCaptor
import org.mockito.Mockito
import java.io.IOException
import java.net.http.HttpTimeoutException
import java.time.LocalDateTime

/**
 * 发送前邮箱验证服务的单元测试（子计划 01 T2/T4，覆盖 I-2/I-4/I-5/I-7/I-8）。
 *
 * 只验证 HTTP 结果矩阵、受控错误码、标签规则、复用/间隔成本边界与审计边界；
 * 真实 MySQL 约束、分页与级联见 BatchEmailVerificationRepositoryIT，
 * 引擎接入（跳过计数/停止原因/审计收尾）见 ManualInitialOutreachServiceTest。
 */
class BatchEmailVerificationServiceTest {

    private val expertSearchService = Mockito.mock(ExpertSearchService::class.java)
    private val expertIndexWriterService = Mockito.mock(ExpertIndexWriterService::class.java)
    private val repository = Mockito.mock(BatchEmailVerificationRepository::class.java)
    private val client = FakeVerifyClient()

    private var nextRowId = 100L

    /**
     * `Mockito.any()` 返回 null，不能传给 Kotlin 非空参数（仓储的 `now`、`ids`）——
     * 用非空缺省值承载 any 匹配（与 ManualInitialOutreachServiceTest 的 anyValue 同口径）。
     */
    private fun <T> anyValue(defaultValue: T): T = Mockito.any<T>() ?: defaultValue

    private fun anyTime(): LocalDateTime = anyValue(ANY_TIME)

    /** `Mockito.eq` 对引用类型返回 null（Mockito 4 的 defaultValue），不能传给 Kotlin 非空参数。 */
    private fun <T> eqValue(value: T): T = Mockito.eq(value) ?: value

    @BeforeEach
    fun setUp() {
        Mockito.`when`(
            repository.insertPending(Mockito.anyLong(), Mockito.any(), Mockito.anyString(), Mockito.any(), Mockito.anyString(), anyTime())
        ).thenAnswer { nextRowId++ }
        Mockito.`when`(
            repository.recordDecision(Mockito.anyLong(), Mockito.anyString(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.anyInt(), Mockito.any(), anyTime())
        ).thenReturn(1)
        Mockito.`when`(repository.recordTag(Mockito.anyLong(), Mockito.anyString(), Mockito.any(), anyTime())).thenReturn(1)
        Mockito.`when`(repository.recordSend(Mockito.anyLong(), Mockito.anyString(), Mockito.any(), anyTime())).thenReturn(1)
        Mockito.`when`(repository.markSending(Mockito.anyLong(), anyTime())).thenReturn(true)
        Mockito.`when`(repository.recordReusedDecision(Mockito.anyLong(), Mockito.anyLong(), Mockito.anyString(),
            Mockito.any(), Mockito.any(), anyTime(), anyTime())).thenReturn(1)
    }

    @Test
    fun `known undeliverable lookup normalizes deduplicates and remains read only`() {
        val now = LocalDateTime.of(2026, 9, 20, 12, 0)
        val row = history(42L, "SKIP", "undeliverable").copy(email = "name+tag@example.com")
        Mockito.`when`(repository.findReusableByEmails(listOf("name+tag@example.com"), now)).thenReturn(listOf(row))

        val result = subject().findKnownUndeliverableEmails(
            listOf(" Name+Tag@Example.com ", "name+tag@example.com", null, "  "), now
        )

        assertEquals(setOf("name+tag@example.com"), result)
        Mockito.verify(repository).findReusableByEmails(listOf("name+tag@example.com"), now)

        Mockito.verify(repository, Mockito.never()).insertPending(
            Mockito.anyLong(), Mockito.any(), Mockito.anyString(), Mockito.any(), Mockito.anyString(), anyTime()
        )
        Mockito.verifyNoMoreInteractions(repository)
        assertTrue(client.requests.isEmpty())
        Mockito.verifyNoInteractions(expertIndexWriterService, expertSearchService)
    }

    @Test
    fun `known undeliverable lookup skips empty input and batches at five hundred`() {
        val now = LocalDateTime.of(2026, 9, 20, 12, 0)
        val subject = subject()
        assertTrue(subject.findKnownUndeliverableEmails(listOf(null, " ", ""), now).isEmpty())
        Mockito.verifyNoInteractions(repository)

        val emails = (1..501).map { "user$it@example.com" }
        Mockito.`when`(repository.findReusableByEmails(Mockito.anyList(), eqValue(now))).thenReturn(emptyList())
        assertTrue(subject.findKnownUndeliverableEmails(emails, now).isEmpty())

        val captor = listCaptor<String>()
        Mockito.verify(repository, Mockito.times(2)).findReusableByEmails(
            captureValue(captor, emptyList()), eqValue(now)
        )
        val batches = captor.allValues
        assertEquals(listOf(500, 1), batches.map { it.size })
        assertEquals(emails.take(500), batches[0])
        assertEquals(emails.last(), batches[1].single())
        assertTrue(client.requests.isEmpty())
        Mockito.verifyNoMoreInteractions(repository)
        Mockito.verifyNoInteractions(expertIndexWriterService, expertSearchService)
    }

    @Test
    fun `known undeliverable lookup ignores non-undeliverable history and surfaces database errors`() {
        val now = LocalDateTime.of(2026, 9, 20, 12, 0)
        val emails = listOf("old-skip@example.com", "pass@example.com", "denied@example.com")
        Mockito.`when`(repository.findReusableByEmails(emails, now)).thenReturn(listOf(
            history(40L, "SKIP", "risky").copy(email = emails[0]),
            history(41L, "PASS", "unknown").copy(email = emails[1]),
            history(42L, "SKIP", "undeliverable").copy(email = emails[2])
        ))
        assertEquals(setOf("denied@example.com"), subject().findKnownUndeliverableEmails(emails, now))

        val failure = IllegalStateException("database unavailable")
        Mockito.`when`(repository.findReusableByEmails(emails, now)).thenThrow(failure)
        assertEquals(failure, assertThrows(IllegalStateException::class.java) {
            subject().findKnownUndeliverableEmails(emails, now)
        })
        assertTrue(client.requests.isEmpty())
        Mockito.verifyNoInteractions(expertIndexWriterService, expertSearchService)
    }

    // ──── I-2：结果矩阵 ────

    @Test
    fun `deliverable passes and it needs no tag`() {
        client.respond(ok("a@b.com", "deliverable", "accepted_email"))
        val subject = subject()
        val context = subject.beginExecution(7L) { false }

        val result = subject.verify(context, target(email = "a@b.com"))

        assertEquals(VerificationResult.Passed(100L, "a@b.com"), result)
        Mockito.verify(repository).recordDecision(
            Mockito.eq(100L), eqValue(BatchEmailVerificationDecision.PASS), Mockito.eq("deliverable"),
            Mockito.eq("accepted_email"), Mockito.isNull(), Mockito.eq(1), Mockito.any(), anyTime()
        )
        // deliverable 不写标签：既不清旧标签，也不记标签结果。
        Mockito.verify(repository, Mockito.never()).recordTag(Mockito.anyLong(), Mockito.anyString(), Mockito.any(), anyTime())
        Mockito.verifyNoInteractions(expertIndexWriterService)
    }

    @Test
    fun `risky and unknown pass without adding abnormal tags`() {
        val subject = subject()
        for ((index, state) in listOf("risky", "unknown").withIndex()) {
            val email = "$state@b.com"
            client.respond(ok(email, state, "provider_reason"))
            assertEquals(VerificationResult.Passed(100L + index, email),
                subject.verify(subject.beginExecution(7L) { false }, target(email = email)))
            Mockito.verify(repository).recordDecision(Mockito.eq(100L + index), eqValue("PASS"),
                Mockito.eq(state), Mockito.eq("provider_reason"), Mockito.isNull(), Mockito.eq(1), Mockito.any(), anyTime())
        }
        Mockito.verifyNoInteractions(expertIndexWriterService, expertSearchService)
        Mockito.verify(repository, Mockito.never()).recordTag(Mockito.anyLong(), Mockito.anyString(), Mockito.any(), anyTime())
    }

    @Test
    fun `historical risky and unknown skips are reclassified for database and memory reuse`() {
        val subject = subject()
        for ((index, state) in listOf("risky", "unknown").withIndex()) {
            val email = "$state@b.com"
            val original = history(42L + index, "SKIP", state).copy(email = email)
            Mockito.`when`(repository.findReusable(eqValue(email), anyTime())).thenReturn(original)
            val context = subject.beginExecution(8L) { false }
            repeat(2) { n ->
                val rowId = 100L + index * 2 + n
                assertEquals(VerificationResult.Passed(rowId, email),
                    subject.verify(context, target(orcid = "expert-$n", email = email)))
                Mockito.verify(repository).recordReusedDecision(Mockito.eq(rowId), Mockito.eq(original.id),
                    eqValue("PASS"), Mockito.eq(state), Mockito.isNull(), eqValue(original.checkedAt!!), anyTime())
            }
        }
        assertEquals(0, client.requests.size)
        Mockito.verifyNoInteractions(expertIndexWriterService, expertSearchService)
        Mockito.verify(repository, Mockito.never()).recordSend(Mockito.anyLong(), Mockito.anyString(), Mockito.any(), anyTime())
    }

    // ──── I-1/I-2/I-3：本次快照的放行集合 ────

    @Test
    fun `the allow list decides every explicit provider state`() {
        val cases = listOf(
            null to mapOf("deliverable" to "PASS", "risky" to "PASS", "unknown" to "PASS"),
            emptyList<String>() to mapOf("deliverable" to "SKIP", "risky" to "SKIP", "unknown" to "SKIP"),
            listOf("deliverable") to mapOf("deliverable" to "PASS", "risky" to "SKIP", "unknown" to "SKIP"),
            listOf("risky", "unknown") to mapOf("deliverable" to "SKIP", "risky" to "PASS", "unknown" to "PASS")
        )
        cases.forEachIndexed { caseIndex, (allowed, expected) ->
            val subject = subject()
            val context = subject.beginExecution(70L + caseIndex) { false }
            expected.entries.forEachIndexed { stateIndex, (state, expectedDecision) ->
                val email = "$state-$caseIndex@b.com"
                val rowId = 100L + stateIndex
                client.respond(ok(email, state))
                val result = subject.verify(context, target(orcid = "$state-$caseIndex", email = email), allowed)
                when (expectedDecision) {
                    BatchEmailVerificationDecision.PASS -> assertEquals(VerificationResult.Passed(rowId, email), result)
                    else -> assertEquals(VerificationResult.PolicySkipped(rowId), result)
                }
                Mockito.verify(repository).recordDecision(
                    Mockito.eq(rowId), eqValue(expectedDecision), Mockito.eq(state), Mockito.isNull(),
                    Mockito.isNull(), Mockito.eq(1), Mockito.any(), anyTime()
                )
            }
            assertEquals((caseIndex + 1) * 3, client.requests.size, "每个明确状态恰好一次物理请求")
            // 策略跳过与 PASS 都绝不写标签。
            Mockito.verify(repository, Mockito.never()).recordTag(Mockito.anyLong(), Mockito.anyString(), Mockito.any(), anyTime())
            Mockito.clearInvocations(repository)
        }
        Mockito.verifyNoInteractions(expertIndexWriterService, expertSearchService)
    }

    @Test
    fun `an unselected state is skipped with the policy reason and no tag while undeliverable stays rejected`() {
        val subject = subject()
        val context = subject.beginExecution(7L) { false }
        val allowed = listOf("risky", "unknown")

        client.respond(ok("a@b.com", "deliverable"))
        assertEquals(
            VerificationResult.PolicySkipped(100L),
            subject.verify(context, target(email = "a@b.com"), allowed)
        )
        Mockito.verify(repository).recordSend(
            Mockito.eq(100L), eqValue(BatchEmailVerificationSendStatus.SKIPPED),
            eqValue(BatchOutcomeReasonCodes.EMAIL_VERIFICATION_POLICY_SKIP), anyTime()
        )
        Mockito.verify(repository, Mockito.never()).recordTag(
            Mockito.eq(100L), Mockito.anyString(), Mockito.any(), anyTime()
        )

        client.respond(ok("b@b.com", "risky"))
        assertEquals(
            VerificationResult.Passed(101L, "b@b.com"),
            subject.verify(context, target(orcid = "b", email = "b@b.com"), allowed)
        )

        // undeliverable 即使不在列表里也走原拒绝路径（标签 + EMAIL_VERIFICATION_REJECTED）。
        stubMatchingCandidateCopy(email = "c@b.com")
        client.respond(ok("c@b.com", "undeliverable"))
        assertEquals(
            VerificationResult.Rejected(102L, BatchEmailVerificationTagStatus.APPLIED),
            subject.verify(context, target(orcid = "0001", email = "c@b.com", docId = DOC_ID), allowed)
        )
        Mockito.verify(repository).recordSend(
            Mockito.eq(102L), eqValue(BatchEmailVerificationSendStatus.SKIPPED),
            eqValue(BatchOutcomeReasonCodes.EMAIL_VERIFICATION_REJECTED), anyTime()
        )
        Mockito.verify(expertIndexWriterService).addTag(
            eqValue(DOC_ID), eqValue(BatchEmailVerificationService.EMAIL_ABNORMAL_TAG), eqValue(ExpertIndexLevel.CANDIDATE)
        )
    }

    @Test
    fun `reused provider facts are re-decided by this run's allow list`() {
        val original = history(42L, "PASS", "deliverable")
        Mockito.`when`(repository.findReusable(eqValue("a@b.com"), anyTime())).thenReturn(original)
        val subject = subject()

        val result = subject.verify(subject.beginExecution(8L) { false }, target(), listOf("risky"))

        // 旧 PASS deliverable 在本次只放行 risky 时降级为策略跳过：供应商事实不变、不新增物理请求。
        assertEquals(VerificationResult.PolicySkipped(100L), result)
        assertEquals(0, client.requests.size)
        Mockito.verify(repository).recordReusedDecision(
            Mockito.eq(100L), Mockito.eq(42L), eqValue(BatchEmailVerificationDecision.SKIP),
            Mockito.eq("deliverable"), Mockito.isNull(), eqValue(original.checkedAt!!), anyTime()
        )
        Mockito.verify(repository).recordSend(
            Mockito.eq(100L), eqValue(BatchEmailVerificationSendStatus.SKIPPED),
            eqValue(BatchOutcomeReasonCodes.EMAIL_VERIFICATION_POLICY_SKIP), anyTime()
        )
        Mockito.verify(repository, Mockito.never()).recordTag(Mockito.anyLong(), Mockito.anyString(), Mockito.any(), anyTime())
        Mockito.verifyNoInteractions(expertIndexWriterService, expertSearchService)
    }

    @Test
    fun `a policy skipped original becomes a pass when this run allows its state`() {
        val original = history(42L, "SKIP", "deliverable")
        Mockito.`when`(repository.findReusable(eqValue("a@b.com"), anyTime())).thenReturn(original)
        val subject = subject()

        val result = subject.verify(subject.beginExecution(8L) { false }, target(), listOf("deliverable"))

        assertEquals(VerificationResult.Passed(100L, "a@b.com"), result)
        assertEquals(0, client.requests.size)
        Mockito.verify(repository).recordReusedDecision(
            Mockito.eq(100L), Mockito.eq(42L), eqValue(BatchEmailVerificationDecision.PASS),
            Mockito.eq("deliverable"), Mockito.isNull(), eqValue(original.checkedAt!!), anyTime()
        )
    }

    @Test
    fun `a policy skip is reused in memory without a second request and without tagging`() {
        client.respond(ok("a@b.com", "risky"))
        val subject = subject()
        val context = subject.beginExecution(7L) { false }

        assertEquals(
            VerificationResult.PolicySkipped(100L),
            subject.verify(context, target(orcid = "0001", email = "a@b.com"), listOf("deliverable"))
        )
        assertEquals(
            VerificationResult.PolicySkipped(101L),
            subject.verify(context, target(orcid = "0002", email = "A@B.com"), listOf("deliverable"))
        )

        assertEquals(1, client.requests.size, "同执行同邮箱只允许一次物理请求")
        Mockito.verify(repository).recordReusedDecision(
            Mockito.eq(101L), Mockito.eq(100L), eqValue(BatchEmailVerificationDecision.SKIP),
            Mockito.eq("risky"), Mockito.isNull(), anyTime(), anyTime()
        )
        Mockito.verify(repository, Mockito.never()).recordTag(Mockito.anyLong(), Mockito.anyString(), Mockito.any(), anyTime())
    }

    @Test
    fun `a bad response never reuses its residual provider state for a decision`() {
        // 200 但邮箱回显不匹配（残留 state=undeliverable）→ 受控 ERROR，不得按残留状态跳过/打标签。
        client.respond(ok("someone-else@b.com", "undeliverable"))
        val subject = subject()

        val result = subject.verify(
            subject.beginExecution(7L) { false },
            target(email = "a@b.com", docId = DOC_ID),
            listOf("deliverable")
        )

        assertEquals(VerificationResult.ServiceFailure(100L, BatchEmailVerificationErrorCodes.BAD_RESPONSE), result)
        Mockito.verify(repository).recordDecision(
            Mockito.eq(100L), eqValue(BatchEmailVerificationDecision.ERROR), Mockito.eq("undeliverable"),
            Mockito.isNull(), eqValue(BatchEmailVerificationErrorCodes.BAD_RESPONSE), Mockito.eq(1), Mockito.any(), anyTime()
        )
        Mockito.verify(repository, Mockito.never()).recordSend(Mockito.anyLong(), Mockito.anyString(), Mockito.any(), anyTime())
        Mockito.verify(repository, Mockito.never()).recordTag(Mockito.anyLong(), Mockito.anyString(), Mockito.any(), anyTime())
        Mockito.verifyNoInteractions(expertIndexWriterService, expertSearchService)
    }

    @Test
    fun `an illegal allow list is rejected instead of widening or narrowing silently`() {
        val subject = subject()

        assertThrows(IllegalArgumentException::class.java) {
            subject.verify(subject.beginExecution(7L) { false }, target(), listOf("undeliverable"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            subject.verify(subject.beginExecution(7L) { false }, target(), listOf("Deliverable"))
        }
        assertEquals(0, client.requests.size, "非法集合不得产生任何物理请求")
        Mockito.verify(repository, Mockito.never()).insertPending(
            Mockito.anyLong(), Mockito.any(), Mockito.anyString(), Mockito.any(), Mockito.anyString(), anyTime()
        )
    }

    @Test
    fun `missing or unknown state is a controlled bad response`() {
        client.respond(EmailableHttpResponse(200, """{"email":"a@b.com","reason":"no_state"}"""))
        client.respond(ok("a@b.com", "totally_unknown"))
        val subject = subject()
        val context = subject.beginExecution(7L) { false }

        assertEquals(
            VerificationResult.ServiceFailure(100L, BatchEmailVerificationErrorCodes.BAD_RESPONSE),
            subject.verify(context, target(email = "a@b.com"))
        )
        assertEquals(
            VerificationResult.ServiceFailure(101L, BatchEmailVerificationErrorCodes.BAD_RESPONSE),
            subject.verify(context, target(email = "a@b.com"))
        )
        Mockito.verify(repository, Mockito.times(2)).recordDecision(
            Mockito.anyLong(), eqValue(BatchEmailVerificationDecision.ERROR), Mockito.any(), Mockito.any(),
            Mockito.eq(BatchEmailVerificationErrorCodes.BAD_RESPONSE), Mockito.eq(1), Mockito.any(), anyTime()
        )
    }

    @Test
    fun `a response that does not echo the requested address is an error and never a pass`() {
        client.respond(ok("someone-else@b.com", "deliverable"))
        val subject = subject()

        val result = subject.verify(subject.beginExecution(7L) { false }, target(email = "a@b.com"))

        assertEquals(
            VerificationResult.ServiceFailure(100L, BatchEmailVerificationErrorCodes.BAD_RESPONSE),
            result
        )
    }

    @Test
    fun `the verification key is the normalized address with tag and dot preserved`() {
        client.respond(ok("name+lab@example.test", "deliverable"))
        val subject = subject()

        val result = subject.verify(
            subject.beginExecution(7L) { false },
            target(email = "  Name+Lab@Example.test ")
        )

        assertEquals(VerificationResult.Passed(100L, "name+lab@example.test"), result)
        assertEquals("name+lab@example.test", client.requests.single().normalizedEmail)
    }

    // ──── I-4：服务故障分类与重试 ────

    @Test
    fun `a single 249 is retried once and the second answer decides`() {
        client.respond(EmailableHttpResponse(249, """{"message":"incomplete"}"""))
        client.respond(ok("a@b.com", "deliverable"))
        val subject = subject()
        val context = subject.beginExecution(7L) { false }

        val startedAt = System.nanoTime()
        val result = subject.verify(context, target(email = "a@b.com"))
        val elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000

        assertEquals(VerificationResult.Passed(100L, "a@b.com"), result)
        assertEquals(2, client.requests.size)
        assertTrue(
            elapsedMillis >= ExecutionVerificationContext.RETRY_DELAY_MILLIS,
            "249 重试必须间隔 ${ExecutionVerificationContext.RETRY_DELAY_MILLIS}ms，实测 ${elapsedMillis}ms"
        )
        Mockito.verify(repository).recordDecision(
            Mockito.eq(100L), eqValue(BatchEmailVerificationDecision.PASS), Mockito.eq("deliverable"),
            Mockito.isNull(), Mockito.isNull(), Mockito.eq(2), Mockito.any(), anyTime()
        )
    }

    @Test
    fun `four consecutive 249 answers are an incomplete error and never a tag`() {
        client.respond(EmailableHttpResponse(249, """{"message":"incomplete"}"""))
        client.respond(EmailableHttpResponse(249, """{"message":"incomplete"}"""))
        client.respond(EmailableHttpResponse(249, """{"message":"incomplete"}"""))
        client.respond(EmailableHttpResponse(249, """{"message":"incomplete"}"""))
        val subject = subject()

        val result = subject.verify(subject.beginExecution(7L) { false }, target(email = "a@b.com"))

        assertEquals(VerificationResult.ServiceFailure(100L, BatchEmailVerificationErrorCodes.INCOMPLETE), result)
        assertEquals(4, client.requests.size)
        Mockito.verify(repository).recordDecision(
            Mockito.eq(100L), eqValue(BatchEmailVerificationDecision.ERROR), Mockito.isNull(), Mockito.isNull(),
            Mockito.eq(BatchEmailVerificationErrorCodes.INCOMPLETE), Mockito.eq(4), Mockito.any(), anyTime()
        )
        Mockito.verify(repository, Mockito.never()).recordTag(Mockito.anyLong(), Mockito.anyString(), Mockito.any(), anyTime())
    }

    @Test
    fun `http and transport failures map to controlled codes without tagging`() {
        val cases = listOf(
            401 to BatchEmailVerificationErrorCodes.AUTH_ERROR,
            403 to BatchEmailVerificationErrorCodes.AUTH_ERROR,
            402 to BatchEmailVerificationErrorCodes.NO_CREDITS,
            429 to BatchEmailVerificationErrorCodes.RATE_LIMITED,
            500 to BatchEmailVerificationErrorCodes.SERVICE_ERROR,
            503 to BatchEmailVerificationErrorCodes.SERVICE_ERROR,
            400 to BatchEmailVerificationErrorCodes.BAD_RESPONSE
        )
        cases.forEach { (status, expected) ->
            client.respond(EmailableHttpResponse(status, """{"message":"provider says no"}"""))
            val subject = subject()
            val result = subject.verify(subject.beginExecution(7L) { false }, target(email = "a@b.com"))
            assertEquals(
                VerificationResult.ServiceFailure(100L, expected),
                result,
                "HTTP $status 必须映射为 $expected"
            )
        }
        // 网络超时与 IO 故障分别记 TIMEOUT / SERVICE_ERROR。
        client.respondWith { throw HttpTimeoutException("read timed out") }
        client.respondWith { throw IOException("connection reset") }
        val subject = subject()
        val context = subject.beginExecution(7L) { false }
        assertEquals(
            VerificationResult.ServiceFailure(100L, BatchEmailVerificationErrorCodes.TIMEOUT),
            subject.verify(context, target(email = "a@b.com"))
        )
        assertEquals(
            VerificationResult.ServiceFailure(101L, BatchEmailVerificationErrorCodes.SERVICE_ERROR),
            subject.verify(context, target(email = "a@b.com"))
        )

        // 服务故障绝不追加「邮箱异常」标签。
        Mockito.verifyNoInteractions(expertIndexWriterService)
    }

    @Test
    fun `an unparsable body is a bad response`() {
        client.respond(EmailableHttpResponse(200, "<html>not json</html>"))
        val subject = subject()

        assertEquals(
            VerificationResult.ServiceFailure(100L, BatchEmailVerificationErrorCodes.BAD_RESPONSE),
            subject.verify(subject.beginExecution(7L) { false }, target(email = "a@b.com"))
        )
    }

    // ──── I-7：复用与物理请求间隔 ────

    @Test
    fun `the same address in one execution is reused with zero extra requests and the original time`() {
        client.respond(ok("a@b.com", "deliverable", "accepted_email"))
        val subject = subject()
        val context = subject.beginExecution(7L) { false }

        val first = subject.verify(context, target(orcid = "0001", email = "a@b.com"))
        val second = subject.verify(context, target(orcid = "0002", email = "A@B.com"))

        assertEquals(VerificationResult.Passed(100L, "a@b.com"), first)
        assertEquals(VerificationResult.Passed(101L, "a@b.com"), second)
        assertEquals(1, client.requests.size, "同执行同邮箱只允许一次物理请求")

        val checkedAt = ArgumentCaptor.forClass(LocalDateTime::class.java)
        // 首次物理验证：requestCount=1；复用行：requestCount=0 且沿原结果时间。
        Mockito.verify(repository).recordDecision(
            Mockito.eq(100L), eqValue(BatchEmailVerificationDecision.PASS), Mockito.any(), Mockito.any(),
            Mockito.isNull(), Mockito.eq(1), checkedAt.capture(), anyTime()
        )
        Mockito.verify(repository).recordReusedDecision(
            Mockito.eq(101L), Mockito.eq(100L), eqValue(BatchEmailVerificationDecision.PASS),
            Mockito.any(), Mockito.any(), checkedAt.capture() ?: ANY_TIME, anyTime()
        )
        assertEquals(checkedAt.allValues[0], checkedAt.allValues[1])
    }

    @Test
    fun `a new execution reuses the same address within a year`() {
        client.respond(ok("a@b.com", "deliverable"))
        client.respond(ok("a@b.com", "deliverable"))
        val subject = subject()

        subject.verify(subject.beginExecution(7L) { false }, target(email = "a@b.com"))
        val original = history(100L)
        Mockito.`when`(repository.findReusable(eqValue("a@b.com"), anyTime())).thenReturn(original)
        // 新服务实例模拟进程重启；只有数据库历史可用于命中。
        val restarted = subject()
        nextRowId = 200L
        restarted.verify(restarted.beginExecution(8L) { false }, target(orcid = "another-expert", email = " A@B.COM "))

        assertEquals(1, client.requests.size, "跨执行应复用一年内的验证结果")
        Mockito.verify(repository).recordReusedDecision(Mockito.eq(200L), Mockito.eq(100L), eqValue("PASS"),
            Mockito.eq("deliverable"), Mockito.isNull(), eqValue(original.checkedAt!!), anyTime())
    }

    @Test
    fun `service errors are never reused inside one execution`() {
        client.respond(EmailableHttpResponse(500, """{"message":"boom"}"""))
        client.respond(ok("a@b.com", "deliverable"))
        val subject = subject()
        val context = subject.beginExecution(7L) { false }

        val first = subject.verify(context, target(orcid = "0001", email = "a@b.com"))
        val second = subject.verify(context, target(orcid = "0002", email = "a@b.com"))

        assertEquals(VerificationResult.ServiceFailure(100L, BatchEmailVerificationErrorCodes.SERVICE_ERROR), first)
        assertEquals(VerificationResult.Passed(101L, "a@b.com"), second)
        assertEquals(2, client.requests.size)
    }

    @Test
    fun `adjacent physical requests are spaced by at least one hundred milliseconds`() {
        client.respond(ok("a@b.com", "deliverable"))
        client.respond(ok("c@b.com", "deliverable"))
        val subject = subject()
        val context = subject.beginExecution(7L) { false }

        subject.verify(context, target(email = "a@b.com"))
        subject.verify(context, target(email = "c@b.com"))

        val gapMillis = (client.requestStartedAtNanos[1] - client.requestStartedAtNanos[0]) / 1_000_000
        assertTrue(
            gapMillis >= ExecutionVerificationContext.MIN_REQUEST_SPACING_MILLIS - 10,
            "相邻物理请求必须间隔 ≥${ExecutionVerificationContext.MIN_REQUEST_SPACING_MILLIS}ms，实测 ${gapMillis}ms"
        )
    }

    @Test
    fun `cancellation during verification returns cancelled without a physical request`() {
        val subject = subject()
        val context = subject.beginExecution(7L) { true }

        val result = subject.verify(context, target(email = "a@b.com"))

        assertEquals(VerificationResult.Cancelled(100L), result)
        assertEquals(0, client.requests.size)
        Mockito.verify(repository, Mockito.never()).recordDecision(
            Mockito.anyLong(), Mockito.anyString(), Mockito.any(), Mockito.any(), Mockito.any(),
            Mockito.anyInt(), Mockito.any(), anyTime()
        )
    }

    @Test
    fun `historical rejection tags the current expert without copying old send status`() {
        val original = history(42L, "SKIP", "undeliverable")
        Mockito.`when`(repository.findReusable(eqValue("a@b.com"), anyTime())).thenReturn(original)
        stubMatchingCandidateCopy(orcidId = "new-expert")
        val subject = subject()
        assertEquals(VerificationResult.Rejected(100L, "APPLIED"),
            subject.verify(subject.beginExecution(8L) { false }, target(orcid = "new-expert", docId = DOC_ID)))
        assertEquals(0, client.requests.size)
        Mockito.verify(repository).recordSend(Mockito.eq(100L), eqValue("SKIPPED"),
            eqValue(BatchOutcomeReasonCodes.EMAIL_VERIFICATION_REJECTED), anyTime())
        Mockito.verify(expertIndexWriterService).addTag(DOC_ID, "邮箱异常", ExpertIndexLevel.CANDIDATE)
        Mockito.verify(repository).recordReusedDecision(Mockito.eq(100L), Mockito.eq(42L), eqValue("SKIP"),
            Mockito.eq("undeliverable"), Mockito.isNull(), eqValue(original.checkedAt!!), anyTime())
    }

    @Test
    fun `database and memory reuse keep the original id without chaining or extending time`() {
        val original = history(42L)
        Mockito.`when`(repository.findReusable(eqValue("a@b.com"), anyTime())).thenReturn(original)
        val subject = subject()
        val context = subject.beginExecution(8L) { false }
        subject.verify(context, target(orcid = "first"))
        subject.verify(context, target(orcid = "second"))
        Mockito.verify(repository, Mockito.times(1)).findReusable(eqValue("a@b.com"), anyTime())
        for (rowId in listOf(100L, 101L)) {
            Mockito.verify(repository).recordReusedDecision(Mockito.eq(rowId), Mockito.eq(42L), eqValue("PASS"),
                Mockito.eq("deliverable"), Mockito.isNull(), eqValue(original.checkedAt!!), anyTime())
        }
        assertEquals(0, client.requests.size)
    }

    @Test
    fun `historical lookup failure stops instead of paying for a new request`() {
        Mockito.`when`(repository.findReusable(Mockito.anyString(), anyTime())).thenThrow(IllegalStateException("db down"))
        val subject = subject()
        assertThrows(EmailVerificationAuditException::class.java) {
            subject.verify(subject.beginExecution(8L) { false }, target())
        }
        assertEquals(0, client.requests.size)
    }

    @Test
    fun `historical reuse audit failure does not fall back to the provider`() {
        Mockito.`when`(repository.findReusable(Mockito.anyString(), anyTime())).thenReturn(history(42L))
        Mockito.`when`(repository.recordReusedDecision(Mockito.anyLong(), Mockito.anyLong(), Mockito.anyString(),
            Mockito.any(), Mockito.any(), anyTime(), anyTime())).thenReturn(0)
        val subject = subject()
        assertThrows(EmailVerificationAuditException::class.java) {
            subject.verify(subject.beginExecution(8L) { false }, target())
        }
        assertEquals(0, client.requests.size)
    }

    private fun history(id: Long, decision: String = "PASS", state: String = "deliverable"): BatchEmailVerificationRow {
        val checked = LocalDateTime.now(java.time.ZoneId.of("Asia/Shanghai")).minusDays(100)
        return BatchEmailVerificationRow(id, 1L, "old-doc", "old-orcid", "Old", "a@b.com", decision,
            state, null, null, 1, checked, "SENT", null, "NOT_REQUIRED", null, checked, checked)
    }

    // ──── I-5：标签规则 ────

    @Test
    fun `a missing real document id fails the tag and never falls back to the orcid`() {
        client.respond(ok("a@b.com", "undeliverable"))
        val subject = subject()

        val result = subject.verify(subject.beginExecution(7L) { false }, target(email = "a@b.com", docId = null))

        assertEquals(VerificationResult.Rejected(100L, BatchEmailVerificationTagStatus.FAILED), result)
        Mockito.verify(repository).recordTag(
            Mockito.eq(100L), eqValue(BatchEmailVerificationTagStatus.FAILED), Mockito.eq("MISSING_DOC_ID"), anyTime()
        )
        Mockito.verifyNoInteractions(expertIndexWriterService)
        Mockito.verifyNoInteractions(expertSearchService)
    }

    @Test
    fun `only copies with matching real id orcid and current email are tagged`() {
        client.respond(ok("a@b.com", "undeliverable"))
        Mockito.`when`(expertSearchService.findByDocumentIds(ExpertIndexLevel.RAW, listOf(DOC_ID)))
            .thenReturn(listOf(document(orcidId = "0001", email = "a@b.com")))
        // 候选层邮箱已变 → 不写；应用层不存在 → 不创建。
        Mockito.`when`(expertSearchService.findByDocumentIds(ExpertIndexLevel.CANDIDATE, listOf(DOC_ID)))
            .thenReturn(listOf(document(orcidId = "0001", email = "changed@b.com")))
        Mockito.`when`(expertSearchService.findByDocumentIds(ExpertIndexLevel.APPLICATION, listOf(DOC_ID)))
            .thenReturn(emptyList())
        Mockito.`when`(
            expertIndexWriterService.addTag(DOC_ID, BatchEmailVerificationService.EMAIL_ABNORMAL_TAG, ExpertIndexLevel.RAW)
        ).thenReturn(true)
        val subject = subject()

        val result = subject.verify(subject.beginExecution(7L) { false }, target(email = "a@b.com", docId = DOC_ID))

        assertEquals(VerificationResult.Rejected(100L, BatchEmailVerificationTagStatus.APPLIED), result)
        Mockito.verify(expertIndexWriterService).addTag(
            eqValue(DOC_ID), eqValue(BatchEmailVerificationService.EMAIL_ABNORMAL_TAG), eqValue(ExpertIndexLevel.RAW)
        )
        Mockito.verify(expertIndexWriterService, Mockito.never()).addTag(
            Mockito.anyString(), Mockito.anyString(), eqValue(ExpertIndexLevel.CANDIDATE)
        )
        Mockito.verify(expertIndexWriterService, Mockito.never()).addTag(
            Mockito.anyString(), Mockito.anyString(), eqValue(ExpertIndexLevel.APPLICATION)
        )
    }

    @Test
    fun `a false write result is a failed tag while the address stays rejected`() {
        client.respond(ok("a@b.com", "undeliverable"))
        stubMatchingCandidateCopy()
        Mockito.`when`(
            expertIndexWriterService.addTag(DOC_ID, BatchEmailVerificationService.EMAIL_ABNORMAL_TAG, ExpertIndexLevel.CANDIDATE)
        ).thenReturn(false)
        val subject = subject()

        val result = subject.verify(subject.beginExecution(7L) { false }, target(email = "a@b.com", docId = DOC_ID))

        assertEquals(VerificationResult.Rejected(100L, BatchEmailVerificationTagStatus.FAILED), result)
        Mockito.verify(repository).recordTag(
            Mockito.eq(100L), eqValue(BatchEmailVerificationTagStatus.FAILED), Mockito.eq("ES_WRITE_FAILED:CANDIDATE"), anyTime()
        )
    }

    @Test
    fun `an es read failure is a failed tag while the address stays rejected`() {
        client.respond(ok("a@b.com", "undeliverable"))
        Mockito.`when`(expertSearchService.findByDocumentIds(eqValue(ExpertIndexLevel.RAW), anyValue(emptyList<String>())))
            .thenThrow(IllegalStateException("es down"))
        val subject = subject()

        val result = subject.verify(subject.beginExecution(7L) { false }, target(email = "a@b.com", docId = DOC_ID))

        assertEquals(VerificationResult.Rejected(100L, BatchEmailVerificationTagStatus.FAILED), result)
        val tagError = ArgumentCaptor.forClass(String::class.java)
        Mockito.verify(repository).recordTag(
            Mockito.eq(100L), eqValue(BatchEmailVerificationTagStatus.FAILED), tagError.capture(), anyTime()
        )
        assertTrue(tagError.value.startsWith("ES_READ_FAILED:"), "实际 tag_error=${tagError.value}")
    }

    @Test
    fun `no existing copy at all is a failed tag`() {
        client.respond(ok("a@b.com", "undeliverable"))
        val subject = subject()

        val result = subject.verify(subject.beginExecution(7L) { false }, target(email = "a@b.com", docId = DOC_ID))

        assertEquals(VerificationResult.Rejected(100L, BatchEmailVerificationTagStatus.FAILED), result)
        Mockito.verify(repository).recordTag(
            Mockito.eq(100L), eqValue(BatchEmailVerificationTagStatus.FAILED), Mockito.eq("NO_MATCHING_DOC"), anyTime()
        )
        Mockito.verifyNoInteractions(expertIndexWriterService)
    }

    // ──── I-6：审计边界 ────

    @Test
    fun `a failing pending insert stops before any physical request`() {
        Mockito.`when`(
            repository.insertPending(Mockito.anyLong(), Mockito.any(), Mockito.anyString(), Mockito.any(), Mockito.anyString(), anyTime())
        ).thenThrow(IllegalStateException("db down"))
        val subject = subject()

        val failure = assertThrows(EmailVerificationAuditException::class.java) {
            subject.verify(subject.beginExecution(7L) { false }, target(email = "a@b.com"))
        }

        assertTrue(failure.message.orEmpty().contains("插入验证明细"))
        assertEquals(0, client.requests.size, "审计不可写时绝不允许调用验证接口")
    }

    @Test
    fun `a decision write that affects no row is an audit failure`() {
        client.respond(ok("a@b.com", "deliverable"))
        Mockito.`when`(
            repository.recordDecision(Mockito.anyLong(), Mockito.anyString(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.anyInt(), Mockito.any(), anyTime())
        ).thenReturn(0)
        val subject = subject()

        assertThrows(EmailVerificationAuditException::class.java) {
            subject.verify(subject.beginExecution(7L) { false }, target(email = "a@b.com"))
        }
    }

    @Test
    fun `record send requires exactly one affected row and mark sending reports the reservation`() {
        val subject = subject()

        subject.recordSend(100L, BatchEmailVerificationSendStatus.SENT, null)
        assertTrue(subject.markSending(100L))

        Mockito.`when`(repository.recordSend(Mockito.anyLong(), Mockito.anyString(), Mockito.any(), anyTime())).thenReturn(0)
        assertThrows(EmailVerificationAuditException::class.java) {
            subject.recordSend(100L, BatchEmailVerificationSendStatus.SENT, null)
        }
        Mockito.`when`(repository.markSending(Mockito.anyLong(), anyTime())).thenReturn(false)
        assertFalse(subject.markSending(100L))
    }

    // ──── I-8：密钥与目标地址安全 ────

    @Test
    fun `a missing or test key is rejected before any request`() {
        val missing = subject(apiKey = "   ")
        val testKey = subject(apiKey = "test_abc123")

        assertThrows(IllegalArgumentException::class.java) { missing.requireConfiguredApiKey() }
        assertThrows(IllegalArgumentException::class.java) { testKey.requireConfiguredApiKey() }
        subject(apiKey = "live_secret").requireConfiguredApiKey()
        assertEquals(0, client.requests.size)
    }

    @Test
    fun `the api key only travels as a bearer header and never inside the target address`() {
        val key = "live_secret_key_value"
        client.respond(ok("a@b.com", "deliverable"))
        val subject = subject(apiKey = key)

        subject.verify(subject.beginExecution(7L) { false }, target(email = "a@b.com"))

        val request = client.requests.single()
        assertEquals(key, request.apiKey)
        assertFalse(request.normalizedEmail.contains(key))
        val uri = EmailableRequestFactory.verifyUri(request.normalizedEmail).toString()
        assertFalse(uri.contains(key), "密钥不得进入 URL：$uri")
        assertEquals("Bearer $key", EmailableRequestFactory.authorizationHeader(key))
        assertTrue(uri.startsWith("${EmailableRequestFactory.BASE_URL}${EmailableRequestFactory.VERIFY_PATH}?email="))
        assertTrue(uri.contains("smtp=true") && uri.contains("accept_all=false") && uri.contains("timeout=10"))
        val acceptAllUri = EmailableRequestFactory.verifyUri(request.normalizedEmail, acceptAll = true, timeoutSeconds = 8).toString()
        assertTrue(acceptAllUri.contains("smtp=true") && acceptAllUri.contains("accept_all=true") && acceptAllUri.contains("timeout=8"))
        // `+` 必须百分号编码，不能被解释成空格。
        assertEquals("name%2Blab%40example.test", EmailableRequestFactory.percentEncode("name+lab@example.test"))
    }

    // ──── 第一期优化：accept_all 配置、跨执行冷却、同域熔断、249 延迟复查队列 ────

    @Test
    fun `accept_all and timeout settings propagate to outbound verify request`() {
        client.respond(ok("a@b.com", "deliverable"))
        val subject = subject(properties = EmailVerificationProperties(acceptAll = true, timeoutSeconds = 7))

        val result = subject.verify(subject.beginExecution(7L) { false }, target(email = "a@b.com"))

        assertEquals(VerificationResult.Passed(100L, "a@b.com"), result)
        val request = client.requests.single()
        assertTrue(request.acceptAll)
        assertEquals(7, request.timeoutSeconds)
    }

    @Test
    fun `recently incomplete email is skipped via cooldown without physical provider request`() {
        Mockito.`when`(repository.isInDeferredCooldown(eqValue("slow@astrin.uz"), anyTime(), anyTime()))
            .thenReturn(true)
        val subject = subject(properties = EmailVerificationProperties(incompleteCooldownHours = 24L))
        val context = subject.beginExecution(7L) { false }

        val first = subject.verify(context, target(orcid = "0001", email = "slow@astrin.uz"))
        val second = subject.verify(context, target(orcid = "0002", email = "slow@astrin.uz"))

        assertEquals(VerificationResult.ServiceFailure(100L, BatchEmailVerificationErrorCodes.COOLDOWN), first)
        assertEquals(VerificationResult.ServiceFailure(101L, BatchEmailVerificationErrorCodes.COOLDOWN), second)
        assertEquals(0, client.requests.size)
        // 第二次命中执行内冷却缓存，不重复查库。
        Mockito.verify(repository, Mockito.times(1))
            .isInDeferredCooldown(eqValue("slow@astrin.uz"), anyTime(), anyTime())
        Mockito.verify(repository).recordDecision(
            Mockito.eq(100L), eqValue(BatchEmailVerificationDecision.ERROR), Mockito.isNull(), Mockito.isNull(),
            Mockito.eq(BatchEmailVerificationErrorCodes.COOLDOWN), Mockito.eq(0), Mockito.any(), anyTime()
        )
        assertEquals(2, context.snapshotStats().cooldownSkips)
    }

    @Test
    fun `non-public domain circuit opens after threshold incomplete failures while public domains stay exempt`() {
        val props = EmailVerificationProperties(
            domainFailureCircuitThreshold = 2,
            maxAttemptsPerEmail = 1,
            syncRetryDelaysMs = listOf(0L)
        )
        client.respond(
            EmailableHttpResponse(249, """{"message":"incomplete"}"""),
            EmailableHttpResponse(249, """{"message":"incomplete"}"""),
            EmailableHttpResponse(249, """{"message":"incomplete"}"""),
            EmailableHttpResponse(249, """{"message":"incomplete"}"""),
            ok("u3@gmail.com", "deliverable")
        )
        val subject = subject(properties = props)
        val context = subject.beginExecution(7L) { false }

        // 机构域名 astrin.uz 连续 2 次失败后熔断，第 3 个同域邮箱零请求直接暂缓。
        assertEquals(
            VerificationResult.ServiceFailure(100L, BatchEmailVerificationErrorCodes.INCOMPLETE),
            subject.verify(context, target(orcid = "0001", email = "a@astrin.uz"))
        )
        assertEquals(
            VerificationResult.ServiceFailure(101L, BatchEmailVerificationErrorCodes.INCOMPLETE),
            subject.verify(context, target(orcid = "0002", email = "b@astrin.uz"))
        )
        assertEquals(
            VerificationResult.ServiceFailure(102L, BatchEmailVerificationErrorCodes.DOMAIN_DEFERRED),
            subject.verify(context, target(orcid = "0003", email = "c@astrin.uz"))
        )
        assertEquals(2, client.requests.size)
        assertEquals(1, context.snapshotStats().domainCircuitSkips)

        // 公共大邮局 gmail.com 不进入域熔断，第 3 个依然正常发出请求。
        assertEquals(
            VerificationResult.ServiceFailure(103L, BatchEmailVerificationErrorCodes.INCOMPLETE),
            subject.verify(context, target(orcid = "0004", email = "u1@gmail.com"))
        )
        assertEquals(
            VerificationResult.ServiceFailure(104L, BatchEmailVerificationErrorCodes.INCOMPLETE),
            subject.verify(context, target(orcid = "0005", email = "u2@gmail.com"))
        )
        assertEquals(
            VerificationResult.Passed(105L, "u3@gmail.com"),
            subject.verify(context, target(orcid = "0006", email = "u3@gmail.com"))
        )
        assertEquals(5, client.requests.size)
    }

    @Test
    fun `deferred reverify keeps DB pending on first 249 and resolves cleanly on follow-up poll`() {
        client.respond(
            EmailableHttpResponse(249, """{"message":"incomplete"}"""),
            ok("slow@astrin.uz", "deliverable")
        )
        val subject = subject(
            properties = EmailVerificationProperties(
                deferredReverifyEnabled = true,
                deferredReverifyDelayMs = 10L,
                deferredReverifyWindowMs = 60_000L,
                maxAttemptsPerEmail = 4
            )
        )
        val context = subject.beginExecution(7L) { false }.apply { enableDeferredReverifySupport() }

        val first = subject.verify(context, target(orcid = "0001", email = "slow@astrin.uz"))
        assertTrue(first is VerificationResult.DeferredPoll, "first 249 should defer instead of blocking")
        val deferred = first as VerificationResult.DeferredPoll
        assertEquals(100L, deferred.rowId)
        assertEquals(1, deferred.attempt)
        assertEquals(1, client.requests.size)
        // DB 行仍在 PENDING，尚未写最终决定。
        Mockito.verify(repository, Mockito.never()).recordDecision(
            Mockito.anyLong(), Mockito.anyString(), Mockito.any(), Mockito.any(),
            Mockito.any(), Mockito.anyInt(), Mockito.any(), anyTime()
        )

        val second = subject.reverifyDeferred(context, deferred)
        assertEquals(VerificationResult.Passed(100L, "slow@astrin.uz"), second)
        assertEquals(2, client.requests.size)
        Mockito.verify(repository).recordDecision(
            Mockito.eq(100L), eqValue(BatchEmailVerificationDecision.PASS), Mockito.eq("deliverable"),
            Mockito.isNull(), Mockito.isNull(), Mockito.eq(2), Mockito.any(), anyTime()
        )
        assertEquals(1, context.snapshotStats().deferredEnqueued)
        assertEquals(1, context.snapshotStats().deferredResolved)
        assertEquals(0, context.snapshotStats().deferredExhausted)
    }

    @Test
    fun `deferred reverify exhausts at max attempts and finalizeDeferredIncomplete settles pending rows`() {
        client.respond(
            EmailableHttpResponse(249, """{"message":"incomplete"}"""),
            EmailableHttpResponse(249, """{"message":"incomplete"}"""),
            EmailableHttpResponse(249, """{"message":"incomplete"}""")
        )
        val subject = subject(
            properties = EmailVerificationProperties(
                deferredReverifyEnabled = true,
                deferredReverifyDelayMs = 0L,
                deferredReverifyWindowMs = 60_000L,
                maxAttemptsPerEmail = 2
            )
        )
        val context = subject.beginExecution(7L) { false }.apply { enableDeferredReverifySupport() }

        val d1 = subject.verify(context, target(orcid = "0001", email = "a@astrin.uz")) as VerificationResult.DeferredPoll
        val final1 = subject.reverifyDeferred(context, d1)
        assertEquals(VerificationResult.ServiceFailure(100L, BatchEmailVerificationErrorCodes.INCOMPLETE), final1)
        Mockito.verify(repository).recordDecision(
            Mockito.eq(100L), eqValue(BatchEmailVerificationDecision.ERROR), Mockito.isNull(), Mockito.isNull(),
            Mockito.eq(BatchEmailVerificationErrorCodes.INCOMPLETE), Mockito.eq(2), Mockito.any(), anyTime()
        )

        val d2 = subject.verify(context, target(orcid = "0002", email = "b@astrin.uz")) as VerificationResult.DeferredPoll
        subject.finalizeDeferredIncomplete(context, d2)
        Mockito.verify(repository).recordDecision(
            Mockito.eq(101L), eqValue(BatchEmailVerificationDecision.ERROR), Mockito.isNull(), Mockito.isNull(),
            Mockito.eq(BatchEmailVerificationErrorCodes.INCOMPLETE), Mockito.eq(1), Mockito.any(), anyTime()
        )
        Mockito.verify(repository).recordSend(
            Mockito.eq(101L), eqValue(BatchEmailVerificationSendStatus.SKIPPED),
            Mockito.eq(BatchOutcomeReasonCodes.EMAIL_VERIFICATION_DEFERRED), anyTime()
        )
    }

    @Test
    fun `the normalized key is exposed for the smtp recipient assertion`() {
        assertEquals("a@b.com", normalizeVerificationEmail(" A@B.com "))
        assertEquals("", normalizeVerificationEmail(null))
        assertEquals("", normalizeVerificationEmail("   "))
    }

    // ──── 夹具 ────

    @Suppress("UNCHECKED_CAST")
    private fun <T> listCaptor(): ArgumentCaptor<List<T>> =
        ArgumentCaptor.forClass(List::class.java) as ArgumentCaptor<List<T>>

    private fun <T> captureValue(captor: ArgumentCaptor<T>, defaultValue: T): T =
        captor.capture() ?: defaultValue

    /** 每个用例重置行 id 序列，让断言里的明细 id 稳定可读。 */
    private fun subject(
        apiKey: String = LIVE_KEY,
        properties: EmailVerificationProperties = EmailVerificationProperties()
    ): BatchEmailVerificationService {
        nextRowId = 100L
        return BatchEmailVerificationService(
            expertSearchService,
            expertIndexWriterService,
            repository,
            client,
            apiKey,
            properties
        )
    }

    private fun target(
        orcid: String = "0001",
        email: String = "a@b.com",
        docId: String? = null
    ) = EmailVerificationTarget(
        expertDocId = docId,
        orcidId = orcid,
        expertName = "Given Family",
        email = email
    )

    private fun document(orcidId: String, email: String, docId: String = DOC_ID): ExpertProfile = ExpertProfile(
        esDocId = docId,
        orcidId = orcidId,
        email = email,
        givenNames = "Given",
        familyNames = "Family",
        country = "China",
        keyword = "keyword",
        employment = "University"
    )

    private fun stubMatchingCandidateCopy(
        docId: String = DOC_ID,
        orcidId: String = "0001",
        email: String = "a@b.com"
    ) {
        Mockito.`when`(expertSearchService.findByDocumentIds(ExpertIndexLevel.CANDIDATE, listOf(docId)))
            .thenReturn(listOf(document(orcidId = orcidId, email = email, docId = docId)))
        Mockito.`when`(
            expertIndexWriterService.addTag(docId, BatchEmailVerificationService.EMAIL_ABNORMAL_TAG, ExpertIndexLevel.CANDIDATE)
        ).thenReturn(true)
    }

    private fun ok(email: String, state: String, reason: String? = null): EmailableHttpResponse {
        val body = buildString {
            append("{\"email\":\"").append(email).append("\",\"state\":\"").append(state).append("\"")
            reason?.let { append(",\"reason\":\"").append(it).append("\"") }
            append("}")
        }
        return EmailableHttpResponse(200, body)
    }

    private class FakeVerifyClient : EmailableVerifyClient {
        val requests = mutableListOf<EmailableVerifyRequest>()
        val requestStartedAtNanos = mutableListOf<Long>()
        private val script = ArrayDeque<() -> EmailableHttpResponse>()

        fun respond(vararg responses: EmailableHttpResponse) {
            responses.forEach { response -> script.addLast { response } }
        }

        fun respondWith(block: () -> EmailableHttpResponse) {
            script.addLast(block)
        }

        override fun postVerify(request: EmailableVerifyRequest): EmailableHttpResponse {
            requests += request
            requestStartedAtNanos += System.nanoTime()
            check(script.isNotEmpty()) { "unexpected physical request #${requests.size}" }
            return script.removeFirst().invoke()
        }
    }

    private companion object {
        const val LIVE_KEY = "live_secret"
        const val DOC_ID = "doc-real-1"
        val ANY_TIME: LocalDateTime = LocalDateTime.of(2026, 1, 1, 0, 0)
    }
}
