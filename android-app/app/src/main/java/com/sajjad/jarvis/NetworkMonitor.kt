package com.sajjad.jarvis

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import java.util.Locale

/**
 * Dual-Mode Routing & Connectivity Monitor (v6.2.0).
 *
 * - ONLINE_AI: Validated internet (`NET_CAPABILITY_INTERNET` + `NET_CAPABILITY_VALIDATED`)
 *   AND at least one healthy configured API key. Completely bypasses `LocalCommandRouter`
 *   so every utterance goes directly to the live screen-aware autonomous AI loop.
 * - OFFLINE_LOCAL: No validated internet or no reachable API key.
 *   Activates `LocalCommandRouter` strictly as an offline fallback for basic local commands.
 */
object NetworkMonitor {

    enum class RoutingMode {
        ONLINE_AI,
        OFFLINE_LOCAL
    }

    const val BADGE_ONLINE = "ONLINE · LIVE SCREEN"
    const val BADGE_OFFLINE = "OFFLINE · LOCAL"

    /**
     * Pure-JVM routing decision: requires BOTH validated internet AND a healthy API key for ONLINE_AI.
     */
    fun resolveRoutingMode(hasValidatedInternet: Boolean, hasHealthyApiKey: Boolean): RoutingMode {
        return if (hasValidatedInternet && hasHealthyApiKey) {
            RoutingMode.ONLINE_AI
        } else {
            RoutingMode.OFFLINE_LOCAL
        }
    }

    fun formatModeBadge(mode: RoutingMode): String {
        return when (mode) {
            RoutingMode.ONLINE_AI -> BADGE_ONLINE
            RoutingMode.OFFLINE_LOCAL -> BADGE_OFFLINE
        }
    }

    /**
     * Pure-JVM check identifying network/unreachable errors that should trigger
     * a graceful single-command fallback to `LocalCommandRouter` (`OFFLINE · LOCAL`).
     */
    fun isNetworkDropError(errorMessage: String?): Boolean {
        val msg = errorMessage?.lowercase(Locale.ROOT).orEmpty()
        if (msg.isBlank()) return false
        return msg.contains("unable to resolve host") ||
            msg.contains("unknownhost") ||
            msg.contains("no address associated") ||
            msg.contains("network is unreachable") ||
            msg.contains("connect exception") ||
            msg.contains("failed to connect") ||
            msg.contains("connection refused") ||
            msg.contains("connection reset") ||
            msg.contains("sockettimeout") ||
            msg.contains("no internet") ||
            msg.contains("offline")
    }

    /**
     * Validates real internet reachability using ConnectivityManager
     * (`NET_CAPABILITY_INTERNET` + `NET_CAPABILITY_VALIDATED`).
     */
    fun isOnlineValidated(context: Context): Boolean {
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val net = cm.activeNetwork ?: return false
                val caps = cm.getNetworkCapabilities(net) ?: return false
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            } else {
                @Suppress("DEPRECATION")
                cm.activeNetworkInfo?.isConnected == true
            }
        }.getOrDefault(false)
    }

    /**
     * Returns true if either `ApiKeyPool` has a healthy key OR the direct BYOK config has a non-blank key.
     */
    fun hasConfiguredHealthyKey(context: Context): Boolean {
        if (ApiKeyPool.hasHealthyKey(context)) return true
        val fallbackKey = runCatching { ServerConfig.loadDirectLlmConfig(context).apiKey }.getOrDefault("")
        return fallbackKey.isNotBlank()
    }

    fun currentMode(context: Context): RoutingMode {
        val online = isOnlineValidated(context)
        val hasKey = hasConfiguredHealthyKey(context)
        return resolveRoutingMode(online, hasKey)
    }
}
