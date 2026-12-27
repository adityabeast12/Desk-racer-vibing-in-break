package com.example.render

import android.opengl.GLES20
import android.opengl.GLES30
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * v8 off-screen passes: shadow map, mirrored scene, MSAA scene target, low-res light shafts, bloom
 * and the final composite. Everything stays 8-bit: the lit shader already tone-maps, and the scene's
 * alpha channel carries the glow mask, so bloom touches emissive objects only and no HDR target is
 * needed (a big bandwidth saving on phones).
 */
class PostFx {
    class Target(val fbo: Int, val tex: Int, val w: Int, val h: Int, val depthTex: Int = 0)

    private val fbos = ArrayList<Int>(); private val texs = ArrayList<Int>(); private val rbs = ArrayList<Int>()
    private val one = IntArray(1)

    var defaultFbo = 0
    private var w = 0; private var h = 0; private var samples = -1; private var tier = -1; private var wantDepth = false
    private var msFbo = 0
    var scene: Target? = null; private set
    var shadow: Target? = null; private set
    var mirror: Target? = null; private set
    var mirrorMips = 0; private set
    private var fogT: Target? = null
    private var fogBlur: Target? = null
    private val bloomT = ArrayList<Target>()
    val hasDepth: Boolean get() = wantDepth

    private class Progs(tier: Int, depth: Boolean) {
        private val d = "#version 300 es\n#define TIER $tier\n" + (if (depth) "#define HAS_DEPTH 1\n" else "")
        val fog = Prog(d + FOG_FS); val fogBlur = Prog(d + FOG_BLUR_FS)
        val bright = Prog(d + BRIGHT_FS); val down = Prog(d + DOWN_FS); val up = Prog(d + UP_FS)
        val depthTest = Prog(d + DEPTH_TEST_FS)
        val final = Prog(d + FINAL_FS); val finalBlur = Prog(d + "#define MOTION 1\n" + FINAL_FS)
        val ok = listOf(fog, fogBlur, bright, down, up, final, finalBlur).all { it.id != 0 }
    }
    private val progs = HashMap<Int, Progs>()
    /** Compile a tier's shaders ahead of time, so switching presets mid-race doesn't hitch. */
    fun warm(tier: Int) { val d = depthFor(tier); progs.getOrPut(key(tier, d)) { Progs(tier, d) } }
    private fun key(tier: Int, depth: Boolean) = tier * 2 + (if (depth) 1 else 0)
    private fun depthFor(tier: Int) = tier >= 2 && fallback < 1

    /**
     * Drivers differ in what they accept for multisample resolves. 0 = everything, 1 = no depth copy
     * (fog and blur use the desk plane instead), 2 = also no MSAA target, 3 = draw straight to the
     * screen. Raised by the checks below; never a black screen, at worst a plainer picture.
     */
    var fallback = 0; private set
    private var framesSinceCreate = 0
    private var rebuild = false
    private fun fallBack(why: String) {
        fallback++
        rebuild = true // targets are recreated on the next frame
        Log.e("DRPERF", "post fallback -> $fallback: $why")
    }
    private val fogP get() = progs[key(tier, wantDepth)]!!.fog; private val fogBlurP get() = progs[key(tier, wantDepth)]!!.fogBlur
    private val brightP get() = progs[key(tier, wantDepth)]!!.bright; private val downP get() = progs[key(tier, wantDepth)]!!.down; private val upP get() = progs[key(tier, wantDepth)]!!.up
    private val depthTestP get() = progs[key(tier, wantDepth)]!!.depthTest
    private val finalP get() = progs[key(tier, wantDepth)]!!.final; private val finalBlurP get() = progs[key(tier, wantDepth)]!!.finalBlur
    var ok = false; private set

