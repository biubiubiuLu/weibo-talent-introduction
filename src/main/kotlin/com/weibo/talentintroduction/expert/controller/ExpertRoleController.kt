package com.weibo.talentintroduction.expert.controller

import com.weibo.talentintroduction.auth.config.AuthSessionKeys
import com.weibo.talentintroduction.auth.config.MailReadOnlyPolicy
import com.weibo.talentintroduction.expert.domain.ExpertRoleBindingUpdateResult
import com.weibo.talentintroduction.expert.domain.ExpertRoleOption
import com.weibo.talentintroduction.expert.service.ExpertRoleBindingService
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import javax.servlet.http.HttpServletRequest

@RestController
@RequestMapping("/api/expert-roles")
class ExpertRoleController(
    private val service: ExpertRoleBindingService
) {
    @GetMapping
    fun listRoles(): List<ExpertRoleOption> = service.listEnabledRoles()

    @PutMapping("/binding")
    fun updateBinding(
        request: HttpServletRequest,
        @RequestBody body: UpdateExpertRoleBindingRequest
    ): ExpertRoleBindingUpdateResult {
        val actor = sessionUsername(request)
        MailReadOnlyPolicy.requireAdmin(actor)
        return service.bindRole(body.expertId, body.roleCode, actor)
    }

    private fun sessionUsername(request: HttpServletRequest): String? =
        (request.getSession(false)?.getAttribute(AuthSessionKeys.USERNAME) as? String)
            ?.takeIf { it.isNotBlank() }
}

data class UpdateExpertRoleBindingRequest(
    val expertId: String = "",
    val roleCode: String? = null
)
