#!/usr/bin/env python3
"""Generates the tiny JNI GLES3 binding used by the desktop render harness (Mesa, no headers needed)."""
import sys, os
out = sys.argv[1]
# name: (return, args)  i=int f=float B=direct buffer (nullable) z=boolean  s=GLsizeiptr
F = """
void glActiveTexture i
void glAttachShader ii
void glBindBuffer ii
void glBindFramebuffer ii
void glBindRenderbuffer ii
void glBindTexture ii
void glBlendColor ffff
void glBlendFunc ii
void glBlendFuncSeparate iiii
void glBlitFramebuffer iiiiiiiiii
void glBufferData isBi
void glBufferSubData issB
int glCheckFramebufferStatus i
void glClear i
void glClearColor ffff
void glClearDepthf f
void glColorMask zzzz
void glCompileShader i
int glCreateProgram -
int glCreateShader i
void glCullFace i
void glDeleteProgram i
void glDeleteShader i
void glDepthFunc i
void glDepthMask z
void glDisable i
void glDisableVertexAttribArray i
void glDrawArrays iii
void glEnable i
void glEnableVertexAttribArray i
void glFinish -
void glFramebufferRenderbuffer iiii
void glFramebufferTexture2D iiiii
void glGenerateMipmap i
int glGetError -
void glLinkProgram i
void glPixelStorei ii
void glPolygonOffset ff
void glReadBuffer i
void glReadPixels iiiiiiB
void glRenderbufferStorage iiii
void glRenderbufferStorageMultisample iiiii
void glScissor iiii
void glStencilFunc iii
void glStencilMask i
void glStencilOp iii
void glTexImage2D iiiiiiiiB
void glTexParameterf iif
void glTexParameteri iii
void glUniform1f if
void glUniform1i ii
void glUniform2f iff
void glUniform3f ifff
void glUniform4f iffff
void glUseProgram i
void glVertexAttrib1f if
void glVertexAttrib2f iff
void glVertexAttrib3f ifff
void glVertexAttrib4f iffff
void glViewport iiii
""".split('\n')
J = {'i':'int','f':'float','B':'java.nio.Buffer','z':'boolean','s':'int'}
C = {'i':'int','f':'float','B':'const void*','z':'unsigned char','s':'long'}
JC = {'i':'jint','f':'jfloat','B':'jobject','z':'jboolean','s':'jint'}
java = ['package drgl;', 'public class N {',
 ' static { System.load(System.getProperty("drgl.lib")); }',
 ' public static native boolean init(int w, int h, int samples);',
 ' public static native String glGetString(int n);',
 ' public static native void glShaderSource(int s, String src);',
 ' public static native String info(int obj, boolean program);',
 ' public static native int glGetAttribLocation(int p, String n);',
 ' public static native int glGetUniformLocation(int p, String n);',
 ' public static native void glBindAttribLocation(int p, int i, String n);',
 ' public static native void gen(int kind, int n, int[] out, int off);',
 ' public static native void del(int kind, int n, int[] ids, int off);',
 ' public static native void glGetIntegerv(int p, int[] o, int off);',
 ' public static native void glGetFloatv(int p, float[] o, int off);',
 ' public static native void glGetShaderiv(int s, int p, int[] o, int off);',
 ' public static native void glGetProgramiv(int s, int p, int[] o, int off);',
 ' public static native void glUniformfv(int comps, int loc, int n, float[] v, int off);',
 ' public static native void glDrawBuffers(int n, int[] v, int off);',
 ' public static native void glInvalidateFramebuffer(int t, int n, int[] v, int off);',
 ' public static native void vap(int i, int s, int t, boolean nrm, int stride, java.nio.Buffer b, long off);',
 ' public static native void de(int m, int c, int t, java.nio.Buffer b, long off);']
