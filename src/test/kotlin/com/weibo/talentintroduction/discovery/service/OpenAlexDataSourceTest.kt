package com.weibo.talentintroduction.discovery.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.weibo.talentintroduction.config.OpenAlexBudgetDeferredException
import com.weibo.talentintroduction.config.OpenAlexMeteredDestinations
import com.weibo.talentintroduction.config.OpenAlexProperties
import com.weibo.talentintroduction.config.OpenAlexRequestPolicy
import com.weibo.talentintroduction.config.PdfExtractionProperties
import com.weibo.talentintroduction.config.Permit
import com.weibo.talentintroduction.config.PolicyTimeSource
import com.weibo.talentintroduction.config.RequestKind
import com.weibo.talentintroduction.discovery.domain.AuthorEmail
import com.weibo.talentintroduction.discovery.domain.EmailExtractionOutcome
import com.weibo.talentintroduction.discovery.domain.PaperAuthor
import com.weibo.talentintroduction.discovery.domain.PaperMetadata
import com.weibo.talentintroduction.discovery.domain.PaperSearchCriteria
import com.weibo.talentintroduction.discovery.domain.SubjectScopeCatalog
import com.weibo.talentintroduction.discovery.domain.resolvedFulltextObtained
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.mockito.invocation.InvocationOnMock
import org.springframework.http.HttpEntity
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.http.client.ClientHttpResponse
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.HttpServerErrorException
import org.springframework.web.client.ResponseExtractor
import org.springframework.web.client.RestTemplate
import java.net.URI
import java.time.Instant
import com.weibo.talentintroduction.config.SlowHttpServer
import com.weibo.talentintroduction.config.UnpaywallProperties
import com.weibo.talentintroduction.config.BoundedFulltextHttp

class OpenAlexDataSourceTest {
    @Test fun `guard rechecks after actual policy rate wait and retry never dispatches cancelled work`() {
        assertTrue(academicDispatchCancellation(true).contains("cancelDuringWait=true"))
    }
    private val restTemplate = Mockito.mock(RestTemplate::class.java)
    private val europePmc = Mockito.mock(EuropePmcDataSource::class.java)
    private val pdfExtractor = Mockito.mock(PdfEmailExtractor::class.java)
    private val unpaywallClient = Mockito.mock(UnpaywallClient::class.java)
    private val downloadAttempts = mutableListOf<String>()
    private val downloadDeadlines = mutableListOf<Instant>()
    private val properties = OpenAlexProperties(
        enabled = true,
        politeEmail = "",
        baseUrl = "https://api.openalex.org",
        requestDelayMs = 0
    )
    private val mapper = ObjectMapper()

    /**
     * Keeps the shared quota policy off the wall clock so no test pays a real rate-limit sleep.
     * 共享账本按 UTC 时刻记账，因此 sleep 必须同时推进 `now`（否则限速槽永远追不上）。
     */
    private class TestTimeSource : PolicyTimeSource {
        private var current: Instant = Instant.parse("2026-09-21T02:41:17Z")

        override fun now(): Instant = current

        override fun sleep(ms: Long) {
            current = current.plusMillis(ms)
        }
    }

    /** I-5：测试可控的补全待办数（生产由共享账本读取 expert_academic_enrichment_job）。 */
    private val budgetStore = com.weibo.talentintroduction.config.InMemoryOpenAlexBudgetStore()
    private val policy = OpenAlexRequestPolicy(properties, TestTimeSource(), budgetStore)
    private val dataSource = OpenAlexDataSource(restTemplate, properties, europePmc, pdfExtractor, unpaywallClient, policy)

