package pouledroid

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import pouledroid.domain.LeaseException
import pouledroid.domain.PoolBusyException
import pouledroid.pool.Backend
import pouledroid.pool.Instance
import pouledroid.pool.Pool
import pouledroid.pool.emulatorPorts
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.measureTime

// These tests use real time (runBlocking): the pool runs its background work on its own threads.
class PoolTest {
    private fun makePool(capacity: Int = 2, minWarm: Int = 0, config: Config = Config()): Pair<Pool, FakeBackend> {
        val backend = FakeBackend()
        val pool = Pool(config.copy(minWarm = minWarm, maxEmulators = "$capacity"), backend, reaperIntervalSeconds = 3600.0)
        return pool to backend
    }

    @Test
    fun `each agent gets its own device`() = runBlocking<Unit> {
        val (pool, backend) = makePool(capacity = 3)
        val leases = (0 until 3).map { async { pool.acquire("agent-$it") } }.awaitAll()
        assertEquals(3, leases.map { it.serial }.toSet().size)
        assertEquals(3, backend.booted)
        pool.close()
    }

    @Test
    fun `extra agents wait, then reuse a reset device`() = runBlocking<Unit> {
        val (pool, backend) = makePool(capacity = 1)
        val first = pool.acquire("a")
        val second = async { pool.acquire("b", waitSeconds = 5.0) }
        delay(50)
        assertFalse(second.isCompleted)
        assertEquals(1, pool.status().waitingAgents)
        pool.release(first.id)
        val lease = withTimeout(2000) { second.await() }
        assertEquals(first.serial, lease.serial)
        assertEquals(1, backend.booted)
        assertEquals(1, backend.resets)
        assertFailsWith<LeaseException> { pool.get(first.id) } // the old lease is dead
        pool.close()
    }

    @Test
    fun `busy after the wait times out`() = runBlocking<Unit> {
        val (pool, _) = makePool(capacity = 1)
        pool.acquire("a")
        val elapsed = measureTime {
            assertFailsWith<PoolBusyException> { pool.acquire("b", waitSeconds = 0.1) }
        }
        assertTrue(elapsed.inWholeMilliseconds < 1000)
        pool.close()
    }

    @Test
    fun `an expired lease is taken back`() = runBlocking<Unit> {
        val (pool, _) = makePool(capacity = 1, config = Config(leaseTtlSeconds = 0))
        val lease = pool.acquire("forgetful agent")
        delay(10)
        pool.reapOnce()
        delay(50) // the reset runs in the background
        assertFailsWith<LeaseException> { pool.get(lease.id) }
        assertEquals("idle", pool.status().emulators[0].state)
        pool.close()
    }

    @Test
    fun `idle emulators are stopped but warm ones are kept`() = runBlocking<Unit> {
        val (pool, backend) = makePool(capacity = 3, minWarm = 1, config = Config(idleShutdownSeconds = 0))
        val leases = (0 until 3).map { async { pool.acquire("$it") } }.awaitAll()
        leases.forEach { pool.release(it.id, reset = false) }
        delay(10)
        pool.reapOnce()
        assertEquals(listOf("idle"), pool.status().emulators.map { it.state })
        assertEquals(2, backend.stopped)
        pool.close()
    }

    @Test
    fun `the warm pool boots at start`() = runBlocking<Unit> {
        val (pool, _) = makePool(capacity = 4, minWarm = 2)
        pool.start()
        delay(150)
        assertEquals(listOf("idle", "idle"), pool.status().emulators.map { it.state })
        val elapsed = measureTime { pool.acquire("fast") }
        assertTrue(elapsed.inWholeMilliseconds < 50, "took $elapsed: should not boot")
        pool.close()
    }

