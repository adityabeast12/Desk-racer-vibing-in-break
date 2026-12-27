package com.example.render

/**
 * v8 lit shader (GLSL ES 3.00). One source, compiled per effect mask: every effect sits behind an
 * `FX_*` define, so a preset never pays for (or branches around) something it doesn't use, and
 * mask 0 reproduces the v7 look exactly. `TIER` is 0 Low, 1 Medium, 2 High, 3 Ultra.
 */
object ShadersV8 {

    fun defines(mask: Int, tier: Int, clip: Boolean = false): String = buildString {
        append("#version 300 es\n#define TIER ").append(tier).append('\n')
        if (clip) append("#define CLIP 1\n")
        for ((i, n) in Fx.NAMES.withIndex()) if (mask and (1 shl i) != 0) append("#define FX_").append(n.uppercase()).append(" 1\n")
    }

    const val LIT_VERTEX = """
precision highp float;
uniform mat4 uMvpMatrix;
uniform mat4 uModelMatrix;
uniform vec3 uPartOffset;
in vec3 aPosition;
in vec3 aNormal;
in vec2 aTexCoord;
in vec3 aVertColor;
in float aPaintMask;
in vec3 aTangent;
in float aAo;
out float vAo;
uniform float uAoScale;
out vec3 vWorldPos;
out vec3 vNormal;
out vec3 vTangent;
out vec2 vTexCoord;
out vec3 vVertColorLinear;
out vec3 vObjPos;
out float vPaint;
out float vShade;

void main() {
    vec4 worldPos = uModelMatrix * vec4(aPosition, 1.0);
    vPaint = step(0.5, aPaintMask);
    vShade = clamp(aPaintMask, 0.6, 1.4);
    vObjPos = aPosition + uPartOffset;
    vWorldPos = worldPos.xyz;
    vNormal = normalize((uModelMatrix * vec4(aNormal, 0.0)).xyz);
    vTangent = (uModelMatrix * vec4(aTangent, 0.0)).xyz;
    vTexCoord = aTexCoord;
    vVertColorLinear = pow(max(aVertColor, vec3(0.0)), vec3(2.2));
    gl_Position = uMvpMatrix * vec4(aPosition, 1.0);
    vAo = mix(1.0, aAo, uAoScale);
}
"""

