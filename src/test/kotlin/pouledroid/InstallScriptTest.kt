package pouledroid

import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermission
import kotlin.io.path.Path
import kotlin.io.path.absolute
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.io.TempDir
import org.tomlj.Toml

class InstallScriptTest {
    private val marker = "__SCRIPT_DIR__"
    private val installer = Path("install.sh").absolute()
    private val bashEnv = Paths.get(requireNotNull(javaClass.getResource("/install-script-dir-bash-env.sh")).toURI())

    @Test
    fun `stdin installer does not treat the working directory as its source`() {
        skipOnWindows()
        assertEquals("", runInstaller(fromStdin = true))
    }

    @Test
    fun `file installer resolves its checkout directory`() {
        skipOnWindows()
        assertEquals(installer.parent.toString(), runInstaller(fromStdin = false))
    }

    @Test
    fun `new config is private even if installation stops before chown`(@TempDir dir: java.nio.file.Path) {
        skipOnWindows()
        val config = dir.resolve("config.toml")
        val section = installer.readText()
            .substringAfter("# ---------------------------------------------------------------- 7. config")
            .substringBefore("# ---------------------------------------------------------------- 8. KSM")
        val script = """
            set -euo pipefail
            umask 022
            say() { :; }
            openssl() { printf 'test-token'; }
            chown() { return 1; }
            CONF=${'$'}TEST_CONFIG
            MAX=auto BIND=127.0.0.1 PORT=8765 SDK=/sdk AVD_HOME=/avd AVD_NAME=base
            STATE=/state WARM=1 MEMORY=2048 SVC_USER=pouledroid PROFILE=standard SHOT=1280
            $section
        """.trimIndent()
        val process = ProcessBuilder("bash", "-c", script)
            .redirectErrorStream(true)
            .apply { environment()["TEST_CONFIG"] = config.toString() }
            .start()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(1, process.waitFor(), output)
        assertTrue(config.readText().contains("token = \"test-token\""))
        assertEquals(
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            Files.getPosixFilePermissions(config),
        )
    }

    @Test
    fun `profile update preserves newline-free configs`(@TempDir dir: java.nio.file.Path) {
        skipOnWindows()
        val source = installer.readText()
        val confHas = source.lineSequence().first { it.startsWith("conf_has()") }
        val section = source.substringAfter("# ---------------------------------------------------------------- 7. config")
            .substringBefore("# ---------------------------------------------------------------- 8. KSM")
        for (contents in listOf("token = \"keep\"\nscreenshot_max_side = 1280", "token = \"keep\"")) {
            val config = dir.resolve("config.toml")
            config.writeText(contents)
            val script = """
                set -euo pipefail
                $confHas
                chown() { :; }
                chmod() { :; }
                CONF=${'$'}TEST_CONFIG STATE=/state SDK=/sdk SVC_USER=pouledroid
                PROFILE_GIVEN=light MEMORY_GIVEN= PROFILE=light AVD_NAME=pouledroid-light SHOT=960 MEMORY=1536
                $section
            """.trimIndent()
            val process = ProcessBuilder("bash", "-c", script)
                .redirectErrorStream(true)
                .apply { environment()["TEST_CONFIG"] = config.toString() }
                .start()
            val output = process.inputStream.bufferedReader().readText()
            assertEquals(0, process.waitFor(), output)
            val parsed = Toml.parse(config)
            assertTrue(!parsed.hasErrors(), parsed.errors().toString())
            assertEquals("keep", parsed.getString("token"))
            assertEquals("light", parsed.getString("profile"))
            assertEquals("pouledroid-light", parsed.getString("avd_name"))
            assertEquals(960L, parsed.getLong("screenshot_max_side"))
            assertEquals(1536L, parsed.getLong("memory_mb"))
        }
    }

    private fun skipOnWindows() {
        assumeFalse(System.getProperty("os.name").startsWith("Windows", ignoreCase = true))
    }

    private fun runInstaller(fromStdin: Boolean): String {
        val command = if (fromStdin) listOf("bash") else listOf("bash", installer.toString())
        val process = ProcessBuilder(command)
            .redirectErrorStream(true)
            .apply {
                environment()["BASH_ENV"] = bashEnv.toString()
                environment()["POULEDROID_TEST_CAPTURE_SCRIPT_DIR"] = "1"
                if (fromStdin) redirectInput(installer.toFile())
            }
            .start()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), output)
        val captured = output.lineSequence().firstOrNull { it.startsWith(marker) }
        assertTrue(captured != null, "installer did not report SCRIPT_DIR: $output")
        return captured.removePrefix(marker)
    }
}
