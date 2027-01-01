package com.cctvlive.app.engine

import com.cctvlive.app.data.model.SourceKind
import com.cctvlive.app.data.model.SourceState

/** 智能择优：YouTube 优先 → 用户自己的订阅 → 直连优先保护 → [加速] 加权评分。 */
object SourceSelector {
    /** 直连优先保护阈值 */
    const val DIRECT_MIN_SPEED_KBPS = 300.0
    const val DIRECT_MAX_TTFB_MS = 1500L
    /** [加速] 线路需达到直连速率的该倍数才会抢占直连 */
    const val PROXY_OVERRIDE_RATIO = 2.0

    /**
     * 权重达到该值的线路视为「首选线路」：用户自己填的 M3U 订阅（如家里的 IPTV 转发）默认就是。
     * 这类线路的速率等于码率（约 1 MB/s），按瞬时速率比不过 CDN 线路，所以只要够播就优先用它。
     */
    const val PREFERRED_WEIGHT = 5.0
    const val USER_SUBSCRIPTION_WEIGHT = 10.0
    private const val PREFERRED_MIN_SPEED_KBPS = 150.0

    /** 加权评分 = 实测速率 × weight − TTFB × 0.1 */
    fun score(state: SourceState): Double =
        state.probe.speedKBps * state.source.weight - state.probe.ttfbMs * 0.1

    private fun isHealthyDirect(state: SourceState): Boolean =
        !state.source.isProxied &&
            state.probe.speedKBps >= DIRECT_MIN_SPEED_KBPS &&
            state.probe.ttfbMs < DIRECT_MAX_TTFB_MS

    /** 选出当前最优线路；无可用线路时返回 null。 */
    fun pickBest(states: List<SourceState>): SourceState? {
        val usable = states.filter { it.usable }
        if (usable.isEmpty()) return null

        // 1) 可用的 YouTube 官方流拥有最高优先级
        usable.firstOrNull { it.source.kind == SourceKind.YOUTUBE }?.let { return it }

        // 1.5) 首选线路（用户自己的订阅）够播就用
        usable.filter {
            !it.source.isProxied && it.source.weight >= PREFERRED_WEIGHT && it.probe.speedKBps >= PREFERRED_MIN_SPEED_KBPS
        }.maxByOrNull { it.probe.speedKBps }?.let { return it }

        // 1.6) 央视官网线路：排在公开订阅之前
        usable.firstOrNull { it.source.kind == SourceKind.WEB }?.let { return it }

        val direct = usable.filter { !it.source.isProxied }
        val proxied = usable.filter { it.source.isProxied }
        val bestHealthyDirect = direct.filter(::isHealthyDirect).maxByOrNull(::score)
        val bestProxied = proxied.maxByOrNull(::score)

        // 2) 直连优先保护：直连达标即用直连（节省 Workers 配额），除非 [加速] 速率达到其 2 倍以上
        if (bestHealthyDirect != null) {
            if (bestProxied != null &&
                bestProxied.probe.speedKBps >= bestHealthyDirect.probe.speedKBps * PROXY_OVERRIDE_RATIO
            ) {
                return bestProxied
            }
            return bestHealthyDirect
        }

        // 3) 直连 403 / 超时 / 低于 300 KB/s：按加权评分选最优 [加速] 线路
        if (bestProxied != null) return bestProxied

        // 4) 未配置反代或反代全部失效：退而求其次用最好的直连
        return direct.maxByOrNull(::score)
    }

    /**
     * 自动切源时的候选顺序：反复应用 [pickBest] 得到完整优先级序列，
     * 返回排在 [currentKey] 之后（循环）的第一条可用线路。
     */
    fun pickNext(states: List<SourceState>, currentKey: String?): SourceState? {
        val remaining = states.filter { it.usable && it.source.key != currentKey }
        return pickBest(remaining)
    }
}
