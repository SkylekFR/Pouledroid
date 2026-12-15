package pouledroid.pool

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import pouledroid.ADB_AUTODISCOVER_MAX
import pouledroid.Config
import pouledroid.domain.Device
import pouledroid.domain.LeaseException
import pouledroid.domain.PoolBusyException
import pouledroid.domain.PoolException
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Logger

private val log = Logger.getLogger("pouledroid.pool")

enum class SlotState { BOOTING, IDLE, LEASED, RESETTING }

/** One agent's exclusive right to use one emulator. */
class Lease(val id: String, val instance: Instance, val label: String) {
    val port get() = instance.port
    val serial get() = instance.serial
    /** Last tool call with this lease, in monotonic seconds; used for expiry. */
    @Volatile var lastSeen: Double = now()
}

/** A place for one emulator in the pool, on one console port. */
private class Slot(val port: Int, var state: SlotState, var warm: Boolean = false) {
    var instance: Instance? = null
    var lease: Lease? = null
    var idleSince: Double = now()
    var leasesServed = 0
}

@Serializable
data class EmulatorStatus(
    val serial: String,
    val state: String,
    @SerialName("lease_label") val leaseLabel: String?,
    @SerialName("lease_idle_s") val leaseIdleSeconds: Long?,
    @SerialName("leases_served") val leasesServed: Int,
)

@Serializable
data class PoolStatus(
    val capacity: Int,
    @SerialName("min_warm") val minWarm: Int,
    @SerialName("waiting_agents") val waitingAgents: Int,
    val emulators: List<EmulatorStatus>,
)

/**
 * The emulator pool: lends devices to agents, boots them on demand, takes them back and resets them.
 *
 * - An emulator is leased to at most one agent at a time, so agents never fight over a device.
 * - Emulators boot on demand, up to [capacity]; extra agents wait their turn.
 * - A released (or expired) device is reset to the clean snapshot and handed to the next
 *   agent: N agents share M < N emulators.
 * - Idle emulators above `min_warm` are shut down to give the RAM back.
 */
