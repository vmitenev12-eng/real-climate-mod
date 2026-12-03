#version 150

in vec3 vView;

uniform sampler2D HeightMap;   // RGBA8: R,G - верхняя граница препятствия (16 бит), B - толщина, A - непрозрачность
uniform mat4 InvViewMat;
uniform vec4 uCamMod;   // x,z - позиция камеры по модулю 512 (текстура замкнута в кольцо), y - высота, w - радиус действия
uniform vec4 uCamAbs;   // абсолютная позиция камеры (для шума облаков)
uniform vec4 uLight;    // xyz - направление на источник света (солнце или луна), w - его сила 0..1
uniform vec4 uShadow;   // x - макс. тёмность тени, y - макс. длина луча, z - число шагов
uniform vec4 uCloud;    // x - покрытие облаков, y - плотность
uniform vec4 uCloud2;   // w - время
uniform vec4 uWind;     // xy - смещение облаков
uniform vec4 uLayer;    // x - основание облаков, y - толщина, w - коэффициент ослабления

out vec4 fragColor;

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

// Та же плотность облаков, что и в rc_clouds.fsh: тень на земле ляжет ровно под видимыми облаками.
float cloudDensity(vec3 p) {
    vec3 q = p;
    q.xz -= uWind.xy;
    float b = fbm(vec3(q.x * 0.0040, 5.3, q.z * 0.0040), 3);
    float th = mix(0.70, 0.46, uCloud.x);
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

vec4 hfetch(vec2 xz) {
    return texture(HeightMap, (mod(floor(xz), 512.0) + 0.5) / 512.0);
}

void main() {
    vec3 rel = (InvViewMat * vec4(vView, 0.0)).xyz;
    float dist = length(rel);
    float fade = 1.0 - smoothstep(uCamMod.w * 0.65, uCamMod.w, dist);
    if (fade <= 0.001 || uLight.w <= 0.001) {
        discard;
    }
    vec3 L = normalize(uLight.xyz);
    vec3 p = vec3(uCamMod.x + rel.x, uCamMod.y + rel.y, uCamMod.z + rel.z);

    // ---------- тень от рельефа, деревьев, построек: луч от точки к солнцу по мировому полю высот ----------
    float shadow = 0.0;
    float t = 0.7;
    int steps = int(uShadow.z);
    for (int i = 0; i < 48; i++) {
        if (i >= steps || t > uShadow.y || shadow > 0.97) {
            break;
        }
        vec3 q = p + L * t;
        q.y += 0.10;
        vec4 s = hfetch(q.xz);
        if (s.a > 0.0) {
            float top = (floor(s.r * 255.0 + 0.5) * 256.0 + floor(s.g * 255.0 + 0.5)) / 64.0 - 128.0;
            float thick = s.b > 0.995 ? 1000.0 : floor(s.b * 255.0 + 0.5);
            float bot = top - thick;
            if (q.y < top && q.y > bot) {
                float depth = smoothstep(0.0, 0.6 + 0.05 * t, top - q.y);   // край мягкий, ядро тёмное
                shadow = max(shadow, s.a * (0.25 + 0.75 * depth));
            }
        }
        t = t * 1.06 + 0.5;
    }

    // ---------- тень облаков: оптическая плотность слоя по лучу к солнцу ----------
    float cloudSh = 0.0;
    if (uCloud.x > 0.02 && L.y > 0.04) {
        vec3 pa = uCamAbs.xyz + rel;
        float t0 = (uLayer.x - pa.y) / L.y;
        float t1 = (uLayer.x + uLayer.y - pa.y) / L.y;
        if (t1 > 0.0) {
            t0 = max(t0, 0.0);
            float seg = (t1 - t0) / 3.0;
            float od = 0.0;
            for (int k = 0; k < 3; k++) {
                vec3 pc = pa + L * (t0 + (float(k) + 0.5) * seg);
                od += cloudDensity(pc) * seg;
            }
            cloudSh = 1.0 - exp(-od * uLayer.w * 1.1);
        }
    }

    float sh = max(shadow, cloudSh * 0.85);
    float a = sh * uShadow.x * uLight.w * fade;
    if (a < 0.004) {
        discard;
    }
    fragColor = vec4(0.03, 0.04, 0.09, a);
}
