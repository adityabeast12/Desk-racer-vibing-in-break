package com.example.render

import android.opengl.GLES20
import java.nio.Buffer
import java.nio.FloatBuffer
import java.nio.ShortBuffer

/**
 * Static vertex/index data living in GPU memory. Until v8 every mesh was drawn from client-side
 * arrays, so the driver copied all vertices again for every draw call of every frame; with shadow
 * and reflection passes that copy would have tripled. Uploaded lazily on first use and re-uploaded
 * after a GL context loss.
 */
class GpuBuffer(private val data: Buffer, private val bytes: Int, private val target: Int = GLES20.GL_ARRAY_BUFFER) {
    private val id = IntArray(1)
    private var gen = -1

    constructor(b: FloatBuffer) : this(b, b.capacity() * 4)
    constructor(b: ShortBuffer) : this(b, b.capacity() * 2, GLES20.GL_ELEMENT_ARRAY_BUFFER)

    fun bind() {
        if (gen != generation) {
            GLES20.glGenBuffers(1, id, 0)
            GLES20.glBindBuffer(target, id[0])
            data.position(0)
            GLES20.glBufferData(target, bytes, data, GLES20.GL_STATIC_DRAW)
            gen = generation
        } else {
            GLES20.glBindBuffer(target, id[0])
        }
    }

    fun delete() {
        if (gen == generation) GLES20.glDeleteBuffers(1, id, 0)
        gen = -1
    }

    companion object {
        /** Bumped when the GL context is recreated: every older buffer id is dead. */
        var generation = 0
        fun unbind() {
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
            GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, 0)
        }
    }
}
