package pouledroid

import kotlinx.coroutines.test.runTest
import pouledroid.android.Downloader
import pouledroid.android.SdkCommandRunner
import pouledroid.android.extractZip
import pouledroid.android.httpDownload
import pouledroid.android.sdkCommandRunner
import pouledroid.domain.SetupException
import pouledroid.setup.LocalOptions
import pouledroid.setup.localSetup
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.div
import kotlin.io.path.exists
import kotlin.io.path.isExecutable
import kotlin.io.path.outputStream
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Stands in for sdkmanager/avdmanager, the download and the snapshot boot. */
class SetupHarness(val tmp: Path) {
    val calls = mutableListOf<List<String>>()
    val downloads = mutableListOf<String>()
    val home = tmp / "home"

    /** An SDK with adb, the emulator and a system image, but no AVD and no command-line tools yet. */
    val sdk: Path = (tmp / "sdk").also { sdk ->
        for (program in listOf(sdk / "platform-tools" / "adb", sdk / "emulator" / "emulator")) {
            Platform.executable(program).also { it.parent.createDirectories() }.writeText("")
        }
        (sdk / "system-images" / "android-34" / "google_apis" / Platform.systemImageAbi()).createDirectories()
    }

    private val runner = SdkCommandRunner { command, environment, _, _ ->
        calls += command
        if ("avdmanager" in command[0]) {
            val avdHome = Path(environment.getValue("ANDROID_AVD_HOME"))
            (avdHome / "pouledroid-base.avd").createDirectories()
            (avdHome / "pouledroid-base.ini").writeText("path=x\n")
            (avdHome / "pouledroid-base.avd" / "config.ini").writeText("hw.ramSize=1536\nhw.keyboard=no\n")
        }
        ""
    }

    private val downloader = Downloader { url, destination ->
        downloads += url
        ZipOutputStream(destination.outputStream()).use { zip ->
            for (tool in listOf("sdkmanager", "avdmanager")) {
                zip.putNextEntry(ZipEntry("cmdline-tools/bin/${Platform.executable(Path(tool), script = true)}"))
                zip.closeEntry()
            }
        }
    }

    suspend fun setup(options: LocalOptions) = localSetup(
        options, home = home, runner = runner, downloader = downloader, javaHome = tmp / "jdk",
        prepareSnapshot = { it.snapshotDir.createDirectories() },
    )
}

class LocalSetupTest {
    private val harness = SetupHarness(createTempDirectory("pouledroid-test"))

    @Test
    fun `the first run sets everything up`() = runTest {
        val config = harness.setup(LocalOptions(sdk = harness.sdk, memoryMb = 3072, maxEmulators = "3"))
        assertEquals("127.0.0.1", config.host)
        assertEquals("", config.token)
        assertEquals(harness.sdk, config.sdkRoot) // Windows paths survive the TOML round trip
        assertEquals(3, config.capacity())
        assertEquals(3072, config.memoryMb)
        assertTrue(harness.calls.any { "avdmanager" in it[0] }, "AVD created")
        assertTrue(harness.calls.none { "sdkmanager" in it[0] }, "packages were already installed")
        assertEquals(1, harness.downloads.size) // the command-line tools, for avdmanager
        assertContains(harness.downloads[0], "commandlinetools-")
        val ini = (config.avdHome / "pouledroid-base.avd" / "config.ini").readText()
        assertContains(ini, "hw.ramSize=3072")
        assertContains(ini, "hw.keyboard=yes")
        assertEquals(1, Regex("hw.keyboard").findAll(ini).count())
        assertTrue(config.snapshotDir.exists())
    }

    @Test
    fun `the second run reuses the config`() = runTest {
        harness.setup(LocalOptions(sdk = harness.sdk))
        val calls = harness.calls.size
        val config = harness.setup(LocalOptions(sdk = Path("/somewhere/else"), api = 99))
        assertEquals(calls, harness.calls.size) // nothing reinstalled, the AVD is kept
        assertEquals(harness.sdk, config.sdkRoot)
    }

    @Test
    fun `local mode always binds to loopback even with a non-loopback configured host`() = runTest {
        harness.setup(LocalOptions(sdk = harness.sdk))
        val configFile = harness.home / "config.toml"
        configFile.writeText(configFile.readText().replace("host = \"127.0.0.1\"", "host = \"0.0.0.0\""))

        assertEquals("127.0.0.1", harness.setup(LocalOptions(sdk = harness.sdk)).host)
    }