c = ['''#include <jni.h>
#include <dlfcn.h>
#include <stdio.h>
#include <stdlib.h>
static void* G; static void* E;
static void* L(const char* n){ void* p = dlsym(G,n); if(!p){ fprintf(stderr,"no %s\\n",n); abort(); } return p; }
#define FN(R,n,...) static R (*p_##n)(__VA_ARGS__)
FN(const unsigned char*,glGetString,int); FN(void,glShaderSource,int,int,const char**,const int*);
FN(void,glGetShaderInfoLog,int,int,int*,char*); FN(void,glGetProgramInfoLog,int,int,int*,char*);
FN(int,glGetAttribLocation,int,const char*); FN(int,glGetUniformLocation,int,const char*); FN(void,glBindAttribLocation,int,int,const char*);
FN(void,glGetIntegerv,int,int*); FN(void,glGetFloatv,int,float*); FN(void,glGetShaderiv,int,int,int*); FN(void,glGetProgramiv,int,int,int*);
FN(void,glUniform1fv,int,int,const float*);FN(void,glUniform2fv,int,int,const float*);FN(void,glUniform3fv,int,int,const float*);FN(void,glUniform4fv,int,int,const float*);
FN(void,glUniformMatrix4fv,int,int,unsigned char,const float*);
FN(void,glDrawBuffers,int,const int*); FN(void,glInvalidateFramebuffer,int,int,const int*);
FN(void,glVertexAttribPointer,int,int,int,unsigned char,int,const void*); FN(void,glDrawElements,int,int,int,const void*);
static void (*g[4])(int,int*); static void (*d[4])(int,const int*);
''']
init = []
for l in F:
    if not l.strip(): continue
    r, n, a = l.split(); a = '' if a == '-' else a
    java.append(' public static native %s %s0(%s);' % (r, n, ', '.join('%s a%d' % (J[x], k) for k, x in enumerate(a)) + (', long off' if 'B' in a else '')))
    c.append('static %s (*p_%s)(%s);' % (r, n, ', '.join(C[x] for x in a) or 'void'))
    init.append('p_%s=L("%s");' % (n, n))
    args = ', '.join('%s a%d' % (JC[x], k) for k, x in enumerate(a)) + (', jlong off' if 'B' in a else '')
    call = ', '.join(('(a%d?(char*)(*e)->GetDirectBufferAddress(e,a%d)+off:0)' % (k, k)) if x == 'B' else 'a%d' % k for k, x in enumerate(a))
    c.append('JNIEXPORT %s JNICALL Java_drgl_N_%s0(JNIEnv* e, jclass k%s){ %sp_%s(%s); }' % ('jint' if r=='int' else 'void', n, (', '+args) if args else '', 'return ' if r=='int' else '', n, call))
names = 'glGetString glShaderSource glGetShaderInfoLog glGetProgramInfoLog glGetAttribLocation glGetUniformLocation glBindAttribLocation glGetIntegerv glGetFloatv glGetShaderiv glGetProgramiv glUniform1fv glUniform2fv glUniform3fv glUniform4fv glUniformMatrix4fv glDrawBuffers glInvalidateFramebuffer glVertexAttribPointer glDrawElements'.split()
init += ['p_%s=L("%s");' % (n, n) for n in names]
for k, n in enumerate(['Textures','Buffers','Framebuffers','Renderbuffers']):
    init.append('g[%d]=L("glGen%s"); d[%d]=L("glDelete%s");' % (k, n, k, n))