    @Test
    fun `a crashed emulator is detected`() = runBlocking<Unit> {
        val (pool, backend) = makePool(capacity = 1)
        val lease = pool.acquire("a")
        backend.kill(lease.port)
        val error = assertFailsWith<LeaseException> { pool.get(lease.id) }
        assertContains(error.message!!, "crashed")
        pool.acquire("b", waitSeconds = 1.0) // its place is free again: boots a new one
        assertEquals(2, backend.booted)
        pool.close()
    }

    @Test
    fun `a device that fails to reset is dropped`() = runBlocking<Unit> {
        val backend = FakeBackend(failReset = true)
        val pool = Pool(Config(minWarm = 0, maxEmulators = "1"), backend, reaperIntervalSeconds = 3600.0)
        val lease = pool.acquire("a")
        pool.release(lease.id)
        delay(100)
        assertEquals(emptyList(), pool.status().emulators)
        assertEquals(1, backend.stopped)
        pool.close()
    }

    @Test
    fun `many agents and few devices never share one`() = runBlocking<Unit> {
        val (pool, backend) = makePool(capacity = 3)
        val holders = java.util.concurrent.ConcurrentHashMap<String, String>()
        val conflicts = java.util.concurrent.CopyOnWriteArrayList<String>()
        coroutineScope {
            repeat(20) { i ->
                launch(kotlinx.coroutines.Dispatchers.Default) {
                    val lease = pool.acquire("agent-$i", waitSeconds = 10.0)
                    if (holders.putIfAbsent(lease.serial, lease.id) != null) conflicts += lease.serial
                    delay(10)
                    holders.remove(lease.serial)
                    pool.release(lease.id)
                }
            }
        }
        assertEquals(emptyList(), conflicts.toList())
        assertEquals(3, backend.booted)
        pool.close()
    }

    @Test
    fun `ports used by other emulators are skipped`() = runBlocking<Unit> {
        val (pool, backend) = makePool(capacity = 2)
        backend.foreignPorts = setOf(5584, 5580) // emulators we don't own
        val ports = listOf(async { pool.acquire("a") }, async { pool.acquire("b") }).awaitAll().map { it.port }
        assertEquals(setOf(5582, 5578), ports.toSet())
        // The capacity still caps how many *we* run.
        assertFailsWith<PoolBusyException> { pool.acquire("c", waitSeconds = 0.05) }
        pool.close()
    }

    @Test
    fun `a lease renewed by a tool call is not taken back`() = runBlocking<Unit> {
        val (pool, backend) = makePool(capacity = 1, config = Config(leaseTtlSeconds = 1))
        val lease = pool.acquire("a")
        delay(1100)
        pool.get(lease.id) // a tool call, just in time
        pool.reapOnce()
        assertEquals(lease, pool.get(lease.id))
        assertEquals(0, backend.resets)
        pool.close()
    }

    @Test
    fun `closing the pool wakes waiting agents`() = runBlocking<Unit> {
        val (pool, _) = makePool(capacity = 1)
        pool.acquire("a")
        val waiter = async { runCatching { pool.acquire("b", waitSeconds = 30.0) } }
        delay(50)
        val elapsed = measureTime { pool.close() }
        val result = withTimeout(2000) { waiter.await() }
        assertTrue(result.exceptionOrNull() is pouledroid.domain.PoolException, "$result")
        assertTrue(elapsed.inWholeSeconds < 5)
    }

    @Test
    fun `a cancelled boot gives its place back`() = runBlocking<Unit> {
        val backend = FakeBackend(bootDelayMillis = 10_000)
        val pool = Pool(Config(minWarm = 0, maxEmulators = "1"), backend, reaperIntervalSeconds = 3600.0)
        val agent = launch { pool.acquire("a") }
        delay(50)
        assertEquals(1, pool.status().emulators.size) // booting
        agent.cancel()
        agent.join()
        assertEquals(0, pool.status().emulators.size)
        pool.close()
    }

