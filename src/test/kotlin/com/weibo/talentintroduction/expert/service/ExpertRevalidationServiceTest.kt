package com.weibo.talentintroduction.expert.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.weibo.talentintroduction.campaign.domain.ExpertContact
import com.weibo.talentintroduction.campaign.repository.ExpertContactRepository
import com.weibo.talentintroduction.campaign.repository.ExpertEmailAliasRepository
import com.weibo.talentintroduction.config.AcademicFilterProperties
import com.weibo.talentintroduction.config.CandidateFilterProperties
import com.weibo.talentintroduction.config.ExpertClassificationProperties
import com.weibo.talentintroduction.discovery.domain.AdmissionConfigSnapshot
import com.weibo.talentintroduction.discovery.domain.AdmissionReason
import com.weibo.talentintroduction.discovery.domain.AutomaticAdmissionResult
import com.weibo.talentintroduction.discovery.domain.DiscoveryAdmissionStatus
import com.weibo.talentintroduction.discovery.domain.VerificationItem
import com.weibo.talentintroduction.discovery.domain.VerificationMode
import com.weibo.talentintroduction.discovery.domain.VerificationProjection
import com.weibo.talentintroduction.discovery.domain.VerificationQualification
import com.weibo.talentintroduction.discovery.domain.VerificationRoute
import com.weibo.talentintroduction.discovery.domain.VerificationState
import com.weibo.talentintroduction.discovery.service.DiscoveryAdmissionPolicy
import com.weibo.talentintroduction.discovery.service.DiscoveryReviewAdmissionOutcome
import com.weibo.talentintroduction.discovery.service.DiscoveryReviewCandidateSync
import com.weibo.talentintroduction.discovery.service.DiscoveryReviewResolvedAdmission
import com.weibo.talentintroduction.discovery.service.DiscoveryReviewService
import com.weibo.talentintroduction.discovery.service.DiscoveryVerificationAdmissionGate
import com.weibo.talentintroduction.discovery.service.VerificationAdmissionContext
import com.weibo.talentintroduction.expert.domain.DiscoveryIdentity
import com.weibo.talentintroduction.expert.domain.ExpertClassification
import com.weibo.talentintroduction.expert.domain.ExpertDisciplineProfile
import com.weibo.talentintroduction.expert.domain.ExpertIndexLevel
import com.weibo.talentintroduction.expert.domain.ExpertProfile
import com.weibo.talentintroduction.expert.domain.ExpertType
import com.weibo.talentintroduction.expert.domain.EmailValidationResult
import com.weibo.talentintroduction.expert.domain.PromotionScanResult
import com.weibo.talentintroduction.expert.domain.PromotionScanStats
import com.weibo.talentintroduction.expert.domain.RevalidationResult
import com.weibo.talentintroduction.expert.domain.RevalidationStats
import com.weibo.talentintroduction.task.service.TaskProgressStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.*
import org.mockito.ArgumentCaptor
import org.mockito.Mockito.*
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

class ExpertRevalidationServiceTest {

    @Test
    fun `RevalidationResult includes demotionFailed in failureCount`() {
        val stats = RevalidationStats(total = 10, passed = 5, demoted = 2, demotionFailed = 1)
        val result = RevalidationResult(stats)
        assertEquals(5, result.taskSuccessCount)
        assertEquals(3, result.taskFailureCount) // demoted + demotionFailed
    }

    @Test
    fun `PromotionScanResult includes existenceCheckFailed in failureCount`() {
        val stats = PromotionScanStats(
            total = 20, promoted = 5, filtered = 10,
            emailRejected = 2, promotionFailed = 1, existenceCheckFailed = 1
        )
        val result = PromotionScanResult(stats)
        assertEquals(5, result.taskSuccessCount)
        assertEquals(14, result.taskFailureCount) // filtered + emailRejected + promotionFailed + existenceCheckFailed
    }

    @Test
    fun `RevalidationStats tracks demotion reasons`() {
        val stats = RevalidationStats()
        stats.demotionReasons.merge("INVALID_EMAIL_FORMAT", 1) { a, b -> a + b }
        stats.demotionReasons.merge("CHINESE_NATIONALITY", 1) { a, b -> a + b }
        stats.demotionReasons.merge("INVALID_EMAIL_FORMAT", 1) { a, b -> a + b }
        assertEquals(2, stats.demotionReasons["INVALID_EMAIL_FORMAT"])
        assertEquals(1, stats.demotionReasons["CHINESE_NATIONALITY"])
    }

    @Test
    fun `RevalidationResult zero total has SUCCESS final status`() {
        val result = RevalidationResult(RevalidationStats(total = 0))
        assertEquals("SUCCESS", result.taskFinalStatus)
    }

    @Test
    fun `PromotionScanResult with all failures has FAILED status`() {
        val stats = PromotionScanStats(
            total = 10, promoted = 0, filtered = 8, emailRejected = 2
        )
        val result = PromotionScanResult(stats)
        assertEquals(0, result.taskSuccessCount)
        assertEquals(10, result.taskFailureCount)
        assertEquals("FAILED", result.taskFinalStatus)
    }

    @Test
    fun `RevalidationResult all success returns SUCCESS`() {
        val stats = RevalidationStats(total = 5, passed = 5, demoted = 0, demotionFailed = 0)
        val result = RevalidationResult(stats)
        assertEquals("SUCCESS", result.taskFinalStatus)
    }

    @Test
    fun `RevalidationResult all failure returns FAILED`() {
        val stats = RevalidationStats(total = 10, passed = 0, demoted = 8, demotionFailed = 2)
        val result = RevalidationResult(stats)
        assertEquals("FAILED", result.taskFinalStatus)
    }

    @Test
    fun `RevalidationResult partial success returns PARTIAL_SUCCESS`() {
        val stats = RevalidationStats(total = 10, passed = 5, demoted = 3, demotionFailed = 2)
        val result = RevalidationResult(stats)
        assertEquals("PARTIAL_SUCCESS", result.taskFinalStatus)
    }

    @Test
    fun `PromotionScanResult all success returns SUCCESS`() {
        val stats = PromotionScanStats(total = 5, promoted = 5)
        val result = PromotionScanResult(stats)
        assertEquals("SUCCESS", result.taskFinalStatus)
    }

    @Test
    fun `PromotionScanResult partial success returns PARTIAL_SUCCESS`() {
        val stats = PromotionScanStats(
            total = 10, promoted = 3, filtered = 5, emailRejected = 1, promotionFailed = 1
        )
        val result = PromotionScanResult(stats)
        assertEquals("PARTIAL_SUCCESS", result.taskFinalStatus)
    }

    // ── 子计划 03：快速晋升分类门禁（I3-1 ~ I3-6）──

    private val searchService = mock(ExpertSearchService::class.java)
    private val writerService = mock(ExpertIndexWriterService::class.java)
    private val emailValidationService = mock(EmailValidationService::class.java)
    private val filterService = mock(EligibilityFilterService::class.java).also {
        `when`(it.getCandidateFilter()).thenReturn(CandidateFilterProperties())
        `when`(it.getAcademicFilter()).thenReturn(AcademicFilterProperties())
    }
    private val eligibilityService = CandidateEligibilityService(filterService, emailValidationService)
    private val progressStore = mock(TaskProgressStore::class.java)
    private val classificationService = mock(ExpertClassificationService::class.java)

    private fun validExpert(orcidId: String, email: String, country: String = "GB", esDocId: String? = null): ExpertProfile =
        ExpertProfile(
            esDocId = esDocId, orcidId = orcidId, email = email, givenNames = "Test", familyNames = "User",
            country = country, keyword = null, employment = null
        )

