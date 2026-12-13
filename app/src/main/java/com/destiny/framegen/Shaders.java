package com.destiny.framegen;

/**
 * Shaders GLSL ES 3.0 del motor de frame generation.
 * Movimiento: busqueda por bloques en piramide (1/32 -> 1/16 -> 1/8 -> 1/4 -> 1/2) con filtro mediana.
 * Probado fuera del dispositivo con Mesa sobre escenas sinteticas.
 */
final class Shaders {
    private Shaders() { }

    /** Triangulo que cubre toda la pantalla, sin buffers. */
    static final String VERT =
            "#version 300 es\n" +
            "out vec2 vUv;\n" +
            "void main(){\n" +
            "  vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));\n" +
            "  vUv = p;\n" +
            "  gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);\n" +
            "}\n";

    static final String COPY_OES =
            "#version 300 es\n" +
            "#extension GL_OES_EGL_image_external_essl3 : require\n" +
            "precision mediump float;\n" +
            "uniform samplerExternalOES uTex;\n" +
            "uniform mat4 uM;\n" +
            "in vec2 vUv; out vec4 o;\n" +
            "void main(){ o = vec4(texture(uTex, (uM * vec4(vUv, 0.0, 1.0)).xy).rgb, 1.0); }\n";

    private static final String LUMA =
            "uniform sampler2D uA; uniform sampler2D uB;\n" +
            "uniform vec2 uTexel; uniform float uLod;\n" +
            "in vec2 vUv; out vec4 o;\n" +
            "float LA(vec2 uv){ return dot(textureLod(uA, uv, uLod).rgb, vec3(0.299, 0.587, 0.114)); }\n" +
            "float LB(vec2 uv){ return dot(textureLod(uB, uv, uLod).rgb, vec3(0.299, 0.587, 0.114)); }\n" +
            // costo de un desplazamiento d (uv): parche 3x3, simetrico (A hacia atras, B hacia adelante)
            "float cost(vec2 d){\n" +
            "  vec2 hh = d * 0.5; float c = 0.0;\n" +
            "  for (int j = -1; j <= 1; j++) for (int i = -1; i <= 1; i++) {\n" +
            "    vec2 off = vec2(float(i), float(j)) * uTexel;\n" +
            "    c += abs(LA(vUv - hh + off) - LB(vUv + hh + off));\n" +
            "  }\n" +
            "  return c;\n" +
            "}\n";

    /** Detecta si dos frames son distintos: maxima diferencia en bloques de 32x32 px. */
    static final String DIFF =
            "#version 300 es\n" +
            "precision mediump float;\n" +
            "uniform sampler2D uA; uniform sampler2D uB; uniform vec2 uTexel;\n" +
            "in vec2 vUv; out vec4 o;\n" +
            "void main(){\n" +
            "  float m = 0.0;\n" +
            "  for (int j = 0; j < 4; j++) for (int i = 0; i < 4; i++) {\n" +
            "    vec2 uv = vUv + (vec2(float(i), float(j)) - 1.5) * uTexel;\n" +
            "    vec3 a = textureLod(uA, uv, 3.0).rgb; vec3 b = textureLod(uB, uv, 3.0).rgb;\n" +
            "    vec3 d = abs(a - b); m = max(m, max(d.r, max(d.g, d.b)));\n" +
            "  }\n" +
            "  o = vec4(m, 0.0, 0.0, 1.0);\n" +
            "}\n";

    /** Busqueda amplia alrededor de 0 en el nivel mas grueso. */
    static String coarse(int r) {
        return "#version 300 es\n" +
                "precision highp float;\n" +
                "#define R " + r + "\n" +
                LUMA +
                "void main(){\n" +
                "  float best = cost(vec2(0.0)) - 0.02; vec2 bd = vec2(0.0);\n" +
                "  for (int y = -R; y <= R; y++) for (int x = -R; x <= R; x++) {\n" +
                "    vec2 v = vec2(float(x), float(y));\n" +
                "    vec2 d = v * uTexel;\n" +
                "    float c = cost(d) + 0.004 * length(v);\n" +
                "    if (c < best) { best = c; bd = d; }\n" +
                "  }\n" +
                "  o = vec4(bd, best, 1.0);\n" +
                "}\n";
    }