    @Test
    fun `close waits for an on-demand boot and stops its emulator`() = runBlocking<Unit> {
        // A boot that cannot be interrupted, like an emulator already past the point of no return.
        val backend = SlowBoot(FakeBackend(), bootMillis = 300)
        val pool = Pool(Config(minWarm = 0, maxEmulators = "1"), backend, reaperIntervalSeconds = 3600.0)
        val agent = async { runCatching { pool.acquire("a") } }
        delay(50)
        pool.close()
        // Checked right after close(): the JVM may exit now, so nothing can be left running.
        assertEquals(1, backend.fake.booted)
        assertEquals(1, backend.fake.stopped)
        val result = withTimeout(2000) { agent.await() }
        assertTrue(result.exceptionOrNull() is pouledroid.domain.PoolException, "$result")
    }

    @Test
    fun `close cancels an on-demand boot`() = runBlocking<Unit> {
        val backend = FakeBackend(bootDelayMillis = 10_000)
        val pool = Pool(Config(minWarm = 0, maxEmulators = "1"), backend, reaperIntervalSeconds = 3600.0)
        val agent = async { runCatching { pool.acquire("a") } }
        delay(50)
        val elapsed = measureTime { pool.close() }
        assertTrue(elapsed.inWholeSeconds < 5, "took $elapsed")
        val result = withTimeout(2000) { agent.await() }
        assertTrue(result.exceptionOrNull() is pouledroid.domain.PoolException, "$result")
    }

    @Test
    fun `an acquisition cancelled during its boot leaves no lease behind`() = runBlocking<Unit> {
        val backend = SlowBoot(FakeBackend(), bootMillis = 200)
        val pool = Pool(Config(minWarm = 0, maxEmulators = "1"), backend, reaperIntervalSeconds = 3600.0)
        val agent = launch { pool.acquire("gone") }
        delay(50)
        agent.cancel()
        agent.join()
        // The emulator booted anyway: it is kept, idle, for the next agent.
        val emulator = pool.status().emulators.single()
        assertEquals("idle", emulator.state)
        assertEquals(null, emulator.leaseLabel)
        assertEquals("b", pool.acquire("b", waitSeconds = 0.1).label)
        pool.close()
    }

    @Test
    fun `a lease kept alive by long server-side work does not expire`() = runBlocking<Unit> {
        val (pool, backend) = makePool(capacity = 1, config = Config(leaseTtlSeconds = 0))
        val lease = pool.acquire("a")
        lease.keepAlive {
            delay(10)
            pool.reapOnce() // no tool call for longer than the TTL, but a journey is running
            assertEquals(lease, pool.get(lease.id))
        }
        assertEquals(0, backend.resets)
        delay(10)
        pool.reapOnce() // once the work is over, the lease can expire again
        assertFailsWith<LeaseException> { pool.get(lease.id) }
        pool.close()
    }

    @Test
    fun `a clean acquisition resets a device given back without a reset`() = runBlocking<Unit> {
        val (pool, backend) = makePool(capacity = 1)
        pool.release(pool.acquire("a").id, reset = false)
        pool.release(pool.acquire("b").id, reset = false) // an agent may take it as it is
        assertEquals(0, backend.resets)
        val lease = pool.acquire("test plan", clean = true)
        assertEquals(1, backend.resets)
        pool.release(lease.id, reset = false)
        pool.release(pool.acquire("c").id) // reset on release...
        delay(50)
        pool.acquire("test plan", clean = true) // ...so no second reset is needed
        assertEquals(2, backend.resets)
        pool.close()
    }

    @Test
    fun `ports are taken from the top of adb's range, away from Android Studio's`() = runBlocking<Unit> {
        assertEquals(16, emulatorPorts(5554).size)
        assertEquals(listOf(5584, 5582), emulatorPorts(5554).take(2))
        assertEquals(5554, emulatorPorts(5554).last())
        assertEquals(listOf(5584, 5582, 5580), emulatorPorts(5580))
        val (pool, _) = makePool(capacity = 2)
        assertEquals(5584, pool.acquire("a").port)
        assertEquals(5582, pool.acquire("b").port)
        pool.close()
    }