    private fun classification(type: ExpertType): ExpertClassification =
        ExpertClassification(
            type = type,
            productionScore = 0,
            researchScore = 0,
            positiveEvidence = emptyList(),
            negativeEvidence = emptyList(),
            version = "rnd-v2-2026",
            sourceFingerprint = "fp-0001",
            classifiedAt = LocalDateTime.of(2026, 1, 1, 0, 0)
        )

    private fun serviceWith(
        classificationService: ExpertClassificationService = this.classificationService,
        gateEnabled: Boolean = false
    ): ExpertRevalidationService = ExpertRevalidationService(
        searchService, eligibilityService, emailValidationService, writerService, progressStore, filterService,
        classificationService, ExpertClassificationProperties(promotionGateEnabled = gateEnabled)
    )

    private fun <T> eqValue(value: T): T = eq(value) ?: value

    private fun anyProfile(): ExpertProfile =
        org.mockito.ArgumentMatchers.any(ExpertProfile::class.java) ?: validExpert("DOC", "researcher@example.org")

    private fun anyEligibility(): com.weibo.talentintroduction.expert.domain.EligibilityResult =
        org.mockito.ArgumentMatchers.any(com.weibo.talentintroduction.expert.domain.EligibilityResult::class.java)
            ?: com.weibo.talentintroduction.expert.domain.EligibilityResult.pass()

    private fun anyClassification(): com.weibo.talentintroduction.expert.domain.ExpertClassification =
        org.mockito.ArgumentMatchers.any(com.weibo.talentintroduction.expert.domain.ExpertClassification::class.java)
            ?: ExpertClassificationService().classify(validExpert("DOC", "researcher@example.org"))

    private fun anySnapshot(): ExpertIndexWriterService.DiscoverySnapshot =
        org.mockito.ArgumentMatchers.any(ExpertIndexWriterService.DiscoverySnapshot::class.java)
            ?: ExpertIndexWriterService.DiscoverySnapshot(emptyMap(), 0, 0)

    private fun anyReasons(): List<String> =
        org.mockito.ArgumentMatchers.anyList<String>() ?: emptyList()

    private fun anyMap(): Map<String, Any?> =
        org.mockito.ArgumentMatchers.anyMap<String, Any?>() ?: emptyMap()

    private fun <T> captureValue(captor: ArgumentCaptor<T>, defaultValue: T): T = captor.capture() ?: defaultValue

    private fun stubPromotionPath(expert: ExpertProfile) {
        `when`(writerService.documentExistsInIndex(ExpertIndexLevel.CANDIDATE, expert.orcidId)).thenReturn(false)
        `when`(writerService.readRawDocument(expert.orcidId)).thenReturn(
            mapOf("orcidId" to expert.orcidId, "email" to expert.email.orEmpty())
        )
        `when`(emailValidationService.validate(expert.email.orEmpty()))
            .thenReturn(EmailValidationResult(2, true))
        ScrollExpertsMockHelper.stubWriteCandidateDocument(writerService, true)
    }

    @Test
    fun `gate on rejects SERVICE_ONLY with CLASSIFICATION filter reason`() {
        val expert = validExpert("0001", "user@oxford.ac.uk")
        `when`(classificationService.classify(expert)).thenReturn(classification(ExpertType.SERVICE_ONLY))
        ScrollExpertsMockHelper.stubScrollExperts(searchService, listOf(listOf(expert)))

        val result = serviceWith(gateEnabled = true).promoteEligibleRawExperts()

        assertEquals(1, result.stats.total)
        assertEquals(0, result.stats.promoted)
        assertEquals(1, result.stats.filtered)
        assertEquals(1, result.stats.filterReasons["CLASSIFICATION:SERVICE_ONLY"])
    }

    @Test
    fun `gate on rejects OUT_OF_SCOPE with CLASSIFICATION filter reason`() {
        val expert = validExpert("0002", "user2@oxford.ac.uk")
        `when`(classificationService.classify(expert)).thenReturn(classification(ExpertType.OUT_OF_SCOPE))
        ScrollExpertsMockHelper.stubScrollExperts(searchService, listOf(listOf(expert)))

        val result = serviceWith(gateEnabled = true).promoteEligibleRawExperts()

        assertEquals(0, result.stats.promoted)
        assertEquals(1, result.stats.filtered)
        assertEquals(1, result.stats.filterReasons["CLASSIFICATION:OUT_OF_SCOPE"])
    }

    @Test
    fun `gate on passes UNKNOWN`() {
        val expert = validExpert("0003", "user3@oxford.ac.uk")
        `when`(classificationService.classify(expert)).thenReturn(classification(ExpertType.UNKNOWN))
        stubPromotionPath(expert)
        ScrollExpertsMockHelper.stubScrollExperts(searchService, listOf(listOf(expert)))

        val result = serviceWith(gateEnabled = true).promoteEligibleRawExperts()

        assertEquals(1, result.stats.promoted)
        assertEquals(0, result.stats.filtered)
    }

    @Test
    fun `gate on passes PRODUCTION_RND ACADEMIC_RND and HYBRID_RND`() {
        val experts = listOf(
            validExpert("0004", "a@ox.ac.uk") to ExpertType.PRODUCTION_RND,
            validExpert("0005", "b@ox.ac.uk") to ExpertType.ACADEMIC_RND,
            validExpert("0006", "c@ox.ac.uk") to ExpertType.HYBRID_RND
        )
        experts.forEach { (e, t) ->
            `when`(classificationService.classify(e)).thenReturn(classification(t))
            stubPromotionPath(e)
        }
        ScrollExpertsMockHelper.stubScrollExperts(searchService, listOf(experts.map { it.first }))

        val result = serviceWith(gateEnabled = true).promoteEligibleRawExperts()

        assertEquals(3, result.stats.promoted)
        assertEquals(0, result.stats.filtered)
        assertFalse(result.stats.filterReasons.keys.any { it.startsWith("CLASSIFICATION:") })
    }

    @Test
    fun `gate off passes SERVICE_ONLY with no CLASSIFICATION reasons`() {
        val expert = validExpert("0007", "user7@oxford.ac.uk")
        `when`(classificationService.classify(expert)).thenReturn(classification(ExpertType.SERVICE_ONLY))
        stubPromotionPath(expert)
        ScrollExpertsMockHelper.stubScrollExperts(searchService, listOf(listOf(expert)))

        val result = serviceWith(gateEnabled = false).promoteEligibleRawExperts()

        assertEquals(1, result.stats.promoted)
        assertEquals(0, result.stats.filtered)
        assertFalse(result.stats.filterReasons.keys.any { it.startsWith("CLASSIFICATION:") })
    }

    @Test
    fun `gate off still writes expertClassification into promoted doc`() {
        val expert = validExpert("0008", "user8@oxford.ac.uk")
        val cls = classification(ExpertType.SERVICE_ONLY)
        `when`(classificationService.classify(expert)).thenReturn(cls)
        val node = ObjectMapper().createObjectNode().put("type", "SERVICE_ONLY")
        `when`(writerService.classificationNode(cls)).thenReturn(node)
        stubPromotionPath(expert)
        ScrollExpertsMockHelper.stubScrollExperts(searchService, listOf(listOf(expert)))

        val result = serviceWith(gateEnabled = false).promoteEligibleRawExperts()

        assertEquals(1, result.stats.promoted)
        @Suppress("UNCHECKED_CAST")
        val docCaptor = ArgumentCaptor.forClass(Map::class.java) as ArgumentCaptor<Map<String, Any>>
        verify(writerService).writeCandidateDocument(eqValue("0008"), captureValue(docCaptor, emptyMap<String, Any>()))
        val doc = docCaptor.value
        assertTrue(doc.containsKey("expertClassification"))
        assertSame(node, doc["expertClassification"])
    }