    @Test
    fun `a missing system image is installed`() = runTest {
        harness.setup(LocalOptions(sdk = harness.sdk, api = 35))
        val install = harness.calls.first { "sdkmanager" in it[0] && "--install" in it }
        assertTrue(install.any { it.startsWith("system-images;android-35;google_apis;") })
    }

    @Test
    fun `a hung SDK tool is stopped at the timeout`() {
        if (Platform.isWindows) return // uses sh
        // The tool keeps its output open while hanging, as a stuck sdkmanager would.
        val runner = sdkCommandRunner(timeout = Duration.ofMillis(500))
        val started = System.nanoTime()
        val error = assertFailsWith<SetupException> {
            runner.run(listOf("sh", "-c", "echo working; sleep 30"), System.getenv(), "", "sdkmanager")
        }
        assertContains(error.message!!, "timed out")
        assertTrue(System.nanoTime() - started < 10_000_000_000L)
    }

    @Test
    fun `SDK tool output is returned, and a failure reports it`() {
        if (Platform.isWindows) return // uses sh
        val runner = sdkCommandRunner(timeout = Duration.ofSeconds(30))
        assertEquals("y\n", runner.run(listOf("sh", "-c", "read answer; echo \$answer"), System.getenv(), "y\n", "t"))
        val error = assertFailsWith<SetupException> {
            runner.run(listOf("sh", "-c", "echo broken; exit 3"), System.getenv(), "", "avdmanager")
        }
        assertContains(error.message!!, "broken")
    }

    @Test
    fun `a download that cannot connect is a setup error`() {
        val port = ServerSocket(0).use { it.localPort } // nothing listens there any more
        val error = assertFailsWith<SetupException> {
            httpDownload.download("http://127.0.0.1:$port/tools.zip", createTempDirectory() / "tools.zip")
        }
        assertContains(error.message!!, "cannot download")
    }

    @Test
    fun `programs extracted from a zip are executable`() {
        if (Platform.isWindows) return // no Unix permissions there
        val tmp = createTempDirectory()
        val zip = tmp / "t.zip"
        ZipOutputStream(zip.outputStream()).use {
            it.putNextEntry(ZipEntry("cmdline-tools/bin/sdkmanager"))
            it.write("#!/bin/sh\n".toByteArray())
            it.closeEntry()
        }
        extractZip(zip, tmp / "out")
        assertTrue((tmp / "out" / "cmdline-tools" / "bin" / "sdkmanager").isExecutable())
    }

    @Test
    fun `a zip extracts into a relative destination, and unsafe entries are refused`() {
        val tmp = createTempDirectory(Path("build"), "zip-test")
        val zip = tmp / "t.zip"
        ZipOutputStream(zip.outputStream()).use {
            it.putNextEntry(ZipEntry("cmdline-tools/source.properties"))
            it.write("Pkg.Revision=1\n".toByteArray())
            it.closeEntry()
        }
        // "./build/..." keeps its "./" unless the destination is normalized too.
        val relative = Path(".") / tmp.toString() / "out"
        extractZip(zip, relative)
        assertTrue((tmp / "out" / "cmdline-tools" / "source.properties").exists())

        val evil = tmp / "evil.zip"
        ZipOutputStream(evil.outputStream()).use {
            it.putNextEntry(ZipEntry("../escaped"))
            it.closeEntry()
        }
        assertFailsWith<IllegalArgumentException> { extractZip(evil, relative) }
    }

    @Test
    fun `platform helpers`() {
        assertTrue(Platform.totalRamMb() > 0)
        assertTrue(Platform.systemImageAbi() in setOf("x86_64", "arm64-v8a"))
        assertEquals(Platform.isWindows, Platform.executable(Path("emulator")).toString().endsWith(".exe"))
        ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use {
            assertTrue(Platform.portInUse(it.localPort))
        }
    }

