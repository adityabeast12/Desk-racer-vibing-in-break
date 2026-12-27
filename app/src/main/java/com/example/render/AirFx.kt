package com.example.render

import com.example.game.LightingPreset

/** Dusty air per lighting preset: sunbeams by day, lamp glow by night. */
class AirFx(val shafts: Float, val lamp: Float) {
    companion object {
        fun of(p: LightingPreset): AirFx = when (p) {
            LightingPreset.MORNING_SUN -> AirFx(0.78f, 0.5f)
            LightingPreset.SUNNY_STUDIO -> AirFx(0.70f, 0.5f)
            LightingPreset.PLAYROOM_SOFT -> AirFx(0.62f, 0f)
            LightingPreset.BATHROOM_BRIGHT -> AirFx(0.41f, 0f)
            LightingPreset.LIBRARY_WARM -> AirFx(0.66f, 2.2f)
            LightingPreset.DUSK_LAMP -> AirFx(0.70f, 2.4f)
            LightingPreset.NIGHT_RGB -> AirFx(0.24f, 3.4f)
            LightingPreset.MIDNIGHT_CITY -> AirFx(0.22f, 3.6f)
        }
    }
}
