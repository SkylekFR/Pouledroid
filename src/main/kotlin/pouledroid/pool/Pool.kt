package pouledroid.pool

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import pouledroid.Config
import pouledroid.domain.Device
import pouledroid.domain.LeaseException
import pouledroid.domain.PoolBusyException
import pouledroid.domain.PoolException
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Logger

private val log = Logger.getLogger("pouledroid.pool")

enum class SlotState { BOOTING, IDLE, LEASED, RESETTING, STOPPING }

/** One agent's exclusive right to use one emulator. */
class Lease(val id: String, instance: Instance, val label: String) {
    /** The emulator; replaced when a reset before use restarts it (same port and serial). */
    @Volatile var instance: Instance = instance
        internal set

    val port get() = instance.port
    val serial get() = instance.serial

    /** Last tool call with this lease, in monotonic nanoseconds, or [ENDED] once the lease is over. */
    private val lastSeenNanos = AtomicLong(System.nanoTime())

    /** Last tool call with this lease, in monotonic seconds; used for expiry. */
    val lastSeen: Double get() = lastSeenNanos.get() / 1e9

    /** Records activity; false if the lease has already ended (expired, released or crashed). */
    internal fun renew(): Boolean {
        while (true) {
            val seen = lastSeenNanos.get()
            if (seen == ENDED) return false
            if (lastSeenNanos.compareAndSet(seen, System.nanoTime())) return true
        }
    }

    /**
     * Ends the lease if it has had no activity for [ttlSeconds]. Atomic with [renew]: a tool call
     * either renews the lease first (and it is kept), or finds it ended (and gets a clear error).
     */
    internal fun expireIfIdle(ttlSeconds: Int): Boolean {
        val seen = lastSeenNanos.get()
        if (seen == ENDED || holds.get() > 0 || System.nanoTime() - seen < ttlSeconds * 1_000_000_000L) return false
        return lastSeenNanos.compareAndSet(seen, ENDED)
    }

    /** Ends the lease now (release, crash, shutdown). */
    internal fun end() = lastSeenNanos.set(ENDED)

    /** How many server-side operations are using the lease right now (see [keepAlive]). */
    private val holds = AtomicInteger(0)

    /**
     * Keeps the lease from expiring while [block] runs: a journey replay, a test plan or a long
     * step can take longer than `lease_ttl_s` without any new tool call. The idle time counts
     * again from the end of [block].
     */
    suspend fun <T> keepAlive(block: suspend () -> T): T {
        holds.incrementAndGet()
        // Renewing after counting the hold makes it atomic with expireIfIdle: either the reaper
        // ended the lease first (renew fails), or its compare-and-set fails on the new time.
        if (!renew()) {
            holds.decrementAndGet()
            throw LeaseException("lease '$id' expired; call acquire_device again.")
        }
        try {
            return block()
        } finally {
            renew()
            holds.decrementAndGet()
        }
    }

    private companion object {
        const val ENDED = Long.MIN_VALUE
    }
}

