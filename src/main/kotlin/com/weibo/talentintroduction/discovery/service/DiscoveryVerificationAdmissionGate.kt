package com.weibo.talentintroduction.discovery.service

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.weibo.talentintroduction.discovery.domain.*
import com.weibo.talentintroduction.discovery.repository.DiscoveryVerificationRepository
import com.weibo.talentintroduction.expert.domain.ExpertProfile
import org.springframework.stereotype.Service

/** Loaded absence is a value; null at the policy boundary means not loaded. No network or writes.
 * Explicit contexts also carry commit's authoritative staged row; business reads use findContexts.
 */
data class VerificationAdmissionContext(
    val docId: String,
    val profile: ExpertProfile,
    val items: List<VerificationItem>
) {
    val managed: Boolean get() = items.any { it.policyVersion == VerificationMode.ENFORCE.policyVersion }
}

/** Persisted input to the pure rules, separate from worker pagination progress. */
data class VerificationAdmissionEvidence(
    val evidence: List<VerificationEvidence>,
    val search: ApolloSearchEvidence? = null,
    val schemaVersion: Int = 1,
    val institutionNormalization: InstitutionNormalization? = null,
    val ruleVersion: Int = 0,
    val executionContext: VerificationExecutionContext? = null,
    val apolloAccessFailure: String? = null,
    @get:com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    val resolvedAuthor: ResolvedWorkAuthor? = null
) {
    init { require(schemaVersion == 1) }
}

