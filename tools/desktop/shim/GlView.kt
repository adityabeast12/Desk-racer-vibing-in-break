package android.opengl
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
open class GLSurfaceView { interface Renderer { fun onSurfaceCreated(gl: GL10?, config: EGLConfig?); fun onSurfaceChanged(gl: GL10?, width: Int, height: Int); fun onDrawFrame(gl: GL10?) } }
