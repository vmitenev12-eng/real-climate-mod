#version 150

in vec3 vView;

uniform mat4 InvViewMat;
uniform vec4 uSun;     // xyz - направление на солнце, w - яркость
uniform vec4 uMoon;    // xyz - направление на луну, w - яркость
uniform vec4 uCloud;   // x - покрытие, y - плотность, z - шаг оболочек (доля дистанции), w - шаг оболочек (блоки)
uniform vec4 uCloud2;  // x - грозовая тьма, y - перистые, z - гало, w - время (с)
uniform vec4 uWind;    // x, y - смещение облаков по x и z (блоки)
uniform vec4 uQual;    // x - шагов луча (дальнее поле), y - октав шума, z - детализация краёв, w - выборок света
uniform vec4 uCam;     // xyz - позиция камеры в мире (блоки), w - режим: 0 купол (небо и дальнее поле), 1 оболочка (облака в мире)
uniform vec4 uLayer;   // x - высота основания слоя (блоки), y - толщина (блоки), z - дистанция, с которой начинается дальнее поле, w - коэффициент ослабления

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

// Плотность облаков в мировой точке p (блоки), h - относительная высота в слое 0..1.
float cloudDensity(vec3 p, float h, int oct, float detailOn) {
    vec3 q = p;
    q.xz -= uWind.xy * (0.75 + 0.5 * h);        // ветер сильнее с высотой, облака плывут по ветру
    q.y += uCloud2.w * 0.5;                      // медленное «клубление»
    vec3 s = q * vec3(0.0038, 0.0160, 0.0038);   // ~260 блоков по горизонтали, ~60 по вертикали
    float base = fbm(s, oct);
    float th = mix(0.76, 0.22, uCloud.x);        // покрытие 0..1 соответствует доле неба под облаками
    float d = clamp((base - th) * 4.2, 0.0, 1.0);
    float grad = smoothstep(0.0, 0.16, h) * (1.0 - smoothstep(0.45, 1.0, h));   // плоское основание, округлая вершина
    d *= grad;
    if (detailOn > 0.5 && d > 0.0) {
        float det = vnoise(s * 4.1 + vec3(3.7, 1.3, 8.1));
        d = clamp(d - (1.0 - det) * 0.38 * (1.0 - d), 0.0, 1.0);   // рваные края
    }
    return d * uCloud.y;
}

float hg(float cosT, float g) {
    float g2 = g * g;
    return (1.0 - g2) / pow(1.0 + g2 - 2.0 * g * cosT, 1.5) / (4.0 * PI);
}

// Свет: солнце (цвет зависит от высоты) или луна, рассеянный свет неба.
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
    gLightI = max(sunI, moonI) * (1.0 - 0.72 * gStorm);
    float dayAmt = smoothstep(-0.20, 0.20, sunUp);
    float twilight = 1.0 - smoothstep(0.0, 0.40, abs(sunUp + 0.02));
    vec3 ambDay = vec3(0.50, 0.62, 0.85);
    vec3 ambTwi = vec3(0.60, 0.30, 0.34);
    vec3 ambNight = vec3(0.012, 0.018, 0.040) + vec3(0.06, 0.08, 0.14) * uMoon.w;
    gAmbTop = mix(ambNight, mix(ambDay, ambTwi, twilight * 0.7), dayAmt) * (1.0 - 0.60 * gStorm);
    gAmbBot = gAmbTop * 0.55;
}

// Один отсчёт облака: rgb - премультиплицированный цвет, a - поглощение на отрезке dr (блоки).
vec4 cloudSample(vec3 p, float h, float dr, float phase, int oct, int lsm, float detail) {
    float d = cloudDensity(p, h, oct, detail);
    if (d <= 0.003) {
        return vec4(0.0);
    }
    float od = 0.0;
    for (int k = 0; k < 2; k++) {
        if (k >= lsm) {
            break;
        }
        float ls = 14.0 + 28.0 * float(k);
        vec3 pl = p + gLightDir * ls;
        float hl = (pl.y - uLayer.x) / uLayer.y;
        od += cloudDensity(pl, hl, 2, 0.0) * ls;
    }
    float Ts = exp(-od * uLayer.w * 1.6);
    vec3 sunTerm = gLightCol * gLightI * (Ts * phase * 0.62 + 0.10 * pow(Ts, 0.4));
    vec3 amb = mix(gAmbBot, gAmbTop, clamp(h, 0.0, 1.0));
    vec3 lum = sunTerm + amb;
    float l0 = dot(lum, vec3(0.30, 0.59, 0.11));
    lum = mix(lum, vec3(l0) * vec3(0.85, 0.90, 1.0), gStorm * 0.7);   // грозовые тучи: серо-свинцовый оттенок
    float absorb = 1.0 - exp(-d * dr * uLayer.w);
    return vec4(lum * absorb, absorb);
}

