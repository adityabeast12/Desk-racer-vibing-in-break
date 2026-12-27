import com.example.render.Fx
/** fx=cum: mask 0, then each effect added in order. fx=<names>: before (all listed but the last) / after. fx=mask:<int>. */
fun variants(arg: Map<String, String>): List<Variant> {
    fun v(name: String, m: Int) = Variant(name) { it.qaFreeze = true; it.qaFxMask = m }
    val spec = arg["fx"] ?: return listOf(Variant("preset") { it.qaFreeze = true })
    if (spec.startsWith("mask:")) return spec.drop(5).split('+').map { v("m$it", it.toInt()) }
    if (spec.startsWith("step:")) { // step:N = effects 0..N-1 (before) and 0..N (after)
        val n = spec.drop(5).toInt(); return listOf(v("${n}a", (1 shl n) - 1), v("${n}b", (1 shl (n + 1)) - 1)) }
    var m = 0
    return listOf(v("00_none", 0)) + Fx.NAMES.mapIndexed { i, n -> m = m or (1 shl i); v("%02d_%s".format(i + 1, n), m) }
}