    @Test
    fun `a reset that restarts the emulator hands out the new instance`() = runBlocking<Unit> {
        val (pool, backend) = makePool(capacity = 1)
        val first = pool.acquire("a")
        pool.release(first.id)
        delay(50)
        assertEquals("idle", pool.status().emulators.single().state)
        val second = pool.acquire("b")
        assertTrue(second.instance !== first.instance)
        assertEquals(first.serial, second.serial)
        assertEquals(second, pool.get(second.id))
        assertEquals(1, backend.booted)
        pool.close()
    }

    @Test
    fun `a device restarting for a reset before use is not taken for a crash`() = runBlocking<Unit> {
        val backend = FakeBackend(resetDelayMillis = 300)
        val pool = Pool(Config(minWarm = 0, maxEmulators = "1"), backend, reaperIntervalSeconds = 3600.0)
        val old = pool.acquire("a")
        pool.release(old.id, reset = false)
        val clean = async { pool.acquire("test plan", clean = true) }
        delay(100) // the emulator is down, restarting
        assertEquals("resetting", pool.status().emulators.single().state)
        pool.reapOnce()
        val lease = withTimeout(2000) { clean.await() }
        assertEquals(lease, pool.get(lease.id))
        assertTrue(lease.instance !== old.instance)
        assertEquals("leased", pool.status().emulators.single().state)
        assertEquals(1, backend.booted)
        assertEquals(0, backend.stopped)
        pool.close()
    }

    @Test
    fun `a clean acquisition cancelled during its reset leaves an idle clean device`() = runBlocking<Unit> {
        val backend = FakeBackend(resetDelayMillis = 200)
        val pool = Pool(Config(minWarm = 0, maxEmulators = "1"), backend, reaperIntervalSeconds = 3600.0)
        pool.release(pool.acquire("a").id, reset = false)
        val agent = launch { pool.acquire("gone", clean = true) }
        delay(50)
        agent.cancel()
        agent.join()
        delay(300) // the reset finishes in the background
        val emulator = pool.status().emulators.single()
        assertEquals("idle", emulator.state)
        assertEquals(null, emulator.leaseLabel)
        pool.acquire("b", clean = true) // clean already: no second reset
        assertEquals(1, backend.resets)
        pool.close()
    }

    @Test
    fun `close during a reset before use stops everything`() = runBlocking<Unit> {
        val backend = FakeBackend(resetDelayMillis = 10_000)
        val pool = Pool(Config(minWarm = 0, maxEmulators = "1"), backend, reaperIntervalSeconds = 3600.0)
        pool.release(pool.acquire("a").id, reset = false)
        val agent = async { runCatching { pool.acquire("b", clean = true) } }
        delay(50)
        val elapsed = measureTime { pool.close() }
        assertTrue(elapsed.inWholeSeconds < 5, "took $elapsed")
        val result = withTimeout(2000) { agent.await() }
        assertTrue(result.exceptionOrNull() is pouledroid.domain.PoolException, "$result")
        assertEquals(emptyList(), pool.status().emulators)
    }
}

/** A backend whose boot cannot be cancelled once started. */
private class SlowBoot(val fake: FakeBackend, private val bootMillis: Long) : Backend by fake {
    override suspend fun boot(port: Int): Instance = withContext(NonCancellable) {
        delay(bootMillis)
        fake.boot(port)
    }
}

class PoolHandoverTest {
    private fun makePool(capacity: Int = 1, backend: FakeBackend = FakeBackend()) =
        Pool(Config(minWarm = 0, maxEmulators = "$capacity"), backend, reaperIntervalSeconds = 3600.0) to backend

