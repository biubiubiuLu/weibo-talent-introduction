package com.weibo.talentintroduction.discovery.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.weibo.talentintroduction.config.CoreProperties
import com.weibo.talentintroduction.config.ElasticsearchProperties
import com.weibo.talentintroduction.config.EuropePmcProperties
import com.weibo.talentintroduction.config.ExpertDiscoveryProperties
import com.weibo.talentintroduction.config.OpenAlexBudgetDeferredException
import com.weibo.talentintroduction.config.OpenAlexProperties
import com.weibo.talentintroduction.config.OrcidProperties
import com.weibo.talentintroduction.config.PolicyTimeSource
import com.weibo.talentintroduction.config.RequestKind
import com.weibo.talentintroduction.config.DiscoveryExecutorConfig
import com.weibo.talentintroduction.discovery.domain.AuthorEmail
import com.weibo.talentintroduction.discovery.domain.AdmissionConfigSnapshot
import com.weibo.talentintroduction.discovery.domain.AdmissionReason
import com.weibo.talentintroduction.discovery.domain.AutomaticAdmissionResult
import com.weibo.talentintroduction.discovery.domain.DiscoveryAdmissionStatus
import com.weibo.talentintroduction.discovery.domain.DiscoveryResult
import com.weibo.talentintroduction.discovery.repository.DiscoveryReviewRepository
import com.weibo.talentintroduction.discovery.domain.DiscoverySourceCursor
import com.weibo.talentintroduction.discovery.domain.EmailExtractionOutcome
import com.weibo.talentintroduction.discovery.domain.ExpertAcademicEnrichmentJob
import com.weibo.talentintroduction.discovery.domain.PaperAuthor
import com.weibo.talentintroduction.discovery.domain.PaperMetadata
import com.weibo.talentintroduction.discovery.domain.PaperSearchCriteria
import com.weibo.talentintroduction.discovery.domain.PaperSearchResult
import com.weibo.talentintroduction.discovery.sample.*
import com.weibo.talentintroduction.discovery.archive.ArchiveFixture
import com.weibo.talentintroduction.discovery.archive.ArchiveMysqlFixture
import com.weibo.talentintroduction.discovery.archive.DiscoveryPaperArchiveCapture
import com.weibo.talentintroduction.discovery.archive.PaperArchiveBlockedException
import com.weibo.talentintroduction.discovery.domain.SourceUnit
import com.weibo.talentintroduction.discovery.domain.SubjectScopeCatalog
import com.weibo.talentintroduction.expert.domain.EmailValidationResult
import com.weibo.talentintroduction.expert.domain.DiscoveryIdentity
import com.weibo.talentintroduction.expert.domain.EligibilityResult
import com.weibo.talentintroduction.expert.domain.ExpertProfile
import com.weibo.talentintroduction.expert.service.CandidateEligibilityService
import com.weibo.talentintroduction.expert.service.EmailValidationService
import com.weibo.talentintroduction.expert.service.ExpertIdGenerator
import com.weibo.talentintroduction.expert.service.ExpertIndexService
import com.weibo.talentintroduction.expert.service.ExpertIndexWriterService
import com.weibo.talentintroduction.expert.service.ExpertClassificationService
import com.weibo.talentintroduction.expert.service.ExpertSearchService
import com.weibo.talentintroduction.expert.service.ScrollExpertsMockHelper
import com.weibo.talentintroduction.expert.domain.ExpertIndexLevel
import com.weibo.talentintroduction.expert.service.ExpertRevalidationService
import com.weibo.talentintroduction.expert.service.PromotionOutcome
import com.weibo.talentintroduction.discovery.repository.DiscoverySourceCursorRepository
import com.weibo.talentintroduction.discovery.repository.DiscoveryJobDocument
import com.weibo.talentintroduction.discovery.repository.ExpertAcademicEnrichmentJobRepository
import com.weibo.talentintroduction.discovery.repository.DiscoveryVerificationRepository
import com.weibo.talentintroduction.task.domain.TaskExecution
import com.weibo.talentintroduction.task.domain.TaskProgressLog
import com.weibo.talentintroduction.task.repository.TaskExecutionRepository
import com.weibo.talentintroduction.task.repository.TaskProgressLogRepository
import com.weibo.talentintroduction.task.service.TaskProgress
import com.weibo.talentintroduction.task.service.TaskProgressStore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.ArgumentCaptor
import org.mockito.Mockito
import org.springframework.beans.factory.ObjectProvider
import org.springframework.http.HttpEntity
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.ResourceAccessException
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.web.client.RestTemplate
import java.time.Duration
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.nio.file.Files
import java.nio.file.Paths
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLHandshakeException
import java.security.cert.CertificateException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicReference
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import org.springframework.http.MediaType
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.match.MockRestRequestMatchers
import org.springframework.test.web.client.response.MockRestResponseCreators
import org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess
import java.util.Optional

class ExpertDiscoveryServiceTest {

    private fun verifiedAuthorEmail(email: String, givenNames: String?, familyNames: String?, isCorresponding: Boolean,
        affiliation: String?, orcidId: String?, institutionType: String? = null, openAlexAuthorId: String? = null,
        institutionName: String? = null, institutionCountry: String? = null,
        institutionSource: String? = null): AuthorEmail =
        AuthorEmail(email, givenNames, familyNames, isCorresponding, affiliation, orcidId, institutionType, openAlexAuthorId,
            "JATS_SHA256:" + "a".repeat(64), institutionName, institutionCountry, institutionSource)
    private fun currentExtraction(emails: List<AuthorEmail>, methodUsed: String?, failureReason: String? = null,
        httpRequests: Int = 0, fulltextObtained: Boolean? = null, downloadFailureCategory: String? = null): EmailExtractionOutcome =
        EmailExtractionOutcome(emails, methodUsed, failureReason, httpRequests, fulltextObtained, downloadFailureCategory,
            com.weibo.talentintroduction.expert.domain.DiscoveryIdentity.EXTRACTION_VERSION)
    private lateinit var revalidationService: ExpertRevalidationService
    private lateinit var europePmc: EuropePmcDataSource
    private lateinit var openAlexProvider: ObjectProvider<OpenAlexDataSource>
    private lateinit var crossrefProvider: ObjectProvider<CrossrefDataSource>
    private lateinit var arxivProvider: ObjectProvider<ArxivDataSource>
    private lateinit var pmcOaProvider: ObjectProvider<PmcOaDataSource>
    private lateinit var orcidProvider: ObjectProvider<OrcidDataSource>
    private lateinit var coreProvider: ObjectProvider<CoreDataSource>
    private lateinit var emailValidationService: EmailValidationService
    private lateinit var eligibilityService: CandidateEligibilityService
    private lateinit var indexWriterService: ExpertIndexWriterService
    private lateinit var indexService: ExpertIndexService
    private lateinit var expertSearchService: ExpertSearchService
    private val expertClassificationService = ExpertClassificationService()
    private lateinit var restTemplate: RestTemplate
    private lateinit var progressStore: TaskProgressStore
    private lateinit var cursorRepository: DiscoverySourceCursorRepository
    private lateinit var enrichmentJobService: ExpertAcademicEnrichmentJobService
    private lateinit var enrichmentJobRepository: ExpertAcademicEnrichmentJobRepository
    private lateinit var admissionPolicy: DiscoveryAdmissionPolicy
    private lateinit var reviewRepository: DiscoveryReviewRepository
    private lateinit var discoveryReviewService: DiscoveryReviewService
    private val discoveryProperties = ExpertDiscoveryProperties(
        enabled = true, maxPapersPerRun = 100, maxAuthorsPerRun = 200
    )
    private val objectMapper = com.fasterxml.jackson.module.kotlin.jacksonObjectMapper()
    private val esProperties = ElasticsearchProperties(
        baseUrl = "https://es.example.com:9200",
        username = "elastic", password = "secret",
        rawIndexName = "orcid_info",
        candidateIndexName = "orcid_info_candidate",
        applicationIndexName = "orcid_info_application"
    )
    private val openAlexProperties = OpenAlexProperties(
        enabled = true,
        enrichmentBatchSize = 50
    )

    private fun <T : Any> eqValue(value: T): T = Mockito.eq(value) ?: value

    /** 同上：any(Class) 返回 null，非空 LocalDateTime 参数需要真实值兜底。 */
    private fun anyDateTime(): LocalDateTime = Mockito.any(LocalDateTime::class.java) ?: LocalDateTime.now()

    @BeforeEach
    fun setUp() {
        europePmc = Mockito.mock(EuropePmcDataSource::class.java)
        @Suppress("UNCHECKED_CAST")
        openAlexProvider = Mockito.mock(ObjectProvider::class.java) as ObjectProvider<OpenAlexDataSource>
        @Suppress("UNCHECKED_CAST")
        crossrefProvider = Mockito.mock(ObjectProvider::class.java) as ObjectProvider<CrossrefDataSource>
        @Suppress("UNCHECKED_CAST")
        arxivProvider = Mockito.mock(ObjectProvider::class.java) as ObjectProvider<ArxivDataSource>
        @Suppress("UNCHECKED_CAST")
        pmcOaProvider = Mockito.mock(ObjectProvider::class.java) as ObjectProvider<PmcOaDataSource>
        @Suppress("UNCHECKED_CAST")
        orcidProvider = Mockito.mock(ObjectProvider::class.java) as ObjectProvider<OrcidDataSource>
        @Suppress("UNCHECKED_CAST")
        coreProvider = Mockito.mock(ObjectProvider::class.java) as ObjectProvider<CoreDataSource>
        emailValidationService = Mockito.mock(EmailValidationService::class.java)
        eligibilityService = Mockito.mock(CandidateEligibilityService::class.java)
        indexWriterService = Mockito.mock(ExpertIndexWriterService::class.java)
        val classificationWriter = ExpertIndexWriterService(
            Mockito.mock(RestTemplate::class.java), esProperties, Mockito.mock(ExpertIndexService::class.java),
            objectMapper, Mockito.mock(com.weibo.talentintroduction.expert.service.ExpertPromotionAuditService::class.java),
            Mockito.mock(com.weibo.talentintroduction.campaign.repository.ExpertContactRepository::class.java)
        )
        Mockito.doAnswer { invocation ->
            classificationWriter.classificationNode(invocation.getArgument(0))
        }.`when`(indexWriterService).classificationNode(
            Mockito.any(com.weibo.talentintroduction.expert.domain.ExpertClassification::class.java)
                ?: expertClassificationService.classify(c6Expert("fallback"))
        )
        indexService = Mockito.mock(ExpertIndexService::class.java)
        expertSearchService = Mockito.mock(ExpertSearchService::class.java)
        revalidationService = Mockito.mock(ExpertRevalidationService::class.java)
        restTemplate = Mockito.mock(RestTemplate::class.java)
        progressStore = Mockito.mock(TaskProgressStore::class.java)
        cursorRepository = Mockito.mock(DiscoverySourceCursorRepository::class.java)
        enrichmentJobService = Mockito.mock(ExpertAcademicEnrichmentJobService::class.java)
        enrichmentJobRepository = Mockito.mock(ExpertAcademicEnrichmentJobRepository::class.java)
        admissionPolicy = Mockito.mock(DiscoveryAdmissionPolicy::class.java)
        reviewRepository = Mockito.mock(DiscoveryReviewRepository::class.java)
        // 04：准入判定与既有 eligibility 语义对齐（全过 → AUTO_PASSED；不过 → NEEDS_REVIEW + 原码）。
        Mockito.doAnswer { invocation ->
            val eligibility = invocation.getArgument<EligibilityResult>(2)
            if (eligibility.eligible) {
                automaticAdmission(DiscoveryAdmissionStatus.AUTO_PASSED, emptyList())
            } else {
                automaticAdmission(
                    DiscoveryAdmissionStatus.NEEDS_REVIEW,
                    eligibility.rejectReasons.map {
                        AdmissionReason(it, it, AdmissionReason.UNKNOWN_FIELD, null, null, "CandidateEligibilityService")
                    }
                )
            }
        }.`when`(admissionPolicy).evaluate(
            Mockito.anyString(), anyProfile(), anyEligibilityResult()
        )
        // 04：未替换成真实 writer 的用例（无 ES 交互）把投影视为成功。
        Mockito.doReturn(ExpertIndexWriterService.DiscoveryCandidateProjection.PROJECTED)
            .`when`(indexWriterService).projectDiscoveryCandidate(
                Mockito.anyString(), Mockito.any<Map<String, Any?>>() ?: emptyMap(), Mockito.anyString()
            )
        storedCheckpoints.clear()
        cursorStoreInstalled = false

        DiscoveryMockHelper.stubSourceInfo(europePmc)
        Mockito.doReturn(null).`when`(openAlexProvider).getIfAvailable()
        Mockito.doReturn(null).`when`(crossrefProvider).getIfAvailable()
        Mockito.doReturn(null).`when`(arxivProvider).getIfAvailable()
        Mockito.doReturn(null).`when`(pmcOaProvider).getIfAvailable()
        Mockito.doReturn(null).`when`(orcidProvider).getIfAvailable()
        Mockito.doReturn(null).`when`(coreProvider).getIfAvailable()
        DiscoveryMockHelper.stubEsHeadNotFound(restTemplate)
        Mockito.doReturn("orcid_info").`when`(indexService)
            .indexName(com.weibo.talentintroduction.expert.domain.ExpertIndexLevel.RAW)
        Mockito.doReturn("orcid_info_candidate").`when`(indexService)
            .indexName(com.weibo.talentintroduction.expert.domain.ExpertIndexLevel.CANDIDATE)
        Mockito.doReturn("orcid_info_application").`when`(indexService)
            .indexName(com.weibo.talentintroduction.expert.domain.ExpertIndexLevel.APPLICATION)
    }

    private fun anyProfile(): ExpertProfile =
        Mockito.any(ExpertProfile::class.java) ?: ExpertProfile(
            orcidId = "any", email = null, givenNames = null, familyNames = null,
            country = null, keyword = null, employment = null
        )

    private fun anyEligibilityResult(): EligibilityResult =
        Mockito.any(EligibilityResult::class.java) ?: EligibilityResult(true, emptyList())

    /** 04：把统一准入投影到候选的 RAW 源快照捕获进 [into]（mock writer 的投影接缝）。 */
    private fun captureProjectedCandidate(into: MutableList<Map<String, Any?>>) {
        Mockito.doAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            into.add(invocation.getArgument(1) as Map<String, Any?>)
            ExpertIndexWriterService.DiscoveryCandidateProjection.PROJECTED
        }.`when`(indexWriterService).projectDiscoveryCandidate(
            Mockito.anyString(), Mockito.any<Map<String, Any?>>() ?: emptyMap(), Mockito.anyString()
        )
    }

    private fun automaticAdmission(
        status: DiscoveryAdmissionStatus,
        reasons: List<AdmissionReason>
    ): AutomaticAdmissionResult = AutomaticAdmissionResult(
        status, reasons, emptyList(), "2026-10-04.1", Instant.parse("2026-10-04T02:00:00Z"),
        AdmissionConfigSnapshot(
            requireOrcid = true, requireValidEmail = true, requireDoctoralDegree = false,
            excludeChineseNationality = false, enableAgeFilter = false, maxAgeExclusive = 70,
            enableHIndexFilter = false, minHIndex = 5, enableCitationFilter = false, minCitationCount = 50,
            enableActivityFilter = false, recentYearsThreshold = 5
        )
    )

    private fun createService(
        props: ExpertDiscoveryProperties = discoveryProperties,
        executor: Executor = Executor { it.run() },
        openAlexProps: OpenAlexProperties = openAlexProperties,
        europePmcProps: EuropePmcProperties = EuropePmcProperties(),
        timeSource: PolicyTimeSource = PolicyTimeSource.SYSTEM,
        identityRepairService: DiscoveryIdentityRepairService? = null,
        personRegistrationService: DiscoveryPersonRegistrationService? = null,
        verificationRegistration: DiscoveryVerificationRegistrationService? = null,
        sampleCapture: DiscoverySampleCapture? = null,
        archiveCapture: DiscoveryPaperArchiveCapture? = null
    ): ExpertDiscoveryService {
        // 04：真实准入服务（判定走上面的策略桩；写入经 mock repository；投影经当前 indexWriterService）。
        discoveryReviewService = DiscoveryReviewService(
            reviewRepository, admissionPolicy, indexWriterService, restTemplate, esProperties,
            indexService, objectMapper,
            Clock.fixed(Instant.parse("2026-10-04T02:00:00Z"), java.time.ZoneOffset.UTC)
        )
        return ExpertDiscoveryService(
            europePmc, openAlexProvider, crossrefProvider, arxivProvider,
            pmcOaProvider, orcidProvider, coreProvider,
            emailValidationService, eligibilityService,
            indexWriterService, indexService, revalidationService, expertSearchService, expertClassificationService, restTemplate, esProperties,
            props, openAlexProps, objectMapper, progressStore, cursorRepository, enrichmentJobService,
            enrichmentJobRepository, executor, europePmcProps, timeSource, discoveryReviewService,
            identityRepairService, personRegistrationService, verificationRegistration, sampleCapture, archiveCapture
        )
    }

    /**
     * I-1/I-5/I-7：可控时间源。生产用 [PolicyTimeSource.SYSTEM]；这里把「计划 30 秒后回访」变成可断言的
     * 确定性事件，并记录每次等待切片（证明等待粒度 ≤100ms）。[realSleepMillisPerSlice] 让每个切片真的
     * 阻塞一小会儿，用于「等待期间取消」这类必须并发观察的场景。
     */
    private class FakeTime(
        var current: Instant = Instant.parse("2026-09-28T02:00:00Z"),
        private val realSleepMillisPerSlice: Long = 0L
    ) : PolicyTimeSource {
        val sleeps = java.util.concurrent.CopyOnWriteArrayList<Long>()

        override fun now(): Instant = synchronized(this) { current }

        override fun sleep(ms: Long) {
            if (ms < 0L) throw IllegalArgumentException("timeout value is negative")
            if (realSleepMillisPerSlice > 0L) Thread.sleep(realSleepMillisPerSlice)
            synchronized(this) {
                sleeps += ms
                current = current.plusMillis(ms)
            }
        }
    }

    private fun paper(pmcId: String, title: String, pubYear: Int = 2024) =
        PaperMetadata(pmcId = pmcId, pmid = "pmid-$pmcId", doi = "10.0/$pmcId",
            title = title, pubYear = pubYear, journal = "Nature",
            authors = listOf(PaperAuthor("John", "Smith", "0000-0001", "Oxford, UK")),
            source = "EUROPE_PMC")

    /** 内存游标表：读得到本轮写入，可断言最终落盘的检查点。 */
    private val storedCheckpoints = mutableMapOf<String, DiscoverySourceCursor>()
    private var cursorStoreInstalled = false

    private fun installInMemoryCursorStore() {
        if (cursorStoreInstalled) return
        cursorStoreInstalled = true
        Mockito.doAnswer { invocation ->
            val entity = invocation.getArgument(0) as DiscoverySourceCursor
            storedCheckpoints[entity.sourceName] = entity
            entity
        }.`when`(cursorRepository).save(Mockito.any(DiscoverySourceCursor::class.java))
        Mockito.doAnswer { invocation ->
            storedCheckpoints[invocation.getArgument<String>(0)]
        }.`when`(cursorRepository).findBySourceName(Mockito.anyString())
    }

    /** 预置一行 v2 检查点；未预置的 key 视为无检查点。 */
    private fun stubStoredCheckpoint(
        sourceName: String,
        cursor: String?,
        criteria: PaperSearchCriteria = PaperSearchCriteria(),
        exhausted: Boolean = false
    ) {
        installInMemoryCursorStore()
        val key = DiscoveryCheckpointCodec.sourceKey(sourceName, criteria)
        storedCheckpoints[key] = DiscoverySourceCursor(
            id = 1L,
            sourceName = key,
            cursorValue = DiscoveryCheckpointCodec.encode(cursor, exhausted)
        )
    }

    /** 本轮运行结束时该 key 落盘的检查点。 */
    private fun storedCheckpoint(key: String): SourceCheckpoint {
        val entry = storedCheckpoints[key]
        assertNotNull(entry, "没有为 key=$key 落盘任何检查点")
        return decodedCheckpoint(entry!!)
    }

    /** 该来源本轮最终落盘的行（持久化边界证据）。 */
    private fun storedRowFor(
        sourceName: String,
        criteria: PaperSearchCriteria = PaperSearchCriteria()
    ): DiscoverySourceCursor {
        val key = DiscoveryCheckpointCodec.sourceKey(sourceName, criteria)
        val entry = storedCheckpoints[key]
        assertNotNull(entry, "没有为 key=$key 落盘任何检查点")
        return entry!!
    }

    private fun storedCheckpointFor(
        sourceName: String,
        criteria: PaperSearchCriteria = PaperSearchCriteria()
    ): SourceCheckpoint = decodedCheckpoint(storedRowFor(sourceName, criteria))

    /**
     * 用 Answer 记录该来源真实收到的请求条件并返回固定结果。
     * Kotlin 声明的非空参数上 Mockito.any()/ArgumentCaptor.capture() 会插入空检查，故必须用 Answer。
     */
    private fun stubAndRecordRequests(
        source: AcademicDataSource,
        result: PaperSearchResult
    ): MutableList<PaperSearchCriteria> {
        val seen = mutableListOf<PaperSearchCriteria>()
        Mockito.doAnswer { invocation ->
            seen.add(invocation.getArgument(0) as PaperSearchCriteria)
            result
        }.`when`(source).searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())
        return seen
    }

    private fun runAndCapture(
        svc: ExpertDiscoveryService,
        criteria: PaperSearchCriteria = PaperSearchCriteria()
    ): Pair<DiscoveryResult, List<DiscoverySourceCursor>> {
        val captor = ArgumentCaptor.forClass(DiscoverySourceCursor::class.java)
        val result = svc.discover(criteria, "TEST", 42L)
        Mockito.verify(cursorRepository, Mockito.atLeastOnce()).save(captor.capture())
        return result to captor.allValues
    }
    private fun mockOpenAlex(): OpenAlexDataSource {
        val source = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn("OPENALEX").`when`(source).sourceName
        Mockito.doReturn("FULLTEXT_XML").`when`(source).emailExtractionMethod
        Mockito.doReturn(100).`when`(source).maxPapersPerSource
        Mockito.doReturn(source).`when`(openAlexProvider).getIfAvailable()
        DiscoveryMockHelper.stubExtractAuthorEmailsEmpty(source, "NO_EMAIL_IN_FULLTEXT")
        return source
    }

    private fun savedCheckpoints(saved: List<DiscoverySourceCursor>, sourceName: String): List<DiscoverySourceCursor> =
        saved.filter { it.sourceName.startsWith("$sourceName:v2:") }

    private fun decodedCheckpoint(entry: DiscoverySourceCursor): SourceCheckpoint {
        val decoded = DiscoveryCheckpointCodec.decode(entry.cursorValue)
        assertNotNull(decoded, "saved value must be a v2 envelope, was '${entry.cursorValue}'")
        return decoded!!
    }

    /** I-5：从进度详情的 `bySource` 里取该来源的唯一重试观察对象（空对象视为没有）。 */
    private fun retryOf(progress: TaskProgress, source: String): Map<*, *>? {
        val entry = bySourceEntry(progress, source) ?: return null
        return (entry["retry"] as? Map<*, *>)?.ifEmpty { null }
    }

    private fun stopReasonOf(progress: TaskProgress, source: String): String? =
        bySourceEntry(progress, source)?.get("stopReason") as? String

    private fun bySourceEntry(progress: TaskProgress, source: String): Map<*, *>? {
        val bySource = progress.details?.get("bySource") as? Map<*, *> ?: return null
        return bySource[source] as? Map<*, *>
    }

    /**
     * X-3：真实的晋升读投影实例（本计划不修改它的代码），只桩任务/日志/ES 三处读取。
     * ES 返回一条发现期间新收录的专家，因此 merge() 会真的重写 summaryText 里的晋升数字 ——
     * 这正是「更新数字但不得删掉等待提示」需要证明的路径。
     */
    private fun promotionProjection(): DiscoveryPromotionProgressService {
        val jobs = Mockito.mock(ExpertAcademicEnrichmentJobRepository::class.java)
        val verification = Mockito.mock(DiscoveryVerificationRepository::class.java)
        Mockito.`when`(verification.reportingPromotionDocuments(1L)).thenReturn(
            DiscoveryVerificationRepository.PromotionDocuments(emptySet(), emptyMap()))
        val executions = Mockito.mock(TaskExecutionRepository::class.java)
        val logs = Mockito.mock(TaskProgressLogRepository::class.java)
        val template = RestTemplate()
        val server = MockRestServiceServer.createServer(template)
        val start = LocalDateTime.of(2026, 9, 28, 2, 0, 0)
        Mockito.`when`(executions.findById(1L)).thenReturn(Optional.of(
            TaskExecution(1L, "EXPERT_DISCOVERY", "SCHEDULED", "RUNNING", null, null,
                startedAt = start, finishedAt = start.plusMinutes(20))
        ))
        Mockito.`when`(jobs.findDiscoveryDocuments(1L))
            .thenReturn(listOf(DiscoveryJobDocument("oa-1", "OPENALEX")))
        Mockito.`when`(logs.findTopByTaskTypeOrderByIdDesc("EXPERT_DISCOVERY"))
            .thenReturn(TaskProgressLog(
                id = 7L, taskType = "EXPERT_DISCOVERY", taskExecutionId = 1L, batchNumber = 0, status = "RUNNING"
            ))
        // 投影一次 `_mget` 同时查 CANDIDATE 与 APPLICATION 两层（每个 docId 两条），因此响应必须
        // 逐条对应，否则投影会因「响应不完整」安全退出、数字不会被改写。
        val docEntry = mapOf(
            "_id" to "oa-1", "found" to true,
            "_source" to mapOf("discoveredAt" to "2026-09-28 02:05:00", "tags" to listOf("discovered"))
        )
        val body = objectMapper.writeValueAsString(mapOf("docs" to listOf(docEntry, docEntry)))
        server.expect(MockRestRequestMatchers.requestTo("${esProperties.baseUrl}/_mget"))
            .andRespond(MockRestResponseCreators.withSuccess(body, MediaType.APPLICATION_JSON))
        return DiscoveryPromotionProgressService(jobs, verification, executions, logs, template, esProperties, objectMapper)
    }

    private fun stubSource(source: AcademicDataSource, name: String) {
        Mockito.doReturn(name).`when`(source).sourceName
        Mockito.doReturn("FULLTEXT_XML").`when`(source).emailExtractionMethod
        Mockito.doReturn(10).`when`(source).maxPapersPerSource
        // 不 stub searchPapers：Mockito 返回 null，discoverFromSource 以 batch == null 空批次退出，
        // bySource 条目仍会创建 —— 这足以验证 resolveEnabledSources 的启用集合。
    }

    /**
     * ORCID 双入口 stub（c4）：
     * - 发现循环走分页视图 [OrcidDataSource.searchOrcidPage]：首页返回给定封装，随后返回空页；
     * - 「按 orcid 反查邮箱」仍走记录视图 [OrcidDataSource.searchOrcidRecords]（保持改动前行为）。
     */
    private fun stubOrcid(
        orcid: OrcidDataSource,
        records: List<OrcidDataSource.OrcidRecord>,
        nextCursor: String? = null
    ) {
        DiscoveryMockHelper.stubOrcidSearchRecords(orcid, records)
        Mockito.doReturn(OrcidDataSource.OrcidSearchPage(records, nextCursor, records.size))
            .doReturn(OrcidDataSource.OrcidSearchPage(emptyList(), null, 0))
            .`when`(orcid).searchOrcidPage(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())
    }

    /** 真实 CORE 数据源 + 记录每次请求 body 的 RestTemplate（断在请求边界，而非内部调用）。 */
    private class StubCore(vararg responses: String, maxPapersPerSource: Int) {
        val requests = mutableListOf<Map<*, *>>()
        val source: CoreDataSource

        init {
            val mapper = ObjectMapper()
            val template = Mockito.mock(RestTemplate::class.java)
            var index = 0
            Mockito.doAnswer { invocation ->
                val entity = invocation.getArgument<Any>(2) as HttpEntity<*>
                requests.add(entity.body as Map<*, *>)
                val body = responses[minOf(index, responses.size - 1)]
                index++
                ResponseEntity.ok(mapper.readTree(body))
            }.`when`(template).exchange(
                Mockito.anyString(), Mockito.eq(HttpMethod.POST), Mockito.any(),
                Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
            source = CoreDataSource(
                template, CoreProperties(enabled = true, apiKey = "test-key", requestDelayMs = 0,
                    maxPapersPerSource = maxPapersPerSource),
                PlainTextEmailExtractor(), Mockito.mock(PdfEmailExtractor::class.java)
            )
        }
    }

    /** CORE 一页响应：[rawCount] 条结果（无 fullText，不会产出邮箱），[totalHits] 是供应商总命中数。 */
    private fun coreWorksBody(rawCount: Int, totalHits: Long): String {
        val root = objectMapper.createObjectNode()
        root.put("totalHits", totalHits)
        val results = root.putArray("results")
        for (i in 1..rawCount) {
            val node = results.addObject()
            node.put("doi", "10.1234/core.$i")
            node.put("title", "CORE Paper $i")
            node.put("yearPublished", 2020)
        }
        return objectMapper.writeValueAsString(root)
    }

    /** ORCID 一页响应：[rawCount] 条原始记录，只有第一条带公开邮箱（可选）。[institutionNames] 逐条可配置（I-1）。 */
    private fun orcidPageBody(
        rawCount: Int,
        publicEmail: String? = null,
        institutionNames: List<String> = listOf("Test University")
    ): String {
        val root = objectMapper.createObjectNode()
        val results = root.putArray("expanded-result")
        for (i in 1..rawCount) {
            val node = results.addObject()
            node.put("orcid-id", "0000-0001-%04d".format(i))
            node.put("given-names", "Test")
            node.put("family-names", "Expert$i")
            val emails = node.putArray("email")
            if (i == 1 && publicEmail != null) emails.add(publicEmail)
            val names = node.putArray("institution-name")
            institutionNames.forEach { names.add(it) }
        }
        return objectMapper.writeValueAsString(root)
    }

    /** 只首个请求返回 [firstBody]、其余返回空页的 ORCID 模板 stub（真实 [OrcidDataSource] 在此之上解析）。 */
    private fun orcidTemplate(firstBody: String): RestTemplate {
        val template = Mockito.mock(RestTemplate::class.java)
        var calls = 0
        Mockito.doAnswer { _ ->
            objectMapper.readTree(if (calls++ == 0) firstBody else """{"expanded-result": []}""")
        }.`when`(template).getForObject(
            Mockito.any(URI::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
        return template
    }

    /** 用真实 [OrcidDataSource]（唯一机构判定在来源解析层）跑一次 ORCID 发现并捕获 RAW/候选两层文档。 */
    private fun discoverOrcidAndCapture(
        institutionNames: List<String>,
        publicEmail: String
    ): Triple<DiscoveryResult, Map<String, Any?>, Map<String, Any?>> {
        val criteria = PaperSearchCriteria(
            pageSize = 100, subjectScope = SubjectScopeCatalog.RND_TARGET, sources = listOf("ORCID")
        )
        val template = orcidTemplate(orcidPageBody(1, publicEmail, institutionNames))
        Mockito.doReturn(OrcidDataSource(template, OrcidProperties(enabled = true, requestDelayMs = 0)))
            .`when`(orcidProvider).getIfAvailable()
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, publicEmail, EmailValidationResult(2, true))
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)
        DiscoveryMockHelper.stubIndexToRaw(indexWriterService, true)

        val rawDocs = mutableListOf<Map<String, Any?>>()
        Mockito.doAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            rawDocs.add(invocation.getArgument(1) as Map<String, Any?>)
            true
        }.`when`(indexWriterService).indexToRaw(Mockito.anyString(), Mockito.anyMap())

        // 04：晋升走统一准入的投影接缝（mock writer），捕获投影所用的 RAW 源快照。
        val candidateDocs = mutableListOf<Map<String, Any?>>()
        captureProjectedCandidate(candidateDocs)

        val result = createService(c4Props()).discover(criteria, "TEST", 42L)
        assertEquals(1, result.stats.bySource["ORCID"]?.indexed, "该页的 1 位专家必须被收录")
        assertEquals(1, result.stats.bySource["ORCID"]?.promoted, "资格通过后必须晋升候选")
        return Triple(result, rawDocs.single(), candidateDocs.single())
    }

    private fun urlStart(url: String): String = url.substringAfter("&start=").substringBefore("&")

    private fun urlQuery(url: String): String =
        java.net.URLDecoder.decode(url.substringAfter("?q=").substringBefore("&"), "UTF-8")

    @Test
    @ExtendWith(OutputCaptureExtension::class)
    fun `discovery separates missing ownership from invalid email and accepts parsed identity without proof`(output: CapturedOutput) {
        val svc = createService()
        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(paper("PMC-BLOCK", "Ownership")), null, 1))
        DiscoveryMockHelper.stubExtractAuthorEmails(europePmc, listOf(
            AuthorEmail("guess@example.org", null, null, false, null, null),
            AuthorEmail("invalid@example.org", "Invalid", "Owner", true, null, null),
            AuthorEmail("hanlei1974@sina.com", "New", "Name", true, null, null)))
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "hanlei1974@sina.com", EmailValidationResult(3, true))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "invalid@example.org", EmailValidationResult(0, false))
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        DiscoveryMockHelper.stubIndexToRaw(indexWriterService, true)
        DiscoveryMockHelper.stubEsCandidatePut(restTemplate, true)
        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L)
        assertEquals(1, result.stats.indexed)
        assertEquals(1, result.stats.promoted)
        assertEquals(1, result.stats.bySource.getValue("EUROPE_PMC").filterReasons["IDENTITY_UNRESOLVED"])
        assertTrue(output.out.contains("过滤（含身份未确认） 1, 过滤原因 {IDENTITY_UNRESOLVED=1}"))
        assertFalse(output.out.contains("资格淘汰"))
        assertEquals(1, result.stats.filtered)
        assertEquals(1, result.stats.emailRejected)
        assertEquals(1, result.stats.bySource.getValue("EUROPE_PMC").emailsValid)
        val rejectsMethod = ExpertDiscoveryService::class.java.getDeclaredMethod("snapshotRejectReasons", com.weibo.talentintroduction.discovery.domain.SourceStats::class.java)
        rejectsMethod.isAccessible = true
        val reasons = rejectsMethod.invoke(svc, result.stats.bySource.getValue("EUROPE_PMC")) as Map<*, *>
        assertEquals(1, reasons["EMAIL_INVALID"])
        assertEquals(1, reasons["IDENTITY_UNRESOLVED"])
        assertFalse(result.stats.bySource.getValue("EUROPE_PMC").failureReasons.containsKey("IDENTITY_DELETED_BLOCKED"))
        Mockito.verify(indexWriterService, Mockito.times(1)).indexToRaw(Mockito.anyString(), Mockito.anyMap())
    }

    private fun installRealIndexWriter() {
        indexWriterService = ExpertIndexWriterService(restTemplate, esProperties, indexService, objectMapper,
            Mockito.mock(com.weibo.talentintroduction.expert.service.ExpertPromotionAuditService::class.java),
            Mockito.mock(com.weibo.talentintroduction.campaign.repository.ExpertContactRepository::class.java))
    }

    /** Real ES writer and controlled storage transport, including atomic conflicts and email dedup. */
    private fun installOwnershipStorage(): MutableMap<String, Map<String, Any?>> {
        val docs = linkedMapOf<String, Map<String, Any?>>()
        installRealIndexWriter()
        Mockito.doAnswer { invocation ->
            val url = invocation.getArgument<String>(0)
            assertTrue(url.endsWith("?op_type=create"), url)
            if (docs.containsKey(url)) throw HttpClientErrorException(HttpStatus.CONFLICT)
            @Suppress("UNCHECKED_CAST")
            val doc = (invocation.getArgument<Any>(2) as HttpEntity<*>).body as Map<String, Any?>
            docs[url] = doc
            ResponseEntity.ok(objectMapper.readTree("{}"))
        }.`when`(restTemplate).exchange(Mockito.anyString(), Mockito.eq(HttpMethod.PUT), Mockito.any(), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        Mockito.doAnswer { invocation ->
            val query = objectMapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>((invocation.getArgument<Any>(2) as HttpEntity<*>).body)
            val email = query.path("query").path("term").path("email").asText()
            val matched = docs.entries.firstOrNull { it.value["email"] == email }
            val hit = matched?.let { mapOf("_id" to it.key.substringAfter("/_doc/").substringBefore('?'), "_source" to it.value) }
            ResponseEntity.ok(objectMapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(mapOf("hits" to mapOf(
                "total" to mapOf("value" to if (hit == null) 0 else 1), "hits" to listOfNotNull(hit)))))
        }.`when`(restTemplate).exchange(Mockito.contains("/_search"), Mockito.eq(HttpMethod.POST), Mockito.any(), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)
        // 04：投影先复读候选（create-only 的 409 语义）；本夹具的候选由 PUT 建立，复读一律 404。
        Mockito.doThrow(HttpClientErrorException(HttpStatus.NOT_FOUND))
            .`when`(restTemplate).exchange(
                Mockito.contains("/orcid_info_candidate/_doc/"), Mockito.eq(HttpMethod.GET),
                Mockito.any(), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        return docs
    }

    private fun ownershipEnvelope(paper: PaperMetadata): QueuedItemEnvelope {
        val json = objectMapper.writeValueAsString(paper)
        return QueuedItemEnvelope(paper.source, paper.doi ?: "test", "DOI", "PAPER", 1, json, json.toByteArray().size.toLong(), true)
    }

    @Test
    fun `real OpenAlex PMC metadata flows through XML parser and isolated consumer`() {
        val archive = requireNotNull(javaClass.getResourceAsStream("/discovery/xml-route-recall.zip")).use { it.readBytes() }
        fun fixture(suffix: String): ByteArray = java.util.zip.ZipInputStream(archive.inputStream()).use { zip ->
            generateSequence { zip.nextEntry }.first { it.name.endsWith(suffix) }
            zip.readBytes()
        }
        val workBytes = fixture("round2/openalex-pmc-work.json")
        val xmlBytes = fixture("round2/PMC7759461.xml")
        val work = objectMapper.readTree(workBytes)
        val apiResponse = objectMapper.createObjectNode().apply {
            putObject("meta").put("count", 1)
            putArray("results").add(work)
        }
        Mockito.`when`(
            restTemplate.exchange(Mockito.anyString(), Mockito.eq(HttpMethod.GET),
                Mockito.nullable(HttpEntity::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        ).thenReturn(ResponseEntity.ok(apiResponse))
        val props = openAlexProperties.copy(requestDelayMs = 0)
        val source = OpenAlexDataSource(restTemplate, props, europePmc,
            Mockito.mock(PdfEmailExtractor::class.java), Mockito.mock(UnpaywallClient::class.java))
        val paper = source.searchPapers(PaperSearchCriteria()).papers.single()
        val metadataUrls = Mockito.mockingDetails(restTemplate).invocations
            .filter { it.method.name == "exchange" && it.arguments.getOrNull(1) == HttpMethod.GET }
            .map { it.arguments.first() as String }
        assertEquals(1, metadataUrls.size)

        assertEquals("PMC7759461", paper.pmcId)

        val parsed = JatsXmlEmailParser.parse(xmlBytes)
        val parsedByEmail = parsed.associateBy { it.email }
        assertEquals(3, parsedByEmail.keys.intersect(setOf(
            "millman@berkeley.edu", "stefanv@berkeley.edu", "ralf.gommers@gmail.com"
        )).size)
        val xmlRequests = mutableListOf<String>()
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { request ->
            xmlRequests += "${request.requestMethod} ${request.requestURI.path}"
            val bytes = if (request.requestURI.path == "/PMC7759461/fullTextXML") xmlBytes else ByteArray(0)
            request.sendResponseHeaders(if (bytes.isNotEmpty()) 200 else 404, bytes.size.toLong())
            request.responseBody.use { it.write(bytes) }
        }
        server.start()
        val enriched = try {
            val xmlSource = EuropePmcDataSource(RestTemplate(), EuropePmcProperties(
                baseUrl = "http://127.0.0.1:${server.address.port}", requestDelayMs = 0, maxRetries = 0))
            val routed = OpenAlexDataSource(restTemplate, props, xmlSource,
                Mockito.mock(PdfEmailExtractor::class.java), Mockito.mock(UnpaywallClient::class.java))
            routed.extractAuthorEmails(paper, Instant.now().plusSeconds(30))
        } finally {
            server.stop(0)
        }
        assertEquals(listOf("GET /PMC7759461/fullTextXML"), xmlRequests)

        assertEquals(setOf("millman@berkeley.edu", "stefanv@berkeley.edu", "ralf.gommers@gmail.com"),
            enriched.emails.map { it.email }.toSet())
        assertEquals("FULLTEXT_XML", enriched.methodUsed)
        assertEquals(xmlRequests.size, enriched.httpRequests)
        assertNull(enriched.emails.single { it.email == "millman@berkeley.edu" }.openAlexAuthorId)

        val docs = installOwnershipStorage()
        val service = createService()
        enriched.emails.forEach {
            DiscoveryMockHelper.stubValidateEmail(emailValidationService, it.email, EmailValidationResult(3, true))
        }
        val envelope = ownershipEnvelope(paper.copy(source = "OPENALEX"))
        val consumed = service.consumeQueuedItem(envelope, objectMapper.writeValueAsString(
            enriched.copy(identityRuleVersion = DiscoveryIdentity.EXTRACTION_VERSION)), DiscoveryVerificationExecution(null))
        assertTrue(consumed.succeeded)
        assertEquals(3, consumed.indexedExperts)
        assertEquals(3, consumed.promoted)
        assertEquals(3, docs.keys.count { it.contains("/orcid_info/") })
        assertEquals(3, docs.keys.count { it.contains("/orcid_info_candidate/") })
        val validationCalls = Mockito.mockingDetails(emailValidationService).invocations.count {
            it.method.name == "validate"
        }
        assertEquals(3, validationCalls)

        val rawWritesBeforeOldVersion = docs.keys.count { it.contains("/orcid_info/") }

        val old = service.consumeQueuedItem(envelope, """{"emails":[],"methodUsed":"FULLTEXT_XML","identityRuleVersion":20260927}""", DiscoveryVerificationExecution(null))
        assertEquals("IDENTITY_EXTRACTION_VERSION_UNSUPPORTED", old.unrecoverableReason)
        assertEquals(rawWritesBeforeOldVersion, docs.keys.count { it.contains("/orcid_info/") })
        val report = objectMapper.createObjectNode().apply {
            put("task", "child-04")
            put("paper", paper.doi)
            put("pmcId", paper.pmcId)
            put("firstFulltextRoute", enriched.methodUsed)
            put("xmlHttpRequests", enriched.httpRequests)
            put("xmlFixtureSha256", java.security.MessageDigest.getInstance("SHA-256").digest(xmlBytes)
                .joinToString("") { "%02x".format(it) })
            put("metadataFixtureSha256", java.security.MessageDigest.getInstance("SHA-256").digest(workBytes)
                .joinToString("") { "%02x".format(it) })
            put("parsedContacts", objectMapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(
                enriched.emails.map { mapOf("email" to it.email, "givenNames" to it.givenNames,
                    "familyNames" to it.familyNames, "orcidId" to it.orcidId, "openAlexAuthorId" to it.openAlexAuthorId) }))
            put("consumerSucceeded", consumed.succeeded)
            put("consumerIndexedExperts", consumed.indexedExperts)
            put("consumerPromoted", consumed.promoted)
            put("rawDocuments", docs.keys.count { it.contains("/orcid_info/") })
            put("candidateDocuments", docs.keys.count { it.contains("/orcid_info_candidate/") })
            put("oldVersionTerminalReason", old.unrecoverableReason)
            put("rawDocumentsBeforeOldVersion", rawWritesBeforeOldVersion)
            put("rawDocumentsAfterOldVersion", docs.keys.count { it.contains("/orcid_info/") })
            put("metadataRequestCount", metadataUrls.size)
            put("metadataRequestUrls", objectMapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(metadataUrls))
            put("xmlRequests", objectMapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(xmlRequests))
            put("emailValidationCalls", validationCalls)
        }
        val boundaryCases = isolatedXmlBoundaryCases(paper)
        val versionCases = isolatedCachedVersionCases(paper, enriched)
        report.set<com.fasterxml.jackson.databind.JsonNode>("boundaryCases", objectMapper.valueToTree(
            boundaryCases + mapOf("case" to "pausedQueuedItem",
                "tickSkipReason" to versionCases.last()["tickSkipReason"],
                "rawCreateRequests" to versionCases.last()["rawCreateRequests"],
                "candidateCreateRequests" to versionCases.last()["candidateCreateRequests"],
                "rawDocuments" to versionCases.last()["rawDocuments"],
                "candidateDocuments" to versionCases.last()["candidateDocuments"])))
        report.set<com.fasterxml.jackson.databind.JsonNode>("versionCases", objectMapper.valueToTree(versionCases))
        val reportPath = java.nio.file.Paths.get("target/discovery-plan-acceptance/04.json")
        java.nio.file.Files.createDirectories(reportPath.parent)
        java.nio.file.Files.write(reportPath, objectMapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(report))
    }

    private fun isolatedXmlBoundaryCases(paper: PaperMetadata): List<Map<String, Any?>> {
        val reports = mutableListOf<Map<String, Any?>>()
        val owner = verifiedAuthorEmail("owner@example.org", "Jane", "Doe", true, null, null)
        val sameName = JatsXmlEmailParser.parse("""<article><front><article-meta><contrib-group>
            <contrib><name><given-names>Jane</given-names><surname>Doe</surname></name><email>owner@example.org</email></contrib>
            <contrib><name><given-names>Jane</given-names><surname>Doe</surname></name><email>second@example.org</email></contrib>
            </contrib-group></article-meta></front></article>""")
        val twoEmails = JatsXmlEmailParser.parse("""<article><front><article-meta><contrib-group>
            <contrib><name><given-names>Jane</given-names><surname>Doe</surname></name>
              <email>owner@example.org</email><email>third@example.org</email></contrib>
            </contrib-group></article-meta></front></article>""")
        assertEquals(2, sameName.size)
        assertEquals(2, twoEmails.size)
        val cases = linkedMapOf(
            "unknownIdentity" to listOf(owner.copy(givenNames = null, familyNames = null, identityEvidence = null)),
            "invalidEmail" to listOf(owner),
            "ineligible" to listOf(owner),
            "qualified" to listOf(owner),
            "duplicate" to listOf(owner),
            "sameNameDifferentEmails" to sameName,
            "twoExplicitEmails" to twoEmails
        )
        for ((name, contacts) in cases) {
            setUp()
            val docs = installOwnershipStorage()
            val service = createService()
            contacts.forEach {
                DiscoveryMockHelper.stubValidateEmail(emailValidationService, it.email,
                    EmailValidationResult(if (name == "invalidEmail") 0 else 3, name != "invalidEmail"))
            }
            if (name == "ineligible") DiscoveryMockHelper.stubEligibilityFalse(eligibilityService, listOf("TEST_INELIGIBLE"))
            val payload = objectMapper.writeValueAsString(currentExtraction(contacts, "FULLTEXT_XML"))
            val envelope = ownershipEnvelope(paper.copy(source = "OPENALEX",
                doi = "10.04/$name", authors = emptyList()))
            val first = service.consumeQueuedItem(envelope, payload, DiscoveryVerificationExecution(null))
            val original = docs.toMap()
            val second = if (name == "duplicate") service.consumeQueuedItem(envelope, objectMapper.writeValueAsString(currentExtraction(
                listOf(owner.copy(givenNames = "Changed")), "FULLTEXT_XML")), DiscoveryVerificationExecution(null)) else null
            val validationCalls = Mockito.mockingDetails(emailValidationService).invocations.count { it.method.name == "validate" }
            val rawRequests = Mockito.mockingDetails(restTemplate).invocations.count {
                it.method.name == "exchange" && it.arguments.getOrNull(1) == HttpMethod.PUT &&
                    (it.arguments.firstOrNull() as? String)?.contains("/orcid_info/_doc/") == true
            }
            val candidateRequests = Mockito.mockingDetails(restTemplate).invocations.count {
                it.method.name == "exchange" && it.arguments.getOrNull(1) == HttpMethod.PUT &&
                    (it.arguments.firstOrNull() as? String)?.contains("/orcid_info_candidate/_doc/") == true
            }
            reports += mapOf(
                "case" to name, "inputContacts" to contacts.map {
                    mapOf("email" to it.email, "givenNames" to it.givenNames,
                        "familyNames" to it.familyNames, "identityEvidence" to it.identityEvidence) },
                "validationCalls" to validationCalls, "rawCreateRequests" to rawRequests,
                "candidateCreateRequests" to candidateRequests, "indexed" to first.indexedExperts,
                "promoted" to first.promoted, "failureReasons" to first.failureReasons,
                "duplicateFailureReasons" to second?.failureReasons,
                "documentsBeforeReplay" to original.entries.map { (key, doc) ->
                    mapOf("document" to key, "email" to doc["email"], "givenNames" to doc["givenNames"]) },
                "documentsAfterReplay" to docs.entries.map { (key, doc) ->
                    mapOf("document" to key, "email" to doc["email"], "givenNames" to doc["givenNames"]) },
                "unchangedOnReplay" to (if (second == null) null else original == docs)
            )
            when (name) {
                "unknownIdentity" -> { assertEquals(0, validationCalls); assertEquals(0, rawRequests) }
                "invalidEmail" -> { assertEquals(1, validationCalls); assertEquals(0, rawRequests) }
                "ineligible" -> { assertEquals(1, rawRequests); assertEquals(0, candidateRequests) }
                "qualified" -> { assertEquals(1, rawRequests); assertEquals(1, candidateRequests) }
                "duplicate" -> { assertEquals(1, rawRequests); assertEquals(original, docs) }
                else -> { assertEquals(2, rawRequests); assertEquals(2, candidateRequests) }
            }
        }
        return reports
    }

    private fun isolatedCachedVersionCases(paper: PaperMetadata, extraction: EmailExtractionOutcome,
        previousVersion: Int = 20260927): List<Map<String, Any?>> {
        val cases = mutableListOf<Map<String, Any?>>()
        val expectedOwned = extraction.emails.count { it.givenNames != null && it.familyNames != null }
        for (version in listOf(DiscoveryIdentity.EXTRACTION_VERSION, previousVersion, null)) {
            setUp()
            val docs = installOwnershipStorage()
            val source = mockOpenAlex()
            val discovery = createService()
            extraction.emails.forEach {
                DiscoveryMockHelper.stubValidateEmail(emailValidationService, it.email, EmailValidationResult(3, true))
            }
            val paused = version == null
            val criteria = PaperSearchCriteria(sources = listOf("OPENALEX"), subjectScope = SubjectScopeCatalog.RND_TARGET)
            val now = Instant.now()
            val stream = com.weibo.talentintroduction.discovery.repository.StreamRow(
                id = 10L, pipelineId = 1L, queryHash = discovery.queueQueryHash("OPENALEX", criteria),
                source = "OPENALEX", epoch = 1L, criteriaJson = objectMapper.writeValueAsString(criteria),
                cursorValue = when (extraction.methodUsed) {
                    "PDF_PARSE" -> "CACHED_PDF"
                    "HTML_FALLBACK" -> "CACHED_HTML"
                    else -> "CACHED_XML"
                },
                cursorState = com.weibo.talentintroduction.discovery.repository.StreamCursorState.EXHAUSTED,
                nextAttemptAt = null, leaseToken = null, leaseUntil = null, sourceError = null,
                queuedPapers = 1, queuedRecords = 0, processedPapers = 0, processedRecords = 0,
                indexedExperts = 0, duplicateExperts = 0, failedItems = 0
            )
            var pipelineRow = com.weibo.talentintroduction.discovery.repository.PipelineRow(
                desiredState = if (paused) com.weibo.talentintroduction.discovery.repository.PipelineDesiredState.PAUSED
                    else com.weibo.talentintroduction.discovery.repository.PipelineDesiredState.RUNNING,
                phase = com.weibo.talentintroduction.discovery.repository.PipelinePhase.QUEUED,
                criteriaJson = objectMapper.writeValueAsString(criteria), criteriaVersion = PIPELINE_CRITERIA_VERSION,
                queryHash = "isolated-version-$version", generation = 1L,
                ownerToken = null, ownerUntil = null, executionId = null, windowUntil = null,
                nextWakeAt = null, waitReason = null, rawScanDone = true,
                queuedPapers = 1, queuedRecords = 0, processedPapers = 0, processedRecords = 0,
                indexedExperts = 0, duplicateExperts = 0, failedItems = 0, activeCount = 1,
                payloadBytes = 0, reservedResultBytes = 0, capacityPaused = false
            )
            val cached = extraction.copy(identityRuleVersion = version ?: DiscoveryIdentity.EXTRACTION_VERSION)
            val metadata = paper.copy(source = "OPENALEX")
            val payload = objectMapper.writeValueAsString(metadata)
            val job = com.weibo.talentintroduction.discovery.repository.JobRow(
                id = 20L, streamId = stream.id, itemKey = metadata.doi ?: "PMC7759461",
                identityQuality = "DOI", unit = "PAPER", payloadVersion = 1, priority = 1,
                metadataJson = payload, extractionJson = objectMapper.writeValueAsString(cached),
                payloadBytes = payload.toByteArray().size.toLong(), reservedResultBytes = 0,
                status = com.weibo.talentintroduction.discovery.repository.QueueJobStatus.PENDING,
                attempts = 0, nextAttemptAt = now.minusSeconds(1), leaseToken = null, leaseUntil = null,
                generation = 1L, lastError = null
            )
            val store = Mockito.mock(com.weibo.talentintroduction.discovery.repository.DiscoveryPaperQueueStore::class.java)
            var terminal: String? = null
            var terminalReason: String? = null
            Mockito.doAnswer { pipelineRow }.`when`(store).findPipeline()
            Mockito.doReturn(listOf(stream)).`when`(store).findStreams(1L)
            Mockito.doReturn(stream).`when`(store).ensureStream(Mockito.anyLong(), Mockito.anyString(),
                Mockito.anyString(), Mockito.anyLong(), Mockito.anyString(), Mockito.any(Instant::class.java) ?: now)
            Mockito.doAnswer { if (terminal == null) job else null }.`when`(store)
                .nextDueJob(Mockito.anyList<Long>(), Mockito.anyBoolean(), Mockito.any(Instant::class.java) ?: now)
            assertNotNull(store.nextDueJob(listOf(stream.id), true, now), "cached job must be due in isolated store")
            Mockito.doReturn(true).`when`(store).claimOwner(Mockito.anyString(),
                Mockito.any(Instant::class.java) ?: now, Mockito.any(Instant::class.java) ?: now,
                Mockito.any(Instant::class.java) ?: now)
            Mockito.doAnswer { call ->
                pipelineRow = pipelineRow.copy(executionId = call.getArgument(1))
                1
            }.`when`(store).bindExecutionId(Mockito.anyString(), Mockito.anyLong(), Mockito.any(Instant::class.java) ?: now)
            Mockito.doReturn(true).`when`(store).claimJob(Mockito.anyLong(), Mockito.anyString(),
                Mockito.any(Instant::class.java) ?: now, Mockito.anyLong(), Mockito.any(Instant::class.java) ?: now)
            Mockito.doAnswer { call ->
                pipelineRow = pipelineRow.copy(phase = call.getArgument(1), waitReason = call.getArgument(2))
                1
            }.`when`(store).releaseOwner(Mockito.anyString(), Mockito.anyString(), Mockito.anyString(),
                Mockito.nullable(Instant::class.java), Mockito.any(Instant::class.java) ?: now)
            Mockito.doAnswer {
                pipelineRow = pipelineRow.copy(phase = com.weibo.talentintroduction.discovery.repository.PipelinePhase.DRAINED)
                true
            }.`when`(store).markDrained(Mockito.any(Instant::class.java) ?: now)
            Mockito.doAnswer { call ->
                terminal = call.getArgument(3)
                terminalReason = call.getArgument(6)
                pipelineRow = pipelineRow.copy(activeCount = 0, failedItems = 1)
                com.weibo.talentintroduction.discovery.repository.CompletionOutcome(true, 1, 0)
            }.`when`(store).completeJob(Mockito.anyLong(), Mockito.anyString(), Mockito.anyLong(),
                Mockito.anyString(), Mockito.anyInt(), Mockito.any(Instant::class.java) ?: now,
                Mockito.anyString(), Mockito.any(Instant::class.java) ?: now)
            Mockito.doAnswer { call ->
                terminal = com.weibo.talentintroduction.discovery.repository.QueueJobStatus.SUCCEEDED
                pipelineRow = pipelineRow.copy(activeCount = 0, indexedExperts = call.getArgument<Int>(3).toLong())
                com.weibo.talentintroduction.discovery.repository.CompletionOutcome(true, 0, call.getArgument(3))
            }.`when`(store).completeJobWithExperts(Mockito.anyLong(), Mockito.anyString(), Mockito.anyLong(),
                Mockito.anyInt(), Mockito.anyInt(), Mockito.anyInt(), Mockito.any(Instant::class.java) ?: now,
                Mockito.any(Instant::class.java) ?: now)
            val task = Mockito.mock(com.weibo.talentintroduction.task.service.TaskExecutionService::class.java)
            var window: PipelineWindowResult? = null
            Mockito.doAnswer { call ->
                val onStarted = call.getArgument<((Long) -> Unit)?>(3)
                onStarted?.invoke(77L)
                val result = call.getArgument<() -> PipelineWindowResult>(5)()
                window = result
                Pair(com.weibo.talentintroduction.task.domain.TaskExecution(
                    id = 77L, taskType = DISCOVERY_PIPELINE_TASK_TYPE, triggerType = "PIPELINE",
                    status = result.taskFinalStatus ?: "SUCCESS", requestPayload = null, resultSummary = null,
                    successCount = result.taskSuccessCount, failureCount = result.taskFailureCount,
                    startedAt = LocalDateTime.now()), result)
            }.`when`(task).runAndRecordWithResult<PipelineWindowResult>(
                Mockito.anyString(), Mockito.anyString(), Mockito.any(Any::class.java) ?: emptyMap<String, Any>(),
                Mockito.any(), Mockito.any(), Mockito.any<() -> PipelineWindowResult>() ?: { error("unused") })
            val settings = discoveryProperties.copy(pipelineEnabled = true, timeBudget = Duration.ofSeconds(10))
            val pipelineProgress = TaskProgressStore(
                Mockito.mock(com.weibo.talentintroduction.task.repository.TaskProgressLogRepository::class.java), objectMapper)
            val pipeline = DiscoveryPipelineService(store, discovery, task, pipelineProgress, settings,
                objectMapper, com.weibo.talentintroduction.config.OpenAlexRequestPolicy(OpenAlexProperties(enabled = false)),
                Executor { it.run() }, Executor { it.run() }, Executor { it.run() },
                object : PipelineTimeSource { override fun now(): Instant = now })
            val checkpointBefore = store.findStreams(1L).single().cursorValue
            val tick = pipeline.tick()
            val checkpointAfter = store.findStreams(1L).single().cursorValue
            val rawRequests = Mockito.mockingDetails(restTemplate).invocations.count {
                it.method.name == "exchange" && it.arguments.getOrNull(1) == HttpMethod.PUT &&
                    (it.arguments.firstOrNull() as? String)?.contains("/orcid_info/_doc/") == true
            }
            val candidateRequests = Mockito.mockingDetails(restTemplate).invocations.count {
                it.method.name == "exchange" && it.arguments.getOrNull(1) == HttpMethod.PUT &&
                    (it.arguments.firstOrNull() as? String)?.contains("/orcid_info_candidate/_doc/") == true
            }
            cases += mapOf(
                "cachedExtractionVersion" to cached.identityRuleVersion,
                "evidenceVersion" to DiscoveryIdentity.VERSION,
                "checkpointBefore" to checkpointBefore, "checkpointAfter" to checkpointAfter,
                "checkpointState" to store.findStreams(1L).single().cursorState,
                "pipelinePhaseAfter" to store.findPipeline()?.phase,
                "tickDispatched" to tick.dispatched, "tickSkipReason" to tick.skipReason,
                "jobTerminal" to terminal, "jobTerminalReason" to terminalReason,
                "windowTermination" to window?.terminationReason,
                "rawCreateRequests" to rawRequests, "candidateCreateRequests" to candidateRequests,
                "rawDocuments" to docs.keys.count { it.contains("/orcid_info/") },
                "candidateDocuments" to docs.keys.count { it.contains("/orcid_info_candidate/") },
                "sourceExtractionCalls" to Mockito.mockingDetails(source).invocations.count { it.method.name == "extractAuthorEmails" },
                "xmlExtractionCalls" to Mockito.mockingDetails(source).invocations.count { it.method.name == "extractAuthorEmails" }
            )
            if (!paused) assertTrue(tick.dispatched && window != null, "cached pipeline window must execute")
            assertEquals(checkpointBefore, checkpointAfter)
            when {
                paused -> {
                    assertEquals(PipelineTickSkipReason.PAUSED, tick.skipReason)
                    assertNull(terminal)
                    assertEquals(0, rawRequests)
                    assertEquals(0, candidateRequests)
                }
                version == DiscoveryIdentity.EXTRACTION_VERSION -> {
                    assertEquals(com.weibo.talentintroduction.discovery.repository.QueueJobStatus.SUCCEEDED, terminal)
                    assertEquals(expectedOwned, rawRequests)
                    assertEquals(expectedOwned, candidateRequests)
                }
                else -> {
                    assertEquals(com.weibo.talentintroduction.discovery.repository.QueueJobStatus.FAILED, terminal)
                    assertEquals("IDENTITY_EXTRACTION_VERSION_UNSUPPORTED", terminalReason)
                    assertEquals(0, rawRequests)
                    assertEquals(0, candidateRequests)
                }
            }
            Mockito.verify(source, Mockito.never()).extractAuthorEmails(Mockito.any(PaperMetadata::class.java) ?: metadata)
        }
        return cases
    }

    @Test
    fun `original tail contacts pass consumer and isolated pipeline with bounded link clues`() {
        val archive = requireNotNull(javaClass.getResourceAsStream("/discovery/pdf-contact-coverage.zip")).readBytes()
        val members = mutableMapOf<String, ByteArray>()
        java.util.zip.ZipInputStream(archive.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                members[entry.name] = zip.readBytes()
            }
        }
        val sha256: (ByteArray) -> String = { bytes ->
            java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        }
        val manifest = objectMapper.readTree(requireNotNull(members["manifest.json"]))
        val links = objectMapper.readTree(requireNotNull(members["missed-pdf-links.json"]))
        assertEquals(11, links.size())
        val docs = installOwnershipStorage()
        val service = createService()
        val cases = mutableListOf<Map<String, Any?>>()
        val observedLinks = mutableListOf<Map<String, Any?>>()
        val pageSelector = PdfEmailExtractor(restTemplate, PlainTextEmailExtractor(),
            com.weibo.talentintroduction.config.PdfExtractionProperties(),
            com.weibo.talentintroduction.config.BoundedFulltextHttp)
        var qualifiedPaper: PaperMetadata? = null
        var qualifiedExtraction: EmailExtractionOutcome? = null
        var mismatchedIndexed: Int? = null
        var downloadRequests = 0
        for (id in listOf("W4288039037", "W4292779060", "W4385245566", "W4293584584")) {
            val pdfPath = "sources/$id/source.pdf"
            val metadataPath = "sources/$id/metadata.json"
            val pdf = requireNotNull(members[pdfPath])
            val metadataBytes = requireNotNull(members[metadataPath])
            assertEquals(manifest.path("members").path(pdfPath).path("sha256").asText(), sha256(pdf))
            assertEquals(manifest.path("members").path(metadataPath).path("sha256").asText(), sha256(metadataBytes))
            val metadata = objectMapper.readTree(metadataBytes)
            val authors = metadata.path("authorships").map {
                val author = it.path("author")
                val name = author.path("display_name").asText()
                PaperAuthor(name.substringBeforeLast(' '), name.substringAfterLast(' '),
                    author.path("orcid").asText(null), null, it.path("is_corresponding").asBoolean(),
                    openAlexAuthorId = author.path("id").asText(null))
            }
            val paper = PaperMetadata(null, null, metadata.path("doi").asText().removePrefix("https://doi.org/"),
                metadata.path("title").asText(), metadata.path("publication_year").asInt(), null, authors, "OPENALEX")
            val parsed = extractOwnershipContent(pdf, org.springframework.http.MediaType.APPLICATION_PDF, authors)
            assertEquals("PDF_PARSE", parsed.methodUsed, id)
            assertEquals(1, parsed.httpRequests, id)
            downloadRequests += parsed.httpRequests
            val selectedPages = org.apache.pdfbox.pdmodel.PDDocument.load(pdf).use { document ->
                val pages = pageSelector.selectedPages(document.numberOfPages)
                for (page in pages) for (annotation in document.getPage(page - 1).annotations) {
                    val uri = ((annotation as? org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink)
                        ?.action as? org.apache.pdfbox.pdmodel.interactive.action.PDActionURI)?.uri ?: continue
                    if (uri.startsWith("mailto:", ignoreCase = true))
                        observedLinks += mapOf("paper" to id, "page" to page, "uri" to uri)
                }
                pages
            }
            val expectedUris = links.filter { it.path("paper").asText() == id }.map { it.path("uri").asText() }
            val actualUris = observedLinks.filter { it["paper"] == id }.map { it["uri"] as String }
            assertTrue(actualUris.containsAll(expectedUris), "$id original PDF mailto annotations")
            val clues = actualUris.map { it.removePrefix("mailto:") }
            for (clue in clues) assertEquals(1, parsed.emails.count { it.email == clue }, "$id $clue")
            if (id == "W4288039037") {
                val expected = mapOf(
                    "salvatore.cuomo@unina.it" to "Salvatore Cuomo",
                    "vincenzo.schianodicola@unina.it" to "Vincenzo Schiano Di Cola",
                    "fabio.giampaolo@unina.it" to "Fabio Giampaolo",
                    "grozza@sissa.it" to "Gianluigi Rozza",
                    "mara4513@colorado.edu" to "Maziar Raissi"
                )
                assertEquals(listOf(1, 2, 62), selectedPages)
                for ((email, name) in expected) {
                    val owned = parsed.emails.single { it.email == email }
                    assertEquals(name, "${owned.givenNames} ${owned.familyNames}")
                    assertTrue(DiscoveryIdentity.validEvidence(owned.identityEvidence))
                    DiscoveryMockHelper.stubValidateEmail(emailValidationService, email, EmailValidationResult(3, true))
                }
                qualifiedPaper = paper
                qualifiedExtraction = parsed.copy(identityRuleVersion = DiscoveryIdentity.EXTRACTION_VERSION)
                val result = service.consumeQueuedItem(ownershipEnvelope(paper), objectMapper.writeValueAsString(qualifiedExtraction), DiscoveryVerificationExecution(null))
                assertTrue(result.succeeded)
                assertEquals(5, result.indexedExperts)
                assertEquals(5, result.promoted)
                cases += mapOf("id" to id, "pdfSha256" to sha256(pdf), "metadataSha256" to sha256(metadataBytes),
                    "selectedPages" to selectedPages, "mailtoClues" to clues,
                    "parsedContacts" to parsed.emails.map {
                        mapOf("email" to it.email, "givenNames" to it.givenNames, "familyNames" to it.familyNames,
                            "identityEvidence" to it.identityEvidence)
                    }, "downloadRequests" to parsed.httpRequests, "indexed" to result.indexedExperts,
                    "promoted" to result.promoted, "failureReasons" to result.failureReasons)
            } else {
                if (id == "W4292779060") {
                    for (clue in clues) {
                        assertNull(parsed.emails.single { it.email == clue }.givenNames)
                        assertNull(parsed.emails.single { it.email == clue }.identityEvidence)
                    }
                    val docsBefore = docs.toMap()
                    val validationBefore = Mockito.mockingDetails(emailValidationService).invocations.count {
                        it.method.name == "validate"
                    }
                    val rejected = service.consumeQueuedItem(ownershipEnvelope(paper), objectMapper.writeValueAsString(parsed.copy(identityRuleVersion = DiscoveryIdentity.EXTRACTION_VERSION)), DiscoveryVerificationExecution(null))
                    mismatchedIndexed = rejected.indexedExperts
                    assertEquals(0, rejected.indexedExperts)
                    assertEquals(docsBefore, docs)
                    assertEquals(validationBefore, Mockito.mockingDetails(emailValidationService).invocations.count {
                        it.method.name == "validate"
                    })
                }
                cases += mapOf("id" to id, "pdfSha256" to sha256(pdf), "metadataSha256" to sha256(metadataBytes),
                    "selectedPages" to selectedPages, "mailtoClues" to clues,
                    "parsedContacts" to parsed.emails.map {
                        mapOf("email" to it.email, "givenNames" to it.givenNames, "familyNames" to it.familyNames,
                            "identityEvidence" to it.identityEvidence)
                    }, "downloadRequests" to parsed.httpRequests)
            }
        }
        assertEquals(4, downloadRequests)
        assertEquals(5, docs.keys.count { it.contains("/orcid_info/") })
        assertEquals(5, docs.keys.count { it.contains("/orcid_info_candidate/") })
        val validated = Mockito.mockingDetails(emailValidationService).invocations.filter { it.method.name == "validate" }
            .map { it.arguments.first() as String }
        assertEquals(5, validated.size)
        val before = docs.toMap()
        val replay = service.consumeQueuedItem(ownershipEnvelope(requireNotNull(qualifiedPaper)), objectMapper.writeValueAsString(requireNotNull(qualifiedExtraction)), DiscoveryVerificationExecution(null))
        assertEquals(0, replay.indexedExperts)
        assertEquals(before, docs)
        val previous = service.consumeQueuedItem(ownershipEnvelope(requireNotNull(qualifiedPaper)), objectMapper.writeValueAsString(requireNotNull(qualifiedExtraction).copy(identityRuleVersion = 20260929)), DiscoveryVerificationExecution(null))
        assertEquals("IDENTITY_EXTRACTION_VERSION_UNSUPPORTED", previous.unrecoverableReason)
        assertEquals(before, docs)
        val previousNewRaw = docs.keys.count { it.contains("/orcid_info/") } -
            before.keys.count { it.contains("/orcid_info/") }
        val rawRequests = Mockito.mockingDetails(restTemplate).invocations.count {
            it.method.name == "exchange" && it.arguments.getOrNull(1) == HttpMethod.PUT &&
                (it.arguments.firstOrNull() as? String)?.contains("/orcid_info/_doc/") == true
        }
        val candidateRequests = Mockito.mockingDetails(restTemplate).invocations.count {
            it.method.name == "exchange" && it.arguments.getOrNull(1) == HttpMethod.PUT &&
                (it.arguments.firstOrNull() as? String)?.contains("/orcid_info_candidate/_doc/") == true
        }
        assertEquals(5, rawRequests)
        assertEquals(5, candidateRequests)
        val boundaries = isolatedXmlBoundaryCases(requireNotNull(qualifiedPaper))
        val versions = isolatedCachedVersionCases(requireNotNull(qualifiedPaper),
            requireNotNull(qualifiedExtraction), previousVersion = 20260929)
        val report = mapOf(
            "task" to "child-06", "inputArchiveSha256" to sha256(archive),
            "sourceArchiveSha256" to manifest.path("provenance").path("sha256").asText(),
            "linkEvidenceSha256" to sha256(requireNotNull(members["missed-pdf-links.json"])),
            "realPdfCases" to cases, "downloadRequests" to downloadRequests,
            "pageSelectionCases" to mapOf(
                "singlePage" to pageSelector.selectedPages(1),
                "twoPages" to pageSelector.selectedPages(2),
                "tailDisabled62" to PdfEmailExtractor(restTemplate, PlainTextEmailExtractor(),
                    com.weibo.talentintroduction.config.PdfExtractionProperties(tailPages = 0),
                    com.weibo.talentintroduction.config.BoundedFulltextHttp).selectedPages(62)),
            "mailtoClues" to observedLinks.map { mapOf("paper" to it["paper"], "page" to it["page"],
                "email" to (it["uri"] as String).removePrefix("mailto:")) },
            "extractionVersion" to DiscoveryIdentity.EXTRACTION_VERSION, "evidenceVersion" to DiscoveryIdentity.VERSION,
            "validatedAddresses" to validated, "rawDocuments" to before.keys.count { it.contains("/orcid_info/") },
            "candidateDocuments" to before.keys.count { it.contains("/orcid_info_candidate/") },
            "boundaryCases" to (boundaries + listOf(
                mapOf("case" to "realQualified", "raw" to cases.first()["indexed"],
                    "candidate" to cases.first()["promoted"], "validated" to validated.size),
                mapOf("case" to "realDuplicate", "newRaw" to replay.indexedExperts, "documentsUnchanged" to (before == docs)),
                mapOf("case" to "mismatchedSource", "emailClues" to cases[1]["mailtoClues"],
                    "validated" to validated.count { it in (cases[1]["mailtoClues"] as List<*>) },
                    "newRaw" to mismatchedIndexed),
                mapOf("case" to "pausedQueuedItem", "tickSkipReason" to versions.last()["tickSkipReason"],
                    "rawCreateRequests" to versions.last()["rawCreateRequests"]))),
            "versionCases" to (versions + listOf(mapOf("consumer" to "direct", "version" to 20260929,
                "terminalReason" to previous.unrecoverableReason, "newRaw" to previousNewRaw))),
            "esCreateRequests" to mapOf("raw" to rawRequests, "candidate" to candidateRequests)
        )
        val path = Paths.get("target/discovery-plan-acceptance/06.json")
        Files.createDirectories(path.parent)
        Files.write(path, objectMapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(report))
    }

    /** Published PDF bytes and metadata; only download transport and external dependencies are substituted. */
    @Test
    fun `original HTML contacts create two identities and emit child 07 acceptance evidence`() {
        val archive = requireNotNull(javaClass.getResourceAsStream("/discovery/html-contact-recall.zip")).readBytes()
        val members = htmlContactEntries()
        val manifest = objectMapper.readTree(requireNotNull(members["manifest.json"]))
        val docs = installOwnershipStorage()
        val service = createService()
        val cases = mutableListOf<Map<String, Any?>>()
        var relations = 0
        var firstPaper: PaperMetadata? = null
        var firstExtraction: EmailExtractionOutcome? = null
        for (fixture in manifest.path("fixtures")) {
            val id = fixture.path("id").asText()
            val html = requireNotNull(members[fixture.path("html").path("path").asText()])
            val metadataBytes = requireNotNull(members[fixture.path("metadata").path("path").asText()])
            assertEquals("REAL_ORIGINAL", fixture.path("designation").asText())
            assertEquals(fixture.path("html").path("sha256").asText(), fixtureSha256(html), id)
            assertEquals(fixture.path("metadata").path("sha256").asText(), fixtureSha256(metadataBytes), id)
            val metadata = objectMapper.readTree(metadataBytes)
            val authors = htmlContactAuthors(metadata)
            val parsed = extractOwnershipContent(html, org.springframework.http.MediaType.TEXT_HTML, authors)
            val expected = fixture.path("expectedExplicitContacts").fields().asSequence()
                .associate { it.key to it.value.asText() }
            if (fixture.path("expectedChallenge").asBoolean()) {
                assertEquals("PDF_DOWNLOAD_FAILED", parsed.failureReason)
                assertEquals("INVALID_CONTENT", parsed.downloadFailureCategory)
                assertEquals(false, parsed.fulltextObtained)
                assertTrue(parsed.emails.isEmpty())
                cases += mapOf("id" to id, "designation" to "REAL_ORIGINAL", "htmlSha256" to fixtureSha256(html),
                    "metadataSha256" to fixtureSha256(metadataBytes), "failureReason" to parsed.failureReason,
                    "downloadFailureCategory" to parsed.downloadFailureCategory,
                    "fulltextObtained" to parsed.fulltextObtained, "httpRequests" to parsed.httpRequests,
                    "parsedContacts" to emptyList<String>())
                continue
            }
            assertEquals("HTML_FALLBACK", parsed.methodUsed, id)
            assertEquals(1, parsed.httpRequests, id)
            assertEquals(expected.keys, parsed.emails.filter { it.givenNames != null }.map { it.email }.toSet(), id)
            val paper = PaperMetadata(null, null, metadata.path("doi").asText().removePrefix("https://doi.org/"),
                metadata.path("title").asText(), metadata.path("publication_year").asInt(), null, authors, "OPENALEX")
            for ((address, name) in expected) {
                val contact = parsed.emails.single { it.email == address }
                assertEquals(name, "${contact.givenNames} ${contact.familyNames}", id)
                assertTrue(DiscoveryIdentity.validEvidence(contact.identityEvidence))
                DiscoveryMockHelper.stubValidateEmail(emailValidationService, address, EmailValidationResult(3, true))
            }
            relations += expected.size
            val cached = parsed.copy(identityRuleVersion = DiscoveryIdentity.EXTRACTION_VERSION)
            val outcome = service.consumeQueuedItem(ownershipEnvelope(paper), objectMapper.writeValueAsString(cached), DiscoveryVerificationExecution(null))
            assertTrue(outcome.succeeded, "$id: ${outcome.failureReasons}")
            assertEquals(if (id == "W3194730353") 0 else 1, outcome.indexedExperts, id)
            assertEquals(outcome.indexedExperts, outcome.promoted, id)
            if (firstPaper == null) {
                firstPaper = paper
                firstExtraction = cached
            }
            cases += mapOf("id" to id, "designation" to "REAL_ORIGINAL",
                "htmlSha256" to fixtureSha256(html), "metadataSha256" to fixtureSha256(metadataBytes),
                "doi" to paper.doi, "expectedContacts" to expected, "parsedContacts" to parsed.emails.map {
                    mapOf("email" to it.email, "givenNames" to it.givenNames, "familyNames" to it.familyNames,
                        "authorId" to it.openAlexAuthorId, "identityEvidence" to it.identityEvidence)
                }, "httpRequests" to parsed.httpRequests, "indexed" to outcome.indexedExperts,
                "promoted" to outcome.promoted, "duplicate" to outcome.duplicateExperts,
                "failureReasons" to outcome.failureReasons)
        }
        assertEquals(3, relations)
        assertEquals(2, docs.keys.count { it.contains("/orcid_info/_doc/") })
        assertEquals(2, docs.keys.count { it.contains("/orcid_info_candidate/_doc/") })
        val validated = Mockito.mockingDetails(emailValidationService).invocations
            .filter { it.method.name == "validate" }.map { it.arguments.first() as String }
        assertEquals(3, validated.size, "the repeated paper is validated but never rewritten")
        assertEquals(2, validated.toSet().size)
        val unchanged = docs.toMap()
        val replay = service.consumeQueuedItem(ownershipEnvelope(requireNotNull(firstPaper)), objectMapper.writeValueAsString(requireNotNull(firstExtraction)), DiscoveryVerificationExecution(null))
        assertEquals(0, replay.indexedExperts)
        assertEquals(unchanged, docs)
        val previous = service.consumeQueuedItem(ownershipEnvelope(requireNotNull(firstPaper)), objectMapper.writeValueAsString(requireNotNull(firstExtraction).copy(identityRuleVersion = 20260930)), DiscoveryVerificationExecution(null))
        assertEquals("IDENTITY_EXTRACTION_VERSION_UNSUPPORTED", previous.unrecoverableReason)
        assertEquals(unchanged, docs)
        val rawRequests = Mockito.mockingDetails(restTemplate).invocations.count {
            it.method.name == "exchange" && it.arguments.getOrNull(1) == HttpMethod.PUT &&
                (it.arguments.firstOrNull() as? String)?.contains("/orcid_info/_doc/") == true
        }
        val candidateRequests = Mockito.mockingDetails(restTemplate).invocations.count {
            it.method.name == "exchange" && it.arguments.getOrNull(1) == HttpMethod.PUT &&
                (it.arguments.firstOrNull() as? String)?.contains("/orcid_info_candidate/_doc/") == true
        }
        assertEquals(2, rawRequests)
        assertEquals(2, candidateRequests)
        val boundaries = isolatedXmlBoundaryCases(requireNotNull(firstPaper)).map {
            it + mapOf("designation" to "SYNTHETIC_XML_CONTROL")
        }
        val versions = isolatedCachedVersionCases(requireNotNull(firstPaper),
            requireNotNull(firstExtraction), previousVersion = 20260930).map {
            it.filterKeys { key -> key != "xmlExtractionCalls" } +
                mapOf("designation" to "REAL_ORIGINAL_CACHED_HTML", "fixtureId" to "W3094704314")
        }
        val fallback = OpenAlexDataSourceTest().challengeFallbackEvidence()
        val report = mapOf(
            "task" to "child-07", "inputArchiveSha256" to fixtureSha256(archive),
            "provenance" to objectMapper.treeToValue(manifest.path("provenance"), Map::class.java),
            "realHtmlCases" to cases, "paperRelations" to relations, "uniqueExpertEmails" to validated.toSet().size,
            "validatedAddresses" to validated, "rawCreateRequests" to rawRequests,
            "candidateCreateRequests" to candidateRequests, "rawDocuments" to unchanged.keys.count {
                it.contains("/orcid_info/_doc/") }, "candidateDocuments" to unchanged.keys.count {
                it.contains("/orcid_info_candidate/_doc/") },
            "fallback" to fallback, "extractionVersion" to DiscoveryIdentity.EXTRACTION_VERSION,
            "evidenceVersion" to DiscoveryIdentity.VERSION,
            "boundaryCases" to (listOf(
                mapOf("case" to "realQualifiedAndDuplicate", "designation" to "REAL_ORIGINAL",
                    "paperRelations" to relations, "newRaw" to rawRequests, "newCandidate" to candidateRequests),
                mapOf("case" to "realReplay", "designation" to "REAL_ORIGINAL",
                    "newRaw" to replay.indexedExperts, "documentsUnchanged" to (unchanged == docs))) + boundaries +
                mapOf("case" to "pausedQueuedItem", "tickSkipReason" to versions.last()["tickSkipReason"],
                    "rawCreateRequests" to versions.last()["rawCreateRequests"])),
            "versionCases" to (listOf(mapOf("consumer" to "direct", "version" to 20260930,
                "unrecoverableReason" to previous.unrecoverableReason, "newRaw" to 0)) + versions),
            "esCreateRequests" to mapOf("raw" to rawRequests, "candidate" to candidateRequests)
        )
        val path = Paths.get("target/discovery-plan-acceptance/07.json")
        Files.createDirectories(path.parent)
        Files.write(path, objectMapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(report))
    }

    @Test
    fun `original PDF contacts enter consumer and create-only writer while shared addresses stay unknown`() {
        val archive = requireNotNull(javaClass.getResourceAsStream("/discovery/source-contact-recall.zip")).use { it.readBytes() }
        val members = mutableMapOf<String, ByteArray>()
        java.util.zip.ZipInputStream(archive.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                members[entry.name] = zip.readBytes()
            }
        }
        val manifest = objectMapper.readTree(requireNotNull(members["manifest.json"]))
        val sha256: (ByteArray) -> String = { bytes ->
            java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        }
        val expected = mapOf(
            "k.maier-hein@dkfz.de" to "Klaus H. Maier-Hein",
            "davidechicco@davidechicco.it" to "Davide Chicco",
            "shirui.pan@monash.edu" to "Shirui Pan",
            "psyu@uic.edu" to "Philip S. Yu"
        )
        val reports = mutableListOf<Map<String, Any?>>()
        val docs = installOwnershipStorage()
        val service = createService()
        var indexed = 0
        var promoted = 0
        var sharedUnbound = 0
        var downloadRequests = 0
        var firstPaper: PaperMetadata? = null
        var firstExtraction: EmailExtractionOutcome? = null
        for (fixture in manifest.path("fixtures")) {
            assertEquals("REAL_ORIGINAL", fixture.path("designation").asText())
            val id = fixture.path("id").asText()
            val pdf = requireNotNull(members[fixture.path("pdf").path("path").asText()])
            val metadataBytes = requireNotNull(members[fixture.path("metadata").path("path").asText()])
            assertEquals(fixture.path("pdf").path("sha256").asText(), sha256(pdf), "$id PDF bytes")
            assertEquals(fixture.path("metadata").path("sha256").asText(), sha256(metadataBytes), "$id metadata bytes")
            val metadata = objectMapper.readTree(metadataBytes)
            assertEquals(metadata.path("id").asText(), fixture.path("openAlexId").asText())
            val authors = metadata.path("authorships").map { entry ->
                val author = entry.path("author")
                val fullName = author.path("display_name").asText()
                PaperAuthor(fullName.substringBeforeLast(" "), fullName.substringAfterLast(" "),
                    author.path("orcid").takeIf { !it.isNull }?.asText()?.substringAfterLast("/"),
                    null, entry.path("is_corresponding").asBoolean(),
                    openAlexAuthorId = author.path("id").takeIf { !it.isNull }?.asText()?.substringAfterLast("/"))
            }
            val paper = PaperMetadata(null, null, metadata.path("doi").asText().removePrefix("https://doi.org/"),
                metadata.path("title").asText(), metadata.path("publication_year").asInt(), null, authors, "OPENALEX")
            val parsed = extractOwnershipContent(pdf, org.springframework.http.MediaType.APPLICATION_PDF, authors)
            // A fresh extractor result is stamped when entering the cached consumer envelope.
            val cached = parsed.copy(identityRuleVersion = DiscoveryIdentity.EXTRACTION_VERSION)
            downloadRequests += parsed.httpRequests
            assertEquals("PDF_PARSE", parsed.methodUsed, id)
            assertEquals(1, parsed.httpRequests, id)
            val explicit = fixture.path("expectedExplicitContacts").fields().asSequence()
                .associate { it.key to it.value.asText() }
            for ((email, name) in explicit) {
                val result = parsed.emails.single { it.email == email }
                assertEquals(name, "${result.givenNames} ${result.familyNames}", "$id: $email")
                assertTrue(result.identityEvidence?.matches(Regex("SOURCE_SHA256:[0-9a-f]{64}")) == true, "$id: $email")
            }
            val shared = fixture.path("expectedSharedUnbound").map { it.asText() }
            for (email in shared) {
                val result = parsed.emails.single { it.email == email }
                assertNull(result.givenNames, "$id: $email")
                assertNull(result.familyNames, "$id: $email")
                assertNull(result.openAlexAuthorId, "$id: $email")
                assertNull(result.identityEvidence, "$id: $email")
            }
            sharedUnbound += shared.size
            assertTrue(parsed.emails.filter { it.givenNames != null }.all { it.email in explicit },
                "$id unexpected author binding: ${parsed.emails}")
            for (email in parsed.emails.filter { it.givenNames != null }) {
                DiscoveryMockHelper.stubValidateEmail(emailValidationService, email.email, EmailValidationResult(3, true))
            }
            val outcome = service.consumeQueuedItem(ownershipEnvelope(paper), objectMapper.writeValueAsString(cached), DiscoveryVerificationExecution(null))
            assertTrue(outcome.succeeded, "$id: ${outcome.failureReasons}")
            assertEquals(explicit.size, outcome.indexedExperts, id)
            assertEquals(explicit.size, outcome.promoted, id)
            indexed += outcome.indexedExperts
            promoted += outcome.promoted
            if (firstPaper == null) {
                firstPaper = paper
                firstExtraction = cached
            }
            // Human-review excerpt from page one of the actual PDF, not a fabricated resolver claim.
            val pageText = org.apache.pdfbox.pdmodel.PDDocument.load(pdf).use { document ->
                org.apache.pdfbox.text.PDFTextStripper().apply { startPage = 1; endPage = 1 }.getText(document)
            }
            val lines = pageText.lines()
            reports += mapOf(
                "id" to id, "designation" to fixture.path("designation").asText(),
                "pdfSha256" to sha256(pdf), "metadataSha256" to sha256(metadataBytes),
                "openAlexId" to metadata.path("id").asText(), "doi" to paper.doi,
                "page" to 1, "authorRegionExcerpt" to lines.take(12).joinToString("\n").take(1200),
                "contactExcerpts" to (explicit.keys + shared).map { email ->
                    val line = lines.indexOfFirst { it.contains(email) }
                    mapOf("email" to email, "page" to 1,
                        "pdfBoxExcerpt" to if (line < 0) null else lines.subList(
                            maxOf(0, line - 1), minOf(lines.size, line + 2)).joinToString("\n"))
                },
                "parsedContacts" to parsed.emails.map { email ->
                    mapOf("email" to email.email, "givenNames" to email.givenNames,
                        "familyNames" to email.familyNames, "authorId" to email.openAlexAuthorId,
                        "identityEvidence" to email.identityEvidence)
                },
                "downloadRequests" to parsed.httpRequests, "consumerSucceeded" to outcome.succeeded,
                "indexed" to outcome.indexedExperts, "promoted" to outcome.promoted,
                "failureReasons" to outcome.failureReasons
            )
        }
        assertEquals(4, indexed)
        assertEquals(4, promoted)
        assertEquals(4, sharedUnbound)
        assertEquals(3, downloadRequests)
        assertEquals(4, docs.keys.count { it.contains("/orcid_info/") })
        assertEquals(4, docs.keys.count { it.contains("/orcid_info_candidate/") })
        assertEquals(expected.keys, docs.values.mapNotNull { it["email"] as? String }.toSet())
        val validatedAddresses = Mockito.mockingDetails(emailValidationService).invocations
            .filter { it.method.name == "validate" }.map { it.arguments.first() as String }
        val validations = validatedAddresses.size
        assertEquals(4, validations, "shared/unknown addresses must not reach validation")
        assertEquals(expected.keys, validatedAddresses.toSet())
        val originalDocs = docs.toMap()
        val duplicate = service.consumeQueuedItem(ownershipEnvelope(requireNotNull(firstPaper)), objectMapper.writeValueAsString(requireNotNull(firstExtraction)), DiscoveryVerificationExecution(null))
        assertEquals(0, duplicate.indexedExperts)
        assertEquals(originalDocs, docs, "replay must not overwrite existing identity")
        val rawRequests = Mockito.mockingDetails(restTemplate).invocations.count {
            it.method.name == "exchange" && it.arguments.getOrNull(1) == HttpMethod.PUT &&
                (it.arguments.firstOrNull() as? String)?.contains("/orcid_info/_doc/") == true
        }
        val candidateRequests = Mockito.mockingDetails(restTemplate).invocations.count {
            it.method.name == "exchange" && it.arguments.getOrNull(1) == HttpMethod.PUT &&
                (it.arguments.firstOrNull() as? String)?.contains("/orcid_info_candidate/_doc/") == true
        }
        assertEquals(4, rawRequests)
        assertEquals(4, candidateRequests)
        val oldVersion = service.consumeQueuedItem(ownershipEnvelope(requireNotNull(firstPaper)), objectMapper.writeValueAsString(requireNotNull(firstExtraction).copy(identityRuleVersion = 20260928)), DiscoveryVerificationExecution(null))
        assertEquals("IDENTITY_EXTRACTION_VERSION_UNSUPPORTED", oldVersion.unrecoverableReason)
        assertEquals(originalDocs, docs)
        // Reuse the established isolated consumer/writer boundary matrix; these XML controls
        // are synthetic and must never be presented as observations from the published PDFs.
        val syntheticBoundaries = isolatedXmlBoundaryCases(requireNotNull(firstPaper)).map {
            it + mapOf("designation" to "SYNTHETIC_XML_CONTROL")
        }
        val layoutBoundaries = pdfLayoutNegativeCases().map { (authors, lines, label) ->
            val parsed = extractOwnershipContent(positionedPdf(lines),
                org.springframework.http.MediaType.APPLICATION_PDF, authors)
            val email = parsed.emails.single { it.email == "opaque@uni.edu" }
            assertNull(email.givenNames, label)
            assertNull(email.identityEvidence, label)
            mapOf("case" to label, "designation" to "SYNTHETIC_PDF_CONTROL",
                "methodUsed" to parsed.methodUsed, "email" to email.email,
                "givenNames" to email.givenNames, "familyNames" to email.familyNames,
                "identityEvidence" to email.identityEvidence)
        }
        val cachedPipelineCases = isolatedCachedVersionCases(requireNotNull(firstPaper),
            requireNotNull(firstExtraction), previousVersion = 20260928).map {
            it.filterKeys { key -> key != "xmlExtractionCalls" } +
                mapOf("designation" to "REAL_ORIGINAL_CACHED_PDF", "fixtureId" to reports.first()["id"])
        }
        val report = mapOf(
            "task" to "child-05", "inputArchiveSha256" to sha256(archive),
            "provenance" to objectMapper.treeToValue(manifest.path("provenance"), Map::class.java),
            "realPdfCases" to reports, "extractionVersion" to DiscoveryIdentity.EXTRACTION_VERSION,
            "evidenceVersion" to DiscoveryIdentity.VERSION,
            "downloadRequests" to downloadRequests, "emailValidationCalls" to validations,
            "validatedAddresses" to validatedAddresses,
            "rawCreateRequests" to rawRequests, "candidateCreateRequests" to candidateRequests,
            "rawDocuments" to docs.keys.count { it.contains("/orcid_info/") },
            "candidateDocuments" to docs.keys.count { it.contains("/orcid_info_candidate/") },
            "rawDocumentSummaries" to docs.filterKeys { it.contains("/orcid_info/_doc/") }.map { (url, doc) ->
                mapOf("createUrl" to url, "email" to doc["email"],
                    "givenNames" to doc["givenNames"], "familyNames" to doc["familyNames"],
                    "identityVerification" to doc["identityVerification"])
            },
            "boundaryCases" to (listOf(mapOf("case" to "realQualified", "designation" to "REAL_ORIGINAL",
                "validated" to validations, "raw" to indexed, "candidate" to promoted),
                mapOf("case" to "realDuplicate", "designation" to "REAL_ORIGINAL",
                    "newRaw" to duplicate.indexedExperts, "documentsUnchanged" to (originalDocs == docs)),
                mapOf("case" to "sharedUnknown", "designation" to "REAL_ORIGINAL",
                    "count" to sharedUnbound, "validationCallsForShared" to (validations - indexed),
                    "newRaw" to (rawRequests - indexed))) + syntheticBoundaries + layoutBoundaries),
            "versionCases" to listOf(mapOf("consumer" to "direct", "version" to DiscoveryIdentity.EXTRACTION_VERSION,
                    "indexed" to indexed, "promoted" to promoted),
                mapOf("consumer" to "direct", "version" to 20260928,
                    "unrecoverableReason" to oldVersion.unrecoverableReason,
                    "newRaw" to (docs.keys.count { it.contains("/orcid_info/") } - indexed))) + cachedPipelineCases,
            "pipelineDistinction" to mapOf("directConsumer" to "All four original PDF relationships plus four shared unknown contacts",
                "cachedPipeline" to "First original PDF cached extraction: latest, previous, paused",
                "pipelineCases" to cachedPipelineCases.size,
                "checkpointAndTerminal" to "Observed from isolated DiscoveryPipelineService.tick and queue-store callbacks")
        )
        val path = Paths.get("target/discovery-plan-acceptance/05.json")
        Files.createDirectories(path.parent)
        Files.write(path, objectMapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(report))
    }

    @Test
    fun `original ownership archive keeps the seven wrong owners out of the create-only consumer (I-1 I-2 I-3)`() {
        // 只替换下载传输与外部数据库：PDF 解析、作者映射、消费链全部走生产实现。
        val docs = installOwnershipStorage()
        val service = createService()
        val expected = ownershipExpectations()
        val members = zipMembers(ownershipArchive())
        val caseAuthors = mutableMapOf<String, List<PaperAuthor>>()
        // Frozen manifest predates the explicit inline markers and complete initials labels.
        val restoredSourceOwners = mapOf(
            "debie" to mapOf("nour.moustafa@unsw.edu.au" to "Nour Moustafa",
                "marwa.hassan@student.unsw.edu.au" to "Marwa Keshk"),
            "nguyen" to mapOf("nguyensmai@gmail.com" to "Sao Mai Nguyen",
                "christophe.lohr@imt-atlantique.fr" to "Christophe Lohr",
                "ioannis.kanellos@imt-atlantique.fr" to "Ioannis Kanellos",
                "damien.bouchabou@imt-atlantique.fr" to "Damien Bouchabou"))
        val relations = mutableListOf<Map<String, Any?>>()
        val unattributed = linkedSetOf<String>()
        var firstPaper: PaperMetadata? = null
        var firstPayload: String? = null
        val cases = mutableListOf<Map<String, Any?>>()
        for (case in expected.path("cases")) {
            val id = case.path("case").asText()
            val pdf = requireNotNull(members[case.path("pdf").path("path").asText()])
            val work = objectMapper.readTree(requireNotNull(members[case.path("metadata").path("path").asText()]))
            val authors = openAlexPaperAuthors(work)
            caseAuthors[id] = authors
            val parsed = extractOwnershipContent(pdf, MediaType.APPLICATION_PDF, authors)
            assertEquals("PDF_PARSE", parsed.methodUsed, id)
            assertEquals(1, parsed.httpRequests, id)
            for (email in parsed.emails) {
                DiscoveryMockHelper.stubValidateEmail(emailValidationService, email.email, EmailValidationResult(3, true))
            }
            val paper = PaperMetadata(null, null, case.path("doi").asText(), id, 2021, null, authors, "OPENALEX")
            val payload = objectMapper.writeValueAsString(
                parsed.copy(identityRuleVersion = DiscoveryIdentity.EXTRACTION_VERSION))
            val outcome = service.consumeQueuedItem(ownershipEnvelope(paper), payload, DiscoveryVerificationExecution(null))
            assertTrue(outcome.succeeded, "$id ${outcome.failureReasons}")
            if (outcome.indexedExperts > 0 && firstPaper == null) {
                firstPaper = paper
                firstPayload = payload
            }
            for (forbidden in case.path("forbidden")) {
                val wrongOwner = forbidden.path("wrongOwner").asText()
                relations += mapOf(
                    "case" to id, "email" to forbidden.path("email").asText(), "wrongOwner" to wrongOwner,
                    "wrongInstitution" to forbidden.path("wrongInstitution").asText(null),
                    "wrongAuthorId" to openAlexAuthorId(work, wrongOwner))
            }
            val stillUnattributed = case.path("mustRemainUnattributed").map { it.asText() }
                .filter { it !in restoredSourceOwners[id].orEmpty() }
            unattributed += stillUnattributed
            cases += mapOf("case" to id, "designation" to "REAL_ORIGINAL",
                "baselineReplay" to case.path("baselineReplay").asText(),
                "indexed" to outcome.indexedExperts, "duplicate" to outcome.duplicateExperts,
                "promoted" to outcome.promoted, "failureReasons" to outcome.failureReasons,
                "unattributed" to stillUnattributed,
                "restoredSourceOwners" to restoredSourceOwners[id].orEmpty())
        }

        // 七条线上确证的错误关系：不落错误姓名，也不落错误作者 ID / 机构。
        assertEquals(7, relations.size)
        for (relation in relations) {
            val email = relation["email"] as String
            val wrongOwner = relation["wrongOwner"] as String
            val created = docs.values.filter { it["email"] == email }
            assertTrue(created.none { "${it["givenNames"]} ${it["familyNames"]}" == wrongOwner }, email)
            // 错误主人与正确主人同机构时（Lumma 与 Pauly 都是 Heidelberg University），机构值本身不是本关系的判据；
            // 那条关系由下方 allowed 断言证明机构/作者 ID 来自正确主人。
            val wrongAuthorId = relation["wrongAuthorId"] as String?
            if (wrongAuthorId != null) {
                assertTrue(created.none {
                    (it["identityVerification"] as? com.weibo.talentintroduction.expert.domain.IdentityVerification)
                        ?.openAlexAuthorId == wrongAuthorId ||
                        (it["externalIds"] as? Map<*, *>)?.get("openAlexAuthorId") == wrongAuthorId
                }, "$email must not carry $wrongOwner 的作者 ID")
            }
            if (email in unattributed) assertTrue(created.isEmpty(), "$email 只能留线索")
        }
        // 明确归属（含正确机构与作者 ID）仍然进入 create-only 捕获器。
        for (case in expected.path("cases")) {
            val id = case.path("case").asText()
            val authors = caseAuthors.getValue(id)
            val allowedOwners = case.path("allowed").associate {
                it.path("email").asText() to it.path("owner").asText()
            } + restoredSourceOwners[id].orEmpty()
            for ((email, owner) in allowedOwners) {
                val created = docs.values.filter { it["email"] == email }
                assertEquals(2, created.size, "$id $email RAW+CANDIDATE")
                assertTrue(created.all { "${it["givenNames"]} ${it["familyNames"]}" == owner }, "$id $email")
                val author = authors.single { "${it.givenNames} ${it.familyNames}" == owner }
                assertTrue(created.all { it["institution"] == author.institutionName }, "$id $email institution")
                if (author.openAlexAuthorId != null) {
                    assertTrue(created.all {
                        (it["identityVerification"] as? com.weibo.talentintroduction.expert.domain.IdentityVerification)
                            ?.openAlexAuthorId == author.openAlexAuthorId
                    }, "$id $email author id")
                }
            }
        }
        // 共享未知邮箱只留线索：不落档、不进校验、因此也不会补全作者。
        for (email in unattributed) assertTrue(docs.values.none { it["email"] == email }, "$email must stay a clue")
        val validated = Mockito.mockingDetails(emailValidationService).invocations
            .filter { it.method.name == "validate" }.map { it.arguments.first() as String }
        assertTrue(validated.none { it in unattributed }, "线索不得进入邮箱校验")
        val enqueued = Mockito.mockingDetails(enrichmentJobService).invocations
            .filter { it.method.name == "enqueue" }.size
        assertEquals(docs.keys.count { it.contains("/orcid_info/_doc/") }, enqueued, "只有落档档案才补全")

        // 邮箱去重：同一缓存再消费一次不新建档案。
        val before = docs.toMap()
        val replay = service.consumeQueuedItem(ownershipEnvelope(requireNotNull(firstPaper)), requireNotNull(firstPayload), DiscoveryVerificationExecution(null))
        assertEquals(0, replay.indexedExperts)
        assertEquals(before, docs)

        // 正确主人被既有资格校验拒绝时，不得回退到错误关系（Kumar 形状）。
        val rejectionDocs = installOwnershipStorage()
        val rejectionService = createService()
        val kumar = expected.path("cases").single { it.path("case").asText() == "kumar" }
        val kumarAuthors = caseAuthors.getValue("kumar")
        val kumarParsed = extractOwnershipContent(
            requireNotNull(members[kumar.path("pdf").path("path").asText()]),
            MediaType.APPLICATION_PDF, kumarAuthors)
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "jitendra@nitt.edu",
            EmailValidationResult(level = 0, valid = false))
        for (email in kumarParsed.emails.filter { it.email != "jitendra@nitt.edu" }) {
            DiscoveryMockHelper.stubValidateEmail(emailValidationService, email.email, EmailValidationResult(3, true))
        }
        val kumarPaper = PaperMetadata(null, null, kumar.path("doi").asText(), "kumar", 2023, null,
            kumarAuthors, "OPENALEX")
        rejectionService.consumeQueuedItem(ownershipEnvelope(kumarPaper), objectMapper.writeValueAsString(kumarParsed.copy(identityRuleVersion = DiscoveryIdentity.EXTRACTION_VERSION)), DiscoveryVerificationExecution(null))
        assertTrue(rejectionDocs.values.none { it["email"] == "jitendra@nitt.edu" }, "被拒邮箱不得落档")
        assertTrue(rejectionDocs.values.none { "${it["givenNames"]} ${it["familyNames"]}" == "Jitendra Kumar" },
            "正确主人被拒时不得把解析结果转给错误作者")
        assertTrue(rejectionDocs.values.none { it["email"] == "ashutosh@nitkkr.ac.in" }, "错误关系不得落档")

        val path = Paths.get("target/discovery-plan-acceptance/01-consumer.json")
        Files.createDirectories(path.parent)
        Files.write(path, objectMapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(mapOf(
            "task" to "child-01", "designation" to "REAL_ORIGINAL",
            "archiveSha256" to fixtureSha256(ownershipArchive()),
            "cases" to cases,
            "forbiddenRelations" to relations,
            "rawDocuments" to docs.keys.count { it.contains("/orcid_info/_doc/") },
            "candidateDocuments" to docs.keys.count { it.contains("/orcid_info_candidate/_doc/") },
            "validatedAddresses" to validated.distinct().sorted(),
            "unattributedAddresses" to unattributed.sorted(),
            "rejectionCase" to mapOf("email" to "jitendra@nitt.edu", "validation" to "invalid",
                "documents" to rejectionDocs.size))))
    }

    /**
     * I-4/I-5/I-6：2026-09-30 三条异常原文的归档字节 → 真实 parser → 真实消费者 + create-only 写入器。
     * 未归属邮箱计 IDENTITY_UNRESOLVED、不进邮箱校验；Mette 的独立 † 页底邮箱恢复唯一归属，Lun 仍仅线索；
     * 正向控制（真实现有正常 PDF + 合成一人两邮箱）仍完整传递姓名/作者 ID/机构；
     * 旧版（20261003/20261002/null）缓存按现有版本拒绝语义不可消费。报告：
     * `target/discovery-plan-acceptance/pdf-contact-consumer.json`。
     */
    @Test
    fun `three archived ownership cases enter the real consumer without wrong writes and controls still pass (I-4 I-5 I-6)`() {
        val docs = installOwnershipStorage()
        val service = createService()
        val members = threeCaseMembers()
        val cases = mutableListOf<Map<String, Any?>>()
        for (case in threeCaseNames()) {
            val authors = threeCaseAuthors(members, case)
            val parsed = extractOwnershipContent(requireNotNull(members["$case.pdf"]), MediaType.APPLICATION_PDF, authors)
            parsed.emails.forEach {
                DiscoveryMockHelper.stubValidateEmail(emailValidationService, it.email, EmailValidationResult(3, true))
            }
            val validationBefore = ownershipValidateCalls()
            val paper = PaperMetadata(null, null, "10.9/$case", case, 2020, null, authors, "OPENALEX")
            val outcome = service.consumeQueuedItem(ownershipEnvelope(paper), objectMapper.writeValueAsString(
                parsed.copy(identityRuleVersion = DiscoveryIdentity.EXTRACTION_VERSION)), DiscoveryVerificationExecution(null))
            val created = docs.values.filter { it["email"] in parsed.emails.map { email -> email.email } }
            cases += mapOf(
                "case" to case, "designation" to "REAL_ORIGINAL",
                "resolvedEmails" to parsed.emails.map { it.email },
                "unownedEmails" to parsed.emails.filter { it.givenNames == null }.map { it.email },
                "methodUsed" to parsed.methodUsed, "httpRequests" to parsed.httpRequests,
                "identityUnresolved" to outcome.failureReasons["IDENTITY_UNRESOLVED"],
                "indexedExperts" to outcome.indexedExperts, "promoted" to outcome.promoted,
                "validationCalls" to (ownershipValidateCalls() - validationBefore),
                "capturedDocuments" to created.map {
                    mapOf("email" to it["email"], "givenNames" to it["givenNames"],
                        "familyNames" to it["familyNames"], "externalIds" to it["externalIds"])
                }
            )
        }

        // 旧缓存版本：直连消费者一律 unsupported，0 专家写入、文档不变。
        val versionRows = listOf<Int?>(20261003, 20261002, 20260928, null).map { version ->
            val before = docs.toMap()
            val payload = if (version == null) """{"emails":[],"methodUsed":"PDF_PARSE"}"""
            else """{"emails":[],"methodUsed":"PDF_PARSE","identityRuleVersion":$version}"""
            val outcome = service.consumeQueuedItem(ownershipEnvelope(paper("stale", "Stale")), payload, DiscoveryVerificationExecution(null))
            mapOf("consumer" to "direct", "version" to version,
                "unrecoverableReason" to outcome.unrecoverableReason,
                "indexedExperts" to outcome.indexedExperts,
                "documentsUnchanged" to (docs == before))
        }

        // 真实 producer：extractQueuedItem 序列化的 JSON 必须自带当前抽取版本。
        val source = mockOpenAlex()
        DiscoveryMockHelper.stubExtractAuthorEmails(source, listOf(
            AuthorEmail("producer@uni.edu", "Jane", "Doe", true, "Jane Lab", "0000-0002-1825-0097",
                identityEvidence = "JATS_SHA256:" + "a".repeat(64))))
        val producerEnvelope = ownershipEnvelope(paper("producer", "Producer").copy(source = "OPENALEX"))
        val extraction = createService().extractQueuedItem(producerEnvelope, PaperSearchCriteria(), 2, 1_048_576)
        val extracted = extraction as QueuedItemExtraction.Extracted
        val producerVersion = objectMapper.readTree(extracted.extractionJson).path("identityRuleVersion").asInt()

        // 正向控制：真实现有正常 PDF（单一明确联系人）与合成一人两邮箱，走同一条消费链。
        val positive = pdfPositiveControls().map { control ->
            val emails = control.parsed.emails.map { it.email }
            emails.forEach {
                DiscoveryMockHelper.stubValidateEmail(emailValidationService, it, EmailValidationResult(3, true))
            }
            val validationBefore = ownershipValidateCalls()
            val controlPaper = paper(control.label, control.label)
                .copy(source = "OPENALEX", doi = "10.9/${control.label}", authors = control.authors)
            val outcome = service.consumeQueuedItem(ownershipEnvelope(controlPaper), objectMapper.writeValueAsString(
                control.parsed.copy(identityRuleVersion = DiscoveryIdentity.EXTRACTION_VERSION)), DiscoveryVerificationExecution(null))
            val created = docs.values.filter { it["email"] in emails }
            mapOf(
                "label" to control.label, "designation" to control.designation, "emails" to emails,
                "indexedExperts" to outcome.indexedExperts, "promoted" to outcome.promoted,
                "validationCalls" to (ownershipValidateCalls() - validationBefore),
                "documents" to created.map {
                    mapOf("email" to it["email"], "givenNames" to it["givenNames"],
                        "familyNames" to it["familyNames"], "institution" to it["institution"],
                        "openAlexAuthorId" to (it["identityVerification"]
                            as? com.weibo.talentintroduction.expert.domain.IdentityVerification)?.openAlexAuthorId)
                }
            )
        }
        val report = mapOf(
            "task" to "fast-p-child-01",
            "archiveSha256" to fixtureSha256(threeCaseArchive()),
            "currentExtractionVersion" to DiscoveryIdentity.EXTRACTION_VERSION,
            "evidenceVersion" to DiscoveryIdentity.VERSION,
            "cases" to cases,
            "directConsumerVersionCases" to versionRows,
            "producer" to mapOf(
                "call" to "extractQueuedItem", "stampedExtractionVersion" to producerVersion,
                "currentExtractionVersion" to DiscoveryIdentity.EXTRACTION_VERSION,
                "emailsEmpty" to extracted.emailsEmpty, "httpRequests" to extracted.httpRequests),
            "positiveControls" to positive,
            "validatedAddresses" to ownershipValidateAddresses(),
            "capturedDocuments" to docs.size
        )
        val output = Paths.get("target/discovery-plan-acceptance/pdf-contact-consumer.json")
        Files.createDirectories(output.parent)
        Files.write(output, objectMapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(report))
        assertTrue(Files.size(output) > 0, "报告必须落盘")

        for (row in cases) {
            val case = row["case"] as String
            val resolved = row["resolvedEmails"] as List<*>
            val expectedUnknown = if (case == "lun") listOf("lun_yue@msn.com") else resolved
            assertEquals(expectedUnknown, row["unownedEmails"] as List<*>, "$case 无身份线索")
            assertEquals(resolved, resolved.distinct(), case)
            assertEquals(expectedUnknown.size, row["identityUnresolved"], case)
            val restoredCount = if (case == "lun") 1 else 0
            assertEquals(restoredCount, row["indexedExperts"], case)
            assertEquals(restoredCount, row["validationCalls"], case)
            val captured = row["capturedDocuments"] as List<*>
            assertEquals(restoredCount * 2, captured.size, "$case RAW+CANDIDATE")
            if (case == "lun") assertTrue(captured.all {
                val document = it as Map<*, *>
                document["email"] == "mgaarde1@lsu.edu" &&
                    "${document["givenNames"]} ${document["familyNames"]}" == "Mette B. Gaarde"
            }, captured.toString())
            assertEquals("PDF_PARSE", row["methodUsed"], case)
            assertEquals(1, row["httpRequests"], case)
        }
        val observed = cases.associate { (it["case"] as String) to (it["resolvedEmails"] as List<*>) }
        assertEquals(listOf("ysjang@ucla.edu", "cheewei.wong@ucla.edu"), observed.getValue("chee"))
        assertEquals(listOf("lyderic.bocquet@ens.fr", "alessandro.siria@ens.fr"), observed.getValue("lyderic"))
        // O-2：断裂后缀不进消费者；Lun mailto 仍无身份，Mette 的完整 † 地址具有唯一来源归属。
        assertTrue(observed.getValue("lun").none { it == "yue@msn.com" }, "yue@msn.com 不得进入消费者")
        assertTrue(observed.getValue("lun").containsAll(listOf("lun_yue@msn.com", "mgaarde1@lsu.edu")))

        for (row in versionRows) {
            assertEquals("IDENTITY_EXTRACTION_VERSION_UNSUPPORTED", row["unrecoverableReason"], "version=${row["version"]}")
            assertEquals(0, row["indexedExperts"], "version=${row["version"]}")
            assertEquals(true, row["documentsUnchanged"], "version=${row["version"]}")
        }
        assertEquals(DiscoveryIdentity.EXTRACTION_VERSION, producerVersion)
        val realControl = positive.single { it["label"] == "realNormalPdfSingleOwnedMailbox" }
        assertEquals(listOf("davidechicco@davidechicco.it"), realControl["emails"])
        assertEquals(1, realControl["indexedExperts"], "真实正常 PDF 的唯一明确联系人写入一份专家")
        val realDocuments = realControl["documents"] as List<*>
        assertEquals(2, realDocuments.size, "该邮箱 RAW+CANDIDATE")
        assertTrue(realDocuments.all {
            val document = it as Map<*, *>
            document["givenNames"] == "Davide" && document["familyNames"] == "Chicco" &&
                document["openAlexAuthorId"] == "A5011556172"
        }, realControl["documents"].toString())
        val syntheticControl = positive.single { it["label"] == "syntheticOneAuthorTwoMailboxes" }
        assertEquals(2, syntheticControl["indexedExperts"], "一人两邮箱各写一份")
        assertEquals(2, syntheticControl["validationCalls"], "两个地址都经真实校验")
        val syntheticDocuments = syntheticControl["documents"] as List<*>
        assertEquals(4, syntheticDocuments.size, "两个地址各 RAW+CANDIDATE")
        for (email in listOf("first@uni.edu", "second@uni.edu")) {
            val pair = syntheticDocuments.map { it as Map<*, *> }.filter { it["email"] == email }
            assertEquals(2, pair.size, email)
            assertTrue(pair.all { it["givenNames"] == "Jane" && it["familyNames"] == "Doe" &&
                it["institution"] == "Jane University" && it["openAlexAuthorId"] == "A123" }, "$email: $pair")
        }
    }

    private fun ownershipValidateCalls(): Int = Mockito.mockingDetails(emailValidationService).invocations
        .count { it.method.name == "validate" }

    private fun ownershipValidateAddresses(): List<String> = Mockito.mockingDetails(emailValidationService)
        .invocations.filter { it.method.name == "validate" }.map { it.arguments.first() as String }.distinct().sorted()

    @Test
    fun `published HTML through parser consumer and writer admits two owned emails and zero shared ones`() {
        val docs = installOwnershipStorage()
        // 05（I-1/I-3）：原多邮箱 HTML 夹具 —— 同一位作者两个邮箱，登记为 1 人物 2 邮箱证据。
        var registrationCalls = 0
        val registrar = Mockito.mock(DiscoveryPersonRegistrationService::class.java)
        Mockito.doAnswer {
            registrationCalls++
            if (registrationCalls == 1) {
                DiscoveryPersonRefreshResult(DiscoveryPersonRefreshStatus.CREATED, "p-raff")
            } else {
                DiscoveryPersonRefreshResult(DiscoveryPersonRefreshStatus.ATTACHED, "p-raff")
            }
        }.`when`(registrar).refresh(Mockito.anyString(), Mockito.anyString())
        val svc = createService(personRegistrationService = registrar)
        var indexed = 0
        var promoted = 0
        var created = 0
        var attached = 0
        for (case in sourceOwnershipCases()) {
            val authors = sourceOwnershipAuthors(case)
            val parsed = extractOwnershipContent(case.path("html").asText().toByteArray(), org.springframework.http.MediaType.TEXT_HTML, authors)
            for (email in parsed.emails) DiscoveryMockHelper.stubValidateEmail(emailValidationService, email.email, EmailValidationResult(3, true))
            val paper = paper("source", "Source block").copy(authors = authors, source = "OPENALEX", doi = case.path("id").asText())
            val result = svc.consumeQueuedItem(ownershipEnvelope(paper), objectMapper.writeValueAsString(
                parsed.copy(identityRuleVersion = DiscoveryIdentity.EXTRACTION_VERSION)), DiscoveryVerificationExecution(12L))
            assertTrue(result.succeeded)
            indexed += result.indexedExperts
            promoted += result.promoted
            created += result.personCreated
            attached += result.personAttached
            assertFalse(result.failureReasons.containsKey("EMAIL_INVALID"))
        }
        assertEquals(2, indexed)
        assertEquals(2, promoted)
        assertEquals(4, docs.size, "两个邮箱各保留 RAW+CANDIDATE 技术记录，第二个邮箱不被删除")
        assertEquals(setOf("edward.raff@crowdstrike.com", "raff.edward@umbc.edu"), docs.values.map { it["email"] }.toSet())
        assertTrue(docs.values.all { it["givenNames"] == "Edward" && it["familyNames"] == "Raff" })
        assertEquals(1, created, "同一作者只新增一个人物")
        assertEquals(1, attached, "第二个邮箱作为追加证据挂接到同一人物")
        Mockito.verify(registrar, Mockito.times(2)).refresh(Mockito.anyString(), Mockito.anyString())
    }

    @Test
    fun `PDF and CORE identities can enter without audit proof and missing author IDs never query academics`() {
        val docs = installOwnershipStorage()
        val svc = createService()
        val authors = listOf(PaperAuthor("Jane", "Doe", null, "Lab", true))
        val pdf = extractOwnershipContent(ownershipPdf("Jane Doe: r01@uni.edu"), org.springframework.http.MediaType.APPLICATION_PDF, authors)
        val core = CoreDataSource(Mockito.mock(RestTemplate::class.java), CoreProperties(apiKey = "test", requestDelayMs = 0),
            PlainTextEmailExtractor(), Mockito.mock(PdfEmailExtractor::class.java))
        val paper = paper("plain", "Contacts").copy(authors = authors, source = "CORE", fullText = "Jane Doe: r02@uni.edu")
        val outcomes = listOf(pdf, core.extractAuthorEmails(paper))
        for (parsed in outcomes) {
            for (email in parsed.emails) DiscoveryMockHelper.stubValidateEmail(emailValidationService, email.email, EmailValidationResult(3, true))
            val noProof = parsed.copy(emails = parsed.emails.map { it.copy(identityEvidence = null) }, identityRuleVersion = DiscoveryIdentity.EXTRACTION_VERSION)
            val result = svc.consumeQueuedItem(ownershipEnvelope(paper), objectMapper.writeValueAsString(noProof), DiscoveryVerificationExecution(null))
            assertEquals(1, result.indexedExperts)
            assertEquals(1, result.promoted)
        }
        assertEquals(4, docs.size)
        val noIdProfiles = docs.entries.filter { it.key.contains("/orcid_info/") }.map { (url, value) ->
            ExpertProfile(orcidId = value["orcidId"] as String, email = value["email"] as String,
                givenNames = value["givenNames"] as String, familyNames = value["familyNames"] as String,
                country = null, keyword = null, employment = null, emailSource = "PAPER_FULLTEXT",
                esDocId = url.substringAfter("/_doc/").substringBefore('?'))
        }
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()
        assertTrue(svc.enrichProfiles(noIdProfiles).values.all { it is ProfileEnrichmentOutcome.NoId })
        Mockito.verifyNoInteractions(openAlex)
    }

    // ── 01（I-1/I-3）：重复发现补证接缝与计数 ──────────────────────────────

    private fun repairStub(outcome: IdentityRepairOutcome): DiscoveryIdentityRepairService {
        val repair = Mockito.mock(DiscoveryIdentityRepairService::class.java)
        Mockito.doReturn(IdentityRepairResult(outcome)).`when`(repair).repairDuplicateIdentity(
            Mockito.anyString(),
            Mockito.any(AuthorEmail::class.java)
                ?: verifiedAuthorEmail("any@example.com", "A", "B", false, null, null)
        )
        return repair
    }

    private fun duplicateExtraction(): String = objectMapper.writeValueAsString(
        EmailExtractionOutcome(
            listOf(verifiedAuthorEmail("replay@example.com", "A", "B", false, null, null)),
            "FULLTEXT", null, 0, null, null, DiscoveryIdentity.EXTRACTION_VERSION
        )
    )

    private fun stubDuplicateValidation() =
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "replay@example.com", EmailValidationResult(3, true))

    @Test
    fun `a completed repair is counted and the enrichment job is still enqueued (I-1)`() {
        val svc = createService(identityRepairService = repairStub(IdentityRepairOutcome.REPAIRED))
        stubDedupHitFor("EMAIL-replay@example.com", "replay@example.com", "A", "B", withProof = false)
        stubDuplicateValidation()

        val result = svc.consumeQueuedItem(ownershipEnvelope(paper("replay", "Replay")), duplicateExtraction(), DiscoveryVerificationExecution(7L))

        assertTrue(result.succeeded)
        assertFalse(result.identityRepairFailed)
        assertEquals(1, result.duplicateExperts)
        assertEquals(0, result.indexedExperts)
        assertEquals(1, result.failureReasons["IDENTITY_REPAIR_REPAIRED"])
        Mockito.verify(enrichmentJobService).enqueue(Mockito.anyString(), Mockito.anyString(), eqValue(7L))
    }

    @Test
    fun `a partial repair keeps the consumption retryable and never enqueues (I-3)`() {
        val svc = createService(identityRepairService = repairStub(IdentityRepairOutcome.PARTIAL))
        stubDedupHitFor("EMAIL-replay@example.com", "replay@example.com", "A", "B", withProof = false)
        stubDuplicateValidation()

        val result = svc.consumeQueuedItem(ownershipEnvelope(paper("replay", "Replay")), duplicateExtraction(), DiscoveryVerificationExecution(null))

        assertFalse(result.succeeded, "部分失败不得推进为修复成功")
        assertTrue(result.identityRepairFailed)
        assertEquals(1, result.duplicateExperts)
        assertEquals(1, result.failureReasons["IDENTITY_REPAIR_PARTIAL"])
        Mockito.verify(enrichmentJobService, Mockito.never()).enqueue(Mockito.anyString(), Mockito.anyString(), Mockito.any())
    }

    @Test
    fun `a conflicting duplicate is a distinct reason with no enqueue and no retry (I-1)`() {
        val svc = createService(identityRepairService = repairStub(IdentityRepairOutcome.CONFLICT))
        stubDedupHitFor("EMAIL-replay@example.com", "replay@example.com", "A", "B", withProof = false)
        stubDuplicateValidation()

        val result = svc.consumeQueuedItem(ownershipEnvelope(paper("replay", "Replay")), duplicateExtraction(), DiscoveryVerificationExecution(null))

        assertTrue(result.succeeded)
        assertFalse(result.identityRepairFailed)
        assertEquals(1, result.failureReasons["IDENTITY_REPAIR_CONFLICT"])
        Mockito.verify(enrichmentJobService, Mockito.never()).enqueue(Mockito.anyString(), Mockito.anyString(), Mockito.any())
    }

    @Test
    fun `a missing stored name is an independent reason and never auto-fills (I-1)`() {
        val svc = createService(identityRepairService = repairStub(IdentityRepairOutcome.MISSING_NAME_NEEDS_RECOVERY))
        stubDedupHitFor("EMAIL-replay@example.com", "replay@example.com", "A", "B", withProof = false)
        stubDuplicateValidation()

        val result = svc.consumeQueuedItem(ownershipEnvelope(paper("replay", "Replay")), duplicateExtraction(), DiscoveryVerificationExecution(null))

        assertTrue(result.succeeded)
        assertFalse(result.identityRepairFailed)
        assertEquals(1, result.failureReasons["IDENTITY_REPAIR_MISSING_NAME_NEEDS_RECOVERY"])
        Mockito.verify(enrichmentJobService, Mockito.never()).enqueue(Mockito.anyString(), Mockito.anyString(), Mockito.any())
    }

    @Test
    fun `a synchronous page with an incomplete repair stops without advancing the page (I-3)`() {
        val svc = createService(identityRepairService = repairStub(IdentityRepairOutcome.FAILED), timeSource = FakeTime())
        DiscoveryMockHelper.stubSearchPapers(
            europePmc, PaperSearchResult(listOf(paper("PMC1", "Paper 1")), "C2", 4)
        )
        DiscoveryMockHelper.stubExtractAuthorEmails(
            europePmc, listOf(verifiedAuthorEmail("dup@example.com", "A", "B", false, null, null))
        )
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "dup@example.com", EmailValidationResult(3, true))
        stubDedupHitFor("EMAIL-dup@example.com", "dup@example.com", "A", "B", withProof = false)

        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L)

        val sourceStats = result.stats.bySource["EUROPE_PMC"]
        assertEquals(1, sourceStats?.duplicates)
        assertEquals(0, result.stats.indexed)
        assertEquals(
            DiscoveryStopReason.IDENTITY_REPAIR_INCOMPLETE,
            sourceStats?.stopReason,
            "补证未完成的页必须保留进入该页的游标"
        )
        assertTrue(sourceStats?.pendingWork == true)
        assertEquals(1, result.stats.pendingSources)
    }

    // ── 05（I-1/I-2/I-3）：发现事实成功出口的统一人物登记 ────────────────────────

    private fun personRegistrar(result: DiscoveryPersonRefreshResult): DiscoveryPersonRegistrationService {
        val registrar = Mockito.mock(DiscoveryPersonRegistrationService::class.java)
        Mockito.doReturn(result).`when`(registrar).refresh(Mockito.anyString(), Mockito.anyString())
        return registrar
    }

    private fun freshEmailConsumption(
        svc: ExpertDiscoveryService,
        email: String,
        docId: String = "EMAIL-$email"
    ): QueuedItemConsumption {
        val authors = listOf(PaperAuthor("Jane", "Doe", null, "Lab", true))
        val parsed = extractOwnershipContent(
            ownershipPdf("Jane Doe: $email"), MediaType.APPLICATION_PDF, authors
        )
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, email, EmailValidationResult(3, true))
        val payload = objectMapper.writeValueAsString(
            parsed.copy(
                emails = parsed.emails.map { it.copy(email = email) },
                identityRuleVersion = DiscoveryIdentity.EXTRACTION_VERSION
            )
        )
        return svc.consumeQueuedItem(ownershipEnvelope(paper(docId, "Fresh").copy(authors = authors)), payload, DiscoveryVerificationExecution(5L))
    }

    @Test
    fun `a new discovered email registers a person with unit-separated counts (I-1 I-3)`() {
        installOwnershipStorage()
        val registrar = personRegistrar(DiscoveryPersonRefreshResult(DiscoveryPersonRefreshStatus.CREATED, "p-1"))
        val svc = createService(personRegistrationService = registrar)

        val result = freshEmailConsumption(svc, "fresh@uni.edu")

        assertTrue(result.succeeded)
        assertEquals(1, result.indexedExperts)
        assertEquals(1, result.personCreated, "新增人物按人数计")
        assertEquals(0, result.personAttached, "首次登记不是追加邮箱")
        Mockito.verify(registrar).refresh(Mockito.anyString(), Mockito.anyString())
    }

    @Test
    fun `a second email of the same author attaches to the existing person (I-1 I-3)`() {
        installOwnershipStorage()
        var call = 0
        val registrar = Mockito.mock(DiscoveryPersonRegistrationService::class.java)
        Mockito.doAnswer {
            call++
            if (call == 1) {
                DiscoveryPersonRefreshResult(DiscoveryPersonRefreshStatus.CREATED, "p-1")
            } else {
                DiscoveryPersonRefreshResult(DiscoveryPersonRefreshStatus.ATTACHED, "p-1")
            }
        }.`when`(registrar).refresh(Mockito.anyString(), Mockito.anyString())
        val svc = createService(personRegistrationService = registrar)

        val first = freshEmailConsumption(svc, "first@uni.edu", "EMAIL-first")
        val second = freshEmailConsumption(svc, "second@uni.edu", "EMAIL-second")

        assertEquals(1, first.personCreated, "首位邮箱建立人物")
        assertEquals(1, second.personAttached, "同作者后续邮箱只追加关系，不新增人物")
        assertEquals(0, second.personCreated)
        Mockito.verify(registrar, Mockito.times(2)).refresh(Mockito.anyString(), Mockito.anyString())
    }

    @Test
    fun `a retryable registration failure keeps the consumption incomplete (I-2 I-3)`() {
        installOwnershipStorage()
        val registrar = personRegistrar(
            DiscoveryPersonRefreshResult(DiscoveryPersonRefreshStatus.STALE, "FINGERPRINT_MISMATCH")
        )
        val svc = createService(personRegistrationService = registrar)

        val result = freshEmailConsumption(svc, "stale@uni.edu")

        assertFalse(result.succeeded, "可重试登记失败不得报完整成功")
        assertTrue(result.registrationFailed)
        assertEquals(1, result.failureReasons["PERSON_REGISTRATION_FAILED"])
    }

    @Test
    fun `a needs-review registration is recorded without failing the item (I-3)`() {
        installOwnershipStorage()
        val registrar = personRegistrar(
            DiscoveryPersonRefreshResult(DiscoveryPersonRefreshStatus.NEEDS_REVIEW, "BRIDGE_EXISTING_ROOTS")
        )
        val svc = createService(personRegistrationService = registrar)

        val result = freshEmailConsumption(svc, "review@uni.edu")

        assertTrue(result.succeeded, "语义需复核不是可重试失败")
        assertFalse(result.registrationFailed)
        assertEquals(1, result.personNeedsReview)
        assertEquals(1, result.failureReasons["PERSON_NEEDS_REVIEW"])
    }

    @Test
    fun `a repaired duplicate surfaces the person registration result (I-1)`() {
        val registration = DiscoveryPersonRefreshResult(DiscoveryPersonRefreshStatus.CREATED, "p-9")
        val repair = Mockito.mock(DiscoveryIdentityRepairService::class.java)
        Mockito.doReturn(IdentityRepairResult(IdentityRepairOutcome.REPAIRED, personRegistration = registration))
            .`when`(repair).repairDuplicateIdentity(
                Mockito.anyString(),
                Mockito.any(AuthorEmail::class.java) ?: verifiedAuthorEmail("any@example.com", "A", "B", false, null, null)
            )
        val svc = createService(identityRepairService = repair)
        stubDedupHitFor("EMAIL-replay@example.com", "replay@example.com", "A", "B", withProof = false)
        stubDuplicateValidation()

        val result = svc.consumeQueuedItem(ownershipEnvelope(paper("replay", "Replay")), duplicateExtraction(), DiscoveryVerificationExecution(7L))

        assertTrue(result.succeeded)
        assertEquals(1, result.personCreated, "补证出口的人物登记结果并入本次消费计数")
    }

    @Test
    fun `a synchronous page with an incomplete registration stops without advancing the page (I-3)`() {
        val registrar = personRegistrar(
            DiscoveryPersonRefreshResult(DiscoveryPersonRefreshStatus.FAILED, "REGISTRATION_EXCEPTION")
        )
        val svc = createService(personRegistrationService = registrar, timeSource = FakeTime())
        DiscoveryMockHelper.stubSearchPapers(
            europePmc, PaperSearchResult(listOf(paper("PMC1", "Paper 1")), "C2", 4)
        )
        DiscoveryMockHelper.stubExtractAuthorEmails(
            europePmc, listOf(verifiedAuthorEmail("reg@example.com", "A", "B", false, null, null))
        )
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "reg@example.com", EmailValidationResult(3, true))
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        DiscoveryMockHelper.stubEsCandidatePut(restTemplate, true)
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)
        DiscoveryMockHelper.stubIndexToRaw(indexWriterService, true)

        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L)

        val sourceStats = result.stats.bySource["EUROPE_PMC"]
        assertEquals(
            DiscoveryStopReason.PERSON_REGISTRATION_INCOMPLETE,
            sourceStats?.stopReason,
            "登记未完成的页必须保留进入该页的游标"
        )
        assertTrue(sourceStats?.pendingWork == true)
        Mockito.verify(registrar, Mockito.times(4)).refresh(Mockito.anyString(), Mockito.anyString())
        assertEquals(1, sourceStats?.indexed, "人物登记重试不得重复创建 RAW")
    }

    @Test
    fun `same-email retry recovers missing job without proof or recreating a deleted candidate`() {
        val docs = installOwnershipStorage()
        val svc = createService()
        val author = PaperAuthor("Jane", "Doe", null, null, false)
        val parsed = extractOwnershipContent(ownershipPdf("Jane Doe: opaque@uni.edu"), org.springframework.http.MediaType.APPLICATION_PDF, listOf(author))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "opaque@uni.edu", EmailValidationResult(3, true))
        val payload = objectMapper.writeValueAsString(parsed.copy(emails = parsed.emails.map { it.copy(identityEvidence = null) }, identityRuleVersion = DiscoveryIdentity.EXTRACTION_VERSION))
        val envelope = ownershipEnvelope(paper("retry", "Retry").copy(authors = listOf(author)))
        Mockito.doThrow(IllegalStateException("queue unavailable")).doNothing().`when`(enrichmentJobService)
            .enqueue(Mockito.anyString(), Mockito.anyString(), Mockito.any())
        assertTrue(svc.consumeQueuedItem(envelope, payload, DiscoveryVerificationExecution(null)).enqueueFailed)
        docs.keys.filter { it.contains("/orcid_info_candidate/") }.toList().forEach { docs.remove(it) }
        val before = docs.toMap()
        val retry = svc.consumeQueuedItem(envelope, payload, DiscoveryVerificationExecution(null))
        assertTrue(retry.succeeded)
        assertEquals(0, retry.indexedExperts)
        assertEquals(1, retry.duplicateExperts)
        assertEquals(before, docs)
        Mockito.verify(enrichmentJobService, Mockito.times(2)).enqueue(Mockito.anyString(), Mockito.anyString(), Mockito.any())
        val conflicting = parsed.copy(emails = listOf(parsed.emails.single().copy(givenNames = "Other")), identityRuleVersion = DiscoveryIdentity.EXTRACTION_VERSION)
        val conflict = svc.consumeQueuedItem(envelope, objectMapper.writeValueAsString(conflicting), DiscoveryVerificationExecution(null))
        assertEquals(1, conflict.failureReasons["IDENTITY_EXISTING_CONFLICT"])
        assertEquals(before, docs)
        Mockito.verify(enrichmentJobService, Mockito.times(2)).enqueue(Mockito.anyString(), Mockito.anyString(), Mockito.any())
        // Matching a legacy import must not create a new path into its business-key fallback.
        val key = docs.keys.single()
        docs[key] = docs.getValue(key) - "identityVerification" - "emailSource" - "tags"
        val legacyRetry = svc.consumeQueuedItem(envelope, payload, DiscoveryVerificationExecution(null))
        assertEquals(1, legacyRetry.failureReasons["IDENTITY_EXISTING_UNVERIFIED"])
        Mockito.verify(enrichmentJobService, Mockito.times(2)).enqueue(Mockito.anyString(), Mockito.anyString(), Mockito.any())
    }

    @Test
    fun `legacy extraction cache is rejected before interpreting old author identities`() {
        val svc = createService()
        val envelope = QueuedItemEnvelope("EUROPE_PMC", "old-key", "PMCID", "PAPER", 1, "{}", 2, true)
        val outcome = svc.consumeQueuedItem(envelope, """{"emails":[],"methodUsed":"FULLTEXT_XML","identityRuleVersion":20260926}""", DiscoveryVerificationExecution(null))
        assertEquals("IDENTITY_EXTRACTION_VERSION_UNSUPPORTED", outcome.unrecoverableReason)
        Mockito.verify(indexWriterService, Mockito.never()).indexToRaw(Mockito.anyString(), Mockito.anyMap())
    }

    @Test
    fun `real extracted brace email without owner is rejected before validation or raw write`() {
        val docs = installOwnershipStorage()
        val svc = createService()
        val sourceFixture = objectMapper.readTree(
            requireNotNull(javaClass.getResourceAsStream("/discovery/email-text-recall.json")).use { it.readBytes() })
        val source = sourceFixture.path("sourceBrace").path("cases").first().path("text").asText()
        val parsed = extractOwnershipContent(ownershipPdf(source), org.springframework.http.MediaType.APPLICATION_PDF, emptyList())
        assertEquals(6, parsed.emails.size)
        val paper = paper("unbound-brace", "Unbound brace source").copy(authors = emptyList(), source = "CORE")
        val result = svc.consumeQueuedItem(ownershipEnvelope(paper), objectMapper.writeValueAsString(parsed.copy(identityRuleVersion = DiscoveryIdentity.EXTRACTION_VERSION)), DiscoveryVerificationExecution(null))
        assertEquals(6, result.failureReasons["IDENTITY_UNRESOLVED"])
        assertTrue(docs.isEmpty())
        Mockito.verifyNoInteractions(emailValidationService)
    }

    @Test
    fun `resolveEnabledSources excludes EUROPE_PMC when disabled even with empty sources`() {
        // I4-4 核心断言（当前缺陷的回归测试）：EUROPE_PMC_ENABLED=false + sources 为空（定时发现路径）
        // 时，Europe PMC 不得加入启用源列表。修复前 :209 的 add 从不读 enabled，此处必含 EUROPE_PMC。
        val svc = createService(europePmcProps = EuropePmcProperties(enabled = false))

        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L)

        assertFalse(result.stats.bySource.containsKey("EUROPE_PMC"),
            "Europe PMC must not run when europePmcProperties.enabled=false")
    }

    @Test
    fun `resolveEnabledSources keeps all six sources when enabled and scope null`() {
        // I4-2：enabled=true + subjectScope == null 时结果与改动前一致（六源全在）。
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        val crossref = Mockito.mock(CrossrefDataSource::class.java)
        val arxiv = Mockito.mock(ArxivDataSource::class.java)
        val pmcOa = Mockito.mock(PmcOaDataSource::class.java)
        val core = Mockito.mock(CoreDataSource::class.java)
        stubSource(openAlex, "OPENALEX")
        stubSource(crossref, "CROSSREF")
        stubSource(arxiv, "ARXIV")
        stubSource(pmcOa, "PMC_OA")
        stubSource(core, "CORE")
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()
        Mockito.doReturn(crossref).`when`(crossrefProvider).getIfAvailable()
        Mockito.doReturn(arxiv).`when`(arxivProvider).getIfAvailable()
        Mockito.doReturn(pmcOa).`when`(pmcOaProvider).getIfAvailable()
        Mockito.doReturn(core).`when`(coreProvider).getIfAvailable()

        // c9：六源基础份额合计 = 100 + 5×10 = 150，run 级目标必须能覆盖它，否则启动校验拒绝。
        val svc = createService(
            ExpertDiscoveryProperties(
                enabled = true, maxPapersPerRun = 1_000, maxAuthorsPerRun = 1_000, includeRawScan = false
            )
        )
        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L)

        val sourceNames = result.stats.bySource.keys
        assertTrue(sourceNames.containsAll(listOf("EUROPE_PMC", "PMC_OA", "OPENALEX", "CROSSREF", "CORE", "ARXIV")),
            "null scope must keep all six sources, got: $sourceNames")
    }

    @Test
    fun `resolveEnabledSources excludes EUROPE_PMC and PMC_OA under RND_TARGET`() {
        // I4-3：RND_TARGET 下生物医学两源「本次不参与」，其余四源保留。
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        val crossref = Mockito.mock(CrossrefDataSource::class.java)
        val arxiv = Mockito.mock(ArxivDataSource::class.java)
        val pmcOa = Mockito.mock(PmcOaDataSource::class.java)
        val core = Mockito.mock(CoreDataSource::class.java)
        stubSource(openAlex, "OPENALEX")
        stubSource(crossref, "CROSSREF")
        stubSource(arxiv, "ARXIV")
        stubSource(pmcOa, "PMC_OA")
        stubSource(core, "CORE")
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()
        Mockito.doReturn(crossref).`when`(crossrefProvider).getIfAvailable()
        Mockito.doReturn(arxiv).`when`(arxivProvider).getIfAvailable()
        Mockito.doReturn(pmcOa).`when`(pmcOaProvider).getIfAvailable()
        Mockito.doReturn(core).`when`(coreProvider).getIfAvailable()

        val svc = createService()
        val result = svc.discover(PaperSearchCriteria(subjectScope = SubjectScopeCatalog.RND_TARGET), "TEST", 42L)

        val sourceNames = result.stats.bySource.keys
        assertFalse(sourceNames.contains("EUROPE_PMC"), "RND_TARGET must exclude EUROPE_PMC, got: $sourceNames")
        assertFalse(sourceNames.contains("PMC_OA"), "RND_TARGET must exclude PMC_OA, got: $sourceNames")
        assertTrue(sourceNames.containsAll(listOf("OPENALEX", "CROSSREF", "CORE", "ARXIV")),
            "RND_TARGET must keep the other four sources, got: $sourceNames")
    }

    @Test
    fun `resolveEnabledSources scope exclusion overrides manual sources selection`() {
        // I4-3 语义固定：手动指定 sources=["EUROPE_PMC"] 且 enabled=true 时，
        // subjectScope=RND_TARGET 仍排除 Europe PMC —— scope 排除优先于手动指定。
        val svc = createService()
        val result = svc.discover(PaperSearchCriteria(sources = listOf("EUROPE_PMC"), subjectScope = "RND_TARGET"), "TEST", 42L)

        assertFalse(result.stats.bySource.containsKey("EUROPE_PMC"),
            "scope exclusion must override manual sources selection")
    }

    @Test
    fun `discover processes papers and extracts emails`() {
        val svc = createService()
        val p1 = paper("PMC1", "Test Paper")

        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(p1), null, 1))
        DiscoveryMockHelper.stubExtractAuthorEmails(europePmc,
            listOf(verifiedAuthorEmail("john@oxford.ac.uk", "John", "Smith", true, "Oxford, UK", "0000-0001")))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "john@oxford.ac.uk", EmailValidationResult(3, true))
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        DiscoveryMockHelper.stubEsCandidatePut(restTemplate, true)
        DiscoveryMockHelper.stubIndexToRaw(indexWriterService, true)
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)

        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L)

        assertEquals(1, result.stats.totalPapers)
        assertEquals(0, result.stats.noEmailPapers)
        assertEquals(1, result.stats.indexed)
        assertEquals(1, result.stats.promoted)
    }

    @Test
    fun `unknown discovery persists RAW and enrichment job without premature candidate`() {
        initialAdmissionEvidence()
    }

    // ── 04：两初次写路径共用统一准入（I-1/I-2） ──────────────────────────────

    @Test
    fun `discovery records the automatic conclusion after RAW success`() {
        val svc = createService()
        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(paper("PMC1", "Test")), null, 1))
        DiscoveryMockHelper.stubExtractAuthorEmails(europePmc,
            listOf(verifiedAuthorEmail("john@oxford.ac.uk", "John", "Smith", true, "Oxford, UK", "0000-0001")))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "john@oxford.ac.uk", EmailValidationResult(3, true))
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        DiscoveryMockHelper.stubIndexToRaw(indexWriterService, true)
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)

        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L)

        assertEquals(1, result.stats.indexed)
        assertEquals(1, result.stats.promoted)
        val initCalls = Mockito.mockingDetails(reviewRepository).invocations
            .filter { it.method.name == "initializeAdmission" }
        assertEquals(1, initCalls.size)
        assertEquals("AUTO_PASSED", initCalls.single().arguments[2])
        val projections = Mockito.mockingDetails(indexWriterService).invocations
            .filter { it.method.name == "projectDiscoveryCandidate" }
        assertEquals(1, projections.size)
        assertEquals("AUTO_PASSED", projections.single().arguments[2])
    }

    @Test
    fun `discovery admission NEEDS_REVIEW never creates a candidate`() {
        val svc = createService()
        Mockito.doReturn(
            automaticAdmission(
                DiscoveryAdmissionStatus.NEEDS_REVIEW,
                listOf(AdmissionReason("INSTITUTION_MISSING", "机构缺失", "institution", null, "非空机构名", "profile.institution"))
            )
        ).`when`(admissionPolicy).evaluate(
            Mockito.anyString(), anyProfile(), anyEligibilityResult()
        )
        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(paper("PMC1", "Test")), null, 1))
        DiscoveryMockHelper.stubExtractAuthorEmails(europePmc,
            listOf(verifiedAuthorEmail("john@oxford.ac.uk", "John", "Smith", true, "Oxford, UK", "0000-0001")))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "john@oxford.ac.uk", EmailValidationResult(3, true))
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        DiscoveryMockHelper.stubIndexToRaw(indexWriterService, true)
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)

        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L)

        assertEquals(1, result.stats.indexed)
        assertEquals(0, result.stats.promoted)
        assertEquals(1, result.stats.filtered)
        assertEquals(1, result.stats.bySource["EUROPE_PMC"]?.filterReasons?.get("INSTITUTION_MISSING"))
        assertEquals(
            0,
            Mockito.mockingDetails(indexWriterService).invocations
                .count { it.method.name == "projectDiscoveryCandidate" }
        )
        val initCalls = Mockito.mockingDetails(reviewRepository).invocations
            .filter { it.method.name == "initializeAdmission" }
        assertEquals(1, initCalls.size)
        assertEquals("NEEDS_REVIEW", initCalls.single().arguments[2])
    }

    internal fun initialAdmissionEvidence(): Map<String, Any> {
        val filters = Mockito.mock(com.weibo.talentintroduction.expert.service.EligibilityFilterService::class.java)
        Mockito.doReturn(com.weibo.talentintroduction.config.CandidateFilterProperties())
            .`when`(filters).getCandidateFilter()
        Mockito.doReturn(com.weibo.talentintroduction.config.AcademicFilterProperties())
            .`when`(filters).getAcademicFilter()
        eligibilityService = CandidateEligibilityService(filters, emailValidationService, expertClassificationService)
        val svc = createService()
        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(paper("PMC1", "Test")), null, 1))
        DiscoveryMockHelper.stubExtractAuthorEmails(europePmc,
            listOf(verifiedAuthorEmail("john@oxford.ac.uk", "John", "Smith", true, "Oxford, UK", "0000-0001")))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "john@oxford.ac.uk", EmailValidationResult(3, true))
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        val captured = mutableListOf<Map<String, Any?>>()
        Mockito.doAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            captured += invocation.getArgument(1) as Map<String, Any?>
            true
        }.`when`(indexWriterService).indexToRaw(Mockito.anyString(), Mockito.anyMap())
        Mockito.doAnswer {
            objectMapper.createObjectNode().put("type", it.getArgument<com.weibo.talentintroduction.expert.domain.ExpertClassification>(0).type.name)
        }.`when`(indexWriterService).classificationNode(
            Mockito.any(com.weibo.talentintroduction.expert.domain.ExpertClassification::class.java)
                ?: expertClassificationService.classify(c6Expert("fallback"))
        )

        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L)
        assertEquals(1, result.stats.indexed)
        assertEquals(0, result.stats.promoted)
        assertEquals("REJECTED", captured.single()["filterResult"])
        assertEquals("RND_SCOPE_UNCONFIRMED", captured.single()["filterRejectReason"])
        assertEquals("UNKNOWN", (captured.single()["expertClassification"] as com.fasterxml.jackson.databind.JsonNode).path("type").asText())
        Mockito.verify(enrichmentJobService).enqueue(Mockito.anyString(), Mockito.anyString(), Mockito.any())
        Mockito.verify(restTemplate, Mockito.never()).exchange(Mockito.contains("/orcid_info_candidate/_doc/"),
            Mockito.eq(HttpMethod.PUT), Mockito.any(), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        return mapOf(
            "before" to mapOf("RAW" to 0, "CANDIDATE" to 0, "APPLICATION" to 0),
            "after" to mapOf("RAW" to captured.size, "CANDIDATE" to result.stats.promoted, "APPLICATION" to 0),
            "rawFilterResult" to captured.single()["filterResult"]!!,
            "rawReason" to captured.single()["filterRejectReason"]!!,
            "classification" to (captured.single()["expertClassification"] as com.fasterxml.jackson.databind.JsonNode).path("type").asText(),
            "enrichmentJobs" to 1
        )
    }

    @Test
    fun `09d acceptance captures admission worker and replica in one isolated artifact`() {
        val acceptance = Paths.get("target/discovery-plan-acceptance/09d.json")
        Files.deleteIfExists(acceptance)
        val initial = initialAdmissionEvidence()
        setUp()
        val worker = workerRetryEvidence()
        val replica = com.weibo.talentintroduction.expert.service.ExpertIndexWriterServiceTest()
            .discoveryReplicaEvidence()
        Files.createDirectories(acceptance.parent)
        Files.writeString(acceptance, objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(
            mapOf("initialAdmission" to initial, "worker" to worker, "replica" to replica)
        ))
    }

    @Test
    fun `discover writes institutionType into RAW index map (I5a-3 I5a-4)`() {
        val svc = createService()
        val p1 = paper("PMC1", "Test Paper")

        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(p1), null, 1))
        DiscoveryMockHelper.stubExtractAuthorEmails(europePmc,
            listOf(verifiedAuthorEmail("john@oxford.ac.uk", "John", "Smith", true, "Oxford, UK", "0000-0001",
                institutionType = "education")))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "john@oxford.ac.uk", EmailValidationResult(3, true))
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        DiscoveryMockHelper.stubEsCandidatePut(restTemplate, true)
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)
        val capturedMaps = mutableListOf<Map<String, Any?>>()
        Mockito.doAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            capturedMaps.add(invocation.getArgument(1) as Map<String, Any?>)
            true
        }.`when`(indexWriterService).indexToRaw(Mockito.anyString(), Mockito.anyMap())

        svc.discover(PaperSearchCriteria(), "TEST", 42L)

        val map = capturedMaps.single()
        assertEquals("education", map["institutionType"])
        // 回归：键集合 = 改动前集合 + 仅新增 institutionType 一项（I5a-4 语义，逐字锚定改动前键集）。
        val preChangeKeys = setOf(
            "orcidId", "email", "givenNames", "familyNames", "country", "keyword", "employment",
            "institution", "lastPublicationYear", "emailSource", "emailVerifiedLevel", "dataSource",
            "externalIds", "discoveredAt", "updatedAt", "filterResult", "filterRejectReason", "tags"
        )
        assertEquals(preChangeKeys + setOf("institutionType", "identityVerification", "expertClassification"), map.keys)
    }

    @Test
    fun `discover leaves institution country and employment empty without structured evidence (I-1 I-2)`() {
        val svc = createService()
        val p1 = paper("PMC1", "Test Paper")

        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(p1), null, 1))
        // 只有原文署名字符串（含逗号末段 "UK"）——没有 JATS/OpenAlex 结构机构节点。
        DiscoveryMockHelper.stubExtractAuthorEmails(europePmc,
            listOf(verifiedAuthorEmail("john@oxford.ac.uk", "John", "Smith", true, "Oxford, UK", "0000-0001")))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "john@oxford.ac.uk", EmailValidationResult(3, true))
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        DiscoveryMockHelper.stubEsCandidatePut(restTemplate, true)
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)
        val capturedMaps = mutableListOf<Map<String, Any?>>()
        Mockito.doAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            capturedMaps.add(invocation.getArgument(1) as Map<String, Any?>)
            true
        }.`when`(indexWriterService).indexToRaw(Mockito.anyString(), Mockito.anyMap())

        svc.discover(PaperSearchCriteria(), "TEST", 42L)

        val map = capturedMaps.single()
        // I-1/I-2: 缺结构证据 → 展示字段为空；署名绝不复制成 employment，逗号末段绝不猜国籍。
        assertNull(map["institution"], "无结构机构时不得把原文署名写进 institution")
        assertNull(map["country"], "不得按逗号末段猜国家")
        assertNull(map["employment"], "论文署名不得写成当前任职")
    }

    @Test
    fun `discover writes the structured institution with its own country and no employment (I-1 I-2)`() {
        val svc = createService()
        val p1 = paper("PMC1", "Test Paper")

        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(p1), null, 1))
        DiscoveryMockHelper.stubExtractAuthorEmails(europePmc, listOf(
            verifiedAuthorEmail("su.kim@snu.ac.kr", "Su", "Kim", true,
                "Seoul National University, Seoul, Republic of Korea", "0000-0001",
                institutionName = "Seoul National University",
                institutionCountry = "Republic of Korea", institutionSource = "JATS")))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "su.kim@snu.ac.kr", EmailValidationResult(3, true))
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        DiscoveryMockHelper.stubEsCandidatePut(restTemplate, true)
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)
        val capturedMaps = mutableListOf<Map<String, Any?>>()
        Mockito.doAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            capturedMaps.add(invocation.getArgument(1) as Map<String, Any?>)
            true
        }.`when`(indexWriterService).indexToRaw(Mockito.anyString(), Mockito.anyMap())

        svc.discover(PaperSearchCriteria(), "TEST", 42L)

        val map = capturedMaps.single()
        // I-1/I-2：机构名与国籍都来自同一结构机构，原文署名（含逗号）一个都不进展示值。
        assertEquals("Seoul National University", map["institution"])
        assertEquals("Republic of Korea", map["country"])
        assertNull(map["employment"])
    }

    @Test
    fun `discover merges the OpenAlex author id into externalIds without dropping the import ids (I-1, I-3)`() {
        // I-1/I-3: 作者 ID 只是 externalIds 的一个子键 —— 主键仍是 ORCID，其他导入 ID 一个都不能丢。
        val svc = createService()
        val p1 = paper("PMC1", "Test Paper")

        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(p1), null, 1))
        DiscoveryMockHelper.stubExtractAuthorEmails(europePmc,
            listOf(verifiedAuthorEmail("john@oxford.ac.uk", "John", "Smith", true, "Oxford, UK", "0000-0001",
                openAlexAuthorId = "A5023888391")))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "john@oxford.ac.uk", EmailValidationResult(3, true))
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        DiscoveryMockHelper.stubEsCandidatePut(restTemplate, true)
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)

        val capturedIds = mutableListOf<String>()
        val capturedMaps = mutableListOf<Map<String, Any?>>()
        Mockito.doAnswer { invocation ->
            capturedIds.add(invocation.getArgument(0))
            @Suppress("UNCHECKED_CAST")
            capturedMaps.add(invocation.getArgument(1) as Map<String, Any?>)
            true
        }.`when`(indexWriterService).indexToRaw(Mockito.anyString(), Mockito.anyMap())

        svc.discover(PaperSearchCriteria(), "TEST", 42L)

        assertEquals(ExpertIdGenerator.generate(null, "john@oxford.ac.uk"), capturedIds.single(), "新记录用邮箱键；真实ORCID独立保存")
        assertEquals(
            mapOf(
                "pmcId" to "PMC1", "doi" to "10.0/PMC1", "pmid" to "pmid-PMC1",
                "orcid" to "0000-0001", "openAlexAuthorId" to "A5023888391"
            ),
            capturedMaps.single()["externalIds"] as Map<*, *>
        )
    }

    @Test
    fun `discover keeps the EMAIL-* primary key and promotes the author id to CANDIDATE (V-1)`() {
        // V-1: 有作者 ID 无 ORCID 仍存 EMAIL-* 主键；子键随整份文档晋升后仍在。
        val svc = createService()
        val p1 = paper("PMC1", "Test Paper")

        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(p1), null, 1))
        DiscoveryMockHelper.stubExtractAuthorEmails(europePmc,
            listOf(verifiedAuthorEmail("no-orcid@oxford.ac.uk", "No", "Orcid", false, "Some Lab", null,
                openAlexAuthorId = "A5086928770")))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "no-orcid@oxford.ac.uk", EmailValidationResult(2, true))
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)

        val capturedIds = mutableListOf<String>()
        val capturedMaps = mutableListOf<Map<String, Any?>>()
        Mockito.doAnswer { invocation ->
            capturedIds.add(invocation.getArgument(0))
            @Suppress("UNCHECKED_CAST")
            capturedMaps.add(invocation.getArgument(1) as Map<String, Any?>)
            true
        }.`when`(indexWriterService).indexToRaw(Mockito.anyString(), Mockito.anyMap())

        val candidateDocs = mutableListOf<Map<String, Any?>>()
        captureProjectedCandidate(candidateDocs)

        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L)

        assertEquals(1, result.stats.promoted, "资格通过后必须真的晋升，否则下面的 CANDIDATE 断言会漏掉")
        assertTrue(capturedIds.single().startsWith("EMAIL-"), "无 ORCID 时主键必须是 EMAIL-*")
        val rawIds = capturedMaps.single()["externalIds"] as Map<*, *>
        assertEquals("A5086928770", rawIds["openAlexAuthorId"])
        assertFalse(rawIds.containsKey("orcid"), "没有 ORCID 就不得凭空写一个")

        val candidateIds = candidateDocs.single()["externalIds"] as Map<*, *>
        assertEquals("A5086928770", candidateIds["openAlexAuthorId"], "晋升 CANDIDATE 后子键必须仍在")
    }

    @Test
    fun `discover never stores a non-canonical author id in externalIds (I-1)`() {
        // I-1 的下游契约：externalIds.openAlexAuthorId 只能是 A+数字；其他形状一律不写。
        val svc = createService()
        val p1 = paper("PMC1", "Test Paper")

        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(p1), null, 1))
        DiscoveryMockHelper.stubExtractAuthorEmails(europePmc,
            listOf(verifiedAuthorEmail("john@oxford.ac.uk", "John", "Smith", true, "Oxford, UK", null,
                openAlexAuthorId = "https://openalex.org/W1234567")))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "john@oxford.ac.uk", EmailValidationResult(2, true))
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        DiscoveryMockHelper.stubIndexToRaw(indexWriterService, true)
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)
        DiscoveryMockHelper.stubEsCandidatePut(restTemplate, true)

        val capturedMaps = mutableListOf<Map<String, Any?>>()
        Mockito.doAnswer { invocation ->
            capturedMaps.add(invocation.getArgument<Any>(1) as Map<String, Any?>)
            true
        }.`when`(indexWriterService).indexToRaw(Mockito.anyString(), Mockito.anyMap())

        svc.discover(PaperSearchCriteria(), "TEST", 42L)

        val externalIds = capturedMaps.single()["externalIds"] as Map<*, *>
        assertFalse(externalIds.containsKey("openAlexAuthorId"), "非 A+数字 的作者 ID 不得入库")
        assertEquals("PMC1", externalIds["pmcId"])
    }

    @Test
    fun `discover counts papers without emails`() {
        val svc = createService()
        val p1 = paper("PMC1", "Test").copy(pmcId = null)

        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(p1), null, 1))
        DiscoveryMockHelper.stubExtractAuthorEmailsEmpty(europePmc, "NO_PMC_ID")

        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L)

        assertEquals(1, result.stats.totalPapers)
        assertEquals(1, result.stats.noEmailPapers)
        assertEquals(0, result.stats.indexed)
    }

    @Test
    fun `discover skips duplicate emails`() {
        val svc = createService()
        val p1 = paper("PMC1", "Test")

        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(p1), null, 1))
        DiscoveryMockHelper.stubExtractAuthorEmails(europePmc,
            listOf(verifiedAuthorEmail("dup@example.com", "A", "B", false, null, null)))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "dup@example.com", EmailValidationResult(2, true))
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 1)

        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L)
        assertEquals(1, result.stats.duplicates)
        assertEquals(0, result.stats.indexed)
    }

    @Test
    fun `discover respects maxPapersPerRun limit`() {
        // c9（I-1）: run 级目标（200）与单页（100）是两件事 —— 目标覆盖两源各一页，
        // 而不是「只处理 100 篇」。到界按全局 cap 命名，不算来源失败。
        val limitedProperties = ExpertDiscoveryProperties(
            enabled = true, maxPapersPerRun = 200, maxAuthorsPerRun = 2_000, includeRawScan = false
        )
        val svc = createService(limitedProperties)
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        stubSource(openAlex, "OPENALEX")
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()
        val epmcRequests = stubPaperSourceRuns(europePmc, 500, pageOf(100, "NEXT-EPMC"))
        stubPaperSourceRuns(openAlex, 500, pageOf(100, "NEXT-OPENALEX", offset = 100))

        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L, includeRawScan = false)

        assertEquals(200, result.stats.totalPapers)
        assertEquals(100, result.stats.bySource["EUROPE_PMC"]?.papersSearched)
        assertEquals(100, result.stats.bySource["OPENALEX"]?.papersSearched)
        assertEquals(1, epmcRequests.size, "全局 cap 到界即停，不再发第二次请求")
        assertEquals(DiscoveryStopReason.GLOBAL_PAPER_LIMIT, result.stats.bySource["EUROPE_PMC"]?.stopReason)
        assertEquals(2, result.stats.pendingSources, "全局 cap 停止仍有可续跑工作")
        assertEquals(200, result.stats.noEmailPapers)
    }

    @Test
    fun `discover rejects invalid email`() {
        val svc = createService()
        val p1 = paper("PMC1", "Test")
        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(p1), null, 1))
        DiscoveryMockHelper.stubExtractAuthorEmails(europePmc,
            listOf(verifiedAuthorEmail("bad-email", "X", "Y", false, null, null)))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "bad-email", EmailValidationResult(0, false, "INVALID_FORMAT"))

        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L)
        assertEquals(1, result.stats.emailRejected)
        assertEquals(0, result.stats.indexed)
    }

    @Test
    fun `discover filters non-eligible and counts reasons`() {
        val svc = createService()
        val p1 = paper("PMC1", "Test")
        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(p1), null, 1))
        DiscoveryMockHelper.stubExtractAuthorEmails(europePmc,
            listOf(verifiedAuthorEmail("filtered@example.com", "A", "B", false, "China", null)))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "filtered@example.com", EmailValidationResult(2, true))
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        DiscoveryMockHelper.stubIndexToRaw(indexWriterService, true)
        DiscoveryMockHelper.stubEligibilityFalse(eligibilityService, listOf("CHINESE_NATIONALITY"))

        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L)
        assertEquals(1, result.stats.indexed)
        assertEquals(1, result.stats.filtered)
        assertEquals(0, result.stats.promoted)
        assertEquals(1, result.stats.filterReasons["CHINESE_NATIONALITY"])
    }

    @Test
    fun `promotion failure increments promotionFailed not promoted`() {
        val svc = createService()
        val p1 = paper("PMC1", "Test")
        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(p1), null, 1))
        DiscoveryMockHelper.stubExtractAuthorEmails(europePmc,
            listOf(verifiedAuthorEmail("john@oxford.ac.uk", "John", "Smith", true, "Oxford, UK", "0000-0001")))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "john@oxford.ac.uk", EmailValidationResult(3, true))
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        DiscoveryMockHelper.stubIndexToRaw(indexWriterService, true)
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)

        Mockito.doReturn(ExpertIndexWriterService.DiscoveryCandidateProjection.WRITE_FAILED)
            .`when`(indexWriterService).projectDiscoveryCandidate(
                Mockito.anyString(), Mockito.any<Map<String, Any?>>() ?: emptyMap(), Mockito.anyString()
            )

        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L)
        assertEquals(1, result.stats.indexed)
        assertEquals(0, result.stats.promoted)
        assertEquals(1, result.stats.promotionFailed)
    }

    @Test
    fun `dedup search error retains entering page and records actionable partial status`() {
        val svc = createService(discoveryProperties.copy(openAlexSearchRecoveryDelays = emptyList()), timeSource = FakeTime())
        val p1 = paper("PMC1", "Test")
        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(p1), null, 1))
        DiscoveryMockHelper.stubExtractAuthorEmails(europePmc,
            listOf(verifiedAuthorEmail("john@oxford.ac.uk", "John", "Smith", true, "Oxford, UK", "0000-0001")))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "john@oxford.ac.uk", EmailValidationResult(3, true))
        installInMemoryCursorStore()

        val dedupRequests = mutableListOf<Any?>()
        Mockito.doAnswer { invocation ->
            dedupRequests += (invocation.getArgument<HttpEntity<*>>(2)).body
            throw org.springframework.web.client.HttpClientErrorException(HttpStatus.INTERNAL_SERVER_ERROR)
        }.`when`(restTemplate).exchange(
            Mockito.contains("/_search"), Mockito.eq(HttpMethod.POST), Mockito.any(),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )

        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L)
        val source = result.stats.bySource["EUROPE_PMC"]!!
        val checkpoint = storedCheckpointFor("EUROPE_PMC")
        assertEquals(0, result.stats.indexed)
        assertEquals(3, dedupRequests.size, "transient failure receives three short attempts")
        assertEquals(1, source.dedupErrors)
        assertEquals(DiscoveryStopReason.DEDUP_INCOMPLETE, source.stopReason)
        assertTrue(source.pendingWork)
        assertEquals(CheckpointState.ACTIVE, checkpoint.state)
        assertNull(checkpoint.cursor)
        assertEquals("PARTIAL_SUCCESS", result.taskFinalStatus)

        val report = mapOf(
            "fixture" to "paper-page-dedup-http-500",
            "fixtureSha256" to java.security.MessageDigest.getInstance("SHA-256")
                .digest("PMC1|john@oxford.ac.uk|cursor=null|next=null".toByteArray())
                .joinToString("") { "%02x".format(it) },
            "actual" to mapOf(
                "pageRequest" to mapOf("source" to "EUROPE_PMC", "cursor" to null, "paperId" to p1.pmcId),
                "dedupSearchRequest" to dedupRequests.first(),
                "dedupSearchResponse" to "HTTP_500",
                "dedupErrors" to source.dedupErrors,
                "indexed" to source.indexed,
                "stopReason" to source.stopReason,
                "checkpoint" to DiscoveryCheckpointCodec.encode(checkpoint.cursor, checkpoint.state == CheckpointState.EXHAUSTED),
                "terminalStatus" to result.taskFinalStatus,
                "pendingWork" to source.pendingWork
            )
        )
        val output = java.nio.file.Paths.get("target/discovery-plan-acceptance/01.json")
        java.nio.file.Files.createDirectories(output.parent)
        java.nio.file.Files.write(output, objectMapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(report))
    }

    @Test
    fun `ES forbidden recovery keeps same query and consumes page once`() {
        val time = FakeTime()
        val svc = createService(timeSource = time)
        val p = paper("PMC403", "Forbidden recovery")
        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(p), null, 1))
        DiscoveryMockHelper.stubExtractAuthorEmails(europePmc,
            listOf(verifiedAuthorEmail("john@oxford.ac.uk", "John", "Smith", true, "Oxford, UK", "0000-0001")))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "john@oxford.ac.uk", EmailValidationResult(3, true))
        DiscoveryMockHelper.stubIndexToRaw(indexWriterService, true)
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)
        installInMemoryCursorStore()
        val requests = mutableListOf<Any?>()
        Mockito.doAnswer { invocation ->
            requests += invocation.getArgument<HttpEntity<*>>(2).body
            if (requests.size < 4) throw HttpClientErrorException(HttpStatus.FORBIDDEN)
            ResponseEntity.ok(objectMapper.readTree("""{"hits":{"total":{"value":0},"hits":[]}}"""))
        }.`when`(restTemplate).exchange(Mockito.contains("/_search"), Mockito.eq(HttpMethod.POST), Mockito.any(),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L)
        assertEquals(4, requests.size)
        assertEquals(1, requests.distinct().size)
        assertEquals(17_000L, time.sleeps.sum())
        assertEquals(1, result.stats.indexed)
        assertEquals(0, result.stats.bySource["EUROPE_PMC"]!!.dedupErrors)
        assertTrue(storedCheckpointFor("EUROPE_PMC").exhausted)
        Mockito.verify(indexWriterService, Mockito.times(1)).indexToRaw(Mockito.anyString(), Mockito.anyMap())
    }

    @Test
    fun `persistent ES forbidden stops after four requests without deferred retries or cursor advance`() {
        val time = FakeTime()
        val svc = createService(timeSource = time)
        val p = paper("PMC403", "Forbidden exhaustion")
        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(p), "NEXT", 2))
        DiscoveryMockHelper.stubExtractAuthorEmails(europePmc,
            listOf(verifiedAuthorEmail("john@oxford.ac.uk", "John", "Smith", true, "Oxford, UK", "0000-0001")))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "john@oxford.ac.uk", EmailValidationResult(3, true))
        installInMemoryCursorStore()
        var calls = 0
        Mockito.doAnswer {
            calls++; throw HttpClientErrorException(HttpStatus.FORBIDDEN)
        }.`when`(restTemplate).exchange(Mockito.contains("/_search"), Mockito.eq(HttpMethod.POST), Mockito.any(),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L)
        val source = result.stats.bySource["EUROPE_PMC"]!!
        assertEquals(4, calls); assertEquals(17_000L, time.sleeps.sum())
        assertEquals(0, result.stats.indexed)
        assertEquals(1, source.dedupErrors)
        assertEquals(DiscoveryStopReason.DEDUP_INCOMPLETE, source.stopReason)
        assertFalse(source.lastFailure!!.retryable)
        assertNull(source.retry)
        assertEquals(CheckpointState.ACTIVE, storedCheckpointFor("EUROPE_PMC").state)
        assertNull(storedCheckpointFor("EUROPE_PMC").cursor)
    }

    @Test
    fun `ES retry cancellation and deadline prevent a second query and preserve checkpoint`() {
        for (deadline in listOf(false, true)) {
            setUp()
            val time = FakeTime()
            val props = if (deadline) discoveryProperties.copy(timeBudget = java.time.Duration.ofMillis(500)) else discoveryProperties
            val svc = createService(props, timeSource = time)
            DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(paper("PMC403", "Cancel")), "NEXT", 2))
            DiscoveryMockHelper.stubExtractAuthorEmails(europePmc,
                listOf(verifiedAuthorEmail("john@oxford.ac.uk", "John", "Smith", true, "Oxford, UK", "0000-0001")))
            DiscoveryMockHelper.stubValidateEmail(emailValidationService, "john@oxford.ac.uk", EmailValidationResult(3, true))
            if (!deadline) Mockito.doAnswer { time.sleeps.sum() >= 500L }.`when`(progressStore).isCancelled(Mockito.anyString())
            installInMemoryCursorStore()
            var calls = 0
            Mockito.doAnswer { calls++; throw HttpClientErrorException(HttpStatus.FORBIDDEN) }.`when`(restTemplate)
                .exchange(Mockito.contains("/_search"), Mockito.eq(HttpMethod.POST), Mockito.any(), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
            val result = svc.discover(PaperSearchCriteria(), "TEST", 42L)
            assertEquals(1, calls)
            assertEquals(500L, time.sleeps.sum())
            assertEquals(0, result.stats.indexed)
            assertFalse(storedCheckpointFor("EUROPE_PMC").exhausted)
            assertNull(storedCheckpointFor("EUROPE_PMC").cursor)
        }
    }

    @Test
    fun `ES mixed forbidden and server failure cannot start a deferred retry budget`() {
        val time = FakeTime()
        val svc = createService(timeSource = time)
        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(paper("PMC403", "Mixed")), "NEXT", 2))
        DiscoveryMockHelper.stubExtractAuthorEmails(europePmc,
            listOf(verifiedAuthorEmail("john@oxford.ac.uk", "John", "Smith", true, "Oxford, UK", "0000-0001")))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "john@oxford.ac.uk", EmailValidationResult(3, true))
        installInMemoryCursorStore()
        var calls = 0
        Mockito.doAnswer {
            calls++
            throw HttpClientErrorException(if (calls < 4) HttpStatus.FORBIDDEN else HttpStatus.SERVICE_UNAVAILABLE)
        }.`when`(restTemplate).exchange(Mockito.contains("/_search"), Mockito.eq(HttpMethod.POST), Mockito.any(),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L)
        val source = result.stats.bySource["EUROPE_PMC"]!!
        assertEquals(4, calls); assertEquals(17_000L, time.sleeps.sum())
        assertEquals(0, result.stats.indexed)
        assertEquals(DiscoveryStopReason.DEDUP_INCOMPLETE, source.stopReason)
        assertFalse(source.lastFailure!!.retryable)
        assertNull(source.retry)
        assertFalse(storedCheckpointFor("EUROPE_PMC").exhausted)
    }

    @Test
    fun `dedup failure keeps active entering cursor for every page cursor combination`() {
        val observations = mutableListOf<Map<String, Any?>>()
        for (entering in listOf(null, "ENTERING-PAGE")) {
            for (next in listOf(null, "NEXT-PAGE")) {
                setUp()
                installInMemoryCursorStore()
                val criteria = PaperSearchCriteria(sources = listOf("EUROPE_PMC"))
                if (entering != null) stubStoredCheckpoint("EUROPE_PMC", entering, criteria)
                DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(paper("PMC-$entering-$next", "Test")), next, 1))
                DiscoveryMockHelper.stubExtractAuthorEmails(europePmc,
                    listOf(verifiedAuthorEmail("john@oxford.ac.uk", "John", "Smith", true, "Oxford, UK", "0000-0001")))
                DiscoveryMockHelper.stubValidateEmail(emailValidationService, "john@oxford.ac.uk", EmailValidationResult(3, true))
                Mockito.doThrow(org.springframework.web.client.HttpClientErrorException(org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR))
                    .`when`(restTemplate).exchange(
                        Mockito.contains("/_search"), Mockito.eq(org.springframework.http.HttpMethod.POST), Mockito.any(),
                        Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
                    )

                val result = createService(discoveryProperties.copy(openAlexSearchRecoveryDelays = emptyList()), timeSource = FakeTime()).discover(criteria, "TEST", 42L)
                val source = result.stats.bySource["EUROPE_PMC"]!!
                val checkpoint = storedCheckpointFor("EUROPE_PMC", criteria)
                assertEquals(entering, checkpoint.cursor)
                assertEquals(CheckpointState.ACTIVE, checkpoint.state)
                assertEquals(DiscoveryStopReason.DEDUP_INCOMPLETE, source.stopReason)
                assertTrue(source.pendingWork)
                observations += mapOf("enteringCursor" to entering, "pageNextCursor" to next,
                    "savedCursor" to checkpoint.cursor, "state" to checkpoint.state.name)
            }
        }
        assertEquals(4, observations.size)
    }
    @Test
    fun `replaying a dedup-failed page preserves existing identity and indexes the remaining author`() {
        val criteria = PaperSearchCriteria(sources = listOf("EUROPE_PMC"))
        val pageCriteria = mutableListOf<PaperSearchCriteria>()
        val p1 = paper("PMC-REPLAY", "Replay").copy(
            authors = listOf(PaperAuthor("First", "Author", "0000-0001", "Oxford, UK"),
                PaperAuthor("Second", "Author", "0000-0002", "Oxford, UK"))
        )
        Mockito.doAnswer { invocation ->
            pageCriteria += invocation.getArgument(0) as PaperSearchCriteria
            if (pageCriteria.size <= 2) PaperSearchResult(listOf(p1), "NEXT", 1)
            else PaperSearchResult(emptyList(), null, 0)
        }.`when`(europePmc).searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())
        val authors = listOf(
            verifiedAuthorEmail("first@ox.ac.uk", "First", "Author", true, "Oxford, UK", "0000-0001"),
            verifiedAuthorEmail("second@ox.ac.uk", "Second", "Author", true, "Oxford, UK", "0000-0002")
        )
        DiscoveryMockHelper.stubExtractAuthorEmails(europePmc, authors)
        authors.forEach { DiscoveryMockHelper.stubValidateEmail(emailValidationService, it.email, EmailValidationResult(2, true)) }
        val rawIds = mutableListOf<String>()
        Mockito.doAnswer { invocation ->
            rawIds += invocation.getArgument(0) as String
            true
        }.`when`(indexWriterService).indexToRaw(Mockito.anyString(), Mockito.anyMap())
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)
        installInMemoryCursorStore()

        var searchCall = 0
        val existingResponse = objectMapper.readTree(
            """{"hits":{"total":{"value":1},"hits":[{"_id":"EXISTING-FIRST","_source":{"email":"first@ox.ac.uk","givenNames":"Original","familyNames":"Identity"}}]}}"""
        )
        Mockito.doAnswer {
            when (searchCall++) {
                0 -> ResponseEntity.ok(objectMapper.readTree("""{"hits":{"total":{"value":0}}}"""))
                1, 2, 3 -> throw org.springframework.web.client.HttpClientErrorException(HttpStatus.INTERNAL_SERVER_ERROR)
                4 -> ResponseEntity.ok(existingResponse)
                else -> ResponseEntity.ok(objectMapper.readTree("""{"hits":{"total":{"value":0}}}"""))
            }
        }.`when`(restTemplate).exchange(
            Mockito.contains("/_search"), Mockito.eq(HttpMethod.POST), Mockito.any(),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )

        val svc = createService(discoveryProperties.copy(openAlexSearchRecoveryDelays = emptyList()), timeSource = FakeTime())
        val first = svc.discover(criteria, "TEST", 42L)
        assertEquals(1, first.stats.bySource["EUROPE_PMC"]?.indexed)
        assertEquals(DiscoveryStopReason.DEDUP_INCOMPLETE, first.stats.bySource["EUROPE_PMC"]?.stopReason)
        val replay = svc.discover(criteria, "TEST", 42L)
        assertEquals(1, replay.stats.bySource["EUROPE_PMC"]?.duplicates)
        assertEquals(1, replay.stats.bySource["EUROPE_PMC"]?.indexed)
        assertEquals(2, rawIds.size, "first author is written once; only second author is added on replay")
        assertEquals(setOf(
            ExpertIdGenerator.generate(null, "first@ox.ac.uk"),
            ExpertIdGenerator.generate(null, "second@ox.ac.uk")
        ), rawIds.toSet())
        assertEquals(listOf(null, null), pageCriteria.take(2).map { it.cursor },
            "replay starts at the retained entering cursor")
        assertEquals(CheckpointState.EXHAUSTED, storedCheckpointFor("EUROPE_PMC", criteria).state)
    }

    @Test
    fun `ORCID dedup failure preserves entering offset and does not report exhaustion`() {
        val criteria = PaperSearchCriteria(
            pageSize = 100, subjectScope = SubjectScopeCatalog.RND_TARGET,
            sources = listOf("ORCID"), cursor = "100"
        )
        stubStoredCheckpoint("ORCID", "100", criteria)
        val template = Mockito.mock(RestTemplate::class.java)
        Mockito.doAnswer { invocation ->
            val uri = invocation.getArgument<URI>(0)
            objectMapper.readTree(if (uri.rawQuery.contains("start=100")) orcidPageBody(1, "found@ox.ac.uk") else """{"expanded-result": []}""")
        }.`when`(template).getForObject(
            Mockito.any(URI::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
        Mockito.doReturn(OrcidDataSource(template, OrcidProperties(enabled = true, requestDelayMs = 0)))
            .`when`(orcidProvider).getIfAvailable()
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "found@ox.ac.uk", EmailValidationResult(2, true))
        Mockito.doThrow(org.springframework.web.client.HttpClientErrorException(HttpStatus.INTERNAL_SERVER_ERROR))
            .`when`(restTemplate).exchange(
                Mockito.contains("/_search"), Mockito.eq(HttpMethod.POST), Mockito.any(),
                Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )

        val result = createService(c4Props().copy(openAlexSearchRecoveryDelays = emptyList()), timeSource = FakeTime()).discover(criteria, "TEST", 42L)
        val source = result.stats.bySource["ORCID"]!!
        val checkpoint = storedCheckpointFor("ORCID", criteria)
        assertEquals(1, source.dedupErrors)
        assertEquals(DiscoveryStopReason.DEDUP_INCOMPLETE, source.stopReason)
        assertEquals(CheckpointState.ACTIVE, checkpoint.state)
        assertEquals("100", checkpoint.cursor)
        assertTrue(source.pendingWork)
    }

    @Test
    fun `ORCID new key replays from first page then resumes itself without deleting old rows`() {
        val criteria = PaperSearchCriteria(
            pageSize = 1, subjectScope = SubjectScopeCatalog.RND_TARGET, sources = listOf("ORCID"))
        installInMemoryCursorStore()
        fun oldKey(source: String, form: PaperSearchCriteria): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(DiscoveryCheckpointCodec.canonicalCriteria(form).toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }.take(DiscoveryCheckpointCodec.HASH_LENGTH)
            return "$source:v2:$digest"
        }
        val oldOrcidKey = oldKey("ORCID", criteria)
        val oldAllKey = oldKey("ORCID", criteria.copy(sources = emptyList()))
        val oldRows = listOf(oldOrcidKey, oldAllKey).map { key ->
            DiscoverySourceCursor(sourceName = key, cursorValue = DiscoveryCheckpointCodec.encode("3|9000", false))
        }
        oldRows.forEach { storedCheckpoints[it.sourceName] = it }
        val oldKeys = storedCheckpoints.keys.toSet()
        val newKey = DiscoveryCheckpointCodec.sourceKey("ORCID", criteria)
        assertNotEquals(oldOrcidKey, newKey)
        val service = createService()
        val oldQueueHash = MessageDigest.getInstance("SHA-256").digest(
            DiscoveryCheckpointCodec.canonicalCriteria(criteria).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val newQueueHash = service.queueQueryHash("ORCID", criteria)
        assertNotEquals(oldQueueHash, newQueueHash)
        assertNull(service.queueLegacySeedCursor("ORCID", criteria))

        val template = RestTemplate()
        val server = MockRestServiceServer.createServer(template)
        val actualUris = mutableListOf<URI>()
        val oneRecord = orcidPageBody(1, "found@ox.ac.uk")
        repeat(2) {
            server.expect { request -> actualUris.add(request.uri) }
                .andRespond(withSuccess(oneRecord, MediaType.APPLICATION_JSON))
        }
        server.expect { request -> actualUris.add(request.uri) }
            .andRespond(withSuccess("""{"expanded-result":[]}""", MediaType.APPLICATION_JSON))
        val source = OrcidDataSource(template, OrcidProperties(enabled = true, requestDelayMs = 0, maxRecordsPerRun = 1))
        Mockito.doReturn(source).`when`(orcidProvider).getIfAvailable()
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "found@ox.ac.uk", EmailValidationResult(0, false))
        val first = service.discover(criteria, "TEST", 42L)
        val firstCursor = storedCheckpoint(newKey)
        assertEquals("0|1", firstCursor.cursor)
        assertEquals(CheckpointState.ACTIVE, firstCursor.state)
        val firstQueueSeed = service.queueLegacySeedCursor("ORCID", criteria)
        assertEquals("0|1", firstQueueSeed)
        val second = service.discover(criteria, "TEST", 42L)
        val secondCursor = storedCheckpoint(newKey)
        assertEquals("0|2", secondCursor.cursor)
        assertEquals("0|2", service.queueLegacySeedCursor("ORCID", criteria))
        source.searchOrcidPage(criteria.copy(cursor = "2|0"))
        server.verify()
        val decodedQueries = actualUris.map {
            URLDecoder.decode(it.rawQuery.substringAfter("q=").substringBefore("&"), "UTF-8")
        }
        assertEquals(listOf("keyword:\"engineering\"", "keyword:\"engineering\"",
            "keyword:\"computer science\""), decodedQueries)
        assertEquals(listOf("0", "1", "0"), actualUris.map {
            it.rawQuery.substringAfter("&start=").substringBefore("&")
        })
        assertEquals(oldKeys, oldKeys.intersect(storedCheckpoints.keys))
        assertEquals(oldRows, oldRows.map { storedCheckpoints.getValue(it.sourceName) })
        val openAlexCriteria = criteria.copy(sources = listOf("OPENALEX"))
        val oldOpenAlexKey = oldKey("OPENALEX", openAlexCriteria)
        val newOpenAlexKey = DiscoveryCheckpointCodec.sourceKey("OPENALEX", openAlexCriteria)
        assertNotEquals(oldOpenAlexKey, newOpenAlexKey)
        val oldOpenAlexQueueHash = MessageDigest.getInstance("SHA-256").digest(
            DiscoveryCheckpointCodec.canonicalCriteria(openAlexCriteria).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        assertNotEquals(oldOpenAlexQueueHash, service.queueQueryHash("OPENALEX", openAlexCriteria))
        val crossrefCriteria = criteria.copy(sources = listOf("CROSSREF"))
        assertEquals(oldKey("CROSSREF", crossrefCriteria), DiscoveryCheckpointCodec.sourceKey("CROSSREF", crossrefCriteria))

        val report = mapOf(
            "actualRequests" to actualUris.mapIndexed { index, uri ->
                mapOf("actualUri" to uri.toASCIIString(), "decodedQuery" to decodedQueries[index],
                    "start" to uri.rawQuery.substringAfter("&start=").substringBefore("&"),
                    "rows" to uri.rawQuery.substringAfter("&rows=").substringBefore("&")) },
            "oldOrcidKey" to oldOrcidKey, "newOrcidKey" to newKey,
            "oldOrcidQueueHash" to oldQueueHash, "newOrcidQueueHash" to newQueueHash,
            "oldOpenAlexKey" to oldOpenAlexKey, "newOpenAlexKey" to newOpenAlexKey,
            "firstCursor" to firstCursor.cursor, "secondCursor" to secondCursor.cursor,
            "firstQueueSeed" to firstQueueSeed, "oldRowsRemaining" to oldKeys.count { it in storedCheckpoints },
            "oldRowsDeleted" to oldKeys.count { it !in storedCheckpoints },
            "firstRunRequests" to first.stats.bySource["ORCID"]?.apiRequests,
            "secondRunRequests" to second.stats.bySource["ORCID"]?.apiRequests
        )
        val path = Paths.get("target/discovery-plan-acceptance/09a.json")
        Files.createDirectories(path.parent)
        Files.write(path, objectMapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(report))
    }

    @Test
    fun `discover normalizes email to lowercase`() {
        val svc = createService()
        val p1 = paper("PMC1", "Test")
        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(p1), null, 1))
        DiscoveryMockHelper.stubExtractAuthorEmails(europePmc,
            listOf(verifiedAuthorEmail("John@Oxford.ac.uk", "John", "Smith", true, "Oxford, UK", "0000-0001")))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "John@Oxford.ac.uk", EmailValidationResult(3, true))
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        DiscoveryMockHelper.stubEsCandidatePut(restTemplate, true)
        DiscoveryMockHelper.stubIndexToRaw(indexWriterService, true)
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)

        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L)
        assertEquals(1, result.stats.indexed)
    }

    @Test
    fun `discover respects maxAuthorsPerRun limit`() {
        val limitedProperties = ExpertDiscoveryProperties(enabled = true, maxPapersPerRun = 100, maxAuthorsPerRun = 2)
        val svc = createService(limitedProperties)
        val p1 = paper("PMC1", "Paper 1")

        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(p1), null, 1))
        DiscoveryMockHelper.stubExtractAuthorEmails(europePmc,
            listOf(
                verifiedAuthorEmail("a1@example.com", "A", "One", false, null, null),
                verifiedAuthorEmail("a2@example.com", "B", "Two", false, null, null)
            ))

        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "a1@example.com", EmailValidationResult(2, true))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "a2@example.com", EmailValidationResult(2, true))
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        DiscoveryMockHelper.stubIndexToRaw(indexWriterService, true)
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)
        DiscoveryMockHelper.stubEsCandidatePut(restTemplate, true)

        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L)
        assertEquals(2, result.stats.indexed)
    }

    @Test
    fun `no ORCID expert indexed but not promoted due to MISSING_ORCID`() {
        val svc = createService()
        val p1 = paper("PMC1", "Test")
        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(p1), null, 1))
        DiscoveryMockHelper.stubExtractAuthorEmails(europePmc,
            listOf(verifiedAuthorEmail("no-orcid@example.com", "No", "Orcid", false, "Some Lab", null)))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "no-orcid@example.com", EmailValidationResult(2, true))
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        DiscoveryMockHelper.stubIndexToRaw(indexWriterService, true)
        DiscoveryMockHelper.stubEligibilityFalse(eligibilityService, listOf("MISSING_ORCID"))

        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L)

        assertEquals(1, result.stats.indexed)
        assertEquals(0, result.stats.promoted)
        assertEquals(1, result.stats.filtered)
        assertEquals(1, result.stats.filterReasons["MISSING_ORCID"])
    }

    @Test
    fun `circuit breaker trips after 5 consecutive 429s with apiRequests equal to 5`() {
        val svc = createService()
        DiscoveryMockHelper.stubSearchPapersThrows(europePmc,
            org.springframework.web.client.HttpClientErrorException(org.springframework.http.HttpStatus.TOO_MANY_REQUESTS))

        val result = svc.discover(PaperSearchCriteria(cursor = "0"), "TEST", 42L)
        val sourceStats = result.stats.bySource["EUROPE_PMC"]
        assertEquals(5, sourceStats?.apiRequests)
        assertEquals(1, sourceStats?.failureReasons?.get("CIRCUIT_BREAKER"))
    }

    @Test
    fun `circuit breaker trips after 5 consecutive 503s with apiRequests equal to 5`() {
        val svc = createService()
        DiscoveryMockHelper.stubSearchPapersThrows(europePmc,
            org.springframework.web.client.HttpClientErrorException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE))

        val result = svc.discover(PaperSearchCriteria(cursor = "0"), "TEST", 42L)
        val sourceStats = result.stats.bySource["EUROPE_PMC"]
        assertEquals(5, sourceStats?.apiRequests)
        assertEquals(1, sourceStats?.failureReasons?.get("CIRCUIT_BREAKER"))
    }

    @Test
    fun `normal timeout request counts toward apiRequests`() {
        val svc = createService()
        DiscoveryMockHelper.stubSearchPapersThrows(europePmc, RuntimeException("timeout"))

        val result = svc.discover(PaperSearchCriteria(cursor = "0"), "TEST", 42L)
        val sourceStats = result.stats.bySource["EUROPE_PMC"]
        assertEquals(1, sourceStats?.apiRequests)
        assertEquals(1, sourceStats?.failureReasons?.get("SEARCH_FAILED"))
    }

    @Test
    fun `per-source maxPapersPerSource limit is enforced`() {
        val limitedProperties = ExpertDiscoveryProperties(enabled = true, maxPapersPerRun = 100, maxAuthorsPerRun = 100)
        val svc = createService(limitedProperties)
        val papers = (1..5).map { paper("PMC$it", "Paper $it") }
        DiscoveryMockHelper.stubMaxPapersPerSource(europePmc, 3)
        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(papers, null, 5))
        DiscoveryMockHelper.stubExtractAuthorEmailsEmpty(europePmc, "NO_EMAIL_IN_FULLTEXT")

        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L)
        assertEquals(3, result.stats.totalPapers)
        val sourceStats = result.stats.bySource["EUROPE_PMC"]
        assertEquals(3, sourceStats?.papersSearched)
    }

    @Test
    fun `NO_EMAIL_IN_FULLTEXT increments both fulltextObtained and noEmailInFulltext`() {
        val svc = createService()
        val p1 = paper("PMC1", "Test")
        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(p1), null, 1))
        DiscoveryMockHelper.stubExtractAuthorEmailsEmpty(europePmc, "NO_EMAIL_IN_FULLTEXT")

        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L)
        val sourceStats = result.stats.bySource["EUROPE_PMC"]
        assertEquals(1, sourceStats?.fulltextObtained)
        assertEquals(1, sourceStats?.noEmailInFulltext)
    }

    @Test
    fun `FULLTEXT_FETCH_FAILED does not increment fulltextObtained`() {
        val svc = createService()
        val p1 = paper("PMC1", "Test")
        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(p1), null, 1))
        DiscoveryMockHelper.stubExtractAuthorEmailsOutcome(europePmc,
            currentExtraction(emptyList(), "FULLTEXT_XML", "FULLTEXT_FETCH_FAILED", httpRequests = 1))

        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L)
        val sourceStats = result.stats.bySource["EUROPE_PMC"]
        assertEquals(0, sourceStats?.fulltextObtained)
        assertEquals(1, sourceStats?.failureReasons?.get("FULLTEXT_FETCH_FAILED"))
    }

    @Test
    fun `batchRejectReasons contains per-batch delta not cumulative totals`() {
        val svc = createService()
        val p1 = paper("PMC1", "Paper 1")
        val p2 = paper("PMC2", "Paper 2")
        val p3 = paper("PMC3", "Paper 3")

        DiscoveryMockHelper.stubSearchPapersSequence(europePmc,
            PaperSearchResult(listOf(p1, p2), "cursor2", 3),
            PaperSearchResult(listOf(p3), null, 3)
        )

        DiscoveryMockHelper.stubExtractAuthorEmailsSequence(europePmc,
            currentExtraction(emptyList(), "FULLTEXT_XML", "NO_EMAIL_IN_FULLTEXT", httpRequests = 1),
            currentExtraction(emptyList(), "FULLTEXT_XML", "NO_EMAIL_IN_FULLTEXT", httpRequests = 1),
            currentExtraction(
                listOf(verifiedAuthorEmail("dup@oxford.ac.uk", "John", "Smith", true, "Oxford, UK", "0000-0001")),
                "FULLTEXT_XML", null, httpRequests = 1
            )
        )

        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "dup@oxford.ac.uk", EmailValidationResult(3, true))
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 1)
        DiscoveryMockHelper.stubIndexToRaw(indexWriterService, true)
        DiscoveryMockHelper.stubEsCandidatePut(restTemplate, true)
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)

        val captured = mutableListOf<TaskProgress>()
        DiscoveryMockHelper.captureProgressUpdates(progressStore, captured)

        svc.discover(PaperSearchCriteria(), "TEST", 42L)

        val batchProgress = captured.filter {
            it.status == "RUNNING" && it.details?.get("currentSource") == "EUROPE_PMC"
        }.sortedBy { it.batchNumber }

        assertEquals(2, batchProgress.size)
        assertEquals(mapOf("NO_EMAIL_IN_FULLTEXT" to 2), batchProgress[0].batchRejectReasons)
        assertEquals(mapOf("DUPLICATE" to 1, "IDENTITY_EXISTING_UNVERIFIED" to 1), batchProgress[1].batchRejectReasons)
    }

    @Test
    fun `PDF_DOWNLOAD_FAILED does not increment fulltextObtained`() {
        val svc = createService()
        val p1 = paper("PMC1", "Test")
        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(p1), null, 1))
        DiscoveryMockHelper.stubExtractAuthorEmailsOutcome(europePmc,
            currentExtraction(emptyList(), "PDF_PARSE", "PDF_DOWNLOAD_FAILED", httpRequests = 1))

        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L)
        val sourceStats = result.stats.bySource["EUROPE_PMC"]
        assertEquals(0, sourceStats?.fulltextObtained)
        assertEquals(1, sourceStats?.pdfDownloadFailed)
    }

    @Test
    fun `NO_EMAIL_IN_HTML counts as content obtained and keeps its own reason (I-3)`() {
        // c10（I-3）：取到 HTML 就是获取内容成功，但仍单列 NO_EMAIL_IN_HTML —— HTML 不保证是论文全文。
        val svc = createService()
        val p1 = paper("PMC1", "Test")
        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(p1), null, 1))
        DiscoveryMockHelper.stubExtractAuthorEmailsOutcome(europePmc,
            currentExtraction(
                emptyList(), "HTML_FALLBACK", "NO_EMAIL_IN_HTML",
                httpRequests = 1, fulltextObtained = true
            ))

        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L)
        val sourceStats = result.stats.bySource["EUROPE_PMC"]
        assertEquals(1, sourceStats?.fulltextObtained)
        assertEquals(1, sourceStats?.noEmailInFulltext)
        assertEquals(1, sourceStats?.failureReasons?.get("NO_EMAIL_IN_HTML"))
        assertEquals(0, sourceStats?.pdfDownloadFailed)
    }

    @Test
    fun `an explicit not-obtained declaration is not content obtained (I-3)`() {
        val svc = createService()
        val p1 = paper("PMC1", "Test")
        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(p1), null, 1))
        DiscoveryMockHelper.stubExtractAuthorEmailsOutcome(europePmc,
            currentExtraction(emptyList(), "PDF_PARSE", null, httpRequests = 1, fulltextObtained = false))

        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L)
        val sourceStats = result.stats.bySource["EUROPE_PMC"]
        assertEquals(0, sourceStats?.fulltextObtained)
        assertEquals(0, sourceStats?.noEmailInFulltext)
    }

    @Test
    fun `an adapter without the declaration keeps the previous derivation (I-4, V-3)`() {
        // 旧适配器（EuropePMC/CORE/arXiv/Crossref）不声明 fulltextObtained：推导必须与改动前逐字一致。
        val svc = createService()
        val p1 = paper("PMC1", "Test")
        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(p1), null, 1))
        DiscoveryMockHelper.stubExtractAuthorEmailsOutcome(europePmc,
            currentExtraction(emptyList(), "FULLTEXT_XML", null))

        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L)
        val sourceStats = result.stats.bySource["EUROPE_PMC"]
        assertEquals(1, sourceStats?.fulltextObtained)
        assertEquals(1, sourceStats?.noEmailInFulltext)
    }

    @Test
    fun `download failure categories reach the per-source details summary (I-3)`() {
        // c10（I-3）：失败类别要能出现在任务 details_json 的 bySource.failureReasons 里，运营才能按桶看。
        val svc = createService()
        val p1 = paper("PMC1", "Test")
        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(p1), null, 1))
        DiscoveryMockHelper.stubExtractAuthorEmailsOutcome(europePmc,
            currentExtraction(
                emptyList(), "PDF_PARSE", "PDF_DOWNLOAD_FAILED",
                httpRequests = 1, fulltextObtained = false, downloadFailureCategory = "HTTP_403"
            ))

        val captured = mutableListOf<TaskProgress>()
        DiscoveryMockHelper.captureProgressUpdates(progressStore, captured)

        svc.discover(PaperSearchCriteria(), "TEST", 42L)

        val sourceDetails = (captured.last().details?.get("bySource") as Map<*, *>)["EUROPE_PMC"] as Map<*, *>
        val failureReasons = sourceDetails["failureReasons"] as Map<*, *>
        assertEquals(1, failureReasons["HTTP_403"])
        assertEquals(1, failureReasons["PDF_DOWNLOAD_FAILED"])
        assertEquals(1, sourceDetails["pdfDownloadFailed"])
        assertEquals(0, sourceDetails["fulltextObtained"])
    }

    @Test
    fun `one paper with two download attempts counts one paper and two requests (V-1, I-3)`() {
        // c10（I-1/I-3）：回退两次的同一篇论文只算 1 篇，下载尝试数单独计（这里体现为 httpRequests）。
        val svc = createService()
        val p1 = paper("PMC1", "Test")
        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(p1), null, 1))
        DiscoveryMockHelper.stubExtractAuthorEmailsOutcome(europePmc,
            currentExtraction(
                listOf(verifiedAuthorEmail("a1@example.com", "A", "One", false, null, null)),
                "PDF_PARSE", null, httpRequests = 2, fulltextObtained = true
            ))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "a1@example.com", EmailValidationResult(2, true))
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        DiscoveryMockHelper.stubIndexToRaw(indexWriterService, true)
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)
        DiscoveryMockHelper.stubEsCandidatePut(restTemplate, true)

        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L)
        val sourceStats = result.stats.bySource["EUROPE_PMC"]
        assertEquals(1, sourceStats?.papersSearched)
        assertEquals(1, sourceStats?.fulltextAttempted)
        assertEquals(1, sourceStats?.fulltextObtained)
        assertEquals(1, sourceStats?.indexed)
        assertEquals(3, sourceStats?.apiRequests, "1 次搜索请求 + 2 次下载尝试：同一篇绝不因回退被计成两篇")
    }

    @Test
    fun `ORCID progress uses same unit for processedCount and totalCount`() {
        val svc = createService(ExpertDiscoveryProperties(enabled = true, maxPapersPerRun = 100, maxAuthorsPerRun = 200))
        val orcid = Mockito.mock(OrcidDataSource::class.java)
        Mockito.doReturn(orcid).`when`(orcidProvider).getIfAvailable()
        DiscoveryMockHelper.stubOrcidSourceName(orcid)
        Mockito.doCallRealMethod().`when`(orcid).orcidRecordToAuthorEmails((Mockito.any(OrcidDataSource.OrcidRecord::class.java) ?: OrcidDataSource.OrcidRecord("test", "A", "B", emptyList(), null, null)))
        DiscoveryMockHelper.stubOrcidMaxRecordsPerRun(orcid, 25)

        val records = (1..10).map { OrcidDataSource.OrcidRecord(
            orcidId = "0000-000$it", givenNames = "Test", familyNames = "$it",
            emails = listOf("test$it@example.com"), institutionName = "Univ", country = null
        )}
        stubOrcid(orcid, records)

        for (i in 1..10) {
            DiscoveryMockHelper.stubValidateEmail(emailValidationService, "test$i@example.com", EmailValidationResult(2, true))
        }
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        DiscoveryMockHelper.stubIndexToRaw(indexWriterService, true)
        DiscoveryMockHelper.stubEsCandidatePut(restTemplate, true)
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)

        val captured = mutableListOf<TaskProgress>()
        DiscoveryMockHelper.captureProgressUpdates(progressStore, captured)

        svc.discover(PaperSearchCriteria(), "TEST", 42L)

        val orcidProgress = captured.find {
            it.status == "RUNNING" && it.details?.get("currentSource") == "ORCID"
        }
        assertNotNull(orcidProgress, "Should have RUNNING progress with currentSource=ORCID")
        assertEquals(10, orcidProgress!!.processedCount)
        assertEquals(25, orcidProgress.totalCount)
        assertTrue(orcidProgress.processedCount <= orcidProgress.totalCount)
    }

    @Test
    fun `ORCID batchProcessed equals actually processed records when API returns more than limit`() {
        val svc = createService()
        val orcid = Mockito.mock(OrcidDataSource::class.java)
        Mockito.doReturn(orcid).`when`(orcidProvider).getIfAvailable()
        DiscoveryMockHelper.stubOrcidSourceName(orcid)
        Mockito.doCallRealMethod().`when`(orcid).orcidRecordToAuthorEmails((Mockito.any(OrcidDataSource.OrcidRecord::class.java) ?: OrcidDataSource.OrcidRecord("test", "A", "B", emptyList(), null, null)))
        DiscoveryMockHelper.stubOrcidMaxRecordsPerRun(orcid, 5)

        val records = (1..20).map { OrcidDataSource.OrcidRecord(
            orcidId = "0000-000$it", givenNames = "Test", familyNames = "$it",
            emails = listOf("test$it@example.com"), institutionName = "Univ", country = null
        )}
        stubOrcid(orcid, records)

        for (i in 1..5) {
            DiscoveryMockHelper.stubValidateEmail(emailValidationService, "test$i@example.com", EmailValidationResult(2, true))
        }
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        DiscoveryMockHelper.stubIndexToRaw(indexWriterService, true)
        DiscoveryMockHelper.stubEsCandidatePut(restTemplate, true)
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)

        val captured = mutableListOf<TaskProgress>()
        DiscoveryMockHelper.captureProgressUpdates(progressStore, captured)

        svc.discover(PaperSearchCriteria(), "TEST", 42L)

        val orcidProgress = captured.find {
            it.status == "RUNNING" && it.details?.get("currentSource") == "ORCID"
        }
        assertNotNull(orcidProgress, "Should have RUNNING progress with currentSource=ORCID")
        assertEquals(5, orcidProgress!!.batchProcessed,
            "batchProcessed should only count actually processed records, not API response size")
        assertEquals(5, orcidProgress.processedCount)
        assertEquals(5, orcidProgress.totalCount)
    }

    @Test
    fun `ORCID batchRejected equals batchProcessed minus batchPassed`() {
        val svc = createService()
        val orcid = Mockito.mock(OrcidDataSource::class.java)
        Mockito.doReturn(orcid).`when`(orcidProvider).getIfAvailable()
        DiscoveryMockHelper.stubOrcidSourceName(orcid)
        Mockito.doCallRealMethod().`when`(orcid).orcidRecordToAuthorEmails((Mockito.any(OrcidDataSource.OrcidRecord::class.java) ?: OrcidDataSource.OrcidRecord("test", "A", "B", emptyList(), null, null)))
        DiscoveryMockHelper.stubOrcidMaxRecordsPerRun(orcid, 10)

        val records = (1..5).map { OrcidDataSource.OrcidRecord(
            orcidId = "0000-000$it", givenNames = "Test", familyNames = "$it",
            emails = listOf("test$it@example.com"), institutionName = "Univ", country = null
        )}
        stubOrcid(orcid, records)

        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "test1@example.com", EmailValidationResult(0, false))
        for (i in 2..5) {
            DiscoveryMockHelper.stubValidateEmail(emailValidationService, "test$i@example.com", EmailValidationResult(2, true))
        }
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        DiscoveryMockHelper.stubIndexToRaw(indexWriterService, true)
        DiscoveryMockHelper.stubEsCandidatePut(restTemplate, true)
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)

        val captured = mutableListOf<TaskProgress>()
        DiscoveryMockHelper.captureProgressUpdates(progressStore, captured)

        svc.discover(PaperSearchCriteria(), "TEST", 42L)

        val orcidProgress = captured.find {
            it.status == "RUNNING" && it.details?.get("currentSource") == "ORCID"
        }
        assertNotNull(orcidProgress, "Should have RUNNING progress with currentSource=ORCID")
        assertEquals(5, orcidProgress!!.batchProcessed)
        assertEquals(4, orcidProgress.batchPassed)
        assertEquals(1, orcidProgress.batchRejected)
        assertEquals(orcidProgress.batchProcessed, orcidProgress.batchPassed + orcidProgress.batchRejected)
    }

    @Test
    fun `ORCID progress not corrupted by preceding Europe PMC papers`() {
        val svc = createService(ExpertDiscoveryProperties(enabled = true, maxPapersPerRun = 100, maxAuthorsPerRun = 200))
        // First, stub Europe PMC to process 3 papers
        val papers = (1..3).map { paper("PMC$it", "Paper $it") }
        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(papers, null, 3))
        DiscoveryMockHelper.stubExtractAuthorEmails(europePmc,
            (1..3).map { verifiedAuthorEmail("emc$it@oxford.ac.uk", "Author", "$it", true, "Oxford, UK", "0000-000$it") }
        )
        for (i in 1..3) {
            DiscoveryMockHelper.stubValidateEmail(emailValidationService, "emc$i@oxford.ac.uk", EmailValidationResult(2, true))
        }
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        DiscoveryMockHelper.stubIndexToRaw(indexWriterService, true)
        DiscoveryMockHelper.stubEsCandidatePut(restTemplate, true)
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)

        // Then, stub ORCID to process 10 records
        val orcid = Mockito.mock(OrcidDataSource::class.java)
        Mockito.doReturn(orcid).`when`(orcidProvider).getIfAvailable()
        DiscoveryMockHelper.stubOrcidSourceName(orcid)
        Mockito.doCallRealMethod().`when`(orcid).orcidRecordToAuthorEmails((Mockito.any(OrcidDataSource.OrcidRecord::class.java) ?: OrcidDataSource.OrcidRecord("test", "A", "B", emptyList(), null, null)))
        DiscoveryMockHelper.stubOrcidMaxRecordsPerRun(orcid, 25)
        val orcidRecords = (1..10).map { OrcidDataSource.OrcidRecord(
            orcidId = "0000-000$it", givenNames = "O", familyNames = "$it",
            emails = listOf("or$it@univ.edu"), institutionName = "Univ", country = null
        )}
        stubOrcid(orcid, orcidRecords)
        for (i in 1..10) {
            DiscoveryMockHelper.stubValidateEmail(emailValidationService, "or$i@univ.edu", EmailValidationResult(2, true))
        }

        val captured = mutableListOf<TaskProgress>()
        DiscoveryMockHelper.captureProgressUpdates(progressStore, captured)

        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L)
        assertEquals(13, result.stats.totalPapers)

        val orcidProgress = captured.find {
            it.status == "RUNNING" && it.details?.get("currentSource") == "ORCID"
        }
        assertNotNull(orcidProgress)
        assertEquals(10, orcidProgress!!.processedCount,
            "ORCID processedCount must be 10 (ORCID records), not 13 (global papers)")
        assertEquals(25, orcidProgress.totalCount)
        assertTrue(orcidProgress.processedCount <= orcidProgress.totalCount)
    }

    @Test
    fun `ORCID batch stops at global author limit without counting unprocessed records`() {
        val svc = createService(ExpertDiscoveryProperties(enabled = true, maxPapersPerRun = 100, maxAuthorsPerRun = 2))
        val orcid = Mockito.mock(OrcidDataSource::class.java)
        Mockito.doReturn(orcid).`when`(orcidProvider).getIfAvailable()
        DiscoveryMockHelper.stubOrcidSourceName(orcid)
        Mockito.doCallRealMethod().`when`(orcid).orcidRecordToAuthorEmails((Mockito.any(OrcidDataSource.OrcidRecord::class.java) ?: OrcidDataSource.OrcidRecord("test", "A", "B", emptyList(), null, null)))
        DiscoveryMockHelper.stubOrcidMaxRecordsPerRun(orcid, 100)

        // API returns 10 records, each with one valid email
        val records = (1..10).map { OrcidDataSource.OrcidRecord(
            orcidId = "0000-000$it", givenNames = "Test", familyNames = "$it",
            emails = listOf("test$it@example.com"), institutionName = "Univ", country = null
        )}
        stubOrcid(orcid, records)

        for (i in 1..10) {
            DiscoveryMockHelper.stubValidateEmail(emailValidationService, "test$i@example.com", EmailValidationResult(2, true))
        }
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        DiscoveryMockHelper.stubIndexToRaw(indexWriterService, true)
        DiscoveryMockHelper.stubEsCandidatePut(restTemplate, true)
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)

        val captured = mutableListOf<TaskProgress>()
        DiscoveryMockHelper.captureProgressUpdates(progressStore, captured)

        svc.discover(PaperSearchCriteria(), "TEST", 42L)

        val orcidProgress = captured.find {
            it.status == "RUNNING" && it.details?.get("currentSource") == "ORCID"
        }
        assertNotNull(orcidProgress)
        assertEquals(2, orcidProgress!!.batchProcessed,
            "Only 2 records should be processed before hitting maxAuthorsPerRun=2")
        assertEquals(2, orcidProgress.processedCount)
        assertEquals(
            orcidProgress.batchProcessed,
            orcidProgress.batchPassed + orcidProgress.batchRejected,
            "batchProcessed must equal batchPassed + batchRejected"
        )
    }

    @Test
    fun `enrichExistingExperts processes all pending experts without limit`() {
        val svc = createService()
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()

        val experts = (1..5).map { i ->
            com.weibo.talentintroduction.expert.domain.ExpertProfile(
                orcidId = "0000-000$i", email = "e$i@example.com",
                givenNames = "Test", familyNames = "$i",
                country = "US", keyword = null, employment = null
            )
        }
        val enrichment = AuthorEnrichment(hIndex = 10, citationCount = 100, worksCount = 5)

        ScrollExpertsMockHelper.stubSearchAfterExpertsFiltered(expertSearchService, listOf(experts))
        ScrollExpertsMockHelper.stubCountExperts(expertSearchService, 5L, 5L)
        Mockito.doAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            val orcids = invocation.arguments[0] as List<String>
            orcids.associateWith { EnrichmentOutcome.Success(enrichment) }
        }.`when`(openAlex).batchEnrichByOrcids(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
        DiscoveryMockHelper.stubEsEnrichmentHeadExists(restTemplate)
        Mockito.doReturn(ResponseEntity.ok(objectMapper.createObjectNode()) as ResponseEntity<*>)
            .`when`(restTemplate).exchange(
                Mockito.anyString(),
                Mockito.eq(org.springframework.http.HttpMethod.POST),
                Mockito.any(),
                Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )

        val result = svc.enrichExistingExperts()
        assertEquals(5, result.enriched)
        assertEquals(0, result.failed)
    }

    @Test
    fun `hasDueEnrichmentJobs 只读探针不领取、不推进、不写任何任务状态 (R-3, V-3)`() {
        val svc = createService()
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()
        val due = ExpertAcademicEnrichmentJob(
            id = 5L, expertDocId = "A-1", source = "OPENALEX",
            status = ExpertAcademicEnrichmentJob.STATUS_PENDING, attempts = 0,
            nextAttemptAt = LocalDateTime.now().minusMinutes(1)
        )
        Mockito.doReturn(listOf(due)).`when`(enrichmentJobRepository)
            .findDueCandidates(eqValue(1), anyDateTime())

        assertTrue(svc.hasDueEnrichmentJobs(), "有到期任务时探针为真")

        // 只读：不写租约、不改状态、也不经 07 的领取入口
        Mockito.verify(enrichmentJobRepository, Mockito.never()).claimById(
            Mockito.anyLong(), Mockito.anyString(), anyDateTime(),
            anyDateTime()
        )
        Mockito.verify(enrichmentJobService, Mockito.never())
            .claimDue(Mockito.anyInt(), anyDateTime())
        Mockito.verify(enrichmentJobRepository, Mockito.never())
            .insertIfAbsent(Mockito.anyString(), Mockito.anyString(), Mockito.any(), anyDateTime())
    }

    @Test
    fun `hasDueEnrichmentJobs 在没有 OpenAlex 或没有到期任务时为假且不落任何领取动作 (R-3, V-3)`() {
        val withoutOpenAlex = createService()
        assertFalse(withoutOpenAlex.hasDueEnrichmentJobs(), "OpenAlex 未启用时不存在可领取的任务")
        Mockito.verify(enrichmentJobRepository, Mockito.never())
            .findDueCandidates(Mockito.anyInt(), anyDateTime())

        val svc = createService()
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()
        Mockito.doReturn(emptyList<ExpertAcademicEnrichmentJob>()).`when`(enrichmentJobRepository)
            .findDueCandidates(eqValue(1), anyDateTime())

        assertFalse(svc.hasDueEnrichmentJobs(), "没有到期任务时探针为假")

        Mockito.verify(enrichmentJobRepository, Mockito.never())
            .claimById(Mockito.anyLong(), Mockito.anyString(), anyDateTime(),
                anyDateTime())
        Mockito.verify(enrichmentJobService, Mockito.never())
            .claimDue(Mockito.anyInt(), anyDateTime())
    }

    @Test
    fun `enrichExistingExperts skips expert enriched exactly 30 days ago`() {
        val svc = createService()
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()

        ScrollExpertsMockHelper.stubCountExperts(expertSearchService, 1L, 0L)
        ScrollExpertsMockHelper.stubSearchAfterExpertsFiltered(expertSearchService, emptyList())

        val result = svc.enrichExistingExperts()

        assertEquals(0, result.enriched)
        assertEquals(0, result.failed)
        Mockito.verify(openAlex, Mockito.never()).batchEnrichByOrcids(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
    }

    @Test
    fun `enrichExistingExperts re-enriches expert enriched 31 days ago`() {
        val svc = createService()
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()

        val enrichedAt = LocalDate.now().minusDays(31).format(DateTimeFormatter.ISO_LOCAL_DATE) + " 10:00:00"
        val expert = com.weibo.talentintroduction.expert.domain.ExpertProfile(
            orcidId = "0000-0031", email = "e31@example.com",
            givenNames = "Test", familyNames = "ThirtyOne",
            country = "US", keyword = null, employment = null,
            enrichedAt = enrichedAt
        )
        val enrichment = AuthorEnrichment(hIndex = 12, citationCount = 200, worksCount = 8)

        ScrollExpertsMockHelper.stubSearchAfterExpertsFiltered(expertSearchService, listOf(listOf(expert)))
        ScrollExpertsMockHelper.stubCountExperts(expertSearchService, 1L, 1L)
        Mockito.doAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            val orcids = invocation.arguments[0] as List<String>
            orcids.associateWith { EnrichmentOutcome.Success(enrichment) }
        }.`when`(openAlex).batchEnrichByOrcids(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
        DiscoveryMockHelper.stubEsEnrichmentHeadExists(restTemplate)
        Mockito.doReturn(ResponseEntity.ok(objectMapper.createObjectNode()) as ResponseEntity<*>)
            .`when`(restTemplate).exchange(
                Mockito.anyString(),
                Mockito.eq(org.springframework.http.HttpMethod.POST),
                Mockito.any(),
                Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )

        val result = svc.enrichExistingExperts()

        assertEquals(1, result.enriched)
        assertEquals(0, result.failed)
        Mockito.verify(openAlex).batchEnrichByOrcids(
            eqValue(listOf("0000-0031")), eqValue(RequestKind.HISTORY_ENRICHMENT)
        )
    }

    @Test
    fun `enrichExistingExperts uses batch API`() {
        val svc = createService()
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()

        val experts = (1..500).map { i ->
            com.weibo.talentintroduction.expert.domain.ExpertProfile(
                orcidId = String.format("0000-%04d", i), email = "e$i@example.com",
                givenNames = "Test", familyNames = "$i",
                country = "US", keyword = null, employment = null
            )
        }
        val enrichment = AuthorEnrichment(hIndex = 10, citationCount = 100, worksCount = 5)

        ScrollExpertsMockHelper.stubSearchAfterExpertsFiltered(expertSearchService, listOf(experts))
        ScrollExpertsMockHelper.stubCountExperts(expertSearchService, 500L, 500L)
        Mockito.doAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            val orcids = invocation.arguments[0] as List<String>
            orcids.associateWith { EnrichmentOutcome.Success(enrichment) }
        }.`when`(openAlex).batchEnrichByOrcids(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
        DiscoveryMockHelper.stubEsEnrichmentHeadExists(restTemplate)
        Mockito.doReturn(ResponseEntity.ok(objectMapper.createObjectNode()) as ResponseEntity<*>)
            .`when`(restTemplate).exchange(
                Mockito.anyString(),
                Mockito.eq(org.springframework.http.HttpMethod.POST),
                Mockito.any(),
                Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )

        val result = svc.enrichExistingExperts()

        assertEquals(500, result.enriched)
        Mockito.verify(openAlex, Mockito.times(10)).batchEnrichByOrcids(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
    }

    @Test
    fun `enrichExistingExperts retries RateLimited batch without counting failures`() {
        val svc = createService()
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()

        val experts = (1..55).map { i ->
            com.weibo.talentintroduction.expert.domain.ExpertProfile(
                orcidId = String.format("0000-%04d", i), email = "e$i@example.com",
                givenNames = "Test", familyNames = "$i",
                country = "US", keyword = null, employment = null
            )
        }
        val enrichment = AuthorEnrichment(hIndex = 10, citationCount = 100, worksCount = 5)
        var batchCalls = 0

        ScrollExpertsMockHelper.stubSearchAfterExpertsFiltered(expertSearchService, listOf(experts))
        ScrollExpertsMockHelper.stubCountExperts(expertSearchService, 55L, 55L)
        Mockito.doAnswer { invocation ->
            batchCalls++
            @Suppress("UNCHECKED_CAST")
            val orcids = invocation.arguments[0] as List<String>
            if (batchCalls == 1) {
                orcids.associateWith { EnrichmentOutcome.RateLimited(10L) }
            } else {
                orcids.associateWith { EnrichmentOutcome.Success(enrichment) }
            }
        }.`when`(openAlex).batchEnrichByOrcids(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
        DiscoveryMockHelper.stubEsEnrichmentHeadExists(restTemplate)
        Mockito.doReturn(ResponseEntity.ok(objectMapper.createObjectNode()) as ResponseEntity<*>)
            .`when`(restTemplate).exchange(
                Mockito.anyString(),
                Mockito.eq(org.springframework.http.HttpMethod.POST),
                Mockito.any(),
                Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )

        val result = svc.enrichExistingExperts()

        assertEquals(55, result.enriched)
        assertEquals(0, result.failed)
        assertEquals(null, result.failureReasons["RATE_LIMITED"])
        assertEquals(3, batchCalls)
    }

    @Test
    fun `enrichExistingExperts trips circuit breaker only in ABORT mode`() {
        val abortProps = openAlexProperties.copy(
            enrichmentRateLimitMode = "ABORT",
            enrichmentMaxBackoffMs = 1L
        )
        val svc = createService(openAlexProps = abortProps)
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()

        val experts = (1..250).map { i ->
            com.weibo.talentintroduction.expert.domain.ExpertProfile(
                orcidId = String.format("0000-%04d", i), email = "e$i@example.com",
                givenNames = "Test", familyNames = "$i",
                country = "US", keyword = null, employment = null
            )
        }

        ScrollExpertsMockHelper.stubSearchAfterExpertsFiltered(expertSearchService, listOf(experts))
        ScrollExpertsMockHelper.stubCountExperts(expertSearchService, 250L, 250L)
        Mockito.doAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            val orcids = invocation.arguments[0] as List<String>
            orcids.associateWith { EnrichmentOutcome.RateLimited(null) }
        }.`when`(openAlex).batchEnrichByOrcids(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))

        val result = svc.enrichExistingExperts()

        assertEquals(1, result.failureReasons["CIRCUIT_BREAKER"])
        assertEquals(null, result.failureReasons["RATE_LIMITED"])
        assertEquals(0, result.enriched)
        assertEquals(0, result.failed)
        assertEquals("FAILED", result.taskFinalStatus)
        ScrollExpertsMockHelper.verifyEnrichmentProgressContainsStatus(progressStore, "FAILED")
        Mockito.verify(openAlex, Mockito.times(5)).batchEnrichByOrcids(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
    }

    @Test
    fun `enrichExistingExperts WAIT mode does not trip circuit breaker after many rate limits`() {
        val svc = createService(openAlexProps = openAlexProperties.copy(enrichmentMaxBackoffMs = 10L))
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()

        val expert = com.weibo.talentintroduction.expert.domain.ExpertProfile(
            orcidId = "0000-0001", email = "e1@example.com",
            givenNames = "Test", familyNames = "One",
            country = "US", keyword = null, employment = null
        )
        val enrichment = AuthorEnrichment(hIndex = 10, citationCount = 100, worksCount = 5)
        var batchCalls = 0

        ScrollExpertsMockHelper.stubSearchAfterExpertsFiltered(expertSearchService, listOf(listOf(expert)))
        ScrollExpertsMockHelper.stubCountExperts(expertSearchService, 1L, 1L)
        Mockito.doAnswer {
            batchCalls++
            if (batchCalls <= 10) {
                mapOf("0000-0001" to EnrichmentOutcome.RateLimited(1L))
            } else {
                mapOf("0000-0001" to EnrichmentOutcome.Success(enrichment))
            }
        }.`when`(openAlex).batchEnrichByOrcids(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
        DiscoveryMockHelper.stubEsEnrichmentHeadExists(restTemplate)
        Mockito.doReturn(ResponseEntity.ok(objectMapper.createObjectNode()) as ResponseEntity<*>)
            .`when`(restTemplate).exchange(
                Mockito.anyString(),
                Mockito.eq(org.springframework.http.HttpMethod.POST),
                Mockito.any(),
                Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )

        val result = svc.enrichExistingExperts()

        assertEquals(null, result.failureReasons["CIRCUIT_BREAKER"])
        assertEquals(1, result.enriched)
        assertEquals(11, batchCalls)
    }

    @Test
    fun `enrichExistingExperts cancels during rate limit backoff`() {
        val svc = createService(openAlexProps = openAlexProperties.copy(enrichmentMaxBackoffMs = 5_000L))
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()

        val expert = com.weibo.talentintroduction.expert.domain.ExpertProfile(
            orcidId = "0000-0001", email = "e1@example.com",
            givenNames = "Test", familyNames = "One",
            country = "US", keyword = null, employment = null
        )
        ScrollExpertsMockHelper.stubSearchAfterExpertsFiltered(expertSearchService, listOf(listOf(expert)))
        ScrollExpertsMockHelper.stubCountExperts(expertSearchService, 1L, 1L)
        Mockito.doReturn(mapOf("0000-0001" to EnrichmentOutcome.RateLimited(null)))
            .`when`(openAlex).batchEnrichByOrcids(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
        ScrollExpertsMockHelper.stubEnrichmentCancelOnBackoffMessage(progressStore)

        val result = svc.enrichExistingExperts()

        assertTrue(result.wasCancelled)
        assertEquals(0, result.enriched)
    }

    @Test
    fun `enrichExistingExperts uses frozen cutoff and excludes EMAIL- in filters`() {
        val svc = createService()
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()

        val experts = listOf(
            com.weibo.talentintroduction.expert.domain.ExpertProfile(
                orcidId = "0000-0001", email = "e1@example.com",
                givenNames = "Test", familyNames = "One",
                country = "US", keyword = null, employment = null
            ),
            com.weibo.talentintroduction.expert.domain.ExpertProfile(
                orcidId = "0000-0002", email = "e2@example.com",
                givenNames = "Test", familyNames = "Two",
                country = "US", keyword = null, employment = null
            )
        )

        ScrollExpertsMockHelper.stubSearchAfterExpertsFiltered(
            expertSearchService,
            listOf(listOf(experts[0]), listOf(experts[1]))
        )
        ScrollExpertsMockHelper.stubCountExperts(expertSearchService, 2L, 2L)
        Mockito.doReturn(emptyMap<String, EnrichmentOutcome>())
            .`when`(openAlex).batchEnrichByOrcids(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))

        svc.enrichExistingExperts()

        ScrollExpertsMockHelper.verifyCountExpertsFilterContains(expertSearchService, "EMAIL-")
    }

    @Test
    fun `enrichExistingExperts INSTITUTION_TYPE_BACKFILL scope uses backfill filter excluding EMAIL- (I5a2-1 I5a2-3)`() {
        val svc = createService()
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()

        ScrollExpertsMockHelper.stubCountExperts(expertSearchService, 0L, 0L)
        ScrollExpertsMockHelper.stubSearchAfterExpertsFiltered(expertSearchService, emptyList())

        val result = svc.enrichExistingExperts(EnrichmentScope.INSTITUTION_TYPE_BACKFILL)

        assertEquals(0, result.enriched)
        assertEquals(0, result.failed)
        val filters = ScrollExpertsMockHelper.captureNonEmptyCountExpertsFilters(expertSearchService)
        @Suppress("UNCHECKED_CAST")
        val bool = filters[0]["bool"] as Map<String, Any>
        @Suppress("UNCHECKED_CAST")
        val must = bool["must"] as List<Map<String, Any>>
        @Suppress("UNCHECKED_CAST")
        val mustNot = bool["must_not"] as List<Map<String, Any>>
        fun existsField(clause: Map<String, Any>): String? =
            (clause["exists"] as? Map<*, *>)?.get("field") as? String
        assertTrue(must.any { existsField(it) == "enrichedAt" }, "backfill must must include exists enrichedAt")
        assertTrue(mustNot.any { existsField(it) == "institutionType" }, "backfill must_not must include exists institutionType")
        assertTrue(filters.toString().contains("EMAIL-"), "backfill filter must exclude EMAIL- prefix")
    }

    @Test
    fun `enrichExistingExperts LAST_PUBLICATION_YEAR_BACKFILL scope uses backfill filter excluding EMAIL- (I1-5)`() {
        val svc = createService()
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()

        ScrollExpertsMockHelper.stubCountExperts(expertSearchService, 0L, 0L)
        ScrollExpertsMockHelper.stubSearchAfterExpertsFiltered(expertSearchService, emptyList())

        val result = svc.enrichExistingExperts(EnrichmentScope.LAST_PUBLICATION_YEAR_BACKFILL)

        assertEquals(0, result.enriched)
        assertEquals(0, result.failed)
        val filters = ScrollExpertsMockHelper.captureNonEmptyCountExpertsFilters(expertSearchService)
        @Suppress("UNCHECKED_CAST")
        val bool = filters[0]["bool"] as Map<String, Any>
        @Suppress("UNCHECKED_CAST")
        val must = bool["must"] as List<Map<String, Any>>
        @Suppress("UNCHECKED_CAST")
        val mustNot = bool["must_not"] as List<Map<String, Any>>
        fun existsField(clause: Map<String, Any>): String? =
            (clause["exists"] as? Map<*, *>)?.get("field") as? String
        assertTrue(must.any { existsField(it) == "enrichedAt" }, "backfill must must include exists enrichedAt")
        assertTrue(mustNot.any { existsField(it) == "lastPublicationYear" }, "backfill must_not must include exists lastPublicationYear")
        assertTrue(filters.toString().contains("EMAIL-"), "backfill filter must exclude EMAIL- prefix")
    }

    @Test
    fun `enrichExistingExperts DISCIPLINE_PROFILE_BACKFILL scope targets discovery candidates without excluding EMAIL- (Plan 05 I-1)`() {
        val svc = createService()
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()

        ScrollExpertsMockHelper.stubCountExperts(expertSearchService, 0L, 0L)
        ScrollExpertsMockHelper.stubSearchAfterExpertsFiltered(expertSearchService, emptyList())

        val result = svc.enrichExistingExperts(EnrichmentScope.DISCIPLINE_PROFILE_BACKFILL)

        assertEquals(0, result.enriched)
        assertEquals(0, result.failed)
        val filters = ScrollExpertsMockHelper.captureNonEmptyCountExpertsFilters(expertSearchService)
        @Suppress("UNCHECKED_CAST")
        val bool = filters[0]["bool"] as Map<String, Any>
        @Suppress("UNCHECKED_CAST")
        val must = bool["must"] as List<Map<String, Any>>
        @Suppress("UNCHECKED_CAST")
        val mustNot = bool["must_not"] as List<Map<String, Any>>
        fun existsField(clause: Map<String, Any>): String? =
            (clause["exists"] as? Map<*, *>)?.get("field") as? String
        assertTrue(
            must.any { existsField(it) == "identityVerification.status" },
            "discipline backfill must include exists identityVerification.status"
        )
        assertTrue(
            mustNot.any { existsField(it) == "disciplineProfile.primaryFieldId" },
            "discipline backfill must_not include exists disciplineProfile.primaryFieldId"
        )
        assertFalse(
            filters.toString().contains("EMAIL-"),
            "discipline backfill filter MUST NOT exclude EMAIL- discovery keys"
        )
    }

    @Test
    fun `getEnrichmentStats reports institutionTypePending backfill count (A5-1)`() {
        val svc = createService()
        ScrollExpertsMockHelper.stubEnrichmentStatsCounts(expertSearchService, 10L, 3L, 6L)

        val stats = svc.getEnrichmentStats()

        assertEquals(3L, stats.pending)
        assertEquals(6L, stats.enrichedLast30d)
        assertEquals(10L, stats.total)
        assertEquals(3L, stats.institutionTypePending)
        // I1-5 口径与 institutionType 补采同款（无 gte 的 exists 过滤器），同样落到 pending 桩值。
        assertEquals(3L, stats.lastPublicationYearPending)
    }

    @Test
    fun `enrichExistingExperts resumes from where it left off on next run`() {
        val svc = createService()
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()

        ScrollExpertsMockHelper.stubCountExperts(expertSearchService, 100L, 0L)
        ScrollExpertsMockHelper.stubSearchAfterExpertsFiltered(expertSearchService, emptyList())

        val result = svc.enrichExistingExperts()

        assertEquals(0, result.enriched)
        assertEquals(0, result.failed)
        Mockito.verify(openAlex, Mockito.never()).batchEnrichByOrcids(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
    }

    @Test
    fun `enrichExistingExperts writes disciplineCategory STEM to ES update doc`() {
        val svc = createService()
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()

        val expert = com.weibo.talentintroduction.expert.domain.ExpertProfile(
            orcidId = "0000-STEM", email = "stem@example.com",
            givenNames = "Test", familyNames = "Stem",
            country = "US", keyword = null, employment = null
        )
        val enrichment = AuthorEnrichment(
            hIndex = 10, citationCount = 100, worksCount = 5,
            disciplineCategory = "STEM"
        )

        ScrollExpertsMockHelper.stubSearchAfterExpertsFiltered(expertSearchService, listOf(listOf(expert)))
        ScrollExpertsMockHelper.stubCountExperts(expertSearchService, 1L, 1L)
        Mockito.doReturn(mapOf("0000-STEM" to EnrichmentOutcome.Success(enrichment)))
            .`when`(openAlex).batchEnrichByOrcids(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
        DiscoveryMockHelper.stubEsEnrichmentHeadExists(restTemplate)
        Mockito.doReturn(ResponseEntity.ok(objectMapper.createObjectNode()) as ResponseEntity<*>)
            .`when`(restTemplate).exchange(
                Mockito.anyString(),
                Mockito.eq(HttpMethod.POST),
                Mockito.any(),
                Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )

        svc.enrichExistingExperts()

        @Suppress("UNCHECKED_CAST")
        val entityCaptor = ArgumentCaptor.forClass(HttpEntity::class.java) as ArgumentCaptor<HttpEntity<*>>
        Mockito.verify(restTemplate, Mockito.atLeastOnce()).exchange(
            Mockito.contains("/_update/"),
            Mockito.eq(HttpMethod.POST),
            entityCaptor.capture(),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
        @Suppress("UNCHECKED_CAST")
        val doc = (entityCaptor.value.body as Map<*, *>)["doc"] as Map<*, *>
        assertEquals("STEM", doc["disciplineCategory"])
    }

    @Test
    fun `enrichExistingExperts never writes root updatedAt in any layer update payload (V-1, I-3)`() {
        val svc = createService()
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()

        val expert = com.weibo.talentintroduction.expert.domain.ExpertProfile(
            orcidId = "0000-UPD", email = "upd@example.com",
            givenNames = "Test", familyNames = "Upd",
            country = "US", keyword = null, employment = null
        )
        val enrichment = AuthorEnrichment(
            hIndex = 10, citationCount = 100, worksCount = 5,
            disciplineCategory = "STEM"
        )

        ScrollExpertsMockHelper.stubSearchAfterExpertsFiltered(expertSearchService, listOf(listOf(expert)))
        ScrollExpertsMockHelper.stubCountExperts(expertSearchService, 1L, 1L)
        Mockito.doReturn(mapOf("0000-UPD" to EnrichmentOutcome.Success(enrichment)))
            .`when`(openAlex).batchEnrichByOrcids(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
        DiscoveryMockHelper.stubEsEnrichmentHeadExists(restTemplate)
        Mockito.doReturn(ResponseEntity.ok(objectMapper.createObjectNode()) as ResponseEntity<*>)
            .`when`(restTemplate).exchange(
                Mockito.anyString(),
                Mockito.eq(HttpMethod.POST),
                Mockito.any(),
                Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )

        svc.enrichExistingExperts()

        @Suppress("UNCHECKED_CAST")
        val entityCaptor = ArgumentCaptor.forClass(HttpEntity::class.java) as ArgumentCaptor<HttpEntity<*>>
        Mockito.verify(restTemplate, Mockito.atLeastOnce()).exchange(
            Mockito.contains("/_update/"),
            Mockito.eq(HttpMethod.POST),
            entityCaptor.capture(),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
        // V-1/I-3：学术补全只允许写学术事实与 enrichedAt；根级 updatedAt 属于发现/运营写入语义，
        // 补全不得推进它 —— 每个已存在层的 _update 载荷都要成立（不止第一层）。
        assertTrue(entityCaptor.allValues.size >= 2, "RAW 与候选层都应收到 _update：${entityCaptor.allValues.size}")
        entityCaptor.allValues.forEach { entity ->
            @Suppress("UNCHECKED_CAST")
            val doc = (entity.body as Map<*, *>)["doc"] as Map<*, *>
            assertFalse(doc.containsKey("updatedAt"), "补全不得写根级 updatedAt：$doc")
            assertNotNull(doc["enrichedAt"], "补全时间戳仍须写入：$doc")
            assertEquals(10, doc["hIndex"], "学术字段仍须写入：$doc")
            assertEquals("STEM", doc["disciplineCategory"], "学术字段仍须写入：$doc")
            assertFalse(doc.containsKey("institutionType"), "补全不得写异源 institutionType：$doc")
            assertFalse(doc.containsKey("institutionEvidence"), "补全不得写机构证据：$doc")
        }
    }

    @Test
    fun `enrichExistingExperts omits disciplineCategory key when null`() {
        val svc = createService()
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()

        val expert = com.weibo.talentintroduction.expert.domain.ExpertProfile(
            orcidId = "0000-NULL", email = "null@example.com",
            givenNames = "Test", familyNames = "Null",
            country = "US", keyword = null, employment = null
        )
        val enrichment = AuthorEnrichment(
            hIndex = 10, citationCount = 100, worksCount = 5,
            disciplineCategory = null
        )

        ScrollExpertsMockHelper.stubSearchAfterExpertsFiltered(expertSearchService, listOf(listOf(expert)))
        ScrollExpertsMockHelper.stubCountExperts(expertSearchService, 1L, 1L)
        Mockito.doReturn(mapOf("0000-NULL" to EnrichmentOutcome.Success(enrichment)))
            .`when`(openAlex).batchEnrichByOrcids(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
        DiscoveryMockHelper.stubEsEnrichmentHeadExists(restTemplate)
        Mockito.doReturn(ResponseEntity.ok(objectMapper.createObjectNode()) as ResponseEntity<*>)
            .`when`(restTemplate).exchange(
                Mockito.anyString(),
                Mockito.eq(HttpMethod.POST),
                Mockito.any(),
                Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )

        svc.enrichExistingExperts()

        @Suppress("UNCHECKED_CAST")
        val entityCaptor = ArgumentCaptor.forClass(HttpEntity::class.java) as ArgumentCaptor<HttpEntity<*>>
        Mockito.verify(restTemplate, Mockito.atLeastOnce()).exchange(
            Mockito.contains("/_update/"),
            Mockito.eq(HttpMethod.POST),
            entityCaptor.capture(),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
        @Suppress("UNCHECKED_CAST")
        val doc = (entityCaptor.value.body as Map<*, *>)["doc"] as Map<*, *>
        assertFalse(doc.containsKey("disciplineCategory"))
    }

    @Test
    fun `enrichExistingExperts omits institutionType key when null (I5a-3)`() {
        val svc = createService()
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()

        val expert = com.weibo.talentintroduction.expert.domain.ExpertProfile(
            orcidId = "0000-NULL", email = "null@example.com",
            givenNames = "Test", familyNames = "Null",
            country = "US", keyword = null, employment = null
        )
        val enrichment = AuthorEnrichment(
            hIndex = 10, citationCount = 100, worksCount = 5,
            disciplineCategory = null
        )

        ScrollExpertsMockHelper.stubSearchAfterExpertsFiltered(expertSearchService, listOf(listOf(expert)))
        ScrollExpertsMockHelper.stubCountExperts(expertSearchService, 1L, 1L)
        Mockito.doReturn(mapOf("0000-NULL" to EnrichmentOutcome.Success(enrichment)))
            .`when`(openAlex).batchEnrichByOrcids(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
        DiscoveryMockHelper.stubEsEnrichmentHeadExists(restTemplate)
        Mockito.doReturn(ResponseEntity.ok(objectMapper.createObjectNode()) as ResponseEntity<*>)
            .`when`(restTemplate).exchange(
                Mockito.anyString(),
                Mockito.eq(HttpMethod.POST),
                Mockito.any(),
                Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )

        svc.enrichExistingExperts()

        @Suppress("UNCHECKED_CAST")
        val entityCaptor = ArgumentCaptor.forClass(HttpEntity::class.java) as ArgumentCaptor<HttpEntity<*>>
        Mockito.verify(restTemplate, Mockito.atLeastOnce()).exchange(
            Mockito.contains("/_update/"),
            Mockito.eq(HttpMethod.POST),
            entityCaptor.capture(),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
        @Suppress("UNCHECKED_CAST")
        val doc = (entityCaptor.value.body as Map<*, *>)["doc"] as Map<*, *>
        assertFalse(doc.containsKey("institutionType"))
    }

    @Test
    fun `enrichExistingExperts writes classification from enriched academic fields`() {
        val svc = createService()
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()
        val expert = com.weibo.talentintroduction.expert.domain.ExpertProfile(
            orcidId = "0000-CLASSIFY", email = "classify@example.com",
            givenNames = "Test", familyNames = "Classify",
            country = "US", keyword = null, employment = null
        )
        val enrichment = AuthorEnrichment(
            hIndex = 24, citationCount = 100, worksCount = 25,
            topics = listOf("Quantum computing"),
            recentWorkTitles = listOf("Novel quantum algorithms"),
            lastPublicationYear = 2026
        )

        ScrollExpertsMockHelper.stubSearchAfterExpertsFiltered(expertSearchService, listOf(listOf(expert)))
        ScrollExpertsMockHelper.stubCountExperts(expertSearchService, 1L, 1L)
        Mockito.doReturn(mapOf("0000-CLASSIFY" to EnrichmentOutcome.Success(enrichment)))
            .`when`(openAlex).batchEnrichByOrcids(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
        DiscoveryMockHelper.stubEsEnrichmentHeadExists(restTemplate)
        Mockito.doReturn(ResponseEntity.ok(objectMapper.createObjectNode()) as ResponseEntity<*>)
            .`when`(restTemplate).exchange(
                Mockito.anyString(), Mockito.eq(HttpMethod.POST), Mockito.any(),
                Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )

        svc.enrichExistingExperts()

        @Suppress("UNCHECKED_CAST")
        val entityCaptor = ArgumentCaptor.forClass(HttpEntity::class.java) as ArgumentCaptor<HttpEntity<*>>
        Mockito.verify(restTemplate, Mockito.atLeastOnce()).exchange(
            Mockito.contains("/_update/"), Mockito.eq(HttpMethod.POST), entityCaptor.capture(),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
        @Suppress("UNCHECKED_CAST")
        val doc = (entityCaptor.value.body as Map<*, *>)["doc"] as Map<*, *>
        val classification = doc["expertClassification"] as com.fasterxml.jackson.databind.JsonNode
        assertEquals("ACADEMIC_RND", classification.path("type").asText())
        assertTrue(classification.path("classifiedAt").isTextual)
    }

    @Test
    fun `enrichExistingExperts never overwrites institutionType from another source object (I-3)`() {
        val svc = createService()
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()

        val expert = com.weibo.talentintroduction.expert.domain.ExpertProfile(
            orcidId = "0000-COMP", email = "comp@example.com",
            givenNames = "Test", familyNames = "Comp",
            country = "US", keyword = null, employment = null,
            institutionType = "education"
        )
        // I-3: 文档显示的 institution/institutionType 来自论文 authorship（education）；
        // 补全读到的 `last_known_institutions[0].type=company` 是**另一个来源机构对象**，
        // 不得覆盖展示机构类型 —— doc 体里根本不能带这个键（null 才允许保留存量）。
        val enrichment = AuthorEnrichment(
            hIndex = 10, citationCount = 100, worksCount = 5,
            disciplineCategory = "STEM", institutionType = "company"
        )

        ScrollExpertsMockHelper.stubSearchAfterExpertsFiltered(expertSearchService, listOf(listOf(expert)))
        ScrollExpertsMockHelper.stubCountExperts(expertSearchService, 1L, 1L)
        Mockito.doReturn(mapOf("0000-COMP" to EnrichmentOutcome.Success(enrichment)))
            .`when`(openAlex).batchEnrichByOrcids(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
        DiscoveryMockHelper.stubEsEnrichmentHeadExists(restTemplate)
        Mockito.doReturn(ResponseEntity.ok(objectMapper.createObjectNode()) as ResponseEntity<*>)
            .`when`(restTemplate).exchange(
                Mockito.anyString(),
                Mockito.eq(HttpMethod.POST),
                Mockito.any(),
                Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )

        svc.enrichExistingExperts()

        @Suppress("UNCHECKED_CAST")
        val entityCaptor = ArgumentCaptor.forClass(HttpEntity::class.java) as ArgumentCaptor<HttpEntity<*>>
        Mockito.verify(restTemplate, Mockito.atLeastOnce()).exchange(
            Mockito.contains("/_update/"),
            Mockito.eq(HttpMethod.POST),
            entityCaptor.capture(),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
        @Suppress("UNCHECKED_CAST")
        val doc = (entityCaptor.value.body as Map<*, *>)["doc"] as Map<*, *>
        assertFalse(doc.containsKey("institutionType"), "补全不得写异源 institutionType：$doc")
    }

    @Test
    fun `enrichExistingExperts writes lastPublicationYear unconditionally overwriting prior value (I1-4)`() {
        val svc = createService()
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()

        val expert = com.weibo.talentintroduction.expert.domain.ExpertProfile(
            orcidId = "0000-YEAR", email = "year@example.com",
            givenNames = "Test", familyNames = "Year",
            country = "US", keyword = null, employment = null,
            lastPublicationYear = 2015
        )
        // I1-4: 文档已有 lastPublicationYear=2015（发现时由 paper.pubYear 写入），
        // enrichment 返回 2026 → _update + doc 局部覆盖为 2026。
        // 单元层断言：doc 体无条件携带 lastPublicationYear=2026（无「已有值则跳过」保护），覆盖由 ES _update 语义完成。
        val enrichment = AuthorEnrichment(
            hIndex = 10, citationCount = 100, worksCount = 5,
            disciplineCategory = "STEM", lastPublicationYear = 2026
        )

        ScrollExpertsMockHelper.stubSearchAfterExpertsFiltered(expertSearchService, listOf(listOf(expert)))
        ScrollExpertsMockHelper.stubCountExperts(expertSearchService, 1L, 1L)
        Mockito.doReturn(mapOf("0000-YEAR" to EnrichmentOutcome.Success(enrichment)))
            .`when`(openAlex).batchEnrichByOrcids(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
        DiscoveryMockHelper.stubEsEnrichmentHeadExists(restTemplate)
        Mockito.doReturn(ResponseEntity.ok(objectMapper.createObjectNode()) as ResponseEntity<*>)
            .`when`(restTemplate).exchange(
                Mockito.anyString(),
                Mockito.eq(HttpMethod.POST),
                Mockito.any(),
                Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )

        svc.enrichExistingExperts()

        @Suppress("UNCHECKED_CAST")
        val entityCaptor = ArgumentCaptor.forClass(HttpEntity::class.java) as ArgumentCaptor<HttpEntity<*>>
        Mockito.verify(restTemplate, Mockito.atLeastOnce()).exchange(
            Mockito.contains("/_update/"),
            Mockito.eq(HttpMethod.POST),
            entityCaptor.capture(),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
        @Suppress("UNCHECKED_CAST")
        val doc = (entityCaptor.value.body as Map<*, *>)["doc"] as Map<*, *>
        assertEquals(2026, doc["lastPublicationYear"])
    }

    @Test
    fun `enrichExistingExperts omits lastPublicationYear key when null (I1-3)`() {
        val svc = createService()
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()

        val expert = com.weibo.talentintroduction.expert.domain.ExpertProfile(
            orcidId = "0000-NOYEAR", email = "noyear@example.com",
            givenNames = "Test", familyNames = "NoYear",
            country = "US", keyword = null, employment = null,
            lastPublicationYear = 2015
        )
        // I1-3: 派生值为 null（无 counts_by_year）时 doc 不写入该键，避免覆盖发现时的真实值。
        val enrichment = AuthorEnrichment(
            hIndex = 10, citationCount = 100, worksCount = 5,
            disciplineCategory = "STEM", lastPublicationYear = null
        )

        ScrollExpertsMockHelper.stubSearchAfterExpertsFiltered(expertSearchService, listOf(listOf(expert)))
        ScrollExpertsMockHelper.stubCountExperts(expertSearchService, 1L, 1L)
        Mockito.doReturn(mapOf("0000-NOYEAR" to EnrichmentOutcome.Success(enrichment)))
            .`when`(openAlex).batchEnrichByOrcids(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
        DiscoveryMockHelper.stubEsEnrichmentHeadExists(restTemplate)
        Mockito.doReturn(ResponseEntity.ok(objectMapper.createObjectNode()) as ResponseEntity<*>)
            .`when`(restTemplate).exchange(
                Mockito.anyString(),
                Mockito.eq(HttpMethod.POST),
                Mockito.any(),
                Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )

        svc.enrichExistingExperts()

        @Suppress("UNCHECKED_CAST")
        val entityCaptor = ArgumentCaptor.forClass(HttpEntity::class.java) as ArgumentCaptor<HttpEntity<*>>
        Mockito.verify(restTemplate, Mockito.atLeastOnce()).exchange(
            Mockito.contains("/_update/"),
            Mockito.eq(HttpMethod.POST),
            entityCaptor.capture(),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
        @Suppress("UNCHECKED_CAST")
        val doc = (entityCaptor.value.body as Map<*, *>)["doc"] as Map<*, *>
        assertFalse(doc.containsKey("lastPublicationYear"))
    }

    @Test
    fun `getEnrichmentStats filter should includes disciplineCategory backfill clause`() {
        val svc = createService()
        ScrollExpertsMockHelper.stubEnrichmentStatsCounts(expertSearchService, 10L, 3L, 6L)

        val stats = svc.getEnrichmentStats()

        assertEquals(6L, stats.enrichedLast30d)

        val filters = ScrollExpertsMockHelper.captureNonEmptyCountExpertsFilters(expertSearchService)
        @Suppress("UNCHECKED_CAST")
        val should = (filters[0]["bool"] as Map<String, Any>)["should"] as List<*>
        assertEquals(3, should.size)
        @Suppress("UNCHECKED_CAST")
        val backfillBool = (should[2] as Map<String, Any>)["bool"] as Map<String, Any>
        @Suppress("UNCHECKED_CAST")
        val must = backfillBool["must"] as List<Map<String, Any>>
        @Suppress("UNCHECKED_CAST")
        val mustNot = backfillBool["must_not"] as List<Map<String, Any>>
        fun existsField(clause: Map<String, Any>): String? =
            (clause["exists"] as? Map<*, *>)?.get("field") as? String
        assertTrue(must.any { existsField(it) == "enrichedAt" }, "must must include exists enrichedAt")
        assertTrue(must.any { existsField(it) == "researchFields" }, "must must include exists researchFields")
        assertTrue(mustNot.any { existsField(it) == "disciplineCategory" }, "must_not must include exists disciplineCategory")
    }

    @Test
    fun `promoteRawToCandidateWithEmail skips when CANDIDATE already exists`() {
        installRealIndexWriter()
        val svc = createService()
        DiscoveryMockHelper.stubEsCandidateHeadExists(restTemplate)

        val rawExpert = com.weibo.talentintroduction.expert.domain.ExpertProfile(
            orcidId = "0000-0001-raw", email = null,
            givenNames = "Test", familyNames = "User",
            country = "US", keyword = null, employment = null
        )
        ScrollExpertsMockHelper.stubScrollExperts(expertSearchService, listOf(listOf(rawExpert)))

        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)

        val orcid = Mockito.mock(OrcidDataSource::class.java)
        Mockito.doReturn(orcid).`when`(orcidProvider).getIfAvailable()
        DiscoveryMockHelper.stubOrcidSourceName(orcid)
        val record = OrcidDataSource.OrcidRecord(
            orcidId = "0000-0001-raw", givenNames = "Test", familyNames = "User",
            emails = listOf("test@example.com"), institutionName = "Univ", country = null
        )
        stubOrcid(orcid, listOf(record))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "test@example.com", EmailValidationResult(2, true))
        DiscoveryMockHelper.stubEsRawDocGet(restTemplate)

        svc.discover(PaperSearchCriteria(), "TEST", 42L)

        Mockito.verify(restTemplate, Mockito.never()).exchange(
            Mockito.contains("orcid_info_candidate/_doc/"),
            Mockito.eq(org.springframework.http.HttpMethod.PUT),
            Mockito.any(),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
    }

    @Test
    fun `tryGetEmailFromOrcid skips when orcidId does not match record`() {
        val svc = createService()
        DiscoveryMockHelper.stubEsCandidateHeadExists(restTemplate)

        val rawExpert = com.weibo.talentintroduction.expert.domain.ExpertProfile(
            orcidId = "0000-0001-raw", email = null,
            givenNames = "Test", familyNames = "User",
            country = "US", keyword = null, employment = null
        )
        ScrollExpertsMockHelper.stubScrollExperts(expertSearchService, listOf(listOf(rawExpert)))

        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)

        val orcid = Mockito.mock(OrcidDataSource::class.java)
        Mockito.doReturn(orcid).`when`(orcidProvider).getIfAvailable()
        DiscoveryMockHelper.stubOrcidSourceName(orcid)
        val mismatchedRecord = OrcidDataSource.OrcidRecord(
            orcidId = "0000-0009-other", givenNames = "Other", familyNames = "Person",
            emails = listOf("other@example.com"), institutionName = "OtherUniv", country = null
        )
        stubOrcid(orcid, listOf(mismatchedRecord))

        svc.discover(PaperSearchCriteria(), "TEST", 42L)

        Mockito.verify(restTemplate, Mockito.never()).exchange(
            Mockito.contains("orcid_info/_update/"),
            Mockito.eq(org.springframework.http.HttpMethod.POST),
            Mockito.any(),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
    }

    @Test
    fun `backfillRawEmailsAndPromote stops at 100 attempts when CANDIDATE already exists`() {
        val svc = createService()
        DiscoveryMockHelper.stubEsCandidateHeadExists(restTemplate)

        val experts = (1..101).map { i ->
            com.weibo.talentintroduction.expert.domain.ExpertProfile(
                orcidId = "0000-00%02d-raw".format(i), email = null,
                givenNames = "Test", familyNames = "$i",
                country = "US", keyword = null, employment = null
            )
        }
        ScrollExpertsMockHelper.stubScrollExperts(expertSearchService, listOf(experts))

        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)

        val orcid = Mockito.mock(OrcidDataSource::class.java)
        Mockito.doReturn(orcid).`when`(orcidProvider).getIfAvailable()
        DiscoveryMockHelper.stubOrcidSourceName(orcid)
        val record = OrcidDataSource.OrcidRecord(
            orcidId = "0000-0001-raw", givenNames = "Test", familyNames = "User",
            emails = listOf("test@example.com"), institutionName = "Univ", country = null
        )
        stubOrcid(orcid, listOf(record))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "test@example.com", EmailValidationResult(2, true))

        svc.discover(PaperSearchCriteria(), "TEST", 42L)

        DiscoveryMockHelper.verifyOrcidSearchRecordsCalled(orcid, 100)
    }

    @Test
    fun `promoteRawToCandidateWithEmail promotes when CANDIDATE does not exist`() {
        installRealIndexWriter()
        val svc = createService()

        val rawExpert = com.weibo.talentintroduction.expert.domain.ExpertProfile(
            orcidId = "0000-0001-raw", email = null,
            givenNames = "Test", familyNames = "User",
            country = "US", keyword = null, employment = null
        )
        ScrollExpertsMockHelper.stubScrollExperts(expertSearchService, listOf(listOf(rawExpert)))

        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)

        val orcid = Mockito.mock(OrcidDataSource::class.java)
        Mockito.doReturn(orcid).`when`(orcidProvider).getIfAvailable()
        DiscoveryMockHelper.stubOrcidSourceName(orcid)
        val record = OrcidDataSource.OrcidRecord(
            orcidId = "0000-0001-raw", givenNames = "Test", familyNames = "User",
            emails = listOf("test@example.com"), institutionName = "Univ", country = null
        )
        stubOrcid(orcid, listOf(record))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "test@example.com", EmailValidationResult(2, true))
        DiscoveryMockHelper.stubEsRawUpdate(restTemplate)
        DiscoveryMockHelper.stubEsRawDocGet(restTemplate)
        DiscoveryMockHelper.stubEsCandidatePut(restTemplate, true)
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)

        svc.discover(PaperSearchCriteria(), "TEST", 42L)

        DiscoveryMockHelper.verifyCandidatePutCalled(restTemplate, 1)
    }

    @Test
    fun `promoteRawToCandidateWithEmail fails closed on HEAD server error`() {
        installRealIndexWriter()
        val svc = createService()
        DiscoveryMockHelper.stubEsHeadServerError(restTemplate)

        val rawExpert = com.weibo.talentintroduction.expert.domain.ExpertProfile(
            orcidId = "0000-0001-raw", email = null,
            givenNames = "Test", familyNames = "User",
            country = "US", keyword = null, employment = null
        )
        ScrollExpertsMockHelper.stubScrollExperts(expertSearchService, listOf(listOf(rawExpert)))

        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)

        val orcid = Mockito.mock(OrcidDataSource::class.java)
        Mockito.doReturn(orcid).`when`(orcidProvider).getIfAvailable()
        DiscoveryMockHelper.stubOrcidSourceName(orcid)
        val record = OrcidDataSource.OrcidRecord(
            orcidId = "0000-0001-raw", givenNames = "Test", familyNames = "User",
            emails = listOf("test@example.com"), institutionName = "Univ", country = null
        )
        stubOrcid(orcid, listOf(record))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "test@example.com", EmailValidationResult(2, true))
        DiscoveryMockHelper.stubEsRawUpdate(restTemplate)

        svc.discover(PaperSearchCriteria(), "TEST", 42L)

        DiscoveryMockHelper.verifyCandidatePutNeverCalled(restTemplate)
    }

    @Test
    fun `tryGetEmailFromOrcid matches URL form orcidId`() {
        val svc = createService()

        val rawExpert = com.weibo.talentintroduction.expert.domain.ExpertProfile(
            orcidId = "https://orcid.org/0000-0001-2345", email = null,
            givenNames = "Test", familyNames = "User",
            country = "US", keyword = null, employment = null
        )
        ScrollExpertsMockHelper.stubScrollExperts(expertSearchService, listOf(listOf(rawExpert)))

        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)

        val orcid = Mockito.mock(OrcidDataSource::class.java)
        Mockito.doReturn(orcid).`when`(orcidProvider).getIfAvailable()
        DiscoveryMockHelper.stubOrcidSourceName(orcid)
        val matchedRecord = OrcidDataSource.OrcidRecord(
            orcidId = "https://orcid.org/0000-0001-2345", givenNames = "Test", familyNames = "User",
            emails = listOf("test@example.com"), institutionName = "Univ", country = null
        )
        stubOrcid(orcid, listOf(matchedRecord))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "test@example.com", EmailValidationResult(2, true))

        svc.discover(PaperSearchCriteria(), "TEST", 42L)

        DiscoveryMockHelper.verifyRawUpdateCalled(restTemplate, 1)
    }

    @Test
    fun `backfillRawEmailsAndPromote selects first valid email`() {
        val svc = createService()
        DiscoveryMockHelper.stubEsCandidateHeadExists(restTemplate)

        val rawExpert = com.weibo.talentintroduction.expert.domain.ExpertProfile(
            orcidId = "0000-0001-raw", email = null,
            givenNames = "Test", familyNames = "User",
            country = "US", keyword = null, employment = null
        )
        ScrollExpertsMockHelper.stubScrollExperts(expertSearchService, listOf(listOf(rawExpert)))

        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)

        val orcid = Mockito.mock(OrcidDataSource::class.java)
        Mockito.doReturn(orcid).`when`(orcidProvider).getIfAvailable()
        DiscoveryMockHelper.stubOrcidSourceName(orcid)
        val record = OrcidDataSource.OrcidRecord(
            orcidId = "0000-0001-raw", givenNames = "Test", familyNames = "User",
            emails = listOf("invalid@tmp.com", "valid@uni.edu"), institutionName = "Univ", country = null
        )
        stubOrcid(orcid, listOf(record))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "invalid@tmp.com", EmailValidationResult(0, false))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "valid@uni.edu", EmailValidationResult(2, true))
        DiscoveryMockHelper.stubEsRawUpdate(restTemplate)

        svc.discover(PaperSearchCriteria(), "TEST", 42L)

        DiscoveryMockHelper.verifyRawUpdateCalled(restTemplate, 1)
    }

    @Test
    fun `cancel after ORCID returns does not write RAW or CANDIDATE`() {
        val svc = createService()
        DiscoveryMockHelper.stubCancelledAfterNCalls(progressStore, 2)

        val rawExpert = com.weibo.talentintroduction.expert.domain.ExpertProfile(
            orcidId = "0000-0001-raw", email = null,
            givenNames = "Test", familyNames = "User",
            country = "US", keyword = null, employment = null
        )
        ScrollExpertsMockHelper.stubScrollExperts(expertSearchService, listOf(listOf(rawExpert)))

        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)

        val orcid = Mockito.mock(OrcidDataSource::class.java)
        Mockito.doReturn(orcid).`when`(orcidProvider).getIfAvailable()
        DiscoveryMockHelper.stubOrcidSourceName(orcid)
        val record = OrcidDataSource.OrcidRecord(
            orcidId = "0000-0001-raw", givenNames = "Test", familyNames = "User",
            emails = listOf("test@example.com"), institutionName = "Univ", country = null
        )
        stubOrcid(orcid, listOf(record))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "test@example.com", EmailValidationResult(2, true))
        DiscoveryMockHelper.stubEsRawUpdate(restTemplate)

        svc.discover(PaperSearchCriteria(), "TEST", 42L)

        DiscoveryMockHelper.verifyRawUpdateCalled(restTemplate, 0)
    }

    @Test
    fun `cancel after RAW update does not touch CANDIDATE`() {
        val svc = createService()
        DiscoveryMockHelper.stubCancelledAfterNCalls(progressStore, 4)

        val rawExpert = com.weibo.talentintroduction.expert.domain.ExpertProfile(
            orcidId = "0000-0001-raw", email = null,
            givenNames = "Test", familyNames = "User",
            country = "US", keyword = null, employment = null
        )
        ScrollExpertsMockHelper.stubScrollExperts(expertSearchService, listOf(listOf(rawExpert)))

        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)

        val orcid = Mockito.mock(OrcidDataSource::class.java)
        Mockito.doReturn(orcid).`when`(orcidProvider).getIfAvailable()
        DiscoveryMockHelper.stubOrcidSourceName(orcid)
        val record = OrcidDataSource.OrcidRecord(
            orcidId = "0000-0001-raw", givenNames = "Test", familyNames = "User",
            emails = listOf("test@example.com"), institutionName = "Univ", country = null
        )
        stubOrcid(orcid, listOf(record))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "test@example.com", EmailValidationResult(2, true))
        DiscoveryMockHelper.stubEsRawUpdate(restTemplate)
        DiscoveryMockHelper.stubEsRawDocGet(restTemplate)
        DiscoveryMockHelper.stubEsCandidatePut(restTemplate, true)
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)

        svc.discover(PaperSearchCriteria(), "TEST", 42L)

        DiscoveryMockHelper.verifyCandidatePutNeverCalled(restTemplate)
    }

    @Test
    fun `tryGetEmailFromOrcid matches bare orcidId against URL result`() {
        val svc = createService()

        val rawExpert = com.weibo.talentintroduction.expert.domain.ExpertProfile(
            orcidId = "0000-0001-2345", email = null,
            givenNames = "Test", familyNames = "User",
            country = "US", keyword = null, employment = null
        )
        ScrollExpertsMockHelper.stubScrollExperts(expertSearchService, listOf(listOf(rawExpert)))

        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)

        val orcid = Mockito.mock(OrcidDataSource::class.java)
        Mockito.doReturn(orcid).`when`(orcidProvider).getIfAvailable()
        DiscoveryMockHelper.stubOrcidSourceName(orcid)
        val matchedRecord = OrcidDataSource.OrcidRecord(
            orcidId = "https://orcid.org/0000-0001-2345", givenNames = "Test", familyNames = "User",
            emails = listOf("test@example.com"), institutionName = "Univ", country = null
        )
        stubOrcid(orcid, listOf(matchedRecord))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "test@example.com", EmailValidationResult(2, true))

        svc.discover(PaperSearchCriteria(), "TEST", 42L)

        DiscoveryMockHelper.verifyRawUpdateCalled(restTemplate, 1)
    }

    @Test
    fun `tryGetEmailFromOrcid matches URL orcidId against bare result`() {
        val svc = createService()

        val rawExpert = com.weibo.talentintroduction.expert.domain.ExpertProfile(
            orcidId = "https://orcid.org/0000-0001-2345", email = null,
            givenNames = "Test", familyNames = "User",
            country = "US", keyword = null, employment = null
        )
        ScrollExpertsMockHelper.stubScrollExperts(expertSearchService, listOf(listOf(rawExpert)))

        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)

        val orcid = Mockito.mock(OrcidDataSource::class.java)
        Mockito.doReturn(orcid).`when`(orcidProvider).getIfAvailable()
        DiscoveryMockHelper.stubOrcidSourceName(orcid)
        val matchedRecord = OrcidDataSource.OrcidRecord(
            orcidId = "0000-0001-2345", givenNames = "Test", familyNames = "User",
            emails = listOf("test@example.com"), institutionName = "Univ", country = null
        )
        stubOrcid(orcid, listOf(matchedRecord))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "test@example.com", EmailValidationResult(2, true))

        svc.discover(PaperSearchCriteria(), "TEST", 42L)

        DiscoveryMockHelper.verifyRawUpdateCalled(restTemplate, 1)
    }

    @Test
    fun `partial batch does not advance cursor to nextCursor`() {
        // P1-1 + c9：run 级额度（150）不是整页倍数时，第二页只消费一半，
        // 检查点必须停在进入第二页的 cursor，绝不能跳到第三页（也不得跳过未处理论文）。
        val limitedProperties = ExpertDiscoveryProperties(
            enabled = true, maxPapersPerRun = 150, maxAuthorsPerRun = 2_000, includeRawScan = false
        )
        val svc = createService(limitedProperties)
        val page1 = pageOf(100, "C2")
        val page2 = pageOf(100, "C3", offset = 100)
        installInMemoryCursorStore()
        Mockito.doReturn(page1).doReturn(page2)
            .`when`(europePmc).searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())
        DiscoveryMockHelper.stubExtractAuthorEmailsEmpty(europePmc, "NO_EMAIL_IN_FULLTEXT")

        val (result, saved) = runAndCapture(svc)

        val decoded = decodedCheckpoint(savedCheckpoints(saved, "EUROPE_PMC").last())
        assertNotEquals("C3", decoded.cursor,
            "额度到界导致的半页必须保留进入该页的 cursor，否则会跳过未处理论文")
        assertEquals("C2", decoded.cursor, "第二页消费一半，续跑从第二页入口开始")
        assertEquals(150, result.stats.totalPapers)
        assertEquals(150L, storedRowFor("EUROPE_PMC").papersProcessedTotal)
        assertEquals(1, result.stats.pendingSources, "部分页意味着仍有可续跑工作")
    }

    @Test
    fun `partial batch due to sourceLimit does not advance cursor`() {
        // P1-1 变体: 单源限额触发部分批次
        val props = ExpertDiscoveryProperties(enabled = true, maxPapersPerRun = 100, maxAuthorsPerRun = 200)
        val svc = createService(props)
        val papers = (1..5).map { paper("PMC$it", "Paper $it") }
        val batchNextCursor = "next-page"
        DiscoveryMockHelper.stubMaxPapersPerSource(europePmc, 2)
        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(papers, batchNextCursor, 5))
        DiscoveryMockHelper.stubExtractAuthorEmailsEmpty(europePmc, "NO_EMAIL_IN_FULLTEXT")

        val (result, saved) = runAndCapture(svc)

        val decoded = decodedCheckpoint(savedCheckpoints(saved, "EUROPE_PMC").last())
        assertNotEquals(batchNextCursor, decoded.cursor,
            "When sourceLimit causes partial batch, cursor must not advance to '$batchNextCursor'")
        assertNull(decoded.cursor)
        assertEquals(1, result.stats.pendingSources)
    }

    @Test
    fun `first page TLS failure keeps the entering cursor`() {
        // V-1: 原 cursor=C7，第一请求 TLS 失败后仍保存 C7
        val svc = createService()
        val criteria = PaperSearchCriteria()
        stubStoredCheckpoint("EUROPE_PMC", "C7", criteria)
        DiscoveryMockHelper.stubSearchPapersThrows(europePmc, ResourceAccessException("TLS handshake failed"))

        val (result, saved) = runAndCapture(svc, criteria)

        val decoded = storedCheckpointFor("EUROPE_PMC", criteria)
        assertEquals("C7", decoded.cursor, "首请求失败必须保留进入该页的 cursor")
        assertFalse(decoded.exhausted, "TLS 失败绝不等于穷尽")
        assertEquals(0L, storedRowFor("EUROPE_PMC", criteria).papersProcessedTotal, "首请求失败没有消费任何页")
        assertEquals(1, savedCheckpoints(saved, "EUROPE_PMC").size, "首请求就失败，只有运行结束那一次落盘")
        assertEquals(1, result.stats.sourceFailures, "I-4: 终止性源错误必须计入 failure_count")
        assertTrue(result.taskFailureCount > 0, "V-3: 故障下 failure_count 非 0")
        assertEquals("FAILED", result.taskFinalStatus, "V-3: 唯一启用来源全失败即 FAILED")
        assertEquals(DiscoveryStopReason.SEARCH_FAILED, result.stats.bySource["EUROPE_PMC"]?.stopReason)
    }

    @Test
    fun `second page failure resumes at the second page entry and persists at the page boundary`() {
        // V-1: 第二页失败只回到第二页；I-1: 完整消费第一页后立即落盘
        val svc = createService()
        val criteria = PaperSearchCriteria()
        stubStoredCheckpoint("EUROPE_PMC", "C1", criteria)
        val page1 = (1..2).map { paper("PMC$it", "Paper $it") }
        Mockito.doReturn(PaperSearchResult(page1, "C2", 4))
            .doThrow(ResourceAccessException("TLS handshake failed"))
            .`when`(europePmc).searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())
        DiscoveryMockHelper.stubExtractAuthorEmailsEmpty(europePmc, "NO_EMAIL_IN_FULLTEXT")

        val (result, saved) = runAndCapture(svc, criteria)

        val entries = savedCheckpoints(saved, "EUROPE_PMC")
        assertTrue(entries.size >= 2,
            "完整消费第一页后必须立即落盘，再进入第二页请求；实际落盘 ${entries.size} 次")
        val firstEntry = decodedCheckpoint(entries.first())
        assertEquals("C2", firstEntry.cursor, "第一页消费完立刻把第二页入口写进检查点")
        assertFalse(firstEntry.exhausted)
        val decoded = storedCheckpointFor("EUROPE_PMC", criteria)
        assertEquals("C2", decoded.cursor, "第二页失败后必须停在第二页入口，不能清空游标")
        assertFalse(decoded.exhausted)
        assertEquals(2L, storedRowFor("EUROPE_PMC", criteria).papersProcessedTotal, "只累计第一页消费的 2 篇")
        assertEquals(2, result.stats.totalPapers)
        assertEquals(1, result.stats.sourceFailures)
    }

    @Test
    fun `empty page with next cursor keeps paging`() {
        // V-2: 过滤后空页且 nextCursor!=null 必须继续翻页
        val svc = createService()
        installInMemoryCursorStore()
        DiscoveryMockHelper.stubSearchPapersSequence(
            europePmc,
            PaperSearchResult(emptyList(), "E2", 0),
            PaperSearchResult((1..2).map { paper("PMC$it", "Paper $it") }, null, 2)
        )
        DiscoveryMockHelper.stubExtractAuthorEmailsEmpty(europePmc, "NO_EMAIL_IN_FULLTEXT")

        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L)

        assertEquals(2, result.stats.totalPapers, "空页带 nextCursor 时必须继续翻页到下一批记录")
        val decoded = storedCheckpointFor("EUROPE_PMC")
        assertTrue(decoded.exhausted, "翻到底才记为 EXHAUSTED")
        assertNull(decoded.cursor)
        assertEquals(0, result.stats.pendingSources)
    }

    @Test
    fun `empty result without cursor is exhausted not a failure`() {
        // V-2/V-3: 无记录且无 cursor 才判穷尽；真实空结果 = SUCCESS
        val svc = createService()
        installInMemoryCursorStore()
        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(emptyList(), null, 0))

        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L)

        val decoded = storedCheckpointFor("EUROPE_PMC")
        assertTrue(decoded.exhausted)
        assertNull(decoded.cursor)
        assertEquals(0, result.stats.sourceFailures)
        assertEquals(0, result.taskFailureCount)
        assertEquals("SUCCESS", result.taskFinalStatus)
    }

    @Test
    fun `OpenAlex remote handshake interruption retries the entering cursor and counts success once`() {
        val svc = createService(ExpertDiscoveryProperties(
            enabled = true, maxPapersPerRun = 300, maxAuthorsPerRun = 2_000, includeRawScan = false
        ))
        val criteria = PaperSearchCriteria(cursor = "C1")
        stubStoredCheckpoint("OPENALEX", "C1", criteria)
        val openAlex = mockOpenAlex()
        val requests = mutableListOf<PaperSearchCriteria>()
        val page = PaperSearchResult(listOf(paper("OA-1", "OpenAlex paper").copy(source = "OPENALEX")), null, 1)
        Mockito.doAnswer { invocation ->
            requests += invocation.getArgument(0) as PaperSearchCriteria
            if (requests.size == 1) {
                throw ResourceAccessException(
                    "handshake interrupted",
                    SSLHandshakeException("Remote host terminated the handshake")
                )
            }
            page
        }.`when`(openAlex).searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())

        val (result, _) = runAndCapture(svc, criteria)

        val sourceStats = result.stats.bySource["OPENALEX"]
        assertEquals(listOf("C1", "C1"), requests.map { it.cursor })
        assertEquals(2, sourceStats?.apiRequests)
        assertEquals(1, sourceStats?.papersSearched)
        assertEquals(0, sourceStats?.sourceFailureCount)
        assertEquals("EXHAUSTED", sourceStats?.stopReason)
        assertNull(storedCheckpointFor("OPENALEX", criteria).cursor)
        assertTrue(storedCheckpointFor("OPENALEX", criteria).exhausted)
        val output = Paths.get("target/discovery-plan-acceptance/02.json")
        Files.createDirectories(output.parent)
        Files.write(output, objectMapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(mapOf(
            "fixture" to "openalex-same-page-remote-handshake-retry",
            "requests" to requests.map { mapOf("source" to "OPENALEX", "cursor" to it.cursor) },
            "apiRequests" to sourceStats?.apiRequests,
            "papersSearched" to sourceStats?.papersSearched,
            "sourceFailureCount" to sourceStats?.sourceFailureCount,
            "checkpoint" to mapOf("cursor" to storedCheckpointFor("OPENALEX", criteria).cursor,
                "exhausted" to storedCheckpointFor("OPENALEX", criteria).exhausted),
            "stopReason" to sourceStats?.stopReason,
            "taskStatus" to result.taskFinalStatus
        )))
    }

    @Test
    fun `ready sources rotate by page even when retry delays are disabled`() {
        val crossref = Mockito.mock(CrossrefDataSource::class.java)
        Mockito.doReturn(crossref).`when`(crossrefProvider).getIfAvailable()
        Mockito.doReturn("CROSSREF").`when`(crossref).sourceName
        Mockito.doReturn("PDF_PARSE").`when`(crossref).emailExtractionMethod
        Mockito.doReturn(100).`when`(crossref).maxPapersPerSource
        val order = mutableListOf<String>()
        for ((name, source) in listOf<Pair<String, AcademicDataSource>>("EUROPE_PMC" to europePmc, "CROSSREF" to crossref)) {
            var page = 0
            Mockito.doAnswer {
                page++
                order += "$name:$page"
                PaperSearchResult(listOf(paper("$name-$page", "Paper")), if (page < 3) "$page" else null, 3)
            }.`when`(source).searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())
            DiscoveryMockHelper.stubExtractAuthorEmailsEmpty(source, "NO_EMAIL_IN_FULLTEXT")
        }
        val result = createService(discoveryProperties.copy(openAlexSearchRecoveryDelays = emptyList()))
            .discover(PaperSearchCriteria(pageSize = 1, sources = listOf("EUROPE_PMC", "CROSSREF")), "TEST", 42L, false)
        assertEquals(listOf("EUROPE_PMC:1", "CROSSREF:1", "EUROPE_PMC:2", "CROSSREF:2", "EUROPE_PMC:3", "CROSSREF:3"), order)
        assertEquals(6, result.stats.totalPapers)
        assertTrue(result.stats.bySource.values.all { it.stopReason == DiscoveryStopReason.EXHAUSTED && it.retry == null })
    }

    @Test
    fun `a due search recovery runs before a healthy source finishes all pages`() {
        val time = FakeTime()
        val openAlex = mockOpenAlex()
        val crossref = Mockito.mock(CrossrefDataSource::class.java)
        Mockito.doReturn(crossref).`when`(crossrefProvider).getIfAvailable()
        Mockito.doReturn("CROSSREF").`when`(crossref).sourceName
        Mockito.doReturn("PDF_PARSE").`when`(crossref).emailExtractionMethod
        Mockito.doReturn(100).`when`(crossref).maxPapersPerSource
        val order = mutableListOf<String>()
        var searches = 0
        Mockito.doAnswer {
            if (++searches <= 3) throw ResourceAccessException("timeout", SocketTimeoutException())
            order += "RECOVERED"
            PaperSearchResult(emptyList(), null, 0)
        }.`when`(openAlex).searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())
        var page = 0
        Mockito.doAnswer {
            order += "PAGE${++page}"
            time.current = time.current.plusSeconds(20)
            PaperSearchResult(listOf(paper("P$page", "Paper")), if (page < 3) "$page" else null, 3)
        }.`when`(crossref).searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())
        DiscoveryMockHelper.stubExtractAuthorEmailsEmpty(crossref, "NO_EMAIL_IN_FULLTEXT")
        createService(discoveryProperties.copy(openAlexSearchRecoveryDelays = listOf(Duration.ofSeconds(10))), timeSource = time)
            .discover(PaperSearchCriteria(pageSize = 1, sources = listOf("OPENALEX", "CROSSREF")), "TEST", 42L, false)
        assertEquals(listOf("PAGE1", "RECOVERED", "PAGE2", "PAGE3"), order)
    }

    @Test
    fun `dedup recovery followed by RAW failure retains the author until the write succeeds`() {
        val author = verifiedAuthorEmail("retry@ox.ac.uk", "Retry", "Author", true, "Oxford", null)
        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(paper("P1", "Paper")), null, 1))
        DiscoveryMockHelper.stubExtractAuthorEmails(europePmc, listOf(author))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, author.email, EmailValidationResult(2, true))
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)
        Mockito.doReturn(false, true).`when`(indexWriterService).indexToRaw(Mockito.anyString(), Mockito.anyMap())
        var searches = 0
        Mockito.doAnswer {
            if (++searches <= 3) throw ResourceAccessException("timeout", SocketTimeoutException())
            ResponseEntity.ok(objectMapper.readTree("""{"hits":{"total":{"value":0}}}"""))
        }.`when`(restTemplate).exchange(Mockito.contains("/_search"), Mockito.eq(HttpMethod.POST), Mockito.any(),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        val result = createService(discoveryProperties.copy(openAlexSearchRecoveryDelays =
            listOf(Duration.ofSeconds(1), Duration.ofSeconds(1))), timeSource = FakeTime())
            .discover(PaperSearchCriteria(sources = listOf("EUROPE_PMC")), "TEST", 42L, false)
        val stats = result.stats.bySource.getValue("EUROPE_PMC")
        assertEquals(5, searches)
        assertEquals(1, stats.papersSearched)
        assertEquals(1, stats.authorsExtracted)
        assertEquals(1, stats.indexed)
        assertEquals(0, stats.dedupErrors)
        assertEquals(DiscoveryStopReason.EXHAUSTED, stats.stopReason)
        Mockito.verify(europePmc, Mockito.times(1)).extractAuthorEmails(Mockito.any(PaperMetadata::class.java) ?: paper("P", "P"))
        Mockito.verify(indexWriterService, Mockito.times(2)).indexToRaw(Mockito.anyString(), Mockito.anyMap())
    }

    @Test
    fun `enqueue recovery completes the existing RAW without recreating it or downloading again`() {
        val docs = installOwnershipStorage()
        val author = verifiedAuthorEmail("retry@ox.ac.uk", "Retry", "Author", true, "Oxford", null)
        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(paper("P1", "Paper")), null, 1))
        DiscoveryMockHelper.stubExtractAuthorEmails(europePmc, listOf(author))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, author.email, EmailValidationResult(2, true))
        Mockito.doThrow(IllegalStateException("temporary queue outage")).doNothing().`when`(enrichmentJobService)
            .enqueue(Mockito.anyString(), Mockito.anyString(), Mockito.anyLong())
        val result = createService(discoveryProperties.copy(openAlexSearchRecoveryDelays = listOf(Duration.ofSeconds(1))), timeSource = FakeTime())
            .discover(PaperSearchCriteria(sources = listOf("EUROPE_PMC")), "TEST", 42L, false)
        val stats = result.stats.bySource.getValue("EUROPE_PMC")
        assertEquals(1, stats.papersSearched)
        assertEquals(1, stats.authorsExtracted)
        assertEquals(1, stats.indexed)
        assertEquals(0, stats.duplicates, "recovery is not a newly collected duplicate")
        assertEquals(DiscoveryStopReason.EXHAUSTED, stats.stopReason)
        assertEquals(1, docs.keys.count { it.contains("/orcid_info/_doc/") })
        Mockito.verify(enrichmentJobService, Mockito.times(2)).enqueue(Mockito.anyString(), Mockito.anyString(), Mockito.anyLong())
        Mockito.verify(europePmc, Mockito.times(1)).extractAuthorEmails(Mockito.any(PaperMetadata::class.java) ?: paper("P", "P"))
    }

    @Test
    fun `a persistently failed author does not starve a recoverable author in the same page`() {
        val authors = listOf(
            verifiedAuthorEmail("bad@ox.ac.uk", "Bad", "Author", true, "Oxford", null),
            verifiedAuthorEmail("good@ox.ac.uk", "Good", "Author", false, "Oxford", null))
        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(paper("P1", "Paper")), "NEXT", 2))
        DiscoveryMockHelper.stubExtractAuthorEmails(europePmc, authors)
        authors.forEach { DiscoveryMockHelper.stubValidateEmail(emailValidationService, it.email, EmailValidationResult(2, true)) }
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        var badWrites = 0
        var goodWrites = 0
        Mockito.doAnswer { call ->
            val profile = call.getArgument<Map<String, Any?>>(1)
            if (profile["email"] == "bad@ox.ac.uk") { badWrites++; false } else ++goodWrites > 1
        }.`when`(indexWriterService).indexToRaw(Mockito.anyString(), Mockito.anyMap())
        val criteria = PaperSearchCriteria(sources = listOf("EUROPE_PMC"), cursor = "ENTRY")
        installInMemoryCursorStore()
        val result = createService(discoveryProperties.copy(openAlexSearchRecoveryDelays =
            listOf(Duration.ofSeconds(1), Duration.ofSeconds(1))), timeSource = FakeTime())
            .discover(criteria, "TEST", 42L, false)
        val stats = result.stats.bySource.getValue("EUROPE_PMC")
        assertEquals(3, badWrites)
        assertEquals(2, goodWrites)
        assertEquals(1, stats.indexed)
        assertEquals(2, stats.authorsExtracted)
        assertEquals(DiscoveryStopReason.RAW_WRITE_INCOMPLETE, stats.stopReason)
        assertEquals("ENTRY", storedCheckpointFor("EUROPE_PMC", criteria).cursor)
        Mockito.verify(europePmc, Mockito.times(1)).extractAuthorEmails(Mockito.any(PaperMetadata::class.java) ?: paper("P", "P"))
    }

    @Test
    fun `RAW recovery cannot reset a forbidden retry budget exhausted during the recovery`() {
        val author = verifiedAuthorEmail("retry@ox.ac.uk", "Retry", "Author", true, "Oxford", null)
        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(paper("P1", "Paper")), null, 1))
        DiscoveryMockHelper.stubExtractAuthorEmails(europePmc, listOf(author))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, author.email, EmailValidationResult(2, true))
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        var writes = 0
        var forbiddenRequests = 0
        Mockito.doAnswer {
            if (++writes == 1) false else {
                try {
                    DiscoveryEsRetry.execute("RAW_CREATE") {
                        forbiddenRequests++
                        throw HttpClientErrorException(HttpStatus.FORBIDDEN)
                    }
                    true
                } catch (_: Exception) { false }
            }
        }.`when`(indexWriterService).indexToRaw(Mockito.anyString(), Mockito.anyMap())
        val result = createService(timeSource = FakeTime())
            .discover(PaperSearchCriteria(sources = listOf("EUROPE_PMC")), "TEST", 42L, false)
        assertEquals(2, writes)
        assertEquals(4, forbiddenRequests)
        assertEquals(DiscoveryStopReason.RAW_WRITE_INCOMPLETE, result.stats.bySource.getValue("EUROPE_PMC").stopReason)
        assertEquals(1, result.stats.bySource.getValue("EUROPE_PMC").retry?.round)
    }

    @Test
    fun `Crossref continues the page after oversized metadata and preserves cursor on failed diagnostic write`() {
        ArchiveMysqlFixture.clean()
        ArchiveFixture().use { f ->
            f.enable()
            val crossref = Mockito.mock(CrossrefDataSource::class.java)
            Mockito.doReturn(crossref).`when`(crossrefProvider).getIfAvailable()
            Mockito.doReturn("CROSSREF").`when`(crossref).sourceName
            Mockito.doReturn("PDF_PARSE").`when`(crossref).emailExtractionMethod
            Mockito.doReturn(100).`when`(crossref).maxPapersPerSource
            DiscoveryMockHelper.stubExtractAuthorEmailsEmpty(crossref, "NO_EMAIL_IN_FULLTEXT")
            val large = paper("P1", "科".repeat(180_000)).copy(source = "CROSSREF")
            val other = paper("P2", "Ordinary paper").copy(source = "CROSSREF")
            val criteria = PaperSearchCriteria(sources = listOf("CROSSREF"), cursor = "ENTRY")
            stubStoredCheckpoint("CROSSREF", "ENTRY", criteria)
            val requests = mutableListOf<String?>()
            Mockito.doAnswer { call ->
                val cursor = call.getArgument<PaperSearchCriteria>(0).cursor
                requests += cursor
                when (cursor) {
                    "ENTRY" -> PaperSearchResult(listOf(large, other), "NEXT", 2)
                    "NEXT" -> PaperSearchResult(emptyList(), null, 2)
                    else -> error("unexpected cursor $cursor")
                }
            }.`when`(crossref).searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: criteria)
            val service = createService(timeSource = FakeTime(), archiveCapture = DiscoveryPaperArchiveCapture(f.service, f.mapper))
            ArchiveMysqlFixture.jdbc.execute("""ALTER TABLE discovery_paper_archive_record ADD CONSTRAINT fail_compact_record
                CHECK (JSON_EXTRACT(metadata_json, '$.retentionWarning') IS NULL)""")
            try {
                val error = assertThrows(PaperArchiveBlockedException::class.java) { service.discover(criteria, "TEST", 42L, false) }
                assertEquals("DB_UNAVAILABLE", error.code)
                assertEquals(listOf("ENTRY"), requests)
                assertEquals("ENTRY", storedCheckpointFor("CROSSREF", criteria).cursor)
            } finally {
                ArchiveMysqlFixture.jdbc.execute("ALTER TABLE discovery_paper_archive_record DROP CHECK fail_compact_record")
            }
            requests.clear()
            service.discover(criteria, "TEST", 42L, false)
            assertEquals(listOf("ENTRY", "NEXT"), requests)
            assertTrue(storedCheckpointFor("CROSSREF", criteria).exhausted)
            val records = f.repository.records()
            assertEquals(2, records.size)
            assertTrue(records.all { it.outcomeJson != null })
            val meta = records.map { f.mapper.readTree(it.metadataJson) }.single { it.has("retentionWarning") }
            assertEquals(large.doi, meta.path("doi").asText())
            assertEquals(1, meta.path("authors").size())
            val warning = meta.path("retentionWarning")
            assertEquals("METADATA", warning.path("stage").asText())
            assertEquals(512 * 1024, warning.path("limitBytes").asInt())
            assertTrue(warning.path("actualBytes").asInt() > warning.path("limitBytes").asInt())
        }
    }

    @Test
    fun `OpenAlex advances after a retained conflict and still writes the other author`() {
        val source = mockOpenAlex()
        val criteria = PaperSearchCriteria(sources = listOf("OPENALEX"), cursor = "ENTRY")
        installInMemoryCursorStore()
        val requested = mutableListOf<String?>()
        Mockito.doAnswer { call ->
            val cursor = call.getArgument<PaperSearchCriteria>(0).cursor
            requested += cursor
            when (cursor) {
                "ENTRY" -> PaperSearchResult(listOf(paper("OA-1", "OpenAlex paper").copy(source = "OPENALEX")), "NEXT", 2)
                "NEXT" -> PaperSearchResult(emptyList(), null, 2)
                else -> error("unexpected cursor $cursor")
            }
        }.`when`(source).searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: criteria)
        val authors = listOf(
            verifiedAuthorEmail("conflict@ox.ac.uk", "First", "Author", true, "Oxford", null),
            verifiedAuthorEmail("other@ox.ac.uk", "Other", "Author", false, "Oxford", null))
        DiscoveryMockHelper.stubExtractAuthorEmails(source, authors)
        authors.forEach { DiscoveryMockHelper.stubValidateEmail(emailValidationService, it.email, EmailValidationResult(2, true)) }
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        val registrar = Mockito.mock(DiscoveryVerificationRegistrationService::class.java)
        Mockito.doReturn(DiscoveryVerificationExecution(42L)).`when`(registrar)
            .begin(Mockito.anyLong(), Mockito.any(PaperSearchCriteria::class.java) ?: criteria, Mockito.anyBoolean())
        Mockito.doAnswer { call ->
            if (call.getArgument<ExpertProfile>(2).email == authors.first().email)
                DiscoveryRegistration(protected = true, conflictReason = "RESERVED_FACTS_CONFLICT")
            else DiscoveryRegistration()
        }.`when`(registrar).reserve(Mockito.any(DiscoveryVerificationExecution::class.java) ?: DiscoveryVerificationExecution(42L),
            Mockito.anyString(), anyProfile(), Mockito.anyString(), Mockito.anyString(), Mockito.any())
        val written = mutableListOf<Any?>()
        Mockito.doAnswer { call ->
            written += call.getArgument<Map<String, Any?>>(1)["email"]
            true
        }.`when`(indexWriterService).indexToRaw(Mockito.anyString(), Mockito.anyMap())
        val result = createService(timeSource = FakeTime(), verificationRegistration = registrar)
            .discover(criteria, "TEST", 42L, false)
        assertEquals(listOf("ENTRY", "NEXT"), requested)
        assertEquals(listOf(authors.last().email), written)
        assertEquals(1, result.stats.bySource.getValue("OPENALEX").failureReasons["RESERVED_FACTS_CONFLICT"])
        assertTrue(storedCheckpointFor("OPENALEX", criteria).exhausted)
    }

    @Test
    fun `activation recovery does not repeat RAW lookup write or successful enqueue`() {
        val author = verifiedAuthorEmail("retry@ox.ac.uk", "Retry", "Author", true, "Oxford", null)
        val registration = Mockito.mock(DiscoveryVerificationRegistrationService::class.java)
        Mockito.doReturn(DiscoveryVerificationExecution(42L)).`when`(registration)
            .begin(Mockito.anyLong(), Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria(), Mockito.anyBoolean())
        Mockito.doReturn(DiscoveryRegistration()).`when`(registration).reserve(
            Mockito.any(DiscoveryVerificationExecution::class.java) ?: DiscoveryVerificationExecution(42L),
            Mockito.anyString(), anyProfile(), Mockito.anyString(), Mockito.anyString(), Mockito.any())
        Mockito.doThrow(DiscoveryRegistrationException(IllegalStateException("activation outage"))).doNothing()
            .`when`(registration).activate(Mockito.any(DiscoveryRegistration::class.java) ?: DiscoveryRegistration())
        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(paper("P1", "Paper")), null, 1))
        DiscoveryMockHelper.stubExtractAuthorEmails(europePmc, listOf(author))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, author.email, EmailValidationResult(2, true))
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        DiscoveryMockHelper.stubIndexToRaw(indexWriterService, true)
        val result = createService(timeSource = FakeTime(), verificationRegistration = registration)
            .discover(PaperSearchCriteria(sources = listOf("EUROPE_PMC")), "TEST", 42L, false)
        assertEquals(DiscoveryStopReason.EXHAUSTED, result.stats.bySource.getValue("EUROPE_PMC").stopReason)
        assertEquals(1, result.stats.indexed)
        Mockito.verify(registration, Mockito.times(2)).activate(Mockito.any(DiscoveryRegistration::class.java) ?: DiscoveryRegistration())
        Mockito.verify(indexWriterService, Mockito.times(1)).indexToRaw(Mockito.anyString(), Mockito.anyMap())
        Mockito.verify(enrichmentJobService, Mockito.times(1)).enqueue(Mockito.anyString(), Mockito.anyString(), Mockito.anyLong())
        Mockito.verify(restTemplate, Mockito.times(1)).exchange(Mockito.contains("/_search"), Mockito.eq(HttpMethod.POST),
            Mockito.any(), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
    }

    @Test
    fun `CORE and ORCID recover a transient search on the same cursor`() {
        val core = Mockito.mock(CoreDataSource::class.java)
        val orcid = Mockito.mock(OrcidDataSource::class.java)
        Mockito.doReturn(core).`when`(coreProvider).getIfAvailable()
        Mockito.doReturn(orcid).`when`(orcidProvider).getIfAvailable()
        Mockito.doReturn("CORE").`when`(core).sourceName
        Mockito.doReturn("FULLTEXT_TEXT").`when`(core).emailExtractionMethod
        Mockito.doReturn(100).`when`(core).maxPapersPerSource
        Mockito.doReturn("ORCID").`when`(orcid).sourceName
        Mockito.doReturn(100).`when`(orcid).maxRecordsPerRun
        val cursors = mutableListOf<Pair<String, String?>>()
        var coreCalls = 0
        var orcidCalls = 0
        Mockito.doAnswer { call ->
            cursors += "CORE" to call.getArgument<PaperSearchCriteria>(0).cursor
            if (++coreCalls <= 3) throw ResourceAccessException("connection interrupted", java.io.EOFException())
            CoreDataSource.CoreSearchPage(PaperSearchResult(emptyList(), null, 0), false, 0)
        }.`when`(core).searchCorePage(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())
        Mockito.doAnswer { call ->
            cursors += "ORCID" to call.getArgument<PaperSearchCriteria>(0).cursor
            if (++orcidCalls <= 3) throw ResourceAccessException("connection interrupted", java.io.EOFException())
            OrcidDataSource.OrcidSearchPage(emptyList(), null, 0)
        }.`when`(orcid).searchOrcidPage(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())
        val result = createService(discoveryProperties.copy(maxPapersPerRun = 300,
            openAlexSearchRecoveryDelays = listOf(Duration.ofSeconds(1))), timeSource = FakeTime())
            .discover(PaperSearchCriteria(sources = listOf("CORE", "ORCID"), cursor = "ENTRY"), "TEST", 42L, false)
        assertEquals(4, coreCalls)
        assertEquals(4, orcidCalls)
        assertTrue(cursors.all { it.second == "ENTRY" })
        for (name in listOf("CORE", "ORCID")) {
            assertEquals(DiscoveryStopReason.EXHAUSTED, result.stats.bySource.getValue(name).stopReason)
            assertEquals(0, result.stats.bySource.getValue(name).sourceFailureCount)
        }
    }

    @Test
    fun `ORCID bad request remains terminal without retries`() {
        val orcid = Mockito.mock(OrcidDataSource::class.java)
        Mockito.doReturn(orcid).`when`(orcidProvider).getIfAvailable()
        Mockito.doReturn("ORCID").`when`(orcid).sourceName
        Mockito.doReturn(100).`when`(orcid).maxRecordsPerRun
        Mockito.doThrow(HttpClientErrorException(HttpStatus.BAD_REQUEST)).`when`(orcid)
            .searchOrcidPage(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())
        val result = createService(timeSource = FakeTime())
            .discover(PaperSearchCriteria(sources = listOf("ORCID")), "TEST", 42L, false)
        assertEquals(DiscoveryStopReason.SEARCH_FAILED, result.stats.bySource.getValue("ORCID").stopReason)
        Mockito.verify(orcid, Mockito.times(1)).searchOrcidPage(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())
    }

    @Test
    fun `Crossref and Arxiv retry transient same-page search then recover after other sources`() {
        val time = FakeTime()
        val crossref = Mockito.mock(CrossrefDataSource::class.java)
        val arxiv = Mockito.mock(ArxivDataSource::class.java)
        Mockito.doReturn(crossref).`when`(crossrefProvider).getIfAvailable()
        Mockito.doReturn(arxiv).`when`(arxivProvider).getIfAvailable()
        val requests = mutableListOf<Pair<String, Instant>>()
        val cursors = mutableListOf<String?>()
        val planned = mutableMapOf<String, Instant>()
        for ((name, source) in listOf<Pair<String, AcademicDataSource>>("CROSSREF" to crossref, "ARXIV" to arxiv)) {
            Mockito.doReturn(name).`when`(source).sourceName
            Mockito.doReturn("PDF_PARSE").`when`(source).emailExtractionMethod
            Mockito.doReturn(100).`when`(source).maxPapersPerSource
            var attempt = 0
            Mockito.doAnswer { invocation ->
                requests += name to time.now()
                cursors += (invocation.getArgument(0) as PaperSearchCriteria).cursor
                attempt++
                if (attempt <= 3) {
                    if (attempt == 3) planned[name] = time.now().plusSeconds(30)
                    throw ResourceAccessException("secret URL must not be retained", SocketTimeoutException("secret"))
                }
                PaperSearchResult(emptyList(), null, 0)
            }.`when`(source).searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())
        }
        val criteria = PaperSearchCriteria(sources = listOf("CROSSREF", "ARXIV"), cursor = "SAME")
        val result = createService(discoveryProperties.copy(maxPapersPerRun = 300,
            openAlexSearchRecoveryDelays = listOf(Duration.ofSeconds(30))), timeSource = time)
            .discover(criteria, "TEST", 42L, false)
        assertEquals(listOf("CROSSREF", "CROSSREF", "CROSSREF", "ARXIV", "ARXIV", "ARXIV", "CROSSREF", "ARXIV"), requests.map { it.first })
        assertTrue(cursors.all { it == "SAME" })
        for (name in listOf("CROSSREF", "ARXIV")) {
            assertTrue(!requests.last { it.first == name }.second.isBefore(planned.getValue(name)))
            val ss = result.stats.bySource.getValue(name)
            assertEquals(DiscoveryStopReason.EXHAUSTED, ss.stopReason)
            assertEquals(0, ss.sourceFailureCount)
            assertEquals("SocketTimeoutException", ss.lastFailure?.exceptionType)
            assertEquals("SEARCH", ss.lastFailure?.stage)
            assertEquals(3, ss.lastFailure?.attempt)
            assertFalse(objectMapper.writeValueAsString(ss.lastFailure).contains("secret"))
        }
    }

    @Test
    fun `search recovery preserves second-page failure batch and advances it after successful consumption`() {
        val crossref = Mockito.mock(CrossrefDataSource::class.java)
        Mockito.doReturn(crossref).`when`(crossrefProvider).getIfAvailable()
        Mockito.doReturn("CROSSREF").`when`(crossref).sourceName
        Mockito.doReturn("PDF_PARSE").`when`(crossref).emailExtractionMethod
        Mockito.doReturn(100).`when`(crossref).maxPapersPerSource
        DiscoveryMockHelper.stubExtractAuthorEmailsEmpty(crossref, "NO_EMAIL_IN_FULLTEXT")
        var secondPageAttempts = 0
        Mockito.doAnswer { invocation ->
            when ((invocation.getArgument(0) as PaperSearchCriteria).cursor) {
                null -> PaperSearchResult(listOf(paper("P1", "First")), "C2", 3)
                "C2" -> {
                    if (++secondPageAttempts <= 4) throw ResourceAccessException("timeout", SocketTimeoutException("timeout"))
                    PaperSearchResult(listOf(paper("P2", "Second")), "C3", 3)
                }
                else -> throw HttpClientErrorException(HttpStatus.BAD_REQUEST)
            }
        }.`when`(crossref).searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())
        val captured = mutableListOf<TaskProgress>()
        DiscoveryMockHelper.captureProgressUpdates(progressStore, captured)
        val result = createService(discoveryProperties.copy(openAlexSearchRecoveryDelays = listOf(Duration.ofSeconds(1))),
            timeSource = FakeTime()).discover(PaperSearchCriteria(sources = listOf("CROSSREF")), "TEST", 42L, false)
        val recorded = captured.mapNotNull {
            val sources = it.details?.get("bySource") as? Map<*, *>
            val stats = sources?.get("CROSSREF") as? Map<*, *>
            stats?.get("lastFailure") as? com.weibo.talentintroduction.discovery.domain.SourceRequestFailure
        }
        assertTrue(recorded.any { it.exceptionType == "SocketTimeoutException" })
        assertTrue(recorded.filter { it.exceptionType == "SocketTimeoutException" }.all { it.batchNumber == 2 })
        assertEquals(3, result.stats.bySource["CROSSREF"]?.lastFailure?.batchNumber)
        assertEquals(400, result.stats.bySource["CROSSREF"]?.lastFailure?.httpStatus)
        assertEquals(2, result.stats.bySource["CROSSREF"]?.papersSearched)
        assertEquals(5, secondPageAttempts)
    }

    @Test
    fun `paper and ORCID dedup recovery retain batch baseline before next page failure`() {
        for (sourceName in listOf("EUROPE_PMC", "ORCID")) {
            setUp()
            installInMemoryCursorStore()
            val authors = listOf(
                verifiedAuthorEmail("first@ox.ac.uk", "First", "Author", true, "Oxford", null),
                verifiedAuthorEmail("second@ox.ac.uk", "Second", "Author", true, "Oxford", null)
            )
            if (sourceName == "ORCID") {
                val orcid = Mockito.mock(OrcidDataSource::class.java)
                Mockito.doReturn("ORCID").`when`(orcid).sourceName
                Mockito.doReturn(100).`when`(orcid).maxRecordsPerRun
                Mockito.doReturn(orcid).`when`(orcidProvider).getIfAvailable()
                val records = authors.mapIndexed { index, author ->
                    OrcidDataSource.OrcidRecord("ORCID-$index", author.givenNames, author.familyNames,
                        listOf(author.email), "Oxford", "GB")
                }
                Mockito.doReturn(OrcidDataSource.OrcidSearchPage(listOf(records[0]), "NEXT", 1))
                    .doReturn(OrcidDataSource.OrcidSearchPage(listOf(records[1]), null, 1))
                    .`when`(orcid).searchOrcidPage(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())
                records.forEachIndexed { index, record ->
                    Mockito.doReturn(listOf(authors[index])).`when`(orcid).orcidRecordToAuthorEmails(record)
                }
            } else {
                val papers = listOf(paper("P1", "First"), paper("P2", "Second"))
                Mockito.doReturn(PaperSearchResult(listOf(papers[0]), "NEXT", 2))
                    .doReturn(PaperSearchResult(listOf(papers[1]), null, 2))
                    .`when`(europePmc).searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())
                papers.forEachIndexed { index, paper ->
                    Mockito.doReturn(currentExtraction(listOf(authors[index]), "FULLTEXT_XML"))
                        .`when`(europePmc).extractAuthorEmails(paper)
                }
            }
            authors.forEach { DiscoveryMockHelper.stubValidateEmail(emailValidationService, it.email, EmailValidationResult(2, true)) }
            DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)
            Mockito.doReturn(true).`when`(indexWriterService).indexToRaw(Mockito.anyString(), Mockito.anyMap())
            var firstAttempts = 0
            Mockito.doAnswer { invocation ->
                val body = objectMapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(invocation.getArgument<HttpEntity<*>>(2).body)
                if (body.path("query").path("term").path("email").asText() == "second@ox.ac.uk") {
                    throw HttpClientErrorException(HttpStatus.FORBIDDEN)
                }
                if (++firstAttempts <= 3) throw ResourceAccessException("timeout", SocketTimeoutException("timeout"))
                ResponseEntity.ok(objectMapper.readTree("""{"hits":{"total":{"value":0}}}"""))
            }.`when`(restTemplate).exchange(Mockito.contains("/_search"), Mockito.eq(HttpMethod.POST), Mockito.any(),
                Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
            val criteria = PaperSearchCriteria(sources = listOf(sourceName))
            val result = createService(discoveryProperties.copy(openAlexSearchRecoveryDelays = listOf(Duration.ofSeconds(1))),
                timeSource = FakeTime()).discover(criteria, "TEST", 42L, false)
            val stats = result.stats.bySource.getValue(sourceName)
            assertEquals(2, stats.lastFailure?.batchNumber, sourceName)
            assertEquals(403, stats.lastFailure?.httpStatus, sourceName)
            assertEquals(false, stats.lastFailure?.retryable, sourceName)
            assertEquals(1, stats.indexed, sourceName)
            assertEquals(2, stats.papersSearched, sourceName)
            assertEquals("NEXT", storedCheckpointFor(sourceName, criteria).cursor, sourceName)
            assertFalse(storedCheckpointFor(sourceName, criteria).exhausted, sourceName)
            assertEquals(4, firstAttempts)
        }
    }

    @Test
    fun `Crossref invalid HTTP request is terminal without retry`() {
        val source = Mockito.mock(CrossrefDataSource::class.java)
        Mockito.doReturn(source).`when`(crossrefProvider).getIfAvailable()
        Mockito.doReturn("CROSSREF").`when`(source).sourceName
        Mockito.doReturn("PDF_PARSE").`when`(source).emailExtractionMethod
        Mockito.doReturn(100).`when`(source).maxPapersPerSource
        Mockito.doThrow(HttpClientErrorException(HttpStatus.BAD_REQUEST)).`when`(source)
            .searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())
        val result = createService(timeSource = FakeTime()).discover(PaperSearchCriteria(sources = listOf("CROSSREF")), "TEST", 42L, false)
        Mockito.verify(source, Mockito.times(1)).searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())
        assertEquals(400, result.stats.bySource["CROSSREF"]?.lastFailure?.httpStatus)
        assertEquals(false, result.stats.bySource["CROSSREF"]?.lastFailure?.retryable)
        assertNull(result.stats.bySource["CROSSREF"]?.retry)
    }

    @Test
    fun `dedup delayed recovery consumes only failed author without redownloading or recounting page`() {
        val time = FakeTime()
        val authors = listOf(
            verifiedAuthorEmail("first@ox.ac.uk", "First", "Author", true, "Oxford", null),
            verifiedAuthorEmail("second@ox.ac.uk", "Second", "Author", false, "Oxford", null)
        )
        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(paper("P1", "Paper")), null, 1))
        DiscoveryMockHelper.stubExtractAuthorEmails(europePmc, authors)
        authors.forEach { DiscoveryMockHelper.stubValidateEmail(emailValidationService, it.email, EmailValidationResult(2, true)) }
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)
        Mockito.doReturn(true).`when`(indexWriterService).indexToRaw(Mockito.anyString(), Mockito.anyMap())
        val calls = mutableListOf<String>()
        var secondAttempts = 0
        Mockito.doAnswer { invocation ->
            val body = objectMapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(invocation.getArgument<HttpEntity<*>>(2).body)
            val email = body.path("query").path("term").path("email").asText()
            calls += email
            if (email == "second@ox.ac.uk" && ++secondAttempts <= 3) throw ResourceAccessException("secret", SocketTimeoutException("secret"))
            ResponseEntity.ok(objectMapper.readTree("""{"hits":{"total":{"value":0}}}"""))
        }.`when`(restTemplate).exchange(Mockito.contains("/_search"), Mockito.eq(HttpMethod.POST), Mockito.any(),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        installInMemoryCursorStore()
        val captured = mutableListOf<TaskProgress>()
        DiscoveryMockHelper.captureProgressUpdates(progressStore, captured)
        val result = createService(discoveryProperties.copy(maxAuthorsPerRun = 2,
            openAlexSearchRecoveryDelays = listOf(Duration.ofSeconds(1))), timeSource = time)
            .discover(PaperSearchCriteria(sources = listOf("EUROPE_PMC")), "TEST", 42L, false)
        val ss = result.stats.bySource.getValue("EUROPE_PMC")
        assertEquals(1, ss.papersSearched)
        assertEquals(1, ss.fulltextAttempted)
        assertEquals(1, ss.fulltextObtained)
        assertEquals(2, ss.authorsExtracted)
        assertEquals(2, ss.emailsValid)
        assertEquals(2, ss.indexed)
        assertEquals(0, ss.dedupErrors)
        assertEquals(1, calls.count { it == "first@ox.ac.uk" })
        assertEquals(4, secondAttempts)
        Mockito.verify(europePmc, Mockito.times(1)).extractAuthorEmails(Mockito.any(PaperMetadata::class.java) ?: paper("fallback", "fallback"))
        Mockito.verify(indexWriterService, Mockito.times(2)).indexToRaw(Mockito.anyString(), Mockito.anyMap())
        assertEquals(DiscoveryStopReason.EXHAUSTED, ss.stopReason)
        assertTrue(storedCheckpointFor("EUROPE_PMC", PaperSearchCriteria(sources = listOf("EUROPE_PMC"))).exhausted)
        assertTrue(captured.any { it.message?.contains("查重") == true && it.message?.contains("等待恢复") == true })
        assertTrue(objectMapper.writeValueAsString(result).contains("lastFailure"))
        assertFalse(objectMapper.writeValueAsString(result).contains("consumePending"))
    }

    @Test
    fun `ORCID dedup delayed recovery does not refetch record or count author twice`() {
        val orcid = Mockito.mock(OrcidDataSource::class.java)
        Mockito.doReturn("ORCID").`when`(orcid).sourceName
        Mockito.doReturn(100).`when`(orcid).maxRecordsPerRun
        Mockito.doReturn(orcid).`when`(orcidProvider).getIfAvailable()
        val record = OrcidDataSource.OrcidRecord("0000-0001", "John", "Smith", listOf("john@ox.ac.uk"), "Oxford", "GB")
        stubOrcid(orcid, listOf(record))
        Mockito.doReturn(listOf(verifiedAuthorEmail("john@ox.ac.uk", "John", "Smith", true, "Oxford", record.orcidId)))
            .`when`(orcid).orcidRecordToAuthorEmails(record)
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "john@ox.ac.uk", EmailValidationResult(2, true))
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)
        Mockito.doReturn(true).`when`(indexWriterService).indexToRaw(Mockito.anyString(), Mockito.anyMap())
        var calls = 0
        Mockito.doAnswer {
            if (++calls <= 3) throw ResourceAccessException("secret", SocketTimeoutException("secret"))
            ResponseEntity.ok(objectMapper.readTree("""{"hits":{"total":{"value":0}}}"""))
        }.`when`(restTemplate).exchange(Mockito.contains("/_search"), Mockito.eq(HttpMethod.POST), Mockito.any(),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        val result = createService(discoveryProperties.copy(openAlexSearchRecoveryDelays = listOf(Duration.ofSeconds(1))),
            timeSource = FakeTime()).discover(PaperSearchCriteria(sources = listOf("ORCID")), "TEST", 42L, false)
        val ss = result.stats.bySource.getValue("ORCID")
        assertEquals(4, calls)
        assertEquals(1, ss.papersSearched)
        assertEquals(1, ss.authorsExtracted)
        assertEquals(1, ss.indexed)
        assertEquals(0, ss.dedupErrors)
        assertEquals(DiscoveryStopReason.EXHAUSTED, ss.stopReason)
        Mockito.verify(orcid, Mockito.times(1)).searchOrcidPage(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())
    }

    @Test
    fun `dedup timeout respects deadline before another lookup and preserves page entry`() {
        val criteria = PaperSearchCriteria(sources = listOf("EUROPE_PMC"), cursor = "ENTRY")
        stubStoredCheckpoint("EUROPE_PMC", "ENTRY", criteria)
        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(paper("P1", "Paper")), "NEXT", 1))
        DiscoveryMockHelper.stubExtractAuthorEmails(europePmc,
            listOf(verifiedAuthorEmail("john@ox.ac.uk", "John", "Smith", true, "Oxford", null)))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "john@ox.ac.uk", EmailValidationResult(2, true))
        Mockito.doThrow(ResourceAccessException("timeout", SocketTimeoutException("timeout")))
            .`when`(restTemplate).exchange(Mockito.contains("/_search"), Mockito.eq(HttpMethod.POST), Mockito.any(),
                Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        val result = createService(discoveryProperties.copy(timeBudget = Duration.ofMillis(500)), timeSource = FakeTime())
            .discover(criteria, "TEST", 42L, false)
        Mockito.verify(restTemplate, Mockito.times(1)).exchange(Mockito.contains("/_search"), Mockito.eq(HttpMethod.POST), Mockito.any(),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        assertEquals("ENTRY", storedCheckpointFor("EUROPE_PMC", criteria).cursor)
        assertEquals(DiscoveryStopReason.TIME_BUDGET, result.stats.bySource["EUROPE_PMC"]?.stopReason)
        assertEquals(0, result.stats.indexed)
    }

    @Test
    fun `OpenAlex three timeouts fail once and retain the same cursor`() {
        // I-1：显式空恢复列表 = 关闭延迟恢复，回退既有「3 次短尝试后终止」的语义。
        val svc = createService(ExpertDiscoveryProperties(
            enabled = true, maxPapersPerRun = 300, maxAuthorsPerRun = 2_000, includeRawScan = false,
            openAlexSearchRecoveryDelays = emptyList()
        ))
        val criteria = PaperSearchCriteria(cursor = "C7")
        stubStoredCheckpoint("OPENALEX", "C7", criteria)
        val openAlex = mockOpenAlex()
        val requests = mutableListOf<PaperSearchCriteria>()
        Mockito.doAnswer { invocation ->
            requests += invocation.getArgument(0) as PaperSearchCriteria
            throw ResourceAccessException("Read timed out", SocketTimeoutException("Read timed out"))
        }.`when`(openAlex).searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())

        val (result, _) = runAndCapture(svc, criteria)

        val sourceStats = result.stats.bySource["OPENALEX"]
        assertEquals(listOf("C7", "C7", "C7"), requests.map { it.cursor })
        assertEquals(3, sourceStats?.apiRequests)
        assertEquals(1, sourceStats?.sourceFailureCount)
        assertEquals(1, sourceStats?.failureReasons?.get("SEARCH_FAILED"))
        assertEquals(1, result.stats.sourceFailures)
        assertEquals("C7", storedCheckpointFor("OPENALEX", criteria).cursor)
        assertFalse(storedCheckpointFor("OPENALEX", criteria).exhausted)
        assertNull(sourceStats?.retry, "空恢复列表不安排任何延迟恢复")
    }

    @Test
    fun `OpenAlex deferred recovery revisits the same page after the configured delay (O-1, I-1, I-2)`() {
        val time = FakeTime()
        val svc = createService(
            ExpertDiscoveryProperties(
                enabled = true, maxPapersPerRun = 300, maxAuthorsPerRun = 2_000, includeRawScan = false
            ),
            timeSource = time
        )
        val criteria = PaperSearchCriteria(cursor = "C7")
        stubStoredCheckpoint("OPENALEX", "C7", criteria)
        val openAlex = mockOpenAlex()
        val requests = mutableListOf<PaperSearchCriteria>()
        val requestTimes = mutableListOf<Instant>()
        val page = PaperSearchResult(listOf(paper("OA-9", "Recovered page").copy(source = "OPENALEX")), null, 1)
        Mockito.doAnswer { invocation ->
            requests += invocation.getArgument(0) as PaperSearchCriteria
            requestTimes += time.now()
            if (requests.size <= 3) {
                throw ResourceAccessException(
                    "handshake interrupted",
                    SSLHandshakeException("Remote host terminated the handshake")
                )
            }
            page
        }.`when`(openAlex).searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())
        val captured = mutableListOf<TaskProgress>()
        DiscoveryMockHelper.captureProgressUpdates(progressStore, captured)

        val (result, _) = runAndCapture(svc, criteria)

        val sourceStats = result.stats.bySource["OPENALEX"]
        assertEquals(4, requests.size, "3 次短尝试失败后必须按恢复间隔回访同一页，而不是立刻终止来源")
        assertEquals(listOf("C7", "C7", "C7", "C7"), requests.map { it.cursor })
        assertEquals(4, sourceStats?.apiRequests)
        assertEquals(1, sourceStats?.papersSearched)
        assertEquals(0, sourceStats?.sourceFailureCount, "等待恢复不是终止性失败")
        assertEquals(0, sourceStats?.failureReasons?.get("SEARCH_FAILED") ?: 0)
        assertEquals(DiscoveryStopReason.EXHAUSTED, sourceStats?.stopReason, "恢复成功后按真实停止原因覆盖")
        assertEquals(0, result.stats.sourceFailures)
        assertEquals("SUCCESS", result.taskFinalStatus)
        assertTrue(storedCheckpointFor("OPENALEX", criteria).exhausted)
        assertEquals(
            30_000L, Duration.between(requestTimes[2], requestTimes[3]).toMillis(),
            "第 3 次失败到回访必须正好是配置的 30 秒"
        )
        assertTrue(time.sleeps.all { it <= 100L }, "等待粒度必须 ≤100ms：${time.sleeps.distinct()}")

        // I-5：安排时写一次等待事件（轮次/原因/计划时间），回访开始再写一次。
        val waitEvent = captured.single { it.message?.contains("等待恢复 1/3") == true }
        assertTrue(waitEvent.message!!.contains("（北京时间）"), waitEvent.message!!)
        assertEquals("RETRY_WAIT", stopReasonOf(waitEvent, "OPENALEX"))
        assertEquals(1, retryOf(waitEvent, "OPENALEX")?.get("round"))
        assertEquals(3, retryOf(waitEvent, "OPENALEX")?.get("maxRounds"))
        assertEquals("REMOTE_TLS_HANDSHAKE", retryOf(waitEvent, "OPENALEX")?.get("reason"))
        val planned = retryOf(waitEvent, "OPENALEX")?.get("nextRetryAt") as String
        assertEquals(
            requestTimes[3].toString(), Instant.parse(planned).toString(),
            "计划重试时间（ISO-8601 UTC）必须等于真实回访时刻"
        )
        assertTrue(waitEvent.details!!["summaryText"].toString().contains("等待恢复 1/3"), "summary 里必须看得见等待")
        assertEquals(1, captured.count { it.message?.contains("开始恢复回访 1/3") == true })
        // I-5：恢复成功后清空计划时间，但保留最后一次恢复的轮次与脱敏原因用于审计。
        assertNull(sourceStats?.retry?.nextRetryAt, "恢复成功后不残留待执行的重试计划时间")
        assertEquals(1, sourceStats?.retry?.round, "恢复成功后必须保留已知轮次")
        assertEquals(3, sourceStats?.retry?.maxRounds, "恢复成功后必须保留恢复组总数")
        assertEquals("REMOTE_TLS_HANDSHAKE", sourceStats?.retry?.reason, "恢复成功后必须保留脱敏原因")
    }

    @Test
    fun `OpenAlex permanently failing page uses every allowed attempt then fails once (I-1)`() {
        val time = FakeTime()
        val svc = createService(
            ExpertDiscoveryProperties(
                enabled = true, maxPapersPerRun = 300, maxAuthorsPerRun = 2_000, includeRawScan = false
            ),
            timeSource = time
        )
        val criteria = PaperSearchCriteria(cursor = "C7")
        stubStoredCheckpoint("OPENALEX", "C7", criteria)
        val openAlex = mockOpenAlex()
        val calls = AtomicInteger()
        val requestTimes = mutableListOf<Instant>()
        Mockito.doAnswer {
            calls.incrementAndGet()
            requestTimes += time.now()
            throw ResourceAccessException("Read timed out", SocketTimeoutException("Read timed out"))
        }.`when`(openAlex).searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())
        val captured = mutableListOf<TaskProgress>()
        DiscoveryMockHelper.captureProgressUpdates(progressStore, captured)

        val (result, _) = runAndCapture(svc, criteria)

        // 3 次短尝试 + 3 个恢复组 × 3 次 = 同页 12 次请求，之后只记一次 SEARCH_FAILED。
        assertEquals(12, calls.get())
        val sourceStats = result.stats.bySource["OPENALEX"]
        assertEquals(12, sourceStats?.apiRequests)
        assertEquals(1, sourceStats?.sourceFailureCount)
        assertEquals(1, sourceStats?.failureReasons?.get("SEARCH_FAILED"))
        assertEquals(DiscoveryStopReason.SEARCH_FAILED, sourceStats?.stopReason)
        assertEquals(1, result.stats.sourceFailures)
        assertEquals("C7", storedCheckpointFor("OPENALEX", criteria).cursor)
        assertFalse(storedCheckpointFor("OPENALEX", criteria).exhausted)
        assertEquals(
            listOf(30_000L, 120_000L, 300_000L),
            listOf(
                Duration.between(requestTimes[2], requestTimes[3]).toMillis(),
                Duration.between(requestTimes[5], requestTimes[6]).toMillis(),
                Duration.between(requestTimes[8], requestTimes[9]).toMillis()
            ),
            "三个恢复组的间隔必须依次是 30s / 120s / 300s"
        )
        assertEquals(
            listOf(1, 2, 3),
            captured.mapNotNull { retryOf(it, "OPENALEX")?.get("round") as? Int }.distinct(),
            "每组安排一次等待事件，轮次递增"
        )
        assertEquals(3, captured.count { it.message?.contains("等待恢复") == true }, "等待期间不得按 100ms 刷屏")
        // I-5：全部恢复组用尽后清空计划时间，但保留最后一组的轮次与脱敏原因用于审计。
        assertNull(sourceStats?.retry?.nextRetryAt, "恢复组用尽后不残留待执行的重试计划时间")
        assertEquals(3, sourceStats?.retry?.round, "恢复组用尽后必须保留最后一组的轮次")
        assertEquals(3, sourceStats?.retry?.maxRounds, "恢复组用尽后必须保留恢复组总数")
        assertEquals("TIMEOUT", sourceStats?.retry?.reason, "恢复组用尽后必须保留脱敏原因")
    }

    @Test
    fun `OpenAlex deferred recovery waits for the remaining sources before revisiting (I-1, I-2)`() {
        val time = FakeTime()
        val svc = createService(
            ExpertDiscoveryProperties(
                enabled = true, maxPapersPerRun = 400, maxAuthorsPerRun = 2_000, includeRawScan = false
            ),
            timeSource = time
        )
        val log = mutableListOf<String>()
        fun stubLogged(source: AcademicDataSource, name: String, cap: Int, page: PaperSearchResult) {
            DiscoveryMockHelper.stubMaxPapersPerSource(source, cap)
            DiscoveryMockHelper.stubExtractAuthorEmailsEmpty(source, "NO_EMAIL_IN_FULLTEXT")
            Mockito.doAnswer {
                log += name
                page
            }.`when`(source).searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())
        }
        stubLogged(europePmc, "EUROPE_PMC", 200, pageOf(100, null))
        val openAlex = mockOpenAlex()
        DiscoveryMockHelper.stubMaxPapersPerSource(openAlex, 200)
        DiscoveryMockHelper.stubExtractAuthorEmailsEmpty(openAlex, "NO_EMAIL_IN_FULLTEXT")
        val openAlexRequests = mutableListOf<PaperSearchCriteria>()
        Mockito.doAnswer { invocation ->
            log += "OPENALEX"
            openAlexRequests += invocation.getArgument(0) as PaperSearchCriteria
            if (openAlexRequests.size <= 3) {
                throw ResourceAccessException(
                    "handshake interrupted",
                    SSLHandshakeException("Remote host terminated the handshake")
                )
            }
            PaperSearchResult(listOf(paper("OA-1", "OpenAlex paper").copy(source = "OPENALEX")), null, 1)
        }.`when`(openAlex).searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())
        val crossref = Mockito.mock(CrossrefDataSource::class.java)
        stubSource(crossref, "CROSSREF")
        Mockito.doReturn(crossref).`when`(crossrefProvider).getIfAvailable()
        stubLogged(crossref, "CROSSREF", 200, pageOf(100, null, offset = 100))
        val arxiv = Mockito.mock(ArxivDataSource::class.java)
        stubSource(arxiv, "ARXIV")
        Mockito.doReturn(arxiv).`when`(arxivProvider).getIfAvailable()
        stubLogged(arxiv, "ARXIV", 200, pageOf(100, null, offset = 200))
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)

        val result = svc.discover(fourSourceCriteria, "TEST", 42L, includeRawScan = false)

        assertEquals(
            listOf(
                "EUROPE_PMC", "OPENALEX", "OPENALEX", "OPENALEX",
                "CROSSREF", "ARXIV", "OPENALEX"
            ),
            log,
            "其他来源先跑完，回访只发生在它们停稳之后（长等待不得饿死其他来源）"
        )
        assertEquals(100, result.stats.bySource["EUROPE_PMC"]?.papersSearched)
        assertEquals(1, result.stats.bySource["OPENALEX"]?.papersSearched)
        assertEquals(100, result.stats.bySource["CROSSREF"]?.papersSearched)
        assertEquals(100, result.stats.bySource["ARXIV"]?.papersSearched)
        val sourceStats = result.stats.bySource["OPENALEX"]
        assertEquals(0, sourceStats?.sourceFailureCount)
        assertEquals(DiscoveryStopReason.EXHAUSTED, sourceStats?.stopReason)
        assertEquals(0, result.stats.sourceFailures)
        assertEquals(301, result.stats.totalPapers)
    }

    @Test
    fun `OpenAlex recovery resumes with the same budget and never re-counts committed papers (I-3)`() {
        val time = FakeTime()
        val svc = createService(
            ExpertDiscoveryProperties(
                enabled = true, maxPapersPerRun = 1_000, maxAuthorsPerRun = 2_000, includeRawScan = false
            ),
            timeSource = time
        )
        val criteria = PaperSearchCriteria(cursor = "C1")
        stubStoredCheckpoint("OPENALEX", "C1", criteria)
        val openAlex = mockOpenAlex()
        DiscoveryMockHelper.stubMaxPapersPerSource(openAlex, 1_000)
        DiscoveryMockHelper.stubExtractAuthorEmailsEmpty(openAlex, "NO_EMAIL_IN_FULLTEXT")
        val requests = mutableListOf<PaperSearchCriteria>()
        Mockito.doAnswer { invocation ->
            requests += invocation.getArgument(0) as PaperSearchCriteria
            when (requests.size) {
                // 第一片段：第 1 页完整消费（真实耗时用于证明 elapsedMs 不丢首段），第 2 页 3 次失败。
                1 -> {
                    Thread.sleep(60)
                    pageOf(100, "C2")
                }
                in 2..4 -> throw ResourceAccessException("Read timed out", SocketTimeoutException("Read timed out"))
                // 回访：消费第 2 页，再翻到空页穷尽。
                5 -> pageOf(100, "C3", offset = 100)
                else -> pageOf(0, null, offset = 200)
            }
        }.`when`(openAlex).searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())
        val captured = mutableListOf<TaskProgress>()
        DiscoveryMockHelper.captureProgressUpdates(progressStore, captured)

        val (result, _) = runAndCapture(svc, criteria)

        val sourceStats = result.stats.bySource["OPENALEX"]
        assertEquals(6, requests.size)
        assertEquals(1_000, sourceStats?.runBudget, "恢复不重新分配来源份额")
        assertEquals(200, sourceStats?.papersSearched, "两页 200 篇，绝不重复累加第一片段")
        assertEquals(200L, storedRowFor("OPENALEX", criteria).papersProcessedTotal, "累计检查点只增 200")
        assertEquals(DiscoveryStopReason.EXHAUSTED, sourceStats?.stopReason)
        assertTrue(sourceStats!!.elapsedMs >= 60, "elapsedMs 必须累加首段而不是被恢复片段覆盖：${sourceStats.elapsedMs}")
        assertEquals(
            listOf(1, 2),
            captured.filter { it.batchNumber > 0 }.map { it.batchNumber },
            "跨来源/跨片段回访的批次号必须唯一递增"
        )
        assertEquals(200, result.stats.totalPapers)
    }

    @Test
    fun `a recovery that cannot fit the global paper cap sends no request and keeps the entry (I-3, I-7)`() {
        val time = FakeTime()
        val svc = createService(
            ExpertDiscoveryProperties(
                enabled = true, maxPapersPerRun = 200, maxAuthorsPerRun = 2_000, includeRawScan = false
            ),
            timeSource = time
        )
        val criteria = PaperSearchCriteria(sources = listOf("OPENALEX", "CROSSREF"))
        stubStoredCheckpoint("OPENALEX", "C7", criteria)
        val openAlex = mockOpenAlex()
        val openAlexRequests = mutableListOf<PaperSearchCriteria>()
        Mockito.doAnswer { invocation ->
            openAlexRequests += invocation.getArgument(0) as PaperSearchCriteria
            throw ResourceAccessException(
                "handshake interrupted",
                SSLHandshakeException("Remote host terminated the handshake")
            )
        }.`when`(openAlex).searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())
        val crossref = Mockito.mock(CrossrefDataSource::class.java)
        stubSource(crossref, "CROSSREF")
        Mockito.doReturn(crossref).`when`(crossrefProvider).getIfAvailable()
        DiscoveryMockHelper.stubMaxPapersPerSource(crossref, 200)
        DiscoveryMockHelper.stubExtractAuthorEmailsEmpty(crossref, "NO_EMAIL_IN_FULLTEXT")
        val crossrefRequests = mutableListOf<PaperSearchCriteria>()
        Mockito.doAnswer { invocation ->
            crossrefRequests += invocation.getArgument(0) as PaperSearchCriteria
            if (crossrefRequests.size == 1) pageOf(100, "NEXT", offset = 100) else pageOf(100, null, offset = 200)
        }.`when`(crossref).searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)

        val result = svc.discover(criteria, "TEST", 42L, includeRawScan = false)

        assertEquals(3, openAlexRequests.size, "全局论文上限已满时不得发出恢复回访请求")
        assertEquals(200, result.stats.totalPapers)
        val sourceStats = result.stats.bySource["OPENALEX"]
        assertEquals(DiscoveryStopReason.GLOBAL_PAPER_LIMIT, sourceStats?.stopReason, "到界必须给真实停止原因")
        assertEquals(0, sourceStats?.sourceFailureCount, "等待中被打断不算搜索终止失败")
        assertTrue(sourceStats?.pendingWork == true, "保留可续跑工作，不冒充穷尽")
        assertEquals(1, result.stats.pendingSources)
        assertEquals(0, result.stats.sourceFailures)
        val decoded = storedCheckpointFor("OPENALEX", criteria)
        assertEquals("C7", decoded.cursor)
        assertFalse(decoded.exhausted)
        assertNull(sourceStats?.retry?.nextRetryAt, "到界后清空计划时间，保留轮次/原因")
        assertEquals(1, sourceStats?.retry?.round)
    }

    @Test
    fun `OpenAlex recovery observes cancellation during the wait and sends no further request (I-7)`() {
        val time = FakeTime(realSleepMillisPerSlice = 5L)
        val svc = createService(
            ExpertDiscoveryProperties(
                enabled = true, maxPapersPerRun = 300, maxAuthorsPerRun = 2_000, includeRawScan = false
            ),
            timeSource = time
        )
        val criteria = PaperSearchCriteria(cursor = "C7")
        stubStoredCheckpoint("OPENALEX", "C7", criteria)
        val openAlex = mockOpenAlex()
        val cancelled = AtomicBoolean(false)
        val calls = AtomicInteger()
        Mockito.doAnswer { cancelled.get() }.`when`(progressStore).isCancelled(Mockito.anyString())
        Mockito.doAnswer {
            calls.incrementAndGet()
            throw ResourceAccessException(
                "handshake interrupted",
                SSLHandshakeException("Remote host terminated the handshake")
            )
        }.`when`(openAlex).searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())
        val resultRef = AtomicReference<DiscoveryResult>()
        val worker = Thread { resultRef.set(svc.discover(criteria, "TEST", 42L)) }
        worker.start()
        Thread.sleep(400)
        cancelled.set(true)
        worker.join(5_000)

        assertFalse(worker.isAlive)
        assertEquals(3, calls.get(), "取消后不得再发出恢复回访请求")
        val stats = resultRef.get().stats
        assertEquals(DiscoveryStopReason.CANCELLED, stats.bySource["OPENALEX"]?.stopReason)
        assertEquals(0, stats.bySource["OPENALEX"]?.sourceFailureCount)
        assertTrue(stats.bySource["OPENALEX"]?.pendingWork == true)
        assertEquals("C7", storedCheckpointFor("OPENALEX", criteria).cursor)
        assertEquals(1, stats.bySource["OPENALEX"]?.retry?.round)
        assertNull(stats.bySource["OPENALEX"]?.retry?.nextRetryAt, "取消后清空计划时间")
    }

    @Test
    fun `OpenAlex recovery stops at the run deadline without another request (I-7)`() {
        val time = FakeTime()
        val svc = createService(
            ExpertDiscoveryProperties(
                enabled = true, maxPapersPerRun = 300, maxAuthorsPerRun = 2_000, includeRawScan = false,
                timeBudget = Duration.ofSeconds(10)
            ),
            timeSource = time
        )
        val criteria = PaperSearchCriteria(cursor = "C7")
        stubStoredCheckpoint("OPENALEX", "C7", criteria)
        val openAlex = mockOpenAlex()
        val calls = AtomicInteger()
        Mockito.doAnswer {
            calls.incrementAndGet()
            throw ResourceAccessException(
                "handshake interrupted",
                SSLHandshakeException("Remote host terminated the handshake")
            )
        }.`when`(openAlex).searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())

        val (result, _) = runAndCapture(svc, criteria)

        assertEquals(3, calls.get(), "时间预算不足时不等完退避、也不发下一次请求")
        val sourceStats = result.stats.bySource["OPENALEX"]
        assertEquals(DiscoveryStopReason.TIME_BUDGET, sourceStats?.stopReason)
        assertEquals(0, sourceStats?.sourceFailureCount)
        assertTrue(sourceStats?.pendingWork == true)
        assertEquals("C7", storedCheckpointFor("OPENALEX", criteria).cursor)
        assertNull(sourceStats?.retry?.nextRetryAt)
        assertEquals(0, result.stats.sourceFailures)
    }

    @Test
    fun `a budget deferral during recovery cancels the scheduled network retry (I-8)`() {
        val time = FakeTime()
        val svc = createService(
            ExpertDiscoveryProperties(
                enabled = true, maxPapersPerRun = 300, maxAuthorsPerRun = 2_000, includeRawScan = false
            ),
            timeSource = time
        )
        val criteria = PaperSearchCriteria(cursor = "C7")
        stubStoredCheckpoint("OPENALEX", "C7", criteria)
        val openAlex = mockOpenAlex()
        val calls = AtomicInteger()
        Mockito.doAnswer {
            calls.incrementAndGet()
            if (calls.get() <= 3) {
                throw ResourceAccessException(
                    "handshake interrupted",
                    SSLHandshakeException("Remote host terminated the handshake")
                )
            }
            // 回访时账本延期（429/余额不足同路）：不得进入 30/120/300 秒网络恢复。
            throw OpenAlexBudgetDeferredException(Instant.parse("2026-09-28T06:00:00Z"))
        }.`when`(openAlex).searchPapers(Mockito.any<PaperSearchCriteria>() ?: PaperSearchCriteria())

        val (result, _) = runAndCapture(svc, criteria)

        assertEquals(4, calls.get(), "额度延期必须撤销已安排的网络回访")
        val sourceStats = result.stats.bySource["OPENALEX"]
        assertEquals(DiscoveryStopReason.BUDGET_DEFERRED, sourceStats?.stopReason)
        assertEquals(0, sourceStats?.sourceFailureCount, "额度延期不是搜索终止失败")
        assertEquals("C7", storedCheckpointFor("OPENALEX", criteria).cursor)
        // I-5：恢复中的额度延期清空计划时间，但保留该组的轮次与脱敏原因用于审计。
        assertNull(sourceStats?.retry?.nextRetryAt, "额度延期后不残留待执行的重试计划时间")
        assertEquals(1, sourceStats?.retry?.round, "额度延期后必须保留已知轮次")
        assertEquals(3, sourceStats?.retry?.maxRounds, "额度延期后必须保留恢复组总数")
        assertEquals("REMOTE_TLS_HANDSHAKE", sourceStats?.retry?.reason, "额度延期后必须保留脱敏原因")
        assertEquals(0, result.stats.sourceFailures)
    }

    @Test
    fun `recovery groups are not reset by a consumed page and the wait survives the promotion projection (I-1, I-5, X-3)`() {
        val time = FakeTime()
        val svc = createService(
            ExpertDiscoveryProperties(
                enabled = true, maxPapersPerRun = 1_000, maxAuthorsPerRun = 2_000, includeRawScan = false
            ),
            timeSource = time
        )
        val criteria = PaperSearchCriteria(cursor = "C1")
        stubStoredCheckpoint("OPENALEX", "C1", criteria)
        val openAlex = mockOpenAlex()
        DiscoveryMockHelper.stubMaxPapersPerSource(openAlex, 1_000)
        DiscoveryMockHelper.stubExtractAuthorEmailsEmpty(openAlex, "NO_EMAIL_IN_FULLTEXT")
        val requests = mutableListOf<PaperSearchCriteria>()
        val requestTimes = mutableListOf<Instant>()
        Mockito.doAnswer { invocation ->
            requests += invocation.getArgument(0) as PaperSearchCriteria
            requestTimes += time.now()
            when (requests.size) {
                in 1..3, in 5..7 -> throw ResourceAccessException(
                    "handshake interrupted",
                    SSLHandshakeException("Remote host terminated the handshake")
                )
                4 -> pageOf(100, "C2")
                8 -> pageOf(100, null, offset = 100)
                else -> pageOf(0, null, offset = 200)
            }
        }.`when`(openAlex).searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())
        val captured = mutableListOf<TaskProgress>()
        DiscoveryMockHelper.captureProgressUpdates(progressStore, captured)

        val (result, _) = runAndCapture(svc, criteria)

        val sourceStats = result.stats.bySource["OPENALEX"]
        assertEquals(8, requests.size, "两组恢复各自 3 次短尝试 + 1 次成功")
        assertEquals(200, sourceStats?.papersSearched)
        assertEquals(DiscoveryStopReason.EXHAUSTED, sourceStats?.stopReason)
        assertEquals(
            listOf(1, 2),
            captured.mapNotNull { retryOf(it, "OPENALEX")?.get("round") as? Int }.distinct(),
            "恢复组额度不因成功一页而重置"
        )
        assertEquals(
            listOf(30_000L, 120_000L),
            listOf(
                Duration.between(requestTimes[2], requestTimes[3]).toMillis(),
                Duration.between(requestTimes[6], requestTimes[7]).toMillis()
            ),
            "第二组必须用列表里的第二个间隔，而不是退回 30 秒"
        )

        // X-3：晋升读投影会改 summaryText 里的数字，但不得删掉等待提示。
        val waitEvent = captured.single { it.message?.contains("等待恢复 1/3") == true }
        val projected = promotionProjection().refresh(waitEvent)
        assertEquals(1, projected.details!!["promoted"], "投影必须真的改写了数字，否则本用例证明不了什么")
        val projectedSummary = projected.details!!["summaryText"].toString()
        assertTrue(projectedSummary.contains("OPENALEX 收录 0/晋升 1"), projectedSummary)
        assertTrue(projectedSummary.contains("等待恢复 1/3（原因 REMOTE_TLS_HANDSHAKE）"), projectedSummary)
        assertTrue(projected.message!!.contains("等待恢复 1/3"), projected.message!!)
    }

    @Test
    fun `OpenAlex recovery keeps a null page entry as the first page (I-2)`() {
        val time = FakeTime()
        val svc = createService(
            ExpertDiscoveryProperties(
                enabled = true, maxPapersPerRun = 300, maxAuthorsPerRun = 2_000, includeRawScan = false
            ),
            timeSource = time
        )
        val criteria = PaperSearchCriteria()
        installInMemoryCursorStore()
        val openAlex = mockOpenAlex()
        val requests = mutableListOf<PaperSearchCriteria>()
        val page = PaperSearchResult(listOf(paper("OA-1", "First page").copy(source = "OPENALEX")), null, 1)
        Mockito.doAnswer { invocation ->
            requests += invocation.getArgument(0) as PaperSearchCriteria
            if (requests.size <= 3) {
                throw ResourceAccessException(
                    "handshake interrupted",
                    SSLHandshakeException("Remote host terminated the handshake")
                )
            }
            page
        }.`when`(openAlex).searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())

        val (result, _) = runAndCapture(svc, criteria)

        assertEquals(4, requests.size)
        assertTrue(requests.all { it.cursor == null }, "待恢复游标为 null 是合法的「第一页」，不得用别的值替代")
        assertEquals(1, result.stats.bySource["OPENALEX"]?.papersSearched)
        assertTrue(storedCheckpointFor("OPENALEX", criteria).exhausted)
    }

    @Test
    fun `OpenAlex retries each approved server status on its same page`() {
        val svc = createService(ExpertDiscoveryProperties(
            enabled = true, maxPapersPerRun = 300, maxAuthorsPerRun = 2_000, includeRawScan = false
        ))
        val criteria = PaperSearchCriteria(cursor = "C1")
        stubStoredCheckpoint("OPENALEX", "C1", criteria)
        val openAlex = mockOpenAlex()
        val requests = mutableListOf<PaperSearchCriteria>()
        val statuses = listOf(500, 502, 503, 504)
        Mockito.doAnswer { invocation ->
            val index = requests.size
            requests += invocation.getArgument(0) as PaperSearchCriteria
            if (index % 2 == 0) {
                throw org.springframework.web.client.HttpServerErrorException(HttpStatus.valueOf(statuses[index / 2]))
            }
            val next = if (index / 2 == statuses.lastIndex) null else "C${index / 2 + 2}"
            PaperSearchResult(emptyList(), next, 0)
        }.`when`(openAlex).searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())

        val (result, _) = runAndCapture(svc, criteria)

        val sourceStats = result.stats.bySource["OPENALEX"]
        assertEquals(8, requests.size)
        assertEquals(listOf("C1", "C1", "C2", "C2", "C3", "C3", "C4", "C4"), requests.map { it.cursor })
        assertEquals(8, sourceStats?.apiRequests)
        assertEquals(0, sourceStats?.sourceFailureCount)
        assertEquals("EXHAUSTED", sourceStats?.stopReason)
    }

    @Test
    fun `OpenAlex certificate failures and forbidden responses are not retried`() {
        val cases = listOf(
            ResourceAccessException(
                "certificate rejected",
                java.io.IOException("certificate rejected", CertificateException("certificate rejected"))
            ),
            org.springframework.web.client.HttpClientErrorException(HttpStatus.FORBIDDEN)
        )
        for ((index, error) in cases.withIndex()) {
            val svc = createService(ExpertDiscoveryProperties(
                enabled = true, maxPapersPerRun = 300, maxAuthorsPerRun = 2_000, includeRawScan = false
            ))
            val criteria = PaperSearchCriteria(cursor = "C$index")
            stubStoredCheckpoint("OPENALEX", criteria.cursor, criteria)
            val openAlex = mockOpenAlex()
            val calls = AtomicInteger()
            Mockito.doAnswer {
                calls.incrementAndGet()
                throw error
            }.`when`(openAlex).searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())

            val (result, _) = runAndCapture(svc, criteria)

            assertEquals(1, calls.get())
            assertEquals(1, result.stats.bySource["OPENALEX"]?.sourceFailureCount)
            assertEquals(criteria.cursor, storedCheckpointFor("OPENALEX", criteria).cursor)
            assertFalse(storedCheckpointFor("OPENALEX", criteria).exhausted)
        }
    }

    @Test
    fun `OpenAlex 429 defers without retry or terminal search failure`() {
        val svc = createService(ExpertDiscoveryProperties(
            enabled = true, maxPapersPerRun = 300, maxAuthorsPerRun = 2_000, includeRawScan = false
        ))
        val criteria = PaperSearchCriteria(cursor = "C429")
        stubStoredCheckpoint("OPENALEX", "C429", criteria)
        val openAlex = mockOpenAlex()
        val calls = AtomicInteger()
        Mockito.doAnswer {
            calls.incrementAndGet()
            throw org.springframework.web.client.HttpClientErrorException(HttpStatus.TOO_MANY_REQUESTS)
        }.`when`(openAlex).searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())

        val (result, _) = runAndCapture(svc, criteria)

        assertEquals(1, calls.get())
        assertEquals(1, result.stats.bySource["OPENALEX"]?.apiRequests)
        assertEquals(DiscoveryStopReason.BUDGET_DEFERRED, result.stats.bySource["OPENALEX"]?.stopReason)
        assertEquals(0, result.stats.sourceFailures)
        assertEquals("C429", storedCheckpointFor("OPENALEX", criteria).cursor)
    }

    @Test
    fun `OpenAlex retry wait stops at the run deadline before another request`() {
        val svc = createService(ExpertDiscoveryProperties(
            enabled = true, maxPapersPerRun = 300, maxAuthorsPerRun = 2_000, includeRawScan = false,
            timeBudget = Duration.ofMillis(500)
        ))
        val criteria = PaperSearchCriteria(cursor = "C-deadline")
        stubStoredCheckpoint("OPENALEX", "C-deadline", criteria)
        val openAlex = mockOpenAlex()
        val calls = AtomicInteger()
        Mockito.doAnswer {
            calls.incrementAndGet()
            throw ResourceAccessException("Read timed out", SocketTimeoutException("Read timed out"))
        }.`when`(openAlex).searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())

        val (result, _) = runAndCapture(svc, criteria)

        assertEquals(1, calls.get())
        assertEquals(DiscoveryStopReason.TIME_BUDGET, result.stats.bySource["OPENALEX"]?.stopReason)
        assertEquals(0, result.stats.sourceFailures)
        assertEquals("C-deadline", storedCheckpointFor("OPENALEX", criteria).cursor)
    }

    @Test
    fun `OpenAlex retry wait observes cancellation without another request`() {
        val svc = createService(ExpertDiscoveryProperties(
            enabled = true, maxPapersPerRun = 300, maxAuthorsPerRun = 2_000, includeRawScan = false
        ))
        val criteria = PaperSearchCriteria(cursor = "C-cancel")
        stubStoredCheckpoint("OPENALEX", "C-cancel", criteria)
        val openAlex = mockOpenAlex()
        val cancelled = AtomicBoolean(false)
        val firstFailure = CountDownLatch(1)
        val calls = AtomicInteger()
        Mockito.doAnswer { cancelled.get() }.`when`(progressStore).isCancelled(Mockito.anyString())
        Mockito.doAnswer {
            calls.incrementAndGet()
            firstFailure.countDown()
            throw ResourceAccessException("Read timed out", SocketTimeoutException("Read timed out"))
        }.`when`(openAlex).searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())
        val resultRef = AtomicReference<DiscoveryResult>()
        val worker = Thread { resultRef.set(svc.discover(criteria, "TEST", 42L)) }
        worker.start()
        assertTrue(firstFailure.await(2, TimeUnit.SECONDS), "first page request should fail")
        Thread.sleep(150)
        cancelled.set(true)
        worker.join(3000)

        assertFalse(worker.isAlive)
        assertEquals(1, calls.get())
        assertEquals(DiscoveryStopReason.CANCELLED, resultRef.get().stats.bySource["OPENALEX"]?.stopReason)
        assertEquals("C-cancel", storedCheckpointFor("OPENALEX", criteria).cursor)
    }

    @Test
    fun `OpenAlex retry wait restores interruption and exits without another request`() {
        val svc = createService(ExpertDiscoveryProperties(
            enabled = true, maxPapersPerRun = 300, maxAuthorsPerRun = 2_000, includeRawScan = false
        ))
        val criteria = PaperSearchCriteria(cursor = "C-interrupt")
        stubStoredCheckpoint("OPENALEX", "C-interrupt", criteria)
        val openAlex = mockOpenAlex()
        val firstFailure = CountDownLatch(1)
        val calls = AtomicInteger()
        Mockito.doAnswer {
            calls.incrementAndGet()
            firstFailure.countDown()
            throw ResourceAccessException("Read timed out", SocketTimeoutException("Read timed out"))
        }.`when`(openAlex).searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())
        val resultRef = AtomicReference<DiscoveryResult>()
        val interrupted = AtomicBoolean(false)
        val worker = Thread {
            resultRef.set(svc.discover(criteria, "TEST", 42L))
            interrupted.set(Thread.currentThread().isInterrupted)
        }
        worker.start()
        assertTrue(firstFailure.await(2, TimeUnit.SECONDS), "first page request should fail")
        Thread.sleep(150)
        worker.interrupt()
        worker.join(3000)

        assertFalse(worker.isAlive)
        assertTrue(interrupted.get(), "retry wait must restore the interrupt flag")
        assertEquals(1, calls.get())
        assertEquals(DiscoveryStopReason.CANCELLED, resultRef.get().stats.bySource["OPENALEX"]?.stopReason)
        assertEquals("C-interrupt", storedCheckpointFor("OPENALEX", criteria).cursor)
    }
    @Test
    fun `different keywords persist to different checkpoint keys`() {
        // V-2 / A-3: 不同关键词不共用检查点
        val svc = createService()
        installInMemoryCursorStore()
        val criteriaA = PaperSearchCriteria(keywords = listOf("keyword-A"))
        val criteriaB = PaperSearchCriteria(keywords = listOf("keyword-B"))
        val keyA = DiscoveryCheckpointCodec.sourceKey("EUROPE_PMC", criteriaA)
        val keyB = DiscoveryCheckpointCodec.sourceKey("EUROPE_PMC", criteriaB)
        assertNotEquals(keyA, keyB)
        assertTrue(keyA.length <= 50 && keyB.length <= 50, "I-2: key 必须放下 VARCHAR(50)")
        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(emptyList(), null, 0))

        svc.discover(criteriaA, "TEST", 42L)
        val stateA = storedCheckpoint(keyA)
        svc.discover(criteriaB, "TEST", 42L)

        assertTrue(storedCheckpoints.containsKey(keyA), "关键词 A 的检查点必须写在自己的 key 上")
        assertTrue(storedCheckpoints.containsKey(keyB), "关键词 B 的检查点必须写在自己的 key 上")
        assertEquals(stateA, storedCheckpoint(keyA), "运行 B 不得改写 A 的检查点")
    }

    @Test
    fun `legacy plain source name rows stay untouched and are never adopted`() {
        // I-2: 旧条件写下的历史行只作备份，不静默挪用
        val svc = createService()
        installInMemoryCursorStore()
        storedCheckpoints["EUROPE_PMC"] = DiscoverySourceCursor(
            id = 9L, sourceName = "EUROPE_PMC", cursorValue = "LEGACY-C7"
        )
        val seen = stubAndRecordRequests(europePmc, PaperSearchResult(emptyList(), null, 0))

        svc.discover(PaperSearchCriteria(), "TEST", 42L)

        assertTrue(seen.isNotEmpty(), "来源必须被请求过")
        assertNull(seen.first().cursor, "旧 source_name 行的游标不得被挪用")
        assertEquals("LEGACY-C7", storedCheckpoints["EUROPE_PMC"]?.cursorValue, "旧行不得被改写，只作备份")
        assertTrue(
            storedCheckpoints.keys.any { it.startsWith("EUROPE_PMC:v2:") },
            "本次运行的检查点必须写在自己的 v2 key 上"
        )
    }

    @Test
    fun `v2 key holding a legacy raw cursor value is not adopted`() {
        // I-2: 无法解码的值一律按「无检查点」处理
        val svc = createService()
        val criteria = PaperSearchCriteria()
        val key = DiscoveryCheckpointCodec.sourceKey("EUROPE_PMC", criteria)
        installInMemoryCursorStore()
        storedCheckpoints[key] = DiscoverySourceCursor(id = 3L, sourceName = key, cursorValue = "C7")
        val seen = stubAndRecordRequests(europePmc, PaperSearchResult(emptyList(), null, 0))

        svc.discover(criteria, "TEST", 42L)

        assertTrue(seen.isNotEmpty(), "来源必须被请求过")
        assertNull(seen.first().cursor, "裸游标值不是 v2 envelope，不得作为检查点使用")
    }

    @Test
    fun `V-3 all attempted sources failing yields FAILED with non-zero source failures`() {
        val svc = createService()
        val orcid = Mockito.mock(OrcidDataSource::class.java)
        Mockito.doReturn(orcid).`when`(orcidProvider).getIfAvailable()
        DiscoveryMockHelper.stubOrcidSourceName(orcid)
        DiscoveryMockHelper.stubOrcidMaxRecordsPerRun(orcid, 25)
        Mockito.doThrow(ResourceAccessException("TLS handshake failed"))
            .`when`(orcid).searchOrcidPage(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())
        DiscoveryMockHelper.stubSearchPapersThrows(europePmc, ResourceAccessException("TLS handshake failed"))

        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L)

        assertEquals(2, result.stats.attemptedSources)
        assertEquals(2, result.stats.failedSources)
        assertEquals(2, result.stats.sourceFailures)
        assertEquals(2, result.taskFailureCount, "failure_count 增加终止性源错误数量")
        assertEquals("FAILED", result.taskFinalStatus)
    }

    @Test
    fun `V-3 one failed source plus one healthy source yields PARTIAL_SUCCESS`() {
        val svc = createService()
        DiscoveryMockHelper.stubSearchPapersThrows(europePmc, ResourceAccessException("TLS handshake failed"))

        val orcid = Mockito.mock(OrcidDataSource::class.java)
        Mockito.doReturn(orcid).`when`(orcidProvider).getIfAvailable()
        DiscoveryMockHelper.stubOrcidSourceName(orcid)
        Mockito.doCallRealMethod().`when`(orcid).orcidRecordToAuthorEmails((Mockito.any(OrcidDataSource.OrcidRecord::class.java) ?: OrcidDataSource.OrcidRecord("test", "A", "B", emptyList(), null, null)))
        DiscoveryMockHelper.stubOrcidMaxRecordsPerRun(orcid, 25)
        val records = (1..2).map {
            OrcidDataSource.OrcidRecord(
                orcidId = "0000-000$it", givenNames = "Test", familyNames = "$it",
                emails = listOf("test$it@example.com"), institutionName = "Univ", country = null
            )
        }
        stubOrcid(orcid, records)
        for (i in 1..2) {
            DiscoveryMockHelper.stubValidateEmail(emailValidationService, "test$i@example.com", EmailValidationResult(2, true))
        }
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        DiscoveryMockHelper.stubIndexToRaw(indexWriterService, true)
        DiscoveryMockHelper.stubEsCandidatePut(restTemplate, true)
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)

        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L)

        assertEquals(2, result.stats.attemptedSources)
        assertEquals(1, result.stats.failedSources)
        assertEquals(2, result.stats.indexed, "健康来源仍然产出专家")
        assertEquals("PARTIAL_SUCCESS", result.taskFinalStatus)
    }

    @Test
    fun `budget deferred stop keeps the entering cursor and is not a search failure`() {
        // c1 契约: 额度延期是配额停止原因，不是搜索失败，也不清空进度
        // c9：两个启用来源（EPMC + OpenAlex）各一页基础份额需要 ≥200 的 run 级目标。
        val svc = createService(
            ExpertDiscoveryProperties(
                enabled = true, maxPapersPerRun = 300, maxAuthorsPerRun = 2_000, includeRawScan = false
            )
        )
        val criteria = PaperSearchCriteria()
        stubStoredCheckpoint("OPENALEX", "C7", criteria)
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()
        Mockito.doReturn("OPENALEX").`when`(openAlex).sourceName
        Mockito.doReturn("FULLTEXT_XML").`when`(openAlex).emailExtractionMethod
        Mockito.doReturn(100).`when`(openAlex).maxPapersPerSource
        Mockito.doThrow(OpenAlexBudgetDeferredException(Instant.parse("2026-09-22T00:00:00Z")))
            .`when`(openAlex).searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())

        val (result, _) = runAndCapture(svc, criteria)

        val decoded = storedCheckpointFor("OPENALEX", criteria)
        assertEquals("C7", decoded.cursor, "额度延期必须保留进入该页的 cursor")
        assertFalse(decoded.exhausted, "额度延期绝不置 exhausted")
        assertEquals(0, result.stats.sourceFailures, "额度延期不计入 failure_count")
        assertEquals(1, result.stats.pendingSources)
        assertEquals("PARTIAL_SUCCESS", result.taskFinalStatus)
        assertEquals(DiscoveryStopReason.BUDGET_DEFERRED, result.stats.bySource["OPENALEX"]?.stopReason)
    }

    @Test
    fun `page with failed RAW persistence keeps the entering cursor for replay`() {
        // I-1: 未完成 RAW 持久化的页不得推进检查点
        val svc = createService(discoveryProperties.copy(openAlexSearchRecoveryDelays = emptyList()))
        val criteria = PaperSearchCriteria()
        stubStoredCheckpoint("EUROPE_PMC", "C1", criteria)
        val page = (1..2).map { paper("PMC$it", "Paper $it") }
        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(page, "C2", 4))
        DiscoveryMockHelper.stubExtractAuthorEmails(
            europePmc, listOf(verifiedAuthorEmail("rawfail@example.com", "A", "B", false, null, "0000-0009"))
        )
        DiscoveryMockHelper.stubValidateEmail(
            emailValidationService, "rawfail@example.com", EmailValidationResult(2, true)
        )
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)
        DiscoveryMockHelper.stubIndexToRaw(indexWriterService, false)

        val (result, _) = runAndCapture(svc, criteria)

        val decoded = storedCheckpointFor("EUROPE_PMC", criteria)
        assertEquals("C1", decoded.cursor, "页内 RAW 写入失败时不得把检查点推进到 nextCursor")
        assertFalse(decoded.exhausted)
        assertEquals(2, result.stats.rawWriteFailed)
        assertEquals(1, result.stats.pendingSources)
        assertEquals(DiscoveryStopReason.RAW_WRITE_INCOMPLETE, result.stats.bySource["EUROPE_PMC"]?.stopReason)
        // Explicitly disabled recovery must still retain the entering cursor.
        assertNull(result.stats.bySource["EUROPE_PMC"]?.retry)
    }

    @Test
    fun `batch numbers are globally unique and monotonic across sources`() {
        // c9：run 级目标必须覆盖两个来源的基础份额（各一页 = 200），否则启动校验会拒绝该配置。
        val props = ExpertDiscoveryProperties(
            enabled = true, maxPapersPerRun = 300, maxAuthorsPerRun = 200, includeRawScan = false
        )
        val svc = createService(props)

        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()
        Mockito.doReturn("OPENALEX").`when`(openAlex).sourceName
        Mockito.doReturn("FULLTEXT_XML").`when`(openAlex).emailExtractionMethod
        DiscoveryMockHelper.stubMaxPapersPerSource(openAlex, 500)

        val epmcP1 = paper("PMC1", "EPMC Paper 1")
        val epmcP2 = paper("PMC2", "EPMC Paper 2")
        DiscoveryMockHelper.stubSearchPapersSequence(europePmc,
            PaperSearchResult(listOf(epmcP1), "epmc-cursor", 2),
            PaperSearchResult(listOf(epmcP2), null, 2)
        )
        DiscoveryMockHelper.stubExtractAuthorEmailsEmpty(europePmc, "NO_EMAIL_IN_FULLTEXT")

        val oaPaper = PaperMetadata(
            pmcId = null, pmid = null, doi = "10.0/W1", title = "OA Paper", pubYear = 2024,
            journal = "Nature", authors = listOf(PaperAuthor("Jane", "Doe", "0000-0002", "MIT, US")),
            source = "OPENALEX"
        )
        Mockito.doReturn(PaperSearchResult(listOf(oaPaper), null, 1))
            .`when`(openAlex).searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())
        DiscoveryMockHelper.stubExtractAuthorEmailsEmpty(openAlex, "NO_PMC_ID")

        val captured = mutableListOf<TaskProgress>()
        DiscoveryMockHelper.captureProgressUpdates(progressStore, captured)

        svc.discover(PaperSearchCriteria(), "TEST", 42L, includeRawScan = false)

        val batchProgress = captured.filter { it.status == "RUNNING" && it.batchNumber > 0 }
        val batchNumbers = batchProgress.map { it.batchNumber }

        assertEquals(listOf(1, 2, 3), batchNumbers, "batchNumber must be globally continuous across sources")
        assertEquals(batchNumbers.size, batchNumbers.toSet().size, "batchNumber must be unique within execution")

        val epmcLogs = batchProgress.filter { it.details?.get("currentSource") == "EUROPE_PMC" }
        val openAlexLogs = batchProgress.filter { it.details?.get("currentSource") == "OPENALEX" }
        assertEquals(2, epmcLogs.size)
        assertEquals(1, openAlexLogs.size)
        assertTrue(epmcLogs.all { it.message?.contains("批次 1") == true || it.message?.contains("批次 2") == true })
        assertTrue(openAlexLogs.single().message?.contains("批次 1") == true)
    }

    @Test
    fun `parallel fetch produces same stats as serial run`() {
        fun runWithConcurrency(concurrency: Int): com.weibo.talentintroduction.discovery.domain.DiscoveryStats {
            setUp()
            val paperCount = 30
            val papers = (1..paperCount).map { paper("PMC$it", "Paper $it") }
            val props = ExpertDiscoveryProperties(
                enabled = true,
                maxPapersPerRun = paperCount,
                maxAuthorsPerRun = paperCount,
                includeRawScan = false,
                fetchConcurrency = concurrency
            )
            // c9：run 级目标必须覆盖本人来源的基础份额，因此本源上限同页大小取 paperCount。
            DiscoveryMockHelper.stubMaxPapersPerSource(europePmc, paperCount)
            val executor: Executor = if (concurrency <= 1) Executor { it.run() } else Executors.newFixedThreadPool(concurrency)
            val svc = createService(props, executor)

            DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(papers, null, paperCount.toLong()))
            val outcomes = papers.mapIndexed { index, _ ->
                if (index % 3 == 0) {
                    currentExtraction(emptyList(), "FULLTEXT_XML", "NO_EMAIL_IN_FULLTEXT")
                } else {
                    currentExtraction(
                        listOf(verifiedAuthorEmail("author$index@example.com", "A", "B$index", false, null, null)),
                        "FULLTEXT_XML",
                        null
                    )
                }
            }.toTypedArray()
            DiscoveryMockHelper.stubExtractAuthorEmailsSequence(europePmc, *outcomes)
            Mockito.doAnswer { invocation ->
                val email = invocation.arguments[0] as String
                EmailValidationResult(2, true)
            }.`when`(emailValidationService).validate(Mockito.anyString())
            DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
            DiscoveryMockHelper.stubEsCandidatePut(restTemplate, true)
            DiscoveryMockHelper.stubIndexToRaw(indexWriterService, true)
            DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)

            return svc.discover(PaperSearchCriteria(), "TEST", 42L, includeRawScan = false).stats
        }

        val serial = runWithConcurrency(1)
        val parallel = runWithConcurrency(4)

        assertEquals(serial.totalPapers, parallel.totalPapers)
        assertEquals(serial.indexed, parallel.indexed)
        assertEquals(serial.promoted, parallel.promoted)
        assertEquals(serial.filtered, parallel.filtered)
        assertEquals(serial.duplicates, parallel.duplicates)
        assertEquals(serial.emailRejected, parallel.emailRejected)
        assertEquals(serial.noEmailPapers, parallel.noEmailPapers)
        val serialSource = serial.bySource["EUROPE_PMC"]!!
        val parallelSource = parallel.bySource["EUROPE_PMC"]!!
        assertEquals(serialSource.emailsValid, parallelSource.emailsValid)
        assertEquals(serialSource.authorsExtracted, parallelSource.authorsExtracted)
        assertEquals(serialSource.fulltextAttempted, parallelSource.fulltextAttempted)
    }

    @Test
    fun `managed executor accepts batch larger than fetchConcurrency`() {
        val paperCount = 12
        val fetchConcurrency = 4
        val props = ExpertDiscoveryProperties(
            enabled = true,
            maxPapersPerRun = paperCount,
            maxAuthorsPerRun = paperCount,
            includeRawScan = false,
            fetchConcurrency = fetchConcurrency
        )
        val managedExecutor = DiscoveryExecutorConfig(props).discoveryFetchExecutor()
        val papers = (1..paperCount).map { paper("PMC$it", "Paper $it") }

        fun runDiscovery(executor: java.util.concurrent.Executor): com.weibo.talentintroduction.discovery.domain.DiscoveryStats {
            setUp()
            val svc = createService(props, executor)
            // c9：run 级目标必须覆盖本人来源的基础份额，因此本源上限同页大小取 paperCount。
            DiscoveryMockHelper.stubMaxPapersPerSource(europePmc, paperCount)
            DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(papers, null, paperCount.toLong()))
            val outcomes = papers.mapIndexed { index, _ ->
                if (index % 2 == 0) {
                    currentExtraction(emptyList(), "FULLTEXT_XML", "NO_EMAIL_IN_FULLTEXT")
                } else {
                    currentExtraction(
                        listOf(verifiedAuthorEmail("author$index@example.com", "A", "B$index", false, null, null)),
                        "FULLTEXT_XML",
                        null
                    )
                }
            }.toTypedArray()
            DiscoveryMockHelper.stubExtractAuthorEmailsSequence(europePmc, *outcomes)
            Mockito.doReturn(EmailValidationResult(2, true))
                .`when`(emailValidationService).validate(Mockito.anyString())
            DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
            DiscoveryMockHelper.stubEsCandidatePut(restTemplate, true)
            DiscoveryMockHelper.stubIndexToRaw(indexWriterService, true)
            DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)
            return svc.discover(PaperSearchCriteria(), "TEST", 42L, includeRawScan = false).stats
        }

        val serial = runDiscovery(Executor { it.run() })
        val managed = runDiscovery(managedExecutor)

        assertEquals(serial.totalPapers, managed.totalPapers)
        assertEquals(serial.indexed, managed.indexed)
        assertEquals(serial.promoted, managed.promoted)
        assertEquals(serial.noEmailPapers, managed.noEmailPapers)
    }

    @Test
    fun `parallel fetch respects maxPapersPerRun and only counts consumed papers`() {
        val batchSize = 5
        val maxPapers = 2
        val papers = (1..batchSize).map { paper("PMC$it", "Paper $it") }
        val props = ExpertDiscoveryProperties(
            enabled = true,
            maxPapersPerRun = maxPapers,
            maxAuthorsPerRun = 100,
            includeRawScan = false,
            fetchConcurrency = 4
        )
        val managedExecutor = DiscoveryExecutorConfig(props).discoveryFetchExecutor()

        fun runDiscovery(executor: Executor): com.weibo.talentintroduction.discovery.domain.DiscoveryStats {
            setUp()
            val svc = createService(props, executor)
            // c9：全局上限 2 必须覆盖本人来源的基础份额，故本源上限同为 2（页内 5 篇只消费 2 篇）。
            DiscoveryMockHelper.stubMaxPapersPerSource(europePmc, maxPapers)
            DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(papers, null, batchSize.toLong()))
            DiscoveryMockHelper.stubExtractAuthorEmailsEmpty(europePmc, "NO_EMAIL_IN_FULLTEXT")
            return svc.discover(PaperSearchCriteria(), "TEST", 42L, includeRawScan = false).stats
        }

        val serial = runDiscovery(Executor { it.run() })
        val parallel = runDiscovery(managedExecutor)
        val serialSource = serial.bySource["EUROPE_PMC"]!!
        val parallelSource = parallel.bySource["EUROPE_PMC"]!!

        assertEquals(maxPapers, serial.totalPapers)
        assertEquals(serial.totalPapers, parallel.totalPapers)
        assertEquals(serial.indexed, parallel.indexed)
        assertEquals(maxPapers, serialSource.papersSearched)
        assertEquals(serialSource.papersSearched, parallelSource.papersSearched)
        assertEquals(maxPapers, serialSource.fulltextAttempted)
        assertEquals(serialSource.fulltextAttempted, parallelSource.fulltextAttempted)
    }

    @Test
    fun `parallel fetch stops at maxAuthorsPerRun without counting unconsumed papers`() {
        val batchSize = 4
        val maxAuthors = 2
        val papers = (1..batchSize).map { paper("PMC$it", "Paper $it") }
        val props = ExpertDiscoveryProperties(
            enabled = true,
            maxPapersPerRun = 100,
            maxAuthorsPerRun = maxAuthors,
            includeRawScan = false,
            fetchConcurrency = 4
        )
        val managedExecutor = DiscoveryExecutorConfig(props).discoveryFetchExecutor()

        fun runDiscovery(executor: Executor): com.weibo.talentintroduction.discovery.domain.DiscoveryStats {
            setUp()
            val svc = createService(props, executor)
            DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(papers, null, batchSize.toLong()))
            val outcomes = papers.mapIndexed { index, _ ->
                currentExtraction(
                    listOf(verifiedAuthorEmail("author$index@example.com", "A", "B$index", false, null, null)),
                    "FULLTEXT_XML",
                    null
                )
            }.toTypedArray()
            DiscoveryMockHelper.stubExtractAuthorEmailsSequence(europePmc, *outcomes)
            for (index in 0 until batchSize) {
                DiscoveryMockHelper.stubValidateEmail(
                    emailValidationService,
                    "author$index@example.com",
                    EmailValidationResult(2, true)
                )
            }
            DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
            DiscoveryMockHelper.stubIndexToRaw(indexWriterService, true)
            DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)
            DiscoveryMockHelper.stubEsCandidatePut(restTemplate, true)
            return svc.discover(PaperSearchCriteria(), "TEST", 42L, includeRawScan = false).stats
        }

        val serial = runDiscovery(Executor { it.run() })
        val parallel = runDiscovery(managedExecutor)
        val serialSource = serial.bySource["EUROPE_PMC"]!!
        val parallelSource = parallel.bySource["EUROPE_PMC"]!!

        assertEquals(maxAuthors, serial.indexed)
        assertEquals(serial.indexed, parallel.indexed)
        assertEquals(maxAuthors, serialSource.papersSearched)
        assertEquals(serialSource.papersSearched, parallelSource.papersSearched)
        assertEquals(maxAuthors, serialSource.fulltextAttempted)
        assertEquals(serialSource.fulltextAttempted, parallelSource.fulltextAttempted)
        assertTrue(serialSource.papersSearched < batchSize)
    }

    // ---------------- c4: CORE offset 分页与 ORCID 原始记录翻页 ----------------

    private fun c4Props() = ExpertDiscoveryProperties(
        enabled = true, maxPapersPerRun = 1_000, maxAuthorsPerRun = 1_000
    )

    @Test
    fun `CORE resumes from the persisted shard offset instead of restarting at page one`() {
        // V-1：跨运行续 offset。改动前 CORE 的 scrollId 不持久化，每次运行都从首批重来。
        val criteria = PaperSearchCriteria(
            pageSize = 100, publicationYearFrom = 2020, publicationYearTo = 2026,
            subjectScope = SubjectScopeCatalog.RND_TARGET, sources = listOf("CORE")
        )
        stubStoredCheckpoint("CORE", "0|2020|100", criteria)
        val core = StubCore(coreWorksBody(rawCount = 100, totalHits = 5_000), maxPapersPerSource = 100)
        Mockito.doReturn(core.source).`when`(coreProvider).getIfAvailable()

        val (result, saved) = runAndCapture(createService(c4Props()), criteria)

        assertEquals(1, core.requests.size, "本源限额用尽即停，只应发出进入该页的一次请求")
        assertEquals(100, core.requests.single()["offset"], "续跑必须从检查点 offset=100 开始，不能再发 offset=0")
        val checkpoint = decodedCheckpoint(savedCheckpoints(saved, "CORE").last())
        assertEquals("0|2020|200", checkpoint.cursor, "页满按原始返回条数推进并落盘")
        assertEquals(CheckpointState.ACTIVE, checkpoint.state)
        assertEquals(100, result.stats.bySource["CORE"]?.papersSearched)
    }

    @Test
    fun `CORE records WINDOW_LIMIT and rotates the shard at the vendor offset window`() {
        // V-1/I-4：到 9000 记录窗口限制 —— 该分片停止、切下一分片、WINDOW_LIMIT 落进来源明细，
        // 既不冒充穷尽也不继续递增 offset。
        val criteria = PaperSearchCriteria(
            pageSize = 100, publicationYearFrom = 2020, publicationYearTo = 2021,
            subjectScope = SubjectScopeCatalog.RND_TARGET, sources = listOf("CORE")
        )
        stubStoredCheckpoint("CORE", "0|2020|9000", criteria)
        val core = StubCore(coreWorksBody(rawCount = 100, totalHits = 500_000), maxPapersPerSource = 100)
        Mockito.doReturn(core.source).`when`(coreProvider).getIfAvailable()

        val (result, saved) = runAndCapture(createService(c4Props()), criteria)

        assertEquals(1, core.requests.size, "分片到界后不得再对该分片发请求")
        assertEquals(9000, core.requests.single()["offset"])
        val checkpoint = decodedCheckpoint(savedCheckpoints(saved, "CORE").last())
        assertEquals("0|2021|0", checkpoint.cursor, "窗口分片停止后游标切到下一分片")
        assertEquals(CheckpointState.ACTIVE, checkpoint.state)

        val coreStats = result.stats.bySource["CORE"]
        assertEquals(1, coreStats?.failureReasons?.get(DiscoveryStopReason.WINDOW_LIMIT),
            "WINDOW_LIMIT 必须以来源明细形式记录")
        assertEquals(DiscoveryStopReason.SOURCE_LIMIT, coreStats?.stopReason)
        assertTrue(coreStats?.pendingWork == true, "窗口分片已切走，仍有可续跑工作，不能标记为已穷尽")
    }

    @Test
    fun `CORE sends the catalogue topics with explicit parentheses and keeps operator keywords`() {
        // V-3/I-3：默认研发范围下发的主题词带显式括号 OR；人工关键词不被覆盖。
        val criteria = PaperSearchCriteria(
            pageSize = 100, subjectScope = SubjectScopeCatalog.RND_TARGET, sources = listOf("CORE")
        )
        val core = StubCore(coreWorksBody(rawCount = 1, totalHits = 1), maxPapersPerSource = 100)
        Mockito.doReturn(core.source).`when`(coreProvider).getIfAvailable()

        runAndCapture(createService(c4Props()), criteria)

        assertEquals(
            "(engineering OR materials OR computer science OR chemical OR energy OR physics) AND yearPublished=2020",
            core.requests.first()["q"]
        )
        assertTrue(core.requests.all { (it["q"] as String).contains("engineering OR materials") },
            "每个年份分片都必须带同一组显式括号 OR 主题词")

        val manualCriteria = criteria.copy(keywords = listOf("perovskite solar cell"))
        val manualCore = StubCore(coreWorksBody(rawCount = 1, totalHits = 1), maxPapersPerSource = 100)
        Mockito.doReturn(manualCore.source).`when`(coreProvider).getIfAvailable()

        runAndCapture(createService(c4Props()), manualCriteria)

        assertEquals("(perovskite solar cell) AND yearPublished=2020", manualCore.requests.first()["q"])
    }

    @Test
    fun `CORE query shards per year use independent checkpoints`() {
        // V-1：查询年份变更用独立检查点，互不覆盖。
        val criteria2020 = PaperSearchCriteria(
            pageSize = 100, publicationYearFrom = 2020, publicationYearTo = 2020,
            subjectScope = SubjectScopeCatalog.RND_TARGET, sources = listOf("CORE")
        )
        val criteria2021 = criteria2020.copy(publicationYearFrom = 2021, publicationYearTo = 2021)
        installInMemoryCursorStore()
        val core = StubCore(
            coreWorksBody(rawCount = 100, totalHits = 5_000),
            coreWorksBody(rawCount = 100, totalHits = 5_000),
            maxPapersPerSource = 100
        )
        Mockito.doReturn(core.source).`when`(coreProvider).getIfAvailable()

        val svc = createService(c4Props())
        svc.discover(criteria2020, "TEST", 42L)
        svc.discover(criteria2021, "TEST", 42L)

        assertEquals("0|2020|100", storedCheckpointFor("CORE", criteria2020).cursor)
        assertEquals("0|2021|100", storedCheckpointFor("CORE", criteria2021).cursor,
            "另一年份的检查点必须写在独立 key 上")
        assertNotEquals(
            DiscoveryCheckpointCodec.sourceKey("CORE", criteria2020),
            DiscoveryCheckpointCodec.sourceKey("CORE", criteria2021)
        )
        assertEquals("2020", (core.requests[0]["q"] as String).substringAfter("yearPublished="))
        assertEquals("2021", (core.requests[1]["q"] as String).substringAfter("yearPublished="))
    }

    @Test
    @ExtendWith(OutputCaptureExtension::class)
    fun `ORCID pages past a whole page without public emails and still acquires the next page expert`(output: CapturedOutput) {
        // V-2/I-2：首页 100 条无公开邮箱、次页 1 条有公开邮箱 —— 必须覆盖两页并最终收录 1 人。
        val criteria = PaperSearchCriteria(
            pageSize = 100, subjectScope = SubjectScopeCatalog.RND_TARGET, sources = listOf("ORCID")
        )
        val template = Mockito.mock(RestTemplate::class.java)
        val urls = mutableListOf<String>()
        Mockito.doAnswer { invocation ->
            val url = invocation.getArgument<URI>(0).toASCIIString()
            urls.add(url)
            objectMapper.readTree(
                when {
                    url.contains("start=0") && urlQuery(url) == "keyword:\"engineering\"" -> orcidPageBody(rawCount = 100)
                    url.contains("start=100") -> orcidPageBody(rawCount = 1, publicEmail = "found@ox.ac.uk")
                    else -> """{"expanded-result": []}"""
                }
            )
        }.`when`(template).getForObject(
            Mockito.any(URI::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
        Mockito.doReturn(OrcidDataSource(template, OrcidProperties(enabled = true, requestDelayMs = 0)))
            .`when`(orcidProvider).getIfAvailable()

        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "found@ox.ac.uk", EmailValidationResult(2, true))
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        DiscoveryMockHelper.stubIndexToRaw(indexWriterService, true)
        DiscoveryMockHelper.stubEsCandidatePut(restTemplate, true)
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)

        val (result, saved) = runAndCapture(createService(c4Props()), criteria)

        assertEquals(1, result.stats.bySource["ORCID"]?.indexed, "次页的 1 位专家必须被收录")
        assertTrue(output.out.contains("[ORCID] 完成:") && output.out.contains("过滤（含身份未确认） 0, 过滤原因 {}"))
        assertFalse(output.out.contains("资格淘汰"))
        assertEquals(1, result.stats.bySource["ORCID"]?.papersSearched)
        assertEquals(listOf("0", "100"), urls.take(2).map { urlStart(it) },
            "整页无公开邮箱后 offset 必须继续前进到 100")
        assertEquals("keyword:\"engineering\"", urlQuery(urls[0]))
        assertEquals("keyword:\"engineering\"", urlQuery(urls[1]))
        assertEquals(
            listOf("keyword:\"materials\"", "keyword:\"computer science\"", "keyword:\"chemical\"",
                "keyword:\"energy\"", "keyword:\"physics\""),
            urls.drop(2).map { urlQuery(it) },
            "主题分片用尽后必须切到下一个主题分片（而非停在原地）"
        )
        assertTrue(urls.drop(2).all { urlStart(it) == "0" }, "每个新分片都从 offset=0 开始")
        assertEquals(urls.size, result.stats.bySource["ORCID"]?.apiRequests)
        assertEquals(CheckpointState.EXHAUSTED, decodedCheckpoint(savedCheckpoints(saved, "ORCID").last()).state,
            "全部分片遍历完才判穷尽，下一个扫描周期可重开")
    }

    @Test
    fun `ORCID skips without a request when no keyword and no scope seed exist`() {
        // V-2：空关键词 + 无 scope = 明确跳过（不发请求），不谎报失败。
        val criteria = PaperSearchCriteria(pageSize = 100, sources = listOf("ORCID"))
        val template = Mockito.mock(RestTemplate::class.java)
        Mockito.doReturn(OrcidDataSource(template, OrcidProperties(enabled = true, requestDelayMs = 0)))
            .`when`(orcidProvider).getIfAvailable()

        val result = createService(c4Props()).discover(criteria, "TEST", 42L)

        Mockito.verify(template, Mockito.never())
            .getForObject(Mockito.anyString(), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        assertEquals(0, result.stats.bySource["ORCID"]?.papersSearched)
        assertEquals(0, result.stats.sourceFailures, "跳过不是失败")
    }

    @Test
    fun `ORCID discovery writes the single institution and never invents employment or country (I-1 I-2)`() {
        val (_, raw, candidate) = discoverOrcidAndCapture(listOf("Test University"), "solo@univ.edu")

        // I-1：恰一家机构才写入展示机构。
        assertEquals("Test University", raw["institution"], "唯一机构必须原样写入 RAW")
        // I-2：机构名只表达来源关联，既不是当前任职也不是国籍证据。
        assertNull(raw["employment"], "ORCID 机构名不得写成当前任职")
        assertNull(raw["country"], "ORCID 记录不得推断国籍")
        assertEquals("ORCID", raw["dataSource"])
        assertEquals("ORCID_PUBLIC", raw["emailSource"])

        // 身份绑定不变：主键仍由邮箱生成，ORCID 只作 externalIds 子键，姓名/邮箱原样透传。
        assertEquals(ExpertIdGenerator.generate(null, "solo@univ.edu"), raw["orcidId"])
        assertEquals("0000-0001-0001", (raw["externalIds"] as Map<*, *>)["orcid"])
        assertEquals("Test", raw["givenNames"])
        assertEquals("Expert1", raw["familyNames"])
        assertEquals("solo@univ.edu", raw["email"])
        val proof = raw["identityVerification"] as com.weibo.talentintroduction.expert.domain.IdentityVerification
        assertEquals("VERIFIED", proof.status)
        assertEquals("ORCID_RECORD_SHA256", proof.source)
        assertEquals("0000-0001-0001", proof.orcid)
        assertEquals("solo@univ.edu", proof.email)

        // 候选层与 RAW 同值：晋升只复制，不得再引入任职/国家。
        assertEquals(raw["institution"], candidate["institution"])
        assertNull(candidate["employment"])
        assertNull(candidate["country"])
        assertEquals(raw["identityVerification"], candidate["identityVerification"])
    }

    @Test
    fun `ORCID discovery writes no institution when the record lists two different institutions (I-1 I-2)`() {
        val (_, raw, candidate) = discoverOrcidAndCapture(
            listOf("Seoul National University", "Korea University"), "multi@univ.edu")

        assertNull(raw["institution"], "两个不同机构时不得任选第一家当主机构")
        assertNull(raw["employment"])
        assertNull(raw["country"])

        // 机构为空不影响身份绑定：主键、ORCID 子键、姓名、邮箱照旧。
        assertEquals(ExpertIdGenerator.generate(null, "multi@univ.edu"), raw["orcidId"])
        assertEquals("0000-0001-0001", (raw["externalIds"] as Map<*, *>)["orcid"])
        assertEquals("Test", raw["givenNames"])
        assertEquals("multi@univ.edu", raw["email"])
        val proof = raw["identityVerification"] as com.weibo.talentintroduction.expert.domain.IdentityVerification
        assertEquals("VERIFIED", proof.status)
        assertEquals("0000-0001-0001", proof.orcid)

        assertNull(candidate["institution"], "候选层同样不得回填来源机构")
        assertNull(candidate["employment"])
        assertNull(candidate["country"])
    }

    // ---------------- c6: 定向补全与三层结果契约 ----------------

    private fun c6Expert(orcidId: String, esDocId: String? = null, externalIds: String? = null) =
        com.weibo.talentintroduction.expert.domain.ExpertProfile(
            esDocId = esDocId, orcidId = orcidId, email = "e@example.com",
            givenNames = "Test", familyNames = "User",
            country = "US", keyword = null, employment = null, externalIds = externalIds
        )

    /** 让某一层的 HEAD 返回 200（其余层继续沿用 setUp 的 404）。 */
    private fun stubLayerExists(indexName: String) {
        Mockito.doReturn(ResponseEntity.ok<Void>(null))
            .`when`(restTemplate).exchange(
                Mockito.contains("$indexName/_doc/"), Mockito.eq(HttpMethod.HEAD), Mockito.any(),
                Mockito.eq(Void::class.java)
            )
    }

    /** 只有 RAW 层存在：CANDIDATE/APPLICATION 的 HEAD 由 setUp 里的 stubEsHeadNotFound 保持 404。 */
    private fun stubRawLayerOnly() = stubLayerExists("orcid_info")

    private fun captureAcademicUpdateBody(): Map<*, *> {
        @Suppress("UNCHECKED_CAST")
        val entityCaptor = ArgumentCaptor.forClass(HttpEntity::class.java) as ArgumentCaptor<HttpEntity<*>>
        Mockito.verify(restTemplate, Mockito.atLeastOnce()).exchange(
            Mockito.contains("/_update/"), Mockito.eq(HttpMethod.POST), entityCaptor.capture(),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
        return (entityCaptor.value.body as Map<*, *>)["doc"] as Map<*, *>
    }

    @Test
    fun `discovered enrichment identity conflict noop remains failed without upsert or identity writes`() {
        val svc = createService()
        val profile = c6Expert("0000-CONFLICT", esDocId = "DOC-CONFLICT").copy(tags = listOf("discovered"))
        listOf("orcid_info", "orcid_info_candidate", "orcid_info_application").forEach(::stubLayerExists)
        Mockito.doReturn(ResponseEntity.ok(objectMapper.readTree("""{"result":"noop"}""")) as ResponseEntity<*>)
            .`when`(restTemplate).exchange(
                Mockito.anyString(), Mockito.eq(HttpMethod.POST), Mockito.any(),
                Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )

        val result = org.springframework.test.util.ReflectionTestUtils.invokeMethod<LayerUpdateResult>(
            svc, "updateExpertAcademicFields", profile, AuthorEnrichment(24, null, null)
        )!!

        assertEquals(LayerUpdateStatus.FAILED, result.raw)
        assertEquals(LayerUpdateStatus.FAILED, result.candidate)
        assertEquals(LayerUpdateStatus.FAILED, result.application)
        val updates = Mockito.mockingDetails(restTemplate).invocations.filter {
            it.method.name == "exchange" && (it.arguments[0] as? String)?.contains("/_update/") == true
        }
        assertEquals(3, updates.size)
        updates.forEach {
            val body = (it.arguments[2] as HttpEntity<*>).body as Map<*, *>
            assertFalse(body.containsKey("upsert"))
            val script = body["script"] as Map<*, *>
            assertTrue(script["source"].toString().contains("ctx.op = 'none'"))
            val params = script["params"] as Map<*, *>
            assertEquals(profile.email, params["email"])
            val doc = params["doc"] as Map<*, *>
            assertTrue((doc["expertClassification"] as com.fasterxml.jackson.databind.JsonNode).path("classifiedAt").isTextual)
            for (key in listOf("identityVerification", "email", "givenNames", "familyNames", "externalIds")) {
                assertFalse(doc.containsKey(key))
            }
        }
        Mockito.verify(restTemplate, Mockito.never()).exchange(
            Mockito.anyString(), Mockito.eq(HttpMethod.PUT), Mockito.any(),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
    }

    @Test
    fun `enrichProfiles prefers the trusted author id and keys results by the real esDocId (I-1)`() {
        val svc = createService()
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()

        // 作者 ID 与 ORCID 同时存在：只用作者 ID；EMAIL-* 主键既不是 ORCID 也不发查询。
        val authorIdExpert = c6Expert(
            "0000-0001", esDocId = "DOC-A",
            externalIds = """{"openAlexAuthorId":"https://openalex.org/A5023888391","orcid":"0000-0001"}"""
        )
        val orcidOnlyExpert = c6Expert("0000-0002", esDocId = "DOC-B")
        val noIdentityExpert = c6Expert("EMAIL-noid", esDocId = "DOC-C")
        val enrichment = AuthorEnrichment(hIndex = 10, citationCount = 100, worksCount = 5)

        Mockito.doReturn(mapOf("A5023888391" to EnrichmentOutcome.Success(enrichment)))
            .`when`(openAlex).batchEnrichByAuthorIds(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
        Mockito.doReturn(mapOf("0000-0002" to EnrichmentOutcome.Success(enrichment)))
            .`when`(openAlex).batchEnrichByOrcids(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
        stubRawLayerOnly()
        stubAcademicUpdateOk()

        val outcomes = svc.enrichProfiles(listOf(authorIdExpert, orcidOnlyExpert, noIdentityExpert))

        assertEquals(setOf("DOC-A", "DOC-B", "DOC-C"), outcomes.keys, "结果必须以真实 esDocId 为键")
        assertInstanceOf(ProfileEnrichmentOutcome.Success::class.java, outcomes["DOC-A"])
        assertInstanceOf(ProfileEnrichmentOutcome.Success::class.java, outcomes["DOC-B"])
        assertEquals(ProfileEnrichmentOutcome.NoId, outcomes["DOC-C"], "无可靠身份 = NO_ID")

        Mockito.verify(openAlex)
            .batchEnrichByAuthorIds(eqValue(listOf("A5023888391")), eqValue(RequestKind.HISTORY_ENRICHMENT))
        Mockito.verify(openAlex)
            .batchEnrichByOrcids(eqValue(listOf("0000-0002")), eqValue(RequestKind.HISTORY_ENRICHMENT))
        Mockito.verify(openAlex, Mockito.never())
            .batchEnrichByOrcids(eqValue(listOf("EMAIL-noid")), eqValue(RequestKind.HISTORY_ENRICHMENT))
        Mockito.verify(openAlex, Mockito.never())
            .batchEnrichByAuthorIds(eqValue(listOf("0000-0001")), eqValue(RequestKind.HISTORY_ENRICHMENT))
    }

    // ──── 02（I-1/I-2/I-3）：同一 ORCID 多作者必须身份歧义，且不写学术事实 ──────────

    /** 真实摘录构造的碰撞响应（`orcid-collision-20260929.json`）；非列表查询一律视为违约并立即失败。 */
    private fun stubCollisionResponse(): OpenAlexDataSource {
        val fixture = objectMapper.readTree(
            javaClass.classLoader.getResource("discovery/orcid-collision-20260929.json")!!.readText()
        )
        Mockito.`when`(
            restTemplate.exchange(
                Mockito.anyString(), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java),
                Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenAnswer { invocation ->
            val url = invocation.arguments[0] as String
            check(url.contains("/authors?filter=orcid:")) { "身份歧义不得再请求作者详情或标题：$url" }
            ResponseEntity.ok(fixture.path("collisionResponse"))
        }
        val source = OpenAlexDataSource(
            restTemplate, openAlexProperties.copy(fetchWorksEnabled = true, requestDelayMs = 0),
            europePmc, Mockito.mock(PdfEmailExtractor::class.java), Mockito.mock(UnpaywallClient::class.java)
        )
        Mockito.doReturn(source).`when`(openAlexProvider).getIfAvailable()
        return source
    }

    /** 真实场景里的「同一 ORCID 的两个邮箱档案」：两个 ES 文档共享一个 ORCID。 */
    private fun collidingOrcidArchive(docId: String) =
        c6Expert("0000-0002-2132-1327", esDocId = docId).copy(email = "$docId@example.com")

    @Test
    fun `two archives sharing a colliding ORCID skip every academic write, revalidation and title request (I-1 I-3)`() {
        val svc = createService(openAlexProps = openAlexProperties.copy(fetchWorksEnabled = true, requestDelayMs = 0))
        stubCollisionResponse()

        val outcomes = svc.enrichProfiles(
            listOf(collidingOrcidArchive("DOC-A"), collidingOrcidArchive("DOC-B"))
        )

        assertEquals(setOf("DOC-A", "DOC-B"), outcomes.keys)
        assertTrue(
            outcomes.values.all { it === ProfileEnrichmentOutcome.AmbiguousIdentity },
            "两个档案都必须判身份歧义：$outcomes"
        )
        // P-1：歧义必须在学术写入/再核验/标题请求之前被拒绝。
        Mockito.verify(restTemplate, Mockito.never()).exchange(
            Mockito.contains("/_update/"), Mockito.eq(HttpMethod.POST), Mockito.any(),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
        Mockito.verify(restTemplate, Mockito.never()).exchange(
            Mockito.contains("/works?"), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
        Mockito.verify(restTemplate, Mockito.never()).exchange(
            Mockito.contains("/authors/A"), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
        Mockito.verify(revalidationService, Mockito.never()).revalidateDiscovery(Mockito.anyString())
        Mockito.verify(revalidationService, Mockito.never()).revalidateEnrichedRaw(Mockito.anyString())
        // 同一 ORCID 的两个档案共享一次判定（去重后的一个身份），仍不产生第二套请求。
        Mockito.verify(restTemplate, Mockito.times(1)).exchange(
            Mockito.contains("/authors?filter=orcid:0000-0002-2132-1327&per_page=200"),
            Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
    }

    @Test
    fun `manual backfill records AUTHOR_IDENTITY_AMBIGUOUS without touching academic fields (I-3)`() {
        val svc = createService(openAlexProps = openAlexProperties.copy(requestDelayMs = 0))
        stubCollisionResponse()
        ScrollExpertsMockHelper.stubSearchAfterExpertsFiltered(
            expertSearchService, listOf(listOf(collidingOrcidArchive("DOC-A")))
        )
        ScrollExpertsMockHelper.stubCountExperts(expertSearchService, 1L, 1L)

        val result = svc.enrichExistingExperts()

        assertEquals(0, result.enriched, "身份歧义绝不能计成补全成功")
        assertEquals(1, result.failed)
        assertEquals(1, result.failureReasons["AUTHOR_IDENTITY_AMBIGUOUS"])
        assertFalse(result.failureReasons.containsKey("ORCID_NOT_IN_OPENALEX"), "有多个作者不等于查无此人")
        Mockito.verify(restTemplate, Mockito.never()).exchange(
            Mockito.contains("/_update/"), Mockito.eq(HttpMethod.POST), Mockito.any(),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
    }

    @Test
    fun `discovery enrichment never treats the old business key or unverified external ids as identity`() {
        val svc = createService()
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()
        val expert = c6Expert("0000-0002-1825-0097", esDocId = "OLD-DOC",
            externalIds = """{"openAlexAuthorId":"A5023888391"}""").copy(emailSource = "PAPER_FULLTEXT")

        assertEquals(ProfileEnrichmentOutcome.NoId, svc.enrichProfiles(listOf(expert))["OLD-DOC"])
        Mockito.verify(openAlex, Mockito.never()).batchEnrichByAuthorIds(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
        Mockito.verify(openAlex, Mockito.never()).batchEnrichByOrcids(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
    }

    @Test
    fun `verified discovery enrichment uses proof author id and binds the update to the same identity`() {
        val svc = createService()
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()
        val proof = DiscoveryIdentity.verified("e@example.com", "Test", "User",
            "JATS_SHA256:" + "a".repeat(64), null, "A5023888391")
        val expert = c6Expert("0000-0002-1825-0097", esDocId = "OLD-DOC",
            externalIds = """{"openAlexAuthorId":"A9999999999"}""")
            .copy(emailSource = "PAPER_FULLTEXT", identityVerification = proof)
        Mockito.doReturn(mapOf("A5023888391" to EnrichmentOutcome.Success(AuthorEnrichment(hIndex = 10, citationCount = 100, worksCount = 5))))
            .`when`(openAlex).batchEnrichByAuthorIds(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
        stubRawLayerOnly()
        stubAcademicUpdateOk()
        Mockito.doReturn(PromotionOutcome.Rejected(listOf("RND_SCOPE_UNCONFIRMED")))
            .`when`(revalidationService).revalidateDiscovery("OLD-DOC")

        assertInstanceOf(ProfileEnrichmentOutcome.Success::class.java, svc.enrichProfiles(listOf(expert))["OLD-DOC"])
        Mockito.verify(openAlex).batchEnrichByAuthorIds(eqValue(listOf("A5023888391")), eqValue(RequestKind.HISTORY_ENRICHMENT))
        Mockito.verify(openAlex, Mockito.never()).batchEnrichByOrcids(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
        val captor = ArgumentCaptor.forClass(HttpEntity::class.java)
        Mockito.verify(restTemplate).exchange(Mockito.contains("/_update/OLD-DOC"), Mockito.eq(HttpMethod.POST),
            captor.capture(), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        val body = captor.value.body as Map<*, *>
        assertFalse(body.containsKey("upsert"))
        val script = body["script"] as Map<*, *>
        val params = script["params"] as Map<*, *>
        assertEquals(proof, params["identity"])
        assertEquals(mapOf("openAlexAuthorId" to "A9999999999"), params["externalIds"])
        assertTrue(script["source"].toString().contains("ctx.op = 'none'"))
    }

    @Test
    fun `09c one trusted ORCID updates both emails across existing layers and preserves prior field on null`() {
        val svc = createService()
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()
        val orcid = "0000-0002-1240-1405"
        val emails = listOf("first@example.com", "second@example.com")
        val profiles = emails.mapIndexed { index, email ->
            c6Expert(orcid, esDocId = "DOC-${index + 1}").copy(
                email = email, emailSource = "ORCID_PUBLIC",
                identityVerification = DiscoveryIdentity.verified(email, "Test", "User",
                    "ORCID_RECORD_SHA256:" + "a".repeat(64), orcid, null),
                researchFieldIds = listOf("31"))
        }
        val fact = AuthorEnrichment(hIndex = 20, citationCount = 30, worksCount = 40,
            researchFieldIds = listOf("17", "22"))
        Mockito.doReturn(mapOf(orcid to EnrichmentOutcome.Success(fact)))
            .`when`(openAlex).batchEnrichByOrcids(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
        listOf("orcid_info", "orcid_info_candidate", "orcid_info_application").forEach(::stubLayerExists)
        stubAcademicUpdateOk()
        Mockito.doReturn(PromotionOutcome.AlreadyPresent).`when`(revalidationService).revalidateDiscovery("DOC-1")
        Mockito.doReturn(PromotionOutcome.AlreadyPresent).`when`(revalidationService).revalidateDiscovery("DOC-2")

        val results = svc.enrichProfiles(profiles)
        assertEquals(setOf("DOC-1", "DOC-2"), results.keys)
        val layerEvidence = results.mapValues { (_, value) ->
            val layers = (value as ProfileEnrichmentOutcome.Success).layers
            assertEquals(LayerUpdateStatus.UPDATED, layers.raw)
            assertEquals(LayerUpdateStatus.UPDATED, layers.candidate)
            assertEquals(LayerUpdateStatus.UPDATED, layers.application)
            listOf(layers.raw.name, layers.candidate.name, layers.application.name)
        }
        Mockito.verify(openAlex, Mockito.times(1)).batchEnrichByOrcids(
            eqValue(listOf(orcid)), eqValue(RequestKind.HISTORY_ENRICHMENT))
        Mockito.verify(openAlex, Mockito.never()).batchEnrichByAuthorIds(
            Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
        val updates = Mockito.mockingDetails(restTemplate).invocations.filter {
            it.method.name == "exchange" && (it.arguments[0] as? String)?.contains("/_update/") == true
        }
        assertEquals(6, updates.size)
        updates.forEach { invocation ->
            val body = (invocation.arguments[2] as HttpEntity<*>).body as Map<*, *>
            assertFalse(body.containsKey("upsert"))
            val script = body["script"] as Map<*, *>
            assertTrue(script["source"].toString().contains("ctx.op = 'none'"))
            val params = script["params"] as Map<*, *>
            val id = (invocation.arguments[0] as String).substringAfterLast('/')
            val original = profiles.single { it.esDocId == id }
            assertEquals(original.identityVerification, params["identity"])
            assertEquals(original.email, params["email"])
            assertEquals(original.givenNames, params["given"])
            assertEquals(original.familyNames, params["family"])
            val doc = params["doc"] as Map<*, *>
            assertEquals(listOf("17", "22"), doc["researchFieldIds"])
            assertEquals(ExpertClassificationService.VERSION,
                (doc["expertClassification"] as com.fasterxml.jackson.databind.JsonNode).path("version").asText())
            for (identityKey in listOf("email", "givenNames", "familyNames", "externalIds", "identityVerification")) {
                assertFalse(doc.containsKey(identityKey))
            }
        }
        Mockito.doReturn(mapOf(orcid to EnrichmentOutcome.Success(AuthorEnrichment(null, null, null))))
            .`when`(openAlex).batchEnrichByOrcids(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
        val nullResult = svc.enrichProfiles(listOf(profiles.first()))
        assertInstanceOf(ProfileEnrichmentOutcome.Success::class.java, nullResult["DOC-1"])
        val lastBody = (Mockito.mockingDetails(restTemplate).invocations.last {
            it.method.name == "exchange" && (it.arguments[0] as? String)?.contains("/_update/") == true
        }.arguments[2] as HttpEntity<*>).body as Map<*, *>
        val nullDoc = ((lastBody["script"] as Map<*, *>)["params"] as Map<*, *>)["doc"] as Map<*, *>
        assertFalse(nullDoc.containsKey("researchFieldIds"))
        assertEquals(ExpertClassificationService.VERSION,
            (nullDoc["expertClassification"] as com.fasterxml.jackson.databind.JsonNode).path("version").asText())
        val output = Paths.get("target/discovery-plan-acceptance/09c-layers.json")
        Files.createDirectories(output.parent)
        objectMapper.writerWithDefaultPrettyPrinter().writeValue(output.toFile(), mapOf(
            "source" to "constructed", "lookupIdentity" to orcid,
            "authorLookupRequests" to 1, "documents" to layerEvidence,
            "threeLayerUpdateCount" to updates.size, "identityCas" to true,
            "nullOmitted" to true, "nullRetainedPriorFieldIds" to profiles.first().researchFieldIds))
    }

    @Test
    fun `PDF source ownership author ID reaches academic lookup with bound audit`() {
        val svc = createService()
        val parsed = extractOwnershipContent(ownershipPdf("Test User: opaque@uni.edu"),
            org.springframework.http.MediaType.APPLICATION_PDF,
            listOf(PaperAuthor("Test", "User", null, "Lab", true, openAlexAuthorId = "A5023888391"))).emails.single()
        val proofFor = ExpertDiscoveryService::class.java.getDeclaredMethod("proofFor", AuthorEmail::class.java)
        proofFor.isAccessible = true
        val proof = proofFor.invoke(svc, parsed) as com.weibo.talentintroduction.expert.domain.IdentityVerification
        assertEquals("SOURCE_SHA256", proof.source)
        val profile = c6Expert("OLD-BUSINESS-KEY", esDocId = "DOC-SOURCE").copy(
            email = parsed.email, givenNames = parsed.givenNames, familyNames = parsed.familyNames,
            emailSource = "PAPER_FULLTEXT", identityVerification = proof)
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()
        Mockito.doReturn(mapOf("A5023888391" to EnrichmentOutcome.NotFound))
            .`when`(openAlex).batchEnrichByAuthorIds(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
        assertEquals(ProfileEnrichmentOutcome.NotFound, svc.enrichProfiles(listOf(profile))["DOC-SOURCE"])
        Mockito.verify(openAlex).batchEnrichByAuthorIds(eqValue(listOf("A5023888391")), eqValue(RequestKind.HISTORY_ENRICHMENT))
        Mockito.verify(openAlex, Mockito.never()).batchEnrichByOrcids(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
    }

    @Test
    fun `enrichProfiles splits more than 100 identities into bounded mixed batches (V-1)`() {
        val svc = createService(openAlexProps = openAlexProperties.copy(enrichmentBatchSize = 100))
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()

        val authorIdExperts = (1..100).map {
            c6Expert("0000-A$it", esDocId = "DOC-A$it", externalIds = """{"openAlexAuthorId":"A50$it"}""")
        }
        val orcidExperts = (1..101).map { c6Expert(String.format("0000-%04d", it), esDocId = "DOC-O$it") }
        val experts = authorIdExperts + orcidExperts

        val authorIdBatches = mutableListOf<List<String>>()
        val orcidBatches = mutableListOf<List<String>>()
        val enrichment = AuthorEnrichment(hIndex = 10, citationCount = 100, worksCount = 5)
        Mockito.doAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            val ids = invocation.arguments[0] as List<String>
            authorIdBatches += ids
            ids.associateWith { EnrichmentOutcome.Success(enrichment) }
        }.`when`(openAlex).batchEnrichByAuthorIds(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
        Mockito.doAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            val ids = invocation.arguments[0] as List<String>
            orcidBatches += ids
            ids.associateWith { EnrichmentOutcome.Success(enrichment) }
        }.`when`(openAlex).batchEnrichByOrcids(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
        stubRawLayerOnly()
        stubAcademicUpdateOk()

        val outcomes = svc.enrichProfiles(experts)

        assertEquals(201, outcomes.size)
        assertEquals(listOf(100), authorIdBatches.map { it.size })
        assertEquals(listOf(100, 1), orcidBatches.map { it.size })
        assertTrue(outcomes.keys.containsAll(authorIdExperts.map { it.esDocId }))
        assertTrue(outcomes.keys.containsAll(orcidExperts.map { it.esDocId }))
    }

    @Test
    fun `enrichProfiles reports per-layer results without creating a missing layer (V-2, I-2)`() {
        val svc = createService()
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()

        val expert = c6Expert("0000-RAWONLY", esDocId = "DOC-RAW")
        Mockito.doReturn(mapOf("0000-RAWONLY" to EnrichmentOutcome.Success(AuthorEnrichment(10, 100, 5))))
            .`when`(openAlex).batchEnrichByOrcids(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
        stubRawLayerOnly()
        stubAcademicUpdateOk()

        val outcome = svc.enrichProfiles(listOf(expert))["DOC-RAW"]

        val success = outcome as ProfileEnrichmentOutcome.Success
        assertEquals(LayerUpdateStatus.UPDATED, success.layers.raw)
        assertEquals(LayerUpdateStatus.ABSENT, success.layers.candidate)
        assertEquals(LayerUpdateStatus.ABSENT, success.layers.application)
        // 只在现存层做 _update；绝不 PUT /_doc/ 创建缺失层（尤其不创建 APPLICATION）。
        Mockito.verify(restTemplate, Mockito.times(1)).exchange(
            Mockito.contains("/_update/"), Mockito.eq(HttpMethod.POST), Mockito.any(),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
        Mockito.verify(restTemplate, Mockito.never()).exchange(
            Mockito.anyString(), Mockito.eq(HttpMethod.PUT), Mockito.any(),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
    }

    @Test
    fun `enrichProfiles never writes null facts over existing values (I-2)`() {
        val svc = createService()
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()

        val expert = c6Expert("0000-NULLFACTS", esDocId = "DOC-NULL")
        // OpenAlex 未给出指标：这些键必须整体缺席，否则 _update 会用 null 擦掉存量值。
        Mockito.doReturn(mapOf("0000-NULLFACTS" to EnrichmentOutcome.Success(AuthorEnrichment(null, null, null))))
            .`when`(openAlex).batchEnrichByOrcids(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
        stubRawLayerOnly()
        stubAcademicUpdateOk()

        svc.enrichProfiles(listOf(expert))

        val doc = captureAcademicUpdateBody()
        for (key in listOf("hIndex", "citationCount", "worksCount", "researchFields", "disciplineCategory",
            "recentWorkTitles", "patentTitles", "institutionType", "lastPublicationYear")) {
            assertFalse(doc.containsKey(key), "null 事实不得写入 $key")
        }
        assertTrue(doc.values.none { it == null }, "更新体里不得有任何 null 值")
    }

    @Test
    fun `enrichProfiles reports Partial when an existing layer write fails (V-2, I-2)`() {
        val svc = createService()
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()

        val expert = c6Expert("0000-PARTIAL", esDocId = "DOC-PARTIAL")
        Mockito.doReturn(mapOf("0000-PARTIAL" to EnrichmentOutcome.Success(
            AuthorEnrichment(10, 100, 5, researchFieldIds = listOf("22")))))
            .`when`(openAlex).batchEnrichByOrcids(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
        stubRawLayerOnly()
        stubLayerExists("orcid_info_candidate")
        stubAcademicUpdateOk()
        // 只有 CANDIDATE 层的 _update 失败（RAW 成功、APPLICATION 不存在）。
        Mockito.doThrow(RuntimeException("ES 5xx"))
            .`when`(restTemplate).exchange(
                Mockito.contains("/orcid_info_candidate/_update/"), Mockito.eq(HttpMethod.POST), Mockito.any(),
                Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )

        val outcome = svc.enrichProfiles(listOf(expert))["DOC-PARTIAL"]

        val partial = outcome as ProfileEnrichmentOutcome.Partial
        assertEquals(LayerUpdateStatus.UPDATED, partial.layers.raw)
        assertEquals(LayerUpdateStatus.FAILED, partial.layers.candidate)
        assertEquals(LayerUpdateStatus.ABSENT, partial.layers.application)
        assertTrue(partial.layers.hasFailedLayer())
        assertTrue(partial.layers.updatedAnyLayer())
        val output = Paths.get("target/discovery-plan-acceptance/09c-partial.json")
        Files.createDirectories(output.parent)
        objectMapper.writerWithDefaultPrettyPrinter().writeValue(output.toFile(), mapOf(
            "source" to "constructed", "fieldIds" to listOf("22"),
            "raw" to partial.layers.raw.name, "candidate" to partial.layers.candidate.name,
            "application" to partial.layers.application.name, "outcome" to "Partial"))
    }

    @Test
    fun `enrichProfiles reports Partial when the optional recent-titles fetch fails and Success after recovery (I-3)`() {
        val svc = createService()
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()

        val expert = c6Expert("0000-TITLES", esDocId = "DOC-TITLES")
        val base = AuthorEnrichment(hIndex = 10, citationCount = 100, worksCount = 5)
        var calls = 0
        Mockito.doAnswer { invocation ->
            calls++
            @Suppress("UNCHECKED_CAST")
            val ids = invocation.arguments[0] as List<String>
            if (calls == 1) {
                // 首次：基础事实成功、最近论文标题子请求失败（可单独重试）。
                ids.associateWith { EnrichmentOutcome.Success(base, titlesFailed = true) }
            } else {
                ids.associateWith {
                    EnrichmentOutcome.Success(base.copy(recentWorkTitles = listOf("Recovered Paper")))
                }
            }
        }.`when`(openAlex).batchEnrichByOrcids(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
        stubRawLayerOnly()
        stubAcademicUpdateOk()

        val first = svc.enrichProfiles(listOf(expert))["DOC-TITLES"] as ProfileEnrichmentOutcome.Partial
        assertTrue(first.recentWorksFailed)
        assertFalse(first.layers.hasFailedLayer(), "基础事实已写入，不得当作层失败")
        assertFalse(captureAcademicUpdateBody().containsKey("recentWorkTitles"))

        val second = svc.enrichProfiles(listOf(expert))["DOC-TITLES"]
        assertInstanceOf(ProfileEnrichmentOutcome.Success::class.java, second)
        assertEquals(listOf("Recovered Paper"), captureAcademicUpdateBody()["recentWorkTitles"])
    }

    @Test
    fun `enrichProfiles surfaces quota deferral as Deferred instead of a retryable error (c1 contract)`() {
        val svc = createService()
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()

        val resetAt = Instant.parse("2026-09-22T00:00:00Z")
        Mockito.doThrow(OpenAlexBudgetDeferredException(resetAt))
            .`when`(openAlex).batchEnrichByOrcids(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))

        val outcomes = svc.enrichProfiles(
            listOf(c6Expert("0000-0001", esDocId = "DOC-1"), c6Expert("0000-0002", esDocId = "DOC-2"))
        )

        assertEquals(2, outcomes.size)
        assertTrue(outcomes.values.all { it is ProfileEnrichmentOutcome.Deferred })
        assertEquals(resetAt, (outcomes["DOC-1"] as ProfileEnrichmentOutcome.Deferred).resetAt)
        assertEquals(resetAt, (outcomes["DOC-2"] as ProfileEnrichmentOutcome.Deferred).resetAt)
        Mockito.verify(restTemplate, Mockito.never()).exchange(
            Mockito.contains("/_update/"), Mockito.eq(HttpMethod.POST), Mockito.any(),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
    }

    @Test
    fun `enrichExistingExperts counts a partially written expert as failed (I-2)`() {
        val svc = createService()
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()

        val expert = c6Expert("0000-PARTIAL", esDocId = "DOC-PARTIAL")
        ScrollExpertsMockHelper.stubSearchAfterExpertsFiltered(expertSearchService, listOf(listOf(expert)))
        ScrollExpertsMockHelper.stubCountExperts(expertSearchService, 1L, 1L)
        Mockito.doReturn(mapOf("0000-PARTIAL" to EnrichmentOutcome.Success(AuthorEnrichment(10, 100, 5))))
            .`when`(openAlex).batchEnrichByOrcids(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
        stubRawLayerOnly()
        stubLayerExists("orcid_info_candidate")
        stubAcademicUpdateOk()
        Mockito.doThrow(RuntimeException("ES 5xx"))
            .`when`(restTemplate).exchange(
                Mockito.contains("/orcid_info_candidate/_update/"), Mockito.eq(HttpMethod.POST), Mockito.any(),
                Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )

        val result = svc.enrichExistingExperts()

        assertEquals(0, result.enriched)
        assertEquals(1, result.failed)
        assertEquals(1, result.failureReasons["ES_UPDATE_FAILED"])
    }

    @Test
    fun `enrichExistingExperts reports quota deferral without counting failures (I-5)`() {
        val svc = createService()
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()

        ScrollExpertsMockHelper.stubSearchAfterExpertsFiltered(
            expertSearchService, listOf(listOf(c6Expert("0000-0001", esDocId = "DOC-1")))
        )
        ScrollExpertsMockHelper.stubCountExperts(expertSearchService, 1L, 1L)
        Mockito.doThrow(OpenAlexBudgetDeferredException(Instant.parse("2026-09-22T00:00:00Z")))
            .`when`(openAlex).batchEnrichByOrcids(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))

        val result = svc.enrichExistingExperts()

        assertTrue(result.budgetDeferred)
        assertEquals(0, result.enriched)
        assertEquals(0, result.failed)
        assertEquals(1, result.failureReasons["BUDGET_DEFERRED"])
        assertEquals("PARTIAL_SUCCESS", result.taskFinalStatus)
        ScrollExpertsMockHelper.verifyEnrichmentProgressContainsStatus(progressStore, "PARTIAL_SUCCESS")
    }

    @Test
    fun `enrichExistingExperts counts a RAW-only update as success (I-2)`() {
        // I-2 缺陷复现：RAW 层写入成功、CANDIDATE/APPLICATION 不存在时，旧实现按 candidateUpdated=false
        // 记失败（原始层成功误报失败）。修复后必须记成功，且只能更新真实存在的层。
        val svc = createService()
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()

        val expert = c6Expert("0000-RAWONLY")
        ScrollExpertsMockHelper.stubSearchAfterExpertsFiltered(expertSearchService, listOf(listOf(expert)))
        ScrollExpertsMockHelper.stubCountExperts(expertSearchService, 1L, 1L)
        Mockito.doReturn(mapOf("0000-RAWONLY" to EnrichmentOutcome.Success(AuthorEnrichment(10, 100, 5))))
            .`when`(openAlex).batchEnrichByOrcids(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
        stubRawLayerOnly()
        stubAcademicUpdateOk()

        val result = svc.enrichExistingExperts()

        assertEquals(1, result.enriched, "RAW-only 补全成功不得误报失败")
        assertEquals(0, result.failed)
        Mockito.verify(restTemplate, Mockito.times(1)).exchange(
            Mockito.contains("/_update/"), Mockito.eq(HttpMethod.POST), Mockito.any(),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
    }

    // ------------------------------------------------------------------
    // c8（08）：RAW 先落地再入队 / 自动与人工共用的补全批次
    // ------------------------------------------------------------------

    private fun anyLocalDateTime(): LocalDateTime = anyDateTime() ?: LocalDateTime.now()

    private fun anyOutcome(): ProfileEnrichmentOutcome =
        Mockito.any(ProfileEnrichmentOutcome::class.java) ?: ProfileEnrichmentOutcome.NoId

    private fun enrichmentJob(
        id: Long,
        docId: String,
        source: String,
        leaseToken: String,
        attempts: Int = 0
    ) = ExpertAcademicEnrichmentJob(
        id = id,
        expertDocId = docId,
        source = source,
        discoveryExecutionId = 42L,
        status = ExpertAcademicEnrichmentJob.STATUS_RUNNING,
        attempts = attempts,
        nextAttemptAt = LocalDateTime.now(),
        leaseToken = leaseToken,
        leaseUntil = LocalDateTime.now().plusMinutes(10)
    )

    /** RAW 层对所有文档存在；CANDIDATE 层只对 [candidateDocs] 中的文档存在；APPLICATION 恒不存在。 */
    private fun stubLayerPresence(candidateDocs: Set<String> = emptySet()) {
        Mockito.doAnswer { invocation ->
            val url = invocation.getArgument(0) as String
            val exists = when {
                url.contains("/orcid_info_candidate/_doc/") -> candidateDocs.any { url.endsWith(it) }
                url.contains("/orcid_info_application/_doc/") -> false
                url.contains("/orcid_info/_doc/") -> true
                else -> false
            }
            if (exists) ResponseEntity.ok().build<Void>() else throw HttpClientErrorException(HttpStatus.NOT_FOUND)
        }.`when`(restTemplate).exchange(
            Mockito.anyString(), Mockito.eq(HttpMethod.HEAD), Mockito.any(),
            Mockito.eq(Void::class.java)
        )
    }

    /** 让去重命中返回匹配文档的真实 `_id`（I-1 的补建任务依据）。 */
    private fun stubDedupHit(docId: String) {
        val body = objectMapper.readTree("""{"hits":{"total":{"value":1},"hits":[{"_id":"$docId"}]}}""")
        val hit = body.path("hits").path("hits").first() as com.fasterxml.jackson.databind.node.ObjectNode
        hit.set<com.fasterxml.jackson.databind.JsonNode>("_source", objectMapper.valueToTree(mapOf(
            "email" to "replay@example.com", "givenNames" to "A", "familyNames" to "B",
            "identityVerification" to com.weibo.talentintroduction.expert.domain.DiscoveryIdentity.verified(
                "replay@example.com", "A", "B", "JATS_SHA256:" + "a".repeat(64), null, null))))
        Mockito.doReturn(ResponseEntity.ok(body) as ResponseEntity<*>)
            .`when`(restTemplate).exchange(
                Mockito.contains("/_search"), Mockito.eq(HttpMethod.POST), Mockito.any(),
                Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
    }

    /** 01（I-1）：让去重命中带走可控的 `_id`/姓名/邮箱与（可选的）已有 proof。 */
    private fun stubDedupHitFor(docId: String, email: String, given: String, family: String, withProof: Boolean) {
        val source = mutableMapOf<String, Any?>(
            "email" to email, "givenNames" to given, "familyNames" to family,
            // 发现来源标记：既有发现档案都带 emailSource，重复处置才会进入补证分支。
            "emailSource" to "PAPER_FULLTEXT"
        )
        if (withProof) {
            source["identityVerification"] = com.weibo.talentintroduction.expert.domain.DiscoveryIdentity
                .verified(email, given, family, "JATS_SHA256:" + "a".repeat(64), null, null)
        }
        val body = objectMapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(mapOf(
            "hits" to mapOf(
                "total" to mapOf("value" to 1),
                "hits" to listOf(mapOf("_id" to docId, "_source" to source))
            )
        ))
        Mockito.doReturn(ResponseEntity.ok(body) as ResponseEntity<*>)
            .`when`(restTemplate).exchange(
                Mockito.contains("/_search"), Mockito.eq(HttpMethod.POST), Mockito.any(),
                Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
    }

    @Test
    fun `论文路径在 RAW 落库成功后按真实 _id 入队并带上发现执行 id（I-1 I-4）`() {
        val svc = createService()
        DiscoveryMockHelper.stubSearchPapers(
            europePmc, PaperSearchResult(listOf(paper("PMC1", "Paper 1")), null, 1)
        )
        DiscoveryMockHelper.stubExtractAuthorEmails(
            europePmc, listOf(verifiedAuthorEmail("enqueue@example.com", "A", "B", false, null, "0000-0007"))
        )
        DiscoveryMockHelper.stubValidateEmail(
            emailValidationService, "enqueue@example.com", EmailValidationResult(2, true)
        )
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        DiscoveryMockHelper.stubEsCandidatePut(restTemplate, true)
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)
        DiscoveryMockHelper.stubIndexToRaw(indexWriterService, true)
        Mockito.doReturn(999L).`when`(progressStore).getCurrentExecutionId("EXPERT_DISCOVERY")

        val result = svc.discover(PaperSearchCriteria(), "TEST", 77L, includeRawScan = false)

        assertEquals(1, result.stats.indexed)
        assertEquals(0, result.stats.duplicates)
        Mockito.verify(enrichmentJobService).enqueue(eqValue(ExpertIdGenerator.generate(null, "enqueue@example.com")), eqValue("EUROPE_PMC"), eqValue(77L))
        Mockito.verify(progressStore, Mockito.never()).getCurrentExecutionId("EXPERT_DISCOVERY")
    }

    @Test
    fun `ORCID 路径在 RAW 落库成功后按真实 _id 入队（I-1）`() {
        val svc = createService()
        val orcid = Mockito.mock(OrcidDataSource::class.java)
        Mockito.doReturn(orcid).`when`(orcidProvider).getIfAvailable()
        DiscoveryMockHelper.stubOrcidSourceName(orcid)
        Mockito.doCallRealMethod().`when`(orcid).orcidRecordToAuthorEmails((Mockito.any(OrcidDataSource.OrcidRecord::class.java) ?: OrcidDataSource.OrcidRecord("test", "A", "B", emptyList(), null, null)))
        DiscoveryMockHelper.stubOrcidMaxRecordsPerRun(orcid, 10)
        stubOrcid(
            orcid,
            listOf(
                OrcidDataSource.OrcidRecord(
                    orcidId = "0000-0005", givenNames = "Test", familyNames = "User",
                    emails = listOf("orcid-job@example.com"), institutionName = "Univ", country = null
                )
            )
        )
        DiscoveryMockHelper.stubValidateEmail(
            emailValidationService, "orcid-job@example.com", EmailValidationResult(2, true)
        )
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        DiscoveryMockHelper.stubEsCandidatePut(restTemplate, true)
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)
        DiscoveryMockHelper.stubIndexToRaw(indexWriterService, true)
        Mockito.doReturn(999L).`when`(progressStore).getCurrentExecutionId("EXPERT_DISCOVERY")

        val result = svc.discover(PaperSearchCriteria(), "TEST", 77L, includeRawScan = false)

        assertEquals(1, result.stats.bySource["ORCID"]?.indexed)
        Mockito.verify(enrichmentJobService).enqueue(eqValue(ExpertIdGenerator.generate(null, "orcid-job@example.com")), eqValue("ORCID"), eqValue(77L))
        Mockito.verify(progressStore, Mockito.never()).getCurrentExecutionId("EXPERT_DISCOVERY")
    }

    @Test
    fun `补全入队失败保留当前页，重放按匹配 _id 补建任务且只新增 1 人（I-1）`() {
        // I-1 缺陷复现：RAW 已落库但入队失败时，旧实现既没有任务也不保留页（跨 ES/MySQL 崩溃窗口漏任务）。
        val criteria = PaperSearchCriteria()
        val first = createService(discoveryProperties.copy(openAlexSearchRecoveryDelays = emptyList()))
        stubStoredCheckpoint("EUROPE_PMC", "C1", criteria)
        val page = PaperSearchResult(listOf(paper("PMC1", "Paper 1")), "C2", 4)
        DiscoveryMockHelper.stubSearchPapersSequence(europePmc, page, PaperSearchResult(emptyList(), null, 4))
        DiscoveryMockHelper.stubExtractAuthorEmails(
            europePmc, listOf(verifiedAuthorEmail("replay@example.com", "A", "B", false, null, null))
        )
        DiscoveryMockHelper.stubValidateEmail(
            emailValidationService, "replay@example.com", EmailValidationResult(2, true)
        )
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        DiscoveryMockHelper.stubEsCandidatePut(restTemplate, true)
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)
        DiscoveryMockHelper.stubIndexToRaw(indexWriterService, true)
        Mockito.doThrow(RuntimeException("MySQL down"))
            .`when`(enrichmentJobService).enqueue(Mockito.anyString(), Mockito.anyString(), Mockito.any())

        val firstResult = first.discover(criteria, "TEST", 77L)

        val writtenDocId = ExpertIdGenerator.generate(null, "replay@example.com")
        assertEquals(1, firstResult.stats.indexed, "RAW 落库成功：第一轮新增 1 人")
        assertEquals(0, firstResult.stats.duplicates)
        assertEquals(
            DiscoveryStopReason.ENQUEUE_INCOMPLETE,
            firstResult.stats.bySource["EUROPE_PMC"]?.stopReason,
            "入队失败必须给出自己的停止原因"
        )
        assertEquals(1, firstResult.stats.pendingSources)
        val afterFailure = storedCheckpointFor("EUROPE_PMC", criteria)
        assertEquals("C1", afterFailure.cursor, "入队失败不得把检查点推进到 nextCursor")
        assertFalse(afterFailure.exhausted)
        // 第一轮确实尝试过用真实 `_id` 入队（失败被记为可重试的持久化缺口）
        Mockito.verify(enrichmentJobService).enqueue(eqValue(writtenDocId), eqValue("EUROPE_PMC"), eqValue(77L))

        // 重放同一页：已是重复命中 → 只按匹配文档真实 _id 补建任务，不算新增、不重写专家
        val replay = createService()
        stubStoredCheckpoint("EUROPE_PMC", "C1", criteria)
        DiscoveryMockHelper.stubSearchPapersSequence(
            europePmc, page, PaperSearchResult(emptyList(), null, 4)
        )
        DiscoveryMockHelper.stubValidateEmail(
            emailValidationService, "replay@example.com", EmailValidationResult(2, true)
        )
        stubDedupHit(writtenDocId)
        // 第二轮数据库恢复：同一个幂等入队这次成功
        Mockito.doNothing().`when`(enrichmentJobService)
            .enqueue(Mockito.anyString(), Mockito.anyString(), Mockito.any())
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)

        val replayResult = replay.discover(criteria, "TEST", 77L)

        assertEquals(0, replayResult.stats.indexed, "重放不得重复计新增")
        assertEquals(1, replayResult.stats.duplicates)
        Mockito.verify(enrichmentJobService, Mockito.times(2))
            .enqueue(eqValue(writtenDocId), eqValue("EUROPE_PMC"), eqValue(77L))
        assertEquals("C2", storedCheckpointFor("EUROPE_PMC", criteria).cursor, "补建任务成功后检查点才推进")
    }

    @Test
    fun `补全批次领取上限钳制到 100 条（I-2）`() {
        val props = ExpertDiscoveryProperties(
            enabled = true, maxPapersPerRun = 100, maxAuthorsPerRun = 200, autoEnrichmentBatchSize = 500
        )
        val svc = createService(props)
        Mockito.doReturn(Mockito.mock(OpenAlexDataSource::class.java)).`when`(openAlexProvider).getIfAvailable()
        Mockito.doReturn(emptyList<ExpertAcademicEnrichmentJob>())
            .`when`(enrichmentJobService).claimDue(Mockito.anyInt(), anyLocalDateTime())

        val claimed = svc.claimDueEnrichmentJobs(props.autoEnrichmentBatchSize)

        assertTrue(claimed.isEmpty(), "配置超上限时也只是一次领取，不是每日总量")
        Mockito.verify(enrichmentJobService).claimDue(eqValue(100), anyLocalDateTime())
    }

    @Test
    fun `OpenAlex 未启用时不领取任何任务（不烧任务重试预算）`() {
        val svc = createService()

        val claimed = svc.claimDueEnrichmentJobs(100)

        assertTrue(claimed.isEmpty())
        Mockito.verify(enrichmentJobService, Mockito.never()).claimDue(Mockito.anyInt(), anyLocalDateTime())
    }

    @Test
    fun `DISCOVERY_PENDING 领取到期任务，只对成功且 RAW-only 的专家定向复评（I-3 I-4）`() {
        val svc = createService()
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()
        val jobs = listOf(
            enrichmentJob(1L, "0000-RAWONLY", "EUROPE_PMC", "token-1"),
            enrichmentJob(2L, "0000-CAND", "ORCID", "token-2")
        )
        Mockito.doReturn(jobs).`when`(enrichmentJobService).claimDue(Mockito.anyInt(), anyLocalDateTime())
        Mockito.doReturn(listOf(c6Expert("0000-RAWONLY", esDocId = "0000-RAWONLY"), c6Expert("0000-CAND", esDocId = "0000-CAND")))
            .`when`(expertSearchService).findByDocumentIds(eqValue(ExpertIndexLevel.RAW), Mockito.anyList())
        Mockito.doReturn(
            mapOf(
                "0000-RAWONLY" to EnrichmentOutcome.Success(AuthorEnrichment(hIndex = 9, citationCount = 90, worksCount = 4)),
                "0000-CAND" to EnrichmentOutcome.Success(AuthorEnrichment(hIndex = 5, citationCount = 50, worksCount = 3))
            )
        ).`when`(openAlex).batchEnrichByOrcids(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
        stubLayerPresence(candidateDocs = setOf("0000-CAND"))
        stubAcademicUpdateOk()
        Mockito.doReturn(PromotionOutcome.Promoted)
            .`when`(revalidationService).revalidateEnrichedRaw(eqValue("0000-RAWONLY"))
        Mockito.doReturn(true)
            .`when`(enrichmentJobService).complete(Mockito.anyLong(), Mockito.anyString(), anyOutcome())
        val captured = mutableListOf<TaskProgress>()
        DiscoveryMockHelper.captureProgressUpdates(progressStore, captured)

        val result = svc.enrichExistingExperts(EnrichmentScope.DISCOVERY_PENDING)

        assertEquals(2, result.enriched)
        assertEquals(0, result.failed)
        Mockito.verify(enrichmentJobService).complete(eqValue(1L), eqValue("token-1"), anyOutcome())
        Mockito.verify(enrichmentJobService).complete(eqValue(2L), eqValue("token-2"), anyOutcome())
        Mockito.verify(revalidationService, Mockito.times(1)).revalidateEnrichedRaw(eqValue("0000-RAWONLY"))
        Mockito.verify(revalidationService, Mockito.never()).revalidateEnrichedRaw(eqValue("0000-CAND"))

        // I-4：逐源入队/成功/待补/未匹配计数进既有进度 details
        val batchProgress = captured.last { it.details?.containsKey("bySource") == true }
        @Suppress("UNCHECKED_CAST")
        val bySource = batchProgress.details!!["bySource"] as Map<String, Map<String, Int>>
        assertEquals(1, bySource["EUROPE_PMC"]?.get("enqueued"))
        assertEquals(1, bySource["EUROPE_PMC"]?.get("succeeded"))
        assertEquals(1, bySource["ORCID"]?.get("succeeded"))
        assertEquals(0, bySource["EUROPE_PMC"]?.get("failed"))

        // 附加计数同时出现在 stats 响应里（历史任务详情仍是当时快照）
        assertEquals(2, svc.getEnrichmentStats().autoEnrichment?.succeeded)
    }

    @Test
    fun `worker marks both colliding-ORCID archives UNMATCHED and writes no academic fact (I-3)`() {
        val svc = createService(openAlexProps = openAlexProperties.copy(fetchWorksEnabled = true, requestDelayMs = 0))
        stubCollisionResponse()
        val jobs = listOf(
            enrichmentJob(1L, "DOC-A", "ORCID", "token-1"),
            enrichmentJob(2L, "DOC-B", "ORCID", "token-2")
        )
        Mockito.doReturn(listOf(collidingOrcidArchive("DOC-A"), collidingOrcidArchive("DOC-B")))
            .`when`(expertSearchService).findByDocumentIds(eqValue(ExpertIndexLevel.RAW), Mockito.anyList())
        Mockito.doReturn(true)
            .`when`(enrichmentJobService).complete(Mockito.anyLong(), Mockito.anyString(), anyOutcome())

        val result = svc.processClaimedEnrichmentJobBatch(jobs, RequestKind.NEW_ENRICHMENT)

        assertEquals(0, result.succeeded, "身份歧义不是成功")
        assertEquals(2, result.unmatched, "两条任务都按未匹配计数")
        assertEquals(0, result.pending)
        assertEquals(0, result.failed, "身份歧义不消耗故障尝试，也不是失败")
        assertFalse(result.budgetDeferred)
        assertEquals(2, svc.getEnrichmentStats().autoEnrichment?.unmatched)
        assertEquals(0, svc.getEnrichmentStats().autoEnrichment?.succeeded)

        val captor = ArgumentCaptor.forClass(ProfileEnrichmentOutcome::class.java)
        Mockito.verify(enrichmentJobService, Mockito.times(2)).complete(
            Mockito.anyLong(), Mockito.anyString(), captor.capture() ?: ProfileEnrichmentOutcome.NoId
        )
        assertTrue(
            captor.allValues.all { it === ProfileEnrichmentOutcome.AmbiguousIdentity },
            "队列拿到的是身份歧义（由 07 落 UNMATCHED + AUTHOR_IDENTITY_AMBIGUOUS）：${captor.allValues}"
        )
        Mockito.verify(restTemplate, Mockito.never()).exchange(
            Mockito.contains("/_update/"), Mockito.eq(HttpMethod.POST), Mockito.any(),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
        Mockito.verify(revalidationService, Mockito.never()).revalidateDiscovery(Mockito.anyString())
        Mockito.verify(revalidationService, Mockito.never()).revalidateEnrichedRaw(Mockito.anyString())
    }

    @Test
    fun `discovery worker retries revalidation failure before job completion`() {
        workerRetryEvidence()
    }

    internal fun workerRetryEvidence(): Map<String, Any> {
        val svc = createService()
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()
        val job = enrichmentJob(10L, "DISCOVERY-DOC", "ORCID", "lease-10")
        val profile = c6Expert("DISCOVERY-DOC", esDocId = "DISCOVERY-DOC")
            .copy(emailSource = "PAPER_FULLTEXT",
                identityVerification = DiscoveryIdentity.verified("e@example.com", "Test", "User",
                    "JATS_SHA256:" + "a".repeat(64), null, "A123"))
        Mockito.doReturn(listOf(profile)).`when`(expertSearchService)
            .findByDocumentIds(eqValue(ExpertIndexLevel.RAW), Mockito.anyList())
        Mockito.doReturn(mapOf("A123" to EnrichmentOutcome.Success(
            AuthorEnrichment(hIndex = 9, citationCount = 90, worksCount = 4, researchFieldIds = listOf("22"))
        ))).`when`(openAlex).batchEnrichByAuthorIds(Mockito.anyList(), eqValue(RequestKind.HISTORY_ENRICHMENT))
        stubLayerPresence()
        stubAcademicUpdateOk()
        Mockito.doReturn(PromotionOutcome.WriteFailed).`when`(revalidationService).revalidateDiscovery("DISCOVERY-DOC")
        Mockito.doReturn(true).`when`(enrichmentJobService).complete(eqValue(10L), eqValue("lease-10"), anyOutcome())

        val result = svc.processClaimedEnrichmentJobBatch(listOf(job), RequestKind.HISTORY_ENRICHMENT)
        assertEquals(0, result.succeeded)
        assertEquals(1, result.pending)
        val captured = org.mockito.ArgumentCaptor.forClass(ProfileEnrichmentOutcome::class.java)
        Mockito.verify(enrichmentJobService).complete(eqValue(10L), eqValue("lease-10"),
            captured.capture() ?: ProfileEnrichmentOutcome.NoId)
        assertTrue(captured.value is ProfileEnrichmentOutcome.RetryableError)
        Mockito.verify(revalidationService).revalidateDiscovery("DISCOVERY-DOC")
        Mockito.doReturn(PromotionOutcome.Promoted).`when`(revalidationService).revalidateDiscovery("DISCOVERY-DOC")
        Mockito.doReturn(true).`when`(enrichmentJobService).complete(eqValue(10L), eqValue("lease-11"), anyOutcome())
        val retried = svc.processClaimedEnrichmentJobBatch(
            listOf(enrichmentJob(10L, "DISCOVERY-DOC", "ORCID", "lease-11", attempts = 1)),
            RequestKind.HISTORY_ENRICHMENT
        )
        assertEquals(1, retried.succeeded)
        assertEquals(1, retried.promoted)
        val success = org.mockito.ArgumentCaptor.forClass(ProfileEnrichmentOutcome::class.java)
        Mockito.verify(enrichmentJobService).complete(eqValue(10L), eqValue("lease-11"),
            success.capture() ?: ProfileEnrichmentOutcome.NoId)
        assertTrue(success.value is ProfileEnrichmentOutcome.Success)
        return mapOf("jobTransitions" to listOf(
            mapOf("lease" to "lease-10", "outcome" to captured.value.javaClass.simpleName,
                "succeeded" to result.succeeded, "pending" to result.pending),
            mapOf("lease" to "lease-11", "outcome" to success.value.javaClass.simpleName,
                "succeeded" to retried.succeeded, "promoted" to retried.promoted)
        ))
    }

    @Test
    fun `额度延期只把任务记为待补而不算失败（I-2 I-5）`() {
        val svc = createService()
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()
        val job = enrichmentJob(1L, "0000-0001", "OPENALEX", "token-1")
        Mockito.doReturn(listOf(c6Expert("0000-0001", esDocId = "0000-0001")))
            .`when`(expertSearchService).findByDocumentIds(eqValue(ExpertIndexLevel.RAW), Mockito.anyList())
        val resetAt = Instant.parse("2026-09-22T00:00:00Z")
        Mockito.doThrow(OpenAlexBudgetDeferredException(resetAt))
            .`when`(openAlex).batchEnrichByOrcids(Mockito.anyList(), eqValue(RequestKind.NEW_ENRICHMENT))
        Mockito.doReturn(true)
            .`when`(enrichmentJobService).complete(Mockito.anyLong(), Mockito.anyString(), anyOutcome())

        val result = svc.processClaimedEnrichmentJobBatch(listOf(job), RequestKind.NEW_ENRICHMENT)

        assertEquals(0, result.succeeded)
        assertEquals(0, result.failed)
        assertEquals(1, result.pending, "额度延期是待补，不是失败")
        assertTrue(result.budgetDeferred)
        assertEquals(resetAt.toString(), result.deferredUntil)
        assertEquals("PARTIAL_SUCCESS", result.taskFinalStatus)
        val captor = ArgumentCaptor.forClass(ProfileEnrichmentOutcome::class.java)
        Mockito.verify(enrichmentJobService).complete(
            eqValue(1L), eqValue("token-1"), captor.capture() ?: ProfileEnrichmentOutcome.NoId
        )
        val outcome = captor.value
        assertInstanceOf(ProfileEnrichmentOutcome.Deferred::class.java, outcome)
        assertEquals(resetAt, (outcome as ProfileEnrichmentOutcome.Deferred).resetAt)
    }

    @Test
    fun `RAW 文档整体读不到时不写任何任务终态，任务留给租约恢复（I-2）`() {
        val svc = createService()
        Mockito.doReturn(Mockito.mock(OpenAlexDataSource::class.java)).`when`(openAlexProvider).getIfAvailable()
        val job = enrichmentJob(1L, "0000-0001", "EUROPE_PMC", "token-1")
        Mockito.doReturn(emptyList<ExpertProfile>())
            .`when`(expertSearchService).findByDocumentIds(eqValue(ExpertIndexLevel.RAW), Mockito.anyList())

        val ex = assertThrows(IllegalStateException::class.java) {
            svc.processClaimedEnrichmentJobBatch(listOf(job), RequestKind.NEW_ENRICHMENT)
        }

        assertTrue(ex.message!!.contains("RAW 文档读取失败"))
        Mockito.verify(enrichmentJobService, Mockito.never()).complete(Mockito.anyLong(), Mockito.anyString(), anyOutcome())
    }

    // ---------------- c9: 运行级公平额度、全局上限与时间预算 ----------------

    /** c9：模拟论文源的运行级配置（本源上限）+ 记录每次真实请求条件的固定页。 */
    private fun stubPaperSourceRuns(
        source: AcademicDataSource,
        cap: Int,
        page: PaperSearchResult
    ): MutableList<PaperSearchCriteria> {
        DiscoveryMockHelper.stubMaxPapersPerSource(source, cap)
        DiscoveryMockHelper.stubExtractAuthorEmailsEmpty(source, "NO_EMAIL_IN_FULLTEXT")
        return stubAndRecordRequests(source, page)
    }

    /** c9：一页 [count] 篇（[offset] 让各来源的 paperId 不互相覆盖），[nextCursor] 为 null 表示该来源穷尽。 */
    private fun pageOf(count: Int, nextCursor: String?, offset: Int = 0): PaperSearchResult =
        PaperSearchResult(
            (1..count).map { paper("PMC${offset + it}", "Paper ${offset + it}") },
            nextCursor,
            count.toLong()
        )

    /** c9：四个启用论文源（EPMC 恒在），本源上限给定，且都返回同一种页。 */
    private fun enableFourPaperSources(
        cap: Int,
        page: PaperSearchResult
    ): Map<String, MutableList<PaperSearchCriteria>> {
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        val crossref = Mockito.mock(CrossrefDataSource::class.java)
        val arxiv = Mockito.mock(ArxivDataSource::class.java)
        stubSource(openAlex, "OPENALEX")
        stubSource(crossref, "CROSSREF")
        stubSource(arxiv, "ARXIV")
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()
        Mockito.doReturn(crossref).`when`(crossrefProvider).getIfAvailable()
        Mockito.doReturn(arxiv).`when`(arxivProvider).getIfAvailable()
        return mapOf(
            "EUROPE_PMC" to stubPaperSourceRuns(europePmc, cap, page),
            "OPENALEX" to stubPaperSourceRuns(openAlex, cap, page),
            "CROSSREF" to stubPaperSourceRuns(crossref, cap, page),
            "ARXIV" to stubPaperSourceRuns(arxiv, cap, page)
        )
    }

    private val fourSourceCriteria =
        PaperSearchCriteria(sources = listOf("EUROPE_PMC", "OPENALEX", "CROSSREF", "ARXIV"))

    @Test
    fun `公平额度：全局上限恰好覆盖各来源一页时每源各发一次请求（I-1 I-2）`() {
        // A-1 等价：globalCap=400 = 四源各一页 100；不是第一个来源独占 400。
        val props = ExpertDiscoveryProperties(
            enabled = true, maxPapersPerRun = 400, maxAuthorsPerRun = 2_000, includeRawScan = false
        )
        val svc = createService(props)
        val requests = enableFourPaperSources(cap = 200, page = pageOf(100, "NEXT"))
        val captured = mutableListOf<TaskProgress>()
        DiscoveryMockHelper.captureProgressUpdates(progressStore, captured)

        val result = svc.discover(fourSourceCriteria, "TEST", 42L, includeRawScan = false)

        assertEquals(400, result.stats.totalPapers, "运行级目标 400 与单页 100 是两件事（I-1）")
        assertEquals(100, result.stats.bySource["OPENALEX"]?.papersSearched, "主源必须让出后来源的基础份额")
        requests.forEach { (name, seen) ->
            assertEquals(1, seen.size, "$name 必须恰好发出进入第一页的一次请求")
            assertEquals(100, result.stats.bySource[name]?.papersSearched, "$name 的基础份额是一页")
            assertEquals(100, result.stats.bySource[name]?.runBudget, "$name 的 run 额度必须是 min(cap, 全局剩余-保留)")
        }
        // 报告边界：run 额度与计量单位进既有进度 details（不加列、不改前端）
        val lastDetails = captured.last { it.details?.containsKey("bySource") == true }.details!!
        @Suppress("UNCHECKED_CAST")
        val reported = lastDetails["bySource"] as Map<String, Map<String, Any>>
        assertEquals(100, reported["OPENALEX"]?.get("runBudget"))
        assertEquals(SourceUnit.PAPER.name, reported["OPENALEX"]?.get("unit"))
        assertEquals(0, result.stats.sourceFailures)
    }

    @Test
    fun `穷尽来源释放的剩余额度由后来源在各自上限内用尽（I-2）`() {
        val props = ExpertDiscoveryProperties(
            enabled = true, maxPapersPerRun = 400, maxAuthorsPerRun = 2_000, includeRawScan = false
        )
        val svc = createService(props)
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        val crossref = Mockito.mock(CrossrefDataSource::class.java)
        val arxiv = Mockito.mock(ArxivDataSource::class.java)
        stubSource(openAlex, "OPENALEX")
        stubSource(crossref, "CROSSREF")
        stubSource(arxiv, "ARXIV")
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()
        Mockito.doReturn(crossref).`when`(crossrefProvider).getIfAvailable()
        Mockito.doReturn(arxiv).`when`(arxivProvider).getIfAvailable()
        // EPMC 只有 40 篇且无下一页 = 真实穷尽，释放 60 篇基础份额给后来源。
        stubPaperSourceRuns(europePmc, 200, pageOf(40, null))
        val openAlexRequests = stubPaperSourceRuns(openAlex, 200, pageOf(100, "NEXT-OPENALEX", offset = 100))
        stubPaperSourceRuns(crossref, 200, pageOf(100, "NEXT-CROSSREF", offset = 200))
        stubPaperSourceRuns(arxiv, 200, pageOf(100, "NEXT-ARXIV", offset = 300))

        val result = svc.discover(fourSourceCriteria, "TEST", 42L, includeRawScan = false)

        assertEquals(400, result.stats.totalPapers, "释放的额度必须被用尽，且不得越过全局上限")
        assertEquals(40, result.stats.bySource["EUROPE_PMC"]?.papersSearched)
        assertEquals(DiscoveryStopReason.EXHAUSTED, result.stats.bySource["EUROPE_PMC"]?.stopReason)
        assertEquals(160, result.stats.bySource["OPENALEX"]?.runBudget, "释放的 60 篇进入同一次运行的后来源配额")
        assertEquals(160, result.stats.bySource["OPENALEX"]?.papersSearched)
        assertEquals(2, openAlexRequests.size, "160 篇 = 一页 + 半页，半页不推进游标")
        assertEquals(100, result.stats.bySource["CROSSREF"]?.papersSearched, "后来源仍拿到基础份额")
        assertEquals(100, result.stats.bySource["ARXIV"]?.papersSearched)
        assertEquals(
            DiscoveryStopReason.GLOBAL_PAPER_LIMIT,
            result.stats.bySource["ARXIV"]?.stopReason,
            "全局 cap 到界必须自己命名，不能算成来源失败"
        )
    }

    @Test
    fun `全局上限不足各来源基础份额时启动校验失败且不发任何请求（I-1）`() {
        val props = ExpertDiscoveryProperties(
            enabled = true, maxPapersPerRun = 300, maxAuthorsPerRun = 2_000, includeRawScan = false
        )
        val svc = createService(props)
        val requests = enableFourPaperSources(cap = 200, page = pageOf(100, "NEXT"))

        val error = assertThrows(IllegalArgumentException::class.java) {
            svc.discover(fourSourceCriteria, "TEST", 42L, includeRawScan = false)
        }

        assertTrue(error.message!!.contains("EXPERT_DISCOVERY_MAX_PAPERS"),
            "配置错误必须指向可调旋钮：${error.message}")
        assertTrue(error.message!!.contains("400"), "必须报出各来源基础份额合计：${error.message}")
        requests.forEach { (name, seen) -> assertTrue(seen.isEmpty(), "$name 在启动校验失败时不得发请求") }
        Mockito.verify(cursorRepository, Mockito.never()).save(Mockito.any(DiscoverySourceCursor::class.java))
    }

    @Test
    fun `手动只选 arXiv 时全额使用自身额度且不碰 OpenAlex（I-2 V-2）`() {
        val props = ExpertDiscoveryProperties(
            enabled = true, maxPapersPerRun = 400, maxAuthorsPerRun = 2_000, includeRawScan = false
        )
        val svc = createService(props)
        val openAlex = Mockito.mock(OpenAlexDataSource::class.java)
        stubSource(openAlex, "OPENALEX")
        Mockito.doReturn(openAlex).`when`(openAlexProvider).getIfAvailable()
        val openAlexRequests = stubPaperSourceRuns(openAlex, 200, pageOf(100, "NEXT-OPENALEX"))
        val arxiv = Mockito.mock(ArxivDataSource::class.java)
        stubSource(arxiv, "ARXIV")
        Mockito.doReturn(arxiv).`when`(arxivProvider).getIfAvailable()
        val arxivRequests = stubPaperSourceRuns(arxiv, 2_000, pageOf(100, "NEXT-ARXIV"))

        val result = svc.discover(PaperSearchCriteria(sources = listOf("ARXIV")), "TEST", 42L, includeRawScan = false)

        assertEquals(setOf("ARXIV"), result.stats.bySource.keys, "人工少源任务只分配所选来源")
        assertEquals(400, result.stats.bySource["ARXIV"]?.runBudget)
        assertEquals(400, result.stats.bySource["ARXIV"]?.papersSearched, "手选单源不受其他来源保留份额影响")
        assertEquals(4, arxivRequests.size)
        assertTrue(openAlexRequests.isEmpty(), "未被选中的 OpenAlex 不得发出任何请求")
    }

    @Test
    fun `时间预算到点停在进入页并记录 TIME_BUDGET（I-3）`() {
        val props = ExpertDiscoveryProperties(
            enabled = true, maxPapersPerRun = 1_000, maxAuthorsPerRun = 2_000,
            includeRawScan = false, timeBudget = Duration.ofMillis(1_000)
        )
        val svc = createService(props)
        val criteria = PaperSearchCriteria()
        stubStoredCheckpoint("EUROPE_PMC", "C1", criteria)
        val seen = mutableListOf<PaperSearchCriteria>()
        val page1 = pageOf(100, "C2")
        val page2 = pageOf(100, "C3", offset = 100)
        Mockito.doAnswer { invocation ->
            seen.add(invocation.getArgument(0) as PaperSearchCriteria)
            // 第二页请求本身耗时超过预算：到点必须停在进入该页的 C2，不得推进到 C3。
            if (seen.size > 1) Thread.sleep(1_500)
            if (seen.size == 1) page1 else page2
        }.`when`(europePmc).searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())
        DiscoveryMockHelper.stubExtractAuthorEmailsEmpty(europePmc, "NO_EMAIL_IN_FULLTEXT")

        val (result, _) = runAndCapture(svc, criteria)

        assertEquals(listOf("C1", "C2"), seen.map { it.cursor }, "时间预算到点后不得再发出第三次请求")
        assertEquals(100, result.stats.totalPapers, "超时那一页不得被算成已消费")
        val decoded = storedCheckpointFor("EUROPE_PMC", criteria)
        assertEquals("C2", decoded.cursor, "超时必须停在进入该页的 cursor，绝不推进到 C3")
        assertFalse(decoded.exhausted, "时间预算不是穷尽")
        assertEquals(DiscoveryStopReason.TIME_BUDGET, result.stats.bySource["EUROPE_PMC"]?.stopReason)
        assertEquals(1, result.stats.pendingSources, "时间预算停止仍有可续跑工作")
    }

    @Test
    fun `0 的配置不会被当成无限量（I-1）`() {
        val zeroGlobal = createService(
            ExpertDiscoveryProperties(enabled = true, maxPapersPerRun = 0, maxAuthorsPerRun = 200, includeRawScan = false)
        )
        val globalError = assertThrows(IllegalArgumentException::class.java) {
            zeroGlobal.discover(PaperSearchCriteria(), "TEST", 42L)
        }
        assertTrue(globalError.message!!.contains("全局论文上限"), "必须报清楚是哪个旋钮：${globalError.message}")

        val zeroTime = createService(
            ExpertDiscoveryProperties(
                enabled = true, maxPapersPerRun = 400, maxAuthorsPerRun = 200,
                includeRawScan = false, timeBudget = Duration.ZERO
            )
        )
        val timeError = assertThrows(IllegalArgumentException::class.java) {
            zeroTime.discover(PaperSearchCriteria(), "TEST", 42L)
        }
        assertTrue(timeError.message!!.contains("时间预算"), "必须报清楚是哪个旋钮：${timeError.message}")
        Mockito.verify(europePmc, Mockito.never())
            .searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())
    }

    @Test
    fun `本源上限为 0 的来源不发请求也不计论文（I-1）`() {
        val props = ExpertDiscoveryProperties(
            enabled = true, maxPapersPerRun = 400, maxAuthorsPerRun = 2_000, includeRawScan = false
        )
        val svc = createService(props)
        val requests = stubPaperSourceRuns(europePmc, 0, pageOf(1, "NEXT"))

        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L, includeRawScan = false)

        assertEquals(0, result.stats.bySource["EUROPE_PMC"]?.runBudget)
        assertEquals(0, result.stats.totalPapers, "0 不是无限量")
        assertTrue(requests.isEmpty(), "额度为 0 的来源不得发出请求")
        assertEquals(DiscoveryStopReason.SOURCE_LIMIT, result.stats.bySource["EUROPE_PMC"]?.stopReason)
    }

    @Test
    fun `ORCID 记录与论文数在汇总里分列且限额独立（I-2）`() {
        val props = ExpertDiscoveryProperties(
            enabled = true, maxPapersPerRun = 400, maxAuthorsPerRun = 200, includeRawScan = false
        )
        val svc = createService(props)
        stubPaperSourceRuns(europePmc, 500, pageOf(2, null))
        val orcid = Mockito.mock(OrcidDataSource::class.java)
        Mockito.doReturn(orcid).`when`(orcidProvider).getIfAvailable()
        DiscoveryMockHelper.stubOrcidSourceName(orcid)
        Mockito.doCallRealMethod().`when`(orcid).orcidRecordToAuthorEmails((Mockito.any(OrcidDataSource.OrcidRecord::class.java) ?: OrcidDataSource.OrcidRecord("test", "A", "B", emptyList(), null, null)))
        DiscoveryMockHelper.stubOrcidMaxRecordsPerRun(orcid, 1_000)
        val records = (1..3).map {
            OrcidDataSource.OrcidRecord(
                orcidId = "0000-000$it", givenNames = "Test", familyNames = "$it",
                emails = listOf("test$it@example.com"), institutionName = "Univ", country = null
            )
        }
        stubOrcid(orcid, records)
        for (i in 1..3) {
            DiscoveryMockHelper.stubValidateEmail(
                emailValidationService, "test$i@example.com", EmailValidationResult(2, true)
            )
        }
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        DiscoveryMockHelper.stubIndexToRaw(indexWriterService, true)
        DiscoveryMockHelper.stubEsCandidatePut(restTemplate, true)
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)

        val result = svc.discover(PaperSearchCriteria(sources = listOf("EUROPE_PMC", "ORCID")), "TEST", 42L, includeRawScan = false)

        val orcidStats = result.stats.bySource["ORCID"]!!
        assertEquals(SourceUnit.RECORD, orcidStats.unit)
        assertEquals(1_000, orcidStats.runBudget, "ORCID 记录限额独立于论文全局上限，不是 400")
        assertEquals(3, orcidStats.papersSearched)
        assertEquals(2, result.stats.bySource["EUROPE_PMC"]?.papersSearched)
        assertEquals(SourceUnit.PAPER, result.stats.bySource["EUROPE_PMC"]?.unit)
        val summary = result.summaryText!!
        assertTrue(summary.contains("论文 2"), "论文数不得混入 ORCID 记录：$summary")
        assertTrue(summary.contains("ORCID 记录 3"), "ORCID 记录必须单列：$summary")
    }

    private fun stubAcademicUpdateOk() {
        Mockito.doReturn(ResponseEntity.ok(objectMapper.createObjectNode()) as ResponseEntity<*>)
            .`when`(restTemplate).exchange(
                Mockito.anyString(), Mockito.eq(HttpMethod.POST), Mockito.any(),
                Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
    }

    // ──── 02 I-1/I-2/I-3：机构来源证据签发与晋升透传 ──────────────────────────

    /** 捕获 RAW 文档与 CANDIDATE 晋升文档（论文路径的签发证据读者）。 */
    private fun captureRawAndCandidate(): Pair<MutableList<Map<String, Any?>>, MutableList<Map<String, Any?>>> {
        val rawDocs = mutableListOf<Map<String, Any?>>()
        Mockito.doAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            rawDocs.add(invocation.getArgument(1) as Map<String, Any?>)
            true
        }.`when`(indexWriterService).indexToRaw(Mockito.anyString(), Mockito.anyMap())

        val candidateDocs = mutableListOf<Map<String, Any?>>()
        captureProjectedCandidate(candidateDocs)
        return rawDocs to candidateDocs
    }

    @Test
    fun `discover signs JATS institution evidence and carries it to CANDIDATE (I-1 I-2 I-3)`() {
        val svc = createService()
        val p1 = paper("PMC1", "Test Paper")

        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(p1), null, 1))
        DiscoveryMockHelper.stubExtractAuthorEmails(europePmc, listOf(
            verifiedAuthorEmail("su.kim@snu.ac.kr", "Su", "Kim", true,
                "Seoul National University, Seoul, Republic of Korea", "0000-0001",
                institutionType = "education",
                institutionName = "Seoul National University",
                institutionCountry = "Republic of Korea", institutionSource = "JATS")))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "su.kim@snu.ac.kr", EmailValidationResult(3, true))
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)
        val (rawDocs, candidateDocs) = captureRawAndCandidate()

        val result = svc.discover(PaperSearchCriteria(), "TEST", 42L)

        assertEquals(1, result.stats.promoted, "资格通过后必须真的晋升，否则下面的 CANDIDATE 断言会漏掉")
        val token = rawDocs.single()["institutionEvidence"]
        assertTrue(
            token is String && Regex("JATS:[0-9a-f]{64}").matches(token),
            "结构机构 + 单一来源必须签发规范 token（JATS:<64位小写十六进制>），实际: $token"
        )
        assertEquals(token, candidateDocs.single()["institutionEvidence"], "晋升必须原样透传证据")
    }

    @Test
    fun `discover never signs institution evidence without a structured source (I-1)`() {
        // 只有原文署名字符串（没有 JATS/OpenAlex 结构机构，也没有 pmcId 之外的结构来源）→ 不得按 dataSource 补签。
        val svc = createService()
        val p1 = paper("PMC1", "Test Paper")

        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(p1), null, 1))
        DiscoveryMockHelper.stubExtractAuthorEmails(europePmc,
            listOf(verifiedAuthorEmail("john@oxford.ac.uk", "John", "Smith", true,
                "Oxford, UK", "0000-0001", institutionType = "education")))
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "john@oxford.ac.uk", EmailValidationResult(3, true))
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)
        val (rawDocs, candidateDocs) = captureRawAndCandidate()

        svc.discover(PaperSearchCriteria(), "TEST", 42L)

        // I-1：没有内部来源证据就不写这个键（不是写 null / false / UNVERIFIED）。
        assertFalse(rawDocs.single().containsKey("institutionEvidence"), "无结构来源不得签发证据")
        assertFalse(candidateDocs.single().containsKey("institutionEvidence"), "无证据不得在晋升时凭空产生")
    }

    @Test
    fun `ORCID discovery signs evidence from the unique institution and carries it to CANDIDATE (I-1 I-2 I-3)`() {
        val (_, raw, candidate) = discoverOrcidAndCapture(listOf("Test University"), "solo@univ.edu")

        val token = raw["institutionEvidence"]
        assertTrue(
            token is String && Regex("ORCID:[0-9a-f]{64}").matches(token),
            "01b 的唯一机构必须签发规范 token（ORCID:<64位小写十六进制>），实际: $token"
        )
        assertEquals(token, candidate["institutionEvidence"], "晋升必须原样透传证据")
    }

    @Test
    fun `ORCID discovery writes no evidence when the record lists two institutions (I-1 I-2)`() {
        val (_, raw, candidate) = discoverOrcidAndCapture(
            listOf("Seoul National University", "Korea University"), "multi@univ.edu")

        assertFalse(raw.containsKey("institutionEvidence"), "多机构无唯一机构时不得签发证据")
        assertFalse(candidate.containsKey("institutionEvidence"), "晋升不得凭空产生证据")
    }

    /** 02：一份「单机构 + 三证齐全」的已存档案（JATS 论文来源），字段与 ES 文档一一对应。 */
    private fun storedExternalIds(
        pmcId: String? = "PMC1",
        doi: String? = "10.0/PMC1",
        orcid: String? = "0000-0001",
        openAlexAuthorId: String? = "A5023888391"
    ): String = objectMapper.writeValueAsString(
        listOfNotNull(
            pmcId?.let { "pmcId" to it },
            doi?.let { "doi" to it },
            orcid?.let { "orcid" to it },
            openAlexAuthorId?.let { "openAlexAuthorId" to it }
        ).toMap()
    )

    private fun storedJatsProfile(
        orcidKey: String = "0000-0001",
        externalIds: String = storedExternalIds(),
        proofOrcid: String = "0000-0001",
        proofOpenAlexAuthorId: String? = "A5023888391"
    ): ExpertProfile = ExpertProfile(
        esDocId = "EMAIL-jats1", orcidId = orcidKey, email = "su.kim@snu.ac.kr",
        givenNames = "Su", familyNames = "Kim", country = "Republic of Korea",
        keyword = null, employment = null, institution = "Seoul National University",
        institutionType = "education", dataSource = "EUROPE_PMC", externalIds = externalIds,
        identityVerification = DiscoveryIdentity.verified(
            "su.kim@snu.ac.kr", "Su", "Kim", "JATS_SHA256:" + "a".repeat(64), proofOrcid, proofOpenAlexAuthorId)
    )

    @Test
    fun `institution evidence token binds the fixed NUL-separated input order (I-1)`() {
        // 下游契约（child 03）：token 只认 `来源种类:<64位小写SHA256>`；输入字段与顺序即 token 版本。
        // 这里逐字钉死一份输入 → 期望值，任何字段/顺序改动都会让旧 token 全部失效并被此测试暴露。
        val profile = storedJatsProfile()

        val token = DiscoveryIdentity.institutionEvidence(profile, DiscoveryIdentity.EVIDENCE_SOURCE_JATS)

        assertEquals("JATS:38473ba167e1e5703c47eed9263eda9ad2e7a473854a8422c0a7be320780721c", token)
        assertTrue(
            DiscoveryIdentity.validInstitutionEvidence(profile.copy(institutionEvidence = token)),
            "签发出来的 token 必须能被唯一验签函数重算通过"
        )
    }

    @Test
    fun `institution evidence is never signed or accepted while stored ids conflict (I-2)`() {
        val profile = storedJatsProfile()
        val token = DiscoveryIdentity.institutionEvidence(profile, DiscoveryIdentity.EVIDENCE_SOURCE_JATS)

        // (1) 线上反例形状：真实 ORCID 主键与 externalIds.orcid 冲突 → 不得把论文机构签给这个主键。
        val conflictingKey = profile.copy(orcidId = "0000-0002-1111-2222")
        assertNull(
            DiscoveryIdentity.institutionEvidence(conflictingKey, DiscoveryIdentity.EVIDENCE_SOURCE_JATS),
            "主键 ORCID 与 externalIds.orcid 冲突时不得签发"
        )
        assertFalse(
            DiscoveryIdentity.validInstitutionEvidence(conflictingKey.copy(institutionEvidence = token)),
            "冲突档案带着旧 token 也不能通过验签"
        )
        // (2) 身份凭证里的 ORCID 与 externalIds.orcid 冲突。
        assertNull(
            DiscoveryIdentity.institutionEvidence(
                storedJatsProfile(proofOrcid = "0000-0009-9999-9999"), DiscoveryIdentity.EVIDENCE_SOURCE_JATS),
            "凭证 ORCID 与 externalIds.orcid 冲突时不得签发"
        )
        // (3) OpenAlex 作者 ID 冲突。
        assertNull(
            DiscoveryIdentity.institutionEvidence(
                storedJatsProfile(proofOpenAlexAuthorId = "A9999999999"), DiscoveryIdentity.EVIDENCE_SOURCE_JATS),
            "凭证作者 ID 与 externalIds.openAlexAuthorId 冲突时不得签发"
        )
        // (4) 各来源必需的来源 ID：JATS 必须 pmcId；OPENALEX 必须作者 ID 且 doi/pmcId 至少一项；ORCID 必须 externalIds.orcid。
        assertNull(
            DiscoveryIdentity.institutionEvidence(
                profile.copy(externalIds = storedExternalIds(pmcId = null)), DiscoveryIdentity.EVIDENCE_SOURCE_JATS),
            "JATS 缺 externalIds.pmcId 不得签发"
        )
        assertNull(
            DiscoveryIdentity.institutionEvidence(
                profile.copy(externalIds = storedExternalIds(pmcId = null, doi = null)),
                DiscoveryIdentity.EVIDENCE_SOURCE_OPENALEX),
            "OPENALEX 缺 doi/pmcId 不得签发"
        )
        assertNull(
            DiscoveryIdentity.institutionEvidence(
                profile.copy(externalIds = storedExternalIds(openAlexAuthorId = null)),
                DiscoveryIdentity.EVIDENCE_SOURCE_OPENALEX),
            "OPENALEX 缺 externalIds.openAlexAuthorId 不得签发"
        )
        assertNull(
            DiscoveryIdentity.institutionEvidence(
                profile.copy(externalIds = storedExternalIds(orcid = null)), DiscoveryIdentity.EVIDENCE_SOURCE_ORCID),
            "ORCID 缺 externalIds.orcid 不得签发"
        )
        // (5) 来源种类不在词表内（例如 SBIR 导入）→ 不签发，绝不按 dataSource 或旧机构文本补签。
        assertNull(DiscoveryIdentity.institutionEvidence(profile, "SBIR"))
        // (6) 身份未证实 / 机构为空 → 不签发（也不写 false/UNVERIFIED）。
        assertNull(
            DiscoveryIdentity.institutionEvidence(
                profile.copy(identityVerification = null), DiscoveryIdentity.EVIDENCE_SOURCE_JATS)
        )
        assertNull(
            DiscoveryIdentity.institutionEvidence(profile.copy(institution = null), DiscoveryIdentity.EVIDENCE_SOURCE_JATS)
        )
    }

    @Test
    fun `institution evidence stops verifying when the displayed institution changes (I-2)`() {
        val profile = storedJatsProfile()
        val signed = profile.copy(
            institutionEvidence = DiscoveryIdentity.institutionEvidence(profile, DiscoveryIdentity.EVIDENCE_SOURCE_JATS)
        )

        assertTrue(DiscoveryIdentity.validInstitutionEvidence(signed), "签发后必须自洽")
        assertFalse(
            DiscoveryIdentity.validInstitutionEvidence(signed.copy(institution = "Korea University")),
            "机构改值后旧证明必须失效"
        )
        assertFalse(DiscoveryIdentity.validInstitutionEvidence(signed.copy(country = "Japan")), "国家改值后必须失效")
        assertFalse(
            DiscoveryIdentity.validInstitutionEvidence(signed.copy(institutionType = "company")),
            "机构类型改值后必须失效"
        )
        assertFalse(
            DiscoveryIdentity.validInstitutionEvidence(signed.copy(institutionEvidence = "ORCID:" + "0".repeat(64))),
            "来源种类不得被改写"
        )
        // 旧文档 / 无证据档案：null 或空值都是不合格，绝不默认通过。
        assertFalse(DiscoveryIdentity.validInstitutionEvidence(profile), "无证据档案不得默认通过")
        assertFalse(DiscoveryIdentity.validInstitutionEvidence(profile.copy(institutionEvidence = "")))
    }
    @Test
    fun `sample sync binds real execution inside reused workers and preserves extraction business results`() {
        val samples = SampleCaptureAcceptance.area("samples")
        val http = SampleCaptureAcceptance.FulltextFixture()
        val source = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(source).`when`(openAlexProvider).getIfAvailable()
        Mockito.doReturn("OPENALEX").`when`(source).sourceName
        Mockito.doReturn("FULLTEXT").`when`(source).emailExtractionMethod
        Mockito.doReturn(100).`when`(source).maxPapersPerSource
        val papers = listOf("pdf", "html", "xml", "403").map { SampleCaptureAcceptance.paper("sync-$it") }
        Mockito.doReturn(PaperSearchResult(papers, null, papers.size.toLong())).`when`(source)
            .searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())
        Mockito.doAnswer { invocation -> http.extract(invocation.getArgument(0)) }.`when`(source)
            .extractAuthorEmails(Mockito.any(PaperMetadata::class.java) ?: papers.first())
        Mockito.doReturn(777777L).`when`(progressStore).getCurrentExecutionId(Mockito.anyString())
        val criteria = PaperSearchCriteria(sources = listOf("OPENALEX"))
        val pool = Executors.newFixedThreadPool(2)
        val rows = mutableListOf<Map<String, Any?>>()
        try {
            for (concurrency in listOf(1, 2)) {
                val props = discoveryProperties.copy(fetchConcurrency = concurrency, includeRawScan = false)
                val start = http.requests.size
                val disabledStarted = System.nanoTime()
                val disabled = createService(props, pool).discover(criteria, "TEST", 9001, false)
                val disabledNanos = System.nanoTime() - disabledStarted
                val disabledRequests = http.requests.drop(start)
                val before = http.requests.size
                val enabledStarted = System.nanoTime()
                val enabled = createService(props, pool, sampleCapture = SampleCaptureAcceptance.capture(samples))
                    .discover(criteria, "TEST", 9001, false)
                val enabledNanos = System.nanoTime() - enabledStarted
                val enabledRequests = http.requests.drop(before)
                val expected = disabled.stats.bySource.getValue("OPENALEX")
                val actual = enabled.stats.bySource.getValue("OPENALEX")
                // Timings are deliberately excluded; every business funnel and failure field is compared.
                val expectedJson = objectMapper.valueToTree<com.fasterxml.jackson.databind.node.ObjectNode>(expected).apply { remove("elapsedMs") }
                val actualJson = objectMapper.valueToTree<com.fasterxml.jackson.databind.node.ObjectNode>(actual).apply { remove("elapsedMs") }
                assertEquals(expectedJson, actualJson)
                assertEquals(disabledRequests.sorted(), enabledRequests.sorted())
                assertEquals(4, enabledRequests.size)
                rows += mapOf("concurrency" to concurrency, "equal" to (expectedJson == actualJson),
                    "requestsEqual" to (disabledRequests.sorted() == enabledRequests.sorted()),
                    "newNetworkRequests" to (enabledRequests.size - disabledRequests.size),
                    "disabledElapsedNanos" to disabledNanos, "enabledElapsedNanos" to enabledNanos)
            }
            val capture = SampleCaptureAcceptance.capture(samples)
            // Reuse those same executor threads with another execution, then no execution at all.
            val service = createService(discoveryProperties.copy(fetchConcurrency = 2), pool, sampleCapture = capture)
            service.discover(criteria, "TEST", 9011, false)
            val sampleCount = SampleCaptureAcceptance.manifests(samples).size
            service.discover(criteria, "TEST", null, false)
            assertEquals(sampleCount, SampleCaptureAcceptance.manifests(samples).size)
            assertNull(pool.submit<Any?> {
                DiscoverySampleCapture.beginAttempt(DiscoverySampleAttemptKind.PDF_URL, "outside")
            }.get(5, TimeUnit.SECONDS))
        } finally { pool.shutdownNow() }
        val manifests = SampleCaptureAcceptance.manifests(samples).filter { it.second.context.entry == DiscoverySampleEntry.SYNC }
        val mismatches = manifests.count { (path, sample) ->
            path.parent.fileName.toString() != sample.context.executionId.toString() ||
                sample.context.executionId !in listOf(9001L, 9011L) || sample.context.sourceBatchNumber != 1
        }
        assertEquals(0, mismatches)
        assertEquals(setOf(9001L, 9011L), manifests.map { it.second.context.executionId }.toSet())
        // Concurrent store contention may skip observations; it must never relabel the ones retained.
        assertTrue(manifests.size in 5..8)
        val bytes = manifests.map { (path, sample) ->
            val attempt = sample.attempts.single()
            val expected = http.bodies[sample.paper.title.substringAfterLast('-')]
            val equal = expected?.let {
                it.contentEquals(Files.readAllBytes(path.resolve(attempt.bodyFile!!))) &&
                    DiscoverySampleJson.hash(it) == attempt.bodySha256
            }
            if (expected != null) assertEquals(true, equal)
            else {
                assertEquals(403, attempt.httpStatus)
                assertEquals(DiscoverySampleBodyStatus.NOT_AVAILABLE, attempt.bodyStatus)
            }
            assertEquals("EXTRACTION", sample.stage)
            mapOf("executionId" to sample.context.executionId, "sample" to path.toString(),
                "kind" to attempt.kind, "httpStatus" to attempt.httpStatus, "bodyStatus" to attempt.bodyStatus,
                "bodyHashEqual" to equal, "stage" to sample.stage)
        }
        Mockito.verify(progressStore, Mockito.never()).getCurrentExecutionId(Mockito.anyString())
        SampleCaptureAcceptance.record("sync", mapOf("executionId" to 9001, "crossExecutionMixups" to mismatches,
            "businessComparisons" to rows, "samples" to bytes, "identityExtractionVersion" to DiscoveryIdentity.EXTRACTION_VERSION))
    }

    @Test
    fun `sample scope rejects other sources invalid queue context and preserves business exceptions`() {
        val root = SampleCaptureAcceptance.area("source-separation")
        val capture = SampleCaptureAcceptance.capture(root)
        val service = createService(sampleCapture = capture)
        val paper = SampleCaptureAcceptance.paper("other-source").copy(source = "EUROPE_PMC")
        DiscoveryMockHelper.stubSearchPapers(europePmc, PaperSearchResult(listOf(paper), null, 1))
        DiscoveryMockHelper.stubExtractAuthorEmails(europePmc, emptyList())
        val otherCriteria = PaperSearchCriteria(sources = listOf("EUROPE_PMC"))
        val disabledOther = createService().discover(otherCriteria, "TEST", 9001, false)
        val enabledOther = service.discover(otherCriteria, "TEST", 9001, false)
        val otherEqual = disabledOther.stats.bySource.getValue("EUROPE_PMC").copy(elapsedMs = 0) ==
            enabledOther.stats.bySource.getValue("EUROPE_PMC").copy(elapsedMs = 0)
        assertTrue(otherEqual)
        assertTrue(SampleCaptureAcceptance.manifests(root).isEmpty())
        val source = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(source).`when`(openAlexProvider).getIfAvailable()
        Mockito.doReturn("OPENALEX").`when`(source).sourceName
        Mockito.doReturn("FULLTEXT").`when`(source).emailExtractionMethod
        val outcome = EmailExtractionOutcome(listOf(
            AuthorEmail("one@example.invalid", null, "Lee", true, null, null),
            AuthorEmail("two@example.invalid", "Ada", null, false, null, null)), "TEST")
        Mockito.doReturn(outcome).`when`(source)
            .extractAuthorEmails(Mockito.any(PaperMetadata::class.java) ?: paper)
        val envelope = ownershipEnvelope(paper.copy(source = "OPENALEX"))
        for (context in listOf(null, DiscoverySampleContext(-1, "OPENALEX", DiscoverySampleEntry.QUEUE, null, 1),
            DiscoverySampleContext(0, "OPENALEX", DiscoverySampleEntry.QUEUE, null, 1),
            DiscoverySampleContext(9002, "EUROPE_PMC", DiscoverySampleEntry.QUEUE, null, 1))) {
            assertTrue(service.extractQueuedItem(envelope, PaperSearchCriteria(), 2, 1048576, context) is QueuedItemExtraction.Extracted)
        }
        assertTrue(SampleCaptureAcceptance.manifests(root).isEmpty())
        val valid = DiscoverySampleContext(9002, "OPENALEX", DiscoverySampleEntry.QUEUE, null, 1)
        service.extractQueuedItem(envelope, PaperSearchCriteria(), 2, 1048576, valid)
        val sample = SampleCaptureAcceptance.manifests(root).single().second
        assertEquals(2, sample.unresolvedAuthorEmailCount)
        assertEquals(1, SampleCaptureAcceptance.manifests(root).size, "multiple authors still represent one paper")
        assertEquals(outcome, sample.outcome, "capture precedes, and must not change, queue identity stamping")
        Mockito.doThrow(IllegalStateException("original-business-failure")).`when`(source)
            .extractAuthorEmails(Mockito.any(PaperMetadata::class.java) ?: paper)
        val failedEnvelope = ownershipEnvelope(paper.copy(source = "OPENALEX", title = "business-error"))
        val failed = service.extractQueuedItem(failedEnvelope, PaperSearchCriteria(), 2, 1048576, valid) as QueuedItemExtraction.Failed
        assertEquals("original-business-failure", failed.reason)
        assertTrue(failed.retryable)
        assertEquals(IllegalStateException::class.java.name,
            SampleCaptureAcceptance.manifests(root).single { it.second.paper.title == "business-error" }.second.extractionExceptionClass)
        SampleCaptureAcceptance.record("other-source", mapOf("newSamples" to
            SampleCaptureAcceptance.manifests(root).count { it.second.paper.source != "OPENALEX" }, "equal" to otherEqual))
        SampleCaptureAcceptance.record("invalid-context-and-exceptions", mapOf("unresolvedAuthorEmailCount" to sample.unresolvedAuthorEmailCount,
            "paperSamples" to 1, "businessFailure" to failed.reason, "retryable" to failed.retryable))
    }
    @Test
    fun `sample IO failure cannot commit synchronous checkpoint over Apollo reserve or activate failure`() {
        val rows = linkedMapOf<String, Any?>()
        for (failure in listOf("reserve-failure", "activate-failure")) {
            val results = mutableListOf<Map<String, Any?>>()
            for (sampling in listOf(false, true)) {
                val fault = SampleCaptureAcceptance.ApolloFault(failure, 9001)
                val store = SampleCaptureAcceptance.failingStore("apollo-sync-$failure-$sampling")
                val source = Mockito.mock(OpenAlexDataSource::class.java)
                Mockito.doReturn(source).`when`(openAlexProvider).getIfAvailable()
                Mockito.doReturn("OPENALEX").`when`(source).sourceName
                Mockito.doReturn("FULLTEXT").`when`(source).emailExtractionMethod
                Mockito.doReturn(100).`when`(source).maxPapersPerSource
                val paper = SampleCaptureAcceptance.paper("apollo-sync-$failure")
                Mockito.doReturn(PaperSearchResult(listOf(paper), "NEXT-UNCOMMITTED", 1)).`when`(source)
                    .searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())
                Mockito.doReturn(EmailExtractionOutcome(listOf(
                    AuthorEmail("ada@example.invalid", "Ada", "Lee", false, null, null)), "TEST"))
                    .`when`(source).extractAuthorEmails(Mockito.any(PaperMetadata::class.java) ?: paper)
                DiscoveryMockHelper.stubValidateEmail(emailValidationService, "ada@example.invalid", EmailValidationResult(3, true))
                DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
                DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)
                val rawDocuments = mutableListOf<Map<String, Any?>>()
                Mockito.doAnswer { invocation ->
                    fault.events += "RAW"
                    rawDocuments += invocation.getArgument<Map<String, Any?>>(1)
                    true
                }.`when`(indexWriterService).indexToRaw(Mockito.anyString(), Mockito.anyMap())
                val service = createService(props = discoveryProperties.copy(openAlexSearchRecoveryDelays = emptyList()),
                    verificationRegistration = fault.registration,
                    sampleCapture = if (sampling) DiscoverySampleCapture(store) else null)
                installInMemoryCursorStore()
                storedCheckpoints.clear()
                val criteria = PaperSearchCriteria(sources = listOf("OPENALEX"))
                val result = service.discover(criteria, "TEST", 9001, false)
                val stats = result.stats.bySource.getValue("OPENALEX")
                val checkpoint = storedCheckpointFor("OPENALEX", criteria)
                val committed = checkpoint.cursor == "NEXT-UNCOMMITTED" || checkpoint.exhausted
                assertFalse(committed)
                assertEquals(1, stats.failureReasons["VERIFICATION_REGISTRATION_FAILED"])
                assertFalse(stats.failureReasons.containsKey("IO_ERROR"))
                assertEquals(if (sampling) 1 else 0, SampleCaptureAcceptance.ioErrors(store))
                assertEquals(if (failure == "reserve-failure") listOf("reserve") else listOf("reserve", "RAW", "activate"), fault.events)
                if (failure == "reserve-failure") {
                    assertTrue(rawDocuments.isEmpty())
                    assertNull(fault.reserved)
                } else {
                    assertEquals(1, rawDocuments.size)
                    assertTrue(fault.recoverable())
                    assertEquals(9001L, fault.reserved!!.item!!.ownerExecutionId)
                    assertEquals("OPENALEX", fault.reserved!!.item!!.sourceName)
                }
                results += mapOf("rawWrites" to rawDocuments.size, "activated" to
                    (fault.reserved?.item?.activatedAt?.let { 1 } ?: 0), "checkpointCommitted" to committed,
                    "reservedRecoverable" to fault.recoverable(), "events" to fault.events.toList(),
                    "failureReasons" to stats.failureReasons.toMap(), "processed" to stats.papersSearched,
                    "indexed" to stats.indexed, "stopReason" to stats.stopReason,
                    "diagnosticIoErrors" to SampleCaptureAcceptance.ioErrors(store))
            }
            val disabled = results.first().filterKeys { it != "diagnosticIoErrors" }
            val enabled = results.last().filterKeys { it != "diagnosticIoErrors" }
            assertEquals(disabled, enabled)
            rows[failure] = results.last() + mapOf("equal" to (disabled == enabled), "decision" to
                if ((results.last()["diagnosticIoErrors"] as Int) > 0) DiscoverySampleDecision.IO_ERROR else null)
        }
        SampleCaptureAcceptance.recordApollo("sync", rows)
    }

    @Test
    fun `arxiv discovery writes disciplineProfile arxivPrimaryCategory and enrichment merges without dropping it`() {
        val paper = PaperMetadata(
            pmcId = null, pmid = null, doi = "arXiv:2601.12345", title = "Silicon photonics modulator",
            pubYear = 2026, journal = "arXiv",
            authors = listOf(PaperAuthor("Ada", "Lee", "0000-0002-1825-0097", null, openAlexAuthorId = "A9001")),
            source = "ARXIV", primaryCategory = "physics.optics"
        )
        val arxivSource = Mockito.mock(ArxivDataSource::class.java)
        Mockito.doReturn("ARXIV").`when`(arxivSource).sourceName
        Mockito.doReturn("PDF_PARSE").`when`(arxivSource).emailExtractionMethod
        Mockito.doReturn(10).`when`(arxivSource).maxPapersPerSource
        Mockito.doReturn(PaperSearchResult(listOf(paper), null, 1)).`when`(arxivSource)
            .searchPapers(Mockito.any(PaperSearchCriteria::class.java) ?: PaperSearchCriteria())
        Mockito.doReturn(
            EmailExtractionOutcome(
                listOf(
                    AuthorEmail(
                        email = "ada.lee@ox.ac.uk", givenNames = "Ada", familyNames = "Lee",
                        isCorresponding = true, affiliation = "University of Oxford",
                        orcidId = "0000-0002-1825-0097", openAlexAuthorId = "A9001",
                        identityEvidence = "PDF_LAYOUT_SHA256:" + "a".repeat(64)
                    )
                ),
                "PDF_PARSE"
            )
        ).`when`(arxivSource).extractAuthorEmails(Mockito.any(PaperMetadata::class.java) ?: paper)
        Mockito.doReturn(arxivSource).`when`(arxivProvider).getIfAvailable()
        DiscoveryMockHelper.stubValidateEmail(emailValidationService, "ada.lee@ox.ac.uk", EmailValidationResult(3, true))
        DiscoveryMockHelper.stubEsDedupSearch(restTemplate, 0)
        DiscoveryMockHelper.stubEligibilityTrue(eligibilityService)
        val rawDocs = mutableListOf<Map<String, Any?>>()
        Mockito.doAnswer { invocation ->
            rawDocs += invocation.getArgument<Map<String, Any?>>(1)
            true
        }.`when`(indexWriterService).indexToRaw(Mockito.anyString(), Mockito.anyMap())

        val service = createService()
        service.discover(PaperSearchCriteria(sources = listOf("ARXIV"), subjectScope = SubjectScopeCatalog.RND_TARGET), "TEST", 77L, false)

        assertEquals(1, rawDocs.size)
        val writtenDp = rawDocs.single()["disciplineProfile"] as? Map<*, *>
        assertNotNull(writtenDp)
        assertEquals("physics.optics", writtenDp!!["arxivPrimaryCategory"])

        // Now enrich the same profile via OpenAlex and verify arxivPrimaryCategory is preserved in merged ES update
        val oa = Mockito.mock(OpenAlexDataSource::class.java)
        Mockito.doReturn(oa).`when`(openAlexProvider).getIfAvailable()
        val oaProfile = com.weibo.talentintroduction.expert.domain.ExpertDisciplineProfile(
            primaryFieldId = "31", primarySubfieldId = "3107",
            targetFieldShare = 0.9, medicineShare = 0.0, researchSubfieldIds = listOf("3107")
        )
        Mockito.doReturn(
            mapOf(
                "A9001" to EnrichmentOutcome.Success(
                    AuthorEnrichment(
                        hIndex = 18, citationCount = 900, worksCount = 45,
                        topics = listOf("Silicon Photonics"),
                        disciplineCategory = "STEM", lastPublicationYear = 2026,
                        researchFieldIds = listOf("31"), disciplineProfile = oaProfile
                    )
                )
            )
        ).`when`(oa).batchEnrichByAuthorIds(listOf("A9001"), RequestKind.HISTORY_ENRICHMENT)

        val updateBodies = mutableListOf<Map<*, *>>()
        Mockito.doAnswer { invocation ->
            val url = invocation.getArgument<String>(0)
            val method = invocation.getArgument<HttpMethod>(1)
            if (method == HttpMethod.HEAD) {
                if (url.contains("orcid_info/_doc/")) ResponseEntity.ok<Void>(null)
                else throw HttpClientErrorException(HttpStatus.NOT_FOUND)
            } else {
                val entity = invocation.getArgument<HttpEntity<*>>(2)
                updateBodies += entity.body as Map<*, *>
                ResponseEntity.ok(objectMapper.readTree("""{"result":"updated"}"""))
            }
        }.`when`(restTemplate).exchange(
            Mockito.anyString(), Mockito.any(HttpMethod::class.java), Mockito.any(), Mockito.any(Class::class.java)
        )

        val existing = com.weibo.talentintroduction.expert.domain.ExpertProfile(
            esDocId = "EMAIL-ada", orcidId = "EMAIL-ada", email = "ada.lee@ox.ac.uk",
            givenNames = "Ada", familyNames = "Lee", country = "GB", keyword = null, employment = null,
            externalIds = """{"openAlexAuthorId":"A9001"}""",
            disciplineProfile = com.weibo.talentintroduction.expert.domain.ExpertDisciplineProfile(
                arxivPrimaryCategory = "physics.optics"
            )
        )
        val outcomes = service.enrichProfiles(listOf(existing), RequestKind.HISTORY_ENRICHMENT)
        assertTrue(outcomes["EMAIL-ada"] is ProfileEnrichmentOutcome.Success)
        val mergedDoc = (updateBodies.single()["doc"] as Map<*, *>)["disciplineProfile"] as Map<*, *>
        assertEquals("31", mergedDoc["primaryFieldId"])
        assertEquals("3107", mergedDoc["primarySubfieldId"])
        assertEquals(0.9, mergedDoc["targetFieldShare"])
        assertEquals("physics.optics", mergedDoc["arxivPrimaryCategory"])
    }
}
