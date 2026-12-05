package ua.offlineautonav.vision

import java.nio.ByteBuffer

/** JNI-міст до C++ модуля зору (libouanvision). */
object NativeVision {
    val loaded: Boolean = try {
        System.loadLibrary("oanvision")
        true
    } catch (t: Throwable) {
        false
    }

    external fun create(): Long
    external fun release(handle: Long)

    external fun processFlow(
        handle: Long, y: ByteBuffer, u: ByteBuffer, v: ByteBuffer,
        width: Int, height: Int, yRowStride: Int, uvRowStride: Int, uvPixelStride: Int,
        rotation: Int, out: FloatArray
    ): Boolean

    external fun detectRedCircles(
        y: ByteBuffer, u: ByteBuffer, v: ByteBuffer,
        width: Int, height: Int, yRowStride: Int, uvRowStride: Int, uvPixelStride: Int,
        out: FloatArray, maxCount: Int
    ): Int
}