    @Test
    fun `close waits for active and releasing lease operations`() = runBlocking<Unit> {
        for (releaseFirst in listOf(false, true)) {
            val (pool, backend) = makePool()
            val lease = pool.acquire("a")
            val started = CompletableDeferred<Unit>()
            val stopping = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val operation = async {
                runCatching {
                    lease.keepAlive {
                        started.complete(Unit)
                        try {
                            delay(10_000)
                        } finally {
                            withContext(NonCancellable) {
                                stopping.complete(Unit)
                                finish.await()
                            }
                        }
                    }
                }
            }
            started.await()
            if (releaseFirst) pool.release(lease.id, reset = false)
            val close = async { pool.close() }
            withTimeout(2000) { stopping.await() }
            assertFalse(close.isCompleted)
            assertEquals(0, backend.stopped)
            finish.complete(Unit)
            withTimeout(2000) { close.await() }
            assertTrue(operation.await().exceptionOrNull() is LeaseException)
            assertEquals(1, backend.stopped)
        }
    }

    @Test
    fun `a release stops the holder's running operations before the device is handed out`() = runBlocking<Unit> {
        val (pool, _) = makePool()
        val lease = pool.acquire("a")
        val stopped = java.util.concurrent.atomic.AtomicBoolean(false)
        val journey = async {
            runCatching {
                lease.keepAlive {
                    try {
                        delay(10_000) // a long replay
                    } finally {
                        withContext(NonCancellable) { delay(200) } // it takes a moment to stop
                        stopped.set(true)
                    }
                }
            }
        }
        delay(50)
        pool.release(lease.id, reset = false)
        assertEquals("releasing", pool.status().emulators.single().state)
        val next = pool.acquire("b", waitSeconds = 5.0)
        assertTrue(stopped.get(), "the next agent got the device while the old journey still ran")
        val error = withTimeout(2000) { journey.await() }.exceptionOrNull()
        assertTrue(error is LeaseException, "$error")
        assertContains(error.message!!, "released")
        assertEquals("b", next.label)
        pool.close()
    }

    /** A journey that runs until it is cancelled, then takes a moment to stop; [stopped] is set once it is over. */
    private fun kotlinx.coroutines.CoroutineScope.longJourney(lease: pouledroid.pool.Lease, stopped: java.util.concurrent.atomic.AtomicBoolean) =
        async {
            runCatching {
                lease.keepAlive {
                    try {
                        delay(10_000)
                    } finally {
                        withContext(NonCancellable) { delay(200) }
                        stopped.set(true)
                    }
                }
            }
        }

    @Test
    fun `a crash stops the holder's operations before the port is used again`() = runBlocking<Unit> {
        val (pool, backend) = makePool()
        val lease = pool.acquire("a")
        val stopped = java.util.concurrent.atomic.AtomicBoolean(false)
        val journey = longJourney(lease, stopped)
        delay(50)
        backend.kill(lease.port)
        assertContains(assertFailsWith<LeaseException> { pool.get(lease.id) }.message!!, "crashed")
        val next = pool.acquire("b", waitSeconds = 5.0)
        assertTrue(stopped.get(), "a new emulator booted on the port while the old journey still ran")
        assertEquals(lease.serial, next.serial) // the same port and serial: why the wait matters
        assertEquals(2, backend.booted)
        assertTrue(withTimeout(2000) { journey.await() }.exceptionOrNull() is LeaseException)
        pool.close()
    }

    @Test
    fun `a crash found by the reaper also waits for the holder's operations`() = runBlocking<Unit> {
        val (pool, backend) = makePool()
        val lease = pool.acquire("a")
        val stopped = java.util.concurrent.atomic.AtomicBoolean(false)
        val journey = longJourney(lease, stopped)
        delay(50)
        backend.kill(lease.port)
        val elapsed = measureTime { pool.reapOnce() }
        assertTrue(elapsed.inWholeMilliseconds < 150, "the reaper waited for the journey ($elapsed)")
        assertEquals("stopping", pool.status().emulators.single().state)
        pool.acquire("b", waitSeconds = 5.0)
        assertTrue(stopped.get(), "a new emulator booted on the port while the old journey still ran")
        assertTrue(withTimeout(2000) { journey.await() }.exceptionOrNull() is LeaseException)
        pool.close()
    }