c.append('''
#define J(R,n,...) JNIEXPORT R JNICALL Java_drgl_N_##n(JNIEnv* e, jclass k, ##__VA_ARGS__)
J(jboolean,init,jint w,jint h,jint samples){
  E=dlopen("libEGL.so.1",RTLD_NOW|RTLD_GLOBAL); G=dlopen("libGLESv2.so.2",RTLD_NOW|RTLD_GLOBAL);
  void* (*gd)(long)=dlsym(E,"eglGetDisplay"); int (*in)(void*,int*,int*)=dlsym(E,"eglInitialize");
  int (*cc)(void*,const int*,void**,int,int*)=dlsym(E,"eglChooseConfig"); int (*ba)(int)=dlsym(E,"eglBindAPI");
  void* (*cx)(void*,void*,void*,const int*)=dlsym(E,"eglCreateContext"); void* (*pb)(void*,void*,const int*)=dlsym(E,"eglCreatePbufferSurface");
  int (*mc)(void*,void*,void*,void*)=dlsym(E,"eglMakeCurrent"); int (*er)(void)=dlsym(E,"eglGetError");
  void* dp=gd(0); int a,b; if(!in(dp,&a,&b)){fprintf(stderr,"eglInit %x\\n",er());return 0;} ba(0x30A0);
  int at[]={0x3033,1,0x3040,0x40,0x3024,8,0x3023,8,0x3022,8,0x3021,8,0x3025,24,0x3026,8,0x3032,samples>0,0x3031,samples,0x3038};
  void* cf=0; int n=0; if(!cc(dp,at,&cf,1,&n)||!n){fprintf(stderr,"no cfg\\n");return 0;}
  int ca[]={0x3098,3,0x3038}; void* c=cx(dp,cf,0,ca); int pa[]={0x3057,w,0x3056,h,0x3038}; void* s=pb(dp,cf,pa);
  if(!mc(dp,s,s,c)){fprintf(stderr,"mc %x\\n",er());return 0;}
  INIT
  return 1; }
J(jstring,glGetString,jint n){ const unsigned char* s=p_glGetString(n); return (*e)->NewStringUTF(e,s?(const char*)s:""); }
J(void,glShaderSource,jint s,jstring j){ const char* c=(*e)->GetStringUTFChars(e,j,0); p_glShaderSource(s,1,&c,0); (*e)->ReleaseStringUTFChars(e,j,c); }
J(jstring,info,jint o,jboolean pr){ static char b[16384]; int n=0; b[0]=0; if(pr) p_glGetProgramInfoLog(o,16383,&n,b); else p_glGetShaderInfoLog(o,16383,&n,b); return (*e)->NewStringUTF(e,b); }
#define STR(n,R,ex) const char* c=(*e)->GetStringUTFChars(e,n,0); ex; (*e)->ReleaseStringUTFChars(e,n,c); R
J(jint,glGetAttribLocation,jint p,jstring n){ int r; STR(n,return r,r=p_glGetAttribLocation(p,c)); }
J(jint,glGetUniformLocation,jint p,jstring n){ int r; STR(n,return r,r=p_glGetUniformLocation(p,c)); }
J(void,glBindAttribLocation,jint p,jint i,jstring n){ STR(n,,p_glBindAttribLocation(p,i,c)); }
#define IA(o,ex) jint* v=(*e)->GetIntArrayElements(e,o,0); ex; (*e)->ReleaseIntArrayElements(e,o,v,0)
#define FA(o,ex) jfloat* v=(*e)->GetFloatArrayElements(e,o,0); ex; (*e)->ReleaseFloatArrayElements(e,o,v,0)
J(void,gen,jint kd,jint n,jintArray o,jint of){ IA(o,g[kd](n,v+of)); }
J(void,del,jint kd,jint n,jintArray o,jint of){ IA(o,d[kd](n,v+of)); }
J(void,glGetIntegerv,jint p,jintArray o,jint of){ IA(o,p_glGetIntegerv(p,v+of)); }
J(void,glGetFloatv,jint p,jfloatArray o,jint of){ FA(o,p_glGetFloatv(p,v+of)); }
J(void,glGetShaderiv,jint s,jint p,jintArray o,jint of){ IA(o,p_glGetShaderiv(s,p,v+of)); }
J(void,glGetProgramiv,jint s,jint p,jintArray o,jint of){ IA(o,p_glGetProgramiv(s,p,v+of)); }
J(void,glDrawBuffers,jint n,jintArray o,jint of){ IA(o,p_glDrawBuffers(n,v+of)); }
J(void,glInvalidateFramebuffer,jint t,jint n,jintArray o,jint of){ IA(o,p_glInvalidateFramebuffer(t,n,v+of)); }
J(void,glUniformfv,jint cm,jint l,jint n,jfloatArray o,jint of){ FA(o, if(cm==1)p_glUniform1fv(l,n,v+of);else if(cm==2)p_glUniform2fv(l,n,v+of);else if(cm==3)p_glUniform3fv(l,n,v+of);else if(cm==4)p_glUniform4fv(l,n,v+of);else p_glUniformMatrix4fv(l,n,0,v+of)); }
J(void,vap,jint i,jint s,jint t,jboolean nr,jint st,jobject b,jlong off){ p_glVertexAttribPointer(i,s,t,nr,st,(b?(char*)(*e)->GetDirectBufferAddress(e,b):(char*)0)+off); }
J(void,de,jint m,jint c,jint t,jobject b,jlong off){ p_glDrawElements(m,c,t,(b?(char*)(*e)->GetDirectBufferAddress(e,b):(char*)0)+off); }
'''.replace('INIT', '\n  '.join(init)))
java.append('}')
os.makedirs(out + '/drgl', exist_ok=True)
open(out + '/drgl/N.java', 'w').write('\n'.join(java)); open(out + '/n.c', 'w').write('\n'.join(c))

# --- android.opengl.GLES20 / GLES30 facades -------------------------------------------------
K = {'i':'Int','f':'Float','B':'Buffer?','z':'Boolean','s':'Int'}
ES30 = {'glBlitFramebuffer','glRenderbufferStorageMultisample','glReadBuffer'}
def facade(names):
    o = []
    for l in F:
        if not l.strip(): continue
        r, n, a = l.split(); a = '' if a == '-' else a
        if n not in names: continue
        ps = ', '.join('a%d: %s' % (k, K[x]) for k, x in enumerate(a))
        ar = ', '.join('a%d' % k for k in range(len(a)))
        if 'B' in a: ar += ', off(a%d)' % a.index('B')
        o.append('    @JvmStatic fun %s(%s)%s = N.%s0(%s)' % (n, ps, ': Int' if r == 'int' else '', n, ar))
    return '\n'.join(o)
