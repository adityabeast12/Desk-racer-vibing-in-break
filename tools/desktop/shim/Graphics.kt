package android.graphics
import java.awt.image.BufferedImage
import java.io.*
import java.nio.*
import javax.imageio.ImageIO
class Matrix { var sx = 1f; var sy = 1f; fun postScale(a: Float, b: Float): Boolean { sx = a; sy = b; return true } }
class Bitmap(val img: BufferedImage) {
    enum class Config { ARGB_8888, RGB_565 }
    enum class CompressFormat { JPEG, PNG }
    val width get() = img.width; val height get() = img.height
    var isRecycled = false; fun recycle() { isRecycled = true }
    fun copyPixelsToBuffer(b: Buffer) { val bb = b as ByteBuffer; val px = img.getRGB(0, 0, width, height, null, 0, width)
        for (p in px) { bb.put((p shr 16).toByte()); bb.put((p shr 8).toByte()); bb.put(p.toByte()); bb.put((p shr 24).toByte()) } }
    fun copyPixelsFromBuffer(b: Buffer) { val bb = b as ByteBuffer; for (y in 0 until height) for (x in 0 until width) {
        val r = bb.get().toInt() and 255; val g = bb.get().toInt() and 255; val bl = bb.get().toInt() and 255; bb.get(); img.setRGB(x, y, (255 shl 24) or (r shl 16) or (g shl 8) or bl) } }
    fun compress(f: CompressFormat, q: Int, o: OutputStream): Boolean = ImageIO.write(img, "png", o)
    companion object {
        @JvmStatic fun createBitmap(w: Int, h: Int, c: Config) = Bitmap(BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB))
        @JvmStatic fun createBitmap(s: Bitmap, x: Int, y: Int, w: Int, h: Int, m: Matrix, f: Boolean): Bitmap = s
    }
}
object BitmapFactory {
    class Options { var inScaled = false; var inSampleSize = 1; var inPreferredConfig = Bitmap.Config.ARGB_8888; var inPremultiplied = true }
    @JvmStatic fun decodeStream(s: InputStream, r: Any?, o: Options?): Bitmap? = ImageIO.read(s)?.let { conv(it) }
    @JvmStatic fun decodeFile(p: String, o: Options?): Bitmap? = ImageIO.read(File(p))?.let { conv(it) }
    private fun conv(i: BufferedImage): Bitmap = Bitmap(i)
}
