package com.weibo.talentintroduction.campaign.controller

import com.weibo.talentintroduction.campaign.repository.MeetingCalendarEventRepository.EventRow
import com.weibo.talentintroduction.campaign.service.MeetingCalendarService
import com.weibo.talentintroduction.common.controller.ApiErrorResponse
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.weibo.talentintroduction.auth.config.AuthSessionKeys
import com.weibo.talentintroduction.mail.service.ContactCountryEntry
import com.weibo.talentintroduction.mail.service.ContactCountryTimezoneCatalog
import com.weibo.talentintroduction.mail.service.ExpertContactLocationCatalog
import com.weibo.talentintroduction.mail.service.ExpertMailPermissionGuard
import javax.servlet.http.HttpServletRequest
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.core.annotation.Order
import org.springframework.core.io.ClassPathResource
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.core.Ordered

@RestController
@RequestMapping("/api/meeting-calendar")
class MeetingCalendarController @Autowired constructor(
    private val service: MeetingCalendarService,
    private val permissionGuard: ExpertMailPermissionGuard,
    private val locationCatalogProvider: ObjectProvider<ExpertContactLocationCatalog>? = null
) {
    private val fallbackCountryCatalog: ContactCountryTimezoneCatalog? by lazy {
        // Directly parse JSON snapshot when Spring bean is absent (e.g. @WebMvcTest on older JDK 11 tzdb).
        runCatching {
            ClassPathResource("contact-country-timezones.json").inputStream.use { input ->
                jacksonObjectMapper().readValue(input, ContactCountryTimezoneCatalog::class.java)
            }
        }.getOrNull()
    }

    private fun resolveCountryEntry(countryCode: String): ContactCountryEntry? {
        val bean = locationCatalogProvider?.ifAvailable
        return if (bean != null) bean.country(countryCode) else fallbackCountryCatalog?.find(countryCode)
    }
    @GetMapping("/events")
    fun events(
        @RequestParam(required = false) from: String?,
        @RequestParam(required = false) to: String?,
        @RequestParam(required = false) contactId: Long?,
        @RequestParam(defaultValue = "false") showCancelled: Boolean,
        @RequestParam(defaultValue = "100") limit: Int,
        @RequestParam(required = false) cursor: String?,
        @RequestParam(required = false) boundRole: String? = null
    ): MeetingCalendarPageResponse = service.list(from, to, contactId, showCancelled, limit, cursor, boundRole).let { page ->
        MeetingCalendarPageResponse(page.items.map(::response), page.nextCursor)
    }

    @GetMapping("/events/{id}")
    fun event(@PathVariable id: Long): MeetingCalendarEventResponse = response(service.get(id))

    @GetMapping("/summaries")
    fun summaries(@RequestParam(required = false) contactIds: String?): List<MeetingCalendarSummaryResponse> {
        val ids = contactIds?.trim()?.takeIf { it.isNotEmpty() }?.split(',')?.map {
            it.trim().toLongOrNull() ?: throw IllegalArgumentException("contactIds must contain numbers")
        } ?: emptyList()
        return service.summaries(ids).map { MeetingCalendarSummaryResponse(it.contactId, it.activeCount, it.next?.let(::response)) }
    }

    @PostMapping("/events")
    fun create(@RequestBody request: CreateMeetingCalendarRequest, servletRequest: HttpServletRequest): ResponseEntity<MeetingCalendarEventResponse> {
        permissionGuard.requireFull(servletRequest.getSession(false)?.getAttribute(AuthSessionKeys.USERNAME) as? String, request.contactId)
        return ResponseEntity.status(HttpStatus.CREATED).body(
            response(service.createManual(request.contactId, request.startBeijing, request.endBeijing, request.meetingLink, request.note))
        )
    }

    @PutMapping("/events/{id}")
    fun update(@PathVariable id: Long, @RequestBody request: UpdateMeetingCalendarRequest): MeetingCalendarEventResponse =
        response(service.update(id, request.startBeijing, request.endBeijing, request.meetingLink, request.note, request.expectedUpdatedAt))

    @PostMapping("/events/{id}/cancel")
    fun cancel(@PathVariable id: Long, @RequestBody request: CancelMeetingCalendarRequest): MeetingCalendarEventResponse =
        response(service.cancel(id, request.expectedUpdatedAt, request.reason))

    private fun response(row: EventRow): MeetingCalendarEventResponse {
        val countryEntry = row.locationCountryCode
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let(::resolveCountryEntry)
        val effectiveZoneId = when {
            countryEntry != null -> row.locationZoneId?.trim()?.takeIf { it.isNotEmpty() } ?: countryEntry.defaultZoneId
            else -> row.locationZoneId?.trim()?.takeIf { it.isNotEmpty() }
        }
        val zoneLabel = effectiveZoneId?.let { zone ->
            countryEntry?.zones?.firstOrNull { it.id == zone }?.labelZh
        }
        return MeetingCalendarEventResponse(
            id = row.event.id!!,
            contactId = row.event.expertContactId,
            expertName = row.expertName,
            expertEmail = row.expertEmail,
            expertCountry = row.expertCountry,
            operatorStatus = row.operatorStatus,
            senderAccountCode = row.senderAccountCode,
            locationCountryCode = countryEntry?.code ?: row.locationCountryCode,
            locationCountryLabel = countryEntry?.labelZh,
            locationZoneId = effectiveZoneId,
            locationZoneLabel = zoneLabel,
            sourceMailRecordId = row.event.sourceMailRecordId,
            startUtc = row.event.startsAtUtc.toString(),
            endUtc = row.event.endsAtUtc.toString(),
            meetingLink = row.event.meetingLink,
            note = row.event.note,
            status = row.event.status,
            cancelReason = row.event.cancelReason,
            createdAt = row.event.createdAt.toString(),
            updatedAt = row.event.updatedAt.toString(),
            boundRoleCode = row.boundRoleCode,
            boundRoleName = row.boundRoleName
        )
    }
}

