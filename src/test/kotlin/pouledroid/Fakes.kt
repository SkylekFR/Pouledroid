package pouledroid

import kotlinx.coroutines.delay
import pouledroid.android.Adb
import pouledroid.android.AdbDevice
import pouledroid.android.CommandResult
import pouledroid.pool.Backend
import pouledroid.pool.Instance
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import javax.imageio.ImageIO

/** A small login screen: a "Sign in" button and an email field. */
val UI_XML = """<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
<hierarchy rotation="0">
  <node index="0" text="" resource-id="" class="android.widget.FrameLayout" content-desc="" clickable="false" enabled="true" focused="false" bounds="[0,0][1080,2400]">
    <node index="0" text="Sign in" resource-id="com.example:id/login" class="android.widget.Button" content-desc="" clickable="true" enabled="true" focused="false" bounds="[100,1000][980,1150]" />
    <node index="1" text="" resource-id="com.example:id/email" class="android.widget.EditText" content-desc="Email" clickable="true" enabled="true" focused="true" bounds="[100,600][980,720]" />
  </node>
</hierarchy>
"""

/** An adb that accepts everything and always shows [UI_XML]. Records the commands it got. */
class FakeAdb(override val serial: String = "emulator-5554") : Adb {
    val calls = mutableListOf<List<String>>()

    override suspend fun run(vararg args: String, timeoutSeconds: Double): CommandResult {
        calls += args.toList()
        val command = args.getOrNull(1) ?: ""
        return when {
            args[0] == "shell" && command == "wm size" -> CommandResult(0, "Physical size: 1080x2400\n")
            args[0] == "shell" && command.startsWith("uiautomator dump") -> CommandResult(0, UI_XML)
            args[0] == "emu" -> CommandResult(0, "OK\n")
            args[0] == "shell" -> CommandResult(0, "")
            else -> CommandResult(0, "Success\n")
        }
    }
}

/** A pool backend with no Android behind it: "boots" in milliseconds and counts what happens. */
class FakeBackend(
    private val bootDelayMillis: Long = 10,
    private val failReset: Boolean = false,
    private val resetDelayMillis: Long = 5,
    private val adbFactory: (Instance) -> Adb = { FakeAdb(it.serial) },
) : Backend {
    @Volatile var booted = 0
    @Volatile var resets = 0
    @Volatile var stopped = 0
    private val alive = ConcurrentHashMap.newKeySet<Int>()
    /** Ports held by emulators we don't own. */
    var foreignPorts = setOf<Int>()
    /** One adb per emulator, so a scripted device keeps its screen state between calls. */
    private val adbs = ConcurrentHashMap<Int, Adb>()

    override suspend fun boot(port: Int): Instance {
        delay(bootDelayMillis)
        synchronized(this) { booted++ }
        alive += port
        adbs.remove(port)
        return Instance(port)
    }

    /** Like the real backend, a reset restarts the emulator: a new instance on the same port. */
    override suspend fun reset(instance: Instance): Instance {
        alive -= instance.port // stopped first, so the pool must not take it for a crash meanwhile
        delay(resetDelayMillis)
        if (failReset) throw RuntimeException("boom")
        synchronized(this) { resets++ }
        adbs.remove(instance.port) // like the clean snapshot: a fresh device
        alive += instance.port
        return Instance(instance.port)
    }

    override suspend fun stop(instance: Instance) {
        alive -= instance.port
        synchronized(this) { stopped++ }
    }

    override fun isAlive(instance: Instance) = instance.port in alive
    override fun isPortFree(port: Int) = port !in foreignPorts

    /** Simulates a crash. */
    fun kill(port: Int) {
        alive -= port
    }

    fun adb(instance: Instance): Adb = adbs.getOrPut(instance.port) { adbFactory(instance) }
    override fun device(instance: Instance) = AdbDevice(adb(instance))
}

fun pngImage(width: Int, height: Int): ByteArray {
    val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
    return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
}

/** Undoes [pouledroid.android.shellQuote] for a single word, like the device's shell would. */
fun shellUnquote(word: String): String {
    val out = StringBuilder()
    var inQuotes = false
    var i = 0
    while (i < word.length) {
        val c = word[i]
        when {
            c == '\'' -> inQuotes = !inQuotes
            c == '"' && !inQuotes -> { // "'" inside double quotes
                val end = word.indexOf('"', i + 1)
                out.append(word, i + 1, end)
                i = end
            }
            else -> out.append(c)
        }
        i++
    }
    return out.toString()
}
