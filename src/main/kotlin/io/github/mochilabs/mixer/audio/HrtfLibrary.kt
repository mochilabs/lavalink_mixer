package io.github.mochilabs.mixer

import org.slf4j.LoggerFactory
import java.io.File

/**
 * What guilds can choose by name: the built-in head model, the [FocusPreset]s, and every WAV in the server's HRTF
 * folder (file name without `.wav`; a file named like a built-in one is ignored).
 *
 * Names are only ever matched against [list], never turned into a path, so a request cannot reach other
 * files. The folder is read on each call: new files work without a restart. Sets load on first use and
 * are shared by all guilds. Loading blocks, so keep it off the audio thread and out of the guild lock.
 */
class HrtfLibrary(private val dir: File) {
    enum class Source(val wireName: String) { BUILTIN("builtin"), FOLDER("folder") }

    class Entry internal constructor(val name: String, val source: Source, internal val file: File? = null)

    /** A loaded choice; [engine] is null for the built-in model. */
    class Selection internal constructor(val name: String, internal val engine: SpatialEngine?)

    private class Cached(val stamp: String, val set: HrirSet)

    private val cache = HashMap<String, Cached>()

    fun list(): List<Entry> {
        val files = dir.listFiles { f -> f.isFile && !f.isHidden && f.extension.equals("wav", ignoreCase = true) }
            .orEmpty()
            .filter { f -> BUILTIN.none { it.equals(f.nameWithoutExtension, ignoreCase = true) } }
            .sortedBy { it.name }
            .map { Entry(it.nameWithoutExtension, Source.FOLDER, it) }
            .distinctBy { it.name }
        return BUILTIN.map { Entry(it, Source.BUILTIN) } + files
    }

    /** Finds and loads [name]. Throws [IllegalArgumentException] with a client-safe reason if that fails. */
    fun select(name: String): Selection {
        val entries = list()
        val entry = entries.firstOrNull { it.name == name } ?: entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
            ?: throw IllegalArgumentException("Unknown HRTF '$name' (see GET /mixer/hrtfs)")
        val file = entry.file ?: return Selection(entry.name, FocusPreset.entries.firstOrNull { it.wireName == entry.name })
        return Selection(entry.name, load(entry.name, file))
    }

    /** The configured default; an unusable one is logged and replaced by the model, so it never stops the server. */
    fun selectOrModel(name: String): Selection = try {
        select(name.ifBlank { MODEL })
    } catch (e: IllegalArgumentException) {
        log.warn("cannot use the configured spatial HRTF ({}); using the built-in head model", e.message)
        Selection(MODEL, null)
    }

    @Synchronized
    private fun load(name: String, file: File): HrirSet {
        val stamp = "${file.length()}:${file.lastModified()}"
        cache[name]?.takeIf { it.stamp == stamp }?.let { return it.set }
        val set = try {
            HrirSet.load(fileBytes(file))
        } catch (e: Exception) {
            log.warn("HRTF {} failed to load", name, e)
            val reason = if (e is IllegalArgumentException) e.message else "the file cannot be read"
            throw IllegalArgumentException("HRTF '$name' is not usable: $reason")
        }
        log.info("HRTF {} loaded ({} speakers)", name, set.speakers)
        cache[name] = Cached(stamp, set)
        return set
    }

    private fun fileBytes(file: File): ByteArray {
        require(file.length() <= MAX_FILE_BYTES) { "the file is larger than 64 MB" }
        return file.readBytes()
    }

    companion object {
        /** Name of the built-in head model. */
        const val MODEL = "aura"

        internal val BUILTIN = listOf(MODEL) + FocusPreset.entries.map { it.wireName }

        private const val MAX_FILE_BYTES = 64L * 1024 * 1024
        private val log = LoggerFactory.getLogger(HrtfLibrary::class.java)
    }
}