@RestControllerAdvice(assignableTypes = [MeetingCalendarController::class])
@Order(Ordered.HIGHEST_PRECEDENCE)
class MeetingCalendarExceptionHandler {
    @ExceptionHandler(MeetingCalendarService.MeetingCalendarConflictException::class)
    fun conflict(ex: MeetingCalendarService.MeetingCalendarConflictException): ResponseEntity<ApiErrorResponse> =
        ResponseEntity.status(HttpStatus.CONFLICT).body(ApiErrorResponse("CONFLICT", ex.message ?: "Calendar event conflict", "Conflict"))
}

data class CreateMeetingCalendarRequest(
    val contactId: Long,
    val startBeijing: String,
    val endBeijing: String,
    val meetingLink: String? = null,
    val note: String? = null
)

data class UpdateMeetingCalendarRequest(
    val startBeijing: String,
    val endBeijing: String,
    val meetingLink: String? = null,
    val note: String? = null,
    val expectedUpdatedAt: String
)

data class CancelMeetingCalendarRequest(
    val expectedUpdatedAt: String,
    val reason: String? = null
)

data class MeetingCalendarPageResponse(
    val items: List<MeetingCalendarEventResponse>,
    val nextCursor: String?
)

data class MeetingCalendarSummaryResponse(
    val contactId: Long,
    val activeCount: Int,
    val next: MeetingCalendarEventResponse?
)

data class MeetingCalendarEventResponse(
    val id: Long,
    val contactId: Long,
    val expertName: String?,
    val expertEmail: String,
    val expertCountry: String? = null,
    val operatorStatus: String? = null,
    val senderAccountCode: String? = null,
    val locationCountryCode: String? = null,
    val locationCountryLabel: String? = null,
    val locationZoneId: String? = null,
    val locationZoneLabel: String? = null,
    val sourceMailRecordId: Long?,
    val startUtc: String,
    val endUtc: String,
    val meetingLink: String?,
    val note: String?,
    val status: String,
    val cancelReason: String?,
    val createdAt: String,
    val updatedAt: String,
    val boundRoleCode: String? = null,
    val boundRoleName: String? = null
)
