package com.weibo.talentintroduction.expert.controller

import com.weibo.talentintroduction.auth.config.AuthSessionKeys
import com.weibo.talentintroduction.auth.config.MailReadAccessDeniedException
import com.weibo.talentintroduction.auth.config.MailReadOnlyPolicy
import com.weibo.talentintroduction.common.controller.ApiErrorResponse
import com.weibo.talentintroduction.expert.domain.ExpertIndexLevel
import com.weibo.talentintroduction.expert.service.DesensitizedCvPreflightResult
import com.weibo.talentintroduction.expert.service.ExcelExportPreflightResult
import com.weibo.talentintroduction.expert.service.ExpertExportService
import com.weibo.talentintroduction.expert.service.ExpertSerialNumberService
import com.weibo.talentintroduction.expert.service.ExpertSerialRecord
import com.weibo.talentintroduction.expert.service.ExpertSerialUpdateResult
import com.weibo.talentintroduction.expert.service.ExportIncompleteException
import com.weibo.talentintroduction.expert.service.ExportInvalidRequestException
import com.weibo.talentintroduction.expert.service.ExportMissingExpertItem
import com.weibo.talentintroduction.expert.service.InitialSerialBackfillResult
import com.weibo.talentintroduction.expert.service.MatchingExpertsSelectionResult
import com.weibo.talentintroduction.expert.service.SerialConflictException
import com.weibo.talentintroduction.expert.service.SerialInvalidRequestException
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.nio.charset.StandardCharsets
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.servlet.http.HttpServletRequest
import javax.servlet.http.HttpServletResponse

