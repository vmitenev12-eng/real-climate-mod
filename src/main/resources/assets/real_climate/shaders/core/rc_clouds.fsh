#version 150

in vec3 vView;

uniform mat4 InvViewMat;
uniform vec4 uSun;     // xyz - направление на солнце, w - яркость
uniform vec4 uMoon;    // xyz - направление на луну, w - яркость
uniform vec4 uCloud;   // x - покрытие (0..1 обычное, 1..2 - переход к сплошной облачности в дождь), y - плотность, z - шаг оболочек (доля дистанции), w - шаг оболочек (блоки)
uniform vec4 uCloud2;  // x - грозовая тьма, y - перистые, z - гало, w - время (с)
uniform vec4 uWind;    // x, y - смещение облаков по x и z (блоки)
uniform vec4 uQual;    // w - выборок света
uniform vec4 uCam;     // xyz - позиция камеры в мире (блоки), w - режим: 0 купол (небо), 1 оболочка (облака в мире)
uniform vec4 uLayer;   // x - основание облаков (блоки), y - макс. высота облаков, z - дальность оболочек, w - коэффициент ослабления
uniform vec4 uSky;     // rgb - цвет неба, какой сейчас рисует игра (с учётом времени суток и погоды)

out vec4 fragColor;

const float PI = 3.14159265;

vec3 gLightDir;
vec3 gLightCol;
float gLightI;
vec3 gAmbTop;
vec3 gAmbBot;
float gStorm;

float hash13(vec3 p3) {
    p3 = fract(p3 * 0.1031);
    p3 += dot(p3, p3.zyx + 31.32);
    return fract((p3.x + p3.y) * p3.z);
}

float vnoise(vec3 x) {
    vec3 i = floor(x);
    vec3 f = fract(x);
    f = f * f * (3.0 - 2.0 * f);
    float n000 = hash13(i);
    float n100 = hash13(i + vec3(1.0, 0.0, 0.0));
    float n010 = hash13(i + vec3(0.0, 1.0, 0.0));
    float n110 = hash13(i + vec3(1.0, 1.0, 0.0));
    float n001 = hash13(i + vec3(0.0, 0.0, 1.0));
    float n101 = hash13(i + vec3(1.0, 0.0, 1.0));
    float n011 = hash13(i + vec3(0.0, 1.0, 1.0));
    float n111 = hash13(i + vec3(1.0, 1.0, 1.0));
    return mix(mix(mix(n000, n100, f.x), mix(n010, n110, f.x), f.y),
               mix(mix(n001, n101, f.x), mix(n011, n111, f.x), f.y), f.z);
}

float fbm(vec3 p, int oct) {
    float a = 0.5;
    float s = 0.0;
    for (int i = 0; i < 4; i++) {
        if (i >= oct) {
            break;
        }
        s += a * vnoise(p);
        p = p * 2.03 + vec3(1.7, 9.2, 3.4);
        a *= 0.5;
    }
    return s;
}

float cloudDensity(vec3 p, float h, int oct, float detailOn) {
    vec3 q = p;
    q.xz -= uWind.xy;
    float b = fbm(vec3(q.x * 0.0040, 5.3, q.z * 0.0040), 3);
    float th = uCloud.x <= 1.0 ? mix(0.70, 0.46, uCloud.x) : mix(0.46, 0.06, min(uCloud.x - 1.0, 1.0));
    float m = clamp((b - th) / 0.20, 0.0, 1.0);
    if (m <= 0.0) {
        return 0.0;
    }
    float hh = (p.y - uLayer.x) / uLayer.y;
    float n3 = vnoise(q * vec3(0.022, 0.034, 0.022) + vec3(0.0, uCloud2.w * 0.004, 0.0));
    float top = (m * m * (3.0 - 2.0 * m)) * (0.50 + 0.65 * n3);
    float d = clamp((top - hh) * 3.2, 0.0, 1.0) * smoothstep(0.0, 0.30, hh);
    if (d <= 0.0) {
        return 0.0;
    }
    float er = vnoise(q * vec3(0.075, 0.100, 0.075) + vec3(7.1, 0.0, 2.3));
    d = clamp(d * (0.55 + 0.90 * er) - 0.10, 0.0, 1.0);
    return d * uCloud.y;
}

