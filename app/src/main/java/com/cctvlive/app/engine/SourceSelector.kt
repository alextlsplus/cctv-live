package com.cctvlive.app.engine

import com.cctvlive.app.data.model.SourceKind
import com.cctvlive.app.data.model.SourceState

/** 智能择优：先比清晰度（4K → 2K → 1080p → 720p），同档内 YouTube → 自己的订阅 → 直连优先保护 → [加速]；央视官网兜底。 */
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

    /** 各清晰度档位至少要有的下载速率，低于它说明这条线路带不动该清晰度。 */
    private fun minSpeed(tier: Int): Double = when (tier) {
        VideoSize.TIER_4K -> 1500.0
        VideoSize.TIER_2K -> 800.0
        VideoSize.TIER_1080 -> 400.0
        else -> 200.0
    }

    private fun isPreferred(state: SourceState): Boolean =
        !state.source.isProxied && state.source.weight >= PREFERRED_WEIGHT &&
            state.probe.speedKBps >= PREFERRED_MIN_SPEED_KBPS

    private fun fastEnough(state: SourceState, tier: Int): Boolean =
        state.source.kind == SourceKind.YOUTUBE || isPreferred(state) || state.probe.speedKBps >= minSpeed(tier)

    /**
     * 选出当前最优线路；无可用线路时返回 null。
     * 先按清晰度分档：4K → 2K → 1080p → 720p，同一档内再按原有规则择优；
     * 这些都没有时用央视官网线路（720p）兜底，最后才是清晰度不足或没测出清晰度的线路。
     */
    fun pickBest(states: List<SourceState>): SourceState? {
        val usable = states.filter { it.usable }
        if (usable.isEmpty()) return null
        val lines = usable.filter { it.source.kind != SourceKind.WEB }

        for (tier in VideoSize.TIER_4K downTo VideoSize.TIER_720) {
            pickWithin(lines.filter { VideoSize.tier(it.probe.height) == tier && fastEnough(it, tier) })?.let { return it }
        }
        usable.firstOrNull { it.source.kind == SourceKind.WEB }?.let { return it }
        return pickWithin(lines)
    }

    /** 同一清晰度档内的择优。 */
    private fun pickWithin(usable: List<SourceState>): SourceState? {
        if (usable.isEmpty()) return null

        // 1) YouTube 官方流
        usable.firstOrNull { it.source.kind == SourceKind.YOUTUBE }?.let { return it }

        // 1.5) 首选线路（用户自己的订阅）够播就用
        usable.filter(::isPreferred).maxByOrNull { it.probe.speedKBps }?.let { return it }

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