@RestController
@RequestMapping("/api/experts")
class ExpertSerialAndExportController(
    private val serialNumberService: ExpertSerialNumberService,
    private val exportService: ExpertExportService
) {
    @PostMapping("/serial-numbers/batch-query")
    fun batchQuerySerialNumbers(@RequestBody request: BatchSerialQueryRequest): BatchSerialQueryResponse =
        BatchSerialQueryResponse(serialNumbers = serialNumberService.findByExpertKeys(request.expertIds))

    @GetMapping("/serial-numbers/lookup")
    fun lookupSerialNumber(@RequestParam serialCode: String): ResponseEntity<ExpertSerialRecord> {
        val record = serialNumberService.findBySerialCode(serialCode)
            ?: return ResponseEntity.notFound().build()
        return ResponseEntity.ok(record)
    }

    @PutMapping("/serial-numbers")
    fun updateSerialNumber(
        request: HttpServletRequest,
        @RequestBody body: UpdateExpertSerialRequest
    ): ResponseEntity<Any> {
        val username = sessionUsername(request) ?: return unauthorized()
        val result = serialNumberService.saveManualSerial(body.expertId, body.serialCode, username)
        return ResponseEntity.ok(result)
    }

    @PostMapping("/serial-numbers/backfill-initial-44")
    fun backfillInitial44(request: HttpServletRequest): ResponseEntity<Any> {
        val username = sessionUsername(request) ?: return unauthorized()
        MailReadOnlyPolicy.requireAdmin(username)
        val result: InitialSerialBackfillResult = serialNumberService.backfillInitial44(username)
        return ResponseEntity.ok(result)
    }

    @GetMapping("/export/matching-experts")
    fun listMatchingExpertsForSelection(
        @RequestParam(defaultValue = "CANDIDATE") level: ExpertIndexLevel,
        @RequestParam(required = false) tag: String?,
        @RequestParam(required = false) sortBy: String?,
        @RequestParam(required = false) operatorStatus: String?,
        @RequestParam(required = false) emailDomain: String?,
        @RequestParam(required = false) region: String?,
        @RequestParam(required = false) hIndexMin: Int? = null,
        @RequestParam(required = false) citationCountMin: Int? = null,
        @RequestParam(required = false) recentYears: Int? = null,
        @RequestParam(required = false) hasField: List<String>? = null,
        @RequestParam(required = false) discipline: String? = null,
        @RequestParam(required = false) expertType: List<String>? = null,
        @RequestParam(required = false) needsAttention: Boolean? = null,
        @RequestParam(required = false) replyMode: String? = null,
        @RequestParam(required = false) boundRole: String? = null
    ): MatchingExpertsSelectionResult =
        exportService.listMatchingExpertsForSelection(
            level,
            tag,
            sortBy,
            operatorStatus,
            emailDomain,
            region,
            hIndexMin,
            citationCountMin,
            recentYears,
            hasField,
            discipline,
            expertType.orEmpty(),
            needsAttention,
            replyMode,
            boundRole
        )

    @PostMapping("/export/excel/preflight")
    fun preflightExcel(@RequestBody request: ExportExpertsRequest): ExcelExportPreflightResult =
        exportService.preflightExcel(request.expertIds)

    @PostMapping("/export/excel")
    fun exportExcel(
        servletRequest: HttpServletRequest,
        @RequestBody request: ExportExpertsRequest
    ): ResponseEntity<Any> {
        val username = sessionUsername(servletRequest) ?: return unauthorized()
        val bytes = exportService.exportExcel(
            expertIds = request.expertIds,
            ignoreMissingSerial = request.ignoreMissingSerial,
            username = username
        )
        val fileName = "专家总表_${todayStamp()}.xlsx"
        val headers = HttpHeaders().apply {
            contentType = MediaType.parseMediaType(
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            )
            contentDisposition = ContentDisposition.attachment()
                .filename(fileName, StandardCharsets.UTF_8)
                .build()
            cacheControl = "no-store"
            contentLength = bytes.size.toLong()
        }
        return ResponseEntity.ok().headers(headers).body(bytes)
    }

    @PostMapping("/export/desensitized-cv/preflight")
    fun preflightDesensitizedCv(@RequestBody request: ExportExpertsRequest): DesensitizedCvPreflightResult =
        exportService.preflightDesensitizedCv(request.expertIds)

    @PostMapping("/export/desensitized-cv")
    fun exportDesensitizedCv(
        servletRequest: HttpServletRequest,
        @RequestBody request: ExportExpertsRequest,
        response: HttpServletResponse
    ) {
        val username = sessionUsername(servletRequest) ?: run {
            response.status = HttpStatus.UNAUTHORIZED.value()
            return
        }
        val fileName = "脱敏简历_${todayStamp()}.zip"
        exportService.writeDesensitizedCvZip(
            expertIds = request.expertIds,
            ignoreIncomplete = request.ignoreIncomplete,
            username = username,
            outputStream = response.outputStream
        ) {
            response.contentType = "application/zip"
            response.setHeader(
                HttpHeaders.CONTENT_DISPOSITION,
                ContentDisposition.attachment().filename(fileName, StandardCharsets.UTF_8).build().toString()
            )
            response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store")
        }
        response.flushBuffer()
    }

    @ExceptionHandler(MailReadAccessDeniedException::class)
    fun handleForbidden(ex: MailReadAccessDeniedException): ResponseEntity<ApiErrorResponse> =
        ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiErrorResponse(ex.code, ex.message, null))

    @ExceptionHandler(SerialInvalidRequestException::class, ExportInvalidRequestException::class)
    fun handleBadRequest(ex: IllegalArgumentException): ResponseEntity<ApiErrorResponse> =
        ResponseEntity.status(HttpStatus.BAD_REQUEST)
            .body(ApiErrorResponse("INVALID_REQUEST", ex.message ?: "请求参数无效", null))

    @ExceptionHandler(SerialConflictException::class)
    fun handleSerialConflict(ex: SerialConflictException): ResponseEntity<ApiErrorResponse> =
        ResponseEntity.status(HttpStatus.CONFLICT)
            .body(ApiErrorResponse("SERIAL_CONFLICT", ex.message ?: "序号冲突", null))

    @ExceptionHandler(ExportIncompleteException::class)
    fun handleExportIncomplete(ex: ExportIncompleteException): ResponseEntity<ExportIncompleteErrorResponse> =
        ResponseEntity.status(HttpStatus.CONFLICT).body(
            ExportIncompleteErrorResponse(
                code = ex.code,
                message = ex.message,
                missingItems = ex.missingItems
            )
        )

    private fun sessionUsername(request: HttpServletRequest): String? =
        (request.getSession(false)?.getAttribute(AuthSessionKeys.USERNAME) as? String)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    private fun unauthorized(): ResponseEntity<Any> = ResponseEntity
        .status(HttpStatus.UNAUTHORIZED)
        .body<Any>(ApiErrorResponse("UNAUTHORIZED", "未登录", null))

    private fun todayStamp(): String = LocalDate.now(BEIJING).format(DATE_STAMP)

    private companion object {
        val BEIJING = ZoneId.of("Asia/Shanghai")
        val DATE_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd")
    }
}

data class BatchSerialQueryRequest(val expertIds: List<String> = emptyList())

data class BatchSerialQueryResponse(val serialNumbers: Map<String, String>)

data class UpdateExpertSerialRequest(val expertId: String = "", val serialCode: String? = null)

data class ExportExpertsRequest(
    val expertIds: List<String> = emptyList(),
    val ignoreMissingSerial: Boolean = false,
    val ignoreIncomplete: Boolean = false
)

data class ExportIncompleteErrorResponse(
    val code: String,
    val message: String,
    val missingItems: List<ExportMissingExpertItem>
)
