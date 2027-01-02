package io.github.mochilabs.mixer

import java.lang.ref.Cleaner

/**
 * Shared native handle for an immutable [HrirSet]'s partitioned FFT spectra (`Arc<HrirIrData>`).
 * Registered with [Cleaner] so replacing a cached WAV in [HrtfLibrary] releases the Rust `Arc`
 * when unreachable, while live [NativeHrirStage] instances keep their own cloned `Arc` alive.
 */
internal class NativeHrirDataRef private constructor(
    val handle: NativeHandle,
) : AutoCloseable {
    private val cleanable: Cleaner.Cleanable = CLEANER.register(this, CleanAction(handle))

    private class CleanAction(private val handle: NativeHandle) : Runnable {
        override fun run() = handle.close()
    }

    override fun close() = cleanable.clean()

    companion object {
        private val CLEANER: Cleaner = Cleaner.create()

        fun create(responses: Array<FloatArray>, speakers: Int, gain: Float): NativeHrirDataRef? {
            val lengths = IntArray(responses.size) { responses[it].size }
            val total = lengths.sum()
            val flat = FloatArray(total)
            var pos = 0
            for (r in responses) {
                r.copyInto(flat, pos)
                pos += r.size
            }
            val ptr = NativeSpatialBridge.nativeCreateHrirData(flat, lengths, speakers, gain)
            if (ptr == 0L) {
                val err = NativeError.describe(NativeBridge.nativeLastError())
                NativeLog.warn("spatial.hrir", "could not prepare impulse responses ($speakers speakers): $err; using Kotlin for this HRTF")
                return null
            }
            return NativeHrirDataRef(NativeHandle(ptr) { NativeSpatialBridge.nativeDestroyHrirData(it) })
        }
    }
}

/**
 * Common [SpatialStage] wrapper for native Rust spatial stages, managing a pre-allocated planar
 * [DirectFloatBuffer], lock-free [NativeHandle] lifetime + [Cleaner] guard, and seamless fallback
 * to a lazily instantiated Kotlin [SpatialStage] on any native failure.
 */
internal abstract class NativeSpatialStageBase(
    override val primeSamples: Int,
    private val handle: NativeHandle,
    private val label: String,
    private val guildId: Long?,
    private val fallbackFactory: () -> SpatialStage,
) : SpatialStage {
    private val directBuf = DirectFloatBuffer(SpatialRenderer.MAX_BLOCK * 2)
    private val cleanable: Cleaner.Cleanable = CLEANER.register(this, CleanAction(handle))

    @Volatile
    private var nativeFailed = false
    private var fallbackStage: SpatialStage? = null

    private class CleanAction(private val handle: NativeHandle) : Runnable {
        override fun run() = handle.close()
    }

    private fun fallback(): SpatialStage = fallbackStage ?: fallbackFactory().also { fallbackStage = it }

    override fun reset() {
        if (nativeFailed) {
            fallback().reset()
            return
        }
        val rc = handle.withHandle(NativeError.INVALID_HANDLE.code) { ptr ->
            NativeSpatialBridge.nativeSpatialReset(ptr)
        }
        if (rc != NativeError.OK.code && !handle.isClosed) {
            tripFallback(rc)
            fallback().reset()
        }
    }

    override fun process(left: FloatArray, right: FloatArray, off: Int, n: Int, from: Float, to: Float) {
        if (n <= 0) return
        if (nativeFailed) {
            fallback().process(left, right, off, n, from, to)
            return
        }
        if (n > SpatialRenderer.MAX_BLOCK) {
            var done = 0
            while (done < n) {
                val step = minOf(SpatialRenderer.MAX_BLOCK, n - done)
                val f = from + (to - from) * done / n
                val t = from + (to - from) * (done + step) / n
                process(left, right, off + done, step, f, t)
                done += step
            }
            return
        }

        val rc = handle.withHandle(NativeError.INVALID_HANDLE.code) { ptr ->
            val fb = directBuf.floats
            fb.clear()
            fb.put(left, off, n)
            fb.put(right, off, n)
            val code = NativeSpatialBridge.nativeSpatialProcess(ptr, directBuf.bytes, n, from, to)
            if (code >= 0) {
                fb.rewind()
                fb.get(left, off, n)
                fb.get(right, off, n)
            }
            code
        }
        if (rc > 0) reportRepair(rc)
        if (rc >= 0 || handle.isClosed) return

        tripFallback(rc)
        fallback().process(left, right, off, n, from, to)
    }

    internal fun processDirectForTest(buf: DirectFloatBuffer, samples: Int): Int =
        handle.withHandle(NativeError.INVALID_HANDLE.code) { ptr ->
            NativeSpatialBridge.nativeSpatialProcess(ptr, buf.bytes, samples, 0.7f, 0.7f)
        }

    internal fun simulateNativeFailureForTest(code: Int = NativeError.INTERNAL.code) {
        tripFallback(code)
    }

    private fun reportRepair(flags: Int) {
        if (flags and NativeSpatialBridge.REPAIRED_INPUT != 0) {
            NativeLog.warn("spatial.input", "$label got NaN or infinite samples on guild $guildId; replaced them with silence")
        }
        if (flags and NativeSpatialBridge.REPAIRED_STATE != 0) {
            NativeLog.warn("spatial.state", "$label rendered invalid audio on guild $guildId; reset the stage")
        }
    }

    private fun tripFallback(rc: Int) {
        if (!nativeFailed) {
            nativeFailed = true
            NativeLog.warn(
                "spatial.process",
                "$label failed on guild $guildId: ${NativeError.describe(rc)}; using Kotlin for this stage",
            )
            if (rc == NativeError.PANIC.code) {
                MixerNativeLoader.disableGlobally("spatial_panic:$label")
            }
            cleanable.clean()
        }
    }

    override fun close() {
        cleanable.clean()
        fallbackStage?.close()
    }

    companion object {
        private val CLEANER: Cleaner = Cleaner.create()
    }
}