void main() {
    vec3 rel = (InvViewMat * vec4(vView, 0.0)).xyz;   // вектор от камеры в мировых осях
    float t = length(rel);
    vec3 dir = rel / max(t, 1.0e-4);
    initLight();
    float dither = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715))));
    int oct = int(uQual.y);
    int lsm = int(uQual.w);
    float H0 = uLayer.x;
    float TH = max(uLayer.y, 1.0);

    float cosT = dot(dir, gLightDir);
    float phase = clamp((hg(cosT, 0.62) * 0.55 + hg(cosT, -0.25) * 0.45) * 4.0 * PI, 0.0, 3.5);

    // ---------- режим оболочек: один отсчёт объёма на оболочку радиуса t вокруг камеры, глубина проверяется железом
    if (uCam.w > 0.5) {
        float dr = t * uCloud.z + uCloud.w;
        float ts = t + (dither - 0.5) * dr;
        vec3 p = uCam.xyz + dir * ts;
        float h = (p.y - H0) / TH;
        if (h <= 0.0 || h >= 1.0) {
            discard;
        }
        vec4 s = cloudSample(p, h, dr, phase, oct, lsm, uQual.z);
        if (s.a < 0.003) {
            discard;
        }
        float hz = 1.0 - exp(-t * 0.0007);
        vec3 hazeC = gAmbTop * 1.25 + gLightCol * gLightI * 0.12;
        s.rgb = mix(s.rgb, hazeC * s.a, hz * 0.45);
        fragColor = s;
        return;
    }

    // ---------- режим купола: градиент неба, дальнее поле облаков, перистые, гало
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

    // дальнее поле: тот же слой, но только дальше дистанции оболочек (ближе рисуются оболочки с проверкой глубины)
    float cloudA = 0.0;
    vec3 cloudC = vec3(0.0);
    if (abs(dir.y) > 0.003 && uCloud.x > 0.02) {
        float ta = (H0 - uCam.y) / dir.y;
        float tb = (H0 + TH - uCam.y) / dir.y;
        float tn = max(min(ta, tb), max(uLayer.z, 0.0));
        float tf = min(max(ta, tb), 30000.0);
        if (tf > tn) {
            int steps = int(uQual.x);
            float dt = (tf - tn) / float(steps);
            float Tr = 1.0;
            vec3 L = vec3(0.0);
            for (int i = 0; i < 24; i++) {
                if (i >= steps || Tr < 0.02) {
                    break;
                }
                float tt = tn + (float(i) + dither) * dt;
                vec3 p = uCam.xyz + dir * tt;
                float h = (p.y - H0) / TH;
                vec4 s = cloudSample(p, h, dt, phase, oct, lsm, 0.0);
                if (s.a > 0.0) {
                    L += Tr * s.rgb;
                    Tr *= 1.0 - s.a;
                }
            }
            float fade = smoothstep(0.003, 0.05, abs(dir.y));
            float hz = 1.0 - exp(-0.5 * (tn + tf) * 0.00035);
            vec3 hazeC = gAmbTop * 1.25 + gLightCol * gLightI * 0.12;
            cloudA = (1.0 - Tr) * fade;
            cloudC = mix(L, hazeC * (1.0 - Tr), hz * 0.6) * fade;
        }
    }

    // ---------- перистые облака: тонкие полосы вдоль ветра на большой высоте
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
        cirrA = c * 0.55 * f2;
        cirrC = cirrA * (gLightCol * gLightI * 0.9 + gAmbTop * 0.6);
    }

    // ---------- гало 22 градуса при морозе и влажности (на перистых)
    float ang = acos(clamp(dot(dir, sunDir), -1.0, 1.0));
    float ring = exp(-pow((ang - 0.3840) / 0.018, 2.0)) * uCloud2.z * (0.4 + 0.6 * clamp(cirrA * 3.0, 0.0, 1.0)) * sunI;
    vec3 haloC = vec3(1.0, 0.95, 0.85) * ring * 0.5;

    // ---------- сборка: облака поверх перистых, поверх градиента неба (премультипликативный цвет)
    vec3 C = cloudC + (1.0 - cloudA) * (cirrC + (1.0 - cirrA) * skyC) + haloC;
    float A = cloudA + (1.0 - cloudA) * (cirrA + (1.0 - cirrA) * skyA);
    A = clamp(A + ring * 0.3, 0.0, 1.0);
    fragColor = vec4(C, A);
}
