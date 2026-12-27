package android.content
import java.io.InputStream
class AssetManager { fun open(p: String): InputStream = java.io.File("app/src/main/assets/$p").inputStream() }
open class Context { val assets = AssetManager(); val applicationContext: Context get() = this }