internal class NativeFocusStage private constructor(
    handle: NativeHandle,
    preset: FocusPreset,
    tone: Boolean,
    makeup: Float,
    guildId: Long?,
) : NativeSpatialStageBase(
    primeSamples = FocusStage.LATENCY + PartitionedConvolver.BLOCK,
    handle = handle,
    label = "FocusStage(${preset.wireName})",
    guildId = guildId,
    fallbackFactory = { FocusStage(preset, tone, makeup) },
) {
    companion object {
        fun createOrFallback(preset: FocusPreset, tone: Boolean, guildId: Long? = null): SpatialStage {
            val makeup = FocusStage.makeupFor(preset, tone)
            val sidesRef = FocusStage.SIDES.nativeRefOrNull() ?: return FocusStage(preset, tone, makeup)
            val ptr = sidesRef.handle.withHandle(0L) { sidesPtr ->
                NativeSpatialBridge.nativeCreateFocusStage(preset.ordinal, tone, makeup, sidesPtr)
            }
            if (ptr == 0L) {
                val err = NativeError.describe(NativeBridge.nativeLastError())
                NativeLog.warn("spatial.create", "could not create FocusStage(${preset.wireName}) for guild $guildId: $err; using Kotlin")
                return FocusStage(preset, tone, makeup)
            }
            val handle = NativeHandle(ptr) { NativeSpatialBridge.nativeDestroySpatialStage(it) }
            NativeLog.debug { "created FocusStage(${preset.wireName}) for guild $guildId" }
            return NativeFocusStage(handle, preset, tone, makeup, guildId)
        }
    }
}

internal class NativeHrirStage private constructor(
    handle: NativeHandle,
    set: HrirSet,
    guildId: Long?,
) : NativeSpatialStageBase(
    primeSamples = PartitionedConvolver.BLOCK * (3 + (if (set.speakers == SurroundUpmixer.SPEAKERS) SurroundUpmixer.LATENCY_BLOCKS else 0)),
    handle = handle,
    label = "HrirStage(${set.speakers}ch)",
    guildId = guildId,
    fallbackFactory = { HrirStage(set) },
) {
    companion object {
        fun createOrFallback(set: HrirSet, guildId: Long? = null): SpatialStage {
            val dataRef = set.nativeRefOrNull() ?: return HrirStage(set)
            val ptr = dataRef.handle.withHandle(0L) { dataPtr ->
                NativeSpatialBridge.nativeCreateHrirStage(dataPtr)
            }
            if (ptr == 0L) {
                val err = NativeError.describe(NativeBridge.nativeLastError())
                NativeLog.warn("spatial.create", "could not create HrirStage(${set.speakers}ch) for guild $guildId: $err; using Kotlin")
                return HrirStage(set)
            }
            val handle = NativeHandle(ptr) { NativeSpatialBridge.nativeDestroySpatialStage(it) }
            NativeLog.debug { "created HrirStage(${set.speakers}ch) for guild $guildId" }
            return NativeHrirStage(handle, set, guildId)
        }
    }
}
