package io.github.mochilabs.mixer

import org.slf4j.LoggerFactory
import java.io.File
import kotlin.math.exp
import kotlin.math.log2
import kotlin.math.pow

/**
 * The HRTFs guilds can choose by name: the built-in head model, the sets bundled in the JAR, and every WAV
 * in the server's HRTF folder (file name without `.wav`; it wins over a bundled set of the same name).
 *
 * Names are only ever matched against [list], never turned into a path, so a request cannot reach other
 * files. The folder is read on each call: new files work without a restart. Sets load on first use and
 * are shared by all guilds. Loading blocks, so keep it off the audio thread and out of the guild lock.
 */
class HrtfLibrary(private val dir: File) {
    enum class Source(val wireName: String) { BUILTIN("builtin"), BUNDLED("bundled"), FOLDER("folder") }

    class Entry internal constructor(val name: String, val source: Source, internal val file: File? = null)

    /** A loaded choice; [set] is null for the built-in model. */
    class Selection internal constructor(val name: String, internal val set: HrirSet?)

    private class Cached(val stamp: String, val set: HrirSet)

    private val cache = HashMap<String, Cached>()

    fun list(): List<Entry> {
        val files = dir.listFiles { f -> f.isFile && !f.isHidden && f.extension.equals("wav", ignoreCase = true) }
            .orEmpty()
            .filter { !it.nameWithoutExtension.equals(MODEL, ignoreCase = true) }
            .sortedBy { it.name }
            .map { Entry(it.nameWithoutExtension, Source.FOLDER, it) }
            .distinctBy { it.name }
        val taken = files.map { it.name }.toSet()
        return listOf(Entry(MODEL, Source.BUILTIN)) +
            BUNDLED.filter { it !in taken }.map { Entry(it, Source.BUNDLED) } + files
    }

    /** Finds and loads [name]. Throws [IllegalArgumentException] with a client-safe reason if that fails. */
    fun select(name: String): Selection {
        val entries = list()
        val entry = entries.firstOrNull { it.name == name } ?: entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
            ?: throw IllegalArgumentException("Unknown HRTF '$name' (see GET /mixer/hrtfs)")
        if (entry.source == Source.BUILTIN) return Selection(MODEL, null)
        return Selection(entry.name, load(entry))
    }

    /** The configured default; an unusable one is logged and replaced by the model, so it never stops the server. */
    fun selectOrModel(name: String): Selection = try {
        select(name.ifBlank { MODEL })
    } catch (e: IllegalArgumentException) {
        log.warn("cannot use the configured spatial HRTF ({}); using the built-in head model", e.message)
        Selection(MODEL, null)
    }

    @Synchronized
    private fun load(entry: Entry): HrirSet {
        val file = entry.file
        val stamp = if (file == null) "bundled" else "${file.length()}:${file.lastModified()}"
        cache[entry.name]?.takeIf { it.stamp == stamp }?.let { return it.set }
        val set = try {
            if (file != null) HrirSet.load(fileBytes(file)) else HrirSet.load(bundledBytes(entry.name), VOICINGS[entry.name])
        } catch (e: Exception) {
            log.warn("HRTF {} failed to load", entry.name, e)
            val reason = if (e is IllegalArgumentException) e.message else "the file cannot be read"
            throw IllegalArgumentException("HRTF '${entry.name}' is not usable: $reason")
        }
        log.info("HRTF {} loaded ({}, {} speakers)", entry.name, entry.source.wireName, set.speakers)
        cache[entry.name] = Cached(stamp, set)
        return set
    }

    private fun fileBytes(file: File): ByteArray {
        require(file.length() <= MAX_FILE_BYTES) { "the file is larger than 64 MB" }
        return file.readBytes()
    }

    private fun bundledBytes(name: String): ByteArray =
        checkNotNull(HrtfLibrary::class.java.getResourceAsStream("/mixer-hrtf/$name.wav")) { "missing resource" }
            .use { it.readBytes() }

    companion object {
        /** Name of the built-in head model. */
        const val MODEL = "aura"

        /** Resources under `/mixer-hrtf`; NOTICE.txt there has their sources and licences. */
        internal val BUNDLED = listOf("natural", "vivid", "lounge", "room", "direct", "compact")

        /** Bundled sets with a tone of their own: `vivid` clears low mids and opens up the top. */
        private val VOICINGS = mapOf<String, (Double) -> Double>(
            "vivid" to { hz -> -1.5 * bump(hz, 320.0, 0.8) + 0.8 * bump(hz, 3000.0, 0.7) + 2.5 / (1 + (7000.0 / (hz + 1)).pow(3)) },
        )

        /** A bell of height 1 at [center], [octaves] wide to each side. */
        private fun bump(hz: Double, center: Double, octaves: Double) = exp(-0.5 * (log2((hz + 1) / center) / octaves).pow(2))

        private const val MAX_FILE_BYTES = 64L * 1024 * 1024
        private val log = LoggerFactory.getLogger(HrtfLibrary::class.java)
    }
}
