package com.fem.linexa.service.runtime.features

/**
 * At most [maxOpens] browser launches per workspace in any [windowMillis].
 *
 * `xdg-open` is driven by guest code, and a sign-in flow needs one or two
 * opens; a loop must not be able to bury the device under browser tabs.
 */
class UrlOpenRateLimiter(
    private val maxOpens: Int = 5,
    private val windowMillis: Long = 10_000L,
    private val clock: () -> Long
) {
    private val recent = HashMap<String, ArrayDeque<Long>>()

    @Synchronized
    fun tryAcquire(workspaceId: String): Boolean {
        val now = clock()
        val times = recent.getOrPut(workspaceId) { ArrayDeque() }
        while (times.isNotEmpty() && now - times.first() >= windowMillis) times.removeFirst()
        if (times.size >= maxOpens) return false
        times.addLast(now)
        return true
    }
}
