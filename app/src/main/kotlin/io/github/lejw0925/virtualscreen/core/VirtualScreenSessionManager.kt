package io.github.lejw0925.virtualscreen.core

import android.content.Context
import android.content.Intent
import android.content.ComponentName
import android.content.pm.PackageManager
import android.graphics.Bitmap
import io.github.lejw0925.virtualscreen.backend.*
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class SessionStatus { STOPPED, STARTING, RUNNING, ERROR }
enum class PreviewStatus { HIDDEN, REQUESTED, VISIBLE, UNAVAILABLE }

/** One card in the phone-side screen manager. [id] is also the MCP `screen_id`. */
data class ScreenSummary(
    val id: String,
    val displayId: Int,
    val config: VirtualScreenConfig,
    val status: SessionStatus = SessionStatus.RUNNING,
    val label: String? = null,
    val packageName: String? = null,
    val frame: Bitmap? = null,
    val frameRotation: Int = 0,
    val previewStatus: PreviewStatus = PreviewStatus.HIDDEN,
    val errorCode: String? = null,
    val createdAt: Long = 0,
)

data class SessionState(
    val backend: BackendKind = BackendKind.ROOT,
    val capabilities: BackendCapabilities = BackendCapabilities(),
    val status: SessionStatus = SessionStatus.STOPPED,
    val sessionId: String? = null,
    val displayId: Int? = null,
    val config: VirtualScreenConfig = VirtualScreenConfig(),
    val lease: Lease? = null,
    val observationId: String? = null,
    val observationGeneration: Long = 0,
    val frame: Bitmap? = null,
    val frameRotation: Int = 0,
    val errorCode: String? = null,
    val detail: String? = null,
    val previewStatus: PreviewStatus = PreviewStatus.HIDDEN,
    val toolProbe: McpToolProbeReport? = null,
    /** All live displays, oldest first. The active one is mirrored by the fields above. */
    val screens: List<ScreenSummary> = emptyList(),
    val activeScreenId: String? = null,
)