    @Test
    fun `a crash seen from inside one of the lease's own operations does not wait for itself`() = runBlocking<Unit> {
        val (pool, backend) = makePool()
        for (detect in listOf<suspend (pouledroid.pool.Lease) -> Unit>({ pool.get(it.id) }, { pool.reapOnce() })) {
            val lease = pool.acquire("a", waitSeconds = 5.0)
            val result = withTimeout(2000) {
                runCatching {
                    lease.keepAlive {
                        backend.kill(lease.port)
                        runCatching { detect(lease) }
                        delay(10_000) // cancelled by the crash handling
                    }
                }
            }
            assertTrue(result.exceptionOrNull() is LeaseException, "$result")
        }
        pool.close()
    }

    @Test
    fun `a failed reset before use is reported, not waited on`() = runBlocking<Unit> {
        val (pool, backend) = makePool(backend = FakeBackend(failReset = true))
        pool.release(pool.acquire("a").id, reset = false)
        val error = withTimeout(2000) { runCatching { pool.acquire("b", clean = true) } }.exceptionOrNull()
        assertTrue(error is pouledroid.domain.PoolException, "$error")
        assertContains(error.message!!, "could not reset")
        assertEquals(1, backend.stopped)
        assertEquals(emptyList(), pool.status().emulators)
        pool.close()
    }

    @Test
    fun `an operation started on a released lease fails`() = runBlocking<Unit> {
        val (pool, _) = makePool()
        val lease = pool.acquire("a")
        pool.release(lease.id)
        assertFailsWith<LeaseException> { lease.keepAlive { } }
        pool.close()
    }

    @Test
    fun `an idle emulator that died is replaced, not handed out`() = runBlocking<Unit> {
        val (pool, backend) = makePool()
        val first = pool.acquire("a")
        pool.release(first.id, reset = false)
        backend.kill(first.port)
        val second = withTimeout(2000) { pool.acquire("b", waitSeconds = 1.0) }
        assertEquals(2, backend.booted)
        assertEquals(second, pool.get(second.id)) // alive
        pool.close()
    }

    @Test
    fun `an agent waiting for ports held by other emulators sees them free up`() = runBlocking<Unit> {
        val (pool, backend) = makePool(capacity = 1)
        backend.foreignPorts = emulatorPorts(Config().basePort).toSet()
        val agent = async { pool.acquire("a", waitSeconds = 30.0) }
        delay(100)
        assertFalse(agent.isCompleted)
        backend.foreignPorts = emptySet() // Android Studio's emulators exit: the pool is not told
        val elapsed = measureTime { withTimeout(5000) { agent.await() } }
        assertTrue(elapsed.inWholeSeconds < 4, "took $elapsed")
        pool.close()
    }

    @Test
    fun `acquisitions cancelled at any moment of their boot never leave a lease behind`() = runBlocking<Unit> {
        val (pool, backend) = makePool(backend = FakeBackend(bootDelayMillis = 5))
        val port = emulatorPorts(Config().basePort).first()
        repeat(60) { i ->
            var got: pouledroid.pool.Lease? = null
            val agent = launch { got = pool.acquire("gone-$i", waitSeconds = 5.0) }
            delay((i % 10).toLong())
            agent.cancel()
            agent.join()
            got?.let { pool.release(it.id, reset = false) } // the agent did get it: its own to give back
            assertTrue(pool.status().emulators.none { it.state == "leased" }, "${pool.status()}")
            backend.kill(port) // so that the next acquisition boots again
        }
        pool.acquire("b", waitSeconds = 1.0) // the device is still free for the next agent
        pool.close()
    }
}
