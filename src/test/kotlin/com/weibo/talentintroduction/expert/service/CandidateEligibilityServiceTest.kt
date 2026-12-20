package com.weibo.talentintroduction.expert.service

import com.weibo.talentintroduction.config.AcademicFilterProperties
import com.weibo.talentintroduction.config.CandidateFilterProperties
import com.weibo.talentintroduction.expert.domain.ExpertProfile
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

class CandidateEligibilityServiceTest {
    private val emailValidationService = mock(EmailValidationService::class.java)

    private fun service(
        candidate: CandidateFilterProperties = CandidateFilterProperties(),
        academic: AcademicFilterProperties = AcademicFilterProperties()
    ): CandidateEligibilityService {
        val filterService = mock(EligibilityFilterService::class.java)
        `when`(filterService.getCandidateFilter()).thenReturn(candidate)
        `when`(filterService.getAcademicFilter()).thenReturn(academic)
        return CandidateEligibilityService(filterService, emailValidationService)
    }

    @Test
    fun `discovery admission uses current trusted scope and RND evidence regardless of cached type`() {
        val unknown = expert().copy(emailSource = "PAPER_FULLTEXT")
        assertEquals(listOf("RND_SCOPE_UNCONFIRMED"), service().evaluateEligibility(unknown).rejectReasons)
        assertEquals(listOf("RND_SCOPE_UNCONFIRMED"),
            service().evaluateEligibility(unknown.copy(researchFieldIds = listOf("not-an-id"))).rejectReasons)
        val insufficient = unknown.copy(researchFieldIds = listOf("22"), lastPublicationYear = null,
            employment = null)
        assertEquals(listOf("RND_EVIDENCE_INSUFFICIENT"),
            service().evaluateEligibility(insufficient).rejectReasons)
        val researcher = unknown.copy(researchFieldIds = listOf("22"), lastPublicationYear = 2026)
        assertTrue(service().evaluateEligibility(researcher).eligible)
        assertEquals(listOf("RND_OUT_OF_SCOPE"),
            service().evaluateEligibility(researcher.copy(researchFieldIds = listOf("27"))).rejectReasons)
        assertTrue(service().evaluateEligibility(expert()).eligible)
    }

    @Test
    fun `candidate must have non chinese country and valid email by default`() {
        val svc = service()
        assertTrue(svc.isEligibleForCandidateIndex(expert(age = null, degree = null)))
        assertFalse(svc.isEligibleForCandidateIndex(expert(nationality = "China")))
        assertFalse(svc.isEligibleForCandidateIndex(expert(email = "invalid-email")))
    }

    @Test
    fun `doctoral degree filter is enforced only when enabled`() {
        val svc = service(CandidateFilterProperties(requireDoctoralDegree = true))
        assertTrue(svc.isEligibleForCandidateIndex(expert(degree = "PhD")))
        assertFalse(svc.isEligibleForCandidateIndex(expert(degree = null)))
        assertFalse(svc.isEligibleForCandidateIndex(expert(degree = "Master")))
    }

    @Test
    fun `age filter is enforced only when enabled`() {
        val svc = service(CandidateFilterProperties(enableAgeFilter = true, maxAgeExclusive = 70))
        assertTrue(svc.isEligibleForCandidateIndex(expert(age = 69)))
        assertFalse(svc.isEligibleForCandidateIndex(expert(age = 70)))
        assertFalse(svc.isEligibleForCandidateIndex(expert(age = null)))
    }

    @Test
    fun `missing orcid allowed when requireOrcid is false`() {
        val svc = service()
        val result = svc.evaluateEligibility(
            expert(orcidId = "", email = "expert@example.com", nationality = "United States")
        )
        assertTrue(result.eligible)
        assertFalse(result.rejectReasons.contains("MISSING_ORCID"))
    }

