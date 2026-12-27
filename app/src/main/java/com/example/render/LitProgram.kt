package com.example.render

import android.opengl.GLES20
import android.util.Log

/** One compiled variant of the lit shader and its attribute / uniform locations (-1 = not used). */
class LitProgram(val id: Int) {
    private fun a(n: String) = if (id == 0) -1 else GLES20.glGetAttribLocation(id, n)
    private fun u(n: String) = if (id == 0) -1 else GLES20.glGetUniformLocation(id, n)

    val pos = a("aPosition"); val norm = a("aNormal"); val texCoord = a("aTexCoord")
    val vertColor = a("aVertColor"); val paintMask = a("aPaintMask"); val tangent = a("aTangent")
    val mvp = u("uMvpMatrix"); val model = u("uModelMatrix"); val partOffset = u("uPartOffset")
    val baseColorTex = u("uBaseColorTex"); val envEquirectTex = u("uEnvEquirectTex"); val normalTex = u("uNormalTex")
    val baseColorFactor = u("uBaseColorFactor"); val tint = u("uTintColor")
    val paintColor = u("uPaintColor"); val livery = u("uLivery"); val liveryColor = u("uLiveryColor"); val paintMat = u("uPaintMat")
    val materialParams = u("uMaterialParams"); val normalParams = u("uNormalParams")
    val skyAmbient = u("uSkyAmbient"); val groundAmbient = u("uGroundAmbient")
    val keyLightDir = u("uKeyLightDir"); val keyLightColor = u("uKeyLightColor")
    val pointLightPos = u("uPointLightPos"); val pointLightColor = u("uPointLightColor")
    val fogColor = u("uFogColor"); val camPos = u("uCameraPos")
    // v8
    val ground = u("uGround"); val noiseTex = u("uNoiseTex"); val mat = u("uMat")
    val ao = a("aAo"); val aoScale = u("uAoScale")
    val sss = u("uSss"); val emissive = u("uEmissive"); val mask = u("uMask"); val clipY = u("uClipY")
    val roughTex = u("uRoughTex"); val bakeTex = u("uBakeTex"); val bakeRect = u("uBakeRect")
    val shadowTex = u("uShadowTex"); val shadowMat = u("uShadowMat"); val shadowParams = u("uShadowParams")
    val planarTex = u("uPlanarTex"); val planarParams = u("uPlanarParams"); val envTint = u("uEnvTint")

    companion object {
        val NONE = LitProgram(0)

        fun depthOnly() = LitProgram(Shaders.compileProgram(ShadersV8.DEPTH_VERTEX, ShadersV8.DEPTH_FRAGMENT))

        fun compile(es3: Boolean, mask: Int, tier: Int, clip: Boolean = false): LitProgram {
            if (es3) {
                val head = ShadersV8.defines(mask, tier, clip)
                val id = Shaders.compileProgram(head + ShadersV8.LIT_VERTEX, head + ShadersV8.LIT_FRAGMENT)
                if (id != 0) return LitProgram(id)
                Log.e("DRPERF", "v8 shader mask=$mask failed, using the v7 shader")
            }
            return LitProgram(Shaders.compileProgram(Shaders.LIT_VERTEX_SHADER, Shaders.LIT_FRAGMENT_SHADER))
        }
    }
}
