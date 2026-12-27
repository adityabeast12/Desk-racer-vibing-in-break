package com.example.render

import com.example.game.Track

/** Per-track baked ground light map (tools/desktop bake): R = AO on the desk, G = soft sun shadow, B = both on raised road. */
object GroundBake {
    fun fileName(t: Track): String = "track_${t.id}"
    fun assetPath(t: Track): String = "textures/bake/${fileName(t)}.png"
}
