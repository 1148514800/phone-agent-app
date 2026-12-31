package com.paos.gateway

import com.paos.protocol.AapClient
import com.paos.protocol.AapConstants
import com.paos.protocol.CallerContext
import com.paos.protocol.TaskTrace
import com.paos.protocol.TraceStage
import com.paos.protocol.traceStage
import com.paos.transport.binder.BinderConnectionState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal class BoundRoute(
    val endpoint: DiscoveredEndpoint, val app: DiscoveredApp, val template: AapClient.ListTemplate? = null
) {
    val transport = endpoint.connectedTransport()
    var users = 0
    var observer: Job? = null
    @Volatile var retired: Boolean = false
}

/**
 * One slot per signed component. Inventory and publication are serialized, while Binder calls
 * happen outside both locks. Only a completed, live, uniquely owned route can be leased.
 */
internal class EndpointCatalog(
    private val discovery: EndpointDiscovery,
    private val owners: AppIdentityRegistryStore,
    private val caller: CallerContext
) {
    private class Slot(val endpoint: DiscoveredEndpoint) {
        val probe = Mutex()
        var attempts = 0
        var operation: Job? = null
        var claimedId = endpoint.expectedAppId
        var info = endpoint.snapshot(AppConnectionStatus.DISCONNECTED, "Not connected")
        var route: BoundRoute? = null
    }

    private val inventory = Mutex()
    @Volatile private var lastInventory: Any? = null
    private val registry = Mutex()
    private val pending = mutableSetOf<Slot>()
    private val slots = linkedMapOf<String, Slot>()
    private val routes = mutableMapOf<String, BoundRoute>()
    private val published = MutableStateFlow<List<DiscoveredApp>>(emptyList())
    private val rejected = MutableStateFlow<List<RejectedEndpoint>>(emptyList())
    private val connecting = MutableStateFlow<Set<String>>(emptySet())
    val apps = published.asStateFlow()
    val rejectedEndpoints = rejected.asStateFlow()
    val connectingAppIds = connecting.asStateFlow()

    // Leave room for an explicit target even when an unrelated full refresh is queued.
    private val fullWidth = Runtime.getRuntime().availableProcessors().coerceIn(1, 3)
    private val full = Semaphore(fullWidth)
    private val targeted = Semaphore(2)

    suspend fun prepare(ids: Set<String>?, timeoutMs: Long, force: Boolean = false): List<DiscoveredApp> {
        val budget = timeoutMs.coerceIn(1L, 60_000L)
        val scanBudget = maxOf(AapConstants.DEFAULT_TIMEOUT_MS, budget)
        val observed = lastInventory
        val selected = withTimeoutOrNull(2 * scanBudget) {
            refresh(force, ids, scanBudget, observed)
        } ?: throw IllegalStateException("Inventory queue timed out")
        val width = if (ids == null) fullWidth else 2
        val permits = if (ids == null) full else targeted
        val queueBudget = ((selected.size + width - 1) / width + 1) * budget * 2
        if (selected.isEmpty()) return apps.value
        suspend fun connect(entry: Pair<Slot, Int>) {
            val (slot, attempt) = entry
            withTimeoutOrNull(queueBudget) {
                if (ids == null) {
                    // A queued scan must not lock a slot needed by a foreground task.
                    permits.withPermit { slot.probe.withLock { probe(slot, attempt, budget) } }
                } else {
                    slot.probe.withLock { permits.withPermit { probe(slot, attempt, budget) } }
                }
            }
        }
        try {
            // A retiring slot cancels its probe, never the task that requested it.
            coroutineScope {
                val start = if (selected.size == 1) kotlinx.coroutines.CoroutineStart.UNDISPATCHED
                    else kotlinx.coroutines.CoroutineStart.DEFAULT
                for (entry in selected) launch(start = start) { connect(entry) }
            }
        } finally {
            // One conflict resolution and sort per batch, including on cancellation.
            withContext(NonCancellable) { registry.withLock { publish() } }
        }
        return current()
    }

    private suspend fun refresh(force: Boolean, ids: Set<String>?, budget: Long, observed: Any?): List<Pair<Slot, Int>> =
        inventory.withLock {
            // Share only an authenticated scan completed while this caller was waiting.
            // No TTL cache: a later request always sees a new installation snapshot.
            if (!force && lastInventory != null && lastInventory !== observed) {
                TaskTrace.current()?.record(TraceStage.INVENTORY_HIT, 0)
                return@withLock registry.withLock { selectCandidates(ids) }
            }
            lastInventory = null
            val result = try {
                withTimeoutOrNull(budget) { traceStage(TraceStage.INVENTORY) { discovery.discover() } }
                    ?: throw IllegalStateException("Application inventory timed out")
            } catch (failure: Throwable) {
                if (force || failure !is CancellationException) {
                    withContext(NonCancellable) { registry.withLock { clear() } }
                }
                throw failure
            }
            registry.withLock {
                val groups = result.trustedEndpoints.groupBy { it.endpointKey }
                val incoming = groups.filterValues { it.size == 1 }.mapValues { it.value.single() }
                rejected.value = result.rejectedEndpoints + groups.values.filter { it.size > 1 }.flatten().map {
                    RejectedEndpoint(it.packageName, it.serviceName, "Conflicting component identities")
                }
                val iter = slots.iterator()
                while (iter.hasNext()) {
                    val (key, slot) = iter.next()
                    val next = incoming[key]
                    if (force || next == null || !slot.endpoint.sameInstallation(next)) {
                        retire(slot)
                        iter.remove()
                    }
                }
                incoming.forEach { (key, endpoint) -> slots.getOrPut(key) { Slot(endpoint) } }
                selectCandidates(ids).also { lastInventory = Any() }
            }
        }

    private fun selectCandidates(ids: Set<String>?): List<Pair<Slot, Int>> {
        removeDeadRoutes()
        publish()
        if (ids != null && ids.isEmpty()) return emptyList()
        val trace = TaskTrace.current()
        val requested = mutableListOf<Pair<Slot, Int>>()
        val unknown = mutableListOf<Pair<Slot, Int>>()
        for (slot in slots.values) {
            val id = slot.claimedId
            if (ids != null && id != null && id !in ids) continue
            if (slot.route == null) {
                // Probe explicit targets first. Older peers still need an identity probe
                // and must participate in the same conflict resolution before returning.
                val queue = if (ids != null && id == null) unknown else requested
                queue += slot to slot.attempts
            } else if (id != null && routes[id] === slot.route) {
                trace?.record(TraceStage.CONNECTION_HIT, 0)
            }
        }
        requested.addAll(unknown)
        return requested
    }

    private suspend fun probe(slot: Slot, expectedAttempt: Int, budget: Long) {
        val endpoint = slot.endpoint
        registry.withLock {
            if (slots[endpoint.endpointKey] !== slot || slot.route != null || slot.attempts != expectedAttempt) return
            slot.operation = currentCoroutineContext().job
            TaskTrace.current()?.record(TraceStage.CONNECTION_MISS, 0)
            pending.add(slot)
            publishProgress()
        }
        var template: AapClient.ListTemplate? = null
        var verified: DiscoveredApp? = null
        try {
            verified = withTimeoutOrNull(2 * budget) { endpoint.verifyMetadata(caller, budget) { template = it } }
                ?: endpoint.snapshot(AppConnectionStatus.UNAVAILABLE, "Metadata timed out")
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            verified = endpoint.snapshot(AppConnectionStatus.UNAVAILABLE, "Metadata unavailable")
        } finally {
            withContext(NonCancellable) {
                registry.withLock {
                    if (slots[endpoint.endpointKey] !== slot) return@withLock
                    slot.operation = null
                    pending.remove(slot)
                    val app = verified
                    if (app == null) {
                        disconnect(slot)
                    } else {
                        slot.attempts++
                        val known = slot.claimedId
                        slot.info = if (known != null && app.supportedProtocolVersions.isNotEmpty() && known != app.appId) {
                            slot.info.copy(status = AppConnectionStatus.INVALID_MANIFEST, statusDetail = "appId changed", tools = emptyList())
                        } else if (known != null && app.supportedProtocolVersions.isEmpty()) {
                            // Keep only the established lookup key on failure, never the old manifest.
                            app.copy(appId = known, identity = app.identity.copy(appId = known), tools = emptyList())
                        } else app
                        if (slot.info.supportedProtocolVersions.isNotEmpty()) slot.claimedId = slot.info.appId
                        if (slot.info.status == AppConnectionStatus.CONNECTED) {
                            val route = BoundRoute(endpoint, app, template)
                            slot.route = route
                            watchDeath(route)
                        } else {
                            disconnect(slot)
                        }
                    }
                    publishProgress()
                }
            }
        }
    }

    private fun retire(slot: Slot) {
        slot.operation?.cancel()
        pending.remove(slot)
        disconnect(slot)
    }

    private fun watchDeath(route: BoundRoute) {
        val state = route.endpoint.connectionState ?: return
        route.observer = CoroutineScope(Dispatchers.Default).launch {
            state.first { it != BinderConnectionState.CONNECTED }
            registry.withLock {
                val slot = slots[route.endpoint.endpointKey] ?: return@withLock
                if (slot.route !== route) return@withLock
                disconnect(slot)
                publish()
            }
        }
    }

    private fun disconnect(slot: Slot) {
        slot.route?.retired = true
        slot.route?.observer?.cancel()
        slot.route = null
        runCatching { slot.endpoint.disconnect() }
        if (slot.info.status == AppConnectionStatus.CONNECTED) {
            slot.info = slot.info.copy(status = AppConnectionStatus.DISCONNECTED, statusDetail = "Not connected")
        }
    }

    private fun removeDeadRoutes(): Boolean {
        var removed = false
        for (slot in slots.values) {
            if (slot.route != null && !slot.endpoint.isConnected()) {
                disconnect(slot)
                removed = true
            }
        }
        return removed
    }

    private fun publishProgress() {
        connecting.value = pending.mapTo(mutableSetOf()) { it.info.appId }
    }

    /** Resolve conflicts over the entire installation inventory, including disconnected slots. */
    private fun publish() {
        routes.clear()
        val unclassified = slots.values.filter { it.claimedId == null && it.attempts == 0 }
        val claims = slots.values.filter { it.claimedId != null }.groupBy { it.claimedId }
        val next = slots.values.map { slot ->
            val id = slot.claimedId ?: return@map slot.info
            val group = claims.getValue(id)
            val owner = owners.ownerPrincipalOf(slot.endpoint.deviceId, id)
            val eligible = group.singleOrNull { owner == null || it.endpoint.principalId == owner }
            if (eligible !== slot) {
                if (slot.route != null) disconnect(slot)
                return@map slot.info.copy(
                    status = AppConnectionStatus.IDENTITY_CONFLICT,
                    statusDetail = "Conflicting app identity", tools = emptyList()
                )
            }
            val route = slot.route ?: return@map slot.info
            if (unclassified.any { owner == null || it.endpoint.principalId == owner }) {
                return@map slot.info.copy(status = AppConnectionStatus.DISCONNECTED, statusDetail = "Checking ownership")
            }
            if (owner == null) owners.pinOwner(slot.endpoint.deviceId, id, slot.endpoint.principalId)
            routes[id] = route
            route.app
        }
        published.value = next.sortedWith(compareBy<DiscoveredApp> { it.appId }.thenBy { it.packageName })
        publishProgress()
    }

    suspend fun current(): List<DiscoveredApp> = registry.withLock {
        if (removeDeadRoutes()) publish()
        published.value
    }

    private fun currentRoute(appId: String): BoundRoute? {
        val route = routes[appId] ?: return null
        if (route.endpoint.isConnected()) return route
        slots[route.endpoint.endpointKey]?.let(::disconnect)
        publish()
        return null
    }

    suspend fun candidate(appId: String): DiscoveredApp? = registry.withLock {
        currentRoute(appId)?.app ?: published.value.singleOrNull {
            it.appId == appId && (it.status == AppConnectionStatus.DISCONNECTED ||
                (it.status == AppConnectionStatus.UNAVAILABLE && it.tools.isNotEmpty()))
        }
    }

    suspend fun <T> withRoute(appId: String, block: suspend (BoundRoute?) -> T): T {
        val route = registry.withLock {
            currentRoute(appId)?.also { it.users++ }
        }
        try {
            return block(route)
        } finally {
            if (route != null) {
                // Avoid a coroutine context switch for an uncontended lease release.
                if (registry.tryLock()) {
                    try { route.users-- } finally { registry.unlock() }
                } else withContext(NonCancellable) { registry.withLock { route.users-- } }
            }
        }
    }

    suspend fun isCurrent(route: BoundRoute): Boolean = registry.withLock {
        currentRoute(route.app.appId) === route &&
            owners.ownerPrincipalOf(route.endpoint.deviceId, route.app.appId) == route.endpoint.principalId
    }

    suspend fun invalidate(route: BoundRoute, reason: String, transientLoss: Boolean = false) = registry.withLock {
        val slot = slots[route.endpoint.endpointKey] ?: return@withLock
        if (slot.route !== route) return@withLock
        disconnect(slot)
        // A transient call failure may leave a previous descriptor for comparison only.
        // Manifest, installation or generation changes always discard the descriptor.
        slot.info = slot.info.copy(
            status = AppConnectionStatus.UNAVAILABLE, statusDetail = reason,
            tools = if (transientLoss) route.app.tools else emptyList()
        )
        publish()
    }

    // Refresh only known idle connections. Never tear down an active dispatch or
    // introduce a new background bind to a previously unconnected application.
    suspend fun retireIdle(appId: String): Boolean = registry.withLock {
        val route = currentRoute(appId) ?: return@withLock false
        val slot = slots[route.endpoint.endpointKey] ?: return@withLock false
        if (route.users != 0 || slot.route !== route) return@withLock false
        disconnect(slot)
        slot.info = slot.info.copy(status = AppConnectionStatus.DISCONNECTED, tools = emptyList())
        publish()
        true
    }

    suspend fun releaseIdle(exceptAppIds: Set<String>) = registry.withLock {
        slots.values.forEach { slot ->
            val route = slot.route ?: return@forEach
            if (route.users == 0 && route.app.appId !in exceptAppIds) disconnect(slot)
        }
        publish()
    }

    suspend fun shutdown() = inventory.withLock { registry.withLock { clear() } }

    private fun clear() {
        lastInventory = null
        slots.values.forEach(::retire)
        slots.clear()
        routes.clear()
        published.value = emptyList()
        rejected.value = emptyList()
        connecting.value = emptySet()
    }
}