    /** Refinado en un nivel mas fino: mejor prediccion (propia o de vecinos) +/- rr texels. */
    static String refine(int rr) {
        return "#version 300 es\n" +
                "precision highp float;\n" +
                "#define RR " + rr + "\n" +
                "uniform sampler2D uM;\n" +
                LUMA +
                "void main(){\n" +
                "  float best = cost(vec2(0.0)); vec2 bd = vec2(0.0);\n" +
                "  vec2 cands[5];\n" +
                "  cands[0] = texture(uM, vUv).xy;\n" +
                "  cands[1] = texture(uM, vUv + vec2(2.0, 0.0) * uTexel).xy;\n" +
                "  cands[2] = texture(uM, vUv - vec2(2.0, 0.0) * uTexel).xy;\n" +
                "  cands[3] = texture(uM, vUv + vec2(0.0, 2.0) * uTexel).xy;\n" +
                "  cands[4] = texture(uM, vUv - vec2(0.0, 2.0) * uTexel).xy;\n" +
                "  vec2 pred = cands[0]; float pc = 1e9;\n" +
                "  for (int k = 0; k < 5; k++) { float c = cost(cands[k]); if (c < pc) { pc = c; pred = cands[k]; } }\n" +
                "  for (int y = -RR; y <= RR; y++) for (int x = -RR; x <= RR; x++) {\n" +
                "    vec2 d = pred + vec2(float(x), float(y)) * uTexel;\n" +
                "    float c = cost(d) + 0.003 * length(vec2(float(x), float(y)));\n" +
                "    if (c < best) { best = c; bd = d; }\n" +
                "  }\n" +
                "  o = vec4(bd, best, 1.0);\n" +
                "}\n";
    }

    /** Mediana vectorial 3x3 para quitar vectores erroneos. */
    static final String SMOOTH =
            "#version 300 es\n" +
            "precision highp float;\n" +
            "uniform sampler2D uM; uniform vec2 uTexel;\n" +
            "in vec2 vUv; out vec4 o;\n" +
            "void main(){\n" +
            "  vec2 v[9]; int k = 0;\n" +
            "  for (int j = -1; j <= 1; j++) for (int i = -1; i <= 1; i++) {\n" +
            "    v[k] = texture(uM, vUv + vec2(float(i), float(j)) * uTexel).xy; k++;\n" +
            "  }\n" +
            "  float best = 1e9; vec2 bv = v[4];\n" +
            "  for (int a = 0; a < 9; a++) {\n" +
            "    float s = 0.0;\n" +
            "    for (int b = 0; b < 9; b++) s += length(v[a] - v[b]);\n" +
            "    if (s < best) { best = s; bv = v[a]; }\n" +
            "  }\n" +
            "  o = vec4(bv, 0.0, 1.0);\n" +
            "}\n";

    /**
     * Dibuja el frame intermedio en el instante uT (0 = frame A, 1 = frame B).
     * - Pixeles quietos (HUD, menus) no se mueven.
     * - En los bordes, si una muestra sale de la pantalla se usa la otra.
     * - Si nada encaja, se usa el frame real mas cercano (evita "fantasmas").
     */
    static final String WARP =
            "#version 300 es\n" +
            "precision highp float;\n" +
            "uniform sampler2D uA; uniform sampler2D uB; uniform sampler2D uM;\n" +
            "uniform float uT; uniform float uUseMotion;\n" +
            "uniform float uStaticBias; uniform vec2 uBlendRange;\n" +
            "in vec2 vUv; out vec4 o;\n" +
            "void main(){\n" +
            "  vec2 d = texture(uM, clamp(vUv, vec2(0.035), vec2(0.965))).xy * uUseMotion;\n" +
            "  vec2 ua = vUv - uT * d; vec2 ub = vUv + (1.0 - uT) * d;\n" +
            "  vec3 a = textureLod(uA, ua, 0.0).rgb;\n" +
            "  vec3 b = textureLod(uB, ub, 0.0).rgb;\n" +
            "  float ew = length(a - b);\n" +
            "  vec3 a0 = textureLod(uA, vUv, 0.0).rgb; vec3 b0 = textureLod(uB, vUv, 0.0).rgb;\n" +
            "  float es = length(a0 - b0);\n" +
            "  if (es < ew * uStaticBias + 0.03) { a = a0; b = b0; ew = es; }\n" +
            "  else {\n" +
            "    bool oa = any(lessThan(ua, vec2(0.0))) || any(greaterThan(ua, vec2(1.0)));\n" +
            "    bool ob = any(lessThan(ub, vec2(0.0))) || any(greaterThan(ub, vec2(1.0)));\n" +
            "    if (oa && !ob) { a = b; ew = 0.0; } else if (ob && !oa) { b = a; ew = 0.0; }\n" +
            "  }\n" +
            "  vec3 blend = mix(a, b, uT);\n" +
            "  float w = smoothstep(uBlendRange.x, uBlendRange.y, ew);\n" +
            "  vec3 nearest = uT < 0.5 ? a : b;\n" +
            "  o = vec4(mix(blend, nearest, w), 1.0);\n" +
            "}\n";

    static final String TEXT =
            "#version 300 es\n" +
            "precision mediump float;\n" +
            "uniform sampler2D uTex;\n" +
            "in vec2 vUv; out vec4 o;\n" +
            "void main(){ o = texture(uTex, vec2(vUv.x, 1.0 - vUv.y)); }\n";
}
