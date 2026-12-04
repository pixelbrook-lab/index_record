package com.melonhu.indexrecord.diagnostics

/**
 * 平台采集状态。每一种状态都对应一个具体动作，不做「有点小问题」这种模糊结论：
 * - [OK]              最近有成功，宿主版本没变。
 * - [NEVER_CAPTURED]  有活动但从来没成功过，多半是 Hook 没生效或宿主不匹配。
 * - [FAILING]         最近连续失败，解析器需要按日志里的 stage 去看。
 * - [EMPTY_HEAVY]     解析都不报错，但几乎拿不到条目，典型的「字段改名了」。
 * - [VERSION_CHANGED] 宿主 App 升级过，而升级前的版本还能抓 —— 需要重新适配。
 * - [STALE]           一直在用，但很久没成功过。
 */
internal enum class PlatformHealth(val order: Int) {
    FAILING(0),
    NEVER_CAPTURED(1),
    VERSION_CHANGED(2),
    EMPTY_HEAVY(3),
    STALE(4),
    OK(5)
}

internal data class HealthThresholds(
    val staleAfterMs: Long = 7L * 24 * 3_600_000,
    val failureWindowMs: Long = 24L * 3_600_000,
    val minFailures: Int = 3,
    val minEmptySamples: Int = 5
)

/**
 * 状态判定是纯计算：给定漏斗数据、当前时间和阈值，结果唯一。
 * 判定顺序即优先级 —— 越靠前的状态越需要用户立刻处理。
 */
internal object PlatformHealthEvaluator {

    fun evaluate(
        funnel: PlatformFunnel,
        now: Long,
        thresholds: HealthThresholds = HealthThresholds()
    ): PlatformHealth {
        val counts = funnel.counts
        val lastSuccess = funnel.lastSuccessAt
        val lastFailure = funnel.lastFailureAt
        val recentFailure = lastFailure != null &&
            now - lastFailure <= thresholds.failureWindowMs

        if (lastSuccess == null) {
            // 有解析失败且达到阈值时，说「失败」比说「从未采集」更有指向性。
            if (recentFailure && funnel.failuresAfterLastSuccess >= thresholds.minFailures) {
                return PlatformHealth.FAILING
            }
            return if (counts.received > 0 || counts.hits > 0) PlatformHealth.NEVER_CAPTURED
            else PlatformHealth.OK
        }

        if (recentFailure &&
            lastFailure > lastSuccess &&
            funnel.failuresAfterLastSuccess >= thresholds.minFailures
        ) {
            return PlatformHealth.FAILING
        }

        val emptyHeavy = counts.emptyCaptures >= thresholds.minEmptySamples &&
            counts.emptyCaptures > counts.persistedCaptures
        // 版本变化优先于「空结果偏多」：先确认是不是升级导致的。
        val versionChanged = !funnel.latestHostVersion.isNullOrBlank() &&
            !funnel.versionAtLastSuccess.isNullOrBlank() &&
            funnel.latestHostVersion != funnel.versionAtLastSuccess
        if (versionChanged) return PlatformHealth.VERSION_CHANGED
        if (emptyHeavy) return PlatformHealth.EMPTY_HEAVY

        val silent = now - lastSuccess > thresholds.staleAfterMs
        val stillInUse = now - funnel.lastAttemptAt <= thresholds.staleAfterMs
        if (silent && stillInUse) return PlatformHealth.STALE

        return PlatformHealth.OK
    }
}
