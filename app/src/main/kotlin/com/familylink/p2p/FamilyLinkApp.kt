package com.familylink.p2p

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import com.familylink.core.data.db.FamilyLinkDatabase
import com.familylink.core.data.repository.FamilyLinkRepository
import com.familylink.core.p2p.BackgroundMode
import com.familylink.core.p2p.P2pCoordinator
import com.familylink.core.p2p.transport.DecentralizedRelayTransport
import com.familylink.core.p2p.transport.LanNsdTransport
import com.familylink.core.p2p.transport.WifiDirectTransport
import com.familylink.core.webrtc.CallSessionStatus
import com.familylink.core.webrtc.MeshCallController
import com.familylink.p2p.service.CallNotificationManager
import com.familylink.p2p.service.P2pDaemonService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class FamilyLinkApp : Application() {

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    lateinit var database: FamilyLinkDatabase
        private set
    lateinit var repository: FamilyLinkRepository
        private set
    lateinit var callNotificationManager: CallNotificationManager
        private set

    private val _coordinator = MutableStateFlow<P2pCoordinator?>(null)
    val coordinator: StateFlow<P2pCoordinator?> = _coordinator.asStateFlow()

    private val _callController = MutableStateFlow<MeshCallController?>(null)
    val callController: StateFlow<MeshCallController?> = _callController.asStateFlow()

    private val _backgroundMode = MutableStateFlow(BackgroundMode.BALANCED)
    val backgroundMode: StateFlow<BackgroundMode> = _backgroundMode.asStateFlow()

    private val startedActivities = AtomicInteger(0)
    private var backgroundTransitionJob: Job? = null

    @Volatile
    private var isInForeground: Boolean = false

    override fun onCreate() {
        super.onCreate()
        _backgroundMode.value = readSavedBackgroundMode()
        database = FamilyLinkDatabase.createEncrypted(this)
        repository = FamilyLinkRepository(database)
        callNotificationManager = CallNotificationManager(this)

        registerForegroundTracker()

        appScope.launch {
            val identity = repository.getIdentity()
            if (identity != null) {
                val shouldRunNow = isInForeground || _backgroundMode.value != BackgroundMode.BATTERY_SAVER
                if (shouldRunNow) {
                    ensureP2pStarted(identity.peerId)
                }
            }
        }
    }

    fun readSavedBackgroundMode(): BackgroundMode {
        val prefs = getSharedPreferences(POWER_PREFS_NAME, Context.MODE_PRIVATE)
        return BackgroundMode.fromPrefValue(prefs.getString(KEY_BACKGROUND_MODE, null))
    }

    fun setBackgroundMode(mode: BackgroundMode) {
        if (_backgroundMode.value == mode) return
        _backgroundMode.value = mode
        getSharedPreferences(POWER_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_BACKGROUND_MODE, mode.prefValue)
            .apply()

        appScope.launch {
            applyCurrentPowerState()
        }
    }

    @Synchronized
    fun ensureP2pStarted(localPeerId: String): P2pCoordinator {
        val existing = _coordinator.value
        if (existing != null) {
            appScope.launch {
                existing.start()
                existing.updatePowerState(_backgroundMode.value, isInForeground)
            }
            if (shouldKeepDaemonRunning()) {
                startDaemonService()
            }
            return existing
        }

        val lan = LanNsdTransport(this, localPeerId)
        val wifiDirect = WifiDirectTransport(this)
        val relay = DecentralizedRelayTransport(
            localPeerId = localPeerId,
            relayUrlsProvider = { repository.getEnabledRelayUrls() },
            groupIdsProvider = { repository.getGroups().map { it.groupId } },
            context = this
        )
        val coord = P2pCoordinator(
            repository = repository,
            lanTransport = lan,
            wifiDirectTransport = wifiDirect,
            relayTransport = relay,
            mediaDir = File(filesDir, "media")
        )
        _coordinator.value = coord

        val webrtcController = MeshCallController(
            context = this,
            repository = repository,
            coordinator = coord,
            onIncomingCallNotification = { state ->
                callNotificationManager.showIncomingCall(state)
            },
            onDismissIncomingNotification = {
                callNotificationManager.dismissIncomingCall()
            }
        )
        _callController.value = webrtcController

        appScope.launch {
            coord.updatePowerState(_backgroundMode.value, isInForeground)
            coord.start()
        }
        if (shouldKeepDaemonRunning()) {
            startDaemonService()
        }
        return coord
    }

    fun startDaemonService() {
        updateDaemonMode(P2pDaemonService.ACTION_IDLE)
    }

    fun stopDaemonService() {
        try {
            stopService(Intent(this, P2pDaemonService::class.java))
        } catch (_: Exception) {
        }
    }

    fun updateDaemonMode(action: String) {
        if (action == P2pDaemonService.ACTION_IDLE && !shouldKeepDaemonRunning()) {
            stopDaemonService()
            if (!isInForeground) {
                appScope.launch { applyCurrentPowerState() }
            }
            return
        }
        val intent = Intent(this, P2pDaemonService::class.java).apply {
            this.action = action
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (_: Exception) {
        }
    }

    private fun isCallInProgress(): Boolean {
        val status = _callController.value?.callState?.value?.status ?: CallSessionStatus.IDLE
        return status == CallSessionStatus.ACTIVE ||
            status == CallSessionStatus.OUTGOING_RINGING ||
            status == CallSessionStatus.INCOMING_RINGING
    }

    private fun shouldKeepDaemonRunning(): Boolean {
        if (isCallInProgress()) return true
        return _backgroundMode.value != BackgroundMode.BATTERY_SAVER
    }

    private suspend fun applyCurrentPowerState() {
        val mode = _backgroundMode.value
        val foreground = isInForeground
        val coord = _coordinator.value

        if (!foreground && mode == BackgroundMode.BATTERY_SAVER && !isCallInProgress()) {
            coord?.stop()
            stopDaemonService()
            return
        }

        val identity = repository.getIdentity()
        if (identity != null) {
            val activeCoord = ensureP2pStarted(identity.peerId)
            activeCoord.updatePowerState(mode, foreground)
            if (shouldKeepDaemonRunning()) {
                startDaemonService()
            } else {
                stopDaemonService()
            }
        }
    }

    private fun registerForegroundTracker() {
        registerActivityLifecycleCallbacks(
            object : ActivityLifecycleCallbacks {
                override fun onActivityStarted(activity: Activity) {
                    val count = startedActivities.incrementAndGet()
                    if (count == 1) {
                        backgroundTransitionJob?.cancel()
                        backgroundTransitionJob = null
                        if (!isInForeground) {
                            isInForeground = true
                            appScope.launch { applyCurrentPowerState() }
                        }
                    }
                }

                override fun onActivityStopped(activity: Activity) {
                    val count = startedActivities.decrementAndGet().coerceAtLeast(0)
                    if (count == 0) {
                        // Debounce background transition so brief app switches don't churn sockets
                        backgroundTransitionJob?.cancel()
                        backgroundTransitionJob = appScope.launch {
                            delay(BACKGROUND_DEBOUNCE_MS)
                            if (startedActivities.get() == 0) {
                                isInForeground = false
                                applyCurrentPowerState()
                            }
                        }
                    }
                }

                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
                override fun onActivityResumed(activity: Activity) {}
                override fun onActivityPaused(activity: Activity) {}
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
                override fun onActivityDestroyed(activity: Activity) {}
            }
        )
    }

    companion object {
        private const val POWER_PREFS_NAME = "familylink_power_prefs"
        private const val KEY_BACKGROUND_MODE = "background_mode"
        private const val BACKGROUND_DEBOUNCE_MS = 30_000L
    }
}

