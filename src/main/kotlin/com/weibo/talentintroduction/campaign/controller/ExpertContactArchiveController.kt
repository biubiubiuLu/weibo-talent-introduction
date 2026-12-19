package com.weibo.talentintroduction.campaign.controller

import com.weibo.talentintroduction.auth.config.AuthSessionKeys
import com.weibo.talentintroduction.auth.config.MailReadOnlyPolicy
import com.weibo.talentintroduction.campaign.service.ExpertArchiveConfirmation
import com.weibo.talentintroduction.campaign.service.ExpertContactArchiveService
import com.weibo.talentintroduction.common.controller.ApiErrorResponse
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import javax.servlet.http.HttpServletRequest

@RestController
@RequestMapping("/api/expert-contacts")
class ExpertContactArchiveController(private val service: ExpertContactArchiveService) {
    @GetMapping("/archived")
    fun list(request: HttpServletRequest, @RequestParam(required = false) beforeId: Long?) =
        asAdmin(request) { service.listArchived(beforeId) }

    @GetMapping("/{contactId}/archive-impact")
    fun impact(request: HttpServletRequest, @PathVariable contactId: Long) =
        asAdmin(request) { service.impact(contactId) }

    @PostMapping("/{contactId}/archive")
    fun archive(request: HttpServletRequest, @PathVariable contactId: Long, @RequestBody body: ExpertArchiveConfirmation) =
        asAdmin(request) { actor -> service.archive(contactId, body, actor) }

    @PostMapping("/{contactId}/restore")
    fun restore(request: HttpServletRequest, @PathVariable contactId: Long) =
        asAdmin(request) { actor -> service.restore(contactId, actor) }

    @PostMapping("/{contactId}/archive-retry")
    fun retry(request: HttpServletRequest, @PathVariable contactId: Long) =
        asAdmin(request) { service.retry(contactId) }

    @ExceptionHandler(ResponseStatusException::class)
    fun statusError(error: ResponseStatusException) = ResponseEntity.status(error.status)
        .body(ApiErrorResponse("EXPERT_ARCHIVE_CONFLICT", error.reason ?: "操作失败", null))

    private fun <T> asAdmin(request: HttpServletRequest, action: (String) -> T): T {
        val actor = request.getSession(false)?.getAttribute(AuthSessionKeys.USERNAME) as? String
        MailReadOnlyPolicy.requireAdmin(actor)
        return action(requireNotNull(actor))
    }
}
