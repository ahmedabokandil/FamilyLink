package com.familylink.core.p2p.transport

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import com.familylink.core.crypto.EnvelopeCipher
import com.familylink.core.crypto.IdentityManager
import com.familylink.core.crypto.PacketEnvelope
import com.familylink.core.p2p.BackgroundMode
import com.familylink.core.p2p.RelayPowerPolicy
import com.familylink.core.p2p.transport.Bip340Schnorr.toHex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * Serverless internet transport backed by a pool of user-configurable public Nostr-compatible
 * WebSocket relays acting as zero-knowledge dumb pipes.
 *
 * Every outbound PacketEnvelope is already E2EE + Ed25519-signed and is wrapped in a throwaway
 * ephemeral secp256k1/BIP-340 Nostr event addressed to the recipient's blinded inbox tag so
 * relays cannot read messages or correlate sender identities.
 *
 * Battery-aware design:
 * - Adapts WebSocket ping cadence and active relay fan-out to foreground/background [RelayPowerPolicy].
 * - Automatically fails over to standby relays if the primary background relay drops.
 * - Uses exponential backoff with jitter and pauses reconnect loops when offline via ConnectivityManager.
 * - Tracks an incremental `since` cursor so reconnects do not re-download 72 hours of old events.
 */
class DecentralizedRelayTransport(
    private val localPeerId: String,
    private val relayUrlsProvider: suspend () -> List<String>,
    private val groupIdsProvider: suspend () -> List<String>,
    private val context: Context? = null,
    private val json: Json = Json { ignoreUnknownKeys = true }
) : PeerTransport {

    override val kind: TransportKind = TransportKind.RELAY

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val baseClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    @Volatile
    private var currentPolicy: RelayPowerPolicy =
        RelayPowerPolicy.forState(BackgroundMode.BALANCED, inForeground = true)

    @Volatile
    private var client: OkHttpClient = buildClientForPing(currentPolicy.pingIntervalSeconds)

    private val _incomingPackets = MutableSharedFlow<IncomingPacket>(extraBufferCapacity = 256)
    override val incomingPackets: SharedFlow<IncomingPacket> = _incomingPackets.asSharedFlow()

    private val _reachablePeers = MutableStateFlow<Map<String, PeerEndpoint>>(emptyMap())
    override val reachablePeers: StateFlow<Map<String, PeerEndpoint>> = _reachablePeers.asStateFlow()

    private val _connectedRelays = MutableStateFlow<Set<String>>(emptySet())
    val connectedRelays: StateFlow<Set<String>> = _connectedRelays.asStateFlow()

    private val activeSockets = ConcurrentHashMap<String, WebSocket>()
    private val connectingUrls = ConcurrentHashMap.newKeySet<String>()
    private val reconnectJobs = ConcurrentHashMap<String, Job>()
    private val retryAttempts = ConcurrentHashMap<String, Int>()
    private val lastReceivedEventSec = AtomicLong(0L)

    @Volatile
    private var running = false

    @Volatile
    private var networkAvailable = true

    @Volatile
    private var failoverOffset = 0

    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private fun buildClientForPing(pingSeconds: Long): OkHttpClient =
        baseClient.newBuilder()
            .pingInterval(pingSeconds, TimeUnit.SECONDS)
            .build()

    override suspend fun start() {
        if (running) return
        running = true
        registerNetworkMonitor()
        refreshRelays()
    }

    /**
     * Adjusts relay fan-out and WebSocket keep-alive interval for foreground/background power state.
     */
    suspend fun updatePowerPolicy(mode: BackgroundMode, inForeground: Boolean) {
        val next = RelayPowerPolicy.forState(mode, inForeground)
        val previous = currentPolicy
        if (next == previous) return
        currentPolicy = next
        val pingChanged = next.pingIntervalSeconds != previous.pingIntervalSeconds
        if (pingChanged) {
            client = buildClientForPing(next.pingIntervalSeconds)
        }
        if (!running) return

        if (next.maxActiveRelays <= 0) {
            cancelAllReconnects()
            closeAllSockets("Battery saver background pause")
            return
        }

        if (pingChanged) {
            // Re-open active sockets with the new keep-alive cadence
            cancelAllReconnects()
            closeAllSockets("Power profile changed")
        }
        refreshRelays()
    }

    suspend fun refreshRelays() {
        if (!running) return
        val policy = currentPolicy
        if (policy.maxActiveRelays <= 0 || !networkAvailable) {
            cancelAllReconnects()
            closeAllSockets(if (!networkAvailable) "Offline" else "Paused")
            return
        }

        val allUrls = relayUrlsProvider().distinct()
        val desiredUrls = selectTargetRelays(allUrls, policy.maxActiveRelays)

        // Close sockets not in desired set
        activeSockets.keys.filter { it !in desiredUrls }.forEach { oldUrl ->
            cancelReconnect(oldUrl)
            connectingUrls.remove(oldUrl)
            activeSockets.remove(oldUrl)?.close(1000, "Relay trimmed")
            _connectedRelays.value = _connectedRelays.value - oldUrl
        }
        reconnectJobs.keys.filter { it !in desiredUrls }.forEach { cancelReconnect(it) }

        // Connect desired relays or refresh subscription on already-open ones
        desiredUrls.forEach { url ->
            val existing = activeSockets[url]
            if (existing == null) {
                connectRelay(url)
            } else {
                sendSubscription(existing)
            }
        }
    }

    override suspend fun stop() {
        running = false
        unregisterNetworkMonitor()
        cancelAllReconnects()
        closeAllSockets("Stopped")
        retryAttempts.clear()
    }

    override suspend fun send(targetPeerId: String, envelope: PacketEnvelope): Boolean {
        val sockets = activeSockets.values.toList()
        if (sockets.isEmpty()) return false

        val recipientTag = EnvelopeCipher.deriveBlindedRelayTag("peer", targetPeerId)
        val groupTag = envelope.groupId?.let { EnvelopeCipher.deriveBlindedRelayTag("group", it) }
        val eventFrame = buildSignedNostrEventFrame(
            envelopeJson = json.encodeToString(envelope),
            tags = buildList {
                add(listOf("t", recipientTag))
                if (groupTag != null) add(listOf("t", groupTag))
            }
        )

        var deliveredCount = 0
        sockets.forEach { ws ->
            if (ws.send(eventFrame)) {
                deliveredCount++
            }
        }
        return deliveredCount > 0
    }

    private fun selectTargetRelays(allUrls: List<String>, limit: Int): List<String> {
        if (allUrls.isEmpty() || limit <= 0) return emptyList()
        if (allUrls.size <= limit) return allUrls
        // Preserve already-connected relays first to avoid unnecessary reconnect churn
        val alreadyOpen = allUrls.filter { activeSockets.containsKey(it) }
        if (alreadyOpen.size >= limit) {
            return alreadyOpen.take(limit)
        }
        val rotated = buildList {
            val start = Math.floorMod(failoverOffset, allUrls.size)
            for (i in allUrls.indices) {
                add(allUrls[(start + i) % allUrls.size])
            }
        }
        return (alreadyOpen + rotated.filter { it !in alreadyOpen }).take(limit)
    }

    private fun connectRelay(url: String) {
        if (!running || !networkAvailable) return
        if (activeSockets.containsKey(url)) return
        if (!connectingUrls.add(url)) return

        val request = try {
            Request.Builder().url(url).build()
        } catch (e: Exception) {
            connectingUrls.remove(url)
            Log.w(TAG, "Invalid relay URL $url: ${e.message}")
            return
        }

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                connectingUrls.remove(url)
                if (!running || currentPolicy.maxActiveRelays <= 0) {
                    webSocket.close(1000, "Stopped")
                    return
                }
                retryAttempts[url] = 0
                cancelReconnect(url)
                activeSockets[url] = webSocket
                _connectedRelays.value = _connectedRelays.value + url
                scope.launch { sendSubscription(webSocket) }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleRelayMessage(text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                connectingUrls.remove(url)
                activeSockets.remove(url, webSocket)
                _connectedRelays.value = _connectedRelays.value - url
                handleRelayDisconnect(url)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                connectingUrls.remove(url)
                activeSockets.remove(url, webSocket)
                _connectedRelays.value = _connectedRelays.value - url
                if (running && code != 1000) {
                    handleRelayDisconnect(url)
                }
            }
        }
        client.newWebSocket(request, listener)
    }

    private fun handleRelayDisconnect(failedUrl: String) {
        if (!running || !networkAvailable || currentPolicy.maxActiveRelays <= 0) return

        val attempt = retryAttempts.compute(failedUrl) { _, prev -> (prev ?: 0) + 1 } ?: 1
        // If we're capped below the total relay pool (e.g. 1 relay in background), immediately
        // fail over to an untried standby relay. Once all relays have failed in the current
        // outage, fall back to exponential backoff so we never spin in a captive-portal outage.
        scope.launch {
            val allUrls = relayUrlsProvider().distinct()
            if (allUrls.size > currentPolicy.maxActiveRelays && activeSockets.size < currentPolicy.maxActiveRelays) {
                failoverOffset = (failoverOffset + 1) % allUrls.size
                val untriedFallback = allUrls.firstOrNull {
                    it != failedUrl &&
                        !activeSockets.containsKey(it) &&
                        !connectingUrls.contains(it) &&
                        (retryAttempts[it] ?: 0) == 0
                }
                if (untriedFallback != null) {
                    connectRelay(untriedFallback)
                    return@launch
                }
                val rotatedCandidate = selectTargetRelays(allUrls, currentPolicy.maxActiveRelays)
                    .firstOrNull { !activeSockets.containsKey(it) && !connectingUrls.contains(it) }
                    ?: failedUrl
                val candidateAttempt = (retryAttempts[rotatedCandidate] ?: attempt) - 1
                scheduleReconnect(rotatedCandidate, candidateAttempt.coerceAtLeast(0))
                return@launch
            }
            scheduleReconnect(failedUrl, attempt - 1)
        }
    }

    private fun scheduleReconnect(url: String, attemptIndex: Int) {
        if (!running || !networkAvailable || currentPolicy.maxActiveRelays <= 0) return
        if (reconnectJobs[url]?.isActive == true) return

        val jitter = Random.nextDouble(-0.2, 0.2)
        val waitMs = RelayPowerPolicy.computeReconnectDelayMs(
            attempt = attemptIndex,
            baseDelayMs = BASE_RECONNECT_MS,
            maxDelayMs = MAX_RECONNECT_MS,
            jitterFraction = jitter
        )
        reconnectJobs[url] = scope.launch {
            delay(waitMs)
            reconnectJobs.remove(url)
            if (!running || !networkAvailable || currentPolicy.maxActiveRelays <= 0) return@launch
            if (activeSockets.containsKey(url) || activeSockets.size >= currentPolicy.maxActiveRelays) return@launch
            val allowed = relayUrlsProvider()
            if (url in allowed) {
                connectRelay(url)
            }
        }
    }

    private fun cancelReconnect(url: String) {
        reconnectJobs.remove(url)?.cancel()
    }

    private fun cancelAllReconnects() {
        reconnectJobs.values.forEach { it.cancel() }
        reconnectJobs.clear()
    }

    private fun closeAllSockets(reason: String) {
        connectingUrls.clear()
        val sockets = activeSockets.values.toList()
        activeSockets.clear()
        sockets.forEach { runCatching { it.close(1000, reason) } }
        _connectedRelays.value = emptySet()
    }

    private fun registerNetworkMonitor() {
        val ctx = context ?: return
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        connectivityManager = cm
        networkAvailable = hasActiveInternet(cm)

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val wasOffline = !networkAvailable
                networkAvailable = true
                if (wasOffline && running) {
                    retryAttempts.clear()
                    scope.launch { refreshRelays() }
                }
            }

            override fun onLost(network: Network) {
                val stillOnline = hasActiveInternet(cm)
                networkAvailable = stillOnline
                if (!stillOnline) {
                    cancelAllReconnects()
                    closeAllSockets("Network lost")
                }
            }
        }
        networkCallback = callback
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        try {
            cm.registerNetworkCallback(request, callback)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register network callback: ${e.message}")
            networkAvailable = true
        }
    }

    private fun unregisterNetworkMonitor() {
        val cm = connectivityManager ?: return
        val cb = networkCallback ?: return
        try {
            cm.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
        networkCallback = null
        connectivityManager = null
    }

    private fun hasActiveInternet(cm: ConnectivityManager): Boolean {
        return try {
            val active = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(active) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            true
        }
    }

    private suspend fun sendSubscription(ws: WebSocket) {
        val myTag = EnvelopeCipher.deriveBlindedRelayTag("peer", localPeerId)
        val groupTags = groupIdsProvider().map { EnvelopeCipher.deriveBlindedRelayTag("group", it) }
        val allTags = (listOf(myTag) + groupTags).distinct()

        val nowSec = System.currentTimeMillis() / 1000L
        val lastSec = lastReceivedEventSec.get()
        val sinceSeconds = if (lastSec > 0L) {
            maxOf(nowSec - LOOKBACK_SECONDS, lastSec - RESUBSCRIBE_OVERLAP_SECONDS)
        } else {
            nowSec - LOOKBACK_SECONDS
        }

        val req = buildJsonArray {
            add(JsonPrimitive("REQ"))
            add(JsonPrimitive(SUBSCRIPTION_ID))
            add(
                buildJsonObject {
                    put("kinds", buildJsonArray { add(JsonPrimitive(FAMLINK_NOSTR_KIND)) })
                    put("#t", buildJsonArray { allTags.forEach { add(JsonPrimitive(it)) } })
                    put("since", JsonPrimitive(sinceSeconds))
                }
            )
        }
        ws.send(req.toString())
    }

    private fun handleRelayMessage(raw: String) {
        try {
            val arr = json.parseToJsonElement(raw).jsonArray
            if (arr.size < 3 || arr[0].jsonPrimitive.content != "EVENT") return
            val eventObj = arr[2].jsonObject
            eventObj["created_at"]?.jsonPrimitive?.longOrNull?.let { createdAt ->
                lastReceivedEventSec.accumulateAndGet(createdAt) { current, incoming ->
                    maxOf(current, incoming)
                }
            }
            val content = eventObj["content"]?.jsonPrimitive?.content ?: return
            val envelope = json.decodeFromString<PacketEnvelope>(content)
            if (envelope.senderPk == localPeerId) return
            if (!EnvelopeCipher.verifyEnvelopeSignature(envelope)) {
                Log.w(TAG, "Dropped relay packet with invalid Ed25519 signature")
                return
            }

            // Avoid redundant StateFlow emissions & router recomputation when peer is already tracked
            if (!_reachablePeers.value.containsKey(envelope.senderPk)) {
                val updated = _reachablePeers.value.toMutableMap()
                updated[envelope.senderPk] = PeerEndpoint(
                    peerId = envelope.senderPk,
                    kind = TransportKind.RELAY
                )
                _reachablePeers.value = updated
            }

            scope.launch {
                _incomingPackets.emit(
                    IncomingPacket(
                        envelope = envelope,
                        sourceKind = TransportKind.RELAY
                    )
                )
            }
        } catch (_: Exception) {
            // Ignore unrelated or malformed relay frames
        }
    }

    internal fun buildSignedNostrEventFrame(
        envelopeJson: String,
        tags: List<List<String>>,
        createdAtSec: Long = System.currentTimeMillis() / 1000L
    ): String {
        val eph = Bip340Schnorr.generateEphemeralKeyPair()
        val tagsJson = buildJsonArray {
            tags.forEach { tag ->
                add(buildJsonArray { tag.forEach { add(JsonPrimitive(it)) } })
            }
        }
        val commitmentArray = JsonArray(
            listOf(
                JsonPrimitive(0),
                JsonPrimitive(eph.xOnlyPubKeyHex),
                JsonPrimitive(createdAtSec),
                JsonPrimitive(FAMLINK_NOSTR_KIND),
                tagsJson,
                JsonPrimitive(envelopeJson)
            )
        )
        val idBytes = IdentityManager.sha256(commitmentArray.toString().toByteArray(Charsets.UTF_8))
        val idHex = idBytes.toHex()
        val sigHex = Bip340Schnorr.sign(idBytes, eph.privKey).toHex()

        val eventObj = buildJsonObject {
            put("id", idHex)
            put("pubkey", eph.xOnlyPubKeyHex)
            put("created_at", createdAtSec)
            put("kind", FAMLINK_NOSTR_KIND)
            put("tags", tagsJson)
            put("content", envelopeJson)
            put("sig", sigHex)
        }
        return buildJsonArray {
            add(JsonPrimitive("EVENT"))
            add(eventObj)
        }.toString()
    }

    companion object {
        private const val TAG = "DecentralizedRelay"
        // Standard NIP-01 regular event kind in custom application range so relays store short-term history for offline catch-up
        const val FAMLINK_NOSTR_KIND = 4789
        private const val SUBSCRIPTION_ID = "fl_inbox_v1"
        private const val LOOKBACK_SECONDS = 72 * 3600L
        private const val RESUBSCRIBE_OVERLAP_SECONDS = 60L
        private const val BASE_RECONNECT_MS = 5_000L
        private const val MAX_RECONNECT_MS = 300_000L
    }
}

