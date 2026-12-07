#version 150

in vec3 vView;

uniform sampler2D HeightMap;   // RGBA8: R,G - верхняя граница препятствия (16 бит), B - толщина, A - непрозрачность
uniform mat4 InvViewMat;
uniform vec4 uCamMod;   // x,z - позиция камеры по модулю 512 (текстура замкнута в кольцо), y - высота, w - радиус действия
uniform vec4 uCamAbs;   // абсолютная позиция камеры (для шума облаков)
uniform vec4 uLight;    // xyz - направление на источник света (солнце или луна), w - его сила 0..1
uniform vec4 uShadow;   // x - макс. тёмность тени, y - макс. длина луча, z - число шагов, w - число объектов (сущностей)
uniform vec4 uCloud;    // x - покрытие облаков, y - плотность
uniform vec4 uCloud2;   // w - время
uniform vec4 uWind;     // xy - смещение облаков
uniform vec4 uLayer;    // x - основание облаков, y - толщина, w - коэффициент ослабления
uniform float uBoxes[144];  // до 24 сущностей: min.xyz, max.xyz относительно камеры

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

// Луч от точки ro по направлению rd проходит через коробку [bmin, bmax]?
float rayBox(vec3 ro, vec3 rd, vec3 bmin, vec3 bmax) {
    vec3 inv = vec3(1.0) / rd;
    vec3 t0 = (bmin - ro) * inv;
    vec3 t1 = (bmax - ro) * inv;
    vec3 tmn = min(t0, t1);
    vec3 tmx = max(t0, t1);
    float tn = max(max(tmn.x, tmn.y), tmn.z);
    float tf = min(min(tmx.x, tmx.y), tmx.z);
    return (tf > max(tn, 0.0)) ? 1.0 : 0.0;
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

    // Размытие краёв: направление луча слегка смещается в пределах «диска солнца», смещение своё у каждого пикселя.
    // Чем дальше препятствие, тем шире полутень, точно как в жизни.
    float ign = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715))));
    float ign2 = fract(ign * 7.3137 + 0.3719);
    vec3 up = abs(L.y) < 0.99 ? vec3(0.0, 1.0, 0.0) : vec3(1.0, 0.0, 0.0);
    vec3 T = normalize(cross(up, L));
    vec3 B = cross(L, T);
    float ang = ign * 6.2831853;
    float rad = sqrt(ign2) * 0.050;
    vec3 Lj = normalize(L + (T * cos(ang) + B * sin(ang)) * rad);

    // ---------- тень от рельефа, деревьев, построек: луч от точки к солнцу по мировому полю высот ----------
    float shadow = 0.0;
    float t = 0.7;
    int steps = int(uShadow.z);
    for (int i = 0; i < 48; i++) {
        if (i >= steps || t > uShadow.y || shadow > 0.97) {
            break;
        }
        vec3 q = p + Lj * t;
        q.y += 0.10;
        vec4 s = hfetch(q.xz);
        if (s.a > 0.0) {
            float top = (floor(s.r * 255.0 + 0.5) * 256.0 + floor(s.g * 255.0 + 0.5)) / 64.0 - 128.0;
            float thick = s.b > 0.995 ? 1000.0 : floor(s.b * 255.0 + 0.5);
            float bot = top - thick;
            float d = top - q.y;
            // полутень растёт с расстоянием, снаружи от препятствия узко (нет ложного затенения ровной земли)
            float inside = smoothstep(-(0.10 + 0.03 * t), 0.45 + 0.14 * t, d);
            float aboveBottom = smoothstep(bot - 0.15, bot + 0.45, q.y);
            shadow = max(shadow, s.a * inside * aboveBottom);
        }
        t = t * 1.06 + 0.5;
    }

    // ---------- тени от сущностей (мобы, игрок, транспорт из любых модов): луч через их коробки ----------
    int nb = int(uShadow.w);
    if (nb > 0 && shadow < 0.97) {
        vec3 rd = Lj;
        if (abs(rd.x) < 1.0e-4) {
            rd.x = 1.0e-4;
        }
        if (abs(rd.y) < 1.0e-4) {
            rd.y = 1.0e-4;
        }
        if (abs(rd.z) < 1.0e-4) {
            rd.z = 1.0e-4;
        }
        vec3 ro = rel + vec3(0.0, 0.06, 0.0);
        float es = 0.0;
        for (int i = 0; i < 24; i++) {
            if (i >= nb) {
                break;
            }
            int o = i * 6;
            vec3 bmin = vec3(uBoxes[o], uBoxes[o + 1], uBoxes[o + 2]);
            vec3 bmax = vec3(uBoxes[o + 3], uBoxes[o + 4], uBoxes[o + 5]);
            float core = rayBox(ro, rd, bmin, bmax);
            float soft = rayBox(ro, rd, bmin - vec3(0.30), bmax + vec3(0.30));
            es = max(es, max(core * 0.85, soft * 0.45));
        }
        shadow = max(shadow, es);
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