class Pool(
    private val config: Config,
    private val backend: Backend,
    val capacity: Int = config.capacity(),
    private val reaperIntervalSeconds: Double = 15.0,
) {
    val minWarm = minOf(config.minWarm, capacity)

    // Changed under [lock]; concurrent maps so that reads without the lock (get, status) are safe.
    private val slots = ConcurrentHashMap<Int, Slot>()
    private val leases = ConcurrentHashMap<String, Lease>()
    private val lock = Mutex()
    /** Bumped whenever a slot changes, so waiting agents look again (like a condition variable). */
    private val changes = MutableStateFlow(0L)
    private val waitingCount = AtomicInteger(0)
    private val waiting get() = waitingCount.get()
    @Volatile private var closed = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val releaseListeners = mutableListOf<(String) -> Unit>()

    /** Be told the id of every lease that ends: released, expired or crashed. */
    fun onLeaseEnded(listener: (leaseId: String) -> Unit) {
        releaseListeners += listener
    }

    private fun leaseEnded(leaseId: String) = releaseListeners.forEach { it(leaseId) }

    private fun signalChange() {
        changes.value++
    }

    // ---- Lifecycle

    suspend fun start() {
        scope.launch {
            while (true) {
                delay((reaperIntervalSeconds * 1000).toLong())
                try {
                    reapOnce()
                } catch (e: Exception) {
                    log.warning("reaper iteration failed: $e")
                }
            }
        }
        ensureWarm()
    }

    suspend fun close() {
        closed = true
        scope.cancel()
        scope.coroutineContext[kotlinx.coroutines.Job]?.join()
        val running = lock.withLock {
            val instances = slots.values.mapNotNull { it.instance }
            slots.clear()
            leases.clear()
            instances
        }
        for (instance in running) {
            runCatching { backend.stop(instance) }
        }
    }

    // ---- Leasing

    /** Lends a device to an agent, waiting up to [waitSeconds] if all are busy. */
    suspend fun acquire(label: String = "", waitSeconds: Double = 120.0): Lease {
        if (closed) throw PoolException("pool is shutting down")
        val deadline = now() + maxOf(0.0, waitSeconds)
        val bootPort: Int
        waitingCount.incrementAndGet()
        try {
            while (true) {
                val seen: Long
                val port: Int? = lock.withLock {
                    seen = changes.value
                    val idle = slots.values.filter { it.state == SlotState.IDLE }.minByOrNull { it.port }
                    if (idle != null) return newLease(idle, label)
                    freePort()?.also { slots[it] = Slot(it, SlotState.BOOTING) }
                }
                if (port != null) {
                    bootPort = port
                    break // boot it ourselves, outside the lock
                }
                val remaining = deadline - now()
                if (remaining <= 0) {
                    throw PoolBusyException(
                        "all $capacity emulators are busy; waited ${waitSeconds.toInt()}s. ${summary()}. " +
                            "Retry later or with a longer wait_seconds.",
                    )
                }
                withTimeoutOrNull((remaining * 1000).toLong().coerceAtLeast(1)) { changes.first { it != seen } }
            }
        } finally {
            waitingCount.decrementAndGet()
        }

        val instance = try {
            backend.boot(bootPort)
        } catch (e: Throwable) {
            lock.withLock { slots.remove(bootPort) }
            signalChange()
            throw e
        }
        return lock.withLock {
            val slot = slots.getValue(bootPort)
            slot.instance = instance
            newLease(slot, label)
        }
    }

    /** The lease and its emulator, if both are still valid. Counts as activity on the lease. */
    fun get(leaseId: String): Lease {
        val lease = leases[leaseId] ?: throw LeaseException(
            "unknown or expired lease '$leaseId'. Leases expire after ${config.leaseTtlSeconds}s " +
                "without a tool call; call acquire_device again.",
        )
        val slot = slots[lease.port]
        val instance = slot?.instance
        if (instance == null || !backend.isAlive(instance)) {
            leases.remove(leaseId)
            if (slot != null) slots.remove(lease.port)
            leaseEnded(leaseId)
            throw LeaseException("the emulator behind this lease crashed; call acquire_device again.")
        }
        lease.lastSeen = now()
        return lease
    }

    /** The device behind a lease. */
    fun device(lease: Lease): Device = backend.device(lease.instance)

    /** Gives a device back. By default it is reset to the clean snapshot before the next agent gets it. */
    suspend fun release(leaseId: String, reset: Boolean = config.resetOnRelease) {
        lock.withLock {
            val lease = leases.remove(leaseId) ?: throw LeaseException("unknown or expired lease '$leaseId'")
            leaseEnded(leaseId)
            val slot = slots[lease.port] ?: return
            slot.lease = null
            if (reset) {
                slot.state = SlotState.RESETTING
                scope.launch { resetSlot(slot) }
            } else {
                slot.state = SlotState.IDLE
                slot.idleSince = now()
                signalChange()
            }
        }
        log.info("released $leaseId (reset=$reset)")
    }

    private fun newLease(slot: Slot, label: String): Lease {
        val lease = Lease("lease_" + randomToken(), slot.instance!!, label)
        slot.state = SlotState.LEASED
        slot.lease = lease
        slot.warm = false
        slot.leasesServed++
        leases[lease.id] = lease
        log.info("leased ${lease.serial} to '$label' (${lease.id})")
        return lease
    }

    /**
     * A port to boot a new emulator on, or null if we are at capacity. Scans the whole range
     * adb can discover: some ports may be held by emulators we don't own (Android Studio's).
     * [capacity] limits how many we run, not which ports.
     */
    private fun freePort(): Int? {
        if (slots.size >= capacity) return null
        return (0 until ADB_AUTODISCOVER_MAX).map { config.basePort + 2 * it }
            .filter { it <= 5584 }
            .firstOrNull { !slots.containsKey(it) && backend.isPortFree(it) }
    }

    private suspend fun resetSlot(slot: Slot) {
        try {
            backend.reset(slot.instance!!)
        } catch (e: Exception) {
            // A broken device: throw it away, a fresh one will boot when needed.
            log.warning("reset of port ${slot.port} failed ($e); stopping it")
            drop(slot)
            return
        }
        lock.withLock {
            if (slots[slot.port] === slot) {
                slot.state = SlotState.IDLE
                slot.idleSince = now()
            }
        }
        signalChange()
    }

    private suspend fun drop(slot: Slot) {
        lock.withLock {
            if (slots[slot.port] === slot) slots.remove(slot.port)
            slot.lease?.let { if (leases.remove(it.id) != null) leaseEnded(it.id) }
        }
        signalChange()
        slot.instance?.let { instance ->
            try {
                backend.stop(instance)
            } catch (e: Exception) {
                log.warning("stop of port ${slot.port} failed: $e")
            }
        }
    }

    // ---- Warm pool

    /** Boots emulators in the background until `min_warm` are ready or on their way. */
    private suspend fun ensureWarm() {
        val toBoot = lock.withLock {
            var ready = slots.values.count {
                it.state == SlotState.IDLE || it.state == SlotState.RESETTING || (it.state == SlotState.BOOTING && it.warm)
            }
            buildList {
                while (ready < minWarm) {
                    val port = freePort() ?: break
                    slots[port] = Slot(port, SlotState.BOOTING, warm = true)
                    add(port)
                    ready++
                }
            }
        }
        for (port in toBoot) scope.launch { warmBoot(port) }
    }

    private suspend fun warmBoot(port: Int) {
        val instance = try {
            backend.boot(port)
        } catch (e: Exception) {
            log.severe("warm boot on port $port failed: $e")
            lock.withLock { slots.remove(port) }
            signalChange()
            return
        }
        val slot = lock.withLock { slots[port] }
        if (slot == null) { // the pool was closed meanwhile
            backend.stop(instance)
            return
        }
        lock.withLock {
            slot.instance = instance
            slot.state = SlotState.IDLE
            slot.idleSince = now()
        }
        signalChange()
    }

    // ---- Housekeeping

    /** Takes back expired leases, forgets crashed emulators, stops idle extras, refills the warm pool. */
    suspend fun reapOnce() {
        val time = now()
        val expired = leases.values.filter { time - it.lastSeen >= config.leaseTtlSeconds }.map { it.id }
        for (id in expired) {
            log.info("lease $id expired")
            try {
                release(id, reset = true)
            } catch (e: LeaseException) {
                // Released meanwhile.
            }
        }

        val (dead, idleExtra) = lock.withLock {
            val dead = slots.values.filter {
                val instance = it.instance
                instance != null && (it.state == SlotState.IDLE || it.state == SlotState.LEASED) && !backend.isAlive(instance)
            }
            val idle = slots.values.filter { it.state == SlotState.IDLE }.sortedBy { it.idleSince }
            var surplus = idle.size - minWarm
            val idleExtra = mutableListOf<Slot>()
            if (waiting == 0) {
                for (slot in idle) {
                    if (surplus <= 0) break
                    if (time - slot.idleSince >= config.idleShutdownSeconds && slot !in dead) {
                        idleExtra += slot
                        surplus--
                    }
                }
            }
            dead to idleExtra
        }
        for (slot in dead) {
            log.warning("emulator on port ${slot.port} died")
            drop(slot)
        }
        for (slot in idleExtra) {
            log.info("stopping idle emulator on port ${slot.port} to free RAM")
            drop(slot)
        }
        ensureWarm()
    }

    // ---- Status

    fun summary(): String {
        val counts = slots.values.groupingBy { it.state.name.lowercase() }.eachCount().toSortedMap()
        val parts = counts.map { (state, count) -> "$count $state" }.ifEmpty { listOf("no emulators running") }
        return "capacity $capacity: ${parts.joinToString(", ")}; $waiting waiting"
    }

    fun status(): PoolStatus {
        val time = now()
        return PoolStatus(
            capacity = capacity,
            minWarm = minWarm,
            waitingAgents = waiting,
            emulators = slots.values.sortedBy { it.port }.map { slot ->
                EmulatorStatus(
                    serial = slot.instance?.serial ?: "emulator-${slot.port}",
                    state = slot.state.name.lowercase(),
                    leaseLabel = slot.lease?.label,
                    leaseIdleSeconds = slot.lease?.let { Math.round(time - it.lastSeen) },
                    leasesServed = slot.leasesServed,
                )
            },
        )
    }
}

/** Monotonic time in seconds: only good for measuring durations. */
internal fun now(): Double = System.nanoTime() / 1e9

private val random = SecureRandom()

/** A random, URL-safe token, like Python's secrets.token_urlsafe. */
fun randomToken(bytes: Int = 9): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(bytes).also { random.nextBytes(it) })
