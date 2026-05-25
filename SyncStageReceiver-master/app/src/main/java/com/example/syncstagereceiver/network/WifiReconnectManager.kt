package com.example.syncstagereceiver.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.net.wifi.WifiNetworkSuggestion
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import timber.log.Timber

/**
 * ==================== WIFI RECONNECT MANAGER ====================
 *
 * Keeps the receiver glued to ONE hardcoded WiFi network (TARGET_SSID)
 * and — crucially — keeps using it even when that WiFi has NO internet.
 *
 * Why this shape:
 * A normal (non Device-Owner) app on Android 10+ is NOT allowed to call
 * the legacy WifiManager APIs (addNetwork / enableNetwork / setWifiEnabled
 * / getConfiguredNetworks). On the Xiaomi boxes (API 30) every one of
 * those throws / returns failure, so the old "add + enable + toggle"
 * strategy was dead. The only mechanisms available to a normal app are:
 *
 *  1. WifiNetworkSuggestion — after a ONE-TIME on-screen approval (done at
 *     provisioning), the system silently auto-connects to the SSID on every
 *     boot. On a WiFi-only box with a single saved network the device stays
 *     on it even with no internet (Android only abandons an unvalidated
 *     network when a *better* network exists, which never happens here).
 *  2. bindProcessToNetwork(wifi) — pins all of this app's sockets
 *     (command TCP :12345, HTTP video pull, multicast) to the WiFi network
 *     so LAN traffic keeps flowing regardless of internet validation.
 *  3. WifiNetworkSpecifier requestNetwork() WITHOUT NET_CAPABILITY_INTERNET
 *     — a forced hold on the exact SSID that the OS will not drop for
 *     failing internet validation. Used only as a fallback because it can
 *     surface a one-time system connect dialog.
 *
 * Legacy addNetwork/enableNetwork is kept ONLY for API < 29, where it still
 * works (older Android TV builds).
 */
class WifiReconnectManager(private val context: Context) {

    companion object {
        private const val TARGET_SSID = "T2L2MFG"
        private const val TARGET_PASSWORD = "suhso1-bevsov-zechEp"

        private const val CHECK_INTERVAL_MS = 15_000L   // health check cadence
        private const val MISSES_BEFORE_FORCE = 2        // ~30s off-target before specifier
        private const val RE_REQUEST_DELAY_MS = 5_000L   // backoff before re-requesting
    }

    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val wifiManager: WifiManager by lazy {
        appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    }
    private val connectivityManager: ConnectivityManager by lazy {
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    }

    private var isRunning = false
    private var suggestionAdded = false
    private var consecutiveMisses = 0

    // Dedicated forced request that pins us to the target SSID regardless of internet.
    private var specifierCallback: ConnectivityManager.NetworkCallback? = null

    // ==================== LIFECYCLE ====================

    fun start() {
        if (isRunning) return
        isRunning = true
        Timber.i("WiFi Monitor: start (target=$TARGET_SSID)")

        tryDisableAvoidBadWifi()      // best-effort; no-op without elevated perms
        addSuggestion()               // primary, persistent, silent after 1st approval

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            legacyConnect()           // old ROMs only
        }