    @Test
    fun `missing orcid rejected when requireOrcid is true`() {
        val svc = service(CandidateFilterProperties(requireOrcid = true))
        val result = svc.evaluateEligibility(
            expert(orcidId = "", email = "expert@example.com", nationality = "United States")
        )
        assertFalse(result.eligible)
        assertTrue(result.rejectReasons.contains("MISSING_ORCID"))
    }

    @Test
    fun `discovery profiles do not exclude nationality while legacy rules remain unchanged`() {
        val svc = service()
        // fixture：机构所在地 country=China，本人 nationality 留空（未知）。
        val missingNationality = expert(nationality = "China").copy(
            nationality = null,
            researchFieldIds = listOf("22"),
            lastPublicationYear = 2026
        )
        // 新发现：机构所在地 China 不得冒充本人国籍。
        val discovery = missingNationality.copy(emailSource = "PAPER_FULLTEXT")
        val allowed = svc.evaluateEligibility(discovery)
        assertFalse(allowed.rejectReasons.contains("CHINESE_NATIONALITY"))
        assertTrue(allowed.eligible, "机构在中国但本人国籍未知 ≠ 中国籍：${allowed.rejectReasons}")

        // 新发现仅按所在地规则判断，不按国籍排除。
        assertFalse(
            svc.evaluateEligibility(discovery.copy(nationality = "China")).rejectReasons.contains("CHINESE_NATIONALITY")
        )

        // 非新发现旧档案保留 `nationality ?: country` 原语义（机构所在地继续兜底）。
        assertTrue(
            svc.evaluateEligibility(missingNationality).rejectReasons.contains("CHINESE_NATIONALITY")
        )
    }

    @Test
    fun `requireOrcid false still rejects chinese nationality and invalid email`() {
        val svc = service()
        val chineseResult = svc.evaluateEligibility(expert(nationality = "China"))
        assertFalse(chineseResult.eligible)
        assertTrue(chineseResult.rejectReasons.contains("CHINESE_NATIONALITY"))
        assertFalse(chineseResult.rejectReasons.contains("MISSING_ORCID"))

        val invalidEmailResult = svc.evaluateEligibility(expert(email = "invalid-email"))
        assertFalse(invalidEmailResult.eligible)
        assertTrue(invalidEmailResult.rejectReasons.contains("INVALID_EMAIL_FORMAT"))
        assertFalse(invalidEmailResult.rejectReasons.contains("MISSING_ORCID"))
    }

    @Test
    fun `discovery eligibility rejects excluded physics subfield and math while allowing optics`() {
        val svc = service()
        val base = expert(nationality = "United States").copy(
            emailSource = "PAPER_FULLTEXT",
            lastPublicationYear = 2026,
            hIndex = 20,
            worksCount = 30
        )
        val hep = base.copy(
            disciplineProfile = com.weibo.talentintroduction.expert.domain.ExpertDisciplineProfile(
                primaryFieldId = "31", primarySubfieldId = "3106", targetFieldShare = 0.1, medicineShare = 0.0
            )
        )
        assertTrue(svc.evaluateEligibility(hep).rejectReasons.contains("RND_OUT_OF_SCOPE"))

        val optics = base.copy(
            disciplineProfile = com.weibo.talentintroduction.expert.domain.ExpertDisciplineProfile(
                primaryFieldId = "31", primarySubfieldId = "3107", targetFieldShare = 0.9, medicineShare = 0.0
            )
        )
        assertTrue(svc.evaluateEligibility(optics).eligible)
    }

    private fun expert(
        orcidId: String = "0000-0001",
        email: String = "expert@example.com",
        degree: String? = "Doctoral Degree",
        age: Int? = 45,
        nationality: String = "United States"
    ): ExpertProfile =
        ExpertProfile(
            orcidId = orcidId,
            email = email,
            givenNames = "Ada",
            familyNames = "Lovelace",
            country = nationality,
            keyword = "computer science",
            employment = "University",
            age = age,
            degree = degree,
            nationality = nationality
        )
}