/** A place for one emulator in the pool, on one console port. */
private class Slot(val port: Int, var state: SlotState, var warm: Boolean = false) {
    var instance: Instance? = null
    var lease: Lease? = null
    var idleSince: Double = now()
    var leasesServed = 0
    /** Given back without a reset (`release_device(reset=false)`): the next agent sees the old state. */
    var dirty = false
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
        changes.update { it + 1 }
    }

    /** Runs cleanup that must finish even when the caller is being cancelled. */
    private suspend fun <T> cleanup(block: suspend () -> T): T = withContext(NonCancellable) { block() }

    private suspend fun stopQuietly(instance: Instance) = cleanup {
        try {
            backend.stop(instance)
        } catch (e: Exception) {
            log.warning("stop of ${instance.serial} failed: $e")
        }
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

    /**
     * Stops every emulator. Waiting agents are woken up and fail; boots in progress (warm and
     * on-demand ones, which all run in [scope]) stop their emulator instead of publishing it.
     */
    suspend fun close(): Unit = cleanup {
        lock.withLock { closed = true }
        signalChange()
        scope.cancel()
        scope.coroutineContext[Job]?.join() // background boots and resets run their cleanup first
        val running = lock.withLock {
            val instances = slots.values.mapNotNull { it.instance }
            slots.clear()
            leases.values.forEach { it.end() }
            leases.clear()
            instances
        }
        // In parallel: each stop can take a while, and service managers give shutdown a deadline.
        coroutineScope { running.map { async { stopQuietly(it) } }.awaitAll() }
        Unit
    }

    // ---- Leasing

    /**
     * Lends a device to an agent, waiting up to [waitSeconds] if all are busy. With [clean], a
     * device the previous holder gave back without a reset is reset first, so the caller always
     * starts from the clean snapshot (test plans need this).
     */
    suspend fun acquire(label: String = "", waitSeconds: Double = 120.0, clean: Boolean = false): Lease {
        val lease = acquireAny(label, waitSeconds)
        if (clean) resetIfDirty(lease)
        return lease
    }

    private suspend fun acquireAny(label: String, waitSeconds: Double): Lease {
        if (closed) throw PoolException("pool is shutting down")
        val deadline = now() + maxOf(0.0, waitSeconds)
        val reserved: Slot
        waitingCount.incrementAndGet()
        try {
            while (true) {
                val seen: Long
                val slot: Slot? = lock.withLock {
                    if (closed) throw PoolException("pool is shutting down")
                    seen = changes.value
                    val idle = slots.values.filter { it.state == SlotState.IDLE }.minByOrNull { it.port }
                    if (idle != null) return newLease(idle, label)
                    freePort()?.let { port -> Slot(port, SlotState.BOOTING).also { slots[port] = it } }
                }
                if (slot != null) {
                    reserved = slot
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

        // The boot runs in the pool's scope, so that close() waits for it and stops its emulator.
        val booting = scope.async { bootForLease(reserved, label) }
        try {
            return booting.await()
        } catch (e: CancellationException) {
            cleanup { reclaim(booting, reserved) }
            currentCoroutineContext().ensureActive() // we were cancelled ourselves: keep that cancellation
            throw PoolException("pool is shutting down") // the pool cancelled the boot
        }
    }

    /** Boots the emulator of a reserved slot and leases it to [label]; runs in [scope]. */
    private suspend fun bootForLease(reserved: Slot, label: String): Lease {
        val job = currentCoroutineContext()[Job]
        val instance = try {
            backend.boot(reserved.port)
        } catch (e: Throwable) {
            unreserve(reserved)
            throw e
        }
        // Publish the emulator only if the pool still holds our reservation (close() may have run).
        // If the agent stopped waiting meanwhile, the emulator becomes idle instead of leased.
        val outcome = cleanup {
            lock.withLock {
                when {
                    closed || slots[reserved.port] !== reserved -> null
                    job?.isActive == false -> {
                        reserved.instance = instance
                        reserved.state = SlotState.IDLE
                        reserved.idleSince = now()
                        Unit
                    }
                    else -> {
                        reserved.instance = instance
                        newLease(reserved, label)
                    }
                }
            }
        }
        when (outcome) {
            is Lease -> return outcome
            null -> {
                stopQuietly(instance)
                throw PoolException("pool is shutting down")
            }
            else -> {
                signalChange()
                throw CancellationException("the agent stopped waiting for the device")
            }
        }
    }

    /**
     * After an acquisition was cancelled: makes sure the boot is over and that no lease is left
     * for an agent that will never use it. Its emulator stays in the pool as an idle device.
     */
    private suspend fun reclaim(booting: Deferred<Lease>, reserved: Slot) {
        booting.cancel()
        booting.join()
        val lease = runCatching { booting.await() }.getOrNull()
        if (lease != null) {
            lock.withLock { if (leases[lease.id] === lease) endLease(lease, reset = false) }
        } else {
            unreserve(reserved) // in case the boot never started
        }
    }

    /**
     * Resets a freshly leased device if its previous holder left it dirty. The slot is RESETTING
     * meanwhile (still holding the lease), so the reaper does not take the restarting emulator
     * for a dead one. The reset runs in [scope], so that close() waits for it.
     */
    private suspend fun resetIfDirty(lease: Lease) = lease.keepAlive { // so that it cannot expire meanwhile
        val slot = lock.withLock {
            slots[lease.port]?.takeIf { it.lease === lease && it.dirty }?.also { it.state = SlotState.RESETTING }
        } ?: return@keepAlive
        val resetting = scope.async { resetSlot(slot) }
        val clean = try {
            resetting.await()
        } catch (e: CancellationException) {
            // The reset goes on in the background; once over, the slot is idle and clean.
            cleanup { lock.withLock { if (slot.lease === lease) giveUpLease(slot, lease) } }
            currentCoroutineContext().ensureActive() // we were cancelled ourselves: keep that cancellation
            throw PoolException("pool is shutting down") // the pool cancelled the reset
        }
        if (!clean) {
            if (closed) throw PoolException("pool is shutting down")
            throw PoolException("could not reset ${lease.serial} before use (see the server log); try again")
        }
    }

    /** Ends a lease whose holder left before using it. Call with [lock] held. */
    private fun giveUpLease(slot: Slot, lease: Lease) {
        lease.end()
        if (leases.remove(lease.id, lease)) leaseEnded(lease.id)
        slot.lease = null
        if (slot.state == SlotState.LEASED) { // its reset was already over
            slot.state = SlotState.IDLE
            slot.idleSince = now()
        }
        signalChange()
    }

    /** Gives back a slot reserved for a boot that failed or was cancelled, so it frees capacity. */
    private suspend fun unreserve(slot: Slot) = cleanup {
        lock.withLock { if (slot.state == SlotState.BOOTING) slots.remove(slot.port, slot) }
        signalChange()
    }

    /** The lease and its emulator, if both are still valid. Counts as activity on the lease. */
    fun get(leaseId: String): Lease {
        val lease = leases[leaseId] ?: throw LeaseException(
            "unknown or expired lease '$leaseId'. Leases expire after ${config.leaseTtlSeconds}s " +
                "without a tool call; call acquire_device again.",
        )
        val slot = slots[lease.port]
        if (slot == null || slot.lease !== lease || !backend.isAlive(lease.instance)) {
            // Only forget what we looked at: the port may already hold a replacement emulator.
            lease.end()
            if (leases.remove(leaseId, lease)) leaseEnded(leaseId)
            if (slot != null && slot.lease === lease) slots.remove(lease.port, slot)
            signalChange() // capacity freed: wake waiting agents
            throw LeaseException("the emulator behind this lease crashed; call acquire_device again.")
        }
        if (!lease.renew()) throw LeaseException("lease '$leaseId' expired; call acquire_device again.")
        return lease
    }

    /** The device behind a lease. */
    fun device(lease: Lease): Device = backend.device(lease.instance)

    /** Gives a device back. By default it is reset to the clean snapshot before the next agent gets it. */
    suspend fun release(leaseId: String, reset: Boolean = config.resetOnRelease) {
        lock.withLock {
            val lease = leases[leaseId] ?: throw LeaseException("unknown or expired lease '$leaseId'")
            endLease(lease, reset)
        }
        log.info("released $leaseId (reset=$reset)")
    }

    /** Takes back a lease that had no tool call for `lease_ttl_s`, unless it was renewed meanwhile. */
    private suspend fun expire(leaseId: String) {
        lock.withLock {
            val lease = leases[leaseId] ?: return
            if (!lease.expireIfIdle(config.leaseTtlSeconds)) return
            log.info("lease $leaseId expired")
            endLease(lease, reset = true)
        }
    }

    /** Ends a lease and gives its slot back to the pool. Call with [lock] held. */
    private fun endLease(lease: Lease, reset: Boolean) {
        lease.end()
        leases.remove(lease.id, lease)
        leaseEnded(lease.id)
        run {
            val slot = slots[lease.port]?.takeIf { it.lease === lease } ?: return@run
            slot.lease = null
            if (reset) {
                slot.state = SlotState.RESETTING
                slot.dirty = false // the reset below runs before anyone can lease the slot again
                scope.launch { resetSlot(slot) }
            } else {
                slot.state = SlotState.IDLE
                slot.idleSince = now()
                slot.dirty = true
                signalChange()
            }
        }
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
     * adb can discover, from the top (see [emulatorPorts]): some ports may be held by emulators
     * we don't own (Android Studio's).
     * [capacity] limits how many we run, not which ports.
     */
    private fun freePort(): Int? {
        if (slots.size >= capacity) return null
        return emulatorPorts(config.basePort).firstOrNull { !slots.containsKey(it) && backend.isPortFree(it) }
    }

    /**
     * Resets the emulator of a RESETTING slot; runs in [scope]. Afterwards the slot goes back to
     * its lease if it still has one (a reset before use), else it becomes idle. Returns false if
     * the device was thrown away (the reset failed) or the pool closed meanwhile.
     */
    private suspend fun resetSlot(slot: Slot): Boolean {
        val fresh = try {
            backend.reset(slot.instance!!)
        } catch (e: CancellationException) {
            throw e // the pool is closing: the backend stopped what it started, close() stops the rest
        } catch (e: Exception) {
            // A broken device: throw it away, a fresh one will boot when needed.
            log.warning("reset of port ${slot.port} failed ($e); stopping it")
            drop(slot)
            return false
        }
        // Published even if we are cancelled now, or close() would not know the new emulator.
        val published = cleanup {
            lock.withLock {
                if (closed || slots[slot.port] !== slot || slot.state != SlotState.RESETTING) return@withLock false
                slot.instance = fresh
                slot.dirty = false
                val lease = slot.lease
                if (lease != null) {
                    lease.instance = fresh
                    slot.state = SlotState.LEASED
                } else {
                    slot.state = SlotState.IDLE
                    slot.idleSince = now()
                }
                true
            }
        }
        if (!published) stopQuietly(fresh)
        signalChange()
        return published
    }

    /** Stops a slot's emulator and frees the slot, ending its lease if it has one. */
    private suspend fun drop(slot: Slot) = cleanup {
        val claimed = lock.withLock { claimForStop(slot) }
        if (claimed) stopClaimed(slot)
    }

    /**
     * Marks a slot STOPPING so nobody leases it any more; false if it changed hands already.
     * The slot keeps its port (and its place in [capacity]) until its emulator has exited.
     * Call with [lock] held.
     */
    private fun claimForStop(slot: Slot): Boolean {
        if (slots[slot.port] !== slot || slot.state == SlotState.STOPPING) return false
        slot.state = SlotState.STOPPING
        slot.lease?.let { lease ->
            lease.end()
            if (leases.remove(lease.id, lease)) leaseEnded(lease.id)
        }
        slot.lease = null
        return true
    }

    private suspend fun stopClaimed(slot: Slot) = cleanup {
        slot.instance?.let { stopQuietly(it) }
        lock.withLock { slots.remove(slot.port, slot) }
        signalChange()
    }

    // ---- Warm pool

    /** Boots emulators in the background until `min_warm` are ready or on their way. */
    private suspend fun ensureWarm() {
        val toBoot = lock.withLock {
            var ready = slots.values.count {
                it.state == SlotState.IDLE || (it.state == SlotState.RESETTING && it.lease == null) ||
                    (it.state == SlotState.BOOTING && it.warm)
            }
            if (closed) return
            buildList {
                while (ready < minWarm) {
                    val port = freePort() ?: break
                    add(Slot(port, SlotState.BOOTING, warm = true).also { slots[port] = it })
                    ready++
                }
            }
        }
        for (slot in toBoot) scope.launch { warmBoot(slot) }
    }

    private suspend fun warmBoot(slot: Slot) {
        val instance = try {
            backend.boot(slot.port)
        } catch (e: Throwable) {
            if (e !is kotlinx.coroutines.CancellationException) log.severe("warm boot on port ${slot.port} failed: $e")
            unreserve(slot)
            if (e is kotlinx.coroutines.CancellationException) throw e
            return
        }
        val published = cleanup {
            lock.withLock {
                if (closed || slots[slot.port] !== slot) return@withLock false
                slot.instance = instance
                slot.state = SlotState.IDLE
                slot.idleSince = now()
                true
            }
        }
        if (!published) stopQuietly(instance) // the pool was closed meanwhile
        signalChange()
    }

    // ---- Housekeeping

    /** Takes back expired leases, forgets crashed emulators, stops idle extras, refills the warm pool. */
    suspend fun reapOnce() {
        val time = now()
        // A first, lock-free look; expire() checks again atomically.
        val expired = leases.values.filter { time - it.lastSeen >= config.leaseTtlSeconds }.map { it.id }
        for (id in expired) expire(id)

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
            // Claimed now, under the lock, so that no agent can lease them before they stop.
            dead.filter { claimForStop(it) } to idleExtra.filter { claimForStop(it) }
        }
        for (slot in dead) {
            log.warning("emulator on port ${slot.port} died")
            stopClaimed(slot)
        }
        for (slot in idleExtra) {
            log.info("stopping idle emulator on port ${slot.port} to free RAM")
            stopClaimed(slot)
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
