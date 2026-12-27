package com.example.render

/** v8 graphics effects as bits, so a preset (or a QA before/after shot) is just a mask. */
object Fx {
    const val NOISE = 1          // procedural noise on ground textures
    const val BUMP = 1 shl 1     // normal / bump mapping on all major surfaces
    const val ROUGH = 1 shl 2    // roughness maps, wet + dry variation
    const val AO = 1 shl 3       // baked ambient occlusion
    const val SHADOW = 1 shl 4   // soft shadows from the key light
    const val EMISSIVE = 1 shl 5 // lamps, signs, screens
    const val SSS = 1 shl 6      // wrap + back-light translucency
    const val REFLECT = 1 shl 7  // planar reflections + blurred room probe
    const val CLEARCOAT = 1 shl 8
    const val FOG = 1 shl 9      // light shafts, lamp glow
    const val MOTION_BLUR = 1 shl 10
    const val BLOOM = 1 shl 11
    const val ALL = (1 shl 12) - 1

    /** Bits that change the lit shader (each distinct combination is one compiled program). */
    const val LIT_BITS = NOISE or BUMP or ROUGH or AO or SHADOW or EMISSIVE or SSS or REFLECT or CLEARCOAT or FOG
    /** Bits that need the off-screen scene target. */
    const val POST_BITS = FOG or MOTION_BLUR or BLOOM

    val NAMES = listOf("noise", "bump", "rough", "ao", "shadow", "emissive", "sss", "reflect", "clearcoat", "fog", "motionblur", "bloom")
}