        handler.postDelayed(watchdog, CHECK_INTERVAL_MS)
    }

    fun stop() {
        isRunning = false
        handler.removeCallbacksAndMessages(null)
        releaseSpecifier()
        try {
            connectivityManager.bindProcessToNetwork(null)
        } catch (_: Exception) {}
        Timber.i("WiFi Monitor: stop")
    }

    // ==================== WATCHDOG ====================

    private val watchdog = object : Runnable {
        override fun run() {
            if (!isRunning) return
            try {
                val wifiNetwork = currentTargetWifiNetwork()
                if (wifiNetwork != null) {
                    // We are on the target SSID. Pin the process to it so LAN
                    // traffic keeps using this WiFi even if it has no internet
                    // and the system demoted it from being the default network.
                    bindTo(wifiNetwork)
                    if (consecutiveMisses > 0) {
                        Timber.i("WiFi Monitor: back on $TARGET_SSID after $consecutiveMisses miss(es)")
                    }
                    consecutiveMisses = 0
                    releaseSpecifier()   // no longer need the forced hold
                } else {
                    consecutiveMisses++
                    Timber.w("WiFi Monitor: not on $TARGET_SSID (miss #$consecutiveMisses)")
                    addSuggestion()      // make sure the suggestion is still registered
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                        legacyConnect()
                    } else if (consecutiveMisses >= MISSES_BEFORE_FORCE) {
                        requestPinnedNetwork()  // forced fallback (may prompt once)
                    }
                }
            } catch (e: Exception) {
                Timber.e(e, "WiFi Monitor: watchdog error")
            }
            if (isRunning) handler.postDelayed(this, CHECK_INTERVAL_MS)
        }
    }

    // ==================== SUGGESTION (primary) ====================

    private fun addSuggestion() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (suggestionAdded) return
        try {
            val suggestion = WifiNetworkSuggestion.Builder()
                .setSsid(TARGET_SSID)
                .setWpa2Passphrase(TARGET_PASSWORD)
                .setIsAppInteractionRequired(false)
                .build()

            // Clear any stale copy first so re-adding always takes effect.
            wifiManager.removeNetworkSuggestions(listOf(suggestion))
            val status = wifiManager.addNetworkSuggestions(listOf(suggestion))
            if (status == WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS) {
                suggestionAdded = true
                Timber.i("WiFi Monitor: suggestion registered for $TARGET_SSID")
            } else {
                Timber.w("WiFi Monitor: addNetworkSuggestions status=$status")
            }
        } catch (e: Exception) {
            Timber.e(e, "WiFi Monitor: suggestion failed")
        }
    }

    // ==================== SPECIFIER (forced fallback) ====================

    /**
     * Force a hold on the exact target SSID using a WifiNetworkSpecifier.
     * The request deliberately omits NET_CAPABILITY_INTERNET so the OS will
     * neither validate it nor drop it for having no internet. The connection
     * lives as long as the callback is registered. May surface a one-time
     * system connect dialog for a non Device-Owner app.
     */
    private fun requestPinnedNetwork() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (specifierCallback != null) return  // already holding / requesting

        val specifier = WifiNetworkSpecifier.Builder()
            .setSsid(TARGET_SSID)
            .setWpa2Passphrase(TARGET_PASSWORD)
            .build()

        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()

        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                Timber.i("WiFi Monitor: pinned to $TARGET_SSID ($network), no-internet OK")
                bindTo(network)
                consecutiveMisses = 0
            }

            override fun onLost(network: Network) {
                Timber.w("WiFi Monitor: pinned network lost, re-requesting")
                releaseSpecifier()
                if (isRunning) handler.postDelayed({ if (isRunning) requestPinnedNetwork() }, RE_REQUEST_DELAY_MS)
            }

            override fun onUnavailable() {
                Timber.w("WiFi Monitor: pinned network unavailable, will retry")
                releaseSpecifier()
                if (isRunning) handler.postDelayed({ if (isRunning) requestPinnedNetwork() }, RE_REQUEST_DELAY_MS)
            }
        }
        specifierCallback = cb
        try {
            connectivityManager.requestNetwork(request, cb)
            Timber.i("WiFi Monitor: requested forced hold on $TARGET_SSID")
        } catch (e: Exception) {
            Timber.e(e, "WiFi Monitor: requestNetwork failed")
            specifierCallback = null
        }
    }

    private fun releaseSpecifier() {
        specifierCallback?.let {
            try { connectivityManager.unregisterNetworkCallback(it) } catch (_: Exception) {}
        }
        specifierCallback = null
    }

    // ==================== LEGACY (API < 29 only) ====================

    @Suppress("DEPRECATION")
    private fun legacyConnect() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return
        try {
            if (!wifiManager.isWifiEnabled) wifiManager.isWifiEnabled = true
            val quoted = "\"$TARGET_SSID\""
            val existing = wifiManager.configuredNetworks?.find { it.SSID == quoted }
            val netId = existing?.networkId ?: wifiManager.addNetwork(
                WifiConfiguration().apply {
                    SSID = quoted
                    preSharedKey = "\"$TARGET_PASSWORD\""
                    allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK)
                }
            )
            if (netId != -1) {
                wifiManager.enableNetwork(netId, true)
                wifiManager.reconnect()
                Timber.i("WiFi Monitor: legacy connect to $TARGET_SSID (id=$netId)")
            }
        } catch (e: Exception) {
            Timber.w("WiFi Monitor: legacy connect unavailable: ${e.message}")
        }
    }

    // ==================== HELPERS ====================

    /**
     * Return the connected WiFi [Network] if (and only if) it is the target
     * SSID, else null. Works without location permission because it reads the
     * SSID from WifiInfo of the actively-connected WiFi transport.
     */
    @Suppress("DEPRECATION")
    private fun currentTargetWifiNetwork(): Network? {
        try {
            val networks = connectivityManager.allNetworks
            for (network in networks) {
                val caps = connectivityManager.getNetworkCapabilities(network) ?: continue
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue

                // Android 12+ exposes WifiInfo via TransportInfo; older versions
                // fall back to WifiManager.connectionInfo (single active WiFi).
                val ssid = currentWifiSsid()
                if (ssid == TARGET_SSID) return network
            }
        } catch (e: Exception) {
            Timber.d("WiFi Monitor: currentTargetWifiNetwork error: ${e.message}")
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun currentWifiSsid(): String? {
        return try {
            wifiManager.connectionInfo?.ssid?.replace("\"", "")?.takeIf { it.isNotBlank() && it != "<unknown ssid>" }
        } catch (e: Exception) {
            null
        }
    }

    private fun bindTo(network: Network) {
        try {
            connectivityManager.bindProcessToNetwork(network)
        } catch (e: Exception) {
            Timber.w("WiFi Monitor: bindProcessToNetwork failed: ${e.message}")
        }
    }

    /**
     * Best-effort: tell the framework not to abandon a WiFi that has no
     * internet. Requires WRITE_SECURE_SETTINGS (Device Owner / adb-granted);
     * silently ignored otherwise, which is fine — the suggestion + bind path
     * already keeps a single-network WiFi-only box connected.
     */
    private fun tryDisableAvoidBadWifi() {
        try {
            Settings.Global.putInt(appContext.contentResolver, "network_avoid_bad_wifi", 1)
            Timber.i("WiFi Monitor: network_avoid_bad_wifi=1")
        } catch (e: Exception) {
            Timber.d("WiFi Monitor: cannot set avoid_bad_wifi (needs elevated perms): ${e.message}")
        }
    }
}
