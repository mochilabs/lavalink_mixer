package io.github.mochilabs.mixer

import com.sedmelluq.discord.lavaplayer.filter.FloatPcmAudioFilter
import java.lang.ref.Cleaner
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.LongBuffer

/**
 * Pitch-preserving native multichannel SIMD WSOLA timescale filter backed by
 * `mixer-native` (`src/timescale/`).
 *
 * Uses preallocated planar [DirectFloatBuffer]s and a 24-byte native-order
 * metadata buffer (`[outFrames, consumedSourceMilliSamples, hasMore]`) so audio
 * chunks execute with zero heap allocations and report exact consumed source
 * sample progress per emitted chunk.
 */
internal class NativeTimescaleFilter private constructor(
    private val downstream: FloatPcmAudioFilter,
    private val channels: Int,
    private val handle: NativeHandle,
) : TimescaleControlFilter {

    private val inBuf = DirectFloatBuffer(MAX_IN_FRAMES * channels)
    private val outBuf = DirectFloatBuffer(MAX_OUT_FRAMES * channels)
    private val metaBuf: ByteBuffer = ByteBuffer
        .allocateDirect(META_LONGS * Long.SIZE_BYTES)
        .order(ByteOrder.nativeOrder())
    private val metaLongs: LongBuffer = metaBuf.asLongBuffer()
    private val planarOut = Array(channels) { FloatArray(MAX_OUT_FRAMES) }
    private val cleanable: Cleaner.Cleanable = CLEANER.register(this, CleanAction(handle))

    /**
     * Exact source progress, in milli-samples, of the chunk currently passed to [downstream].
     * Negative when the chunk contains a backward splice.
     */
    var lastEmittedSourceMilliSamples: Long = 0L
        private set

    @Volatile
    internal var injectErrorForTest: Int = 0

    private class CleanAction(private val handle: NativeHandle) : Runnable {
        override fun run() = handle.close()
    }

    override fun setSpeed(speed: Double) {
        val rc = handle.withHandle(NativeError.INVALID_HANDLE.code) { ptr ->
            NativeTimescaleBridge.nativeSetSpeed(ptr, speed)
        }
        checkCode(rc, "setSpeed")
    }

    override fun process(input: Array<FloatArray>, offset: Int, length: Int) {
        if (length <= 0) return
        require(input.isNotEmpty()) { "input must have at least 1 channel" }
        val injected = injectErrorForTest
        if (injected < 0) {
            injectErrorForTest = 0
            checkCode(injected, "process")
        }

        var pos = offset
        var remaining = length
        while (remaining > 0) {
            val chunk = minOf(remaining, MAX_IN_FRAMES)
            val fb = inBuf.floats
            fb.clear()
            for (c in 0 until channels) {
                val src = input[minOf(c, input.size - 1)]
                fb.position(c * chunk)
                fb.put(src, pos, chunk)
            }
            var rc = handle.withHandle(NativeError.INVALID_HANDLE.code) { ptr ->
                NativeTimescaleBridge.nativeProcess(
                    ptr,
                    inBuf.bytes,
                    chunk,
                    chunk,
                    outBuf.bytes,
                    MAX_OUT_FRAMES,
                    metaBuf,
                )
            }
            checkCode(rc, "process")
            emitFromBuffer()

            while (rc == 1) {
                rc = handle.withHandle(NativeError.INVALID_HANDLE.code) { ptr ->
                    NativeTimescaleBridge.nativeDrain(
                        ptr,
                        outBuf.bytes,
                        MAX_OUT_FRAMES,
                        metaBuf,
                    )
                }
                checkCode(rc, "drain")
                emitFromBuffer()
            }

            pos += chunk
            remaining -= chunk
        }
    }

    private fun emitFromBuffer() {
        val outFrames = metaLongs.get(0).toInt()
        val srcMilli = metaLongs.get(1)
        if (outFrames <= 0) return
        val fb = outBuf.floats
        for (c in 0 until channels) {
            fb.position(c * MAX_OUT_FRAMES)
            fb.get(planarOut[c], 0, outFrames)
        }
        lastEmittedSourceMilliSamples = srcMilli
        downstream.process(planarOut, 0, outFrames)
    }

    override fun seekPerformed(requestedTime: Long, providedTime: Long) {
        val rc = handle.withHandle(NativeError.INVALID_HANDLE.code) { ptr ->
            NativeTimescaleBridge.nativeReset(ptr)
        }
        if (rc < 0 && !handle.isClosed) {
            checkCode(rc, "reset")
        }
    }

    override fun flush() {
        var rc = handle.withHandle(NativeError.INVALID_HANDLE.code) { ptr ->
            NativeTimescaleBridge.nativeFlush(ptr, outBuf.bytes, MAX_OUT_FRAMES, metaBuf)
        }
        checkCode(rc, "flush")
        emitFromBuffer()
        while (rc == 1) {
            rc = handle.withHandle(NativeError.INVALID_HANDLE.code) { ptr ->
                NativeTimescaleBridge.nativeDrain(ptr, outBuf.bytes, MAX_OUT_FRAMES, metaBuf)
            }
            checkCode(rc, "flushDrain")
            emitFromBuffer()
        }
    }

    override fun close() {
        cleanable.clean()
    }

    private fun checkCode(rc: Int, op: String) {
        if (rc >= 0 || handle.isClosed) return
        val err = NativeError.fromCode(rc)
        if (err == NativeError.PANIC) {
            MixerNativeLoader.disableGlobally("timescale_panic:$op")
        }
        throw IllegalStateException("Native timescale $op failed (${NativeError.describe(rc)})")
    }

    companion object {
        const val MAX_IN_FRAMES = 4096
        const val MAX_OUT_FRAMES = 4096
        private const val META_LONGS = 3
        private val CLEANER: Cleaner = Cleaner.create()

        fun createOrNull(
            downstream: FloatPcmAudioFilter,
            channels: Int,
            sampleRate: Int,
        ): NativeTimescaleFilter? {
            if (channels <= 0 || sampleRate <= 0) return null
            val ptr = try {
                NativeTimescaleBridge.nativeCreate(channels, sampleRate)
            } catch (t: Throwable) {
                NativeLog.warn(
                    "timescale.create",
                    "could not create the time-stretcher: ${t.message ?: t.javaClass.simpleName}; using SoundTouch",
                    t,
                )
                return null
            }
            if (ptr == 0L) {
                val err = NativeError.describe(NativeBridge.nativeLastError())
                NativeLog.warn(
                    "timescale.create",
                    "could not create the time-stretcher ($channels ch, $sampleRate Hz): $err; using SoundTouch",
                )
                return null
            }
            NativeLog.debug { "created time-stretcher ($channels ch, $sampleRate Hz)" }
            val handle = NativeHandle(ptr) { NativeTimescaleBridge.nativeDestroy(it) }
            return NativeTimescaleFilter(downstream, channels, handle)
        }
    }
}
