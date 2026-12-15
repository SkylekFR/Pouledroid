package pouledroid.journeys

import pouledroid.domain.JourneyException
import java.nio.file.AccessDeniedException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.deleteExisting
import kotlin.io.path.div
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.nameWithoutExtension
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** Where journeys are kept. */
interface JourneyStore {
    /** The journeys that load. A broken file is left out: see [names] and [problems]. */
    fun list(): List<Journey>
    /** The name of every saved journey, broken ones included, so that "run them all" also runs those. */
    fun names(): List<String>
    /** Saved journeys that do not load, by name, with the reason. */
    fun problems(): Map<String, String>
    fun get(name: String): Journey
    /** Returns where it was saved. */
    fun save(journey: Journey): String
    fun delete(name: String)
    fun exists(name: String): Boolean
}

/** Journeys as YAML files in a folder: commit them next to your app. */
class YamlJourneyStore(val root: Path) : JourneyStore {
    fun path(name: String): Path {
        validateJourneyName(name)
        return root / "$name.yaml"
    }

    override fun exists(name: String) = path(name).exists()

    override fun names(): List<String> {
        if (!root.exists()) return emptyList()
        // Only files that get() can open: "my journey.yaml" is not a valid journey name.
        return root.listDirectoryEntries("*.yaml").map { it.nameWithoutExtension }.filter(::isJourneyName).sorted()
    }

    /** Each saved journey, loaded, or the reason it does not load. One broken file must not hide the others. */
    private fun loadAll(): Map<String, Result<Journey>> = names().associateWith { name ->
        try {
            Result.success(get(name))
        } catch (e: JourneyException) {
            Result.failure(e)
        }
    }

    override fun list(): List<Journey> = loadAll().values.mapNotNull { it.getOrNull() }

    override fun problems(): Map<String, String> =
        loadAll().mapNotNull { (name, result) -> result.exceptionOrNull()?.let { name to (it.message ?: "$it") } }.toMap()

    override fun get(name: String): Journey {
        val file = path(name)
        if (!file.exists()) {
            val known = names().joinToString(", ").ifEmpty { "none" }
            throw JourneyException("no journey named '$name' (known: $known)")
        }
        try {
            return Journey.fromYaml(file.readText(), name = name)
        } catch (e: JourneyException) {
            throw JourneyException("journey '$name' ($file) is invalid: ${e.message}")
        }
    }

    override fun save(journey: Journey): String {
        journey.validate()
        Files.createDirectories(root)
        val file = path(journey.name)
        // Write a temporary file next to it, then swap it in: readers and concurrent saves
        // never see a half-written journey.
        val temp = Files.createTempFile(root, ".${journey.name}-", ".tmp")
        try {
            temp.writeText(journey.toYaml())
            // One swap at a time: on Windows, two moves onto the same file deny each other.
            synchronized(swapLock) { swapIn(temp, file) }
        } finally {
            Files.deleteIfExists(temp)
        }
        return file.toString()
    }

    private val swapLock = Any()

    private fun swapIn(temp: Path, file: Path) {
        var attempt = 0
        while (true) {
            try {
                try {
                    Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (e: AtomicMoveNotSupportedException) {
                    Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
                }
                return
            } catch (e: AccessDeniedException) {
                // Windows refuses to replace a file that a reader has open: wait for it briefly.
                if (++attempt >= 20) throw e
                Thread.sleep(50)
            }
        }
    }

    override fun delete(name: String) {
        val file = path(name)
        if (!file.exists()) throw JourneyException("no journey named '$name'")
        file.deleteExisting()
    }
}
