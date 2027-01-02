package io.github.mochilabs.mixer

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Reusable direct buffer pair caching both the [ByteBuffer] (passed to JNI
 * `GetDirectBufferAddress`) and its native-order [FloatBuffer] view so hot
 * audio paths never allocate or recreate views per chunk.
 */
internal class DirectFloatBuffer(val capacityFloats: Int) {
    init {
        require(capacityFloats >= 0) { "capacityFloats must be >= 0" }
    }

    val bytes: ByteBuffer = ByteBuffer
        .allocateDirect(Math.multiplyExact(capacityFloats, Float.SIZE_BYTES))
        .order(ByteOrder.nativeOrder())

    val floats: FloatBuffer = bytes.asFloatBuffer()

    fun reset() {
        floats.clear()
    }
}