@Service
class DiscoveryVerificationAdmissionGate(
    private val repository: DiscoveryVerificationRepository,
    private val rules: DiscoveryVerificationRules,
    private val classificationService: com.weibo.talentintroduction.expert.service.ExpertClassificationService =
        com.weibo.talentintroduction.expert.service.ExpertClassificationService()
) {
    fun findContext(docId: String, profile: ExpertProfile): VerificationAdmissionContext =
        findContexts(mapOf(docId to profile)).getValue(docId)

    fun findContexts(keys: Map<String, ExpertProfile>): Map<String, VerificationAdmissionContext> {
        require(keys.size <= 500)
        val items = repository.findItemsByDocIds(keys.keys).filter {
            it.reviewEpoch == 0L || it.policyVersion == VerificationMode.ENFORCE.policyVersion && it.admissionRevision != null
        }.groupBy { it.expertDocId }
        return keys.mapValues { (docId, profile) -> VerificationAdmissionContext(docId, profile, items[docId].orEmpty()) }
    }

    fun evaluateManaged(baseAutomatic: AutomaticAdmissionResult, context: VerificationAdmissionContext): AutomaticAdmissionResult {
        if (!context.managed || baseAutomatic.status == DiscoveryAdmissionStatus.LEGACY_APPROVED) return baseAutomatic
        val blockers = baseAutomatic.blockingReasons.filterNot { it.code in REPLACED_CODES }.toMutableList()
        fun result(codes: List<String>): AutomaticAdmissionResult {
            blockers += codes.map { code ->
                val label = when (code) {
                    "RND_SERVICE_ONLY" -> "仅有服务性工作"
                    "RND_OUT_OF_SCOPE" -> "不在研发范围内"
                    else -> code
                }
                AdmissionReason(code, label, "verification", null, "有效身份与资格证据", "discovery_verification_item")
            }
            return baseAutomatic.copy(
                status = if (blockers.isEmpty()) DiscoveryAdmissionStatus.AUTO_PASSED else DiscoveryAdmissionStatus.NEEDS_REVIEW,
                blockingReasons = blockers.distinctBy { it.code }, policyVersion = POLICY_VERSION
            )
        }
        val snapshot = snapshot(context.docId, context.profile, baseAutomatic.configSnapshot)
        val item = context.items.filter { it.policyVersion == VerificationMode.ENFORCE.policyVersion && it.identityHash == snapshot.identityHash }
            .maxByOrNull { it.id } ?: return result(listOf("IDENTITY_CHANGED"))
        val effectiveSnapshot = if (item.factFingerprint == snapshot.factFingerprint) snapshot
            else countryCompatibleSnapshot(item, context.profile, baseAutomatic.configSnapshot)
                ?: return result(listOf("FACT_CHANGED"))
        if (item.state != VerificationState.COMPLETED) return result(listOf("VERIFICATION_PENDING"))
        var verifiedRoles: List<String> = emptyList()
        val decision = try {
            val frozen = mapper.readValue<VerificationSnapshot>(item.snapshotJson)
            require(frozen.identityHash == item.identityHash && frozen.factFingerprint == item.factFingerprint)
            require(snapshot(context.docId, frozen.profile, baseAutomatic.configSnapshot).factFingerprint == item.factFingerprint)
            val payload = mapper.readValue<VerificationAdmissionEvidence>(requireNotNull(item.evidenceJson))
            verifiedRoles = extractVerifiedRoles(item, payload)
            rules.evaluate(effectiveSnapshot, payload.evidence, payload.search,
                institutionNormalization = payload.institutionNormalization, ruleVersion = payload.ruleVersion,
                evaluatedAt = payload.executionContext?.evaluationAt, apolloAccessFailure = payload.apolloAccessFailure,
                resolvedAuthor = payload.resolvedAuthor).also {
                require(it.outcome == item.outcome && it.qualification == item.qualification && it.route == item.route)
                require(it.matchedPersonId == item.apolloPersonId)
            }
        } catch (_: Exception) {
            return result(listOf("VERIFICATION_EVIDENCE_INVALID"))
        }
        val baseCodes = if (decision.outcome in ADMITTED_OUTCOMES) emptyList()
            else decision.reasonCodes.ifEmpty { listOf("VERIFICATION_PENDING") }
        val roleDisciplineCodes = if (verifiedRoles.isEmpty()) emptyList() else {
            when (classificationService.classify(effectiveSnapshot.profile, verifiedRoles).type) {
                com.weibo.talentintroduction.expert.domain.ExpertType.SERVICE_ONLY -> listOf("RND_SERVICE_ONLY")
                com.weibo.talentintroduction.expert.domain.ExpertType.OUT_OF_SCOPE -> listOf("RND_OUT_OF_SCOPE")
                else -> emptyList()
            }
        }
        return result(baseCodes + roleDisciplineCodes)
    }

    /**
     * 只读提取核验表中已确认的 ORCID 任职/教育 role 与已匹配 Apollo 候选人 title/headline，
     * 供分类器复核临床/非研发岗位；绝不回写 RAW `employment` 或影响 `factFingerprint`。
     */
    internal fun extractVerifiedRoles(item: VerificationItem, payload: VerificationAdmissionEvidence): List<String> {
        val roles = LinkedHashSet<String>()
        payload.evidence.forEach { ev ->
            if (ev.field == "employment" || ev.field == "education") {
                runCatching { mapper.readTree(ev.value) }.getOrNull()
                    ?.path("role")?.takeIf { it.isTextual }?.asText()?.trim()
                    ?.takeIf { it.isNotEmpty() }?.let { roles += it }
            }
        }
        val matchedId = item.apolloPersonId
        if (!matchedId.isNullOrBlank()) {
            payload.search?.candidates?.firstOrNull { it.id == matchedId }?.let { cand ->
                cand.title?.trim()?.takeIf { it.isNotEmpty() }?.let { roles += it }
                cand.headline?.trim()?.takeIf { it.isNotEmpty() }?.let { roles += it }
            }
        }
        return roles.toList()
    }

    companion object {
        const val POLICY_VERSION = "APV_20261111_V1"
        val REPLACED_CODES = setOf("NO_DOCTORAL_DEGREE", "AGE_EXCEEDED")
        private val ADMITTED_OUTCOMES = setOf(VerificationOutcome.DIRECT_CLEAR, VerificationOutcome.APOLLO_CLEAR, VerificationOutcome.APOLLO_UNCLEAR)
        private val mapper = jacksonObjectMapper().findAndRegisterModules()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)

        /** A verified empty-country fill must not invalidate unchanged identity/qualification evidence.
         * Both institution tokens must validate; any other fingerprinted change remains FACT_CHANGED.
         * Historical snapshots and provider facts are never rewritten.
         */
        internal fun countryCompatibleSnapshot(item: VerificationItem, profile: ExpertProfile,
                                               config: AdmissionConfigSnapshot): VerificationSnapshot? = runCatching {
            val frozen = mapper.readValue<VerificationSnapshot>(item.snapshotJson)
            val identity = com.weibo.talentintroduction.expert.domain.DiscoveryIdentity
            if (!frozen.profile.country.isNullOrBlank() || profile.country.isNullOrBlank() ||
                !identity.validInstitutionEvidence(frozen.profile) || !identity.validInstitutionEvidence(profile) ||
                frozen.profile.institutionEvidence?.substringBefore(':') != profile.institutionEvidence?.substringBefore(':')) return null
            val restored = profile.copy(country = frozen.profile.country, institutionEvidence = frozen.profile.institutionEvidence)
            val old = snapshot(item.expertDocId, restored, config)
            if (old.identityHash != item.identityHash || old.factFingerprint != item.factFingerprint ||
                frozen.factFingerprint != item.factFingerprint ||
                snapshot(item.expertDocId, frozen.profile, config).factFingerprint != item.factFingerprint) return null
            old.copy(profile = profile)
        }.getOrNull()

        /** Shared with registration/commit: acquired provider facts never enter this RAW fingerprint. */
        fun snapshot(docId: String, profile: ExpertProfile, config: AdmissionConfigSnapshot): VerificationSnapshot {
            val identity = DiscoveryReviewIdentity.hash(docId, profile.email, profile.givenNames, profile.familyNames)
            val external = profile.externalIds?.let { mapper.readTree(it) }
            val facts = sortedMapOf<String, Any?>(
                "identityHash" to identity,
                "externalIds" to sortedMapOf("orcid" to external?.get("orcid"), "openAlexAuthorId" to external?.get("openAlexAuthorId")),
                "orcidId" to profile.orcidId, "institution" to profile.institution, "employment" to profile.employment,
                "degree" to profile.degree, "age" to profile.age,
                "identityVerification" to profile.identityVerification, "institutionEvidence" to profile.institutionEvidence,
                "config" to config
            )
            return VerificationSnapshot(identity, com.weibo.talentintroduction.expert.domain.DiscoveryIdentity.hash(mapper.writeValueAsString(facts)), profile)
        }
    }
}
