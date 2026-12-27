package com.example.data
import com.example.game.KartBodyType
data class GhostPoseSample(val x: Float, val y: Float, val z: Float, val headingRad: Float)
data class StoredGhostLap(val trackId: Int, val lapTimeMs: Long, val bodyType: KartBodyType, val colorHex: Long, val samples: List<GhostPoseSample>)
