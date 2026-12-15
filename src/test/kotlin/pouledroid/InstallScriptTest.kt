package pouledroid

import java.nio.file.Paths
import kotlin.io.path.Path
import kotlin.io.path.absolute
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse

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
