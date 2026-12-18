package com.weibo.talentintroduction.config

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.ConstructorBinding
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration

/**
 * 发送前邮箱验证（Emailable `/v1/verify`）运行参数配置。
 *
 * - `acceptAll`：是否启用 Emailable 深层 catch-all 探测；默认关闭以显著降低海外学术域名的 HTTP 249 比例。
 * - `timeoutSeconds`：Emailable 单条验证 timeout 参数（官方范围 2..10s）。
 * - `incompleteCooldownHours`：近期 `EMAIL_VERIFY_INCOMPLETE`（至少 2 次物理请求）或 `EMAIL_VERIFY_TIMEOUT`
 *   的跨执行冷却时长（小时），0 表示关闭。
 * - `domainFailureCircuitThreshold`：单次执行内同一非公共域名连续出现 INCOMPLETE/TIMEOUT 的熔断阈值，0 表示关闭。
 * - `deferredReverify*`：同批次 249 延迟复查队列参数（利用 Emailable 5 分钟免费复查窗口，不阻塞后续正常邮箱）。
 */
@ConstructorBinding
@ConfigurationProperties(prefix = "talent-introduction.email-verification")
class EmailVerificationProperties(
    val acceptAll: Boolean = false,
    val timeoutSeconds: Int = 10,
    val incompleteCooldownHours: Long = 24L,
    val domainFailureCircuitThreshold: Int = 2,
    val deferredReverifyEnabled: Boolean = true,
    val deferredReverifyDelayMs: Long = 30_000L,
    val deferredReverifyWindowMs: Long = 270_000L,
    val deferredReverifyMaxQueueSize: Int = 50,
    val maxAttemptsPerEmail: Int = 4,
    val syncRetryDelaysMs: List<Long> = listOf(2_000L, 4_000L, 8_000L)
) {
    init {
        require(timeoutSeconds in 2..10) { "timeoutSeconds must be in 2..10" }
        require(incompleteCooldownHours in 0L..720L) { "incompleteCooldownHours must be in 0..720" }
        require(domainFailureCircuitThreshold in 0..50) { "domainFailureCircuitThreshold must be in 0..50" }
        require(deferredReverifyDelayMs in 0L..300_000L) { "deferredReverifyDelayMs must be in 0..300000" }
        require(deferredReverifyWindowMs in 1_000L..300_000L) { "deferredReverifyWindowMs must be in 1000..300000" }
        require(deferredReverifyMaxQueueSize in 1..500) { "deferredReverifyMaxQueueSize must be in 1..500" }
        require(maxAttemptsPerEmail in 1..4) { "maxAttemptsPerEmail must be in 1..4" }
        require(syncRetryDelaysMs.isNotEmpty() && syncRetryDelaysMs.all { it in 0L..60_000L }) {
            "syncRetryDelaysMs must be non-empty and each delay in 0..60000"
        }
    }

    fun syncRetryDelayFor(completedAttempt: Int): Long {
        val index = (completedAttempt - 1).coerceIn(0, syncRetryDelaysMs.lastIndex)
        return syncRetryDelaysMs[index]
    }
}

@Configuration
@EnableConfigurationProperties(EmailVerificationProperties::class)
class EmailVerificationPropertiesConfig
