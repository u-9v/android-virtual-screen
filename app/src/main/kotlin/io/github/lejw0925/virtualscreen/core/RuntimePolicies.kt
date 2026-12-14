package io.github.lejw0925.virtualscreen.core

/**
 * Small, bounded knobs that MCP hotfix scripts may change at runtime. Keeping
 * them here (instead of reading arbitrary properties) means a hotfix can repair
 * behavior without granting access to privileged APIs.
 */
object RuntimePolicies {
    @Volatile var maxScreens: Int = VirtualScreenSessionManager.DEFAULT_MAX_SCREENS
    @Volatile var previewIntervalMs: Long = 2_500
    @Volatile var closeAppWaitMs: Long = 1_200

    fun set(key: String, value: Long): Boolean = when (key) {
        "max_screens" -> { maxScreens = value.coerceIn(1, VirtualScreenSessionManager.HARD_MAX_SCREENS.toLong()).toInt(); true }
        "preview_interval_ms" -> { previewIntervalMs = value.coerceIn(500, 30_000); true }
        "close_app_wait_ms" -> { closeAppWaitMs = value.coerceIn(0, 10_000); true }
        else -> false
    }
}