float hg(float cosT, float g) {
    float g2 = g * g;
    return (1.0 - g2) / pow(1.0 + g2 - 2.0 * g * cosT, 1.5) / (4.0 * PI);
}

// Свет: солнце или луна + рассеянный свет неба. Фоновый свет берётся из реального цвета неба в игре,
// поэтому облака всегда согласованы с небом и не бывают чёрными даже когда небо тёмное.
void initLight() {
    vec3 sunDir = normalize(uSun.xyz);
    vec3 moonDir = normalize(uMoon.xyz);
    float sunUp = sunDir.y;
    gStorm = uCloud2.x;
    vec3 sunCol = mix(vec3(1.0, 0.50, 0.22), vec3(1.0, 0.95, 0.85), smoothstep(0.0, 0.35, sunUp));
    float sunI = uSun.w * smoothstep(-0.14, 0.06, sunUp);
    float moonI = uMoon.w * smoothstep(-0.05, 0.10, moonDir.y);
    bool useSun = sunI >= moonI;
    gLightDir = useSun ? sunDir : moonDir;
    gLightCol = useSun ? sunCol : vec3(0.75, 0.85, 1.0);
    gLightI = max(sunI, moonI) * (1.0 - 0.60 * gStorm);
    float dayAmt = smoothstep(-0.22, 0.20, sunUp);
    float twilight = 1.0 - smoothstep(0.0, 0.45, abs(sunUp + 0.03));
    float twB = twilight * step(-0.30, sunUp);
    vec3 sky = uSky.rgb;
    vec3 skyAmb = mix(vec3(dot(sky, vec3(0.33))), sky, 0.45);
    vec3 amb = skyAmb + vec3(0.075, 0.082, 0.115) + vec3(0.06, 0.08, 0.13) * uMoon.w * (1.0 - dayAmt)
             + vec3(0.55, 0.30, 0.24) * twB * 0.25;
    gAmbTop = amb * (1.0 - 0.30 * gStorm);
    gAmbBot = gAmbTop * 0.72;
}

vec4 cloudSample(vec3 p, float h, float dr, float phase, int lsm) {
    float d = cloudDensity(p, h, 3, 0.0);
    if (d <= 0.003) {
        return vec4(0.0);
    }
    float od = 0.0;
    for (int k = 0; k < 2; k++) {
        if (k >= lsm) {
            break;
        }
        float ls = 20.0 + 36.0 * float(k);
        vec3 pl = p + gLightDir * ls;
        od += cloudDensity(pl, (pl.y - uLayer.x) / uLayer.y, 3, 0.0) * ls;
    }
    float Ts = exp(-od * uLayer.w * 1.4);
    float ms = 0.30 + 0.70 * Ts;
    vec3 sunTerm = gLightCol * gLightI * (ms * phase * 0.50 + 0.22 * pow(Ts, 0.4) + 0.10);
    vec3 amb = mix(gAmbBot, gAmbTop, clamp(h, 0.0, 1.0));
    vec3 lum = sunTerm + amb;
    float l0 = dot(lum, vec3(0.30, 0.59, 0.11));
    lum = mix(lum, vec3(l0) * vec3(0.85, 0.90, 1.0), gStorm * 0.5);
    float absorb = 1.0 - exp(-d * dr * uLayer.w);
    return vec4(lum * absorb, absorb);
}

