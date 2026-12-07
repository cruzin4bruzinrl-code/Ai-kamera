package se.rob.aikamera

/** GLSL for the AI pipeline. All uv are GL convention: (0,0) bottom-left of the upright image. */
object Shaders {

    const val VS = """#version 300 es
out vec2 vUv;
void main() {
    vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
    vUv = p;
    gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
}
"""

    private const val COMMON = """
float luma(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }
"""

    /** Pass 1: camera/photo -> colour-corrected upright frame, with digital zoom and Catmull-Rom upscaling. */
    fun enhance(oes: Boolean): String {
        val head = if (oes)
            "#version 300 es\n#extension GL_OES_EGL_image_external_essl3 : require\nprecision highp float;\nuniform samplerExternalOES uTex;\n"
        else
            "#version 300 es\nprecision highp float;\nuniform sampler2D uTex;\n"
        return head + COMMON + """
uniform mat4 uM;
uniform int uRot;          // fallback rotation when the buffer transform lacks it: 0, 90, 270
uniform vec2 uSize;        // upright source size in px
uniform float uZoom;       // digital zoom (>= 1)
uniform int uCubic;
uniform float uOn;         // 0..1 crossfade original -> AI
uniform vec3 uGain;        // white balance
uniform vec3 uLevels;      // black, white, gamma
uniform float uVib;
in vec2 vUv;
out vec4 o;

vec3 S(vec2 uv) {
    if (uRot == 90) uv = vec2(1.0 - uv.y, uv.x);
    else if (uRot == 270) uv = vec2(uv.y, 1.0 - uv.x);
    return texture(uTex, (uM * vec4(uv, 0.0, 1.0)).xy).rgb;
}

vec3 cubic(vec2 uv) {
    vec2 sp = uv * uSize;
    vec2 tp = floor(sp - 0.5) + 0.5;
    vec2 f = sp - tp;
    vec2 w0 = f * (-0.5 + f * (1.0 - 0.5 * f));
    vec2 w1 = 1.0 + f * f * (-2.5 + 1.5 * f);
    vec2 w2 = f * (0.5 + f * (2.0 - 1.5 * f));
    vec2 w3 = f * f * (-0.5 + 0.5 * f);
    vec2 w12 = w1 + w2;
    vec2 t0 = (tp - 1.0) / uSize;
    vec2 t3 = (tp + 2.0) / uSize;
    vec2 t12 = (tp + w2 / w12) / uSize;
    vec3 r = vec3(0.0);
    r += S(vec2(t0.x, t0.y)) * w0.x * w0.y;
    r += S(vec2(t12.x, t0.y)) * w12.x * w0.y;
    r += S(vec2(t3.x, t0.y)) * w3.x * w0.y;
    r += S(vec2(t0.x, t12.y)) * w0.x * w12.y;
    r += S(vec2(t12.x, t12.y)) * w12.x * w12.y;
    r += S(vec2(t3.x, t12.y)) * w3.x * w12.y;
    r += S(vec2(t0.x, t3.y)) * w0.x * w3.y;
    r += S(vec2(t12.x, t3.y)) * w12.x * w3.y;
    r += S(vec2(t3.x, t3.y)) * w3.x * w3.y;
    return clamp(r, 0.0, 1.0);
}

void main() {
    vec2 uv = 0.5 + (vUv - 0.5) / uZoom;
    vec3 raw = uCubic == 1 ? cubic(uv) : S(uv);
    vec3 c = raw * uGain;
    c = clamp((c - uLevels.x) / (uLevels.y - uLevels.x), 0.0, 1.0);
    c = pow(c, vec3(uLevels.z));
    // Natural vibrance: lift muted colours, protect skin and already-saturated colours.
    float mx = max(c.r, max(c.g, c.b));
    float mn = min(c.r, min(c.g, c.b));
    float sat = mx - mn;
    float skin = smoothstep(0.01, 0.06, c.r - c.g) * smoothstep(0.01, 0.06, c.g - c.b) * (1.0 - smoothstep(0.25, 0.5, sat));
    float v = uVib * (1.0 - sat) * (1.0 - 0.75 * skin);
    float l = luma(c);
    c = clamp(mix(vec3(l), c, 1.0 + v), 0.0, 1.0);
    o = vec4(mix(raw, c, uOn), 1.0);
}
"""
    }

