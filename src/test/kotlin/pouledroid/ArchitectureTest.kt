package pouledroid

import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.extension
import kotlin.io.path.nameWithoutExtension
import kotlin.io.path.readText
import kotlin.io.path.relativeTo
import kotlin.io.path.walk
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The layering rules, checked on every test run so that the architecture does not erode:
 *
 *     domain          models and interfaces; depends on nothing else of pouledroid
 *     android         adapters (adb, emulator, SDK) implementing the domain interfaces
 *     pool, journeys  use cases; depend on the domain, never on android, server or cli
 *     sessions, apk   glue between use cases
 *     server, cli     entry points: the only places allowed to know everything
 */
class ArchitectureTest {
    private val sources = Path("src/main/kotlin/pouledroid")

    /** Layer -> layers it must not use. */
    private val forbidden = mapOf(
        "domain" to setOf("android", "pool", "journeys", "sessions", "server", "cli", "setup", "apk", "client", "config", "platform"),
        "journeys" to setOf("android", "server", "cli", "setup", "pool", "sessions", "client"),
        "pool" to setOf("android", "journeys", "server", "cli", "setup", "sessions", "client"),
        "android" to setOf("journeys", "server", "cli", "sessions", "client"),
        "sessions" to setOf("android", "server", "cli"),
        "apk" to setOf("android", "server", "cli", "journeys", "pool"),
        "server" to setOf("cli"),
    )

    /** Libraries a layer must not use. */
    private val forbiddenLibraries = mapOf(
        "domain" to listOf("io.ktor", "io.modelcontextprotocol", "org.snakeyaml", "org.tomlj", "kotlinx.serialization", "com.github.ajalt"),
        "journeys" to listOf("io.ktor", "io.modelcontextprotocol", "com.github.ajalt"),
        "pool" to listOf("io.ktor", "io.modelcontextprotocol", "com.github.ajalt"),
        "android" to listOf("io.ktor", "io.modelcontextprotocol", "com.github.ajalt"),
    )

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    private val files: List<Path> = sources.walk().filter { it.extension == "kt" }.sorted().toList()

    /** "domain" for domain/Ui.kt, "sessions" for Sessions.kt (files directly in the package are one layer each). */
    private fun layerOf(file: Path): String {
        val relative = file.relativeTo(sources)
        return if (relative.nameCount > 1) relative.getName(0).toString() else relative.nameWithoutExtension.lowercase()
    }

    /** Which top-level file declares each name of the `pouledroid` package (Config, ApkInstaller...). */
    private val topLevelOwners: Map<String, String> = files.filter { it.parent == sources }.flatMap { file ->
        Regex("""^(?:data |sealed |enum |abstract |open |private |internal )*(?:class|object|interface|fun|val|const val|typealias) (?:[A-Za-z<>, ]+\.)?([A-Za-z_][A-Za-z0-9_]*)""", RegexOption.MULTILINE)
            .findAll(file.readText()).map { it.groupValues[1] to layerOf(file) }
    }.toMap()

    /** The layers a file imports. */
    private fun importedLayers(file: Path): Set<String> =
        Regex("""^import pouledroid\.([A-Za-z_][A-Za-z0-9_]*)""", RegexOption.MULTILINE).findAll(file.readText())
            .map { it.groupValues[1] }
            .map { name -> if (name.first().isLowerCase() && name !in topLevelOwners) name else topLevelOwners[name] ?: name.lowercase() }
            .toSet()

    @Test
    fun `layers respect the dependency rules`() {
        val violations = files.flatMap { file ->
            val layer = layerOf(file)
            val badLayers = importedLayers(file) intersect (forbidden[layer] ?: emptySet())
            val badLibraries = (forbiddenLibraries[layer] ?: emptyList()).filter { "import $it" in file.readText() }
            if (badLayers.isEmpty() && badLibraries.isEmpty()) emptyList() else listOf("${file.relativeTo(sources)} uses ${badLayers + badLibraries}")
        }
        assertEquals(emptyList(), violations, "layering violations")
    }

    @Test
    fun `only the android layer talks adb`() {
        val offenders = files.filter { layerOf(it) != "android" }
            .filter { "input tap" in it.readText() || "uiautomator dump" in it.readText() }
            .map { it.relativeTo(sources).toString() }
        assertEquals(emptyList(), offenders, "adb command strings outside android/: use the Device interface")
    }
}