void main() {
    vec3 rel = (InvViewMat * vec4(vView, 0.0)).xyz;
    float t = length(rel);
    vec3 dir = rel / max(t, 1.0e-4);
    initLight();
    float dither = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715))));
    int lsm = int(uQual.w);

    if (uCam.w > 0.5) {
        float dr = t * uCloud.z + uCloud.w;
        float jit = fract(dither + t * 0.61803);
        float ts = t + (jit - 0.5) * dr;
        vec3 p = uCam.xyz + dir * ts;
        float h = (p.y - uLayer.x) / uLayer.y;
        if (h <= 0.0 || h >= 1.0) {
            discard;
        }
        float cosT = dot(dir, gLightDir);
        float phase = clamp((hg(cosT, 0.62) * 0.55 + hg(cosT, -0.25) * 0.45) * 4.0 * PI, 0.0, 3.5);
        vec4 s = cloudSample(p, h, dr, phase, lsm);
        if (s.a < 0.003) {
            discard;
        }
        float hz = 1.0 - exp(-t * 0.0045);
        vec3 hazeC = gAmbTop * 1.25 + gLightCol * gLightI * 0.12;
        s.rgb = mix(s.rgb, hazeC * s.a, hz * 0.75);
        float fade = smoothstep(4.0, 26.0, t) * (1.0 - smoothstep(uLayer.z * 0.60, uLayer.z * 0.98, t));
        fragColor = s * fade;
        return;
    }

    vec3 sunDir = normalize(uSun.xyz);
    float sunUp = sunDir.y;
    float sunI = uSun.w * smoothstep(-0.14, 0.06, sunUp);
    float dayAmt = smoothstep(-0.20, 0.20, sunUp);

    float el = clamp(dir.y, 0.0, 1.0);
    float band = pow(1.0 - el, 5.0);
    float twil = (1.0 - smoothstep(0.0, 0.42, abs(sunUp + 0.04))) * step(-0.30, sunUp);
    vec2 hs = normalize(sunDir.xz + vec2(1.0e-4));
    vec2 hd = normalize(dir.xz + vec2(1.0e-4));
    float az = max(dot(hs, hd), 0.0);
    float glow = twil * (0.35 * band + 0.75 * pow(az, 3.0) * band);
    vec3 gold = vec3(1.0, 0.56, 0.20);
    vec3 crim = vec3(0.78, 0.14, 0.20);
    vec3 gc = mix(gold, crim, smoothstep(0.15, -0.10, sunUp));
    float haze = band * 0.28 * dayAmt;
    float skyA = clamp(glow * 0.85 + haze, 0.0, 0.85);
    vec3 skyC = gc * glow * 0.85 + vec3(0.72, 0.82, 0.95) * haze;

    // Сплошная облачность в дождь: оболочки в мире занимают ограниченную дальность, и по горизонту оставался пропуск.
    // Добавляем в куполе дальнюю облачную пелену: почти непрозрачная у горизонта и слегка подкладка выше.
    float over = clamp(uCloud.x - 1.0, 0.0, 1.0);
    if (over > 0.0) {
        float lowF = 1.0 - smoothstep(0.03, 0.45, dir.y);
        float oa = over * (0.10 + 0.88 * lowF);
        vec3 oc = (gAmbTop * 1.02 + gLightCol * gLightI * 0.05) * oa;
        skyC = oc + (1.0 - oa) * skyC;
        skyA = oa + (1.0 - oa) * skyA;
    }

    float cirrA = 0.0;
    vec3 cirrC = vec3(0.0);
    if (dir.y > 0.02 && uCloud2.y > 0.01) {
        float tc = 7.5 / dir.y;
        vec2 pp = dir.xz * tc + uWind.xy * 0.04;
        vec2 wd = normalize(uWind.xy + vec2(1.0e-3, 1.0e-3));
        vec2 pd = vec2(-wd.y, wd.x);
        float n = fbm(vec3(dot(pp, wd) * 0.05, dot(pp, pd) * 0.45, uCloud2.w * 0.004), 3);
        float c = smoothstep(0.52 - 0.18 * uCloud2.y, 0.78, n) * uCloud2.y;
        float f2 = smoothstep(0.02, 0.20, dir.y);
        cirrA = c * 0.45 * f2;
        cirrC = cirrA * (gLightCol * gLightI * 0.9 + gAmbTop * 0.6);
    }
    float cirrOcc = cirrA * 0.10;

    float ang = acos(clamp(dot(dir, sunDir), -1.0, 1.0));
    float ring = exp(-pow((ang - 0.3840) / 0.018, 2.0)) * uCloud2.z * (0.4 + 0.6 * clamp(cirrA * 3.0, 0.0, 1.0)) * sunI;
    vec3 haloC = vec3(1.0, 0.95, 0.85) * ring * 0.5;

    vec3 C = cirrC + (1.0 - cirrOcc) * skyC + haloC;
    float A = cirrOcc + (1.0 - cirrOcc) * skyA;
    A = clamp(A + ring * 0.1, 0.0, 1.0);
    fragColor = vec4(C, A);
}
