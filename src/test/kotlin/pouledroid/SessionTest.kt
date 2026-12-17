package pouledroid

import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import pouledroid.domain.JourneyException
import pouledroid.domain.LeaseException
import pouledroid.journeys.Journey
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.div
import kotlin.io.path.exists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SessionTest {
    private val tmp = createTempDirectory("pouledroid-sessions")
    private val config = Config(host = "127.0.0.1", maxEmulators = "2", minWarm = 0, stateDir = tmp, journeysDir = (tmp / "j").toString())

    @Test
    fun `live timeouts longer than the replay's are recorded`() = runBlocking<Unit> {
        TestServer(config).use { server ->
            val session = server.app.sessions.open("a", 1.0)
            session.startRecording("rec")
            session.perform(mapOf("tap" to mapOf("text" to "Sign in")), timeoutSeconds = 30.0)
            session.perform(mapOf("tap" to mapOf("text" to "Sign in")), timeoutSeconds = 3.0) // shorter: replay keeps its default
            session.shell("echo hi", timeoutSeconds = 120.0)
            session.shell("echo hi", timeoutSeconds = 60.0)
            val steps = session.stopRecording { it.steps }
            assertEquals(
                listOf(
                    mapOf("tap" to mapOf("text" to "Sign in"), "timeout" to 30.0),
                    mapOf("tap" to mapOf("text" to "Sign in")),
                    mapOf("shell" to "echo hi", "timeout" to 120.0),
                    mapOf("shell" to "echo hi"),
                ),
                steps,
            )
        }
    }

    @Test
    fun `call timeout overrides invalid step timeouts and records replayable steps`() = runBlocking<Unit> {
        TestServer(config).use { server ->
            val session = server.app.sessions.open("a", 1.0)
            session.perform(mapOf("press" to "back", "timeout" to "invalid"), timeoutSeconds = 1.0)
            session.startRecording("rec")
            session.perform(mapOf("press" to "back", "timeout" to "invalid"), timeoutSeconds = 0.0)
            session.perform(mapOf("press" to "back", "timeout" to Double.POSITIVE_INFINITY), timeoutSeconds = 1.0)
            session.perform(
                mapOf("tap" to mapOf("text" to "Sign in", "timeout" to "invalid")),
                timeoutSeconds = 1.0,
            )
            assertFailsWith<JourneyException> {
                session.perform(mapOf("press" to "back", "timeout" to 1), timeoutSeconds = Double.NaN)
            }
            val journey = session.stopRecording { it }
            assertEquals(
                listOf(
                    mapOf("press" to "back", "timeout" to 0.0),
                    mapOf("press" to "back", "timeout" to 1.0),
                    mapOf("tap" to mapOf("text" to "Sign in", "timeout" to "invalid"), "timeout" to 1.0),
                ),
                journey.steps,
            )
            assertEquals(journey.steps, journey.validatedSteps())
        }
    }

    @Test
    fun `a step running when the recording stops ends up in that recording`() = runBlocking<Unit> {
        TestServer(config).use { server ->
            val session = server.app.sessions.open("a", 1.0)
            session.startRecording("first")
            val step = async { session.perform(mapOf("sleep" to 0.3)) }
            delay(50)
            val first = session.stopRecording { it.steps }
            session.startRecording("second")
            step.await()
            assertEquals(listOf(mapOf("sleep" to 0.3)), first)
            assertEquals(emptyList(), session.stopRecording { it.steps })
        }
    }

    @Test
    fun `replay serializes live steps and does not record them as replay steps`() = runBlocking<Unit> {
        TestServer(config).use { server ->
            val session = server.app.sessions.open("a", 1.0)
            session.startRecording("rec")
            val started = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val replay = async {
                session.exclusive {
                    started.complete(Unit)
                    finish.await()
                    session.executor.execute(mapOf("sleep" to 0))
                }
            }
            started.await()
            val step = async { session.perform(mapOf("sleep" to 0)) }
            val install = async(start = CoroutineStart.UNDISPATCHED) {
                session.exclusive { server.app.installer.install(session.device, ApkSource.Upload("YQ==")) }
            }
            delay(50)
            assertFalse(step.isCompleted)
            assertFalse(install.isCompleted)
            finish.complete(Unit)
            replay.await()
            step.await()
            install.await()
            assertEquals(listOf(mapOf("sleep" to 0)), session.stopRecording { it.steps })
        }
    }

    @Test
    fun `releasing a lease stops the step running on it`() = runBlocking<Unit> {
        TestServer(config).use { server ->
            val session = server.app.sessions.open("a", 1.0)
            val step = async { runCatching { session.perform(mapOf("sleep" to 30)) } }
            delay(50)
            server.app.sessions.close(session.leaseId, reset = true)
            val error = kotlinx.coroutines.withTimeout(2000) { step.await() }.exceptionOrNull()
            assertTrue(error is LeaseException, "$error")
        }
    }

    @Test
    fun `a test plan downloads or decodes its APK once`() = runBlocking<Unit> {
        val devices = CopyOnWriteArrayList<FakeDevice>()
        val backend = FakeBackend(adbFactory = { FakeDevice(it.serial).also(devices::add) })
        TestServer(config, backend).use { server ->
            server.app.store.save(Journey.fromYaml("name: j\nsteps:\n  - launch: $APP\n", name = "j"))
            val apk = ApkSource.Upload(Base64.getEncoder().encodeToString(ByteArray(1000)))
            val plan = server.app.plans.run(listOf("j", "j", "j"), apk = apk, parallel = 2)
            assertTrue(plan.ok, plan.text())
            val installed = devices.flatMap { it.installed }
            assertEquals(3, installed.size)
            assertEquals(1, installed.toSet().size, "one local copy for the whole plan: $installed")
            assertFalse(Path(installed.first()).exists(), "deleted once the plan is over")
            assertFailsWith<LeaseException> { server.app.sessions.get("nope") }
        }
    }
}
