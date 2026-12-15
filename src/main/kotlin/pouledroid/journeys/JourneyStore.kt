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
    fun list(): List<Journey>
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

    override fun list(): List<Journey> {
        if (!root.exists()) return emptyList()
        return root.listDirectoryEntries("*.yaml").sorted().mapNotNull { file ->
            try {
                Journey.fromYaml(file.readText(), name = file.nameWithoutExtension)
            } catch (e: JourneyException) {
                null // one broken file must not hide the others
            }
        }
    }

    override fun get(name: String): Journey {
        val file = path(name)
        if (!file.exists()) {
            val known = list().joinToString(", ") { it.name }.ifEmpty { "none" }
            throw JourneyException("no journey named '$name' (known: $known)")
        }
        return Journey.fromYaml(file.readText(), name = name)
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
