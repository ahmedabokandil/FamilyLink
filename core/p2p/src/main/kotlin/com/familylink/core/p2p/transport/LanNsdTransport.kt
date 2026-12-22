package com.familylink.core.p2p.transport

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import com.familylink.core.crypto.EnvelopeCipher
import com.familylink.core.crypto.PacketEnvelope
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/**
 * Direct zero-internet LAN transport using Android NSD (mDNS `_famlink._tcp.`)
 * and length-prefixed TCP sockets. Automatically discovers nearby family devices
 * on the same Wi-Fi router or personal hotspot.
 *
 * Battery-aware design:
 * - Active mDNS discovery only runs while on Wi-Fi AND in the foreground so Wi-Fi
 *   multicast filters do not wake the chip while the screen is off or on mobile data.
 * - The lightweight TCP listener remains bound while started so previously discovered
 *   LAN peers can still reach this device directly without multicast probing.
 */
class LanNsdTransport(
    private val context: Context,
    private val localPeerId: String,
    private val json: Json = Json { ignoreUnknownKeys = true }
) : PeerTransport {

    override val kind: TransportKind = TransportKind.LAN

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _incomingPackets = MutableSharedFlow<IncomingPacket>(extraBufferCapacity = 128)
    override val incomingPackets: SharedFlow<IncomingPacket> = _incomingPackets.asSharedFlow()

    private val _reachablePeers = MutableStateFlow<Map<String, PeerEndpoint>>(emptyMap())
    override val reachablePeers: StateFlow<Map<String, PeerEndpoint>> = _reachablePeers.asStateFlow()

    private val peerEndpoints = ConcurrentHashMap<String, PeerEndpoint>()
    private val nsdLock = Any()

    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    private var nsdManager: NsdManager? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var connectivityManager: ConnectivityManager? = null
    private var wifiCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var started = false

    @Volatile
    private var inForeground = true

    @Volatile
    private var onWifi = false

    @Volatile
    var listeningPort: Int = 0
        private set

    fun getLocalLanHint(): String? {
        val port = listeningPort
        if (port <= 0) return null
        val ip = findLocalIpv4Address() ?: return null
        return "$ip:$port"
    }

    fun registerPeerHint(peerId: String, host: String, port: Int) {
        if (peerId == localPeerId || host.isBlank() || port <= 0) return
        val ep = PeerEndpoint(peerId = peerId, kind = TransportKind.LAN, host = host, port = port)
        val previous = peerEndpoints.put(peerId, ep)
        if (previous != ep) {
            _reachablePeers.update { peerEndpoints.toMap() }
        }
    }

    fun setForeground(foreground: Boolean) {
        if (inForeground == foreground) return
        inForeground = foreground
        reconcileNsdState()
    }

    override suspend fun start() {
        if (serverSocket != null) return
        withContext(Dispatchers.IO) {
            val socket = ServerSocket(0)
            serverSocket = socket
            listeningPort = socket.localPort
            started = true

            acceptJob = scope.launch {
                while (isActive && !socket.isClosed) {
                    try {
                        val client = socket.accept()
                        launch { handleIncomingSocket(client) }
                    } catch (e: Exception) {
                        if (!isActive || socket.isClosed) break
                        Log.w(TAG, "LAN accept loop error: ${e.message}")
                        delay(500L)
                    }
                }
            }

            registerWifiMonitor()
            reconcileNsdState()
        }
    }

    override suspend fun stop() {
        started = false
        unregisterWifiMonitor()
        acceptJob?.cancel()
        acceptJob = null
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        listeningPort = 0
        stopNsdAll()
        peerEndpoints.clear()
        _reachablePeers.value = emptyMap()
    }

    override suspend fun send(targetPeerId: String, envelope: PacketEnvelope): Boolean {
        val endpoint = peerEndpoints[targetPeerId] ?: return false
        val host = endpoint.host ?: return false
        val port = endpoint.port ?: return false

        return withContext(Dispatchers.IO) {
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                    socket.soTimeout = IO_TIMEOUT_MS
                    val payload = json.encodeToString(envelope).toByteArray(Charsets.UTF_8)
                    val out = DataOutputStream(socket.getOutputStream())
                    out.writeInt(payload.size)
                    out.write(payload)
                    out.flush()
                }
                true
            } catch (e: Exception) {
                Log.d(TAG, "LAN send to $host:$port failed: ${e.message}")
                peerEndpoints.remove(targetPeerId)
                _reachablePeers.update { peerEndpoints.toMap() }
                false
            }
        }
    }

    private suspend fun handleIncomingSocket(client: Socket) {
        try {
            client.soTimeout = IO_TIMEOUT_MS
            val remoteHost = client.inetAddress.hostAddress
            val input = DataInputStream(client.getInputStream())
            val length = input.readInt()
            if (length <= 0 || length > MAX_FRAME_BYTES) return
            val buffer = ByteArray(length)
            input.readFully(buffer)
            val envelope = json.decodeFromString<PacketEnvelope>(String(buffer, Charsets.UTF_8))
            if (!EnvelopeCipher.verifyEnvelopeSignature(envelope)) {
                Log.w(TAG, "Rejected LAN packet with invalid Ed25519 signature")
                return
            }
            _incomingPackets.emit(
                IncomingPacket(
                    envelope = envelope,
                    sourceKind = TransportKind.LAN,
                    sourceHost = remoteHost,
                    sourcePort = client.port
                )
            )
        } catch (e: Exception) {
            Log.d(TAG, "Incoming LAN socket read failed: ${e.message}")
        } finally {
            try {
                client.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun registerWifiMonitor() {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        connectivityManager = cm
        onWifi = hasActiveWifi(cm)

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                onWifi = true
                reconcileNsdState()
            }

            override fun onLost(network: Network) {
                onWifi = hasActiveWifi(cm)
                reconcileNsdState()
            }
        }
        wifiCallback = callback
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        try {
            cm.registerNetworkCallback(request, callback)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register Wi-Fi callback: ${e.message}")
            onWifi = true
        }
    }

    private fun unregisterWifiMonitor() {
        val cm = connectivityManager ?: return
        val cb = wifiCallback ?: return
        try {
            cm.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
        wifiCallback = null
        connectivityManager = null
    }

    private fun hasActiveWifi(cm: ConnectivityManager): Boolean {
        return try {
            val active = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(active) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        } catch (_: Exception) {
            false
        }
    }

    private fun reconcileNsdState() = synchronized(nsdLock) {
        val port = listeningPort
        if (!started || port <= 0 || !onWifi) {
            stopNsdDiscoveryLocked()
            stopNsdRegistrationLocked()
            return
        }

        // Advertise service while on Wi-Fi so foregrounded family peers can find us
        if (registrationListener == null) {
            startNsdRegistrationLocked(port)
        }

        // Only run active mDNS discovery in the foreground to avoid background Wi-Fi wakeups
        if (inForeground) {
            if (discoveryListener == null) {
                startNsdDiscoveryLocked()
            }
        } else {
            stopNsdDiscoveryLocked()
        }
    }

    private fun startNsdRegistrationLocked(port: Int) {
        val manager = nsdManager ?: (context.getSystemService(Context.NSD_SERVICE) as? NsdManager) ?: return
        nsdManager = manager

        val serviceInfo = NsdServiceInfo().apply {
            serviceName = "fl_${localPeerId.take(12)}"
            serviceType = SERVICE_TYPE
            setPort(port)
            setAttribute("pk", localPeerId)
        }

        val regListener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                Log.d(TAG, "NSD registered: ${info.serviceName} on port $port")
            }
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "NSD registration failed: $errorCode")
                synchronized(nsdLock) {
                    if (registrationListener === this) registrationListener = null
                }
            }
            override fun onServiceUnregistered(info: NsdServiceInfo) {}
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
        }
        registrationListener = regListener
        try {
            manager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, regListener)
        } catch (e: Exception) {
            registrationListener = null
            Log.w(TAG, "NSD register exception: ${e.message}")
        }
    }

    private fun startNsdDiscoveryLocked() {
        val manager = nsdManager ?: (context.getSystemService(Context.NSD_SERVICE) as? NsdManager) ?: return
        nsdManager = manager

        val discListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}
            override fun onServiceFound(service: NsdServiceInfo) {
                if (service.serviceType != SERVICE_TYPE) return
                try {
                    @Suppress("DEPRECATION")
                    manager.resolveService(
                        service,
                        object : NsdManager.ResolveListener {
                            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {}
                            override fun onServiceResolved(info: NsdServiceInfo) {
                                val pkBytes = info.attributes["pk"] ?: return
                                val remotePk = String(pkBytes, Charsets.UTF_8)
                                if (remotePk == localPeerId) return
                                @Suppress("DEPRECATION")
                                val host = info.host?.hostAddress ?: return
                                val resolvedPort = info.port
                                registerPeerHint(remotePk, host, resolvedPort)
                            }
                        }
                    )
                } catch (e: Exception) {
                    Log.d(TAG, "NSD resolve failed: ${e.message}")
                }
            }

            override fun onServiceLost(service: NsdServiceInfo) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                synchronized(nsdLock) {
                    if (discoveryListener === this) discoveryListener = null
                }
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        discoveryListener = discListener
        try {
            manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discListener)
        } catch (e: Exception) {
            discoveryListener = null
            Log.w(TAG, "NSD discovery exception: ${e.message}")
        }
    }

    private fun stopNsdRegistrationLocked() {
        val manager = nsdManager ?: return
        val listener = registrationListener ?: return
        registrationListener = null
        try {
            manager.unregisterService(listener)
        } catch (_: Exception) {
        }
    }

    private fun stopNsdDiscoveryLocked() {
        val manager = nsdManager ?: return
        val listener = discoveryListener ?: return
        discoveryListener = null
        try {
            manager.stopServiceDiscovery(listener)
        } catch (_: Exception) {
        }
    }

    private fun stopNsdAll() = synchronized(nsdLock) {
        stopNsdDiscoveryLocked()
        stopNsdRegistrationLocked()
    }

    private fun findLocalIpv4Address(): String? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        return addr.hostAddress
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val TAG = "LanNsdTransport"
        private const val SERVICE_TYPE = "_famlink._tcp."
        private const val CONNECT_TIMEOUT_MS = 2_500
        private const val IO_TIMEOUT_MS = 5_000
        private const val MAX_FRAME_BYTES = 4 * 1024 * 1024
    }
}

