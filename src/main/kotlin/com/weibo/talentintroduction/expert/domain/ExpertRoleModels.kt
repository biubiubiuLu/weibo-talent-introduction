package com.weibo.talentintroduction.expert.domain

data class ExpertRoleOption(
    val roleCode: String,
    val displayName: String
)

data class ExpertRoleBindingView(
    val expertKey: String,
    val roleCode: String,
    val roleDisplayName: String
)

data class ExpertRoleBindingUpdateResult(
    val expertKey: String,
    val roleCode: String?,
    val roleDisplayName: String?,
    val cleared: Boolean
)

sealed class BoundRoleFilter {
    object All : BoundRoleFilter()
    object Unassigned : BoundRoleFilter()
    data class Role(val roleCode: String) : BoundRoleFilter()
}
