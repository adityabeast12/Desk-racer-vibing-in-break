package com.example.audio
import android.content.Context
class SynthAudio(context: Context? = null) {
    var soundEnabled = false; var hapticsEnabled = false; var isEngineActive = false; var engineSpeedRatio = 0f; var isDriftingActive = false; var isBoostingActive = false
    fun updateRemoteKartEngines(count: Int, s0: Float = 0f, pan0: Float = 0f, gain0: Float = 0f, s1: Float = 0f, pan1: Float = 0f, gain1: Float = 0f, s2: Float = 0f, pan2: Float = 0f, gain2: Float = 0f) {}
    fun playMusicLoop(p: String, s: Float = 1f) {}
    fun playCountdownJingle() {}; fun playCountdownBeep(isGo: Boolean) {}; fun playFinalLapJingle() {}; fun playBoostWhoosh() {}; fun playHopSound() {}
    fun playLandSound() {}; fun playCoinPickup() {}; fun playItemPickupBlip() {}; fun playItemFireSound() {}; fun playItemHitSound() {}
    fun playWallBumpTick() {}; fun playFinishFanfare(position: Int = 1) {}
}