alln = {l.split()[1] for l in F if l.strip()}
consts = open(os.path.join(os.path.dirname(__file__), 'consts.txt')).read().split('\n')
c20 = '\n'.join('    const val %s = %s' % tuple(x.split()) for x in consts if x.strip() and not x.startswith('3 '))
c30 = '\n'.join('    const val %s = %s' % tuple(x.split()[1:]) for x in consts if x.startswith('3 '))
common = '''
    @JvmStatic fun glGetString(n: Int): String? = N.glGetString(n)
    @JvmStatic fun glShaderSource(s: Int, src: String) = N.glShaderSource(s, src)
    @JvmStatic fun glGetShaderInfoLog(s: Int): String = N.info(s, false)
    @JvmStatic fun glGetProgramInfoLog(s: Int): String = N.info(s, true)
    @JvmStatic fun glGetAttribLocation(p: Int, n: String) = N.glGetAttribLocation(p, n)
    @JvmStatic fun glGetUniformLocation(p: Int, n: String) = N.glGetUniformLocation(p, n)
    @JvmStatic fun glBindAttribLocation(p: Int, i: Int, n: String) = N.glBindAttribLocation(p, i, n)
    @JvmStatic fun glGenTextures(n: Int, o: IntArray, f: Int) = N.gen(0, n, o, f)
    @JvmStatic fun glGenBuffers(n: Int, o: IntArray, f: Int) = N.gen(1, n, o, f)
    @JvmStatic fun glGenFramebuffers(n: Int, o: IntArray, f: Int) = N.gen(2, n, o, f)
    @JvmStatic fun glGenRenderbuffers(n: Int, o: IntArray, f: Int) = N.gen(3, n, o, f)
    @JvmStatic fun glDeleteTextures(n: Int, o: IntArray, f: Int) = N.del(0, n, o, f)
    @JvmStatic fun glDeleteBuffers(n: Int, o: IntArray, f: Int) = N.del(1, n, o, f)
    @JvmStatic fun glDeleteFramebuffers(n: Int, o: IntArray, f: Int) = N.del(2, n, o, f)
    @JvmStatic fun glDeleteRenderbuffers(n: Int, o: IntArray, f: Int) = N.del(3, n, o, f)
    @JvmStatic fun glGetIntegerv(p: Int, o: IntArray, f: Int) = N.glGetIntegerv(p, o, f)
    @JvmStatic fun glGetFloatv(p: Int, o: FloatArray, f: Int) = N.glGetFloatv(p, o, f)
    @JvmStatic fun glGetShaderiv(s: Int, p: Int, o: IntArray, f: Int) = N.glGetShaderiv(s, p, o, f)
    @JvmStatic fun glGetProgramiv(s: Int, p: Int, o: IntArray, f: Int) = N.glGetProgramiv(s, p, o, f)
    @JvmStatic fun glUniform1fv(l: Int, n: Int, v: FloatArray, f: Int) = N.glUniformfv(1, l, n, v, f)
    @JvmStatic fun glUniform2fv(l: Int, n: Int, v: FloatArray, f: Int) = N.glUniformfv(2, l, n, v, f)
    @JvmStatic fun glUniform3fv(l: Int, n: Int, v: FloatArray, f: Int) = N.glUniformfv(3, l, n, v, f)
    @JvmStatic fun glUniform4fv(l: Int, n: Int, v: FloatArray, f: Int) = N.glUniformfv(4, l, n, v, f)
    @JvmStatic fun glUniformMatrix4fv(l: Int, n: Int, t: Boolean, v: FloatArray, f: Int) = N.glUniformfv(16, l, n, v, f)
    @JvmStatic fun glVertexAttribPointer(i: Int, s: Int, t: Int, n: Boolean, st: Int, b: Buffer) = N.vap(i, s, t, n, st, b, off(b))
    @JvmStatic fun glVertexAttribPointer(i: Int, s: Int, t: Int, n: Boolean, st: Int, o: Int) = N.vap(i, s, t, n, st, null, o.toLong())
    @JvmStatic fun glDrawElements(m: Int, c: Int, t: Int, b: Buffer) = N.de(m, c, t, b, off(b))
    @JvmStatic fun glDrawElements(m: Int, c: Int, t: Int, o: Int) = N.de(m, c, t, null, o.toLong())
'''
extra30 = '''
    @JvmStatic fun glDrawBuffers(n: Int, v: IntArray, f: Int) = N.glDrawBuffers(n, v, f)
    @JvmStatic fun glInvalidateFramebuffer(t: Int, n: Int, v: IntArray, f: Int) = N.glInvalidateFramebuffer(t, n, v, f)
'''
open(out + '/Gles.kt', 'w').write('package android.opengl\nimport drgl.N\nimport java.nio.*\n'
 'private fun off(b: Buffer?): Long = when (b) { null -> 0L; is ByteBuffer -> b.position().toLong(); is ShortBuffer -> b.position() * 2L; else -> b.position() * 4L }\n'
 'object GLES20 {\n' + c20 + common + facade(alln - ES30) + '\n}\nobject GLES30 {\n' + c30 + extra30 + facade(ES30) + '\n}\n')