    class Prog(fs: String) {
        val id = Shaders.compileProgram(QUAD_VS, fs)
        private val locs = HashMap<String, Int>()
        fun u(n: String): Int = locs.getOrPut(n) { GLES20.glGetUniformLocation(id, n) }
        fun use(): Prog { GLES20.glUseProgram(id); return this }
        fun tex(n: String, unit: Int, t: Int): Prog { GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t); GLES20.glUniform1i(u(n), unit); return this }
        fun f(n: String, x: Float): Prog { GLES20.glUniform1f(u(n), x); return this }
        fun f(n: String, x: Float, y: Float): Prog { GLES20.glUniform2f(u(n), x, y); return this }
        fun f(n: String, x: Float, y: Float, z: Float): Prog { GLES20.glUniform3f(u(n), x, y, z); return this }
        fun f(n: String, x: Float, y: Float, z: Float, w: Float): Prog { GLES20.glUniform4f(u(n), x, y, z, w); return this }
        fun m(n: String, m: FloatArray): Prog { GLES20.glUniformMatrix4fv(u(n), 1, false, m, 0); return this }
    }

    private val quad = GpuBuffer(Meshes.createFloatBuffer(floatArrayOf(-1f, -1f, 3f, -1f, -1f, 3f)))

    /** New GL context: every old id is gone. */
    fun onContext() {
        fbos.clear(); texs.clear(); rbs.clear(); bloomT.clear()
        scene = null; shadow = null; mirror = null; fogT = null; fogBlur = null; samples = -1; w = 0
        ok = false; progs.clear(); fallback = 0
    }

    private fun compile(t: Int) {
        val k = key(t, depthFor(t))
        val first = k !in progs
        warm(t)
        ok = progs[k]!!.ok
        if (!ok && first) Log.e("DRPERF", "post shaders failed to compile; post effects off")
    }

    /** (Re)creates the targets when the surface size or the preset changes. Returns false if unusable. */
    fun ensure(width: Int, height: Int, msaa: Int, tier: Int): Boolean {
        if (fallback >= 3) return false
        compile(tier)
        if (!ok) return false
        val depth = depthFor(tier)
        if (!rebuild && width == w && height == h && msaa == samples && tier == this.tier && depth == wantDepth) return true
        release()
        rebuild = false
        w = width; h = height; this.tier = tier; wantDepth = depth; framesSinceCreate = 0; depthChecked = false
        GLES20.glGetIntegerv(GLES30.GL_MAX_SAMPLES, one, 0)
        samples = msaa
        val s = if (fallback >= 2) 0 else minOf(msaa, one[0])
        scene = target(w, h, depth = true, linear = true)
        if (s > 1) {
            msFbo = genFbo()
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, msFbo)
            val c = genRb(); GLES20.glBindRenderbuffer(GLES20.GL_RENDERBUFFER, c)
            GLES30.glRenderbufferStorageMultisample(GLES20.GL_RENDERBUFFER, s, GLES30.GL_RGBA8, w, h)
            GLES20.glFramebufferRenderbuffer(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_RENDERBUFFER, c)
            val z = genRb(); GLES20.glBindRenderbuffer(GLES20.GL_RENDERBUFFER, z)
            GLES30.glRenderbufferStorageMultisample(GLES20.GL_RENDERBUFFER, s, GLES30.GL_DEPTH24_STENCIL8, w, h)
            GLES20.glFramebufferRenderbuffer(GLES20.GL_FRAMEBUFFER, GLES30.GL_DEPTH_STENCIL_ATTACHMENT, GLES20.GL_RENDERBUFFER, z)
            if (!complete("msaa")) msFbo = 0
        }
        val q = 4
        fogT = target(w / q, h / q, false, true); fogBlur = target(w / q, h / q, false, true)
        var bw = w / 4; var bh = h / 4
        repeat(if (tier >= 2) 4 else 3) { if (bw >= 8 && bh >= 8) { bloomT.add(target(bw, bh, false, true)); bw /= 2; bh /= 2 } }
        val ok = complete("bloom")
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, defaultFbo)
        return ok
    }

    private var shadowRes = 0
    fun ensureShadow(res: Int): Target? {
        if (shadow == null || shadowRes != res) {
            shadowRes = res
            val t = genTex(); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t)
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES30.GL_DEPTH_COMPONENT24, res, res, 0, GLES20.GL_DEPTH_COMPONENT, GLES20.GL_UNSIGNED_INT, null)
            param(GLES20.GL_LINEAR, GLES20.GL_LINEAR, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES30.GL_TEXTURE_COMPARE_MODE, GLES30.GL_COMPARE_REF_TO_TEXTURE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES30.GL_TEXTURE_COMPARE_FUNC, GLES20.GL_LEQUAL)
            val f = genFbo(); GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, f)
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_DEPTH_ATTACHMENT, GLES20.GL_TEXTURE_2D, t, 0)
            GLES30.glDrawBuffers(1, intArrayOf(0), 0)
            shadow = if (complete("shadow")) Target(f, 0, res, res, t) else null
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, defaultFbo)
        }
        return shadow
    }

    fun ensureMirror(mw: Int, mh: Int): Target? {
        val m = mirror
        if (m == null || m.w != mw || m.h != mh) {
            mirror = target(mw, mh, depth = true, linear = true, mips = true).takeIf { complete("mirror") }
            mirrorMips = 0; var s = minOf(mw, mh); while (s > 8) { s /= 2; mirrorMips++ }
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, defaultFbo)
        }
        return mirror
    }

    fun beginScene() {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, if (msFbo != 0) msFbo else scene!!.fbo)
        GLES20.glViewport(0, 0, w, h)
    }

    /** Averages the MSAA samples into the scene texture and tells the GPU not to write them back to RAM. */
    fun endScene(needDepth: Boolean) {
        val s = scene!!
        depthCopied = needDepth
        if (msFbo != 0) {
            GLES20.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, msFbo)
            GLES20.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, s.fbo)
            // two copies, not one: if a driver rejects the depth copy the picture must survive
            val check = framesSinceCreate < 3
            if (check) while (GLES20.glGetError() != GLES20.GL_NO_ERROR) { /* clear */ }
            GLES30.glBlitFramebuffer(0, 0, w, h, 0, 0, w, h, GLES20.GL_COLOR_BUFFER_BIT, GLES20.GL_NEAREST)
            if (check) GLES20.glGetError().let { if (it != GLES20.GL_NO_ERROR) fallBackTo(2, "colour resolve error 0x${it.toString(16)}") }
            if (needDepth) {
                GLES30.glBlitFramebuffer(0, 0, w, h, 0, 0, w, h, GLES20.GL_DEPTH_BUFFER_BIT, GLES20.GL_NEAREST)
                if (check) GLES20.glGetError().let { if (it != GLES20.GL_NO_ERROR) fallBackTo(1, "depth resolve error 0x${it.toString(16)}") }
            }
            GLES30.glInvalidateFramebuffer(GLES30.GL_READ_FRAMEBUFFER, 2, intArrayOf(GLES20.GL_COLOR_ATTACHMENT0, GLES30.GL_DEPTH_STENCIL_ATTACHMENT), 0)
        } else if (!needDepth) {
            GLES30.glInvalidateFramebuffer(GLES20.GL_FRAMEBUFFER, 1, intArrayOf(GLES30.GL_DEPTH_STENCIL_ATTACHMENT), 0)
        }
    }

    private fun fallBackTo(level: Int, why: String) { if (fallback < level) { fallback = level - 1; fallBack(why) } }

    private var depthCopied = false
    private var depthChecked = false
    /** Some drivers accept the depth copy, report no error and hand back zeros: sample it and see. */
    private fun depthLooksReal(depthTex: Int): Boolean {
        val t = fogT!!
        into(t)
        depthTestP.use().tex("uDepth", 0, depthTex)
        tri()
        for (i in 0 until 9) {
            probe.position(0)
            GLES20.glReadPixels(t.w * (1 + i % 3) / 4, t.h * (1 + i / 3) / 4, 1, 1, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, probe)
            // near plane 0.5, far 1400: anything a car length away is already past 0.8
            if ((probe.get(0).toInt() and 255) > 128) return true
        }
        return false
    }

    private val probe = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
    /** A few pixels of the finished frame, twice after the targets are (re)built: all pure black means a driver ate it. */
    private fun selfCheck() {
        framesSinceCreate++
        if (framesSinceCreate != 4 && framesSinceCreate != 30) return
        for (i in 0 until 9) {
            probe.position(0)
            GLES20.glReadPixels(w * (1 + i % 3) / 4, h * (1 + i / 3) / 4, 1, 1, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, probe)
            if (probe.get(0).toInt() or probe.get(1).toInt() or probe.get(2).toInt() != 0) return
        }
        fallBack("frame came out black")
    }

    /** What the composite needs to know about this frame. */
    class Frame {
        val invVp = FloatArray(16); val prevVp = FloatArray(16)
        val shadowMat = FloatArray(16)
        var camX = 0f; var camY = 0f; var camZ = 0f
        var lightX = 0f; var lightY = 1f; var lightZ = 0f
        var lampX = 0f; var lampY = 0f; var lampZ = 0f
        val lampRgb = FloatArray(3); val shaftRgb = FloatArray(3)
        var lampK = 0f; var shaftK = 0f
        var blur = 0f
        /** Player's kart on screen (uv centre + radii): never motion-blurred. */
        var kx = 0.5f; var ky = 0.35f; var krx = 0.14f; var kry = 0.22f
        var time = 0f; var noiseTex = 0; var fx = 0; var shadowOn = false
    }

    fun finish(fr: Frame) {
        val s = scene!!
        GLES20.glDisable(GLES20.GL_DEPTH_TEST); GLES20.glDisable(GLES20.GL_BLEND); GLES20.glDepthMask(false)
        quad.bind()
        GLES20.glEnableVertexAttribArray(0)
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, 0)

        if (wantDepth && depthCopied && !depthChecked) {
            depthChecked = true
            if (!depthLooksReal(s.depthTex)) fallBackTo(1, "depth copy came back empty")
        }
        val depthOk = wantDepth && fallback < 1
        val fog = fr.fx and Fx.FOG != 0 && (depthOk || !wantDepth)
        if (fog) {
            val t = fogT!!
            into(t)
            val p = fogP.use().tex("uNoise", 0, fr.noiseTex).m("uInvVp", fr.invVp).f("uCam", fr.camX, fr.camY, fr.camZ)
                .f("uLight", fr.lightX, fr.lightY, fr.lightZ).f("uLamp", fr.lampX, fr.lampY, fr.lampZ, fr.lampK)
                .f("uLampRgb", fr.lampRgb[0], fr.lampRgb[1], fr.lampRgb[2]).f("uShaft", fr.shaftRgb[0], fr.shaftRgb[1], fr.shaftRgb[2], fr.shaftK).f("uTime", fr.time)
            if (wantDepth) p.tex("uDepth", 1, s.depthTex)
            if (tier >= 3) { shadow?.let { p.tex("uShadowTex", 2, it.depthTex) }; p.m("uShadowMat", fr.shadowMat).f("uShadowOn", if (fr.shadowOn && shadow != null) 1f else 0f) }
            tri()
            into(fogBlur!!); fogBlurP.use().tex("uTex", 0, t.tex).f("uPx", 1f / t.w, 1f / t.h); tri()
        }
        val bloom = fr.fx and Fx.BLOOM != 0 && bloomT.isNotEmpty()
        if (bloom) {
            into(bloomT[0]); brightP.use().tex("uTex", 0, s.tex).f("uPx", 1f / s.w, 1f / s.h); tri()
            for (i in 1 until bloomT.size) { into(bloomT[i]); downP.use().tex("uTex", 0, bloomT[i - 1].tex).f("uPx", 1f / bloomT[i - 1].w, 1f / bloomT[i - 1].h); tri() }
            GLES20.glEnable(GLES20.GL_BLEND); GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE)
            for (i in bloomT.size - 2 downTo 0) {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, bloomT[i].fbo); GLES20.glViewport(0, 0, bloomT[i].w, bloomT[i].h)
                upP.use().tex("uTex", 0, bloomT[i + 1].tex).f("uPx", 1f / bloomT[i + 1].w, 1f / bloomT[i + 1].h); tri()
            }
            GLES20.glDisable(GLES20.GL_BLEND)
        }

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, defaultFbo)
        GLES20.glViewport(0, 0, w, h)
        val moving = fr.fx and Fx.MOTION_BLUR != 0 && fr.blur > 0.01f && (depthOk || !wantDepth)
        val p = (if (moving) finalBlurP else finalP).use().tex("uScene", 0, s.tex)
            .tex("uFog", 1, if (fog) fogBlur!!.tex else 0).tex("uBloom", 2, if (bloom) bloomT[0].tex else 0)
            .f("uAmount", if (fog) 1f else 0f, if (bloom) 1f else 0f)
        if (moving) {
            p.m("uInvVp", fr.invVp).m("uPrevVp", fr.prevVp).f("uCam", fr.camX, fr.camY, fr.camZ).f("uBlur", fr.blur).f("uKart", fr.kx, fr.ky, fr.krx, fr.kry)
            if (wantDepth) p.tex("uDepth", 3, s.depthTex)
        }
        tri()
        selfCheck()
        if (framesSinceCreate == 2) Log.i("DRPERF", "post ${w}x$h tier=$tier msaa=$samples depth=$wantDepth fallback=$fallback glError=0x${GLES20.glGetError().toString(16)}")
        GLES20.glDisableVertexAttribArray(0)
        GpuBuffer.unbind()
        // leave no render target bound as a texture: the next frame draws into them
        for (u in 3 downTo 0) { GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + u); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0) }
        GLES20.glEnable(GLES20.GL_DEPTH_TEST); GLES20.glEnable(GLES20.GL_BLEND); GLES20.glDepthMask(true)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
    }

    private fun into(t: Target) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, t.fbo); GLES20.glViewport(0, 0, t.w, t.h)
        GLES30.glInvalidateFramebuffer(GLES20.GL_FRAMEBUFFER, 1, intArrayOf(GLES20.GL_COLOR_ATTACHMENT0), 0)
    }
    private fun tri() = GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 3)

    private fun genFbo(): Int { GLES20.glGenFramebuffers(1, one, 0); fbos.add(one[0]); return one[0] }
    private fun genTex(): Int { GLES20.glGenTextures(1, one, 0); texs.add(one[0]); return one[0] }
    private fun genRb(): Int { GLES20.glGenRenderbuffers(1, one, 0); rbs.add(one[0]); return one[0] }
    private fun param(min: Int, mag: Int, wrap: Int) {
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, min); GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, mag)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, wrap); GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, wrap)
    }
    private fun complete(what: String): Boolean {
        val st = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        if (st != GLES20.GL_FRAMEBUFFER_COMPLETE) Log.e("DRPERF", "$what framebuffer incomplete 0x${st.toString(16)}")
        return st == GLES20.GL_FRAMEBUFFER_COMPLETE
    }
    private fun target(tw: Int, th: Int, depth: Boolean, linear: Boolean, mips: Boolean = false): Target {
        val ww = tw.coerceAtLeast(1); val hh = th.coerceAtLeast(1)
        val t = genTex(); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, ww, hh, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        if (mips) GLES20.glGenerateMipmap(GLES20.GL_TEXTURE_2D)
        param(if (mips) GLES20.GL_LINEAR_MIPMAP_LINEAR else GLES20.GL_LINEAR, GLES20.GL_LINEAR, GLES20.GL_CLAMP_TO_EDGE)
        var z = 0
        if (depth) {
            z = genTex(); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, z)
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES30.GL_DEPTH24_STENCIL8, ww, hh, 0, GLES30.GL_DEPTH_STENCIL, GLES30.GL_UNSIGNED_INT_24_8, null)
            param(GLES20.GL_NEAREST, GLES20.GL_NEAREST, GLES20.GL_CLAMP_TO_EDGE)
        }
        val f = genFbo(); GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, f)
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, t, 0)
        if (z != 0) GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES30.GL_DEPTH_STENCIL_ATTACHMENT, GLES20.GL_TEXTURE_2D, z, 0)
        return Target(f, t, ww, hh, z)
    }

    private fun release() {
        if (fbos.isNotEmpty()) GLES20.glDeleteFramebuffers(fbos.size, fbos.toIntArray(), 0)
        if (texs.isNotEmpty()) GLES20.glDeleteTextures(texs.size, texs.toIntArray(), 0)
        if (rbs.isNotEmpty()) GLES20.glDeleteRenderbuffers(rbs.size, rbs.toIntArray(), 0)
        fbos.clear(); texs.clear(); rbs.clear(); bloomT.clear(); msFbo = 0
        scene = null; shadow = null; mirror = null; fogT = null; fogBlur = null
    }

    companion object {
        const val QUAD_VS = """#version 300 es
precision highp float;
layout(location = 0) in vec2 aPos;
out vec2 vUv;
void main() { vUv = aPos * 0.5 + 0.5; gl_Position = vec4(aPos, 0.0, 1.0); }
"""
        /** Distance along the view ray: the real depth buffer on High/Ultra, the desk plane on Medium. */
        private const val DEPTH_FN = """
uniform mat4 uInvVp;
uniform vec3 uCam;
#ifdef HAS_DEPTH
uniform highp sampler2D uDepth;
#endif
vec3 worldAt(vec2 uv) {
#ifdef HAS_DEPTH
    vec4 p = uInvVp * vec4(uv * 2.0 - 1.0, textureLod(uDepth, uv, 0.0).r * 2.0 - 1.0, 1.0);
    return p.xyz / p.w;
#else
    vec4 p = uInvVp * vec4(uv * 2.0 - 1.0, 1.0, 1.0);
    vec3 d = normalize(p.xyz / p.w - uCam);
    float t = d.y < -0.001 ? min(uCam.y / -d.y, 500.0) : 500.0;
    return uCam + d * t;
#endif
}
"""
        private const val DEPTH_TEST_FS = """
precision highp float;
in vec2 vUv; out vec4 o;
uniform highp sampler2D uDepth;
void main() { o = vec4(textureLod(uDepth, vUv, 0.0).r); }
"""
        /** Quarter-resolution volumetrics: marched sunbeams through dusty air + closed-form lamp glow. */
        private const val FOG_FS = """
precision highp float;
precision mediump sampler2D;
in vec2 vUv;
out vec4 o;
uniform sampler2D uNoise;
uniform vec3 uLight;
uniform vec4 uLamp;     // xyz, w = strength
uniform vec3 uLampRgb;
uniform vec4 uShaft;    // rgb, w = strength
uniform float uTime;
#if TIER >= 3
uniform highp sampler2DShadow uShadowTex;
uniform mat4 uShadowMat;
uniform float uShadowOn;
#endif
""" + DEPTH_FN + """
void main() {
    vec3 end = worldAt(vUv);
    vec3 v = end - uCam;
    float dist = length(v);
    vec3 d = v / max(dist, 0.001);
    vec3 sum = vec3(0.0);
    if (uShaft.w > 0.0) {
#if TIER <= 1
        const int N = 6;
#elif TIER == 2
        const int N = 10;
#else
        const int N = 16;
#endif
        float reach = min(dist, 95.0);
        float jitter = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715))));
        float stepLen = reach / float(N);
        vec2 across = normalize(vec2(-uLight.z, uLight.x) + 1e-4);
        float acc = 0.0;
        for (int i = 0; i < N; i++) {
            vec3 p = uCam + d * (float(i) + jitter) * stepLen;
            // slide the point down the light onto the desk: a beam is constant along the light
            vec2 g = p.xz - uLight.xz * (p.y / max(uLight.y, 0.3));
            float u = dot(g, across);
            float beam = smoothstep(0.48, 0.60, textureLod(uNoise, vec2(u * 0.027, 0.37), 1.0).r)
                       * smoothstep(0.18, 0.50, textureLod(uNoise, vec2(0.11, dot(g, vec2(across.y, -across.x)) * 0.0045), 1.0).g);
            float dust = 0.55 + 0.9 * textureLod(uNoise, p.xz * 0.013 + vec2(uTime * 0.004, p.y * 0.017), 1.0).g;
            float dens = beam * dust * exp(-p.y * 0.016) * smoothstep(1.0, 7.0, (float(i) + jitter) * stepLen);
#if TIER >= 3
            if (uShadowOn > 0.5) {
                vec3 c = (uShadowMat * vec4(p, 1.0)).xyz;
                if (all(lessThan(abs(c.xy - 0.5), vec2(0.49)))) dens *= textureLod(uShadowTex, vec3(c.xy, c.z), 0.0);
            }
#endif
            acc += dens;
        }
        float cosT = dot(d, normalize(uLight));
        float phase = 0.45 + 0.75 * pow(max(cosT * 0.5 + 0.5, 0.0), 2.0);
        sum += uShaft.rgb * (1.0 - exp(-acc * stepLen * 0.042)) * phase * uShaft.w;
    }
    if (uLamp.w > 0.0) {
        // light scattered towards the eye by a point lamp, integrated exactly along the ray
        vec3 q = uCam - uLamp.xyz;
        float b = dot(d, q);
        float s = 1.0 / sqrt(max(dot(q, q) - b * b, 6.0));
        float l = s * (atan((dist + b) * s) - atan(b * s));
        sum += uLampRgb * min(l * uLamp.w, 0.9);
    }
    o = vec4(sum, 1.0);
}
"""
        private const val FOG_BLUR_FS = """
precision mediump float;
in vec2 vUv; out vec4 o;
uniform sampler2D uTex; uniform vec2 uPx;
void main() {
    // two rings wide enough to swallow the 4x4-ish dither of the march
    vec3 c = texture(uTex, vUv).rgb * 0.12;
    for (int i = 0; i < 4; i++) {
        vec2 a = vec2(cos(float(i) * 1.5708 + 0.46), sin(float(i) * 1.5708 + 0.46));
        c += texture(uTex, vUv + uPx * a * 1.6).rgb * 0.13;
        c += texture(uTex, vUv + uPx * a.yx * vec2(-3.1, 3.1)).rgb * 0.09;
    }
    o = vec4(c, 1.0);
}
"""
        /** Only pixels the lit shader marked as glowing (alpha) survive. */
        private const val BRIGHT_FS = """
precision mediump float;
in vec2 vUv; out vec4 o;
uniform sampler2D uTex; uniform vec2 uPx;
vec3 g(vec2 q) { vec4 c = texture(uTex, vUv + q * uPx); return c.rgb * c.a; }
void main() { o = vec4((g(vec2(-1.0, -1.0)) + g(vec2(1.0, -1.0)) + g(vec2(-1.0, 1.0)) + g(vec2(1.0, 1.0))) * 0.25, 1.0); }
"""
        private const val DOWN_FS = """
precision mediump float;
in vec2 vUv; out vec4 o;
uniform sampler2D uTex; uniform vec2 uPx;
void main() {
    vec3 c = texture(uTex, vUv).rgb * 0.5;
    c += (texture(uTex, vUv + uPx).rgb + texture(uTex, vUv - uPx).rgb + texture(uTex, vUv + uPx * vec2(1.0, -1.0)).rgb + texture(uTex, vUv + uPx * vec2(-1.0, 1.0)).rgb) * 0.125;
    o = vec4(c, 1.0);
}
"""
        private const val UP_FS = """
precision mediump float;
in vec2 vUv; out vec4 o;
uniform sampler2D uTex; uniform vec2 uPx;
void main() {
    vec3 c = (texture(uTex, vUv + uPx * vec2(1.0, 0.0)).rgb + texture(uTex, vUv - uPx * vec2(1.0, 0.0)).rgb + texture(uTex, vUv + uPx * vec2(0.0, 1.0)).rgb + texture(uTex, vUv - uPx * vec2(0.0, 1.0)).rgb) * 0.25;
    o = vec4(c * 0.85, 1.0);
}
"""
        private const val FINAL_FS = """
precision highp float;
precision mediump sampler2D;
in vec2 vUv;
out vec4 o;
uniform sampler2D uScene;
uniform sampler2D uFog;
uniform sampler2D uBloom;
uniform vec2 uAmount;
#ifdef MOTION
uniform mat4 uPrevVp;
uniform float uBlur;
uniform vec4 uKart;
""" + DEPTH_FN + """
#endif
void main() {
    vec3 c = texture(uScene, vUv).rgb;
#ifdef MOTION
    vec4 q = uPrevVp * vec4(worldAt(vUv), 1.0);
    vec2 vel = (vUv - (q.xy / q.w * 0.5 + 0.5)) * uBlur;
    float len = length(vel);
    if (q.w > 0.0 && len > 0.0008) {
        vel *= min(1.0, 0.035 / len);
        // your own car stays sharp
        vec2 k = (vUv - uKart.xy) / uKart.zw;
        vel *= smoothstep(0.75, 1.25, length(k));
#if TIER <= 1
        const int N = 5;
#elif TIER == 2
        const int N = 7;
#else
        const int N = 11;
#endif
        float j = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715)))) - 0.5;
        vec3 sum = c; float n = 1.0;
        for (int i = 0; i < N; i++) {
            vec2 uv = vUv + vel * ((float(i) + 0.5 + j) / float(N) - 0.5);
            // don't smear the sharp car into the road around it
            float keep = smoothstep(0.80, 1.05, length((uv - uKart.xy) / uKart.zw));
            sum += texture(uScene, uv).rgb * keep; n += keep;
        }
        c = sum / n;
    }
#endif
    // screen blends: glow can lighten but never clip to flat white
    if (uAmount.x > 0.0) c = 1.0 - (1.0 - c) * (1.0 - clamp(texture(uFog, vUv).rgb, 0.0, 1.0));
    if (uAmount.y > 0.0) c = 1.0 - (1.0 - c) * (1.0 - clamp(texture(uBloom, vUv).rgb * 0.55, 0.0, 1.0));
    o = vec4(c, 1.0);
}
"""
    }
}
