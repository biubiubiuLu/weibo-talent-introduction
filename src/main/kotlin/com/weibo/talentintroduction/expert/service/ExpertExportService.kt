package com.weibo.talentintroduction.expert.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.weibo.talentintroduction.campaign.domain.ExpertContact
import com.weibo.talentintroduction.campaign.repository.ExpertContactRepository
import com.weibo.talentintroduction.campaign.service.ExpertContactManagementService
import com.weibo.talentintroduction.discovery.service.DiscoveryPersonQueryService
import com.weibo.talentintroduction.document.service.ExpertMaterialService
import com.weibo.talentintroduction.document.service.MaterialNotReadyException
import com.weibo.talentintroduction.expert.domain.ExpertIndexLevel
import com.weibo.talentintroduction.expert.domain.ExpertProfile
import com.weibo.talentintroduction.expert.domain.ResearchAbility
import com.weibo.talentintroduction.mail.service.ExpertTemplateOverrideService
import org.apache.poi.ss.usermodel.HorizontalAlignment
import org.apache.poi.ss.usermodel.VerticalAlignment
import org.apache.poi.ss.util.CellRangeAddress
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ExportInvalidRequestException(message: String) : IllegalArgumentException(message)

data class ExportMissingExpertItem(
    val expertId: String,
    val contactId: Long?,
    val displayName: String,
    val indexLevel: String?,
    val operatorStatus: String?,
    val reason: String
)

class ExportIncompleteException(
    val code: String,
    override val message: String,
    val missingItems: List<ExportMissingExpertItem>
) : IllegalStateException(message)

data class MatchingExpertSelectionItem(
    val expertId: String,
    val contactId: Long?,
    val displayName: String,
    val indexLevel: String?,
    val operatorStatus: String?
)

data class MatchingExpertsSelectionResult(
    val totalCount: Long,
    val items: List<MatchingExpertSelectionItem>
)

data class ExcelExportPreflightResult(
    val totalSelected: Int,
    val existingSerialCount: Int,
    val willAutoAssignCount: Int,
    val missingSerialExperts: List<ExportMissingExpertItem>
)

data class DesensitizedCvPreflightResult(
    val totalSelected: Int,
    val readyExpertCount: Int,
    val readyFileCount: Int,
    val willAutoAssignCount: Int,
    val skippedExperts: List<ExportMissingExpertItem>
)

