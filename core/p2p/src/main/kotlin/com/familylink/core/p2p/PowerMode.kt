package com.familylink.core.p2p

/**
 * User-selectable background power profile controlling radio keepalive cadence,
 * relay fan-out, and whether the persistent P2P foreground daemon stays active
 * while the app is in the background.
 */
enum class BackgroundMode(
    val prefValue: String,
    val title: String,
    val description: String
) {
    BALANCED(
        prefValue = "balanced",
        title = "Balanced (Recommended)",
        description = "1 background relay with 3-min keepalive; LAN discovery only in foreground on Wi-Fi."
    ),
    BATTERY_SAVER(
        prefValue = "battery_saver",
        title = "Battery Saver",
        description = "Pauses background P2P & daemon when app is closed; syncs messages when opened."
    ),
    ALWAYS_REACHABLE(
        prefValue = "always_reachable",
        title = "Always Reachable",
        description = "Up to 2 background relays with 90s keepalive for fastest incoming P2P call wake-up."
    );

    companion object {
        fun fromPrefValue(value: String?): BackgroundMode =
            entries.firstOrNull { it.prefValue == value } ?: BALANCED
    }
}

/**
 * Pure-Kotlin power policy parameters derived from [BackgroundMode] and foreground state.
 */
data class RelayPowerPolicy(
    val pingIntervalSeconds: Long,
    val maxActiveRelays: Int
) {
    companion object {
        fun forState(mode: BackgroundMode, inForeground: Boolean): RelayPowerPolicy =
            if (inForeground) {
                when (mode) {
                    BackgroundMode.ALWAYS_REACHABLE -> RelayPowerPolicy(pingIntervalSeconds = 45L, maxActiveRelays = 3)
                    BackgroundMode.BALANCED -> RelayPowerPolicy(pingIntervalSeconds = 60L, maxActiveRelays = 2)
                    BackgroundMode.BATTERY_SAVER -> RelayPowerPolicy(pingIntervalSeconds = 60L, maxActiveRelays = 2)
                }
            } else {
                when (mode) {
                    BackgroundMode.ALWAYS_REACHABLE -> RelayPowerPolicy(pingIntervalSeconds = 90L, maxActiveRelays = 2)
                    BackgroundMode.BALANCED -> RelayPowerPolicy(pingIntervalSeconds = 180L, maxActiveRelays = 1)
                    BackgroundMode.BATTERY_SAVER -> RelayPowerPolicy(pingIntervalSeconds = 180L, maxActiveRelays = 0)
                }
            }

        /**
         * Exponential backoff with deterministic/optional jitter for WebSocket reconnects.
         * Starts at [baseDelayMs] (5s) and caps at [maxDelayMs] (5 min).
         */
        fun computeReconnectDelayMs(
            attempt: Int,
            baseDelayMs: Long = 5_000L,
            maxDelayMs: Long = 300_000L,
            jitterFraction: Double = 0.0
        ): Long {
            val safeAttempt = attempt.coerceIn(0, 10)
            val exp = baseDelayMs * (1L shl safeAttempt)
            val capped = minOf(maxDelayMs, exp)
            val clampedJitter = jitterFraction.coerceIn(-0.2, 0.2)
            return (capped * (1.0 + clampedJitter)).toLong().coerceAtLeast(1_000L)
        }
    }
}
