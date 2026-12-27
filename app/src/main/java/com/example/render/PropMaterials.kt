package com.example.render

/**
 * v8 material properties the converted models lost (the pack stores a flat 0.8 roughness for almost
 * everything). Looked up once per model part from the model file name and part name.
 */
class PropMaterial(
    val roughness: Float = -1f,   // -1 = keep the model's value
    val metallic: Float = -1f,
    /** World-unit height of the painted detail when used as bump. */
    val bump: Float = 0.05f,
    /** How much the roughness follows the paint: worn dark areas rough, light polished ones smooth. */
    val roughVar: Float = 0.25f,
    /** Light bleeding through: skin of fruit, cloth, petals, lamp shades. */
    val sss: Float = 0f,
    val sssR: Float = 1f, val sssG: Float = 1f, val sssB: Float = 1f,
    val emissive: Float = 0f,
    val emR: Float = 1f, val emG: Float = 1f, val emB: Float = 1f,
    /** Lacquer / glaze layer over the base material. */
    val coat: Float = 0f
) {
    companion object {
        private val DEFAULT = PropMaterial()
        private val cache = HashMap<Drm2PartMesh, PropMaterial>()

        fun of(model: Drm2Model, part: Drm2PartMesh): PropMaterial = cache.getOrPut(part) {
            resolve(model.assetPath.substringAfterLast('/').substringBeforeLast('.'), part.name.lowercase(), part)
        }
        fun forget(model: Drm2Model) { for (p in model.parts) cache.remove(p) }

        private fun resolve(m: String, p: String, part: Drm2PartMesh): PropMaterial = when {
            m.startsWith("chess") -> PropMaterial(roughness = if (p.contains("top")) 0.22f else 0.42f, bump = 0.16f, roughVar = 0.45f, coat = 0.7f)
            m == "teacup" -> PropMaterial(roughness = 0.24f, bump = 0.03f, roughVar = 0.10f, sss = 0.15f, sssR = 1f, sssG = 0.93f, sssB = 0.85f, coat = 1f)
            m == "avocado" -> PropMaterial(roughness = 0.52f, bump = 0.12f, roughVar = 0.35f, sss = 0.75f, sssR = 0.80f, sssG = 1f, sssB = 0.35f)
            m == "mandarin_orange" -> PropMaterial(roughness = 0.42f, bump = 0.10f, roughVar = 0.30f, sss = 0.80f, sssR = 1f, sssG = 0.50f, sssB = 0.12f, coat = 0.25f)
            m == "barramundi_fish" -> PropMaterial(roughness = 0.34f, metallic = 0.12f, bump = 0.12f, roughVar = 0.40f, sss = 0.65f, sssR = 1f, sssG = 0.55f, sssB = 0.45f, coat = 0.5f)
            m == "olive_dish" -> when {
                p.contains("olive") -> PropMaterial(roughness = 0.26f, bump = 0.05f, sss = 0.55f, sssR = 0.75f, sssG = 0.95f, sssB = 0.25f)
                p.contains("gold") -> PropMaterial(roughness = 0.25f, metallic = 0.85f)
                else -> PropMaterial(roughness = 0.08f, bump = 0f, coat = 0.6f)
            }
            m == "potted_plant" -> when {
                p.contains("leaves") || p.contains("wing") -> PropMaterial(roughness = 0.45f, bump = 0.05f, sss = 0.95f, sssR = 0.70f, sssG = 1f, sssB = 0.25f)
                p.startsWith("firefly") -> PropMaterial(emissive = 1.6f, emR = 0.85f, emG = 1f, emB = 0.35f)
                p == "pot" -> PropMaterial(roughness = 0.70f, bump = 0.14f, roughVar = 0.35f)
                else -> PropMaterial(roughness = 0.95f, bump = 0.20f)
            }
            m == "vase_flowers" -> if (p.startsWith("flowers")) PropMaterial(roughness = 0.6f, bump = 0.02f, sss = 1f, sssR = 1f, sssG = 0.75f, sssB = 0.80f)
                else PropMaterial(roughness = 0.07f, bump = 0f, coat = 0.8f)
            m == "sneaker" -> PropMaterial(roughness = 0.82f, metallic = 0f, bump = 0.12f, roughVar = 0.35f, sss = 0.30f)
            m == "sofa" || m == "damask_chair" || m == "chair" || m == "velvet_sofa" -> when {
                p.contains("fabric") || p.contains("welt") || p.contains("button") || p in setOf("brown", "stripes", "paisley", "fringe") ->
                    PropMaterial(roughness = 0.88f, metallic = 0f, bump = 0.10f, roughVar = 0.15f, sss = 0.55f, sssR = 1f, sssG = 0.72f, sssB = 0.60f)
                p.contains("metal") || p.contains("hardware") -> PropMaterial(roughness = 0.3f, metallic = 0.8f, bump = 0f)
                else -> PropMaterial(roughness = 0.38f, metallic = 0f, bump = 0.10f, roughVar = 0.35f, coat = 0.6f)
            }
            m == "flight_helmet" -> when {
                p.startsWith("leather") -> PropMaterial(roughness = 0.58f, bump = 0.14f, roughVar = 0.55f, sss = 0.35f, sssR = 1f, sssG = 0.55f, sssB = 0.35f)
                p.startsWith("metal") -> PropMaterial(roughness = 0.34f, metallic = 0.75f, bump = 0.10f, roughVar = 0.45f)
                p.startsWith("lenses") || p.startsWith("glass") -> PropMaterial(roughness = 0.10f, bump = 0f, coat = 1f)
                else -> PropMaterial(roughness = 0.62f, bump = 0.12f, roughVar = 0.40f)
            }
            m == "scifi_helmet" -> PropMaterial(roughness = 0.36f, metallic = 0.45f, bump = 0.14f, roughVar = 0.50f, coat = 0.4f)
            m == "boombox" -> PropMaterial(roughness = 0.40f, bump = 0.08f, roughVar = 0.45f, coat = 0.3f)
            m == "water_bottle" -> PropMaterial(roughness = 0.28f, metallic = 0.25f, bump = 0.03f, roughVar = 0.40f, coat = 0.6f)
            m == "traffic_cone" -> PropMaterial(roughness = 0.44f, bump = 0.06f, roughVar = 0.45f, sss = 0.35f, sssR = 1f, sssG = 0.45f, sssB = 0.15f)
            m == "fox_toy" -> PropMaterial(roughness = 0.55f, bump = 0.02f, sss = 0.35f, sssR = 1f, sssG = 0.60f, sssB = 0.35f)
            m == "toy_car" -> if (p == "glass") PropMaterial(roughness = 0.08f, bump = 0f, coat = 1f) else PropMaterial(bump = 0.04f, coat = 1f)
            m == "lantern" -> if (p.endsWith("lantern")) PropMaterial(roughness = 0.40f, metallic = 0.3f, bump = 0.08f, sss = 0.5f, sssR = 1f, sssG = 0.65f, sssB = 0.25f, emissive = 2.4f, emR = 1f, emG = 0.62f, emB = 0.22f)
                else PropMaterial(roughness = 0.62f, bump = 0.16f, roughVar = 0.40f)
            m == "desk_lamp" -> when {
                p.contains("glass") || p.contains("filament") -> PropMaterial(roughness = 0.10f, bump = 0f, emissive = 3.2f, emR = 1f, emG = 0.80f, emB = 0.48f)
                else -> PropMaterial(roughness = 0.30f, metallic = 0.55f, bump = 0.04f, roughVar = 0.35f, coat = 0.5f)
            }
            m == "punctual_lamp" -> if (part.alphaMode == 2) PropMaterial(emissive = 2.6f, emR = 1f, emG = 0.72f, emB = 0.45f)
                else if (p == "2") PropMaterial(roughness = 0.45f, bump = 0.06f, sss = 1f, sssR = 1f, sssG = 0.70f, sssB = 0.62f, emissive = 0.55f, emR = 1f, emG = 0.66f, emB = 0.50f)
                else PropMaterial(roughness = 0.60f, bump = 0.14f, roughVar = 0.45f)
            m == "iridescence_lamp" -> if (p == "lamp") PropMaterial(roughness = 0.30f, metallic = 0.5f, bump = 0.03f, coat = 0.5f)
                else PropMaterial(roughness = 0.12f, bump = 0f, sss = 0.9f, sssR = 0.85f, sssG = 0.80f, sssB = 1f, emissive = 1.5f, emR = 0.86f, emG = 0.80f, emB = 1f, coat = 0.8f)
            m == "stained_glass_lamp" -> when {
                p == "stainedglass" -> PropMaterial(roughness = 0.20f, bump = 0.05f, sss = 1f, sssR = 1f, sssG = 0.85f, sssB = 0.60f, emissive = 1.5f, emR = 1f, emG = 0.90f, emB = 0.72f)
                p == "bulbs" -> PropMaterial(roughness = 0.2f, bump = 0f, emissive = 4f, emR = 1f, emG = 0.82f, emB = 0.52f)
                p.contains("gems") || p.contains("beads") -> PropMaterial(roughness = 0.08f, bump = 0f, sss = 0.8f, emissive = 0.6f, coat = 1f)
                else -> PropMaterial(roughness = 0.36f, metallic = 0.7f, bump = 0.05f, roughVar = 0.4f)
            }
            m.startsWith("marble") -> PropMaterial(roughness = 0.07f, bump = 0f, roughVar = 0f, sss = 0.5f, coat = 1f)
            m == "battery" -> PropMaterial(bump = 0.01f, roughVar = 0.2f, coat = 0.5f)
            m == "thumbtack" && p == "head" -> PropMaterial(roughness = 0.2f, bump = 0f, coat = 1f)
            m == "magnet" && p == "body" -> PropMaterial(bump = 0f, coat = 0.8f)
            m == "paper_plane" -> PropMaterial(bump = 0.01f, sss = 0.9f)
            m == "star_sticker" -> PropMaterial(roughness = 0.25f, bump = 0f, emissive = 0.35f, emR = 1f, emG = 0.55f, emB = 0.06f)
            else -> DEFAULT
        }
    }
}