    const val LIT_FRAGMENT = """
precision highp float;
precision mediump sampler2D;
uniform sampler2D uBaseColorTex;
uniform sampler2D uEnvEquirectTex;
uniform sampler2D uNormalTex;
uniform vec4 uBaseColorFactor;
uniform vec4 uTintColor;
uniform vec4 uMaterialParams; // x=metallic, y=roughness, z=alphaCutoff, w=hueShiftRad
uniform vec4 uNormalParams;   // x=normalStrength, y=texIsHardwareSrgb, z=envIsHardwareSrgb, w=lite shading
uniform vec3 uSkyAmbient;
uniform vec3 uGroundAmbient;
uniform vec3 uKeyLightDir;
uniform vec3 uKeyLightColor;
uniform vec3 uPointLightPos;
uniform vec3 uPointLightColor;
uniform vec3 uFogColor;
uniform vec3 uCameraPos;
uniform vec3 uPaintColor;
uniform vec3 uLiveryColor;
uniform vec4 uLivery;     // x=mode (0 solid, 1 two-tone, 2 stripes, 3 fade), y=splitY, z=stripeHalfW, w=fade 1/len
uniform vec3 uPaintMat;   // x=metallic, y=roughness, z=enabled
uniform vec4 uGround;     // x=kind (0 not ground, 1 desk, 2 road, 3 kerb), y=noise amount, z=tile break, w=wetness
uniform sampler2D uNoiseTex;
uniform vec4 uMat;        // x=translucency, y=emissive, z=albedo-as-height bump, w=clear coat
uniform vec4 uSss;        // rgb = tint of light passing through, w = how far roughness follows the paint
uniform vec4 uEmissive;   // rgb linear colour
uniform vec4 uMask;       // x=1: write the glow mask to alpha (opaque draws), y=dynamic object, z=baked map on, w=time
uniform sampler2D uRoughTex;
uniform sampler2D uBakeTex;
uniform vec4 uBakeRect;   // xz half extents of the desk
uniform highp sampler2DShadow uShadowTex;
uniform mat4 uShadowMat;
uniform vec4 uShadowParams; // x=texel size, y=normal offset, z=1 when the map is valid
uniform sampler2D uPlanarTex;
uniform vec4 uPlanarParams; // xy=1/viewport, z=1 when valid, w=top mip
uniform vec3 uEnvTint;
uniform float uClipY;

in vec3 vWorldPos;
in vec3 vNormal;
in vec3 vTangent;
in vec2 vTexCoord;
in vec3 vVertColorLinear;
in vec3 vObjPos;
in float vPaint;
in float vShade;
in float vAo;
out vec4 fragColor;

vec3 srgbToLinear(vec3 c) { return pow(max(c, vec3(0.0)), vec3(2.2)); }
vec3 linearToSrgb(vec3 c) { return pow(max(c, vec3(0.0)), vec3(1.0 / 2.2)); }
vec3 shiftHue(vec3 col, float a) {
    vec3 k = vec3(0.57735);
    float c = cos(a);
    return col * c + cross(k, col) * sin(a) + k * dot(k, col) * (1.0 - c);
}
vec3 acesToneMap(vec3 x) { return clamp((x * (2.51 * x + 0.03)) / (x * (2.43 * x + 0.59) + 0.14), 0.0, 1.0); }
vec2 envUv(vec3 d) { return vec2(atan(d.z, d.x) * 0.1591549 + 0.5, 0.5 - asin(clamp(d.y, -1.0, 1.0)) * 0.3183099); }
float luma(vec3 c) { return dot(c, vec3(0.30, 0.59, 0.11)); }
#ifdef FX_BUMP
// Bump from a height value without tangents (Mikkelsen, "Bump mapping unparametrized surfaces").
vec3 bumpNormal(vec3 n, vec3 p, vec2 dh) {
    vec3 sx = dFdx(p); vec3 sy = dFdy(p);
    vec3 r1 = cross(sy, n); vec3 r2 = cross(n, sx);
    float det = dot(sx, r1);
    vec3 grad = sign(det) * (dh.x * r1 + dh.y * r2);
    return normalize(abs(det) * n - grad);
}
#endif
float ggxSpec(float nh, float nl, float nv, float rough) {
    float a = max(rough * rough, 0.012);
    float a2 = a * a;
    float d = nh * nh * (a2 - 1.0) + 1.0;
    float vis = 0.25 / mix(nl * nv, 1.0, a * 0.5 + 0.08);
    return min(a2 / (d * d) * vis, 24.0); // light is not divided by pi in this renderer, so neither is D
}
// Karis' mobile fit of the environment BRDF
vec3 envBrdf(vec3 f0, float rough, float nv) {
    vec4 r = rough * vec4(-1.0, -0.0275, -0.572, 0.022) + vec4(1.0, 0.0425, 1.04, -0.04);
    float a004 = min(r.x * r.x, exp2(-9.28 * nv)) * r.x + r.y;
    vec2 ab = vec2(-1.04, 1.04) * a004 + r.zw;
    return f0 * ab.x + ab.y;
}
// Room probe: the backdrop photo's mip chain stands in for a prefiltered reflection probe.
vec3 probe(vec3 dir, float rough) {
    vec3 e = textureLod(uEnvEquirectTex, envUv(dir), rough * 6.5).rgb;
    if (uNormalParams.z < 0.5) e = srgbToLinear(e);
    // below the horizon a toy on a desk sees the desk, not the photo's floor
    return mix(srgbToLinear(uGroundAmbient) * 0.9, e * uEnvTint, smoothstep(-0.22, 0.02, dir.y));
}
#ifdef FX_SHADOW
float dynamicShadow(vec3 p, vec3 n, float nl) {
    if (uShadowParams.z < 0.5) return 1.0;
    vec3 c = (uShadowMat * vec4(p + n * uShadowParams.y * (1.6 - nl), 1.0)).xyz;
    vec2 edge = smoothstep(vec2(0.5), vec2(0.42), abs(c.xy - 0.5));
    if (edge.x * edge.y <= 0.0 || c.z >= 1.0) return 1.0;
    float t = uShadowParams.x;
    float s = 0.0;
#if TIER <= 1
    // 4 hardware-filtered taps
    s += texture(uShadowTex, vec3(c.xy + vec2(-1.1, -0.5) * t, c.z));
    s += texture(uShadowTex, vec3(c.xy + vec2(0.5, -1.1) * t, c.z));
    s += texture(uShadowTex, vec3(c.xy + vec2(1.1, 0.5) * t, c.z));
    s += texture(uShadowTex, vec3(c.xy + vec2(-0.5, 1.1) * t, c.z));
    s *= 0.25;
#else
    // golden-angle spiral, turned per pixel so the few taps read as a smooth penumbra
#if TIER == 2
    const int N = 8; const float R = 3.2;
#else
    const int N = 14; const float R = 4.6;
#endif
    float a = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715)))) * 6.2831853;
    for (int i = 0; i < N; i++) {
        float r = sqrt((float(i) + 0.5) / float(N)) * R * t;
        s += texture(uShadowTex, vec3(c.xy + vec2(cos(a), sin(a)) * r, c.z));
        a += 2.3999632;
    }
    s /= float(N);
#endif
    return mix(1.0, s, edge.x * edge.y);
}
#endif

void main() {
#ifdef CLIP
    if (vWorldPos.y < uClipY) discard;
#endif
    vec4 texSample = texture(uBaseColorTex, vTexCoord);
    float camDist = length(uCameraPos - vWorldPos);
#ifdef FX_NOISE
    float grain = 0.0;
    vec4 macro = vec4(0.5);
    if (uGround.x > 0.5) {
        // three scales in world space so the pattern never lines up with the texture's own tiling:
        // broad stains (~1.6 m), blotches (~30 cm), fine tooth that fades out before it can shimmer
        macro = texture(uNoiseTex, vWorldPos.xz * 0.0061);
        vec4 mid = texture(uNoiseTex, vWorldPos.zx * 0.034 + macro.rg * 0.10);
#if TIER > 0
        if (uGround.z > 0.0) {
            // hide the repeat: cross-fade to the same texture shifted by an unrelated offset
            vec4 alt = texture(uBaseColorTex, vTexCoord * 0.83 + vec2(0.37, 0.61));
            texSample.rgb = mix(texSample.rgb, alt.rgb, smoothstep(0.42, 0.58, macro.g) * uGround.z);
        }
#endif
        float fineFade = 1.0 - smoothstep(14.0, 60.0, camDist);
        grain = (texture(uNoiseTex, vWorldPos.xz * 0.43).b - 0.5) * fineFade;
        float v = (macro.r - 0.5) * 1.05 + (mid.g - 0.5) * 0.85 + grain * 0.95;
        texSample.rgb *= 1.0 + v * uGround.y;
        // warm/cool drift so large areas aren't one flat hue
        texSample.rgb *= mix(vec3(1.07, 1.0, 0.90), vec3(0.93, 1.0, 1.09), clamp(mid.r * 1.6 - 0.3, 0.0, 1.0));
        // dust and smudges gathered in the low spots of the noise
        float smudge = smoothstep(0.50, 0.78, mid.a) * smoothstep(0.36, 0.62, macro.g);
        texSample.rgb = mix(texSample.rgb, texSample.rgb * 0.70 + vec3(0.02, 0.018, 0.015), smudge * min(uGround.y * 1.1, 0.8));
    }
#endif
    vec3 texLinear = (uNormalParams.y > 0.5) ? max(texSample.rgb, 0.0) : srgbToLinear(texSample.rgb);

    float alpha = texSample.a * uBaseColorFactor.a * uTintColor.a;
    if (uMaterialParams.z > 0.0 && alpha < uMaterialParams.z) discard;

    vec3 paintS = uPaintColor;
    if (uLivery.x > 0.5 && uLivery.x < 1.5) {
        float edge = smoothstep(uLivery.y - 0.015, uLivery.y + 0.015, vObjPos.y);
        paintS = mix(uLiveryColor, uPaintColor, edge);
    } else if (uLivery.x > 1.5 && uLivery.x < 2.5) {
        float ax = abs(vObjPos.x);
        float stripe = 1.0 - smoothstep(uLivery.z - 0.012, uLivery.z + 0.012, ax);
        float gap = 1.0 - smoothstep(uLivery.z * 0.28 - 0.01, uLivery.z * 0.28 + 0.01, ax);
        paintS = mix(uPaintColor, uLiveryColor, stripe * (1.0 - gap));
    } else if (uLivery.x > 2.5) {
        float t = clamp(vObjPos.z * uLivery.w + 0.5, 0.0, 1.0);
        paintS = mix(uLiveryColor, uPaintColor, smoothstep(0.15, 0.85, t));
    }
    vec3 baseLinear = mix(vVertColorLinear, srgbToLinear(clamp(paintS * vShade, 0.0, 1.0)), vPaint);
    vec3 albedo = texLinear * srgbToLinear(uBaseColorFactor.rgb) * baseLinear * srgbToLinear(uTintColor.rgb);
    if (abs(uMaterialParams.w) > 0.01) albedo = clamp(shiftHue(albedo, uMaterialParams.w), 0.0, 1.0);

    float paintSel = vPaint * step(0.5, uPaintMat.z);
    float metallic = clamp(mix(uMaterialParams.x, uPaintMat.x, paintSel), 0.0, 1.0);
    float roughness = clamp(mix(uMaterialParams.y, uPaintMat.y, paintSel), 0.06, 1.0);
    bool lite = uNormalParams.w > 0.5;

    vec3 N = normalize(vNormal);
    vec3 norm = N;
    float normalStrength = uNormalParams.x;
    if (normalStrength > 0.01) {
        vec3 T = normalize(vTangent - N * dot(vTangent, N));
        vec3 B = cross(N, T);
        vec3 mapN = texture(uNormalTex, vTexCoord).xyz * 2.0 - 1.0;
        mapN.xy *= normalStrength;
        norm = normalize(T * mapN.x + B * mapN.y + N * max(mapN.z, 0.1));
    }
#ifdef FX_BUMP
    float bumpFade = 1.0 - smoothstep(35.0, 110.0, camDist);
    if (uGround.x > 0.5) {
        // tooth of the ground: noise height in world space on top of the texture's own normal map
        float e = 0.30;
        vec2 q = vWorldPos.xz * 0.21;
        float h0 = texture(uNoiseTex, q).g;
        float hx = texture(uNoiseTex, q + vec2(e * 0.21, 0.0)).g;
        float hz = texture(uNoiseTex, q + vec2(0.0, e * 0.21)).g;
        vec2 slope = (vec2(hx, hz) - h0) / e * (0.075 * uGround.y + 0.02) * bumpFade;
        norm = normalize(norm - vec3(slope.x, 0.0, slope.y));
    }
#if TIER > 0
    else if (uMat.z > 0.0 && bumpFade > 0.0) {
        // props ship without normal maps: use the painted detail (grain, seams, cracks) as height
        vec2 du = dFdx(vTexCoord); vec2 dv = dFdy(vTexCoord);
        float h = luma(texSample.rgb);
        vec2 dh = vec2(luma(texture(uBaseColorTex, vTexCoord + du).rgb) - h, luma(texture(uBaseColorTex, vTexCoord + dv).rgb) - h);
        norm = bumpNormal(norm, vWorldPos, clamp(dh, -0.25, 0.25) * uMat.z * bumpFade);
    }
#endif
#endif

    vec3 viewDir = normalize(uCameraPos - vWorldPos);
    vec3 lightDir = normalize(uKeyLightDir);
    vec3 halfDir = normalize(lightDir + viewDir);
    float wet = 0.0;
#ifdef FX_ROUGH
    if (uGround.x > 0.5) {
        roughness = texture(uRoughTex, vTexCoord).r + (texture(uNoiseTex, vWorldPos.xz * 0.047).r - 0.5) * 0.34;
        if (uGround.w > 0.0) {
            // puddles collect where the broad noise is high, with a damp ring around them
            float pool = texture(uNoiseTex, vWorldPos.xz * 0.0125 + 0.31).a * 0.62 + texture(uNoiseTex, vWorldPos.zx * 0.033).r * 0.38;
            float level = mix(0.92, 0.46, uGround.w);
            float damp = smoothstep(level - 0.15, level, pool);
            wet = smoothstep(level, level + 0.045, pool);
            if (uGround.x > 1.5) { damp = max(damp, 0.55) * 0.75; wet *= 0.0; } // the road only gets a damp sheen: a puddle there would read as a hazard
            albedo *= mix(1.0, mix(0.86, 0.58, clamp(roughness * 1.3, 0.0, 1.0)), damp);
            roughness = mix(roughness, roughness * 0.52, damp);
            roughness = mix(roughness, 0.05, wet);
            norm = normalize(mix(norm, N, max(wet * 0.94, uGround.x > 1.5 ? 0.45 * damp : 0.0))); // a water film fills the tooth
        }
        roughness = clamp(roughness, 0.05, 1.0);
    } else {
        roughness = clamp(roughness + (0.45 - luma(texSample.rgb)) * uSss.w, 0.06, 1.0);
    }
#endif

    vec3 ambientLight = mix(srgbToLinear(uGroundAmbient), srgbToLinear(uSkyAmbient), norm.y * 0.5 + 0.5);
    float nDotL = max(dot(norm, lightDir), 0.0);
    float nDotV = max(dot(norm, viewDir), 0.001);
    float nDotH = max(dot(norm, halfDir), 0.0);
    float shadow = 1.0;
    float ao = 1.0;
#if defined(FX_AO) || defined(FX_SHADOW)
    vec3 bake = vec3(1.0);
    if (uMask.z > 0.5 && abs(uGround.x) + uMask.y > 0.5) bake = texture(uBakeTex, vWorldPos.xz * uBakeRect.xy + 0.5).rgb;
    float raised = smoothstep(0.35, 0.75, vWorldPos.y);
#endif
#ifdef FX_AO
    ao = vAo;
    if (uGround.x > 0.5) ao = mix(bake.r, sqrt(bake.b), raised);
    ao = mix(ao, 1.0, 0.08);
#endif
#ifdef FX_SHADOW
    float sun = uGround.x > 0.5 ? mix(bake.g, bake.b, raised) : mix(1.0, mix(bake.g, 1.0, smoothstep(1.6, 4.5, vWorldPos.y)), uMask.y);
    // big static shadows stay light so the road is always readable; small moving ones can be deep
    shadow = min(mix(0.24, 1.0, sun), mix(0.05, 1.0, dynamicShadow(vWorldPos, N, max(dot(N, lightDir), 0.0))));
    ambientLight *= mix(0.62, 1.0, shadow);
    ambientLight = mix(vec3(luma(ambientLight)), ambientLight, mix(0.45, 1.0, shadow)); // skylight tint, not purple paint
#endif
    ambientLight *= ao;

    float shininess = mix(128.0, 8.0, roughness);
    float specStrength = mix(0.85, 0.08, roughness) * (0.35 + 0.65 * metallic);
    float specTerm = pow(nDotH, shininess) * specStrength;
    float fresnel = pow(1.0 - nDotV, 4.0) * (1.0 - roughness * 0.7);
    vec3 diffuseColor = albedo * (1.0 - metallic * 0.65);
    vec3 specColor = mix(vec3(1.0), albedo, metallic);
    vec3 keyLinear = srgbToLinear(uKeyLightColor) * shadow;
#ifdef FX_ROUGH
    vec3 f0 = mix(vec3(0.04), albedo, metallic);
    float vh = max(dot(viewDir, halfDir), 0.0);
    vec3 f = f0 + (1.0 - f0) * exp2(-9.0 * vh);
    diffuseColor = albedo * (1.0 - metallic * 0.88);
    vec3 specLight = f * (ggxSpec(nDotH, nDotL, nDotV, roughness) * nDotL * 1.25);
#else
    vec3 specLight = specColor * (specTerm + fresnel * 0.25);
    vec3 f0 = mix(vec3(0.04), albedo, metallic);
#endif

    vec3 lit = diffuseColor * (ambientLight * 1.15 + keyLinear * nDotL * 1.25)
             + keyLinear * specLight;
#ifdef FX_SSS
    if (uMat.x > 0.0) {
        // cheap subsurface: light wraps past the terminator, and thin parts glow when lit from behind
        float nl = dot(norm, lightDir);
        float wrap = max((nl + 0.55) / 2.4, 0.0) - max(nl, 0.0) * 0.35;
        float back = pow(max(dot(viewDir, -normalize(lightDir + norm * 0.45)), 0.0), 2.5);
        vec3 through = uSss.rgb * uMat.x;
        lit += albedo * through * keyLinear * (max(wrap, 0.0) * 0.85 + back * 1.6);
        lit += albedo * through * ambientLight * 0.35;
        vec3 toLamp = normalize(uPointLightPos - vWorldPos);
        lit += albedo * through * srgbToLinear(uPointLightColor) * pow(max(dot(viewDir, -toLamp), 0.0), 2.0) * 0.5;
    }
#endif

    // v7 car paint: highlight on glossy painted panels + pearl colour flip
#ifndef FX_CLEARCOAT
    float clear = lite ? 0.0 : paintSel * (1.0 - smoothstep(0.30, 0.75, roughness));
    lit += keyLinear * (pow(nDotH, 240.0) * 1.1 + fresnel * 0.10) * clear;
#endif
    if (paintSel > 0.5 && uPaintMat.z > 1.5) {
        lit *= mix(vec3(1.0), vec3(0.80, 0.95, 1.22), clamp(fresnel * 2.2, 0.0, 1.0));
    }

    if (!lite) {
        vec3 toPoint = uPointLightPos - vWorldPos;
        float distSq = dot(toPoint, toPoint);
        vec3 ptDir = toPoint * inversesqrt(max(distSq, 0.01));
        lit += diffuseColor * srgbToLinear(uPointLightColor) * (max(dot(norm, ptDir), 0.0) * 0.75 * ao / (1.0 + distSq * 0.00038));
    }

#ifndef FX_REFLECT
    float reflectWeight = clamp((1.0 - roughness) * 0.35 + metallic * 0.28, 0.0, 0.52);
    if (reflectWeight > 0.05 && !lite) {
        vec3 envSample = texture(uEnvEquirectTex, envUv(reflect(-viewDir, norm))).rgb;
        vec3 envLinear = (uNormalParams.z > 0.5) ? envSample : srgbToLinear(envSample);
        lit = mix(lit, envLinear * specColor, reflectWeight * (0.4 + 0.6 * fresnel));
    }
#endif
#ifdef FX_REFLECT
    {
        vec3 rd = reflect(-viewDir, norm);
        vec3 env = probe(rd, roughness);
#if TIER >= 2
        if (uGround.x > 0.5 && uPlanarParams.z > 0.5) {
            // ground-level surfaces mirror the real scene; raised road falls back to the room probe
            float flat0 = 1.0 - smoothstep(0.25, 0.60, vWorldPos.y);
            vec2 uv = gl_FragCoord.xy * uPlanarParams.xy + norm.xz * vec2(0.05, 0.10) * (1.0 - wet * 0.6);
            vec3 mirror = srgbToLinear(textureLod(uPlanarTex, clamp(uv, 0.002, 0.998), roughness * uPlanarParams.w).rgb);
            env = mix(env, mirror, flat0);
        }
#endif
        float occ = clamp(ao + (nDotV + ao) * (nDotV + ao) * 0.5 - 0.35, 0.0, 1.0) * mix(0.55, 1.0, shadow);
        lit += env * envBrdf(f0, roughness, nDotV) * occ * 1.25;
    }
#endif
#ifdef FX_CLEARCOAT
    {
        float coat = max(uMat.w, paintSel * (1.0 - smoothstep(0.30, 0.75, uPaintMat.y)));
        if (coat > 0.01) {
            // a second, smooth layer that ignores the bumps underneath
            float cv = max(dot(N, viewDir), 0.001);
            float fc = (0.04 + 0.96 * pow(1.0 - cv, 5.0)) * coat;
            float ch = max(dot(N, halfDir), 0.0);
            lit *= 1.0 - fc * 0.8;
            vec3 crd = reflect(-viewDir, N);
            lit += keyLinear * min(ggxSpec(ch, max(dot(N, lightDir), 0.0), cv, 0.16), 14.0) * 0.075 * coat * max(dot(N, lightDir), 0.0) * 4.0;
            lit += probe(crd, 0.03) * (fc * 1.5 + 0.075 * coat) * 1.6 * mix(0.5, 1.0, ao);
#if TIER >= 2
            // metallic flake in the base coat, only near the camera
            if (paintSel > 0.5 && uPaintMat.x > 0.3) {
                float fl = texture(uNoiseTex, vObjPos.xz * 2.3 + vObjPos.y * 1.7).b;
                lit += albedo * smoothstep(0.80, 0.92, fl) * 0.55 * nDotH * (1.0 - smoothstep(9.0, 20.0, camDist));
            }
#endif
        }
    }
#endif
    float emissive = 0.0;
#ifdef FX_EMISSIVE
    if (uEmissive.a > 0.0) {
        float glow = mix(1.0, luma(texLinear) * 2.2 + 0.12, step(0.5, uMat.y));
        lit += uEmissive.rgb * uEmissive.a * glow;
        emissive = clamp(uEmissive.a * glow * 0.6, 0.0, 1.0);
    }
#endif

    float fogFactor = clamp((camDist - 180.0) / 280.0, 0.0, 0.48);
    vec3 finalLinear = mix(lit, srgbToLinear(uFogColor), fogFactor);

    fragColor = vec4(linearToSrgb(acesToneMap(finalLinear * 1.15)), alpha);
    if (uMask.x > 0.5) fragColor.a = emissive * (1.0 - fogFactor);
}
"""

    /** Position-only pass for the shadow map. */
    const val DEPTH_VERTEX = """#version 300 es
precision highp float;
uniform mat4 uMvpMatrix;
in vec3 aPosition;
void main() { gl_Position = uMvpMatrix * vec4(aPosition, 1.0); }
"""
    const val DEPTH_FRAGMENT = """#version 300 es
precision mediump float;
void main() { }
"""
}
