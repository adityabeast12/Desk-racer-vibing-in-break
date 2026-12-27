#!/bin/bash
# Desktop render harness: compiles the game's own renderer + race sim and runs it on Mesa (no emulator).
# Needs JDK 21, gcc, a Gradle install (for its bundled Kotlin compiler) and libEGL/libGLESv2.
set -e
H=$(cd "$(dirname "$0")" && pwd); R=$H/../..; O=${DR_OUT:-/tmp/dr_desktop}; G=${GRADLE_LIB:-/opt/gradle/lib}
A=$R/app/src/main/java/com/example; J=$(dirname "$(dirname "$(readlink -f "$(which javac)")")")
mkdir -p $O/gen $O/cls $O/run/app/src/main
export JAVA_TOOL_OPTIONS=
if [ ! -f $O/libn.so ] || [ -n "$(find $H/jni -newer $O/libn.so)" ]; then
  python3 $H/jni/gen.py $O/gen
  gcc -O2 -shared -fPIC -w -I$J/include -I$J/include/linux $O/gen/n.c -o $O/libn.so -ldl
  javac -d $O/cls $O/gen/drgl/N.java
fi
rm -rf $O/run/app/src/main/assets; ln -sfn "$(cd $R/asset-pack && pwd)" $O/run/app/src/main/assets
KCP=$(ls $G/kotlin-compiler-embeddable-*.jar $G/kotlin-stdlib-2*.jar $G/kotlin-script-runtime-*.jar $G/kotlin-reflect-*.jar $G/kotlin-daemon-embeddable-*.jar $G/kotlinx-coroutines-core-jvm-*.jar $G/annotations-2*.jar $G/trove4j*.jar 2>/dev/null | tr '\n' ':')
gcc -O3 -march=native -ffast-math -fopenmp -w $H/jni/bake.c -o $O/bake -lm
LIB=$(ls $G/kotlin-stdlib-2*.jar $G/kotlinx-coroutines-core-jvm-*.jar | tr '\n' ':')
SRC="$(ls $A/render/*.kt | grep -v MsaaConfig) $(ls $A/game/*.kt | grep -v 'GameLoop\|HardwareInput\|HeadlessRace') $A/net/Protocol.kt $H/shim/*.kt $H/src/*.kt $O/gen/Gles.kt
 $R/ios/shared/src/iosMain/kotlin/compat/android/opengl/Matrix.kt $R/ios/shared/src/iosMain/kotlin/compat/org/json/Json.kt"
java -Xmx2g -cp "$KCP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -nowarn -no-stdlib -no-reflect -jvm-target 21 -cp "$LIB$O/cls" -d $O/cls $SRC 2>&1 | grep -E "error|exception" | head -40 || true
echo "cd $O/run && EGL_PLATFORM=surfaceless LIBGL_ALWAYS_SOFTWARE=1 exec java -Xmx3g -Djava.awt.headless=true -Ddrgl.lib=$O/libn.so -cp $LIB$O/cls \"\$@\"" > $O/run.sh
