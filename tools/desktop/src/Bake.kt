import com.example.game.*
import com.example.render.*
import java.awt.image.BufferedImage
import java.io.*
import java.nio.*
import javax.imageio.ImageIO
import kotlin.math.*

/** Bakes ambient occlusion: per vertex for every model (<model>.ao) and per texel for each track's ground. */
class Baker(private val exe: String) {
    val tris = ArrayList<Float>(); val qs = ArrayList<Float>()
    fun tri(v: FloatArray) { for (f in v) tris.add(f) }
    fun run(aoRays: Int, sunRays: Int, maxDist: Float, l: FloatArray, rad: Float): Pair<FloatArray, FloatArray> {
        val nt = tris.size / 9; val nq = qs.size / 6
        val b = ByteBuffer.allocate(36 + tris.size * 4 + qs.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(nt).putInt(nq).putInt(aoRays).putInt(sunRays).putFloat(maxDist).putFloat(l[0]).putFloat(l[1]).putFloat(l[2]).putFloat(rad)
        for (f in tris) b.putFloat(f); for (f in qs) b.putFloat(f)
        val i = File.createTempFile("bake", ".in"); val o = File.createTempFile("bake", ".out"); i.writeBytes(b.array())
        check(ProcessBuilder(exe, i.path, o.path).inheritIO().start().waitFor() == 0)
        val r = ByteBuffer.wrap(o.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer(); i.delete(); o.delete()
        return FloatArray(nq).also { r.get(it) } to FloatArray(nq).also { r.get(it) }
    }
}
private fun xf(m: FloatArray, x: Float, y: Float, z: Float) = floatArrayOf(m[0] * x + m[4] * y + m[8] * z + m[12], m[1] * x + m[5] * y + m[9] * z + m[13], m[2] * x + m[6] * y + m[10] * z + m[14])
private fun addDrm2(bk: Baker, m: Drm2Model, x: Float, y: Float, z: Float, yaw: Float, sc: Float) {
    val c = cos(yaw); val s = sin(yaw)
    for (p in m.parts) { if (p.alphaMode == 2) continue
        val v = p.vertexBuffer; val ix = p.indexBuffer
        fun t(i: Int): FloatArray { val o = (ix.get(i).toInt() and 0xFFFF) * 12; val a = (v.get(o) + p.pivotX) * sc; val b = (v.get(o + 1) + p.pivotY) * sc; val d = (v.get(o + 2) + p.pivotZ) * sc
            return floatArrayOf(a * c + d * s + x, b + y, -a * s + d * c + z) }
        var i = 0; while (i + 2 < p.indexCount) { bk.tri(t(i) + t(i + 1) + t(i + 2)); i += 3 } }
}
private fun box(bk: Baker, x: Float, y: Float, z: Float, sx: Float, sy: Float, sz: Float, yaw: Float = 0f) {
    val b = Meshes.buildUnitCube().buffer; val c = cos(yaw); val s = sin(yaw)
    for (t in 0 until 12) { val o = FloatArray(9); for (k in 0 until 3) { val i = (t * 3 + k) * 11; val a = b.get(i) * sx; val d = b.get(i + 2) * sz
        o[k * 3] = a * c + d * s + x; o[k * 3 + 1] = b.get(i + 1) * sy + y; o[k * 3 + 2] = -a * s + d * c + z }; bk.tri(o) }
}
fun main(a: Array<String>) {
    val arg = a.associate { it.substringBefore('=') to it.substringAfter('=', "1") }
    val exe = arg["exe"]!!; val pack = File("app/src/main/assets").canonicalFile
    fun ground(bk: Baker, y: Float, r: Float) { bk.tri(floatArrayOf(-r, y, -r, r, y, r, r, y, -r)); bk.tri(floatArrayOf(-r, y, -r, -r, y, r, r, y, r)) }
    if (arg.containsKey("models")) for (f in File(pack, "models").walk().filter { it.extension == "drm" }.sorted()) {
        val rel = f.relativeTo(pack).path; val bytes = f.readBytes(); val bk = Baker(exe)
        val skip = ArrayList<BooleanArray>()
        val size: Float
        if (bytes[3] == '2'.code.toByte()) {
            val m = Drm2Loader.parseDrm2Bytes(rel, bytes)!!; addDrm2(bk, m, 0f, 0f, 0f, 0f, 1f)
            size = max(m.sizeMetersX, max(m.sizeMetersY, m.sizeMetersZ)); if (!rel.contains("items/")) ground(bk, m.aabbMeters[1] - size * 0.002f, size * 3)
            for (p in m.parts) for (i in 0 until p.vertexCount) { val o = i * 12; val v = p.vertexBuffer
                bk.qs += listOf(v.get(o) + p.pivotX, v.get(o + 1) + p.pivotY, v.get(o + 2) + p.pivotZ, v.get(o + 3), v.get(o + 4), v.get(o + 5)) }
        } else {
            val m = DrmModelLoader.parseDrmBytes(rel, bytes)!!; var lo = 1e9f; var hi = -1e9f; var top = 0f
            for (p in m.parts) { val v = p.buffer; fun q(i: Int) = floatArrayOf(v.get(i * 10) + p.pivotX, v.get(i * 10 + 1) + p.pivotY, v.get(i * 10 + 2) + p.pivotZ)
                for (t in 0 until p.vertexCount / 3) bk.tri(q(t * 3) + q(t * 3 + 1) + q(t * 3 + 2))
                for (i in 0 until p.vertexCount) { val w = q(i); lo = min(lo, w[2]); hi = max(hi, w[2]); top = min(top, w[1]); bk.qs += listOf(w[0], w[1], w[2], v.get(i * 10 + 3), v.get(i * 10 + 4), v.get(i * 10 + 5)) } }
            size = hi - lo; if (rel.contains("kart_")) ground(bk, top - 0.01f, size * 3)
        }
        // normals may be unnormalised
        for (i in 0 until bk.qs.size / 6) { val o = i * 6 + 3; val l = sqrt(bk.qs[o] * bk.qs[o] + bk.qs[o + 1] * bk.qs[o + 1] + bk.qs[o + 2] * bk.qs[o + 2]).coerceAtLeast(1e-6f); for (k in 0..2) bk.qs[o + k] = bk.qs[o + k] / l }
        val (ao, _) = bk.run(128, 0, size * 0.45f, floatArrayOf(0f, 1f, 0f), 0f)
        File(pack, rel.removeSuffix(".drm") + ".ao").writeBytes(ByteArray(ao.size) { (ao[it].coerceIn(0f, 1f) * 255f).roundToInt().toByte() })
        println("$rel verts=${ao.size} min=%.2f avg=%.2f".format(ao.min(), ao.average()))
    }
    val res = 1024
    for (tid in (arg["tracks"] ?: "").split(',').filter { it.isNotEmpty() }.map { it.toInt() }) {
        val t = Tracks.byId(tid); val bk = Baker(exe); val repo = AssetRepository(null)
        for (p in t.placedProps) if (!p.isPylon) repo.getDrm2Model(p.model)?.let { addDrm2(bk, it, p.x, p.y, p.z, p.yawRad, p.scale) }
        val tm = Meshes.buildTrackMeshes(t); val hw = t.roadWidth * 0.5f + 0.65f
        fun mesh(m: GlMesh, minY: Float) { val b = m.buffer; for (k in 0 until m.vertexCount / 3) { val v = FloatArray(9) { b.get((k * 3 + it / 3) * 11 + it % 3) }; if (max(v[1], max(v[4], v[7])) > minY) bk.tri(v) } }
        mesh(tm.roadRibbonMesh, 0.8f); mesh(tm.kerbRibbonMesh, 0.8f); mesh(tm.bridgeSupportMesh, -1f)
        for (i in t.samples.indices step 10) { val s = t.samples[i]; if (s.pos.y > 1.2f) box(bk, s.pos.x, s.pos.y * 0.5f, s.pos.z, 1.4f, s.pos.y - 0.1f, 1.4f) }
        val s0 = t.samples.first(); val g = t.roadWidth * 0.5f + 1.15f
        for (sg in listOf(-1f, 1f)) box(bk, s0.pos.x + s0.rightX * g * sg, s0.pos.y + 3f, s0.pos.z + s0.rightZ * g * sg, 0.7f, 6f, 0.7f)
        box(bk, s0.pos.x, s0.pos.y + 5.6f, s0.pos.z, g * 2.15f, 0.95f, 0.75f, s0.headingRad)
        val ex = t.deskHalfExtentX; val ez = t.deskHalfExtentZ
        // highest elevated road surface over each texel (0 = none)
        val road = FloatArray(res * res)
        for (i in t.samples.indices) { val s = t.samples[i]; if (s.pos.y < 0.5f) continue
            var w = -hw; while (w <= hw) { for (e in 0..3) { val n = t.samples[(i + 1) % t.samples.size]; val f = e / 4f
                val x = s.pos.x + (n.pos.x - s.pos.x) * f + s.rightX * w; val z = s.pos.z + (n.pos.z - s.pos.z) * f + s.rightZ * w; val y = s.pos.y + (n.pos.y - s.pos.y) * f
                val px = ((x + ex) / (2 * ex) * res).toInt(); val pz = ((z + ez) / (2 * ez) * res).toInt()
                for (dz in 0..1) for (dx in 0..1) { val qx = px + dx; val qz = pz + dz; if (qx in 0 until res && qz in 0 until res) road[qz * res + qx] = max(road[qz * res + qx], y) } }; w += 0.15f } }
        val idx = ArrayList<Int>()
        for (z in 0 until res) for (x in 0 until res) bk.qs += listOf((x + 0.5f) / res * 2 * ex - ex, 0.02f, (z + 0.5f) / res * 2 * ez - ez, 0f, 1f, 0f)
        for (i in road.indices) if (road[i] > 0f) { idx += i; bk.qs += listOf((i % res + 0.5f) / res * 2 * ex - ex, road[i] + 0.35f, (i / res + 0.5f) / res * 2 * ez - ez, 0f, 1f, 0f) }
        val (ao, sun) = bk.run(64, 32, 22f, t.lightingPreset.keyLightDir, 0.075f)
        fun blur(src: FloatArray): FloatArray { val o = FloatArray(res * res); for (z in 0 until res) for (x in 0 until res) { var s = 0f; var n = 0f; for (dz in -1..1) for (dx in -1..1) { val qx = x + dx; val qz = z + dz; if (qx in 0 until res && qz in 0 until res) { val w = (2 - abs(dx)) * (2 - abs(dz)).toFloat(); s += src[qz * res + qx] * w; n += w } }; o[z * res + x] = s / n }; return o }
        val da = blur(ao.copyOf(res * res)); val ds = blur(sun.copyOf(res * res)); val up = FloatArray(res * res) { 1f }
        for ((k, i) in idx.withIndex()) up[i] = ao[res * res + k] * (0.35f + 0.65f * sun[res * res + k])
        val ub = blur(up); val img = BufferedImage(res, res, BufferedImage.TYPE_INT_RGB)
        fun q(f: Float) = (f.coerceIn(0f, 1f) * 63f).roundToInt() * 255 / 63 // 6 bits: smooth enough once filtered, half the file size
        for (i in da.indices) img.setRGB(i % res, i / res, (q(da[i]) shl 16) or (q(ds[i]) shl 8) or q(ub[i]))
        val out = File(pack, "textures/bake/${t.slugForBake()}.png"); out.parentFile.mkdirs(); ImageIO.write(img, "png", out)
        println("track $tid tris=${bk.tris.size / 9} elevated=${idx.size} ${out.length() / 1024}KB")
    }
}
private fun Track.slugForBake() = GroundBake.fileName(this)
