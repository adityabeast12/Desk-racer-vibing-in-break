import com.example.audio.SynthAudio
import com.example.game.*
import com.example.render.*
import drgl.N
import java.awt.image.BufferedImage
import java.nio.*
import java.util.concurrent.atomic.AtomicReference
import javax.imageio.ImageIO

/** Races the real sim with the autopilot, then renders one frozen frame per requested variant. */
fun main(a: Array<String>) {
    val arg = a.associate { it.substringBefore('=') to it.substringAfter('=', "1") }
    val w = arg["w"]?.toInt() ?: 1600; val h = arg["h"]?.toInt() ?: 720
    val track = arg["track"]?.toInt() ?: 0
    val times = (arg["t"] ?: "8").split(',').map { it.toFloat() }
    val out = arg["out"] ?: "out"; java.io.File(out).mkdirs()
    check(N.init(w, h, arg["msaa"]?.toInt() ?: 4))
    val session = RaceSession(synthAudio = SynthAudio(null), onNewBestLapRecorded = { _, _ -> false })
    session.autopilotLocal = true
    val bodies = arg["body"]?.toInt() ?: 0
    val racers = (0 until GameConstants.MAX_RACERS).map { s ->
        KartRuntime(slotIndex = s, playerName = "P$s", isHuman = s == 0, isLocalPlayer = s == 0,
            colorHex = GameConstants.KART_COLORS[s % GameConstants.KART_COLORS.size],
            bodyType = KartBodyType.entries[(s + bodies) % KartBodyType.entries.size])
    }
    session.startNewRace(trackId = track, laps = 3, mode = ItemMode.SKILL_ONLY, difficulty = CpuDifficulty.PRO, multiplayer = false,
        hostAuthority = true, localSlot = 0, racerConfigs = racers, skipFlyby = true)
    val ref = AtomicReference(session.buildWorldRenderSnapshot())
    val r = GameRenderer(ref, null)
    r.applyFixedBudget(arg["level"]?.toInt() ?: 4)
    var ns = 1_000_000_000L
    r.captureStepper = { ns }
    r.qaLegacy = arg.containsKey("legacy")
    r.onSurfaceCreated(null, null)
    r.onSurfaceChanged(null, w / 16, h / 16)
    var t = 0f; var go = -1f
    val buf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
    for (target in times.sorted()) {
        while (true) {
            repeat(2) { session.stepFixed(GameConstants.SIM_DT, TouchInputSnapshot(), true, true, false); t += GameConstants.SIM_DT }
            if (go < 0 && session.phase == RacePhase.RACING) go = t
            ref.set(session.buildWorldRenderSnapshot()); ns += 33_333_333L
            val rt = if (go < 0) -1f else t - go
            if (rt > target - 2.5f || t < 0.3f || rt > target) r.onDrawFrame(null)
            val me = ref.get().karts[0]; val fast = arg["minspeed"]?.toFloat() ?: 0f
            if (rt >= target && me.speed >= fast || rt > target + 40f) break
        }
        r.onSurfaceChanged(null, w, h)
        for (v in variants(arg)) { r.qaFxMask = null; r.qaFreeze = false
            val dt = v.apply(r)
            var best = Long.MAX_VALUE
            repeat(arg["reps"]?.toInt() ?: 1) { val s = System.nanoTime(); r.onDrawFrame(null); android.opengl.GLES20.glFinish(); best = minOf(best, System.nanoTime() - s) }
            buf.clear(); android.opengl.GLES20.glReadPixels(0, 0, w, h, 0x1908, 0x1401, buf)
            var e = android.opengl.GLES20.glGetError(); if (e != 0) println("GL ERROR 0x${e.toString(16)} in ${v.name}")
            val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
            val row = IntArray(w)
            for (y in 0 until h) { for (x in 0 until w) { val o = ((h - 1 - y) * w + x) * 4
                row[x] = ((buf.get(o).toInt() and 255) shl 16) or ((buf.get(o + 1).toInt() and 255) shl 8) or (buf.get(o + 2).toInt() and 255) }
                img.setRGB(0, y, w, 1, row, 0, w) }
            ImageIO.write(img, "png", java.io.File(out, "t${track}_${target}_${v.name}.png"))
            println("shot track=$track t=$target ${v.name} ${best / 1_000_000}ms")
        }
        r.qaFxMask = null; r.qaFreeze = false
        r.onSurfaceChanged(null, w / 16, h / 16)
    }
}
class Variant(val name: String, val apply: (GameRenderer) -> Unit)