@Service
class ExpertExportService(
    private val jdbcTemplate: NamedParameterJdbcTemplate,
    private val transactionTemplate: TransactionTemplate,
    private val serialNumberService: ExpertSerialNumberService,
    private val continentResolver: SourceCountryContinentResolver,
    private val expertContactRepository: ExpertContactRepository,
    private val expertSearchService: ExpertSearchService,
    private val personQueryService: DiscoveryPersonQueryService,
    private val expertContactManagementService: ExpertContactManagementService,
    @Qualifier("expertMaterialQueryService")
    private val expertMaterialService: ExpertMaterialService,
    private val objectMapper: ObjectMapper,
    private val templateOverrideService: ExpertTemplateOverrideService? = null,
    private val expertRoleBindingService: ExpertRoleBindingService? = null
) {
    private val log = LoggerFactory.getLogger(ExpertExportService::class.java)

    fun listMatchingExpertsForSelection(
        level: ExpertIndexLevel,
        tag: String?,
        sortBy: String?,
        operatorStatus: String?,
        emailDomain: String?,
        region: String?,
        hIndexMin: Int?,
        citationCountMin: Int?,
        recentYears: Int?,
        hasField: List<String>?,
        discipline: String?,
        expertTypes: List<String>,
        needsAttention: Boolean?,
        replyMode: String?,
        boundRole: String? = null
    ): MatchingExpertsSelectionResult {
        val roleFilter = ExpertRoleBindingService.parseFilter(boundRole)
        if (needsAttention != null || !replyMode.isNullOrBlank()) {
            val normalizedReplyMode = replyMode?.takeIf { it == "AUTO" || it == "MANUAL" }
            val rawContacts = expertContactManagementService.listContacts(
                null,
                null,
                operatorStatus?.takeIf { it.isNotBlank() },
                needsAttention,
                normalizedReplyMode,
                null
            )
            val roleMap = when (roleFilter) {
                com.weibo.talentintroduction.expert.domain.BoundRoleFilter.All -> emptyMap()
                else -> expertRoleBindingService?.findByExpertKeys(rawContacts.map { it.orcidId }).orEmpty()
            }
            val contacts = when (roleFilter) {
                com.weibo.talentintroduction.expert.domain.BoundRoleFilter.All -> rawContacts
                com.weibo.talentintroduction.expert.domain.BoundRoleFilter.Unassigned -> rawContacts.filter {
                    roleMap[ExpertIdNormalizer.normalize(it.orcidId)] == null
                }
                is com.weibo.talentintroduction.expert.domain.BoundRoleFilter.Role -> rawContacts.filter {
                    roleMap[ExpertIdNormalizer.normalize(it.orcidId)]?.roleCode == roleFilter.roleCode
                }
            }
            val domain = emailDomain?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
            val members = if (domain == null) {
                contacts
            } else {
                contacts.filter { it.expertEmail.substringAfter('@', "").lowercase(Locale.ROOT) == domain }
            }
            val relations = personQueryService.resolveVerifiedPersonRelations(members.map { it.orcidId }.distinct())
            val representatives = members
                .groupBy { contact ->
                    val personId = relations[contact.orcidId]?.personId
                    if (personId != null) "person:$personId" else "contact:${contact.id ?: contact.orcidId}"
                }
                .values
                .map { group -> group.maxByOrNull { it.updatedAt ?: LocalDateTime.MIN } ?: group.first() }
            if (representatives.size > MAX_EXPORT_SELECTION) {
                throw ExportInvalidRequestException("当前筛选结果共 ${representatives.size} 位专家，超过单次全选上限 $MAX_EXPORT_SELECTION，请缩小筛选范围")
            }
            return MatchingExpertsSelectionResult(
                totalCount = representatives.size.toLong(),
                items = representatives.map { c ->
                    MatchingExpertSelectionItem(
                        c.orcidId,
                        c.id,
                        c.expertName?.takeIf { it.isNotBlank() } ?: c.expertEmail.ifBlank { c.orcidId },
                        c.currentIndexLevel,
                        c.operatorStatus
                    )
                }
            )
        }

        val includeOrcidIds = when (roleFilter) {
            is com.weibo.talentintroduction.expert.domain.BoundRoleFilter.Role -> {
                val keys = expertRoleBindingService?.findExpertKeysByRole(roleFilter.roleCode).orEmpty()
                if (keys.isEmpty()) return MatchingExpertsSelectionResult(0L, emptyList())
                ExpertRoleBindingService.expandEsOrcidVariants(keys)
            }
            else -> null
        }
        val excludeOrcidIds = when (roleFilter) {
            com.weibo.talentintroduction.expert.domain.BoundRoleFilter.Unassigned -> {
                val keys = expertRoleBindingService?.findAllBoundExpertKeys().orEmpty()
                ExpertRoleBindingService.expandEsOrcidVariants(keys)
            }
            else -> null
        }
        val firstPage = personQueryService.searchPersons(
            level,
            SELECTION_PAGE_SIZE,
            tag,
            sortBy,
            0,
            operatorStatus,
            emailDomain,
            region,
            hIndexMin,
            citationCountMin,
            recentYears,
            hasField,
            discipline,
            expertTypes,
            includeOrcidIds,
            excludeOrcidIds
        )
        if (firstPage.totalHits > MAX_EXPORT_SELECTION) {
            throw ExportInvalidRequestException("当前筛选结果共 ${firstPage.totalHits} 位专家，超过单次全选上限 $MAX_EXPORT_SELECTION，请缩小筛选范围")
        }
        val collected = firstPage.experts.toMutableList()
        var from = collected.size
        while (collected.size < firstPage.totalHits && from < MAX_EXPORT_SELECTION) {
            val nextPage = personQueryService.searchPersons(
                level,
                SELECTION_PAGE_SIZE,
                tag,
                sortBy,
                from,
                operatorStatus,
                emailDomain,
                region,
                hIndexMin,
                citationCountMin,
                recentYears,
                hasField,
                discipline,
                expertTypes,
                includeOrcidIds,
                excludeOrcidIds
            )
            if (nextPage.experts.isEmpty()) break
            collected += nextPage.experts
            from += nextPage.experts.size
        }

        val orcidIds = collected.map { it.profile.orcidId }.filter { it.isNotBlank() }
        val contactsByKey = loadContactsByExpertKeys(orcidIds)
        val items = collected.distinctBy { ExpertIdNormalizer.normalize(it.profile.orcidId) }.map { entry ->
            val profile = entry.profile
            val key = ExpertIdNormalizer.normalize(profile.orcidId)
            val contact = pickRepresentativeContact(contactsByKey[key].orEmpty())
            MatchingExpertSelectionItem(
                profile.orcidId,
                contact?.id,
                profile.displayName,
                level.name,
                contact?.operatorStatus ?: profile.operatorStatus
            )
        }
        return MatchingExpertsSelectionResult(
            totalCount = items.size.toLong(),
            items = items
        )
    }

    fun preflightExcel(expertIds: List<String>): ExcelExportPreflightResult {
        val contexts = resolveExpertContexts(expertIds)
        var existingCount = 0
        var willAutoAssignCount = 0
        val missing = mutableListOf<ExportMissingExpertItem>()

        contexts.forEach { ctx ->
            when (val serialPlan = ctx.serialPlan) {
                is SerialPlan.Existing -> existingCount += 1
                is SerialPlan.AutoAssign -> willAutoAssignCount += 1
                is SerialPlan.Unavailable -> missing += ExportMissingExpertItem(
                    ctx.rawExpertId,
                    ctx.representativeContact?.id,
                    ctx.displayNameFallback,
                    ctx.representativeContact?.currentIndexLevel,
                    ctx.representativeContact?.operatorStatus,
                    serialPlan.reason
                )
            }
        }
        return ExcelExportPreflightResult(
            totalSelected = contexts.size,
            existingSerialCount = existingCount,
            willAutoAssignCount = willAutoAssignCount,
            missingSerialExperts = missing
        )
    }

    fun exportExcel(expertIds: List<String>, ignoreMissingSerial: Boolean, username: String): ByteArray {
        val actor = username.trim().ifEmpty { "system" }
        val contexts = resolveExpertContexts(expertIds)
        val missing = contexts.mapNotNull { ctx ->
            val plan = ctx.serialPlan
            if (plan is SerialPlan.Unavailable) {
                ExportMissingExpertItem(
                    ctx.rawExpertId,
                    ctx.representativeContact?.id,
                    ctx.displayNameFallback,
                    ctx.representativeContact?.currentIndexLevel,
                    ctx.representativeContact?.operatorStatus,
                    plan.reason
                )
            } else {
                null
            }
        }
        if (missing.isNotEmpty() && !ignoreMissingSerial) {
            throw ExportIncompleteException(
                code = "MISSING_SERIAL",
                message = "存在 ${missing.size} 位专家未配置序号或未填写来源国家",
                missingItems = missing
            )
        }
        val exportable = contexts.filter { it.serialPlan !is SerialPlan.Unavailable }
        if (exportable.isEmpty()) {
            throw ExportInvalidRequestException("没有可导出的专家")
        }

        val resolvedSerials = allocateMissingSerials(exportable, actor)
        val overrides = loadNameOverrides(exportable.map { it.expertKey })
        val esProfiles = loadEsProfiles(exportable)

        val rows = exportable.map { ctx ->
            val serial = resolvedSerials.getValue(ctx.expertKey)
            val manual = ctx.manualProfile
            val contact = ctx.representativeContact
            val es = esProfiles[ctx.expertKey]
            val name = overrides[ctx.expertKey]?.takeIf { it.isNotBlank() }
                ?: es?.displayName?.takeIf { it.isNotBlank() }
                ?: contact?.expertName?.takeIf { it.isNotBlank() }
                ?: ctx.rawExpertId
            ExcelExpertRow(
                serialCode = serial,
                name = name,
                chineseName = manual?.chineseName.orEmpty(),
                birthDate = manual?.birthDateText.orEmpty(),
                nationality = manual?.nationality?.takeIf { it.isNotBlank() } ?: es?.nationality.orEmpty(),
                graduatedSchool = manual?.graduatedSchool.orEmpty(),
                schoolRanking = manual?.schoolRanking.orEmpty(),
                preChinaOrganization = manual?.preChinaOrganization.orEmpty(),
                organizationRanking = manual?.organizationRanking.orEmpty(),
                latestOrganization = manual?.postdocOrganization.orEmpty(),
                latestPeriod = manual?.postdocPeriod.orEmpty(),
                professionalTitle = manual?.professionalTitle.orEmpty(),
                administrativeTitles = manual?.administrativeTitles.orEmpty(),
                sourceCountry = manual?.sourceCountry.orEmpty(),
                industry = manual?.industry.orEmpty(),
                technicalExpertise = manual?.technicalExpertise.orEmpty(),
                keyword = manual?.keyword?.takeIf { it.isNotBlank() } ?: es?.keyword.orEmpty(),
                expertLevel = researchAbilityLabel(manual?.researchAbility),
                matchedCompanies = manual?.matchedCompanies.orEmpty()
            )
        }.sortedWith(SERIAL_CODE_COMPARATOR)

        return buildExcelWorkbook(rows)
    }

    fun preflightDesensitizedCv(expertIds: List<String>): DesensitizedCvPreflightResult {
        val contexts = resolveExpertContexts(expertIds)
        val taggedByExpert = loadDesensitizedCvCandidates(contexts)
        var readyExpertCount = 0
        var readyFileCount = 0
        var willAutoAssignCount = 0
        val skipped = mutableListOf<ExportMissingExpertItem>()

        contexts.forEach { ctx ->
            val serialPlan = ctx.serialPlan
            val readyFiles = resolveReadyCvFilesForExpert(ctx, taggedByExpert[ctx.expertKey].orEmpty())
            val reasons = mutableListOf<String>()
            if (serialPlan is SerialPlan.Unavailable) {
                reasons += serialPlan.reason
            }
            if (readyFiles.files.isEmpty()) {
                reasons += readyFiles.missingReason
            }
            if (reasons.isNotEmpty()) {
                skipped += ExportMissingExpertItem(
                    ctx.rawExpertId,
                    ctx.representativeContact?.id,
                    ctx.displayNameFallback,
                    ctx.representativeContact?.currentIndexLevel,
                    ctx.representativeContact?.operatorStatus,
                    reasons.joinToString("；")
                )
            } else {
                readyExpertCount += 1
                readyFileCount += readyFiles.files.size
                if (serialPlan is SerialPlan.AutoAssign) {
                    willAutoAssignCount += 1
                }
            }
        }

        return DesensitizedCvPreflightResult(
            totalSelected = contexts.size,
            readyExpertCount = readyExpertCount,
            readyFileCount = readyFileCount,
            willAutoAssignCount = willAutoAssignCount,
            skippedExperts = skipped
        )
    }

    fun writeDesensitizedCvZip(
        expertIds: List<String>,
        ignoreIncomplete: Boolean,
        username: String,
        outputStream: OutputStream,
        beforeWrite: () -> Unit = {}
    ) {
        val actor = username.trim().ifEmpty { "system" }
        val contexts = resolveExpertContexts(expertIds)
        val taggedByExpert = loadDesensitizedCvCandidates(contexts)
        val readyContexts = mutableListOf<Pair<ExpertExportContext, List<ReadyCvFile>>>()
        val skipped = mutableListOf<ExportMissingExpertItem>()

        contexts.forEach { ctx ->
            val serialPlan = ctx.serialPlan
            val readyFiles = resolveReadyCvFilesForExpert(ctx, taggedByExpert[ctx.expertKey].orEmpty())
            val reasons = mutableListOf<String>()
            if (serialPlan is SerialPlan.Unavailable) {
                reasons += serialPlan.reason
            }
            if (readyFiles.files.isEmpty()) {
                reasons += readyFiles.missingReason
            }
            if (reasons.isNotEmpty()) {
                skipped += ExportMissingExpertItem(
                    ctx.rawExpertId,
                    ctx.representativeContact?.id,
                    ctx.displayNameFallback,
                    ctx.representativeContact?.currentIndexLevel,
                    ctx.representativeContact?.operatorStatus,
                    reasons.joinToString("；")
                )
            } else {
                readyContexts += ctx to readyFiles.files
            }
        }

        if (skipped.isNotEmpty() && !ignoreIncomplete) {
            throw ExportIncompleteException(
                code = "INCOMPLETE_DESENSITIZED_CV",
                message = "存在 ${skipped.size} 位专家缺少序号或「脱敏简历」文件",
                missingItems = skipped
            )
        }
        if (readyContexts.isEmpty()) {
            throw ExportInvalidRequestException("没有可导出的脱敏简历文件")
        }

        val resolvedSerials = allocateMissingSerials(readyContexts.map { it.first }, actor)
        val sortedReady = readyContexts.sortedWith { a, b ->
            compareSerialCode(resolvedSerials.getValue(a.first.expertKey), resolvedSerials.getValue(b.first.expertKey))
        }

        beforeWrite()
        val usedEntryNames = HashSet<String>()
        ZipOutputStream(BufferedOutputStream(outputStream), StandardCharsets.UTF_8).use { zip ->
            sortedReady.forEach { (ctx, files) ->
                val serialCode = resolvedSerials.getValue(ctx.expertKey)
                val multi = files.size > 1
                files.forEachIndexed { idx, file ->
                    val baseName = if (multi) "${serialCode}_${idx + 1}" else serialCode
                    val entryName = ensureUniqueZipEntryName("$baseName${file.extension}", usedEntryNames)
                    zip.putNextEntry(ZipEntry(entryName))
                    Files.newInputStream(file.path).use { input -> input.copyTo(zip) }
                    zip.closeEntry()
                }
            }
            zip.finish()
        }
    }

    private fun resolveExpertContexts(expertIds: List<String>): List<ExpertExportContext> {
        val cleaned = expertIds.mapNotNull { it.trim().takeIf(String::isNotEmpty) }
            .distinctBy { ExpertIdNormalizer.normalize(it) }
        if (cleaned.isEmpty()) {
            throw ExportInvalidRequestException("请至少选择一位专家")
        }
        if (cleaned.size > MAX_EXPORT_SELECTION) {
            throw ExportInvalidRequestException("单次最多导出 $MAX_EXPORT_SELECTION 位专家")
        }

        val keys = cleaned.map { ExpertIdNormalizer.normalize(it) }
        val contactsByKey = loadContactsByExpertKeys(cleaned)
        val profilesByKey = loadManualProfiles(keys)
        val serialsByKey = serialNumberService.findByExpertKeys(keys)

        return cleaned.map { rawId ->
            val expertKey = ExpertIdNormalizer.normalize(rawId)
            val contacts = contactsByKey[expertKey].orEmpty()
            val repContact = pickRepresentativeContact(contacts)
            val manual = profilesByKey[expertKey]
            val existingSerial = serialsByKey[expertKey]
            val serialPlan = when {
                !existingSerial.isNullOrBlank() -> SerialPlan.Existing(existingSerial)
                repContact?.currentIndexLevel == "APPLICATION" && repContact.operatorStatus == "INVITED" -> {
                    when (val resolution = continentResolver.resolve(manual?.sourceCountry)) {
                        is ContinentResolution.Resolved -> SerialPlan.AutoAssign(resolution.prefix)
                        is ContinentResolution.Missing -> SerialPlan.Unavailable(resolution.reason)
                        is ContinentResolution.Ambiguous -> SerialPlan.Unavailable(resolution.reason)
                    }
                }
                else -> SerialPlan.Unavailable("非「有效 · 已邀约」状态，未分配序号")
            }
            val displayFallback = manual?.chineseName?.takeIf { it.isNotBlank() }
                ?: repContact?.expertName?.takeIf { it.isNotBlank() }
                ?: rawId

            ExpertExportContext(
                rawExpertId = rawId,
                expertKey = expertKey,
                contacts = contacts,
                representativeContact = repContact,
                manualProfile = manual,
                serialPlan = serialPlan,
                displayNameFallback = displayFallback
            )
        }
    }

    private fun allocateMissingSerials(contexts: List<ExpertExportContext>, actor: String): Map<String, String> {
        val result = linkedMapOf<String, String>()
        contexts.forEach { ctx ->
            if (ctx.serialPlan is SerialPlan.Existing) {
                result[ctx.expertKey] = ctx.serialPlan.serialCode
            }
        }
        val toAllocate = contexts.filter { it.serialPlan is SerialPlan.AutoAssign }
        if (toAllocate.isEmpty()) return result

        val now = LocalDateTime.now(BEIJING).truncatedTo(ChronoUnit.MILLIS)
        val allocated = transactionTemplate.execute {
            val map = linkedMapOf<String, String>()
            toAllocate.forEach { ctx ->
                val plan = ctx.serialPlan as SerialPlan.AutoAssign
                map[ctx.expertKey] = serialNumberService.allocateAutoSerialInTx(
                    expertKey = ctx.expertKey,
                    prefix = plan.prefix,
                    username = actor,
                    now = now
                )
            }
            map
        }.orEmpty()
        result.putAll(allocated)
        return result
    }

    private fun loadContactsByExpertKeys(rawIds: List<String>): Map<String, List<ExpertContact>> {
        val lookupKeys = (rawIds + rawIds.map { ExpertIdNormalizer.normalize(it) })
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        if (lookupKeys.isEmpty()) return emptyMap()
        val allContacts = mutableListOf<ExpertContact>()
        lookupKeys.chunked(QUERY_BATCH_SIZE).forEach { batch ->
            allContacts += expertContactRepository.findByOrcidIdIn(batch)
        }
        return allContacts.distinctBy { it.id ?: it.orcidId }.groupBy { ExpertIdNormalizer.normalize(it.orcidId) }
    }

    private fun pickRepresentativeContact(contacts: List<ExpertContact>): ExpertContact? =
        contacts.maxWithOrNull(
            compareBy<ExpertContact> { it.currentIndexLevel == "APPLICATION" && it.operatorStatus == "INVITED" }
                .thenBy { it.currentIndexLevel == "APPLICATION" }
                .thenBy { it.updatedAt ?: LocalDateTime.MIN }
                .thenBy { it.id ?: Long.MIN_VALUE }
        )

    private fun loadManualProfiles(keys: List<String>): Map<String, ManualProfileExportRow> {
        if (keys.isEmpty()) return emptyMap()
        val result = linkedMapOf<String, ManualProfileExportRow>()
        keys.distinct().chunked(QUERY_BATCH_SIZE).forEach { batch ->
            val rows = jdbcTemplate.query(
                """
                SELECT expert_key, chinese_name, birth_date_text, source_country, nationality, keyword,
                       graduated_school, school_ranking, pre_china_organization, organization_ranking,
                       postdoc_organization, postdoc_period, professional_title, administrative_titles,
                       industry, technical_expertise, research_ability, matched_companies
                  FROM expert_manual_profile
                 WHERE expert_key IN (:keys)
                """.trimIndent(),
                MapSqlParameterSource("keys", batch)
            ) { rs, _ ->
                ManualProfileExportRow(
                    expertKey = rs.getString("expert_key"),
                    chineseName = rs.getString("chinese_name"),
                    birthDateText = rs.getString("birth_date_text"),
                    sourceCountry = rs.getString("source_country"),
                    nationality = rs.getString("nationality"),
                    keyword = rs.getString("keyword"),
                    graduatedSchool = rs.getString("graduated_school"),
                    schoolRanking = rs.getString("school_ranking"),
                    preChinaOrganization = rs.getString("pre_china_organization"),
                    organizationRanking = rs.getString("organization_ranking"),
                    postdocOrganization = rs.getString("postdoc_organization"),
                    postdocPeriod = rs.getString("postdoc_period"),
                    professionalTitle = rs.getString("professional_title"),
                    administrativeTitles = rs.getString("administrative_titles"),
                    industry = rs.getString("industry"),
                    technicalExpertise = rs.getString("technical_expertise"),
                    researchAbility = rs.getString("research_ability"),
                    matchedCompanies = rs.getString("matched_companies")
                )
            }
            rows.forEach { result[it.expertKey] = it }
        }
        return result
    }

    private fun loadNameOverrides(keys: List<String>): Map<String, String> {
        if (keys.isEmpty()) return emptyMap()
        val result = linkedMapOf<String, String>()
        keys.distinct().chunked(QUERY_BATCH_SIZE).forEach { batch ->
            val rows = jdbcTemplate.query(
                "SELECT expert_key, values_json FROM expert_template_override WHERE expert_key IN (:keys)",
                MapSqlParameterSource("keys", batch)
            ) { rs, _ -> rs.getString("expert_key") to rs.getString("values_json") }
            rows.forEach { (key, json) ->
                val name = try {
                    objectMapper.readTree(json).path("expertName").takeIf { it.isTextual }?.asText()?.trim()
                } catch (_: Exception) {
                    null
                }
                if (!name.isNullOrBlank()) {
                    result[key] = name
                }
            }
        }
        if (result.isEmpty() && templateOverrideService != null) {
            keys.distinct().forEach { key ->
                val v = templateOverrideService.read(key).values["expertName"]?.trim()
                if (!v.isNullOrBlank()) result[key] = v
            }
        }
        return result
    }

    private fun loadEsProfiles(contexts: List<ExpertExportContext>): Map<String, ExpertProfile> {
        val result = linkedMapOf<String, ExpertProfile>()
        contexts.forEach { ctx ->
            val contactOrcid = ctx.representativeContact?.orcidId
            val lookupIds = listOfNotNull(contactOrcid, ctx.rawExpertId, ctx.expertKey).distinct()
            val primaryLevel = ctx.representativeContact?.currentIndexLevel
                ?.let { lvl -> ExpertIndexLevel.values().firstOrNull { it.name == lvl } }
                ?: ExpertIndexLevel.APPLICATION
            val orderedLevels = listOf(primaryLevel) + ExpertIndexLevel.values().filter { it != primaryLevel }

            var found: ExpertProfile? = null
            outer@ for (lvl in orderedLevels) {
                for (id in lookupIds) {
                    found = try {
                        expertSearchService.findByOrcidId(id, lvl)
                    } catch (ex: Exception) {
                        log.debug("导出查询 ES 档案失败 expertKey={} level={}: {}", ctx.expertKey, lvl, ex.message)
                        null
                    }
                    if (found != null) break@outer
                }
            }
            if (found != null) {
                result[ctx.expertKey] = found
            }
        }
        return result
    }

    private fun loadDesensitizedCvCandidates(contexts: List<ExpertExportContext>): Map<String, List<TaggedCvCandidate>> {
        val contactIdToExpertKey = linkedMapOf<Long, String>()
        contexts.forEach { ctx ->
            ctx.contacts.mapNotNull { it.id }.forEach { contactId ->
                contactIdToExpertKey[contactId] = ctx.expertKey
            }
        }
        if (contactIdToExpertKey.isEmpty()) return emptyMap()

        val result = linkedMapOf<String, MutableList<TaggedCvCandidate>>()
        contactIdToExpertKey.keys.toList().chunked(QUERY_BATCH_SIZE).forEach { batch ->
            val rows = jdbcTemplate.query(
                """
                SELECT d.expert_contact_id, f.attachment_id, f.parent_attachment_id,
                       f.display_name, f.tags_json, a.file_name
                  FROM expert_document d
                  JOIN expert_material_file f ON f.attachment_id = d.mail_attachment_id
                  JOIN mail_attachment a ON a.id = d.mail_attachment_id
                 WHERE d.expert_contact_id IN (:contactIds)
                   AND f.deleted_at IS NULL
                 ORDER BY (f.parent_attachment_id IS NULL) ASC, f.attachment_id ASC
                """.trimIndent(),
                MapSqlParameterSource("contactIds", batch)
            ) { rs, _ ->
                val contactId = rs.getLong("expert_contact_id")
                val attachmentId = rs.getLong("attachment_id")
                val parentId = (rs.getObject("parent_attachment_id") as? Number)?.toLong()
                val displayName = rs.getString("display_name")
                val tagsJson = rs.getString("tags_json")
                val originalFileName = rs.getString("file_name")
                TaggedCvCandidate(
                    contactId = contactId,
                    attachmentId = attachmentId,
                    parentAttachmentId = parentId,
                    displayName = displayName,
                    originalFileName = originalFileName,
                    tagsJson = tagsJson
                )
            }
            rows.forEach { row ->
                if (hasDesensitizedCvTag(row.tagsJson)) {
                    val key = contactIdToExpertKey[row.contactId] ?: return@forEach
                    result.getOrPut(key) { mutableListOf() }.add(row)
                }
            }
        }
        return result
    }

    private fun hasDesensitizedCvTag(tagsJson: String?): Boolean {
        if (tagsJson.isNullOrBlank()) return false
        return try {
            val node = objectMapper.readTree(tagsJson)
            node.isArray && node.any { it.asText().trim() == DESENSITIZED_CV_TAG }
        } catch (_: Exception) {
            false
        }
    }

    private fun resolveReadyCvFilesForExpert(
        ctx: ExpertExportContext,
        candidates: List<TaggedCvCandidate>
    ): ResolvedCvFilesResult {
        if (ctx.contacts.isEmpty()) {
            return ResolvedCvFilesResult(emptyList(), "未找到联系人记录及「脱敏简历」文件")
        }
        if (candidates.isEmpty()) {
            return ResolvedCvFilesResult(emptyList(), "未找到带「$DESENSITIZED_CV_TAG」标签的文件")
        }
        val ready = mutableListOf<ReadyCvFile>()
        var lastError: String? = null
        candidates.forEach { cand ->
            try {
                val rf = expertMaterialService.resolveReadyFile(cand.contactId, cand.attachmentId)
                val ext = resolveExtension(cand.displayName, rf.attachment.fileName)
                ready += ReadyCvFile(cand.attachmentId, rf.path, ext)
            } catch (ex: MaterialNotReadyException) {
                lastError = "「$DESENSITIZED_CV_TAG」文件尚未下载或本地文件缺失"
            } catch (ex: NoSuchElementException) {
                lastError = "「$DESENSITIZED_CV_TAG」文件不存在"
            } catch (ex: IllegalArgumentException) {
                lastError = ex.message ?: "「$DESENSITIZED_CV_TAG」文件不可用"
            }
        }
        return if (ready.isEmpty()) {
            ResolvedCvFilesResult(emptyList(), lastError ?: "「$DESENSITIZED_CV_TAG」文件不可用")
        } else {
            ResolvedCvFilesResult(ready, "")
        }
    }

    private fun buildExcelWorkbook(rows: List<ExcelExpertRow>): ByteArray {
        XSSFWorkbook().use { workbook ->
            val sheet = workbook.createSheet("专家名单")

            val titleFont = workbook.createFont().apply {
                bold = true
                fontHeightInPoints = 14
            }
            val titleStyle = workbook.createCellStyle().apply {
                setFont(titleFont)
                alignment = HorizontalAlignment.LEFT
                verticalAlignment = VerticalAlignment.CENTER
            }
            val subtitleStyle = workbook.createCellStyle().apply {
                alignment = HorizontalAlignment.LEFT
                verticalAlignment = VerticalAlignment.CENTER
            }
            val headerFont = workbook.createFont().apply {
                bold = true
                fontHeightInPoints = 11
            }
            val headerStyle = workbook.createCellStyle().apply {
                setFont(headerFont)
                alignment = HorizontalAlignment.CENTER
                verticalAlignment = VerticalAlignment.CENTER
                wrapText = true
            }
            val bodyStyle = workbook.createCellStyle().apply {
                verticalAlignment = VerticalAlignment.TOP
                wrapText = true
            }

            val titleRow = sheet.createRow(0).apply { heightInPoints = 26f }
            titleRow.createCell(0).apply {
                setCellValue("有效·已邀约专家总表")
                cellStyle = titleStyle
            }
            sheet.addMergedRegion(CellRangeAddress(0, 0, 0, EXCEL_HEADERS.lastIndex))

            val dateText = LocalDate.now(BEIJING).format(DateTimeFormatter.ofPattern("yyyy年MM月dd日"))
            val subtitleRow = sheet.createRow(1).apply { heightInPoints = 20f }
            subtitleRow.createCell(0).apply {
                setCellValue("截至$dateText，共${rows.size}位专家。")
                cellStyle = subtitleStyle
            }
            sheet.addMergedRegion(CellRangeAddress(1, 1, 0, EXCEL_HEADERS.lastIndex))

            val headerRow = sheet.createRow(2).apply { heightInPoints = 24f }
            EXCEL_HEADERS.forEachIndexed { colIdx, title ->
                headerRow.createCell(colIdx).apply {
                    setCellValue(title)
                    cellStyle = headerStyle
                }
            }

            rows.forEachIndexed { idx, row ->
                val excelRow = sheet.createRow(idx + 3)
                val values = listOf(
                    row.serialCode,
                    row.name,
                    row.chineseName,
                    row.birthDate,
                    row.nationality,
                    row.graduatedSchool,
                    row.schoolRanking,
                    row.preChinaOrganization,
                    row.organizationRanking,
                    row.latestOrganization,
                    row.latestPeriod,
                    row.professionalTitle,
                    row.administrativeTitles,
                    row.sourceCountry,
                    row.industry,
                    row.technicalExpertise,
                    row.keyword,
                    row.expertLevel,
                    row.matchedCompanies
                )
                values.forEachIndexed { colIdx, value ->
                    excelRow.createCell(colIdx).apply {
                        setCellValue(value.take(EXCEL_CELL_MAX_CHARS))
                        cellStyle = bodyStyle
                    }
                }
            }

            EXCEL_COLUMN_WIDTHS.forEachIndexed { colIdx, chars ->
                sheet.setColumnWidth(colIdx, chars * 256)
            }
            sheet.createFreezePane(0, 3)

            val out = ByteArrayOutputStream()
            workbook.write(out)
            return out.toByteArray()
        }
    }

    private data class ManualProfileExportRow(
        val expertKey: String,
        val chineseName: String?,
        val birthDateText: String?,
        val sourceCountry: String?,
        val nationality: String?,
        val keyword: String?,
        val graduatedSchool: String?,
        val schoolRanking: String?,
        val preChinaOrganization: String?,
        val organizationRanking: String?,
        val postdocOrganization: String?,
        val postdocPeriod: String?,
        val professionalTitle: String?,
        val administrativeTitles: String?,
        val industry: String?,
        val technicalExpertise: String?,
        val researchAbility: String?,
        val matchedCompanies: String?
    )

    private sealed class SerialPlan {
        data class Existing(val serialCode: String) : SerialPlan()
        data class AutoAssign(val prefix: Char) : SerialPlan()
        data class Unavailable(val reason: String) : SerialPlan()
    }

    private data class ExpertExportContext(
        val rawExpertId: String,
        val expertKey: String,
        val contacts: List<ExpertContact>,
        val representativeContact: ExpertContact?,
        val manualProfile: ManualProfileExportRow?,
        val serialPlan: SerialPlan,
        val displayNameFallback: String
    )

    private data class ExcelExpertRow(
        val serialCode: String,
        val name: String,
        val chineseName: String,
        val birthDate: String,
        val nationality: String,
        val graduatedSchool: String,
        val schoolRanking: String,
        val preChinaOrganization: String,
        val organizationRanking: String,
        val latestOrganization: String,
        val latestPeriod: String,
        val professionalTitle: String,
        val administrativeTitles: String,
        val sourceCountry: String,
        val industry: String,
        val technicalExpertise: String,
        val keyword: String,
        val expertLevel: String,
        val matchedCompanies: String
    )

    private data class TaggedCvCandidate(
        val contactId: Long,
        val attachmentId: Long,
        val parentAttachmentId: Long?,
        val displayName: String?,
        val originalFileName: String?,
        val tagsJson: String?
    )

    private data class ReadyCvFile(
        val attachmentId: Long,
        val path: java.nio.file.Path,
        val extension: String
    )

    private data class ResolvedCvFilesResult(
        val files: List<ReadyCvFile>,
        val missingReason: String
    )

    companion object {
        const val DESENSITIZED_CV_TAG = "脱敏简历"
        const val MAX_EXPORT_SELECTION = 5000
        private const val SELECTION_PAGE_SIZE = 500
        private const val QUERY_BATCH_SIZE = 500
        private const val EXCEL_CELL_MAX_CHARS = 32767
        private val BEIJING = ZoneId.of("Asia/Shanghai")
        private val FILE_EXT_PATTERN = Regex("\\.([A-Za-z0-9]{1,10})$")
        private val CONTINENT_ORDER = mapOf('A' to 0, 'E' to 1, 'N' to 2, 'S' to 3, 'F' to 4, 'O' to 5)

        val EXCEL_HEADERS = listOf(
            "序号",
            "姓名",
            "中文译名",
            "出生日期",
            "国籍",
            "毕业学校",
            "学校排名",
            "来华前单位",
            "单位排名",
            "最新任职单位",
            "任职时间",
            "职称",
            "行政职务、头衔",
            "来源国家",
            "专业领域",
            "技术专长（写三个）",
            "关键字",
            "专家等级",
            "推荐匹配企业"
        )

        private val EXCEL_COLUMN_WIDTHS = listOf(
            12, 22, 18, 14, 14, 34, 22, 34, 22, 32, 18, 22, 28, 16, 24, 34, 26, 14, 30
        )

        private val SERIAL_CODE_COMPARATOR = Comparator<ExcelExpertRow> { a, b ->
            compareSerialCode(a.serialCode, b.serialCode)
        }

        fun compareSerialCode(a: String, b: String): Int {
            val pa = ExpertSerialNumberService.parseContinentAndSeq(a)
            val pb = ExpertSerialNumberService.parseContinentAndSeq(b)
            val ra = pa?.first?.let { CONTINENT_ORDER[it] } ?: Int.MAX_VALUE
            val rb = pb?.first?.let { CONTINENT_ORDER[it] } ?: Int.MAX_VALUE
            if (ra != rb) return ra.compareTo(rb)
            val sa = pa?.second ?: Int.MAX_VALUE
            val sb = pb?.second ?: Int.MAX_VALUE
            if (sa != sb) return sa.compareTo(sb)
            return a.compareTo(b)
        }

        fun researchAbilityLabel(raw: String?): String = when (raw?.trim()) {
            ResearchAbility.VERY_STRONG.name -> "很强"
            ResearchAbility.STRONG.name -> "强"
            ResearchAbility.ABOVE_AVERAGE.name -> "中上"
            ResearchAbility.AVERAGE.name -> "中等"
            ResearchAbility.FAIR.name -> "一般"
            ResearchAbility.LOW.name -> "低"
            else -> ""
        }

        fun resolveExtension(displayName: String?, originalFileName: String?): String {
            for (candidate in listOf(displayName, originalFileName)) {
                val name = candidate?.trim().orEmpty()
                if (name.isEmpty()) continue
                val match = FILE_EXT_PATTERN.find(name)
                if (match != null) {
                    return "." + match.groupValues[1].lowercase(Locale.ROOT)
                }
            }
            return ""
        }

        private fun ensureUniqueZipEntryName(desired: String, used: MutableSet<String>): String {
            if (used.add(desired)) return desired
            val dot = desired.lastIndexOf('.')
            val stem = if (dot > 0) desired.substring(0, dot) else desired
            val ext = if (dot > 0) desired.substring(dot) else ""
            var n = 2
            while (true) {
                val candidate = "${stem}_$n$ext"
                if (used.add(candidate)) return candidate
                n += 1
            }
        }
    }
}