/** Serializes backend calls; a takeover fences work already in flight on every screen. */
class VirtualScreenSessionManager(
    private val context: Context,
    root: VirtualScreenBackend = RootBackend(context.applicationContext),
    shizuku: VirtualScreenBackend = ShizukuBackend(context.applicationContext),
    private val leases: ControlLeaseManager = ControlLeaseManager(),
    private val configuredDisplay: (() -> VirtualScreenConfig)? = null,
    val restartApprovals: AppRestartApprovalManager = AppRestartApprovalManager(),
    private val log: ActivityLogger = ActivityLogger.NONE,
    private val autoApproveRestart: () -> Boolean = { false },
    /** Creates extra privileged backends once the first screen of a kind is in use. */
    private val backendFactory: (BackendKind) -> VirtualScreenBackend = { kind ->
        when (kind) {
            BackendKind.ROOT -> RootBackend(context.applicationContext)
            BackendKind.SHIZUKU -> ShizukuBackend(context.applicationContext)
        }
    },
) {
    companion object {
        const val PHONE_CLIENT = "phone"
        const val PROBE_CLIENT_PREFIX = "backend-probe-"
        /** Hard ceiling; a hotfix can lower or raise it within the same bounded range. */
        const val DEFAULT_MAX_SCREENS = 4
        const val HARD_MAX_SCREENS = 8
    }

    internal val accessibilityActivation = AccessibilityActivation(
        isConnected = { ScreenAccessibilityService.current != null },
        awaitConnection = { withTimeoutOrNull(3_000) { ScreenAccessibilityService.connected.first { it } } == true },
        log = log,
    )
    private val mutex = Mutex()
    private val launchMutex = Mutex()
    private val stateLock = Any()
    private val epoch = AtomicLong()
    private val backends = mapOf(BackendKind.ROOT to root, BackendKind.SHIZUKU to shizuku)
    private val mutableState = MutableStateFlow(SessionState())
    val state: StateFlow<SessionState> = mutableState.asStateFlow()
    private val screens = LinkedHashMap<String, ScreenSlot>()
    @Volatile private var activeScreenId: String? = null
    private val phoneGestures = mutableMapOf<String, Int>()
    private val phoneViewers = mutableSetOf<String>()
    val phoneViewerActive: Boolean get() = synchronized(this) { phoneViewers.isNotEmpty() }

    private class ScreenSlot(
        val id: String,
        val backend: VirtualScreenBackend,
        var handle: VirtualScreenHandle,
        var config: VirtualScreenConfig,
        val label: String?,
        val createdAt: Long = System.currentTimeMillis(),
    ) {
        var status: SessionStatus = SessionStatus.RUNNING
        var frame: Bitmap? = null
        var frameRotation: Int = 0
        var previewStatus: PreviewStatus = PreviewStatus.HIDDEN
        var errorCode: String? = null
        var detail: String? = null
        var observationId: String? = null
        var latest: ScreenObservation? = null
        var latestNodes: NodeSnapshot? = null
        var packageName: String? = null

        fun summary() = ScreenSummary(id, handle.displayId, config, status, label, packageName,
            frame, frameRotation, previewStatus, errorCode, createdAt)
    }

    private fun update(block: (SessionState) -> SessionState) = synchronized(stateLock) {
        val before = mutableState.value
        val after = block(before)
        applyLocked(before, after)
    }

    private fun applyLocked(before: SessionState, after: SessionState) {
        mutableState.value = after
        if (before.backend != after.backend || before.capabilities != after.capabilities) {
            val caps = after.capabilities
            log.runtime("backend_capabilities", "changed", "backend=${after.backend}; display=${caps.displayCreation}; capture=${caps.frameCapture}; input=${caps.inputInjection}; nodes=${caps.accessibilityNodes}")
        }
        if (before.status != after.status || before.displayId != after.displayId) {
            log.runtime("virtual_display", after.status.name.lowercase(),
                "backend=${after.backend}; display=${after.displayId}; screens=${after.screens.size}; size=${after.config.width}x${after.config.height}@${after.config.density}")
        }
        if (before.previewStatus != after.previewStatus) log.runtime("preview", after.previewStatus.name.lowercase())
        if (after.errorCode != null && before.errorCode != after.errorCode) log.runtime("screen_error", "error", after.errorCode)
    }

    private fun publishStateLocked() {
        val before = mutableState.value
        val active = activeScreenId?.let { screens[it] }
        val after = before.copy(
            status = active?.status ?: SessionStatus.STOPPED,
            sessionId = active?.id,
            displayId = active?.handle?.displayId,
            config = active?.config ?: before.config,
            observationId = active?.observationId,
            observationGeneration = epoch.get(),
            frame = active?.frame,
            frameRotation = active?.frameRotation ?: 0,
            previewStatus = active?.previewStatus ?: PreviewStatus.HIDDEN,
            errorCode = active?.errorCode,
            detail = active?.detail,
            screens = screens.values.map { it.summary() },
            activeScreenId = active?.id,
        )
        applyLocked(before, after)
    }

    private fun publishState() = synchronized(stateLock) { publishStateLocked() }

    private fun activeLocked(): ScreenSlot? = activeScreenId?.let { screens[it] }
    private fun activeSlot(): ScreenSlot? = synchronized(stateLock) { activeLocked() }

    private fun requireSlot(screenId: String? = null): ScreenSlot = synchronized(stateLock) {
        (screenId?.takeIf { it.isNotBlank() }?.let { screens[it] } ?: activeLocked())
            ?: error("NO_VIRTUAL_SCREEN")
    }

    private fun touchActive(slot: ScreenSlot) {
        synchronized(stateLock) {
            activeScreenId = slot.id
            publishStateLocked()
        }
    }

    private fun backendSlot(kind: BackendKind): VirtualScreenBackend = synchronized(stateLock) {
        screens.values.firstOrNull { it.backend.kind == kind }?.backend ?: backends.getValue(kind)
    }

    private fun obtainBackend(kind: BackendKind): VirtualScreenBackend = synchronized(stateLock) {
        // Reuse the constructor-provided backend until it is hosting a screen.
        val configured = backends.getValue(kind)
        if (screens.values.none { it.backend === configured }) configured else backendFactory(kind)
    }

    val defaultDisplayConfig get() = configuredDisplay?.invoke() ?: state.value.config
    val systemLanguage get() = io.github.lejw0925.virtualscreen.ui.systemLanguage(context)

    /** Live mirror for one screen; [screenId] defaults to the phone's active card. */
    fun liveChannel(screenId: String? = null): LiveDisplayChannel? = synchronized(stateLock) {
        (screenId?.takeIf { it.isNotBlank() }?.let { screens[it] } ?: activeLocked())?.backend?.liveChannel
    }

    @Synchronized private fun fence() {
        epoch.incrementAndGet()
        restartApprovals.cancelAll()
        val snapshot = synchronized(stateLock) {
            screens.values.onEach { it.latest = null; it.latestNodes = null; it.observationId = null }
        }
        snapshot.forEach { runCatching { it.backend.cancelActive() } }
        publishState()
    }

    suspend fun initializeBackend(kind: BackendKind) = mutex.withLock {
        if (screens.isEmpty() && state.value.status == SessionStatus.STOPPED) {
            update { it.copy(backend = kind, toolProbe = it.toolProbe.takeIf { _ -> it.backend == kind }) }
            val caps = backendSlot(kind).probe()
            updateAuthorization(caps)
        }
    }

    suspend fun selectBackend(kind: BackendKind): BackendCapabilities = mutex.withLock {
        if (state.value.backend != kind) {
            fence(); closeAllInternal()
            update { it.copy(backend = kind, toolProbe = null) }
        }
        val caps = backendSlot(kind).probe()
        updateAuthorization(caps)
        update { it.copy(errorCode = null) }
        caps
    }

    suspend fun refreshCapabilities(): BackendCapabilities = mutex.withLock {
        val caps = backendSlot(state.value.backend).probe()
        update { it.copy(capabilities = if (screens.isNotEmpty()) it.capabilities.copy(accessibilityNodes = caps.accessibilityNodes) else caps, detail = caps.details) }
        state.value.capabilities
    }

    fun applyToolProbe(report: McpToolProbeReport) {
        update { it.copy(capabilities = report.capabilities, detail = report.capabilities.details, toolProbe = report) }
    }

    fun clearInactiveDisplayError() {
        update { current ->
            if (screens.isEmpty() && current.errorCode in setOf("NO_VIRTUAL_SCREEN", "DISPLAY_GONE"))
                current.copy(status = SessionStatus.STOPPED, errorCode = null)
            else current
        }
    }

    private fun updateAuthorization(caps: BackendCapabilities) {
        update { current ->
            val report = current.toolProbe.takeIf { caps.displayCreation != CapabilityStatus.REQUIRES_AUTHORIZATION }
            current.copy(capabilities = report?.capabilities ?: caps, detail = report?.capabilities?.details ?: caps.details, toolProbe = report)
        }
    }

    suspend fun requestAuthorization(): BackendCapabilities {
        log.runtime("backend_permission", "requested", "backend=${state.value.backend}")
        try {
            when (val selected = backendSlot(state.value.backend)) {
                is RootBackend -> check(selected.requestPermission()) { "ROOT_PERMISSION_DENIED" }
                is ShizukuBackend -> selected.requestPermission()
            }
            return ensureAccessibility().also {
                log.runtime("backend_permission", if (it.usable) "granted" else "pending", "backend=${state.value.backend}")
            }
        } catch (failure: Exception) {
            if (failure !is CancellationException && ScreenAccessibilityService.current == null) accessibilityActivation.reportFailure()
            log.failure("backend_permission", failure)
            throw failure
        }
    }

    suspend fun ensureAccessibility(): BackendCapabilities = mutex.withLock {
        val selected = backendSlot(state.value.backend)
        var caps = selected.probe()
        if (selected is RootBackend || selected is ShizukuBackend) {
            accessibilityActivation.ensure(state.value.backend, caps.displayCreation != CapabilityStatus.REQUIRES_AUTHORIZATION) { rebind ->
                when (selected) {
                    is RootBackend -> selected.enableAccessibility(rebind)
                    is ShizukuBackend -> selected.enableAccessibility(rebind)
                }
            }
            caps = selected.probe()
        }
        updateAuthorization(caps)
        caps
    }

    @Synchronized fun leaseStatus(): Lease? {
        retainPhoneViewerLease()
        val current = leases.snapshot()
        if (current?.generation != state.value.lease?.generation) fence()
        update { it.copy(lease = current) }
        return current
    }

    /** Publishes remote lease expiry even when the client stops making requests. */
    suspend fun monitorLeaseExpiry() {
        state.map { it.lease }.distinctUntilChanged().collectLatest { held ->
            if (held == null || held.owner == PHONE_CLIENT) return@collectLatest
            while (true) {
                val remaining = leases.remainingMillis(held.owner, held.token) ?: break
                delay(remaining.coerceAtLeast(1))
            }
            leaseStatus()
        }
    }

    @Synchronized fun acquireLease(clientId: String): LeaseDecision {
        retainPhoneViewerLease()
        val result = leases.acquire(clientId)
        if (result is LeaseDecision.Granted) {
            if (state.value.lease?.generation != result.lease.generation) fence()
            update { it.copy(lease = result.lease) }
        }
        return result
    }

    @Synchronized internal fun touchLease(clientId: String, token: String): LeaseDecision = leases.touch(clientId, token).also {
        if (it is LeaseDecision.Granted) update { s -> s.copy(lease = it.lease) }
    }

    @Synchronized fun releaseLease(clientId: String, token: String): LeaseDecision = leases.release(clientId, token).also {
        if (it is LeaseDecision.Granted) { fence(); update { s -> s.copy(lease = null) } }
    }

    @Synchronized fun beginPhoneGesture(): Lease {
        val held = leases.snapshot()
        val lease = if (held?.owner == PHONE_CLIENT) {
            (touchLease(held.owner, held.token) as? LeaseDecision.Granted)?.lease ?: phoneTakeover()
        } else phoneTakeover()
        phoneGestures[lease.token] = phoneGestures.getOrDefault(lease.token, 0) + 1
        return lease
    }

    @Synchronized fun finishPhoneControl(token: String) {
        val count = phoneGestures[token] ?: 0
        if (count > 1) phoneGestures[token] = count - 1 else phoneGestures.remove(token)
        if (phoneViewers.isNotEmpty() || phoneGestures.containsKey(token)) return
        leases.snapshot()?.takeIf { it.owner == PHONE_CLIENT && it.token == token }?.let { releaseLease(it.owner, it.token) }
    }

    /** Keeps the phone lease for the duration of a full-screen local viewer. */
    @Synchronized fun beginPhoneSession(viewer: String): Lease {
        phoneViewers.add(viewer)
        val current = leases.snapshot()
        if (current?.owner == PHONE_CLIENT) {
            update { it.copy(lease = current) }
            return current
        }
        return phoneTakeover()
    }

    /** Releases only the phone-owned lease when the viewer returns to PiP/background. */
    @Synchronized fun endPhoneSession(viewer: String, retainControl: Boolean = false) {
        if (!phoneViewers.remove(viewer) || phoneViewers.isNotEmpty()) return
        if (retainControl || phoneGestures.isNotEmpty()) return
        leases.snapshot()?.takeIf { it.owner == PHONE_CLIENT }?.let { releaseLease(it.owner, it.token) }
    }

    private fun retainPhoneViewerLease() {
        if (phoneViewers.isEmpty()) return
        val current = leases.snapshot()
        if (current?.owner == PHONE_CLIENT) leases.touch(current.owner, current.token)
        else phoneTakeover()
    }

    fun allowRemoteControl() {
        leases.snapshot()?.takeIf { it.owner == PHONE_CLIENT }?.let { finishPhoneControl(it.token) }
    }

    fun disconnectClient(clientId: String) {
        restartApprovals.forgetClient(clientId)
        leases.snapshot()?.takeIf { it.owner == clientId }?.let { releaseLease(clientId, it.token) }
    }

    @Synchronized fun phoneTakeover(): Lease {
        phoneGestures.clear()
        val lease = leases.takeover(PHONE_CLIENT)
        fence(); update { it.copy(lease = lease) }
        return lease
    }

    /** Approval is valid only for the controller shown in that notification. */
    @Synchronized fun approveControl(clientId: String, expectedGeneration: Long, releasePhoneViewer: Boolean = false): LeaseDecision {
        val held = leases.snapshot()
        if (held?.generation != expectedGeneration) return LeaseDecision.Rejected("CONTROL_CHANGED", held?.owner)
        if (phoneGestures.isNotEmpty()) return LeaseDecision.Rejected("PHONE_GESTURE_ACTIVE", held.owner)
        if (phoneViewers.isNotEmpty() && !releasePhoneViewer) return LeaseDecision.Rejected("PHONE_VIEWER_ACTIVE", held.owner)
        if (releasePhoneViewer) phoneViewers.clear()
        val lease = leases.takeover(clientId)
        fence(); update { it.copy(lease = lease) }
        return LeaseDecision.Granted(lease)
    }

    fun cancelActive(owner: String? = null) {
        if (owner == null || leases.snapshot()?.owner == owner) fence()
    }

    private fun requireLease(owner: String, token: String) {
        check(touchLease(owner, token) is LeaseDecision.Granted) { "LEASE_REQUIRED" }
    }

    private fun requireObservation(slot: ScreenSlot, id: String?) {
        synchronized(stateLock) {
            check(id != null && slot.latest?.id == id && slot.latest?.generation == epoch.get()) { "STALE_OBSERVATION" }
        }
    }

    private fun verify(owner: String, token: String, expected: Long) {
        check(epoch.get() == expected && leases.check(owner, token)) { "CONTROL_CHANGED" }
    }

    /** Creates an additional display. Existing screens keep running and are not reconfigured. */
    suspend fun create(owner: String, token: String, config: VirtualScreenConfig = defaultDisplayConfig, label: String? = null): OperationEnvelope = mutex.withLock {
        requireLease(owner, token)
        val limit = RuntimePolicies.maxScreens.coerceIn(1, HARD_MAX_SCREENS)
        if (screens.size >= limit) return@withLock OperationEnvelope.failure(
            "SCREEN_LIMIT_REACHED", values = mapOf("screen_limit" to limit, "screen_count" to screens.size))
        val expected = epoch.get()
        val selected = backendSlot(state.value.backend)
        val backend = obtainBackend(state.value.backend)
        val starting = screens.isEmpty()
        if (starting) update { it.copy(status = SessionStatus.STARTING, config = config, errorCode = null) }
        try {
            val created = backend.create(config).getOrThrow()
            try {
                verify(owner, token, expected)
            } catch (failure: Exception) {
                withContext(NonCancellable) { runCatching { backend.close(created) } }
                throw failure
            }
            val sid = UUID.randomUUID().toString()
            val slot = ScreenSlot(sid, backend, created, config, label?.trim()?.take(80)?.takeIf { it.isNotBlank() })
            synchronized(stateLock) {
                screens[sid] = slot
                activeScreenId = sid
                publishStateLocked()
            }
            update {
                it.copy(capabilities = it.capabilities.copy(
                    displayCreation = CapabilityStatus.AVAILABLE,
                    frameCapture = CapabilityStatus.UNKNOWN,
                    inputInjection = CapabilityStatus.UNKNOWN,
                    screenOff = if (config.allowScreenOff) CapabilityStatus.UNKNOWN else CapabilityStatus.UNAVAILABLE,
                ))
            }
            log.runtime("virtual_display", "created", "screen=$sid; display=${created.displayId}; count=${screens.size}; backend=${selected.kind.wireName}")
            OperationEnvelope(true, sessionId = sid, values = mapOf(
                "screen_id" to sid, "display_id" to created.displayId, "generation" to epoch.get(),
                "screens" to summaries(), "screen_limit" to limit,
            ))
        } catch (failure: CancellationException) {
            if (starting) withContext(NonCancellable) { closeAllInternal() }
            throw failure
        } catch (failure: Exception) {
            log.failure("display_create", failure)
            update {
                if (screens.isEmpty()) it.copy(status = SessionStatus.ERROR, errorCode = failure.code(), detail = failure.message)
                else it.copy(errorCode = failure.code(), detail = failure.message)
            }
            OperationEnvelope.failure(failure.code())
        }
    }

    /** Rebuilds one screen without touching the others. */
    suspend fun configure(owner: String, token: String, config: VirtualScreenConfig, screenId: String? = null): OperationEnvelope {
        val target = requireSlot(screenId)
        val oldLabel = target.label
        val closed = close(owner, token, target.id)
        if (!closed.ok) return closed
        return create(owner, token, config, oldLabel)
    }

    /** Closes one screen; its privileged process and hosted apps are stopped by the backend. */
    suspend fun close(owner: String, token: String, screenId: String? = null): OperationEnvelope = mutex.withLock {
        requireLease(owner, token)
        val target = synchronized(stateLock) {
            screenId?.takeIf { it.isNotBlank() }?.let { screens[it] } ?: if (screenId == null) activeLocked() else null
        }
        if (target == null) {
            if (screenId != null) return@withLock OperationEnvelope.failure("NO_VIRTUAL_SCREEN")
            // Legacy behavior: closing an already-empty manager clears a stale creation error.
            fence()
            update { it.copy(status = SessionStatus.STOPPED, errorCode = null, detail = null) }
            return@withLock OperationEnvelope.success("closed" to false, "remaining" to 0, "screens" to emptyList<Any>())
        }
        fence()
        closeSlot(target)
        OperationEnvelope.success("screen_id" to target.id, "closed" to true, "remaining" to screens.size, "screens" to summaries())
    }

    suspend fun closeAll(owner: String, token: String): OperationEnvelope = mutex.withLock {
        requireLease(owner, token)
        val count = screens.size
        fence()
        closeAllInternal()
        OperationEnvelope.success("closed" to true, "closed_count" to count, "remaining" to 0, "screens" to emptyList<Any>())
    }

    suspend fun shutdown() = mutex.withLock {
        fence(); closeAllInternal(); leases.clear(); update { it.copy(lease = null) }
    }

    /** A stale notification must never close a newer virtual display. */
    suspend fun closeFromPhone(sessionId: String) = mutex.withLock {
        val target = synchronized(stateLock) { screens[sessionId] } ?: return@withLock
        fence(); closeSlot(target)
        leases.clear(); update { it.copy(lease = null) }
    }

    suspend fun closeAllFromPhone(): Int = mutex.withLock {
        val count = screens.size
        fence(); closeAllInternal()
        leases.clear(); update { it.copy(lease = null) }
        count
    }

    private suspend fun closeSlot(slot: ScreenSlot) {
        runCatching { slot.backend.close(slot.handle) }.onFailure { log.failure("display_close", it) }
        synchronized(stateLock) {
            screens.remove(slot.id)
            if (activeScreenId == slot.id) activeScreenId = screens.keys.lastOrNull()
            publishStateLocked()
        }
        log.runtime("virtual_display", "closed", "screen=${slot.id}; display=${slot.handle.displayId}; remaining=${screens.size}")
    }

    private suspend fun closeAllInternal() {
        val snapshot = synchronized(stateLock) { screens.values.toList() }
        snapshot.forEach { slot -> runCatching { slot.backend.close(slot.handle) }.onFailure { log.failure("display_close", it) } }
        synchronized(stateLock) {
            screens.clear(); activeScreenId = null
            epoch.incrementAndGet()
            restartApprovals.cancelAll()
            publishStateLocked()
        }
    }

    suspend fun launch(owner: String, token: String, component: String, uri: String? = null, purpose: String = "", clientName: String = "", screenId: String? = null): OperationEnvelope {
        requireLease(owner, token)
        if (!launchMutex.tryLock()) return OperationEnvelope.failure("APP_LAUNCH_BUSY", state.value.sessionId)
        var ticket: AppRestartApprovalManager.Ticket? = null
        var autoApproved = false
        try {
            var expected = 0L
            var target: ScreenSlot? = null
            val initial = mutex.withLock {
                requireLease(owner, token)
                expected = epoch.get()
                target = requireSlot(screenId)
                val result = target!!.backend.launch(target!!.handle, component, uri)
                verify(owner, token, expected)
                invalidateObservation(target!!)
                target!!.packageName = component.substringBefore('/').takeIf { it.isNotBlank() }
                publishState()
                if (result.code == "APP_RESTART_CONFIRMATION_REQUIRED") {
                    if (autoApproveRestart()) {
                        autoApproved = true
                        log.runtime("app_restart", "auto_approved", component)
                    } else {
                        val appName = runCatching {
                            val activity = context.packageManager.getActivityInfo(ComponentName.unflattenFromString(component)!!, 0)
                            activity.loadLabel(context.packageManager).toString()
                        }.getOrDefault(component.substringBefore('/'))
                        synchronized(this@VirtualScreenSessionManager) {
                            verify(owner, token, expected)
                            ticket = restartApprovals.request(owner,
                                clientName.ifBlank { context.getString(io.github.lejw0925.virtualscreen.R.string.app_name) }, appName,
                                purpose.ifBlank { context.getString(io.github.lejw0925.virtualscreen.R.string.app_restart_purpose, appName) })
                        }
                    }
                }
                result.toEnvelope(target!!.id)
            }
            val pending = ticket
            if (pending == null && !autoApproved) return initial
            val decision = if (pending != null) restartApprovals.await(pending) else "APPROVED"
            if (decision != "APPROVED") return OperationEnvelope.failure(decision, target?.id, "requires_observation" to true)
            return mutex.withLock {
                verify(owner, token, expected)
                val slot = target ?: error("STALE_VIRTUAL_SCREEN")
                check(synchronized(stateLock) { screens[slot.id] === slot }) { "STALE_VIRTUAL_SCREEN" }
                requireLease(owner, token)
                val result = slot.backend.launch(slot.handle, component, uri, restartApproved = true)
                verify(owner, token, expected)
                invalidateObservation(slot)
                slot.packageName = component.substringBefore('/').takeIf { it.isNotBlank() }
                publishState()
                result.toEnvelope(slot.id)
            }
        } finally {
            ticket?.let(restartApprovals::cancel)
            launchMutex.unlock()
        }
    }

    suspend fun observe(owner: String, token: String, captureFrame: Boolean = true, screenId: String? = null): Result<OperationEnvelope> = safeResult {
        mutex.withLock {
            requireLease(owner, token)
            val target = requireSlot(screenId)
            val expected = epoch.get()
            val observed = (if (captureFrame) target.backend.observe(target.handle) else target.backend.inspect(target.handle)).getOrElse { failure ->
                if (failure.code() == "NO_RUNNING_APP") invalidateObservation(target)
                throw failure
            }
            verify(owner, token, expected)
            val fenced = observed.copy(id = UUID.randomUUID().toString(), sessionId = target.id, generation = expected)
            synchronized(stateLock) {
                target.latest = fenced; target.latestNodes = null; target.observationId = fenced.id
                target.frame = fenced.frame ?: target.frame
                target.frameRotation = fenced.rotation
                target.errorCode = null
                publishStateLocked()
            }
            update {
                it.copy(capabilities = it.capabilities.copy(
                    frameCapture = if (captureFrame) CapabilityStatus.AVAILABLE else it.capabilities.frameCapture,
                    screenOff = if (observed.deviceInteractive == false) CapabilityStatus.AVAILABLE else it.capabilities.screenOff,
                ))
            }
            OperationEnvelope(true, sessionId = target.id, values = mapOf(
                "screen_id" to target.id, "display_id" to target.handle.displayId,
                "observation_id" to fenced.id, "generation" to expected,
                "width" to fenced.width, "height" to fenced.height, "rotation" to fenced.rotation,
                "frame" to fenced.frame, "mime_type" to fenced.mimeType, "fingerprint" to fenced.frameFingerprint,
            ))
        }
    }

    /** Captures one frame for the phone-side thumbnail without consuming an MCP observation. */
    suspend fun preview(screenId: String? = null) = mutex.withLock {
        val target = synchronized(stateLock) { screenId?.takeIf { it.isNotBlank() }?.let { screens[it] } ?: activeLocked() } ?: return@withLock
        val result = target.backend.observe(target.handle)
        result.onSuccess { frame ->
            synchronized(stateLock) {
                target.latest?.let { if (it.width != frame.width || it.height != frame.height || it.rotation != frame.rotation) {
                    target.latest = null; target.latestNodes = null; target.observationId = null
                } }
                target.frame = frame.frame
                target.frameRotation = frame.rotation
                target.errorCode = null
                publishStateLocked()
            }
        }.onFailure { failure ->
            if (failure.code() in setOf("APP_MOVED_TO_PHONE", "NO_RUNNING_APP")) {
                synchronized(stateLock) {
                    target.latest = null; target.latestNodes = null; target.observationId = null
                    target.frame = null
                    target.errorCode = failure.code()
                    publishStateLocked()
                }
            }
        }
    }

    suspend fun showRemotePreview(screenId: String? = null): BackendResult = mutex.withLock {
        val controller = leaseStatus()
        if (phoneViewerActive || controller == null || controller.owner == PHONE_CLIENT || controller.owner.startsWith(PROBE_CLIENT_PREFIX)) {
            return@withLock BackendResult.success("preview_requested" to false)
        }
        val target = requireSlot(screenId)
        val result = target.backend.showPreview(target.handle)
        synchronized(stateLock) {
            target.previewStatus = if (!result.ok) PreviewStatus.UNAVAILABLE else if (target.previewStatus == PreviewStatus.VISIBLE) PreviewStatus.VISIBLE else PreviewStatus.REQUESTED
            publishStateLocked()
        }
        result
    }

    fun previewVisibility(visible: Boolean, screenId: String? = null) {
        synchronized(stateLock) {
            val target = screenId?.takeIf { it.isNotBlank() }?.let { screens[it] } ?: activeLocked() ?: return
            target.previewStatus = if (visible) PreviewStatus.VISIBLE else PreviewStatus.HIDDEN
            publishStateLocked()
        }
    }

    suspend fun nodes(owner: String, token: String, observationId: String, screenId: String? = null): Result<NodeSnapshot> = safeResult {
        mutex.withLock {
            requireLease(owner, token)
            val target = requireSlot(screenId)
            requireObservation(target, observationId)
            synchronized(stateLock) { target.latestNodes?.takeIf { it.observationId == observationId } }?.let { return@withLock it }
            val expected = epoch.get()
            val nodes = target.backend.nodes(target.handle, observationId).getOrThrow()
            verify(owner, token, expected)
            synchronized(stateLock) {
                target.latestNodes = nodes
                nodes.packageName?.let { target.packageName = it }
                publishStateLocked()
            }
            update { it.copy(capabilities = it.capabilities.copy(accessibilityNodes = CapabilityStatus.AVAILABLE)) }
            nodes
        }
    }

    suspend fun operate(owner: String, token: String, observationId: String?, operation: BackendOperation, screenId: String? = null): OperationEnvelope = mutex.withLock {
        requireLease(owner, token)
        val target = requireSlot(screenId)
        requireObservation(target, observationId)
        val expected = epoch.get()
        try {
            val result = target.backend.operate(target.handle, operation)
            verify(owner, token, expected)
            update { it.copy(capabilities = it.capabilities.copy(inputInjection = if (result.ok) CapabilityStatus.AVAILABLE else it.capabilities.inputInjection)) }
            invalidateObservation(target)
            result.toEnvelope(target.id)
        } catch (cancelled: CancellationException) {
            target.backend.cancelActive(); invalidateObservation(target); throw cancelled
        }
    }

    private fun invalidateObservation(slot: ScreenSlot) {
        synchronized(stateLock) {
            slot.latest = null; slot.latestNodes = null; slot.observationId = null
            publishStateLocked()
        }
    }

    suspend fun healthCheck() = mutex.withLock {
        leaseStatus()
        val snapshot = synchronized(stateLock) { screens.values.toList() }
        val dead = snapshot.filter { slot -> runCatching { slot.backend.checkAlive(slot.handle) }.getOrDefault(false) == false }
        dead.forEach { closeSlot(it) }
        if (dead.isNotEmpty() && screens.isEmpty()) {
            update { it.copy(status = SessionStatus.ERROR, errorCode = "BACKEND_PERMISSION_OR_DISPLAY_LOST", detail = "BACKEND_PERMISSION_OR_DISPLAY_LOST") }
        }
    }

    /** Phone-side focus switch; does not acquire or release the control lease. */
    fun selectScreen(screenId: String): OperationEnvelope = synchronized(stateLock) {
        val target = screens[screenId] ?: return OperationEnvelope.failure("NO_VIRTUAL_SCREEN")
        activeScreenId = target.id
        publishStateLocked()
        OperationEnvelope.success("screen_id" to target.id, "display_id" to target.handle.displayId, "screens" to summaries())
    }

    fun screenIdForDisplay(displayId: Int): String? = synchronized(stateLock) {
        screens.values.firstOrNull { it.handle.displayId == displayId }?.id
    }

    fun screenConfig(screenId: String? = null): VirtualScreenConfig = requireSlot(screenId).config

    fun summaries(): List<Map<String, Any?>> = synchronized(stateLock) {
        screens.values.map { slot ->
            mapOf(
                "screen_id" to slot.id, "display_id" to slot.handle.displayId,
                "label" to slot.label, "package" to slot.packageName,
                "status" to slot.status.name.lowercase(),
                "width" to slot.config.width, "height" to slot.config.height,
                "density" to slot.config.density, "rotation" to slot.config.rotation,
                "active" to (slot.id == activeScreenId),
                "preview" to slot.previewStatus.name.lowercase(),
                "error_code" to slot.errorCode,
                "created_at" to slot.createdAt,
            )
        }
    }

    fun discoverApplications(includeIcons: Boolean = false): List<DiscoveredApplication> {
        val pm = context.packageManager
        return pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), PackageManager.MATCH_ALL)
            .mapNotNull { info -> info.activityInfo?.let { ai -> DiscoveredApplication(ai.packageName, ComponentName(ai.packageName, ai.name).flattenToString(), info.loadLabel(pm).toString(), ai.exported, if (includeIcons) info.loadIcon(pm) else null) } }
            .distinctBy { it.component }.sortedBy { it.label.lowercase() }.take(500)
    }
}

data class OperationEnvelope(val ok: Boolean, val code: String? = null, val sessionId: String? = null, val values: Map<String, Any?> = emptyMap()) {
    companion object {
        fun success(vararg values: Pair<String, Any?>) = OperationEnvelope(true, values = values.toMap())
        fun failure(code: String, sessionId: String? = null, vararg values: Pair<String, Any?>) = OperationEnvelope(false, code, sessionId, values.toMap())
    }
}

private fun BackendResult.toEnvelope(sid: String?) = OperationEnvelope(ok, code, sid, values + (message?.let { mapOf("message" to it) } ?: emptyMap()))
fun Throwable.code(): String = (this as? BackendException)?.code ?: message?.takeIf { it.matches(Regex("[A-Z0-9_]+")) } ?: "BACKEND_OPERATION_FAILED"
private suspend fun <T> safeResult(block: suspend () -> T): Result<T> = try { Result.success(block()) } catch (c: CancellationException) { throw c } catch (e: Exception) { Result.failure(e) }
data class DiscoveredApplication(val packageName: String, val component: String, val label: String, val exported: Boolean, val icon: android.graphics.drawable.Drawable? = null)