    /** 4x4 box downsample using four bilinear taps. */
    const val DOWN = """#version 300 es
precision mediump float;
uniform sampler2D uTex;
uniform vec2 uTexel; // source texel
in vec2 vUv;
out vec4 o;
void main() {
    vec2 d = uTexel;
    o = 0.25 * (texture(uTex, vUv + vec2(-d.x, -d.y)) + texture(uTex, vUv + vec2(d.x, -d.y))
              + texture(uTex, vUv + vec2(-d.x, d.y)) + texture(uTex, vUv + vec2(d.x, d.y)));
}
"""

    /** Pass 2: edge-preserving denoise, halo-free adaptive sharpening and local tone (clarity + shadow lift). */
    const val DETAIL = """#version 300 es
precision highp float;
uniform sampler2D uTex;
uniform sampler2D uBlur;   // quarter-res frame
uniform vec2 uTexel;
uniform vec2 uBlurTexel;
uniform float uOn;
uniform float uSharp;
uniform float uDenoise;
uniform float uClarity;
uniform float uShadow;
uniform float uHigh;
uniform int uFlip;
in vec2 vUv;
out vec4 o;
float luma(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }
void main() {
    vec2 uv = uFlip == 1 ? vec2(vUv.x, 1.0 - vUv.y) : vUv;
    vec2 t = uTexel;
    vec3 c = texture(uTex, uv).rgb;
    if (uOn < 0.002) { o = vec4(c, 1.0); return; }
    vec3 n = texture(uTex, uv + vec2(0.0, t.y)).rgb;
    vec3 s = texture(uTex, uv - vec2(0.0, t.y)).rgb;
    vec3 e = texture(uTex, uv + vec2(t.x, 0.0)).rgb;
    vec3 w = texture(uTex, uv - vec2(t.x, 0.0)).rgb;
    vec3 ne = texture(uTex, uv + t).rgb;
    vec3 sw = texture(uTex, uv - t).rgb;
    vec3 nw = texture(uTex, uv + vec2(-t.x, t.y)).rgb;
    vec3 se = texture(uTex, uv + vec2(t.x, -t.y)).rgb;

    // Edge-preserving (bilateral) denoise.
    float k = 900.0;   // only true noise is averaged; real texture is left alone
    vec3 acc = c; float ws = 1.0; float wt;
    wt = exp(-dot(n - c, n - c) * k); acc += n * wt; ws += wt;
    wt = exp(-dot(s - c, s - c) * k); acc += s * wt; ws += wt;
    wt = exp(-dot(e - c, e - c) * k); acc += e * wt; ws += wt;
    wt = exp(-dot(w - c, w - c) * k); acc += w * wt; ws += wt;
    wt = 0.7 * exp(-dot(ne - c, ne - c) * k); acc += ne * wt; ws += wt;
    wt = 0.7 * exp(-dot(sw - c, sw - c) * k); acc += sw * wt; ws += wt;
    wt = 0.7 * exp(-dot(nw - c, nw - c) * k); acc += nw * wt; ws += wt;
    wt = 0.7 * exp(-dot(se - c, se - c) * k); acc += se * wt; ws += wt;
    vec3 d = mix(c, acc / ws, uDenoise);

    // Contrast-adaptive sharpening: strong on fine texture, backs off near hard edges (no halos).
    vec3 mn = min(c, min(min(n, s), min(e, w)));
    vec3 mx = max(c, max(max(n, s), max(e, w)));
    vec3 amp = sqrt(clamp(min(mn, 1.0 - mx) / max(mx, vec3(1e-4)), 0.0, 1.0));
    vec3 hp = c - (n + s + e + w + 0.5 * (ne + sw + nw + se)) / 6.0;
    vec3 r = d + hp * amp * uSharp;

    // Local tone: large-scale luminance from the quarter-res frame.
    vec2 b = uBlurTexel * 1.5;
    vec3 bl = 0.2 * (texture(uBlur, uv).rgb + texture(uBlur, uv + vec2(b.x, 0.0)).rgb + texture(uBlur, uv - vec2(b.x, 0.0)).rgb
                   + texture(uBlur, uv + vec2(0.0, b.y)).rgb + texture(uBlur, uv - vec2(0.0, b.y)).rgb);
    float B = luma(bl);
    float L = max(luma(r), 1e-3);
    float Ln = L + uClarity * (L - B) * (1.0 - abs(2.0 * B - 1.0));
    Ln += uShadow * pow(1.0 - B, 2.5) * 0.30 * smoothstep(0.0, 0.08, L);      // open up shadows
    Ln -= uHigh * smoothstep(0.55, 1.0, B) * max(Ln - 0.42, 0.0) * 0.55;       // recover highlights

    r *= clamp(Ln / L, 0.5, 2.4);
    o = vec4(mix(c, clamp(r, 0.0, 1.0), uOn), 1.0);
}
"""