    @Test
    fun `gate on passes Robert Bosch GmbH plus 2024 profile as UNKNOWN (I3-1 regression anchor)`() {
        val profile = ExpertProfile(
            esDocId = null, orcidId = "0009", email = "rnd@bosch.de", givenNames = "Test", familyNames = "User",
            country = "DE", keyword = null, employment = "Robert Bosch GmbH", age = null, degree = null,
            nationality = null, hIndex = null, citationCount = null, lastPublicationYear = 2024,
            researchFields = null, disciplineCategory = null, institution = null, emailSource = null,
            emailVerifiedLevel = null, dataSource = null, externalIds = null, worksCount = null,
            tags = null, updatedAt = null, operatorStatus = null, recentWorkTitles = null,
            patentTitles = null, enrichedAt = null, enrichmentSource = null, expertClassification = null
        )
        val realClassifier = ExpertClassificationService(
            Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneId.of("UTC"))
        )
        assertEquals(ExpertType.UNKNOWN, realClassifier.classify(profile).type)
        `when`(writerService.documentExistsInIndex(ExpertIndexLevel.CANDIDATE, "0009")).thenReturn(false)
        `when`(writerService.readRawDocument("0009")).thenReturn(
            mapOf("orcidId" to "0009", "email" to "rnd@bosch.de", "employment" to "Robert Bosch GmbH")
        )
        `when`(emailValidationService.validate("rnd@bosch.de")).thenReturn(EmailValidationResult(2, true))
        ScrollExpertsMockHelper.stubWriteCandidateDocument(writerService, true)
        ScrollExpertsMockHelper.stubScrollExperts(searchService, listOf(listOf(profile)))

        val result = serviceWith(classificationService = realClassifier, gateEnabled = true).promoteEligibleRawExperts()

