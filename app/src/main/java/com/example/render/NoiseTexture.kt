package com.example.render

import android.opengl.GLES20
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/**
 * One 256x256 tileable RGBA noise texture, generated at start-up (no asset): R broad fractal noise,
 * G blotchier fractal noise, B fine grain, A cell noise (stains, puddles). Every procedural effect
 * samples this one texture at different scales, which is far cheaper on a phone than evaluating
 * noise in the shader.
 */
object NoiseTexture {
    const val SIZE = 256

    fun pixels(): ByteBuffer {
        val n = SIZE
        fun hash(x: Int, y: Int, s: Int): Float {
            var h = x * 374761393 + y * 668265263 + s * 1274126177
            h = (h xor (h ushr 13)) * 1274126177
            return ((h xor (h ushr 16)) and 0xFFFF) / 65535f
        }
        fun value(x: Float, y: Float, period: Int, s: Int): Float {
            val xi = x.toInt(); val yi = y.toInt()
            val fx = x - xi; val fy = y - yi
            val u = fx * fx * (3f - 2f * fx); val v = fy * fy * (3f - 2f * fy)
            val a = hash(xi % period, yi % period, s); val b = hash((xi + 1) % period, yi % period, s)
            val c = hash(xi % period, (yi + 1) % period, s); val d = hash((xi + 1) % period, (yi + 1) % period, s)
            return a + (b - a) * u + (c - a) * v + (a - b - c + d) * u * v
        }
        fun fbm(px: Int, py: Int, start: Int, oct: Int, s: Int): Float {
            var sum = 0f; var amp = 0.5f; var norm = 0f; var per = start
            for (o in 0 until oct) {
                sum += amp * value(px * per / n.toFloat(), py * per / n.toFloat(), per, s + o)
                norm += amp; amp *= 0.55f; per *= 2
            }
            return sum / norm
        }
        val cells = 9
        val cx = FloatArray(cells * cells) { hash(it, 7, 91) }
        val cy = FloatArray(cells * cells) { hash(it, 13, 57) }
        val out = ByteBuffer.allocateDirect(n * n * 4).order(ByteOrder.nativeOrder())
        fun put(f: Float) { out.put((f.coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()) }
        for (y in 0 until n) for (x in 0 until n) {
            put((fbm(x, y, 3, 5, 11) - 0.5f) * 1.7f + 0.5f)
            put((fbm(x, y, 7, 5, 37) - 0.5f) * 1.8f + 0.5f)
            put(hash(x, y, 71) * 0.55f + fbm(x, y, 64, 2, 53) * 0.45f)
            // distance to the nearest cell centre, warped a little so stains aren't circles
            val gx = x * cells / n.toFloat() + (fbm(x, y, 8, 3, 5) - 0.5f) * 1.1f + cells
            val gy = y * cells / n.toFloat() + (fbm(x, y, 8, 3, 23) - 0.5f) * 1.1f + cells
            var best = 9f
            for (dy in -1..1) for (dx in -1..1) {
                val ix = gx.toInt() + dx; val iy = gy.toInt() + dy
                val k = (iy % cells) * cells + ix % cells
                val ex = ix + cx[k] - gx; val ey = iy + cy[k] - gy
                val d = ex * ex + ey * ey
                if (d < best) best = d
            }
            put(1f - sqrt(best) * 1.15f)
        }
        out.position(0)
        return out
    }

    fun create(): Int {
        val id = IntArray(1)
        GLES20.glGenTextures(1, id, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id[0])
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, SIZE, SIZE, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels())
        GLES20.glGenerateMipmap(GLES20.GL_TEXTURE_2D)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR_MIPMAP_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_REPEAT)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_REPEAT)
        return id[0]
    }
}