    @Test
    fun `searchPapers parses OpenAlex works response`() {
        val sampleJson = javaClass.classLoader
            .getResource("openalex/works-response-sample.json")!!.readText()
        val response = mapper.readTree(sampleJson)

        Mockito.`when`(
            restTemplate.exchange(Mockito.anyString(), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        ).thenReturn(ResponseEntity.ok(response))

        val criteria = PaperSearchCriteria(keywords = listOf("deep learning"))
        val result = dataSource.searchPapers(criteria)

        assertEquals(1, result.papers.size)
        assertEquals("AoE/EDE5MzM5NTMy", result.nextCursor)
        assertEquals(2L, result.totalResults)

        val paper = result.papers[0]
        assertEquals("OPENALEX", paper.source)
        assertEquals("PMC9876543", paper.pmcId)
        assertEquals("36543210", paper.pmid)
        assertEquals("10.1038/s41586-024-00001-2", paper.doi)
        assertEquals("Deep Learning for Climate Prediction", paper.title)
        assertEquals(2024, paper.pubYear)
        assertEquals("Nature", paper.journal)
        assertEquals(2, paper.authors.size)

        assertEquals("John", paper.authors[0].givenNames)
        assertEquals("Smith", paper.authors[0].familyNames)
        assertEquals("0000-0001-2345-6789", paper.authors[0].orcidId)
        assertEquals("University of Oxford", paper.authors[0].affiliation)
        assertTrue(paper.authors[0].isCorresponding)
        assertEquals("education", paper.authors[0].institutionType)
        assertEquals("Alice", paper.authors[1].givenNames)
        assertEquals("Jones", paper.authors[1].familyNames)
        assertNull(paper.authors[1].orcidId)
        assertEquals("company", paper.authors[1].institutionType)
    }

    @Test
    fun `PMC routing accepts only approved exact ids and structured landing pages`() {
        val loader = javaClass.classLoader
        val fixture = java.util.zip.ZipInputStream(
            requireNotNull(loader.getResourceAsStream("discovery/xml-route-recall.zip"))
        ).use { zip ->
            generateSequence { zip.nextEntry }.first {
                it.name.endsWith("round2/openalex-pmc-work.json")
            }.let { zip.readBytes() }
        }
        val original = mapper.readTree(fixture)
        val cases = listOf(
            original.deepCopy<com.fasterxml.jackson.databind.node.ObjectNode>().apply {
                putObject("ids").put("pmcid", "PMC123")
                putArray("locations")
            } to "PMC123",
            original.deepCopy<com.fasterxml.jackson.databind.node.ObjectNode>().apply {
                putObject("ids").put("pmcid", "")
                putArray("locations").addObject().put("landing_page_url", "https://pmc.ncbi.nlm.nih.gov/articles/PMC7759461/?report=1")
            } to "PMC7759461",
            original.deepCopy<com.fasterxml.jackson.databind.node.ObjectNode>().apply {
                putObject("ids").put("pmcid", "")
                putArray("locations").addObject().put("landing_page_url", "https://europepmc.org/articles/PMC123")
            } to "PMC123",
            original.deepCopy<com.fasterxml.jackson.databind.node.ObjectNode>().apply {
                putObject("ids").put("pmcid", "")
                putArray("locations").addObject().put("landing_page_url", "PMC123")
            } to null,
            original.deepCopy<com.fasterxml.jackson.databind.node.ObjectNode>().apply {
                putObject("ids").put("pmcid", "")
                putArray("locations").addObject().put("landing_page_url", "https://europepmc.org.evil/articles/PMC123")
            } to null,
            original.deepCopy<com.fasterxml.jackson.databind.node.ObjectNode>().apply {
                putObject("ids").put("pmcid", "")
                putArray("locations").addObject().put("landing_page_url", "https://example.org/article?pmc=PMC123")
            } to null,
            original.deepCopy<com.fasterxml.jackson.databind.node.ObjectNode>().apply {
                putObject("ids").put("pmcid", "PMC111")
                putArray("locations").addObject().put("landing_page_url", "https://europepmc.org/articles/PMC222")
            } to null
        )
        for ((work, expected) in cases) {
            stubWorksResponse("""{"meta":{"count":1},"results":[${mapper.writeValueAsString(work)}]}""")
            val result = dataSource.searchPapers(PaperSearchCriteria())
            assertEquals(expected, result.papers.single().pmcId)
        }
        Mockito.verify(restTemplate, Mockito.times(cases.size)).exchange(
            Mockito.anyString(), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
        assertTrue(fixture.isNotEmpty(), "The exact archived metadata drives route parsing")
    }

    @Test
    fun `OpenAlex comma names require one unambiguous nonempty pair`() {
        stubWorksResponse(
            """{"meta":{"count":1},"results":[{"authorships":[
              {"author":{"display_name":"Jakubův, Jan"}},
              {"author":{"display_name":"Jane Doe"}},
              {"author":{"display_name":"Family, Given, Middle"}},
              {"author":{"display_name":", Empty"}},
              {"author":{"display_name":"Family, "}}
            ]}]}"""
        )
        val authors = dataSource.searchPapers(PaperSearchCriteria()).papers.single().authors
        assertEquals("Jan", authors[0].givenNames)
        assertEquals("Jakubův", authors[0].familyNames)
        assertEquals("Jane", authors[1].givenNames)
        assertEquals("Doe", authors[1].familyNames)
        for (ambiguous in authors.drop(2)) {
            assertNull(ambiguous.givenNames)
            assertNull(ambiguous.familyNames)
        }
    }

    @Test
    fun `enrichAuthor returns academic metrics`() {
        val sampleJson = javaClass.classLoader
            .getResource("openalex/author-response-sample.json")!!.readText()
        val response = mapper.readTree(sampleJson)

        Mockito.`when`(
            restTemplate.exchange(Mockito.anyString(), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        ).thenReturn(ResponseEntity.ok(response))

        val result = dataSource.enrichAuthor("A1234567")
        assertNotNull(result)
        assertEquals(18, result!!.hIndex)
        assertEquals(1200, result.citationCount)
        assertEquals(45, result.worksCount)
        assertEquals("nonprofit", result.institutionType)
        // I1-1/I1-2：最大有产出 year = 2010；2022 的 works_count = 0 不算发表年，不得选它。
        assertEquals(2010, result.lastPublicationYear)
    }

    @Test
    fun `enrichAuthor lastPublicationYear is max works_count year regardless of array order (I1-1)`() {
        // 数组为降序：2022 在前、2018 在后，且含一个 works_count = 0 的更大年份 2025。
        // I1-1：取所有 works_count > 0 的 year 最大值（=2022），不得取数组首项。
        // I1-2：2025 的 works_count = 0 不算发表年。
        stubAuthorEnrichment(
            """{"works_count":1,"cited_by_count":1,"summary_stats":{"h_index":1},"topics":[],
               "counts_by_year":[
                 {"year":2022,"works_count":2,"oa_works_count":0,"cited_by_count":10},
                 {"year":2018,"works_count":5,"oa_works_count":4,"cited_by_count":50},
                 {"year":2025,"works_count":0,"oa_works_count":0,"cited_by_count":99}
               ]}"""
        )
        assertEquals(2022, dataSource.enrichAuthor("A1")!!.lastPublicationYear)
    }

    @Test
    fun `enrichAuthor lastPublicationYear null when counts_by_year missing (I1-3)`() {
        stubAuthorEnrichment("""{"works_count":1,"cited_by_count":1,"summary_stats":{"h_index":1},"topics":[]}""")
        assertNull(dataSource.enrichAuthor("A1")!!.lastPublicationYear)
    }

    @Test
    fun `enrichAuthor lastPublicationYear null when counts_by_year empty (I1-3)`() {
        stubAuthorEnrichment(
            """{"works_count":1,"cited_by_count":1,"summary_stats":{"h_index":1},"topics":[],
               "counts_by_year":[]}"""
        )
        assertNull(dataSource.enrichAuthor("A1")!!.lastPublicationYear)
    }

    @Test
    fun `enrichAuthor lastPublicationYear null when all works_count zero (I1-3)`() {
        stubAuthorEnrichment(
            """{"works_count":1,"cited_by_count":1,"summary_stats":{"h_index":1},"topics":[],
               "counts_by_year":[
                 {"year":2018,"works_count":0,"oa_works_count":0,"cited_by_count":5},
                 {"year":2022,"works_count":0,"oa_works_count":0,"cited_by_count":8}
               ]}"""
        )
        assertNull(dataSource.enrichAuthor("A1")!!.lastPublicationYear)
    }

    @Test
    fun `buildFilter includes is_oa and publication_year`() {
        val response = mapper.readTree("""{"meta":{"count":0,"next_cursor":null},"results":[]}""")
        val urlCaptor = mutableListOf<String>()

        Mockito.`when`(
            restTemplate.exchange(Mockito.anyString(), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        ).thenAnswer { invocation ->
            urlCaptor.add(invocation.arguments[0] as String)
            ResponseEntity.ok(response)
        }

        val criteria = PaperSearchCriteria(
            publicationYearFrom = 2022,
            publicationYearTo = 2025,
            openAccessOnly = true
        )
        dataSource.searchPapers(criteria)

        val url = urlCaptor.single()
        assertTrue(url.contains("is_oa:true"), "Filter should contain is_oa:true")
        assertTrue(url.contains("publication_year:2022-2025"), "Filter should contain year range")
        assertTrue(url.contains("authorships.institutions.country_code:!CN"), "Filter should exclude CN")
        assertTrue(url.contains("authorships.institutions.country_code:!IN"), "Default filter should exclude IN")
    }

    @Test
    fun `buildFilter is byte-identical to pre-change when subjectScope is null`() {
        // I4-2 锚点断言：subjectScope == null 时查询串必须与改动前逐字相同（硬编码字面量，不得用被测代码反算）。
        val response = mapper.readTree("""{"meta":{"count":0,"next_cursor":null},"results":[]}""")
        val urlCaptor = mutableListOf<String>()

        Mockito.`when`(
            restTemplate.exchange(Mockito.anyString(), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        ).thenAnswer { invocation ->
            urlCaptor.add(invocation.arguments[0] as String)
            ResponseEntity.ok(response)
        }

        val criteria = PaperSearchCriteria(
            publicationYearFrom = 2022,
            publicationYearTo = 2025,
            openAccessOnly = true,
            excludeCountries = listOf("CN"),
            subjectScope = null
        )
        dataSource.searchPapers(criteria)

        assertEquals(
            "https://api.openalex.org/works?filter=is_oa:true,publication_year:2022-2025," +
                "authorships.institutions.country_code:!CN&per_page=100&cursor=*",
            urlCaptor.single()
        )
    }

    @Test
    fun `buildFilter appends RND_TARGET field lock after existing parts`() {
        // I4-1/I4-3: RND_TARGET 下原有三段（is_oa、publication_year、country_code:!CN）位置与内容不变，
        // 学科片段追加在其后（硬编码字面量）。
        val response = mapper.readTree("""{"meta":{"count":0,"next_cursor":null},"results":[]}""")
        val urlCaptor = mutableListOf<String>()

        Mockito.`when`(
            restTemplate.exchange(Mockito.anyString(), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        ).thenAnswer { invocation ->
            urlCaptor.add(invocation.arguments[0] as String)
            ResponseEntity.ok(response)
        }

        val criteria = PaperSearchCriteria(
            publicationYearFrom = 2022,
            publicationYearTo = 2025,
            openAccessOnly = true,
            excludeCountries = listOf("CN"),
            subjectScope = SubjectScopeCatalog.RND_TARGET
        )
        dataSource.searchPapers(criteria)

        assertEquals(
            "https://api.openalex.org/works?filter=is_oa:true,publication_year:2022-2025," +
                "authorships.institutions.country_code:!CN,primary_topic.field.id:22|31|17|25|21|15," +
                "primary_topic.subfield.id:!3103|!3106|!3108|!3109" +
                "&per_page=100&cursor=*",
            urlCaptor.single()
        )
    }

    @Test
    fun `searchPapers handles API error gracefully`() {
        Mockito.`when`(
            restTemplate.exchange(Mockito.anyString(), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        ).thenThrow(RuntimeException("API unavailable"))

        org.junit.jupiter.api.Assertions.assertThrows(RuntimeException::class.java) { dataSource.searchPapers(PaperSearchCriteria()) }
    }

    @Test
    fun `enrichAuthorByOrcidWithReason returns RateLimited on HTTP 429`() {
        Mockito.`when`(
            restTemplate.exchange(Mockito.anyString(), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        ).thenThrow(
            HttpClientErrorException.create(
                HttpStatus.TOO_MANY_REQUESTS, "Too Many Requests", HttpHeaders(), ByteArray(0), null
            )
        )

        val outcome = dataSource.enrichAuthorByOrcidWithReason("0000-0001-2345-6789")
        assertInstanceOf(EnrichmentOutcome.RateLimited::class.java, outcome)
    }

    @Test
    fun `enrichAuthorByOrcidWithReason returns ApiError on HTTP 500`() {
        Mockito.`when`(
            restTemplate.exchange(Mockito.anyString(), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        ).thenThrow(
            HttpServerErrorException.create(
                HttpStatus.INTERNAL_SERVER_ERROR, "Server Error", HttpHeaders(), ByteArray(0), null
            )
        )

        val outcome = dataSource.enrichAuthorByOrcidWithReason("0000-0001-2345-6789")
        assertInstanceOf(EnrichmentOutcome.ApiError::class.java, outcome)
    }

    @Test
    fun `enrichAuthor rethrows 429 instead of returning null`() {
        Mockito.`when`(
            restTemplate.exchange(Mockito.anyString(), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        ).thenThrow(
            HttpClientErrorException.create(
                HttpStatus.TOO_MANY_REQUESTS, "Too Many Requests", HttpHeaders(), ByteArray(0), null
            )
        )

        assertThrows(HttpClientErrorException::class.java) {
            dataSource.enrichAuthor("A1234567")
        }
    }

    @Test
    fun `batchEnrichByOrcids parses multiple authors from search response`() {
        val batchJson = """
            {
              "meta": {"count": 3},
              "results": [
                {
                  "id": "https://openalex.org/A1",
                  "orcid": "https://orcid.org/0000-0001",
                  "works_count": 10,
                  "cited_by_count": 100,
                  "summary_stats": {"h_index": 5},
                  "topics": [{"display_name": "AI", "count": 3}],
                  "last_known_institutions": [{"display_name": "Big Corp", "type": "company"}],
                  "counts_by_year": [
                    {"year": 2015, "works_count": 1, "oa_works_count": 1, "cited_by_count": 20},
                    {"year": 2020, "works_count": 3, "oa_works_count": 2, "cited_by_count": 60},
                    {"year": 2023, "works_count": 0, "oa_works_count": 0, "cited_by_count": 5}
                  ],
                  "works_api_url": "https://api.openalex.org/works?filter=author.id:A1"
                },
                {
                  "id": "https://openalex.org/A2",
                  "orcid": "https://orcid.org/0000-0002",
                  "works_count": 20,
                  "cited_by_count": 200,
                  "summary_stats": {"h_index": 8},
                  "topics": [],
                  "works_api_url": "https://api.openalex.org/works?filter=author.id:A2"
                },
                {
                  "id": "https://openalex.org/A3",
                  "orcid": "https://orcid.org/0000-0003",
                  "works_count": 30,
                  "cited_by_count": 300,
                  "summary_stats": {"h_index": 12},
                  "topics": [],
                  "works_api_url": "https://api.openalex.org/works?filter=author.id:A3"
                }
              ]
            }
        """.trimIndent()
        Mockito.`when`(
            restTemplate.exchange(Mockito.anyString(), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        ).thenReturn(ResponseEntity.ok(mapper.readTree(batchJson)))

        val orcids = listOf("0000-0001", "0000-0002", "0000-0003", "0000-0004", "0000-0005")
        val outcomes = dataSource.batchEnrichByOrcids(orcids)

        assertEquals(5, outcomes.size)
        assertInstanceOf(EnrichmentOutcome.Success::class.java, outcomes["0000-0001"])
        assertInstanceOf(EnrichmentOutcome.Success::class.java, outcomes["0000-0002"])
        assertInstanceOf(EnrichmentOutcome.Success::class.java, outcomes["0000-0003"])
        assertEquals(EnrichmentOutcome.NotFound, outcomes["0000-0004"])
        assertEquals(EnrichmentOutcome.NotFound, outcomes["0000-0005"])

        val first = outcomes["0000-0001"] as EnrichmentOutcome.Success
        assertEquals(5, first.data.hIndex)
        assertNull(first.data.recentWorkTitles)
        assertNull(first.data.patentTitles)
        assertEquals("company", first.data.institutionType)
        // 批量路径共用 parseAuthorEnrichmentFromNode：同样解析 counts_by_year（I1-1/I1-2）。
        assertEquals(2020, first.data.lastPublicationYear)
    }

    @Test
    fun `batchEnrichByOrcids returns RateLimited for all orcids on HTTP 429`() {
        Mockito.`when`(
            restTemplate.exchange(Mockito.anyString(), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        ).thenThrow(
            HttpClientErrorException.create(
                HttpStatus.TOO_MANY_REQUESTS, "Too Many Requests", HttpHeaders(), ByteArray(0), null
            )
        )

        val orcids = listOf("0000-0001", "0000-0002")
        val outcomes = dataSource.batchEnrichByOrcids(orcids)

        assertTrue(outcomes.values.all { it is EnrichmentOutcome.RateLimited })
    }

    @Test
    fun `batchEnrichByOrcids skips works and patents when disabled`() {
        val batchJson = """
            {
              "meta": {"count": 1},
              "results": [
                {
                  "id": "https://openalex.org/A1",
                  "orcid": "https://orcid.org/0000-0001",
                  "works_count": 10,
                  "cited_by_count": 100,
                  "summary_stats": {"h_index": 5},
                  "topics": [],
                  "works_api_url": "https://api.openalex.org/works?filter=author.id:A1"
                }
              ]
            }
        """.trimIndent()
        Mockito.`when`(
            restTemplate.exchange(Mockito.anyString(), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        ).thenReturn(ResponseEntity.ok(mapper.readTree(batchJson)))

        dataSource.batchEnrichByOrcids(listOf("0000-0001"))

        Mockito.verify(restTemplate, Mockito.times(1)).exchange(
            Mockito.anyString(),
            Mockito.eq(HttpMethod.GET),
            Mockito.nullable(HttpEntity::class.java),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
    }

    @Test
    fun `batchEnrichByOrcids fetches works when enabled`() {
        val worksEnabledSource = OpenAlexDataSource(
            restTemplate,
            properties.copy(fetchWorksEnabled = true),
            europePmc,
            pdfExtractor,
            unpaywallClient,
            policy
        )
        val batchJson = """
            {
              "meta": {"count": 1},
              "results": [
                {
                  "id": "https://openalex.org/A1",
                  "orcid": "https://orcid.org/0000-0001",
                  "works_count": 10,
                  "cited_by_count": 100,
                  "summary_stats": {"h_index": 5},
                  "topics": [],
                  "works_api_url": "https://api.openalex.org/works?filter=author.id:A1"
                }
              ]
            }
        """.trimIndent()
        val worksJson = """
            {"results":[{"title":"Recent Paper"}]}
        """.trimIndent()
        Mockito.`when`(
            restTemplate.exchange(Mockito.contains("/authors?"), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        ).thenReturn(ResponseEntity.ok(mapper.readTree(batchJson)))
        Mockito.`when`(
            restTemplate.exchange(Mockito.contains("/works?"), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        ).thenReturn(ResponseEntity.ok(mapper.readTree(worksJson)))

        val outcomes = worksEnabledSource.batchEnrichByOrcids(listOf("0000-0001"))

        val success = outcomes["0000-0001"] as EnrichmentOutcome.Success
        assertEquals(listOf("Recent Paper"), success.data.recentWorkTitles)
        Mockito.verify(restTemplate, Mockito.times(2)).exchange(
            Mockito.anyString(),
            Mockito.eq(HttpMethod.GET),
            Mockito.nullable(HttpEntity::class.java),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
    }

    @Test
    fun `enrichAuthor disciplineCategory null when no topics`() {
        stubAuthorEnrichment("""{"works_count":1,"cited_by_count":1,"summary_stats":{"h_index":1},"topics":[]}""")
        assertNull(dataSource.enrichAuthor("A1")!!.disciplineCategory)
    }

    @Test
    fun `enrichAuthor disciplineCategory null when all domains unknown`() {
        stubAuthorEnrichment(
            """{"works_count":1,"cited_by_count":1,"summary_stats":{"h_index":1},"topics":[
              {"display_name":"X","count":5,"domain":{"display_name":"Arts"}},
              {"display_name":"Y","count":9,"domain":{"display_name":"Unknown Domain"}}
            ]}"""
        )
        assertNull(dataSource.enrichAuthor("A1")!!.disciplineCategory)
    }

    @Test
    fun `enrichAuthor disciplineCategory HUMANITIES when Social outweighs Physical`() {
        stubAuthorEnrichment(
            """{"works_count":1,"cited_by_count":1,"summary_stats":{"h_index":1},"topics":[
              {"display_name":"Physics","count":10,"domain":{"display_name":"Physical Sciences"}},
              {"display_name":"Sociology","count":15,"domain":{"display_name":"Social Sciences"}}
            ]}"""
        )
        assertEquals("HUMANITIES", dataSource.enrichAuthor("A1")!!.disciplineCategory)
    }

    @Test
    fun `enrichAuthor disciplineCategory STEM when Physical plus Health outweigh Social`() {
        stubAuthorEnrichment(
            """{"works_count":1,"cited_by_count":1,"summary_stats":{"h_index":1},"topics":[
              {"display_name":"Physics","count":10,"domain":{"display_name":"Physical Sciences"}},
              {"display_name":"Medicine","count":6,"domain":{"display_name":"Health Sciences"}},
              {"display_name":"Sociology","count":15,"domain":{"display_name":"Social Sciences"}}
            ]}"""
        )
        assertEquals("STEM", dataSource.enrichAuthor("A1")!!.disciplineCategory)
    }

    @Test
    fun `enrichAuthor disciplineCategory STEM on tie`() {
        stubAuthorEnrichment(
            """{"works_count":1,"cited_by_count":1,"summary_stats":{"h_index":1},"topics":[
              {"display_name":"Physics","count":10,"domain":{"display_name":"Physical Sciences"}},
              {"display_name":"Sociology","count":10,"domain":{"display_name":"Social Sciences"}}
            ]}"""
        )
        assertEquals("STEM", dataSource.enrichAuthor("A1")!!.disciplineCategory)
    }

    @Test
    fun `enrichAuthor disciplineCategory ignores unknown domains in sum`() {
        stubAuthorEnrichment(
            """{"works_count":1,"cited_by_count":1,"summary_stats":{"h_index":1},"topics":[
              {"display_name":"Physics","count":5,"domain":{"display_name":"Physical Sciences"}},
              {"display_name":"Art","count":100,"domain":{"display_name":"Arts"}},
              {"display_name":"Sociology","count":8,"domain":{"display_name":"Social Sciences"}}
            ]}"""
        )
        assertEquals("HUMANITIES", dataSource.enrichAuthor("A1")!!.disciplineCategory)
    }

    @Test
    fun `enrichAuthor disciplineCategory uses all topics not top5`() {
        // 4 Physical (sum=15) first + 2 Social (1+49=50). Full-sum → HUMANITIES.
        // Wrong take(5) on array order keeps Physical+tiny Social → STEM.
        stubAuthorEnrichment(
            """{"works_count":1,"cited_by_count":1,"summary_stats":{"h_index":1},"topics":[
              {"display_name":"P1","count":4,"domain":{"display_name":"Physical Sciences"}},
              {"display_name":"P2","count":4,"domain":{"display_name":"Physical Sciences"}},
              {"display_name":"P3","count":4,"domain":{"display_name":"Physical Sciences"}},
              {"display_name":"P4","count":3,"domain":{"display_name":"Physical Sciences"}},
              {"display_name":"S1","count":1,"domain":{"display_name":"Social Sciences"}},
              {"display_name":"S2","count":49,"domain":{"display_name":"Social Sciences"}}
            ]}"""
        )
        assertEquals("HUMANITIES", dataSource.enrichAuthor("A1")!!.disciplineCategory)
    }

    @Test
    fun `enrichAuthor disciplineCategory STEM for Life Sciences`() {
        stubAuthorEnrichment(
            """{"works_count":1,"cited_by_count":1,"summary_stats":{"h_index":1},"topics":[
              {"display_name":"Biology","count":12,"domain":{"display_name":"Life Sciences"}}
            ]}"""
        )
        assertEquals("STEM", dataSource.enrichAuthor("A1")!!.disciplineCategory)
    }

    @Test
    fun `author topic field ids use same count-ranked top five as display topics`() {
        stubAuthorEnrichment("""{"topics":[
          {"display_name":"sixth","count":1,"field":{"id":"https://openalex.org/topics/999"}},
          {"display_name":"material","count":9,"field":{"id":"https://openalex.org/fields/025"}},
          {"display_name":"computer","count":8,"field":{"id":"17"}},
          {"display_name":"physics","count":7,"field":{"id":"31"}},
          {"display_name":"duplicate","count":6,"field":{"id":"https://openalex.org/fields/17"}},
          {"display_name":"engineering","count":10,"field":{"id":"22"}}
        ]}""")
        val result = dataSource.enrichAuthor("A1")!!
        assertEquals(listOf("engineering", "material", "computer", "physics", "duplicate"), result.topics)
        assertEquals(listOf("17", "22", "25", "31"), result.researchFieldIds)
        Mockito.verify(restTemplate, Mockito.times(1)).exchange(
            Mockito.anyString(), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
    }

    @Test
    fun `incomplete selected topic field invalidates whole professional fact without losing topics`() {
        val cases = listOf(
            """[{"count":5,"display_name":"engineering","field":{"id":"22"}},{"count":4,"display_name":"missing","field":{}}]""",
            """[{"count":5,"display_name":"engineering","field":{"id":"22"}},{"count":4,"display_name":"wrong level","field":{"id":"https://openalex.org/topics/11"}}]""",
            """[{"count":5,"display_name":"engineering","field":{"id":"22"}},{"count":4,"display_name":"numeric node","field":{"id":11}}]""",
            """[]"""
        )
        cases.forEach { topics ->
            stubAuthorEnrichment("""{"topics":$topics}""")
            val result = dataSource.enrichAuthor("A1")!!
            assertNull(result.researchFieldIds, topics)
        }
        val fixture = mapper.readTree(javaClass.classLoader.getResource("discovery/rnd-scope-evidence.json"))
        fixture.path("constructed").filter { it.has("authorTopics") }.forEach { record ->
            stubAuthorEnrichment("""{"topics":${record.path("authorTopics")}}""")
            assertNull(dataSource.enrichAuthor("A1")!!.researchFieldIds, record.path("case").asText())
        }
    }

    @Test
    fun `batch author identity parses field IDs with shared parser and does not infer for unmatched ids`() {
        val json = """{"results":[
          {"id":"https://openalex.org/A1","topics":[{"count":3,"field":{"id":"https://openalex.org/fields/22"}}]},
          {"id":"https://openalex.org/W2","topics":[{"count":3,"field":{"id":"17"}}]}
        ]}"""
        stubAuthorEnrichment(json)
        val outcomes = dataSource.batchEnrichByAuthorIds(listOf("A1", "A2"))
        assertEquals(listOf("22"), (outcomes["A1"] as EnrichmentOutcome.Success).data.researchFieldIds)
        assertEquals(EnrichmentOutcome.NotFound, outcomes["A2"])
    }

    private fun stubAuthorEnrichment(json: String) {
        Mockito.`when`(
            restTemplate.exchange(Mockito.anyString(), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        ).thenReturn(ResponseEntity.ok(mapper.readTree(json)))
    }

    @Test
    fun `batchEnrichByOrcids keeps base Success when works fetch is rate limited`() {
        val worksEnabledSource = OpenAlexDataSource(
            restTemplate,
            properties.copy(fetchWorksEnabled = true),
            europePmc,
            pdfExtractor,
            unpaywallClient,
            policy
        )
        val batchJson = """
            {
              "meta": {"count": 2},
              "results": [
                {
                  "id": "https://openalex.org/A1",
                  "orcid": "https://orcid.org/0000-0001",
                  "works_count": 10,
                  "cited_by_count": 100,
                  "summary_stats": {"h_index": 5},
                  "topics": [],
                  "works_api_url": "https://api.openalex.org/works?filter=author.id:A1"
                },
                {
                  "id": "https://openalex.org/A2",
                  "orcid": "https://orcid.org/0000-0002",
                  "works_count": 20,
                  "cited_by_count": 200,
                  "summary_stats": {"h_index": 8},
                  "topics": [],
                  "works_api_url": "https://api.openalex.org/works?filter=author.id:A2"
                }
              ]
            }
        """.trimIndent()
        Mockito.`when`(
            restTemplate.exchange(Mockito.contains("/authors?"), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        ).thenReturn(ResponseEntity.ok(mapper.readTree(batchJson)))
        Mockito.`when`(
            restTemplate.exchange(Mockito.contains("/works?"), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        ).thenThrow(
            HttpClientErrorException.create(
                HttpStatus.TOO_MANY_REQUESTS, "Too Many Requests", HttpHeaders(), ByteArray(0), null
            )
        )

        val outcomes = worksEnabledSource.batchEnrichByOrcids(listOf("0000-0001", "0000-0002"))

        val first = outcomes["0000-0001"] as EnrichmentOutcome.Success
        assertEquals(5, first.data.hIndex)
        assertNull(first.data.recentWorkTitles)
        assertNull(first.data.patentTitles)
        assertTrue(first.titlesFailed, "限流只影响可单独重试的标题，基础事实仍可用且必须标记标题待重试")
        assertInstanceOf(EnrichmentOutcome.RateLimited::class.java, outcomes["0000-0002"])
    }

    @Test
    fun `works path never picks one of several authorship institutions (I-1)`() {
        stubWorksResponse(
            """
            {
              "meta": {"count": 1, "next_cursor": null},
              "results": [{
                "id": "https://openalex.org/W1",
                "authorships": [{
                  "author": {"display_name": "Jane Doe"},
                  "institutions": [
                    {"display_name": "First University", "type": "education"},
                    {"display_name": "Second Lab", "type": "company"}
                  ],
                  "is_corresponding": true
                }]
              }]
            }
            """.trimIndent()
        )
        val author = dataSource.searchPapers(PaperSearchCriteria()).papers.single().authors.single()
        // I-1: 同一 authorship 有多个不同机构时一律 null —— 不取第一家，也不把第一家的类型当作者类型。
        assertNull(author.affiliation)
        assertNull(author.institutionType)
    }

    @Test
    fun `works path takes the sole institution name country source and type from the same object (I-1 I-2 I-3)`() {
        stubWorksResponse(
            """
            {
              "meta": {"count": 1, "next_cursor": null},
              "results": [{
                "id": "https://openalex.org/W1",
                "authorships": [{
                  "author": {"display_name": "Jane Doe"},
                  "institutions": [
                    {"display_name": "Korea University", "type": "education", "country_code": "KR"}
                  ],
                  "is_corresponding": true
                }]
              }]
            }
            """.trimIndent()
        )
        val author = dataSource.searchPapers(PaperSearchCriteria()).papers.single().authors.single()
        assertEquals("Korea University", author.institutionName)
        assertEquals("KR", author.institutionCountry)
        assertEquals("OPENALEX", author.institutionSource)
        assertEquals("education", author.institutionType)
        assertEquals("Korea University", author.affiliation)
    }

    @Test
    fun `works path drops a country the region table does not recognise (I-2)`() {
        stubWorksResponse(
            """
            {
              "meta": {"count": 1, "next_cursor": null},
              "results": [{
                "id": "https://openalex.org/W1",
                "authorships": [{
                  "author": {"display_name": "Jane Doe"},
                  "institutions": [
                    {"display_name": "Korea University", "type": "education", "country_code": "ZZ"}
                  ],
                  "is_corresponding": true
                }]
              }]
            }
            """.trimIndent()
        )
        val author = dataSource.searchPapers(PaperSearchCriteria()).papers.single().authors.single()
        assertEquals("Korea University", author.institutionName)
        assertNull(author.institutionCountry, "地区表识别不了的国家一律 null")
        assertEquals("OPENALEX", author.institutionSource)
    }

    @Test
    fun `works path ignores blank institution entries instead of treating them as the sole one (I-1)`() {
        stubWorksResponse(
            """
            {
              "meta": {"count": 1, "next_cursor": null},
              "results": [{
                "id": "https://openalex.org/W1",
                "authorships": [{
                  "author": {"display_name": "Jane Doe"},
                  "institutions": [
                    {"display_name": "", "type": "company", "country_code": "KR"},
                    {"display_name": "Real University", "type": "education", "country_code": "US"}
                  ],
                  "is_corresponding": true
                }]
              }]
            }
            """.trimIndent()
        )
        val author = dataSource.searchPapers(PaperSearchCriteria()).papers.single().authors.single()
        assertEquals("Real University", author.institutionName)
        assertEquals("US", author.institutionCountry)
        assertEquals("education", author.institutionType)
        assertEquals("OPENALEX", author.institutionSource)
    }

    @Test
    fun `PMC extraction fills the institution from the uniquely bound OpenAlex author when JATS has none (I-1 I-2)`() {
        val paper = pmcPaper(
            listOf(
                PaperAuthor("John", "Smith", "0000-0001-2345-6789", "Oxford, UK", true,
                    openAlexAuthorId = "A5023888391", institutionName = "University of Oxford",
                    institutionCountry = "GB", institutionType = "education", institutionSource = "OPENALEX")
            )
        )
        Mockito.doReturn(
            EmailExtractionOutcome(
                listOf(AuthorEmail("john@oxford.ac.uk", "John", "Smith", true, "Oxford, UK", "0000-0001-2345-6789")),
                "SEARCH_FIELD", null
            )
        ).`when`(europePmc).extractAuthorEmails(eqValue(paper), Mockito.any())

        val email = dataSource.extractAuthorEmails(paper).emails.single()

        assertEquals("A5023888391", email.openAlexAuthorId)
        assertEquals("University of Oxford", email.institutionName)
        assertEquals("GB", email.institutionCountry)
        assertEquals("education", email.institutionType)
        assertEquals("OPENALEX", email.institutionSource)
    }

    @Test
    fun `PMC extraction keeps the JATS institution and never merges the OpenAlex one (I-1 I-2)`() {
        val paper = pmcPaper(
            listOf(
                PaperAuthor("John", "Smith", "0000-0001-2345-6789", "Oxford, UK", true,
                    openAlexAuthorId = "A5023888391", institutionName = "University of Oxford",
                    institutionCountry = "GB", institutionType = "education", institutionSource = "OPENALEX")
            )
        )
        Mockito.doReturn(
            EmailExtractionOutcome(
                listOf(AuthorEmail("john@oxford.ac.uk", "John", "Smith", true, "Kyoto, Japan",
                    "0000-0001-2345-6789", institutionName = "Kyoto Institute of Technology",
                    institutionCountry = "Japan", institutionSource = "JATS")),
                "FULLTEXT_XML", null
            )
        ).`when`(europePmc).extractAuthorEmails(eqValue(paper), Mockito.any())

        val email = dataSource.extractAuthorEmails(paper).emails.single()

        // PMC/JATS 分支以 JATS 机构为准：两源不是同一机构时绝不合并、也不覆盖。
        assertEquals("Kyoto Institute of Technology", email.institutionName)
        assertEquals("Japan", email.institutionCountry)
        assertEquals("JATS", email.institutionSource)
        assertNull(email.institutionType)
    }

    @Test
    fun `PMC extraction adds no institution when the ORCID binds to conflicting OpenAlex institutions (I-1)`() {
        val paper = pmcPaper(
            listOf(
                PaperAuthor("John", "Smith", "0000-0001-2345-6789", "Oxford, UK", true,
                    openAlexAuthorId = "A5023888391", institutionName = "Lab One",
                    institutionCountry = "GB", institutionSource = "OPENALEX"),
                PaperAuthor("Johnny", "Smith", "0000-0001-2345-6789", "Cambridge, UK", false,
                    openAlexAuthorId = "A5023888391", institutionName = "Lab Two",
                    institutionCountry = "US", institutionSource = "OPENALEX")
            )
        )
        Mockito.doReturn(
            EmailExtractionOutcome(
                listOf(AuthorEmail("john@oxford.ac.uk", "John", "Smith", true, null, "0000-0001-2345-6789")),
                "SEARCH_FIELD", null
            )
        ).`when`(europePmc).extractAuthorEmails(eqValue(paper), Mockito.any())

        val email = dataSource.extractAuthorEmails(paper).emails.single()

        assertEquals("A5023888391", email.openAlexAuthorId)
        assertNull(email.institutionName, "同一作者绑定出现互相矛盾的机构时不得任选一个")
        assertNull(email.institutionCountry)
        assertNull(email.institutionType)
        assertNull(email.institutionSource)
    }

    @Test
    fun `works path institutionType null when institutions empty (I5a-3)`() {
        stubWorksResponse(
            """
            {
              "meta": {"count": 1, "next_cursor": null},
              "results": [{
                "id": "https://openalex.org/W1",
                "authorships": [{
                  "author": {"display_name": "Jane Doe"},
                  "institutions": [],
                  "is_corresponding": true
                }]
              }]
            }
            """.trimIndent()
        )
        val author = dataSource.searchPapers(PaperSearchCriteria()).papers.single().authors.single()
        assertNull(author.institutionType)
        assertNull(author.affiliation)
    }

    @Test
    fun `works path institutionType null when type key missing (I5a-3)`() {
        stubWorksResponse(
            """
            {
              "meta": {"count": 1, "next_cursor": null},
              "results": [{
                "id": "https://openalex.org/W1",
                "authorships": [{
                  "author": {"display_name": "Jane Doe"},
                  "institutions": [{"display_name": "Some Lab"}],
                  "is_corresponding": true
                }]
              }]
            }
            """.trimIndent()
        )
        val author = dataSource.searchPapers(PaperSearchCriteria()).papers.single().authors.single()
        assertNull(author.institutionType)
        assertEquals("Some Lab", author.affiliation)
    }

    @Test
    fun `works path institutionType null when type empty string (I5a-3)`() {
        stubWorksResponse(
            """
            {
              "meta": {"count": 1, "next_cursor": null},
              "results": [{
                "id": "https://openalex.org/W1",
                "authorships": [{
                  "author": {"display_name": "Jane Doe"},
                  "institutions": [{"display_name": "Some Lab", "type": ""}],
                  "is_corresponding": true
                }]
              }]
            }
            """.trimIndent()
        )
        val author = dataSource.searchPapers(PaperSearchCriteria()).papers.single().authors.single()
        assertNull(author.institutionType)
    }

    @Test
    fun `authors path takes institutionType from first last_known_institution (I5a-2)`() {
        stubAuthorEnrichment(
            """{"works_count":1,"cited_by_count":1,"summary_stats":{"h_index":1},"topics":[],
               "last_known_institutions":[
                 {"display_name":"First Lab", "type":"company"},
                 {"display_name":"Second Lab", "type":"education"}
               ]}"""
        )
        assertEquals("company", dataSource.enrichAuthor("A1")!!.institutionType)
    }

    @Test
    fun `authors path institutionType null when last_known_institutions missing (I5a-3)`() {
        stubAuthorEnrichment("""{"works_count":1,"cited_by_count":1,"summary_stats":{"h_index":1},"topics":[]}""")
        assertNull(dataSource.enrichAuthor("A1")!!.institutionType)
    }

    @Test
    fun `authors path institutionType null when last_known_institutions empty (I5a-3)`() {
        stubAuthorEnrichment(
            """{"works_count":1,"cited_by_count":1,"summary_stats":{"h_index":1},"topics":[],
               "last_known_institutions":[]}"""
        )
        assertNull(dataSource.enrichAuthor("A1")!!.institutionType)
    }

    @Test
    fun `authors path institutionType null when type empty string (I5a-3)`() {
        stubAuthorEnrichment(
            """{"works_count":1,"cited_by_count":1,"summary_stats":{"h_index":1},"topics":[],
               "last_known_institutions":[{"display_name":"Some Lab","type":""}]}"""
        )
        assertNull(dataSource.enrichAuthor("A1")!!.institutionType)
    }

    @Test
    fun `searchPapers keeps the OpenAlex author id of every authorship (I-1)`() {
        // I-1: 作者 ID 随作者对象保留（规范为 A+数字），但绝不参与 ES _id / orcidId 语义。
        stubWorksResponse(
            """
            {
              "meta": {"count": 1, "next_cursor": null},
              "results": [{
                "id": "https://openalex.org/W1",
                "authorships": [
                  {"author": {"id": "https://openalex.org/A5023888391", "display_name": "John Smith",
                              "orcid": "https://orcid.org/0000-0001-2345-6789"},
                   "institutions": [{"display_name": "University of Oxford", "type": "education"}],
                   "is_corresponding": true},
                  {"author": {"id": "A5086928770", "display_name": "Alice Jones"}, "institutions": []},
                  {"author": {"id": "https://openalex.org/W9", "display_name": "Bob NoId"}, "institutions": []}
                ]
              }]
            }
            """.trimIndent()
        )

        val authors = dataSource.searchPapers(PaperSearchCriteria()).papers.single().authors

        assertEquals("A5023888391", authors[0].openAlexAuthorId)
        assertEquals("A5086928770", authors[1].openAlexAuthorId)
        assertNull(authors[2].openAlexAuthorId, "非 A+数字 的 ID 不得被当作者身份保留")
    }

    @Test
    fun `PMC extraction attaches the OpenAlex author id on an exact ORCID match (I-2)`() {
        val paper = pmcPaper(
            listOf(
                PaperAuthor("John", "Smith", "0000-0001-2345-6789", "Oxford, UK", true,
                    openAlexAuthorId = "A5023888391")
            )
        )
        Mockito.doReturn(
            EmailExtractionOutcome(
                listOf(AuthorEmail("john@oxford.ac.uk", "John", "Smith", true, "Oxford, UK", "0000-0001-2345-6789")),
                "SEARCH_FIELD", null
            )
        ).`when`(europePmc).extractAuthorEmails(eqValue(paper), Mockito.any())

        val outcome = dataSource.extractAuthorEmails(paper)

        assertEquals("FULLTEXT_XML", outcome.methodUsed)
        assertEquals("A5023888391", outcome.emails.single().openAlexAuthorId)
    }

    @Test
    fun `PMC extraction does not attach the author id when several authors share the ORCID (I-2)`() {
        val paper = pmcPaper(
            listOf(
                PaperAuthor("John", "Smith", "0000-0001-2345-6789", "Oxford, UK", true,
                    openAlexAuthorId = "A5023888391"),
                PaperAuthor("Johnny", "Smith", "0000-0001-2345-6789", "Cambridge, UK", false,
                    openAlexAuthorId = "A5086928770")
            )
        )
        Mockito.doReturn(
            EmailExtractionOutcome(
                listOf(AuthorEmail("john@oxford.ac.uk", "John", "Smith", true, "Oxford, UK", "0000-0001-2345-6789")),
                "SEARCH_FIELD", null
            )
        ).`when`(europePmc).extractAuthorEmails(eqValue(paper), Mockito.any())

        val outcome = dataSource.extractAuthorEmails(paper)

        assertNull(outcome.emails.single().openAlexAuthorId, "ORCID 命中多个不同作者 ID 时不得任选一个")
    }

    @Test
    fun `PMC extraction does not attach the author id without a matching ORCID (I-2)`() {
        val paper = pmcPaper(
            listOf(
                PaperAuthor("John", "Smith", "0000-0001-2345-6789", "Oxford, UK", true,
                    openAlexAuthorId = "A5023888391")
            )
        )
        Mockito.doReturn(
            EmailExtractionOutcome(
                listOf(
                    AuthorEmail("alice@oxford.ac.uk", "Alice", "Jones", false, null, null),
                    AuthorEmail("carol@oxford.ac.uk", "Carol", "King", false, null, "0000-9999-9999-9999")
                ),
                "SEARCH_FIELD", null
            )
        ).`when`(europePmc).extractAuthorEmails(eqValue(paper), Mockito.any())

        val outcome = dataSource.extractAuthorEmails(paper)

        assertEquals(2, outcome.emails.size)
        assertTrue(outcome.emails.all { it.openAlexAuthorId == null }, "无 ORCID 或 ORCID 不匹配时不得补接作者 ID")
    }

    // ------------------------------------------------------------------
    // c10（I-1/I-2/I-3）：有界回退链与漏斗分层
    // ------------------------------------------------------------------

    @Test
    fun `searchPapers keeps the other open pdf locations as fallback candidates (I-1)`() {
        stubWorksResponse(
            """
            {
              "meta": {"count": 1, "next_cursor": null},
              "results": [{
                "id": "https://openalex.org/W1",
                "best_oa_location": {"is_oa": true, "pdf_url": "https://primary.example/paper.pdf"},
                "locations": [
                  {"is_oa": true, "pdf_url": "https://primary.example/paper.pdf"},
                  {"is_oa": true, "pdf_url": "https://repo.example/copy.pdf"},
                  {"is_oa": false, "pdf_url": "https://paywall.example/paper.pdf"},
                  {"is_oa": true, "pdf_url": "https://repo.example/copy.pdf"},
                  {"is_oa": true, "pdf_url": "ftp://repo.example/copy.pdf"}
                ],
                "authorships": []
              }]
            }
            """.trimIndent()
        )

        val paper = dataSource.searchPapers(PaperSearchCriteria()).papers.single()

        assertEquals("https://primary.example/paper.pdf", paper.downloadUrl)
        assertEquals(
            listOf("https://repo.example/copy.pdf"),
            paper.candidateDownloadUrls,
            "只保留 is_oa 的公开 http(s) 备用地址，去掉首选本身、付费墙、重复项与非 http 协议"
        )
    }

    @Test
    fun `original challenge falls through to original PDF while readable HTML stops fallback`() {
        challengeFallbackEvidence()
    }

    internal fun challengeFallbackEvidence(): Map<String, Any?> {
        val original = htmlContactEntries()
        val challenge = requireNotNull(original["sources/W4381304672/source.html"])
        val pdfMembers = mutableMapOf<String, ByteArray>()
        java.util.zip.ZipInputStream(requireNotNull(javaClass.getResourceAsStream(
            "/discovery/source-contact-recall.zip"))).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                pdfMembers[entry.name] = zip.readBytes()
            }
        }
        val id = "W3014974815"
        val pdf = requireNotNull(pdfMembers["sources/$id/source.pdf"])
        val authors = htmlContactAuthors(mapper.readTree(requireNotNull(pdfMembers["sources/$id/metadata.json"])))
        val requested = mutableListOf<String>()
        val deadlines = mutableListOf<Instant?>()
        val primary = "https://primary.example/challenge"
        val fallback = "https://repo.example/real.pdf"
        val transport = Mockito.mock(RestTemplate::class.java)
        val bounded = object : com.weibo.talentintroduction.config.BoundedHttpExecutor {
            override fun <T : Any> getForObject(base: RestTemplate, url: String, responseType: Class<T>,
                connectCapMs: Long, readCapMs: Long, deadline: Instant?): T? = base.getForObject(url, responseType)
            override fun <T> execute(base: RestTemplate, uri: URI, connectCapMs: Long, readCapMs: Long,
                deadline: Instant?, responseExtractor: ResponseExtractor<T>): T? {
                deadlines += deadline
                return base.execute(uri, HttpMethod.GET, null, responseExtractor)
            }
        }
        val actualExtractor = PdfEmailExtractor(transport, PlainTextEmailExtractor(), PdfExtractionProperties(), bounded)
        val chain = OpenAlexDataSource(restTemplate, properties, europePmc, actualExtractor, unpaywallClient, policy)
        var primaryBody = challenge
        Mockito.doAnswer { invocation: InvocationOnMock ->
            val uri = invocation.getArgument<URI>(0).toString()
            requested += uri
            val body = if (uri == primary) primaryBody else if (uri == fallback) pdf
                else throw AssertionError("unexpected request $uri")
            val response = Mockito.mock(ClientHttpResponse::class.java)
            Mockito.doReturn(HttpHeaders().apply {
                contentType = if (uri == primary) MediaType.TEXT_HTML else MediaType.APPLICATION_PDF
            }).`when`(response).headers
            Mockito.doReturn(java.io.ByteArrayInputStream(body)).`when`(response).body
            invocation.getArgument<ResponseExtractor<*>>(3).extractData(response)
        }.`when`(transport).execute(Mockito.any(URI::class.java), Mockito.eq(HttpMethod.GET),
            Mockito.any(), Mockito.any(ResponseExtractor::class.java))
        val paper = openAlexPaper(primary, listOf(primary, fallback, "https://repo.example/unused.pdf"), authors)
        val deadline = Instant.now().plusSeconds(120)
        val outcome = chain.extractAuthorEmails(paper, deadline)
        assertEquals(listOf(primary, fallback), requested)
        assertEquals(listOf(deadline, deadline), deadlines)
        assertEquals(2, outcome.httpRequests)
        assertEquals("PDF_PARSE", outcome.methodUsed)
        assertEquals("Klaus H. Maier-Hein", "${outcome.emails.single { it.email == "k.maier-hein@dkfz.de" }.givenNames} " +
            outcome.emails.single { it.email == "k.maier-hein@dkfz.de" }.familyNames)
        val fallbackRequests = requested.toList()
        val sharedDeadlineCount = deadlines.distinct().size

        requested.clear()
        deadlines.clear()
        primaryBody = "<html><body>Research on bot challenge methods without email.</body></html>".toByteArray()
        val readable = chain.extractAuthorEmails(paper, deadline)
        assertEquals(listOf(primary), requested)
        assertEquals("NO_EMAIL_IN_HTML", readable.failureReason)
        assertEquals(true, readable.fulltextObtained)
        assertEquals(1, readable.httpRequests)
        return mapOf(
            "challengeHtmlSha256" to fixtureSha256(challenge),
            "candidateUrls" to (listOfNotNull(paper.downloadUrl) + paper.candidateDownloadUrls),
            "requestedUrls" to fallbackRequests, "requestCount" to outcome.httpRequests,
            "sharedDeadlineCount" to sharedDeadlineCount, "fallbackMethod" to outcome.methodUsed,
            "fallbackEmail" to outcome.emails.single { it.email == "k.maier-hein@dkfz.de" }.email,
            "readableHtmlRequests" to requested.toList(), "readableHtmlReason" to readable.failureReason,
            "readableHtmlObtained" to readable.fulltextObtained
        )
    }

    @Test
    fun `a dead primary address falls back to the next open pdf and counts one paper once (V-1, I-1, I-3)`() {
        val primary = "https://primary.example/gone.pdf"
        val fallback = "https://repo.example/copy.pdf"
        val author = PaperAuthor("John", "Smith", "0000-0001", "Oxford, UK", true, openAlexAuthorId = "A5023888391")
        stubDownloads(
            primary to failedDownload("PDF_DOWNLOAD_FAILED", "HTTP_404"),
            fallback to successfulDownload("john.smith@oxford.ac.uk", author)
        )

        val outcome = dataSource.extractAuthorEmails(
            openAlexPaper(downloadUrl = primary, candidates = listOf(fallback), authors = listOf(author))
        )

        assertEquals("PDF_PARSE", outcome.methodUsed)
        assertNull(outcome.failureReason)
        assertEquals("john.smith@oxford.ac.uk", outcome.emails.single().email)
        assertEquals("A5023888391", outcome.emails.single().openAlexAuthorId)
        assertEquals(2, outcome.httpRequests, "1 篇论文 2 次下载尝试：论文计数仍是 1，尝试次数单独计")
        Mockito.verify(unpaywallClient, Mockito.never()).findPdfUrls(Mockito.anyString(), Mockito.any())
    }

    @Test
    fun `the fallback chain stops after three addresses and shares one deadline (V-1, I-1)`() {
        val urls = (1..4).map { "https://repo.example/$it.pdf" }
        stubDownloads(
            urls[0] to failedDownload("PDF_DOWNLOAD_FAILED", "HTTP_404"),
            urls[1] to failedDownload("PDF_DOWNLOAD_FAILED", "HTTP_403"),
            urls[2] to failedDownload("PDF_DOWNLOAD_FAILED", "HTTP_5XX")
        )

        val outcome = dataSource.extractAuthorEmails(
            openAlexPaper(downloadUrl = urls[0], candidates = urls.drop(1))
        )

        assertEquals(3, outcome.httpRequests)
        assertEquals("PDF_DOWNLOAD_FAILED", outcome.failureReason)
        assertEquals("HTTP_5XX", outcome.downloadFailureCategory)
        assertEquals(false, outcome.fulltextObtained)
        assertEquals(urls.take(3), downloadAttempts, "第三个地址失败后不再访问第四个（访问第四个会直接抛错）")
        assertEquals(
            1, downloadDeadlines.distinct().size,
            "单篇所有地址共享同一个 deadline，不是每个地址各给一份"
        )
    }

    @Test
    fun `a repeated url is attempted only once (V-1)`() {
        val primary = "https://primary.example/paper.pdf"
        val second = "https://repo.example/copy.pdf"
        stubDownloads(
            primary to failedDownload("PDF_DOWNLOAD_FAILED", "HTTP_404"),
            second to successfulDownload("john.smith@oxford.ac.uk")
        )

        val outcome = dataSource.extractAuthorEmails(
            openAlexPaper(downloadUrl = primary, candidates = listOf(primary, second))
        )

        assertEquals("john.smith@oxford.ac.uk", outcome.emails.single().email)
        assertEquals(listOf(primary, second), downloadAttempts, "重复地址只尝试一次")
        assertEquals(2, outcome.httpRequests)
    }

    @Test
    fun `unpaywall is consulted only when the open locations yielded nothing (I-1)`() {
        val primary = "https://primary.example/paper.pdf"
        val unpaywallUrl = "https://unpaywall.example/copy.pdf"
        stubDownloads(primary to successfulDownload("john.smith@oxford.ac.uk"))

        dataSource.extractAuthorEmails(openAlexPaper(downloadUrl = primary, doi = "10.1/x"))

        Mockito.verify(unpaywallClient, Mockito.never()).findPdfUrls(Mockito.anyString(), Mockito.any())

        // 首选失效且没有其他 OA 地址时才问 Unpaywall，并把它给出的开放位置当作下一个候选。
        Mockito.doReturn(true).`when`(unpaywallClient).isConfigured()
        stubDownloads(
            primary to failedDownload("PDF_DOWNLOAD_FAILED", "HTTP_404"),
            unpaywallUrl to successfulDownload("john.smith@oxford.ac.uk")
        )
        Mockito.doReturn(listOf(unpaywallUrl)).`when`(unpaywallClient).findPdfUrls(eqValue("10.1/x"), Mockito.any())

        val outcome = dataSource.extractAuthorEmails(openAlexPaper(downloadUrl = primary, doi = "10.1/x"))

        assertEquals("john.smith@oxford.ac.uk", outcome.emails.single().email)
        assertEquals(3, outcome.httpRequests, "2 次下载尝试 + 1 次 Unpaywall 查询")
        Mockito.verify(unpaywallClient, Mockito.times(1)).findPdfUrls(eqValue("10.1/x"), Mockito.any())
    }

    @Test
    fun `an expired shared deadline prevents any download (I-1)`() {
        // c10（I-1）：共享总时限是单篇自己的约束，过期即停手并按 TIMEOUT 上报，不是来源耗尽。
        val outcome = dataSource.extractAuthorEmails(
            openAlexPaper(downloadUrl = "https://primary.example/paper.pdf"),
            Instant.now().minusSeconds(1)
        )

        assertEquals("PDF_DOWNLOAD_FAILED", outcome.failureReason)
        assertEquals("TIMEOUT", outcome.downloadFailureCategory)
        assertEquals(false, outcome.fulltextObtained)
        assertEquals(0, outcome.httpRequests)
        Mockito.verifyNoInteractions(pdfExtractor)
    }

    @Test
    fun `the XML stage shares the same per-paper deadline and no later stage runs after expiry (R-4, V-4)`() {
        // V-4：XML 阶段以前完全不受共享总时限约束。现在它必须拿到同一个 deadline；时限已过时
        // 连 URL 下载和 Unpaywall 查询都不能再发生（整篇按既有 TIMEOUT 类别收口）。
        val author = PaperAuthor("John", "Smith", "0000-0001", "Oxford, UK", true, openAlexAuthorId = "A5023888391")
        val paper = pmcPaper(listOf(author)).copy(
            doi = "10.1/x", downloadUrl = "https://primary.example/paper.pdf"
        )
        val fixedDeadline = Instant.parse("2026-09-21T02:41:17Z")
        val xmlDeadlines = mutableListOf<Instant>()
        Mockito.doAnswer { invocation: InvocationOnMock ->
            xmlDeadlines += invocation.getArgument<Instant>(1)
            EmailExtractionOutcome(
                emptyList(), "FULLTEXT_XML", "FULLTEXT_FETCH_FAILED", httpRequests = 0,
                fulltextObtained = false, downloadFailureCategory = "TIMEOUT"
            )
        }.`when`(europePmc).extractAuthorEmails(eqValue(paper), Mockito.any())

        val outcome = dataSource.extractAuthorEmails(paper, fixedDeadline)

        assertEquals(listOf(fixedDeadline), xmlDeadlines, "XML 阶段必须拿到同一个单篇共享 deadline")
        assertEquals("TIMEOUT", outcome.downloadFailureCategory)
        assertEquals(0, outcome.httpRequests)
        Mockito.verifyNoInteractions(pdfExtractor)
        Mockito.verify(unpaywallClient, Mockito.never()).findPdfUrls(Mockito.anyString(), Mockito.any())
    }

    @Test
    fun `the unpaywall lookup receives the same per-paper deadline as the downloads (R-4, V-4)`() {
        val primary = "https://primary.example/gone.pdf"
        val unpaywallUrl = "https://unpaywall.example/copy.pdf"
        val fixedDeadline = Instant.parse("2099-01-01T00:00:00Z")
        Mockito.doReturn(true).`when`(unpaywallClient).isConfigured()
        val lookupDeadlines = mutableListOf<Instant>()
        Mockito.doAnswer { invocation: InvocationOnMock ->
            lookupDeadlines += invocation.getArgument<Instant>(1)
            listOf(unpaywallUrl)
        }.`when`(unpaywallClient).findPdfUrls(Mockito.anyString(), Mockito.any())
        stubDownloads(
            primary to failedDownload("PDF_DOWNLOAD_FAILED", "HTTP_404"),
            unpaywallUrl to successfulDownload("john.smith@oxford.ac.uk")
        )

        val outcome = dataSource.extractAuthorEmails(
            openAlexPaper(downloadUrl = primary, doi = "10.1/x"), fixedDeadline
        )

        assertEquals("john.smith@oxford.ac.uk", outcome.emails.single().email)
        assertEquals(listOf(fixedDeadline), lookupDeadlines, "Unpaywall 阶段拿到的是同一个共享 deadline")
        assertTrue(downloadDeadlines.all { it == fixedDeadline }, "URL 阶段同样只用这一个 deadline")
    }

    @Test
    fun `an expired budget issues no unpaywall lookup at all (R-4, V-4)`() {
        Mockito.doReturn(true).`when`(unpaywallClient).isConfigured()

        val outcome = dataSource.extractAuthorEmails(openAlexPaper(doi = "10.1/x"), Instant.now().minusSeconds(1))

        assertEquals("TIMEOUT", outcome.downloadFailureCategory)
        assertEquals(0, outcome.httpRequests)
        Mockito.verify(unpaywallClient, Mockito.never()).findPdfUrls(Mockito.anyString(), Mockito.any())
        Mockito.verifyNoInteractions(pdfExtractor)
    }

    @Test
    fun `a paper without any address keeps the previous NO_PMC_ID semantics (I-4)`() {
        val outcome = dataSource.extractAuthorEmails(openAlexPaper())

        assertEquals("NO_PMC_ID", outcome.failureReason)
        assertEquals(0, outcome.httpRequests)
        Mockito.verifyNoInteractions(pdfExtractor)
    }

    @Test
    fun `a metered content candidate is skipped and never writes a ledger row (I-1)`() {
        // I-1：Content API 主机（100 credits/次）不是公开全文候选 —— 本阶段拒绝新增计量下载。
        stubDownloads("https://repo.example/copy.pdf" to successfulDownload("john.smith@oxford.ac.uk"))

        val outcome = dataSource.extractAuthorEmails(
            openAlexPaper(
                downloadUrl = "https://content.openalex.org/works/W1.pdf",
                candidates = listOf("https://repo.example/copy.pdf")
            )
        )

        assertTrue(outcome.resolvedFulltextObtained(), "跳过计量主机后必须改试已有公开链接")
        assertEquals(listOf("https://repo.example/copy.pdf"), downloadAttempts)
        assertTrue(downloadAttempts.none { OpenAlexMeteredDestinations.isMetered(it) })
        // 公开 PDF 不属于 OpenAlex 计量请求：零账本行、零额度消耗。
        assertEquals(0L, policy.snapshot().confirmedSpentCredits)
        assertEquals(0L, policy.snapshot().reservedCredits)
        assertEquals(0L, policy.fulltextDownloadCount())
        assertEquals(0L, policy.listRequestCount())
    }

    @Test
    fun `an api host is not a public fulltext candidate either (I-1)`() {
        val outcome = dataSource.extractAuthorEmails(
            openAlexPaper(downloadUrl = "https://api.openalex.org/works/W1/fulltext")
        )

        assertEquals("NO_PMC_ID", outcome.failureReason)
        assertEquals(0, outcome.httpRequests)
        Mockito.verifyNoInteractions(pdfExtractor)
        assertEquals(0L, policy.snapshot().confirmedSpentCredits)
    }

    @Test
    fun `a publisher download leaves the shared policy untouched (I-1)`() {
        // 出版社/仓库的公开 PDF 不带 provider 配额头：既不算额度消耗，也不触发退避。
        Mockito.doAnswer { invocation: InvocationOnMock ->
            invocation.getArgument<(HttpHeaders) -> Unit>(4)(
                HttpHeaders().apply { set(HttpHeaders.CONTENT_TYPE, "application/pdf") }
            )
            successfulDownload("john.smith@oxford.ac.uk")
        }.`when`(pdfExtractor).extract(
            Mockito.anyString(), Mockito.anyList(), Mockito.anyString(), Mockito.any(), Mockito.any()
        )

        dataSource.extractAuthorEmails(openAlexPaper(downloadUrl = "https://repo.example/copy.pdf"))

        assertEquals(0L, policy.fulltextDownloadCount())
        assertEquals(0L, policy.listRequestCount())
        assertEquals(0L, policy.snapshot().confirmedSpentCredits)
        assertEquals(0L, policy.snapshot().reservedCredits)
    }

    @Test
    fun `a fallback pdf never attaches an identity when the authors are ambiguous (V-1, I-2)`() {
        // 端到端：首选 404、备用 PDF 真的被解析，但同名歧义下不得附带任何学术身份。
        val downloadRestTemplate = Mockito.mock(RestTemplate::class.java)
        val realExtractor = PdfEmailExtractor(
            downloadRestTemplate, PlainTextEmailExtractor(), PdfExtractionProperties(),
            // 该用例直接给 mock RestTemplate 打桩 execute：执行器原样委托，行为与既有断言一致。
            object : com.weibo.talentintroduction.config.BoundedHttpExecutor {
                override fun <T : Any> getForObject(
                    base: RestTemplate,
                    url: String,
                    responseType: Class<T>,
                    connectCapMs: Long,
                    readCapMs: Long,
                    deadline: Instant?
                ): T? = base.getForObject(url, responseType)

                override fun <T> execute(
                    base: RestTemplate,
                    uri: URI,
                    connectCapMs: Long,
                    readCapMs: Long,
                    deadline: Instant?,
                    responseExtractor: org.springframework.web.client.ResponseExtractor<T>
                ): T? = base.execute(uri, org.springframework.http.HttpMethod.GET, null, responseExtractor)
            }
        )
        val chainDataSource = OpenAlexDataSource(
            restTemplate, properties, europePmc, realExtractor, unpaywallClient, policy
        )
        val primary = "https://primary.example/gone.pdf"
        val fallback = "https://repo.example/copy.pdf"
        val pdfBytes = javaClass.classLoader.getResource("pdf/standard.pdf")!!.readBytes()
        val ambiguousAuthors = listOf(
            PaperAuthor("John", "Smith", "0000-0001", "Oxford, UK", true, openAlexAuthorId = "A5023888391"),
            PaperAuthor("John", "Smith", "0000-0002", "Cambridge, UK", false, openAlexAuthorId = "A5086928770")
        )

        Mockito.doAnswer { invocation: InvocationOnMock ->
            val uri = invocation.getArgument<URI>(0)
            if (uri.toString() == primary) throw HttpClientErrorException(HttpStatus.NOT_FOUND)
            val responseExtractor = invocation.getArgument<ResponseExtractor<*>>(3)
            val mockResponse = Mockito.mock(ClientHttpResponse::class.java)
            Mockito.doReturn(HttpHeaders().apply { contentType = MediaType.APPLICATION_PDF })
                .`when`(mockResponse).headers
            Mockito.doReturn(java.io.ByteArrayInputStream(pdfBytes)).`when`(mockResponse).body
            responseExtractor.extractData(mockResponse)
        }.`when`(downloadRestTemplate).execute(
            Mockito.any(URI::class.java), Mockito.eq(HttpMethod.GET), Mockito.any(), Mockito.any(ResponseExtractor::class.java)
        )

        val outcome = chainDataSource.extractAuthorEmails(
            openAlexPaper(downloadUrl = primary, candidates = listOf(fallback), authors = ambiguousAuthors)
        )

        assertEquals("PDF_PARSE", outcome.methodUsed)
        assertNull(outcome.failureReason)
        assertTrue(outcome.emails.any { it.email == "john.smith@oxford.ac.uk" })
        assertTrue(outcome.emails.all { it.orcidId == null && it.openAlexAuthorId == null }, "备用版本的同名歧义不得被当身份")
        assertEquals(2, outcome.httpRequests)
    }

    // ── 子计划 01：逐路径成本、重试二次记账、重定向逐跳检查 ──

    @Test
    fun `list search and singleton calls are charged 1 10 and 0 credits per path (I-1)`() {
        stubWorksResponse("""{"meta":{"count":0,"next_cursor":null},"results":[]}""")
        dataSource.searchPapers(PaperSearchCriteria())
        assertEquals(1L, policy.snapshot().confirmedSpentCredits, "无关键词的列表查询 = 1 credit")

        stubWorksResponse("""{"meta":{"count":0,"next_cursor":null},"results":[]}""")
        dataSource.searchPapers(PaperSearchCriteria(keywords = listOf("alloy")))
        assertEquals(11L, policy.snapshot().confirmedSpentCredits, "关键词搜索 = 10 credits")

        stubAuthorEnrichment("""{"works_count":4,"cited_by_count":9,"summary_stats":{"h_index":3},"topics":[]}""")
        assertEquals(3, dataSource.enrichAuthor("A1", RequestKind.NEW_ENRICHMENT)!!.hIndex)
        assertEquals(11L, policy.snapshot().confirmedSpentCredits, "单实体读取 = 0 credit")
        assertEquals(0L, policy.snapshot().reservedCredits)
    }

    @Test
    fun `a retried request reserves and is charged a second time (I-1)`() {
        // 第一次尝试网络失败 → 预占保留为 UNKNOWN（不退还），绝不把失败重试变成免费调用。
        Mockito.`when`(
            restTemplate.exchange(Mockito.anyString(), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        ).thenThrow(RuntimeException("network down"))

        val failed = dataSource.batchEnrichByOrcids(listOf("0000-0001"), RequestKind.NEW_ENRICHMENT)
        assertTrue(failed.values.all { it is EnrichmentOutcome.ApiError })
        assertEquals(1L, policy.snapshot().reservedCredits, "失败尝试的预占必须保留")
        assertEquals(0L, policy.snapshot().confirmedSpentCredits)

        // 重试：重新预占并结算 —— 两次尝试合计 2 credits。
        stubJsonWithHeaders(
            """{"meta":{"count":1},"results":[{"id":"https://openalex.org/A1","orcid":"https://orcid.org/0000-0001","works_count":4,"cited_by_count":9,"summary_stats":{"h_index":3},"topics":[]}]}""",
            HttpHeaders()
        )
        val retried = dataSource.batchEnrichByOrcids(listOf("0000-0001"), RequestKind.NEW_ENRICHMENT)
        assertTrue(retried.values.all { it is EnrichmentOutcome.Success })
        assertEquals(1L, policy.snapshot().confirmedSpentCredits)
        assertEquals(
            2L,
            policy.snapshot().confirmedSpentCredits + policy.snapshot().reservedCredits,
            "重试必须二次预占，总占用 2 credits"
        )
    }

    @Test
    fun `a redirect into an openalex metered destination is refused hop by hop (I-1)`() {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val requests = java.util.concurrent.atomic.AtomicInteger(0)
        server.createContext("/metered") { exchange ->
            requests.incrementAndGet()
            exchange.responseHeaders.add("Location", "https://content.openalex.org/works/W1.pdf")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        server.createContext("/ok") { exchange ->
            requests.incrementAndGet()
            val body = "ok".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/public") { exchange ->
            requests.incrementAndGet()
            exchange.responseHeaders.add("Location", "http://127.0.0.1:${server.address.port}/ok")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        server.start()
        try {
            val base = RestTemplate()
            val thrown = assertThrows(Exception::class.java) {
                BoundedFulltextHttp.getForObject(
                    base, "http://127.0.0.1:${server.address.port}/metered", ByteArray::class.java,
                    connectCapMs = 2_000, readCapMs = 2_000, deadline = Instant.now().plusSeconds(10)
                )
            }
            assertTrue(
                generateSequence(thrown as Throwable?) { it.cause }
                    .any { it is BoundedFulltextHttp.MeteredRedirectException },
                "指向计量主机的 302 必须逐跳拒绝（实际异常：$thrown）"
            )
            assertEquals(1, requests.get(), "计量目标绝不被访问")

            // 合法公开重定向仍然被跟随：不是「一律禁止重定向」。
            val body = BoundedFulltextHttp.getForObject(
                base, "http://127.0.0.1:${server.address.port}/public", ByteArray::class.java,
                connectCapMs = 2_000, readCapMs = 2_000, deadline = Instant.now().plusSeconds(10)
            )
            assertEquals("ok", String(body!!))
            assertEquals(3, requests.get())
        } finally {
            server.stop(0)
        }
    }

    /** Mockito 的 eq(any) 返回 null，Kotlin 非空参数会触发空检查 —— 用真实值兜底（本仓库既有习惯）。 */
    private fun <T : Any> eqValue(value: T): T = Mockito.eq(value) ?: value

    private fun openAlexPaper(
        downloadUrl: String? = null,
        candidates: List<String> = emptyList(),
        authors: List<PaperAuthor> = emptyList(),
        doi: String? = null
    ) = PaperMetadata(
        pmcId = null, pmid = null, doi = doi, title = "Test", pubYear = 2024, journal = null,
        authors = authors, source = "OPENALEX", downloadUrl = downloadUrl, candidateDownloadUrls = candidates
    )

    private fun failedDownload(reason: String, category: String? = null) = EmailExtractionOutcome(
        emptyList(), "PDF_PARSE", reason, httpRequests = 1,
        fulltextObtained = false, downloadFailureCategory = category
    )

    private fun successfulDownload(email: String, author: PaperAuthor? = null) = EmailExtractionOutcome(
        listOf(
            AuthorEmail(
                email, author?.givenNames, author?.familyNames, false, author?.affiliation,
                author?.orcidId, author?.institutionType, author?.openAlexAuthorId
            )
        ),
        "PDF_PARSE", null, httpRequests = 1, fulltextObtained = true
    )

    /**
     * 记录每次下载尝试（顺序、地址、共享 deadline）并按地址返回结果；没有显式安排的地址一旦被访问即
     * 让测试失败 —— 这比 verify 更能证明「第四个地址根本没被访问」。
     */
    private fun stubDownloads(vararg outcomesByUrl: Pair<String, EmailExtractionOutcome>) {
        val outcomes = outcomesByUrl.toMap()
        Mockito.doAnswer { invocation: InvocationOnMock ->
            val url = invocation.getArgument<String>(0)
            downloadAttempts += url
            downloadDeadlines += invocation.getArgument<Instant>(3)
            outcomes[url] ?: throw AssertionError("unexpected download attempt: $url")
        }.`when`(pdfExtractor).extract(
            Mockito.anyString(), Mockito.anyList(), Mockito.anyString(), Mockito.any(), Mockito.any()
        )
    }

    private fun pmcPaper(authors: List<PaperAuthor>) = PaperMetadata(
        pmcId = "PMC9876543", pmid = null, doi = null, title = "Test", pubYear = 2024,
        journal = null, authors = authors, source = "OPENALEX"
    )

    private fun stubWorksResponse(json: String) {
        Mockito.`when`(
            restTemplate.exchange(Mockito.anyString(), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        ).thenReturn(ResponseEntity.ok(mapper.readTree(json)))
    }

    private fun stubJsonWithHeaders(json: String, headers: HttpHeaders) {
        Mockito.`when`(
            restTemplate.exchange(Mockito.anyString(), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        ).thenReturn(ResponseEntity(mapper.readTree(json), headers, HttpStatus.OK))
    }

    /** Spends budget through the policy exactly like a real caller: reserve a slot, then reconcile the response. */
    private fun consumeCredits(requests: Int) {
        repeat(requests) {
            val permit = policy.beforeRequest(RequestKind.DISCOVERY)
            assertTrue(permit is Permit.Allowed, "expected an allowed permit, got $permit")
            policy.recordResponse((permit as Permit.Allowed).permitId, HttpHeaders())
        }
    }

    @Test
    fun `searchPapers marks DISCOVERY and reconciles the real quota headers (I-2)`() {
        val headers = HttpHeaders()
        headers.set(OpenAlexRequestPolicy.REMAINING_HEADER, "989")
        headers.set(OpenAlexRequestPolicy.LIMIT_HEADER, "1000")
        headers.set(OpenAlexRequestPolicy.CREDITS_USED_HEADER, "1")
        headers.set(OpenAlexRequestPolicy.RESET_HEADER, "76723")
        stubJsonWithHeaders("""{"meta":{"count":0,"next_cursor":null},"results":[]}""", headers)

        dataSource.searchPapers(PaperSearchCriteria())

        assertEquals(989, policy.remainingCredits())
        assertEquals(1, policy.listRequestCount())
    }

    @Test
    fun `discovery defers on the reserved share while new-expert enrichment still runs (I-3, V-3)`() {
        consumeCredits(800)
        // I-5：有待补全任务时保留区生效（20 条待补 × 10 credits 估算 = 20% 目标 = 200）。
        budgetStore.pendingEnrichmentJobs = 20
        val enrichmentJson = """{"works_count":4,"cited_by_count":9,"summary_stats":{"h_index":3},"topics":[]}"""
        stubAuthorEnrichment(enrichmentJson)

        // New-expert enrichment is the only consumer allowed inside the reserved 20%.
        assertEquals(3, dataSource.enrichAuthor("A1", RequestKind.NEW_ENRICHMENT)!!.hIndex)

        val deferred = assertThrows(OpenAlexBudgetDeferredException::class.java) {
            dataSource.searchPapers(PaperSearchCriteria())
        }
        assertEquals(Instant.parse("2026-09-22T00:00:00Z"), deferred.resetAt)

        // 单实体读取是 0 成本操作：额度/保留区都不阻止它（I-4）。
        assertEquals(3, dataSource.enrichAuthor("A1")!!.hIndex)
        // Legacy backfill callers are history enrichment: lowest priority, never inside the reserve.
        assertThrows(OpenAlexBudgetDeferredException::class.java) { dataSource.batchEnrichByOrcids(listOf("0000-0001")) }
    }

    @Test
    fun `a failed call releases its reservation without counting a call (I-2)`() {
        Mockito.`when`(
            restTemplate.exchange(Mockito.anyString(), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        ).thenThrow(RuntimeException("network down"))

        assertThrows(RuntimeException::class.java) { dataSource.searchPapers(PaperSearchCriteria()) }

        assertEquals(999, policy.remainingCredits())
        assertEquals(0, policy.listRequestCount())
        assertTrue(policy.beforeRequest(RequestKind.NEW_ENRICHMENT) is Permit.Allowed)
    }

    // ── 子计划 06：按作者 ID 批量补全与可单独重试的附加标题（I-1、I-3、V-3）──

    @Test
    fun `batchEnrichByAuthorIds queries by author id and only maps canonical ids (I-1)`() {
        val batchJson = """
            {
              "meta": {"count": 3},
              "results": [
                {"id": "https://openalex.org/A5023888391", "works_count": 10, "cited_by_count": 100,
                 "summary_stats": {"h_index": 7}, "topics": []},
                {"id": "A5086928770", "works_count": 3, "cited_by_count": 9,
                 "summary_stats": {"h_index": 2}, "topics": []},
                {"id": "https://openalex.org/W9", "works_count": 1, "cited_by_count": 1,
                 "summary_stats": {"h_index": 1}, "topics": []}
              ]
            }
        """.trimIndent()
        Mockito.`when`(
            restTemplate.exchange(Mockito.contains("/authors?filter=openalex:"), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        ).thenReturn(ResponseEntity.ok(mapper.readTree(batchJson)))

        val outcomes = dataSource.batchEnrichByAuthorIds(listOf("A5023888391", "A5086928770", "A999"))

        assertEquals(3, outcomes.size)
        assertEquals(7, (outcomes["A5023888391"] as EnrichmentOutcome.Success).data.hIndex)
        assertEquals(2, (outcomes["A5086928770"] as EnrichmentOutcome.Success).data.hIndex)
        assertEquals(EnrichmentOutcome.NotFound, outcomes["A999"])
        // 响应里的 W9 不是作者身份：既不给 A999 也不给任何其他身份，绝不错配。
        Mockito.verify(restTemplate).exchange(
            Mockito.contains("filter=openalex:A5023888391|A5086928770|A999"),
            Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
    }

    @Test
    fun `batchEnrichByAuthorIds never attributes a non-canonical response id (I-1)`() {
        Mockito.`when`(
            restTemplate.exchange(Mockito.contains("/authors?filter=openalex:"), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        ).thenReturn(
            ResponseEntity.ok(mapper.readTree("""{"results":[{"id":"https://openalex.org/W9","works_count":1}]}"""))
        )

        val outcomes = dataSource.batchEnrichByAuthorIds(listOf("A5023888391"))

        assertEquals(EnrichmentOutcome.NotFound, outcomes["A5023888391"])
    }

    @Test
    fun `enrichAuthor uses the same titles switches as the batch path (V-3)`() {
        val authorJson = """
            {"works_count": 2, "cited_by_count": 5, "summary_stats": {"h_index": 2}, "topics": [],
             "works_api_url": "https://api.openalex.org/works?filter=author.id:A1"}
        """.trimIndent()
        stubAuthorEnrichment(authorJson)

        val enrichment = dataSource.enrichAuthor("A1")

        assertNull(enrichment!!.recentWorkTitles)
        assertNull(enrichment.patentTitles)
        // 开关全关：单人路径与批量路径一致地只发一次作者请求（取消无条件查专利/论文）。
        Mockito.verify(restTemplate, Mockito.times(1)).exchange(
            Mockito.anyString(), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
    }

    @Test
    fun `enrichAuthor fetches recent works only when the switch is on (V-3)`() {
        val worksEnabledSource = OpenAlexDataSource(
            restTemplate,
            properties.copy(fetchWorksEnabled = true),
            europePmc,
            pdfExtractor,
            unpaywallClient,
            policy
        )
        stubAuthorEnrichment(
            """{"works_count": 2, "cited_by_count": 5, "summary_stats": {"h_index": 2}, "topics": [],
                "works_api_url": "https://api.openalex.org/works?filter=author.id:A1"}"""
        )
        Mockito.`when`(
            restTemplate.exchange(Mockito.contains("/works?"), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        ).thenReturn(ResponseEntity.ok(mapper.readTree("""{"results":[{"title":"Paper A"}]}""")))

        val enrichment = worksEnabledSource.enrichAuthor("A1")

        assertEquals(listOf("Paper A"), enrichment!!.recentWorkTitles)
        assertNull(enrichment.patentTitles)
        Mockito.verify(restTemplate, Mockito.times(2)).exchange(
            Mockito.anyString(), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
    }

    @Test
    fun `batchEnrichByOrcids keeps base facts usable when the titles call fails (I-3)`() {
        val worksEnabledSource = OpenAlexDataSource(
            restTemplate,
            properties.copy(fetchWorksEnabled = true),
            europePmc,
            pdfExtractor,
            unpaywallClient,
            policy
        )
        Mockito.`when`(
            restTemplate.exchange(Mockito.contains("/authors?"), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        ).thenReturn(
            ResponseEntity.ok(
                mapper.readTree(
                    """
                    {
                      "meta": {"count": 1},
                      "results": [
                        {"id": "https://openalex.org/A1", "orcid": "https://orcid.org/0000-0001", "works_count": 10, "cited_by_count": 100,
                         "summary_stats": {"h_index": 5}, "topics": [],
                         "works_api_url": "https://api.openalex.org/works?filter=author.id:A1"}
                      ]
                    }
                    """.trimIndent()
                )
            )
        )
        Mockito.`when`(
            restTemplate.exchange(Mockito.contains("/works?"), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        ).thenThrow(HttpServerErrorException(HttpStatus.INTERNAL_SERVER_ERROR))

        val outcome = worksEnabledSource.batchEnrichByOrcids(listOf("0000-0001"))["0000-0001"]

        val success = outcome as EnrichmentOutcome.Success
        assertEquals(5, success.data.hIndex, "标题请求失败不得丢掉基础事实")
        assertNull(success.data.recentWorkTitles)
        assertTrue(success.titlesFailed, "标题子请求失败必须可识别（可单独重试）")
    }

    @Test
    fun `batchEnrichByOrcids treats an empty titles result as success not failure (I-3)`() {
        val worksEnabledSource = OpenAlexDataSource(
            restTemplate,
            properties.copy(fetchWorksEnabled = true),
            europePmc,
            pdfExtractor,
            unpaywallClient,
            policy
        )
        Mockito.`when`(
            restTemplate.exchange(Mockito.contains("/authors?"), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        ).thenReturn(
            ResponseEntity.ok(
                mapper.readTree(
                    """
                    {
                      "meta": {"count": 1},
                      "results": [
                        {"id": "https://openalex.org/A1", "orcid": "https://orcid.org/0000-0001", "works_count": 10, "cited_by_count": 100,
                         "summary_stats": {"h_index": 5}, "topics": [],
                         "works_api_url": "https://api.openalex.org/works?filter=author.id:A1"}
                      ]
                    }
                    """.trimIndent()
                )
            )
        )
        Mockito.`when`(
            restTemplate.exchange(Mockito.contains("/works?"), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        ).thenReturn(ResponseEntity.ok(mapper.readTree("""{"results":[]}""")))

        val success = worksEnabledSource.batchEnrichByOrcids(listOf("0000-0001"))["0000-0001"]
            as EnrichmentOutcome.Success

        assertNull(success.data.recentWorkTitles)
        assertFalse(success.titlesFailed, "空结果只是该作者没有作品，不是请求失败")
    }

    // ── 子计划 02（I-1、I-2、I-3）：同一 ORCID 多作者必须身份歧义 ──

    private fun collisionFixture(): com.fasterxml.jackson.databind.JsonNode = mapper.readTree(
        javaClass.classLoader.getResource("discovery/orcid-collision-20260929.json")!!.readText()
    )

    /** 记录每次作者请求的 URL（证明歧义路径的请求数，尤其是「不发标题请求」）。 */
    private fun recordAuthorRequests(json: com.fasterxml.jackson.databind.JsonNode): MutableList<String> {
        val urls = mutableListOf<String>()
        Mockito.`when`(
            restTemplate.exchange(Mockito.anyString(), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        ).thenAnswer { invocation ->
            urls.add(invocation.arguments[0] as String)
            ResponseEntity.ok(json)
        }
        return urls
    }

    /** 按给定节点顺序重建 ORCID 响应（可同时改写引用量），用于证明判定与顺序/引用量无关。 */
    private fun orcidResponse(
        nodes: List<com.fasterxml.jackson.databind.JsonNode>,
        citations: List<Int> = emptyList()
    ): com.fasterxml.jackson.databind.JsonNode {
        val response = mapper.createObjectNode()
        response.putObject("meta").put("count", nodes.size)
        val results = response.putArray("results")
        nodes.forEachIndexed { index, node ->
            val copy = node.deepCopy<com.fasterxml.jackson.databind.node.ObjectNode>()
            citations.getOrNull(index)?.let { copy.put("cited_by_count", it) }
            results.add(copy)
        }
        return response
    }

    @Test
    fun `every ordering of the colliding authors is an identity ambiguity and requests no titles (I-1 I-3)`() {
        val fixture = collisionFixture()
        val colliding = fixture.path("collisionResponse").path("results").toList()
        val orcid = fixture.path("collidingOrcid").asText()
        val authorIds = colliding.map { it.path("id").asText() }
        assertEquals(3, colliding.size, "真实摘录里该 ORCID 对应三个作者 ID")
        assertEquals(3, authorIds.toSet().size, "三个节点必须是三个不同作者 ID")

        val worksEnabledSource = OpenAlexDataSource(
            restTemplate,
            properties.copy(fetchWorksEnabled = true),
            europePmc,
            pdfExtractor,
            unpaywallClient,
            policy
        )
        val orderings = listOf(
            listOf(0, 1, 2), listOf(0, 2, 1), listOf(1, 0, 2),
            listOf(1, 2, 0), listOf(2, 0, 1), listOf(2, 1, 0)
        )
        for (ordering in orderings) {
            Mockito.reset(restTemplate)
            // 引用量随排列改写：判定不得依赖「引用最高的那个作者」。
            val urls = recordAuthorRequests(orcidResponse(ordering.map { colliding[it] }, listOf(9100, 5200, 40)))

            val outcomes = worksEnabledSource.batchEnrichByOrcids(listOf(orcid))

            assertEquals(
                EnrichmentOutcome.AmbiguousIdentity, outcomes[orcid],
                "排列 $ordering 下同一 ORCID 仍是身份歧义，绝不任取一人"
            )
            // I-2：按每页 200 条请求；I-3：歧义不触发开关控制的最近论文请求（也不发作者详情）。
            assertEquals(
                listOf("https://api.openalex.org/authors?filter=orcid:$orcid&per_page=200"), urls,
                "歧义路径只发这一次列表请求（排列 $ordering）"
            )
        }
    }

    @Test
    fun `collision is ambiguous for the single, repeated-input and mixed batch paths while a unique author still enriches (I-1 I-3)`() {
        val fixture = collisionFixture()
        val orcid = fixture.path("collidingOrcid").asText()
        val uniqueOrcid = fixture.path("uniqueOrcid").asText()

        // 单条入口：身份歧义；兼容可空包装必须返回 null。
        Mockito.reset(restTemplate)
        val singleUrls = recordAuthorRequests(fixture.path("collisionResponse"))
        assertEquals(EnrichmentOutcome.AmbiguousIdentity, dataSource.enrichAuthorByOrcidWithReason(orcid))
        assertNull(dataSource.enrichAuthorByOrcid(orcid), "歧义不得通过可空包装变成「某个作者」")
        val orcidSearch = "https://api.openalex.org/authors?filter=orcid:$orcid&per_page=200"
        assertEquals(
            listOf(orcidSearch, orcidSearch), singleUrls,
            "两个入口都只发这一次列表查询（歧义不发作者详情，也不发标题）"
        )

        // 批量入口：同一 ORCID 重复两次仍然只有一个歧义判定；唯一作者照常补全。
        Mockito.reset(restTemplate)
        val mixed = mapper.createObjectNode()
        mixed.putObject("meta").put("count", 4)
        val mixedResults = mixed.putArray("results")
        fixture.path("collisionResponse").path("results").forEach { mixedResults.add(it) }
        fixture.path("uniqueResponse").path("results").forEach { mixedResults.add(it) }
        val batchUrls = recordAuthorRequests(mixed)

        val repeated = dataSource.batchEnrichByOrcids(listOf(orcid, orcid))
        assertEquals(setOf(orcid), repeated.keys, "重复入参只产生一个身份结果")
        assertEquals(EnrichmentOutcome.AmbiguousIdentity, repeated[orcid])
        assertEquals(
            listOf("https://api.openalex.org/authors?filter=orcid:$orcid|$orcid&per_page=200"), batchUrls
        )

        val outcomes = dataSource.batchEnrichByOrcids(listOf(orcid, uniqueOrcid))
        assertEquals(EnrichmentOutcome.AmbiguousIdentity, outcomes[orcid])
        val unique = outcomes[uniqueOrcid] as EnrichmentOutcome.Success
        assertEquals(33, unique.data.hIndex, "唯一作者在批量路径照常拿到列表节点的事实")
        assertEquals(
            listOf(
                "Catalytic Processes in Materials Science", "Aerogels and thermal insulation",
                "Advanced Photocatalysis Techniques", "Mesoporous Materials and Catalysis",
                "Catalysis and Oxidation Reactions"
            ),
            unique.data.topics
        )
    }

    @Test
    fun `a unique ORCID still reads the author detail endpoint instead of the list node (I-1 I-2)`() {
        val fixture = collisionFixture()
        val uniqueOrcid = fixture.path("uniqueOrcid").asText()
        val urls = mutableListOf<String>()
        Mockito.`when`(
            restTemplate.exchange(Mockito.anyString(), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        ).thenAnswer { invocation ->
            val url = invocation.arguments[0] as String
            urls.add(url)
            when {
                url.contains("/authors?filter=orcid:") -> ResponseEntity.ok(fixture.path("uniqueResponse"))
                url.contains("/authors/A5026939790") -> ResponseEntity.ok(
                    mapper.readTree("""{"id":"https://openalex.org/A5026939790","works_count":7,"cited_by_count":70,"summary_stats":{"h_index":9},"topics":[]}""")
                )
                else -> throw AssertionError("unexpected OpenAlex request: $url")
            }
        }

        val outcome = dataSource.enrichAuthorByOrcidWithReason(uniqueOrcid)

        assertEquals(9, (outcome as EnrichmentOutcome.Success).data.hIndex, "唯一作者的事实来自既有详情接口")
        assertEquals(
            listOf(
                "https://api.openalex.org/authors?filter=orcid:$uniqueOrcid&per_page=200",
                "https://api.openalex.org/authors/A5026939790"
            ), urls
        )
    }

    @Test
    fun `only a complete listing may decide unique or not-found, and a missing author id is not not-found (I-1 I-2)`() {
        val fixture = collisionFixture()
        val colliding = fixture.path("collisionResponse").path("results").toList()
        val orcid = fixture.path("collidingOrcid").asText()
        val uniqueOrcid = fixture.path("uniqueOrcid").asText()
        val incomplete = EnrichmentOutcome.ApiError("ORCID_RESPONSE_INCOMPLETE")

        // 截断：meta.count=3 但只返回 1 个作者 —— 恰好只见一个也绝不能判成唯一。
        Mockito.reset(restTemplate)
        val truncated = mapper.createObjectNode()
        truncated.putObject("meta").put("count", 3)
        truncated.putArray("results").add(colliding[0])
        recordAuthorRequests(truncated)
        assertEquals(incomplete, dataSource.batchEnrichByOrcids(listOf(orcid))[orcid])
        assertEquals(incomplete, dataSource.enrichAuthorByOrcidWithReason(orcid))

        // 超过一页：200 条返回 + meta.count=201（构造输入，不是在线抓取值）。
        val oversized = mapper.createObjectNode()
        oversized.putObject("meta").put("count", 201)
        val oversizedResults = oversized.putArray("results")
        repeat(200) { index ->
            oversizedResults.add(
                mapper.createObjectNode().apply {
                    put("id", "https://openalex.org/A5000%06d".format(index))
                    put("orcid", "https://orcid.org/$uniqueOrcid")
                    put("summary_stats", mapper.createObjectNode().put("h_index", index))
                }
            )
        }
        Mockito.reset(restTemplate)
        recordAuthorRequests(oversized)
        val oversizedOutcomes = dataSource.batchEnrichByOrcids(listOf(uniqueOrcid))
        assertEquals(incomplete, oversizedOutcomes[uniqueOrcid], "超过一页不做无界翻页，也不返回部分结果")
        assertTrue(oversizedOutcomes.values.all { it is EnrichmentOutcome.ApiError }, "不得给出 Success 或 NotFound")

        // 缺少 meta.count：不可判定。
        Mockito.reset(restTemplate)
        recordAuthorRequests(mapper.readTree("""{"results":[{"id":"https://openalex.org/A1","orcid":"https://orcid.org/$orcid"}]}"""))
        assertEquals(incomplete, dataSource.batchEnrichByOrcids(listOf(orcid))[orcid])

        // 结构损坏（results 不是数组）：不可判定，也绝不降级成「查无此人」。
        Mockito.reset(restTemplate)
        recordAuthorRequests(mapper.readTree("""{"meta":{"count":0},"results":"nonsense"}"""))
        assertEquals(incomplete, dataSource.batchEnrichByOrcids(listOf(orcid))[orcid])
        assertEquals(incomplete, dataSource.enrichAuthorByOrcidWithReason(orcid))
        assertNull(dataSource.enrichAuthorByOrcid(orcid))

        // 关联节点没有可信作者 ID：既不是唯一，也不是「查无此人」。
        Mockito.reset(restTemplate)
        recordAuthorRequests(orcidResponse(listOf(colliding[0].deepCopy<com.fasterxml.jackson.databind.node.ObjectNode>().also { it.remove("id") })))
        val missingId = dataSource.batchEnrichByOrcids(listOf(orcid))[orcid]
        assertEquals(EnrichmentOutcome.ApiError("ORCID_NODE_WITHOUT_AUTHOR_ID"), missingId)

        // 完整且真的没有该作者：meta.count=0 且 results 为空 —— 这才是 NotFound。
        Mockito.reset(restTemplate)
        recordAuthorRequests(fixture.path("emptyResponse"))
        assertEquals(EnrichmentOutcome.NotFound, dataSource.batchEnrichByOrcids(listOf(orcid))[orcid])
        assertEquals(EnrichmentOutcome.NotFound, dataSource.enrichAuthorByOrcidWithReason(orcid))
    }

    @Test
    fun `duplicate nodes with one author id count once while conflicting facts are an ApiError (I-1)`() {
        val fixture = collisionFixture()
        val orcid = fixture.path("collidingOrcid").asText()
        val node = fixture.path("collisionResponse").path("results").get(0)

        // 完全相同节点重复不算两个人：唯一作者正常补全。
        Mockito.reset(restTemplate)
        recordAuthorRequests(orcidResponse(listOf(node, node)))
        val deduped = dataSource.batchEnrichByOrcids(listOf(orcid))[orcid]
        assertEquals(46, (deduped as EnrichmentOutcome.Success).data.hIndex)

        // 同一作者 ID 但学术事实不同：不靠响应顺序挑一份内容，也不写这一层。
        Mockito.reset(restTemplate)
        val conflicting = node.deepCopy<com.fasterxml.jackson.databind.node.ObjectNode>()
            .also { it.set<com.fasterxml.jackson.databind.JsonNode>("summary_stats", mapper.createObjectNode().put("h_index", 99)) }
        recordAuthorRequests(orcidResponse(listOf(node, conflicting)))
        assertEquals(
            EnrichmentOutcome.ApiError("ORCID_NODE_CONTENT_CONFLICT"),
            dataSource.batchEnrichByOrcids(listOf(orcid))[orcid]
        )
    }

    @Test
    fun `ORCID batch keeps the existing rate limit and budget failure semantics (I-2)`() {
        Mockito.`when`(
            restTemplate.exchange(Mockito.contains("/authors?filter=orcid:"), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        ).thenThrow(
            HttpClientErrorException.create(
                HttpStatus.TOO_MANY_REQUESTS, "Too Many Requests", HttpHeaders(), ByteArray(0), null
            )
        )

        val outcomes = dataSource.batchEnrichByOrcids(listOf("0000-0001", "0000-0002"))

        assertTrue(outcomes.values.all { it is EnrichmentOutcome.RateLimited }, "429 原样传递为限流")
    }

    @Test
    fun `enrichAuthorByOrcidWithReason keeps a 404 not-found apart from a retryable failure (V-3)`() {
        val searchJson = """{"meta":{"count":1},"results":[{"id":"https://openalex.org/A1","orcid":"https://orcid.org/0000-0001"}]}"""
        Mockito.`when`(
            restTemplate.exchange(Mockito.contains("/authors?filter=orcid:"), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        ).thenReturn(ResponseEntity.ok(mapper.readTree(searchJson)))
        Mockito.`when`(
            restTemplate.exchange(Mockito.contains("/authors/A1"), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        ).thenThrow(HttpServerErrorException(HttpStatus.INTERNAL_SERVER_ERROR))

        assertInstanceOf(
            EnrichmentOutcome.ApiError::class.java,
            dataSource.enrichAuthorByOrcidWithReason("0000-0001"),
            "服务端/网络失败必须可重试，不能混进「查无此人」"
        )

        Mockito.reset(restTemplate)
        Mockito.`when`(
            restTemplate.exchange(Mockito.contains("/authors?filter=orcid:"), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        ).thenReturn(ResponseEntity.ok(mapper.readTree(searchJson)))
        Mockito.`when`(
            restTemplate.exchange(Mockito.contains("/authors/A1"), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java), Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java))
        ).thenThrow(
            HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", HttpHeaders(), ByteArray(0), null)
        )

        assertEquals(EnrichmentOutcome.NotFound, dataSource.enrichAuthorByOrcidWithReason("0000-0001"))
    }

@Test
    fun `a lookup cut short by the shared budget reports TIMEOUT and starts no download (R-1, V-4)`() {
        // 整条链的端到端证据：没有可用 OA 地址、只能问 Unpaywall，而这次查询被同一个 90 秒预算截断 ——
        // 结果按既有 TIMEOUT 类别上报，且不会对同一篇再发起任何下载。
        SlowHttpServer(SlowHttpServer.Mode.ACCEPT_ONLY).use { server ->
            val realUnpaywall = UnpaywallClient(
                RestTemplate(),
                UnpaywallProperties(
                    baseUrl = "http://127.0.0.1:${server.port}", email = "test@example.com", requestDelayMs = 0
                )
            )
            val chain = OpenAlexDataSource(restTemplate, properties, europePmc, pdfExtractor, realUnpaywall, policy)
            val startedAt = System.nanoTime()

            val outcome = chain.extractAuthorEmails(openAlexPaper(doi = "10.1/x"), Instant.now().plusMillis(400))

            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
            assertEquals("TIMEOUT", outcome.downloadFailureCategory)
            assertEquals(1, outcome.httpRequests, "1 次 Unpaywall 查询（被共享预算截断）")
            Mockito.verifyNoInteractions(pdfExtractor)
            assertTrue(elapsedMs < 5_000, "剩余预算 400ms 内必须结束（实际 ${elapsedMs}ms）")
            assertEquals(1, server.acceptedCount)
        }
    }

@Test
    fun `a trickling OA download stops at the deadline and starts no lookup (R-1, V-4)`() {
        // 端到端：URL 阶段被绝对 deadline 截断后，同一篇不再问 Unpaywall（阶段顺序与「不留后续阶段」都在这里被证明）。
        SlowHttpServer(SlowHttpServer.Mode.TRICKLE_BODY, trickleIntervalMs = 20).use { server ->
            val realExtractor = PdfEmailExtractor(
                RestTemplate(), PlainTextEmailExtractor(),
                PdfExtractionProperties(downloadTimeoutMs = 30_000, maxRetries = 0),
                BoundedFulltextHttp
            )
            val chain = OpenAlexDataSource(restTemplate, properties, europePmc, realExtractor, unpaywallClient, policy)
            Mockito.doReturn(true).`when`(unpaywallClient).isConfigured()
            val startedAt = System.nanoTime()

            val outcome = chain.extractAuthorEmails(
                openAlexPaper(downloadUrl = "http://127.0.0.1:${server.port}/paper.pdf", doi = "10.1/x"),
                Instant.now().plusMillis(500)
            )

            val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
            assertEquals("TIMEOUT", outcome.downloadFailureCategory)
            assertEquals(1, outcome.httpRequests)
            Mockito.verify(unpaywallClient, Mockito.never()).findPdfUrls(Mockito.anyString(), Mockito.any())
            assertTrue(elapsedMs < 5_000, "500ms 预算内必须结束（实际 ${elapsedMs}ms）")
        }
    }

    // ── 02（I-1/I-4）：精确单篇读取 ─────────────────────────────────────────

    private fun singleWorkJson(doi: String, pmid: String): String =
        """
        {
          "id": "https://openalex.org/W2741809807",
          "doi": "https://doi.org/$doi",
          "ids": {"pmid": "https://pubmed.ncbi.nlm.nih.gov/$pmid"},
          "title": "The state of OA",
          "publication_year": 2018,
          "primary_location": {"source": {"display_name": "PeerJ"}},
          "best_oa_location": {"pdf_url": "https://example.org/paper.pdf"},
          "locations": [],
          "authorships": [
            {"author": {"display_name": "Smith, John", "orcid": "https://orcid.org/0000-0001-2345-6789", "id": "https://openalex.org/A5023888391"},
             "is_corresponding": true,
             "institutions": [{"display_name": "University of Oxford", "type": "education", "country_code": "GB"}]}
          ]
        }
        """.trimIndent()

    @Test
    fun `fetchWorkByDoi declares SINGLETON, reads the exact work and charges no credits`() {
        stubWorksResponse(singleWorkJson(doi = "10.7717/peerj.4375", pmid = "29456894"))
        val urlCaptor = org.mockito.ArgumentCaptor.forClass(String::class.java)

        val work = dataSource.fetchWorkByDoi("10.7717/peerj.4375")

        Mockito.verify(restTemplate).exchange(
            urlCaptor.capture(), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
        assertTrue(urlCaptor.value.contains("/works/doi:10.7717/peerj.4375"), urlCaptor.value)
        assertNotNull(work)
        assertEquals("10.7717/peerj.4375", work!!.doi)
        assertEquals("29456894", work.pmid)
        assertEquals("The state of OA", work.title)
        assertEquals(1, work.authors.size)
        assertEquals("Smith", work.authors[0].familyNames)
        // A10：`/works/{id}` 单实体读取 0 credit。
        assertEquals(0L, policy.snapshot().confirmedSpentCredits)
    }

    @Test
    fun `fetchWorkByDoi refuses a mismatched source id`() {
        stubWorksResponse(singleWorkJson(doi = "10.7717/peerj.4375", pmid = "29456894"))

        assertThrows(IllegalStateException::class.java) { dataSource.fetchWorkByDoi("10.1111/another") }
    }

    @Test
    fun `fetchWorkByPmid returns null when the work does not exist`() {
        Mockito.`when`(
            restTemplate.exchange(
                Mockito.anyString(), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java),
                Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenThrow(HttpClientErrorException(HttpStatus.NOT_FOUND))

        assertNull(dataSource.fetchWorkByPmid("1"))
    }

    @Test
    fun `fetchWorkByDoi propagates rate limiting instead of degrading the result`() {
        Mockito.`when`(
            restTemplate.exchange(
                Mockito.anyString(), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java),
                Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenThrow(HttpServerErrorException(HttpStatus.TOO_MANY_REQUESTS))

        assertThrows(HttpServerErrorException::class.java) { dataSource.fetchWorkByDoi("10.7717/peerj.4375") }
    }

    @Test
    fun `fetchWorkByDoiWithHash appends politeEmail with query separator instead of ampersand`() {
        val politeProps = properties.copy(politeEmail = "ops@example.com")
        val politePolicy = OpenAlexRequestPolicy(politeProps, TestTimeSource(), budgetStore)
        val politeSource = OpenAlexDataSource(restTemplate, politeProps, europePmc, pdfExtractor, unpaywallClient, politePolicy)
        stubWorksResponse(singleWorkJson(doi = "10.48550/arxiv.2610.21084", pmid = "29456894"))
        val urlCaptor = org.mockito.ArgumentCaptor.forClass(String::class.java)

        val lookup = politeSource.fetchWorkByDoiWithHash("10.48550/arXiv.2610.21084")

        Mockito.verify(restTemplate).exchange(
            urlCaptor.capture(), Mockito.eq(HttpMethod.GET), Mockito.nullable(HttpEntity::class.java),
            Mockito.eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
        assertEquals("https://api.openalex.org/works/doi:10.48550/arXiv.2610.21084?mailto=ops@example.com", urlCaptor.value)
        assertNotNull(lookup)
        assertEquals("10.48550/arxiv.2610.21084", lookup!!.paper.doi)
    }

    @Test
    fun `parseAuthorBase computes disciplineProfile field shares and physics subfield retention`() {
        // 1) Mathematics dominant (90% math + 10% CS) -> targetFieldShare = 0.1
        stubAuthorEnrichment("""{"topics":[
          {"count":45,"display_name":"PDE","field":{"id":"https://openalex.org/fields/26"},"subfield":{"id":"https://openalex.org/subfields/2604"}},
          {"count":5,"display_name":"ML","field":{"id":"https://openalex.org/fields/17"},"subfield":{"id":"https://openalex.org/subfields/1702"}}
        ]}""")
        val mathDp = dataSource.enrichAuthor("A1")!!.disciplineProfile!!
        assertEquals("26", mathDp.primaryFieldId)
        assertEquals("2604", mathDp.primarySubfieldId)
        assertEquals(0.1, mathDp.targetFieldShare)
        assertEquals(0.0, mathDp.medicineShare)
        assertEquals(listOf("1702", "2604"), mathDp.researchSubfieldIds)

        // 2) Retained physics subfields (optics 3107 + cond-mat 3104) -> targetFieldShare = 1.0
        stubAuthorEnrichment("""{"topics":[
          {"count":70,"display_name":"Optics","field":{"id":"https://openalex.org/fields/31"},"subfield":{"id":"https://openalex.org/subfields/3107"}},
          {"count":30,"display_name":"CondMat","field":{"id":"https://openalex.org/fields/31"},"subfield":{"id":"https://openalex.org/subfields/3104"}}
        ]}""")
        val opticsDp = dataSource.enrichAuthor("A2")!!.disciplineProfile!!
        assertEquals("31", opticsDp.primaryFieldId)
        assertEquals("3107", opticsDp.primarySubfieldId)
        assertEquals(1.0, opticsDp.targetFieldShare)

        // 3) Excluded physics subfield (high-energy 3106 80% + CS 17 20%) -> targetFieldShare = 0.2
        stubAuthorEnrichment("""{"topics":[
          {"count":80,"display_name":"HEP","field":{"id":"https://openalex.org/fields/31"},"subfield":{"id":"https://openalex.org/subfields/3106"}},
          {"count":20,"display_name":"CS","field":{"id":"https://openalex.org/fields/17"},"subfield":{"id":"https://openalex.org/subfields/1702"}}
        ]}""")
        val hepDp = dataSource.enrichAuthor("A3")!!.disciplineProfile!!
        assertEquals("31", hepDp.primaryFieldId)
        assertEquals("3106", hepDp.primarySubfieldId)
        assertEquals(0.2, hepDp.targetFieldShare)

        // 4) Clinical medicine dominant (60% Medicine 27 + 40% CS 17)
        stubAuthorEnrichment("""{"topics":[
          {"count":60,"display_name":"Oncology","field":{"id":"https://openalex.org/fields/27"},"subfield":{"id":"https://openalex.org/subfields/2730"}},
          {"count":40,"display_name":"CV","field":{"id":"https://openalex.org/fields/17"},"subfield":{"id":"https://openalex.org/subfields/1707"}}
        ]}""")
        val medDp = dataSource.enrichAuthor("A4")!!.disciplineProfile!!
        assertEquals("27", medDp.primaryFieldId)
        assertEquals(0.6, medDp.medicineShare)
        assertEquals(0.4, medDp.targetFieldShare)
    }
}