    /** Display: fits the frame, fills the rest with its own dimmed light, and renders live frosted glass panels. */
    const val DISPLAY = """#version 300 es
precision highp float;
uniform sampler2D uFrame;
uniform sampler2D uBlur;     // 1/16-res frame
uniform sampler2D uRaw;      // untouched frame for split compare
uniform float uSplit;        // divider x in px, < 0 = off
uniform vec2 uBlurTexel;
uniform vec2 uRes;           // display px
uniform vec4 uFrameRect;     // l, t, r, b in display px (top-left origin)
uniform int uMirror;
uniform float uVeil;         // 0..1 blur over the whole frame (mode switches)
uniform float uFlash;        // 0..1 capture flash
uniform int uCount;
uniform vec4 uRect[4];
uniform vec2 uRA[4];         // radius px, opacity
in vec2 vUv;
out vec4 o;

float luma(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }

vec2 frameUv(vec2 p) {
    vec2 f = (p - uFrameRect.xy) / (uFrameRect.zw - uFrameRect.xy);
    f.y = 1.0 - f.y;
    if (uMirror == 1) f.x = 1.0 - f.x;
    return f;
}

vec3 soft(vec2 uv) {
    vec2 b = uBlurTexel;
    vec3 c = texture(uBlur, uv).rgb * 0.2;
    c += texture(uBlur, uv + vec2(b.x, b.y)).rgb * 0.1;
    c += texture(uBlur, uv + vec2(-b.x, b.y)).rgb * 0.1;
    c += texture(uBlur, uv + vec2(b.x, -b.y)).rgb * 0.1;
    c += texture(uBlur, uv + vec2(-b.x, -b.y)).rgb * 0.1;
    c += texture(uBlur, uv + vec2(2.0 * b.x, 0.0)).rgb * 0.1;
    c += texture(uBlur, uv - vec2(2.0 * b.x, 0.0)).rgb * 0.1;
    c += texture(uBlur, uv + vec2(0.0, 2.0 * b.y)).rgb * 0.1;
    c += texture(uBlur, uv - vec2(0.0, 2.0 * b.y)).rgb * 0.1;
    return c;
}

float inside(vec2 f) { vec2 q = step(vec2(0.0), f) * step(f, vec2(1.0)); return q.x * q.y; }

vec3 scene(vec2 p) {
    vec2 f = frameUv(p);
    vec3 amb = soft(clamp(f, 0.0, 1.0)) * 0.30;
    if (inside(f) < 0.5) return amb;
    vec3 c = (uSplit >= 0.0 && p.x < uSplit) ? texture(uRaw, f).rgb : texture(uFrame, f).rgb;
    return mix(c, soft(f), uVeil);
}

vec3 glassScene(vec2 p) {
    vec2 f = frameUv(p);
    vec3 c = soft(clamp(f, 0.0, 1.0));
    return inside(f) > 0.5 ? c : c * 0.30;
}

float sdBox(vec2 p, vec4 r, float rad) {
    vec2 c = 0.5 * (r.xy + r.zw);
    vec2 h = 0.5 * (r.zw - r.xy) - rad;
    vec2 q = abs(p - c) - h;
    return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - rad;
}

void main() {
    vec2 p = vec2(gl_FragCoord.x, uRes.y - gl_FragCoord.y);
    vec3 col = scene(p);
    for (int i = 0; i < 4; i++) {
        if (i >= uCount) break;
        vec4 r = uRect[i];
        float rad = uRA[i].x;
        float a = uRA[i].y;
        if (a < 0.003) continue;
        // soft offset shadow below the panel
        float ds = sdBox(p - vec2(0.0, 6.0), r, rad);
        col *= 1.0 - 0.22 * a * (1.0 - smoothstep(-4.0, 22.0, ds));
        float d = sdBox(p, r, rad);
        float m = (1.0 - smoothstep(-0.8, 0.8, d)) * a;
        if (m > 0.0) {
            vec2 c = 0.5 * (r.xy + r.zw);
            float edge = 1.0 - smoothstep(0.0, 22.0, -d);
            vec2 rp = p - (p - c) * 0.10 * edge;            // refractive lens at the rim
            vec3 g = glassScene(rp);
            g = mix(vec3(luma(g)), g, 1.3);                 // liquid glass keeps colour alive
            g = g * 0.66 + 0.05;                            // frost
            g *= min(1.0, 0.34 / max(luma(g), 1e-3));       // smoked on bright scenes so white ink stays legible
            float top = clamp((c.y - p.y) / max(r.w - r.y, 1.0) + 0.5, 0.0, 1.0);
            float rim = 1.0 - smoothstep(0.0, 1.4, abs(d + 0.9));
            g += rim * (0.10 + 0.32 * top);
            col = mix(col, g, m);
        }
    }
    col = mix(col, vec3(1.0), uFlash * 0.55);
    o = vec4(col, 1.0);
}
"""

