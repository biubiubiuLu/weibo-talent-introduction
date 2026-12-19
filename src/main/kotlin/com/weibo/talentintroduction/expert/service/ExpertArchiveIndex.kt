package com.weibo.talentintroduction.expert.service

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.weibo.talentintroduction.config.ElasticsearchProperties
import com.weibo.talentintroduction.expert.domain.ExpertIndexLevel
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.http.HttpEntity
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.stereotype.Service
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.RestTemplate

@Service
class ExpertArchiveIndex(
    @Qualifier("expertArchiveRestTemplate") private val client: RestTemplate,
    private val properties: ElasticsearchProperties,
    private val indices: ExpertIndexService,
    private val mapper: ObjectMapper
) {
    data class Snapshot(val level: ExpertIndexLevel, val id: String, val source: JsonNode)
    class SyncFailure(val code: String, cause: Throwable? = null) : IllegalStateException(code, cause)

    fun decode(json: String): List<Snapshot> = mapper.readValue(json)

    fun capture(contactId: Long, key: String): List<Snapshot> = sync {
        val keys = listOf(key, ExpertIdNormalizer.normalize(key)).distinct()
        ExpertIndexLevel.values().flatMap { level ->
            val query = mapOf("size" to 51, "track_total_hits" to true, "query" to mapOf("bool" to mapOf(
                "minimum_should_match" to 1,
                "should" to listOf(
                    mapOf("ids" to mapOf("values" to keys)),
                    mapOf("terms" to mapOf("orcidId" to keys))
                )
            )))
            val result = try {
                exchange("${url(level)}/_search?allow_partial_search_results=false", HttpMethod.POST, query)
            } catch (e: HttpClientErrorException.NotFound) {
                if (!e.responseBodyAsString.contains("index_not_found_exception")) throw e
                return@flatMap emptyList()
            }
            val hits = result.path("hits").path("hits")
            check(result.path("_shards").path("failed").asInt(-1) == 0 && hits.isArray && !result.path("timed_out").asBoolean())
            if (hits.size() > 50) throw SyncFailure("IDENTITY_AMBIGUOUS")
            hits.map { hit ->
                val id = hit.path("_id").asText()
                val source = hit.path("_source")
                check(id.isNotBlank() && source.isObject)
                requireOwnership(contactId, key, id, source)
                Snapshot(level, id, source)
            }
        }
    }

    fun remove(contactId: Long, key: String, snapshots: List<Snapshot>) = sync {
        for (snapshot in snapshots) {
            val path = "${url(snapshot.level)}/_doc/{id}"
            val current = current(path, snapshot.id) ?: continue
            requireOwnership(contactId, key, snapshot.id, current.path("_source"))
            val seq = current.path("_seq_no").asLong(-1)
            val term = current.path("_primary_term").asLong(-1)
            check(seq >= 0 && term > 0)
            try {
                exchange("$path?if_seq_no=$seq&if_primary_term=$term&refresh=wait_for", HttpMethod.DELETE, null, snapshot.id)
            } catch (_: HttpClientErrorException.NotFound) {
                // Replaying a partially completed deletion is safe.
            }
        }
    }

    fun restore(snapshots: List<Snapshot>) = sync {
        for (snapshot in snapshots) {
            val path = "${url(snapshot.level)}/_doc/{id}"
            try {
                exchange("$path?op_type=create&refresh=wait_for", HttpMethod.PUT, snapshot.source, snapshot.id)
            } catch (e: HttpClientErrorException.Conflict) {
                val existing = current(path, snapshot.id)
                if (existing?.path("_source") != snapshot.source) throw SyncFailure("DOCUMENT_ALREADY_EXISTS", e)
            }
        }
    }

    private fun requireOwnership(contactId: Long, key: String, id: String, source: JsonNode) {
        val normalizedKey = ExpertIdNormalizer.normalize(key)
        val sourceKey = source.path("orcidId").asText()
        val owner = source.path("expertContactId").asLong(0)
        if (!source.isObject || (owner > 0 && owner != contactId) ||
            (ExpertIdNormalizer.normalize(id) != normalizedKey && ExpertIdNormalizer.normalize(sourceKey) != normalizedKey)
        ) throw SyncFailure("IDENTITY_AMBIGUOUS")
        if (sourceKey.isNotBlank() && ExpertIdNormalizer.normalize(sourceKey) != normalizedKey && owner != contactId) {
            throw SyncFailure("IDENTITY_AMBIGUOUS")
        }
    }

    private fun current(path: String, id: String): JsonNode? = try {
        exchange(path, HttpMethod.GET, null, id)
    } catch (_: HttpClientErrorException.NotFound) {
        null
    }

    private fun url(level: ExpertIndexLevel) = "${properties.baseUrl}/${indices.indexName(level)}"

    private fun exchange(path: String, method: HttpMethod, body: Any?, vararg variables: String): JsonNode {
        val headers = HttpHeaders().apply {
            contentType = MediaType.APPLICATION_JSON
            setBasicAuth(properties.username, properties.password)
        }
        return requireNotNull(client.exchange(path, method, HttpEntity(body, headers), JsonNode::class.java, *variables).body)
    }

    private fun <T> sync(action: () -> T): T = try {
        action()
    } catch (e: SyncFailure) {
        throw e
    } catch (e: Exception) {
        throw SyncFailure("INDEX_SYNC_FAILED", e)
    }
}
