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
import kotlinx.coroutines.job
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
import java.util.concurrent.atomic.AtomicReference
import java.util.logging.Logger

private val log = Logger.getLogger("pouledroid.pool")

/**
 * RELEASING: given back while its holder's operations still ran; nobody gets it until they have
 * stopped. RESETTING: restarting from the clean snapshot.
 */
enum class SlotState { BOOTING, IDLE, LEASED, RELEASING, RESETTING, STOPPING }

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

    private val ended get() = lastSeenNanos.get() == ENDED

    /**
     * Ends the lease if it has had no activity for [ttlSeconds]. Atomic with [renew]: a tool call
     * either renews the lease first (and it is kept), or finds it ended (and gets a clear error).
     */
    internal fun expireIfIdle(ttlSeconds: Int): Boolean {
        val seen = lastSeenNanos.get()
        if (seen == ENDED || holds.value > 0 || System.nanoTime() - seen < ttlSeconds * 1_000_000_000L) return false
        return lastSeenNanos.compareAndSet(seen, ENDED)
    }

    /** Ends the lease now (release, crash, shutdown). */
    internal fun end() = lastSeenNanos.set(ENDED)

    /** How many server-side operations are using the lease right now (see [keepAlive]). */
    private val holds = MutableStateFlow(0)

    /** The jobs of those operations, so that a release can stop them. */
    private val operations = ConcurrentHashMap.newKeySet<Job>()

    /** True while an operation runs on the device (see [keepAlive]). */
    internal val busy get() = holds.value > 0

    /**
     * Runs device work for the holder of the lease. The lease cannot expire while [block] runs:
     * a journey replay, a test plan or a long step can take longer than `lease_ttl_s` without any
     * new tool call. The idle time counts again from the end of [block].
     *
     * If the lease is released meanwhile, [block] is cancelled (and the pool waits for it to stop
     * before anyone else gets the device); the caller then gets a [LeaseException].
     */
    suspend fun <T> keepAlive(block: suspend () -> T): T {
        holds.update { it + 1 }
        try {
            // Renewing after counting the hold makes it atomic with expireIfIdle: either the reaper
            // ended the lease first (renew fails), or its compare-and-set fails on the new time.
            if (!renew()) throw LeaseException("lease '$id' expired; call acquire_device again.")
            return coroutineScope {
                val operation = coroutineContext.job
                operations += operation
                try {
                    // Ended just before we registered: stopOperations() may not have seen us.
                    if (ended) throw releasedError()
                    block()
                } finally {
                    operations -= operation
                }
            }
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive() // our caller was cancelled: keep that cancellation
            if (ended) throw releasedError() // stopOperations() cancelled us
            throw e
        } finally {
            renew()
            holds.update { it - 1 }
        }
    }

    private fun releasedError() = LeaseException("lease '$id' was released while this operation ran; call acquire_device again.")

    /** Cancels the operations running on the lease and waits until they are all over. Call once it has ended. */
    internal suspend fun stopOperations() {
        operations.forEach { it.cancel() }
        holds.first { it == 0 }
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
    /** While RELEASING or STOPPING: the lease whose operations must finish before the port is reused. */
    var endedLease: Lease? = null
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
        val ending = lock.withLock {
            closed = true
            val ending = (leases.values + slots.values.mapNotNull { it.endedLease }).distinct()
            leases.values.forEach { it.end(); leaseEnded(it.id) }
            leases.clear()
            ending
        }
        signalChange()
        scope.cancel()
        coroutineScope {
            ending.map { async { it.stopOperations() } }.forEach { it.await() }
            scope.coroutineContext[Job]?.join() // background boots and resets run their cleanup first
        }
        val running = lock.withLock {
            val instances = slots.values.mapNotNull { it.instance }
            slots.clear()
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
                val belowCapacity: Boolean
                val slot: Slot? = lock.withLock {
                    if (closed) throw PoolException("pool is shutting down")
                    seen = changes.value
                    val idle = liveIdleSlot()
                    if (idle != null) return newLease(idle, label)
                    belowCapacity = slots.size < capacity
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
                // Below capacity, only ports held by emulators we don't own stopped us. Nothing in
                // the pool changes when one of them exits, so look at the ports again now and then.
                val wait = if (belowCapacity) minOf(remaining, FOREIGN_PORT_RECHECK_SECONDS) else remaining
                withTimeoutOrNull((wait * 1000).toLong().coerceAtLeast(1)) { changes.first { it != seen } }
            }
        } finally {
            waitingCount.decrementAndGet()
        }

        // The boot runs in the pool's scope, so that close() waits for it and stops its emulator.
        // The lease it publishes is also kept aside: if the boot is cancelled just after publishing
        // it, the Deferred holds no result, but that lease must still be taken back.
        val published = AtomicReference<Lease?>(null)
        val booting = scope.async { bootForLease(reserved, label, published) }
        try {
            return booting.await()
        } catch (e: CancellationException) {
            cleanup { reclaim(booting, reserved, published) }
            currentCoroutineContext().ensureActive() // we were cancelled ourselves: keep that cancellation
            throw PoolException("pool is shutting down") // the pool cancelled the boot
        }
    }

    /** Boots the emulator of a reserved slot and leases it to [label]; runs in [scope]. */
    private suspend fun bootForLease(reserved: Slot, label: String, published: AtomicReference<Lease?>): Lease {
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
                        newLease(reserved, label).also { published.set(it) }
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
    private suspend fun reclaim(booting: Deferred<Lease>, reserved: Slot, published: AtomicReference<Lease?>) {
        booting.cancel()
        booting.join()
        val lease = published.get()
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
        if (slots[lease.port]?.lease !== lease || !backend.isAlive(lease.instance)) {
            scope.launch { dropCrashed(lease) }
            throw LeaseException("the emulator behind this lease crashed; call acquire_device again.")
        }
        if (!lease.renew()) throw LeaseException("lease '$leaseId' expired; call acquire_device again.")
        return lease
    }

    /**
     * Takes back a lease whose emulator crashed, and stops the emulator; runs in [scope]. Checked
     * again under [lock], because the lease may have been released (and its slot leased again)
     * since [get] looked. The slot keeps its port until the lease's operations are over.
     */
    private suspend fun dropCrashed(lease: Lease) {
        val claimed = lock.withLock {
            val slot = slots[lease.port]?.takeIf { it.lease === lease && it.state == SlotState.LEASED }
            if (slot == null || backend.isAlive(lease.instance)) return // changed meanwhile
            log.warning("emulator ${lease.serial} of ${lease.id} crashed")
            slot.takeIf { claimForStop(it) }
        }
        claimed?.let { stopClaimed(it) }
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

    /**
     * Ends a lease and gives its slot back to the pool. If the holder still has operations
     * running on the device (a journey replay, say), they are cancelled and the slot waits,
     * RELEASING, until they are over: nothing the old holder started touches the next one's device.
     * Call with [lock] held.
     */
    private fun endLease(lease: Lease, reset: Boolean) {
        lease.end()
        leases.remove(lease.id, lease)
        leaseEnded(lease.id)
        val slot = slots[lease.port]?.takeIf { it.lease === lease } ?: return
        slot.lease = null
        if (!lease.busy) return giveBack(slot, reset)
        slot.state = SlotState.RELEASING
        slot.endedLease = lease
        scope.launch {
            lease.stopOperations()
            lock.withLock {
                if (slots[slot.port] === slot && slot.state == SlotState.RELEASING) {
                    slot.endedLease = null
                    giveBack(slot, reset)
                }
            }
        }
    }

    /** Makes a slot nobody holds any more idle, after a reset unless told otherwise. Call with [lock] held. */
    private fun giveBack(slot: Slot, reset: Boolean) {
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

    /**
     * The idle slot to lease next. An emulator that died while idle is not handed out: it is
     * stopped and forgotten now, rather than at the next reaper pass, so that a replacement boots.
     * Call with [lock] held.
     */
    private fun liveIdleSlot(): Slot? {
        for (slot in slots.values.filter { it.state == SlotState.IDLE }.sortedBy { it.port }) {
            if (backend.isAlive(slot.instance!!)) return slot
            log.warning("idle emulator on port ${slot.port} died")
            if (claimForStop(slot)) scope.launch { stopClaimed(slot) }
        }
        return null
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

    /**
     * Stops the emulator of a slot whose reset failed, and frees the slot. A reset before use
     * ends its lease, but does not wait for the lease's operations: the only one is the
     * [resetIfDirty] that waits for this very reset (the lease was not handed out yet).
     */
    private suspend fun drop(slot: Slot) = cleanup {
        val claimed = lock.withLock {
            claimForStop(slot).also { claimed -> if (claimed) slot.endedLease = null }
        }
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
        slot.endedLease = slot.lease
        slot.lease = null
        return true
    }

    /**
     * Stops the emulator of a slot claimed by [claimForStop], then frees its port. If the slot had
     * a lease, its operations (a journey asleep in a wait, say) are cancelled and awaited first:
     * otherwise one could wake up and drive the next emulator booted on the same port and serial.
     * Never call it from one of those operations, which would wait for itself: callers run in [scope].
     */
    private suspend fun stopClaimed(slot: Slot) {
        try {
            slot.instance?.let { stopQuietly(it) }
            slot.endedLease?.stopOperations() // cancellable: close() must not hang on a stuck operation
        } finally {
            cleanup {
                lock.withLock { slots.remove(slot.port, slot) }
                signalChange()
            }
        }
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
            // In the background: it waits for the operations of the slot's lease, and one that is
            // slow to stop must not hold up the reaper (nor can the reaper be one of them then).
            scope.launch { stopClaimed(slot) }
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

/** How often an agent waiting for a port held by an emulator we don't own looks again. */
private const val FOREIGN_PORT_RECHECK_SECONDS = 2.0

/** Monotonic time in seconds: only good for measuring durations. */
internal fun now(): Double = System.nanoTime() / 1e9

private val random = SecureRandom()

/** A random, URL-safe token, like Python's secrets.token_urlsafe. */
fun randomToken(bytes: Int = 9): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(bytes).also { random.nextBytes(it) })
