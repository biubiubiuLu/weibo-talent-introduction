package com.weibo.talentintroduction.expert.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.weibo.talentintroduction.config.ElasticsearchProperties
import com.weibo.talentintroduction.expert.domain.DiscoveryIdentity
import com.weibo.talentintroduction.expert.domain.ExpertIndexLevel
import com.weibo.talentintroduction.expert.domain.ExpertProfile
import com.weibo.talentintroduction.expert.domain.ExpertType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.http.HttpEntity
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.client.RestTemplate
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyString
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito
import org.mockito.Mockito.times
import java.time.LocalDateTime

class ExpertSearchServiceTest {
    private val restTemplate = Mockito.mock(RestTemplate::class.java)
    private val mapper = ObjectMapper()
    private val properties = ElasticsearchProperties(
        baseUrl = "https://es.example.com:9200",
        username = "elastic",
        password = "secret",
        rawIndexName = "orcid_info",
        candidateIndexName = "orcid_info_candidate",
        applicationIndexName = "orcid_info_application"
    )
    private val service = ExpertSearchService(
        restTemplate = restTemplate,
        properties = properties,
        expertIndexService = ExpertIndexService(properties, restTemplate, mapper)
    )

    @Test
    fun `maps elasticsearch hits to expert profiles including academic fields`() {
        val body = mapper.readTree(
            """
            {
              "hits": {
                "total": {"value": 123},
                "hits": [
                  {
                    "_source": {
                      "orcidId": "0000-0001",
                      "email": "expert@example.com",
                      "givenNames": "Ada",
                      "familyNames": "Lovelace",
                      "country": "United Kingdom",
                      "keyword": "mathematics",
                      "employment": "University",
                      "hIndex": 42,
                      "citationCount": 1500,
                      "lastPublicationYear": 2025
                    }
                  }
                ]
              }
            }
            """.trimIndent()
        )

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        val result = service.searchExpertsWithEmail(1)

        assertEquals(1, result.experts.size)
        assertEquals("Ada Lovelace", result.experts.single().displayName)
        assertEquals(123L, result.totalHits)
        assertEquals(42, result.experts.single().hIndex)
        assertEquals(1500, result.experts.single().citationCount)
        assertEquals(2025, result.experts.single().lastPublicationYear)
    }

    @Test
    fun `academic fields default to null when absent`() {
        val body = mapper.readTree(
            """
            {
              "hits": {
                "total": {"value": 1},
                "hits": [
                  {
                    "_source": {
                      "orcidId": "0000-0001",
                      "email": "expert@example.com",
                      "givenNames": "Ada",
                      "familyNames": "Lovelace",
                      "country": "United Kingdom"
                    }
                  }
                ]
              }
            }
            """.trimIndent()
        )

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        val result = service.searchExpertsWithEmail(1)

        assertEquals(1, result.experts.size)
        assertNull(result.experts.single().hIndex)
        assertNull(result.experts.single().citationCount)
        assertNull(result.experts.single().lastPublicationYear)
    }

    @Test
    fun `explicit null fields map to Kotlin null not zero`() {
        val body = mapper.readTree(
            """
            {
              "hits": {
                "total": {"value": 1},
                "hits": [
                  {
                    "_source": {
                      "orcidId": "0000-0001",
                      "email": "expert@example.com",
                      "givenNames": "Ada",
                      "familyNames": "Lovelace",
                      "country": "United Kingdom",
                      "hIndex": null,
                      "citationCount": null,
                      "lastPublicationYear": null
                    }
                  }
                ]
              }
            }
            """.trimIndent()
        )

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        val result = service.searchExpertsWithEmail(1)

        assertEquals(1, result.experts.size)
        assertNull(result.experts.single().hIndex)
        assertNull(result.experts.single().citationCount)
        assertNull(result.experts.single().lastPublicationYear)
    }

    @Test
    fun `maps elasticsearch hits to expert profiles with totalHits`() {
        val body = mapper.readTree(
            """
            {
              "hits": {
                "total": {"value": 123},
                "hits": [
                  {
                    "_source": {
                      "orcidId": "0000-0001",
                      "email": "expert@example.com",
                      "givenNames": "Ada",
                      "familyNames": "Lovelace",
                      "country": "United Kingdom",
                      "keyword": "mathematics",
                      "employment": "University"
                    }
                  }
                ]
              }
            }
            """.trimIndent()
        )

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        val result = service.searchExpertsWithEmail(1)

        assertEquals(1, result.experts.size)
        assertEquals("Ada Lovelace", result.experts.single().displayName)
        assertEquals(123L, result.totalHits)
    }

    @Test
    fun `empty response returns zero totalHits`() {
        val body = mapper.readTree(
            """
            {
              "hits": {
                "total": {"value": 0},
                "hits": []
              }
            }
            """.trimIndent()
        )

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        val result = service.searchExpertsWithEmail(1)

        assertEquals(0, result.experts.size)
        assertEquals(0L, result.totalHits)
    }