        assertEquals(1, result.stats.promoted)
        assertEquals(0, result.stats.filtered)
    }

    @Test
    fun `promoted doc preserves raw fields and adds only classification plus existing overlay keys`() {
        val expert = validExpert("0010", "user10@oxford.ac.uk")
        val cls = classification(ExpertType.UNKNOWN)
        `when`(classificationService.classify(expert)).thenReturn(cls)
        val node = ObjectMapper().createObjectNode().put("type", "UNKNOWN")
        `when`(writerService.classificationNode(cls)).thenReturn(node)
        val rawDoc = mapOf(
            "orcidId" to "0010",
            "email" to "user10@oxford.ac.uk",
            "employment" to "Acme GmbH",
            "institution" to "Acme GmbH",
            "tags" to listOf("discovered", "verified"),
            "country" to "DE"
        )
        `when`(writerService.documentExistsInIndex(ExpertIndexLevel.CANDIDATE, "0010")).thenReturn(false)
        `when`(writerService.readRawDocument("0010")).thenReturn(rawDoc)
        `when`(emailValidationService.validate("user10@oxford.ac.uk")).thenReturn(EmailValidationResult(2, true))
        ScrollExpertsMockHelper.stubWriteCandidateDocument(writerService, true)
        ScrollExpertsMockHelper.stubScrollExperts(searchService, listOf(listOf(expert)))

        val result = serviceWith(gateEnabled = true).promoteEligibleRawExperts()

        assertEquals(1, result.stats.promoted)
        @Suppress("UNCHECKED_CAST")
        val docCaptor = ArgumentCaptor.forClass(Map::class.java) as ArgumentCaptor<Map<String, Any>>
        verify(writerService).writeCandidateDocument(eqValue("0010"), captureValue(docCaptor, emptyMap<String, Any>()))
        val doc = docCaptor.value

        assertEquals("0010", doc["orcidId"])
        assertEquals(rawDoc["email"], doc["email"])
        assertEquals(rawDoc["employment"], doc["employment"])
        assertEquals(rawDoc["institution"], doc["institution"])
        assertEquals(listOf("discovered", "verified", "auto_promoted"), doc["tags"])
        assertNotNull(doc["candidateValidatedAt"])
        assertNotNull(doc["updatedAt"])
        assertSame(node, doc["expertClassification"])
        val expectedKeys = rawDoc.keys + setOf("candidateValidatedAt", "updatedAt", "tags", "expertClassification")
        assertEquals(expectedKeys, doc.keys)
    }

    @Test
    fun `eligibility failure never calls classify (I3-6)`() {
        val fs = mock(EligibilityFilterService::class.java).also {
            `when`(it.getCandidateFilter()).thenReturn(CandidateFilterProperties(requireOrcid = true))
            `when`(it.getAcademicFilter()).thenReturn(AcademicFilterProperties())
        }
        val elig = CandidateEligibilityService(fs, emailValidationService)
        val service = ExpertRevalidationService(
            searchService, elig, emailValidationService, writerService, progressStore, fs,
            classificationService, ExpertClassificationProperties(promotionGateEnabled = true)
        )
        val expert = validExpert("", "user11@oxford.ac.uk")
        ScrollExpertsMockHelper.stubScrollExperts(searchService, listOf(listOf(expert)))

        val result = service.promoteEligibleRawExperts()

        assertEquals(1, result.stats.filtered)
        assertEquals(1, result.stats.filterReasons["MISSING_ORCID"])
        verifyNoInteractions(classificationService)
    }

    // ── 子计划 06：补全后 RAW 定向复评（I-4）──

    private fun rawProfile(
        orcidId: String,
        esDocId: String,
        email: String = "user@oxford.ac.uk",
        country: String = "GB",
        nationality: String? = null
    ): ExpertProfile = ExpertProfile(
        esDocId = esDocId, orcidId = orcidId, email = email, givenNames = "Test", familyNames = "User",
        country = country, keyword = null, employment = null, nationality = nationality, hIndex = 3
    )

    @Test
    fun `revalidateEnrichedRaw returns AlreadyPresent when APPLICATION exists (I-4)`() {
        `when`(writerService.documentExistsInIndex(ExpertIndexLevel.APPLICATION, "DOC-APP")).thenReturn(true)

        val outcome = serviceWith().revalidateEnrichedRaw("DOC-APP")

        assertEquals(PromotionOutcome.AlreadyPresent, outcome)
        // 已申请者不重建候选：既不读候选、也不读 RAW、更不写候选。
        verify(searchService, never()).findByDocumentIds(ExpertIndexLevel.RAW, listOf("DOC-APP"))
        verify(writerService, never()).readRawDocument("DOC-APP")
        ScrollExpertsMockHelper.verifyNeverWriteCandidateDocumentWithDocId(writerService, "DOC-APP")
    }

    @Test
    fun `revalidateEnrichedRaw returns AlreadyPresent when CANDIDATE already exists (I-4)`() {
        `when`(writerService.documentExistsInIndex(ExpertIndexLevel.CANDIDATE, "DOC-CAND")).thenReturn(true)

        val outcome = serviceWith().revalidateEnrichedRaw("DOC-CAND")

        assertEquals(PromotionOutcome.AlreadyPresent, outcome)
        verify(searchService, never()).findByDocumentIds(ExpertIndexLevel.RAW, listOf("DOC-CAND"))
        ScrollExpertsMockHelper.verifyNeverWriteCandidateDocumentWithDocId(writerService, "DOC-CAND")
    }

    @Test
    fun `revalidateEnrichedRaw promotes from the newest RAW source (I-4)`() {
        val raw = rawProfile("0001", "DOC-3")
        val cls = classification(ExpertType.UNKNOWN)
        val node = ObjectMapper().createObjectNode().put("type", "UNKNOWN")
        `when`(searchService.findByDocumentIds(ExpertIndexLevel.RAW, listOf("DOC-3"))).thenReturn(listOf(raw))
        `when`(classificationService.classify(raw)).thenReturn(cls)
        `when`(emailValidationService.validate("user@oxford.ac.uk")).thenReturn(EmailValidationResult(2, true))
        // 写入时刻读到的最新 RAW 与调用方读到的快照不同：候选正文必须用最新源，旧快照绝不能覆盖它。
        `when`(writerService.readRawDocument("DOC-3")).thenReturn(
            mapOf(
                "orcidId" to "0001", "email" to "user@oxford.ac.uk",
                "hIndex" to 42, "tags" to listOf("discovered")
            )
        )
        `when`(writerService.classificationNode(cls)).thenReturn(node)
        ScrollExpertsMockHelper.stubWriteCandidateDocument(writerService, true)

        val outcome = serviceWith().revalidateEnrichedRaw("DOC-3")

        assertEquals(PromotionOutcome.Promoted, outcome)
        @Suppress("UNCHECKED_CAST")
        val docCaptor = ArgumentCaptor.forClass(Map::class.java) as ArgumentCaptor<Map<String, Any>>
        verify(writerService).writeCandidateDocument(
            eqValue("DOC-3"), captureValue(docCaptor, emptyMap<String, Any>())
        )
        assertEquals(42, docCaptor.value["hIndex"], "候选正文必须来自最新 RAW，而不是调用方快照")
        assertEquals("user@oxford.ac.uk", docCaptor.value["email"])
    }

    @Test
    fun `revalidateEnrichedRaw rejects an ineligible RAW and creates no candidate (I-4)`() {
        val raw = rawProfile("0004", "DOC-4", nationality = "Chinese")
        `when`(searchService.findByDocumentIds(ExpertIndexLevel.RAW, listOf("DOC-4"))).thenReturn(listOf(raw))
        `when`(emailValidationService.validate("user@oxford.ac.uk")).thenReturn(EmailValidationResult(2, true))

        val outcome = serviceWith().revalidateEnrichedRaw("DOC-4")

        assertInstanceOf(PromotionOutcome.Rejected::class.java, outcome)
        assertTrue((outcome as PromotionOutcome.Rejected).reasons.isNotEmpty())
        // 资格不过绝不调分类、绝不写候选。
        verify(classificationService, never()).classify(raw)
        ScrollExpertsMockHelper.verifyNeverWriteCandidateDocumentWithDocId(writerService, "DOC-4")
    }

    @Test
    fun `revalidateEnrichedRaw applies the classification gate when enabled (I-4)`() {
        val raw = rawProfile("0007", "DOC-7")
        `when`(searchService.findByDocumentIds(ExpertIndexLevel.RAW, listOf("DOC-7"))).thenReturn(listOf(raw))
        `when`(classificationService.classify(raw)).thenReturn(classification(ExpertType.SERVICE_ONLY))

        val outcome = serviceWith(gateEnabled = true).revalidateEnrichedRaw("DOC-7")

        assertEquals(PromotionOutcome.Rejected(listOf("CLASSIFICATION:SERVICE_ONLY")), outcome)
        ScrollExpertsMockHelper.verifyNeverWriteCandidateDocumentWithDocId(writerService, "DOC-7")
    }

    @Test
    fun `revalidateEnrichedRaw returns RawMissing when RAW does not exist (I-4)`() {
        `when`(searchService.findByDocumentIds(ExpertIndexLevel.RAW, listOf("DOC-5"))).thenReturn(emptyList())

        val outcome = serviceWith().revalidateEnrichedRaw("DOC-5")

        assertEquals(PromotionOutcome.RawMissing, outcome)
        ScrollExpertsMockHelper.verifyNeverWriteCandidateDocumentWithDocId(writerService, "DOC-5")
    }

    @Test
    fun `revalidateEnrichedRaw fails closed when the existence check errors (I-4)`() {
        `when`(writerService.documentExistsInIndex(ExpertIndexLevel.APPLICATION, "DOC-6"))
            .thenThrow(RuntimeException("ES 5xx"))

        val outcome = serviceWith().revalidateEnrichedRaw("DOC-6")

        assertEquals(PromotionOutcome.ExistenceCheckFailed, outcome)
        ScrollExpertsMockHelper.verifyNeverWriteCandidateDocumentWithDocId(writerService, "DOC-6")
    }

    @Test
    fun `revalidateEnrichedRaw reports a candidate write failure (I-4)`() {
        val raw = rawProfile("0008", "DOC-8")
        val cls = classification(ExpertType.UNKNOWN)
        `when`(searchService.findByDocumentIds(ExpertIndexLevel.RAW, listOf("DOC-8"))).thenReturn(listOf(raw))
        `when`(classificationService.classify(raw)).thenReturn(cls)
        `when`(emailValidationService.validate("user@oxford.ac.uk")).thenReturn(EmailValidationResult(2, true))
        `when`(writerService.readRawDocument("DOC-8")).thenReturn(mapOf("orcidId" to "0008"))
        ScrollExpertsMockHelper.stubWriteCandidateDocument(writerService, false)

        val outcome = serviceWith().revalidateEnrichedRaw("DOC-8")

        assertEquals(PromotionOutcome.WriteFailed, outcome)
    }

    // ── 04：重验尊重有效人工准入（I-3） ──────────────────────────────────────

    private fun serviceWithReview(review: DiscoveryReviewService): ExpertRevalidationService =
        ExpertRevalidationService(
            searchService,
            // 04：发现重验的资格判定也走同一个 classification 桩，避免真实分类器对无据档案判 RND_SCOPE_UNCONFIRMED。
            CandidateEligibilityService(filterService, emailValidationService, classificationService),
            emailValidationService, writerService, progressStore, filterService,
            classificationService, ExpertClassificationProperties(promotionGateEnabled = false), review
        )

    private fun discoveryAdmissionSource(): Map<String, Any?> {
        val proof = DiscoveryIdentity.verified(
            "researcher@example.org", "Test", "User", "JATS_SHA256:" + "a".repeat(64), null, "A42"
        )
        return mapOf(
            "orcidId" to "HISTORICAL-ORCID", "email" to "researcher@example.org",
            "givenNames" to "Test", "familyNames" to "User", "emailSource" to "PAPER_FULLTEXT",
            "identityVerification" to jacksonObjectMapper().convertValue(proof, Map::class.java),
            "institution" to "University", "lastPublicationYear" to 2026
        )
    }

    private fun resolved(
        decision: String?,
        manual: Boolean,
        identityChanged: Boolean = false
    ) = DiscoveryReviewResolvedAdmission(
        "OLD-DOC", decision, decision != null && !identityChanged, manual, decision != null, identityChanged, 4L, null
    )

    @Test
    fun `discovery manual approval skips base re-rejection and keeps the candidate`() {
        val source = discoveryAdmissionSource()
        val snapshot = ExpertIndexWriterService.DiscoverySnapshot(source, 3, 2)
        val review = mock(DiscoveryReviewService::class.java)
        `when`(writerService.readDiscoveryDocument(ExpertIndexLevel.RAW, "OLD-DOC")).thenReturn(snapshot)
        `when`(writerService.discoveryProfile("OLD-DOC", source)).thenReturn(
            validExpert("HISTORICAL-ORCID", "researcher@example.org", esDocId = "OLD-DOC").copy(nationality = "Chinese")
        )
        `when`(review.resolveAdmission(eqValue("OLD-DOC"), anyProfile())).thenReturn(resolved("MANUAL_APPROVED", manual = true))
        `when`(review.projectApprovedCandidate(eqValue("OLD-DOC"), eqValue(source), eqValue("MANUAL_APPROVED")))
            .thenReturn(DiscoveryReviewCandidateSync("ALREADY_PRESENT", true, null))

        assertEquals(PromotionOutcome.AlreadyPresent, serviceWithReview(review).revalidateDiscovery("OLD-DOC"))

        verify(emailValidationService, never()).validate(anyString())
        verify(writerService, never()).reconcileDiscoveryCandidate(
            anyString(), anySnapshot(), anyClassification(), anyReasons(), eqValue(false)
        )
    }

    @Test
    fun `discovery manual HOLD does not auto-promote and never deletes the candidate`() {
        val source = discoveryAdmissionSource()
        val snapshot = ExpertIndexWriterService.DiscoverySnapshot(source, 3, 2)
        val review = mock(DiscoveryReviewService::class.java)
        `when`(writerService.readDiscoveryDocument(ExpertIndexLevel.RAW, "OLD-DOC")).thenReturn(snapshot)
        `when`(writerService.discoveryProfile("OLD-DOC", source)).thenReturn(
            validExpert("HISTORICAL-ORCID", "researcher@example.org", esDocId = "OLD-DOC")
        )
        `when`(review.resolveAdmission(eqValue("OLD-DOC"), anyProfile())).thenReturn(resolved("HOLD", manual = true))

        assertEquals(PromotionOutcome.AlreadyPresent, serviceWithReview(review).revalidateDiscovery("OLD-DOC"))

        verify(review, never()).projectApprovedCandidate(anyString(), anyMap(), anyString())
        verify(writerService, never()).reconcileDiscoveryCandidate(
            anyString(), anySnapshot(), anyClassification(), anyReasons(), eqValue(false)
        )
    }

    @Test
    fun `discovery identity change falls back to the automatic path`() {
        val source = discoveryAdmissionSource()
        val snapshot = ExpertIndexWriterService.DiscoverySnapshot(source, 3, 2)
        val review = mock(DiscoveryReviewService::class.java)
        `when`(writerService.readDiscoveryDocument(ExpertIndexLevel.RAW, "OLD-DOC")).thenReturn(snapshot)
        `when`(writerService.discoveryProfile("OLD-DOC", source)).thenReturn(
            validExpert("HISTORICAL-ORCID", "researcher@example.org", esDocId = "OLD-DOC").copy(
                emailSource = "PAPER_FULLTEXT", institution = "University", lastPublicationYear = 2026
            )
        )
        `when`(review.resolveAdmission(eqValue("OLD-DOC"), anyProfile()))
            .thenReturn(resolved(null, manual = false, identityChanged = true))
        `when`(classificationService.classify(anyProfile())).thenReturn(classification(ExpertType.PRODUCTION_RND))
        `when`(emailValidationService.validate("researcher@example.org")).thenReturn(EmailValidationResult(3, true))
        `when`(writerService.reconcileDiscoveryCandidate(
            eqValue("OLD-DOC"), eqValue(snapshot), anyClassification(), anyReasons(), eqValue(false)
        )).thenReturn(true)

        assertEquals(PromotionOutcome.Promoted, serviceWithReview(review).revalidateDiscovery("OLD-DOC"))

        verify(review, never()).projectApprovedCandidate(anyString(), anyMap(), anyString())
        verify(review).recordAutomatic(eqValue("OLD-DOC"), anyProfile(), anyEligibility())
    }

    @Test
    fun `discovery automatic path refreshes the automatic conclusion`() {
        val source = discoveryAdmissionSource()
        val snapshot = ExpertIndexWriterService.DiscoverySnapshot(source, 3, 2)
        val review = mock(DiscoveryReviewService::class.java)
        `when`(writerService.readDiscoveryDocument(ExpertIndexLevel.RAW, "OLD-DOC")).thenReturn(snapshot)
        `when`(writerService.discoveryProfile("OLD-DOC", source)).thenReturn(
            validExpert("HISTORICAL-ORCID", "researcher@example.org", esDocId = "OLD-DOC").copy(
                emailSource = "PAPER_FULLTEXT", institution = "University", lastPublicationYear = 2026
            )
        )
        `when`(review.resolveAdmission(eqValue("OLD-DOC"), anyProfile()))
            .thenReturn(DiscoveryReviewResolvedAdmission("OLD-DOC", null, false, false, false, false, 0L, null))
        `when`(classificationService.classify(anyProfile())).thenReturn(classification(ExpertType.PRODUCTION_RND))
        `when`(emailValidationService.validate("researcher@example.org")).thenReturn(EmailValidationResult(3, true))
        `when`(writerService.reconcileDiscoveryCandidate(
            eqValue("OLD-DOC"), eqValue(snapshot), anyClassification(), anyReasons(), eqValue(false)
        )).thenReturn(true)

        assertEquals(PromotionOutcome.Promoted, serviceWithReview(review).revalidateDiscovery("OLD-DOC"))

        verify(review).recordAutomatic(eqValue("OLD-DOC"), anyProfile(), anyEligibility())
    }

    // ── 阶段 1：软原因不再撤回候选 + 硬原因/邮箱失败保留（I-1/I-3） ──────────

    private fun discoveryRawStubs(review: DiscoveryReviewService): ExpertIndexWriterService.DiscoverySnapshot {
        val source = discoveryAdmissionSource()
        val snapshot = ExpertIndexWriterService.DiscoverySnapshot(source, 3, 2)
        `when`(writerService.readDiscoveryDocument(ExpertIndexLevel.RAW, "OLD-DOC")).thenReturn(snapshot)
        `when`(writerService.discoveryProfile("OLD-DOC", source)).thenReturn(
            validExpert("HISTORICAL-ORCID", "researcher@example.org", esDocId = "OLD-DOC").copy(
                emailSource = "PAPER_FULLTEXT", institution = "University", lastPublicationYear = 2026
            )
        )
        `when`(review.resolveAdmission(eqValue("OLD-DOC"), anyProfile()))
            .thenReturn(DiscoveryReviewResolvedAdmission("OLD-DOC", null, false, false, false, false, 0L, null))
        return snapshot
    }

    private fun capturedReasons(): List<String> {
        @Suppress("UNCHECKED_CAST")
        val captor = ArgumentCaptor.forClass(List::class.java) as ArgumentCaptor<List<String>>
        verify(writerService).reconcileDiscoveryCandidate(
            eqValue("OLD-DOC"), anySnapshot(), anyClassification(), captor.capture() ?: emptyList(), eqValue(false)
        )
        return captor.value
    }

    @Test
    fun `discovery soft missing data reasons never remove the candidate`() {
        val review = mock(DiscoveryReviewService::class.java)
        val snapshot = discoveryRawStubs(review)
        `when`(classificationService.classify(anyProfile())).thenReturn(classification(ExpertType.UNKNOWN))
        `when`(emailValidationService.validate("researcher@example.org")).thenReturn(EmailValidationResult(3, true))
        `when`(writerService.reconcileDiscoveryCandidate(
            eqValue("OLD-DOC"), eqValue(snapshot), anyClassification(), anyReasons(), eqValue(false)
        )).thenReturn(true)

        assertEquals(PromotionOutcome.Promoted, serviceWithReview(review).revalidateDiscovery("OLD-DOC"))

        assertEquals(emptyList<String>(), capturedReasons(), "软原因不得进入候选投影的阻断原因")
        verify(review).recordAutomatic(eqValue("OLD-DOC"), anyProfile(), anyEligibility())
    }

    @Test
    fun `discovery hard research scope reason still blocks and is reported verbatim`() {
        val review = mock(DiscoveryReviewService::class.java)
        val snapshot = discoveryRawStubs(review)
        `when`(classificationService.classify(anyProfile())).thenReturn(classification(ExpertType.OUT_OF_SCOPE))
        `when`(emailValidationService.validate("researcher@example.org")).thenReturn(EmailValidationResult(3, true))
        `when`(writerService.reconcileDiscoveryCandidate(
            eqValue("OLD-DOC"), eqValue(snapshot), anyClassification(), anyReasons(), eqValue(false)
        )).thenReturn(true)

        val outcome = serviceWithReview(review).revalidateDiscovery("OLD-DOC")

        assertEquals(PromotionOutcome.Rejected(listOf("RND_OUT_OF_SCOPE")), outcome)
        assertEquals(listOf("RND_OUT_OF_SCOPE"), capturedReasons())
    }

    @Test
    fun `discovery email verification failure still blocks with the EMAIL vocabulary`() {
        val review = mock(DiscoveryReviewService::class.java)
        val snapshot = discoveryRawStubs(review)
        `when`(classificationService.classify(anyProfile())).thenReturn(classification(ExpertType.ACADEMIC_RND))
        `when`(emailValidationService.validate("researcher@example.org"))
            .thenReturn(EmailValidationResult(0, false, "undeliverable"))
        `when`(writerService.reconcileDiscoveryCandidate(
            eqValue("OLD-DOC"), eqValue(snapshot), anyClassification(), anyReasons(), eqValue(false)
        )).thenReturn(true)

        val outcome = serviceWithReview(review).revalidateDiscovery("OLD-DOC")

        assertEquals(PromotionOutcome.Rejected(listOf("EMAIL:undeliverable")), outcome)
        assertEquals(listOf("EMAIL:undeliverable"), capturedReasons())
    }

    @Test
    fun `discovery valid automatic admission is projected instead of re-reconciled`() {
        val review = mock(DiscoveryReviewService::class.java)
        val source = discoveryAdmissionSource()
        val snapshot = ExpertIndexWriterService.DiscoverySnapshot(source, 3, 2)
        `when`(writerService.readDiscoveryDocument(ExpertIndexLevel.RAW, "OLD-DOC")).thenReturn(snapshot)
        `when`(writerService.discoveryProfile("OLD-DOC", source)).thenReturn(
            validExpert("HISTORICAL-ORCID", "researcher@example.org", esDocId = "OLD-DOC")
        )
        `when`(review.resolveAdmission(eqValue("OLD-DOC"), anyProfile()))
            .thenReturn(resolved("AUTO_PASSED", manual = false))
        `when`(emailValidationService.validate("researcher@example.org")).thenReturn(EmailValidationResult(3, true))
        `when`(review.projectApprovedCandidate(eqValue("OLD-DOC"), eqValue(source), eqValue("AUTO_PASSED")))
            .thenReturn(DiscoveryReviewCandidateSync("PROJECTED", true, null))

        assertEquals(PromotionOutcome.Promoted, serviceWithReview(review).revalidateDiscovery("OLD-DOC"))

        verify(writerService, never()).reconcileDiscoveryCandidate(
            anyString(), anySnapshot(), anyClassification(), anyReasons(), eqValue(false)
        )
        verify(review, never()).recordAutomatic(anyString(), anyProfile(), anyEligibility())
    }

    // ── Plan 05（I-2）：存量学科重验 + CONTACT_PROTECTED 四重硬保护 ──────────

    private fun testConfigSnapshot() = AdmissionConfigSnapshot(
        requireOrcid = false,
        requireValidEmail = true,
        requireDoctoralDegree = false,
        excludeChineseNationality = true,
        enableAgeFilter = false,
        maxAgeExclusive = 55,
        enableHIndexFilter = false,
        minHIndex = 5,
        enableCitationFilter = false,
        minCitationCount = 100,
        enableActivityFilter = false,
        recentYearsThreshold = 5
    )

    private fun managedVerificationContext(docId: String, profile: ExpertProfile): VerificationAdmissionContext =
        VerificationAdmissionContext(
            docId = docId,
            profile = profile,
            items = listOf(
                VerificationItem(
                    id = 1L,
                    ownerExecutionId = 10L,
                    expertDocId = docId,
                    identityHash = "a".repeat(64),
                    policyVersion = VerificationMode.ENFORCE.policyVersion,
                    sourceName = "OpenAlex",
                    sourceItemKey = "W1",
                    batchNumber = 1,
                    snapshotJson = "{}",
                    factFingerprint = "b".repeat(64),
                    state = VerificationState.QUEUED,
                    outcome = null,
                    qualification = VerificationQualification.NOT_EVALUATED,
                    route = VerificationRoute.NONE,
                    apolloEnteredAt = null,
                    searchCompletedAt = null,
                    candidateFoundAt = null,
                    personMatchedAt = null,
                    apolloPersonId = null,
                    evidenceJson = null,
                    reasonsJson = null,
                    requestCount = 0,
                    transientAttempts = 0,
                    generation = 1L,
                    leaseToken = null,
                    leaseUntil = null,
                    nextAttemptAt = null,
                    admissionRevision = null,
                    projectionState = VerificationProjection.NOT_REQUIRED,
                    projectionError = null,
                    activatedAt = Instant.parse("2026-12-20T00:00:00Z"),
                    completedAt = null,
                    createdAt = Instant.parse("2026-12-20T00:00:00Z"),
                    updatedAt = Instant.parse("2026-12-20T00:00:00Z")
                )
            )
        )

    private fun plan05Service(
        review: DiscoveryReviewService,
        policy: DiscoveryAdmissionPolicy,
        gate: DiscoveryVerificationAdmissionGate,
        contacts: ExpertContactRepository,
        aliases: ExpertEmailAliasRepository
    ): ExpertRevalidationService {
        val realClassifier = ExpertClassificationService()
        val realEligibility = CandidateEligibilityService(filterService, emailValidationService, realClassifier)
        return ExpertRevalidationService(
            searchService,
            realEligibility,
            emailValidationService,
            writerService,
            progressStore,
            filterService,
            realClassifier,
            ExpertClassificationProperties(promotionGateEnabled = true),
            review,
            policy,
            gate,
            contacts,
            aliases
        )
    }

    private fun stubManagedPolicyOutOfScope(
        policy: DiscoveryAdmissionPolicy,
        docId: String,
        profile: ExpertProfile
    ) {
        val automatic = AutomaticAdmissionResult(
            status = DiscoveryAdmissionStatus.NEEDS_REVIEW,
            blockingReasons = listOf(
                AdmissionReason(
                    "RND_OUT_OF_SCOPE", "非研发领域", "expertClassification",
                    "OUT_OF_SCOPE", "研发领域", "ExpertClassificationService.classify()"
                )
            ),
            hints = emptyList(),
            policyVersion = VerificationMode.ENFORCE.policyVersion,
            checkedAt = Instant.parse("2026-12-20T00:00:00Z"),
            configSnapshot = testConfigSnapshot()
        )
        `when`(policy.evaluate(eqValue(docId), eqValue(profile), anyEligibility(), anyVerificationContext()))
            .thenReturn(automatic)
    }

    private fun anyVerificationContext(): VerificationAdmissionContext {
        org.mockito.Mockito.any(VerificationAdmissionContext::class.java)
        return VerificationAdmissionContext("DOC", validExpert("O", "e@example.org"), emptyList())
    }

    private fun anyAutomaticResult(): AutomaticAdmissionResult {
        org.mockito.Mockito.any(AutomaticAdmissionResult::class.java)
        return AutomaticAdmissionResult(
            status = DiscoveryAdmissionStatus.NEEDS_REVIEW,
            blockingReasons = emptyList(),
            hints = emptyList(),
            policyVersion = VerificationMode.ENFORCE.policyVersion,
            checkedAt = Instant.EPOCH,
            configSnapshot = testConfigSnapshot()
        )
    }

    @Test
    fun `Plan 05 managed OUT_OF_SCOPE uncontacted candidate is demoted and marked NEEDS_REVIEW`() {
        val docId = "EMAIL-hep-expert"
        val source = discoveryAdmissionSource()
        val snapshot = ExpertIndexWriterService.DiscoverySnapshot(source, 5, 1)
        val profile = validExpert(docId, "researcher@example.org", esDocId = docId).copy(
            emailSource = "PAPER_FULLTEXT",
            institution = "University",
            lastPublicationYear = 2026,
            disciplineProfile = ExpertDisciplineProfile(
                primaryFieldId = "31",
                primarySubfieldId = "3106",
                targetFieldShare = 0.05
            )
        )
        val review = mock(DiscoveryReviewService::class.java)
        val policy = mock(DiscoveryAdmissionPolicy::class.java)
        val gate = mock(DiscoveryVerificationAdmissionGate::class.java)
        val contacts = mock(ExpertContactRepository::class.java)
        val aliases = mock(ExpertEmailAliasRepository::class.java)

        `when`(writerService.readDiscoveryDocument(ExpertIndexLevel.RAW, docId)).thenReturn(snapshot)
        `when`(writerService.discoveryProfile(docId, source)).thenReturn(profile)
        `when`(review.resolveAdmission(eqValue(docId), eqValue(profile)))
            .thenReturn(DiscoveryReviewResolvedAdmission(docId, "AUTO_PASSED", true, false, true, false, 1L, null))
        `when`(emailValidationService.validate("researcher@example.org")).thenReturn(EmailValidationResult(3, true))
        `when`(gate.findContext(docId, profile)).thenReturn(managedVerificationContext(docId, profile))
        stubManagedPolicyOutOfScope(policy, docId, profile)
        `when`(review.recordAutomaticConclusion(eqValue(docId), eqValue(profile), anyAutomaticResult()))
            .thenReturn(DiscoveryReviewAdmissionOutcome(docId, "NEEDS_REVIEW", false, false, false, 2L, emptyList()))
        `when`(writerService.reconcileDiscoveryCandidate(
            eqValue(docId), eqValue(snapshot), anyClassification(), eqValue(listOf("RND_OUT_OF_SCOPE")), eqValue(false)
        )).thenReturn(true)

        val outcome = plan05Service(review, policy, gate, contacts, aliases).revalidateDiscovery(docId)

        assertEquals(PromotionOutcome.Rejected(listOf("RND_OUT_OF_SCOPE")), outcome)
        verify(review).recordAutomaticConclusion(eqValue(docId), eqValue(profile), anyAutomaticResult())
        verify(writerService).reconcileDiscoveryCandidate(
            eqValue(docId), eqValue(snapshot), anyClassification(), eqValue(listOf("RND_OUT_OF_SCOPE")), eqValue(false)
        )
    }

    @Test
    fun `Plan 05 managed OUT_OF_SCOPE contacted expert by docId is CONTACT_PROTECTED and never demoted`() {
        val docId = "EMAIL-math-contacted"
        val source = discoveryAdmissionSource()
        val snapshot = ExpertIndexWriterService.DiscoverySnapshot(source, 5, 1)
        val profile = validExpert(docId, "researcher@example.org", esDocId = docId).copy(
            emailSource = "PAPER_FULLTEXT",
            institution = "University",
            lastPublicationYear = 2026,
            disciplineProfile = ExpertDisciplineProfile(
                primaryFieldId = "26",
                targetFieldShare = 0.0
            )
        )
        val review = mock(DiscoveryReviewService::class.java)
        val policy = mock(DiscoveryAdmissionPolicy::class.java)
        val gate = mock(DiscoveryVerificationAdmissionGate::class.java)
        val contacts = mock(ExpertContactRepository::class.java)
        val aliases = mock(ExpertEmailAliasRepository::class.java)

        `when`(writerService.readDiscoveryDocument(ExpertIndexLevel.RAW, docId)).thenReturn(snapshot)
        `when`(writerService.discoveryProfile(docId, source)).thenReturn(profile)
        `when`(contacts.existsByOrcidId(docId)).thenReturn(true)
        `when`(review.resolveAdmission(eqValue(docId), eqValue(profile)))
            .thenReturn(DiscoveryReviewResolvedAdmission(docId, "AUTO_PASSED", true, false, true, false, 1L, null))
        `when`(emailValidationService.validate("researcher@example.org")).thenReturn(EmailValidationResult(3, true))
        `when`(gate.findContext(docId, profile)).thenReturn(managedVerificationContext(docId, profile))
        stubManagedPolicyOutOfScope(policy, docId, profile)
        `when`(writerService.reconcileDiscoveryCandidate(
            eqValue(docId), eqValue(snapshot), anyClassification(), eqValue(listOf("RND_OUT_OF_SCOPE")), eqValue(true)
        )).thenReturn(true)

        val outcome = plan05Service(review, policy, gate, contacts, aliases).revalidateDiscovery(docId)

        assertEquals(PromotionOutcome.AlreadyPresent, outcome)
        verify(review, never()).recordAutomaticConclusion(anyString(), anyProfile(), anyAutomaticResult())
        verify(writerService).reconcileDiscoveryCandidate(
            eqValue(docId), eqValue(snapshot), anyClassification(), eqValue(listOf("RND_OUT_OF_SCOPE")), eqValue(true)
        )
    }

    @Test
    fun `Plan 05 managed OUT_OF_SCOPE contacted expert by email alias is CONTACT_PROTECTED and never demoted`() {
        val docId = "EMAIL-med-alias"
        val source = discoveryAdmissionSource()
        val snapshot = ExpertIndexWriterService.DiscoverySnapshot(source, 5, 1)
        val profile = validExpert(docId, "Researcher@Example.ORG", esDocId = docId).copy(
            emailSource = "PAPER_FULLTEXT",
            institution = "General Hospital",
            lastPublicationYear = 2026,
            disciplineProfile = ExpertDisciplineProfile(
                primaryFieldId = "27",
                targetFieldShare = 0.0
            )
        )
        val review = mock(DiscoveryReviewService::class.java)
        val policy = mock(DiscoveryAdmissionPolicy::class.java)
        val gate = mock(DiscoveryVerificationAdmissionGate::class.java)
        val contacts = mock(ExpertContactRepository::class.java)
        val aliases = mock(ExpertEmailAliasRepository::class.java)

        `when`(writerService.readDiscoveryDocument(ExpertIndexLevel.RAW, docId)).thenReturn(snapshot)
        `when`(writerService.discoveryProfile(docId, source)).thenReturn(profile)
        `when`(aliases.existsByNormalizedEmail("researcher@example.org")).thenReturn(true)
        `when`(review.resolveAdmission(eqValue(docId), eqValue(profile)))
            .thenReturn(DiscoveryReviewResolvedAdmission(docId, "AUTO_PASSED", true, false, true, false, 1L, null))
        `when`(emailValidationService.validate("Researcher@Example.ORG")).thenReturn(EmailValidationResult(3, true))
        `when`(gate.findContext(docId, profile)).thenReturn(managedVerificationContext(docId, profile))
        stubManagedPolicyOutOfScope(policy, docId, profile)
        `when`(writerService.reconcileDiscoveryCandidate(
            eqValue(docId), eqValue(snapshot), anyClassification(), eqValue(listOf("RND_OUT_OF_SCOPE")), eqValue(true)
        )).thenReturn(true)

        val outcome = plan05Service(review, policy, gate, contacts, aliases).revalidateDiscovery(docId)

        assertEquals(PromotionOutcome.AlreadyPresent, outcome)
        verify(review, never()).recordAutomaticConclusion(anyString(), anyProfile(), anyAutomaticResult())
        verify(writerService).reconcileDiscoveryCandidate(
            eqValue(docId), eqValue(snapshot), anyClassification(), eqValue(listOf("RND_OUT_OF_SCOPE")), eqValue(true)
        )
    }

    @Test
    fun `Plan 05 managed OUT_OF_SCOPE contacted expert by primary email is CONTACT_PROTECTED`() {
        val docId = "EMAIL-math-primary-email"
        val source = discoveryAdmissionSource()
        val snapshot = ExpertIndexWriterService.DiscoverySnapshot(source, 5, 1)
        val profile = validExpert(docId, "researcher@example.org", esDocId = docId).copy(
            emailSource = "PAPER_FULLTEXT",
            institution = "University",
            lastPublicationYear = 2026,
            disciplineProfile = ExpertDisciplineProfile(primaryFieldId = "26", targetFieldShare = 0.0)
        )
        val review = mock(DiscoveryReviewService::class.java)
        val policy = mock(DiscoveryAdmissionPolicy::class.java)
        val gate = mock(DiscoveryVerificationAdmissionGate::class.java)
        val contacts = mock(ExpertContactRepository::class.java)
        val aliases = mock(ExpertEmailAliasRepository::class.java)

        `when`(writerService.readDiscoveryDocument(ExpertIndexLevel.RAW, docId)).thenReturn(snapshot)
        `when`(writerService.discoveryProfile(docId, source)).thenReturn(profile)
        `when`(contacts.findFirstByExpertEmailOrderByUpdatedAtDesc("researcher@example.org")).thenReturn(
            ExpertContact(id = 99L, campaignId = 1L, orcidId = "OTHER-ID", expertEmail = "researcher@example.org", expertName = "Test User")
        )
        `when`(review.resolveAdmission(eqValue(docId), eqValue(profile)))
            .thenReturn(DiscoveryReviewResolvedAdmission(docId, "AUTO_PASSED", true, false, true, false, 1L, null))
        `when`(emailValidationService.validate("researcher@example.org")).thenReturn(EmailValidationResult(3, true))
        `when`(gate.findContext(docId, profile)).thenReturn(managedVerificationContext(docId, profile))
        stubManagedPolicyOutOfScope(policy, docId, profile)
        `when`(writerService.reconcileDiscoveryCandidate(
            eqValue(docId), eqValue(snapshot), anyClassification(), eqValue(listOf("RND_OUT_OF_SCOPE")), eqValue(true)
        )).thenReturn(true)

        val outcome = plan05Service(review, policy, gate, contacts, aliases).revalidateDiscovery(docId)

        assertEquals(PromotionOutcome.AlreadyPresent, outcome)
        verify(review, never()).recordAutomaticConclusion(anyString(), anyProfile(), anyAutomaticResult())
    }

    @Test
    fun `Plan 05 managed OUT_OF_SCOPE APPLICATION expert preserves candidate`() {
        val docId = "EMAIL-applied-math"
        val source = discoveryAdmissionSource()
        val snapshot = ExpertIndexWriterService.DiscoverySnapshot(source, 5, 1)
        val profile = validExpert(docId, "researcher@example.org", esDocId = docId).copy(
            emailSource = "PAPER_FULLTEXT",
            institution = "University",
            lastPublicationYear = 2026,
            disciplineProfile = ExpertDisciplineProfile(primaryFieldId = "26", targetFieldShare = 0.0)
        )
        val review = mock(DiscoveryReviewService::class.java)
        val policy = mock(DiscoveryAdmissionPolicy::class.java)
        val gate = mock(DiscoveryVerificationAdmissionGate::class.java)
        val contacts = mock(ExpertContactRepository::class.java)
        val aliases = mock(ExpertEmailAliasRepository::class.java)

        `when`(writerService.documentExistsInIndex(ExpertIndexLevel.APPLICATION, docId)).thenReturn(true)
        `when`(writerService.readDiscoveryDocument(ExpertIndexLevel.RAW, docId)).thenReturn(snapshot)
        `when`(writerService.discoveryProfile(docId, source)).thenReturn(profile)
        `when`(review.resolveAdmission(eqValue(docId), eqValue(profile)))
            .thenReturn(DiscoveryReviewResolvedAdmission(docId, "AUTO_PASSED", true, false, true, false, 1L, null))
        `when`(emailValidationService.validate("researcher@example.org")).thenReturn(EmailValidationResult(3, true))
        `when`(gate.findContext(docId, profile)).thenReturn(managedVerificationContext(docId, profile))
        stubManagedPolicyOutOfScope(policy, docId, profile)
        `when`(review.recordAutomaticConclusion(eqValue(docId), eqValue(profile), anyAutomaticResult()))
            .thenReturn(DiscoveryReviewAdmissionOutcome(docId, "NEEDS_REVIEW", false, false, false, 2L, emptyList()))
        `when`(writerService.reconcileDiscoveryCandidate(
            eqValue(docId), eqValue(snapshot), anyClassification(), eqValue(listOf("RND_OUT_OF_SCOPE")), eqValue(true)
        )).thenReturn(true)

        val outcome = plan05Service(review, policy, gate, contacts, aliases).revalidateDiscovery(docId)

        assertEquals(PromotionOutcome.AlreadyPresent, outcome)
        verify(writerService).reconcileDiscoveryCandidate(
            eqValue(docId), eqValue(snapshot), anyClassification(), eqValue(listOf("RND_OUT_OF_SCOPE")), eqValue(true)
        )
    }

    @Test
    fun `Plan 05 retained optics 3107 and condensed matter 3104 candidates remain AlreadyPresent`() {
        for (subfieldId in listOf("3107", "3104")) {
            val docId = "EMAIL-phys-$subfieldId"
            val source = discoveryAdmissionSource()
            val snapshot = ExpertIndexWriterService.DiscoverySnapshot(source, 5, 1)
            val profile = validExpert(docId, "researcher@example.org", esDocId = docId).copy(
                emailSource = "PAPER_FULLTEXT",
                institution = "University",
                lastPublicationYear = 2026,
                disciplineProfile = ExpertDisciplineProfile(
                    primaryFieldId = "31",
                    primarySubfieldId = subfieldId,
                    targetFieldShare = 0.0
                )
            )
            val review = mock(DiscoveryReviewService::class.java)
            val policy = mock(DiscoveryAdmissionPolicy::class.java)
            val gate = mock(DiscoveryVerificationAdmissionGate::class.java)
            val contacts = mock(ExpertContactRepository::class.java)
            val aliases = mock(ExpertEmailAliasRepository::class.java)

            `when`(writerService.readDiscoveryDocument(ExpertIndexLevel.RAW, docId)).thenReturn(snapshot)
            `when`(writerService.discoveryProfile(docId, source)).thenReturn(profile)
            `when`(review.resolveAdmission(eqValue(docId), eqValue(profile)))
                .thenReturn(DiscoveryReviewResolvedAdmission(docId, "AUTO_PASSED", true, false, true, false, 1L, null))
            `when`(emailValidationService.validate("researcher@example.org")).thenReturn(EmailValidationResult(3, true))
            `when`(gate.findContext(docId, profile)).thenReturn(managedVerificationContext(docId, profile))
            val passedAutomatic = AutomaticAdmissionResult(
                status = DiscoveryAdmissionStatus.AUTO_PASSED,
                blockingReasons = emptyList(),
                hints = emptyList(),
                policyVersion = VerificationMode.ENFORCE.policyVersion,
                checkedAt = Instant.parse("2026-12-20T00:00:00Z"),
                configSnapshot = testConfigSnapshot()
            )
            `when`(policy.evaluate(eqValue(docId), eqValue(profile), anyEligibility(), anyVerificationContext()))
                .thenReturn(passedAutomatic)
            `when`(review.recordAutomaticConclusion(eqValue(docId), eqValue(profile), anyAutomaticResult()))
                .thenReturn(DiscoveryReviewAdmissionOutcome(docId, "AUTO_PASSED", true, false, false, 2L, emptyList()))
            `when`(review.projectApprovedCandidate(eqValue(docId), eqValue(source), eqValue("AUTO_PASSED")))
                .thenReturn(DiscoveryReviewCandidateSync("ALREADY_PRESENT", true, null))

            val outcome = plan05Service(review, policy, gate, contacts, aliases).revalidateDiscovery(docId)

            assertEquals(
                PromotionOutcome.AlreadyPresent,
                outcome,
                "Retained physics subfield $subfieldId must remain AlreadyPresent"
            )
            verify(writerService, never()).reconcileDiscoveryCandidate(
                eqValue(docId), anySnapshot(), anyClassification(), anyReasons(), eqValue(false)
            )
        }
    }
}