    @Test
    fun `auto sizing uses the RAM available, not the total`() {
        // 24 GB Mac with Android Studio and an emulator running: about 9.1 GB left.
        val sizing = autoSizing(memoryMb = 2048, reserveMb = 2048, cores = 2, availableMb = 9318, cpuCount = 8)
        assertEquals(2, sizing.capacity) // (9318 - 2048) / 2648
        assertEquals("auto: 2 emulators (9.1 GB available, 2 GB reserved, 2.6 GB each)", sizing.summary)
        // Less than the reserve still allows one emulator.
        assertEquals(1, autoSizing(2048, 6144, 2, availableMb = 4000, cpuCount = 8).capacity)
        // Plenty of RAM: the CPU, then adb's limit of 16, bound it.
        val cpuBound = autoSizing(2048, 2048, 2, availableMb = 200_000, cpuCount = 4)
        assertEquals(4, cpuBound.capacity)
        assertContains(cpuBound.summary, "limited by CPU")
        assertEquals(ADB_AUTODISCOVER_MAX, autoSizing(2048, 2048, 2, availableMb = 200_000, cpuCount = 64).capacity)
    }

    @Test
    fun `in a container, available RAM is what is left of its limit`() {
        val gib = 1024L * 1024 * 1024
        // 8 GiB limit, 6 GiB used of which 1 GiB is reclaimable page cache: 3 GiB left.
        val stat = "anon ${5 * gib}\ninactive_file $gib\nactive_file 0\n"
        assertEquals(3072, Platform.cgroupRemainingMb("${8 * gib}\n", "${6 * gib}\n", stat, "inactive_file"))
        assertEquals(null, Platform.cgroupRemainingMb("max\n", "${6 * gib}\n", stat, "inactive_file"), "no limit")
        assertEquals(null, Platform.cgroupRemainingMb("9223372036854771712\n", "1\n", "", "total_inactive_file"), "v1 without a limit")

        val root = createTempDirectory("cgroup")
        (root / "memory.max").writeText("${8 * gib}\n")
        (root / "memory.current").writeText("${6 * gib}\n")
        (root / "memory.stat").writeText(stat)
        assertEquals(3072, Platform.cgroupRemainingMb(root.toFile()))
        assertEquals(null, Platform.cgroupRemainingMb(createTempDirectory("no-cgroup").toFile()))
    }

    @Test
    fun `available RAM is read from meminfo and vm_stat`() {
        val meminfo = "MemTotal:       32768000 kB\nMemFree:         1024000 kB\nMemAvailable:    9318400 kB\n"
        assertEquals(9100, Platform.memAvailableMb(meminfo))
        assertEquals(null, Platform.memAvailableMb("MemTotal: 1 kB\n"))
        val vmStat = """
            Mach Virtual Memory Statistics: (page size of 16384 bytes)
            Pages free:                               12800.
            Pages active:                            500000.
            Pages inactive:                          102400.
            Pages speculative:                         6400.
            Pages throttled:                              0.
        """.trimIndent()
        assertEquals((12800L + 102400 + 6400) * 16384 / (1024 * 1024), Platform.vmStatAvailableMb(vmStat))
        assertEquals(null, Platform.vmStatAvailableMb("garbage"))
        val available = Platform.availableRamMb()
        assertTrue(available in 1..Platform.totalRamMb())
    }

    @Test
    fun `the capacity summary says where the number comes from`() {
        assertEquals("3 emulators (max_emulators = 3)", Config(maxEmulators = "3").capacitySummary())
        val auto = Config(maxEmulators = "auto")
        assertContains(auto.capacitySummary(), "auto: ${auto.capacity()} emulators (")
    }

    @Test
    fun `a server config written by install_sh still loads`() {
        val file = Files.createTempFile("config", ".toml")
        file.writeText("host = \"0.0.0.0\"\ntoken = \"t\"\nmax_emulators = \"auto\"\nmin_warm = 1\nextra_args = [\"-no-metrics\", \"-no-snapshot\"]\n")
        val config = Config.load(file)
        assertTrue(config.capacity() >= 1)
        assertEquals(listOf("-no-metrics", "-no-snapshot"), config.extraArgs)
    }

    @Test
    fun `a config file name without a folder can be written`() {
        val bare = Path("config-test-${System.nanoTime()}.toml") // like `pouledroid -c config.toml local`
        try {
            pouledroid.setup.writeConfig(bare, mapOf("port" to 1234))
            assertContains(bare.readText(), "port = 1234")
        } finally {
            Files.deleteIfExists(bare)
        }
    }
}