    @Test
    fun `scroll multi-page processes all batches and cleans up`() {
        val page1 = mapper.readTree(
            """
            {
              "_scroll_id": "scroll-abc",
              "hits": {
                "total": {"value": 5},
                "hits": [
                  {"_source": {"orcidId": "0001", "email": "a@b.com", "givenNames": "A", "familyNames": "B", "country": "GB"}},
                  {"_source": {"orcidId": "0002", "email": "c@d.com", "givenNames": "C", "familyNames": "D", "country": "US"}}
                ]
              }
            }
            """.trimIndent()
        )
        val page2 = mapper.readTree(
            """
            {
              "_scroll_id": "scroll-def",
              "hits": {
                "total": {"value": 5},
                "hits": [
                  {"_source": {"orcidId": "0003", "email": "e@f.com", "givenNames": "E", "familyNames": "F", "country": "FR"}}
                ]
              }
            }
            """.trimIndent()
        )

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search?scroll=5m"),
                eq(HttpMethod.POST),
                any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(page1, HttpStatus.OK))

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/_search/scroll"),
                eq(HttpMethod.POST),
                any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(page2, HttpStatus.OK))

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/_search/scroll"),
                eq(HttpMethod.DELETE),
                any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(mapper.createObjectNode(), HttpStatus.OK))

        val allExperts = mutableListOf<com.weibo.talentintroduction.expert.domain.ExpertProfile>()
        val batchNumbers = mutableListOf<Int>()
        var capturedTotalHits = -1L
        service.scrollExperts(ExpertIndexLevel.CANDIDATE, batchSize = 2) { batch, batchNumber, totalHits ->
            allExperts.addAll(batch)
            batchNumbers.add(batchNumber)
            capturedTotalHits = totalHits
            true
        }

        assertEquals(3, allExperts.size)
        assertEquals("0001", allExperts[0].orcidId)
        assertEquals("0002", allExperts[1].orcidId)
        assertEquals("0003", allExperts[2].orcidId)
        assertEquals(listOf(1, 2), batchNumbers)
        assertEquals(5L, capturedTotalHits)

        Mockito.verify(restTemplate, times(1)).exchange(
            eq("https://es.example.com:9200/_search/scroll"),
            eq(HttpMethod.DELETE),
            any(),
            eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
    }

    @Test
    fun `scroll handler early stop still cleans up scroll`() {
        val page1 = mapper.readTree(
            """
            {
              "_scroll_id": "scroll-xyz",
              "hits": {
                "total": {"value": 10},
                "hits": [
                  {"_source": {"orcidId": "0001", "email": "a@b.com", "givenNames": "A", "familyNames": "B", "country": "GB"}},
                  {"_source": {"orcidId": "0002", "email": "c@d.com", "givenNames": "C", "familyNames": "D", "country": "US"}}
                ]
              }
            }
            """.trimIndent()
        )

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search?scroll=5m"),
                eq(HttpMethod.POST),
                any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(page1, HttpStatus.OK))

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/_search/scroll"),
                eq(HttpMethod.DELETE),
                any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(mapper.createObjectNode(), HttpStatus.OK))

        val processed = mutableListOf<String>()
        service.scrollExperts(ExpertIndexLevel.CANDIDATE, batchSize = 2) { batch, _, _ ->
            processed.addAll(batch.map { it.orcidId })
            false
        }

        assertEquals(2, processed.size)
        assertEquals("0001", processed[0])
        assertEquals("0002", processed[1])

        Mockito.verify(restTemplate, times(1)).exchange(
            eq("https://es.example.com:9200/_search/scroll"),
            eq(HttpMethod.DELETE),
            any(),
            eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
    }

    @Test
    fun `scroll exception mid-processing still cleans up scroll`() {
        val page1 = mapper.readTree(
            """
            {
              "_scroll_id": "scroll-err",
              "hits": {
                "total": {"value": 2},
                "hits": [
                  {"_source": {"orcidId": "0001", "email": "a@b.com", "givenNames": "A", "familyNames": "B", "country": "GB"}}
                ]
              }
            }
            """.trimIndent()
        )

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search?scroll=5m"),
                eq(HttpMethod.POST),
                any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(page1, HttpStatus.OK))

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/_search/scroll"),
                eq(HttpMethod.DELETE),
                any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(mapper.createObjectNode(), HttpStatus.OK))

        try {
            service.scrollExperts(ExpertIndexLevel.CANDIDATE, batchSize = 2) { _, _, _ ->
                error("processing failure")
            }
        } catch (_: Exception) {
        }

        Mockito.verify(restTemplate, times(1)).exchange(
            eq("https://es.example.com:9200/_search/scroll"),
            eq(HttpMethod.DELETE),
            any(),
            eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
    }

    @Test
    fun `maps new academic fields from elasticsearch source`() {
        val body = mapper.readTree(
            """
            {
              "hits": {
                "total": {"value": 1},
                "hits": [
                  {
                    "_source": {
                      "orcidId": "0000-0001-2345-6789",
                      "email": "test@example.com",
                      "givenNames": "John",
                      "familyNames": "Smith",
                      "country": "GB",
                      "hIndex": 15,
                      "citationCount": 500,
                      "lastPublicationYear": 2024,
                      "researchFields": "machine learning",
                      "institution": "University of Oxford",
                      "emailSource": "PAPER_FULLTEXT",
                      "emailVerifiedLevel": 3,
                      "dataSource": "EUROPE_PMC",
                      "externalIds": {"pmcId": "PMC123"}
                    }
                  }
                ]
              }
            }
            """.trimIndent()
        )

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        val result = service.searchExpertsWithEmail(1)
        val profile = result.experts.single()

        assertEquals(15, profile.hIndex)
        assertEquals(500, profile.citationCount)
        assertEquals(2024, profile.lastPublicationYear)
        assertEquals("machine learning", profile.researchFields)
        assertEquals("University of Oxford", profile.institution)
        assertEquals("PAPER_FULLTEXT", profile.emailSource)
        assertEquals(3, profile.emailVerifiedLevel)
        assertEquals("EUROPE_PMC", profile.dataSource)
        assertNotNull(profile.externalIds)
        assertTrue(profile.externalIds!!.contains("PMC123"))
    }

    @Test
    fun `explicit null fields map to Kotlin null not string null`() {
        val body = mapper.readTree(
            """
            {
              "hits": {
                "total": {"value": 1},
                "hits": [
                  {
                    "_source": {
                      "orcidId": "0000-99",
                      "email": null,
                      "givenNames": "Jane",
                      "familyNames": "Doe",
                      "country": null,
                      "keyword": null,
                      "employment": null,
                      "researchFields": null,
                      "institution": null,
                      "emailSource": null,
                      "dataSource": null
                    }
                  }
                ]
              }
            }
            """.trimIndent()
        )

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        val result = service.searchExpertsWithEmail(1)
        val profile = result.experts.single()

        // All explicit nulls should map to Kotlin null, not literal "null"
        assertNull(profile.email)
        assertNull(profile.country)
        assertNull(profile.keyword)
        assertNull(profile.employment)
        assertNull(profile.researchFields)
        assertNull(profile.institution)
        assertNull(profile.emailSource)
        assertNull(profile.dataSource)
    }

    @Test
    fun `orcidId null falls back to orcid then id`() {
        val bodyIdOnly = mapper.readTree(
            """
            {
              "hits": {
                "total": {"value": 1},
                "hits": [
                  {"_source": {"orcidId": null, "orcid": null, "id": "id-only", "givenNames": "A", "familyNames": "B"}}
                ]
              }
            }
            """.trimIndent()
        )

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(bodyIdOnly, HttpStatus.OK))

        val result1 = service.searchExpertsWithEmail(1)
        assertEquals("id-only", result1.experts.single().orcidId)

        val bodyOrcidOnly = mapper.readTree(
            """
            {
              "hits": {
                "total": {"value": 1},
                "hits": [
                  {"_source": {"orcidId": null, "orcid": "0000-orcid", "givenNames": "A", "familyNames": "B"}}
                ]
              }
            }
            """.trimIndent()
        )

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(bodyOrcidOnly, HttpStatus.OK))

        val result2 = service.searchExpertsWithEmail(1)
        assertEquals("0000-orcid", result2.experts.single().orcidId)
    }

    @Test
    fun `searchExperts with NOT_CONTACTED operatorStatus sets correct query body`() {
        val body = mapper.readTree(
            """
            {
              "hits": {
                "total": {"value": 5},
                "hits": [
                  {"_source": {"orcidId": "0001", "email": "a@b.com", "operatorStatus": null}}
                ]
              }
            }
            """.trimIndent()
        )

        val capture = org.mockito.ArgumentCaptor.forClass(HttpEntity::class.java)

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                capture.capture(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        val result = service.searchExperts(10, ExpertIndexLevel.CANDIDATE, operatorStatus = "NOT_CONTACTED")

        assertEquals(1, result.experts.size)
        assertNull(result.experts.first().operatorStatus)

        val requestPayload = capture.value.body as Map<*, *>
        val query = requestPayload["query"] as Map<*, *>
        val bool = query["bool"] as Map<*, *>
        val filter = bool["filter"] as List<*>

        assertTrue(filter.any { it.toString().contains("exists") && it.toString().contains("email") })
        assertTrue(filter.any { it.toString().contains("must_not") && it.toString().contains("exists") && it.toString().contains("operatorStatus") })
    }

    @Test
    fun `searchExperts with CONTACTED operatorStatus and tag sets correct query body`() {
        val body = mapper.readTree(
            """
            {
              "hits": {
                "total": {"value": 1},
                "hits": [
                  {"_source": {"orcidId": "0001", "email": "a@b.com", "operatorStatus": "CONTACTED", "tags": ["verified"]}}
                ]
              }
            }
            """.trimIndent()
        )

        val capture = org.mockito.ArgumentCaptor.forClass(HttpEntity::class.java)

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                capture.capture(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        val result = service.searchExperts(10, ExpertIndexLevel.CANDIDATE, tag = "verified", operatorStatus = "CONTACTED")

        assertEquals(1, result.experts.size)
        assertEquals("CONTACTED", result.experts.first().operatorStatus)

        val requestPayload = capture.value.body as Map<*, *>
        val query = requestPayload["query"] as Map<*, *>
        val bool = query["bool"] as Map<*, *>
        val filter = bool["filter"] as List<*>

        assertTrue(filter.any { it.toString().contains("tags") && it.toString().contains("verified") })
        assertTrue(filter.any { it.toString().contains("operatorStatus") && it.toString().contains("CONTACTED") })
    }

    @Test
    fun `countExperts sends count request with filters`() {
        val responseNode = mapper.readTree("""{"count": 42}""")
        val capture = org.mockito.ArgumentCaptor.forClass(HttpEntity::class.java)

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_count"),
                eq(HttpMethod.POST),
                capture.capture(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(responseNode, HttpStatus.OK))

        val count = service.countExperts(
            level = ExpertIndexLevel.CANDIDATE,
            filters = listOf(mapOf("term" to mapOf("operatorStatus" to "REPLIED")))
        )

        assertEquals(42L, count)
        val requestPayload = capture.value.body as Map<*, *>
        val query = requestPayload["query"] as Map<*, *>
        val bool = query["bool"] as Map<*, *>
        val filter = bool["filter"] as List<*>
        assertTrue(filter.toString().contains("operatorStatus") && filter.toString().contains("REPLIED"))
    }

    @Test
    fun `searchAfterExpertsFiltered paginates with search_after and stops early`() {
        val page1 = mapper.readTree(
            """
            {
              "hits": {
                "hits": [
                  {
                    "_source": {"orcidId": "0001", "email": "a@b.com"},
                    "sort": ["0001"]
                  },
                  {
                    "_source": {"orcidId": "0002", "email": "b@b.com"},
                    "sort": ["0002"]
                  }
                ]
              }
            }
            """.trimIndent()
        )

        val capture = org.mockito.ArgumentCaptor.forClass(HttpEntity::class.java)

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                capture.capture(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(page1, HttpStatus.OK))

        var processedCount = 0
        service.searchAfterExpertsFiltered(
            level = ExpertIndexLevel.CANDIDATE,
            filters = listOf(mapOf("term" to mapOf("operatorStatus" to "CONTACTED"))),
            batchSize = 2
        ) { batch ->
            processedCount += batch.size
            false
        }

        assertEquals(2, processedCount)
        val firstRequest = capture.value.body as Map<*, *>
        val sort = firstRequest["sort"] as List<*>
        assertTrue(sort.toString().contains("orcidId"))
        assertEquals(null, firstRequest["search_after"])
    }

    @Test
    fun `scrollExpertsFiltered sends search request with filters and cleans up`() {
        val page1 = mapper.readTree(
            """
            {
              "_scroll_id": "scroll-123",
              "hits": {
                "total": {"value": 1},
                "hits": [
                  {"_source": {"orcidId": "0001", "email": "a@b.com", "operatorStatus": "CONTACTED"}}
                ]
              }
            }
            """.trimIndent()
        )

        val capture = org.mockito.ArgumentCaptor.forClass(HttpEntity::class.java)

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search?scroll=5m"),
                eq(HttpMethod.POST),
                capture.capture(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(page1, HttpStatus.OK))

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/_search/scroll"),
                eq(HttpMethod.DELETE),
                any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(mapper.createObjectNode(), HttpStatus.OK))

        var processedCount = 0
        service.scrollExpertsFiltered(
            level = ExpertIndexLevel.CANDIDATE,
            filters = listOf(mapOf("term" to mapOf("operatorStatus" to "CONTACTED")))
        ) { batch ->
            processedCount += batch.size
            false
        }

        assertEquals(1, processedCount)
        val requestPayload = capture.value.body as Map<*, *>
        val query = requestPayload["query"] as Map<*, *>
        val bool = query["bool"] as Map<*, *>
        val filter = bool["filter"] as List<*>
        assertTrue(filter.toString().contains("operatorStatus") && filter.toString().contains("CONTACTED"))

        Mockito.verify(restTemplate, times(1)).exchange(
            eq("https://es.example.com:9200/_search/scroll"),
            eq(HttpMethod.DELETE),
            any(),
            eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
    }

    @Test
    fun `maps esDocId from _id field in ES hit`() {
        val body = mapper.readTree(
            """
            {
              "hits": {
                "total": {"value": 1},
                "hits": [
                  {
                    "_id": "ORCID-0000-0001-0002-0003",
                    "_source": {
                      "orcidId": "0000-0001-0002-0003",
                      "email": "expert@example.com",
                      "givenNames": "Ada",
                      "familyNames": "Lovelace"
                    }
                  }
                ]
              }
            }
            """.trimIndent()
        )

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        val result = service.searchExpertsWithEmail(1)
        assertEquals(1, result.experts.size)
        assertEquals("ORCID-0000-0001-0002-0003", result.experts.single().esDocId)
    }

    @Test
    fun `notContactedWithEmailFilters appends wildcard when emailDomain is provided`() {
        val defaultFilters = ExpertSearchService.notContactedWithEmailFilters()
        assertEquals(2, defaultFilters.size)
        
        val filtered = ExpertSearchService.notContactedWithEmailFilters("gmail.com")
        assertEquals(3, filtered.size)
        val wildcardFilter = filtered[2]
        val wildcard = wildcardFilter["wildcard"] as Map<*, *>
        val email = wildcard["email"] as Map<*, *>
        assertEquals("*@gmail.com", email["value"])
    }

    @Test
    fun `searchExperts passes emailDomain wildcard query to ES`() {
        val body = mapper.readTree(
            """
            {
              "hits": {
                "total": {"value": 1},
                "hits": [
                  {"_source": {"orcidId": "0001", "email": "a@gmail.com"}}
                ]
              }
            }
            """.trimIndent()
        )

        val capture = org.mockito.ArgumentCaptor.forClass(HttpEntity::class.java)

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                capture.capture(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        val result = service.searchExperts(10, ExpertIndexLevel.CANDIDATE, emailDomain = "gmail.com")

        assertEquals(1, result.experts.size)
        val requestPayload = capture.value.body as Map<*, *>
        val query = requestPayload["query"] as Map<*, *>
        val bool = query["bool"] as Map<*, *>
        val filter = bool["filter"] as List<*>

        assertTrue(filter.any { it.toString().contains("wildcard") && it.toString().contains("email") && it.toString().contains("*@gmail.com") })
    }

    @Test
    fun `aggregateEmailDomains runs terms aggregation and returns domain counts`() {
        val body = mapper.readTree(
            """
            {
              "aggregations": {
                "email_domains": {
                  "buckets": [
                    {"key": "gmail.com", "doc_count": 10},
                    {"key": "outlook.com", "doc_count": 5}
                  ]
                }
              }
            }
            """.trimIndent()
        )

        val capture = org.mockito.ArgumentCaptor.forClass(HttpEntity::class.java)

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                capture.capture(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        val result = service.aggregateEmailDomains(ExpertIndexLevel.CANDIDATE)

        assertEquals(2, result.size)
        assertEquals("gmail.com", result[0].domain)
        assertEquals(10L, result[0].count)
        assertEquals("outlook.com", result[1].domain)
        assertEquals(5L, result[1].count)

        val requestPayload = capture.value.body as Map<*, *>
        val query = requestPayload["query"] as Map<*, *>
        val bool = query["bool"] as Map<*, *>
        val filter = bool["filter"] as List<*>
        assertTrue(filter.any { it.toString().contains("exists") && it.toString().contains("email") })
        val aggs = requestPayload["aggs"] as Map<*, *>
        assertTrue(aggs.containsKey("email_domains"))
    }

    @Test
    fun `aggregateEmailDomains applies region filter but ignores emailDomain`() {
        val body = mapper.readTree(
            """
            {
              "aggregations": {
                "email_domains": {
                  "buckets": [
                    {"key": "gmail.com", "doc_count": 3}
                  ]
                }
              }
            }
            """.trimIndent()
        )

        val capture = org.mockito.ArgumentCaptor.forClass(HttpEntity::class.java)

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                capture.capture(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        service.aggregateEmailDomains(
            ExpertIndexLevel.CANDIDATE,
            tag = null,
            operatorStatus = null,
            region = "Europe"
        )

        val requestPayload = capture.value.body as Map<*, *>
        val query = requestPayload["query"] as Map<*, *>
        val bool = query["bool"] as Map<*, *>
        val filter = bool["filter"] as List<*>
        assertTrue(filter.any { it.toString().contains("terms") && it.toString().contains("country") })
        assertFalse(filter.any { it.toString().contains("wildcard") && it.toString().contains("email") })
    }

    @Test
    fun `aggregateRegions applies emailDomain filter but ignores region`() {
        val body = mapper.readTree(
            """
            {
              "aggregations": {
                "countries": {
                  "buckets": []
                }
              }
            }
            """.trimIndent()
        )

        val capture = org.mockito.ArgumentCaptor.forClass(HttpEntity::class.java)

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                capture.capture(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        service.aggregateRegions(
            ExpertIndexLevel.CANDIDATE,
            tag = null,
            operatorStatus = null,
            emailDomain = "gmail.com"
        )

        val requestPayload = capture.value.body as Map<*, *>
        val query = requestPayload["query"] as Map<*, *>
        val bool = query["bool"] as Map<*, *>
        val filter = bool["filter"] as List<*>
        assertTrue(filter.any { it.toString().contains("wildcard") && it.toString().contains("*@gmail.com") })
    }

    @Test
    fun `aggregateRegions merges country buckets into region counts`() {
        val body = mapper.readTree(
            """
            {
              "aggregations": {
                "countries": {
                  "buckets": [
                    {"key": "China", "doc_count": 10},
                    {"key": "Japan", "doc_count": 5},
                    {"key": "India", "doc_count": 3},
                    {"key": "Germany", "doc_count": 7},
                    {"key": "US", "doc_count": 12},
                    {"key": "Brazil", "doc_count": 4},
                    {"key": "xyzabc", "doc_count": 2}
                  ]
                }
              }
            }
            """.trimIndent()
        )

        val capture = org.mockito.ArgumentCaptor.forClass(HttpEntity::class.java)

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                capture.capture(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        val result = service.aggregateRegions(ExpertIndexLevel.CANDIDATE)

        val resultMap = result.associate { it.region to it.count }
        assertEquals(10L, resultMap["China"])
        assertEquals(5L, resultMap["Asia (Japan & Korea)"])
        assertEquals(3L, resultMap["Asia (Other)"])
        assertEquals(7L, resultMap["Europe"])
        assertEquals(12L, resultMap["North America"])
        assertEquals(4L, resultMap["South America"])
        assertEquals(2L, resultMap["Other"])

        val requestPayload = capture.value.body as Map<*, *>
        assertEquals(0, requestPayload["size"])
        val aggs = requestPayload["aggs"] as Map<*, *>
        val countriesAgg = aggs["countries"] as Map<*, *>
        val terms = countriesAgg["terms"] as Map<*, *>
        assertEquals("country", terms["field"])
        assertFalse(terms.containsKey("script"))
    }

    @Test
    fun `searchExperts with region adds terms filter on country and nationality`() {
        val body = mapper.readTree(
            """
            {
              "hits": {
                "total": {"value": 1},
                "hits": [
                  {"_source": {"orcidId": "0001", "email": "a@example.com", "country": "GB"}}
                ]
              }
            }
            """.trimIndent()
        )

        val capture = org.mockito.ArgumentCaptor.forClass(HttpEntity::class.java)

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                capture.capture(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        service.searchExperts(10, ExpertIndexLevel.CANDIDATE, region = "Europe")

        val requestPayload = capture.value.body as Map<*, *>
        val query = requestPayload["query"] as Map<*, *>
        val bool = query["bool"] as Map<*, *>
        val filter = bool["filter"] as List<*>

        val regionFilter = filter.firstOrNull { item ->
            val map = item as Map<*, *>
            val innerBool = map["bool"] as? Map<*, *> ?: return@firstOrNull false
            val should = innerBool["should"] as? List<*> ?: return@firstOrNull false
            should.size == 2 &&
                should.any { (it as Map<*, *>)["terms"]?.toString()?.contains("country") == true } &&
                should.any { (it as Map<*, *>)["terms"]?.toString()?.contains("nationality") == true }
        }
        assertNotNull(regionFilter)
        val innerBool = (regionFilter as Map<*, *>)["bool"] as Map<*, *>
        assertEquals(1, innerBool["minimum_should_match"])
    }

    @Test
    fun `countByFieldPresence uses exists filters for SATISFY_ALL`() {
        val responseNode = mapper.readTree("""{"count": 7}""")
        val capture = org.mockito.ArgumentCaptor.forClass(HttpEntity::class.java)

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_count"),
                eq(HttpMethod.POST),
                capture.capture(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(responseNode, HttpStatus.OK))

        val count = service.countByFieldPresence(
            ExpertIndexLevel.CANDIDATE,
            listOf("institution", "country"),
            FieldPresenceMode.SATISFY_ALL
        )

        assertEquals(7L, count)
        val requestPayload = capture.value.body as Map<*, *>
        val filter = ((requestPayload["query"] as Map<*, *>)["bool"] as Map<*, *>)["filter"] as List<*>
        assertTrue(filter.toString().contains("exists") && filter.toString().contains("institution"))
        assertTrue(filter.toString().contains("exists") && filter.toString().contains("country"))
    }

    @Test
    fun `countByFieldPresence uses should must_not exists for MISSING_ANY`() {
        val responseNode = mapper.readTree("""{"count": 3}""")
        val capture = org.mockito.ArgumentCaptor.forClass(HttpEntity::class.java)

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_application/_count"),
                eq(HttpMethod.POST),
                capture.capture(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(responseNode, HttpStatus.OK))

        val count = service.countByFieldPresence(
            ExpertIndexLevel.APPLICATION,
            listOf("institution"),
            FieldPresenceMode.MISSING_ANY
        )

        assertEquals(3L, count)
        val requestPayload = capture.value.body as Map<*, *>
        val bool = ((requestPayload["query"] as Map<*, *>)["bool"] as Map<*, *>)["filter"] as List<*>
        val innerBool = ((bool.first() as Map<*, *>)["bool"] as Map<*, *>)
        assertEquals(1, innerBool["minimum_should_match"])
        assertTrue(innerBool["should"].toString().contains("must_not"))
    }

    @Test
    fun `findRandomByFieldPresence wraps query with function_score random_score and size 20`() {
        val body = mapper.readTree(
            """
            {
              "hits": {
                "hits": [
                  {"_source": {"orcidId": "0001", "email": "a@b.com", "givenNames": "Ada", "familyNames": "Lovelace", "institution": "MIT"}}
                ]
              }
            }
            """.trimIndent()
        )
        val capture = org.mockito.ArgumentCaptor.forClass(HttpEntity::class.java)

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                capture.capture(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        val expert = service.findRandomByFieldPresence(
            ExpertIndexLevel.CANDIDATE,
            listOf("institution"),
            FieldPresenceMode.SATISFY_ALL
        )

        assertNotNull(expert)
        assertEquals("0001", expert!!.orcidId)
        val requestPayload = capture.value.body as Map<*, *>
        assertEquals(20, requestPayload["size"])
        val functionScore = (requestPayload["query"] as Map<*, *>)["function_score"] as Map<*, *>
        assertTrue(functionScore.containsKey("random_score"))
    }

    @Test
    fun `findRandomByFieldPresence filters blank institution for SATISFY_ALL batch`() {
        val body = mapper.readTree(
            """
            {
              "hits": {
                "hits": [
                  {"_source": {"orcidId": "0001", "email": "a@b.com", "givenNames": "A", "familyNames": "One", "institution": "   "}},
                  {"_source": {"orcidId": "0002", "email": "b@b.com", "givenNames": "B", "familyNames": "Two", "institution": "MIT"}}
                ]
              }
            }
            """.trimIndent()
        )

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        val expert = service.findRandomByFieldPresence(
            ExpertIndexLevel.CANDIDATE,
            listOf("institution"),
            FieldPresenceMode.SATISFY_ALL
        )

        assertNotNull(expert)
        assertEquals("0002", expert!!.orcidId)
    }

    @Test
    fun `findRandomByFieldPresence returns null when SATISFY_ALL batch has only blank text values`() {
        val body = mapper.readTree(
            """
            {
              "hits": {
                "hits": [
                  {"_source": {"orcidId": "0001", "email": "a@b.com", "givenNames": "A", "familyNames": "One", "institution": ""}}
                ]
              }
            }
            """.trimIndent()
        )

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        val expert = service.findRandomByFieldPresence(
            ExpertIndexLevel.CANDIDATE,
            listOf("institution"),
            FieldPresenceMode.SATISFY_ALL
        )

        assertNull(expert)
    }

    @Test
    fun `notContactedWithEmailFilters appends term for STEM discipline`() {
        val filters = ExpertSearchService.notContactedWithEmailFilters(discipline = "STEM")
        assertEquals(3, filters.size)
        val term = filters[2]["term"] as Map<*, *>
        assertEquals("STEM", term["disciplineCategory"])
    }

    @Test
    fun `notContactedWithEmailFilters appends must_not exists for UNCLASSIFIED`() {
        val filters = ExpertSearchService.notContactedWithEmailFilters(discipline = "UNCLASSIFIED")
        assertEquals(3, filters.size)
        val bool = filters[2]["bool"] as Map<*, *>
        val mustNot = bool["must_not"] as List<*>
        val exists = (mustNot[0] as Map<*, *>)["exists"] as Map<*, *>
        assertEquals("disciplineCategory", exists["field"])
    }

    @Test
    fun `notContactedWithEmailFilters rejects illegal discipline`() {
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            ExpertSearchService.notContactedWithEmailFilters(discipline = "UNKNOWN")
        }
    }

    @Test
    fun `searchExperts passes discipline term filter to ES`() {
        val body = mapper.readTree(
            """
            {
              "hits": {
                "total": {"value": 1},
                "hits": [
                  {"_source": {"orcidId": "0001", "email": "a@x.com", "disciplineCategory": "HUMANITIES"}}
                ]
              }
            }
            """.trimIndent()
        )
        val entityCaptor = org.mockito.ArgumentCaptor.forClass(HttpEntity::class.java)
        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        service.searchExperts(size = 10, level = ExpertIndexLevel.CANDIDATE, discipline = "HUMANITIES")

        Mockito.verify(restTemplate).exchange(
            eq("https://es.example.com:9200/orcid_info_candidate/_search"),
            eq(HttpMethod.POST),
            entityCaptor.capture(),
            eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
        @Suppress("UNCHECKED_CAST")
        val request = entityCaptor.value.body as Map<String, Any>
        @Suppress("UNCHECKED_CAST")
        val query = request["query"] as Map<String, Any>
        @Suppress("UNCHECKED_CAST")
        val bool = query["bool"] as Map<String, Any>
        @Suppress("UNCHECKED_CAST")
        val filter = bool["filter"] as List<Map<String, Any>>
        val termFilter = filter.first { it.containsKey("term") && (it["term"] as Map<*, *>).containsKey("disciplineCategory") }
        assertEquals("HUMANITIES", (termFilter["term"] as Map<*, *>)["disciplineCategory"])
    }

    @Test
    fun `ALLOWED_EXPERT_TYPES derives exactly from ExpertType enum plus UNCLASSIFIED (I1-1)`() {
        assertEquals(
            ExpertType.values().map { it.name }.toSet() + "UNCLASSIFIED",
            ExpertSearchService.ALLOWED_EXPERT_TYPES
        )
        assertEquals(ExpertType.values().size + 1, ExpertSearchService.ALLOWED_EXPERT_TYPES.size)
        assertTrue("UNCLASSIFIED" in ExpertSearchService.ALLOWED_EXPERT_TYPES)
    }

    @Test
    fun `expertTypesFilter empty list returns null meaning unrestricted (I1-2)`() {
        assertNull(ExpertSearchService.expertTypesFilter(emptyList()))
        assertNull(ExpertSearchService.expertTypesFilter(listOf("  ", "")))
    }

    @Test
    fun `expertTypesFilter single value produces one term predicate (I1-1 I1-3)`() {
        val filter = ExpertSearchService.expertTypesFilter(listOf("ACADEMIC_RND"))
        assertNotNull(filter)
        val bool = filter!!["bool"] as Map<*, *>
        assertEquals(1, bool["minimum_should_match"])
        val should = bool["should"] as List<*>
        assertEquals(1, should.size)
        val term = (should[0] as Map<*, *>)["term"] as Map<*, *>
        assertEquals("ACADEMIC_RND", term["expertClassification.type"])
    }

    @Test
    fun `expertTypesFilter multiple values produces single should with minimum_should_match 1 (I1-3)`() {
        val filter = ExpertSearchService.expertTypesFilter(listOf("PRODUCTION_RND", "ACADEMIC_RND"))
        assertNotNull(filter)
        // I1-3：顶层不得出现平铺的 filter 键（那是 AND，恒零命中），只能是单个 bool.should
        assertEquals(setOf("bool"), filter!!.keys)
        val bool = filter["bool"] as Map<*, *>
        assertEquals(1, bool["minimum_should_match"])
        val should = bool["should"] as List<*>
        assertEquals(2, should.size)
        val types = should.map { ((it as Map<*, *>)["term"] as Map<*, *>)["expertClassification.type"] }
        assertEquals(listOf("PRODUCTION_RND", "ACADEMIC_RND"), types)
    }

    @Test
    fun `expertTypesFilter trims and dedups values like operatorStatusesFilter`() {
        val filter = ExpertSearchService.expertTypesFilter(listOf(" ACADEMIC_RND ", "ACADEMIC_RND", "out_of_scope".uppercase()))
        assertNotNull(filter)
        val bool = filter!!["bool"] as Map<*, *>
        val should = bool["should"] as List<*>
        assertEquals(2, should.size)
    }

    @Test
    fun `expertTypesFilter UNCLASSIFIED produces must_not exists on expertClassification dot type (I1-1)`() {
        val filter = ExpertSearchService.expertTypesFilter(listOf("UNCLASSIFIED"))
        assertNotNull(filter)
        val bool = filter!!["bool"] as Map<*, *>
        val should = bool["should"] as List<*>
        assertEquals(1, should.size)
        val innerBool = (should[0] as Map<*, *>)["bool"] as Map<*, *>
        val mustNot = innerBool["must_not"] as List<*>
        val exists = (mustNot[0] as Map<*, *>)["exists"] as Map<*, *>
        assertEquals("expertClassification.type", exists["field"])
    }

    @Test
    fun `expertTypesFilter rejects unknown value with IllegalArgumentException (I1-1)`() {
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            ExpertSearchService.expertTypesFilter(listOf("NOT_A_TYPE"))
        }
    }

    @Test
    fun `searchExperts with empty expertTypes keeps filter array identical to default (I1-2 I1-4)`() {
        fun captureQueryBody(expertTypes: List<String>): com.fasterxml.jackson.databind.JsonNode {
            val body = mapper.readTree(
                """
                {
                  "hits": {
                    "total": {"value": 1},
                    "hits": [
                      {"_source": {"orcidId": "0001", "email": "a@x.com"}}
                    ]
                  }
                }
                """.trimIndent()
            )
            val entityCaptor = org.mockito.ArgumentCaptor.forClass(HttpEntity::class.java)
            Mockito.`when`(
                restTemplate.exchange(
                    eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                    eq(HttpMethod.POST),
                    any(),
                    eq(com.fasterxml.jackson.databind.JsonNode::class.java)
                )
            ).thenReturn(ResponseEntity(body, HttpStatus.OK))
            service.searchExperts(
                size = 10,
                level = ExpertIndexLevel.CANDIDATE,
                tag = "verified",
                discipline = "STEM",
                expertTypes = expertTypes
            )
            Mockito.verify(restTemplate).exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                entityCaptor.capture(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
            @Suppress("UNCHECKED_CAST")
            return mapper.valueToTree((entityCaptor.value.body as Map<String, Any>)["query"])
        }

        val withDefault = captureQueryBody(emptyList())
        Mockito.clearInvocations(restTemplate)
        val withExplicitEmpty = captureQueryBody(listOf())
        assertEquals(withDefault, withExplicitEmpty)
        // 空集合不追加任何 filter：只有 tag + discipline 两项，无 expertType 结构
        assertEquals(2, withExplicitEmpty["bool"]["filter"].size())
    }

    @Test
    fun `searchExperts passes expertType multi-term should filter to ES (I1-1 I1-3)`() {
        val body = mapper.readTree(
            """
            {
              "hits": {
                "total": {"value": 1},
                "hits": [
                  {"_source": {"orcidId": "0001", "email": "a@x.com"}}
                ]
              }
            }
            """.trimIndent()
        )
        val entityCaptor = org.mockito.ArgumentCaptor.forClass(HttpEntity::class.java)
        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        service.searchExperts(
            size = 10,
            level = ExpertIndexLevel.CANDIDATE,
            expertTypes = listOf("ACADEMIC_RND", "OUT_OF_SCOPE")
        )

        Mockito.verify(restTemplate).exchange(
            eq("https://es.example.com:9200/orcid_info_candidate/_search"),
            eq(HttpMethod.POST),
            entityCaptor.capture(),
            eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
        @Suppress("UNCHECKED_CAST")
        val request = entityCaptor.value.body as Map<String, Any>
        @Suppress("UNCHECKED_CAST")
        val query = request["query"] as Map<String, Any>
        @Suppress("UNCHECKED_CAST")
        val bool = query["bool"] as Map<String, Any>
        @Suppress("UNCHECKED_CAST")
        val filter = bool["filter"] as List<Map<String, Any>>
        val expertTypeFilter = filter.first { it.containsKey("bool") && (it["bool"] as Map<*, *>).containsKey("should") }
        @Suppress("UNCHECKED_CAST")
        val should = (expertTypeFilter["bool"] as Map<String, Any>)["should"] as List<Map<String, Any>>
        assertEquals(2, should.size)
        assertEquals(
            mapOf("bool" to mapOf("should" to listOf(
                mapOf("term" to mapOf("expertClassification.type" to "ACADEMIC_RND")),
                mapOf("term" to mapOf("expertClassification.type" to "OUT_OF_SCOPE"))
            ), "minimum_should_match" to 1)),
            expertTypeFilter
        )
    }

    @Test
    fun `ALLOWED_HAS_FIELDS includes recentWorkTitles so gate fields never 500`() {
        assertTrue("recentWorkTitles" in ExpertSearchService.ALLOWED_HAS_FIELDS)
        assertTrue(
            ExpertSearchService.ALLOWED_HAS_FIELDS.containsAll(
                listOf("employment", "degree", "institution", "researchFields", "patentTitles")
            )
        )
    }

    @Test
    fun `BLANK_EXCLUDABLE_FIELDS equals the keyword-type field set exactly`() {
        assertEquals(
            setOf("researchFields", "recentWorkTitles", "patentTitles", "degree", "country"),
            ExpertSearchService.BLANK_EXCLUDABLE_FIELDS
        )
    }

    @Test
    fun `searchExperts blank-excludes keyword researchFields but uses bare exists for text institution`() {
        val body = mapper.readTree(
            """
            {
              "hits": {
                "total": {"value": 2},
                "hits": [
                  {"_source": {"orcidId": "0001", "email": "a@x.com", "researchFields": "AI", "institution": "USTC"}}
                ]
              }
            }
            """.trimIndent()
        )
        val entityCaptor = org.mockito.ArgumentCaptor.forClass(HttpEntity::class.java)
        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        service.searchExperts(
            size = 10,
            level = ExpertIndexLevel.CANDIDATE,
            hasField = listOf("researchFields", "institution")
        )

        Mockito.verify(restTemplate).exchange(
            eq("https://es.example.com:9200/orcid_info_candidate/_search"),
            eq(HttpMethod.POST),
            entityCaptor.capture(),
            eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
        val request = entityCaptor.value.body as Map<*, *>
        val query = request["query"] as Map<*, *>
        val bool = query["bool"] as Map<*, *>
        val filter = bool["filter"] as List<*>

        // keyword field: exists + must_not term "" (blank values excluded, I-9/I-12)
        val researchFilter = filter.firstOrNull { item ->
            val map = item as Map<*, *>
            val inner = map["bool"] as? Map<*, *>
            inner != null && (inner["must"] as List<*>).toString().contains("researchFields")
        }
        assertNotNull(researchFilter, "researchFields filter missing from: $filter")
        val researchBool = (researchFilter as Map<*, *>)["bool"] as Map<*, *>
        val researchMust = researchBool["must"] as List<*>
        val researchMustNot = researchBool["must_not"] as List<*>
        assertEquals(1, researchMust.size)
        assertEquals(1, researchMustNot.size)
        assertTrue(researchMust.toString().contains("exists") && researchMust.toString().contains("researchFields"))
        val term = (researchMustNot[0] as Map<*, *>)["term"] as Map<*, *>
        assertEquals("", term["researchFields"])

        // text field: bare exists only, no bool wrapper
        val institutionFilter = filter.firstOrNull { item ->
            val map = item as Map<*, *>
            val exists = map["exists"] as? Map<*, *>
            exists != null && exists["field"] == "institution"
        }
        assertNotNull(institutionFilter, "institution filter missing from: $filter")
        assertFalse((institutionFilter as Map<*, *>).containsKey("bool"))
        assertTrue((institutionFilter["exists"] as Map<*, *>)["field"].toString().contains("institution"))
    }

    @Test
    fun `searchExperts rejects unknown hasField with IllegalArgumentException`() {
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            service.searchExperts(
                size = 10,
                level = ExpertIndexLevel.CANDIDATE,
                hasField = listOf("notAnEsField")
            )
        }
    }

    @Test
    fun `countByFieldPresence SATISFY_ALL blank-excludes keyword fields but keeps bare exists for text`() {
        val responseNode = mapper.readTree("""{"count": 7}""")
        val capture = org.mockito.ArgumentCaptor.forClass(HttpEntity::class.java)

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_count"),
                eq(HttpMethod.POST),
                capture.capture(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(responseNode, HttpStatus.OK))

        val count = service.countByFieldPresence(
            ExpertIndexLevel.CANDIDATE,
            listOf("researchFields", "institution"),
            FieldPresenceMode.SATISFY_ALL
        )

        assertEquals(7L, count)
        val requestPayload = capture.value.body as Map<*, *>
        val filter = ((requestPayload["query"] as Map<*, *>)["bool"] as Map<*, *>)["filter"] as List<*>

        val researchFilter = filter.firstOrNull { item ->
            val map = item as Map<*, *>
            val inner = map["bool"] as? Map<*, *>
            inner != null && (inner["must"] as List<*>).toString().contains("researchFields")
        }
        assertNotNull(researchFilter, "researchFields filter missing from: $filter")
        val researchBool = (researchFilter as Map<*, *>)["bool"] as Map<*, *>
        val researchMustNot = researchBool["must_not"] as List<*>
        val term = (researchMustNot[0] as Map<*, *>)["term"] as Map<*, *>
        assertEquals("", term["researchFields"])

        val institutionFilter = filter.firstOrNull { item ->
            val map = item as Map<*, *>
            val exists = map["exists"] as? Map<*, *>
            exists != null && exists["field"] == "institution"
        }
        assertNotNull(institutionFilter, "institution filter missing from: $filter")
        assertFalse((institutionFilter as Map<*, *>).containsKey("bool"))
    }

    @Test
    fun `regionsFilter empty list returns null meaning unrestricted`() {
        assertNull(ExpertSearchService.regionsFilter(emptyList()))
    }

    @Test
    fun `regionsFilter single region equals regionFilter verbatim`() {
        assertEquals(
            ExpertSearchService.regionFilter("China"),
            ExpertSearchService.regionsFilter(listOf("China"))
        )
    }

    @Test
    fun `regionsFilter multiple regions builds one should clause with minimum_should_match 1`() {
        val filter = ExpertSearchService.regionsFilter(listOf("China", "Europe"))
        assertNotNull(filter)
        val bool = (filter as Map<*, *>)["bool"] as Map<*, *>
        val should = bool["should"] as List<*>
        assertEquals(2, should.size)
        assertEquals(1, bool["minimum_should_match"])
    }

    @Test
    fun `regionsFilter rejects unknown region with IllegalArgumentException`() {
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
            ExpertSearchService.regionsFilter(listOf("Mars"))
        }
    }

    @Test
    fun `searchExperts with Other region keeps double-branch should structure (regression I-5)`() {
        val body = mapper.readTree(
            """
            {
              "hits": {
                "total": {"value": 1},
                "hits": [
                  {"_source": {"orcidId": "0001", "email": "a@example.com", "country": "GB"}}
                ]
              }
            }
            """.trimIndent()
        )

        val capture = org.mockito.ArgumentCaptor.forClass(HttpEntity::class.java)

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                capture.capture(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        service.searchExperts(10, ExpertIndexLevel.CANDIDATE, region = "Other")

        val requestPayload = capture.value.body as Map<*, *>
        val query = requestPayload["query"] as Map<*, *>
        val bool = query["bool"] as Map<*, *>
        val filter = bool["filter"] as List<*>

        // REGION_OTHER special case: bool.should of two bool branches
        // (must exists country / nationality + must_not terms known values) + minimum_should_match 1.
        val regionFilter = filter.firstOrNull { item ->
            val map = item as Map<*, *>
            val innerBool = map["bool"] as? Map<*, *> ?: return@firstOrNull false
            val should = innerBool["should"] as? List<*> ?: return@firstOrNull false
            should.size == 2 &&
                should.all { sub ->
                    val subBool = (sub as Map<*, *>)["bool"] as? Map<*, *> ?: return@all false
                    val must = subBool["must"] as? List<*> ?: return@all false
                    val mustNot = subBool["must_not"] as? List<*> ?: return@all false
                    val existsField = ((must[0] as Map<*, *>)["exists"] as? Map<*, *>)?.get("field")
                    (existsField == "country" || existsField == "nationality") &&
                        mustNot.any { (it as Map<*, *>)["terms"] != null }
                }
        }
        assertNotNull(regionFilter, "Other region filter missing from: $filter")
        val innerBool = (regionFilter as Map<*, *>)["bool"] as Map<*, *>
        assertEquals(1, innerBool["minimum_should_match"])
    }

    // ---- I1-5: expertClassification 读取与 mapping ----

    @Test
    fun `search request _source includes expertClassification (I1-5)`() {
        val body = mapper.readTree("""{"hits":{"total":{"value":0},"hits":[]}}""")
        val capture = org.mockito.ArgumentCaptor.forClass(HttpEntity::class.java)

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                capture.capture(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        service.searchExperts(10, ExpertIndexLevel.CANDIDATE)

        val requestPayload = capture.value.body as Map<*, *>
        val source = requestPayload["_source"] as List<*>
        assertTrue(source.contains("expertClassification"), "sourceFields must include expertClassification: $source")
    }

    @Test
    fun `search request _source includes institutionType (I5a-4)`() {
        val body = mapper.readTree("""{"hits":{"total":{"value":0},"hits":[]}}""")
        val capture = org.mockito.ArgumentCaptor.forClass(HttpEntity::class.java)

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                capture.capture(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        service.searchExperts(10, ExpertIndexLevel.CANDIDATE)

        val requestPayload = capture.value.body as Map<*, *>
        val source = requestPayload["_source"] as List<*>
        assertTrue(source.contains("institutionType"), "sourceFields must include institutionType: $source")
    }

    @Test
    fun `toExpertProfile parses institutionType from source (I5a-4)`() {
        val body = mapper.readTree(
            """
            {
              "hits": {
                "total": {"value": 1},
                "hits": [
                  {
                    "_source": {
                      "orcidId": "0000-0001-2345-6789",
                      "email": "test@example.com",
                      "givenNames": "John",
                      "familyNames": "Smith",
                      "country": "GB",
                      "institution": "OpenAlex",
                      "institutionType": "nonprofit"
                    }
                  }
                ]
              }
            }
            """.trimIndent()
        )

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        val profile = service.searchExpertsWithEmail(1).experts.single()
        assertEquals("nonprofit", profile.institutionType)
        assertEquals("OpenAlex", profile.institution)
    }

    @Test
    fun `toExpertProfile institutionType null when key missing or blank (I5a-3)`() {
        val body = mapper.readTree(
            """
            {
              "hits": {
                "total": {"value": 2},
                "hits": [
                  {
                    "_source": {
                      "orcidId": "0000-0001-2345-6789",
                      "email": "missing@example.com",
                      "givenNames": "John",
                      "familyNames": "Smith"
                    }
                  },
                  {
                    "_source": {
                      "orcidId": "0000-0002-2345-6789",
                      "email": "blank@example.com",
                      "givenNames": "Jane",
                      "familyNames": "Doe",
                      "institutionType": ""
                    }
                  }
                ]
              }
            }
            """.trimIndent()
        )

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        val experts = service.searchExpertsWithEmail(2).experts
        assertNull(experts[0].institutionType)
        assertNull(experts[1].institutionType)
    }

    @Test
    fun `missing expertClassification maps to null (I1-5)`() {
        val body = mapper.readTree(
            """
            {
              "hits": {
                "total": {"value": 1},
                "hits": [
                  {"_source": {"orcidId": "0000-0001", "email": "expert@example.com"}}
                ]
              }
            }
            """.trimIndent()
        )

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        val result = service.searchExpertsWithEmail(1)

        assertNull(result.experts.single().expertClassification)
    }

    @Test
    fun `explicit null expertClassification maps to null (I1-5)`() {
        val body = mapper.readTree(
            """
            {
              "hits": {
                "total": {"value": 1},
                "hits": [
                  {"_source": {"orcidId": "0000-0001", "email": "expert@example.com", "expertClassification": null}}
                ]
              }
            }
            """.trimIndent()
        )

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        val result = service.searchExpertsWithEmail(1)

        assertNull(result.experts.single().expertClassification)
    }

    @Test
    fun `unknown expertClassification type maps whole object to null (fail closed, I1-5)`() {
        val body = mapper.readTree(
            """
            {
              "hits": {
                "total": {"value": 1},
                "hits": [
                  {
                    "_source": {
                      "orcidId": "0000-0001",
                      "email": "expert@example.com",
                      "expertClassification": {
                        "type": "MYSTERY_TYPE",
                        "sendable": true,
                        "productionScore": 95,
                        "researchScore": 15,
                        "positiveEvidence": [],
                        "negativeEvidence": [],
                        "version": "rnd-v1-2026",
                        "sourceFingerprint": "abcd1234",
                        "classifiedAt": "2026-01-15 10:30:00"
                      }
                    }
                  }
                ]
              }
            }
            """.trimIndent()
        )

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        val result = service.searchExpertsWithEmail(1)

        assertNull(
            result.experts.single().expertClassification,
            "unknown type must fail closed to null, never silently map to UNKNOWN"
        )
    }

    @Test
    fun `partial expertClassification with missing subfields maps to null (I1-5)`() {
        val body = mapper.readTree(
            """
            {
              "hits": {
                "total": {"value": 1},
                "hits": [
                  {
                    "_source": {
                      "orcidId": "0000-0001",
                      "email": "expert@example.com",
                      "expertClassification": {
                        "type": "PRODUCTION_RND",
                        "productionScore": 95,
                        "researchScore": 15,
                        "positiveEvidence": ["PROD_PATENTS"],
                        "negativeEvidence": [],
                        "version": "rnd-v1-2026",
                        "sourceFingerprint": "abcd1234"
                      }
                    }
                  }
                ]
              }
            }
            """.trimIndent()
        )

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        val result = service.searchExpertsWithEmail(1)

        assertNull(
            result.experts.single().expertClassification,
            "missing classifiedAt must fail closed to null"
        )
    }

    @Test
    fun `classifiedAt accepts strict Jackson arrays and preserves legacy formats in every layer`() {
        val valid = listOf(
            "[2026,10,22,2,47]" to LocalDateTime.of(2026, 10, 22, 2, 47),
            "[2026,10,22,2,47,14]" to LocalDateTime.of(2026, 10, 22, 2, 47, 14),
            "[2026,10,22,2,47,14,390627000]" to LocalDateTime.of(2026, 10, 22, 2, 47, 14, 390627000),
            "[2024,2,29,23,59,59,999999999]" to LocalDateTime.of(2024, 2, 29, 23, 59, 59, 999999999),
            "[2026,10,22,2,47,14,0]" to LocalDateTime.of(2026, 10, 22, 2, 47, 14),
            "\"2026-10-22 02:47:14\"" to LocalDateTime.of(2026, 10, 22, 2, 47, 14),
            "\"2026-10-22\"" to LocalDateTime.of(2026, 10, 22, 0, 0),
            "1768444200000" to LocalDateTime.ofInstant(
                java.time.Instant.ofEpochMilli(1768444200000), java.time.ZoneId.systemDefault())
        )
        for (level in ExpertIndexLevel.values()) {
            for ((json, expected) in valid) {
                assertEquals(expected, readClassificationDate(json, level), "$level: $json")
            }
        }
    }

    @Test
    fun `classifiedAt rejects malformed arrays without truncation or current-time fallback`() {
        val invalid = listOf(
            "[]", "[2026,10,22,2]", "[2026,10,22,2,47,14,0,1]",
            "[2026,10,22,2,47.0]", "[2026,10,22,2,47.5]",
            "[2026,10,22,2,2147483648]", "[2026,10,22,2,-2147483649]",
            "[18446744073709553642,10,22,2,47]", "[2026,10,22,2,\"47\"]",
            "[2026,10,22,2,null]", "[2026,10,22,2,true]", "[2026,10,22,2,[]]",
            "[2026,13,22,2,47]", "[2026,0,22,2,47]", "[2026,2,29,2,47]",
            "[2026,4,31,2,47]", "[2026,10,0,2,47]", "[2026,10,22,24,47]",
            "[2026,10,22,-1,47]", "[2026,10,22,2,60]", "[2026,10,22,2,47,60]",
            "[2026,10,22,2,47,14,-1]", "[2026,10,22,2,47,14,1000000000]",
            "[1000000000,10,22,2,47]", "\"2026-10-22T02:47:14\"", "{}", "null"
        )
        for (level in ExpertIndexLevel.values()) {
            for (json in invalid) {
                assertNull(readClassificationDate(json, level), "$level: $json")
            }
        }
    }

    private fun readClassificationDate(json: String, level: ExpertIndexLevel): LocalDateTime? {
        val body = mapper.readTree("""
            {"hits":{"total":{"value":1},"hits":[{"_source":{
                "orcidId":"DATE-FIXTURE","email":"date@example.com",
                "expertClassification":{"type":"ACADEMIC_RND","productionScore":0,"researchScore":95,
                "positiveEvidence":["ACADEMIC"],"negativeEvidence":[],"version":"fixture-v1",
                "sourceFingerprint":"fixture-fingerprint","classifiedAt":$json}
            }}]}}
        """.trimIndent())
        Mockito.`when`(restTemplate.exchange(
            eq("${properties.baseUrl}/${ExpertIndexService(properties, restTemplate, mapper).indexName(level)}/_search"),
            eq(HttpMethod.POST), any(), eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )).thenReturn(ResponseEntity.ok(body))
        return service.searchExpertsWithEmail(1, level).experts.single().expertClassification?.classifiedAt
    }

    @Test
    fun `classifiedAt supports date-only and epoch_millis formats (I1-5)`() {
        val body = mapper.readTree(
            """
            {
              "hits": {
                "total": {"value": 2},
                "hits": [
                  {
                    "_source": {
                      "orcidId": "0000-0001",
                      "email": "a@example.com",
                      "expertClassification": {
                        "type": "ACADEMIC_RND",
                        "sendable": true,
                        "productionScore": 0,
                        "researchScore": 95,
                        "positiveEvidence": [],
                        "negativeEvidence": [],
                        "version": "rnd-v1-2026",
                        "sourceFingerprint": "abcd1234",
                        "classifiedAt": "2026-01-15"
                      }
                    }
                  },
                  {
                    "_source": {
                      "orcidId": "0000-0002",
                      "email": "b@example.com",
                      "expertClassification": {
                        "type": "ACADEMIC_RND",
                        "sendable": true,
                        "productionScore": 0,
                        "researchScore": 95,
                        "positiveEvidence": [],
                        "negativeEvidence": [],
                        "version": "rnd-v1-2026",
                        "sourceFingerprint": "abcd1234",
                        "classifiedAt": 1768444200000
                      }
                    }
                  }
                ]
              }
            }
            """.trimIndent()
        )

        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        val result = service.searchExpertsWithEmail(2)

        val experts = result.experts
        assertEquals(2, experts.size)
        assertEquals(LocalDateTime.of(2026, 1, 15, 0, 0), experts[0].expertClassification?.classifiedAt)
        assertNotNull(experts[1].expertClassification?.classifiedAt, "epoch_millis classifiedAt must parse")
    }

    @Test
    fun `all three ES mappings declare identical expertClassification object (I1-5)`() {
        fun readProperties(name: String) =
            mapper.readTree(
                ExpertSearchServiceTest::class.java.getResourceAsStream("/es/$name.json")!!
            ).path("mappings").path("properties")

        val raw = readProperties("orcid_info_raw")
        val candidate = readProperties("orcid_info_candidate")
        val application = readProperties("orcid_info_application")

        val rawEc = raw.path("expertClassification")
        assertFalse(rawEc.isMissingNode, "RAW mapping must declare expertClassification")
        assertEquals(rawEc, candidate.path("expertClassification"), "CANDIDATE mapping must be identical")
        assertEquals(rawEc, application.path("expertClassification"), "APPLICATION mapping must be identical")

        val props = rawEc.path("properties")
        assertEquals("keyword", props.path("type").path("type").asText())
        assertEquals("boolean", props.path("sendable").path("type").asText())
        assertEquals("integer", props.path("productionScore").path("type").asText())
        assertEquals("integer", props.path("researchScore").path("type").asText())
        assertEquals("keyword", props.path("positiveEvidence").path("type").asText())
        assertEquals("keyword", props.path("negativeEvidence").path("type").asText())
        assertEquals("keyword", props.path("version").path("type").asText())
        assertEquals("keyword", props.path("sourceFingerprint").path("type").asText())
        assertEquals("date", props.path("classifiedAt").path("type").asText())
        assertEquals(
            "yyyy-MM-dd HH:mm:ss||yyyy-MM-dd||epoch_millis",
            props.path("classifiedAt").path("format").asText()
        )

        // 不使用 enabled:false；无根级第二事实源（I1-5、M-3）
        assertFalse(rawEc.toString().contains("enabled"))
        assertFalse(raw.has("sendable"))
        assertFalse(raw.has("expertType"))
        assertTrue(raw.has("expertClassification"))
    }

    // ──── I4: INTRODUCTION type gate (child 04) ─────────────────────────────

    @Test
    fun `MATCH_NONE_FILTER is a never-matching must_not match_all bool (I4-2)`() {
        assertEquals(
            mapOf(
                "bool" to mapOf("must_not" to listOf(mapOf("match_all" to emptyMap<String, Any>())))
            ),
            ExpertSearchService.MATCH_NONE_FILTER
        )
    }

    @Test
    fun `searchExpertsWithEmail stays a generic query without the sendable term (I3-2)`() {
        val body = mapper.readTree("""{"hits":{"total":{"value":0},"hits":[]}}""")
        val entityCaptor = org.mockito.ArgumentCaptor.forClass(HttpEntity::class.java)
        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        service.searchExpertsWithEmail(1)

        Mockito.verify(restTemplate).exchange(
            eq("https://es.example.com:9200/orcid_info_candidate/_search"),
            eq(HttpMethod.POST),
            entityCaptor.capture(),
            eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
        val request = entityCaptor.value.body as Map<*, *>
        val filter = ((request["query"] as Map<*, *>)["bool"] as Map<*, *>)["filter"] as List<*>
        assertEquals(1, filter.size, "generic searchExpertsWithEmail must keep only exists email")
        assertFalse(filter.toString().contains("expertClassification"), "generic query must not carry the sendable term")
    }

    // ──── I2: 旧首发链路显式类型集合（child 02） ─────────────────────────────

    @Test
    fun `searchExpertsByTypesWithEmail filter is exactly exists email plus types filter (I2-4)`() {
        val body = mapper.readTree(
            """
            {
              "hits": {
                "total": {"value": 1},
                "hits": [
                  {
                    "_source": {
                      "orcidId": "0001",
                      "email": "a@example.com",
                      "givenNames": "Ada",
                      "familyNames": "Lovelace",
                      "expertClassification": {
                        "type": "PRODUCTION_RND",
                        "productionScore": 80,
                        "researchScore": 20,
                        "positiveEvidence": ["RND_PRODUCTION"],
                        "negativeEvidence": [],
                        "version": "rnd-v2-2026",
                        "sourceFingerprint": "fp",
                        "classifiedAt": "2026-08-01 12:00:00"
                      }
                    }
                  }
                ]
              }
            }
            """.trimIndent()
        )
        val entityCaptor = org.mockito.ArgumentCaptor.forClass(HttpEntity::class.java)
        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        val types = listOf("PRODUCTION_RND", "OUT_OF_SCOPE")
        val result = service.searchExpertsByTypesWithEmail(1, expertTypes = types)

        Mockito.verify(restTemplate).exchange(
            eq("https://es.example.com:9200/orcid_info_candidate/_search"),
            eq(HttpMethod.POST),
            entityCaptor.capture(),
            eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
        val request = entityCaptor.value.body as Map<*, *>
        val query = request["query"] as Map<*, *>
        val bool = query["bool"] as Map<*, *>
        val filter = bool["filter"] as List<*>
        assertEquals(2, filter.size, "types query must use only configured expert types and email presence")
        assertFalse(filter.toString().contains("identityVerification"))
        assertTrue(filter.toString().contains("exists") && filter.toString().contains("email"))
        assertEquals(
            ExpertSearchService.expertTypesFilter(types),
            filter.firstOrNull { item -> item == ExpertSearchService.expertTypesFilter(types) }
        )
        // I2-4: 不得混入 sendable/version 等任何其他条件（M-1）。
        assertFalse(filter.toString().contains("sendable"), "I2-4: types query must not carry the sendable gate")
        assertFalse(filter.toString().contains("expertClassification.version"), "I2-4: types query must not carry the version gate")
        // 排序与旧方法一致 —— CANDIDATE 使用 candidateValidatedAt。
        val sort = request["sort"] as List<*>
        assertTrue(sort.toString().contains("candidateValidatedAt"), "CANDIDATE sort must be candidateValidatedAt: $sort")

        // 结果映射仍完整（含分类对象）。
        assertEquals(1, result.experts.size)
        assertEquals("0001", result.experts.single().orcidId)
        assertEquals(ExpertType.PRODUCTION_RND, result.experts.single().expertClassification?.type)
        assertEquals(1L, result.totalHits)
    }

    @Test
    fun `searchExpertsByTypesWithEmail rejects empty expertTypes (I2-2)`() {
        val ex = assertThrows(IllegalArgumentException::class.java) {
            service.searchExpertsByTypesWithEmail(1, expertTypes = emptyList())
        }
        assertTrue(ex.message!!.contains("expertTypes must not be empty"))
    }

    @Test
    fun `searchExpertsByTypesWithEmail honors explicit level and its sort (I2-4)`() {
        val body = mapper.readTree("""{"hits":{"total":{"value":0},"hits":[]}}""")
        val entityCaptor = org.mockito.ArgumentCaptor.forClass(HttpEntity::class.java)
        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_application/_search"),
                eq(HttpMethod.POST),
                any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        val result = service.searchExpertsByTypesWithEmail(5, ExpertIndexLevel.APPLICATION, listOf("ACADEMIC_RND"))

        assertEquals(0, result.experts.size)
        assertEquals(0L, result.totalHits)
        Mockito.verify(restTemplate).exchange(
            eq("https://es.example.com:9200/orcid_info_application/_search"),
            eq(HttpMethod.POST),
            entityCaptor.capture(),
            eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
        val request = entityCaptor.value.body as Map<*, *>
        val filter = ((request["query"] as Map<*, *>)["bool"] as Map<*, *>)["filter"] as List<*>
        assertEquals(
            ExpertSearchService.expertTypesFilter(listOf("ACADEMIC_RND")),
            filter.firstOrNull { item -> item == ExpertSearchService.expertTypesFilter(listOf("ACADEMIC_RND")) }
        )
        val sort = request["sort"] as List<*>
        assertTrue(sort.toString().contains("applicationPromotedAt"), "APPLICATION sort must be applicationPromotedAt: $sort")
    }

    @Test
    fun `searchExpertsByTypesWithEmail sends explicit from offset and defaults to zero (I-3)`() {
        val body = mapper.readTree("""{"hits":{"total":{"value":0},"hits":[]}}""")
        val entityCaptor = org.mockito.ArgumentCaptor.forClass(HttpEntity::class.java)
        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST),
                any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        service.searchExpertsByTypesWithEmail(1, expertTypes = listOf("PRODUCTION_RND"))
        service.searchExpertsByTypesWithEmail(1, expertTypes = listOf("PRODUCTION_RND"), from = 7)

        Mockito.verify(restTemplate, Mockito.times(2)).exchange(
            eq("https://es.example.com:9200/orcid_info_candidate/_search"),
            eq(HttpMethod.POST),
            entityCaptor.capture(),
            eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
        val bodies = entityCaptor.allValues.map { it.body as Map<*, *> }
        // 既有调用行为逐字不变：默认分页起点为 0；旧首发可显式指定页起点。
        assertEquals(0, (bodies[0]["from"] as Number).toInt())
        assertEquals(7, (bodies[1]["from"] as Number).toInt())
    }

    // ── 子计划 06：按真实 _id 批量定位文档（I-1）──

    @Test
    fun `findByDocumentIds reads by real _id through _mget and skips missing documents (I-1)`() {
        val body = mapper.readTree(
            """
            {
              "docs": [
                {"_index": "orcid_info", "_id": "DOC-1", "found": true,
                 "_source": {"orcidId": "DOC-1", "email": "expert@example.com", "givenNames": "Ada",
                             "familyNames": "Lovelace", "country": "United Kingdom", "hIndex": 9}},
                {"_index": "orcid_info", "_id": "DOC-GONE", "found": false}
              ]
            }
            """.trimIndent()
        )
        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/_mget"),
                eq(HttpMethod.POST),
                any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        val profiles = service.findByDocumentIds(ExpertIndexLevel.RAW, listOf("DOC-1", "DOC-GONE"))

        assertEquals(1, profiles.size, "found=false 的文档不产出条目")
        assertEquals("DOC-1", profiles.single().esDocId)
        assertEquals(9, profiles.single().hIndex)
        assertEquals("expert@example.com", profiles.single().email)

        val entityCaptor = org.mockito.ArgumentCaptor.forClass(HttpEntity::class.java)
        Mockito.verify(restTemplate).exchange(
            eq("https://es.example.com:9200/_mget"),
            eq(HttpMethod.POST),
            entityCaptor.capture(),
            eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
        val request = entityCaptor.value.body as Map<*, *>
        val docs = request["docs"] as List<*>
        assertEquals(listOf("DOC-1", "DOC-GONE"), docs.map { (it as Map<*, *>)["_id"] })
        assertTrue(docs.all { (it as Map<*, *>)["_index"] == "orcid_info" }, "_index 必须是目标层")
        assertTrue((docs[0] as Map<*, *>).containsKey("_source"), "复用与列表/详情一致的字段集")
    }

    @Test
    fun `findByDocumentIds makes no request for an empty or blank id list (I-1)`() {
        assertTrue(service.findByDocumentIds(ExpertIndexLevel.RAW, emptyList()).isEmpty())
        assertTrue(service.findByDocumentIds(ExpertIndexLevel.RAW, listOf("  ")).isEmpty())
        org.mockito.Mockito.verifyNoInteractions(restTemplate)
    }

    @Test
    fun `all three layers project structured field IDs without inventing evidence for old documents`() {
        val body = mapper.readTree(
            """
            {"hits":{"total":{"value":4},"hits":[
              {"_id":"REAL-1","_source":{"orcidId":"legacy","researchFields":"Physics","disciplineCategory":"STEM","institution":"University"}},
              {"_id":"REAL-2","_source":{"orcidId":"explicit-null","researchFieldIds":null}},
              {"_id":"REAL-3","_source":{"orcidId":"empty","researchFieldIds":[]}},
              {"_id":"REAL-4","_source":{"orcidId":"structured","researchFieldIds":["17","22"]}}
            ]}}
            """.trimIndent()
        )
        val layers = linkedMapOf<String, Any>()
        for (level in ExpertIndexLevel.values()) {
            val url = "https://es.example.com:9200/${serviceIndexName(level)}/_search"
            val capture = org.mockito.ArgumentCaptor.forClass(HttpEntity::class.java)
            Mockito.`when`(
                restTemplate.exchange(
                    eq(url), eq(HttpMethod.POST), capture.capture(),
                    eq(com.fasterxml.jackson.databind.JsonNode::class.java)
                )
            ).thenReturn(ResponseEntity(body, HttpStatus.OK))

            val profiles = service.searchExperts(10, level).experts
            assertEquals(listOf("REAL-1", "REAL-2", "REAL-3", "REAL-4"), profiles.map { it.esDocId })
            assertNull(profiles[0].researchFieldIds, "old documents cannot infer evidence from free text")
            assertNull(profiles[1].researchFieldIds)
            assertEquals(emptyList<String>(), profiles[2].researchFieldIds)
            assertEquals(listOf("17", "22"), profiles[3].researchFieldIds)
            val request = capture.value.body as Map<*, *>
            assertTrue((request["_source"] as List<*>).contains("researchFieldIds"), "$level must project field IDs")
            val mapping = mapper.readTree(
                javaClass.getResourceAsStream("/es/orcid_info_${level.name.lowercase()}.json")!!
            ).path("mappings")
            val fieldType = mapping.path("properties").path("researchFieldIds").path("type").asText()
            assertFalse(mapping.path("dynamic").asBoolean(), "$level mapping must stay dynamic=false")
            assertEquals("keyword", fieldType)
            layers[level.name] = mapOf(
                "index" to serviceIndexName(level),
                "mappingType" to fieldType,
                "dynamic" to mapping.path("dynamic").asBoolean(),
                "projected" to (request["_source"] as List<*>).contains("researchFieldIds"),
                "readback" to profiles.map { mapOf("_id" to it.esDocId, "researchFieldIds" to it.researchFieldIds) }
            )
        }
        val output = java.nio.file.Paths.get("target/discovery-plan-acceptance/09b.json")
        java.nio.file.Files.createDirectories(output.parent)
        val report = mapOf(
            "fixture" to "isolated-three-layer-structured-field-readback",
            "layers" to layers,
            "targetOpenAlexFieldIds" to
                com.weibo.talentintroduction.discovery.domain.SubjectScopeCatalog.targetOpenAlexFieldIds().sorted()
        )
        java.nio.file.Files.write(output, mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(report))
    }

    // ──── 02 I-1/I-3：institutionEvidence / filterResult 三层声明与读取 ────────

    @Test
    fun `all three ES layers declare institutionEvidence as a keyword (I-1)`() {
        for (name in listOf("orcid_info_raw", "orcid_info_candidate", "orcid_info_application")) {
            val mapping = mapper.readTree(javaClass.getResourceAsStream("/es/$name.json")!!).path("mappings")
            val props = mapping.path("properties")
            assertFalse(mapping.path("dynamic").asBoolean(), "$name 根级必须保持 dynamic=false")
            assertEquals(
                "keyword", props.path("institutionEvidence").path("type").asText(),
                "$name 必须声明 institutionEvidence keyword"
            )
            assertEquals(
                "keyword", props.path("filterResult").path("type").asText(),
                "$name 必须保留 filterResult keyword"
            )
        }
    }

    /**
     * 02（I-3）：用真实 `_source` 形状驱动一次读取，返回投影后的 [ExpertProfile]，
     * 并顺带断言发送投影确实点名了 `institutionEvidence` 与 `filterResult`。
     */
    private fun readProfilesFromSources(
        level: ExpertIndexLevel,
        docs: List<Pair<String, Map<String, Any?>>>
    ): List<ExpertProfile> {
        val hits = mapper.createArrayNode()
        docs.forEach { (id, source) ->
            hits.addObject().put("_id", id).replace("_source", mapper.valueToTree(source))
        }
        val body = mapper.createObjectNode().apply {
            replace("hits", mapper.createObjectNode().apply {
                replace("total", mapper.createObjectNode().put("value", docs.size))
                replace("hits", hits)
            })
        }
        val capture = org.mockito.ArgumentCaptor.forClass(HttpEntity::class.java)
        val url = "https://es.example.com:9200/${serviceIndexName(level)}/_search"
        Mockito.`when`(
            restTemplate.exchange(
                eq(url), eq(HttpMethod.POST), capture.capture(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        val profiles = service.searchExperts(10, level).experts
        val request = capture.value.body as Map<*, *>
        val source = request["_source"] as List<*>
        assertTrue(source.contains("institutionEvidence"), "$level _source 必须投影 institutionEvidence")
        assertTrue(source.contains("filterResult"), "$level _source 必须投影 filterResult")
        return profiles
    }

    /** 02：一份「单机构 + 三证齐全」的 ES 文档（`externalIds` 与 `identityVerification` 逐字对应）。 */
    private fun signedInstitutionSource(): Map<String, Any?> {
        val externalIds = linkedMapOf<String, Any?>(
            "pmcId" to "PMC1", "doi" to "10.0/PMC1",
            "orcid" to "0000-0001", "openAlexAuthorId" to "A5023888391"
        )
        val identity = linkedMapOf<String, Any?>(
            "status" to "VERIFIED", "version" to DiscoveryIdentity.VERSION, "email" to "su.kim@snu.ac.kr",
            "givenNames" to "Su", "familyNames" to "Kim", "source" to "JATS_SHA256",
            "evidenceHash" to "a".repeat(64), "orcid" to "0000-0001", "openAlexAuthorId" to "A5023888391"
        )
        // 写入时的档案主键仍是作者 ORCID 值（buildProfile → toIndexMap 才把它换成 EMAIL-*）。
        val written = ExpertProfile(
            esDocId = "EMAIL-signed-1", orcidId = "0000-0001", email = "su.kim@snu.ac.kr",
            givenNames = "Su", familyNames = "Kim", country = "Republic of Korea", keyword = null,
            employment = null, institution = "Seoul National University", institutionType = "education",
            externalIds = mapper.writeValueAsString(externalIds),
            identityVerification = DiscoveryIdentity.read(mapper.valueToTree(identity))
        )
        val token = DiscoveryIdentity.institutionEvidence(
            written, DiscoveryIdentity.EVIDENCE_SOURCE_JATS
        ) ?: error("fixture 必须能签发证据 token")
        return linkedMapOf(
            "orcidId" to "EMAIL-signed-1", "email" to "su.kim@snu.ac.kr", "givenNames" to "Su",
            "familyNames" to "Kim", "country" to "Republic of Korea",
            "institution" to "Seoul National University", "institutionType" to "education",
            "externalIds" to externalIds, "identityVerification" to identity,
            "filterResult" to "PASSED", "institutionEvidence" to token, "tags" to listOf("discovered")
        )
    }

    @Test
    fun `all three layers read institutionEvidence and filterResult without inventing evidence for old documents (I-3)`() {
        val signed = signedInstitutionSource()
        val token = signed["institutionEvidence"] as String
        val legacy = linkedMapOf<String, Any?>("orcidId" to "old-business-key", "institution" to "Some University")

        for (level in ExpertIndexLevel.values()) {
            val profiles = readProfilesFromSources(level, listOf("OLD-1" to legacy, "SIGNED-1" to signed))

            assertEquals(listOf("OLD-1", "SIGNED-1"), profiles.map { it.esDocId })
            assertNull(profiles[0].institutionEvidence, "$level 旧文档没有该字段 → null，绝不默认合格")
            assertNull(profiles[0].filterResult, "$level 旧文档没有资格字段 → null")
            assertEquals(token, profiles[1].institutionEvidence, "$level 必须读出 ES 里的证据 token")
            assertEquals("PASSED", profiles[1].filterResult, "$level 必须读出 ES 里的资格")
            assertTrue(
                DiscoveryIdentity.validInstitutionEvidence(profiles[1]),
                "$level 读出的档案必须能被唯一验签函数重算通过（签发与读取投影同口径）"
            )
        }
    }

    @Test
    fun `institution evidence read from ES stops verifying when the institution changed (I-2)`() {
        val signed = signedInstitutionSource()
        val tampered = linkedMapOf<String, Any?>().apply {
            putAll(signed)
            put("institution", "Korea University")
        }

        val profiles = readProfilesFromSources(
            ExpertIndexLevel.RAW, listOf("SIGNED-1" to tampered)
        )

        assertEquals("Korea University", profiles.single().institution, "机构显示值必须原样读出")
        assertFalse(
            DiscoveryIdentity.validInstitutionEvidence(profiles.single()),
            "保留旧 token 的篡改机构必须验签失败，绝不把历史证据挂到另一家机构上"
        )
    }

    @Test
    fun `all three layers project institutionEvidence and filterResult into the read model (I-3)`() {
        // ES 只返回 _source 里点名的字段：投影漏掉这两个键，发送模型就永远读不到证据与资格。
        for (level in ExpertIndexLevel.values()) {
            val body = mapper.readTree("""{"hits":{"total":{"value":0},"hits":[]}}""")
            val capture = org.mockito.ArgumentCaptor.forClass(HttpEntity::class.java)
            val url = "https://es.example.com:9200/${serviceIndexName(level)}/_search"
            Mockito.`when`(
                restTemplate.exchange(
                    eq(url), eq(HttpMethod.POST), capture.capture(),
                    eq(com.fasterxml.jackson.databind.JsonNode::class.java)
                )
            ).thenReturn(ResponseEntity(body, HttpStatus.OK))

            service.searchExperts(10, level)

            val request = capture.value.body as Map<*, *>
            val source = request["_source"] as List<*>
            assertTrue(
                source.contains("institutionEvidence"),
                "$level _source 必须投影 institutionEvidence: $source"
            )
            assertTrue(source.contains("filterResult"), "$level _source 必须投影 filterResult: $source")
        }
    }

    // ── 06：人物口径分区读取（新增方法；不改既有方法单位）────────────────────────────

    @Test
    fun `searchExpertsWithSort returns profiles with ES sort tokens`() {
        val body = mapper.readTree(
            """
            {
              "hits": {
                "total": {"value": 2},
                "hits": [
                  {"_id": "doc-a", "sort": [1700000000000], "_source": {"orcidId": "doc-a", "email": "a@x.com"}},
                  {"_id": "doc-b", "sort": [1600000000000], "_source": {"orcidId": "doc-b", "email": "b@x.com"}}
                ]
              }
            }
            """.trimIndent()
        )
        val capture = org.mockito.ArgumentCaptor.forClass(HttpEntity::class.java)
        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST), capture.capture(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        val hits = service.searchExpertsWithSort(
            level = ExpertIndexLevel.CANDIDATE,
            filters = listOf(mapOf("term" to mapOf("tags" to "discovered"))),
            from = 0, size = 10
        )

        assertEquals(2, hits.size)
        assertEquals("doc-a", hits[0].profile.esDocId)
        assertEquals(listOf<Any?>(1700000000000L), hits[0].sort)
        // 显示排序（CANDIDATE）必须命中 candidateValidatedAt 降序。
        val request = capture.value.body as Map<*, *>
        assertTrue(request["sort"].toString().contains("candidateValidatedAt"))
    }

    @Test
    fun `scrollExpertsFilteredWithSort streams sorted batches and closes scroll`() {
        val page1 = mapper.readTree(
            """
            {
              "_scroll_id": "s1",
              "hits": {
                "total": {"value": 3},
                "hits": [
                  {"_id": "d1", "sort": [3], "_source": {"orcidId": "d1", "email": "d1@x.com"}},
                  {"_id": "d2", "sort": [2], "_source": {"orcidId": "d2", "email": "d2@x.com"}}
                ]
              }
            }
            """.trimIndent()
        )
        val page2 = mapper.readTree(
            """
            {
              "_scroll_id": "s2",
              "hits": {
                "total": {"value": 3},
                "hits": [
                  {"_id": "d3", "sort": [1], "_source": {"orcidId": "d3", "email": "d3@x.com"}}
                ]
              }
            }
            """.trimIndent()
        )
        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search?scroll=5m"),
                eq(HttpMethod.POST), any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(page1, HttpStatus.OK))
        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/_search/scroll"),
                eq(HttpMethod.POST), any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(page2, HttpStatus.OK))
        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/_search/scroll"),
                eq(HttpMethod.DELETE), any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(mapper.createObjectNode(), HttpStatus.OK))

        val batches = mutableListOf<List<String>>()
        service.scrollExpertsFilteredWithSort(
            level = ExpertIndexLevel.CANDIDATE,
            filters = listOf(mapOf("term" to mapOf("tags" to "discovered"))),
            batchSize = 2
        ) { batch ->
            batches.add(batch.map { it.profile.esDocId!! })
            true
        }

        assertEquals(listOf(listOf("d1", "d2"), listOf("d3")), batches)
        Mockito.verify(restTemplate, times(1)).exchange(
            eq("https://es.example.com:9200/_search/scroll"),
            eq(HttpMethod.DELETE), any(),
            eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
    }

    @Test
    fun `aggregateTerms returns terms buckets for the filtered partition`() {
        val body = mapper.readTree(
            """
            {
              "aggregations": {
                "bucket": {
                  "buckets": [
                    {"key": "gmail.com", "doc_count": 5},
                    {"key": "outlook.com", "doc_count": 2}
                  ]
                }
              }
            }
            """.trimIndent()
        )
        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST), any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        val buckets = service.aggregateTerms(
            level = ExpertIndexLevel.CANDIDATE,
            filters = listOf(mapOf("bool" to mapOf("must_not" to listOf(mapOf("term" to mapOf("tags" to "discovered")))))),
            field = "email", size = 100
        )

        assertEquals(listOf("gmail.com" to 5L, "outlook.com" to 2L), buckets)
    }

    @Test
    fun `expertFilters exposes the original filter set for both partitions`() {
        val filters = service.expertFilters(
            tag = "discovered",
            operatorStatus = "CONTACTED",
            emailDomain = "gmail.com",
            region = null
        )
        val flattened = filters.toString()
        assertTrue(flattened.contains("discovered") && flattened.contains("CONTACTED"))
        assertTrue(flattened.contains("gmail.com"))
    }

    // ── R-10（V-13）：不完整 ES 结果 = 明确查询不可用 ─────────────────────────────

    @Test
    fun `searchExpertsWithSort rejects a timed out or shard-failed response instead of an empty page`() {
        val body = mapper.readTree(
            """
            {
              "timed_out": true,
              "_shards": {"total": 5, "successful": 4, "skipped": 0, "failed": 1},
              "hits": {"total": {"value": 100}, "hits": []}
            }
            """.trimIndent()
        )
        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST), any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        // total=100 却返回 0 条 + timed_out + 失败分片：绝不发布成「0 条」的精确结果。
        val ex = assertThrows(ExpertSearchUnavailableException::class.java) {
            service.searchExpertsWithSort(ExpertIndexLevel.CANDIDATE, emptyList(), 0, 10)
        }
        assertTrue(ex.message!!.contains("timed_out"), "必须显式说明超时: ${ex.message}")
    }

    @Test
    fun `searchExpertsWithSort rejects a failed shard without a timeout`() {
        val body = mapper.readTree(
            """
            {
              "timed_out": false,
              "_shards": {"total": 2, "successful": 1, "skipped": 0, "failed": 1},
              "hits": {"total": {"value": 3}, "hits": [{"_id": "d1", "sort": [1], "_source": {"orcidId": "d1"}}]}
            }
            """.trimIndent()
        )
        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST), any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        val ex = assertThrows(ExpertSearchUnavailableException::class.java) {
            service.searchExpertsWithSort(ExpertIndexLevel.CANDIDATE, emptyList(), 0, 10)
        }
        assertTrue(ex.message!!.contains("_shards.failed=1"), "必须显式说明失败分片: ${ex.message}")
    }

    @Test
    fun `searchExpertsWithSort rejects a missing response body`() {
        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST), any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(com.fasterxml.jackson.databind.node.NullNode.getInstance(), HttpStatus.OK))

        assertThrows(ExpertSearchUnavailableException::class.java) {
            service.searchExpertsWithSort(ExpertIndexLevel.CANDIDATE, emptyList(), 0, 10)
        }
    }

    @Test
    fun `scrollExpertsFilteredWithSort fails and closes the cursor when the first page times out`() {
        val body = mapper.readTree(
            """
            {
              "_scroll_id": "s1",
              "timed_out": true,
              "_shards": {"total": 5, "successful": 4, "skipped": 0, "failed": 1},
              "hits": {"total": {"value": 100}, "hits": []}
            }
            """.trimIndent()
        )
        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search?scroll=5m"),
                eq(HttpMethod.POST), any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))
        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/_search/scroll"),
                eq(HttpMethod.DELETE), any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(mapper.createObjectNode(), HttpStatus.OK))

        val batches = mutableListOf<List<String>>()
        assertThrows(ExpertSearchUnavailableException::class.java) {
            service.scrollExpertsFilteredWithSort(ExpertIndexLevel.CANDIDATE, emptyList(), batchSize = 2) { batch ->
                batches.add(batch.map { it.profile.esDocId!! })
                true
            }
        }
        assertEquals(emptyList<List<String>>(), batches, "不完整首页不得交给消费方")
        // 游标必须在失败路径关闭。
        Mockito.verify(restTemplate, times(1)).exchange(
            eq("https://es.example.com:9200/_search/scroll"),
            eq(HttpMethod.DELETE), any(),
            eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
    }

    @Test
    fun `scrollExpertsFilteredWithSort fails and closes the cursor when the second page body is missing`() {
        val page1 = mapper.readTree(
            """
            {
              "_scroll_id": "s1",
              "hits": {
                "total": {"value": 3},
                "hits": [
                  {"_id": "d1", "sort": [3], "_source": {"orcidId": "d1", "email": "d1@x.com"}},
                  {"_id": "d2", "sort": [2], "_source": {"orcidId": "d2", "email": "d2@x.com"}}
                ]
              }
            }
            """.trimIndent()
        )
        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search?scroll=5m"),
                eq(HttpMethod.POST), any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(page1, HttpStatus.OK))
        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/_search/scroll"),
                eq(HttpMethod.POST), any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(com.fasterxml.jackson.databind.node.NullNode.getInstance(), HttpStatus.OK))
        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/_search/scroll"),
                eq(HttpMethod.DELETE), any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(mapper.createObjectNode(), HttpStatus.OK))

        val batches = mutableListOf<List<String>>()
        assertThrows(ExpertSearchUnavailableException::class.java) {
            service.scrollExpertsFilteredWithSort(ExpertIndexLevel.CANDIDATE, emptyList(), batchSize = 2) { batch ->
                batches.add(batch.map { it.profile.esDocId!! })
                true
            }
        }
        // 第二页缺失：第一页照常消费，但整次遍历必须明确失败，绝不当成完整结果。
        assertEquals(listOf(listOf("d1", "d2")), batches)
        Mockito.verify(restTemplate, times(1)).exchange(
            eq("https://es.example.com:9200/_search/scroll"),
            eq(HttpMethod.DELETE), any(),
            eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
    }

    @Test
    fun `aggregateTerms rejects a response without bucket structure (V-13)`() {
        val body = mapper.readTree(
            """
            {
              "timed_out": false,
              "_shards": {"total": 1, "successful": 1, "skipped": 0, "failed": 0},
              "aggregations": {"bucket": {}}
            }
            """.trimIndent()
        )
        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST), any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        assertThrows(ExpertSearchUnavailableException::class.java) {
            service.aggregateTerms(ExpertIndexLevel.CANDIDATE, emptyList(), field = "email", size = 100)
        }
    }

    @Test
    fun `aggregateTerms rejects an incomplete response`() {
        val body = mapper.readTree(
            """
            {
              "timed_out": false,
              "_shards": {"total": 2, "successful": 1, "skipped": 0, "failed": 1},
              "aggregations": {"bucket": {"buckets": []}}
            }
            """.trimIndent()
        )
        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST), any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        assertThrows(ExpertSearchUnavailableException::class.java) {
            service.aggregateTerms(ExpertIndexLevel.CANDIDATE, emptyList(), field = "email", size = 100)
        }
    }

    @Test
    fun `searchExpertsWithSort rejects a response with a total but no hits structure`() {
        val body = mapper.readTree(
            """
            {
              "timed_out": false,
              "_shards": {"total": 2, "successful": 2, "skipped": 0, "failed": 0},
              "total": 100
            }
            """.trimIndent()
        )
        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search"),
                eq(HttpMethod.POST), any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        // 缺 hits 结构不得被读成「0 条」：必须显式不可用。
        val ex = assertThrows(ExpertSearchUnavailableException::class.java) {
            service.searchExpertsWithSort(ExpertIndexLevel.CANDIDATE, emptyList(), 0, 10)
        }
        assertTrue(ex.message!!.contains("hits"), "必须显式说明缺 hits 结构: ${ex.message}")
    }

    @Test
    fun `scrollExpertsFilteredWithSort fails and closes the cursor when the first page lacks hits`() {
        val body = mapper.readTree(
            """
            {
              "_scroll_id": "s1",
              "timed_out": false,
              "_shards": {"total": 2, "successful": 2, "skipped": 0, "failed": 0},
              "total": 100
            }
            """.trimIndent()
        )
        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_search?scroll=5m"),
                eq(HttpMethod.POST), any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))
        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/_search/scroll"),
                eq(HttpMethod.DELETE), any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(mapper.createObjectNode(), HttpStatus.OK))

        val batches = mutableListOf<List<String>>()
        assertThrows(ExpertSearchUnavailableException::class.java) {
            service.scrollExpertsFilteredWithSort(ExpertIndexLevel.CANDIDATE, emptyList(), batchSize = 2) { batch ->
                batches.add(batch.map { it.profile.esDocId!! })
                true
            }
        }
        assertEquals(emptyList<List<String>>(), batches, "缺 hits 的首页不得被当成完整遍历结束")
        Mockito.verify(restTemplate, times(1)).exchange(
            eq("https://es.example.com:9200/_search/scroll"),
            eq(HttpMethod.DELETE), any(),
            eq(com.fasterxml.jackson.databind.JsonNode::class.java)
        )
    }

    @Test
    fun `countExpertsComplete rejects an incomplete count response instead of publishing an exact number`() {
        val body = mapper.readTree(
            """
            {
              "count": 123,
              "_shards": {"total": 5, "successful": 4, "skipped": 0, "failed": 1}
            }
            """.trimIndent()
        )
        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_count"),
                eq(HttpMethod.POST), any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        // 失败分片下的 123 不是精确人数：人物查询专用边界绝不发布，必须显式不可用。
        val ex = assertThrows(ExpertSearchUnavailableException::class.java) {
            service.countExpertsComplete(ExpertIndexLevel.CANDIDATE, emptyList())
        }
        assertTrue(ex.message!!.contains("_shards.failed=1"), "必须显式说明失败分片: ${ex.message}")
    }

    @Test
    fun `countExpertsComplete rejects a malformed count response instead of zero`() {
        val body = mapper.readTree("""{"_shards": {"total": 2, "successful": 2, "skipped": 0, "failed": 0}}""")
        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_count"),
                eq(HttpMethod.POST), any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        val ex = assertThrows(ExpertSearchUnavailableException::class.java) {
            service.countExpertsComplete(ExpertIndexLevel.CANDIDATE, emptyList())
        }
        assertTrue(ex.message!!.contains("count"), "必须显式说明缺 count: ${ex.message}")
    }

    @Test
    fun `countExperts keeps the legacy contract for non-person callers`() {
        val body = mapper.readTree(
            """
            {
              "count": 123,
              "_shards": {"total": 5, "successful": 4, "skipped": 0, "failed": 1}
            }
            """.trimIndent()
        )
        Mockito.`when`(
            restTemplate.exchange(
                eq("https://es.example.com:9200/orcid_info_candidate/_count"),
                eq(HttpMethod.POST), any(),
                eq(com.fasterxml.jackson.databind.JsonNode::class.java)
            )
        ).thenReturn(ResponseEntity(body, HttpStatus.OK))

        // R-8 限定严格性只在人物查询调用链：非人物调用方（发现面板/批量首发预估）合同不变。
        assertEquals(123L, service.countExperts(ExpertIndexLevel.CANDIDATE, emptyList()))
    }

    @Test
    fun `cursor factory preserves filters source sorting auth and converter without changing global client`() {
        val requests = mutableListOf<Pair<String, com.fasterxml.jackson.databind.JsonNode?>>()
        val response = """{"pit_id":"latest","timed_out":false,"_shards":{"total":1,"successful":1,"failed":0},"hits":{"hits":[{"_id":"doc","_source":{"orcidId":"same","expertClassification":{"type":"ACADEMIC_RND","productionScore":0,"researchScore":95,"positiveEvidence":[],"negativeEvidence":[],"version":"test","sourceFingerprint":"test","classifiedAt":[2026,10,22,0,0]}},"sort":[1720000000000,42]}]}}"""
        withCursorServer({ exchange ->
            val body = exchange.requestBody.readBytes()
            requests.add(exchange.requestURI.path to if (body.isEmpty()) null else mapper.readTree(body))
            assertEquals("Basic dXNlcjpwYXNz", exchange.requestHeaders.getFirst("Authorization"))
            assertEquals("preserved", exchange.requestHeaders.getFirst("X-Cursor-Test"))
            when {
                exchange.requestURI.path.endsWith("/_pit") && exchange.requestMethod == "POST" -> """{"id":"opened"}"""
                exchange.requestMethod == "DELETE" -> """{"succeeded":true}"""
                else -> response
            }
        }) { cursorService, client ->
            val originalFactory = client.requestFactory
            val term = mutableMapOf<String, Any>("operatorStatus" to "NOT_CONTACTED")
            val filters = listOf(mapOf<String, Any>("term" to term))
            val cursor = cursorService.openCandidateCursor(ExpertIndexLevel.CANDIDATE, filters, 2)
            assertTrue(requests.isEmpty())
            term["operatorStatus"] = "EMAIL_INVALID"
            val page = cursor.nextPage()
            assertEquals("doc", page.profiles.single().esDocId)
            assertEquals(LocalDateTime.of(2026, 10, 22, 0, 0), page.profiles.single().expertClassification!!.classifiedAt)
            val body = requests.single { it.first == "/_search" }.second!!
            assertEquals("NOT_CONTACTED", body.path("query").path("bool").path("filter")[0].path("term").path("operatorStatus").asText())
            assertEquals(2, body.path("size").asInt())
            assertEquals("desc", body.path("sort")[0].path("candidateValidatedAt").path("order").asText())
            assertEquals("asc", body.path("sort")[1].path("_shard_doc").path("order").asText())
            assertTrue(body.path("_source").any { it.asText() == "expertClassification" })
            assertFalse(body.has("from"))
            assertFalse(body.path("track_total_hits").asBoolean(true))
            cursor.close()
            assertEquals("latest", requests.last().second!!.path("id").asText())
            org.junit.jupiter.api.Assertions.assertSame(originalFactory, client.requestFactory)
            assertEquals(1, client.interceptors.size)
        }
    }

    @Test
    fun `cursor factory retains application and raw sorting and shuts down unused cursors`() {
        val bodies = mutableListOf<com.fasterxml.jackson.databind.JsonNode>()
        withCursorServer({ exchange ->
            val bytes = exchange.requestBody.readBytes()
            when {
                exchange.requestURI.path.endsWith("/_pit") && exchange.requestMethod == "POST" -> """{"id":"opened"}"""
                exchange.requestMethod == "DELETE" -> """{"succeeded":true}"""
                else -> {
                    bodies.add(mapper.readTree(bytes))
                    """{"pit_id":"latest","timed_out":false,"_shards":{"total":1,"successful":1,"failed":0},"hits":{"hits":[]}}"""
                }
            }
        }) { cursorService, _ ->
            assertTrue(cursorService.openCandidateCursor(ExpertIndexLevel.APPLICATION).nextPage().exhausted)
            assertTrue(cursorService.openCandidateCursor(ExpertIndexLevel.RAW).nextPage().exhausted)
            assertEquals(listOf("applicationPromotedAt", "lastReplyAt", "_shard_doc"),
                bodies[0].path("sort").map { it.fieldNames().next() })
            assertEquals(listOf("_doc", "_shard_doc"), bodies[1].path("sort").map { it.fieldNames().next() })
            val unused = cursorService.openCandidateCursor(ExpertIndexLevel.CANDIDATE)
            cursorService.closeCandidateCursors()
            assertThrows(IllegalStateException::class.java) { unused.nextPage() }
            assertThrows(IllegalStateException::class.java) { cursorService.openCandidateCursor(ExpertIndexLevel.CANDIDATE) }
        }
    }

    @Test
    fun `cursor HTTP read timeout is bounded at twenty seconds and releases PIT`() {
        val deleted = java.util.concurrent.atomic.AtomicInteger()
        withCursorServer({ exchange ->
            exchange.requestBody.readBytes()
            when {
                exchange.requestURI.path.endsWith("/_pit") && exchange.requestMethod == "POST" -> """{"id":"timeout-pit"}"""
                exchange.requestMethod == "DELETE" -> { deleted.incrementAndGet(); """{"succeeded":true}""" }
                else -> {
                    Thread.sleep(30_000)
                    """{}"""
                }
            }
        }) { cursorService, _ ->
            val started = System.nanoTime()
            val cursor = cursorService.openCandidateCursor(ExpertIndexLevel.CANDIDATE)
            assertThrows(ExpertSearchUnavailableException::class.java) { cursor.nextPage() }
            val elapsed = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertTrue(elapsed in 19_000..27_000, "Observed bounded read timeout: $elapsed ms")
            assertEquals(1, deleted.get())
            cursor.close()
            println("CURSOR_SMOKE localHTTP readTimeoutMs=$elapsed releasedPits=1 SMTP=0")
        }
    }

    @Test
    fun `cursor client bypasses JVM global HTTP proxy via NO_PROXY`() {
        val closedProxy = java.net.ServerSocket(0).use { it.localPort }
        val prevHost = System.getProperty("http.proxyHost")
        val prevPort = System.getProperty("http.proxyPort")
        val prevNonProxy = System.getProperty("http.nonProxyHosts")
        try {
            System.setProperty("http.proxyHost", "127.0.0.1")
            System.setProperty("http.proxyPort", closedProxy.toString())
            System.setProperty("http.nonProxyHosts", "")
            withCursorServer({ exchange ->
                exchange.requestBody.readBytes()
                when {
                    exchange.requestURI.path.endsWith("/_pit") && exchange.requestMethod == "POST" -> """{"id":"direct-pit"}"""
                    exchange.requestMethod == "DELETE" -> """{"succeeded":true}"""
                    else -> """{"pit_id":"direct-pit","timed_out":false,"_shards":{"total":1,"successful":1,"failed":0},"hits":{"hits":[]}}"""
                }
            }) { cursorService, _ ->
                val cursor = cursorService.openCandidateCursor(ExpertIndexLevel.CANDIDATE)
                assertTrue(cursor.nextPage().exhausted)
                cursor.close()
            }
        } finally {
            if (prevHost == null) System.clearProperty("http.proxyHost") else System.setProperty("http.proxyHost", prevHost)
            if (prevPort == null) System.clearProperty("http.proxyPort") else System.setProperty("http.proxyPort", prevPort)
            if (prevNonProxy == null) System.clearProperty("http.nonProxyHosts") else System.setProperty("http.nonProxyHosts", prevNonProxy)
        }
    }

    @Test
    fun `all three ES layers declare disciplineProfile identically and readers fail closed on malformed fields`() {
        val expectedSubtypes = mapOf(
            "primaryFieldId" to "keyword",
            "primarySubfieldId" to "keyword",
            "targetFieldShare" to "float",
            "medicineShare" to "float",
            "researchSubfieldIds" to "keyword",
            "arxivPrimaryCategory" to "keyword"
        )
        for (name in listOf("orcid_info_raw", "orcid_info_candidate", "orcid_info_application")) {
            val mapping = mapper.readTree(javaClass.getResourceAsStream("/es/$name.json")!!).path("mappings")
            val dp = mapping.path("properties").path("disciplineProfile")
            assertEquals("object", dp.path("type").asText(), "$name disciplineProfile must be object")
            assertFalse(dp.path("dynamic").asBoolean(true), "$name disciplineProfile must be dynamic=false")
            val subProps = dp.path("properties")
            for ((field, type) in expectedSubtypes) {
                assertEquals(type, subProps.path(field).path("type").asText(), "$name disciplineProfile.$field")
            }
        }

        val validMap = mapOf(
            "primaryFieldId" to "31",
            "primarySubfieldId" to "3107",
            "targetFieldShare" to 0.85,
            "medicineShare" to 0.05,
            "researchSubfieldIds" to listOf("3107", "3104", "3107"),
            "arxivPrimaryCategory" to "physics.optics"
        )
        val malformedMap = mapOf(
            "primaryFieldId" to "not-a-number",
            "primarySubfieldId" to "",
            "targetFieldShare" to 1.5,
            "medicineShare" to -0.1,
            "researchSubfieldIds" to listOf("bad"),
            "arxivPrimaryCategory" to "   "
        )
        val profiles = readProfilesFromSources(
            ExpertIndexLevel.CANDIDATE,
            listOf(
                "doc-missing" to mapOf("orcidId" to "doc-missing", "email" to "a@example.edu"),
                "doc-valid" to mapOf("orcidId" to "doc-valid", "email" to "b@example.edu", "disciplineProfile" to validMap),
                "doc-bad" to mapOf("orcidId" to "doc-bad", "email" to "c@example.edu", "disciplineProfile" to malformedMap)
            )
        )
        assertNull(profiles[0].disciplineProfile)
        assertEquals("31", profiles[1].disciplineProfile?.primaryFieldId)
        assertEquals("3107", profiles[1].disciplineProfile?.primarySubfieldId)
        assertEquals(0.85, profiles[1].disciplineProfile?.targetFieldShare)
        assertEquals(0.05, profiles[1].disciplineProfile?.medicineShare)
        assertEquals(listOf("3104", "3107"), profiles[1].disciplineProfile?.researchSubfieldIds)
        assertEquals("physics.optics", profiles[1].disciplineProfile?.arxivPrimaryCategory)
        assertNull(profiles[2].disciplineProfile)

        val writer = ExpertIndexWriterService(
            restTemplate,
            properties,
            ExpertIndexService(properties, restTemplate, mapper),
            mapper,
            Mockito.mock(ExpertPromotionAuditService::class.java),
            Mockito.mock(com.weibo.talentintroduction.campaign.repository.ExpertContactRepository::class.java)
        )
        val fromWriter = writer.discoveryProfile(
            "doc-valid",
            mapOf("orcidId" to "doc-valid", "email" to "b@example.edu", "disciplineProfile" to validMap)
        )
        assertEquals(profiles[1].disciplineProfile, fromWriter.disciplineProfile)
    }

    private fun withCursorServer(
        respond: (com.sun.net.httpserver.HttpExchange) -> String,
        test: (ExpertSearchService, RestTemplate) -> Unit
    ) {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val executor = java.util.concurrent.Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "cursor-http-test").apply { isDaemon = true }
        }
        server.executor = executor
        server.createContext("/") { exchange ->
            try {
                val bytes = respond(exchange).toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            } finally { exchange.close() }
        }
        server.start()
        val client = RestTemplate()
        client.interceptors.add(org.springframework.http.client.ClientHttpRequestInterceptor { request, body, execution ->
            request.headers.add("X-Cursor-Test", "preserved")
            execution.execute(request, body)
        })
        val local = ElasticsearchProperties(baseUrl = "http://127.0.0.1:${server.address.port}", username = "user", password = "pass",
            rawIndexName = "raw", candidateIndexName = "candidate", applicationIndexName = "application")
        val cursorService = ExpertSearchService(client, local, ExpertIndexService(local, client, mapper))
        try { test(cursorService, client) } finally {
            cursorService.closeCandidateCursors()
            server.stop(0)
            executor.shutdownNow()
        }
    }

    private fun serviceIndexName(level: ExpertIndexLevel): String = when (level) {
        ExpertIndexLevel.RAW -> properties.rawIndexName
        ExpertIndexLevel.CANDIDATE -> properties.candidateIndexName
        ExpertIndexLevel.APPLICATION -> properties.applicationIndexName
    }
}