    /** Burst merge: resample one frame (aligned, sub-pixel) into the output grid; robust weight vs the reference. */
    const val ACCUM = """#version 300 es
precision highp float;
uniform sampler2D uTex;
uniform sampler2D uRef;
uniform vec2 uSrc;       // source size px
uniform vec4 uCrop;      // x, y, w, h (px, top-down)
uniform vec2 uShift;     // px: where reference content sits in this frame
uniform float uRobust;   // 0 = reference frame
in vec2 vUv;
out vec4 o;
vec3 cubic(sampler2D t, vec2 sp) {
    vec2 tp = floor(sp - 0.5) + 0.5;
    vec2 f = sp - tp;
    vec2 w0 = f * (-0.5 + f * (1.0 - 0.5 * f));
    vec2 w1 = 1.0 + f * f * (-2.5 + 1.5 * f);
    vec2 w2 = f * (0.5 + f * (2.0 - 1.5 * f));
    vec2 w3 = f * f * (-0.5 + 0.5 * f);
    vec2 w12 = w1 + w2;
    vec2 t0 = (tp - 1.0) / uSrc;
    vec2 t3 = (tp + 2.0) / uSrc;
    vec2 t12 = (tp + w2 / w12) / uSrc;
    vec3 r = texture(t, vec2(t0.x, t0.y)).rgb * w0.x * w0.y
           + texture(t, vec2(t12.x, t0.y)).rgb * w12.x * w0.y
           + texture(t, vec2(t3.x, t0.y)).rgb * w3.x * w0.y
           + texture(t, vec2(t0.x, t12.y)).rgb * w0.x * w12.y
           + texture(t, vec2(t12.x, t12.y)).rgb * w12.x * w12.y
           + texture(t, vec2(t3.x, t12.y)).rgb * w3.x * w12.y
           + texture(t, vec2(t0.x, t3.y)).rgb * w0.x * w3.y
           + texture(t, vec2(t12.x, t3.y)).rgb * w12.x * w3.y
           + texture(t, vec2(t3.x, t3.y)).rgb * w3.x * w3.y;
    return clamp(r, 0.0, 1.0);
}
void main() {
    vec2 q = vec2(vUv.x, 1.0 - vUv.y);
    vec2 p = uCrop.xy + q * uCrop.zw;
    vec3 c = cubic(uTex, p + uShift);
    float w = 1.0;
    if (uRobust > 0.0) {
        vec3 r = cubic(uRef, p);
        vec3 d = c - r;
        w = exp(-dot(d, d) * uRobust);
    }
    o = vec4(c * w, w);
}
"""

    const val NORM = """#version 300 es
precision highp float;
uniform sampler2D uTex;
in vec2 vUv;
out vec4 o;
void main() { vec4 a = texture(uTex, vUv); o = vec4(a.rgb / max(a.a, 1e-4), 1.0); }
"""

    /** Encoder: upright portrait frame -> landscape sensor-native buffer (player rotates by the orientation hint). */
    const val ENCODE = """#version 300 es
precision mediump float;
uniform sampler2D uTex;
in vec2 vUv;
out vec4 o;
void main() { o = vec4(texture(uTex, vec2(vUv.y, 1.0 - vUv.x)).rgb, 1.0); }
"""
}
