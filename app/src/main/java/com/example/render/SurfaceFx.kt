package com.example.render

/** How a ground texture takes the v8 surface effects (keyed by file name, so tracks stay untouched). */
class SurfaceFx(
    /** Strength of the procedural variation: bold on wood and asphalt, faint on paper and tiles. */
    val noise: Float,
    /** 0..1 cross-fade that hides texture repeats. Off where lines must stay straight. */
    val tileBreak: Float,
    /** 0 dry .. 1 mostly puddles. Purely cosmetic: grip never changes. */
    val wetDesk: Float = 0f,
    val wetRoad: Float = 0f
) {
    companion object {
        private val DEFAULT = SurfaceFx(0.5f, 0f)
        private val TABLE = mapOf(
            "wood_walnut" to SurfaceFx(0.80f, 0f, wetDesk = 0.22f, wetRoad = 0f),
            "wood_oak_light" to SurfaceFx(0.62f, 0f, wetDesk = 0.26f, wetRoad = 0f),
            "road_asphalt" to SurfaceFx(0.95f, 1f, wetDesk = 0f, wetRoad = 0.55f),
            "desk_mat_dark" to SurfaceFx(0.75f, 1f, wetDesk = 0.3f, wetRoad = 0.45f),
            "cardboard_kraft" to SurfaceFx(0.62f, 1f),
            "marble_white" to SurfaceFx(0.34f, 1f, wetDesk = 0.62f, wetRoad = 0.5f),
            "cutting_board" to SurfaceFx(0.60f, 0f, wetDesk = 0f, wetRoad = 0.5f),
            "paper_ruled" to SurfaceFx(0.34f, 0f),
            "paper_paint" to SurfaceFx(0.30f, 0f, wetDesk = 0f, wetRoad = 0.35f),
            "tiles_bath" to SurfaceFx(0.30f, 0f, wetDesk = 0.85f, wetRoad = 0.9f),
            "chessboard" to SurfaceFx(0.45f, 0f),
            "rug_playroom" to SurfaceFx(0.55f, 0f),
            "kerb_red_white" to SurfaceFx(0.50f, 0f)
        )
        fun of(texturePath: String): SurfaceFx =
            TABLE[texturePath.substringAfterLast('/').substringBeforeLast('.')] ?: DEFAULT
    }
}
